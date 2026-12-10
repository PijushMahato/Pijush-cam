package com.buildwithpijush.cam;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * HDR+ style local tone mapping by exposure fusion (Mertens et al.), done on a ~1 MP luminance image:
 * the merged RAW is "developed" at several synthetic exposures, the best-exposed parts of each are
 * blended in a Laplacian pyramid, and the result is turned into a gain map. The full-resolution image
 * then gets that gain through an edge-aware (joint bilateral) upsample, so there are no halos.
 * Pure Java.
 */
public final class ToneFusion {

    /** Fusion grid size and how many quarter-res pixels one cell covers. */
    public final int fw, fh, factor;
    /** ln(luminance x g0) per cell, the guide for edge-aware upsampling. */
    public final float[] logL;
    /** ln(gain) per cell, applied in linear light. */
    public final float[] logG;
    /** Base exposure gain (highlight-protecting). */
    public final float g0;
    /** Display-space value of the darkest ~0.4% after fusion (haze floor). */
    public final float darkFloor;

    private static final float EPS = 1e-5f;

    private ToneFusion(int fw, int fh, int factor, float[] logL, float[] logG, float g0, float darkFloor) {
        this.fw = fw;
        this.fh = fh;
        this.factor = factor;
        this.logL = logL;
        this.logG = logG;
        this.g0 = g0;
        this.darkFloor = darkFloor;
    }

    /**
     * @param qy        quarter-resolution linear luminance (qw x qh)
     * @param key       target mid-grey for the scene average
     * @param evs       synthetic exposures in EV relative to the base, e.g. {0, 1.5, 3}
     * @param exposureEv user exposure compensation
     */
    public static ToneFusion build(float[] qy, int qw, int qh, float key, float maxGain, float exposureEv, float[] evs) {
        return build(qy, qw, qh, key, maxGain, exposureEv, evs, 4f);
    }

    /** @param maxLiftEv the most any area may be brightened above the base exposure (night: keep the sky dark) */
    public static ToneFusion build(float[] qy, int qw, int qh, float key, float maxGain, float exposureEv, float[] evs, float maxLiftEv) {
        final int factor = Math.max(1, (int) Math.ceil(qw / 1024f));
        final int fw = Math.max(2, qw / factor), fh = Math.max(2, qh / factor);
        final float[] L = new float[fw * fh];
        IntStream.range(0, fh).parallel().forEach(j -> {
            for (int i = 0; i < fw; i++) {
                float s = 0;
                for (int y = j * factor; y < (j + 1) * factor; y++) {
                    int row = y * qw;
                    for (int x = i * factor; x < (i + 1) * factor; x++) s += qy[row + x];
                }
                L[j * fw + i] = Math.max(EPS, s / (factor * factor));
            }
        });

        // base exposure: scene average to `key`, but never blow the brightest 0.5% (fusion lifts shadows)
        double logSum = 0;
        for (float v : L) logSum += Math.log(v);
        float logAvg = (float) Math.exp(logSum / L.length);
        float[] sorted = L.clone();
        Arrays.sort(sorted);
        float p995 = sorted[Math.min(sorted.length - 1, (int) (sorted.length * 0.995f))];
        float gKey = key / logAvg;
        float gHi = 0.92f / Math.max(EPS, p995);
        float g0 = Math.max(gKey / 6f, Math.min(gKey, gHi));
        g0 = Math.max(0.25f, Math.min(maxGain, g0)) * (float) Math.pow(2, exposureEv);

        // synthetic exposures + well-exposedness weights
        final int n = evs.length;
        final float[][] E = new float[n][];
        final float[][] Wt = new float[n][];
        final float gBase = g0;
        for (int k = 0; k < n; k++) {
            final float gk = gBase * (float) Math.pow(2, evs[k]);
            final float[] e = new float[fw * fh], w = new float[fw * fh];
            IntStream.range(0, fh).parallel().forEach(j -> {
                for (int i = j * fw; i < (j + 1) * fw; i++) {
                    float v = Grade.linearToSrgb(Grade.clamp01(L[i] * gk));
                    e[i] = v;
                    float d = v - 0.5f;
                    w[i] = (float) Math.exp(-d * d / (2 * 0.2f * 0.2f)) + 1e-6f;
                }
            });
            E[k] = e;
            Wt[k] = w;
        }
        for (int i = 0; i < fw * fh; i++) {
            float s = 0;
            for (int k = 0; k < n; k++) s += Wt[k][i];
            for (int k = 0; k < n; k++) Wt[k][i] /= s;
        }

        // Laplacian pyramid blend
        int levels = Math.max(1, (int) (Math.log(Math.min(fw, fh)) / Math.log(2)) - 2);
        float[] F = blend(E, Wt, fw, fh, levels);

        final float[] logL = new float[fw * fh];
        final float[] logG = new float[fw * fh];
        final float lo = (float) Math.log(0.25), hi = (float) (Math.log(2) * Math.max(0.5f, maxLiftEv));
        float[] fl = new float[(fw * fh + 6) / 7];
        int c = 0;
        for (int i = 0; i < fw * fh; i++) {
            float f = Grade.clamp01(F[i]);
            float base = L[i] * g0;
            logL[i] = (float) Math.log(base + EPS);
            float g = (float) Math.log(Grade.srgbToLinear(f) + EPS) - logL[i];
            logG[i] = Math.max(lo, Math.min(hi, g));
            if (i % 7 == 0 && c < fl.length) fl[c++] = f;
        }
        Arrays.sort(fl, 0, c);
        float floor = c > 0 ? fl[(int) (c * 0.004f)] : 0f;
        return new ToneFusion(fw, fh, factor, logL, logG, g0, floor);
    }

    /**
     * Gain for one full-resolution pixel: joint bilateral upsample of the gain map, guided by the
     * pixel's own luminance so edges between bright and dark areas stay sharp (no halos).
     * @param x,y   full-res pixel position
     * @param yLin  pixel luminance already multiplied by g0
     */
    public float gainAt(int x, int y, float yLin) {
        float u = (x * 0.5f) / factor - 0.5f, v = (y * 0.5f) / factor - 0.5f;
        if (u < 0) u = 0;
        if (v < 0) v = 0;
        if (u > fw - 1.001f) u = fw - 1.001f;
        if (v > fh - 1.001f) v = fh - 1.001f;
        int x0 = (int) u, y0 = (int) v;
        float tx = u - x0, ty = v - y0;
        float lp = fastLn(yLin + EPS);
        int i00 = y0 * fw + x0, i10 = i00 + 1, i01 = i00 + fw, i11 = i01 + 1;
        float w00 = (1 - tx) * (1 - ty) * range(lp - logL[i00]);
        float w10 = tx * (1 - ty) * range(lp - logL[i10]);
        float w01 = (1 - tx) * ty * range(lp - logL[i01]);
        float w11 = tx * ty * range(lp - logL[i11]);
        float ws = w00 + w10 + w01 + w11;
        float g;
        if (ws > 1e-4f) {
            g = (w00 * logG[i00] + w10 * logG[i10] + w01 * logG[i01] + w11 * logG[i11]) / ws;
        } else {
            g = (logG[i00] * (1 - tx) + logG[i10] * tx) * (1 - ty) + (logG[i01] * (1 - tx) + logG[i11] * tx) * ty;
        }
        return fastExp(g);
    }

    /** ln(x) to ~0.3% (bit trick + polynomial); plenty for a tone gain. */
    static float fastLn(float x) {
        int bits = Float.floatToRawIntBits(x);
        int e = ((bits >> 23) & 0xFF) - 127;
        float m = Float.intBitsToFloat((bits & 0x007FFFFF) | 0x3F800000); // 1..2
        float t = m - 1f;
        float log2m = t * (1.4425449f + t * (-0.7181452f + t * (0.4575485f + t * (-0.2779042f + t * (0.1217970f - t * 0.0258411f)))));
        return (e + log2m) * 0.6931472f;
    }

    /** e^x to ~0.2% for |x| < 10. */
    static float fastExp(float x) {
        float y = x * 1.4426950f; // log2(e)
        float fi = (float) Math.floor(y);
        float f = y - fi;
        float p = 1f + f * (0.6931472f + f * (0.2402265f + f * (0.0555041f + f * (0.0096181f + f * 0.0013334f))));
        int i = (int) fi;
        if (i < -126) return 0f;
        if (i > 127) return Float.MAX_VALUE;
        return p * Float.intBitsToFloat((i + 127) << 23);
    }

    private static float range(float d) {
        final float s = 0.6f; // ~0.9 EV
        float q = d / s;
        return 1f / (1f + q * q);
    }

    // ------------------------------------------------------------------ pyramids
    private static float[] blend(float[][] E, float[][] W, int w, int h, int levels) {
        int n = E.length;
        int[] ws = new int[levels + 1], hs = new int[levels + 1];
        ws[0] = w;
        hs[0] = h;
        for (int l = 1; l <= levels; l++) {
            ws[l] = (ws[l - 1] + 1) / 2;
            hs[l] = (hs[l - 1] + 1) / 2;
        }
        float[][] out = new float[levels + 1][];
        for (int l = 0; l <= levels; l++) out[l] = new float[ws[l] * hs[l]];
        for (int k = 0; k < n; k++) {
            float[][] g = new float[levels + 1][];
            float[][] wg = new float[levels + 1][];
            g[0] = E[k];
            wg[0] = W[k];
            for (int l = 1; l <= levels; l++) {
                g[l] = down(g[l - 1], ws[l - 1], hs[l - 1]);
                wg[l] = down(wg[l - 1], ws[l - 1], hs[l - 1]);
            }
            for (int l = 0; l <= levels; l++) {
                float[] lap;
                if (l == levels) {
                    lap = g[l];
                } else {
                    float[] up = up(g[l + 1], ws[l + 1], hs[l + 1], ws[l], hs[l]);
                    lap = new float[ws[l] * hs[l]];
                    for (int i = 0; i < lap.length; i++) lap[i] = g[l][i] - up[i];
                }
                float[] o = out[l], wl = wg[l];
                for (int i = 0; i < o.length; i++) o[i] += wl[i] * lap[i];
            }
        }
        float[] r = out[levels];
        for (int l = levels - 1; l >= 0; l--) {
            float[] up = up(r, ws[l + 1], hs[l + 1], ws[l], hs[l]);
            float[] o = out[l];
            for (int i = 0; i < o.length; i++) o[i] += up[i];
            r = o;
        }
        return r;
    }

    /** 2x downsample with a [1 4 6 4 1]/16 binomial filter. */
    static float[] down(float[] a, int w, int h) {
        int nw = (w + 1) / 2, nh = (h + 1) / 2;
        float[] t = new float[nw * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < nw; x++) {
                int cx = x * 2;
                float s = 6 * a[row + cx]
                        + 4 * (a[row + clamp(cx - 1, w)] + a[row + clamp(cx + 1, w)])
                        + (a[row + clamp(cx - 2, w)] + a[row + clamp(cx + 2, w)]);
                t[y * nw + x] = s / 16f;
            }
        }
        float[] o = new float[nw * nh];
        for (int y = 0; y < nh; y++) {
            int cy = y * 2;
            for (int x = 0; x < nw; x++) {
                float s = 6 * t[cy * nw + x]
                        + 4 * (t[clamp(cy - 1, h) * nw + x] + t[clamp(cy + 1, h) * nw + x])
                        + (t[clamp(cy - 2, h) * nw + x] + t[clamp(cy + 2, h) * nw + x]);
                o[y * nw + x] = s / 16f;
            }
        }
        return o;
    }

    /** Bilinear upsample from (w,h) to (tw,th), sample centres aligned for a 2x pyramid. */
    static float[] up(float[] a, int w, int h, int tw, int th) {
        float[] o = new float[tw * th];
        for (int y = 0; y < th; y++) {
            float sy = Math.max(0f, Math.min(h - 1f, (y - 0.5f) / 2f + 0.25f));
            int y0 = (int) sy, y1 = Math.min(h - 1, y0 + 1);
            float fy = sy - y0;
            for (int x = 0; x < tw; x++) {
                float sx = Math.max(0f, Math.min(w - 1f, (x - 0.5f) / 2f + 0.25f));
                int x0 = (int) sx, x1 = Math.min(w - 1, x0 + 1);
                float fx = sx - x0;
                float top = a[y0 * w + x0] * (1 - fx) + a[y0 * w + x1] * fx;
                float bot = a[y1 * w + x0] * (1 - fx) + a[y1 * w + x1] * fx;
                o[y * tw + x] = top * (1 - fy) + bot * fy;
            }
        }
        return o;
    }

    private static int clamp(int i, int n) {
        return i < 0 ? 0 : (i >= n ? n - 1 : i);
    }
}
