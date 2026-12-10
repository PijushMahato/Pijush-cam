package com.buildwithpijush.cam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Full-resolution photo export through {@link DevelopRenderer}, in tiles with overlap so any
 * size fits GPU limits without seams. The brightness map comes from a small copy of the whole
 * picture, so tiles and the preview agree.
 */
final class PhotoExport {

    static final int SMALL_LONG = 384;

    interface Progress {
        void onProgress(float f);
    }

    private PhotoExport() {
    }

    /** Applies geometry (crop / rotation / flips / straighten) on the CPU with good filtering. */
    static Bitmap bakeGeometry(Bitmap src, int metaRot, Develop d, boolean applyCrop, int maxLong) {
        Geometry g = new Geometry(src.getWidth(), src.getHeight(), metaRot, d, applyCrop);
        int ow = g.outWidth(), oh = g.outHeight();
        float s = Math.min(1f, maxLong / (float) Math.max(ow, oh));
        int w = Math.max(1, Math.round(ow * s)), h = Math.max(1, Math.round(oh * s));
        if (metaRot % 360 == 0 && d.geometryIdentity() && w == src.getWidth() && h == src.getHeight()) return src;
        double[] f = g.forward();
        Matrix m = new Matrix();
        m.setValues(new float[]{(float) f[0], (float) f[1], (float) f[2], (float) f[3], (float) f[4], (float) f[5], 0, 0, 1});
        m.postScale(w / (float) ow, h / (float) oh);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(0xFF000000);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        c.drawBitmap(src, m, p);
        return out;
    }

    static Bitmap small(Bitmap b) {
        float s = Math.min(1f, SMALL_LONG / (float) Math.max(b.getWidth(), b.getHeight()));
        if (s >= 1f) return b;
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * s)), Math.max(1, Math.round(b.getHeight() * s)), true);
    }

    /** Renders src (geometry already applied) into a new bitmap of the same size. Call on a worker thread. */
    static Bitmap render(Bitmap src, Develop d, Grade.Lut lut, Progress progress) {
        final int W = src.getWidth(), H = src.getHeight();
        EglCore egl = new EglCore();
        EGLSurface pb = egl.pbuffer(1, 1);
        egl.makeCurrent(pb);
        DevelopRenderer ren = null;
        int[] tex = new int[3];
        int fbo = 0;
        try {
            ren = new DevelopRenderer(false, 2);
            ren.setLut(lut);
            int[] v = new int[1];
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, v, 0);
            int maxTex = Math.max(1024, v[0]);
            GLES20.glGenTextures(3, tex, 0);
            int srcTex = tex[0], dstTex = tex[1], smallTex = tex[2];
            GLES20.glGenFramebuffers(1, v, 0);
            fbo = v[0];
            DevelopRenderer.Params p = DevelopRenderer.Params.from(d);
            p.lut = lut != null;
            p.imageW = W;
            p.imageH = H;
            // brightness map from a small copy of the whole picture
            if (p.needsBase()) {
                Bitmap sm = small(src);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, smallTex);
                DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, sm, 0);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                ren.prepareBase(smallTex, DevelopRenderer.IDENTITY, W / (float) H,
                        sm.getWidth() / (float) DevelopRenderer.BASE_LONG, sm.getHeight() / (float) DevelopRenderer.BASE_LONG,
                        1f / sm.getWidth(), 1f / sm.getHeight(), lut != null);
                if (sm != src) sm.recycle();
            }
            final int margin = 10;
            final int tile = Math.max(256, Math.min(2048, maxTex - 2 * margin));
            Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            ByteBuffer buf = null;
            Bitmap outTile = null;
            int tiles = ((W + tile - 1) / tile) * ((H + tile - 1) / tile), done = 0;
            int allocW = -1, allocH = -1;
            for (int y0 = 0; y0 < H; y0 += tile) {
                for (int x0 = 0; x0 < W; x0 += tile) {
                    int w = Math.min(tile, W - x0), h = Math.min(tile, H - y0);
                    int sx0 = Math.max(0, x0 - margin), sy0 = Math.max(0, y0 - margin);
                    int sx1 = Math.min(W, x0 + w + margin), sy1 = Math.min(H, y0 + h + margin);
                    int sw = sx1 - sx0, sh = sy1 - sy0;
                    Bitmap in = (sx0 == 0 && sy0 == 0 && sw == W && sh == H) ? src : Bitmap.createBitmap(src, sx0, sy0, sw, sh);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
                    DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, in, 0);
                    if (in != src) in.recycle();
                    if (sw != allocW || sh != allocH) {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dstTex);
                        DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST);
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, sw, sh, 0, GLES20.GL_RGBA,
                                GLES20.GL_UNSIGNED_BYTE, null);
                        allocW = sw;
                        allocH = sh;
                    }
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, dstTex, 0);
                    GLES20.glViewport(0, 0, sw, sh);
                    p.texelX = 1f / sw;
                    p.texelY = 1f / sh;
                    p.globAx = sx0 / (float) W;
                    p.globAy = sy0 / (float) H;
                    p.globBx = sw / (float) W;
                    p.globBy = sh / (float) H;
                    ren.draw(srcTex, DevelopRenderer.IDENTITY, DevelopRenderer.IDENTITY, p);
                    if (buf == null || buf.capacity() < sw * sh * 4) {
                        buf = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder());
                    }
                    buf.position(0);
                    buf.limit(sw * sh * 4);
                    GLES20.glReadPixels(0, 0, sw, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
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
                    done++;
                    if (progress != null) progress.onProgress(done / (float) tiles);
                }
            }
            if (outTile != null) outTile.recycle();
            GLES20.glFinish();
            return out;
        } finally {
            try {
                if (ren != null) ren.release();
                GLES20.glDeleteTextures(3, tex, 0);
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
                egl.destroy(pb);
                egl.release();
            } catch (Exception ignored) {
            }
        }
    }
}
