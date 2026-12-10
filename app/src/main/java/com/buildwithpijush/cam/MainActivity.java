package com.buildwithpijush.cam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Insets;
import android.graphics.Rect;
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
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.LensShadingMap;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.RggbChannelVector;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.camera2.params.TonemapCurve;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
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
import android.util.Pair;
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
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PijushCam v2: Camera2 + GPU engine.
 * Modes: NIGHT / HDR+ (RAW burst merge, our own RAW developer), PHOTO (RAW+JPG), VIDEO, CINEMA
 * (24fps, 180-degree shutter with auto-ISO, no over-sharpening, live LUT, grain, letterbox).
 */
public class MainActivity extends Activity implements GlEngine.Callback {

    private static final String TAG = "PijushCam";
    private static final String FOLDER = "DCIM/PijushCam";
    private static final int ACCENT = Views.ACCENT;
    private static final int REQ_PERM = 1, REQ_CUBE = 2;

    static final int MODE_NIGHT = 0, MODE_HDR = 1, MODE_PHOTO = 2, MODE_VIDEO = 3, MODE_CINEMA = 4;
    private static final String[] MODE_NAMES = {"NIGHT", "HDR+", "PHOTO", "VIDEO", "CINEMA"};
    private static final int FMT_RAW_JPG = 0, FMT_JPG = 1, FMT_RAW = 2;
    private static final int P_ISO = 0, P_SHUT = 1, P_FOCUS = 2, P_WB = 3, P_EV = 4, P_ZOOM = 5;
    private static final String[] P_NAMES = {"ISO", "SHUTTER", "FOCUS", "WB", "EV", "ZOOM"};
    private static final int PROF_STD = 0, PROF_NATURAL = 1, PROF_FLAT = 2;
    private static final String[] PROF_NAMES = {"STANDARD", "NATURAL", "FLAT LOG"};
    private static final int[] BITRATES_MBPS = {20, 50, 100, 150, 200};
    private static final float BARS_239 = (16f / 9f) / 2.39f;

    // ======================================================================== data classes
    static class CamInfo {
        String openId, physId;
        boolean logical;
        int facing;
        float focal35, sensorArea;
        boolean raw, manual;
        Range<Float> zoom;
        String label;
    }

    static class Shot {
        boolean wantRaw, wantJpeg, rawDone, jpegDone;
        int orient;
        String base, physId;
        CameraCharacteristics chars;
        TotalCaptureResult result;
        Image raw;
        Grade.Lut lut;
        float grain, vignette, denoise, sharpen;
    }

    static class BurstJob {
        int total, received;
        boolean night, finished;
        int orient, cfa;
        String base, physId;
        CameraCharacteristics chars;
        volatile TotalCaptureResult first;
        final CountDownLatch firstLatch = new CountDownLatch(1);
        Grade.Lut lut;
        float grain, vignette, denoise, sharpen;
        BurstMerger merger;
        float[] black;
        float white;
    }

    // ======================================================================== camera state
    private CameraManager manager;
    private final List<CamInfo> cams = new ArrayList<>();
    private final StringBuilder diag = new StringBuilder();
    private int camIdx = 0;
    private CamInfo cur;
    private CameraCharacteristics ch;
    private StreamConfigurationMap streamMap;
    private CameraDevice device;
    private CameraCaptureSession session;
    private boolean opening;
    private int openGen = 0, sessGen = 0;
    private HandlerThread bgThread;
    private Handler bg;
    private final Handler main = new Handler(Looper.getMainLooper());

    private GlEngine engine;
    private Surface camSurface;
    private ImageReader jpegReader, rawReader;
    private Size bufSize = new Size(1440, 1080);

    // capabilities
    private Range<Integer> isoRange;
    private Range<Long> expRange;
    private long maxFrameDur = 1_000_000_000L;
    private float minFocus;
    private Range<Integer> evRange;
    private float evStep = 1f / 3f;
    private int[] awbModes = {CameraMetadata.CONTROL_AWB_MODE_AUTO};
    private Range<Float> zoomRange;
    private boolean hasAf, hasOis, hasEis, hasCurve, hasEdgeOff, hasShadingMap;
    private int maxCurvePts = 64, maxAfRegions, maxAeRegions, sensorOrient = 90;
    private Rect activeArray;
    private Range<Integer>[] fpsRanges;

    // video options
    private final List<Size> vSizes = new ArrayList<>();
    private final List<Integer> vFpsList = new ArrayList<>();
    private int vSizeIdx = 0, vFps = 30, vBitrateIdx = 2, profile = PROF_NATURAL;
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
    private int selParam = -1;

    // cinema
    private boolean shutter180 = true, autoIso = true, barsOn = false;
    private int cineIso = 100;
    private long lastMeterWarn = 0;

    // grade
    private final Grade grade = new Grade();
    private volatile Grade.Lut lut;
    private float grain = 0f, vignette = 0f;
    private float videoSharpen = -0.3f, videoDenoise = 0f;   // sharpen < 0 = soften
    private float photoSharpen = 0f, photoDenoise = 0f;
    private boolean bake = true;
    private final AtomicInteger lutGen = new AtomicInteger();
    private ExecutorService lutExec, mergeExec, photoExec;

    // live values from the camera
    private volatile int lastIso = 100;
    private volatile long lastExp = 10_000_000L;
    private volatile float lastFocus = -1f;
    private volatile String activePhys = null;
    private volatile int deviceOrient = 0;
    private long lastInfoMs = 0;

    // capture state
    private volatile Shot pending;
    private volatile BurstJob burst;
    private VideoRecorder recorder;
    private ParcelFileDescriptor vPfd;
    private Uri vUri;
    private boolean recording;
    private long recStart;
    private volatile Uri lastUri;
    private volatile String lastMime = "image/jpeg";

    private SharedPreferences prefs;

    // ======================================================================== UI
    private FrameLayout root;
    private TextureView textureView;
    private Views.OverlayView overlay;
    private LinearLayout topBar, bottom, sliderRow, zoomRow, modeRow;
    private TextView infoText, statusText, sliderLabel, autoChip, lensChip, viewChip;
    private TextView fmtChip, lookChip, gridChip, resChip, fpsChip, brChip, profChip, eisChip, bakeChip, s180Chip, barsChip;
    private final TextView[] paramChips = new TextView[6];
    private final TextView[] modeTabs = new TextView[5];
    private SeekBar slider;
    private Views.ShutterView shutter;
    private FrameLayout.LayoutParams statusLp;
    private OrientationEventListener orientListener;

    // ======================================================================== lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        Window win = getWindow();
        win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        win.setDecorFitsSystemWindows(false);
        win.setNavigationBarColor(Color.TRANSPARENT);
        win.setStatusBarColor(Color.TRANSPARENT);
        manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        prefs = getSharedPreferences("pc", MODE_PRIVATE);
        lutExec = Executors.newSingleThreadExecutor();
        mergeExec = Executors.newSingleThreadExecutor();
        photoExec = Executors.newSingleThreadExecutor();
        loadPrefs();
        buildUi();
        orientListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o == ORIENTATION_UNKNOWN) return;
                int d = ((o + 45) / 90 * 90) % 360;
                if (d != deviceOrient) {
                    deviceOrient = d;
                    main.post(() -> overlay.setDeviceOrientation(d));
                }
            }
        };
        discoverCameras();
        applyGrade();
        String crash = CrashLog.takeCrash();
        if (crash != null) {
            main.postDelayed(() -> showTextDialog("Pichhli baar app crash hua tha",
                    "Ye report Copy karke bhej do, main fix kar dunga:\n\n" + crash), 700);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBg();
        if (orientListener.canDetectOrientation()) orientListener.enable();
        hideStatusBar();
        if (!hasPerm(Manifest.permission.CAMERA)) {
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, REQ_PERM);
            return;
        }
        ensureEngine();
        if (engine != null && camSurface != null) openCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording();
        closeCamera();
        orientListener.disable();
        stopBg();
        savePrefs();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseEngine();
        lutExec.shutdown();
        mergeExec.execute(GpuPhoto::releaseCurrent);
        photoExec.execute(GpuPhoto::releaseCurrent);
        mergeExec.shutdown();
        photoExec.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (hasPerm(Manifest.permission.CAMERA)) {
            ensureEngine();
            if (engine != null && camSurface != null) openCamera();
        } else {
            showStatus("Camera permission chahiye. Settings > Apps > PijushCam se allow karo.", 6000);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CUBE && res == RESULT_OK && data != null && data.getData() != null) {
            final Uri u = data.getData();
            lutExec.execute(() -> {
                try {
                    String name = LutStore.importUri(this, u);
                    main.post(() -> {
                        selectLook("cube:" + name);
                        showStatus("✓ LUT import: " + name, 2500);
                    });
                } catch (Exception e) {
                    showStatus("LUT import fail: " + e.getMessage(), 4000);
                }
            });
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

    private boolean isVideoMode() {
        return mode == MODE_VIDEO || mode == MODE_CINEMA;
    }

    private boolean isBurstMode() {
        return mode == MODE_NIGHT || mode == MODE_HDR;
    }

    private boolean manualCapable() {
        return cur != null && cur.manual && isoRange != null && expRange != null;
    }

    // ======================================================================== prefs
    private void loadPrefs() {
        mode = prefs.getInt("mode", MODE_PHOTO);
        if (mode < 0 || mode > MODE_CINEMA) mode = MODE_PHOTO;
        fmt = prefs.getInt("fmt", FMT_RAW_JPG);
        gridOn = prefs.getBoolean("grid", true);
        grade.lookId = prefs.getString("look", "natural");
        grade.strength = prefs.getFloat("strength", 1f);
        grain = prefs.getFloat("grain", 0f);
        videoSharpen = prefs.getFloat("vsharp", -0.3f);
        videoDenoise = prefs.getFloat("vden", 0f);
        photoSharpen = prefs.getFloat("psharp", 0f);
        photoDenoise = prefs.getFloat("pden", 0f);
        vignette = prefs.getFloat("vignette", 0f);
        bake = prefs.getBoolean("bake", true);
        profile = prefs.getInt("profile", PROF_NATURAL);
        vBitrateIdx = Math.min(BITRATES_MBPS.length - 1, prefs.getInt("vbr", 2));
        vFps = prefs.getInt("vfps", 30);
        vSizeIdx = prefs.getInt("vres", 0);
        eisOn = prefs.getBoolean("eis", false);
        shutter180 = prefs.getBoolean("s180", true);
        barsOn = prefs.getBoolean("bars", false);
        if (grade.lookId.startsWith("cube:")) {
            try {
                grade.custom = LutStore.load(this, grade.lookId.substring(5));
            } catch (Exception e) {
                grade.lookId = "natural";
                grade.custom = null;
            }
        } else if (Grade.findLook(grade.lookId) == Grade.LOOKS.get(0)) {
            grade.lookId = "natural";
        }
    }

    private void savePrefs() {
        prefs.edit()
                .putInt("mode", mode).putInt("fmt", fmt).putBoolean("grid", gridOn)
                .putString("look", grade.lookId).putFloat("strength", grade.strength)
                .putFloat("grain", grain).putFloat("vignette", vignette)
                .putFloat("vsharp", videoSharpen).putFloat("vden", videoDenoise)
                .putFloat("psharp", photoSharpen).putFloat("pden", photoDenoise)
                .putBoolean("bake", bake).putInt("profile", profile).putInt("vbr", vBitrateIdx)
                .putInt("vfps", vFps).putInt("vres", vSizeIdx).putBoolean("eis", eisOn)
                .putBoolean("s180", shutter180).putBoolean("bars", barsOn)
                .apply();
    }

    // ======================================================================== GPU engine
    private void ensureEngine() {
        if (engine != null || textureView == null || !textureView.isAvailable() || !hasPerm(Manifest.permission.CAMERA)) {
            return;
        }
        engine = new GlEngine(textureView.getSurfaceTexture(), this);
        pushEngineOptions();
        Grade.Lut l = lut;
        if (l != null) engine.setLut(l);
    }

    private void releaseEngine() {
        if (recording) stopRecording();
        closeCamera();
        if (engine != null) {
            engine.release();
            engine = null;
        }
        if (camSurface != null) {
            camSurface.release();
            camSurface = null;
        }
    }

    @Override
    public void onCameraTexture(SurfaceTexture st) {
        main.post(() -> {
            if (engine == null) return;
            if (camSurface != null) camSurface.release();
            camSurface = new Surface(st);
            openCamera();
        });
    }

    @Override
    public void onLuma(float luma) {
        main.post(() -> onMeter(luma));
    }

    @Override
    public void onGlError(String message) {
        CrashLog.note(message);
        showStatus(message, 6000);
    }

    private void pushEngineOptions() {
        if (engine == null) return;
        boolean video = isVideoMode();
        boolean lutOn = !grade.isIdentity();
        engine.setOptions(lutOn, video && bake, grain, vignette,
                video ? videoSharpen : photoSharpen, video ? videoDenoise : photoDenoise * 0.6f);
        engine.setMetering(mode == MODE_CINEMA && shutter180 && autoIso && manualCapable());
    }

    /** Rebuilds the LUT for the current look / mode in the background and sends it to the GPU. */
    private void applyGrade() {
        grade.logInput = isVideoMode() && profile == PROF_FLAT;
        final Grade g = grade.copy();
        final int gen = lutGen.incrementAndGet();
        lutExec.execute(() -> {
            Grade.Lut l = null;
            try {
                if (!g.isIdentity()) l = g.build();
            } catch (Exception e) {
                CrashLog.note("lut build", e);
            }
            final Grade.Lut fl = l;
            main.post(() -> {
                if (gen != lutGen.get()) return;
                lut = fl;
                if (engine != null) engine.setLut(fl);
                pushEngineOptions();
            });
        });
        pushEngineOptions();
    }

    private void selectLook(String id) {
        if (id.startsWith("cube:")) {
            try {
                grade.custom = LutStore.load(this, id.substring(5));
            } catch (Exception e) {
                showStatus("LUT load fail: " + e.getMessage(), 3000);
                return;
            }
        } else {
            grade.custom = null;
        }
        grade.lookId = id;
        applyGrade();
        refreshChips();
    }

    private String lookName() {
        if (grade.lookId.startsWith("cube:")) return "▣ " + grade.lookId.substring(5);
        return Grade.findLook(grade.lookId).name;
    }

    // ======================================================================== camera discovery
    private static boolean isLogical(CameraCharacteristics c) {
        return contains(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA);
    }

    private void discoverCameras() {
        cams.clear();
        diag.setLength(0);
        diag.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("  Android ").append(Build.VERSION.RELEASE)
                .append("  heap ").append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append("MB\n\n");

        LinkedHashSet<String> publicIds = new LinkedHashSet<>();
        try {
            publicIds.addAll(Arrays.asList(manager.getCameraIdList()));
        } catch (Exception e) {
            CrashLog.note("id list", e);
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>(publicIds);
        for (int i = 0; i < 64; i++) ids.add(String.valueOf(i));

        Map<String, CameraCharacteristics> chars = new LinkedHashMap<>();
        for (String id : ids) {
            try {
                chars.put(id, manager.getCameraCharacteristics(id));
            } catch (Exception ignored) {
                // id does not exist
            }
        }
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
        if (physParent.isEmpty()) diag.append("(Phone ne koi multi-lens 'logical' camera nahi bataya)\n");

        for (Map.Entry<String, CameraCharacteristics> e : chars.entrySet()) {
            String id = e.getKey();
            CameraCharacteristics c = e.getValue();
            boolean physOnly = physParent.containsKey(id) && !publicIds.contains(id);
            String parent = physParent.get(id);
            CamInfo ci = makeInfo(c, physOnly ? parent : id, physOnly ? id : null,
                    parent != null ? chars.get(parent) : null);
            appendDiag(id, c, publicIds.contains(id), parent, ci != null);
            if (ci != null) cams.add(ci);
        }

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

    private CamInfo makeInfo(CameraCharacteristics c, String openId, String physId, CameraCharacteristics parent) {
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        if (facing == null || facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return null;
        StreamConfigurationMap m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (m == null && parent != null) m = parent.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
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
                diag.append(String.format(Locale.US, " (~%dmm eq)",
                        Math.round(fl[0] * 43.27 / Math.hypot(ss.getWidth(), ss.getHeight()))));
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
        if (c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) == null) diag.append("  no-stream-map");
        if (parent != null) diag.append("  inside ID ").append(parent);
        if (!usable) diag.append("  (skipped)");
        diag.append('\n');
    }

    private void loadCaps() throws CameraAccessException {
        ch = manager.getCameraCharacteristics(cur.physId != null ? cur.physId : cur.openId);
        CameraCharacteristics logicalCh = cur.physId != null ? manager.getCameraCharacteristics(cur.openId) : ch;
        streamMap = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (streamMap == null) streamMap = logicalCh.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        expRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Long mfd = ch.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        maxFrameDur = mfd != null ? mfd : 1_000_000_000L;
        Float mf = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        minFocus = mf != null ? mf : 0f;
        evRange = logicalCh.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational st = logicalCh.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evStep = st != null ? st.floatValue() : 1f / 3f;

        int[] aw = logicalCh.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        List<Integer> awl = new ArrayList<>();
        awl.add(CameraMetadata.CONTROL_AWB_MODE_AUTO);
        if (aw != null) {
            for (int a : aw) {
                if (a != CameraMetadata.CONTROL_AWB_MODE_OFF && a != CameraMetadata.CONTROL_AWB_MODE_AUTO) awl.add(a);
            }
        }
        awbModes = new int[awl.size()];
        for (int i = 0; i < awl.size(); i++) awbModes[i] = awl.get(i);

        zoomRange = logicalCh.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (zoomRange != null && zoomRange.getUpper() <= 1.01f && zoomRange.getLower() >= 0.99f) zoomRange = null;
        hasAf = contains(logicalCh.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) && minFocus > 0;
        hasOis = contains(ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        hasEis = contains(logicalCh.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        hasCurve = contains(logicalCh.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE);
        Integer mcp = logicalCh.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        maxCurvePts = mcp != null ? mcp : 64;
        hasEdgeOff = contains(logicalCh.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), CameraMetadata.EDGE_MODE_OFF);
        hasShadingMap = contains(logicalCh.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES),
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
        maxAfRegions = nz(logicalCh.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF));
        maxAeRegions = nz(logicalCh.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE));
        sensorOrient = nz(ch.get(CameraCharacteristics.SENSOR_ORIENTATION));
        activeArray = logicalCh.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        fpsRanges = logicalCh.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (cur.physId != null) {
            zoomRange = null;
            maxAfRegions = 0;
            maxAeRegions = 0;
        }
        if (isoRange != null) iso = isoRange.clamp(iso);
        if (expRange != null) expNs = expRange.clamp(expNs);
        if (!manualCapable()) manualExp = false;
        if (minFocus <= 0) manualFocus = false;
        focusDist = Math.min(focusDist, minFocus);
        evIdx = 0;
        zoom = 1f;
        tapRect = null;
        awbIdx = 0;
        lastFocus = -1f;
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

    // ======================================================================== video options
    private void buildVideoOptions() {
        vSizes.clear();
        // Frames go camera -> GPU texture -> encoder, so a size must work for both.
        Size[] rec = streamMap != null ? streamMap.getOutputSizes(MediaRecorder.class) : null;
        Size[] tex = streamMap != null ? streamMap.getOutputSizes(SurfaceTexture.class) : null;
        if (rec == null) rec = new Size[0];
        if (tex == null) tex = new Size[0];
        List<Size> texList = Arrays.asList(tex);
        Size[] all = rec;
        int[][] wanted = {{3840, 2160}, {1920, 1080}, {1280, 720}};
        for (int[] w : wanted) {
            for (Size s : all) {
                if (s.getWidth() == w[0] && s.getHeight() == w[1] && (texList.isEmpty() || texList.contains(s))) {
                    vSizes.add(s);
                    break;
                }
            }
        }
        if (vSizes.isEmpty()) vSizes.add(all.length > 0 ? all[0] : new Size(1920, 1080));
        if (vSizeIdx >= vSizes.size() || vSizeIdx < 0) vSizeIdx = 0;
        buildFpsList();
    }

    private void buildFpsList() {
        vFpsList.clear();
        Size s = vSizes.get(vSizeIdx);
        long minDur = 0;
        try {
            if (streamMap != null) minDur = streamMap.getOutputMinFrameDuration(SurfaceTexture.class, s);
        } catch (Exception ignored) {
        }
        for (int f : new int[]{24, 25, 30, 60}) {
            boolean rangeOk = false;
            if (fpsRanges != null) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getLower() <= f && r.getUpper() >= f && (r.getLower() == f || f == 24 || f == 25)) rangeOk = true;
                }
            }
            if (!rangeOk) continue;
            if (minDur > 0 && minDur > 1_000_000_000L / f + 200_000L) continue;
            if (VideoGrader.maxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, s.getWidth(), s.getHeight(), f) <= 0
                    && VideoGrader.maxBitrate(MediaFormat.MIMETYPE_VIDEO_AVC, s.getWidth(), s.getHeight(), f) <= 0) continue;
            vFpsList.add(f);
        }
        if (vFpsList.isEmpty()) vFpsList.add(30);
        if (!vFpsList.contains(vFps)) vFps = vFpsList.contains(30) ? 30 : vFpsList.get(0);
        pickEncoder();
    }

    private void pickEncoder() {
        Size s = vSizes.get(vSizeIdx);
        int hevc = VideoGrader.maxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, s.getWidth(), s.getHeight(), vFps);
        if (hevc > 0) {
            vMime = MediaFormat.MIMETYPE_VIDEO_HEVC;
            vMaxBitrate = hevc;
        } else {
            int avc = VideoGrader.maxBitrate(MediaFormat.MIMETYPE_VIDEO_AVC, s.getWidth(), s.getHeight(), vFps);
            vMime = MediaFormat.MIMETYPE_VIDEO_AVC;
            vMaxBitrate = avc > 0 ? avc : 50_000_000;
        }
    }

    private int effectiveBitrate() {
        return Math.min(BITRATES_MBPS[vBitrateIdx] * 1_000_000, vMaxBitrate);
    }

    /** AE range for the chosen fps: exact (f,f) if the phone has it, else the closest one containing f. */
    private Range<Integer> fpsRangeFor(int f) {
        Range<Integer> best = null;
        if (fpsRanges != null) {
            for (Range<Integer> r : fpsRanges) {
                if (r.getLower() == f && r.getUpper() == f) return r;
                if (r.getLower() <= f && r.getUpper() >= f && (best == null || r.getUpper() - r.getLower() < best.getUpper() - best.getLower())) {
                    best = r;
                }
            }
        }
        return best != null ? best : new Range<>(f, f);
    }

    // ======================================================================== open / close
    private void openCamera() {
        if (device != null || opening || cams.isEmpty() || bg == null || camSurface == null
                || !hasPerm(Manifest.permission.CAMERA)) {
            if (cams.isEmpty()) showStatus("Koi camera nahi mila", 4000);
            return;
        }
        cur = cams.get(Math.min(camIdx, cams.size() - 1));
        try {
            loadCaps();
        } catch (Exception e) {
            showStatus("Camera info error: " + e.getMessage(), 4000);
            return;
        }
        if (mode == MODE_CINEMA) enterCinemaDefaults(false);
        refreshChips();
        refreshParamUi();
        buildZoomRow();
        pushEngineOptions();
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
                        CrashLog.note("open " + cur.label + " error " + error);
                        showStatus("Ye lens (" + cur.label + ") open nahi hua, error " + error
                                + ". Dusra lens chuno ya ⓘ INFO bhejo.", 6000);
                    }
                }
            });
        } catch (Exception e) {
            opening = false;
            CrashLog.note("openCamera", e);
            showStatus("Camera open error: " + e.getMessage(), 4000);
        }
    }

    private void closeCamera() {
        openGen++;
        sessGen++;
        opening = false;
        closeSessionOnly();
        if (device != null) {
            device.close();
            device = null;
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

    // ======================================================================== session
    private void startSession() {
        if (device == null || camSurface == null || engine == null || streamMap == null) return;
        final int gen = ++sessGen;
        closeSessionOnly();
        try {
            if (isVideoMode()) {
                bufSize = vSizes.get(vSizeIdx);
            } else {
                Size js = largest(streamMap.getOutputSizes(ImageFormat.JPEG));
                bufSize = choosePreview(streamMap.getOutputSizes(SurfaceTexture.class),
                        (float) js.getWidth() / js.getHeight(), 1440);
                jpegReader = ImageReader.newInstance(js.getWidth(), js.getHeight(), ImageFormat.JPEG, 2);
                jpegReader.setOnImageAvailableListener(this::onJpeg, bg);
                if (cur.raw) {
                    Size rs = largest(streamMap.getOutputSizes(ImageFormat.RAW_SENSOR));
                    rawReader = ImageReader.newInstance(rs.getWidth(), rs.getHeight(), ImageFormat.RAW_SENSOR, 4);
                    rawReader.setOnImageAvailableListener(this::onRaw, bg);
                }
            }
        } catch (Exception e) {
            CrashLog.note("setup", e);
            showStatus("Setup error: " + e.getMessage(), 4000);
            return;
        }
        engine.setBufferSize(bufSize.getWidth(), bufSize.getHeight());
        layoutPreview();
        createSessionNow(gen);
    }

    private void createSessionNow(final int gen) {
        try {
            CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (gen != sessGen || device == null) {
                        s.close();
                        return;
                    }
                    session = s;
                    updateRepeating();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (gen == sessGen) {
                        CrashLog.note("session configure failed on " + cur.label);
                        showStatus(cur.physId != null
                                ? "Ye lens seedha nahi khula. AUTO lens pe 2x zoom try karo."
                                : "Camera session fail (ye combination supported nahi)", 5000);
                    }
                }
            };
            SessionConfiguration sc = buildSession(cb, true);
            if (cur.physId != null) {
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
                    showStatus("Ye lens seedha nahi khul raha. AUTO lens pe 2x zoom try karo.", 5000);
                    return;
                }
            }
            device.createCaptureSession(sc);
        } catch (Exception e) {
            CrashLog.note("session", e);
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
        outs.add(outConfig(camSurface));
        if (!isVideoMode()) {
            if (jpegReader != null) outs.add(outConfig(jpegReader.getSurface()));
            if (withRaw && rawReader != null) outs.add(outConfig(rawReader.getSurface()));
        }
        return new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, getMainExecutor(), cb);
    }

    private Boolean sessionSupported(SessionConfiguration sc) {
        try {
            return device.isSessionConfigurationSupported(sc);
        } catch (Exception e) {
            return null;
        }
    }

    private void updateRepeating() {
        if (session == null || device == null || camSurface == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(
                    recording ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(camSurface);
            applySettings(b, isVideoMode());
            session.setRepeatingRequest(b.build(), previewCb, bg);
        } catch (Exception e) {
            CrashLog.note("repeating", e);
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
            if (fd != null) lastFocus = fd;
            String ph = null;
            try {
                ph = total.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            } catch (Exception ignored) {
            }
            activePhys = ph;
            long now = SystemClock.uptimeMillis();
            if (now - lastInfoMs < 200) return;
            lastInfoMs = now;
            StringBuilder sb = new StringBuilder();
            if (i != null) sb.append("ISO ").append(i).append("   ");
            if (e != null) sb.append(fmtShutter(e)).append("   ");
            if (ap != null) sb.append(String.format(Locale.US, "f/%.1f   ", ap));
            if (fd != null) sb.append(fmtDist(fd));
            if (ph != null) sb.append("   lens ").append(ph);
            if (mode == MODE_CINEMA && shutter180 && manualCapable()) sb.append("   180°").append(autoIso ? " A-ISO" : "");
            final String txt = sb.toString();
            main.post(() -> infoText.setText(txt));
        }
    };

    /** All user settings into one request. */
    private void applySettings(CaptureRequest.Builder b, boolean video) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        boolean cine180 = video && mode == MODE_CINEMA && shutter180 && manualCapable();
        if (cine180) {
            long fd = 1_000_000_000L / vFps;
            long exp = Math.max(expRange.getLower(), Math.min(fd, fd / 2));
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp(autoIso ? cineIso : iso));
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, fd);
        } else if (manualExp && manualCapable()) {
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
            if (video) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRangeFor(vFps));
            if (tapRect != null && maxAeRegions > 0) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{tapRect});
            }
        }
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
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbModes[Math.min(awbIdx, awbModes.length - 1)]);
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

    /** Matches Grade.linearToLog exactly, so the PijushLog -> Normal LUT is an exact inverse. */
    private TonemapCurve logCurve() {
        int n = Math.max(2, Math.min(64, maxCurvePts));
        float[] c = new float[n * 2];
        for (int i = 0; i < n; i++) {
            float x = (float) i / (n - 1);
            c[i * 2] = x;
            c[i * 2 + 1] = Math.min(1f, Grade.linearToLog(x));
        }
        return new TonemapCurve(c, c, c);
    }

    /** Auto-ISO for the 180-degree shutter, driven by the GPU brightness meter. */
    private void onMeter(float luma) {
        if (!(mode == MODE_CINEMA && shutter180 && autoIso && manualCapable()) || session == null) return;
        float target = profile == PROF_FLAT ? 0.46f : 0.42f;
        float r = (float) Math.pow(target / Math.max(0.01f, luma), 2.2);
        if (Math.abs(Math.log(r)) < 0.1) return;
        float step = (float) Math.max(0.8, Math.min(1.25, Math.sqrt(r)));
        int ni = isoRange.clamp(Math.round(cineIso * step));
        if (ni == cineIso) {
            long now = SystemClock.uptimeMillis();
            if (now - lastMeterWarn > 6000) {
                if (r < 0.8f && cineIso <= isoRange.getLower()) {
                    lastMeterWarn = now;
                    showStatus("Bahut roshni: ND filter lagao (180° shutter ke liye)", 3000);
                } else if (r > 1.25f && cineIso >= isoRange.getUpper()) {
                    lastMeterWarn = now;
                    showStatus("Kam roshni: 180° OFF karo ya light badhao", 3000);
                }
            }
            return;
        }
        cineIso = ni;
        updateRepeating();
    }

    private void enterCinemaDefaults(boolean firstTime) {
        if (vFpsList.contains(24)) vFps = 24;
        else if (vFpsList.contains(25)) vFps = 25;
        pickEncoder();
        if (manualCapable()) {
            double e180 = 1e9 / (2.0 * vFps);
            cineIso = isoRange.clamp((int) Math.round(lastIso * (double) lastExp / e180));
        }
        autoIso = true;
        if (firstTime) {
            profile = PROF_NATURAL;
            if ("natural".equals(grade.lookId)) grade.lookId = "teal_orange";
            if (grain == 0f) grain = 0.15f;
            videoSharpen = -0.3f;
            bake = true;
        }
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
        int vh = Math.round(vw * (float) bufSize.getWidth() / bufSize.getHeight());
        textureView.setLayoutParams(new FrameLayout.LayoutParams(vw, vh, Gravity.CENTER));
        overlay.setLayoutParams(new FrameLayout.LayoutParams(vw, vh, Gravity.CENTER));
    }

    private int captureOrientation() {
        int d = deviceOrient;
        if (cur != null && cur.facing == CameraCharacteristics.LENS_FACING_FRONT) d = -d;
        return (sensorOrient + d + 360) % 360;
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

    // ======================================================================== PHOTO (JPG + DNG)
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
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            if (raw && hasShadingMap) {
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            }
            final Shot s = new Shot();
            s.wantRaw = raw;
            s.wantJpeg = jpg;
            s.orient = o;
            s.chars = ch;
            s.physId = cur.physId;
            s.lut = lut;
            s.grain = grain;
            s.vignette = vignette;
            s.denoise = photoDenoise;
            s.sharpen = photoSharpen;
            s.base = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
            pending = s;
            session.capture(b.build(), stillCb, bg);
            overlay.flash();
            main.postDelayed(() -> {
                if (pending == s) {
                    pending = null;
                    showStatus("Photo timeout, dobara try karo", 2500);
                }
            }, 25000);
        } catch (Exception e) {
            pending = null;
            CrashLog.note("capture", e);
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
            CrashLog.note("still capture failed reason " + f.getReason());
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
        BurstJob job = burst;
        if (job != null && job.received < job.total) {
            onBurstFrame(job, img);
            return;
        }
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
            if (!sh.wantJpeg) setLast(u, "image/x-adobe-dng");
        } catch (Exception e) {
            CrashLog.note("dng", e);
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
        byte[] bytes = null;
        try {
            if (sh != null && sh.wantJpeg && !sh.jpegDone) {
                ByteBuffer buf = img.getPlanes()[0].getBuffer();
                bytes = new byte[buf.remaining()];
                buf.get(bytes);
            }
        } catch (Exception e) {
            CrashLog.note("jpeg read", e);
        } finally {
            img.close();
        }
        if (sh == null) return;
        final byte[] jpeg = bytes;
        photoExec.execute(() -> {
            if (jpeg != null) {
                try {
                    GpuPhoto.Fx fx = new GpuPhoto.Fx();
                    fx.lut = sh.lut;
                    fx.grain = sh.grain;
                    fx.vignette = sh.vignette;
                    fx.denoise = sh.denoise;
                    fx.sharpen = sh.sharpen;
                    fx.seed = 11;
                    boolean graded = !fx.isNoop();
                    byte[] out = graded ? gradeJpeg(jpeg, fx) : jpeg;
                    Uri u = insertMedia(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            sh.base + ".jpg", "image/jpeg");
                    try (OutputStream os = getContentResolver().openOutputStream(u)) {
                        os.write(out);
                    }
                    if (graded) copyExif(jpeg, u);
                    publish(u);
                    setLast(u, "image/jpeg");
                } catch (Throwable e) {
                    CrashLog.note("jpeg save", e);
                    showStatus("JPG save error: " + e.getMessage(), 3000);
                }
            }
            Runnable done = () -> {
                sh.jpegDone = true;
                checkDone(sh);
            };
            Handler b = bg;
            if (b != null) b.post(done);
            else done.run();
        });
    }

    /** Look + denoise + sharpen on a camera JPEG, on the GPU (CPU fallback). Photo thread only. */
    private static byte[] gradeJpeg(byte[] jpeg, GpuPhoto.Fx fx) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        if (src == null) return jpeg;
        Bitmap dst = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        GpuPhoto.run(src, dst, fx);
        src.recycle();
        ByteArrayOutputStream bo = new ByteArrayOutputStream(jpeg.length + 65536);
        dst.compress(Bitmap.CompressFormat.JPEG, 95, bo);
        dst.recycle();
        return bo.toByteArray();
    }

    private static final String[] EXIF_TAGS = {
            ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM
    };

    private void copyExif(byte[] original, Uri target) {
        try {
            ExifInterface src = new ExifInterface(new ByteArrayInputStream(original));
            try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(target, "rw")) {
                if (pfd == null) return;
                ExifInterface dst = new ExifInterface(pfd.getFileDescriptor());
                for (String t : EXIF_TAGS) {
                    String v = src.getAttribute(t);
                    if (v != null) dst.setAttribute(t, v);
                }
                dst.setAttribute(ExifInterface.TAG_SOFTWARE, "PijushCam");
                dst.saveAttributes();
            }
        } catch (Exception e) {
            CrashLog.note("exif copy", e);
        }
    }

    private void setOrientationExif(Uri target, int deg) {
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(target, "rw")) {
            if (pfd == null) return;
            ExifInterface dst = new ExifInterface(pfd.getFileDescriptor());
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(exifOrientation(deg)));
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "PijushCam");
            dst.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER);
            dst.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL);
            dst.saveAttributes();
        } catch (Exception e) {
            CrashLog.note("exif", e);
        }
    }

    private void checkDone(Shot sh) {
        if ((!sh.wantRaw || sh.rawDone) && (!sh.wantJpeg || sh.jpegDone)) {
            if (pending == sh) pending = null;
            String what = sh.wantRaw && sh.wantJpeg ? "DNG + JPG" : sh.wantRaw ? "DNG" : "JPG";
            showStatus("✓ " + what + " saved", 1500);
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

    private void setLast(Uri u, String mime) {
        lastUri = u;
        lastMime = mime;
    }

    // ======================================================================== HDR+ / NIGHT (RAW burst)
    private void takeBurst() {
        final boolean night = mode == MODE_NIGHT;
        if (burst != null) {
            showStatus("Pichhla shot process ho raha hai…", 1500);
            return;
        }
        if (session == null || device == null) return;
        Integer cfa = ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if (rawReader == null || !cur.raw || cfa == null || cfa > 3 || !manualCapable()) {
            showStatus("Is lens pe RAW burst nahi chalega, normal photo le raha hoon", 2500);
            takePhoto();
            return;
        }
        int n = night ? 8 : 6;
        if (Runtime.getRuntime().maxMemory() < 420L * 1024 * 1024) n = Math.min(n, 4);
        long exp;
        int is;
        if (manualExp) {
            exp = expNs;
            is = iso;
        } else if (night) {
            double prod = (double) lastExp * lastIso;
            long maxE = Math.min(expRange.getUpper(), 66_000_000L); // ~1/15s per frame, handheld
            exp = (long) Math.min(maxE, Math.max(lastExp, prod / isoRange.getLower()));
            exp = Math.max(exp, expRange.getLower());
            is = isoRange.clamp((int) Math.round(prod / exp));
        } else {
            exp = Math.max(expRange.getLower(), lastExp / 2); // -1 EV: keep the sky / highlights
            is = isoRange.clamp(lastIso);
        }
        try {
            List<CaptureRequest> reqs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(rawReader.getSurface());
                applySettings(b, false);
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.SENSOR_SENSITIVITY, is);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.min(maxFrameDur, Math.max(exp, 33_333_333L)));
                if (hasAf && !manualFocus && lastFocus >= 0f) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lastFocus);
                }
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                if (hasShadingMap) {
                    b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON);
                }
                reqs.add(b.build());
            }
            final BurstJob job = new BurstJob();
            job.total = n;
            job.night = night;
            job.orient = captureOrientation();
            job.cfa = cfa;
            job.chars = ch;
            job.physId = cur.physId;
            job.lut = lut;
            job.grain = grain;
            job.vignette = vignette;
            // tuned on real CMF Phone 2 Pro shots against the phone's own JPEG
            job.denoise = Math.min(1f, (night ? 0.45f : 0.12f) + photoDenoise * 0.5f);
            job.sharpen = Math.max(-1f, Math.min(1f, (night ? 0.35f : 0.5f) + photoSharpen));
            job.base = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                    + (night ? "_NIGHT" : "_HDR");
            burst = job;
            refreshShutter();
            session.captureBurst(reqs, burstCb, bg);
            overlay.flash();
            float secs = n * Math.max(exp, 33_333_333L) / 1e9f;
            showStatus(String.format(Locale.US, "%s: phone hilao mat… (%.1fs)", night ? "NIGHT" : "HDR+", secs), 2500);
            // safety net if a frame never arrives
            main.postDelayed(() -> {
                if (burst == job && !job.finished) mergeExec.execute(() -> finishBurst(job));
            }, 12000 + (long) (secs * 1000));
        } catch (Exception e) {
            burst = null;
            refreshShutter();
            CrashLog.note("burst", e);
            showStatus("Burst error: " + e.getMessage(), 3000);
        }
    }

    private final CameraCaptureSession.CaptureCallback burstCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) {
            BurstJob job = burst;
            if (job != null && job.first == null) {
                job.first = result;
                job.firstLatch.countDown();
            }
        }

        @Override
        public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
            CrashLog.note("burst frame failed reason " + f.getReason());
        }
    };

    /** bg thread: copy the RAW frame out of the camera buffer and hand it to the merge thread. */
    private void onBurstFrame(BurstJob job, Image img) {
        short[] data;
        int w, h;
        try {
            w = img.getWidth() & ~1;
            h = img.getHeight() & ~1;
            Image.Plane p = img.getPlanes()[0];
            int rowStride = p.getRowStride() / 2;
            ShortBuffer sb = p.getBuffer().order(ByteOrder.nativeOrder()).asShortBuffer();
            data = new short[w * h];
            for (int y = 0; y < h; y++) {
                sb.position(y * rowStride);
                sb.get(data, y * w, w);
            }
        } catch (Throwable e) {
            CrashLog.note("burst copy", e);
            img.close();
            job.received++;
            return;
        }
        img.close();
        job.received++;
        final int idx = job.received;
        final int fw = w, fh = h;
        mergeExec.execute(() -> mergeFrame(job, data, fw, fh, idx));
        if (job.received >= job.total) mergeExec.execute(() -> finishBurst(job));
    }

    private void mergeFrame(BurstJob job, short[] data, int w, int h, int idx) {
        if (job.finished) return;
        try {
            if (job.merger == null) {
                job.firstLatch.await(3, TimeUnit.SECONDS);
                CaptureResult meta = metaFor(job);
                float s = 0, o = 0;
                if (meta != null) {
                    Pair<Double, Double>[] np = meta.get(CaptureResult.SENSOR_NOISE_PROFILE);
                    if (np != null && np.length > 0) {
                        for (Pair<Double, Double> pr : np) {
                            s += pr.first.floatValue();
                            o += pr.second.floatValue();
                        }
                        s /= np.length;
                        o /= np.length;
                    }
                }
                job.black = blackLevels(job.chars, meta);
                job.white = whiteLevel(job.chars, meta);
                job.merger = new BurstMerger(w, h, job.black, job.white, s, o);
            }
            if (job.merger.width() != w || job.merger.height() != h) return;
            job.merger.addFrame(data, w);
            showStatus((job.night ? "NIGHT" : "HDR+") + " merge " + job.merger.frames() + "/" + job.total, 4000);
        } catch (Throwable e) {
            CrashLog.note("merge", e);
        }
    }

    private CaptureResult metaFor(BurstJob job) {
        TotalCaptureResult f = job.first;
        if (f == null) return null;
        if (job.physId != null) {
            CaptureResult p = physResult(f, job.physId);
            if (p != null) return p;
        }
        return f;
    }

    private static float[] blackLevels(CameraCharacteristics c, CaptureResult meta) {
        float[] out = new float[4];
        float[] dyn = meta != null ? meta.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) : null;
        if (dyn != null && dyn.length >= 4) {
            System.arraycopy(dyn, 0, out, 0, 4);
            return out;
        }
        BlackLevelPattern bp = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        for (int i = 0; i < 4; i++) out[i] = bp != null ? bp.getOffsetForIndex(i % 2, i / 2) : 64f;
        return out;
    }

    private static float whiteLevel(CameraCharacteristics c, CaptureResult meta) {
        Integer dw = meta != null ? meta.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) : null;
        if (dw != null && dw > 0) return dw;
        Integer w = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        return w != null ? w : 1023f;
    }

    /** merge thread: write the merged DNG, develop it into a JPG, save both. */
    private void finishBurst(BurstJob job) {
        if (job.finished) return;
        job.finished = true;
        Uri dngUri = null, jpgUri = null;
        try {
            if (job.merger == null || job.merger.frames() == 0) throw new IllegalStateException("koi frame nahi mila");
            showStatus((job.night ? "NIGHT" : "HDR+") + ": photo bana raha hoon…", 6000);
            final int w = job.merger.width(), h = job.merger.height(), frames = job.merger.frames();
            short[] merged = job.merger.result();
            job.merger.release();
            job.merger = null;
            CaptureResult meta = metaFor(job);

            // 1) merged DNG (for Lightroom / Snapseed)
            if (meta != null) {
                try (DngCreator dng = new DngCreator(job.chars, meta)) {
                    dng.setOrientation(exifOrientation(job.orient));
                    dngUri = insertMedia(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            job.base + ".dng", "image/x-adobe-dng");
                    ByteBuffer bb = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder());
                    bb.asShortBuffer().put(merged);
                    try (OutputStream os = getContentResolver().openOutputStream(dngUri)) {
                        dng.writeByteBuffer(os, new Size(w, h), bb, 0);
                    }
                    publish(dngUri);
                } catch (Throwable e) {
                    CrashLog.note("burst dng", e);
                    if (dngUri != null) deleteQuiet(dngUri);
                    dngUri = null;
                }
            }

            // 2) our own development -> JPG
            RawPipeline.Params p = new RawPipeline.Params();
            p.width = w;
            p.height = h;
            p.cfa = job.cfa;
            p.black = job.black;
            p.white = job.white;
            if (meta != null) {
                RggbChannelVector g = meta.get(CaptureResult.COLOR_CORRECTION_GAINS);
                if (g != null) p.wb = new float[]{g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue()};
                ColorSpaceTransform t = meta.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
                if (t != null) {
                    Rational[] r = new Rational[9];
                    t.copyElements(r, 0);
                    for (int i = 0; i < 9; i++) p.ccm[i] = r[i].floatValue();
                }
                LensShadingMap sm = meta.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP);
                if (sm != null && sm.getRowCount() >= 2 && sm.getColumnCount() >= 2) {
                    int rows = sm.getRowCount(), cols = sm.getColumnCount();
                    float[] sh = new float[rows * cols * 4];
                    for (int y = 0; y < rows; y++) {
                        for (int x = 0; x < cols; x++) {
                            for (int c = 0; c < 4; c++) sh[(y * cols + x) * 4 + c] = sm.getGainFactor(c, x, y);
                        }
                    }
                    p.shading = sh;
                    p.shadingRows = rows;
                    p.shadingCols = cols;
                }
            }
            p.key = job.night ? 0.24f : 0.26f;   // +0.5 EV vs v2.2: it was too dark and flat
            p.maxGain = job.night ? 32f : 16f;
            p.localTone = job.night ? 0.65f : 0.55f;
            p.lut = null; // the look is applied on the GPU below, together with denoise + sharpen
            final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            RawPipeline.render(merged, p, (y, argb, rows) -> bmp.setPixels(argb, 0, w, 0, y, w, rows));
            merged = null;
            // GPU finishing: chroma + luma denoise, detail sharpening, look, grain, vignette
            showStatus((job.night ? "NIGHT" : "HDR+") + ": GPU finishing…", 4000);
            GpuPhoto.Fx fx = new GpuPhoto.Fx();
            fx.lut = job.lut;
            fx.denoise = job.denoise;
            fx.sharpen = job.sharpen;
            fx.grain = job.grain;
            fx.vignette = job.vignette;
            fx.seed = 5;
            final Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            boolean gpu = GpuPhoto.run(bmp, out, fx);
            bmp.recycle();
            if (!gpu) CrashLog.note("burst finishing fell back to CPU");
            jpgUri = insertMedia(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    job.base + ".jpg", "image/jpeg");
            try (OutputStream os = getContentResolver().openOutputStream(jpgUri)) {
                out.compress(Bitmap.CompressFormat.JPEG, 95, os);
            }
            out.recycle();
            setOrientationExif(jpgUri, job.orient);
            publish(jpgUri);
            setLast(jpgUri, "image/jpeg");
            showStatus("✓ " + (job.night ? "NIGHT" : "HDR+") + " saved (" + frames + " frames"
                    + (dngUri != null ? ", JPG + DNG)" : ", JPG)"), 2500);
        } catch (Throwable e) {
            CrashLog.note("finish burst", e);
            if (jpgUri != null) deleteQuiet(jpgUri);
            showStatus("HDR+/Night fail: " + e.getMessage(), 4000);
        } finally {
            if (job.merger != null) job.merger.release();
            main.post(() -> {
                if (burst == job) burst = null;
                refreshShutter();
            });
        }
    }

    // ======================================================================== VIDEO
    private void startRecording() {
        if (device == null || session == null || engine == null) return;
        try {
            setupRecorder();
            recorder.start();
        } catch (Exception e) {
            CrashLog.note("recorder", e);
            showStatus("Recorder error: " + e.getMessage(), 4000);
            abortRecorder();
            return;
        }
        boolean landscape = deviceOrient == 90 || deviceOrient == 270;
        engine.setBars(mode == MODE_CINEMA && barsOn && bake && landscape ? BARS_239 : 0f);
        if (!engine.setEncoder(recorder.inputSurface())) {
            showStatus("Video encoder se GPU connect nahi hua", 4000);
            abortRecorder();
            return;
        }
        if (!recorder.hasAudio() && hasPerm(Manifest.permission.RECORD_AUDIO)) {
            showStatus("Mic nahi mila, video bina awaaz record ho raha hai", 2500);
        }
        recording = true;
        recStart = SystemClock.elapsedRealtime();
        updateRepeating();
        refreshChips();
        tickTimer();
    }

    private void setupRecorder() throws Exception {
        Size vs = vSizes.get(vSizeIdx);
        String suffix = mode == MODE_CINEMA ? "_CINE" : "";
        if (profile == PROF_FLAT && !bake) suffix += "_LOG";
        String name = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + suffix + ".mp4";
        vUri = insertMedia(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), name, "video/mp4");
        vPfd = getContentResolver().openFileDescriptor(vUri, "rw");
        if (vPfd == null) throw new IllegalStateException("file open failed");
        recorder = new VideoRecorder(vPfd.getFileDescriptor(), vMime, vs.getWidth(), vs.getHeight(), vFps,
                effectiveBitrate(), captureOrientation(), hasPerm(Manifest.permission.RECORD_AUDIO));
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        if (engine != null) engine.setEncoder(null); // GPU stops feeding the encoder first
        boolean ok = recorder != null && recorder.stop();
        recorder = null;
        Uri saved = vUri;
        closeVideoFile(!ok);
        if (ok) {
            setLast(saved, "video/mp4");
            showStatus("✓ Video saved → " + FOLDER, 2500);
        } else {
            showStatus("Video save nahi hua (bahut chhota tha?)", 3000);
        }
        recStart = 0;
        updateRepeating();
        refreshChips();
    }

    private void abortRecorder() {
        if (engine != null) engine.setEncoder(null);
        if (recorder != null) {
            recorder.abort();
            recorder = null;
        }
        closeVideoFile(true);
    }

    private void closeVideoFile(boolean deleteFile) {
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

    // ======================================================================== tap to focus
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
                b.addTarget(camSurface);
                applySettings(b, isVideoMode());
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(b.build(), null, bg);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                session.capture(b.build(), null, bg);
            } catch (Exception e) {
                CrashLog.note("af trigger", e);
            }
        }
    }

    // ======================================================================== UI actions
    private void onShutter() {
        if (isVideoMode()) {
            if (recording) stopRecording();
            else startRecording();
        } else if (isBurstMode()) {
            takeBurst();
        } else {
            takePhoto();
        }
        refreshShutter();
    }

    private void refreshShutter() {
        shutter.setState(isVideoMode(), recording, burst != null);
    }

    private void setMode(int m) {
        if (recording || m == mode) return;
        if (burst != null) {
            showStatus("Pehle processing khatam hone do…", 1500);
            return;
        }
        boolean wasVideo = isVideoMode();
        mode = m;
        if (mode == MODE_CINEMA) {
            boolean first = !prefs.getBoolean("cineInit", false);
            enterCinemaDefaults(first);
            if (first) prefs.edit().putBoolean("cineInit", true).apply();
        }
        applyGrade();
        refreshChips();
        refreshParamUi();
        if (wasVideo != isVideoMode() || isVideoMode()) startSession();
        else updateRepeating();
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

    private void onParamChip(int p) {
        selParam = selParam == p ? -1 : p;
        refreshParamUi();
    }

    private void onSlider(int progress) {
        float t = progress / 1000f;
        switch (selParam) {
            case P_ISO:
                if (isoRange == null) return;
                if (mode == MODE_CINEMA && shutter180) {
                    autoIso = false;
                    iso = isoRange.clamp((int) Math.round(logLerp(isoRange.getLower(), isoRange.getUpper(), t)));
                    pushEngineOptions();
                    break;
                }
                if (!manualExp) expNs = clampExp(lastExp);
                manualExp = true;
                iso = isoRange.clamp((int) Math.round(logLerp(isoRange.getLower(), isoRange.getUpper(), t)));
                break;
            case P_SHUT:
                if (expRange == null) return;
                if (mode == MODE_CINEMA && shutter180) {
                    showStatus("CINEMA me shutter 180° pe locked hai (top me 180° OFF karo)", 2500);
                    return;
                }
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
                highlightZoom();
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
                if (mode == MODE_CINEMA) {
                    autoIso = true;
                    pushEngineOptions();
                }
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
                highlightZoom();
                break;
            default:
                return;
        }
        refreshParamUi();
        updateRepeating();
    }

    private long expMaxUsable() {
        long max = expRange.getUpper();
        if (isVideoMode()) max = Math.min(max, 1_000_000_000L / vFps);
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

    // ---------------------------------------------------------------- labels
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
        boolean cine = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (p) {
            case P_ISO:
                if (cine) return autoIso ? "A" : String.valueOf(iso);
                return manualExp ? String.valueOf(iso) : "A";
            case P_SHUT:
                if (cine) return "180°";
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
                return manualCapable();
            case P_FOCUS:
                return minFocus > 0;
            case P_WB:
                return awbModes.length > 1;
            case P_EV:
                return evRange != null && evRange.getUpper() > evRange.getLower() && !manualExp
                        && !(mode == MODE_CINEMA && shutter180);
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
                    int cv = mode == MODE_CINEMA && shutter180 ? (autoIso ? cineIso : iso) : (manualExp ? iso : lastIso);
                    prog = (int) Math.round(1000 * invLog(cv, isoRange.getLower(), isoRange.getUpper()));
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
        boolean video = isVideoMode();
        boolean cine = mode == MODE_CINEMA;
        fmtChip.setVisibility(mode == MODE_PHOTO ? View.VISIBLE : View.GONE);
        resChip.setVisibility(video ? View.VISIBLE : View.GONE);
        fpsChip.setVisibility(video ? View.VISIBLE : View.GONE);
        brChip.setVisibility(video ? View.VISIBLE : View.GONE);
        profChip.setVisibility(video ? View.VISIBLE : View.GONE);
        eisChip.setVisibility(video && hasEis ? View.VISIBLE : View.GONE);
        bakeChip.setVisibility(video ? View.VISIBLE : View.GONE);
        s180Chip.setVisibility(cine && manualCapable() ? View.VISIBLE : View.GONE);
        barsChip.setVisibility(cine ? View.VISIBLE : View.GONE);

        if (cur != null && !cur.raw) {
            fmtChip.setText("JPG (RAW n/a)");
        } else {
            fmtChip.setText(fmt == FMT_RAW_JPG ? "RAW + JPG" : fmt == FMT_JPG ? "JPG" : "RAW");
        }
        setChipOn(fmtChip, cur != null && cur.raw && fmt != FMT_JPG);
        lookChip.setText("LOOK: " + lookName());
        setChipOn(lookChip, !"natural".equals(grade.lookId));
        setChipOn(gridChip, gridOn);
        overlay.setGrid(gridOn);
        overlay.setCinemaGuides(cine);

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
        bakeChip.setText(bake ? "LOOK IN VIDEO: ON" : "LOOK IN VIDEO: OFF");
        setChipOn(bakeChip, bake);
        s180Chip.setText(shutter180 ? "180° SHUTTER" : "180° OFF");
        setChipOn(s180Chip, shutter180);
        barsChip.setText(barsOn ? "2.39 BARS: ON" : "2.39 BARS: OFF");
        setChipOn(barsChip, barsOn);
        for (int i = 0; i < modeTabs.length; i++) {
            modeTabs[i].setTextColor(i == mode ? ACCENT : 0xCCFFFFFF);
            modeTabs[i].setTypeface(Typeface.create("sans-serif-condensed", i == mode ? Typeface.BOLD : Typeface.NORMAL));
        }
        float a = recording ? 0.35f : 1f;
        for (View v : new View[]{lensChip, fmtChip, resChip, fpsChip, brChip, profChip, eisChip, bakeChip, s180Chip,
                barsChip, modeRow}) {
            v.setAlpha(a);
        }
        refreshShutter();
        if (!recording && statusText.getTag() == null) statusText.setVisibility(View.GONE);
    }

    private void buildZoomRow() {
        zoomRow.removeAllViews();
        if (zoomRange == null) {
            zoomRow.setVisibility(View.GONE);
            return;
        }
        List<Float> stops = new ArrayList<>();
        float lo = zoomRange.getLower(), hi = zoomRange.getUpper();
        if (lo < 0.95f) stops.add(lo);
        stops.add(1f);
        for (float z : new float[]{2f, 3f, 5f, 10f}) if (hi >= z) stops.add(z);
        for (float z : stops) {
            TextView t = chip(z < 1f ? String.format(Locale.US, "%.1f", z) : String.format(Locale.US, "%.0fx", z), v -> {
                zoom = z;
                highlightZoom();
                updateParamLabels();
                updateRepeating();
            });
            t.setTag(z);
            t.setTextSize(11);
            zoomRow.addView(t, chipLp());
        }
        zoomRow.setVisibility(View.VISIBLE);
        highlightZoom();
    }

    private void highlightZoom() {
        for (int i = 0; i < zoomRow.getChildCount(); i++) {
            View v = zoomRow.getChildAt(i);
            if (v instanceof TextView && v.getTag() instanceof Float) {
                setChipOn((TextView) v, Math.abs((Float) v.getTag() - zoom) < 0.05f);
            }
        }
    }

    // ---------------------------------------------------------------- look dialog
    private void showLookDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        RadioGroup rg = new RadioGroup(this);
        List<String> ids = new ArrayList<>();
        for (Grade.Look l : Grade.LOOKS) ids.add(l.id);
        for (String n : LutStore.list(this)) ids.add("cube:" + n);
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            RadioButton rb = new RadioButton(this);
            rb.setId(View.generateViewId());
            rb.setText(id.startsWith("cube:") ? "▣ " + id.substring(5) : Grade.findLook(id).name);
            rb.setTextColor(Color.WHITE);
            rb.setTag(id);
            rg.addView(rb);
            if (id.equals(grade.lookId)) rb.setChecked(true);
        }
        rg.setOnCheckedChangeListener((g, checkedId) -> {
            View v = g.findViewById(checkedId);
            if (v != null && v.getTag() instanceof String) selectLook((String) v.getTag());
        });
        box.addView(rg);

        boolean video = isVideoMode();
        addDialogSlider(box, "Look strength", 0, 100, Math.round(grade.strength * 100), v -> {
            grade.strength = v / 100f;
            applyGrade();
        });
        addDialogSlider(box, "Film grain", 0, 100, Math.round(grain * 100), v -> {
            grain = v / 100f;
            pushEngineOptions();
        });
        addDialogSlider(box, "Vignette", 0, 100, Math.round(vignette * 100), v -> {
            vignette = v / 100f;
            pushEngineOptions();
        });
        if (video) {
            addDialogSlider(box, "Denoise (GPU, live)", 0, 100, Math.round(videoDenoise * 100), v -> {
                videoDenoise = v / 100f;
                pushEngineOptions();
            });
            addDialogSlider(box, "Sharpen (+) / Soften (−)", -100, 100, Math.round(videoSharpen * 100), v -> {
                videoSharpen = v / 100f;
                pushEngineOptions();
            });
        } else {
            addDialogSlider(box, isBurstMode() ? "Extra denoise (HDR+/Night)" : "Denoise (GPU)", 0, 100,
                    Math.round(photoDenoise * 100), v -> {
                        photoDenoise = v / 100f;
                        pushEngineOptions();
                    });
            addDialogSlider(box, "Sharpen (+) / Soften (−)", -100, 100, Math.round(photoSharpen * 100), v -> {
                photoSharpen = v / 100f;
                pushEngineOptions();
            });
        }
        TextView note = new TextView(this);
        note.setTextColor(0x99FFFFFF);
        note.setTextSize(11);
        note.setText(video
                ? "Video me look tabhi lagega jab 'LOOK IN VIDEO: ON' ho. Denoise aur sharpen/soften recording me hamesha lagte hain. 4K me zyada denoise GPU pe bhaari pad sakta hai."
                : "Look, denoise aur sharpen JPG pe GPU se lagte hain. DNG hamesha original rehta hai.");
        box.addView(note);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Look / Color grade")
                .setView(sv)
                .setPositiveButton("Done", null)
                .setNeutralButton("Import .cube", (dd, w) -> {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_CUBE);
                })
                .setNegativeButton("Export LUTs", (dd, w) -> lutExec.execute(() -> {
                    try {
                        int n = LutStore.exportAll(this);
                        showStatus("✓ " + n + " LUTs → " + LutStore.EXPORT_FOLDER, 3500);
                    } catch (Exception e) {
                        showStatus("Export fail: " + e.getMessage(), 3500);
                    }
                }))
                .create();
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setDimAmount(0.1f);
            w.setGravity(Gravity.BOTTOM);
        }
    }

    interface IntSetter {
        void set(int v);
    }

    private void addDialogSlider(LinearLayout parent, String name, int min, int max, int value, IntSetter setter) {
        TextView label = new TextView(this);
        label.setTextColor(Color.WHITE);
        label.setTextSize(12);
        label.setText(name + "  " + value);
        label.setPadding(0, dp(8), 0, 0);
        parent.addView(label);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(min, Math.min(max, value)) - min);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                label.setText(name + "  " + (p + min));
                if (user) setter.set(p + min);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        parent.addView(sb, new LinearLayout.LayoutParams(-1, dp(36)));
    }

    // ---------------------------------------------------------------- info
    private void showCameraInfo() {
        StringBuilder sb = new StringBuilder(diag);
        sb.append("\n— Current lens —\n").append(currentDetails());
        sb.append("\n— Recent errors —\n").append(CrashLog.recentText());
        showTextDialog("Camera info", sb.toString());
    }

    private String currentDetails() {
        if (cur == null || ch == null) return "(camera band hai)\n";
        StringBuilder s = new StringBuilder();
        s.append(cur.label).append("  open ").append(cur.openId);
        if (cur.physId != null) s.append(" / physical ").append(cur.physId);
        s.append("\nactive physical lens: ").append(activePhys != null ? activePhys : "-");
        s.append("\nedge modes: ").append(Arrays.toString(ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)));
        s.append("\nnoise reduction: ").append(Arrays.toString(ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)));
        s.append("\ntonemap: ").append(Arrays.toString(ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)));
        s.append("\nOIS ").append(hasOis).append("  EIS ").append(hasEis).append("  shading map ").append(hasShadingMap);
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                DynamicRangeProfiles dr = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
                s.append("\n10-bit profiles: ").append(dr != null ? dr.getSupportedProfiles().toString() : "none")
                        .append(dr != null && dr.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10) ? " (HLG10 ✓)" : "");
            } catch (Exception e) {
                s.append("\n10-bit profiles: ?");
            }
        }
        if (streamMap != null) {
            try {
                Size[] raw = streamMap.getOutputSizes(ImageFormat.RAW_SENSOR);
                s.append("\nRAW: ").append(raw != null && raw.length > 0 ? largest(raw).toString() : "none");
                s.append("  JPEG max: ").append(largest(streamMap.getOutputSizes(ImageFormat.JPEG)));
            } catch (Exception ignored) {
            }
        }
        s.append("\nvideo sizes: ").append(vSizes).append("  fps: ").append(vFpsList);
        s.append("\nAE fps ranges: ").append(Arrays.toString(fpsRanges));
        s.append("\nISO ").append(isoRange).append("  exposure ").append(expRange);
        if (zoomRange != null) s.append("\nzoom ").append(zoomRange);
        s.append("\nencoder ").append(vMime).append(" max ").append(vMaxBitrate / 1_000_000).append(" Mbps\n");
        // Vendor (non-android.*) keys: where phone makers hide multi-lens / zoom controls.
        try {
            CameraCharacteristics lc = manager.getCameraCharacteristics(cur.openId);
            s.append("\n— Vendor keys of camera ").append(cur.openId).append(" (2x debug) —\n");
            List<String> names = new ArrayList<>();
            for (CameraCharacteristics.Key<?> k : lc.getKeys()) names.add(k.getName());
            appendVendor(s, "static", names);
            names.clear();
            for (CaptureRequest.Key<?> k : lc.getAvailableCaptureRequestKeys()) names.add(k.getName());
            appendVendor(s, "request", names);
            names.clear();
            for (CaptureResult.Key<?> k : lc.getAvailableCaptureResultKeys()) names.add(k.getName());
            appendVendor(s, "result", names);
            names.clear();
            List<CaptureRequest.Key<?>> sk = lc.getAvailableSessionKeys();
            if (sk != null) for (CaptureRequest.Key<?> k : sk) names.add(k.getName());
            appendVendor(s, "session", names);
            names.clear();
            List<CaptureRequest.Key<?>> pk = lc.getAvailablePhysicalCameraRequestKeys();
            if (pk != null) for (CaptureRequest.Key<?> k : pk) names.add(k.getName());
            appendVendor(s, "physical", names);
        } catch (Exception e) {
            s.append("vendor keys: ").append(e.getMessage()).append('\n');
        }
        return s.toString();
    }

    private static void appendVendor(StringBuilder s, String what, List<String> names) {
        int n = 0;
        StringBuilder line = new StringBuilder();
        for (String k : names) {
            if (k.startsWith("android.")) continue;
            String low = k.toLowerCase(Locale.US);
            boolean hot = low.contains("multicam") || low.contains("zoom") || low.contains("aux") || low.contains("physical")
                    || low.contains("tele") || low.contains("dual") || low.contains("lens") || low.contains("sensor_id");
            if (n < 150 || hot) line.append(hot ? "  * " : "    ").append(k).append('\n');
            n++;
        }
        s.append(what).append(": ").append(n).append(" vendor keys\n").append(line);
    }

    private void showTextDialog(String title, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setPadding(dp(18), dp(8), dp(18), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("PijushCam", text));
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void openLast() {
        Uri u = lastUri;
        if (u == null) {
            showStatus("Abhi koi photo/video nahi li", 1500);
            return;
        }
        try {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(u, lastMime);
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(v);
        } catch (Exception e) {
            showStatus("Gallery nahi khuli", 2000);
        }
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

    // ======================================================================== UI building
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
                ensureEngine();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                releaseEngine();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture s) {
            }
        });
        root.addView(textureView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        overlay = new Views.OverlayView(this, dp(1), dp(36));
        overlay.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP) {
                onTap(e.getX(), e.getY(), v.getWidth(), v.getHeight());
                v.performClick();
            }
            return true;
        });
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        // ---- top bar ----
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xCC000000, 0x00000000}));
        HorizontalScrollView topScroll = new HorizontalScrollView(this);
        topScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout topChips = new LinearLayout(this);
        topChips.setOrientation(LinearLayout.HORIZONTAL);

        lookChip = chip("LOOK", v -> showLookDialog());
        fmtChip = chip("RAW + JPG", v -> {
            if (cur == null || !cur.raw || recording) return;
            fmt = (fmt + 1) % 3;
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
        profChip = chip("NATURAL", v -> {
            if (recording) return;
            profile = (profile + 1) % 3;
            applyGrade();
            refreshChips();
            updateRepeating();
        });
        eisChip = chip("EIS OFF", v -> {
            if (recording) return;
            eisOn = !eisOn;
            refreshChips();
            updateRepeating();
        });
        bakeChip = chip("LOOK IN VIDEO", v -> {
            if (recording) return;
            bake = !bake;
            pushEngineOptions();
            refreshChips();
        });
        s180Chip = chip("180°", v -> {
            if (recording) return;
            shutter180 = !shutter180;
            if (shutter180) enterCinemaDefaults(false);
            pushEngineOptions();
            refreshChips();
            refreshParamUi();
            updateRepeating();
        });
        barsChip = chip("2.39 BARS", v -> {
            if (recording) return;
            barsOn = !barsOn;
            refreshChips();
        });
        gridChip = chip("GRID", v -> {
            gridOn = !gridOn;
            refreshChips();
        });
        TextView editChip = chip("✎ EDIT", v -> startActivity(new Intent(this, EditorActivity.class)));
        TextView infoChip = chip("ⓘ INFO", v -> showCameraInfo());
        for (TextView t : new TextView[]{lookChip, fmtChip, resChip, fpsChip, brChip, profChip, bakeChip, s180Chip,
                barsChip, eisChip, gridChip, editChip, infoChip}) {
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
        infoText.setTextSize(11);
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
        pRow.setPadding(0, dp(6), 0, dp(2));
        for (int i = 0; i < paramChips.length; i++) {
            final int p = i;
            paramChips[i] = chip(P_NAMES[i], v -> onParamChip(p));
            pRow.addView(paramChips[i], chipLp());
        }
        pScroll.addView(pRow);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-2, -2);
        pLp.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.addView(pScroll, pLp);

        zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setPadding(0, dp(6), 0, 0);
        LinearLayout.LayoutParams zLp = new LinearLayout.LayoutParams(-2, -2);
        zLp.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.addView(zoomRow, zLp);

        HorizontalScrollView mScroll = new HorizontalScrollView(this);
        mScroll.setHorizontalScrollBarEnabled(false);
        modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(0, dp(10), 0, dp(2));
        for (int i = 0; i < modeTabs.length; i++) {
            final int m = i;
            TextView t = new TextView(this);
            t.setText(MODE_NAMES[i]);
            t.setTextSize(14);
            t.setPadding(dp(12), dp(4), dp(12), dp(4));
            t.setOnClickListener(v -> setMode(m));
            modeTabs[i] = t;
            modeRow.addView(t);
        }
        mScroll.addView(modeRow);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(-2, -2);
        mLp.gravity = Gravity.CENTER_HORIZONTAL;
        bottom.addView(mScroll, mLp);

        FrameLayout controls = new FrameLayout(this);
        viewChip = chip("▣ VIEW", v -> openLast());
        viewChip.setTextSize(13);
        controls.addView(viewChip, new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));
        shutter = new Views.ShutterView(this, dp(4));
        shutter.setOnClickListener(v -> onShutter());
        controls.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));
        lensChip = chip("LENS", v -> showLensPicker());
        lensChip.setTextSize(13);
        lensChip.setOnLongClickListener(v -> {
            showCameraInfo();
            return true;
        });
        controls.addView(lensChip, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));
        bottom.addView(controls, new LinearLayout.LayoutParams(-1, dp(100)));

        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topBar.setPadding(dp(8), i.top + dp(10), dp(8), dp(22));
            bottom.setPadding(dp(14), dp(24), dp(14), i.bottom + dp(4));
            statusLp.topMargin = i.top + dp(66);
            statusText.setLayoutParams(statusLp);
            return ins;
        });
        refreshParamUi();
        refreshChips();
    }
}
