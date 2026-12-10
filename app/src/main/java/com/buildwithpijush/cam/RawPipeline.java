package com.buildwithpijush.cam;

import java.util.stream.IntStream;

/**
 * Our own RAW developer (used by HDR+ / Night): lens-shading fix, white balance, Malvar-He-Cutler
 * demosaic, colour matrix, auto exposure, local tone mapping (lifts shadows, keeps highlights),
 * filmic curve, sRGB, optional LUT. Pure Java, renders in horizontal strips to keep memory low.
 */
public final class RawPipeline {

    public static final class Params {
        public int width, height;
        /** SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR. */
        public int cfa = 0;
        /** Black level per 2x2 position, index (y&1)*2 + (x&1). */
        public float[] black = {64, 64, 64, 64};
        public float white = 1023;
        /** White-balance gains: R, G (even rows), G (odd rows), B. */
        public float[] wb = {1, 1, 1, 1};
        /** 3x3 row-major camera-RGB (after WB) to linear sRGB. */
        public float[] ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        /** Lens shading gains [row][col][R,Ge,Go,B] flattened; null = none. */
        public float[] shading;
        public int shadingCols, shadingRows;
        public float exposureEv = 0f;
        public float key = 0.18f;          // target mid-grey for auto exposure
        public float maxGain = 16f;
        public float localTone = 0.55f;    // 0 = off, 1 = strong shadow lift
        public float saturation = 1.08f;
        /** Extra colour in display space (tuned against the phone's own JPEGs). */
        public float displaySaturation = 1.12f;
        /** 0..1: how much of the haze floor (darkest 0.4% of the image) to remove. */
        public float blackPointWeight = 0.5f;
        public Grade.Lut lut;              // optional look
        /** Exposure-fusion local tone mapping (HDR+ style). false = older base-map + ACES path. */
        public boolean fusion = true;
        public float[] fusionEvs = {0f, 1.5f, 3f};
        /** Global S-curve after fusion (1 = none). */
        public float contrast = 1.1f;
        /** Most a dark area may be lifted by the local tone mapping, in EV. */
        public float maxLiftEv = 4f;
    }

    public interface RowSink {
        /** Receives `rows` full rows of packed ARGB starting at row y. Called in order, one thread. */
        void rows(int y, int[] argb, int rows);
    }

    private static final int STRIP = 64;

    /** Returns the exposure gain that was used. */
    public static float render(short[] raw, Params p, RowSink sink) {
        final int W = p.width & ~1, H = p.height & ~1;
        // colour of each 2x2 position: 0 R, 1 G, 2 B ; and its WB / shading channel 0 R,1 Ge,2 Go,3 B
        final int[] col = new int[4], chan = new int[4];
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        int[] lay = layouts[Math.max(0, Math.min(3, p.cfa))];
        for (int i = 0; i < 4; i++) {
            col[i] = lay[i];
            int row = i / 2;
            chan[i] = lay[i] == 0 ? 0 : lay[i] == 2 ? 3 : (row == 0 ? 1 : 2);
        }
        final float clip = Math.min(Math.min(p.wb[0], p.wb[3]), Math.min(p.wb[1], p.wb[2]));

        // 1) normalised, shading-corrected, white-balanced Bayer plane
        final float[] f = new float[W * H];
        IntStream.range(0, H).parallel().forEach(y -> {
            for (int x = 0; x < W; x++) {
                int pos = (y & 1) * 2 + (x & 1);
                float v = ((raw[y * p.width + x] & 0xFFFF) - p.black[pos]) / (p.white - p.black[pos]);
                if (p.shading != null) v *= shadingGain(p, chan[pos], x, y, W, H);
                v *= p.wb[chan[pos]];
                f[y * W + x] = Math.max(0f, Math.min(v, clip));
            }
        });

        // 2) quarter-res linear sRGB luminance for exposure + local tone map base
        final int qw = W / 2, qh = H / 2;
        final float[] qy = new float[qw * qh];
        final float[] m = p.ccm;
        IntStream.range(0, qh).parallel().forEach(j -> {
            for (int i = 0; i < qw; i++) {
                float r = 0, g = 0, b = 0;
                for (int k = 0; k < 4; k++) {
                    float v = f[(j * 2 + k / 2) * W + i * 2 + (k & 1)];
                    int c = col[k];
                    if (c == 0) r += v;
                    else if (c == 2) b += v;
                    else g += v * 0.5f;
                }
                float R = m[0] * r + m[1] * g + m[2] * b;
                float G = m[3] * r + m[4] * g + m[5] * b;
                float B = m[6] * r + m[7] * g + m[8] * b;
                qy[j * qw + i] = Math.max(1e-5f, 0.2126f * R + 0.7152f * G + 0.0722f * B);
            }
        });
        if (p.fusion) return renderFusion(f, W, H, col, qy, qw, qh, p, sink);
        double logSum = 0;
        int cnt = 0;
        for (int i = 0; i < qy.length; i += 7) {
            logSum += Math.log(qy[i] + 1e-4);
            cnt++;
        }
        float logAvg = (float) Math.exp(logSum / Math.max(1, cnt));
        float gain = Math.max(0.5f, Math.min(p.maxGain, p.key / logAvg)) * (float) Math.pow(2, p.exposureEv);

        // 3) blurred log-luminance base map (1/32 res) for local tone mapping
        final int bs = 16; // quad pixels per base cell
        final int bw = Math.max(2, qw / bs), bh = Math.max(2, qh / bs);
        float[] base = new float[bw * bh];
        for (int j = 0; j < bh; j++) {
            for (int i = 0; i < bw; i++) {
                double s = 0;
                int n = 0;
                for (int y = j * bs; y < Math.min(qh, (j + 1) * bs); y += 2) {
                    for (int x = i * bs; x < Math.min(qw, (i + 1) * bs); x += 2) {
                        s += Math.log(qy[y * qw + x] * gain + 1e-4);
                        n++;
                    }
                }
                base[j * bw + i] = (float) (s / Math.max(1, n));
            }
        }
        for (int it = 0; it < 3; it++) base = boxBlur(base, bw, bh, 2);
        final float[] baseF = base;
        final float logMid = (float) Math.log(0.18);
        final float compress = 1f - 0.6f * Math.max(0f, Math.min(1f, p.localTone));
        final float g0 = gain;

        // 3b) haze floor: where would the darkest 0.4% land after tone mapping? (dehaze black point)
        float bp = 0f;
        if (p.blackPointWeight > 0f) {
            float[] samp = new float[(qy.length + 10) / 11];
            int n = 0;
            for (int i = 0; i < qy.length && n < samp.length; i += 11) {
                int qx = i % qw, qyy = i / qw;
                float lb = bilinear(baseF, bw, bh, qx / (float) bs - 0.5f, qyy / (float) bs - 0.5f);
                float lg = (float) Math.exp((logMid + (lb - logMid) * compress) - lb);
                lg = Math.max(0.5f, Math.min(6f, lg));
                samp[n++] = Grade.linearToSrgb(aces(qy[i] * g0 * lg));
            }
            java.util.Arrays.sort(samp, 0, n);
            bp = Math.min(0.07f, samp[(int) (n * 0.004f)]) * p.blackPointWeight;
        }
        final float blackPoint = bp;
        final float bpScale = 1f / (1f - bp);

        // 4) demosaic + colour + tone, strip by strip
        int[] strip = new int[W * STRIP];
        float[] tmp = new float[0];
        for (int y0 = 0; y0 < H; y0 += STRIP) {
            final int ys = y0, ye = Math.min(H, y0 + STRIP);
            IntStream.range(ys, ye).parallel().forEach(y -> {
                float[] rgb = new float[3];
                float[] o = new float[3];
                int ro = (y - ys) * W;
                float by = ((y / 2f) / bs) - 0.5f;
                for (int x = 0; x < W; x++) {
                    demosaic(f, W, H, x, y, col, rgb);
                    float R = m[0] * rgb[0] + m[1] * rgb[1] + m[2] * rgb[2];
                    float G = m[3] * rgb[0] + m[4] * rgb[1] + m[5] * rgb[2];
                    float B = m[6] * rgb[0] + m[7] * rgb[1] + m[8] * rgb[2];
                    R = Math.max(0f, R) * g0;
                    G = Math.max(0f, G) * g0;
                    B = Math.max(0f, B) * g0;
                    float Y = 0.2126f * R + 0.7152f * G + 0.0722f * B;
                    // local tone mapping: compress the large-scale (base) contrast only
                    float bx = ((x / 2f) / bs) - 0.5f;
                    float lb = bilinear(baseF, bw, bh, bx, by);
                    float lt = logMid + (lb - logMid) * compress;
                    float lg = (float) Math.exp(lt - lb);
                    lg = Math.max(0.5f, Math.min(6f, lg));
                    float Yl = Y * lg;
                    // filmic curve on luminance, hue preserved
                    float Yt = aces(Yl);
                    float k = Y > 1e-6f ? Yt / Y : 0f;
                    R *= k;
                    G *= k;
                    B *= k;
                    // saturation
                    float l = 0.2126f * R + 0.7152f * G + 0.0722f * B;
                    R = l + (R - l) * p.saturation;
                    G = l + (G - l) * p.saturation;
                    B = l + (B - l) * p.saturation;
                    float r8 = Grade.linearToSrgb(Grade.clamp01(R));
                    float g8 = Grade.linearToSrgb(Grade.clamp01(G));
                    float b8 = Grade.linearToSrgb(Grade.clamp01(B));
                    // display-space finishing: remove the haze floor, then a little extra colour
                    r8 = Math.max(0f, (r8 - blackPoint) * bpScale);
                    g8 = Math.max(0f, (g8 - blackPoint) * bpScale);
                    b8 = Math.max(0f, (b8 - blackPoint) * bpScale);
                    float dl = 0.2126f * r8 + 0.7152f * g8 + 0.0722f * b8;
                    r8 = Grade.clamp01(dl + (r8 - dl) * p.displaySaturation);
                    g8 = Grade.clamp01(dl + (g8 - dl) * p.displaySaturation);
                    b8 = Grade.clamp01(dl + (b8 - dl) * p.displaySaturation);
                    if (p.lut != null) {
                        p.lut.sample(r8, g8, b8, o);
                        r8 = o[0];
                        g8 = o[1];
                        b8 = o[2];
                    }
                    strip[ro + x] = 0xFF000000 | (to8(r8) << 16) | (to8(g8) << 8) | to8(b8);
                }
            });
            sink.rows(ys, strip, ye - ys);
        }
        return gain;
    }

    private static final float SHOULDER = 0.8f;

    /** Exposure-fusion development (the default). */
    private static float renderFusion(float[] f, int W, int H, int[] col, float[] qy, int qw, int qh,
                                      Params p, RowSink sink) {
        final float[] m = p.ccm;
        final ToneFusion tf = ToneFusion.build(qy, qw, qh, p.key, p.maxGain, p.exposureEv, p.fusionEvs, p.maxLiftEv);
        final float g0 = tf.g0;
        final float bp = Math.min(0.07f, tf.darkFloor) * Math.max(0f, p.blackPointWeight);
        final float bpScale = 1f / (1f - bp);
        final float k = p.contrast;
        int[] strip = new int[W * STRIP];
        for (int y0 = 0; y0 < H; y0 += STRIP) {
            final int ys = y0, ye = Math.min(H, y0 + STRIP);
            IntStream.range(ys, ye).parallel().forEach(y -> {
                float[] rgb = new float[3];
                float[] o = new float[3];
                int ro = (y - ys) * W;
                for (int x = 0; x < W; x++) {
                    demosaic(f, W, H, x, y, col, rgb);
                    float R = Math.max(0f, m[0] * rgb[0] + m[1] * rgb[1] + m[2] * rgb[2]) * g0;
                    float G = Math.max(0f, m[3] * rgb[0] + m[4] * rgb[1] + m[5] * rgb[2]) * g0;
                    float B = Math.max(0f, m[6] * rgb[0] + m[7] * rgb[1] + m[8] * rgb[2]) * g0;
                    float Y = 0.2126f * R + 0.7152f * G + 0.0722f * B;
                    float gain = tf.gainAt(x, y, Y);
                    R *= gain;
                    G *= gain;
                    B *= gain;
                    Y *= gain;
                    // saturation in linear light
                    R = Y + (R - Y) * p.saturation;
                    G = Y + (G - Y) * p.saturation;
                    B = Y + (B - Y) * p.saturation;
                    // highlight shoulder: the brightest channel rolls off softly and over-bright colours
                    // fade toward white at constant luminance (like film / phone ISPs), no hard channel clip
                    float mx = Math.max(R, Math.max(G, B));
                    if (mx > SHOULDER) {
                        float t = (mx - SHOULDER) / (1f - SHOULDER);
                        float target = SHOULDER + (1f - SHOULDER) * (t / (1f + t));
                        if (Y >= target) {
                            R = G = B = Math.min(1f, Y);
                        } else {
                            float c = (target - Y) / (mx - Y);
                            R = Y + (R - Y) * c;
                            G = Y + (G - Y) * c;
                            B = Y + (B - Y) * c;
                        }
                    }
                    float r8 = Grade.linearToSrgb(Grade.clamp01(R));
                    float g8 = Grade.linearToSrgb(Grade.clamp01(G));
                    float b8 = Grade.linearToSrgb(Grade.clamp01(B));
                    if (k != 1f) {
                        r8 = Grade.sCurve(r8, k);
                        g8 = Grade.sCurve(g8, k);
                        b8 = Grade.sCurve(b8, k);
                    }
                    r8 = Math.max(0f, (r8 - bp) * bpScale);
                    g8 = Math.max(0f, (g8 - bp) * bpScale);
                    b8 = Math.max(0f, (b8 - bp) * bpScale);
                    float dl = 0.2126f * r8 + 0.7152f * g8 + 0.0722f * b8;
                    // gamut-aware vibrance: boost colour only as far as no channel clips
                    float ds = p.displaySaturation;
                    float m8 = Math.max(r8, Math.max(g8, b8));
                    if (ds > 1f && m8 > dl + 1e-4f) ds = Math.min(ds, Math.max(1f, (0.985f - dl) / (m8 - dl)));
                    r8 = Grade.clamp01(dl + (r8 - dl) * ds);
                    g8 = Grade.clamp01(dl + (g8 - dl) * ds);
                    b8 = Grade.clamp01(dl + (b8 - dl) * ds);
                    if (p.lut != null) {
                        p.lut.sample(r8, g8, b8, o);
                        r8 = o[0];
                        g8 = o[1];
                        b8 = o[2];
                    }
                    strip[ro + x] = 0xFF000000 | (to8(r8) << 16) | (to8(g8) << 8) | to8(b8);
                }
            });
            sink.rows(ys, strip, ye - ys);
        }
        return g0;
    }

    // ================================================================ editor development (no tone mapping)
    /** WB/shading-corrected, clipped, normalised Bayer plane (step 1 of every development). */
    private static float[] fPlane(short[] raw, Params p, int W, int H, int[] col, int[] chan) {
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        int[] lay = layouts[Math.max(0, Math.min(3, p.cfa))];
        for (int i = 0; i < 4; i++) {
            col[i] = lay[i];
            chan[i] = lay[i] == 0 ? 0 : lay[i] == 2 ? 3 : (i / 2 == 0 ? 1 : 2);
        }
        final float clip = Math.min(Math.min(p.wb[0], p.wb[3]), Math.min(p.wb[1], p.wb[2]));
        final float[] f = new float[W * H];
        IntStream.range(0, H).parallel().forEach(y -> {
            for (int x = 0; x < W; x++) {
                int pos = (y & 1) * 2 + (x & 1);
                float v = ((raw[y * p.width + x] & 0xFFFF) - p.black[pos]) / (p.white - p.black[pos]);
                if (p.shading != null) v *= shadingGain(p, chan[pos], x, y, W, H);
                v *= p.wb[chan[pos]];
                f[y * W + x] = Math.max(0f, Math.min(v, clip)) / clip;
            }
        });
        return f;
    }

    /** Linear sRGB (may be out of gamut) -> PijushLog ARGB, keeping hue when a channel goes negative. */
    private static int logPixel(float r, float g, float b) {
        float mn = Math.min(r, Math.min(g, b));
        if (mn < 0f) {
            float y = Math.max(0f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
            float k = y / (y - mn);
            r = y + (r - y) * k;
            g = y + (g - y) * k;
            b = y + (b - y) * k;
        }
        return 0xFF000000 | (to8(Grade.linearToLog(r)) << 16) | (to8(Grade.linearToLog(g)) << 8) | to8(Grade.linearToLog(b));
    }

    /**
     * Full-resolution development for the editor: demosaic + colour matrix, no gain and no tone
     * curve, written as PijushLog so every recorded value (up to sensor white) survives in 8 bits.
     */
    public static void developLog(short[] raw, Params p, RowSink sink) {
        final int W = p.width & ~1, H = p.height & ~1;
        final int[] col = new int[4], chan = new int[4];
        final float[] f = fPlane(raw, p, W, H, col, chan);
        final float[] m = p.ccm;
        int[] strip = new int[W * STRIP];
        for (int y0 = 0; y0 < H; y0 += STRIP) {
            final int ys = y0, ye = Math.min(H, y0 + STRIP);
            IntStream.range(ys, ye).parallel().forEach(y -> {
                float[] rgb = new float[3];
                int ro = (y - ys) * W;
                for (int x = 0; x < W; x++) {
                    demosaic(f, W, H, x, y, col, rgb);
                    strip[ro + x] = logPixel(m[0] * rgb[0] + m[1] * rgb[1] + m[2] * rgb[2],
                            m[3] * rgb[0] + m[4] * rgb[1] + m[5] * rgb[2],
                            m[6] * rgb[0] + m[7] * rgb[1] + m[8] * rgb[2]);
                }
            });
            sink.rows(ys, strip, ye - ys);
        }
    }

    /** Fast half-resolution development (one pixel per 2x2 Bayer cell, no demosaic) for previews. */
    public static int[] developLogHalf(short[] raw, Params p) {
        final int W = p.width & ~1, H = p.height & ~1, qw = W / 2, qh = H / 2;
        final int[] col = new int[4], chan = new int[4];
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        int[] lay = layouts[Math.max(0, Math.min(3, p.cfa))];
        for (int i = 0; i < 4; i++) {
            col[i] = lay[i];
            chan[i] = lay[i] == 0 ? 0 : lay[i] == 2 ? 3 : (i / 2 == 0 ? 1 : 2);
        }
        final float clip = Math.min(Math.min(p.wb[0], p.wb[3]), Math.min(p.wb[1], p.wb[2]));
        final float[] m = p.ccm;
        final int[] out = new int[qw * qh];
        IntStream.range(0, qh).parallel().forEach(qy -> {
            for (int qx = 0; qx < qw; qx++) {
                float r = 0, g = 0, b = 0;
                for (int k = 0; k < 4; k++) {
                    int x = qx * 2 + (k & 1), y = qy * 2 + (k >> 1);
                    float v = ((raw[y * p.width + x] & 0xFFFF) - p.black[k]) / (p.white - p.black[k]);
                    if (p.shading != null) v *= shadingGain(p, chan[k], x, y, W, H);
                    v = Math.max(0f, Math.min(v * p.wb[chan[k]], clip)) / clip;
                    if (col[k] == 0) r = v;
                    else if (col[k] == 2) b = v;
                    else g += v * 0.5f;
                }
                out[qy * qw + qx] = logPixel(m[0] * r + m[1] * g + m[2] * b, m[3] * r + m[4] * g + m[5] * b,
                        m[6] * r + m[7] * g + m[8] * b);
            }
        });
        return out;
    }

    private static int to8(float v) {
        int i = Math.round(v * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /** ACES filmic approximation (Narkowicz), input/output linear. */
    static float aces(float x) {
        x *= 0.8f;
        return Grade.clamp01((x * (2.51f * x + 0.03f)) / (x * (2.43f * x + 0.59f) + 0.14f));
    }

    private static float shadingGain(Params p, int ch, int x, int y, int W, int H) {
        float gx = x / (float) (W - 1) * (p.shadingCols - 1);
        float gy = y / (float) (H - 1) * (p.shadingRows - 1);
        int x0 = Math.min((int) gx, p.shadingCols - 2), y0 = Math.min((int) gy, p.shadingRows - 2);
        if (p.shadingCols < 2 || p.shadingRows < 2) return 1f;
        float tx = gx - x0, ty = gy - y0;
        float a = p.shading[((y0) * p.shadingCols + x0) * 4 + ch];
        float b = p.shading[((y0) * p.shadingCols + x0 + 1) * 4 + ch];
        float c = p.shading[((y0 + 1) * p.shadingCols + x0) * 4 + ch];
        float d = p.shading[((y0 + 1) * p.shadingCols + x0 + 1) * 4 + ch];
        return (a + (b - a) * tx) * (1 - ty) + (c + (d - c) * tx) * ty;
    }

    private static float bilinear(float[] g, int gw, int gh, float x, float y) {
        x = Math.max(0f, Math.min(gw - 1.001f, x));
        y = Math.max(0f, Math.min(gh - 1.001f, y));
        int x0 = (int) x, y0 = (int) y;
        float tx = x - x0, ty = y - y0;
        float a = g[y0 * gw + x0], b = g[y0 * gw + x0 + 1];
        float c = g[(y0 + 1) * gw + x0], d = g[(y0 + 1) * gw + x0 + 1];
        return (a + (b - a) * tx) * (1 - ty) + (c + (d - c) * tx) * ty;
    }

    private static float[] boxBlur(float[] in, int w, int h, int r) {
        float[] tmp = new float[w * h], out = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                int n = 0;
                for (int k = -r; k <= r; k++) {
                    int xx = x + k;
                    if (xx < 0 || xx >= w) continue;
                    s += in[y * w + xx];
                    n++;
                }
                tmp[y * w + x] = s / n;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                int n = 0;
                for (int k = -r; k <= r; k++) {
                    int yy = y + k;
                    if (yy < 0 || yy >= h) continue;
                    s += tmp[yy * w + x];
                    n++;
                }
                out[y * w + x] = s / n;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ demosaic
    private static int cx(int x, int W) {
        return x < 0 ? x + 2 : (x >= W ? x - 2 : x);
    }

    private static float at(float[] f, int W, int H, int x, int y) {
        return f[cx(y, H) * W + cx(x, W)];
    }

    /** Malvar-He-Cutler 5x5 linear demosaic for one pixel. */
    static void demosaic(float[] f, int W, int H, int x, int y, int[] col, float[] out) {
        int c = col[(y & 1) * 2 + (x & 1)];
        float C = at(f, W, H, x, y);
        float N = at(f, W, H, x, y - 1), S = at(f, W, H, x, y + 1), E = at(f, W, H, x + 1, y), Wv = at(f, W, H, x - 1, y);
        float NN = at(f, W, H, x, y - 2), SS = at(f, W, H, x, y + 2), EE = at(f, W, H, x + 2, y), WW = at(f, W, H, x - 2, y);
        float NE = at(f, W, H, x + 1, y - 1), NW = at(f, W, H, x - 1, y - 1), SE = at(f, W, H, x + 1, y + 1), SW = at(f, W, H, x - 1, y + 1);
        if (c == 1) {
            // green pixel: which colour sits left/right of it?
            int hc = col[(y & 1) * 2 + ((x + 1) & 1)];
            float horiz = (5 * C + 4 * (Wv + E) - (WW + EE) - (NW + NE + SW + SE) + 0.5f * (NN + SS)) / 8f;
            float vert = (5 * C + 4 * (N + S) - (NN + SS) - (NW + NE + SW + SE) + 0.5f * (WW + EE)) / 8f;
            out[1] = C;
            if (hc == 0) {
                out[0] = horiz;
                out[2] = vert;
            } else {
                out[2] = horiz;
                out[0] = vert;
            }
        } else {
            float g = (4 * C + 2 * (N + S + E + Wv) - (NN + SS + EE + WW)) / 8f;
            float other = (6 * C + 2 * (NE + NW + SE + SW) - 1.5f * (NN + SS + EE + WW)) / 8f;
            out[1] = g;
            if (c == 0) {
                out[0] = C;
                out[2] = other;
            } else {
                out[2] = C;
                out[0] = other;
            }
        }
        if (out[0] < 0) out[0] = 0;
        if (out[1] < 0) out[1] = 0;
        if (out[2] < 0) out[2] = 0;
    }
}
