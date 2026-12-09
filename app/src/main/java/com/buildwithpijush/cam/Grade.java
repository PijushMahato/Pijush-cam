package com.buildwithpijush.cam;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Colour grading: original cinematic looks + basic adjustments, all baked into one 3D LUT.
 * Pure Java (no Android classes) so the same maths runs on photos (CPU), video (GPU) and in tests.
 */
public final class Grade {

    public static final int N = 33;

    // ---------------------------------------------------------------- settings
    public String lookId = "natural";
    public float strength = 1f;     // 0..1 how much of the look
    public float exposure = 0f;     // EV
    public float contrast = 0f;     // -1..1
    public float temperature = 0f;  // -1 (cool) .. 1 (warm)
    public float tint = 0f;         // -1 (green) .. 1 (magenta)
    public float saturation = 0f;   // -1..1
    public boolean logInput = false; // source was shot in PijushLog (FLAT LOG)
    public Lut custom;              // imported .cube when lookId starts with "cube:"

    public Grade copy() {
        Grade g = new Grade();
        g.lookId = lookId;
        g.strength = strength;
        g.exposure = exposure;
        g.contrast = contrast;
        g.temperature = temperature;
        g.tint = tint;
        g.saturation = saturation;
        g.logInput = logInput;
        g.custom = custom;
        return g;
    }

    public boolean isIdentity() {
        return !logInput && "natural".equals(lookId) && exposure == 0f && contrast == 0f
                && temperature == 0f && tint == 0f && saturation == 0f;
    }

    // ---------------------------------------------------------------- looks
    public interface LookFn {
        /** In-place on display-referred sRGB values (0..1). */
        void apply(float[] c);
    }

    public static final class Look {
        public final String id, name;
        final LookFn fn;

        Look(String id, String name, LookFn fn) {
            this.id = id;
            this.name = name;
            this.fn = fn;
        }
    }

    public static final List<Look> LOOKS;

    static {
        List<Look> l = new ArrayList<>();
        l.add(new Look("natural", "Natural", c -> { }));
        l.add(new Look("teal_orange", "Teal & Orange", Grade::tealOrange));
        l.add(new Look("warm_film", "Warm Film", Grade::warmFilm));
        l.add(new Look("desi_vivid", "Desi Vivid", Grade::desiVivid));
        l.add(new Look("golden_hour", "Golden Hour", Grade::goldenHour));
        l.add(new Look("moody_green", "Moody Green", Grade::moodyGreen));
        l.add(new Look("cold_thriller", "Cold Thriller", Grade::coldThriller));
        l.add(new Look("bleach_bypass", "Bleach Bypass", Grade::bleachBypass));
        l.add(new Look("vintage_70s", "Vintage 70s", Grade::vintage70s));
        l.add(new Look("matte_pastel", "Matte Pastel", Grade::mattePastel));
        l.add(new Look("neon_night", "Neon Night", Grade::neonNight));
        l.add(new Look("noir", "Noir B&W", Grade::noir));
        LOOKS = Collections.unmodifiableList(l);
    }

    public static Look findLook(String id) {
        for (Look k : LOOKS) if (k.id.equals(id)) return k;
        return LOOKS.get(0);
    }

    // ---------------------------------------------------------------- building
    /** Bakes the full grade into an N^3 LUT (display-referred in, display-referred out). */
    public Lut build() {
        Look look = lookId.startsWith("cube:") ? null : findLook(lookId);
        float[] d = new float[N * N * N * 3];
        float[] c = new float[3];
        float[] o = new float[3];
        for (int b = 0; b < N; b++) {
            for (int g = 0; g < N; g++) {
                for (int r = 0; r < N; r++) {
                    c[0] = r / (float) (N - 1);
                    c[1] = g / (float) (N - 1);
                    c[2] = b / (float) (N - 1);
                    evalInto(c, look);
                    int i = ((b * N + g) * N + r) * 3;
                    d[i] = clamp01(c[0]);
                    d[i + 1] = clamp01(c[1]);
                    d[i + 2] = clamp01(c[2]);
                }
            }
        }
        return new Lut(N, d);
    }

    private void evalInto(float[] c, Look look) {
        // 1) to linear light
        for (int i = 0; i < 3; i++) c[i] = logInput ? logToLinear(c[i]) : srgbToLinear(c[i]);
        // 2) exposure + white balance (in linear light, like a real camera)
        float ev = (float) Math.pow(2.0, exposure);
        c[0] *= ev * (1f + 0.18f * temperature) * (1f + 0.05f * tint);
        c[1] *= ev * (1f - 0.10f * tint);
        c[2] *= ev * (1f - 0.18f * temperature) * (1f + 0.05f * tint);
        // 3) back to display; log footage gets a soft highlight roll-off instead of a hard clip
        for (int i = 0; i < 3; i++) {
            float v = logInput ? rollOff(c[i]) : c[i];
            c[i] = linearToSrgb(clamp01(v));
        }
        // 4) contrast + saturation
        if (contrast != 0f) {
            float k = 1f + contrast * 0.8f;
            for (int i = 0; i < 3; i++) c[i] = sCurve(c[i], k);
        }
        if (saturation != 0f) sat(c, 1f + saturation);
        // 5) creative look, mixed by strength
        if (strength > 0f) {
            float r0 = c[0], g0 = c[1], b0 = c[2];
            if (look != null) {
                look.fn.apply(c);
            } else if (custom != null) {
                custom.sample(clamp01(c[0]), clamp01(c[1]), clamp01(c[2]), c);
            }
            float s = Math.min(1f, strength);
            c[0] = r0 + (c[0] - r0) * s;
            c[1] = g0 + (c[1] - g0) * s;
            c[2] = b0 + (c[2] - b0) * s;
        }
    }

    // ---------------------------------------------------------------- transfer functions
    /** PijushLog: the FLAT LOG curve the camera records with (y = 0.02 + 0.96 * ln(1+28x)/ln(29)). */
    public static float linearToLog(float x) {
        x = Math.max(0f, x);
        return (float) (0.02 + 0.96 * Math.log(1.0 + 28.0 * x) / Math.log(29.0));
    }

    public static float logToLinear(float y) {
        double t = (y - 0.02) / 0.96 * Math.log(29.0);
        return (float) Math.max(0.0, (Math.exp(t) - 1.0) / 28.0);
    }

    public static float srgbToLinear(float v) {
        return v <= 0.04045f ? v / 12.92f : (float) Math.pow((v + 0.055) / 1.055, 2.4);
    }

    public static float linearToSrgb(float v) {
        return v <= 0.0031308f ? v * 12.92f : (float) (1.055 * Math.pow(v, 1 / 2.4) - 0.055);
    }

    private static float rollOff(float x) {
        final float knee = 0.75f;
        if (x <= knee) return x;
        float r = 1f - knee;
        return knee + r * (1f - (float) Math.exp(-(x - knee) / r));
    }

    // ---------------------------------------------------------------- helpers for looks
    static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    static float luma(float[] c) {
        return 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
    }

    /** Symmetric S-curve around 0.5; k>1 adds contrast, k<1 removes it. */
    static float sCurve(float v, float k) {
        v = clamp01(v);
        return v < 0.5f ? 0.5f * (float) Math.pow(2f * v, k) : 1f - 0.5f * (float) Math.pow(2f * (1f - v), k);
    }

    static void sat(float[] c, float s) {
        float l = luma(c);
        for (int i = 0; i < 3; i++) c[i] = l + (c[i] - l) * s;
    }

    /** Remap black and white points (fade / matte). */
    static void levels(float[] c, float black, float white) {
        for (int i = 0; i < 3; i++) c[i] = black + clamp01(c[i]) * (white - black);
    }

    static void contrast(float[] c, float k) {
        for (int i = 0; i < 3; i++) c[i] = sCurve(c[i], k);
    }

    /** Adds colour to shadows, midtones and highlights separately. */
    static void tone(float[] c, float[] sh, float[] mid, float[] hi) {
        float l = clamp01(luma(c));
        float ws = (1f - l) * (1f - l);
        float wh = l * l;
        float wm = 4f * l * (1f - l);
        for (int i = 0; i < 3; i++) {
            c[i] += (sh != null ? sh[i] * ws : 0f) + (mid != null ? mid[i] * wm : 0f) + (hi != null ? hi[i] * wh : 0f);
        }
    }

    static void rgbToHsv(float[] c, float[] hsv) {
        float r = clamp01(c[0]), g = clamp01(c[1]), b = clamp01(c[2]);
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        float d = max - min;
        float h = 0f;
        if (d > 1e-6f) {
            if (max == r) h = 60f * (((g - b) / d) % 6f);
            else if (max == g) h = 60f * ((b - r) / d + 2f);
            else h = 60f * ((r - g) / d + 4f);
        }
        if (h < 0) h += 360f;
        hsv[0] = h;
        hsv[1] = max <= 1e-6f ? 0f : d / max;
        hsv[2] = max;
    }

    static void hsvToRgb(float[] hsv, float[] c) {
        float h = ((hsv[0] % 360f) + 360f) % 360f, s = clamp01(hsv[1]), v = hsv[2];
        float cc = v * s, x = cc * (1f - Math.abs((h / 60f) % 2f - 1f)), m = v - cc;
        float r, g, b;
        if (h < 60) { r = cc; g = x; b = 0; }
        else if (h < 120) { r = x; g = cc; b = 0; }
        else if (h < 180) { r = 0; g = cc; b = x; }
        else if (h < 240) { r = 0; g = x; b = cc; }
        else if (h < 300) { r = x; g = 0; b = cc; }
        else { r = cc; g = 0; b = x; }
        c[0] = r + m;
        c[1] = g + m;
        c[2] = b + m;
    }

    /** Smooth 0..1 weight for hue inside [from,to] with soft edges. */
    static float hueBand(float h, float from, float to, float soft) {
        float a = smooth(from - soft, from, h), b = 1f - smooth(to, to + soft, h);
        return Math.min(a, b);
    }

    static float smooth(float e0, float e1, float x) {
        float t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3f - 2f * t);
    }

    /** Moves hues toward a target hue and scales saturation, weighted per band. */
    static void hueShift(float[] c, float from, float to, float target, float pull, float satMul) {
        float[] hsv = new float[3];
        rgbToHsv(c, hsv);
        float w = hueBand(hsv[0], from, to, 20f) * smooth(0.02f, 0.15f, hsv[1]);
        if (w <= 0f) return;
        float dh = target - hsv[0];
        hsv[0] += dh * pull * w;
        hsv[1] *= 1f + (satMul - 1f) * w;
        hsvToRgb(hsv, c);
    }

    // ---------------------------------------------------------------- the looks
    static void tealOrange(float[] c) {
        hueShift(c, 75f, 250f, 188f, 0.45f, 1.05f);   // greens / blues -> teal
        hueShift(c, 8f, 50f, 28f, 0.25f, 1.15f);      // skin / warm -> orange
        tone(c, new float[]{-0.05f, 0.012f, 0.06f}, null, new float[]{0.05f, 0.012f, -0.045f});
        contrast(c, 1.12f);
        levels(c, 0.015f, 1f);
    }

    static void warmFilm(float[] c) {
        sat(c, 0.9f);
        tone(c, new float[]{-0.01f, 0.012f, 0.006f}, new float[]{0.03f, 0.012f, -0.03f}, new float[]{0.02f, 0.012f, -0.01f});
        contrast(c, 1.06f);
        levels(c, 0.05f, 0.965f);
    }

    static void desiVivid(float[] c) {
        hueShift(c, 330f, 360f, 352f, 0f, 1.3f);
        hueShift(c, 0f, 55f, 26f, 0.1f, 1.28f);       // reds, oranges, skin
        hueShift(c, 60f, 160f, 110f, 0f, 1.12f);      // greens
        tone(c, null, new float[]{0.02f, 0.008f, -0.012f}, null);
        contrast(c, 1.15f);
    }

    static void goldenHour(float[] c) {
        float l = clamp01(luma(c));
        c[0] *= 1f + 0.07f * l;
        c[1] *= 1f + 0.02f * l;
        c[2] *= 1f - 0.12f * l;
        hueShift(c, 15f, 60f, 36f, 0.15f, 1.15f);
        tone(c, new float[]{0.01f, 0f, -0.01f}, null, new float[]{0.04f, 0.025f, -0.02f});
        contrast(c, 1.05f);
        levels(c, 0.02f, 1f);
    }

    static void moodyGreen(float[] c) {
        sat(c, 0.8f);
        hueShift(c, 70f, 170f, 135f, 0.3f, 0.9f);
        tone(c, new float[]{-0.03f, 0.035f, 0.01f}, new float[]{-0.015f, 0.02f, 0.005f}, new float[]{0.02f, 0.012f, -0.012f});
        contrast(c, 1.1f);
        levels(c, 0.045f, 0.97f);
    }

    static void coldThriller(float[] c) {
        sat(c, 0.72f);
        tone(c, new float[]{-0.04f, 0.005f, 0.06f}, new float[]{-0.02f, 0.005f, 0.035f}, new float[]{-0.02f, 0.012f, 0.025f});
        contrast(c, 1.25f);
    }

    static void bleachBypass(float[] c) {
        float l = luma(c);
        sat(c, 0.45f);
        for (int i = 0; i < 3; i++) {
            float ov = l < 0.5f ? 2f * c[i] * l : 1f - 2f * (1f - c[i]) * (1f - l);
            c[i] = c[i] + (ov - c[i]) * 0.5f;
        }
        tone(c, new float[]{-0.01f, 0f, 0.012f}, null, null);
        contrast(c, 1.15f);
    }

    static void vintage70s(float[] c) {
        sat(c, 0.85f);
        hueShift(c, 180f, 260f, 200f, 0.2f, 0.7f);   // tired blues
        tone(c, new float[]{0.03f, 0f, 0.025f}, new float[]{0.035f, 0.025f, -0.05f}, new float[]{0.02f, 0.02f, -0.03f});
        contrast(c, 1.05f);
        levels(c, 0.08f, 0.92f);
    }

    static void mattePastel(float[] c) {
        sat(c, 0.75f);
        tone(c, null, new float[]{0.015f, 0.006f, -0.004f}, new float[]{0.01f, 0.008f, 0.012f});
        contrast(c, 0.85f);
        levels(c, 0.1f, 0.95f);
    }

    static void neonNight(float[] c) {
        tone(c, new float[]{-0.035f, 0.01f, 0.07f}, null, new float[]{0.055f, -0.02f, 0.045f});
        sat(c, 1.2f);
        contrast(c, 1.2f);
    }

    static void noir(float[] c) {
        float l = clamp01(0.5f * c[0] + 0.4f * c[1] + 0.1f * c[2]);
        l = sCurve(l, 1.45f);
        l = 0.02f + l * 0.98f;
        c[0] = l;
        c[1] = l;
        c[2] = l;
    }

    // ---------------------------------------------------------------- spatial effects (CPU)
    /**
     * CPU twin of the GPU vignette + film grain, for photos. Works on rows [y0, y0+rows) of a w x h
     * image whose pixels start at px[off].
     */
    public static void applySpatial(int[] px, int off, int w, int h, int y0, int rows,
                                    float grain, float vignette, int seed) {
        if (grain <= 0f && vignette <= 0f) return;
        for (int j = 0; j < rows; j++) {
            int y = y0 + j;
            float py = (y + 0.5f) / h * 2f - 1f;
            for (int x = 0; x < w; x++) {
                int i = off + j * w + x;
                int p = px[i];
                float r = ((p >> 16) & 255) / 255f, g = ((p >> 8) & 255) / 255f, b = (p & 255) / 255f;
                if (vignette > 0f) {
                    float vx = ((x + 0.5f) / w * 2f - 1f) * 0.92f;
                    float d = (float) Math.sqrt(vx * vx + py * py);
                    float m = 1f + ((1f - smooth(0.45f, 1.45f, d)) - 1f) * vignette;
                    r *= m;
                    g *= m;
                    b *= m;
                }
                if (grain > 0f) {
                    float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    float k = (hash(x, y, seed) - 0.5f) * grain * 0.12f * (1f - Math.abs(l * 2f - 1f) * 0.7f);
                    r += k;
                    g += k;
                    b += k;
                }
                px[i] = (p & 0xFF000000) | (Lut.to8(r) << 16) | (Lut.to8(g) << 8) | Lut.to8(b);
            }
        }
    }

    static float hash(int x, int y, int seed) {
        int h = x * 374761393 + y * 668265263 + seed * 982451653;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= h >>> 16;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    // ---------------------------------------------------------------- LUT
    public static final class Lut {
        public final int n;
        public final float[] d; // r fastest, then g, then b; RGB triplets 0..1

        public Lut(int n, float[] d) {
            this.n = n;
            this.d = d;
        }

        /** Trilinear sample into out[0..2]. */
        public void sample(float r, float g, float b, float[] out) {
            float fr = r * (n - 1), fg = g * (n - 1), fb = b * (n - 1);
            int r0 = Math.min((int) fr, n - 2), g0 = Math.min((int) fg, n - 2), b0 = Math.min((int) fb, n - 2);
            float tr = fr - r0, tg = fg - g0, tb = fb - b0;
            for (int ch = 0; ch < 3; ch++) {
                float c000 = at(r0, g0, b0, ch), c100 = at(r0 + 1, g0, b0, ch);
                float c010 = at(r0, g0 + 1, b0, ch), c110 = at(r0 + 1, g0 + 1, b0, ch);
                float c001 = at(r0, g0, b0 + 1, ch), c101 = at(r0 + 1, g0, b0 + 1, ch);
                float c011 = at(r0, g0 + 1, b0 + 1, ch), c111 = at(r0 + 1, g0 + 1, b0 + 1, ch);
                float c00 = c000 + (c100 - c000) * tr, c10 = c010 + (c110 - c010) * tr;
                float c01 = c001 + (c101 - c001) * tr, c11 = c011 + (c111 - c011) * tr;
                float c0 = c00 + (c10 - c00) * tg, c1 = c01 + (c11 - c01) * tg;
                out[ch] = c0 + (c1 - c0) * tb;
            }
        }

        private float at(int r, int g, int b, int ch) {
            return d[((b * n + g) * n + r) * 3 + ch];
        }

        /** Applies the LUT to packed ARGB pixels in place. */
        public void applyArgb(int[] px, int off, int len) {
            float[] o = new float[3];
            final float k = 1f / 255f;
            for (int i = off; i < off + len; i++) {
                int p = px[i];
                sample(((p >> 16) & 255) * k, ((p >> 8) & 255) * k, (p & 255) * k, o);
                px[i] = (p & 0xFF000000) | (to8(o[0]) << 16) | (to8(o[1]) << 8) | to8(o[2]);
            }
        }

        static int to8(float v) {
            int i = Math.round(v * 255f);
            return i < 0 ? 0 : (i > 255 ? 255 : i);
        }

        /** 2D atlas for the GPU: width n*n (blue slices side by side), height n (green), RGBA bytes. */
        public byte[] toAtlasRgba() {
            byte[] out = new byte[n * n * n * 4];
            for (int b = 0; b < n; b++) {
                for (int g = 0; g < n; g++) {
                    for (int r = 0; r < n; r++) {
                        int src = ((b * n + g) * n + r) * 3;
                        int x = b * n + r, y = g;
                        int dst = (y * n * n + x) * 4;
                        out[dst] = (byte) to8(d[src]);
                        out[dst + 1] = (byte) to8(d[src + 1]);
                        out[dst + 2] = (byte) to8(d[src + 2]);
                        out[dst + 3] = (byte) 255;
                    }
                }
            }
            return out;
        }

        public String toCube(String title) {
            StringBuilder sb = new StringBuilder(n * n * n * 26 + 128);
            sb.append("TITLE \"").append(title).append("\"\n");
            sb.append("# Made by PijushCam\n");
            sb.append("LUT_3D_SIZE ").append(n).append('\n');
            sb.append("DOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n");
            for (int i = 0; i < n * n * n; i++) {
                sb.append(String.format(Locale.US, "%.6f %.6f %.6f\n", d[i * 3], d[i * 3 + 1], d[i * 3 + 2]));
            }
            return sb.toString();
        }

        /** Parses an Adobe/Resolve .cube 3D LUT. */
        public static Lut parseCube(Reader reader) throws IOException {
            BufferedReader br = new BufferedReader(reader);
            int size = 0;
            float[] min = {0f, 0f, 0f}, max = {1f, 1f, 1f};
            float[] data = null;
            int count = 0;
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] t = line.split("\\s+");
                String key = t[0].toUpperCase(Locale.US);
                if (key.equals("TITLE") || key.equals("LUT_1D_SIZE") || key.equals("LUT_1D_INPUT_RANGE")) {
                    if (key.equals("LUT_1D_SIZE")) throw new IOException("1D LUT supported nahi, 3D .cube chahiye");
                    continue;
                }
                if (key.equals("LUT_3D_SIZE")) {
                    size = Integer.parseInt(t[1]);
                    if (size < 2 || size > 129) throw new IOException("LUT size galat: " + size);
                    data = new float[size * size * size * 3];
                    continue;
                }
                if (key.equals("DOMAIN_MIN") && t.length >= 4) {
                    for (int i = 0; i < 3; i++) min[i] = Float.parseFloat(t[i + 1]);
                    continue;
                }
                if (key.equals("DOMAIN_MAX") && t.length >= 4) {
                    for (int i = 0; i < 3; i++) max[i] = Float.parseFloat(t[i + 1]);
                    continue;
                }
                if (key.equals("LUT_3D_INPUT_RANGE") && t.length >= 3) {
                    float a = Float.parseFloat(t[1]), b = Float.parseFloat(t[2]);
                    min = new float[]{a, a, a};
                    max = new float[]{b, b, b};
                    continue;
                }
                char ch0 = line.charAt(0);
                if ((ch0 >= '0' && ch0 <= '9') || ch0 == '-' || ch0 == '.') {
                    if (data == null) throw new IOException("LUT_3D_SIZE header missing");
                    if (t.length < 3 || count >= size * size * size) continue;
                    // DOMAIN_* describe the input range; output values are used as-is.
                    for (int i = 0; i < 3; i++) data[count * 3 + i] = clamp01(Float.parseFloat(t[i]));
                    count++;
                }
            }
            if (data == null || count != size * size * size) {
                throw new IOException("LUT adhoora hai (" + count + " entries)");
            }
            return new Lut(size, data);
        }
    }
}
