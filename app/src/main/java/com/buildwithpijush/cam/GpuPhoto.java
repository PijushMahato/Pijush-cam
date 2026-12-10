package com.buildwithpijush.cam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.opengl.EGLSurface;
import android.opengl.GLES20;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * GPU finishing for still images: denoise (one or two passes), sharpen/soften, LUT, grain, vignette.
 * Works in tiles with overlap, so any photo size fits in GPU limits and there are no seams.
 * One instance per thread (each owns an offscreen GL context): use {@link #get()} on a worker thread.
 */
final class GpuPhoto {

    static final class Fx {
        Grade.Lut lut;
        float denoise, sharpen, grain, vignette;
        int seed = 1;

        boolean isNoop() {
            return lut == null && denoise <= 0f && sharpen == 0f && grain <= 0f && vignette <= 0f;
        }
    }

    private static final ThreadLocal<GpuPhoto> LOCAL = new ThreadLocal<>();

    /** The GPU processor for the current thread (created on first use). */
    static GpuPhoto get() {
        GpuPhoto g = LOCAL.get();
        if (g == null) {
            g = new GpuPhoto();
            LOCAL.set(g);
        }
        return g;
    }

    static void releaseCurrent() {
        GpuPhoto g = LOCAL.get();
        if (g != null) {
            g.release();
            LOCAL.remove();
        }
    }

    private final EglCore egl;
    private final EGLSurface pbuffer;
    private final GradeRenderer ren;
    private final int maxTex;
    private final int srcTex, midTex, dstTex, fbo;
    private int midW, midH, dstW, dstH;
    private Grade.Lut currentLut;
    private ByteBuffer buf;
    private Bitmap outTile;

    private GpuPhoto() {
        egl = new EglCore();
        pbuffer = egl.pbuffer(1, 1);
        egl.makeCurrent(pbuffer);
        ren = new GradeRenderer(false, 2);
        int[] v = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, v, 0);
        maxTex = Math.max(1024, v[0]);
        int[] t = new int[3];
        GLES20.glGenTextures(3, t, 0);
        srcTex = t[0];
        midTex = t[1];
        dstTex = t[2];
        for (int id : t) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GradeRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST);
        }
        GLES20.glGenFramebuffers(1, v, 0);
        fbo = v[0];
    }

    /**
     * Renders src into dst (same size, dst mutable, dst != src).
     */
    void process(Bitmap src, Bitmap dst, Fx fx) {
        egl.makeCurrent(pbuffer);
        if (fx.lut != currentLut) {
            ren.setLut(fx.lut);
            currentLut = fx.lut;
        }
        final int W = src.getWidth(), H = src.getHeight();
        final boolean twoPass = fx.denoise > 0.45f;
        final float d1 = Math.min(1f, fx.denoise * 1.1f);
        final float d2 = twoPass ? Math.min(1f, (fx.denoise - 0.45f) * 1.6f) : 0f;
        final int margin = twoPass ? 14 : 6;
        final int tile = Math.max(256, Math.min(2048, maxTex - 2 * margin));
        Canvas canvas = new Canvas(dst);
        GradeRenderer.Params p = new GradeRenderer.Params();

        for (int y0 = 0; y0 < H; y0 += tile) {
            for (int x0 = 0; x0 < W; x0 += tile) {
                int w = Math.min(tile, W - x0), h = Math.min(tile, H - y0);
                int sx0 = Math.max(0, x0 - margin), sy0 = Math.max(0, y0 - margin);
                int sx1 = Math.min(W, x0 + w + margin), sy1 = Math.min(H, y0 + h + margin);
                int sw = sx1 - sx0, sh = sy1 - sy0;

                // upload tile (RGBA bytes, top row first)
                Bitmap in = (sx0 == 0 && sy0 == 0 && sw == W && sh == H && src.getConfig() == Bitmap.Config.ARGB_8888)
                        ? src : Bitmap.createBitmap(src, sx0, sy0, sw, sh);
                if (in.getConfig() != Bitmap.Config.ARGB_8888) {
                    Bitmap c = in.copy(Bitmap.Config.ARGB_8888, false);
                    if (in != src) in.recycle();
                    in = c;
                }
                ensureBuffer(sw * sh * 4);
                buf.position(0);
                in.copyPixelsToBuffer(buf);
                if (in != src) in.recycle();
                buf.position(0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, sw, sh, 0, GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE, buf);

                int input = srcTex;
                // pass 1: fine denoise only
                if (twoPass) {
                    if (midW != sw || midH != sh) {
                        alloc(midTex, sw, sh);
                        midW = sw;
                        midH = sh;
                    }
                    bindTarget(midTex);
                    p.clearFx();
                    p.denoise = d1;
                    p.texelX = 1f / sw;
                    p.texelY = 1f / sh;
                    ren.draw(srcTex, GradeRenderer.IDENTITY, sw, sh, p);
                    input = midTex;
                }
                // final pass: (wider) denoise + sharpen + look
                if (dstW != sw || dstH != sh) {
                    alloc(dstTex, sw, sh);
                    dstW = sw;
                    dstH = sh;
                }
                bindTarget(dstTex);
                p.clearFx();
                p.denoise = twoPass ? d2 : d1;
                p.step = twoPass ? 2f : 1f;
                p.sharpen = fx.sharpen;
                p.lut = fx.lut != null;
                p.grain = fx.grain;
                p.vignette = fx.vignette;
                p.time = fx.seed;
                p.texelX = 1f / sw;
                p.texelY = 1f / sh;
                p.originX = sx0;
                p.originY = sy0;
                p.imageW = W;
                p.imageH = H;
                ren.draw(input, GradeRenderer.IDENTITY, sw, sh, p);

                buf.position(0);
                GLES20.glReadPixels(0, 0, sw, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                int err = GLES20.glGetError();
                if (err != GLES20.GL_NO_ERROR) throw new RuntimeException("GPU error 0x" + Integer.toHexString(err));
                buf.position(0);
                if (outTile == null || outTile.getWidth() != sw || outTile.getHeight() != sh) {
                    if (outTile != null) outTile.recycle();
                    outTile = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
                }
                outTile.copyPixelsFromBuffer(buf);
                int cx = x0 - sx0, cy = y0 - sy0;
                canvas.drawBitmap(outTile, new Rect(cx, cy, cx + w, cy + h), new Rect(x0, y0, x0 + w, y0 + h), null);
            }
        }
        GLES20.glFinish();
    }

    /** CPU fallback when the GPU path fails: look + grain + vignette, no denoise. */
    static void processCpu(Bitmap src, Bitmap dst, Fx fx) {
        int w = src.getWidth(), h = src.getHeight();
        int strip = 128;
        int[] px = new int[w * strip];
        for (int y = 0; y < h; y += strip) {
            int rows = Math.min(strip, h - y);
            src.getPixels(px, 0, w, 0, y, w, rows);
            if (fx.lut != null) fx.lut.applyArgb(px, 0, w * rows);
            Grade.applySpatial(px, 0, w, h, y, rows, fx.grain, fx.vignette, fx.seed);
            dst.setPixels(px, 0, w, 0, y, w, rows);
        }
    }

    /** GPU with automatic CPU fallback. Returns true if the GPU did it. */
    static boolean run(Bitmap src, Bitmap dst, Fx fx) {
        try {
            get().process(src, dst, fx);
            return true;
        } catch (Throwable e) {
            CrashLog.note("gpu photo", e);
            releaseCurrent();
            processCpu(src, dst, fx);
            return false;
        }
    }

    private void bindTarget(int tex) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
    }

    private static void alloc(int tex, int w, int h) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
    }

    private void ensureBuffer(int bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
        buf.limit(bytes);
    }

    private void release() {
        try {
            egl.makeCurrent(pbuffer);
            ren.release();
            GLES20.glDeleteTextures(3, new int[]{srcTex, midTex, dstTex}, 0);
            GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
            egl.destroy(pbuffer);
            egl.release();
        } catch (Exception ignored) {
        }
        if (outTile != null) outTile.recycle();
        outTile = null;
        buf = null;
    }
}
