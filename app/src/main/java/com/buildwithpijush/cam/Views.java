package com.buildwithpijush.cam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/** Small custom views used by the camera screen. */
final class Views {

    private Views() {
    }

    static final int ACCENT = 0xFFFF7A1A;

    /** Rule-of-thirds grid, 2.39:1 cinema guides, tap-to-focus ring and capture flash. */
    static final class OverlayView extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shade = new Paint();
        private final Paint flashPaint = new Paint();
        private final float radius;
        private boolean grid = true;
        private boolean cinemaGuides = false;
        private int deviceOrient = 0;
        private float fx = -1, fy = -1;
        private long focusAt, flashAt;

        OverlayView(Context c, int strokePx, int radiusPx) {
            super(c);
            line.setColor(0x55FFFFFF);
            line.setStrokeWidth(strokePx);
            ring.setColor(ACCENT);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(strokePx * 2);
            shade.setColor(0x99000000);
            flashPaint.setColor(Color.BLACK);
            radius = radiusPx;
        }

        void setGrid(boolean g) {
            grid = g;
            invalidate();
        }

        void setCinemaGuides(boolean on) {
            cinemaGuides = on;
            invalidate();
        }

        void setDeviceOrientation(int o) {
            if (o != deviceOrient) {
                deviceOrient = o;
                if (cinemaGuides) invalidate();
            }
        }

        void showFocus(float x, float y) {
            fx = x;
            fy = y;
            focusAt = SystemClock.uptimeMillis();
            invalidate();
        }

        void flash() {
            flashAt = SystemClock.uptimeMillis();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (cinemaGuides) {
                // 2.39:1 frame. Phone sideways: the frame's long side runs along the view's height.
                if (deviceOrient == 90 || deviceOrient == 270) {
                    float inner = h / 2.39f;
                    float bar = Math.max(0f, (w - inner) / 2f);
                    c.drawRect(0, 0, bar, h, shade);
                    c.drawRect(w - bar, 0, w, h, shade);
                } else {
                    float inner = w / 2.39f;
                    float bar = Math.max(0f, (h - inner) / 2f);
                    c.drawRect(0, 0, w, bar, shade);
                    c.drawRect(0, h - bar, w, h, shade);
                }
            }
            if (grid) {
                c.drawLine(w / 3f, 0, w / 3f, h, line);
                c.drawLine(2 * w / 3f, 0, 2 * w / 3f, h, line);
                c.drawLine(0, h / 3f, w, h / 3f, line);
                c.drawLine(0, 2 * h / 3f, w, 2 * h / 3f, line);
            }
            long now = SystemClock.uptimeMillis();
            boolean animate = false;
            long fAge = now - focusAt;
            if (fx >= 0 && fAge < 1500) {
                float s = fAge < 200 ? 1.4f - 0.4f * fAge / 200f : 1f;
                ring.setAlpha(fAge > 1100 ? (int) (255 * (1500 - fAge) / 400f) : 255);
                c.drawCircle(fx, fy, radius * s, ring);
                animate = true;
            }
            long flAge = now - flashAt;
            if (flAge < 180) {
                flashPaint.setAlpha((int) (200 * (180 - flAge) / 180f));
                c.drawRect(0, 0, w, h, flashPaint);
                animate = true;
            }
            if (animate) postInvalidateOnAnimation();
        }
    }

    /** Shutter: white = photo, red circle = video ready, red square = recording, dim = busy. */
    static final class ShutterView extends View {
        private final Paint outer = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float stroke;
        private boolean video, rec, busy;

        ShutterView(Context c, int strokePx) {
            super(c);
            stroke = strokePx;
            outer.setStyle(Paint.Style.STROKE);
            outer.setStrokeWidth(strokePx);
            outer.setColor(Color.WHITE);
            setClickable(true);
        }

        void setState(boolean video, boolean rec, boolean busy) {
            this.video = video;
            this.rec = rec;
            this.busy = busy;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - stroke;
            outer.setColor(busy ? ACCENT : Color.WHITE);
            c.drawCircle(cx, cy, r, outer);
            inner.setColor(video ? 0xFFE53935 : Color.WHITE);
            if (isPressed() || busy) inner.setAlpha(busy ? 90 : 170);
            if (rec) {
                float s = r * 0.45f;
                c.drawRoundRect(new RectF(cx - s, cy - s, cx + s, cy + s), s * 0.25f, s * 0.25f, inner);
            } else {
                c.drawCircle(cx, cy, r - stroke * 2f, inner);
            }
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }
    }
}
