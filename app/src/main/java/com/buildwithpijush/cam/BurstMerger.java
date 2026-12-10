package com.buildwithpijush.cam;

import java.util.stream.IntStream;

/**
 * HDR+ style burst merge on Bayer RAW data.
 * Frame 0 is the reference. Every other frame is aligned tile-by-tile (coarse-to-fine, offsets kept
 * even so the Bayer pattern lines up) and averaged in with a per-pixel robustness weight, so moving
 * things don't ghost. Result: same RAW format with far less noise. Pure Java, multi-threaded.
 */
public final class BurstMerger {

    private static final int FT = 16;          // merge tile size (quad pixels)
    private static final int FS = FT / 2;      // tile stride (half overlap)
    private static final int CT = 8;           // coarse tile size (coarse pixels)
    private static final int COARSE_R = 6;     // coarse search radius (coarse px = 4 quad px)
    private static final int FINE_R = 2;       // fine search radius (quad px)

    private final int w, h, qw, qh, cw, ch;
    private final float[] black = new float[4];
    private final float range;
    private float noiseS, noiseO;
    private final float halS, halO;
    private float measS = -1f, measO = -1f;

    private short[] ref;
    private float[] refQ, refC;
    private float[] sum, wsum;
    private int frames = 0;
    private float[] win;

    /**
     * @param black  black level per 2x2 position, index (y&1)*2 + (x&1)
     * @param white  white level
     * @param noiseS noise model: variance = S * x + O for x in 0..1 (CaptureResult.SENSOR_NOISE_PROFILE); <=0 = default
     */
    public BurstMerger(int width, int height, float[] black, float white, float noiseS, float noiseO) {
        this.w = width & ~1;
        this.h = height & ~1;
        this.qw = w / 2;
        this.qh = h / 2;
        this.cw = qw / 4;
        this.ch = qh / 4;
        System.arraycopy(black, 0, this.black, 0, 4);
        float b = (black[0] + black[1] + black[2] + black[3]) / 4f;
        this.range = Math.max(1f, white - b);
        this.noiseS = noiseS > 0 ? noiseS : 4e-4f;
        this.noiseO = noiseO > 0 ? noiseO : 2e-6f;
        this.halS = this.noiseS;
        this.halO = this.noiseO;
        win = new float[FT];
        for (int i = 0; i < FT; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * (i + 0.5) / FT));
    }

    public int frames() {
        return frames;
    }

    public int width() {
        return w;
    }

    public int height() {
        return h;
    }

    /** Adds one frame (row-major RAW16, width*height). The first frame becomes the reference. */
    public void addFrame(short[] raw, int rawWidth) {
        if (frames == 0) {
            ref = raw;
            refQ = quadLuma(raw, rawWidth);
            refC = coarse(refQ);
            sum = new float[w * h];
            wsum = new float[w * h];
            IntStream.range(0, h).parallel().forEach(y -> {
                int o = y * w, ro = y * rawWidth;
                for (int x = 0; x < w; x++) {
                    sum[o + x] = raw[ro + x] & 0xFFFF;
                    wsum[o + x] = 1f;
                }
            });
            refStride = rawWidth;
            frames = 1;
            calibrateNoise();
            return;
        }
        float[] altQ = quadLuma(raw, rawWidth);
        float[] altC = coarse(altQ);
        int[] coarseOff = alignCoarse(altC);
        int ntx = (qw + FS - 1) / FS + 1, nty = (qh + FS - 1) / FS + 1;
        int[] fineOff = new int[ntx * nty * 2];
        IntStream.range(0, nty).parallel().forEach(ty -> {
            for (int tx = 0; tx < ntx; tx++) alignFine(altQ, coarseOff, tx, ty, fineOff, ntx);
        });
        // Tile rows two apart never overlap, so even rows then odd rows can run in parallel safely.
        for (int pass = 0; pass < 2; pass++) {
            final int p = pass;
            IntStream.range(0, (nty + 1) / 2).parallel().forEach(k -> {
                int ty = k * 2 + p;
                if (ty >= nty) return;
                for (int tx = 0; tx < ntx; tx++) mergeTile(raw, rawWidth, altQ, fineOff, tx, ty, ntx);
            });
        }
        frames++;
    }

    private int refStride;

    /**
     * Phone noise profiles (SENSOR_NOISE_PROFILE) are often too optimistic. If the real noise is
     * higher, the merge thinks plain noise is motion and throws good frames away. So the noise is
     * also measured on the reference frame itself and the larger of the two is used.
     */
    private void calibrateNoise() {
        float[] est = estimateQuadNoise(refQ, qw, qh);
        if (est == null) return;
        measS = est[0] * 4f; // quad mean has 1/4 of the per-pixel variance
        measO = est[1] * 4f;
        float m = 0.02f;
        if (measS * m + measO > noiseS * m + noiseO) {
            noiseS = Math.max(noiseS, measS);
            noiseO = Math.max(noiseO, measO);
        }
    }

    /** Per-pixel noise model in use: variance = S * x + O (x = normalised 0..1 signal). */
    public float noiseS() {
        return noiseS;
    }

    public float noiseO() {
        return noiseO;
    }

    public String noiseInfo() {
        return String.format(java.util.Locale.US, "hal S=%.2e O=%.2e  measured S=%.2e O=%.2e", halS, halO, measS, measO);
    }

    /**
     * Typical number of frames that really got averaged (median of the merge weights), used to
     * know how much noise is left for the spatial denoiser.
     */
    public float effectiveFrames() {
        if (wsum == null) return 1f;
        int n = 0;
        float[] smp = new float[4096];
        int step = Math.max(1, wsum.length / smp.length);
        for (int i = 0; i < wsum.length && n < smp.length; i += step) smp[n++] = wsum[i];
        java.util.Arrays.sort(smp, 0, n);
        return Math.max(1f, n > 0 ? smp[n / 2] : 1f);
    }

    /**
     * Noise of a plane from its flat parts: second differences (cancel gradients) in 8x8 blocks,
     * the quietest blocks per brightness level, then a straight-line fit var = a * level + b.
     * @return {a, b} or null
     */
    static float[] estimateQuadNoise(float[] q, int qw, int qh) {
        final int B = 8, NB = 16;
        int bw = (qw - 2) / B, bh = (qh - 2) / B;
        if (bw < 4 || bh < 4) return null;
        float[] bm = new float[bw * bh], bv = new float[bw * bh];
        IntStream.range(0, bh).parallel().forEach(by -> {
            for (int bx = 0; bx < bw; bx++) {
                double sm = 0, sv = 0;
                int n = 0;
                for (int y = by * B + 1; y < by * B + 1 + B; y++) {
                    int r = y * qw;
                    for (int x = bx * B + 1; x < bx * B + 1 + B; x++) {
                        float c = q[r + x];
                        float dh = q[r + x - 1] - 2 * c + q[r + x + 1];
                        float dv = q[r + x - qw] - 2 * c + q[r + x + qw];
                        sm += c;
                        sv += dh * dh + dv * dv;
                        n++;
                    }
                }
                bm[by * bw + bx] = (float) (sm / n);
                bv[by * bw + bx] = (float) (sv / (2.0 * n) / 6.0); // var of a 2nd difference = 6 var
            }
        });
        // bins on a sqrt scale of the level
        java.util.List<java.util.List<float[]>> bins = new java.util.ArrayList<>();
        for (int i = 0; i < NB; i++) bins.add(new java.util.ArrayList<>());
        for (int i = 0; i < bm.length; i++) {
            float m = bm[i];
            if (m <= 0.0005f || m > 0.85f) continue;
            int b = Math.min(NB - 1, (int) (Math.sqrt(m / 0.85f) * NB));
            bins.get(b).add(new float[]{m, bv[i]});
        }
        double sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
        int used = 0;
        for (java.util.List<float[]> l : bins) {
            if (l.size() < 24) continue;
            l.sort((u, v) -> Float.compare(u[1], v[1]));
            int k = Math.max(1, l.size() / 5);          // quietest 20%: flat areas
            float[] pk = l.get(k);
            double mean = 0;
            for (int i = 0; i < k; i++) mean += l.get(i)[0];
            mean /= k;
            double var = pk[1] / 0.85;                  // 20th percentile sits a bit under the true variance
            double wgt = Math.sqrt(l.size());
            sw += wgt;
            sx += wgt * mean;
            sy += wgt * var;
            sxx += wgt * mean * mean;
            sxy += wgt * mean * var;
            used++;
        }
        if (used < 2) return null;
        double den = sw * sxx - sx * sx;
        double a = den > 1e-12 ? (sw * sxy - sx * sy) / den : 0;
        double b = (sy - a * sx) / sw;
        if (a < 0) {
            a = 0;
            b = sy / sw;
        }
        if (b < 0) {
            b = 0;
            a = sxx > 0 ? sxy / sxx : 0;
        }
        if (a <= 0 && b <= 0) return null;
        return new float[]{(float) a, (float) Math.max(b, 1e-9)};
    }

    /** Merged RAW16 frame (width() x height()). */
    public short[] result() {
        short[] out = new short[w * h];
        IntStream.range(0, h).parallel().forEach(y -> {
            int o = y * w;
            for (int x = 0; x < w; x++) {
                float v = sum[o + x] / wsum[o + x];
                int iv = Math.round(v);
                out[o + x] = (short) (iv < 0 ? 0 : Math.min(iv, 65535));
            }
        });
        return out;
    }

    /** Frees the big buffers. */
    public void release() {
        ref = null;
        refQ = refC = sum = wsum = null;
    }

    // ------------------------------------------------------------------ pyramid
    private float[] quadLuma(short[] raw, int stride) {
        float[] q = new float[qw * qh];
        final float bsum = black[0] + black[1] + black[2] + black[3];
        final float inv = 1f / (4f * range);
        IntStream.range(0, qh).parallel().forEach(qy -> {
            int r0 = (qy * 2) * stride, r1 = r0 + stride;
            for (int qx = 0; qx < qw; qx++) {
                int x = qx * 2;
                float s = (raw[r0 + x] & 0xFFFF) + (raw[r0 + x + 1] & 0xFFFF)
                        + (raw[r1 + x] & 0xFFFF) + (raw[r1 + x + 1] & 0xFFFF) - bsum;
                q[qy * qw + qx] = s * inv;
            }
        });
        return q;
    }

    private float[] coarse(float[] q) {
        float[] c = new float[cw * ch];
        IntStream.range(0, ch).parallel().forEach(cy -> {
            for (int cx = 0; cx < cw; cx++) {
                float s = 0;
                for (int j = 0; j < 4; j++) {
                    int row = (cy * 4 + j) * qw + cx * 4;
                    s += q[row] + q[row + 1] + q[row + 2] + q[row + 3];
                }
                c[cy * cw + cx] = s / 16f;
            }
        });
        return c;
    }

    // ------------------------------------------------------------------ alignment
    private int[] alignCoarse(float[] altC) {
        int ntx = Math.max(1, cw / CT), nty = Math.max(1, ch / CT);
        int[] off = new int[ntx * nty * 2];
        IntStream.range(0, nty).parallel().forEach(ty -> {
            for (int tx = 0; tx < ntx; tx++) {
                int x0 = tx * CT, y0 = ty * CT;
                float best = Float.MAX_VALUE;
                int bdx = 0, bdy = 0;
                for (int dy = -COARSE_R; dy <= COARSE_R; dy++) {
                    for (int dx = -COARSE_R; dx <= COARSE_R; dx++) {
                        float cost = 0;
                        int n = 0;
                        for (int y = y0; y < y0 + CT && y < ch; y++) {
                            int ay = y + dy;
                            if (ay < 0 || ay >= ch) continue;
                            for (int x = x0; x < x0 + CT && x < cw; x++) {
                                int ax = x + dx;
                                if (ax < 0 || ax >= cw) continue;
                                cost += Math.abs(refC[y * cw + x] - altC[ay * cw + ax]);
                                n++;
                            }
                        }
                        if (n < CT * CT / 2) continue;
                        cost = cost / n + 1e-5f * (dx * dx + dy * dy); // tiny bias toward no motion
                        if (cost < best) {
                            best = cost;
                            bdx = dx;
                            bdy = dy;
                        }
                    }
                }
                off[(ty * ntx + tx) * 2] = bdx;
                off[(ty * ntx + tx) * 2 + 1] = bdy;
            }
        });
        coarseTilesX = ntx;
        coarseTilesY = nty;
        return off;
    }

    private volatile int coarseTilesX, coarseTilesY;

    private void alignFine(float[] altQ, int[] coarseOff, int tx, int ty, int[] fineOff, int ntx) {
        int ox = tx * FS - FS / 2, oy = ty * FS - FS / 2;
        int ccx = Math.min(coarseTilesX - 1, Math.max(0, ((ox + FT / 2) / 4) / CT));
        int ccy = Math.min(coarseTilesY - 1, Math.max(0, ((oy + FT / 2) / 4) / CT));
        int gx = coarseOff[(ccy * coarseTilesX + ccx) * 2] * 4;
        int gy = coarseOff[(ccy * coarseTilesX + ccx) * 2 + 1] * 4;
        float best = Float.MAX_VALUE;
        int bdx = gx, bdy = gy;
        for (int dy = gy - FINE_R; dy <= gy + FINE_R; dy++) {
            for (int dx = gx - FINE_R; dx <= gx + FINE_R; dx++) {
                float cost = 0;
                int n = 0;
                for (int y = oy; y < oy + FT; y += 2) {
                    if (y < 0 || y >= qh) continue;
                    int ay = y + dy;
                    if (ay < 0 || ay >= qh) continue;
                    for (int x = ox; x < ox + FT; x += 2) {
                        if (x < 0 || x >= qw) continue;
                        int ax = x + dx;
                        if (ax < 0 || ax >= qw) continue;
                        cost += Math.abs(refQ[y * qw + x] - altQ[ay * qw + ax]);
                        n++;
                    }
                }
                if (n < 8) continue;
                cost /= n;
                if (cost < best) {
                    best = cost;
                    bdx = dx;
                    bdy = dy;
                }
            }
        }
        fineOff[(ty * ntx + tx) * 2] = bdx;
        fineOff[(ty * ntx + tx) * 2 + 1] = bdy;
    }

    // ------------------------------------------------------------------ merge
    private void mergeTile(short[] alt, int stride, float[] altQ, int[] fineOff, int tx, int ty, int ntx) {
        int ox = tx * FS - FS / 2, oy = ty * FS - FS / 2;
        int dqx = fineOff[(ty * ntx + tx) * 2], dqy = fineOff[(ty * ntx + tx) * 2 + 1];
        final float c = 8f;
        for (int v = 0; v < FT; v++) {
            int qy = oy + v;
            if (qy < 0 || qy >= qh) continue;
            int aqy = qy + dqy;
            if (aqy < 0 || aqy >= qh) continue;
            float wy = win[v];
            for (int u = 0; u < FT; u++) {
                int qx = ox + u;
                if (qx < 0 || qx >= qw) continue;
                int aqx = qx + dqx;
                if (aqx < 0 || aqx >= qw) continue;
                float m = Math.max(0f, refQ[qy * qw + qx]);
                float d = refQ[qy * qw + qx] - altQ[aqy * qw + aqx];
                float var = (noiseS * m + noiseO) * 0.25f; // variance of a 4-pixel mean
                float rw = c * var / (d * d + c * var);    // Wiener-style robustness: 1 = same, ~0 = moved
                float wt = rw * wy * win[u];
                if (wt < 1e-4f) continue;
                int x = qx * 2, y = qy * 2, ax = aqx * 2, ay = aqy * 2;
                int p0 = y * w + x, a0 = ay * stride + ax;
                sum[p0] += wt * (alt[a0] & 0xFFFF);
                sum[p0 + 1] += wt * (alt[a0 + 1] & 0xFFFF);
                sum[p0 + w] += wt * (alt[a0 + stride] & 0xFFFF);
                sum[p0 + w + 1] += wt * (alt[a0 + stride + 1] & 0xFFFF);
                wsum[p0] += wt;
                wsum[p0 + 1] += wt;
                wsum[p0 + w] += wt;
                wsum[p0 + w + 1] += wt;
            }
        }
    }
}
