package com.buildwithpijush.cam;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * The editor's GPU pipeline (photos and video frames):
 * detail (noise reduction, sharpening with masking, texture) -> global grade LUT (everything from
 * {@link Develop#bake}) -> local tone from a blurred brightness map (shadows / highlights, clarity,
 * dehaze) -> vignette -> grain -> fade, plus a highlight / shadow clipping warning for the preview.
 * The brightness map is built on the GPU in a few small passes, so video frames get it too.
 */
final class DevelopRenderer {

    static final String VERTEX =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "uniform mat4 uPosMatrix;\n" +
            "uniform vec4 uGlob;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vGlob;\n" +
            "void main() {\n" +
            "  gl_Position = uPosMatrix * aPos;\n" +
            "  vTex = (uTexMatrix * aTex).xy;\n" +
            "  vGlob = uGlob.xy + aTex.xy * uGlob.zw;\n" +
            "}\n";

    private static final String PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n";

    private static final String LUT_FN =
            "uniform sampler2D uLut;\n" +
            "uniform float uLutOn;\n" +
            "uniform float uLutN;\n" +
            "vec3 lut3d(vec3 c) {\n" +
            "  float n = uLutN;\n" +
            "  float bs = c.b * (n - 1.0);\n" +
            "  float b0 = floor(bs);\n" +
            "  float b1 = min(b0 + 1.0, n - 1.0);\n" +
            "  float t = bs - b0;\n" +
            "  float x = (c.r * (n - 1.0) + 0.5) / (n * n);\n" +
            "  float y = (c.g * (n - 1.0) + 0.5) / n;\n" +
            "  vec3 s0 = texture2D(uLut, vec2(x + b0 / n, y)).rgb;\n" +
            "  vec3 s1 = texture2D(uLut, vec2(x + b1 / n, y)).rgb;\n" +
            "  return mix(s0, s1, t);\n" +
            "}\n";

    static final String MAIN_BODY = PRECISION +
            "#define R RADIUS\n" +
            "SAMPLER_DECL\n" +
            LUT_FN +
            "uniform sampler2D uBase;\n" +
            "uniform float uBaseOn;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform vec4 uDetail;\n" +     // nr luma, nr colour, sharpen, sharpen masking
            "uniform float uTexture;\n" +
            "uniform vec4 uLocal;\n" +      // shadows, highlights, clarity, dehaze
            "uniform vec3 uVig;\n" +        // amount, midpoint, feather
            "uniform vec3 uGrain;\n" +      // amount, size, seed
            "uniform vec2 uImage;\n" +
            "uniform float uFadeMul;\n" +
            "uniform float uClipWarn;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vGlob;\n" +
            "const vec3 LW = vec3(0.2126, 0.7152, 0.0722);\n" +
            "vec3 toYcc(vec3 c) {\n" +
            "  float y = dot(c, vec3(0.299, 0.587, 0.114));\n" +
            "  return vec3(y, (c.b - y) * 0.564, (c.r - y) * 0.713);\n" +
            "}\n" +
            "vec3 toRgb(vec3 v) {\n" +
            "  float r = v.x + 1.403 * v.z;\n" +
            "  float b = v.x + 1.773 * v.y;\n" +
            "  return vec3(r, (v.x - 0.299 * r - 0.114 * b) / 0.587, b);\n" +
            "}\n" +
            "float hash(vec2 p) {\n" +
            "  vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
            "  p3 += dot(p3, p3.yzx + 33.33);\n" +
            "  return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "float vnoise(vec2 p) {\n" +
            "  vec2 i = floor(p);\n" +
            "  vec2 f = fract(p);\n" +
            "  f = f * f * (3.0 - 2.0 * f);\n" +
            "  float a = hash(i);\n" +
            "  float b = hash(i + vec2(1.0, 0.0));\n" +
            "  float c = hash(i + vec2(0.0, 1.0));\n" +
            "  float d = hash(i + vec2(1.0, 1.0));\n" +
            "  return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);\n" +
            "}\n" +
            "float ylum(vec2 uv) { return dot(texture2D(uTex, uv).rgb, vec3(0.299, 0.587, 0.114)); }\n" +
            "void main() {\n" +
            "  vec3 c = texture2D(uTex, vTex).rgb;\n" +
            // ---- detail, in the source space
            "  if (uDetail.x > 0.0 || uDetail.y > 0.0 || uDetail.z > 0.0 || uTexture != 0.0) {\n" +
            "    vec3 yc = toYcc(c);\n" +
            "    float sl = 0.012 + 0.08 * uDetail.x;\n" +
            "    float sc = 0.04 + 0.22 * uDetail.y;\n" +
            "    float ss = float(R * R) * 0.6 + 0.4;\n" +
            "    float yL = 0.0, wL = 0.0, wC = 0.0, yB = 0.0, wB = 0.0;\n" +
            "    vec2 cc = vec2(0.0);\n" +
            "    for (int j = -R; j <= R; j++) {\n" +
            "      for (int i = -R; i <= R; i++) {\n" +
            "        vec2 o = vec2(float(i), float(j));\n" +
            "        vec3 s = toYcc(texture2D(uTex, vTex + o * uTexel).rgb);\n" +
            "        float sp = exp(-dot(o, o) / (2.0 * ss));\n" +
            "        float d = s.x - yc.x;\n" +
            "        float wl = sp * exp(-d * d / (2.0 * sl * sl));\n" +
            "        float wc = sp * exp(-d * d / (2.0 * sc * sc));\n" +
            "        yL += s.x * wl; wL += wl;\n" +
            "        cc += s.yz * wc; wC += wc;\n" +
            "        yB += s.x * sp; wB += sp;\n" +
            "      }\n" +
            "    }\n" +
            "    float y = mix(yc.x, yL / wL, clamp(uDetail.x * 1.2, 0.0, 1.0));\n" +
            "    vec2 ch = mix(yc.yz, cc / wC, clamp(uDetail.y * 1.5, 0.0, 1.0));\n" +
            "    float blur = yB / wB;\n" +
            "    if (uDetail.z > 0.0) {\n" +
            "      float dt = y - blur;\n" +
            "      float core = 0.003 + 0.035 * uDetail.w;\n" +
            "      dt = sign(dt) * max(abs(dt) - core, 0.0);\n" +
            "      y += clamp(dt * uDetail.z * 2.2, -0.12, 0.12);\n" +
            "    }\n" +
            "    if (uTexture != 0.0) {\n" +
            "      vec2 t3 = uTexel * 3.0;\n" +
            "      vec2 t2 = t3 * 0.7071;\n" +
            "      float ring = ylum(vTex + vec2(t3.x, 0.0)) + ylum(vTex - vec2(t3.x, 0.0))\n" +
            "                 + ylum(vTex + vec2(0.0, t3.y)) + ylum(vTex - vec2(0.0, t3.y))\n" +
            "                 + ylum(vTex + t2) + ylum(vTex - t2)\n" +
            "                 + ylum(vTex + vec2(t2.x, -t2.y)) + ylum(vTex + vec2(-t2.x, t2.y));\n" +
            "      y += uTexture * (blur - ring * 0.125) * 1.6;\n" +
            "    }\n" +
            "    c = toRgb(vec3(y, ch));\n" +
            "  }\n" +
            // ---- global grade
            "  if (uLutOn > 0.5) c = lut3d(clamp(c, 0.0, 1.0));\n" +
            // ---- local tone from the blurred brightness map
            "  if (uBaseOn > 0.5) {\n" +
            "    vec4 bs = texture2D(uBase, vGlob);\n" +
            "    float B = bs.r;\n" +
            "    if (uLocal.w > 0.0) {\n" +
            "      float t = 1.0 - uLocal.w * 0.85 * clamp(bs.g / 0.95, 0.0, 1.0);\n" +
            "      c = (c - 0.95) / max(t, 0.25) + 0.95;\n" +
            "      B = (B - 0.95) / max(t, 0.25) + 0.95;\n" +
            "    } else if (uLocal.w < 0.0) {\n" +
            "      float k = -uLocal.w * 0.45;\n" +
            "      c = mix(c, vec3(0.92), k);\n" +
            "      B = mix(B, 0.92, k);\n" +
            "    }\n" +
            "    float Y = dot(clamp(c, 0.0, 1.0), LW);\n" +
            "    float ev = uLocal.x * 2.1 * (1.0 - smoothstep(0.0, 0.55, B)) + uLocal.y * 1.2 * smoothstep(0.45, 0.95, B);\n" +
            "    if (ev != 0.0) {\n" +
            "      vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2)) * exp2(ev);\n" +
            "      c = pow(lin, vec3(1.0 / 2.2));\n" +
            "    }\n" +
            "    if (uLocal.z != 0.0) {\n" +
            "      float mid = 1.0 - pow(abs(Y * 2.0 - 1.0), 2.0);\n" +
            "      c += uLocal.z * (Y - B) * (0.6 + 0.8 * mid) * 0.9;\n" +
            "    }\n" +
            "  }\n" +
            // ---- vignette (follows the crop)
            "  if (uVig.x != 0.0) {\n" +
            "    float asp = uImage.x / uImage.y;\n" +
            "    vec2 q = (vGlob - 0.5) * vec2(asp, 1.0);\n" +
            "    float r = length(q) / length(vec2(asp, 1.0) * 0.5);\n" +
            "    float inner = 0.15 + 0.7 * uVig.y;\n" +
            "    float m = smoothstep(inner, inner + 0.08 + 0.8 * uVig.z, r);\n" +
            "    if (uVig.x < 0.0) c *= 1.0 + uVig.x * m;\n" +
            "    else c += (1.0 - c) * uVig.x * m;\n" +
            "  }\n" +
            // ---- grain (size is relative to the picture, so preview and export match)
            "  if (uGrain.x > 0.0) {\n" +
            "    vec2 gp = vGlob * uImage / max(uImage.x, uImage.y) * 1000.0 / (0.8 + uGrain.y * 3.5);\n" +
            "    float n = (vnoise(gp + uGrain.z * 17.0) - 0.5) * 0.7 + (vnoise(gp * 2.03 + 31.0 + uGrain.z * 7.0) - 0.5) * 0.5;\n" +
            "    float Y2 = dot(clamp(c, 0.0, 1.0), LW);\n" +
            "    c += n * uGrain.x * 0.22 * (1.0 - abs(Y2 * 2.0 - 1.0) * 0.6);\n" +
            "  }\n" +
            "  c = clamp(c * uFadeMul, 0.0, 1.0);\n" +
            "  if (uClipWarn > 0.5) {\n" +
            "    float mx = max(c.r, max(c.g, c.b));\n" +
            "    if (mx >= 0.996) c = vec3(1.0, 0.15, 0.15);\n" +
            "    else if (mx <= 0.004) c = vec3(0.15, 0.35, 1.0);\n" +
            "  }\n" +
            "  gl_FragColor = vec4(c, 1.0);\n" +
            "}\n";

    /** Brightness map, step 1: graded, box-filtered brightness + darkest channel (for dehaze). */
    static final String BASE_BODY = PRECISION +
            "SAMPLER_DECL\n" +
            LUT_FN +
            "uniform vec2 uStep;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vGlob;\n" +
            "void main() {\n" +
            "  vec3 acc = vec3(0.0);\n" +
            "  float mn = 1.0;\n" +
            "  for (int j = 0; j < 4; j++) {\n" +
            "    for (int i = 0; i < 4; i++) {\n" +
            "      vec2 o = (vec2(float(i), float(j)) - 1.5) * uStep;\n" +
            "      vec3 s = texture2D(uTex, vTex + o).rgb;\n" +
            "      if (uLutOn > 0.5) s = lut3d(clamp(s, 0.0, 1.0));\n" +
            "      acc += s;\n" +
            "      mn = min(mn, min(s.r, min(s.g, s.b)));\n" +
            "    }\n" +
            "  }\n" +
            "  acc *= 0.0625;\n" +
            "  gl_FragColor = vec4(dot(acc, vec3(0.2126, 0.7152, 0.0722)), mn, 0.0, 1.0);\n" +
            "}\n";

    /** Brightness map, step 2: edge-aware blur (keeps halos small), plain blur for the dark channel. */
    static final String BLUR_BODY = PRECISION +
            "uniform sampler2D uSrc;\n" +
            "uniform vec2 uTexel;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vGlob;\n" +
            "void main() {\n" +
            "  vec4 cen = texture2D(uSrc, vTex);\n" +
            "  float sum = 0.0, w = 0.0, dsum = 0.0, dw = 0.0;\n" +
            "  for (int j = -3; j <= 3; j++) {\n" +
            "    for (int i = -3; i <= 3; i++) {\n" +
            "      vec2 o = vec2(float(i), float(j));\n" +
            "      vec4 s = texture2D(uSrc, vTex + o * uTexel);\n" +
            "      float sp = exp(-dot(o, o) / 8.0);\n" +
            "      float d = s.r - cen.r;\n" +
            "      float wr = sp * exp(-d * d / 0.02);\n" +
            "      sum += s.r * wr; w += wr;\n" +
            "      dsum += s.g * sp; dw += sp;\n" +
            "    }\n" +
            "  }\n" +
            "  gl_FragColor = vec4(sum / w, dsum / dw, 0.0, 1.0);\n" +
            "}\n";

    static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    /** Texture rows top-first (bitmaps) shown upright on a window. */
    static final float[] FLIP_Y = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
    static final int BASE_LONG = 192;

    /** Per-draw settings (everything that is not in the LUT). */
    static final class Params {
        float nrLuma, nrColor, sharpen, sharpenMask = 0.3f, texture;
        float shadows, highlights, clarity, dehaze;
        float vignette, vigMid = 0.5f, vigFeather = 0.5f;
        float grain, grainSize = 0.35f, grainSeed = 1f;
        float fadeMul = 1f;
        boolean clipWarn, original, lut;
        float globAx, globAy, globBx = 1f, globBy = 1f;
        float imageW = 1000, imageH = 1000;
        float texelX = 0.001f, texelY = 0.001f;

        static Params from(Develop d) {
            Params p = new Params();
            p.nrLuma = d.nrLuma;
            p.nrColor = d.nrColor;
            p.sharpen = d.sharpen;
            p.sharpenMask = d.sharpenMask;
            p.texture = d.texture;
            p.shadows = d.shadows;
            p.highlights = d.highlights;
            p.clarity = d.clarity;
            p.dehaze = d.dehaze;
            p.vignette = d.vignette;
            p.vigMid = d.vigMidpoint;
            p.vigFeather = d.vigFeather;
            p.grain = d.grain;
            p.grainSize = d.grainSize;
            return p;
        }

        boolean needsBase() {
            return !original && (shadows != 0 || highlights != 0 || clarity != 0 || dehaze != 0);
        }

        Params copy() {
            Params p = new Params();
            p.nrLuma = nrLuma;
            p.nrColor = nrColor;
            p.sharpen = sharpen;
            p.sharpenMask = sharpenMask;
            p.texture = texture;
            p.shadows = shadows;
            p.highlights = highlights;
            p.clarity = clarity;
            p.dehaze = dehaze;
            p.vignette = vignette;
            p.vigMid = vigMid;
            p.vigFeather = vigFeather;
            p.grain = grain;
            p.grainSize = grainSize;
            p.grainSeed = grainSeed;
            p.fadeMul = fadeMul;
            p.clipWarn = clipWarn;
            p.original = original;
            p.lut = lut;
            p.globAx = globAx;
            p.globAy = globAy;
            p.globBx = globBx;
            p.globBy = globBy;
            p.imageW = imageW;
            p.imageH = imageH;
            p.texelX = texelX;
            p.texelY = texelY;
            return p;
        }
    }

    final boolean external;
    private final Prog main, base, blur;
    private final FloatBuffer quad;
    private int lutTex, lutN;
    private int baseFbo, baseTexA, baseTexB, baseW, baseH;

    /** One compiled program with the locations we use. */
    private static final class Prog {
        final int id, aPos, aTex, uTexMatrix, uPosMatrix, uGlob, uTex, uLut, uLutOn, uLutN, uBase, uBaseOn, uTexel,
                uDetail, uTexture, uLocal, uVig, uGrain, uImage, uFadeMul, uClipWarn, uStep, uSrc;

        Prog(String fragment) {
            id = link(VERTEX, fragment);
            aPos = GLES20.glGetAttribLocation(id, "aPos");
            aTex = GLES20.glGetAttribLocation(id, "aTex");
            uTexMatrix = GLES20.glGetUniformLocation(id, "uTexMatrix");
            uPosMatrix = GLES20.glGetUniformLocation(id, "uPosMatrix");
            uGlob = GLES20.glGetUniformLocation(id, "uGlob");
            uTex = GLES20.glGetUniformLocation(id, "uTex");
            uLut = GLES20.glGetUniformLocation(id, "uLut");
            uLutOn = GLES20.glGetUniformLocation(id, "uLutOn");
            uLutN = GLES20.glGetUniformLocation(id, "uLutN");
            uBase = GLES20.glGetUniformLocation(id, "uBase");
            uBaseOn = GLES20.glGetUniformLocation(id, "uBaseOn");
            uTexel = GLES20.glGetUniformLocation(id, "uTexel");
            uDetail = GLES20.glGetUniformLocation(id, "uDetail");
            uTexture = GLES20.glGetUniformLocation(id, "uTexture");
            uLocal = GLES20.glGetUniformLocation(id, "uLocal");
            uVig = GLES20.glGetUniformLocation(id, "uVig");
            uGrain = GLES20.glGetUniformLocation(id, "uGrain");
            uImage = GLES20.glGetUniformLocation(id, "uImage");
            uFadeMul = GLES20.glGetUniformLocation(id, "uFadeMul");
            uClipWarn = GLES20.glGetUniformLocation(id, "uClipWarn");
            uStep = GLES20.glGetUniformLocation(id, "uStep");
            uSrc = GLES20.glGetUniformLocation(id, "uSrc");
        }
    }

    /** @param radius detail filter radius in texels (1 for live video, 2 for photos) */
    DevelopRenderer(boolean external, int radius) {
        this.external = external;
        String decl = external
                ? "#extension GL_OES_EGL_image_external : require\nuniform samplerExternalOES uTex;\n"
                : "uniform sampler2D uTex;\n";
        main = new Prog(mainSource(external, radius));
        base = new Prog(fixExt(BASE_BODY.replace("SAMPLER_DECL\n", decl), external));
        blur = new Prog(BLUR_BODY);
        float[] v = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);
    }

    static String mainSource(boolean external, int radius) {
        String decl = external
                ? "#extension GL_OES_EGL_image_external : require\nuniform samplerExternalOES uTex;\n"
                : "uniform sampler2D uTex;\n";
        return fixExt(MAIN_BODY.replace("RADIUS", String.valueOf(radius)).replace("SAMPLER_DECL\n", decl), external);
    }

    /** "#extension" must come before any other statement in ESSL 1.00. */
    private static String fixExt(String src, boolean external) {
        if (!external) return src;
        String ext = "#extension GL_OES_EGL_image_external : require\n";
        return ext + src.replace(ext, "");
    }

    // ---------------------------------------------------------------- LUT
    void setLut(Grade.Lut lut) {
        if (lut == null) {
            lutN = 0;
            return;
        }
        if (lutTex == 0) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            lutTex = t[0];
        }
        byte[] atlas = lut.toAtlasRgba();
        ByteBuffer bb = ByteBuffer.allocateDirect(atlas.length).order(ByteOrder.nativeOrder());
        bb.put(atlas).position(0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
        texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.n * lut.n, lut.n, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
        lutN = lut.n;
    }

    // ---------------------------------------------------------------- brightness map
    /**
     * Builds the blurred brightness map of the picture as it will be drawn (same texture matrix),
     * then restores the caller's framebuffer and viewport.
     * @param footprint how many source texels one map pixel covers (for the box filter)
     */
    void prepareBase(int srcTex, float[] texMatrix, float outAspect, float footprintTexelsX, float footprintTexelsY,
                     float texelX, float texelY, boolean useLut) {
        int bw, bh;
        if (outAspect >= 1f) {
            bw = BASE_LONG;
            bh = Math.max(8, Math.round(BASE_LONG / outAspect));
        } else {
            bh = BASE_LONG;
            bw = Math.max(8, Math.round(BASE_LONG * outAspect));
        }
        int[] prevFb = new int[1], prevVp = new int[4];
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFb, 0);
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevVp, 0);
        ensureBase(bw, bh);
        // pass 1: graded box-filtered brightness into A
        bindTarget(baseTexA);
        GLES20.glViewport(0, 0, bw, bh);
        GLES20.glUseProgram(base.id);
        bindSource(base, srcTex);
        bindLut(base, useLut);
        float sx = Math.max(texelX * footprintTexelsX, texelX), sy = Math.max(texelY * footprintTexelsY, texelY);
        GLES20.glUniform2f(base.uStep, sx / 4f, sy / 4f);
        common(base, texMatrix, IDENTITY, 0, 0, 1, 1);
        drawQuad(base);
        // pass 2 + 3: edge-aware blur A -> B -> A
        for (int k = 0; k < 2; k++) {
            bindTarget(k == 0 ? baseTexB : baseTexA);
            GLES20.glUseProgram(blur.id);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, k == 0 ? baseTexA : baseTexB);
            GLES20.glUniform1i(blur.uSrc, 0);
            GLES20.glUniform2f(blur.uTexel, 1f / bw, 1f / bh);
            common(blur, IDENTITY, IDENTITY, 0, 0, 1, 1);
            drawQuad(blur);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFb[0]);
        GLES20.glViewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3]);
    }

    private void ensureBase(int w, int h) {
        if (baseFbo == 0) {
            int[] ids = new int[2];
            GLES20.glGenTextures(2, ids, 0);
            baseTexA = ids[0];
            baseTexB = ids[1];
            GLES20.glGenFramebuffers(1, ids, 0);
            baseFbo = ids[0];
        }
        if (w != baseW || h != baseH) {
            for (int t : new int[]{baseTexA, baseTexB}) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t);
                texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE, null);
            }
            baseW = w;
            baseH = h;
        }
    }

    private void bindTarget(int tex) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
    }

    // ---------------------------------------------------------------- main draw
    /** Draws into the current framebuffer / viewport. */
    void draw(int srcTex, float[] texMatrix, float[] posMatrix, Params p) {
        GLES20.glUseProgram(main.id);
        bindSource(main, srcTex);
        boolean useLut = p.lut && !p.original && lutN > 0;
        bindLut(main, useLut);
        boolean useBase = p.needsBase() && baseW > 0;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, useBase ? baseTexA : 0);
        GLES20.glUniform1i(main.uBase, 2);
        GLES20.glUniform1f(main.uBaseOn, useBase ? 1f : 0f);
        GLES20.glUniform2f(main.uTexel, p.texelX, p.texelY);
        boolean o = p.original;
        GLES20.glUniform4f(main.uDetail, o ? 0 : p.nrLuma, o ? 0 : p.nrColor, o ? 0 : p.sharpen, p.sharpenMask);
        GLES20.glUniform1f(main.uTexture, o ? 0 : p.texture);
        GLES20.glUniform4f(main.uLocal, p.shadows, p.highlights, p.clarity, p.dehaze);
        GLES20.glUniform3f(main.uVig, o ? 0 : p.vignette, p.vigMid, p.vigFeather);
        GLES20.glUniform3f(main.uGrain, o ? 0 : p.grain, p.grainSize, p.grainSeed);
        GLES20.glUniform2f(main.uImage, Math.max(1, p.imageW), Math.max(1, p.imageH));
        GLES20.glUniform1f(main.uFadeMul, p.fadeMul);
        GLES20.glUniform1f(main.uClipWarn, p.clipWarn && !o ? 1f : 0f);
        common(main, texMatrix, posMatrix, p.globAx, p.globAy, p.globBx, p.globBy);
        drawQuad(main);
    }

    private void bindSource(Prog pr, int srcTex) {
        int target = external ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, srcTex);
        GLES20.glUniform1i(pr.uTex, 0);
    }

    private void bindLut(Prog pr, boolean on) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, on ? lutTex : 0);
        GLES20.glUniform1i(pr.uLut, 1);
        GLES20.glUniform1f(pr.uLutOn, on ? 1f : 0f);
        GLES20.glUniform1f(pr.uLutN, Math.max(2, lutN));
    }

    private void common(Prog pr, float[] texMatrix, float[] posMatrix, float ax, float ay, float bx, float by) {
        GLES20.glUniformMatrix4fv(pr.uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniformMatrix4fv(pr.uPosMatrix, 1, false, posMatrix, 0);
        GLES20.glUniform4f(pr.uGlob, ax, ay, bx, by);
    }

    private void drawQuad(Prog pr) {
        quad.position(0);
        GLES20.glVertexAttribPointer(pr.aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(pr.aPos);
        quad.position(2);
        GLES20.glVertexAttribPointer(pr.aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(pr.aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(pr.aPos);
        GLES20.glDisableVertexAttribArray(pr.aTex);
    }

    void release() {
        GLES20.glDeleteProgram(main.id);
        GLES20.glDeleteProgram(base.id);
        GLES20.glDeleteProgram(blur.id);
        if (lutTex != 0) GLES20.glDeleteTextures(1, new int[]{lutTex}, 0);
        if (baseFbo != 0) {
            GLES20.glDeleteTextures(2, new int[]{baseTexA, baseTexB}, 0);
            GLES20.glDeleteFramebuffers(1, new int[]{baseFbo}, 0);
        }
        lutTex = baseFbo = 0;
    }

    // ---------------------------------------------------------------- GL helpers
    static void texParams(int target, int filter) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    static int createExternalTexture() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_LINEAR);
        return t[0];
    }

    private static int link(String vs, String fs) {
        int v = compile(GLES20.GL_VERTEX_SHADER, vs), f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new RuntimeException("link: " + log);
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(s);
            GLES20.glDeleteShader(s);
            throw new RuntimeException("shader: " + log);
        }
        return s;
    }
}
