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

    /**
     * Rule-of-thirds grid, cinema crop matte, horizon level, tap-to-focus ring (yellow = AE/AF lock)
     * and capture flash. The screen is locked to portrait and the camera image keeps the sensor's
     * long side vertical, so a widescreen crop (which cuts the sensor's short side) always shows
     * as bars on the LEFT and RIGHT here. Turn the phone sideways and they become top/bottom bars.
     */
    static final class OverlayView extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint matte = new Paint();
        private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flashPaint = new Paint();
        private final Paint level = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint lockTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float radius, density;
        private boolean grid = true;
        private float matteRatio = 0f;    // 0 = none, else width:height of the recorded frame (2.40, 1.85)
        private boolean levelOn;
        private float roll;               // degrees, screen-space angle of the horizon
        private boolean locked;
        private float fx = -1, fy = -1;
        private long focusAt, flashAt;

        OverlayView(Context c, int strokePx, int radiusPx) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            line.setColor(0x55FFFFFF);
            line.setStrokeWidth(strokePx);
            ring.setColor(ACCENT);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(strokePx * 2);
            matte.setColor(0xF0000000);
            frame.setStyle(Paint.Style.STROKE);
            frame.setStrokeWidth(strokePx);
            frame.setColor(0x88FFFFFF);
            flashPaint.setColor(Color.BLACK);
            level.setStrokeWidth(strokePx * 2);
            level.setStrokeCap(Paint.Cap.ROUND);
            lockTxt.setColor(0xFFFFD54F);
            lockTxt.setTextSize(12 * density);
            lockTxt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            lockTxt.setTextAlign(Paint.Align.CENTER);
            radius = radiusPx;
        }

        void setGrid(boolean g) {
            grid = g;
            invalidate();
        }

        void setMatte(float ratio) {
            matteRatio = ratio;
            invalidate();
        }

        void setLevel(boolean on) {
            levelOn = on;
            invalidate();
        }

        /** @param deg horizon angle on screen (0 = level in portrait, 90 = level in landscape) */
        void setRoll(float deg) {
            roll = deg;
            if (levelOn) invalidate();
        }

        void showFocus(float x, float y, boolean lock) {
            fx = x;
            fy = y;
            locked = lock;
            focusAt = SystemClock.uptimeMillis();
            invalidate();
        }

        void clearLock() {
            if (locked) {
                locked = false;
                invalidate();
            }
        }

        void flash() {
            flashAt = SystemClock.uptimeMillis();
            invalidate();
        }

        /** Visible picture area inside the matte (view coordinates). */
        RectF pictureRect() {
            int w = getWidth(), h = getHeight();
            if (matteRatio <= 0f) return new RectF(0, 0, w, h);
            float inner = Math.min(w, h / matteRatio);
            float bar = (w - inner) / 2f;
            return new RectF(bar, 0, w - bar, h);
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            RectF pic = pictureRect();
            if (matteRatio > 0f) {
                c.drawRect(0, 0, pic.left, h, matte);
                c.drawRect(pic.right, 0, w, h, matte);
                c.drawLine(pic.left, 0, pic.left, h, frame);
                c.drawLine(pic.right, 0, pic.right, h, frame);
            }
            if (grid) {
                float gw = pic.width(), x0 = pic.left;
                c.drawLine(x0 + gw / 3f, 0, x0 + gw / 3f, h, line);
                c.drawLine(x0 + 2 * gw / 3f, 0, x0 + 2 * gw / 3f, h, line);
                c.drawLine(x0, h / 3f, x0 + gw, h / 3f, line);
                c.drawLine(x0, 2 * h / 3f, x0 + gw, 2 * h / 3f, line);
            }
            if (levelOn && !Float.isNaN(roll)) {
                // snap reference to the nearest 0/90 deg, show the error from it
                float ref = Math.round(roll / 90f) * 90f;
                float err = roll - ref;
                boolean ok = Math.abs(err) < 1.0f;
                float cx = pic.centerX(), cy = h / 2f;
                float len = Math.min(pic.width(), h) * 0.22f;
                double a = Math.toRadians(roll);
                float dx = (float) Math.cos(a) * len, dy = (float) Math.sin(a) * len;
                level.setColor(ok ? ACCENT : 0xCCFFFFFF);
                c.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, level);
                double ar = Math.toRadians(ref);
                float rx = (float) Math.cos(ar), ry = (float) Math.sin(ar);
                level.setColor(0x88FFFFFF);
                c.drawLine(cx - rx * (len + 24 * density), cy - ry * (len + 24 * density),
                        cx - rx * (len + 8 * density), cy - ry * (len + 8 * density), level);
                c.drawLine(cx + rx * (len + 8 * density), cy + ry * (len + 8 * density),
                        cx + rx * (len + 24 * density), cy + ry * (len + 24 * density), level);
            }
            long now = SystemClock.uptimeMillis();
            boolean animate = false;
            long fAge = now - focusAt;
            if (fx >= 0 && (locked || fAge < 1500)) {
                float s = fAge < 200 ? 1.4f - 0.4f * fAge / 200f : 1f;
                ring.setColor(locked ? 0xFFFFD54F : ACCENT);
                ring.setAlpha(!locked && fAge > 1100 ? (int) (255 * (1500 - fAge) / 400f) : 255);
                c.drawCircle(fx, fy, radius * s, ring);
                if (locked) c.drawText("AE/AF LOCK", fx, fy - radius - 8 * density, lockTxt);
                if (fAge < 1500) animate = true;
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
