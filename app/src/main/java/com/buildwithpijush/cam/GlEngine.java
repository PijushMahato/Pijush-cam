package com.buildwithpijush.cam;

import android.graphics.SurfaceTexture;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Camera -> GPU -> (screen + video encoder).
 * Every camera frame lands in our texture; it is drawn to the preview with the grade, and to the
 * encoder either graded ("look in video") or clean. Denoise + sharpen/soften apply to both.
 * Also measures scene brightness for the 180-degree shutter auto-ISO.
 */
final class GlEngine {

    interface Callback {
        void onCameraTexture(SurfaceTexture cameraTexture);

        void onLuma(float luma);

        void onGlError(String message);
    }

    private static final String TAG = "PijushCam.GL";
    private static final int METER_W = 32, METER_H = 18;

    private final HandlerThread thread;
    private final Handler h;
    private final Callback cb;

    // GL-thread state
    private EglCore egl;
    private GradeRenderer ren;
    private EGLSurface previewSurf, encSurf;
    private int oesTex;
    private SurfaceTexture camTex;
    private final float[] mtx = new float[16];
    private int meterFbo, meterTex;
    private ByteBuffer meterBuf;
    private long frames;
    private boolean released;
    private long encBaseCam = Long.MIN_VALUE, encBaseMono, lastEncTs;

    // settings (written from UI thread, read on GL thread)
    private volatile int bufW = 1920, bufH = 1080;
    private volatile boolean lutPreview = true, bake = false;
    private volatile float grain = 0f, vignette = 0f, sharpen = 0f, denoise = 0f;
    private volatile boolean meter = false;
    private volatile float bars = 0f;
    private volatile Grade.Lut pendingLut;
    private volatile boolean lutDirty;

    GlEngine(SurfaceTexture previewTarget, Callback cb) {
        this.cb = cb;
        thread = new HandlerThread("cam-gl");
        thread.start();
        h = new Handler(thread.getLooper());
        h.post(() -> init(previewTarget));
    }

    private void init(SurfaceTexture previewTarget) {
        try {
            egl = new EglCore();
            previewSurf = egl.window(previewTarget);
            egl.makeCurrent(previewSurf);
            ren = new GradeRenderer(true, 1);
            oesTex = GradeRenderer.createExternalTexture();
            camTex = new SurfaceTexture(oesTex);
            camTex.setDefaultBufferSize(bufW, bufH);
            camTex.setOnFrameAvailableListener(st -> drawFrame(), h);
            setupMeter();
            cb.onCameraTexture(camTex);
        } catch (Exception e) {
            Log.e(TAG, "init", e);
            cb.onGlError("GPU start fail: " + e.getMessage());
        }
    }

    private void setupMeter() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        meterTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, meterTex);
        GradeRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_LINEAR);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, METER_W, METER_H, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glGenFramebuffers(1, t, 0);
        meterFbo = t[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, meterFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, meterTex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        meterBuf = ByteBuffer.allocateDirect(METER_W * METER_H * 4).order(ByteOrder.nativeOrder());
    }

    // ------------------------------------------------------------------ public API (any thread)

    /** Size of the camera stream feeding the texture. Call before creating the camera session. */
    void setBufferSize(int w, int h) {
        bufW = w;
        bufH = h;
        SurfaceTexture st = camTex;
        if (st != null) st.setDefaultBufferSize(w, h);
    }

    void setLut(Grade.Lut lut) {
        pendingLut = lut;
        lutDirty = true;
    }

    /**
     * @param sharpen -1..1 (negative = soften, the anti-"phone sharpening" look)
     * @param denoise 0..1 live denoise
     */
    void setOptions(boolean lutOnPreview, boolean bakeIntoVideo, float grain, float vignette,
                    float sharpen, float denoise) {
        this.lutPreview = lutOnPreview;
        this.bake = bakeIntoVideo;
        this.grain = grain;
        this.vignette = vignette;
        this.sharpen = sharpen;
        this.denoise = denoise;
    }

    void setMetering(boolean on) {
        meter = on;
    }

    /** 2.39:1 letterbox bars burned into the recording (0 = off). */
    void setBars(float limit) {
        bars = limit;
    }

    /** Starts (surface != null) or stops drawing into a video encoder. Blocks until done. */
    boolean setEncoder(Surface surface) {
        final boolean[] ok = {true};
        runSync(() -> {
            if (egl == null) {
                ok[0] = false;
                return;
            }
            if (encSurf != null) {
                egl.destroy(encSurf);
                encSurf = null;
                egl.makeCurrent(previewSurf);
            }
            if (surface != null) {
                encBaseCam = Long.MIN_VALUE;
                lastEncTs = 0;
                try {
                    encSurf = egl.window(surface);
                } catch (Exception e) {
                    Log.e(TAG, "encoder surface", e);
                    ok[0] = false;
                }
                egl.makeCurrent(previewSurf);
            }
        });
        return ok[0];
    }

    void release() {
        runSync(() -> {
            released = true;
            try {
                if (camTex != null) camTex.release();
                if (ren != null) ren.release();
                if (egl != null) {
                    if (encSurf != null) egl.destroy(encSurf);
                    if (previewSurf != null) egl.destroy(previewSurf);
                    egl.release();
                }
            } catch (Exception e) {
                Log.w(TAG, "release", e);
            }
            camTex = null;
            encSurf = null;
            previewSurf = null;
            egl = null;
        });
        thread.quitSafely();
    }

    private void runSync(Runnable r) {
        if (Thread.currentThread() == thread) {
            r.run();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean posted = h.post(() -> {
            try {
                r.run();
            } finally {
                latch.countDown();
            }
        });
        if (!posted) return;
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------ drawing (GL thread)

    private final GradeRenderer.Params pp = new GradeRenderer.Params();

    private void drawFrame() {
        if (released || camTex == null || egl == null) return;
        try {
            egl.makeCurrent(previewSurf);
            camTex.updateTexImage();
            camTex.getTransformMatrix(mtx);
            long ts = camTex.getTimestamp();
            frames++;
            if (lutDirty) {
                lutDirty = false;
                ren.setLut(pendingLut);
            }
            float t = (frames % 1000) / 10f;

            // 1) preview (what you see = what the graded recording looks like)
            pp.clearFx();
            pp.lut = lutPreview;
            pp.grain = grain;
            pp.vignette = vignette;
            pp.sharpen = sharpen;
            pp.denoise = denoise;
            pp.time = t;
            pp.texelX = 1f / Math.max(1, bufW);
            pp.texelY = 1f / Math.max(1, bufH);
            ren.draw(oesTex, mtx, egl.width(previewSurf), egl.height(previewSurf), pp);
            egl.swap(previewSurf);

            // 2) brightness meter for auto-ISO (clean image)
            if (meter && frames % 6 == 0) measure();

            // 3) encoder: stored (sensor) orientation; the muxer carries the rotation flag
            if (encSurf != null) {
                egl.makeCurrent(encSurf);
                pp.clearFx();
                pp.lut = bake;
                pp.grain = bake ? grain : 0f;
                pp.vignette = bake ? vignette : 0f;
                pp.bars = bake ? bars : 0f;
                pp.sharpen = sharpen;
                pp.denoise = denoise;
                pp.time = t;
                ren.draw(oesTex, GradeRenderer.FLIP_Y, bufW, bufH, pp);
                egl.presentationTime(encSurf, encoderTime(ts));
                egl.swap(encSurf);
                egl.makeCurrent(previewSurf);
            }
        } catch (Exception e) {
            Log.e(TAG, "draw", e);
        }
    }

    /**
     * Video timestamps on the System.nanoTime() clock (same as the audio), keeping the camera's own
     * frame spacing. Works whatever clock the camera stamps frames with.
     */
    private long encoderTime(long camTs) {
        long now = System.nanoTime();
        long t;
        if (camTs <= 0) {
            t = now;
        } else {
            if (encBaseCam == Long.MIN_VALUE) {
                encBaseCam = camTs;
                encBaseMono = now;
            }
            t = encBaseMono + (camTs - encBaseCam);
            if (Math.abs(t - now) > 1_000_000_000L) { // clock jump: re-anchor
                encBaseCam = camTs;
                encBaseMono = now;
                t = now;
            }
        }
        if (t <= lastEncTs) t = lastEncTs + 1_000;
        lastEncTs = t;
        return t;
    }

    private void measure() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, meterFbo);
        pp.clearFx();
        ren.draw(oesTex, GradeRenderer.FLIP_Y, METER_W, METER_H, pp);
        meterBuf.position(0);
        GLES20.glReadPixels(0, 0, METER_W, METER_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, meterBuf);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        double s = 0, norm = 0;
        for (int y = 0; y < METER_H; y++) {
            for (int x = 0; x < METER_W; x++) {
                int i = (y * METER_W + x) * 4;
                float r = (meterBuf.get(i) & 255) / 255f, g = (meterBuf.get(i + 1) & 255) / 255f, b = (meterBuf.get(i + 2) & 255) / 255f;
                float dx = (x - METER_W / 2f) / METER_W, dy = (y - METER_H / 2f) / METER_H;
                float wgt = 1.5f - (dx * dx + dy * dy) * 2f;
                s += (0.2126 * r + 0.7152 * g + 0.0722 * b) * wgt;
                norm += wgt;
            }
        }
        cb.onLuma((float) (s / norm));
    }
}
