package com.buildwithpijush.cam;

/**
 * Video scopes from a small copy of the graded picture: histogram, luma waveform, RGB parade and
 * vectorscope (with 75% colour targets and the skin-tone line). Pure Java; output is ARGB pixels.
 */
public final class Scopes {

    public static final int HISTOGRAM = 0, WAVEFORM = 1, PARADE = 2, VECTORSCOPE = 3;
    public static final String[] NAMES = {"Histogram", "Waveform", "RGB Parade", "Vectorscope"};

    private Scopes() {
    }

    /** Renders scope `mode` of picture px (w x h ARGB) into out (ow x oh ARGB). */
    public static void render(int mode, int[] px, int w, int h, int[] out, int ow, int oh) {
        java.util.Arrays.fill(out, 0xB0000000);
        switch (mode) {
            case WAVEFORM:
                waveform(px, w, h, out, ow, oh, false);
                break;
            case PARADE:
                waveform(px, w, h, out, ow, oh, true);
                break;
            case VECTORSCOPE:
                vectorscope(px, w, h, out, ow, oh);
                break;
            default:
                histogram(px, w, h, out, ow, oh);
                break;
        }
    }

    private static void histogram(int[] px, int w, int h, int[] out, int ow, int oh) {
        int[][] hist = new int[4][256];
        for (int i = 0; i < w * h; i++) {
            int p = px[i];
            int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
            hist[0][r]++;
            hist[1][g]++;
            hist[2][b]++;
            hist[3][(r * 54 + g * 183 + b * 19) >> 8]++;
        }
        int max = 1;
        for (int c = 0; c < 3; c++) for (int i = 2; i < 254; i++) max = Math.max(max, hist[c][i]);
        float[][] hgt = new float[4][ow];
        for (int c = 0; c < 4; c++) {
            for (int x = 0; x < ow; x++) {
                int b0 = x * 256 / ow, b1 = Math.max(b0 + 1, (x + 1) * 256 / ow);
                int s = 0;
                for (int b = b0; b < b1; b++) s = Math.max(s, hist[c][b]);
                hgt[c][x] = Math.min(1f, (float) Math.sqrt(s / (float) max));
            }
        }
        grid(out, ow, oh, false);
        for (int x = 0; x < ow; x++) {
            int hr = (int) (hgt[0][x] * (oh - 2)), hg = (int) (hgt[1][x] * (oh - 2)), hb = (int) (hgt[2][x] * (oh - 2));
            for (int y = 0; y < oh; y++) {
                int fromBottom = oh - 1 - y;
                int r = fromBottom < hr ? 200 : 0, g = fromBottom < hg ? 200 : 0, b = fromBottom < hb ? 220 : 0;
                if (r + g + b > 0) out[y * ow + x] = 0xE0000000 | (r << 16) | (g << 8) | b;
            }
            int ly = oh - 1 - (int) (hgt[3][x] * (oh - 2));
            if (ly >= 0 && ly < oh) out[ly * ow + x] = 0xFFFFFFFF;
        }
        // clipping marks
        if (hist[3][255] > w * h / 200) for (int y = 0; y < oh; y++) out[y * ow + ow - 1] = 0xFFFF4040;
        if (hist[3][0] > w * h / 200) for (int y = 0; y < oh; y++) out[y * ow] = 0xFF4080FF;
    }

    private static void waveform(int[] px, int w, int h, int[] out, int ow, int oh, boolean parade) {
        int lanes = parade ? 3 : 1;
        int laneW = ow / lanes;
        float[][] acc = new float[lanes][laneW * oh];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = px[y * w + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                int col = x * laneW / w;
                if (parade) {
                    acc[0][(oh - 1 - r * (oh - 1) / 255) * laneW + col]++;
                    acc[1][(oh - 1 - g * (oh - 1) / 255) * laneW + col]++;
                    acc[2][(oh - 1 - b * (oh - 1) / 255) * laneW + col]++;
                } else {
                    int l = (r * 54 + g * 183 + b * 19) >> 8;
                    acc[0][(oh - 1 - l * (oh - 1) / 255) * laneW + col]++;
                }
            }
        }
        grid(out, ow, oh, true);
        float expected = (float) w * h / (laneW * oh) * lanes;
        float k = 1.8f / Math.max(0.05f, expected);
        int[][] tint = parade ? new int[][]{{255, 70, 70}, {70, 255, 90}, {80, 140, 255}} : new int[][]{{140, 255, 140}};
        for (int ln = 0; ln < lanes; ln++) {
            for (int y = 0; y < oh; y++) {
                for (int x = 0; x < laneW; x++) {
                    float v = acc[ln][y * laneW + x];
                    if (v <= 0) continue;
                    float a = 1f - (float) Math.exp(-v * k);
                    int o = y * ow + ln * laneW + x;
                    out[o] = blend(out[o], tint[ln], a);
                }
            }
            if (parade && ln > 0) for (int y = 0; y < oh; y++) out[y * ow + ln * laneW] = 0x80FFFFFF;
        }
    }

    private static void vectorscope(int[] px, int w, int h, int[] out, int ow, int oh) {
        int size = Math.min(ow, oh);
        float cx = ow / 2f, cy = oh / 2f, rad = size * 0.47f;
        float[] acc = new float[ow * oh];
        float[] cr = new float[ow * oh], cg = new float[ow * oh], cb = new float[ow * oh];
        for (int i = 0; i < w * h; i++) {
            int p = px[i];
            float r = ((p >> 16) & 255) / 255f, g = ((p >> 8) & 255) / 255f, b = (p & 255) / 255f;
            float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            float u = (b - y) / 1.8556f, v = (r - y) / 1.5748f;   // Cb, Cr in -0.5..0.5
            int x = (int) (cx + u * 2f * rad), yy = (int) (cy - v * 2f * rad);
            if (x < 0 || yy < 0 || x >= ow || yy >= oh) continue;
            int o = yy * ow + x;
            acc[o]++;
            cr[o] += r;
            cg[o] += g;
            cb[o] += b;
        }
        // graticule: outer circle, 75% colour targets, skin-tone line
        for (int a = 0; a < 720; a++) {
            double t = Math.PI * a / 360;
            int x = (int) (cx + Math.cos(t) * rad), y = (int) (cy + Math.sin(t) * rad);
            if (x >= 0 && y >= 0 && x < ow && y < oh) out[y * ow + x] = 0x60FFFFFF;
        }
        for (int i = (int) (cx - rad); i <= cx + rad; i++) if (i >= 0 && i < ow) out[(int) cy * ow + i] = 0x30FFFFFF;
        for (int j = (int) (cy - rad); j <= cy + rad; j++) if (j >= 0 && j < oh) out[j * ow + (int) cx] = 0x30FFFFFF;
        float[][] targets = {{0.75f, 0, 0}, {0, 0.75f, 0}, {0, 0, 0.75f}, {0, 0.75f, 0.75f}, {0.75f, 0, 0.75f}, {0.75f, 0.75f, 0}};
        for (float[] t : targets) {
            float y = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2];
            float u = (t[2] - y) / 1.8556f, v = (t[0] - y) / 1.5748f;
            int x = (int) (cx + u * 2f * rad), yy = (int) (cy - v * 2f * rad);
            for (int d = -3; d <= 3; d++) {
                set(out, ow, oh, x + d, yy - 3, 0xA0FFFFFF);
                set(out, ow, oh, x + d, yy + 3, 0xA0FFFFFF);
                set(out, ow, oh, x - 3, yy + d, 0xA0FFFFFF);
                set(out, ow, oh, x + 3, yy + d, 0xA0FFFFFF);
            }
        }
        // skin tone line (about 123 degrees from +Cb)
        double sk = Math.toRadians(123);
        for (int s = 0; s < (int) rad; s++) {
            set(out, ow, oh, (int) (cx + Math.cos(sk) * s), (int) (cy - Math.sin(sk) * s), 0x90FFC080);
        }
        float expected = (float) w * h / (size * size * 0.3f);
        float k = 2.5f / Math.max(0.05f, expected);
        for (int o = 0; o < acc.length; o++) {
            float v = acc[o];
            if (v <= 0) continue;
            float a = 1f - (float) Math.exp(-v * k);
            int r = (int) Math.min(255, 70 + 185 * cr[o] / v), g = (int) Math.min(255, 70 + 185 * cg[o] / v),
                    b = (int) Math.min(255, 70 + 185 * cb[o] / v);
            out[o] = blend(out[o], new int[]{r, g, b}, a);
        }
    }

    private static void grid(int[] out, int ow, int oh, boolean levels) {
        for (int k = 0; k <= 4; k++) {
            int y = Math.min(oh - 1, k * (oh - 1) / 4);
            for (int x = 0; x < ow; x++) out[y * ow + x] = levels ? 0x40FFFFFF : 0x25FFFFFF;
        }
    }

    private static void set(int[] out, int ow, int oh, int x, int y, int c) {
        if (x >= 0 && y >= 0 && x < ow && y < oh) out[y * ow + x] = c;
    }

    private static int blend(int base, int[] rgb, float a) {
        int br = (base >> 16) & 255, bg = (base >> 8) & 255, bb = base & 255;
        int r = (int) (br + (rgb[0] - br) * a), g = (int) (bg + (rgb[1] - bg) * a), b = (int) (bb + (rgb[2] - bb) * a);
        int alpha = Math.max((base >>> 24) & 255, (int) (160 + 95 * a));
        return (alpha << 24) | (r << 16) | (g << 8) | b;
    }
}
