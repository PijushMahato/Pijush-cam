package com.buildwithpijush.cam;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;

/** Minimal EGL helper: one GLES2 context that can draw into screens and video encoders. */
final class EglCore {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private EGLDisplay display;
    private EGLContext context;
    private EGLConfig config;

    EglCore() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("no EGL display");
        int[] v = new int[2];
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw new RuntimeException("eglInitialize failed");
        config = choose(true);
        if (config == null) config = choose(false);
        if (config == null) throw new RuntimeException("no EGL config");
        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");
    }

    private EGLConfig choose(boolean recordable) {
        int[] attr = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                recordable ? EGL_RECORDABLE_ANDROID : EGL14.EGL_NONE, recordable ? 1 : 0,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfg = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(display, attr, 0, cfg, 0, 1, n, 0) || n[0] == 0) return null;
        return cfg[0];
    }

    EGLSurface window(Object surface) {
        EGLSurface s = EGL14.eglCreateWindowSurface(display, config, surface, new int[]{EGL14.EGL_NONE}, 0);
        if (s == null || s == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface failed: 0x"
                + Integer.toHexString(EGL14.eglGetError()));
        return s;
    }

    EGLSurface pbuffer(int w, int h) {
        return EGL14.eglCreatePbufferSurface(display, config, new int[]{EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE}, 0);
    }

    void makeCurrent(EGLSurface s) {
        if (!EGL14.eglMakeCurrent(display, s, s, context)) {
            throw new RuntimeException("eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    boolean swap(EGLSurface s) {
        return EGL14.eglSwapBuffers(display, s);
    }

    void presentationTime(EGLSurface s, long ns) {
        EGLExt.eglPresentationTimeANDROID(display, s, ns);
    }

    int width(EGLSurface s) {
        int[] v = new int[1];
        EGL14.eglQuerySurface(display, s, EGL14.EGL_WIDTH, v, 0);
        return v[0];
    }

    int height(EGLSurface s) {
        int[] v = new int[1];
        EGL14.eglQuerySurface(display, s, EGL14.EGL_HEIGHT, v, 0);
        return v[0];
    }

    void destroy(EGLSurface s) {
        if (s != null && s != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, s);
        }
    }

    void release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
            // No eglTerminate: the display is shared with the system UI renderer in this process.
        }
        display = EGL14.EGL_NO_DISPLAY;
        context = EGL14.EGL_NO_CONTEXT;
    }
}
