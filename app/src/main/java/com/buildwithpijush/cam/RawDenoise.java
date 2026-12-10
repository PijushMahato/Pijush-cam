package com.buildwithpijush.cam;

import java.util.stream.IntStream;

/**
 * Noise-aware denoise on the merged Bayer RAW, before any brightening or tone mapping, so the
 * shadows that the tone mapper lifts are already clean.
 *
 * 1. Luma + colour: every 2x2 Bayer cell is averaged with its neighbours (5x5 cells), weighted by
 *    how similar their brightness is compared with the known sensor noise. Flat areas average a lot,
 *    edges and texture almost not at all.
 * 2. Colour only: the colour difference (R-G, B-G) is smoothed at 1/8 resolution and brought back
 *    with an edge-aware upsample, which removes the purple/green blotches of night photos.
 *
 * Both steps only work where the noise is visible relative to the signal (dark areas, high ISO);
 * clean bright areas are left alone. Pure Java, multi-threaded.
 */
public final class RawDenoise {

    private RawDenoise() {
    }

    public static final class Params {
        public float[] black = {64, 64, 64, 64}; // per 2x2 position (y&1)*2 + (x&1)
        public float white = 1023;
        public int[] col = {0, 1, 1, 2};       // colour of each 2x2 position: 0 R, 1 G, 2 B
        public float noiseS = 1e-4f, noiseO = 1e-6f; // per-pixel variance = S * x + O of the image given
        public float luma = 0.8f;                // 0..1
        public float chroma = 1f;                // 0..1
    }

    private static final int R = 2;           // pass 1 radius in Bayer cells
    // exp(-x) table: a Gaussian range kernel keeps real edges far better than a 1/(1+x) one
    private static final float EXP_MAX = 8f, EXP_SCALE = 64f;
    private static final float[] EXP = new float[(int) (EXP_MAX * EXP_SCALE) + 1];

    static {
        for (int i = 0; i < EXP.length; i++) EXP[i] = (float) Math.exp(-(i + 0.5) / EXP_SCALE);
    }
    private static final int F = 4;           // pass 2 downsample in Bayer cells (= 8 pixels)

    /** Returns a new denoised RAW16 frame (w x h). */
    public static short[] run(short[] raw, int w, int h, Params p) {
        w &= ~1;
        h &= ~1;
        final int qw = w / 2, qh = h / 2;
        final float range = Math.max(1f, p.white - (p.black[0] + p.black[1] + p.black[2] + p.black[3]) / 4f);
        final float S = Math.max(0f, p.noiseS), O = Math.max(1e-10f, p.noiseO);
        final int W = w;

        // ---- pass 1: guided bilateral on Bayer cells (all four channels share the weights),
        // first on neighbouring cells, then with every 2nd cell (reaches the blotchy low-frequency noise)
        final float sL = Math.max(0f, Math.min(1f, p.luma));
        short[] cur = raw;
        float[] g = guide(raw, w, h, p.black, range);
        final float[] g0 = g;             // noisy-input guide: decides how much denoising a place needs
        if (sL > 0f) {
            short[] a = new short[w * h];
            bilateral(cur, a, g, w, h, 1, 1f, S, O, g0, sL);
            cur = a;
            g = guide(cur, w, h, p.black, range);
            short[] b = new short[w * h];
            bilateral(cur, b, g, w, h, 2, 0.25f, S, O, g0, sL);
            g = guide(b, w, h, p.black, range);
            bilateral(b, a, g, w, h, 4, 0.08f, S, O, g0, sL * 0.6f);
            cur = a;
        } else {
            cur = raw.clone();
        }
        final short[] out = cur;
        final float[] gq = g0;
        // ---- pass 2: colour difference at 1/8 resolution
        final float sC = Math.max(0f, Math.min(1f, p.chroma));
        if (sC <= 0f) return out;
        final int[] pos = new int[3];   // a position of R, G, B
        final int[] pos2 = {-1};        // second green
        pos[0] = pos[1] = pos[2] = -1;
        for (int k = 0; k < 4; k++) {
            int c = p.col[k];
            if (c == 1 && pos[1] >= 0) pos2[0] = k;
            else if (pos[c] < 0) pos[c] = k;
        }
        if (pos[0] < 0 || pos[1] < 0 || pos[2] < 0) return out;
        final int pr = pos[0], pg = pos[1], pg2 = pos2[0] >= 0 ? pos2[0] : pos[1], pb = pos[2];
        final int[] off = {0, 1, W, W + 1};
        final float bR = p.black[pr], bG = (p.black[pg] + p.black[pg2]) / 2f, bB = p.black[pb];
        final int lw = (qw + F - 1) / F, lh = (qh + F - 1) / F;
        final float[] lcr = new float[lw * lh], lcb = new float[lw * lh], ly = new float[lw * lh];
        IntStream.range(0, lh).parallel().forEach(ly0 -> {
            for (int lx0 = 0; lx0 < lw; lx0++) {
                float scr = 0, scb = 0, sy = 0;
                int n = 0;
                for (int qy = ly0 * F; qy < Math.min(qh, ly0 * F + F); qy++) {
                    for (int qx = lx0 * F; qx < Math.min(qw, lx0 * F + F); qx++) {
                        int b = qy * 2 * W + qx * 2;
                        float gg = ((out[b + off[pg]] & 0xFFFF) + (out[b + off[pg2]] & 0xFFFF)) * 0.5f - bG;
                        scr += (out[b + off[pr]] & 0xFFFF) - bR - gg;
                        scb += (out[b + off[pb]] & 0xFFFF) - bB - gg;
                        sy += gq[qy * qw + qx];
                        n++;
                    }
                }
                int li = ly0 * lw + lx0;
                lcr[li] = scr / (n * range);
                lcb[li] = scb / (n * range);
                ly[li] = sy / n;
            }
        });
        // low-res bilateral (guided by brightness and by the colour itself)
        final float[] fcr = new float[lw * lh], fcb = new float[lw * lh];
        final int LR = 2;
        IntStream.range(0, lh).parallel().forEach(cy -> {
            for (int cx = 0; cx < lw; cx++) {
                int c = cy * lw + cx;
                float m = Math.max(ly[c], 0f);
                float varPix = S * m + O;
                float varY = varPix / (4f * F * F);
                float varC = 1.5f * varPix / (F * F);
                float invY = 1f / (2.5f * 2.5f * 2f * varY + 1e-12f);
                float invC = 1f / (3f * 3f * 2f * varC + 1e-12f);
                float acr = 0, acb = 0, ws = 0;
                for (int j = -LR; j <= LR; j++) {
                    int ny = cy + j;
                    if (ny < 0 || ny >= lh) continue;
                    for (int i = -LR; i <= LR; i++) {
                        int nx = cx + i;
                        if (nx < 0 || nx >= lw) continue;
                        int n = ny * lw + nx;
                        float dy = ly[n] - ly[c];
                        float dcr = lcr[n] - lcr[c], dcb = lcb[n] - lcb[c];
                        float wt = (float) Math.exp(-(i * i + j * j) / 4.5) / ((1f + dy * dy * invY) * (1f + (dcr * dcr + dcb * dcb) * invC));
                        acr += wt * lcr[n];
                        acb += wt * lcb[n];
                        ws += wt;
                    }
                }
                fcr[c] = acr / ws;
                fcb[c] = acb / ws;
            }
        });
        // edge-aware upsample back to every Bayer cell, only where colour noise is visible
        IntStream.range(0, qh).parallel().forEach(qy -> {
            float fy = (qy + 0.5f) / F - 0.5f;
            int y0 = (int) Math.floor(fy);
            float ty = fy - y0;
            for (int qx = 0; qx < qw; qx++) {
                float gc = gq[qy * qw + qx];
                float m = Math.max(gc, 0f);
                float varPix = S * m + O;
                float amt = sC * smooth(0.008f, 0.05f, (float) Math.sqrt(varPix) / Math.max(m, 0.002f));
                if (amt <= 0.001f) continue;
                float fx = (qx + 0.5f) / F - 0.5f;
                int x0 = (int) Math.floor(fx);
                float tx = fx - x0;
                float inv = 1f / (2.5f * 2.5f * 2f * (varPix * 0.25f) + 1e-12f);
                float acr = 0, acb = 0, ws = 0;
                for (int j = 0; j < 2; j++) {
                    int cy = Math.max(0, Math.min(lh - 1, y0 + j));
                    float wy = j == 0 ? 1 - ty : ty;
                    for (int i = 0; i < 2; i++) {
                        int cx = Math.max(0, Math.min(lw - 1, x0 + i));
                        float wx = i == 0 ? 1 - tx : tx;
                        int c = cy * lw + cx;
                        float d = ly[c] - gc;
                        float wt = (wx * wy + 1e-4f) / (1f + d * d * inv);
                        acr += wt * fcr[c];
                        acb += wt * fcb[c];
                        ws += wt;
                    }
                }
                float ncr = acr / ws * range, ncb = acb / ws * range;
                int b = qy * 2 * W + qx * 2;
                float gg = ((out[b + off[pg]] & 0xFFFF) + (out[b + off[pg2]] & 0xFFFF)) * 0.5f - bG;
                float r = (out[b + off[pr]] & 0xFFFF) - bR, bl = (out[b + off[pb]] & 0xFFFF) - bB;
                float cr = r - gg, cb = bl - gg;
                out[b + off[pr]] = clamp16(bR + gg + cr + (ncr - cr) * amt);
                out[b + off[pb]] = clamp16(bB + gg + cb + (ncb - cb) * amt);
            }
        });
        return out;
    }

    /** Bayer-cell mean (2x2), black-subtracted and normalised to 0..1. */
    private static float[] guide(short[] raw, int w, int h, float[] black, float range) {
        final int qw = w / 2, qh = h / 2;
        final float[] g = new float[qw * qh];
        final float bsum = black[0] + black[1] + black[2] + black[3];
        IntStream.range(0, qh).parallel().forEach(qy -> {
            int r0 = qy * 2 * w, r1 = r0 + w;
            for (int qx = 0; qx < qw; qx++) {
                int x = qx * 2;
                g[qy * qw + qx] = ((raw[r0 + x] & 0xFFFF) + (raw[r0 + x + 1] & 0xFFFF)
                        + (raw[r1 + x] & 0xFFFF) + (raw[r1 + x + 1] & 0xFFFF) - bsum) / (4f * range);
            }
        });
        return g;
    }

    /**
     * One guided bilateral pass over Bayer cells.
     * @param step     1 = neighbouring cells, 2 = every second cell (wider reach)
     * @param varScale how much of the original noise variance is still in src (1 = untouched)
     */
    private static void bilateral(short[] src, short[] dst, float[] g, int w, int h, int step, float varScale,
                                  float S, float O, float[] g0, float strength) {
        final int qw = w / 2, qh = h / 2;
        final float[] sp = new float[(2 * R + 1) * (2 * R + 1)];
        for (int j = -R; j <= R; j++) {
            for (int i = -R; i <= R; i++) sp[(j + R) * (2 * R + 1) + i + R] = (float) Math.exp(-(i * i + j * j) / (2 * 1.6 * 1.6));
        }
        final float kL = 2.0f;
        IntStream.range(0, qh).parallel().forEach(qy -> {
            int y = qy * 2;
            for (int qx = 0; qx < qw; qx++) {
                int x = qx * 2;
                int i00 = y * w + x;
                float o0 = src[i00] & 0xFFFF, o1 = src[i00 + 1] & 0xFFFF, o2 = src[i00 + w] & 0xFFFF, o3 = src[i00 + w + 1] & 0xFFFF;
                float m = Math.max(g0[qy * qw + qx], 0f);
                float varPix = S * m + O;
                float amt = strength * smooth(0.012f, 0.07f, (float) Math.sqrt(varPix) / Math.max(m, 0.002f));
                if (amt <= 0.001f) {
                    dst[i00] = (short) o0;
                    dst[i00 + 1] = (short) o1;
                    dst[i00 + w] = (short) o2;
                    dst[i00 + w + 1] = (short) o3;
                    continue;
                }
                float gc = g[qy * qw + qx];
                float inv = 1f / (kL * kL * 2f * (varPix * 0.25f * varScale));
                float a0 = 0, a1 = 0, a2 = 0, a3 = 0, ws = 0;
                for (int j = -R; j <= R; j++) {
                    int ny = qy + j * step;
                    if (ny < 0 || ny >= qh) continue;
                    int grow = ny * qw, rrow = ny * 2 * w;
                    for (int i = -R; i <= R; i++) {
                        int nx = qx + i * step;
                        if (nx < 0 || nx >= qw) continue;
                        float d = g[grow + nx] - gc;
                        float xx = d * d * inv;
                        if (xx >= EXP_MAX) continue;
                        float wt = sp[(j + R) * (2 * R + 1) + i + R] * EXP[(int) (xx * EXP_SCALE)];
                        int k = rrow + nx * 2;
                        a0 += wt * (src[k] & 0xFFFF);
                        a1 += wt * (src[k + 1] & 0xFFFF);
                        a2 += wt * (src[k + w] & 0xFFFF);
                        a3 += wt * (src[k + w + 1] & 0xFFFF);
                        ws += wt;
                    }
                }
                float iw = 1f / ws;
                dst[i00] = clamp16(o0 + (a0 * iw - o0) * amt);
                dst[i00 + 1] = clamp16(o1 + (a1 * iw - o1) * amt);
                dst[i00 + w] = clamp16(o2 + (a2 * iw - o2) * amt);
                dst[i00 + w + 1] = clamp16(o3 + (a3 * iw - o3) * amt);
            }
        });
    }

    private static float smooth(float a, float b, float x) {
        float t = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    private static short clamp16(float v) {
        int i = Math.round(v);
        return (short) (i < 0 ? 0 : Math.min(i, 65535));
    }
}
