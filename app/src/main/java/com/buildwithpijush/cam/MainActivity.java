package com.buildwithpijush.cam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.camera2.params.TonemapCurve;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.util.SizeF;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PijushCam - a single-file Camera2 app:
 * RAW (DNG) + JPEG photos, full manual ISO / shutter / focus / WB / EV / zoom,
 * every lens the phone exposes, and pro video (HEVC, high bitrate, 4K, flat log profile).
 */
public class MainActivity extends Activity {

    private static final String TAG = "PijushCam";
    private static final String FOLDER = "DCIM/PijushCam";
    private static final int ACCENT = 0xFFFF7A1A;

    private static final int MODE_PHOTO = 0, MODE_VIDEO = 1;
    private static final int FMT_RAW_JPG = 0, FMT_JPG = 1, FMT_RAW = 2;
    private static final int P_ISO = 0, P_SHUT = 1, P_FOCUS = 2, P_WB = 3, P_EV = 4, P_ZOOM = 5;
    private static final String[] P_NAMES = {"ISO", "SHUTTER", "FOCUS", "WB", "EV", "ZOOM"};
    private static final int PROF_STD = 0, PROF_NATURAL = 1, PROF_FLAT = 2;
    private static final String[] PROF_NAMES = {"STANDARD", "NATURAL", "FLAT LOG"};
    private static final int[] BITRATES_MBPS = {20, 50, 100, 150, 200};

    static class CamInfo {
        String openId;      // camera id passed to openCamera()
        String physId;      // non-null = stream straight from this physical lens of a logical camera
        boolean logical;    // multi-lens camera that switches lenses itself while zooming
        int facing;
        float focal35;
        float sensorArea;
        boolean raw;
        boolean manual;
        Range<Float> zoom;
        String label;
    }

    static class Shot {
        boolean wantRaw, wantJpeg, rawDone, jpegDone;
        int orient;
        String base;
        String physId;
        CameraCharacteristics chars;
        TotalCaptureResult result;
        Image raw;
    }

    // ---------------- camera state ----------------
    private CameraManager manager;
    private final List<CamInfo> cams = new ArrayList<>();
    private int camIdx = 0;
    private CamInfo cur;
    private CameraCharacteristics ch;
    private CameraDevice device;
    private CameraCaptureSession session;
    private boolean opening;
    private int openGen = 0, sessGen = 0;
    private HandlerThread bgThread;
    private Handler bg;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ImageReader jpegReader, rawReader;
    private Surface previewSurface;
    private Size previewSize;
    private final List<Surface> repeatTargets = new ArrayList<>();
    private int targetW, targetH;
    private Runnable pendingProceed;

    // capabilities of the open camera
    private Range<Integer> isoRange;
    private Range<Long> expRange;
    private long maxFrameDur = 1_000_000_000L;
    private float minFocus;
    private Range<Integer> evRange;
    private float evStep = 1f / 3f;
    private int[] awbModes = {CameraMetadata.CONTROL_AWB_MODE_AUTO};
    private Range<Float> zoomRange;
    private boolean hasAf, hasOis, hasEis, hasCurve, hasEdgeOff;
    private int maxCurvePts = 64, maxAfRegions, maxAeRegions, sensorOrient = 90;
    private Rect activeArray;
    private Range<Integer>[] fpsRanges;

    // video options
    private final List<Size> vSizes = new ArrayList<>();
    private final List<Integer> vFpsList = new ArrayList<>();
    private int vSizeIdx = 0, vFps = 30, vBitrateIdx = 2, profile = PROF_STD;
    private boolean eisOn = false;
    private String vMime = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private int vMaxBitrate = 200_000_000;

    // user settings
    private int mode = MODE_PHOTO, fmt = FMT_RAW_JPG;
    private boolean gridOn = true;
    private boolean manualExp, manualFocus;
    private int iso = 100;
    private long expNs = 10_000_000L;
    private float focusDist = 0f, zoom = 1f;
    private int awbIdx = 0, evIdx = 0;
    private MeteringRectangle tapRect;
    private volatile int lastIso = 100;
    private volatile long lastExp = 10_000_000L;
    private volatile int deviceOrient = 0;
    private int selParam = -1;
    private long lastInfoMs = 0;

    // capture / record state
    private volatile Shot pending;
    private MediaRecorder recorder;
    private ParcelFileDescriptor vPfd;
    private Uri vUri;
    private boolean recording;
    private long recStart;

    // ---------------- UI ----------------
    private FrameLayout root;
    private TextureView textureView;
    private OverlayView overlay;
    private LinearLayout topBar, bottom, sliderRow;
    private TextView infoText, statusText, sliderLabel, autoChip, modeChip, lensChip;
    private TextView fmtChip, gridChip, resChip, fpsChip, brChip, profChip, eisChip;
    private final TextView[] paramChips = new TextView[6];
    private SeekBar slider;
    private ShutterView shutter;
    private FrameLayout.LayoutParams statusLp;
    private OrientationEventListener orientListener;

    // =====================================================================
    // Lifecycle
    // =====================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        buildUi();
        orientListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o != ORIENTATION_UNKNOWN) deviceOrient = ((o + 45) / 90 * 90) % 360;
            }
        };
        discoverCameras();
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBg();
        if (orientListener.canDetectOrientation()) orientListener.enable();
        hideStatusBar();
        if (!hasPerm(Manifest.permission.CAMERA)) {
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        if (textureView.isAvailable()) openCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording(false);
        closeCamera();
        orientListener.disable();
        stopBg();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (hasPerm(Manifest.permission.CAMERA)) {
            if (textureView.isAvailable()) openCamera();
        } else {
            showStatus("Camera permission chahiye. Settings > Apps > PijushCam se allow karo.", 6000);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.getRepeatCount() == 0) onShutter();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void startBg() {
        if (bgThread != null) return;
        bgThread = new HandlerThread("cam-bg");
        bgThread.start();
        bg = new Handler(bgThread.getLooper());
    }

    private void stopBg() {
        if (bgThread == null) return;
        bgThread.quitSafely();
        try {
            bgThread.join(1500);
        } catch (InterruptedException ignored) {
        }
        bgThread = null;
        bg = null;
    }

    private boolean hasPerm(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void hideStatusBar() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.statusBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    // =====================================================================
    // Camera discovery
    // =====================================================================

    private final StringBuilder diag = new StringBuilder();

    private static boolean isLogical(CameraCharacteristics c) {
        return contains(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA);
    }

    private void discoverCameras() {
        cams.clear();
        diag.setLength(0);
        diag.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("  Android ").append(Build.VERSION.RELEASE).append("\n\n");

        LinkedHashSet<String> publicIds = new LinkedHashSet<>();
        try {
            publicIds.addAll(Arrays.asList(manager.getCameraIdList()));
        } catch (Exception e) {
            Log.w(TAG, "id list", e);
        }
        // Many phones hide the ultra-wide / tele from the public list; probe low ids too.
        LinkedHashSet<String> ids = new LinkedHashSet<>(publicIds);
        for (int i = 0; i < 16; i++) ids.add(String.valueOf(i));

        Map<String, CameraCharacteristics> chars = new LinkedHashMap<>();
        for (String id : ids) {
            try {
                chars.put(id, manager.getCameraCharacteristics(id));
            } catch (Exception ignored) {
                // id does not exist on this phone
            }
        }
        // Lenses that live inside a logical (multi-lens) camera, e.g. the 2x tele behind camera 0.
        Map<String, String> physParent = new LinkedHashMap<>();
        for (Map.Entry<String, CameraCharacteristics> e : new ArrayList<>(chars.entrySet())) {
            if (!isLogical(e.getValue())) continue;
            for (String p : e.getValue().getPhysicalCameraIds()) {
                if (!physParent.containsKey(p)) physParent.put(p, e.getKey());
                if (!chars.containsKey(p)) {
                    try {
                        chars.put(p, manager.getCameraCharacteristics(p));
                    } catch (Exception ex) {
                        diag.append("ID ").append(p).append(": physical lens of ").append(e.getKey())
                                .append(", info blocked (").append(ex.getClass().getSimpleName()).append(")\n");
                    }
                }
            }
        }

        for (Map.Entry<String, CameraCharacteristics> e : chars.entrySet()) {
            String id = e.getKey();
            CameraCharacteristics c = e.getValue();
            boolean physOnly = physParent.containsKey(id) && !publicIds.contains(id);
            CamInfo ci = makeInfo(c, physOnly ? physParent.get(id) : id, physOnly ? id : null);
            appendDiag(id, c, publicIds.contains(id), physParent.get(id), ci != null);
            if (ci != null) cams.add(ci);
        }

        // 1x reference = the back lens with the biggest sensor (the main camera)
        float mainF = 0, bestArea = -1;
        for (CamInfo ci : cams) {
            if (ci.facing == CameraCharacteristics.LENS_FACING_BACK && !ci.logical && ci.sensorArea > bestArea) {
                bestArea = ci.sensorArea;
                mainF = ci.focal35;
            }
        }
        if (mainF <= 0) {
            for (CamInfo ci : cams) {
                if (ci.facing == CameraCharacteristics.LENS_FACING_BACK) {
                    mainF = ci.focal35;
                    break;
                }
            }
        }
        Collections.sort(cams, (a, b) -> {
            boolean ab = a.facing == CameraCharacteristics.LENS_FACING_BACK;
            boolean bb = b.facing == CameraCharacteristics.LENS_FACING_BACK;
            if (ab != bb) return ab ? -1 : 1;
            if (a.logical != b.logical) return a.logical ? -1 : 1;
            return Float.compare(a.focal35, b.focal35);
        });
        for (CamInfo ci : cams) {
            if (ci.facing == CameraCharacteristics.LENS_FACING_FRONT) {
                ci.label = "SELFIE";
            } else if (ci.logical) {
                ci.label = ci.zoom != null
                        ? String.format(Locale.US, "AUTO %.1f–%.0fx", ci.zoom.getLower(), ci.zoom.getUpper())
                        : "AUTO";
            } else if (mainF > 0 && ci.focal35 > 0) {
                ci.label = String.format(Locale.US, "%.1fx · %dmm", ci.focal35 / mainF, Math.round(ci.focal35));
            } else {
                ci.label = "CAM " + (ci.physId != null ? ci.physId : ci.openId);
            }
        }
        // make duplicate labels unique
        for (int i = 0; i < cams.size(); i++) {
            for (int j = i + 1; j < cams.size(); j++) {
                if (cams.get(i).label.equals(cams.get(j).label)) {
                    CamInfo d = cams.get(j);
                    d.label = d.label + " #" + (d.physId != null ? d.physId : d.openId);
                }
            }
        }
        camIdx = 0;
        for (int i = 0; i < cams.size(); i++) {
            if ("0".equals(cams.get(i).openId) && cams.get(i).physId == null) camIdx = i;
        }

        diag.append("\nLens list in app:\n");
        for (CamInfo ci : cams) {
            diag.append("  ").append(ci.label).append("  → open ").append(ci.openId)
                    .append(ci.physId != null ? " / physical " + ci.physId : "")
                    .append(ci.raw ? "  RAW" : "").append('\n');
        }
    }

    private CamInfo makeInfo(CameraCharacteristics c, String openId, String physId) {
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        if (facing == null || facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return null;
        StreamConfigurationMap m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (m == null) return null;
        CamInfo ci = new CamInfo();
        ci.openId = openId;
        ci.physId = physId;
        ci.facing = facing;
        ci.logical = physId == null && isLogical(c);
        float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ss = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (ss != null) ci.sensorArea = ss.getWidth() * ss.getHeight();
        if (fl != null && fl.length > 0 && ss != null) {
            double d = Math.hypot(ss.getWidth(), ss.getHeight());
            if (d > 0) ci.focal35 = (float) (fl[0] * 43.27 / d);
        }
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps) {
                if (cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) ci.raw = true;
                if (cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) ci.manual = true;
            }
        }
        if (ci.raw) {
            Size[] rs = m.getOutputSizes(ImageFormat.RAW_SENSOR);
            ci.raw = rs != null && rs.length > 0;
        }
        if (ci.logical) ci.zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        return ci;
    }

    private void appendDiag(String id, CameraCharacteristics c, boolean isPublic, String parent, boolean usable) {
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        String face = facing == null ? "?" : facing == CameraCharacteristics.LENS_FACING_BACK ? "BACK"
                : facing == CameraCharacteristics.LENS_FACING_FRONT ? "FRONT" : "EXT";
        diag.append("ID ").append(id).append(isPublic ? " [public] " : " [hidden] ").append(face);
        float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ss = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (fl != null) {
            diag.append("  f=");
            for (int i = 0; i < fl.length; i++) diag.append(i > 0 ? "/" : "").append(String.format(Locale.US, "%.2f", fl[i]));
            diag.append("mm");
            if (ss != null && fl.length > 0) {
                diag.append(String.format(Locale.US, " (~%dmm eq)", Math.round(fl[0] * 43.27 / Math.hypot(ss.getWidth(), ss.getHeight()))));
            }
        }
        if (ss != null) diag.append(String.format(Locale.US, "  sensor %.1fx%.1fmm", ss.getWidth(), ss.getHeight()));
        Integer lvl = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        String[] lv = {"LIMITED", "FULL", "LEGACY", "LEVEL_3", "EXTERNAL"};
        if (lvl != null && lvl >= 0 && lvl < lv.length) diag.append("  ").append(lv[lvl]);
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) diag.append("  RAW");
        if (contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) diag.append("  MANUAL");
        if (isLogical(c)) {
            diag.append("  LOGICAL(physical: ").append(String.join(",", c.getPhysicalCameraIds())).append(')');
            Range<Float> z = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (z != null) diag.append(String.format(Locale.US, "  zoom %.1f-%.1fx", z.getLower(), z.getUpper()));
        }
        if (parent != null) diag.append("  inside ID ").append(parent);
        if (!usable) diag.append("  (skipped)");
        diag.append('\n');
    }

    private void showCameraInfo() {
        final String text = diag.toString();
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setPadding(dp(18), dp(8), dp(18), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Camera info")
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("PijushCam camera info", text));
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showLensPicker() {
        if (recording || cams.isEmpty()) return;
        String[] labels = new String[cams.size()];
        for (int i = 0; i < cams.size(); i++) {
            CamInfo ci = cams.get(i);
            labels[i] = ci.label + (ci.raw ? "   RAW" : "");
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Lens chuno")
                .setSingleChoiceItems(labels, camIdx, (d, which) -> {
                    d.dismiss();
                    if (which == camIdx) return;
                    camIdx = which;
                    closeCamera();
                    openCamera();
                })
                .setNeutralButton("Camera info", (d, w) -> showCameraInfo())
                .show();
    }

    @SuppressWarnings("deprecation")
    private static CaptureResult physResult(TotalCaptureResult r, String physId) {
        if (r == null || physId == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Map<String, TotalCaptureResult> m = r.getPhysicalCameraTotalResults();
                if (m != null && m.get(physId) != null) return m.get(physId);
            }
            Map<String, CaptureResult> m2 = r.getPhysicalCameraResults();
            if (m2 != null) return m2.get(physId);
        } catch (Exception ignored) {
        }
        return null;
    }

    private void loadCaps() throws CameraAccessException {
        ch = manager.getCameraCharacteristics(cur.physId != null ? cur.physId : cur.openId);
        isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        expRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Long mfd = ch.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        maxFrameDur = mfd != null ? mfd : 1_000_000_000L;
        Float mf = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        minFocus = mf != null ? mf : 0f;
        evRange = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational st = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evStep = st != null ? st.floatValue() : 1f / 3f;

        int[] aw = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        List<Integer> awl = new ArrayList<>();
        awl.add(CameraMetadata.CONTROL_AWB_MODE_AUTO);
        if (aw != null) {
            for (int a : aw) {
                if (a != CameraMetadata.CONTROL_AWB_MODE_OFF && a != CameraMetadata.CONTROL_AWB_MODE_AUTO) awl.add(a);
            }
        }
        awbModes = new int[awl.size()];
        for (int i = 0; i < awl.size(); i++) awbModes[i] = awl.get(i);

        zoomRange = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (zoomRange != null && zoomRange.getUpper() <= 1.01f && zoomRange.getLower() >= 0.99f) zoomRange = null;

        hasAf = contains(ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) && minFocus > 0;
        hasOis = contains(ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        hasEis = contains(ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        hasCurve = contains(ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE);
        Integer mcp = ch.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        maxCurvePts = mcp != null ? mcp : 64;
        hasEdgeOff = contains(ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), CameraMetadata.EDGE_MODE_OFF);
        maxAfRegions = nz(ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF));
        maxAeRegions = nz(ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE));
        sensorOrient = nz(ch.get(CameraCharacteristics.SENSOR_ORIENTATION));
        activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (cur.physId != null) {
            // Direct physical-lens stream: zoom ratio and metering regions belong to the logical camera.
            zoomRange = null;
            maxAfRegions = 0;
            maxAeRegions = 0;
            if (fpsRanges == null) {
                CameraCharacteristics lc = manager.getCameraCharacteristics(cur.openId);
                fpsRanges = lc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            }
        }

        if (isoRange != null) iso = isoRange.clamp(iso);
        if (expRange != null) expNs = expRange.clamp(expNs);
        if (!cur.manual || isoRange == null || expRange == null) manualExp = false;
        if (minFocus <= 0) manualFocus = false;
        focusDist = Math.min(focusDist, minFocus);
        evIdx = 0;
        zoom = 1f;
        tapRect = null;
        awbIdx = 0;
        buildVideoOptions();
    }

    private static boolean contains(int[] arr, int v) {
        if (arr == null) return false;
        for (int a : arr) if (a == v) return true;
        return false;
    }

    private static int nz(Integer i) {
        return i == null ? 0 : i;
    }

    // =====================================================================
    // Video options (resolution, fps, encoder)
    // =====================================================================

    private void buildVideoOptions() {
        vSizes.clear();
        StreamConfigurationMap m = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] all = m != null ? m.getOutputSizes(MediaRecorder.class) : null;
        if (all == null) all = new Size[0];
        int[][] wanted = {{3840, 2160}, {1920, 1080}, {1280, 720}};
        for (int[] w : wanted) {
            for (Size s : all) {
                if (s.getWidth() == w[0] && s.getHeight() == w[1]) {
                    vSizes.add(s);
                    break;
                }
            }
        }
        if (vSizes.isEmpty()) vSizes.add(all.length > 0 ? all[0] : new Size(1920, 1080));
        if (vSizeIdx >= vSizes.size()) vSizeIdx = 0;
        buildFpsList();
    }

    private void buildFpsList() {
        vFpsList.clear();
        Size s = vSizes.get(vSizeIdx);
        StreamConfigurationMap m = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        long minDur = 0;
        try {
            if (m != null) minDur = m.getOutputMinFrameDuration(MediaRecorder.class, s);
        } catch (Exception ignored) {
        }
        for (int f : new int[]{24, 25, 30, 60}) {
            boolean rangeOk = false;
            if (fpsRanges != null) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getLower() == f && r.getUpper() == f) rangeOk = true;
                }
            }
            if (!rangeOk) continue;
            if (minDur > 0 && minDur > 1_000_000_000L / f + 200_000L) continue;
            if (encoderMaxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, s, f) <= 0
                    && encoderMaxBitrate(MediaFormat.MIMETYPE_VIDEO_AVC, s, f) <= 0) continue;
            vFpsList.add(f);
        }
        if (vFpsList.isEmpty()) vFpsList.add(30);
        if (!vFpsList.contains(vFps)) vFps = vFpsList.contains(30) ? 30 : vFpsList.get(0);
        pickEncoder();
    }

    private void pickEncoder() {
        Size s = vSizes.get(vSizeIdx);
        int hevc = encoderMaxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, s, vFps);
        if (hevc > 0) {
            vMime = MediaFormat.MIMETYPE_VIDEO_HEVC;
            vMaxBitrate = hevc;
        } else {
            int avc = encoderMaxBitrate(MediaFormat.MIMETYPE_VIDEO_AVC, s, vFps);
            vMime = MediaFormat.MIMETYPE_VIDEO_AVC;
            vMaxBitrate = avc > 0 ? avc : 50_000_000;
        }
    }

    /** Highest bitrate any hardware encoder offers for this mime/size/fps, or -1 if unsupported. */
    private static int encoderMaxBitrate(String mime, Size s, int fps) {
        int best = -1;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (!t.equalsIgnoreCase(mime)) continue;
                    try {
                        MediaCodecInfo.VideoCapabilities vc = info.getCapabilitiesForType(t).getVideoCapabilities();
                        if (vc != null && vc.areSizeAndRateSupported(s.getWidth(), s.getHeight(), fps)) {
                            best = Math.max(best, vc.getBitrateRange().getUpper());
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    private int effectiveBitrate() {
        return Math.min(BITRATES_MBPS[vBitrateIdx] * 1_000_000, vMaxBitrate);
    }

    // =====================================================================
    // Open / close
    // =====================================================================

    private void openCamera() {
        if (device != null || opening || cams.isEmpty() || bg == null || !hasPerm(Manifest.permission.CAMERA)) {
            if (cams.isEmpty()) showStatus("Koi camera nahi mila", 4000);
            return;
        }
        cur = cams.get(camIdx);
        try {
            loadCaps();
        } catch (Exception e) {
            showStatus("Camera info error: " + e.getMessage(), 4000);
            return;
        }
        refreshChips();
        refreshParamUi();
        opening = true;
        final int gen = ++openGen;
        try {
            manager.openCamera(cur.openId, getMainExecutor(), new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    opening = false;
                    if (gen != openGen) {
                        d.close();
                        return;
                    }
                    device = d;
                    startSession();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    opening = false;
                    d.close();
                    if (device == d) device = null;
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    opening = false;
                    d.close();
                    if (device == d) device = null;
                    if (gen == openGen) {
                        showStatus("Ye lens (" + cur.label + ") open nahi hua, error " + error
                                + ". Dusra lens chuno ya ⓘ INFO ka screenshot bhejo.", 6000);
                    }
                }
            });
        } catch (Exception e) {
            opening = false;
            showStatus("Camera open error: " + e.getMessage(), 4000);
        }
    }

    private void closeCamera() {
        openGen++;
        sessGen++;
        opening = false;
        pendingProceed = null;
        closeSessionOnly();
        if (device != null) {
            device.close();
            device = null;
        }
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
    }

    private void closeSessionOnly() {
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
        final Shot p = pending;
        pending = null;
        final ImageReader j = jpegReader, r = rawReader;
        jpegReader = null;
        rawReader = null;
        // Close on the background thread so a DNG/JPG that is being written finishes first.
        Runnable closer = () -> {
            if (p != null && p.raw != null && !p.rawDone) {
                try {
                    p.raw.close();
                } catch (Exception ignored) {
                }
            }
            if (j != null) j.close();
            if (r != null) r.close();
        };
        if (bg != null) bg.post(closer);
        else closer.run();
    }

    // =====================================================================
    // Session
    // =====================================================================

    private void startSession() {
        if (device == null || !textureView.isAvailable()) return;
        final int gen = ++sessGen;
        closeSessionOnly();
        StreamConfigurationMap m = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (m == null) return;
        try {
            if (mode == MODE_PHOTO) {
                Size js = largest(m.getOutputSizes(ImageFormat.JPEG));
                previewSize = choosePreview(m.getOutputSizes(SurfaceTexture.class),
                        (float) js.getWidth() / js.getHeight(), 1440);
                jpegReader = ImageReader.newInstance(js.getWidth(), js.getHeight(), ImageFormat.JPEG, 3);
                jpegReader.setOnImageAvailableListener(this::onJpeg, bg);
                if (cur.raw) {
                    Size rs = largest(m.getOutputSizes(ImageFormat.RAW_SENSOR));
                    rawReader = ImageReader.newInstance(rs.getWidth(), rs.getHeight(), ImageFormat.RAW_SENSOR, 3);
                    rawReader.setOnImageAvailableListener(this::onRaw, bg);
                }
            } else {
                Size vs = vSizes.get(vSizeIdx);
                previewSize = choosePreview(m.getOutputSizes(SurfaceTexture.class),
                        (float) vs.getWidth() / vs.getHeight(), 1920);
            }
        } catch (Exception e) {
            showStatus("Setup error: " + e.getMessage(), 4000);
            return;
        }
        layoutPreview();
        final Runnable go = () -> {
            if (gen == sessGen) createSessionNow(gen);
        };
        if (textureView.getWidth() == targetW && textureView.getHeight() == targetH) {
            go.run();
        } else {
            pendingProceed = go;
            main.postDelayed(() -> {
                if (pendingProceed == go) {
                    pendingProceed = null;
                    go.run();
                }
            }, 400);
        }
    }

    private void createSessionNow(final int gen) {
        if (device == null || !textureView.isAvailable()) return;
        try {
            SurfaceTexture st = textureView.getSurfaceTexture();
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            if (previewSurface != null) previewSurface.release();
            previewSurface = new Surface(st);

            CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != sessGen || device == null) {
                        s.close();
                        return;
                    }
                    session = s;
                    updateRepeating();
                    if (recording && recorder != null && recStart == 0) {
                        try {
                            recorder.start();
                            recStart = SystemClock.elapsedRealtime();
                            tickTimer();
                        } catch (Exception e) {
                            showStatus("Recording start fail: " + e.getMessage(), 4000);
                            recording = false;
                            cleanupRecorder(true);
                            refreshChips();
                            startSession();
                        }
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (gen == sessGen) {
                        showStatus(cur.physId != null
                                ? "Ye lens seedha nahi khula. AUTO lens pe ZOOM 2.0x try karo."
                                : "Camera session fail (ye combination supported nahi)", 5000);
                        if (recording) {
                            recording = false;
                            cleanupRecorder(true);
                            refreshChips();
                        }
                    }
                }
            };

            SessionConfiguration sc = buildSession(cb, true);
            if (cur.physId != null) {
                // Physical-lens streams are not guaranteed: ask the camera first, drop RAW if needed.
                Boolean ok = sessionSupported(sc);
                if (Boolean.FALSE.equals(ok) && rawReader != null) {
                    rawReader.close();
                    rawReader = null;
                    cur.raw = false;
                    sc = buildSession(cb, false);
                    ok = sessionSupported(sc);
                    if (!Boolean.FALSE.equals(ok)) showStatus("Is lens pe RAW nahi mila, JPG chalega", 3000);
                    refreshChips();
                }
                if (Boolean.FALSE.equals(ok)) {
                    showStatus("Ye lens seedha nahi khul raha. AUTO lens pe ZOOM 2.0x try karo.", 5000);
                    if (recording) {
                        recording = false;
                        cleanupRecorder(true);
                        refreshChips();
                    }
                    return;
                }
            }
            device.createCaptureSession(sc);
        } catch (Exception e) {
            showStatus("Session error: " + e.getMessage(), 4000);
        }
    }

    private OutputConfiguration outConfig(Surface s) {
        OutputConfiguration o = new OutputConfiguration(s);
        if (cur != null && cur.physId != null) o.setPhysicalCameraId(cur.physId);
        return o;
    }

    private SessionConfiguration buildSession(CameraCaptureSession.StateCallback cb, boolean withRaw) {
        List<OutputConfiguration> outs = new ArrayList<>();
        repeatTargets.clear();
        outs.add(outConfig(previewSurface));
        repeatTargets.add(previewSurface);
        if (mode == MODE_PHOTO) {
            if (jpegReader != null) outs.add(outConfig(jpegReader.getSurface()));
            if (withRaw && rawReader != null) outs.add(outConfig(rawReader.getSurface()));
        }
        if (mode == MODE_VIDEO && recording && recorder != null) {
            Surface rs = recorder.getSurface();
            outs.add(outConfig(rs));
            repeatTargets.add(rs);
        }
        return new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, getMainExecutor(), cb);
    }

    /** true / false, or null when the phone can't tell in advance. */
    private Boolean sessionSupported(SessionConfiguration sc) {
        try {
            return device.isSessionConfigurationSupported(sc);
        } catch (Exception e) {
            return null;
        }
    }

    private void updateRepeating() {
        if (session == null || device == null) return;
        try {
            boolean rec = mode == MODE_VIDEO && recording;
            CaptureRequest.Builder b = device.createCaptureRequest(
                    rec ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            for (Surface s : repeatTargets) b.addTarget(s);
            applySettings(b, mode == MODE_VIDEO);
            session.setRepeatingRequest(b.build(), previewCb, bg);
        } catch (Exception e) {
            Log.w(TAG, "repeating", e);
        }
    }

    private final CameraCaptureSession.CaptureCallback previewCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult total) {
            CamInfo c = cur;
            CaptureResult res = total;
            if (c != null && c.physId != null) {
                CaptureResult p = physResult(total, c.physId);
                if (p != null) res = p;
            }
            Integer i = res.get(CaptureResult.SENSOR_SENSITIVITY);
            Long e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Float fd = res.get(CaptureResult.LENS_FOCUS_DISTANCE);
            Float ap = res.get(CaptureResult.LENS_APERTURE);
            if (i != null) lastIso = i;
            if (e != null) lastExp = e;
            long now = SystemClock.uptimeMillis();
            if (now - lastInfoMs < 200) return;
            lastInfoMs = now;
            StringBuilder sb = new StringBuilder();
            if (i != null) sb.append("ISO ").append(i).append("   ");
            if (e != null) sb.append(fmtShutter(e)).append("   ");
            if (ap != null) sb.append(String.format(Locale.US, "f/%.1f   ", ap));
            if (fd != null) sb.append(fmtDist(fd));
            final String txt = sb.toString();
            main.post(() -> infoText.setText(txt));
        }
    };

    /** Puts every user setting into a request. */
    private void applySettings(CaptureRequest.Builder b, boolean video) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);

        // exposure
        if (manualExp && isoRange != null && expRange != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            long exp = expNs;
            long frame;
            if (video) {
                long fd = 1_000_000_000L / vFps;
                exp = Math.min(exp, fd);
                frame = fd;
            } else {
                frame = Math.min(Math.max(exp, 33_333_333L), maxFrameDur);
            }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frame);
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            if (evRange != null) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIdx);
            if (video) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(vFps, vFps));
            if (tapRect != null && maxAeRegions > 0) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{tapRect});
            }
        }

        // focus
        if (manualFocus && minFocus > 0) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist);
        } else if (hasAf) {
            if (tapRect != null && maxAfRegions > 0) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
                b.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{tapRect});
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, video
                        ? CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
        }

        // white balance
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbModes[Math.min(awbIdx, awbModes.length - 1)]);

        // zoom (also switches to ultra-wide / tele on logical cameras)
        if (zoomRange != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRange.clamp(zoom));

        if (hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }

        if (video) {
            if (hasEis) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisOn
                        ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }
            applyProfile(b);
        }
    }

    private void applyProfile(CaptureRequest.Builder b) {
        if (profile == PROF_STD) return;
        if (hasEdgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST);
        if (profile == PROF_FLAT && hasCurve) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE);
            b.set(CaptureRequest.TONEMAP_CURVE, logCurve());
        }
    }

    /** Log-style curve: lifts shadows, rolls off highlights -> flat image with more grading room. */
    private TonemapCurve logCurve() {
        int n = Math.max(2, Math.min(64, maxCurvePts));
        float[] c = new float[n * 2];
        double a = 28.0;
        double norm = Math.log(1.0 + a);
        for (int i = 0; i < n; i++) {
            float x = (float) i / (n - 1);
            float y = (float) (0.02 + 0.96 * Math.log(1.0 + a * x) / norm);
            c[i * 2] = x;
            c[i * 2 + 1] = Math.min(1f, y);
        }
        return new TonemapCurve(c, c, c);
    }

    private static Size largest(Size[] sizes) {
        Size best = sizes[0];
        for (Size s : sizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        }
        return best;
    }

    private static Size choosePreview(Size[] sizes, float aspect, int maxW) {
        Size best = null;
        for (Size s : sizes) {
            float a = (float) s.getWidth() / s.getHeight();
            if (Math.abs(a - aspect) > 0.02f || s.getWidth() > maxW || s.getHeight() > 1440) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        if (best != null) return best;
        float bestDiff = Float.MAX_VALUE;
        for (Size s : sizes) {
            if (s.getWidth() > 1920) continue;
            float d = Math.abs((float) s.getWidth() / s.getHeight() - aspect);
            if (d < bestDiff) {
                bestDiff = d;
                best = s;
            }
        }
        return best != null ? best : sizes[0];
    }

    private void layoutPreview() {
        int vw = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int vh = Math.round(vw * (float) previewSize.getWidth() / previewSize.getHeight());
        targetW = vw;
        targetH = vh;
        textureView.setLayoutParams(new FrameLayout.LayoutParams(vw, vh, Gravity.CENTER));
        overlay.setLayoutParams(new FrameLayout.LayoutParams(vw, vh, Gravity.CENTER));
    }

    private int captureOrientation() {
        int d = deviceOrient;
        if (cur != null && cur.facing == CameraCharacteristics.LENS_FACING_FRONT) d = -d;
        return (sensorOrient + d + 360) % 360;
    }

    // =====================================================================
    // Photo capture (JPEG + DNG)
    // =====================================================================

    private void takePhoto() {
        if (session == null || device == null || jpegReader == null) return;
        if (pending != null) {
            showStatus("Pichhli photo save ho rahi hai…", 1200);
            return;
        }
        boolean raw = rawReader != null && fmt != FMT_JPG;
        boolean jpg = fmt != FMT_RAW || rawReader == null;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            if (jpg) b.addTarget(jpegReader.getSurface());
            if (raw) b.addTarget(rawReader.getSurface());
            applySettings(b, false);
            int o = captureOrientation();
            b.set(CaptureRequest.JPEG_ORIENTATION, o);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 98);
            final Shot s = new Shot();
            s.wantRaw = raw;
            s.wantJpeg = jpg;
            s.orient = o;
            s.chars = ch;
            s.physId = cur.physId;
            s.base ="PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
            pending = s;
            session.capture(b.build(), stillCb, bg);
            overlay.flash();
            main.postDelayed(() -> {
                if (pending == s) {
                    pending = null;
                    showStatus("Photo timeout, dobara try karo", 2500);
                }
            }, 10000);
        } catch (Exception e) {
            pending = null;
            showStatus("Capture error: " + e.getMessage(), 3000);
        }
    }

    private final CameraCaptureSession.CaptureCallback stillCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
            Shot sh = pending;
            if (sh == null) return;
            sh.result = result;
            maybeWriteDng(sh);
        }

        @Override
        public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
            Shot sh = pending;
            pending = null;
            if (sh != null && sh.raw != null) sh.raw.close();
            showStatus("Capture fail hua", 2500);
        }
    };

    private void onRaw(ImageReader r) {
        Image img;
        try {
            img = r.acquireNextImage();
        } catch (Exception e) {
            return;
        }
        if (img == null) return;
        Shot sh = pending;
        if (sh == null || !sh.wantRaw || sh.raw != null) {
            img.close();
            return;
        }
        sh.raw = img;
        maybeWriteDng(sh);
    }

    private void maybeWriteDng(Shot sh) {
        if (!sh.wantRaw || sh.rawDone || sh.raw == null || sh.result == null) return;
        Uri u = null;
        CaptureResult res = sh.result;
        if (sh.physId != null) {
            CaptureResult p = physResult(sh.result, sh.physId);
            if (p != null) res = p;
        }
        try (DngCreator dng = new DngCreator(sh.chars, res)) {
            dng.setOrientation(exifOrientation(sh.orient));
            u = insertMedia(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    sh.base + ".dng", "image/x-adobe-dng");
            try (OutputStream os = getContentResolver().openOutputStream(u)) {
                dng.writeImage(os, sh.raw);
            }
            publish(u);
        } catch (Exception e) {
            Log.e(TAG, "dng", e);
            if (u != null) deleteQuiet(u);
            showStatus("DNG save error: " + e.getMessage(), 3000);
        } finally {
            try {
                sh.raw.close();
            } catch (Exception ignored) {
            }
            sh.rawDone = true;
        }
        checkDone(sh);
    }

    private void onJpeg(ImageReader r) {
        Image img;
        try {
            img = r.acquireNextImage();
        } catch (Exception e) {
            return;
        }
        if (img == null) return;
        Shot sh = pending;
        try {
            if (sh != null && sh.wantJpeg && !sh.jpegDone) {
                ByteBuffer buf = img.getPlanes()[0].getBuffer();
                byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                Uri u = insertMedia(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        sh.base + ".jpg", "image/jpeg");
                try (OutputStream os = getContentResolver().openOutputStream(u)) {
                    os.write(bytes);
                }
                publish(u);
            }
        } catch (Exception e) {
            Log.e(TAG, "jpeg", e);
            showStatus("JPG save error: " + e.getMessage(), 3000);
        } finally {
            img.close();
        }
        if (sh != null) {
            sh.jpegDone = true;
            checkDone(sh);
        }
    }

    private void checkDone(Shot sh) {
        if ((!sh.wantRaw || sh.rawDone) && (!sh.wantJpeg || sh.jpegDone)) {
            if (pending == sh) pending = null;
            String what = sh.wantRaw && sh.wantJpeg ? "DNG + JPG" : sh.wantRaw ? "DNG" : "JPG";
            showStatus("✓ " + what + " saved → " + FOLDER, 1800);
        }
    }

    private static int exifOrientation(int deg) {
        switch (deg) {
            case 90:
                return ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private Uri insertMedia(Uri collection, String name, String mime) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = getContentResolver().insert(collection, cv);
        if (u == null) throw new IllegalStateException("MediaStore insert failed");
        return u;
    }

    private void publish(Uri u) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(u, cv, null, null);
    }

    private void deleteQuiet(Uri u) {
        try {
            getContentResolver().delete(u, null, null);
        } catch (Exception ignored) {
        }
    }

    // =====================================================================
    // Video recording
    // =====================================================================

    private void startRecording() {
        if (device == null) return;
        try {
            setupRecorder();
        } catch (Exception e) {
            showStatus("Recorder error: " + e.getMessage(), 4000);
            cleanupRecorder(true);
            return;
        }
        recording = true;
        recStart = 0;
        refreshChips();
        startSession();
    }

    private void setupRecorder() throws Exception {
        Size vs = vSizes.get(vSizeIdx);
        String name = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        vUri = insertMedia(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), name, "video/mp4");
        vPfd = getContentResolver().openFileDescriptor(vUri, "rw");
        if (vPfd == null) throw new IllegalStateException("file open failed");

        recorder = new MediaRecorder(this);
        boolean audio = hasPerm(Manifest.permission.RECORD_AUDIO);
        if (audio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setOutputFile(vPfd.getFileDescriptor());
        recorder.setVideoEncodingBitRate(effectiveBitrate());
        recorder.setVideoFrameRate(vFps);
        recorder.setVideoSize(vs.getWidth(), vs.getHeight());
        recorder.setVideoEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC.equals(vMime)
                ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
        if (audio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(48000);
            recorder.setAudioEncodingBitRate(256000);
            recorder.setAudioChannels(2);
        }
        recorder.setOrientationHint(captureOrientation());
        recorder.prepare();
    }

    private void stopRecording(boolean restartPreview) {
        if (!recording) return;
        recording = false;
        try {
            if (session != null) {
                session.stopRepeating();
                session.abortCaptures();
            }
        } catch (Exception ignored) {
        }
        boolean ok = false;
        if (recStart != 0 && recorder != null) {
            try {
                recorder.stop();
                ok = true;
            } catch (Exception e) {
                showStatus("Video bahut chhota tha / save nahi hua", 3000);
            }
        }
        cleanupRecorder(!ok);
        if (ok) showStatus("✓ Video saved → " + FOLDER, 2500);
        recStart = 0;
        refreshChips();
        if (restartPreview) startSession();
    }

    private void cleanupRecorder(boolean deleteFile) {
        if (recorder != null) {
            try {
                recorder.reset();
            } catch (Exception ignored) {
            }
            recorder.release();
            recorder = null;
        }
        if (vPfd != null) {
            try {
                vPfd.close();
            } catch (Exception ignored) {
            }
            vPfd = null;
        }
        if (vUri != null) {
            if (deleteFile) {
                deleteQuiet(vUri);
            } else {
                try {
                    publish(vUri);
                } catch (Exception ignored) {
                }
            }
            vUri = null;
        }
    }

    private void tickTimer() {
        if (!recording || recStart == 0) return;
        long s = (SystemClock.elapsedRealtime() - recStart) / 1000;
        statusText.setText(String.format(Locale.US, "● REC  %02d:%02d", s / 60, s % 60));
        statusText.setVisibility(View.VISIBLE);
        statusText.setTag(null);
        main.postDelayed(this::tickTimer, 500);
    }

    // =====================================================================
    // Tap to focus
    // =====================================================================

    private void onTap(float x, float y, int vw, int vh) {
        if (device == null || session == null || activeArray == null || vw == 0 || vh == 0) return;
        if (maxAfRegions == 0 && maxAeRegions == 0) return;
        float nx = x / vw, ny = y / vh;
        if (cur.facing == CameraCharacteristics.LENS_FACING_FRONT) nx = 1f - nx;
        float sx, sy;
        switch (sensorOrient) {
            case 90:
                sx = ny;
                sy = 1f - nx;
                break;
            case 270:
                sx = 1f - ny;
                sy = nx;
                break;
            case 180:
                sx = 1f - nx;
                sy = 1f - ny;
                break;
            default:
                sx = nx;
                sy = ny;
        }
        int w = activeArray.width(), h = activeArray.height();
        int half = Math.min(w, h) / 12;
        int cx = Math.round(sx * w), cy = Math.round(sy * h);
        int left = Math.max(0, Math.min(w - 2 * half, cx - half));
        int top = Math.max(0, Math.min(h - 2 * half, cy - half));
        tapRect = new MeteringRectangle(left, top, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1);
        manualFocus = false;
        overlay.showFocus(x, y);
        refreshParamUi();
        updateRepeating();
        if (hasAf && maxAfRegions > 0) {
            try {
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                for (Surface s : repeatTargets) b.addTarget(s);
                applySettings(b, mode == MODE_VIDEO);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(b.build(), null, bg);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                session.capture(b.build(), null, bg);
            } catch (Exception e) {
                Log.w(TAG, "af trigger", e);
            }
        }
    }

    // =====================================================================
    // UI actions
    // =====================================================================

    private void onShutter() {
        if (mode == MODE_PHOTO) {
            takePhoto();
        } else if (recording) {
            stopRecording(true);
        } else {
            startRecording();
        }
        shutter.setState(mode == MODE_VIDEO, recording);
    }

    private void onModeToggle() {
        if (recording) return;
        mode = mode == MODE_PHOTO ? MODE_VIDEO : MODE_PHOTO;
        refreshChips();
        refreshParamUi();
        startSession();
    }

    private void onParamChip(int p) {
        selParam = selParam == p ? -1 : p;
        refreshParamUi();
    }

    private void onSlider(int progress) {
        float t = progress / 1000f;
        switch (selParam) {
            case P_ISO:
                if (isoRange == null) return;
                if (!manualExp) expNs = clampExp(lastExp);
                manualExp = true;
                iso = isoRange.clamp((int) Math.round(logLerp(isoRange.getLower(), isoRange.getUpper(), t)));
                break;
            case P_SHUT:
                if (expRange == null) return;
                if (!manualExp && isoRange != null) iso = isoRange.clamp(lastIso);
                manualExp = true;
                expNs = (long) logLerp(expRange.getLower(), expMaxUsable(), t);
                break;
            case P_FOCUS:
                manualFocus = true;
                tapRect = null;
                focusDist = t * minFocus;
                break;
            case P_WB:
                awbIdx = Math.max(0, Math.min(awbModes.length - 1, progress));
                break;
            case P_EV:
                if (evRange == null) return;
                evIdx = evRange.getLower() + progress;
                break;
            case P_ZOOM:
                if (zoomRange == null) return;
                zoom = (float) logLerp(zoomRange.getLower(), zoomRange.getUpper(), t);
                break;
            default:
                return;
        }
        updateParamLabels();
        updateRepeating();
    }

    private void onAuto() {
        switch (selParam) {
            case P_ISO:
            case P_SHUT:
                manualExp = false;
                break;
            case P_FOCUS:
                manualFocus = false;
                tapRect = null;
                break;
            case P_WB:
                awbIdx = 0;
                break;
            case P_EV:
                evIdx = 0;
                break;
            case P_ZOOM:
                zoom = 1f;
                break;
            default:
                return;
        }
        refreshParamUi();
        updateRepeating();
    }

    private long expMaxUsable() {
        long max = expRange.getUpper();
        if (mode == MODE_VIDEO) max = Math.min(max, 1_000_000_000L / vFps);
        return Math.max(max, expRange.getLower() + 1);
    }

    private long clampExp(long e) {
        if (expRange == null) return e;
        return Math.max(expRange.getLower(), Math.min(expMaxUsable(), e));
    }

    private static double logLerp(double a, double b, double t) {
        a = Math.max(a, 1e-9);
        b = Math.max(b, a * 1.0001);
        return Math.exp(Math.log(a) + t * (Math.log(b) - Math.log(a)));
    }

    private static double invLog(double v, double a, double b) {
        a = Math.max(a, 1e-9);
        b = Math.max(b, a * 1.0001);
        v = Math.max(a, Math.min(b, v));
        return (Math.log(v) - Math.log(a)) / (Math.log(b) - Math.log(a));
    }

    // ---------------- labels ----------------

    private static String fmtShutter(long ns) {
        if (ns >= 300_000_000L) return String.format(Locale.US, "%.1fs", ns / 1e9);
        return "1/" + Math.round(1e9 / ns);
    }

    private static String fmtDist(float diopters) {
        if (diopters <= 0.0001f) return "∞";
        float m = 1f / diopters;
        return m >= 10 ? "∞" : String.format(Locale.US, "%.2fm", m);
    }

    private static String wbName(int m) {
        switch (m) {
            case CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT:
                return "TUNGSTEN";
            case CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT:
                return "FLUOR";
            case CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT:
                return "WARM FL";
            case CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT:
                return "DAYLIGHT";
            case CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT:
                return "CLOUDY";
            case CameraMetadata.CONTROL_AWB_MODE_TWILIGHT:
                return "TWILIGHT";
            case CameraMetadata.CONTROL_AWB_MODE_SHADE:
                return "SHADE";
            default:
                return "AUTO";
        }
    }

    private String paramValue(int p) {
        switch (p) {
            case P_ISO:
                return manualExp ? String.valueOf(iso) : "A";
            case P_SHUT:
                return manualExp ? fmtShutter(Math.min(expNs, expRange != null ? expMaxUsable() : expNs)) : "A";
            case P_FOCUS:
                return manualFocus ? fmtDist(focusDist) : (tapRect != null ? "TAP" : "AF");
            case P_WB:
                return wbName(awbModes[Math.min(awbIdx, awbModes.length - 1)]);
            case P_EV:
                return String.format(Locale.US, "%+.1f", evIdx * evStep);
            case P_ZOOM:
                return String.format(Locale.US, "%.1fx", zoom);
            default:
                return "";
        }
    }

    private boolean paramAvailable(int p) {
        if (cur == null) return false;
        switch (p) {
            case P_ISO:
            case P_SHUT:
                return cur.manual && isoRange != null && expRange != null;
            case P_FOCUS:
                return minFocus > 0;
            case P_WB:
                return awbModes.length > 1;
            case P_EV:
                return evRange != null && evRange.getUpper() > evRange.getLower() && !manualExp;
            case P_ZOOM:
                return zoomRange != null;
            default:
                return false;
        }
    }

    private void updateParamLabels() {
        for (int i = 0; i < paramChips.length; i++) {
            String n = i == P_SHUT ? "S" : P_NAMES[i];
            paramChips[i].setText(i == P_WB || i == P_ZOOM ? paramValue(i) : n + " " + paramValue(i));
        }
        if (selParam >= 0) sliderLabel.setText(P_NAMES[selParam] + "\n" + paramValue(selParam));
    }

    private void refreshParamUi() {
        if (selParam >= 0 && !paramAvailable(selParam)) selParam = -1;
        for (int i = 0; i < paramChips.length; i++) {
            paramChips[i].setVisibility(paramAvailable(i) ? View.VISIBLE : View.GONE);
            setChipOn(paramChips[i], i == selParam);
        }
        if (selParam < 0) {
            sliderRow.setVisibility(View.GONE);
        } else {
            sliderRow.setVisibility(View.VISIBLE);
            int max = 1000, prog = 0;
            switch (selParam) {
                case P_ISO:
                    prog = (int) Math.round(1000 * invLog(manualExp ? iso : lastIso, isoRange.getLower(), isoRange.getUpper()));
                    break;
                case P_SHUT:
                    prog = (int) Math.round(1000 * invLog(manualExp ? expNs : lastExp, expRange.getLower(), expMaxUsable()));
                    break;
                case P_FOCUS:
                    prog = minFocus > 0 ? Math.round(1000 * focusDist / minFocus) : 0;
                    break;
                case P_WB:
                    max = awbModes.length - 1;
                    prog = awbIdx;
                    break;
                case P_EV:
                    max = evRange.getUpper() - evRange.getLower();
                    prog = evIdx - evRange.getLower();
                    break;
                case P_ZOOM:
                    prog = (int) Math.round(1000 * invLog(zoom, zoomRange.getLower(), zoomRange.getUpper()));
                    break;
                default:
                    break;
            }
            slider.setMax(max);
            slider.setProgress(prog);
        }
        updateParamLabels();
    }

    private void refreshChips() {
        if (cur != null) lensChip.setText(cur.label);
        modeChip.setText(mode == MODE_PHOTO ? "PHOTO ⇄" : "VIDEO ⇄");
        boolean photo = mode == MODE_PHOTO;
        fmtChip.setVisibility(photo ? View.VISIBLE : View.GONE);
        gridChip.setVisibility(View.VISIBLE);
        resChip.setVisibility(photo ? View.GONE : View.VISIBLE);
        fpsChip.setVisibility(photo ? View.GONE : View.VISIBLE);
        brChip.setVisibility(photo ? View.GONE : View.VISIBLE);
        profChip.setVisibility(photo ? View.GONE : View.VISIBLE);
        eisChip.setVisibility(!photo && hasEis ? View.VISIBLE : View.GONE);

        if (cur != null && !cur.raw) {
            fmtChip.setText("JPG (RAW n/a)");
        } else {
            fmtChip.setText(fmt == FMT_RAW_JPG ? "RAW + JPG" : fmt == FMT_JPG ? "JPG" : "RAW");
        }
        setChipOn(fmtChip, cur != null && cur.raw && fmt != FMT_JPG);
        gridChip.setText("GRID");
        setChipOn(gridChip, gridOn);
        overlay.setGrid(gridOn);

        if (!vSizes.isEmpty()) {
            Size s = vSizes.get(vSizeIdx);
            String res = s.getHeight() >= 2160 ? "4K" : s.getHeight() + "p";
            resChip.setText(res + " · " + (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(vMime) ? "HEVC" : "H.264"));
        }
        fpsChip.setText(vFps + " fps");
        brChip.setText(Math.round(effectiveBitrate() / 1e6) + " Mbps");
        profChip.setText(profile == PROF_FLAT && !hasCurve ? "FLAT (n/a)" : PROF_NAMES[profile]);
        setChipOn(profChip, profile != PROF_STD);
        eisChip.setText(eisOn ? "EIS ON" : "EIS OFF");
        setChipOn(eisChip, eisOn);

        float a = recording ? 0.35f : 1f;
        for (View v : new View[]{modeChip, lensChip, fmtChip, resChip, fpsChip, brChip, profChip, eisChip}) {
            v.setAlpha(a);
        }
        shutter.setState(mode == MODE_VIDEO, recording);
        if (!recording && statusText.getTag() == null) statusText.setVisibility(View.GONE);
    }

    private void showStatus(final String msg, final long ms) {
        main.post(() -> {
            if (recording && recStart != 0 && !msg.startsWith("✓")) {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                return;
            }
            statusText.setText(msg);
            statusText.setVisibility(View.VISIBLE);
            final Object token = new Object();
            statusText.setTag(token);
            main.postDelayed(() -> {
                if (statusText.getTag() == token) {
                    statusText.setTag(null);
                    if (!recording) statusText.setVisibility(View.GONE);
                }
            }, ms);
        });
    }

    // =====================================================================
    // UI building (all in code, no XML layouts)
    // =====================================================================

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView chip(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(0x66000000);
        g.setStroke(dp(1), 0x55FFFFFF);
        t.setBackground(g);
        t.setOnClickListener(l);
        return t;
    }

    private void setChipOn(TextView t, boolean on) {
        GradientDrawable g = (GradientDrawable) t.getBackground();
        g.setColor(on ? ACCENT : 0x66000000);
        g.setStroke(dp(1), on ? ACCENT : 0x55FFFFFF);
        t.setTextColor(on ? Color.BLACK : Color.WHITE);
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(4), 0, dp(4), 0);
        return lp;
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                if (hasPerm(Manifest.permission.CAMERA)) openCamera();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture s) {
            }
        });
        textureView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingProceed != null && v.getWidth() == targetW && v.getHeight() == targetH) {
                Runnable go = pendingProceed;
                pendingProceed = null;
                main.post(go);
            }
        });
        root.addView(textureView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        overlay = new OverlayView(this, dp(1), dp(36));
        overlay.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP) {
                onTap(e.getX(), e.getY(), v.getWidth(), v.getHeight());
                v.performClick();
            }
            return true;
        });
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        // ---- top bar: format / video settings ----
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xCC000000, 0x00000000}));
        HorizontalScrollView topScroll = new HorizontalScrollView(this);
        topScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout topChips = new LinearLayout(this);
        topChips.setOrientation(LinearLayout.HORIZONTAL);

        fmtChip = chip("RAW + JPG", v -> {
            if (cur == null || !cur.raw || recording) return;
            fmt = (fmt + 1) % 3;
            refreshChips();
        });
        gridChip = chip("GRID", v -> {
            gridOn = !gridOn;
            refreshChips();
        });
        resChip = chip("4K", v -> {
            if (recording || vSizes.isEmpty()) return;
            vSizeIdx = (vSizeIdx + 1) % vSizes.size();
            buildFpsList();
            refreshChips();
            startSession();
        });
        fpsChip = chip("30 fps", v -> {
            if (recording || vFpsList.isEmpty()) return;
            int i = vFpsList.indexOf(vFps);
            vFps = vFpsList.get((i + 1) % vFpsList.size());
            pickEncoder();
            refreshChips();
            refreshParamUi();
            updateRepeating();
        });
        brChip = chip("100 Mbps", v -> {
            if (recording) return;
            vBitrateIdx = (vBitrateIdx + 1) % BITRATES_MBPS.length;
            refreshChips();
        });
        profChip = chip("STANDARD", v -> {
            if (recording) return;
            profile = (profile + 1) % 3;
            refreshChips();
            updateRepeating();
        });
        eisChip = chip("EIS OFF", v -> {
            if (recording) return;
            eisOn = !eisOn;
            refreshChips();
            updateRepeating();
        });
        TextView infoChip = chip("ⓘ INFO", v -> showCameraInfo());
        for (TextView t : new TextView[]{fmtChip, resChip, fpsChip, brChip, profChip, eisChip, gridChip, infoChip}) {
            topChips.addView(t, chipLp());
        }
        topScroll.addView(topChips);
        topBar.addView(topScroll, new LinearLayout.LayoutParams(-1, -2));
        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // ---- status pill ----
        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(13);
        statusText.setTypeface(Typeface.DEFAULT_BOLD);
        statusText.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable sg = new GradientDrawable();
        sg.setCornerRadius(dp(16));
        sg.setColor(0xAA000000);
        statusText.setBackground(sg);
        statusText.setVisibility(View.GONE);
        statusLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        statusLp.topMargin = dp(64);
        root.addView(statusText, statusLp);

        // ---- bottom panel ----
        bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xEE000000, 0x99000000, 0x00000000}));

        infoText = new TextView(this);
        infoText.setTextColor(0xCCFFFFFF);
        infoText.setTextSize(12);
        infoText.setTypeface(Typeface.MONOSPACE);
        infoText.setGravity(Gravity.CENTER);
        bottom.addView(infoText, new LinearLayout.LayoutParams(-1, -2));

        sliderRow = new LinearLayout(this);
        sliderRow.setOrientation(LinearLayout.HORIZONTAL);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        sliderRow.setPadding(0, dp(6), 0, dp(2));
        sliderLabel = new TextView(this);
        sliderLabel.setTextColor(ACCENT);
        sliderLabel.setTextSize(12);
        sliderLabel.setTypeface(Typeface.DEFAULT_BOLD);
        sliderLabel.setGravity(Gravity.CENTER);
        sliderRow.addView(sliderLabel, new LinearLayout.LayoutParams(dp(78), -2));
        slider = new SeekBar(this);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) onSlider(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
            }
        });
        sliderRow.addView(slider, new LinearLayout.LayoutParams(0, dp(40), 1f));
        autoChip = chip("AUTO", v -> onAuto());
        sliderRow.addView(autoChip, chipLp());
        sliderRow.setVisibility(View.GONE);
        bottom.addView(sliderRow, new LinearLayout.LayoutParams(-1, -2));

        HorizontalScrollView pScroll = new HorizontalScrollView(this);
        pScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        pRow.setPadding(0, dp(8), 0, dp(4));
        for (int i = 0; i < paramChips.length; i++) {
            final int p = i;
            paramChips[i] = chip(P_NAMES[i], v -> onParamChip(p));
            pRow.addView(paramChips[i], chipLp());
        }
        pScroll.addView(pRow);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-2, -2);
        pLp.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.addView(pScroll, pLp);

        FrameLayout controls = new FrameLayout(this);
        modeChip = chip("PHOTO ⇄", v -> onModeToggle());
        modeChip.setTextSize(13);
        controls.addView(modeChip, new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));
        shutter = new ShutterView(this, dp(4));
        shutter.setOnClickListener(v -> onShutter());
        controls.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));
        lensChip = chip("LENS", v -> showLensPicker());
        lensChip.setOnLongClickListener(v -> {
            showCameraInfo();
            return true;
        });
        lensChip.setTextSize(13);
        controls.addView(lensChip, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, dp(104));
        bottom.addView(controls, cLp);

        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topBar.setPadding(dp(8), i.top + dp(10), dp(8), dp(22));
            bottom.setPadding(dp(14), dp(28), dp(14), i.bottom + dp(6));
            statusLp.topMargin = i.top + dp(66);
            statusText.setLayoutParams(statusLp);
            return ins;
        });
        refreshParamUi();
    }

    // =====================================================================
    // Custom views
    // =====================================================================

    /** Rule-of-thirds grid, tap-to-focus ring and capture flash. */
    static class OverlayView extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flashPaint = new Paint();
        private final float radius;
        private boolean grid = true;
        private float fx = -1, fy = -1;
        private long focusAt, flashAt;

        OverlayView(Context c, int strokePx, int radiusPx) {
            super(c);
            line.setColor(0x55FFFFFF);
            line.setStrokeWidth(strokePx);
            ring.setColor(ACCENT);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(strokePx * 2);
            flashPaint.setColor(Color.BLACK);
            radius = radiusPx;
        }

        void setGrid(boolean g) {
            grid = g;
            invalidate();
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

    /** Shutter: white = photo, red circle = video ready, red square = recording. */
    static class ShutterView extends View {
        private final Paint outer = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float stroke;
        private boolean video, rec;

        ShutterView(Context c, int strokePx) {
            super(c);
            stroke = strokePx;
            outer.setStyle(Paint.Style.STROKE);
            outer.setStrokeWidth(strokePx);
            outer.setColor(Color.WHITE);
            setClickable(true);
        }

        void setState(boolean video, boolean rec) {
            this.video = video;
            this.rec = rec;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - stroke;
            c.drawCircle(cx, cy, r, outer);
            inner.setColor(video ? 0xFFE53935 : Color.WHITE);
            if (isPressed()) inner.setAlpha(170);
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
