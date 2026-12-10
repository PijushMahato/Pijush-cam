package com.buildwithpijush.cam;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Live editor preview on its own GL thread: a photo texture or video frames (MediaPlayer ->
 * SurfaceTexture) drawn through {@link DevelopRenderer} into the editor's TextureView, with
 * zoom/pan, before/after and scopes read back from the GPU.
 */
final class EditGl implements SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        /** GL thread: the surface MediaPlayer should draw into. */
        void onVideoSurface(Surface s);

        /** GL thread: a small copy of the graded picture for scopes (ARGB, w x h). */
        void onScopeFrame(int[] argb, int w, int h);

        /** GL thread: output frame size of the video after geometry (for the UI). */
        void onVideoFrameSize(int w, int h);
    }

    private final HandlerThread thread = new HandlerThread("edit-gl");
    private final Handler h;
    private final Listener listener;

    // GL objects (GL thread only)
    private EglCore egl;
    private EGLSurface win, pbuf;
    private int winW, winH;
    private DevelopRenderer ren2d, renExt;
    private int photoTex, smallTex;
    private int photoW, photoH, smallW, smallH;
    private int oesTex;
    private SurfaceTexture st;
    private Surface videoSurface;
    private Grade.Lut uploadedLut2d, uploadedLutExt;
    private int scopeFbo, scopeTex, scopeW, scopeH;
    private ByteBuffer scopeBuf;
    private long lastScope;
    private boolean frameReady, firstFrameSeen;
    private final float[] stMatrix = new float[16];
    private float[] videoTex = DevelopRenderer.IDENTITY;
    private int detectedRot = -1;

    // state shared with the UI thread
    private volatile boolean video;
    private volatile Grade.Lut lut;
    private volatile DevelopRenderer.Params params = new DevelopRenderer.Params();
    private volatile boolean compare, clipWarn;
    private volatile float zoom = 1f, panX = 0f, panY = 0f;
    private volatile int scopeMode = -1;
    private volatile Develop geo = new Develop();
    private volatile boolean geoCrop = true;
    private volatile int codedW, codedH, metaRot;
    private volatile long trimStartUs, trimEndUs = Long.MAX_VALUE;
    private volatile float speed = 1f, fadeIn, fadeOut;
    private volatile float fadeMul = 1f;
    private volatile int outW = 1, outH = 1;
    private volatile Bitmap pendingPhoto, pendingSmall;
    private boolean renderQueued;

    EditGl(Listener l) {
        listener = l;
        thread.start();
        h = new Handler(thread.getLooper());
        h.post(() -> {
            try {
                egl = new EglCore();
                pbuf = egl.pbuffer(1, 1);
                egl.makeCurrent(pbuf);
                ren2d = new DevelopRenderer(false, 2);
                renExt = new DevelopRenderer(true, 1);
            } catch (Exception e) {
                CrashLog.note("edit gl init", e);
                egl = null;
            }
        });
    }

    // ---------------------------------------------------------------- surface
    void attach(SurfaceTexture surface, int w, int h2) {
        h.post(() -> {
            if (egl == null) return;
            try {
                if (win != null) egl.destroy(win);
                win = null;
                win = egl.window(surface);
                winW = w;
                winH = h2;
                render();
            } catch (Exception e) {
                win = null;
                CrashLog.note("edit gl attach", e);
            }
        });
    }

    void resize(int w, int h2) {
        h.post(() -> {
            winW = w;
            winH = h2;
            render();
        });
    }

    /**
     * The preview surface is going away (onSurfaceTextureDestroyed). Waits briefly until the GL
     * thread has let go of it. Safe after release(): the thread may already be gone.
     */
    void detach() {
        final CountDownLatch done = new CountDownLatch(1);
        boolean posted = h.post(() -> {
            try {
                if (win != null && egl != null) egl.destroy(win);
                if (egl != null && pbuf != null) egl.makeCurrent(pbuf);
            } catch (Exception e) {
                CrashLog.note("edit gl detach", e);
            } finally {
                win = null;
                done.countDown();
            }
        });
        if (!posted) return;
        try {
            done.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- content
    /** Photo (geometry already applied) plus a small copy for the brightness map. */
    void setPhoto(Bitmap photo, Bitmap small) {
        video = false;
        pendingPhoto = photo;
        pendingSmall = small;
        outW = photo.getWidth();
        outH = photo.getHeight();
        requestRender();
    }

    /** Switches to video: creates the SurfaceTexture and hands its Surface to the listener. */
    void startVideo(int codedW, int codedH, int metaRot) {
        video = true;
        this.codedW = codedW;
        this.codedH = codedH;
        this.metaRot = metaRot;
        h.post(() -> {
            if (egl == null || pbuf == null) return;
            firstFrameSeen = false;
            frameReady = false;
            detectedRot = -1;
            egl.makeCurrent(win != null ? win : pbuf);
            if (oesTex == 0) oesTex = DevelopRenderer.createExternalTexture();
            if (st == null) {
                st = new SurfaceTexture(oesTex);
                st.setOnFrameAvailableListener(this, h);
                videoSurface = new Surface(st);
            }
            listener.onVideoSurface(videoSurface);
        });
    }

    @Override
    public void onFrameAvailable(SurfaceTexture s) {
        frameReady = true;
        render();
    }

    void setGeometry(Develop d, boolean applyCrop) {
        geo = d.copy();
        geoCrop = applyCrop;
        h.post(this::updateVideoGeometry);
        requestRender();
    }

    void setVideoTiming(long trimStartUs, long trimEndUs, float speed, float fadeIn, float fadeOut) {
        this.trimStartUs = trimStartUs;
        this.trimEndUs = trimEndUs <= 0 ? Long.MAX_VALUE : trimEndUs;
        this.speed = speed;
        this.fadeIn = fadeIn;
        this.fadeOut = fadeOut;
        requestRender();
    }

    /** Video fade-in / fade-out brightness for the frame on screen (worked out from the player position). */
    void setFadeMul(float f) {
        if (Math.abs(f - fadeMul) < 0.004f) return;
        fadeMul = f;
        requestRender();
    }

    void setLut(Grade.Lut l) {
        lut = l;
        requestRender();
    }

    void setParams(DevelopRenderer.Params p) {
        params = p;
        requestRender();
    }

    void setCompare(boolean on) {
        compare = on;
        requestRender();
    }

    void setClipWarn(boolean on) {
        clipWarn = on;
        requestRender();
    }

    void setZoom(float z, float px, float py) {
        zoom = z;
        panX = px;
        panY = py;
        requestRender();
    }

    void setScopeMode(int m) {
        scopeMode = m;
        lastScope = 0;
        requestRender();
    }

    /** Output (after geometry) size: photo bitmap or video crop. */
    int[] outputSize() {
        return new int[]{outW, outH};
    }

    void requestRender() {
        h.post(() -> {
            if (renderQueued) return;
            renderQueued = true;
            h.post(() -> {
                renderQueued = false;
                render();
            });
        });
    }

    void release() {
        h.post(() -> {
            try {
                if (videoSurface != null) videoSurface.release();
                if (st != null) st.release();
                if (egl != null) {
                    egl.makeCurrent(pbuf);
                    if (ren2d != null) ren2d.release();
                    if (renExt != null) renExt.release();
                    int[] t = {photoTex, smallTex, oesTex, scopeTex};
                    GLES20.glDeleteTextures(4, t, 0);
                    if (scopeFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{scopeFbo}, 0);
                    if (win != null) egl.destroy(win);
                    egl.destroy(pbuf);
                    egl.release();
                }
            } catch (Exception ignored) {
            }
            // anything still queued after this (detach, renders, frames) sees nulls and does nothing
            egl = null;
            win = null;
            pbuf = null;
            st = null;
            videoSurface = null;
            ren2d = renExt = null;
            thread.quitSafely();
        });
    }

    // ---------------------------------------------------------------- rendering (GL thread)
    private void uploadPending() {
        Bitmap p = pendingPhoto, s = pendingSmall;
        if (p == null) return;
        pendingPhoto = null;
        pendingSmall = null;
        if (photoTex == 0) {
            int[] t = new int[2];
            GLES20.glGenTextures(2, t, 0);
            photoTex = t[0];
            smallTex = t[1];
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTex);
        DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, p, 0);
        photoW = p.getWidth();
        photoH = p.getHeight();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, smallTex);
        DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, s != null ? s : p, 0);
        smallW = s != null ? s.getWidth() : photoW;
        smallH = s != null ? s.getHeight() : photoH;
    }

    /** Works out which rotation the decoder already applied, then the geometry texture matrix. */
    private void updateVideoGeometry() {
        if (!video || codedW == 0) return;
        int applied = detectedRot < 0 ? 0 : detectedRot;
        boolean swap = applied == 90 || applied == 270;
        int fw = swap ? codedH : codedW, fh = swap ? codedW : codedH;
        int rest = ((metaRot - applied) % 360 + 360) % 360;
        Geometry g = new Geometry(fw, fh, rest, geo, geoCrop);
        videoTex = g.texMatrix();
        int ow = g.outWidth(), oh = g.outHeight();
        if (ow != outW || oh != outH) {
            outW = ow;
            outH = oh;
            listener.onVideoFrameSize(ow, oh);
        }
    }

    /**
     * Rotation (clockwise) a SurfaceTexture matrix already applies, from where the output's top
     * corners land in the buffer (buffer row 0 = top).
     */
    static int appliedRotation(float[] m) {
        float tlS = m[4] + m[12], tlT = m[5] + m[13];            // output (0,1)
        float trS = m[0] + m[4] + m[12], trT = m[1] + m[5] + m[13]; // output (1,1)
        // buffer texture t has row 0 at t = 0
        float[][] tl = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        float[][] tr = {{1, 0}, {0, 0}, {0, 1}, {1, 1}};
        int best = 0;
        float bd = Float.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            float d = sq(tlS - tl[k][0]) + sq(tlT - tl[k][1]) + sq(trS - tr[k][0]) + sq(trT - tr[k][1]);
            if (d < bd) {
                bd = d;
                best = k;
            }
        }
        return best * 90;
    }

    private static float sq(float v) {
        return v * v;
    }

    private void render() {
        if (egl == null || win == null || ren2d == null || renExt == null) return;
        try {
            egl.makeCurrent(win);
            uploadPending();
            Grade.Lut l = lut;
            DevelopRenderer ren = video ? renExt : ren2d;
            if (video ? l != uploadedLutExt : l != uploadedLut2d) {
                ren.setLut(l);
                if (video) uploadedLutExt = l;
                else uploadedLut2d = l;
            }
            int src, sw, sh;
            float[] tm;
            if (video) {
                if (st == null) return;
                if (frameReady) {
                    st.updateTexImage();
                    frameReady = false;
                    st.getTransformMatrix(stMatrix);
                    if (!firstFrameSeen) {
                        firstFrameSeen = true;
                        detectedRot = appliedRotation(stMatrix);
                        updateVideoGeometry();
                    }
                }
                if (!firstFrameSeen) return;
                tm = mul(stMatrix, videoTex);
                src = oesTex;
                sw = codedW;
                sh = codedH;
            } else {
                if (photoTex == 0) return;
                src = photoTex;
                sw = photoW;
                sh = photoH;
                tm = DevelopRenderer.FLIP_Y;
            }
            DevelopRenderer.Params p = params.copy();
            p.original = compare;
            p.lut = l != null;
            p.clipWarn = clipWarn;
            p.imageW = outW;
            p.imageH = outH;
            p.texelX = 1f / Math.max(1, video ? texW(sw, sh) : sw);
            p.texelY = 1f / Math.max(1, video ? texH(sw, sh) : sh);
            if (video) p.fadeMul = fadeMul;
            // brightness map for local tone work
            if (p.needsBase()) {
                if (video) {
                    ren.prepareBase(src, tm, outW / (float) outH, outW / (float) DevelopRenderer.BASE_LONG,
                            outH / (float) DevelopRenderer.BASE_LONG, 1f / texW(sw, sh), 1f / texH(sw, sh), l != null);
                } else {
                    ren.prepareBase(smallTex, DevelopRenderer.FLIP_Y, outW / (float) outH,
                            smallW / (float) DevelopRenderer.BASE_LONG, smallH / (float) DevelopRenderer.BASE_LONG,
                            1f / smallW, 1f / smallH, l != null);
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, winW, winH);
            GLES20.glClearColor(0.05f, 0.05f, 0.05f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            ren.draw(src, tm, posMatrix(), p);
            egl.swap(win);
            maybeScope(ren, src, tm, p);
        } catch (Exception e) {
            CrashLog.note("edit gl render", e);
        }
    }

    private int texW(int cw, int ch) {
        return cw;
    }

    private int texH(int cw, int ch) {
        return ch;
    }

    /** Fit the picture in the window, then zoom / pan. */
    private float[] posMatrix() {
        float ia = outW / (float) Math.max(1, outH), wa = winW / (float) Math.max(1, winH);
        float sx = 1f, sy = 1f;
        if (ia > wa) sy = wa / ia;
        else sx = ia / wa;
        float z = Math.max(1f, zoom);
        sx *= z;
        sy *= z;
        return new float[]{sx, 0, 0, 0, 0, sy, 0, 0, 0, 0, 1, 0, panX, panY, 0, 1};
    }

    private void maybeScope(DevelopRenderer ren, int src, float[] tm, DevelopRenderer.Params p) {
        int mode = scopeMode;
        if (mode < 0) return;
        long now = SystemClock.uptimeMillis();
        if (video && now - lastScope < 180) return;
        lastScope = now;
        int w = 240, hh = Math.max(16, Math.round(240f * outH / Math.max(1, outW)));
        if (hh > 240) {
            hh = 240;
            w = Math.max(16, Math.round(240f * outW / Math.max(1, outH)));
        }
        if (scopeFbo == 0) {
            int[] ids = new int[1];
            GLES20.glGenFramebuffers(1, ids, 0);
            scopeFbo = ids[0];
            GLES20.glGenTextures(1, ids, 0);
            scopeTex = ids[0];
        }
        if (w != scopeW || hh != scopeH) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, scopeTex);
            DevelopRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, hh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            scopeW = w;
            scopeH = hh;
            scopeBuf = ByteBuffer.allocateDirect(w * hh * 4).order(ByteOrder.nativeOrder());
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, scopeFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, scopeTex, 0);
        GLES20.glViewport(0, 0, w, hh);
        DevelopRenderer.Params q = p.copy();
        q.clipWarn = false;
        ren.draw(src, tm, DevelopRenderer.IDENTITY, q);
        scopeBuf.position(0);
        GLES20.glReadPixels(0, 0, w, hh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, scopeBuf);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int[] argb = new int[w * hh];
        for (int y = 0; y < hh; y++) {
            int row = (hh - 1 - y) * w;   // GL rows are bottom-up
            for (int x = 0; x < w; x++) {
                int i = (y * w + x) * 4;
                int r = scopeBuf.get(i) & 255, g = scopeBuf.get(i + 1) & 255, b = scopeBuf.get(i + 2) & 255;
                argb[row + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        listener.onScopeFrame(argb, w, hh);
    }

    /** a * b for column-major 4x4. */
    static float[] mul(float[] a, float[] b) {
        float[] o = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                float s = 0;
                for (int k = 0; k < 4; k++) s += a[k * 4 + r] * b[c * 4 + k];
                o[c * 4 + r] = s;
            }
        }
        return o;
    }
}
