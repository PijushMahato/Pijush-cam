package com.buildwithpijush.cam;

/**
 * Crop / rotate / flip / straighten maths, shared by the photo path (CPU bake) and the video path
 * (GPU texture matrix). Pixel coordinates are y-down; the source may carry a rotation (video
 * metadata or DNG orientation) that is applied first, so everything after it is "as you see it".
 */
public final class Geometry {

    public static final String[] ASPECTS = {"Free", "Original", "1:1", "4:5", "3:4", "2:3", "16:9", "9:16", "2.39:1"};
    public static final float[] ASPECT_RATIOS = {0f, -1f, 1f, 4f / 5f, 3f / 4f, 2f / 3f, 16f / 9f, 9f / 16f, 2.39f};

    public final int srcW, srcH;      // stored (coded) size
    public final int rot;             // total clockwise rotation 0/90/180/270
    public final double dispW, dispH; // size after rotation
    public final double zoom;         // >= 1: straighten zooms in so no empty corners show
    public final double outW, outH;   // output size in source pixels
    private final double[] inv;       // output pixel -> source pixel (2x3 affine)

    /**
     * @param metaRot   rotation stored with the source (clockwise degrees)
     * @param applyCrop false = the whole straightened frame (used while editing the crop)
     */
    public Geometry(int srcW, int srcH, int metaRot, Develop d, boolean applyCrop) {
        this.srcW = srcW;
        this.srcH = srcH;
        rot = (((metaRot + 90 * d.rot90) % 360) + 360) % 360;
        boolean swap = rot == 90 || rot == 270;
        dispW = swap ? srcH : srcW;
        dispH = swap ? srcW : srcH;
        double th = Math.toRadians(d.straighten);
        zoom = 1.0 / straightenScale(dispW, dispH, th);
        double cl = applyCrop ? d.cropL : 0, ct = applyCrop ? d.cropT : 0;
        double cr = applyCrop ? d.cropR : 1, cb = applyCrop ? d.cropB : 1;
        outW = Math.max(1, (cr - cl) * dispW);
        outH = Math.max(1, (cb - ct) * dispH);

        // build output -> source as a chain of affine steps
        double[] m = translate(cl * dispW, ct * dispH);                 // crop offset
        double cx = dispW / 2, cy = dispH / 2;
        m = mul(translate(-cx, -cy), m);
        m = mul(rotate(-th), m);                                       // undo straighten
        m = mul(scale(1 / zoom, 1 / zoom), m);                         // undo the auto zoom
        m = mul(translate(cx, cy), m);
        if (d.flipH) m = mul(new double[]{-1, 0, dispW, 0, 1, 0}, m);
        if (d.flipV) m = mul(new double[]{1, 0, 0, 0, -1, dispH}, m);
        m = mul(unrotate(rot, srcW, srcH), m);                         // display -> stored frame
        inv = m;
    }

    /** Scale (<= 1) of the largest same-aspect rectangle inside a w x h frame rotated by th. */
    static double straightenScale(double w, double h, double th) {
        double c = Math.abs(Math.cos(th)), s = Math.abs(Math.sin(th));
        return Math.min(w / (w * c + h * s), h / (w * s + h * c));
    }

    public int outWidth() {
        return (int) Math.max(1, Math.round(outW));
    }

    public int outHeight() {
        return (int) Math.max(1, Math.round(outH));
    }

    /** Output pixel -> source pixel. */
    public double[] outToSrc(double x, double y) {
        return new double[]{inv[0] * x + inv[1] * y + inv[2], inv[3] * x + inv[4] * y + inv[5]};
    }

    /** Source pixel -> output pixel as {a, b, c, d, e, f}: x' = a x + b y + c, y' = d x + e y + f. */
    public double[] forward() {
        return invert(inv);
    }

    /**
     * GL texture matrix (column-major 4x4) mapping output texture coords (u, v with v up) to
     * stored-frame texture coords (s, t with t up), to be multiplied after a SurfaceTexture matrix.
     */
    public float[] texMatrix() {
        // (u, v_up) -> output pixel: x = u * outW, y = (1 - v) * outH
        double[] toPix = {outW, 0, 0, 0, -outH, outH};
        double[] m = mul(inv, toPix);
        // source pixel -> (s, t_up): s = x / W, t = 1 - y / H
        double[] toTex = {1.0 / srcW, 0, 0, 0, -1.0 / srcH, 1};
        m = mul(toTex, m);
        return new float[]{(float) m[0], (float) m[3], 0, 0, (float) m[1], (float) m[4], 0, 0, 0, 0, 1, 0,
                (float) m[2], (float) m[5], 0, 1};
    }

    /** Biggest crop with the given aspect (w/h of the output) in a frame of fw x fh, centred. */
    public static float[] fitAspect(float ratio, double fw, double fh) {
        if (ratio <= 0) return new float[]{0, 0, 1, 1};
        double w = fw, h = fw / ratio;
        if (h > fh) {
            h = fh;
            w = fh * ratio;
        }
        float nw = (float) (w / fw), nh = (float) (h / fh);
        return new float[]{(1 - nw) / 2, (1 - nh) / 2, (1 + nw) / 2, (1 + nh) / 2};
    }

    // ---------------------------------------------------------------- affine helpers (2x3)
    private static double[] translate(double x, double y) {
        return new double[]{1, 0, x, 0, 1, y};
    }

    private static double[] scale(double x, double y) {
        return new double[]{x, 0, 0, 0, y, 0};
    }

    /** Clockwise rotation in y-down coordinates. */
    private static double[] rotate(double th) {
        double c = Math.cos(th), s = Math.sin(th);
        return new double[]{c, -s, 0, s, c, 0};
    }

    /** Display (after a clockwise rotation r of a W x H frame) -> stored frame. */
    private static double[] unrotate(int r, int w, int h) {
        switch (r) {
            case 90:   // display (X, Y) -> (Y, H - X)
                return new double[]{0, 1, 0, -1, 0, h};
            case 180:  // (W - X, H - Y)
                return new double[]{-1, 0, w, 0, -1, h};
            case 270:  // (W - Y, X)
                return new double[]{0, -1, w, 1, 0, 0};
            default:
                return new double[]{1, 0, 0, 0, 1, 0};
        }
    }

    /** a * b (apply b first, then a). */
    static double[] mul(double[] a, double[] b) {
        return new double[]{
                a[0] * b[0] + a[1] * b[3], a[0] * b[1] + a[1] * b[4], a[0] * b[2] + a[1] * b[5] + a[2],
                a[3] * b[0] + a[4] * b[3], a[3] * b[1] + a[4] * b[4], a[3] * b[2] + a[4] * b[5] + a[5]};
    }

    static double[] invert(double[] m) {
        double det = m[0] * m[4] - m[1] * m[3];
        double a = m[4] / det, b = -m[1] / det, d = -m[3] / det, e = m[0] / det;
        return new double[]{a, b, -(a * m[2] + b * m[5]), d, e, -(d * m[2] + e * m[5])};
    }
}
