package com.buildwithpijush.cam;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Every editor setting for a photo or a video, plus the colour science that bakes all the global
 * colour work (input LOG transform, white balance, exposure, tone, curves, HSL, colour grading,
 * lift/gamma/gain, look) into one 3D LUT. Local work (shadows/highlights, clarity, dehaze, detail,
 * vignette, grain) is done per pixel on the GPU by {@link DevelopRenderer}.
 * Pure Java (no Android classes) so it runs in tests too.
 */
public final class Develop {

    // ---------------------------------------------------------------- input profiles
    public static final int IN_SRGB = 0, IN_PLOG = 1, IN_SLOG3 = 2, IN_VLOG = 3, IN_LOGC3 = 4;
    public static final String[] IN_NAMES = {"Rec.709 / normal", "PijushCam LOG", "Sony S-Log3", "Panasonic V-Log", "ARRI LogC3"};
    public static final int TM_STANDARD = 0, TM_FILMIC = 1;
    public static final String[] TM_NAMES = {"Standard", "Filmic (cinema)"};

    /** HSL mixer bands (hue centres in degrees). */
    public static final String[] BANDS = {"Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta"};
    public static final float[] BAND_HUE = {0, 30, 60, 120, 180, 240, 270, 300};
    public static final int[] BAND_COLOR = {0xFFE53935, 0xFFFB8C00, 0xFFFDD835, 0xFF43A047, 0xFF00ACC1, 0xFF1E88E5, 0xFF8E24AA, 0xFFD81B60};

    public static final int W_SHADOWS = 0, W_MIDTONES = 1, W_HIGHLIGHTS = 2, W_GLOBAL = 3;
    public static final int P_LIFT = 0, P_GAMMA = 1, P_GAIN = 2, P_OFFSET = 3;
    public static final int C_MASTER = 0, C_RED = 1, C_GREEN = 2, C_BLUE = 3;

    // ---------------------------------------------------------------- settings
    public int input = IN_SRGB;
    public int toneMap = TM_STANDARD;
    public boolean raw;                 // developed from a DNG (input is PijushLog then)

    // light
    public float exposure, contrast, highlights, shadows, whites, blacks;
    // colour
    public float temp, tint, vibrance, saturation;
    // mixer
    public float[] hue = new float[8], sat = new float[8], lum = new float[8];
    // colour grading wheels: {hue degrees, saturation 0..1, luminance -1..1}
    public float[][] wheels = new float[4][3];
    public float blending = 0.5f, balance = 0f;
    // primaries: lift / gamma / gain / offset: {hue degrees, colour amount 0..1, master -1..1}
    public float[][] prim = new float[4][3];
    // tone curves (x,y pairs, x increasing, 0..1)
    public float[][] curves = {ident(), ident(), ident(), ident()};
    // look
    public String lookId = "natural";
    public float lookStrength = 1f;
    public transient Grade.Lut custom;   // loaded .cube when lookId starts with "cube:"
    // effects (GPU, local)
    public float texture, clarity, dehaze, fade;
    public float vignette, vigMidpoint = 0.5f, vigFeather = 0.5f;
    public float grain, grainSize = 0.35f;
    // detail (GPU)
    public float sharpen, sharpenMask = 0.3f, nrLuma, nrColor;
    // geometry
    public int rot90;                    // 0..3, clockwise quarter turns
    public boolean flipH, flipV;
    public float straighten;             // degrees, + = clockwise
    public float cropL = 0f, cropT = 0f, cropR = 1f, cropB = 1f; // normalised, in the straightened frame
    public int aspect = 0;               // index into Geometry.ASPECTS (0 = free)
    // video
    public long trimStartUs = 0, trimEndUs = -1;
    public float speed = 1f, volume = 1f;
    public boolean mute;
    public float fadeIn, fadeOut;        // seconds

    static float[] ident() {
        return new float[]{0f, 0f, 1f, 1f};
    }

    public Develop copy() {
        Develop d = new Develop();
        d.input = input;
        d.toneMap = toneMap;
        d.raw = raw;
        d.exposure = exposure;
        d.contrast = contrast;
        d.highlights = highlights;
        d.shadows = shadows;
        d.whites = whites;
        d.blacks = blacks;
        d.temp = temp;
        d.tint = tint;
        d.vibrance = vibrance;
        d.saturation = saturation;
        d.hue = hue.clone();
        d.sat = sat.clone();
        d.lum = lum.clone();
        for (int i = 0; i < 4; i++) {
            d.wheels[i] = wheels[i].clone();
            d.prim[i] = prim[i].clone();
            d.curves[i] = curves[i].clone();
        }
        d.blending = blending;
        d.balance = balance;
        d.lookId = lookId;
        d.lookStrength = lookStrength;
        d.custom = custom;
        d.texture = texture;
        d.clarity = clarity;
        d.dehaze = dehaze;
        d.fade = fade;
        d.vignette = vignette;
        d.vigMidpoint = vigMidpoint;
        d.vigFeather = vigFeather;
        d.grain = grain;
        d.grainSize = grainSize;
        d.sharpen = sharpen;
        d.sharpenMask = sharpenMask;
        d.nrLuma = nrLuma;
        d.nrColor = nrColor;
        d.rot90 = rot90;
        d.flipH = flipH;
        d.flipV = flipV;
        d.straighten = straighten;
        d.cropL = cropL;
        d.cropT = cropT;
        d.cropR = cropR;
        d.cropB = cropB;
        d.aspect = aspect;
        d.trimStartUs = trimStartUs;
        d.trimEndUs = trimEndUs;
        d.speed = speed;
        d.volume = volume;
        d.mute = mute;
        d.fadeIn = fadeIn;
        d.fadeOut = fadeOut;
        return d;
    }

    /** Everything that goes into the LUT (so the LUT is only rebuilt when one of these changes). */
    public String globalKey() {
        StringBuilder s = new StringBuilder(256);
        s.append(input).append('|').append(toneMap).append('|').append(exposure).append('|').append(contrast).append('|')
                .append(whites).append('|').append(blacks).append('|').append(temp).append('|').append(tint).append('|')
                .append(vibrance).append('|').append(saturation).append('|').append(fade).append('|')
                .append(Arrays.toString(hue)).append(Arrays.toString(sat)).append(Arrays.toString(lum))
                .append(Arrays.deepToString(wheels)).append(blending).append('|').append(balance)
                .append(Arrays.deepToString(prim)).append(Arrays.deepToString(curves))
                .append(lookId).append('|').append(lookStrength).append('|').append(System.identityHashCode(custom));
        return s.toString();
    }

    public boolean isGlobalIdentity() {
        return input == IN_SRGB && toneMap == TM_STANDARD && exposure == 0 && contrast == 0 && whites == 0 && blacks == 0 && temp == 0
                && tint == 0 && vibrance == 0 && saturation == 0 && fade == 0 && allZero(hue) && allZero(sat)
                && allZero(lum) && wheelsZero(wheels) && wheelsZero(prim) && curvesIdentity()
                && ("natural".equals(lookId) || lookStrength <= 0f);
    }

    /** Local tone work that needs the blurred brightness map. */
    public boolean needsBase() {
        return shadows != 0 || highlights != 0 || clarity != 0 || dehaze != 0;
    }

    public boolean geometryIdentity() {
        return rot90 == 0 && !flipH && !flipV && straighten == 0 && cropL == 0 && cropT == 0 && cropR == 1 && cropB == 1;
    }

    private static boolean allZero(float[] a) {
        for (float v : a) if (v != 0f) return false;
        return true;
    }

    private static boolean wheelsZero(float[][] w) {
        for (float[] x : w) if (x[1] != 0f || x[2] != 0f) return false;
        return true;
    }

    private boolean curvesIdentity() {
        for (float[] c : curves) {
            if (c.length != 4 || c[0] != 0 || c[1] != 0 || c[2] != 1 || c[3] != 1) return false;
        }
        return true;
    }

    // ================================================================ LUT baking
    /** Bakes the global colour pipeline into an n^3 LUT (input as the source is encoded, output display sRGB). */
    public Grade.Lut bake(int n) {
        final Prepared pr = new Prepared(this);
        final float[] d = new float[n * n * n * 3];
        final float inv = 1f / (n - 1);
        IntStream.range(0, n).parallel().forEach(b -> {
            float[] c = new float[3];
            float[] t = new float[3];
            for (int g = 0; g < n; g++) {
                for (int r = 0; r < n; r++) {
                    c[0] = r * inv;
                    c[1] = g * inv;
                    c[2] = b * inv;
                    pr.eval(c, t);
                    int i = ((b * n + g) * n + r) * 3;
                    d[i] = clamp01(c[0]);
                    d[i + 1] = clamp01(c[1]);
                    d[i + 2] = clamp01(c[2]);
                }
            }
        });
        return new Grade.Lut(n, d);
    }

    /** Applies the global pipeline to one colour (for tests / CPU paths). */
    public void evalColor(float[] c) {
        new Prepared(this).eval(c, new float[3]);
    }

    /** Pre-computed matrices and 1D tables for fast evaluation. */
    static final class Prepared {
        final int input, toneMap;
        final float[] m = new float[9];      // gamut + white balance, linear 709
        final float expo;
        final float knee;
        final float[][] tone = new float[3][];  // per-channel display-space function tables
        static final int TN = 2048;
        final float vib, satK;
        final boolean hsl;
        final float[] hue, sat, lum;
        final float[][] wheelVec = new float[4][3];
        final float[] wheelLum = new float[4];
        final boolean grading;
        final float gradeP, gradeK;
        final Grade.Look look;
        final Grade.Lut custom;
        final float lookStrength;

        Prepared(Develop d) {
            input = d.input;
            toneMap = d.toneMap;
            float[] gm = gamutTo709(d.input);
            float[] wb = whiteBalance(d.temp, d.tint);
            mul3(wb, gm, m);
            expo = (float) Math.pow(2.0, d.exposure);
            float evUp = Math.max(0f, d.exposure);
            knee = 1f - 0.3f * (1f - (float) Math.pow(2.0, -evUp));
            // per channel display tone tables: blacks, whites, contrast, fade, primaries, curves
            Curve master = new Curve(d.curves[C_MASTER]);
            Curve[] ch = {new Curve(d.curves[C_RED]), new Curve(d.curves[C_GREEN]), new Curve(d.curves[C_BLUE])};
            float[][] pv = new float[4][3];  // primaries as RGB per control
            for (int k = 0; k < 4; k++) {
                float[] v = hueVector(d.prim[k][0]);
                for (int c = 0; c < 3; c++) pv[k][c] = d.prim[k][2] + v[c] * d.prim[k][1];
            }
            for (int c = 0; c < 3; c++) {
                float[] t = new float[TN + 1];
                float lift = 0.25f * pv[P_LIFT][c];
                float gamma = Math.max(0.2f, 1f + 0.6f * pv[P_GAMMA][c]);
                float gain = Math.max(0f, 1f + 0.5f * pv[P_GAIN][c]);
                float offset = 0.1f * pv[P_OFFSET][c];
                for (int i = 0; i <= TN; i++) {
                    float v = i / (float) TN;
                    v += 0.12f * d.blacks * pow6(1f - v);
                    v += 0.15f * d.whites * pow6(v);
                    v = clamp01(v);
                    if (d.contrast != 0f) v = contrastCurve(v, 1f + 0.9f * d.contrast);
                    if (d.fade != 0f) v += ((0.08f + 0.86f * v) - v) * d.fade;
                    v = gain * (v + lift * (1f - v));
                    v = (float) Math.pow(Math.max(0f, v), 1.0 / gamma) + offset;
                    v = master.eval(clamp01(v));
                    v = ch[c].eval(clamp01(v));
                    t[i] = v;
                }
                tone[c] = t;
            }
            vib = d.vibrance;
            satK = d.saturation;
            hsl = !allZero(d.hue) || !allZero(d.sat) || !allZero(d.lum);
            hue = d.hue.clone();
            sat = d.sat.clone();
            lum = d.lum.clone();
            boolean gr = false;
            for (int k = 0; k < 4; k++) {
                float[] v = hueVector(d.wheels[k][0]);
                for (int c = 0; c < 3; c++) wheelVec[k][c] = v[c] * d.wheels[k][1] * 0.30f;
                wheelLum[k] = d.wheels[k][2] * 0.20f;
                if (d.wheels[k][1] != 0f || d.wheels[k][2] != 0f) gr = true;
            }
            grading = gr;
            gradeP = 0.5f - 0.3f * d.balance;
            gradeK = 1f / (0.4f + 1.2f * Math.max(0f, Math.min(1f, d.blending)));
            if (d.lookId.startsWith("cube:")) {
                look = null;
                custom = d.custom;
            } else {
                look = "natural".equals(d.lookId) ? null : Grade.findLook(d.lookId);
                custom = null;
            }
            lookStrength = Math.max(0f, Math.min(1f, d.lookStrength));
        }

        void eval(float[] c, float[] t) {
            // 1) source encoding -> scene-linear (camera gamut)
            for (int i = 0; i < 3; i++) t[i] = decode(input, c[i]);
            // 2) gamut -> Rec.709, white balance, exposure
            float r = (m[0] * t[0] + m[1] * t[1] + m[2] * t[2]) * expo;
            float g = (m[3] * t[0] + m[4] * t[1] + m[5] * t[2]) * expo;
            float b = (m[6] * t[0] + m[7] * t[1] + m[8] * t[2]) * expo;
            // out-of-gamut (negative) colours: desaturate toward their luminance until they fit
            float mn = Math.min(r, Math.min(g, b));
            if (mn < 0f) {
                float y = Math.max(0f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                float k = y / (y - mn);
                r = y + (r - y) * k;
                g = y + (g - y) * k;
                b = y + (b - y) * k;
            }
            // 3) display transform
            c[0] = Grade.linearToSrgb(toneMapFn(r));
            c[1] = Grade.linearToSrgb(toneMapFn(g));
            c[2] = Grade.linearToSrgb(toneMapFn(b));
            // 4) per-channel tone: blacks/whites/contrast/fade/primaries/curves
            for (int i = 0; i < 3; i++) c[i] = table(tone[i], c[i]);
            // 5) saturation / vibrance
            if (vib != 0f || satK != 0f) {
                float y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                float mx = Math.max(c[0], Math.max(c[1], c[2])), mn2 = Math.min(c[0], Math.min(c[1], c[2]));
                float s = mx > 1e-5f ? (mx - mn2) / mx : 0f;
                float v = vib * (float) Math.pow(1f - Math.min(1f, s), 1.5);
                if (vib > 0f) {
                    float h = hueOf(c[0], c[1], c[2], mx, mn2);
                    float skin = bump(h, 10f, 50f, 15f);   // protect skin tones like Lightroom vibrance
                    v *= 1f - 0.6f * skin;
                }
                float k = Math.max(0f, 1f + satK + v);
                for (int i = 0; i < 3; i++) c[i] = y + (c[i] - y) * k;
            }
            // 6) HSL mixer
            if (hsl) mixer(c);
            // 7) colour grading wheels
            if (grading) {
                float y = clamp01(0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]);
                float tt = clamp01((y - gradeP) * gradeK + 0.5f);
                float ws = (1 - tt) * (1 - tt), wh = tt * tt, wm = 2 * tt * (1 - tt);
                float[] w = {ws, wm, wh, 1f};
                for (int k = 0; k < 4; k++) {
                    for (int i = 0; i < 3; i++) c[i] += (wheelVec[k][i] + wheelLum[k]) * w[k];
                }
            }
            // 8) creative look
            if (lookStrength > 0f && (look != null || custom != null)) {
                float r0 = c[0], g0 = c[1], b0 = c[2];
                for (int i = 0; i < 3; i++) c[i] = clamp01(c[i]);
                if (look != null) look.fn.apply(c);
                else custom.sample(c[0], c[1], c[2], c);
                c[0] = r0 + (c[0] - r0) * lookStrength;
                c[1] = g0 + (c[1] - g0) * lookStrength;
                c[2] = b0 + (c[2] - b0) * lookStrength;
            }
        }

        private float toneMapFn(float x) {
            if (toneMap == TM_FILMIC) {
                float v = x * 0.8f;
                return clamp01(v * (2.51f * v + 0.03f) / (v * (2.43f * v + 0.59f) + 0.14f));
            }
            float k = input == IN_SRGB ? knee : Math.min(knee, 0.75f);
            if (x <= k) return x;
            if (k >= 0.9999f) return 1f;
            float r = 1f - k;
            return k + r * (1f - (float) Math.exp(-(x - k) / r));
        }

        private void mixer(float[] c) {
            float r = clamp01(c[0]), g = clamp01(c[1]), b = clamp01(c[2]);
            float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
            float v = mx, s = mx > 1e-5f ? (mx - mn) / mx : 0f;
            if (s < 1e-4f) return;
            float h = hueOf(r, g, b, mx, mn);
            // the two neighbouring bands, linear blend between their centres
            int i0 = 7;
            for (int i = 0; i < 8; i++) if (h >= BAND_HUE[i]) i0 = i;
            int i1 = (i0 + 1) % 8;
            float c0 = BAND_HUE[i0], c1 = i1 == 0 ? 360f : BAND_HUE[i1];
            float hh = h < c0 ? h + 360f : h;
            float tt = (hh - c0) / (c1 - c0);
            float dh = (hue[i0] * (1 - tt) + hue[i1] * tt) * 30f;
            float ds = sat[i0] * (1 - tt) + sat[i1] * tt;
            float dl = lum[i0] * (1 - tt) + lum[i1] * tt;
            h = (h + dh + 360f) % 360f;
            s = clamp01(s * (1f + ds));
            v = v * (1f + 0.6f * dl * s);
            hsv(h, s, v, c);
        }
    }

    // ---------------------------------------------------------------- transfer functions
    static float decode(int input, float y) {
        switch (input) {
            case IN_PLOG:
                return Grade.logToLinear(y);
            case IN_SLOG3:
                if (y >= 171.2102946929 / 1023.0) {
                    return (float) (Math.pow(10.0, (y * 1023.0 - 420.0) / 261.5) * (0.18 + 0.01) - 0.01);
                }
                return (float) ((y * 1023.0 - 95.0) * 0.01125 / (171.2102946929 - 95.0));
            case IN_VLOG:
                if (y < 0.181) return (float) ((y - 0.125) / 5.6);
                return (float) (Math.pow(10.0, (y - 0.598206) / 0.241514) - 0.00873);
            case IN_LOGC3:
                if (y > 5.367655 * 0.010591 + 0.092809) {
                    return (float) ((Math.pow(10.0, (y - 0.385537) / 0.247190) - 0.052272) / 5.555556);
                }
                return (float) ((y - 0.092809) / 5.367655);
            default:
                return Grade.srgbToLinear(y);
        }
    }

    // ---------------------------------------------------------------- gamuts (from primaries)
    private static final double[][] PRIMS = {
            {0.64, 0.33, 0.30, 0.60, 0.15, 0.06},            // Rec.709 / sRGB
            {0.766, 0.275, 0.225, 0.800, 0.089, -0.087},     // S-Gamut3.Cine
            {0.730, 0.280, 0.165, 0.840, 0.100, -0.030},     // V-Gamut
            {0.6840, 0.3130, 0.2210, 0.8480, 0.0861, -0.1020}, // ARRI Wide Gamut 3
            {0.708, 0.292, 0.170, 0.797, 0.131, 0.046},      // Rec.2020
    };
    static final double WX = 0.3127, WY = 0.3290;

    /** RGB -> XYZ for the given primaries and a D65 white. */
    static double[] rgbToXyz(double[] p) {
        double[] mm = {
                p[0] / p[1], p[2] / p[3], p[4] / p[5],
                1, 1, 1,
                (1 - p[0] - p[1]) / p[1], (1 - p[2] - p[3]) / p[3], (1 - p[4] - p[5]) / p[5]};
        double[] w = {WX / WY, 1, (1 - WX - WY) / WY};
        double[] inv = inv3(mm);
        double[] s = {inv[0] * w[0] + inv[1] * w[1] + inv[2] * w[2],
                inv[3] * w[0] + inv[4] * w[1] + inv[5] * w[2],
                inv[6] * w[0] + inv[7] * w[1] + inv[8] * w[2]};
        return new double[]{mm[0] * s[0], mm[1] * s[1], mm[2] * s[2],
                mm[3] * s[0], mm[4] * s[1], mm[5] * s[2],
                mm[6] * s[0], mm[7] * s[1], mm[8] * s[2]};
    }

    /** Matrix taking linear RGB in gamut index g (0=709, 1=SG3C, 2=V, 3=AWG3, 4=2020) to linear Rec.709. */
    static double[] toRec709(int g) {
        return mul3d(inv3(rgbToXyz(PRIMS[0])), rgbToXyz(PRIMS[g]));
    }

    static float[] gamutTo709(int input) {
        int g;
        switch (input) {
            case IN_SLOG3:
                g = 1;
                break;
            case IN_VLOG:
                g = 2;
                break;
            case IN_LOGC3:
                g = 3;
                break;
            default:
                return new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        double[] m = toRec709(g);
        float[] f = new float[9];
        for (int i = 0; i < 9; i++) f[i] = (float) m[i];
        return f;
    }

    // ---------------------------------------------------------------- white balance (Bradford)
    private static final double[] BRADFORD = {0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296};

    /** Kim et al. Planckian locus approximation, 1667 K .. 25000 K. */
    static double[] cctToXy(double t) {
        t = Math.max(1667, Math.min(25000, t));
        double x;
        if (t <= 4000) x = -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910;
        else x = -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390;
        double y;
        if (t <= 2222) y = -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683;
        else if (t <= 4000) y = -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867;
        else y = 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483;
        return new double[]{x, y};
    }

    /** Linear-709 matrix that makes the picture warmer (temp > 0) / more magenta (tint > 0). */
    static float[] whiteBalance(float temp, float tint) {
        if (temp == 0f && tint == 0f) return new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        double[] w0 = cctToXy(6500);
        double[] w1 = cctToXy(6500 * Math.pow(2.0, -0.75 * temp));
        w1[1] -= 0.025 * tint;
        double[] l0 = lms(w0), l1 = lms(w1);
        double[] d = {l1[0] / l0[0], 0, 0, 0, l1[1] / l0[1], 0, 0, 0, l1[2] / l0[2]};
        double[] adapt = mul3d(inv3(BRADFORD), mul3d(d, BRADFORD));
        double[] toXyz = rgbToXyz(PRIMS[0]);
        double[] m = mul3d(inv3(toXyz), mul3d(adapt, toXyz));
        float[] f = new float[9];
        for (int i = 0; i < 9; i++) f[i] = (float) m[i];
        return f;
    }

    private static double[] lms(double[] xy) {
        double X = xy[0] / xy[1], Y = 1, Z = (1 - xy[0] - xy[1]) / xy[1];
        return new double[]{BRADFORD[0] * X + BRADFORD[1] * Y + BRADFORD[2] * Z,
                BRADFORD[3] * X + BRADFORD[4] * Y + BRADFORD[5] * Z,
                BRADFORD[6] * X + BRADFORD[7] * Y + BRADFORD[8] * Z};
    }

    // ---------------------------------------------------------------- tone helpers
    static float contrastCurve(float v, float k) {
        final float p = 0.42f;
        if (v < p) return p * (float) Math.pow(v / p, k);
        return 1f - (1f - p) * (float) Math.pow((1f - v) / (1f - p), k);
    }

    private static float pow6(float v) {
        float v2 = v * v;
        return v2 * v2 * v2;
    }

    static float table(float[] t, float v) {
        if (v <= 0f) return t[0] + (t[1] - t[0]) * v * Prepared.TN;   // gentle extrapolation below 0
        if (v >= 1f) return t[Prepared.TN] + (t[Prepared.TN] - t[Prepared.TN - 1]) * (v - 1f) * Prepared.TN;
        float f = v * Prepared.TN;
        int i = (int) f;
        float a = f - i;
        return t[i] + (t[i + 1] - t[i]) * a;
    }

    /** Monotone cubic (Fritsch-Carlson) through the curve points. */
    static final class Curve {
        final float[] x, y, m;
        final boolean identity;

        Curve(float[] pts) {
            int n = pts.length / 2;
            x = new float[n];
            y = new float[n];
            for (int i = 0; i < n; i++) {
                x[i] = pts[i * 2];
                y[i] = pts[i * 2 + 1];
            }
            identity = n == 2 && x[0] == 0 && y[0] == 0 && x[1] == 1 && y[1] == 1;
            m = new float[n];
            if (n < 2) return;
            float[] d = new float[n - 1];
            for (int i = 0; i < n - 1; i++) d[i] = (y[i + 1] - y[i]) / Math.max(1e-6f, x[i + 1] - x[i]);
            m[0] = d[0];
            m[n - 1] = d[n - 2];
            for (int i = 1; i < n - 1; i++) m[i] = d[i - 1] * d[i] <= 0 ? 0 : (d[i - 1] + d[i]) / 2f;
            for (int i = 0; i < n - 1; i++) {
                if (d[i] == 0) {
                    m[i] = 0;
                    m[i + 1] = 0;
                    continue;
                }
                float a = m[i] / d[i], b = m[i + 1] / d[i];
                float s = a * a + b * b;
                if (s > 9f) {
                    float t = 3f / (float) Math.sqrt(s);
                    m[i] = t * a * d[i];
                    m[i + 1] = t * b * d[i];
                }
            }
        }

        float eval(float v) {
            if (identity) return v;
            int n = x.length;
            if (n == 1) return y[0];
            if (v <= x[0]) return y[0];
            if (v >= x[n - 1]) return y[n - 1];
            int i = 0;
            while (i < n - 2 && v > x[i + 1]) i++;
            float h = x[i + 1] - x[i];
            float t = (v - x[i]) / h;
            float t2 = t * t, t3 = t2 * t;
            return (2 * t3 - 3 * t2 + 1) * y[i] + (t3 - 2 * t2 + t) * h * m[i]
                    + (-2 * t3 + 3 * t2) * y[i + 1] + (t3 - t2) * h * m[i + 1];
        }
    }

    /** Evaluates curve c (C_MASTER..C_BLUE) at v, for drawing in the UI. */
    public float curveAt(int c, float v) {
        return new Curve(curves[c]).eval(v);
    }

    // ---------------------------------------------------------------- colour helpers
    static float hueOf(float r, float g, float b, float mx, float mn) {
        float d = mx - mn;
        if (d <= 1e-6f) return 0f;
        float h;
        if (mx == r) h = ((g - b) / d) % 6f;
        else if (mx == g) h = (b - r) / d + 2f;
        else h = (r - g) / d + 4f;
        h *= 60f;
        return h < 0 ? h + 360f : h;
    }

    static void hsv(float h, float s, float v, float[] out) {
        float c = v * s;
        float hp = (h % 360f) / 60f;
        float x = c * (1 - Math.abs(hp % 2f - 1));
        float r, g, b;
        if (hp < 1) { r = c; g = x; b = 0; }
        else if (hp < 2) { r = x; g = c; b = 0; }
        else if (hp < 3) { r = 0; g = c; b = x; }
        else if (hp < 4) { r = 0; g = x; b = c; }
        else if (hp < 5) { r = x; g = 0; b = c; }
        else { r = c; g = 0; b = x; }
        float mm = v - c;
        out[0] = r + mm;
        out[1] = g + mm;
        out[2] = b + mm;
    }

    /** A colour direction (zero luminance) for a hue, used by the wheels. */
    static float[] hueVector(float hDeg) {
        float[] c = new float[3];
        hsv(((hDeg % 360f) + 360f) % 360f, 1f, 1f, c);
        float y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
        return new float[]{c[0] - y, c[1] - y, c[2] - y};
    }

    /** 1 inside [a,b] (degrees), soft edges of width s. */
    static float bump(float h, float a, float b, float s) {
        float up = clamp01((h - (a - s)) / s), down = clamp01(((b + s) - h) / s);
        return Math.min(up, down);
    }

    static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ---------------------------------------------------------------- small matrix maths
    static double[] inv3(double[] m) {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], i = m[8];
        double A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g;
        double det = a * A + b * B + c * C;
        double k = 1.0 / det;
        return new double[]{A * k, -(b * i - c * h) * k, (b * f - c * e) * k,
                B * k, (a * i - c * g) * k, -(a * f - c * d) * k,
                C * k, -(a * h - b * g) * k, (a * e - b * d) * k};
    }

    static double[] mul3d(double[] a, double[] b) {
        double[] o = new double[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
            }
        }
        return o;
    }

    static void mul3(float[] a, float[] b, float[] o) {
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
            }
        }
    }

    // ================================================================ auto tone
    /**
     * Lightroom-style "Auto": looks at the picture (small ARGB, as the source is encoded) and sets
     * exposure, whites, blacks, highlights, shadows and a little contrast + vibrance.
     */
    public void auto(int[] argb) {
        Develop probe = new Develop();
        probe.input = input;
        probe.toneMap = toneMap;
        Prepared pr = new Prepared(probe);
        int n = argb.length;
        float[] ys = new float[n];
        float[] c = new float[3], t = new float[3];
        for (int i = 0; i < n; i++) {
            int p = argb[i];
            c[0] = ((p >> 16) & 255) / 255f;
            c[1] = ((p >> 8) & 255) / 255f;
            c[2] = (p & 255) / 255f;
            pr.eval(c, t);
            ys[i] = Grade.srgbToLinear(clamp01(0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]));
        }
        Arrays.sort(ys);
        float med = Math.max(1e-4f, ys[n / 2]);
        float target = Grade.srgbToLinear(0.46f);
        float ev = (float) (Math.log(target / med) / Math.log(2));
        exposure = Math.max(-2f, Math.min(2.5f, ev * 0.85f));
        float gain = (float) Math.pow(2.0, exposure);
        float hi = Grade.linearToSrgb(Math.min(1f, ys[(int) (n * 0.995f)] * gain));
        float lo = Grade.linearToSrgb(Math.min(1f, ys[(int) (n * 0.005f)] * gain));
        whites = hi < 0.93f ? Math.min(0.6f, (0.96f - hi) * 3f) : 0f;
        blacks = lo > 0.04f ? -Math.min(0.6f, (lo - 0.02f) * 4f) : 0f;
        int bright = 0, dark = 0;
        for (float y : ys) {
            float v = Grade.linearToSrgb(Math.min(1f, y * gain));
            if (v > 0.9f) bright++;
            if (v < 0.15f) dark++;
        }
        highlights = bright > n * 0.04f ? -Math.min(0.6f, 0.2f + bright / (float) n * 2f) : 0f;
        shadows = dark > n * 0.15f ? Math.min(0.6f, 0.15f + dark / (float) n) : 0f;
        contrast = toneMap == TM_FILMIC ? 0f : 0.1f;
        vibrance = 0.15f;
    }

    // ================================================================ text format (presets, copy/paste)
    public String toText(boolean withGeometryAndVideo) {
        StringBuilder s = new StringBuilder();
        kv(s, "input", input);
        kv(s, "toneMap", toneMap);
        kv(s, "exposure", exposure);
        kv(s, "contrast", contrast);
        kv(s, "highlights", highlights);
        kv(s, "shadows", shadows);
        kv(s, "whites", whites);
        kv(s, "blacks", blacks);
        kv(s, "temp", temp);
        kv(s, "tint", tint);
        kv(s, "vibrance", vibrance);
        kv(s, "saturation", saturation);
        kv(s, "hue", hue);
        kv(s, "sat", sat);
        kv(s, "lum", lum);
        for (int k = 0; k < 4; k++) kv(s, "wheel" + k, wheels[k]);
        kv(s, "blending", blending);
        kv(s, "balance", balance);
        for (int k = 0; k < 4; k++) kv(s, "prim" + k, prim[k]);
        for (int k = 0; k < 4; k++) kv(s, "curve" + k, curves[k]);
        s.append("look=").append(lookId.replace('\n', ' ').replace('=', ' ')).append('\n');
        kv(s, "lookStrength", lookStrength);
        kv(s, "texture", texture);
        kv(s, "clarity", clarity);
        kv(s, "dehaze", dehaze);
        kv(s, "fade", fade);
        kv(s, "vignette", vignette);
        kv(s, "vigMidpoint", vigMidpoint);
        kv(s, "vigFeather", vigFeather);
        kv(s, "grain", grain);
        kv(s, "grainSize", grainSize);
        kv(s, "sharpen", sharpen);
        kv(s, "sharpenMask", sharpenMask);
        kv(s, "nrLuma", nrLuma);
        kv(s, "nrColor", nrColor);
        if (withGeometryAndVideo) {
            kv(s, "rot90", rot90);
            kv(s, "flipH", flipH ? 1 : 0);
            kv(s, "flipV", flipV ? 1 : 0);
            kv(s, "straighten", straighten);
            kv(s, "crop", new float[]{cropL, cropT, cropR, cropB});
            kv(s, "aspect", aspect);
            kv(s, "speed", speed);
            kv(s, "volume", volume);
            kv(s, "mute", mute ? 1 : 0);
            kv(s, "fadeIn", fadeIn);
            kv(s, "fadeOut", fadeOut);
        }
        return s.toString();
    }

    private static void kv(StringBuilder s, String k, float v) {
        s.append(k).append('=').append(String.format(Locale.US, "%.5g", v)).append('\n');
    }

    private static void kv(StringBuilder s, String k, int v) {
        s.append(k).append('=').append(v).append('\n');
    }

    private static void kv(StringBuilder s, String k, float[] v) {
        s.append(k).append('=');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) s.append(',');
            s.append(String.format(Locale.US, "%.5g", v[i]));
        }
        s.append('\n');
    }

    /** Applies a text made by {@link #toText}; unknown or broken lines are skipped. */
    public void applyText(String text) {
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim(), v = line.substring(eq + 1).trim();
            try {
                switch (k) {
                    case "input": input = Math.max(0, Math.min(IN_NAMES.length - 1, Integer.parseInt(v))); break;
                    case "toneMap": toneMap = Integer.parseInt(v) == TM_FILMIC ? TM_FILMIC : TM_STANDARD; break;
                    case "exposure": exposure = f(v); break;
                    case "contrast": contrast = f(v); break;
                    case "highlights": highlights = f(v); break;
                    case "shadows": shadows = f(v); break;
                    case "whites": whites = f(v); break;
                    case "blacks": blacks = f(v); break;
                    case "temp": temp = f(v); break;
                    case "tint": tint = f(v); break;
                    case "vibrance": vibrance = f(v); break;
                    case "saturation": saturation = f(v); break;
                    case "hue": hue = fa(v, 8); break;
                    case "sat": sat = fa(v, 8); break;
                    case "lum": lum = fa(v, 8); break;
                    case "blending": blending = f(v); break;
                    case "balance": balance = f(v); break;
                    case "look": lookId = v; break;
                    case "lookStrength": lookStrength = f(v); break;
                    case "texture": texture = f(v); break;
                    case "clarity": clarity = f(v); break;
                    case "dehaze": dehaze = f(v); break;
                    case "fade": fade = f(v); break;
                    case "vignette": vignette = f(v); break;
                    case "vigMidpoint": vigMidpoint = f(v); break;
                    case "vigFeather": vigFeather = f(v); break;
                    case "grain": grain = f(v); break;
                    case "grainSize": grainSize = f(v); break;
                    case "sharpen": sharpen = f(v); break;
                    case "sharpenMask": sharpenMask = f(v); break;
                    case "nrLuma": nrLuma = f(v); break;
                    case "nrColor": nrColor = f(v); break;
                    case "rot90": rot90 = ((Integer.parseInt(v) % 4) + 4) % 4; break;
                    case "flipH": flipH = Integer.parseInt(v) != 0; break;
                    case "flipV": flipV = Integer.parseInt(v) != 0; break;
                    case "straighten": straighten = f(v); break;
                    case "crop": {
                        float[] c = fa(v, 4);
                        cropL = c[0];
                        cropT = c[1];
                        cropR = c[2];
                        cropB = c[3];
                        break;
                    }
                    case "aspect": aspect = Integer.parseInt(v); break;
                    case "speed": speed = f(v); break;
                    case "volume": volume = f(v); break;
                    case "mute": mute = Integer.parseInt(v) != 0; break;
                    case "fadeIn": fadeIn = f(v); break;
                    case "fadeOut": fadeOut = f(v); break;
                    default:
                        if (k.startsWith("wheel") && k.length() == 6) wheels[k.charAt(5) - '0'] = fa(v, 3);
                        else if (k.startsWith("prim") && k.length() == 5) prim[k.charAt(4) - '0'] = fa(v, 3);
                        else if (k.startsWith("curve") && k.length() == 6) {
                            float[] c = fa(v, -1);
                            if (c.length >= 4 && c.length % 2 == 0) curves[k.charAt(5) - '0'] = c;
                        }
                }
            } catch (RuntimeException ignored) {
                // a broken line keeps the old value
            }
        }
    }

    private static float f(String v) {
        float x = Float.parseFloat(v);
        if (Float.isNaN(x) || Float.isInfinite(x)) throw new NumberFormatException(v);
        return x;
    }

    private static float[] fa(String v, int n) {
        String[] p = v.split(",");
        if (n >= 0 && p.length != n) throw new NumberFormatException("count");
        float[] o = new float[p.length];
        for (int i = 0; i < p.length; i++) o[i] = f(p[i].trim());
        return o;
    }
}
