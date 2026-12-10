package com.buildwithpijush.cam;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * One GPU pass that finishes a frame:
 * edge-aware denoise (luma + much stronger chroma) -> sharpen or soften -> 3D LUT (2D atlas, works on
 * every GLES2 phone) -> vignette -> film grain -> optional 2.39 letterbox.
 * Vignette / grain / bars use the position in the whole image, so tiled processing has no seams.
 */
final class GradeRenderer {

    static final String VERTEX =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uTexMatrix * aTex).xy;\n" +
            "}\n";

    static final String FRAGMENT_BODY =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "#define R RADIUS\n" +
            "SAMPLER_DECL\n" +
            "uniform sampler2D uLut;\n" +
            "uniform float uLutOn;\n" +
            "uniform float uLutN;\n" +
            "uniform float uDenoise;\n" +
            "uniform float uSharpen;\n" +
            "uniform float uStep;\n" +
            "uniform float uGrain;\n" +
            "uniform float uVignette;\n" +
            "uniform float uTime;\n" +
            "uniform float uBars;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform vec2 uOrigin;\n" +
            "uniform vec2 uImage;\n" +
            "uniform vec2 uAssist;\n" +
            "varying vec2 vTex;\n" +
            "vec3 toYcc(vec3 c) {\n" +
            "  float y = dot(c, vec3(0.299, 0.587, 0.114));\n" +
            "  return vec3(y, (c.b - y) * 0.564, (c.r - y) * 0.713);\n" +
            "}\n" +
            "vec3 toRgb(vec3 v) {\n" +
            "  float r = v.x + 1.403 * v.z;\n" +
            "  float b = v.x + 1.773 * v.y;\n" +
            "  return vec3(r, (v.x - 0.299 * r - 0.114 * b) / 0.587, b);\n" +
            "}\n" +
            "vec3 lut3d(vec3 c) {\n" +
            "  c = clamp(c, 0.0, 1.0);\n" +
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
            "}\n" +
            "float hash(vec2 p) {\n" +
            "  vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
            "  p3 += dot(p3, p3.yzx + 33.33);\n" +
            "  return fract((p3.x + p3.y) * p3.z);\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 c = texture2D(uTex, vTex).rgb;\n" +
            "  float peak = 0.0;\n" +
            "  if (uAssist.y > 0.5) {\n" +
            "    // focus peaking: luma gradient of the clean image, 2-texel reach\n" +
            "    vec3 lw = vec3(0.299, 0.587, 0.114);\n" +
            "    vec2 t2 = uTexel * 1.5;\n" +
            "    float gx = dot(texture2D(uTex, vTex + vec2(t2.x, 0.0)).rgb - texture2D(uTex, vTex - vec2(t2.x, 0.0)).rgb, lw);\n" +
            "    float gy = dot(texture2D(uTex, vTex + vec2(0.0, t2.y)).rgb - texture2D(uTex, vTex - vec2(0.0, t2.y)).rgb, lw);\n" +
            "    peak = smoothstep(0.16, 0.30, abs(gx) + abs(gy));\n" +
            "  }\n" +
            "  if (uDenoise == 0.0 && uSharpen < 0.0) {\n" +
            "    // cheap soften for live 4K video: 4 diagonal taps\n" +
            "    vec3 b = texture2D(uTex, vTex + uTexel).rgb + texture2D(uTex, vTex - uTexel).rgb\n" +
            "           + texture2D(uTex, vTex + vec2(uTexel.x, -uTexel.y)).rgb\n" +
            "           + texture2D(uTex, vTex + vec2(-uTexel.x, uTexel.y)).rgb;\n" +
            "    c = mix(c, b * 0.25, -uSharpen);\n" +
            "  } else if (uDenoise > 0.0 || uSharpen != 0.0) {\n" +
            "    vec3 yc = toYcc(c);\n" +
            "    float sl = 0.014 + 0.09 * uDenoise;\n" +
            "    float sc = 0.05 + 0.25 * uDenoise;\n" +
            "    float ss = float(R * R) * 0.6 + 0.4;\n" +
            "    float yL = 0.0, wL = 0.0, wC = 0.0, yB = 0.0, wB = 0.0;\n" +
            "    vec2 cc = vec2(0.0);\n" +
            "    for (int j = -R; j <= R; j++) {\n" +
            "      for (int i = -R; i <= R; i++) {\n" +
            "        vec2 o = vec2(float(i), float(j));\n" +
            "        vec3 s = toYcc(texture2D(uTex, vTex + o * uTexel * uStep).rgb);\n" +
            "        float sp = exp(-dot(o, o) / (2.0 * ss));\n" +
            "        float d = s.x - yc.x;\n" +
            "        float wl = sp * exp(-d * d / (2.0 * sl * sl));\n" +
            "        float wc = sp * exp(-d * d / (2.0 * sc * sc));\n" +
            "        yL += s.x * wl; wL += wl;\n" +
            "        cc += s.yz * wc; wC += wc;\n" +
            "        yB += s.x * sp; wB += sp;\n" +
            "      }\n" +
            "    }\n" +
            "    float y = mix(yc.x, yL / wL, clamp(uDenoise * 1.2, 0.0, 1.0));\n" +
            "    vec2 ch = mix(yc.yz, cc / wC, clamp(uDenoise * 2.0, 0.0, 1.0));\n" +
            "    float blur = yB / wB;\n" +
            "    if (uSharpen > 0.0) {\n" +
            "      // coring: detail smaller than the leftover noise is not sharpened\n" +
            "      float dt = y - blur;\n" +
            "      float core = 0.006 + 0.03 * uDenoise;\n" +
            "      dt = sign(dt) * max(abs(dt) - core, 0.0);\n" +
            "      y += clamp(dt * uSharpen * 1.6, -0.09, 0.09);\n" +
            "    } else if (uSharpen < 0.0) {\n" +
            "      y = mix(y, blur, -uSharpen);\n" +
            "    }\n" +
            "    c = toRgb(vec3(y, ch));\n" +
            "  }\n" +
            "  if (uLutOn > 0.5) c = lut3d(c);\n" +
            "  vec2 px = gl_FragCoord.xy + uOrigin;\n" +
            "  vec2 g = px / uImage * 2.0 - 1.0;\n" +
            "  if (uVignette > 0.0) {\n" +
            "    float d = length(g * vec2(0.92, 1.0));\n" +
            "    c *= mix(1.0, 1.0 - smoothstep(0.45, 1.45, d), uVignette);\n" +
            "  }\n" +
            "  if (uGrain > 0.0) {\n" +
            "    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    float nz = hash(px + vec2(uTime * 61.7, uTime * 23.3)) - 0.5;\n" +
            "    c += nz * uGrain * 0.12 * (1.0 - abs(l * 2.0 - 1.0) * 0.7);\n" +
            "  }\n" +
            "  if (uBars > 0.0 && abs(g.y) > uBars) c = vec3(0.0);\n" +
            "  c = clamp(c, 0.0, 1.0);\n" +
            "  if (uAssist.x > 0.5) {\n" +
            "    // zebra: diagonal stripes over almost-clipped highlights\n" +
            "    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    float st = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 14.0));\n" +
            "    if (l > 0.96) c = mix(c, vec3(st * 0.15), 0.75 * st + 0.1);\n" +
            "  }\n" +
            "  if (peak > 0.0) c = mix(c, vec3(1.0, 0.18, 0.12), peak);\n" +
            "  gl_FragColor = vec4(c, 1.0);\n" +
            "}\n";

    static String fragment(boolean external, int radius) {
        String decl = external ? "uniform samplerExternalOES uTex;" : "uniform sampler2D uTex;";
        String src = FRAGMENT_BODY.replace("SAMPLER_DECL", decl).replace("RADIUS", String.valueOf(radius));
        return external ? "#extension GL_OES_EGL_image_external : require\n" + src : src;
    }

    /** Shows a buffer in its stored orientation (upright for an encoder / readback). */
    static final float[] FLIP_Y = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
    static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};

    static final class Params {
        boolean lut;
        float denoise;      // 0..1
        float sharpen;      // -1 (soften) .. 1 (sharpen)
        float step = 1f;    // kernel spacing in pixels (2 = wider second denoise pass)
        float grain, vignette, time;
        float texelX, texelY;
        float bars;         // 0 = none, else |y| limit (2.39:1 letterbox)
        float originX, originY;   // where this viewport sits in the full image (tiles)
        float imageW, imageH;     // full image size; 0 = viewport size
        boolean zebra, peaking;   // preview-only exposure / focus assists

        void clearFx() {
            lut = false;
            zebra = peaking = false;
            denoise = sharpen = grain = vignette = bars = 0f;
            step = 1f;
            originX = originY = imageW = imageH = 0f;
        }
    }

    private final boolean external;
    private final int program;
    private final int aPos, aTex, uTexMatrix, uTex, uLut, uLutOn, uLutN, uDenoise, uSharpen, uStep, uGrain, uVignette,
            uTime, uBars, uTexel, uOrigin, uImage, uAssist;
    private final FloatBuffer pos, tex;
    private int lutTex = 0;
    private int lutN = 0;

    /** @param radius denoise kernel radius: 1 (3x3, live camera) or 2 (5x5, photos / export) */
    GradeRenderer(boolean external, int radius) {
        this.external = external;
        program = link(VERTEX, fragment(external, radius));
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        uLut = GLES20.glGetUniformLocation(program, "uLut");
        uLutOn = GLES20.glGetUniformLocation(program, "uLutOn");
        uLutN = GLES20.glGetUniformLocation(program, "uLutN");
        uDenoise = GLES20.glGetUniformLocation(program, "uDenoise");
        uSharpen = GLES20.glGetUniformLocation(program, "uSharpen");
        uStep = GLES20.glGetUniformLocation(program, "uStep");
        uGrain = GLES20.glGetUniformLocation(program, "uGrain");
        uVignette = GLES20.glGetUniformLocation(program, "uVignette");
        uTime = GLES20.glGetUniformLocation(program, "uTime");
        uBars = GLES20.glGetUniformLocation(program, "uBars");
        uTexel = GLES20.glGetUniformLocation(program, "uTexel");
        uOrigin = GLES20.glGetUniformLocation(program, "uOrigin");
        uImage = GLES20.glGetUniformLocation(program, "uImage");
        uAssist = GLES20.glGetUniformLocation(program, "uAssist");
        pos = floats(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
        tex = floats(new float[]{0, 0, 1, 0, 0, 1, 1, 1});
    }

    /** Uploads a LUT (null removes it). GL thread only. */
    void setLut(Grade.Lut lut) {
        if (lut == null) {
            if (lutTex != 0) GLES20.glDeleteTextures(1, new int[]{lutTex}, 0);
            lutTex = 0;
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

    void draw(int texId, float[] texMatrix, int viewW, int viewH, Params p) {
        GLES20.glViewport(0, 0, viewW, viewH);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(external ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(uTex, 0);
        boolean lutOn = p.lut && lutTex != 0;
        if (lutOn) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex);
            GLES20.glUniform1i(uLut, 1);
            GLES20.glUniform1f(uLutN, lutN);
        }
        GLES20.glUniform1f(uLutOn, lutOn ? 1f : 0f);
        GLES20.glUniform1f(uDenoise, p.denoise);
        GLES20.glUniform1f(uSharpen, p.sharpen);
        GLES20.glUniform1f(uStep, p.step <= 0f ? 1f : p.step);
        GLES20.glUniform1f(uGrain, p.grain);
        GLES20.glUniform1f(uVignette, p.vignette);
        GLES20.glUniform1f(uTime, p.time);
        GLES20.glUniform1f(uBars, p.bars);
        GLES20.glUniform2f(uTexel, p.texelX, p.texelY);
        GLES20.glUniform2f(uOrigin, p.originX, p.originY);
        GLES20.glUniform2f(uImage, p.imageW > 0 ? p.imageW : viewW, p.imageH > 0 ? p.imageH : viewH);
        GLES20.glUniform2f(uAssist, p.zebra ? 1f : 0f, p.peaking ? 1f : 0f);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, pos);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, tex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    }

    void release() {
        setLut(null);
        GLES20.glDeleteProgram(program);
    }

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

    private static FloatBuffer floats(float[] f) {
        FloatBuffer b = ByteBuffer.allocateDirect(f.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(f).position(0);
        return b;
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
            throw new RuntimeException("shader compile: " + log);
        }
        return s;
    }

    private static int link(String vs, String fs) {
        int v = compile(GLES20.GL_VERTEX_SHADER, vs), f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new RuntimeException("program link: " + log);
        }
        return p;
    }
}
