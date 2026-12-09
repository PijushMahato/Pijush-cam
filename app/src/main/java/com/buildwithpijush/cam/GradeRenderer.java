package com.buildwithpijush.cam;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Draws one camera / video frame with the grade applied: 3D LUT (stored as a 2D atlas so it works on
 * every GLES2 phone), anti-sharpen soften, film grain and vignette.
 */
final class GradeRenderer {

    static final String VERTEX =
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vPos;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uTexMatrix * aTex).xy;\n" +
            "  vPos = aPos.xy;\n" +
            "}\n";

    static final String FRAGMENT_BODY =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "SAMPLER_DECL\n" +
            "uniform sampler2D uLut;\n" +
            "uniform float uLutOn;\n" +
            "uniform float uLutN;\n" +
            "uniform float uGrain;\n" +
            "uniform float uSoften;\n" +
            "uniform float uVignette;\n" +
            "uniform float uTime;\n" +
            "uniform float uBars;\n" +
            "uniform vec2 uTexel;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vPos;\n" +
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
            "  if (uSoften > 0.0) {\n" +
            "    vec3 b = texture2D(uTex, vTex + uTexel).rgb + texture2D(uTex, vTex - uTexel).rgb\n" +
            "           + texture2D(uTex, vTex + vec2(uTexel.x, -uTexel.y)).rgb\n" +
            "           + texture2D(uTex, vTex + vec2(-uTexel.x, uTexel.y)).rgb;\n" +
            "    c = mix(c, b * 0.25, uSoften);\n" +
            "  }\n" +
            "  if (uLutOn > 0.5) c = lut3d(c);\n" +
            "  if (uVignette > 0.0) {\n" +
            "    float d = length(vPos * vec2(0.92, 1.0));\n" +
            "    c *= mix(1.0, 1.0 - smoothstep(0.45, 1.45, d), uVignette);\n" +
            "  }\n" +
            "  if (uGrain > 0.0) {\n" +
            "    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    float nz = hash(gl_FragCoord.xy + vec2(uTime * 61.7, uTime * 23.3)) - 0.5;\n" +
            "    c += nz * uGrain * 0.12 * (1.0 - abs(l * 2.0 - 1.0) * 0.7);\n" +
            "  }\n" +
            "  if (uBars > 0.0 && abs(vPos.y) > uBars) c = vec3(0.0);\n" +
            "  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n" +
            "}\n";

    static String fragment(boolean external) {
        String decl = external
                ? "uniform samplerExternalOES uTex;"
                : "uniform sampler2D uTex;";
        String src = FRAGMENT_BODY.replace("SAMPLER_DECL", decl);
        return external ? "#extension GL_OES_EGL_image_external : require\n" + src : src;
    }

    /** Texture matrix that shows the buffer in its native (sensor) orientation, upright for an encoder. */
    static final float[] FLIP_Y = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

    static final class Params {
        boolean lut;
        float grain, soften, vignette, time;
        float texelX, texelY;
        float bars; // 0 = none, else |y| limit for 2.39:1 letterbox bars
    }

    private final boolean external;
    private final int program;
    private final int aPos, aTex, uTexMatrix, uTex, uLut, uLutOn, uLutN, uGrain, uSoften, uVignette, uTime, uTexel, uBars;
    private final FloatBuffer pos, tex;
    private int lutTex = 0;
    private int lutN = 0;

    GradeRenderer(boolean external) {
        this.external = external;
        program = link(VERTEX, fragment(external));
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        uLut = GLES20.glGetUniformLocation(program, "uLut");
        uLutOn = GLES20.glGetUniformLocation(program, "uLutOn");
        uLutN = GLES20.glGetUniformLocation(program, "uLutN");
        uGrain = GLES20.glGetUniformLocation(program, "uGrain");
        uSoften = GLES20.glGetUniformLocation(program, "uSoften");
        uVignette = GLES20.glGetUniformLocation(program, "uVignette");
        uTime = GLES20.glGetUniformLocation(program, "uTime");
        uTexel = GLES20.glGetUniformLocation(program, "uTexel");
        uBars = GLES20.glGetUniformLocation(program, "uBars");
        pos =floats(new float[]{-1, -1, 1, -1, -1, 1, 1, 1});
        tex = floats(new float[]{0, 0, 1, 0, 0, 1, 1, 1});
    }

    boolean hasLut() {
        return lutTex != 0;
    }

    /** Uploads a LUT (null removes it). Must be called on the GL thread. */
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
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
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
        GLES20.glUniform1f(uGrain, p.grain);
        GLES20.glUniform1f(uSoften, p.soften);
        GLES20.glUniform1f(uVignette, p.vignette);
        GLES20.glUniform1f(uTime, p.time);
        GLES20.glUniform2f(uTexel, p.texelX, p.texelY);
        GLES20.glUniform1f(uBars, p.bars);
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

    static int createExternalTexture() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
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
