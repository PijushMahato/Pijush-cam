package com.buildwithpijush.cam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.Locale;

/** Editor widgets drawn on canvas: sliders, tone curve, colour wheels, swatches, crop box, timeline, scopes. */
final class EditUi {

    private EditUi() {
    }

    static final int ACCENT = 0xFFFF7A1A;
    static final Typeface BOLD = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    static final Typeface REG = Typeface.create("sans-serif", Typeface.NORMAL);

    interface ValueListener {
        void onValue(float v, boolean done);
    }

    // ======================================================================== slider
    /**
     * Lightroom-style slider: label + value on top, thin track; drag anywhere (relative, so fine
     * moves are easy), double-tap to reset. Bipolar sliders fill from the centre.
     */
    static final class EditSlider extends View {
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG), val = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private final String label;
        private final float min, max, def, step;
        private final int decimals;
        private final String suffix;
        private final float display;     // shown value = v * display
        private float value;
        private int[] gradient;
        private ValueListener listener;
        private float downX, downV, lastX;
        private boolean dragging;
        private long lastTap;

        EditSlider(Context c, String label, float min, float max, float def, float value, float display, int decimals, String suffix) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            this.label = label;
            this.min = min;
            this.max = max;
            this.def = def;
            this.value = value;
            this.display = display;
            this.decimals = decimals;
            this.suffix = suffix;
            this.step = (max - min) / 1000f;
            txt.setColor(0xE6FFFFFF);
            txt.setTextSize(13.5f * d);
            txt.setTypeface(REG);
            val.setTextSize(13.5f * d);
            val.setTypeface(BOLD);
            val.setTextAlign(Paint.Align.RIGHT);
            track.setStrokeWidth(3f * d);
            track.setStrokeCap(Paint.Cap.ROUND);
            fill.setStrokeWidth(3f * d);
            fill.setStrokeCap(Paint.Cap.ROUND);
            fill.setColor(ACCENT);
            knob.setColor(Color.WHITE);
            setHapticFeedbackEnabled(true);
        }

        void setListener(ValueListener l) {
            listener = l;
        }

        void setGradient(int... colors) {
            gradient = colors;
            invalidate();
        }

        void setValue(float v) {
            value = Math.max(min, Math.min(max, v));
            invalidate();
        }

        float value() {
            return value;
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Math.round(54 * d));
        }

        private float trackL() {
            return 14 * d;
        }

        private float trackR() {
            return getWidth() - 14 * d;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    long now = SystemClock.uptimeMillis();
                    if (now - lastTap < 280) {
                        value = def;
                        invalidate();
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        if (listener != null) listener.onValue(value, true);
                        lastTap = 0;
                        return true;
                    }
                    lastTap = now;
                    downX = lastX = e.getX();
                    downV = value;
                    dragging = false;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    float x = e.getX();
                    if (!dragging && Math.abs(x - downX) > 6 * d) {
                        dragging = true;
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging) {
                        float span = trackR() - trackL();
                        float nv = Math.max(min, Math.min(max, downV + (x - downX) / span * (max - min)));
                        // gentle detent at the default
                        if (Math.abs(nv - def) < (max - min) * 0.012f) nv = def;
                        if (nv != value) {
                            if ((nv == def) != (value == def) && nv == def) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            value = nv;
                            invalidate();
                            if (listener != null) listener.onValue(value, false);
                        }
                    }
                    lastX = x;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging && listener != null) listener.onValue(value, true);
                    dragging = false;
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float ty = 20 * d;
            c.drawText(label, trackL(), ty, txt);
            float shown = value * display;
            String vs = decimals == 0 ? String.valueOf(Math.round(shown)) : String.format(Locale.US, "%." + decimals + "f", shown);
            if (min < 0 && shown > 0 && decimals >= 0) vs = "+" + vs;
            val.setColor(value != def ? ACCENT : 0x99FFFFFF);
            c.drawText(vs + suffix, trackR(), ty, val);
            float y = 40 * d, l = trackL(), r = trackR();
            if (gradient != null) {
                track.setShader(new LinearGradient(l, 0, r, 0, gradient, null, Shader.TileMode.CLAMP));
                track.setAlpha(230);
            } else {
                track.setShader(null);
                track.setColor(0x40FFFFFF);
            }
            c.drawLine(l, y, r, y, track);
            float px = l + (value - min) / (max - min) * (r - l);
            if (gradient == null) {
                float from = min < 0 && max > 0 ? l + (0 - min) / (max - min) * (r - l) : l;
                if (Math.abs(px - from) > 0.5f) c.drawLine(from, y, px, y, fill);
            }
            if (min < 0 && max > 0) {
                float cx = l + (0 - min) / (max - min) * (r - l);
                knob.setColor(0x80FFFFFF);
                c.drawCircle(cx, y, 2.2f * d, knob);
            }
            knob.setColor(Color.WHITE);
            c.drawCircle(px, y, (dragging ? 9f : 7.5f) * d, knob);
        }
    }

    // ======================================================================== tone curve
    interface CurveListener {
        void onCurve(float[] pts, boolean done);
    }

    /** Point curve editor: drag points, tap empty space to add, double-tap a point to remove it. */
    static final class CurveView extends View {
        private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG), hist = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ghost = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private float[] pts = Develop.ident();
        private int color = Color.WHITE;
        private CurveListener listener;
        private int drag = -1;
        private long lastTap;
        private int lastTapIdx = -1;
        private float[] histo;
        private Develop.Curve preview;

        CurveView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            grid.setColor(0x30FFFFFF);
            grid.setStrokeWidth(d);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(2.2f * d);
            pt.setStyle(Paint.Style.FILL);
            hist.setColor(0x22FFFFFF);
            ghost.setColor(0x40FFFFFF);
            ghost.setStrokeWidth(d);
        }

        void set(float[] p, int color) {
            pts = p.clone();
            this.color = color;
            preview = new Develop.Curve(pts);
            invalidate();
        }

        void setHistogram(float[] h) {
            histo = h;
            invalidate();
        }

        void setListener(CurveListener l) {
            listener = l;
        }

        @Override
        protected void onMeasure(int w, int h) {
            int wd = MeasureSpec.getSize(w);
            setMeasuredDimension(wd, Math.min(wd, Math.round(250 * d)));
        }

        private RectF box() {
            float pad = 12 * d;
            float s = Math.min(getWidth(), getHeight()) - 2 * pad;
            float l = (getWidth() - s) / 2f;
            return new RectF(l, pad, l + s, pad + s);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            RectF b = box();
            float x = (e.getX() - b.left) / b.width(), y = 1f - (e.getY() - b.top) / b.height();
            x = Math.max(0f, Math.min(1f, x));
            y = Math.max(0f, Math.min(1f, y));
            int n = pts.length / 2;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    int near = -1;
                    float best = (26 * d) / b.width();
                    for (int i = 0; i < n; i++) {
                        float dx = pts[i * 2] - x, dy = pts[i * 2 + 1] - y;
                        float dd = (float) Math.sqrt(dx * dx + dy * dy);
                        if (dd < best) {
                            best = dd;
                            near = i;
                        }
                    }
                    long now = SystemClock.uptimeMillis();
                    if (near >= 0 && near == lastTapIdx && now - lastTap < 300 && near > 0 && near < n - 1) {
                        remove(near);
                        lastTapIdx = -1;
                        drag = -1;
                        if (listener != null) listener.onCurve(pts.clone(), true);
                        return true;
                    }
                    lastTap = now;
                    lastTapIdx = near;
                    if (near < 0 && n < 12) near = insert(x, y);
                    drag = near;
                    if (drag >= 0) move(drag, x, y);
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (drag >= 0) move(drag, x, y);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (drag >= 0 && listener != null) listener.onCurve(pts.clone(), true);
                    drag = -1;
                    return true;
                default:
                    return true;
            }
        }

        private int insert(float x, float y) {
            int n = pts.length / 2;
            int at = n - 1;
            for (int i = 0; i < n; i++) {
                if (pts[i * 2] > x) {
                    at = i;
                    break;
                }
            }
            if (at == 0) at = 1;
            float[] np = new float[pts.length + 2];
            System.arraycopy(pts, 0, np, 0, at * 2);
            np[at * 2] = x;
            np[at * 2 + 1] = new Develop.Curve(pts).eval(x);
            System.arraycopy(pts, at * 2, np, at * 2 + 2, pts.length - at * 2);
            pts = np;
            return at;
        }

        private void remove(int i) {
            float[] np = new float[pts.length - 2];
            System.arraycopy(pts, 0, np, 0, i * 2);
            System.arraycopy(pts, i * 2 + 2, np, i * 2, pts.length - i * 2 - 2);
            pts = np;
            preview = new Develop.Curve(pts);
            invalidate();
        }

        private void move(int i, float x, float y) {
            int n = pts.length / 2;
            if (i == 0) x = Math.min(x, pts[2] - 0.02f);
            else if (i == n - 1) x = Math.max(x, pts[(n - 2) * 2] + 0.02f);
            else x = Math.max(pts[(i - 1) * 2] + 0.02f, Math.min(pts[(i + 1) * 2] - 0.02f, x));
            pts[i * 2] = Math.max(0f, Math.min(1f, x));
            pts[i * 2 + 1] = y;
            preview = new Develop.Curve(pts);
            invalidate();
            if (listener != null) listener.onCurve(pts.clone(), false);
        }

        @Override
        protected void onDraw(Canvas c) {
            RectF b = box();
            if (histo != null) {
                Path hp = new Path();
                hp.moveTo(b.left, b.bottom);
                for (int i = 0; i < histo.length; i++) {
                    hp.lineTo(b.left + b.width() * i / (histo.length - 1f), b.bottom - b.height() * histo[i]);
                }
                hp.lineTo(b.right, b.bottom);
                hp.close();
                c.drawPath(hp, hist);
            }
            for (int k = 0; k <= 4; k++) {
                float gx = b.left + b.width() * k / 4f, gy = b.top + b.height() * k / 4f;
                c.drawLine(gx, b.top, gx, b.bottom, grid);
                c.drawLine(b.left, gy, b.right, gy, grid);
            }
            c.drawLine(b.left, b.bottom, b.right, b.top, ghost);
            if (preview == null) preview = new Develop.Curve(pts);
            Path p = new Path();
            for (int i = 0; i <= 100; i++) {
                float x = i / 100f, y = Math.max(0f, Math.min(1f, preview.eval(x)));
                float px = b.left + x * b.width(), py = b.bottom - y * b.height();
                if (i == 0) p.moveTo(px, py);
                else p.lineTo(px, py);
            }
            line.setColor(color);
            c.drawPath(p, line);
            for (int i = 0; i < pts.length / 2; i++) {
                float px = b.left + pts[i * 2] * b.width(), py = b.bottom - pts[i * 2 + 1] * b.height();
                pt.setColor(i == drag ? ACCENT : Color.WHITE);
                c.drawCircle(px, py, 6.5f * d, pt);
            }
        }
    }

    // ======================================================================== colour wheel
    interface WheelListener {
        void onWheel(float hue, float sat, boolean done);
    }

    /** Hue/saturation pad: angle = hue, distance = amount. Double-tap resets to the centre. */
    static final class WheelView extends View {
        private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint puck = new Paint(Paint.ANTI_ALIAS_FLAG), lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private float hue, sat;
        private String label = "";
        private WheelListener listener;
        private long lastTap;

        WheelView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(1.5f * d);
            ring.setColor(0x66FFFFFF);
            puck.setStyle(Paint.Style.STROKE);
            puck.setStrokeWidth(2.5f * d);
            lbl.setColor(0xCCFFFFFF);
            lbl.setTextSize(12 * d);
            lbl.setTypeface(BOLD);
            lbl.setTextAlign(Paint.Align.CENTER);
        }

        void set(float hue, float sat, String label) {
            this.hue = hue;
            this.sat = sat;
            this.label = label;
            invalidate();
        }

        void setListener(WheelListener l) {
            listener = l;
        }

        @Override
        protected void onMeasure(int w, int h) {
            int s = Math.min(MeasureSpec.getSize(w), Math.round(210 * d));
            setMeasuredDimension(MeasureSpec.getSize(w), s);
        }

        private float radius() {
            return Math.min(getWidth(), getHeight()) / 2f - 16 * d;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = radius();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    long now = SystemClock.uptimeMillis();
                    if (now - lastTap < 280) {
                        sat = 0;
                        invalidate();
                        if (listener != null) listener.onWheel(hue, 0, true);
                        lastTap = 0;
                        return true;
                    }
                    lastTap = now;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    // distance is squared so small, subtle tints are easy to dial in
                    float dx = e.getX() - cx, dy = e.getY() - cy;
                    float dist = (float) Math.sqrt(dx * dx + dy * dy) / r;
                    sat = Math.min(1f, dist * dist);
                    hue = (float) ((Math.toDegrees(Math.atan2(-dy, dx)) + 360) % 360);
                    invalidate();
                    if (listener != null) listener.onWheel(hue, sat, false);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (listener != null) listener.onWheel(hue, sat, true);
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = radius();
            int[] cols = new int[7];
            for (int i = 0; i < 7; i++) {
                cols[i] = Color.HSVToColor(new float[]{(360f - i * 60f) % 360f, 0.85f, 0.85f});
            }
            Shader sweep = new SweepGradient(cx, cy, cols, null);
            Shader rad = new RadialGradient(cx, cy, r, 0xFF3A3A3A, 0x003A3A3A, Shader.TileMode.CLAMP);
            disc.setShader(new ComposeShader(sweep, rad, PorterDuff.Mode.SRC_OVER));
            c.drawCircle(cx, cy, r, disc);
            c.drawCircle(cx, cy, r, ring);
            c.drawCircle(cx, cy, r * 0.5f, ring);
            float dist = (float) Math.sqrt(sat) * r;
            double a = Math.toRadians(hue);
            float px = cx + (float) Math.cos(a) * dist, py = cy - (float) Math.sin(a) * dist;
            puck.setColor(Color.WHITE);
            c.drawCircle(px, py, 9 * d, puck);
            c.drawText(label, cx, getHeight() - 2 * d, lbl);
        }
    }

    // ======================================================================== HSL swatches
    interface IndexListener {
        void onIndex(int i);
    }

    static final class SwatchRow extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), sel = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private int selected;
        private IndexListener listener;

        SwatchRow(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            sel.setStyle(Paint.Style.STROKE);
            sel.setStrokeWidth(2.5f * d);
            sel.setColor(Color.WHITE);
        }

        void setSelected(int i) {
            selected = i;
            invalidate();
        }

        void setListener(IndexListener l) {
            listener = l;
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Math.round(48 * d));
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                int i = (int) (e.getX() / (getWidth() / 8f));
                i = Math.max(0, Math.min(7, i));
                selected = i;
                invalidate();
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (listener != null) listener.onIndex(i);
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            float cell = getWidth() / 8f, cy = getHeight() / 2f;
            for (int i = 0; i < 8; i++) {
                float cx = cell * (i + 0.5f);
                p.setColor(Develop.BAND_COLOR[i]);
                c.drawCircle(cx, cy, 13 * d, p);
                if (i == selected) c.drawCircle(cx, cy, 17.5f * d, sel);
            }
        }
    }

    // ======================================================================== crop box
    interface CropListener {
        void onCrop(float l, float t, float r, float b, boolean done);
    }

    /** Crop rectangle over the preview: drag corners / edges / inside; optional fixed aspect. */
    static final class CropView extends View {
        private final Paint dim = new Paint(), frame = new Paint(Paint.ANTI_ALIAS_FLAG), corner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thirds = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private final RectF img = new RectF();   // where the picture is on screen
        private float l = 0, t = 0, r = 1, b = 1;
        private float aspect = 0f;               // output w/h, 0 = free
        private float imgAspect = 1f;            // picture w/h
        private int mode = -1;                   // 0..3 corners, 4..7 edges, 8 move
        private float sx, sy, sl, st, sr, sb;
        private CropListener listener;

        CropView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            dim.setColor(0xA0000000);
            frame.setStyle(Paint.Style.STROKE);
            frame.setStrokeWidth(1.5f * d);
            frame.setColor(Color.WHITE);
            corner.setStyle(Paint.Style.STROKE);
            corner.setStrokeWidth(4f * d);
            corner.setColor(Color.WHITE);
            thirds.setColor(0x60FFFFFF);
            thirds.setStrokeWidth(d);
        }

        void setImageRect(RectF r, float imgAspect) {
            img.set(r);
            this.imgAspect = imgAspect;
            invalidate();
        }

        void setCrop(float l, float t, float r, float b) {
            this.l = l;
            this.t = t;
            this.r = r;
            this.b = b;
            invalidate();
        }

        void setAspect(float a) {
            aspect = a;
        }

        void setListener(CropListener lst) {
            listener = lst;
        }

        private float X(float v) {
            return img.left + v * img.width();
        }

        private float Y(float v) {
            return img.top + v * img.height();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float tol = 28 * d;
                    float[][] pts = {{X(l), Y(t)}, {X(r), Y(t)}, {X(r), Y(b)}, {X(l), Y(b)}};
                    mode = -1;
                    for (int i = 0; i < 4; i++) {
                        if (Math.abs(x - pts[i][0]) < tol && Math.abs(y - pts[i][1]) < tol) mode = i;
                    }
                    if (mode < 0) {
                        if (Math.abs(y - Y(t)) < tol && x > X(l) && x < X(r)) mode = 4;
                        else if (Math.abs(x - X(r)) < tol && y > Y(t) && y < Y(b)) mode = 5;
                        else if (Math.abs(y - Y(b)) < tol && x > X(l) && x < X(r)) mode = 6;
                        else if (Math.abs(x - X(l)) < tol && y > Y(t) && y < Y(b)) mode = 7;
                        else if (x > X(l) && x < X(r) && y > Y(t) && y < Y(b)) mode = 8;
                    }
                    if (mode < 0) return false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    sx = x;
                    sy = y;
                    sl = l;
                    st = t;
                    sr = r;
                    sb = b;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (mode < 0) return false;
                    float dx = (x - sx) / img.width(), dy = (y - sy) / img.height();
                    float nl = sl, nt = st, nr = sr, nb = sb;
                    final float min = 0.08f;
                    if (mode == 8) {
                        float w = sr - sl, h = sb - st;
                        nl = Math.max(0f, Math.min(1f - w, sl + dx));
                        nt = Math.max(0f, Math.min(1f - h, st + dy));
                        nr = nl + w;
                        nb = nt + h;
                    } else {
                        if (mode == 0 || mode == 3 || mode == 7) nl = Math.max(0f, Math.min(sr - min, sl + dx));
                        if (mode == 1 || mode == 2 || mode == 5) nr = Math.min(1f, Math.max(sl + min, sr + dx));
                        if (mode == 0 || mode == 1 || mode == 4) nt = Math.max(0f, Math.min(sb - min, st + dy));
                        if (mode == 2 || mode == 3 || mode == 6) nb = Math.min(1f, Math.max(st + min, sb + dy));
                        if (aspect > 0f) {
                            // keep the aspect: width (in picture units) drives the height
                            float wPix = (nr - nl) * imgAspect;
                            float hN = wPix / aspect;
                            if (mode == 4 || mode == 6) {          // vertical edge drag: height drives width
                                float wN = (nb - nt) * aspect / imgAspect;
                                float cx = (nl + nr) / 2f;
                                nl = cx - wN / 2f;
                                nr = cx + wN / 2f;
                            } else if (mode == 0 || mode == 1) {
                                nt = nb - hN;
                            } else {
                                nb = nt + hN;
                            }
                            if (nl < 0 || nr > 1 || nt < 0 || nb > 1) return true; // would leave the picture
                        }
                    }
                    l = nl;
                    t = nt;
                    r = nr;
                    b = nb;
                    invalidate();
                    if (listener != null) listener.onCrop(l, t, r, b, false);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mode >= 0 && listener != null) listener.onCrop(l, t, r, b, true);
                    mode = -1;
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            if (img.width() <= 0) return;
            float L = X(l), T = Y(t), R = X(r), B = Y(b);
            c.drawRect(img.left, img.top, img.right, T, dim);
            c.drawRect(img.left, B, img.right, img.bottom, dim);
            c.drawRect(img.left, T, L, B, dim);
            c.drawRect(R, T, img.right, B, dim);
            c.drawRect(L, T, R, B, frame);
            for (int k = 1; k <= 2; k++) {
                c.drawLine(L + (R - L) * k / 3f, T, L + (R - L) * k / 3f, B, thirds);
                c.drawLine(L, T + (B - T) * k / 3f, R, T + (B - T) * k / 3f, thirds);
            }
            float a = 16 * d;
            c.drawLine(L, T, L + a, T, corner);
            c.drawLine(L, T, L, T + a, corner);
            c.drawLine(R, T, R - a, T, corner);
            c.drawLine(R, T, R, T + a, corner);
            c.drawLine(L, B, L + a, B, corner);
            c.drawLine(L, B, L, B - a, corner);
            c.drawLine(R, B, R - a, B, corner);
            c.drawLine(R, B, R, B - a, corner);
        }
    }

    // ======================================================================== timeline
    interface TimelineListener {
        void onScrub(long us, boolean done);

        void onTrim(long startUs, long endUs, boolean done);
    }

    /** Video strip with thumbnails, trim handles and the playhead. */
    static final class TimelineView extends View {
        private final Paint bg = new Paint(), handle = new Paint(Paint.ANTI_ALIAS_FLAG), dim = new Paint();
        private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG), border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private Bitmap[] thumbs = new Bitmap[0];
        private long duration = 1, start = 0, end = 1, pos = 0;
        private int drag = -1; // 0 start, 1 end, 2 scrub
        private TimelineListener listener;

        TimelineView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            bg.setColor(0xFF1A1A1A);
            handle.setColor(ACCENT);
            dim.setColor(0xB0000000);
            head.setColor(Color.WHITE);
            head.setStrokeWidth(2.5f * d);
            border.setStyle(Paint.Style.STROKE);
            border.setColor(ACCENT);
            border.setStrokeWidth(2.5f * d);
        }

        void setThumbs(Bitmap[] t) {
            thumbs = t;
            invalidate();
        }

        void setRange(long durationUs, long startUs, long endUs) {
            duration = Math.max(1, durationUs);
            start = startUs;
            end = endUs <= 0 ? durationUs : endUs;
            invalidate();
        }

        void setPosition(long us) {
            pos = us;
            invalidate();
        }

        void setListener(TimelineListener l) {
            listener = l;
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Math.round(52 * d));
        }

        private float px(long us) {
            float l = 14 * d, r = getWidth() - 14 * d;
            return l + (r - l) * us / (float) duration;
        }

        private long us(float x) {
            float l = 14 * d, r = getWidth() - 14 * d;
            return (long) (Math.max(0f, Math.min(1f, (x - l) / (r - l))) * duration);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    if (Math.abs(x - px(start)) < 22 * d) drag = 0;
                    else if (Math.abs(x - px(end)) < 22 * d) drag = 1;
                    else drag = 2;
                    // fall through to move
                case MotionEvent.ACTION_MOVE: {
                    long u = us(x);
                    long minLen = Math.min(duration / 4, 300_000);
                    if (drag == 0) {
                        start = Math.max(0, Math.min(end - minLen, u));
                        if (listener != null) listener.onTrim(start, end, false);
                    } else if (drag == 1) {
                        end = Math.min(duration, Math.max(start + minLen, u));
                        if (listener != null) listener.onTrim(start, end, false);
                    } else if (drag == 2) {
                        pos = u;
                        if (listener != null) listener.onScrub(u, false);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (listener != null) {
                        if (drag == 0 || drag == 1) listener.onTrim(start, end, true);
                        else if (drag == 2) listener.onScrub(pos, true);
                    }
                    drag = -1;
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float l = 14 * d, r = getWidth() - 14 * d, top = 6 * d, bot = getHeight() - 6 * d;
            c.drawRect(l, top, r, bot, bg);
            if (thumbs.length > 0) {
                float tw = (r - l) / thumbs.length;
                for (int i = 0; i < thumbs.length; i++) {
                    Bitmap t = thumbs[i];
                    if (t == null) continue;
                    RectF dst = new RectF(l + i * tw, top, l + (i + 1) * tw, bot);
                    float sa = t.getWidth() / (float) t.getHeight(), da = dst.width() / dst.height();
                    Rect srcR;
                    if (sa > da) {
                        int w = Math.round(t.getHeight() * da);
                        srcR = new Rect((t.getWidth() - w) / 2, 0, (t.getWidth() + w) / 2, t.getHeight());
                    } else {
                        int h = Math.round(t.getWidth() / da);
                        srcR = new Rect(0, (t.getHeight() - h) / 2, t.getWidth(), (t.getHeight() + h) / 2);
                    }
                    c.drawBitmap(t, srcR, dst, null);
                }
            }
            float sx = px(start), ex = px(end);
            c.drawRect(l, top, sx, bot, dim);
            c.drawRect(ex, top, r, bot, dim);
            c.drawRect(sx, top, ex, bot, border);
            c.drawRoundRect(new RectF(sx - 7 * d, top - 2 * d, sx + 3 * d, bot + 2 * d), 3 * d, 3 * d, handle);
            c.drawRoundRect(new RectF(ex - 3 * d, top - 2 * d, ex + 7 * d, bot + 2 * d), 3 * d, 3 * d, handle);
            float hx = px(pos);
            c.drawLine(hx, 2 * d, hx, getHeight() - 2 * d, head);
        }
    }

    // ======================================================================== scope view
    static final class ScopeView extends View {
        private Bitmap bmp;
        private final Paint lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String name = "";
        private final float d;

        ScopeView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            lbl.setColor(0xCCFFFFFF);
            lbl.setTextSize(10 * d);
            lbl.setTypeface(BOLD);
            bg.setColor(0x99000000);
        }

        void set(Bitmap b, String name) {
            bmp = b;
            this.name = name;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            RectF r = new RectF(0, 0, getWidth(), getHeight());
            c.drawRoundRect(r, 8 * d, 8 * d, bg);
            if (bmp != null) c.drawBitmap(bmp, null, new RectF(4 * d, 4 * d, getWidth() - 4 * d, getHeight() - 4 * d), null);
            c.drawText(name, 8 * d, 14 * d, lbl);
        }
    }
}
