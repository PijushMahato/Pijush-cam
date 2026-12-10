package com.buildwithpijush.cam;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

/** Camera UI widgets drawn on canvas (no image assets, so the APK stays small and sharp at any size). */
final class Ui {

    private Ui() {
    }

    static final int ACCENT = Views.ACCENT;
    static final Typeface COND_BOLD = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    static final Typeface COND = Typeface.create("sans-serif-condensed", Typeface.NORMAL);

    // ======================================================================== icons
    static final int IC_GEAR = 0, IC_LOOK = 1, IC_FLIP = 2, IC_INFO = 3, IC_CLOSE = 4, IC_TIMER = 5, IC_EDIT = 6;

    /** Line icon in a round touch target. Rotates with the phone (setRotation). */
    static final class IconView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int icon;
        private boolean on;
        private String badge;

        IconView(Context c, int icon) {
            super(c);
            this.icon = icon;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            bg.setColor(0x33FFFFFF);
            setClickable(true);
        }

        void setOn(boolean on) {
            this.on = on;
            invalidate();
        }

        void setBadge(String b) {
            badge = b;
            invalidate();
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, s = Math.min(w, h);
            bg.setColor(isPressed() ? 0x55FFFFFF : 0x26FFFFFF);
            c.drawCircle(cx, cy, s / 2f, bg);
            float u = s * 0.5f; // icon box half-size
            p.setStrokeWidth(Math.max(2f, s * 0.05f));
            p.setColor(on ? ACCENT : Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            switch (icon) {
                case IC_GEAR: {
                    float r = u * 0.38f;
                    c.drawCircle(cx, cy, r, p);
                    c.drawCircle(cx, cy, u * 0.14f, p);
                    for (int i = 0; i < 8; i++) {
                        double a = Math.PI * i / 4;
                        float ca = (float) Math.cos(a), sa = (float) Math.sin(a);
                        c.drawLine(cx + ca * r, cy + sa * r, cx + ca * u * 0.55f, cy + sa * u * 0.55f, p);
                    }
                    break;
                }
                case IC_LOOK: {
                    float r = u * 0.26f, d = u * 0.17f;
                    p.setColor(on ? ACCENT : 0xFFFF8A80);
                    c.drawCircle(cx, cy - d, r, p);
                    p.setColor(on ? ACCENT : 0xFF80D8FF);
                    c.drawCircle(cx - d, cy + d * 0.7f, r, p);
                    p.setColor(on ? ACCENT : 0xFFB9F6CA);
                    c.drawCircle(cx + d, cy + d * 0.7f, r, p);
                    break;
                }
                case IC_FLIP: {
                    float r = u * 0.4f;
                    RectF o = new RectF(cx - r, cy - r, cx + r, cy + r);
                    c.drawArc(o, 200, 140, false, p);
                    c.drawArc(o, 20, 140, false, p);
                    float ah = u * 0.14f;
                    // arrow heads
                    float ax = cx + r * (float) Math.cos(Math.toRadians(340)), ay = cy + r * (float) Math.sin(Math.toRadians(340));
                    c.drawLine(ax, ay, ax - ah, ay - ah * 0.2f, p);
                    c.drawLine(ax, ay, ax + ah * 0.1f, ay - ah, p);
                    float bx = cx + r * (float) Math.cos(Math.toRadians(160)), by = cy + r * (float) Math.sin(Math.toRadians(160));
                    c.drawLine(bx, by, bx + ah, by + ah * 0.2f, p);
                    c.drawLine(bx, by, bx - ah * 0.1f, by + ah, p);
                    break;
                }
                case IC_INFO: {
                    c.drawCircle(cx, cy, u * 0.42f, p);
                    c.drawLine(cx, cy - u * 0.02f, cx, cy + u * 0.22f, p);
                    c.drawPoint(cx, cy - u * 0.2f, p);
                    break;
                }
                case IC_CLOSE: {
                    float r = u * 0.28f;
                    c.drawLine(cx - r, cy - r, cx + r, cy + r, p);
                    c.drawLine(cx + r, cy - r, cx - r, cy + r, p);
                    break;
                }
                case IC_TIMER: {
                    c.drawCircle(cx, cy + u * 0.05f, u * 0.36f, p);
                    c.drawLine(cx, cy + u * 0.05f, cx, cy - u * 0.15f, p);
                    c.drawLine(cx - u * 0.12f, cy - u * 0.45f, cx + u * 0.12f, cy - u * 0.45f, p);
                    break;
                }
                case IC_EDIT: {
                    path.reset();
                    float r = u * 0.36f;
                    path.moveTo(cx - r, cy + r);
                    path.lineTo(cx - r + u * 0.1f, cy + r - u * 0.28f);
                    path.lineTo(cx + r - u * 0.1f, cy - r);
                    path.lineTo(cx + r, cy - r + u * 0.1f);
                    path.lineTo(cx - r + u * 0.28f, cy + r - u * 0.1f);
                    path.close();
                    c.drawPath(path, p);
                    break;
                }
                default:
                    break;
            }
            if (badge != null) {
                Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                t.setColor(ACCENT);
                t.setTextSize(s * 0.26f);
                t.setTypeface(COND_BOLD);
                t.setTextAlign(Paint.Align.CENTER);
                c.drawText(badge, cx, h - s * 0.04f, t);
            }
        }
    }

    // ======================================================================== ruler dial
    interface DialListener {
        void onDial(int index, boolean fromUser);
    }

    /**
     * Horizontal tick ruler: drag or fling, snaps to steps, ticks the haptic motor on every step
     * (like a real lens ring). Labels every few ticks, the selected value big in the middle.
     */
    static final class RulerDial extends View {
        private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint big = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final OverScroller scroller;
        private final float spacing, density;
        private final int touchSlop, minFling, maxFling;
        private String[] items = {"-"};
        private int index;
        private float offset;           // px, 0 = first item centred
        private float downX, lastX;
        private boolean dragging;
        private VelocityTracker vt;
        private DialListener listener;
        private int labelEvery = 3;
        private String auto;            // shown instead of value when the parameter is automatic

        RulerDial(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            spacing = 11 * density;
            scroller = new OverScroller(c, new DecelerateInterpolator(1.6f));
            ViewConfiguration vc = ViewConfiguration.get(c);
            touchSlop = vc.getScaledTouchSlop();
            minFling = vc.getScaledMinimumFlingVelocity();
            maxFling = vc.getScaledMaximumFlingVelocity();
            tick.setColor(Color.WHITE);
            tick.setStrokeCap(Paint.Cap.ROUND);
            label.setColor(0xAAFFFFFF);
            label.setTextSize(10.5f * density);
            label.setTypeface(COND);
            label.setTextAlign(Paint.Align.CENTER);
            big.setColor(ACCENT);
            big.setTextSize(17 * density);
            big.setTypeface(COND_BOLD);
            big.setTextAlign(Paint.Align.CENTER);
            setHapticFeedbackEnabled(true);
        }

        void setListener(DialListener l) {
            listener = l;
        }

        void setItems(String[] items, int index, int labelEvery) {
            this.items = items.length == 0 ? new String[]{"-"} : items;
            this.labelEvery = Math.max(1, labelEvery);
            scroller.forceFinished(true);
            this.index = clampIdx(index);
            offset = this.index * spacing;
            invalidate();
        }

        /** Programmatic change (no callback, no haptic). */
        void setIndex(int i) {
            if (dragging || !scroller.isFinished()) return;
            index = clampIdx(i);
            offset = index * spacing;
            invalidate();
        }

        void setAutoText(String a) {
            auto = a;
            invalidate();
        }

        int index() {
            return index;
        }

        private int clampIdx(int i) {
            return Math.max(0, Math.min(items.length - 1, i));
        }

        private void updateFromOffset(boolean fromUser) {
            float max = (items.length - 1) * spacing;
            offset = Math.max(0, Math.min(max, offset));
            int i = clampIdx(Math.round(offset / spacing));
            if (i != index) {
                index = i;
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (listener != null) listener.onDial(i, fromUser);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (vt == null) vt = VelocityTracker.obtain();
            vt.addMovement(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    scroller.forceFinished(true);
                    downX = lastX = e.getX();
                    dragging = false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float x = e.getX();
                    if (!dragging && Math.abs(x - downX) > touchSlop) dragging = true;
                    if (dragging) {
                        offset -= (x - lastX);
                        updateFromOffset(true);
                        invalidate();
                    }
                    lastX = x;
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (!dragging) {
                        // tap on a tick: jump there
                        float dx = e.getX() - getWidth() / 2f;
                        offset += dx;
                        updateFromOffset(true);
                        snap();
                    } else {
                        vt.computeCurrentVelocity(1000, maxFling);
                        float v = vt.getXVelocity();
                        if (Math.abs(v) > minFling) {
                            int max = Math.round((items.length - 1) * spacing);
                            scroller.fling(Math.round(offset), 0, Math.round(-v * 0.6f), 0, 0, max, 0, 0);
                            postInvalidateOnAnimation();
                        } else {
                            snap();
                        }
                    }
                    dragging = false;
                    vt.recycle();
                    vt = null;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    snap();
                    if (vt != null) {
                        vt.recycle();
                        vt = null;
                    }
                    return true;
                default:
                    return true;
            }
        }

        private void snap() {
            int target = Math.round(index * spacing);
            scroller.startScroll(Math.round(offset), 0, target - Math.round(offset), 0, 160);
            postInvalidateOnAnimation();
        }

        @Override
        public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                offset = scroller.getCurrX();
                updateFromOffset(true);
                if (scroller.isFinished() && Math.abs(offset - index * spacing) > 0.5f) snap();
                postInvalidateOnAnimation();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f;
            float baseY = h - 6 * density;
            String val = auto != null ? auto : items[index];
            c.drawText(val, cx, 19 * density, big);
            int first = (int) Math.floor((offset - cx) / spacing) - 1;
            int last = (int) Math.ceil((offset + cx) / spacing) + 1;
            for (int i = Math.max(0, first); i <= Math.min(items.length - 1, last); i++) {
                float x = cx + i * spacing - offset;
                float d = Math.abs(x - cx) / cx;
                int a = (int) (255 * Math.max(0.12f, 1f - d * d));
                boolean major = i % labelEvery == 0 || i == items.length - 1;
                tick.setAlpha(a);
                tick.setStrokeWidth((major ? 1.6f : 1.1f) * density);
                float th = (major ? 13 : 7) * density;
                c.drawLine(x, baseY, x, baseY - th, tick);
                if (major && i % labelEvery == 0 && Math.abs(x - cx) > 28 * density) {
                    label.setAlpha((int) (a * 0.75f));
                    c.drawText(items[i], x, baseY - 17 * density, label);
                }
            }
            tick.setAlpha(255);
            tick.setColor(ACCENT);
            tick.setStrokeWidth(2.4f * density);
            c.drawLine(cx, baseY + 3 * density, cx, baseY - 20 * density, tick);
            tick.setColor(Color.WHITE);
        }

        @Override
        protected void onMeasure(int wms, int hms) {
            int hh = Math.round(62 * density);
            setMeasuredDimension(MeasureSpec.getSize(wms), resolveSize(hh, hms));
        }
    }

    // ======================================================================== mode rail
    interface ModeListener {
        void onMode(int mode);
    }

    /** NIGHT · HDR+ · PHOTO · PRO · VIDEO · CINE: the selected mode slides to the centre. */
    static final class ModeRail extends View {
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density, gap;
        private String[] names = {};
        private float[] centers = {};
        private int selected;
        private float shown;          // centre x of the shown item in rail coordinates
        private ValueAnimator anim;
        private ModeListener listener;
        private float downX, downY;
        private boolean enabledRail = true;

        ModeRail(Context c, String[] names) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            gap = 26 * density;
            txt.setTextSize(13.5f * density);
            txt.setTypeface(COND_BOLD);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setLetterSpacing(0.08f);
            dot.setColor(ACCENT);
            setNames(names);
        }

        void setListener(ModeListener l) {
            listener = l;
        }

        void setRailEnabled(boolean e) {
            enabledRail = e;
            setAlpha(e ? 1f : 0.35f);
        }

        private void setNames(String[] n) {
            names = n;
            centers = new float[n.length];
            float x = 0;
            for (int i = 0; i < n.length; i++) {
                float tw = txt.measureText(n[i]);
                centers[i] = x + tw / 2f;
                x += tw + gap;
            }
        }

        void select(int m, boolean animate) {
            m = Math.max(0, Math.min(names.length - 1, m));
            selected = m;
            float target = centers[m];
            if (anim != null) anim.cancel();
            if (!animate || getWidth() == 0) {
                shown = target;
                invalidate();
                return;
            }
            anim = ValueAnimator.ofFloat(shown, target);
            anim.setDuration(220);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                shown = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        int selected() {
            return selected;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (!enabledRail) return true;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    return true;
                case MotionEvent.ACTION_UP: {
                    float dx = e.getX() - downX;
                    if (Math.abs(dx) > 30 * density && Math.abs(dx) > Math.abs(e.getY() - downY)) {
                        pick(selected + (dx < 0 ? 1 : -1));
                    } else {
                        float railX = e.getX() - getWidth() / 2f + shown;
                        int best = selected;
                        float bd = Float.MAX_VALUE;
                        for (int i = 0; i < centers.length; i++) {
                            float d = Math.abs(centers[i] - railX);
                            if (d < bd) {
                                bd = d;
                                best = i;
                            }
                        }
                        if (bd < 50 * density) pick(best);
                    }
                    return true;
                }
                default:
                    return true;
            }
        }

        private void pick(int m) {
            m = Math.max(0, Math.min(names.length - 1, m));
            if (m == selected) return;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (listener != null) listener.onMode(m);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float base = h / 2f + txt.getTextSize() * 0.35f;
            for (int i = 0; i < names.length; i++) {
                float x = w / 2f + centers[i] - shown;
                if (x < -100 * density || x > w + 100 * density) continue;
                float d = Math.abs(x - w / 2f) / (w / 2f);
                txt.setColor(i == selected ? ACCENT : Color.WHITE);
                txt.setAlpha(i == selected ? 255 : (int) (220 * Math.max(0.25f, 1f - d)));
                c.drawText(names[i], x, base, txt);
            }
            c.drawCircle(w / 2f, h - 4 * density, 2.2f * density, dot);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            shown = centers.length > 0 ? centers[selected] : 0;
        }
    }

    // ======================================================================== histogram
    static final class HistogramView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clip = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float[] smooth = new float[64];
        private final float radius;

        HistogramView(Context c) {
            super(c);
            radius = 6 * c.getResources().getDisplayMetrics().density;
            fill.setColor(0xCCFFFFFF);
            bg.setColor(0x66000000);
            clip.setColor(0xFFFF5252);
        }

        void setData(int[] hist) {
            if (hist == null || hist.length != smooth.length) return;
            float max = 1;
            for (int i = 1; i < hist.length - 1; i++) max = Math.max(max, hist[i]);
            for (int i = 0; i < hist.length; i++) {
                float v = Math.min(1f, (float) Math.sqrt(hist[i] / max));
                smooth[i] = smooth[i] * 0.4f + v * 0.6f;
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            c.drawRoundRect(new RectF(0, 0, w, h), radius, radius, bg);
            float pad = 3 * radius / 6f * 2;
            float iw = w - 2 * pad, ih = h - 2 * pad;
            path.reset();
            path.moveTo(pad, h - pad);
            for (int i = 0; i < smooth.length; i++) {
                path.lineTo(pad + iw * i / (smooth.length - 1f), h - pad - ih * smooth[i]);
            }
            path.lineTo(w - pad, h - pad);
            path.close();
            c.drawPath(path, fill);
            if (smooth[smooth.length - 1] > 0.5f) c.drawRect(w - pad - 3, pad, w - pad, h - pad, clip);
            if (smooth[0] > 0.5f) c.drawRect(pad, pad, pad + 3, h - pad, clip);
        }
    }

    // ======================================================================== gallery thumbnail
    static final class ThumbView extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint empty = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Bitmap bmp;
        private float pop = 1f;

        ThumbView(Context c) {
            super(c);
            float d = c.getResources().getDisplayMetrics().density;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(2 * d);
            ring.setColor(Color.WHITE);
            empty.setColor(0x33FFFFFF);
            setClickable(true);
        }

        void setBitmap(Bitmap b) {
            bmp = b;
            if (b != null) {
                img.setShader(new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                ValueAnimator a = ValueAnimator.ofFloat(0.6f, 1f);
                a.setDuration(260);
                a.setInterpolator(new DecelerateInterpolator());
                a.addUpdateListener(v -> {
                    pop = (float) v.getAnimatedValue();
                    invalidate();
                });
                a.start();
            } else {
                img.setShader(null);
            }
            invalidate();
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float r = Math.min(w, h) / 2f - ring.getStrokeWidth();
            float cx = w / 2f, cy = h / 2f;
            float rr = r * pop * (isPressed() ? 0.92f : 1f);
            if (bmp != null && img.getShader() != null) {
                Matrix m = new Matrix();
                float s = Math.max(2 * rr / bmp.getWidth(), 2 * rr / bmp.getHeight());
                m.setScale(s, s);
                m.postTranslate(cx - bmp.getWidth() * s / 2f, cy - bmp.getHeight() * s / 2f);
                img.getShader().setLocalMatrix(m);
                c.drawCircle(cx, cy, rr, img);
            } else {
                c.drawCircle(cx, cy, rr, empty);
            }
            c.drawCircle(cx, cy, rr, ring);
        }
    }

    /** Rotates views to stay upright when the phone turns (the screen itself is locked to portrait). */
    static void rotateUpright(int deviceOrient, View... views) {
        float target = -deviceOrient;
        for (View v : views) {
            if (v == null) continue;
            float cur = v.getRotation();
            float t = target;
            while (t - cur > 180) t -= 360;
            while (t - cur < -180) t += 360;
            v.animate().rotation(t).setDuration(250).start();
        }
    }
}
