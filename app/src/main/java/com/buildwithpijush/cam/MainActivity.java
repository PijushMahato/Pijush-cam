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
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraExtensionSession;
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
import android.hardware.camera2.params.ExtensionSessionConfiguration;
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
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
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
 * PijushCam v3: Camera2 + GPU engine.
 * Modes: NIGHT / HDR+ (RAW burst merge + exposure-fusion RAW developer, or the phone's own engine via
 * Camera2 Extensions), PHOTO (auto), PRO (manual dials), VIDEO, CINE (real 2.40:1 crop, 24fps,
 * flicker-safe 180-degree shutter with auto-ISO, no over-sharpening, live LUT, grain).
 */
public class MainActivity extends Activity implements GlEngine.Callback {

    private static final String TAG = "PijushCam";
    private static final String FOLDER = "DCIM/PijushCam";
    private static final int ACCENT = Views.ACCENT;
    private static final int REQ_PERM = 1, REQ_CUBE = 2;

    static final int MODE_NIGHT = 0, MODE_HDR = 1, MODE_PHOTO = 2, MODE_PRO = 3, MODE_VIDEO = 4, MODE_CINEMA = 5;
    private static final String[] MODE_NAMES = {"NIGHT", "HDR+", "PHOTO", "PRO", "VIDEO", "CINE"};
    private static final int FMT_RAW_JPG = 0, FMT_JPG = 1, FMT_RAW = 2;
    private static final int P_ISO = 0, P_SHUT = 1, P_WB = 2, P_FOCUS = 3, P_EV = 4;
    private static final String[] P_NAMES = {"ISO", "S", "WB", "F", "EV"};
    private static final String[] P_TITLES = {"ISO", "SHUTTER", "WHITE BALANCE", "FOCUS", "EXPOSURE"};
    private static final float[] CROP_RATIOS = {2.40f, 1.85f, 0f};
    private static final String[] CROP_NAMES = {"2.40:1", "1.85:1", "16:9"};
    private static final int[] HDR_FRAMES = {4, 6, 8, 10}, NIGHT_FRAMES = {6, 8, 10, 12, 15};
    private static final int FLICKER_50 = 0, FLICKER_60 = 1, FLICKER_AUTO = 2;
    private static final String VERSION = "3.1";
    private static final int PROF_STD = 0, PROF_NATURAL = 1, PROF_FLAT = 2;
    private static final String[] PROF_NAMES = {"STANDARD", "NATURAL", "FLAT LOG"};
    private static final int[] BITRATES_MBPS = {20, 50, 100, 150, 200};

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
    private boolean hasAf, hasOis, hasEis, hasCurve, hasEdgeOff, hasShadingMap, hasNrMinimal;
    private int[] extSupported = new int[0];    // Camera2 Extensions (phone's own Night / HDR)
    private CameraExtensionCharacteristics extChars;
    private CameraExtensionSession extSession;
    private boolean oemFailed;
    private int maxCurvePts = 64, maxAfRegions, maxAeRegions, sensorOrient = 90;
    private Rect activeArray;
    private Range<Integer>[] fpsRanges;

    // video options
    private final List<Size> vSizes = new ArrayList<>();
    private final List<Integer> vFpsList = new ArrayList<>();
    private int vSizeIdx = 0, vFps = 30, vBitrateIdx = 2, profile = PROF_NATURAL;
    private boolean eisOn = false;
    private String vMime = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private int codecPref = 0; // 0 = HEVC when possible, 1 = H.264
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
    private boolean aeAfLock;
    private int selParam = -1;
    private int hdrFrames = 6, nightFrames = 8, timerSec = 0, flicker = FLICKER_50;
    private boolean useOem, levelOn = true, histOn = true, zebraOn, peakOn, volKey = true;

    // cinema
    private boolean shutter180 = true, autoIso = true;
    private int cropIdx = 0;
    private int cineIso = 100;
    private long lastMeterWarn = 0;
    private volatile String ndNote = null;

    // grade
    private final Grade grade = new Grade();
    private volatile Grade.Lut lut;
    private float grain = 0f, vignette = 0f;
    private float videoSharpen = -0.3f, videoDenoise = 0f;   // sharpen < 0 = soften
    private float photoSharpen = 0f, photoDenoise = 0f;
    private boolean bake = true;
    private final AtomicInteger lutGen = new AtomicInteger();
    private ExecutorService lutExec, mergeExec, photoExec, thumbExec;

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
    private FrameLayout root, sheetHost;
    private TextureView textureView;
    private Views.OverlayView overlay;
    private Ui.HistogramView histView;
    private LinearLayout topBar, bottom, hud, dialPanel, zoomPills, quickRow;
    private Ui.IconView gearBtn, lookBtn, flipBtn;
    private TextView statusText, infoLine, dialTitle, dialAuto;
    private final TextView[] quick = new TextView[3];
    private final TextView[] hudValue = new TextView[5];
    private final TextView[] hudLabel = new TextView[5];
    private final LinearLayout[] hudItem = new LinearLayout[5];
    private Ui.RulerDial dial;
    private Ui.ModeRail modeRail;
    private Ui.ThumbView thumb;
    private Views.ShutterView shutter;
    private FrameLayout.LayoutParams statusLp;
    private OrientationEventListener orientListener;
    private SensorManager sensors;
    private float gX = 0f, gY = 9.8f;
    private int insetTop, insetBottom, previewTop;
    private double[] dialValues = new double[0];
    private boolean sheetOpen;
    private int countdown;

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
        thumbExec = Executors.newSingleThreadExecutor();
        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        loadPrefs();
        buildUi();
        orientListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o == ORIENTATION_UNKNOWN) return;
                int d = ((o + 45) / 90 * 90) % 360;
                if (d != deviceOrient) {
                    deviceOrient = d;
                    main.post(() -> onDeviceRotated(d));
                }
            }
        };
        discoverCameras();
        applyGrade();
        thumbExec.execute(this::loadLatestThumb);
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
        registerLevel();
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
        if (sensors != null) {
            sensors.unregisterListener(levelListener);
            sensors.unregisterListener(gyroListener);
        }
        cancelCountdown();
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
        thumbExec.shutdown();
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
                        rebuildSheet();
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
        boolean vol = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN;
        if ((vol && volKey && !sheetOpen) || keyCode == KeyEvent.KEYCODE_CAMERA) {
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

    private boolean isProControls() {
        return mode == MODE_PRO || isVideoMode();
    }

    private static int extFor(int m) {
        return m == MODE_NIGHT ? CameraExtensionCharacteristics.EXTENSION_NIGHT : CameraExtensionCharacteristics.EXTENSION_HDR;
    }

    private boolean oemAvailable(int m) {
        return Build.VERSION.SDK_INT >= 31 && cur != null && cur.physId == null && contains(extSupported, extFor(m));
    }

    /** NIGHT / HDR+ through the phone maker's own engine (Camera2 Extensions) instead of our RAW merge. */
    private boolean oemActive() {
        return useOem && !oemFailed && isBurstMode() && oemAvailable(mode);
    }

    private boolean manualCapable() {
        return cur != null && cur.manual && isoRange != null && expRange != null;
    }

    // ======================================================================== prefs
    private void loadPrefs() {
        mode = prefs.getInt("mode3", MODE_PHOTO);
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
        cropIdx = Math.max(0, Math.min(CROP_RATIOS.length - 1, prefs.getInt("crop", 0)));
        hdrFrames = prefs.getInt("hdrN", 6);
        nightFrames = prefs.getInt("nightN", 8);
        timerSec = prefs.getInt("timer", 0);
        flicker = prefs.getInt("flicker", FLICKER_50);
        codecPref = prefs.getInt("codec", 0);
        useOem = prefs.getBoolean("oem", false);
        levelOn = prefs.getBoolean("level", true);
        histOn = prefs.getBoolean("hist", true);
        zebraOn = prefs.getBoolean("zebra", false);
        peakOn = prefs.getBoolean("peak", false);
        volKey = prefs.getBoolean("volkey", true);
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
                .putInt("mode3", mode).putInt("fmt", fmt).putBoolean("grid", gridOn)
                .putString("look", grade.lookId).putFloat("strength", grade.strength)
                .putFloat("grain", grain).putFloat("vignette", vignette)
                .putFloat("vsharp", videoSharpen).putFloat("vden", videoDenoise)
                .putFloat("psharp", photoSharpen).putFloat("pden", photoDenoise)
                .putBoolean("bake", bake).putInt("profile", profile).putInt("vbr", vBitrateIdx)
                .putInt("vfps", vFps).putInt("vres", vSizeIdx).putBoolean("eis", eisOn)
                .putBoolean("s180", shutter180).putInt("crop", cropIdx)
                .putInt("hdrN", hdrFrames).putInt("nightN", nightFrames).putInt("timer", timerSec)
                .putInt("flicker", flicker).putInt("codec", codecPref).putBoolean("oem", useOem)
                .putBoolean("level", levelOn).putBoolean("hist", histOn).putBoolean("zebra", zebraOn)
                .putBoolean("peak", peakOn).putBoolean("volkey", volKey)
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
    public void onMeter(float luma, int[] histogram) {
        main.post(() -> {
            if (histOn && histView != null) histView.setData(histogram);
            onMeterLuma(luma);
        });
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
        engine.setMetering(histOn || cineAutoIso());
        engine.setAssist(zebraOn, peakOn);
    }

    private boolean cineAutoIso() {
        return mode == MODE_CINEMA && shutter180 && autoIso && manualCapable();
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
        hasNrMinimal = contains(logicalCh.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL);
        extSupported = new int[0];
        extChars = null;
        if (Build.VERSION.SDK_INT >= 31 && cur.physId == null) {
            try {
                extChars = manager.getCameraExtensionCharacteristics(cur.openId);
                List<Integer> ex = extChars.getSupportedExtensions();
                extSupported = new int[ex.size()];
                for (int i = 0; i < ex.size(); i++) extSupported[i] = ex.get(i);
            } catch (Throwable t) {
                CrashLog.note("extensions", t);
            }
        }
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
        aeAfLock = false;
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
        int hevc = codecPref == 1 ? -1 : VideoGrader.maxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, s.getWidth(), s.getHeight(), vFps);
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
        if (extSession != null) {
            try {
                extSession.close();
            } catch (Exception ignored) {
            }
            extSession = null;
        }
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
            } else if (oemActive()) {
                int ext = extFor(mode);
                List<Size> pv = extChars.getExtensionSupportedSizes(ext, SurfaceTexture.class);
                List<Size> js = extChars.getExtensionSupportedSizes(ext, ImageFormat.JPEG);
                if (pv == null || pv.isEmpty() || js == null || js.isEmpty()) throw new IllegalStateException("no ext sizes");
                Size jb = largest(js.toArray(new Size[0]));
                bufSize = choosePreview(pv.toArray(new Size[0]), (float) jb.getWidth() / jb.getHeight(), 1440);
                jpegReader = ImageReader.newInstance(jb.getWidth(), jb.getHeight(), ImageFormat.JPEG, 2);
                jpegReader.setOnImageAvailableListener(this::onJpeg, bg);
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
            if (oemActive()) {
                oemFailed = true;
                showStatus("Phone engine nahi mila, PIJUSH engine use kar raha hoon", 3000);
                refreshChips();
                startSession();
                return;
            }
            showStatus("Setup error: " + e.getMessage(), 4000);
            return;
        }
        engine.setBufferSize(bufSize.getWidth(), bufSize.getHeight());
        layoutPreview();
        createSessionNow(gen);
    }

    private void createSessionNow(final int gen) {
        if (oemActive() && jpegReader != null && Build.VERSION.SDK_INT >= 31) {
            createExtensionSession(gen);
            return;
        }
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

    private void createExtensionSession(final int gen) {
        try {
            List<OutputConfiguration> outs = new ArrayList<>();
            outs.add(new OutputConfiguration(camSurface));
            outs.add(new OutputConfiguration(jpegReader.getSurface()));
            ExtensionSessionConfiguration cfg = new ExtensionSessionConfiguration(extFor(mode), outs, getMainExecutor(),
                    new CameraExtensionSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraExtensionSession s) {
                            if (gen != sessGen || device == null) {
                                try {
                                    s.close();
                                } catch (Exception ignored) {
                                }
                                return;
                            }
                            extSession = s;
                            updateRepeating();
                            showStatus("Phone ka " + (mode == MODE_NIGHT ? "NIGHT" : "HDR") + " engine ON", 1800);
                        }

                        @Override
                        public void onConfigureFailed(CameraExtensionSession s) {
                            if (gen != sessGen) return;
                            oemFailed = true;
                            CrashLog.note("extension session failed " + extFor(mode));
                            showStatus("Phone engine nahi chala, PIJUSH engine use kar raha hoon", 3500);
                            refreshChips();
                            startSession();
                        }
                    });
            device.createExtensionSession(cfg);
        } catch (Throwable e) {
            oemFailed = true;
            CrashLog.note("ext session", e);
            showStatus("Phone engine error, PIJUSH engine use kar raha hoon", 3500);
            main.post(this::startSession);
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
        if (extSession != null && device != null && camSurface != null) {
            try {
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                b.addTarget(camSurface);
                extSession.setRepeatingRequest(b.build(), getMainExecutor(), new CameraExtensionSession.ExtensionCaptureCallback() {
                });
            } catch (Exception e) {
                CrashLog.note("ext repeating", e);
            }
            return;
        }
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
            if (now - lastInfoMs < 250) return;
            lastInfoMs = now;
            StringBuilder sb = new StringBuilder();
            if (ap != null) sb.append(String.format(Locale.US, "f/%.2g", ap));
            if (ph != null) sb.append("  ·  lens ").append(ph);
            if (mode == MODE_CINEMA && shutter180 && manualCapable()) {
                sb.append("  ·  ").append(fmtShutter(cineExposure())).append(" (")
                        .append(Math.round(360.0 * cineExposure() * vFps / 1e9)).append("°)");
            }
            String nd = ndNote;
            if (nd != null) sb.append("  ·  ").append(nd);
            final String txt = sb.toString();
            main.post(() -> {
                if (infoLine != null) infoLine.setText(txt);
                updateHudValues();
            });
        }
    };

    /** All user settings into one request. */
    private void applySettings(CaptureRequest.Builder b, boolean video) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        boolean cine180 = video && mode == MODE_CINEMA && shutter180 && manualCapable();
        if (cine180) {
            long fd = 1_000_000_000L / vFps;
            long exp = cineExposure();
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
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, flicker == FLICKER_50
                    ? CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                    : flicker == FLICKER_60 ? CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
                    : CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO);
            if (aeAfLock) b.set(CaptureRequest.CONTROL_AE_LOCK, true);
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

    /**
     * Shutter for the CINE 180-degree rule that also does not flicker under mains lights:
     * a whole number of light pulses (1/100 s in 50 Hz countries like India, 1/120 s at 60 Hz),
     * as close to half the frame time as possible (24p / 25p -> 1/50, 30p -> 1/50, 60p -> 1/100).
     */
    private long cineExposure() {
        long fd = 1_000_000_000L / Math.max(1, vFps);
        long half = fd / 2;
        long exp = half;
        if (flicker != FLICKER_AUTO) {
            long pulse = flicker == FLICKER_60 ? 8_333_333L : 10_000_000L;
            long n = Math.max(1, Math.round((double) half / pulse));
            while (n > 1 && n * pulse > fd) n--;
            if (n * pulse <= fd) exp = n * pulse;
        }
        if (expRange != null) exp = Math.max(expRange.getLower(), Math.min(expRange.getUpper(), exp));
        return exp;
    }

    private void applyProfile(CaptureRequest.Builder b) {
        if (profile == PROF_STD) return;
        if (hasEdgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
        // FLAT LOG is for grading: keep real texture (MINIMAL), NATURAL keeps light, clean NR
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, profile == PROF_FLAT && hasNrMinimal
                ? CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL : CameraMetadata.NOISE_REDUCTION_MODE_FAST);
        if (profile == PROF_FLAT && hasCurve) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE);
            b.set(CaptureRequest.TONEMAP_CURVE, logCurve());
        }
    }

    /** Matches Grade.linearToLog exactly, so the PijushLog -> Normal LUT is an exact inverse. */
    private TonemapCurve logCurve() {
        int n = Math.max(2, Math.min(101, maxCurvePts));
        float[] c = new float[n * 2];
        for (int i = 0; i < n; i++) {
            float x = (float) i / (n - 1);
            c[i * 2] = x;
            c[i * 2 + 1] = Math.min(1f, Grade.linearToLog(x));
        }
        return new TonemapCurve(c, c, c);
    }

    /** Auto-ISO for the 180-degree shutter, driven by the GPU brightness meter; tells how much ND is needed. */
    private void onMeterLuma(float luma) {
        if (!cineAutoIso() || session == null) {
            ndNote = null;
            return;
        }
        float target = profile == PROF_FLAT ? 0.46f : 0.42f;
        float r = (float) Math.pow(target / Math.max(0.01f, luma), 2.2);
        if (r < 0.8f && cineIso <= isoRange.getLower()) {
            double stops = -Math.log(r) / Math.log(2);
            ndNote = stops >= 0.5 ? String.format(Locale.US, "ND %.1f stop chahiye (ND%d)", stops,
                    1 << Math.max(1, (int) Math.round(stops))) : null;
        } else if (r > 1.25f && cineIso >= isoRange.getUpper()) {
            ndNote = "light kam hai";
        } else {
            ndNote = null;
        }
        if (Math.abs(Math.log(r)) < 0.1) return;
        float step = (float) Math.max(0.8, Math.min(1.25, Math.sqrt(r)));
        int ni = isoRange.clamp(Math.round(cineIso * step));
        if (ni == cineIso) {
            long now = SystemClock.uptimeMillis();
            if (now - lastMeterWarn > 15000 && r > 1.25f && cineIso >= isoRange.getUpper()) {
                lastMeterWarn = now;
                showStatus("Kam roshni: settings me 180° OFF karo ya light badhao", 3000);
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

    /** Preview right under the top bar (like the stock camera); 16:9 video is centred if it doesn't fit. */
    private void layoutPreview() {
        int vw = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int rh = root.getHeight() > 0 ? root.getHeight() : getResources().getDisplayMetrics().heightPixels;
        int vh = Math.round(vw * (float) bufSize.getWidth() / bufSize.getHeight());
        int top = Math.max(0, Math.min(insetTop + dp(56), (rh - vh) / 2));
        previewTop = top;
        FrameLayout.LayoutParams a = new FrameLayout.LayoutParams(vw, vh, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        a.topMargin = top;
        textureView.setLayoutParams(a);
        FrameLayout.LayoutParams b = new FrameLayout.LayoutParams(vw, vh, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        b.topMargin = top;
        overlay.setLayoutParams(b);
        if (histView != null) {
            FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(dp(96), dp(50), Gravity.TOP | Gravity.START);
            hl.topMargin = top + dp(10);
            hl.leftMargin = dp(12);
            histView.setLayoutParams(hl);
        }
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

    // ======================================================================== PHONE ENGINE (Camera2 Extensions)
    private void takeOemShot() {
        if (extSession == null || device == null || jpegReader == null) {
            showStatus("Phone engine abhi ready nahi", 1500);
            return;
        }
        if (pending != null) {
            showStatus("Pichhli photo save ho rahi hai…", 1200);
            return;
        }
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.getSurface());
            int o = captureOrientation();
            b.set(CaptureRequest.JPEG_ORIENTATION, o);
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
            final Shot s = new Shot();
            s.wantJpeg = true;
            s.orient = o;
            s.chars = ch;
            s.lut = lut;
            s.grain = grain;
            s.vignette = vignette;
            s.denoise = photoDenoise;
            s.sharpen = photoSharpen;
            s.base = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date())
                    + (mode == MODE_NIGHT ? "_NIGHT_OEM" : "_HDR_OEM");
            pending = s;
            extSession.capture(b.build(), getMainExecutor(), new CameraExtensionSession.ExtensionCaptureCallback() {
                @Override
                public void onCaptureFailed(CameraExtensionSession session, CaptureRequest request) {
                    if (pending == s) pending = null;
                    showStatus("Phone engine capture fail", 2500);
                }
            });
            overlay.flash();
            showStatus((mode == MODE_NIGHT ? "NIGHT" : "HDR") + " (phone engine): hilao mat…", 2500);
            main.postDelayed(() -> {
                if (pending == s) {
                    pending = null;
                    showStatus("Photo timeout, dobara try karo", 2500);
                }
            }, 25000);
        } catch (Exception e) {
            pending = null;
            CrashLog.note("oem capture", e);
            showStatus("Capture error: " + e.getMessage(), 3000);
        }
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
        int n = night ? nightFrames : hdrFrames;
        // every RAW frame is copied (2 bytes/pixel) and may wait for the merge: keep it inside the heap
        long frameBytes = 2L * rawReader.getWidth() * rawReader.getHeight();
        long room = Runtime.getRuntime().maxMemory() - 220L * 1024 * 1024;
        int memCap = (int) Math.max(3, Math.min(15, room / Math.max(1, frameBytes)));
        if (n > memCap) {
            n = memCap;
            showStatus("Memory ke hisaab se " + n + " frames", 1500);
        }
        long exp;
        int is;
        if (manualExp) {
            exp = expNs;
            is = iso;
        } else if (night) {
            // Motion metering (like Night Sight): the steadier the phone, the longer each frame
            // may expose -> lower ISO -> far less noise. Blur budget ~2.5 px per frame.
            double w = Math.max(0.0015, gyroRms);
            double tMotion = 2.5 / (w * focalPx());
            boolean tripod = gyroRms < 0.006;
            long cap = tripod ? 500_000_000L : 125_000_000L;
            long maxE = Math.min(Math.min(expRange.getUpper(), maxFrameDur),
                    Math.max(40_000_000L, Math.min(cap, (long) (tMotion * 1e9))));
            double prod = (double) lastExp * lastIso * 1.41; // +0.5 EV more light than the preview
            exp = (long) Math.min(maxE, Math.max(lastExp, prod / isoRange.getLower()));
            exp = Math.max(exp, expRange.getLower());
            is = isoRange.clamp((int) Math.round(prod / exp));
            // keep the whole burst within ~4 s
            int byTime = (int) Math.max(4, 4_000_000_000L / Math.max(1, exp));
            if (n > byTime) n = byTime;
        } else {
            // -1.3 EV: protect the sky / highlights; exposure fusion lifts the shadows back
            double want = lastExp / 2.46;
            exp = Math.max(expRange.getLower(), (long) want);
            is = isoRange.clamp((int) Math.round(lastIso * want / exp));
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
            // most noise is already gone in the RAW denoise; the GPU only polishes
            job.denoise = Math.min(1f, (night ? 0.12f : 0.05f) + photoDenoise * 0.5f);
            job.sharpen = Math.max(-1f, Math.min(1f, (night ? 0.25f : 0.45f) + photoSharpen));
            job.base = "PC_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                    + (night ? "_NIGHT" : "_HDR");
            burst = job;
            refreshShutter();
            session.captureBurst(reqs, burstCb, bg);
            overlay.flash();
            float secs = n * Math.max(exp, 33_333_333L) / 1e9f;
            showStatus(String.format(Locale.US, "%s: phone hilao mat… %d × %s, ISO %d (%.1fs)",
                    night ? "NIGHT" : "HDR+", n, fmtShutter(exp), is, secs), Math.max(2500, (long) (secs * 1000) + 800));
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
            final float effFrames = job.merger.effectiveFrames();
            final float nS = job.merger.noiseS(), nO = job.merger.noiseO();
            CrashLog.note((job.night ? "NIGHT " : "HDR ") + job.merger.noiseInfo() + " eff frames " + effFrames);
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

            // 2) noise-aware RAW denoise (before any brightening), then our own development -> JPG
            showStatus((job.night ? "NIGHT" : "HDR+") + ": noise saaf kar raha hoon…", 6000);
            RawDenoise.Params dp = new RawDenoise.Params();
            dp.black = job.black;
            dp.white = job.white;
            int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
            dp.col = layouts[Math.max(0, Math.min(3, job.cfa))];
            dp.noiseS = nS / effFrames;
            dp.noiseO = nO / effFrames;
            dp.luma = job.night ? 0.85f : 0.55f;
            dp.chroma = job.night ? 1f : 0.8f;
            merged = RawDenoise.run(merged, w, h, dp);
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
            p.key = job.night ? 0.21f : 0.26f;
            p.maxGain = job.night ? 32f : 16f;
            p.localTone = job.night ? 0.65f : 0.55f;
            // HDR+-style exposure fusion: develop at several virtual exposures, keep the best-exposed parts.
            // Night: lift shadows less (a night sky should stay dark, and lifting it shows noise)
            p.fusion = true;
            p.fusionEvs = job.night ? new float[]{0f, 1.0f, 2.0f} : new float[]{0f, 1.5f, 3f};
            p.maxLiftEv = job.night ? 2f : 3.5f;
            p.blackPointWeight = job.night ? 0.9f : 0.5f;
            p.contrast = job.night ? 1.08f : 1.1f;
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
        if (!engine.setEncoder(recorder.inputSurface(), encSize.getWidth(), encSize.getHeight())) {
            showStatus("Video encoder se GPU connect nahi hua", 4000);
            abortRecorder();
            return;
        }
        if (!recorder.hasAudio() && hasPerm(Manifest.permission.RECORD_AUDIO)) {
            recNote = "Mic nahi mila, video bina awaaz record ho raha hai";
        } else if (recNote == null && mode == MODE_CINEMA && CROP_RATIOS[cropIdx] > 0f
                && (deviceOrient == 0 || deviceOrient == 180)) {
            recNote = "Phone ko tedha (landscape) pakdo: cinema frame tab chauda banega";
        }
        recording = true;
        recStart = SystemClock.elapsedRealtime();
        if (recNote != null) showStatus(recNote, 3000); // shown as a toast while recording
        updateRepeating();
        refreshChips();
        tickTimer();
    }

    private Size encSize = new Size(1920, 1080);
    private String recNote;

    /** Size the encoder records: the full camera frame, or its centre band for a cinema crop. */
    private Size encoderSize() {
        Size vs = vSizes.get(vSizeIdx);
        float ratio = mode == MODE_CINEMA ? CROP_RATIOS[cropIdx] : 0f;
        if (ratio <= 0f) return vs;
        int w = vs.getWidth();
        int h = Math.round(w / ratio / 16f) * 16;
        if (h >= vs.getHeight()) return vs;
        if (VideoGrader.maxBitrate(vMime, w, h, vFps) > 0) return new Size(w, h);
        for (int d = 16; d <= 64; d += 16) {  // some encoders want other heights
            if (VideoGrader.maxBitrate(vMime, w, h + d, vFps) > 0 && h + d < vs.getHeight()) return new Size(w, h + d);
            if (VideoGrader.maxBitrate(vMime, w, h - d, vFps) > 0) return new Size(w, h - d);
        }
        return vs;
    }

    private void setupRecorder() throws Exception {
        Size vs = encoderSize();
        encSize = vs;
        recNote = null;
        if (mode == MODE_CINEMA && CROP_RATIOS[cropIdx] > 0f && vs.equals(vSizes.get(vSizeIdx))) {
            recNote = "Encoder ye crop size nahi le raha, 16:9 record ho raha hai";
        }
        String suffix = mode == MODE_CINEMA ? "_CINE" + (CROP_RATIOS[cropIdx] > 0f ? "_" + CROP_NAMES[cropIdx].replace(":1", "").replace(".", "") : "") : "";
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
        if (engine != null) engine.setEncoder(null, 0, 0); // GPU stops feeding the encoder first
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
        if (engine != null) engine.setEncoder(null, 0, 0);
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

    // ======================================================================== tap to focus
    private void onTap(float x, float y, int vw, int vh, boolean lock) {
        if (device == null || activeArray == null || vw == 0 || vh == 0) return;
        if (extSession != null || session == null) {
            overlay.showFocus(x, y, false);
            return;
        }
        if (maxAfRegions == 0 && maxAeRegions == 0) {
            overlay.showFocus(x, y, false);
            return;
        }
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
        aeAfLock = lock;
        if (lock) {
            overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            evIdx = 0;
        }
        overlay.showFocus(x, y, lock);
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
    private static final String[] PROF_SHORT = {"STD", "NATURAL", "LOG"};
    private static final int[] ISO_STOPS = {25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600, 32000, 51200};
    private static final double[] SHUTTER_STOPS = {1 / 16000.0, 1 / 12800.0, 1 / 10000.0, 1 / 8000.0, 1 / 6400.0,
            1 / 5000.0, 1 / 4000.0, 1 / 3200.0, 1 / 2500.0, 1 / 2000.0, 1 / 1600.0, 1 / 1250.0, 1 / 1000.0, 1 / 800.0,
            1 / 640.0, 1 / 500.0, 1 / 400.0, 1 / 320.0, 1 / 250.0, 1 / 200.0, 1 / 160.0, 1 / 125.0, 1 / 100.0, 1 / 80.0,
            1 / 60.0, 1 / 50.0, 1 / 48.0, 1 / 40.0, 1 / 30.0, 1 / 25.0, 1 / 20.0, 1 / 15.0, 1 / 13.0, 1 / 10.0, 1 / 8.0,
            1 / 6.0, 1 / 5.0, 1 / 4.0, 0.3, 0.4, 0.5, 0.6, 0.8, 1, 1.3, 1.6, 2, 2.5, 3.2, 4, 5, 6, 8, 10, 13, 15, 20, 25, 30};
    private static final int[] TIMERS = {0, 3, 10};

    private void onShutter() {
        if (countdown > 0) {
            cancelCountdown();
            showStatus("Timer cancel", 1000);
            refreshShutter();
            return;
        }
        if (isVideoMode()) {
            if (recording) stopRecording();
            else startRecording();
        } else if (timerSec > 0) {
            startCountdown(timerSec);
        } else {
            capture();
        }
        refreshShutter();
    }

    private void capture() {
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        if (isBurstMode()) {
            if (oemActive()) takeOemShot();
            else takeBurst();
        } else {
            takePhoto();
        }
        refreshShutter();
    }

    private final Runnable countdownTick = new Runnable() {
        @Override
        public void run() {
            if (countdown <= 0) return;
            countdown--;
            if (countdown == 0) {
                statusText.setTag(null);
                statusText.setVisibility(View.GONE);
                capture();
                return;
            }
            statusBg.setColor(0xAA000000);
            statusText.setText("  " + countdown + "  ");
            statusText.setVisibility(View.VISIBLE);
            statusText.setTag(this);
            shutter.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            main.postDelayed(this, 1000);
        }
    };

    private void startCountdown(int sec) {
        main.removeCallbacks(countdownTick);
        countdown = sec + 1;
        countdownTick.run();
    }

    private void cancelCountdown() {
        countdown = 0;
        main.removeCallbacks(countdownTick);
        if (statusText != null && statusText.getTag() == countdownTick) {
            statusText.setTag(null);
            statusText.setVisibility(View.GONE);
        }
    }

    private void refreshShutter() {
        shutter.setState(isVideoMode(), recording, burst != null || countdown > 0);
    }

    private void setMode(int m) {
        if (m < 0 || m >= MODE_NAMES.length) return;
        if (recording || m == mode) {
            modeRail.select(mode, true);
            return;
        }
        if (burst != null) {
            showStatus("Pehle processing khatam hone do…", 1500);
            modeRail.select(mode, true);
            return;
        }
        cancelCountdown();
        boolean wasVideo = isVideoMode();
        boolean wasOem = oemActive();
        mode = m;
        if (!isProControls()) {
            // auto modes: the camera decides exposure and focus
            manualExp = false;
            manualFocus = false;
        }
        if (mode == MODE_CINEMA) {
            boolean first = !prefs.getBoolean("cineInit", false);
            enterCinemaDefaults(first);
            if (first) prefs.edit().putBoolean("cineInit", true).apply();
        }
        selParam = -1;
        modeRail.select(mode, true);
        applyGrade();
        refreshChips();
        refreshParamUi();
        if (wasVideo != isVideoMode() || isVideoMode() || wasOem != oemActive()) startSession();
        else updateRepeating();
    }

    private void flipCamera() {
        if (recording || cams.isEmpty()) return;
        boolean front = cur != null && cur.facing == CameraCharacteristics.LENS_FACING_FRONT;
        int target = -1;
        for (int i = 0; i < cams.size(); i++) {
            CamInfo c = cams.get(i);
            boolean isFront = c.facing == CameraCharacteristics.LENS_FACING_FRONT;
            if (front && !isFront && c.physId == null && (target < 0 || "0".equals(c.openId))) target = i;
            if (!front && isFront && target < 0) target = i;
        }
        if (target < 0 || target == camIdx) {
            showStatus("Dusra camera nahi mila", 1500);
            return;
        }
        camIdx = target;
        oemFailed = false;
        flipBtn.animate().rotationBy(180).setDuration(250).start();
        closeCamera();
        openCamera();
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
                    oemFailed = false;
                    closeCamera();
                    openCamera();
                })
                .setNeutralButton("Camera info", (d, w) -> showCameraInfo())
                .show();
    }

    // ---------------------------------------------------------------- quick chips (top bar)
    private int nextTimer() {
        for (int i = 0; i < TIMERS.length; i++) if (TIMERS[i] == timerSec) return TIMERS[(i + 1) % TIMERS.length];
        return 0;
    }

    private void onQuick(int i) {
        if (recording) return;
        if (mode == MODE_PHOTO || mode == MODE_PRO) {
            if (i == 0) {
                if (cur == null || !cur.raw) {
                    showStatus("Is lens pe RAW nahi hai", 1500);
                    return;
                }
                fmt = (fmt + 1) % 3;
            } else {
                timerSec = nextTimer();
            }
        } else if (isBurstMode()) {
            if (i == 0) {
                useOem = !useOem;
                oemFailed = false;
                showStatus(useOem ? "Phone (Nothing) ka engine" : "PIJUSH engine: RAW frames merge + apna processing", 2000);
                refreshChips();
                refreshParamUi();
                startSession();
                return;
            } else if (i == 1) {
                int[] opts = mode == MODE_NIGHT ? NIGHT_FRAMES : HDR_FRAMES;
                int curN = mode == MODE_NIGHT ? nightFrames : hdrFrames;
                int k = 0;
                for (int j = 0; j < opts.length; j++) if (opts[j] == curN) k = (j + 1) % opts.length;
                if (mode == MODE_NIGHT) nightFrames = opts[k];
                else hdrFrames = opts[k];
            } else {
                timerSec = nextTimer();
            }
        } else if (mode == MODE_CINEMA) {
            if (i == 0) cropIdx = (cropIdx + 1) % CROP_RATIOS.length;
            else if (i == 1) cycleRes();
            else cycleFps();
        } else {
            if (i == 0) cycleRes();
            else if (i == 1) cycleFps();
            else cycleProfile();
        }
        refreshChips();
    }

    private void cycleRes() {
        if (vSizes.isEmpty()) return;
        setRes((vSizeIdx + 1) % vSizes.size());
    }

    private void setRes(int i) {
        vSizeIdx = i;
        buildFpsList();
        if (mode == MODE_CINEMA && vFpsList.contains(24)) {
            vFps = 24;
            pickEncoder();
        }
        refreshChips();
        if (isVideoMode()) startSession();
    }

    private void cycleFps() {
        if (vFpsList.isEmpty()) return;
        int i = vFpsList.indexOf(vFps);
        setFps(vFpsList.get((i + 1) % vFpsList.size()));
    }

    private void setFps(int f) {
        vFps = f;
        pickEncoder();
        refreshChips();
        refreshParamUi();
        updateRepeating();
    }

    private void cycleProfile() {
        profile = (profile + 1) % 3;
        applyGrade();
        updateRepeating();
    }

    private void refreshChips() {
        boolean cine = mode == MODE_CINEMA;
        String[] q = new String[3];
        String timer = timerSec > 0 ? "TIMER " + timerSec + "s" : "TIMER OFF";
        if (mode == MODE_PHOTO || mode == MODE_PRO) {
            q[0] = cur != null && !cur.raw ? "JPG" : fmt == FMT_RAW_JPG ? "RAW+JPG" : fmt == FMT_JPG ? "JPG" : "RAW";
            q[1] = timer;
        } else if (isBurstMode()) {
            if (oemAvailable(mode)) q[0] = oemActive() ? "ENGINE: PHONE" : "ENGINE: PIJUSH";
            if (!oemActive()) q[1] = (mode == MODE_NIGHT ? nightFrames : hdrFrames) + " FRAMES";
            q[2] = timer;
        } else {
            Size s = vSizes.isEmpty() ? null : vSizes.get(vSizeIdx);
            String res = s == null ? "-" : s.getHeight() >= 2160 ? "4K" : s.getHeight() + "p";
            if (cine) {
                q[0] = CROP_NAMES[cropIdx];
                q[1] = res;
                q[2] = vFps + " FPS";
            } else {
                q[0] = res;
                q[1] = vFps + " FPS";
                q[2] = PROF_SHORT[profile];
            }
        }
        for (int i = 0; i < quick.length; i++) {
            quick[i].setVisibility(q[i] == null ? View.GONE : View.VISIBLE);
            if (q[i] != null) quick[i].setText(q[i]);
            quick[i].setAlpha(recording ? 0.35f : 1f);
        }
        setChipOn(quick[0], (cine && CROP_RATIOS[cropIdx] > 0f) || oemActive());
        setChipOn(quick[1], false);
        setChipOn(quick[2], !cine && isVideoMode() && profile == PROF_FLAT);
        overlay.setGrid(gridOn);
        overlay.setMatte(cine ? CROP_RATIOS[cropIdx] : 0f);
        overlay.setLevel(levelOn);
        histView.setVisibility(histOn ? View.VISIBLE : View.GONE);
        modeRail.setRailEnabled(!recording);
        gearBtn.setAlpha(recording ? 0.35f : 1f);
        lookBtn.setOn(!"natural".equals(grade.lookId));
        flipBtn.setAlpha(recording ? 0.35f : 1f);
        thumb.setAlpha(recording ? 0.35f : 1f);
        infoLine.setVisibility(isVideoMode() || isProControls() ? View.VISIBLE : View.INVISIBLE);
        refreshShutter();
        if (!recording && statusText.getTag() == null) statusText.setVisibility(View.GONE);
    }

    // ---------------------------------------------------------------- HUD + dials
    private boolean paramAvailable(int p) {
        if (cur == null || oemActive()) return false;
        boolean pro = isProControls();
        boolean cine180 = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (p) {
            case P_ISO:
            case P_SHUT:
                return pro && manualCapable();
            case P_FOCUS:
                return pro && minFocus > 0;
            case P_WB:
                return awbModes.length > 1;
            case P_EV:
                return evRange != null && evRange.getUpper() > evRange.getLower() && !(pro && manualExp) && !cine180;
            default:
                return false;
        }
    }

    private boolean isAuto(int p) {
        boolean cine180 = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (p) {
            case P_ISO:
                return cine180 ? autoIso : !manualExp;
            case P_SHUT:
                return !cine180 && !manualExp;
            case P_WB:
                return awbIdx == 0;
            case P_FOCUS:
                return !manualFocus;
            case P_EV:
                return evIdx == 0;
            default:
                return true;
        }
    }

    private String hudText(int p) {
        boolean cine180 = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (p) {
            case P_ISO:
                return String.valueOf(cine180 ? (autoIso ? cineIso : iso) : (manualExp ? iso : lastIso));
            case P_SHUT:
                if (cine180) return fmtShutter(cineExposure());
                if (expRange == null || !manualExp) return fmtShutter(lastExp);
                return fmtShutter(Math.min(expNs, expMaxUsable()));
            case P_WB:
                return wbName(awbModes[Math.min(awbIdx, awbModes.length - 1)]);
            case P_FOCUS:
                if (manualFocus) return fmtDist(focusDist);
                return aeAfLock ? "LOCK" : tapRect != null ? "TAP" : "AF";
            case P_EV:
                return fmtEv(evIdx * evStep);
            default:
                return "";
        }
    }

    private static String fmtEv(float v) {
        if (Math.abs(v) < 0.01f) return "0";
        return String.format(Locale.US, "%+.1f", v);
    }

    private void updateHudValues() {
        if (hudValue[0] == null) return;
        for (int p = 0; p < hudValue.length; p++) {
            boolean auto = isAuto(p);
            hudValue[p].setText(hudText(p));
            hudValue[p].setTextColor(auto ? Color.WHITE : ACCENT);
            hudLabel[p].setText(auto && p != P_EV ? P_NAMES[p] + " · A" : P_NAMES[p]);
        }
        hudItem[P_EV].setVisibility(paramAvailable(P_EV) ? View.VISIBLE : View.GONE);
        if (selParam >= 0) updateDialAuto();
    }

    private void onHud(int p) {
        if (p == P_SHUT && mode == MODE_CINEMA && shutter180 && manualCapable()) {
            showStatus("CINE: shutter 180° rule pe locked (" + fmtShutter(cineExposure())
                    + ", flicker-safe). Settings me 180° OFF kar sakte ho.", 3500);
            return;
        }
        hud.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        selParam = selParam == p ? -1 : p;
        refreshParamUi();
    }

    private void refreshParamUi() {
        if (hud == null) return;
        if (selParam >= 0 && !paramAvailable(selParam)) selParam = -1;
        boolean any = false;
        for (int i = 0; i < hudItem.length; i++) {
            boolean a = paramAvailable(i);
            hudItem[i].setVisibility(a ? View.VISIBLE : View.GONE);
            ((GradientDrawable) hudItem[i].getBackground()).setColor(i == selParam ? 0x40FFFFFF : 0x00000000);
            any |= a;
        }
        hud.setVisibility(any ? View.VISIBLE : View.INVISIBLE);
        if (selParam < 0) {
            dialPanel.setVisibility(View.GONE);
            zoomPills.setVisibility(zoomRange != null && zoomPills.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        } else {
            buildDial(selParam);
            dialPanel.setVisibility(View.VISIBLE);
            zoomPills.setVisibility(View.GONE);
        }
        updateHudValues();
    }

    private void buildDial(int p) {
        List<Double> vals = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int every = 3;
        double curVal = 0;
        boolean logScale = false;
        boolean cine180 = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (p) {
            case P_ISO: {
                logScale = true;
                for (int v : ISO_STOPS) {
                    if (v >= isoRange.getLower() * 0.97 && v <= isoRange.getUpper() * 1.03) {
                        vals.add((double) isoRange.clamp(v));
                        labels.add(String.valueOf(v));
                    }
                }
                if (vals.isEmpty()) {
                    vals.add((double) isoRange.getLower());
                    labels.add(String.valueOf(isoRange.getLower()));
                }
                curVal = cine180 ? (autoIso ? cineIso : iso) : (manualExp ? iso : lastIso);
                break;
            }
            case P_SHUT: {
                logScale = true;
                long max = expMaxUsable();
                for (double sec : SHUTTER_STOPS) {
                    long ns = Math.round(sec * 1e9);
                    if (sec == 1 / 48.0 && !isVideoMode()) continue;
                    if (ns >= expRange.getLower() && ns <= max) {
                        vals.add((double) ns);
                        labels.add(fmtShutter(ns));
                    }
                }
                if (vals.isEmpty()) {
                    vals.add((double) expRange.getLower());
                    labels.add(fmtShutter(expRange.getLower()));
                }
                curVal = manualExp ? expNs : lastExp;
                break;
            }
            case P_WB: {
                for (int k = 0; k < awbModes.length; k++) {
                    vals.add((double) k);
                    labels.add(wbName(awbModes[k]));
                }
                every = 1;
                curVal = awbIdx;
                break;
            }
            case P_FOCUS: {
                int n = 60;
                for (int k = 0; k <= n; k++) {
                    double d = minFocus * k / (double) n;
                    vals.add(d);
                    labels.add(fmtDist((float) d));
                }
                every = 10;
                curVal = manualFocus ? focusDist : Math.max(0f, lastFocus);
                break;
            }
            case P_EV: {
                for (int k = evRange.getLower(); k <= evRange.getUpper(); k++) {
                    vals.add((double) k);
                    labels.add(fmtEv(k * evStep));
                }
                every = Math.max(1, Math.round(1f / evStep));
                curVal = evIdx;
                break;
            }
            default:
                break;
        }
        dialValues = new double[vals.size()];
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < dialValues.length; i++) {
            dialValues[i] = vals.get(i);
            double d = logScale ? Math.abs(Math.log(Math.max(1e-9, dialValues[i])) - Math.log(Math.max(1e-9, curVal)))
                    : Math.abs(dialValues[i] - curVal);
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        dial.setItems(labels.toArray(new String[0]), best, every);
        dialTitle.setText(P_TITLES[p]);
        updateDialAuto();
    }

    private void updateDialAuto() {
        if (selParam < 0) return;
        boolean auto = isAuto(selParam);
        setChipOn(dialAuto, auto);
        boolean live = selParam == P_ISO || selParam == P_SHUT || selParam == P_FOCUS;
        dial.setAutoText(auto && live ? "AUTO  " + hudText(selParam) : null);
    }

    private void onDialChange(int idx) {
        if (selParam < 0 || idx < 0 || idx >= dialValues.length) return;
        double v = dialValues[idx];
        boolean cine180 = mode == MODE_CINEMA && shutter180 && manualCapable();
        switch (selParam) {
            case P_ISO:
                if (cine180) {
                    autoIso = false;
                    iso = isoRange.clamp((int) Math.round(v));
                    pushEngineOptions();
                    break;
                }
                if (!manualExp) expNs = clampExp(lastExp);
                manualExp = true;
                iso = isoRange.clamp((int) Math.round(v));
                break;
            case P_SHUT:
                if (!manualExp && isoRange != null) iso = isoRange.clamp(lastIso);
                manualExp = true;
                expNs = clampExp(Math.round(v));
                break;
            case P_WB:
                awbIdx = (int) Math.round(v);
                break;
            case P_FOCUS:
                manualFocus = true;
                tapRect = null;
                aeAfLock = false;
                overlay.clearLock();
                focusDist = (float) v;
                break;
            case P_EV:
                evIdx = (int) Math.round(v);
                break;
            default:
                return;
        }
        updateHudValues();
        updateRepeating();
    }

    private void onDialAuto() {
        switch (selParam) {
            case P_ISO:
            case P_SHUT:
                manualExp = false;
                if (mode == MODE_CINEMA) autoIso = true;
                pushEngineOptions();
                break;
            case P_FOCUS:
                manualFocus = false;
                tapRect = null;
                aeAfLock = false;
                overlay.clearLock();
                break;
            case P_WB:
                awbIdx = 0;
                break;
            case P_EV:
                evIdx = 0;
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

    // ---------------------------------------------------------------- zoom
    private final List<Float> zoomStops = new ArrayList<>();

    private void buildZoomRow() {
        zoomPills.removeAllViews();
        zoomStops.clear();
        if (zoomRange == null) {
            zoomPills.setVisibility(View.GONE);
            return;
        }
        float lo = zoomRange.getLower(), hi = zoomRange.getUpper();
        if (lo < 0.95f) zoomStops.add(lo);
        zoomStops.add(1f);
        for (float z : new float[]{2f, 4f, 8f}) if (hi >= z - 0.01f) zoomStops.add(z);
        for (float z : zoomStops) {
            TextView t = new TextView(this);
            t.setGravity(Gravity.CENTER);
            t.setTypeface(Ui.COND_BOLD);
            t.setTextColor(Color.WHITE);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(0x55000000);
            t.setBackground(g);
            t.setOnClickListener(v -> setZoom(z, true));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(40));
            lp.setMargins(dp(4), 0, dp(4), 0);
            zoomPills.addView(t, lp);
            t.setRotation(-deviceOrient);
        }
        zoomPills.setVisibility(selParam < 0 ? View.VISIBLE : View.GONE);
        highlightZoom();
    }

    private void setZoom(float z, boolean fromPill) {
        if (zoomRange == null) return;
        zoom = zoomRange.clamp(z);
        if (fromPill && Math.abs(z - 2f) < 0.01f && !prefs.getBoolean("zoomInfo", false)) {
            prefs.edit().putBoolean("zoomInfo", true).apply();
            showStatus("2x = 50MP sensor ka beech ka hissa (asli tele lens Nothing ne apps ke liye band rakha hai)", 5000);
        }
        highlightZoom();
        updateRepeating();
    }

    private static String fmtZoom(float z) {
        if (z < 1f) return String.format(Locale.US, ".%d", Math.round(z * 10));
        if (Math.abs(z - Math.round(z)) < 0.05f) return String.valueOf(Math.round(z));
        return String.format(Locale.US, "%.1f", z);
    }

    private void highlightZoom() {
        for (int i = 0; i < zoomPills.getChildCount() && i < zoomStops.size(); i++) {
            TextView t = (TextView) zoomPills.getChildAt(i);
            float s0 = zoomStops.get(i);
            float s1 = i + 1 < zoomStops.size() ? zoomStops.get(i + 1) : Float.MAX_VALUE;
            boolean act = zoom >= s0 - 0.01f && zoom < s1 - 0.01f;
            t.setText(act ? fmtZoom(zoom) + "×" : fmtZoom(s0));
            t.setTextColor(act ? ACCENT : Color.WHITE);
            t.setTextSize(act ? 12.5f : 11f);
            ((GradientDrawable) t.getBackground()).setColor(act ? 0xAA000000 : 0x55000000);
        }
    }

    // ---------------------------------------------------------------- labels
    private static String fmtShutter(long ns) {
        if (ns >= 300_000_000L) return String.format(Locale.US, "%.1f\"", ns / 1e9);
        return "1/" + Math.round(1e9 / ns);
    }

    private static String fmtDist(float diopters) {
        if (diopters <= 0.0001f) return "∞";
        float m = 1f / diopters;
        if (m >= 10) return "∞";
        return m >= 1 ? String.format(Locale.US, "%.1fm", m) : String.format(Locale.US, "%dcm", Math.round(m * 100));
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

    // ---------------------------------------------------------------- level + rotation
    private final SensorEventListener levelListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            gX = gX * 0.82f + e.values[0] * 0.18f;
            gY = gY * 0.82f + e.values[1] * 0.18f;
            if (overlay == null) return;
            // phone lying flat: no horizon to show
            if (gX * gX + gY * gY < 9f) overlay.setRoll(Float.NaN);
            else overlay.setRoll((float) Math.toDegrees(Math.atan2(gX, gY)));
        }

        @Override
        public void onAccuracyChanged(Sensor s, int a) {
        }
    };

    // ---------------------------------------------------------------- gyro (motion metering for NIGHT)
    private volatile float gyroRms = 0.02f;
    private long gyroLastNs;
    private float gyroVar = 4e-4f;

    private final SensorEventListener gyroListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            float w2 = e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2];
            long t = e.timestamp;
            float dt = gyroLastNs == 0 ? 0.02f : Math.min(0.2f, (t - gyroLastNs) / 1e9f);
            gyroLastNs = t;
            float a = 1f - (float) Math.exp(-dt / 0.35f); // ~0.35 s memory
            gyroVar += (w2 - gyroVar) * a;
            gyroRms = (float) Math.sqrt(gyroVar);
        }

        @Override
        public void onAccuracyChanged(Sensor s, int a) {
        }
    };

    /** Focal length of the RAW image in pixels (for motion blur estimates). */
    private double focalPx() {
        try {
            float[] fl = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            android.util.SizeF phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pix = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (fl != null && fl.length > 0 && phys != null && pix != null && phys.getWidth() > 0) {
                return fl[0] / phys.getWidth() * pix.getWidth();
            }
        } catch (Exception ignored) {
        }
        return 3000;
    }

    private void registerLevel() {
        if (sensors == null) return;
        sensors.unregisterListener(levelListener);
        sensors.unregisterListener(gyroListener);
        Sensor gy = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gy != null) {
            gyroLastNs = 0;
            sensors.registerListener(gyroListener, gy, SensorManager.SENSOR_DELAY_GAME);
        }
        if (!levelOn) return;
        Sensor g = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (g == null) g = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (g != null) sensors.registerListener(levelListener, g, SensorManager.SENSOR_DELAY_UI);
    }

    private void onDeviceRotated(int d) {
        List<View> v = new ArrayList<>(Arrays.asList(gearBtn, lookBtn, flipBtn, thumb));
        for (int i = 0; i < zoomPills.getChildCount(); i++) v.add(zoomPills.getChildAt(i));
        Ui.rotateUpright(d, v.toArray(new View[0]));
    }

    // ---------------------------------------------------------------- gallery thumbnail
    private void setLast(Uri u, String mime) {
        lastUri = u;
        lastMime = mime;
        if (!"image/x-adobe-dng".equals(mime)) thumbExec.execute(() -> loadThumb(u));
    }

    private void loadThumb(Uri u) {
        try {
            Bitmap b = getContentResolver().loadThumbnail(u, new Size(192, 192), null);
            main.post(() -> thumb.setBitmap(b));
        } catch (Exception e) {
            CrashLog.note("thumb", e);
        }
    }

    private void loadLatestThumb() {
        Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] proj = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE};
        String sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.MIME_TYPE + " != ?";
        try (Cursor c = getContentResolver().query(files, proj, sel, new String[]{FOLDER + "%", "image/x-adobe-dng"},
                MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                String mime = c.getString(1);
                boolean video = c.getInt(2) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                Uri base = video ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                Uri u = android.content.ContentUris.withAppendedId(base, id);
                if (lastUri == null) {
                    lastUri = u;
                    lastMime = mime != null ? mime : (video ? "video/mp4" : "image/jpeg");
                    loadThumb(u);
                }
            }
        } catch (Exception e) {
            CrashLog.note("thumb query", e);
        }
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

    private void openEditor(boolean withLast) {
        Intent i = new Intent(this, EditorActivity.class);
        Uri u = lastUri;
        if (withLast && u != null && !"image/x-adobe-dng".equals(lastMime)) {
            i.setAction(Intent.ACTION_EDIT);
            i.setDataAndType(u, lastMime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        startActivity(i);
    }

    // ---------------------------------------------------------------- bottom sheets
    private View sheetCard, sheetDim;
    private ScrollView sheetScroll;
    private Runnable sheetRebuild;

    @Override
    public void onBackPressed() {
        if (sheetOpen) {
            closeSheet();
        } else if (selParam >= 0) {
            selParam = -1;
            refreshParamUi();
        } else {
            super.onBackPressed();
        }
    }

    /** @param rebuild recreates the content (used when one option changes what the others offer) */
    private void openSheet(String title, View content, boolean lightDim, Runnable rebuild) {
        boolean animate = !sheetOpen;
        int keepScroll = !animate && sheetScroll != null ? sheetScroll.getScrollY() : 0;
        sheetRebuild = rebuild;
        sheetHost.removeAllViews();
        sheetDim = new View(this);
        sheetDim.setBackgroundColor(lightDim ? 0x22000000 : 0x88000000);
        sheetDim.setOnClickListener(v -> closeSheet());
        sheetHost.addView(sheetDim, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        GradientDrawable bg = new GradientDrawable();
        float r = dp(24);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        bg.setColor(0xF2151515);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(8), dp(18), insetBottom + dp(10));

        View grip = new View(this);
        GradientDrawable gg = new GradientDrawable();
        gg.setCornerRadius(dp(2));
        gg.setColor(0x55FFFFFF);
        grip.setBackground(gg);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(36), dp(4));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        glp.bottomMargin = dp(6);
        card.addView(grip, glp);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(18);
        t.setTypeface(Ui.COND_BOLD);
        head.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        Ui.IconView close = new Ui.IconView(this, Ui.IC_CLOSE);
        close.setOnClickListener(v -> closeSheet());
        head.addView(close, new LinearLayout.LayoutParams(dp(36), dp(36)));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        final int maxH = Math.round((root.getHeight() > 0 ? root.getHeight() : getResources().getDisplayMetrics().heightPixels) * 0.66f);
        sheetScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
            }
        };
        sheetScroll.setVerticalScrollBarEnabled(false);
        sheetScroll.addView(content);
        card.addView(sheetScroll, new LinearLayout.LayoutParams(-1, -2));
        sheetHost.addView(card, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        sheetCard = card;
        sheetHost.setVisibility(View.VISIBLE);
        sheetOpen = true;
        if (animate) {
            card.setTranslationY(maxH + dp(120));
            card.animate().translationY(0).setDuration(240).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            sheetDim.setAlpha(0f);
            sheetDim.animate().alpha(1f).setDuration(200).start();
        } else {
            final int y = keepScroll;
            sheetScroll.post(() -> sheetScroll.scrollTo(0, y));
        }
    }

    private void rebuildSheet() {
        if (sheetOpen && sheetRebuild != null) sheetRebuild.run();
    }

    private void closeSheet() {
        if (!sheetOpen) return;
        sheetOpen = false;
        final View card = sheetCard;
        if (card == null) {
            sheetHost.setVisibility(View.GONE);
            return;
        }
        if (sheetDim != null) sheetDim.animate().alpha(0f).setDuration(180).start();
        card.animate().translationY(card.getHeight() + dp(40)).setDuration(200).withEndAction(() -> {
            if (!sheetOpen) {
                sheetHost.removeAllViews();
                sheetHost.setVisibility(View.GONE);
            }
        }).start();
    }

    interface IntSetter {
        void set(int v);
    }

    interface BoolSetter {
        void set(boolean v);
    }

    private LinearLayout vbox() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(0, 0, 0, dp(8));
        return b;
    }

    private void sheetSection(LinearLayout box, String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextColor(ACCENT);
        v.setTextSize(12);
        v.setTypeface(Ui.COND_BOLD);
        v.setLetterSpacing(0.12f);
        v.setPadding(0, dp(18), 0, dp(4));
        box.addView(v);
    }

    private TextView sheetLabel(String label) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xE6FFFFFF);
        l.setTextSize(14);
        l.setPadding(0, dp(10), 0, dp(6));
        return l;
    }

    private void sheetChoice(LinearLayout box, String label, String[] opts, int sel, IntSetter set) {
        box.addView(sheetLabel(label));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        final TextView[] chips = new TextView[opts.length];
        for (int i = 0; i < opts.length; i++) {
            final int k = i;
            chips[i] = chip(opts[i], v -> {
                for (int j = 0; j < chips.length; j++) setChipOn(chips[j], j == k);
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                set.set(k);
            });
            setChipOn(chips[i], i == sel);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(8), 0);
            row.addView(chips[i], lp);
        }
        hs.addView(row);
        box.addView(hs);
    }

    private void sheetToggle(LinearLayout box, String label, String sub, boolean on, BoolSetter set) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xE6FFFFFF);
        l.setTextSize(14);
        texts.addView(l);
        if (sub != null) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(0x88FFFFFF);
            s.setTextSize(11.5f);
            texts.addView(s);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener((b, c) -> set.set(c));
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        box.addView(row);
    }

    private void sheetButton(LinearLayout box, String label, Runnable r) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor(0x1FFFFFFF);
        b.setBackground(g);
        b.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        box.addView(b, lp);
    }

    private void sheetNote(LinearLayout box, String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextColor(0x88FFFFFF);
        v.setTextSize(11.5f);
        v.setPadding(0, dp(6), 0, dp(2));
        box.addView(v);
    }

    private void sheetSlider(LinearLayout parent, String name, int min, int max, int value, IntSetter setter) {
        TextView label = new TextView(this);
        label.setTextColor(0xE6FFFFFF);
        label.setTextSize(13);
        label.setText(name + "   " + value);
        label.setPadding(0, dp(10), 0, 0);
        parent.addView(label);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(min, Math.min(max, value)) - min);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                label.setText(name + "   " + (p + min));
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

    // ---------------------------------------------------------------- settings
    private void showSettings() {
        if (recording) return;
        LinearLayout box = vbox();

        sheetSection(box, "PHOTO");
        if (cur != null && cur.raw) {
            sheetChoice(box, "Format (PHOTO / PRO)", new String[]{"RAW + JPG", "JPG", "RAW (DNG)"}, fmt, v -> {
                fmt = v;
                refreshChips();
            });
        }
        int ti = 0;
        for (int i = 0; i < TIMERS.length; i++) if (TIMERS[i] == timerSec) ti = i;
        sheetChoice(box, "Timer", new String[]{"OFF", "3 sec", "10 sec"}, ti, v -> {
            timerSec = TIMERS[v];
            refreshChips();
        });
        sheetChoice(box, "HDR+ frames (zyada = kam noise, thoda zyada time)", intLabels(HDR_FRAMES), indexOf(HDR_FRAMES, hdrFrames), v -> {
            hdrFrames = HDR_FRAMES[v];
            refreshChips();
        });
        sheetChoice(box, "NIGHT frames", intLabels(NIGHT_FRAMES), indexOf(NIGHT_FRAMES, nightFrames), v -> {
            nightFrames = NIGHT_FRAMES[v];
            refreshChips();
        });
        if (oemAvailable(MODE_NIGHT) || oemAvailable(MODE_HDR)) {
            sheetChoice(box, "NIGHT / HDR+ engine", new String[]{"PIJUSH (RAW merge)", "PHONE (Nothing)"}, useOem ? 1 : 0, v -> {
                useOem = v == 1;
                oemFailed = false;
                refreshChips();
                refreshParamUi();
                if (isBurstMode()) startSession();
            });
            sheetNote(box, "Phone engine " + (oemAvailable(MODE_NIGHT) ? "NIGHT " : "") + (oemAvailable(MODE_HDR) ? "HDR " : "")
                    + "deta hai. PIJUSH engine me DNG bhi milta hai.");
        } else {
            sheetNote(box, "Nothing ne apna Night/HDR engine (Camera2 Extensions) is phone pe apps ke liye nahi khola, isliye PIJUSH engine (RAW merge) chalta hai.");
        }

        sheetSection(box, "VIDEO");
        if (!vSizes.isEmpty()) {
            String[] res = new String[vSizes.size()];
            for (int i = 0; i < res.length; i++) {
                Size s = vSizes.get(i);
                res[i] = s.getHeight() >= 2160 ? "4K" : s.getHeight() + "p";
            }
            sheetChoice(box, "Resolution", res, vSizeIdx, v -> {
                setRes(v);
                rebuildSheet();
            });
        }
        String[] fps = new String[vFpsList.size()];
        for (int i = 0; i < fps.length; i++) fps[i] = vFpsList.get(i) + " fps";
        sheetChoice(box, "Frame rate", fps, Math.max(0, vFpsList.indexOf(vFps)), v -> {
            setFps(vFpsList.get(v));
            rebuildSheet();
        });
        String[] br = new String[BITRATES_MBPS.length];
        for (int i = 0; i < br.length; i++) br[i] = BITRATES_MBPS[i] + " Mbps";
        sheetChoice(box, "Bitrate (zyada = kam blocky)", br, vBitrateIdx, v -> {
            vBitrateIdx = v;
            refreshChips();
        });
        sheetChoice(box, "Codec", new String[]{"HEVC (H.265)", "H.264"}, codecPref, v -> {
            codecPref = v;
            pickEncoder();
            refreshChips();
        });
        sheetChoice(box, "Picture profile", new String[]{"STANDARD", "NATURAL (no oversharpen)", "FLAT LOG"}, profile, v -> {
            profile = v;
            applyGrade();
            refreshChips();
            updateRepeating();
        });
        sheetToggle(box, "Look video me lagao", "OFF = clean video, baad me editor/DaVinci me grade karo", bake, v -> {
            bake = v;
            pushEngineOptions();
        });
        if (hasEis) {
            sheetToggle(box, "Stabilisation (EIS)", "Thoda crop hota hai", eisOn, v -> {
                eisOn = v;
                updateRepeating();
            });
        }
        sheetChoice(box, "Anti-flicker (tube light / LED)", new String[]{"50 Hz (India)", "60 Hz", "AUTO"}, flicker, v -> {
            flicker = v;
            updateRepeating();
            updateHudValues();
        });

        sheetSection(box, "CINE");
        sheetChoice(box, "Frame (asli crop, file bhi isi size ki banegi)",
                new String[]{"2.40:1 cinema", "1.85:1", "16:9 (no crop)"}, cropIdx, v -> {
                    cropIdx = v;
                    refreshChips();
                });
        sheetToggle(box, "180° shutter rule", "Natural motion blur; light zyada ho to ND filter lagao", shutter180, v -> {
            shutter180 = v;
            if (v && mode == MODE_CINEMA) enterCinemaDefaults(false);
            pushEngineOptions();
            refreshParamUi();
            updateRepeating();
        });

        sheetSection(box, "SCREEN");
        sheetToggle(box, "Grid", null, gridOn, v -> {
            gridOn = v;
            refreshChips();
        });
        sheetToggle(box, "Level (horizon line)", null, levelOn, v -> {
            levelOn = v;
            registerLevel();
            refreshChips();
        });
        sheetToggle(box, "Histogram", null, histOn, v -> {
            histOn = v;
            pushEngineOptions();
            refreshChips();
        });
        sheetToggle(box, "Zebra", "Jahan highlights phat rahe hain wahan dhariyan", zebraOn, v -> {
            zebraOn = v;
            pushEngineOptions();
        });
        sheetToggle(box, "Focus peaking", "Focus wale edges laal dikhenge (manual focus me kaam ka)", peakOn, v -> {
            peakOn = v;
            pushEngineOptions();
        });
        sheetToggle(box, "Volume button = shutter", null, volKey, v -> volKey = v);

        sheetSection(box, "TOOLS");
        sheetButton(box, "Look / color grade", () -> {
            closeSheet();
            main.postDelayed(this::showLookSheet, 220);
        });
        sheetButton(box, "Editor (photo + video, denoise, LUT)", () -> {
            closeSheet();
            openEditor(false);
        });
        sheetButton(box, "LUT import (.cube)", this::importCube);
        sheetButton(box, "LUTs export (DaVinci / Lightroom ke liye)", this::exportLuts);
        sheetButton(box, "Camera info (debug report)", this::showCameraInfo);
        sheetNote(box, "PijushCam v" + VERSION + "  ·  buildwithpijush");
        openSheet("Settings", box, false, this::showSettings);
    }

    private static String[] intLabels(int[] a) {
        String[] s = new String[a.length];
        for (int i = 0; i < a.length; i++) s[i] = String.valueOf(a[i]);
        return s;
    }

    private static int indexOf(int[] a, int v) {
        for (int i = 0; i < a.length; i++) if (a[i] == v) return i;
        return 0;
    }

    private void importCube() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_CUBE);
    }

    private void exportLuts() {
        lutExec.execute(() -> {
            try {
                int n = LutStore.exportAll(this);
                showStatus("✓ " + n + " LUTs → " + LutStore.EXPORT_FOLDER, 3500);
            } catch (Exception e) {
                showStatus("Export fail: " + e.getMessage(), 3500);
            }
        });
    }

    // ---------------------------------------------------------------- look sheet
    private void showLookSheet() {
        LinearLayout box = vbox();
        List<String> ids = new ArrayList<>();
        for (Grade.Look l : Grade.LOOKS) ids.add(l.id);
        for (String n : LutStore.list(this)) ids.add("cube:" + n);
        String[] names = new String[ids.size()];
        int sel = 0;
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            names[i] = id.startsWith("cube:") ? "▣ " + id.substring(5) : Grade.findLook(id).name;
            if (id.equals(grade.lookId)) sel = i;
        }
        sheetChoice(box, "Look", names, sel, v -> selectLook(ids.get(v)));
        boolean video = isVideoMode();
        sheetSlider(box, "Look strength", 0, 100, Math.round(grade.strength * 100), v -> {
            grade.strength = v / 100f;
            applyGrade();
        });
        sheetSlider(box, "Film grain", 0, 100, Math.round(grain * 100), v -> {
            grain = v / 100f;
            pushEngineOptions();
        });
        sheetSlider(box, "Vignette", 0, 100, Math.round(vignette * 100), v -> {
            vignette = v / 100f;
            pushEngineOptions();
        });
        if (video) {
            sheetSlider(box, "Denoise (GPU, live)", 0, 100, Math.round(videoDenoise * 100), v -> {
                videoDenoise = v / 100f;
                pushEngineOptions();
            });
            sheetSlider(box, "Sharpen (+) / Soften (−)", -100, 100, Math.round(videoSharpen * 100), v -> {
                videoSharpen = v / 100f;
                pushEngineOptions();
            });
        } else {
            sheetSlider(box, isBurstMode() ? "Extra denoise (HDR+/Night)" : "Denoise (GPU)", 0, 100,
                    Math.round(photoDenoise * 100), v -> {
                        photoDenoise = v / 100f;
                        pushEngineOptions();
                    });
            sheetSlider(box, "Sharpen (+) / Soften (−)", -100, 100, Math.round(photoSharpen * 100), v -> {
                photoSharpen = v / 100f;
                pushEngineOptions();
            });
        }
        sheetNote(box, video
                ? "Video me look tabhi lagega jab Settings > 'Look video me lagao' ON ho. Denoise aur sharpen/soften hamesha lagte hain."
                : "Look, denoise aur sharpen JPG pe GPU se lagte hain. DNG hamesha original rehta hai.");
        sheetButton(box, "LUT import (.cube)", this::importCube);
        openSheet("Look / Color grade", box, true, this::showLookSheet);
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
        s.append("\ntonemap: ").append(Arrays.toString(ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)))
                .append("  max curve points ").append(maxCurvePts);
        s.append("\nOIS ").append(hasOis).append("  EIS ").append(hasEis).append("  shading map ").append(hasShadingMap);
        s.append("\nCamera2 extensions (phone engine): ").append(Arrays.toString(extSupported))
                .append("  [0 auto, 1 face, 2 bokeh, 3 HDR, 4 NIGHT]");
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
        s.append("\nencoder ").append(vMime).append(" max ").append(vMaxBitrate / 1_000_000).append(" Mbps");
        if (!vSizes.isEmpty()) {
            Size vs = vSizes.get(vSizeIdx);
            s.append("\ncinema crop 2.40 at ").append(vs.getWidth()).append('x').append(Math.round(vs.getWidth() / 2.4f / 16f) * 16)
                    .append(VideoGrader.maxBitrate(vMime, vs.getWidth(), Math.round(vs.getWidth() / 2.4f / 16f) * 16, vFps) > 0 ? " ✓" : " ✗");
        }
        s.append("\nheap ").append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append(" MB\n");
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

    private GradientDrawable statusBg;

    private void showStatus(final String msg, final long ms) {
        main.post(() -> {
            if (statusText == null) return;
            if (recording && recStart != 0 && !msg.startsWith("✓")) {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                return;
            }
            if (countdown > 0) return;
            statusBg.setColor(0xCC000000);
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

    private void tickTimer() {
        if (!recording || recStart == 0) return;
        long s = (SystemClock.elapsedRealtime() - recStart) / 1000;
        statusBg.setColor(0xE6D32F2F);
        statusText.setText(String.format(Locale.US, "●  %02d:%02d", s / 60, s % 60));
        statusText.setVisibility(View.VISIBLE);
        statusText.setTag(null);
        main.postDelayed(this::tickTimer, 500);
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
        t.setTypeface(Ui.COND_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(0x40000000);
        g.setStroke(dp(1), 0x40FFFFFF);
        t.setBackground(g);
        t.setOnClickListener(l);
        return t;
    }

    private void setChipOn(TextView t, boolean on) {
        GradientDrawable g = (GradientDrawable) t.getBackground();
        g.setColor(on ? ACCENT : 0x40000000);
        g.setStroke(dp(1), on ? ACCENT : 0x40FFFFFF);
        t.setTextColor(on ? Color.BLACK : Color.WHITE);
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

        // ---- preview gestures: tap = focus, long-press = AE/AF lock, pinch = zoom, swipe = mode
        overlay = new Views.OverlayView(this, dp(1), dp(36));
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (selParam >= 0) {
                    selParam = -1;
                    refreshParamUi();
                    return true;
                }
                onTap(e.getX(), e.getY(), overlay.getWidth(), overlay.getHeight(), false);
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                onTap(e.getX(), e.getY(), overlay.getWidth(), overlay.getHeight(), true);
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || recording) return false;
                float dx = e2.getX() - e1.getX(), dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > dp(70) && Math.abs(dx) > Math.abs(dy) * 1.6f && Math.abs(vx) > 500) {
                    setMode(mode + (dx < 0 ? 1 : -1));
                    return true;
                }
                return false;
            }
        });
        final ScaleGestureDetector sgd = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (zoomRange == null) return false;
                float z = zoomRange.clamp(zoom * d.getScaleFactor());
                if (Math.abs(z - zoom) > 0.005f) {
                    zoom = z;
                    highlightZoom();
                    updateRepeating();
                }
                return true;
            }
        });
        overlay.setOnTouchListener((v, e) -> {
            sgd.onTouchEvent(e);
            if (!sgd.isInProgress()) gd.onTouchEvent(e);
            if (e.getAction() == MotionEvent.ACTION_UP) v.performClick();
            return true;
        });
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        histView = new Ui.HistogramView(this);
        root.addView(histView, new FrameLayout.LayoutParams(dp(96), dp(50), Gravity.TOP | Gravity.START));

        // ---- top bar: settings · quick chips · look
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        gearBtn = new Ui.IconView(this, Ui.IC_GEAR);
        gearBtn.setOnClickListener(v -> showSettings());
        topBar.addView(gearBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        quickRow = new LinearLayout(this);
        quickRow.setGravity(Gravity.CENTER);
        for (int i = 0; i < quick.length; i++) {
            final int k = i;
            quick[i] = chip("", v -> onQuick(k));
            quick[i].setTextSize(11.5f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(dp(3), 0, dp(3), 0);
            quickRow.addView(quick[i], lp);
        }
        topBar.addView(quickRow, new LinearLayout.LayoutParams(0, -2, 1f));
        lookBtn = new Ui.IconView(this, Ui.IC_LOOK);
        lookBtn.setOnClickListener(v -> {
            if (!recording) showLookSheet();
        });
        topBar.addView(lookBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));
        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // ---- status pill
        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(13);
        statusText.setTypeface(Typeface.DEFAULT_BOLD);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(dp(14), dp(6), dp(14), dp(6));
        statusBg = new GradientDrawable();
        statusBg.setCornerRadius(dp(16));
        statusBg.setColor(0xCC000000);
        statusText.setBackground(statusBg);
        statusText.setVisibility(View.GONE);
        statusLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        statusLp.topMargin = dp(70);
        statusLp.leftMargin = dp(24);
        statusLp.rightMargin = dp(24);
        root.addView(statusText, statusLp);

        // ---- bottom panel
        bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xF0000000, 0xB0000000, 0x00000000}));

        infoLine = new TextView(this);
        infoLine.setTextColor(0x99FFFFFF);
        infoLine.setTextSize(10.5f);
        infoLine.setTypeface(Ui.COND);
        infoLine.setGravity(Gravity.CENTER);
        infoLine.setSingleLine(true);
        bottom.addView(infoLine, new LinearLayout.LayoutParams(-1, -2));

        zoomPills = new LinearLayout(this);
        zoomPills.setGravity(Gravity.CENTER);
        zoomPills.setPadding(0, dp(6), 0, dp(6));
        bottom.addView(zoomPills, new LinearLayout.LayoutParams(-1, -2));

        dialPanel = new LinearLayout(this);
        dialPanel.setOrientation(LinearLayout.VERTICAL);
        dialPanel.setPadding(dp(14), dp(6), dp(14), 0);
        LinearLayout dialHead = new LinearLayout(this);
        dialHead.setGravity(Gravity.CENTER_VERTICAL);
        dialTitle = new TextView(this);
        dialTitle.setTextColor(0xAAFFFFFF);
        dialTitle.setTextSize(11);
        dialTitle.setTypeface(Ui.COND_BOLD);
        dialTitle.setLetterSpacing(0.12f);
        dialHead.addView(dialTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        dialAuto = chip("AUTO", v -> onDialAuto());
        dialAuto.setTextSize(11);
        dialHead.addView(dialAuto);
        dialPanel.addView(dialHead, new LinearLayout.LayoutParams(-1, -2));
        dial = new Ui.RulerDial(this);
        dial.setListener((idx, fromUser) -> {
            if (fromUser) onDialChange(idx);
        });
        dialPanel.addView(dial, new LinearLayout.LayoutParams(-1, -2));
        dialPanel.setVisibility(View.GONE);
        bottom.addView(dialPanel, new LinearLayout.LayoutParams(-1, -2));

        hud = new LinearLayout(this);
        hud.setGravity(Gravity.CENTER);
        hud.setPadding(dp(6), dp(4), dp(6), dp(2));
        for (int i = 0; i < hudItem.length; i++) {
            final int p = i;
            LinearLayout it = new LinearLayout(this);
            it.setOrientation(LinearLayout.VERTICAL);
            it.setGravity(Gravity.CENTER);
            it.setPadding(dp(10), dp(4), dp(10), dp(4));
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(12));
            g.setColor(0);
            it.setBackground(g);
            hudLabel[i] = new TextView(this);
            hudLabel[i].setTextColor(0x99FFFFFF);
            hudLabel[i].setTextSize(9.5f);
            hudLabel[i].setTypeface(Ui.COND_BOLD);
            hudLabel[i].setLetterSpacing(0.08f);
            hudValue[i] = new TextView(this);
            hudValue[i].setTextColor(Color.WHITE);
            hudValue[i].setTextSize(14.5f);
            hudValue[i].setTypeface(Ui.COND_BOLD);
            hudValue[i].setSingleLine(true);
            it.addView(hudLabel[i]);
            it.addView(hudValue[i]);
            it.setOnClickListener(v -> onHud(p));
            hudItem[i] = it;
            hud.addView(it, new LinearLayout.LayoutParams(-2, -2));
        }
        bottom.addView(hud, new LinearLayout.LayoutParams(-1, -2));

        modeRail = new Ui.ModeRail(this, MODE_NAMES);
        modeRail.setListener(this::setMode);
        modeRail.select(mode, false);
        bottom.addView(modeRail, new LinearLayout.LayoutParams(-1, dp(42)));

        FrameLayout controls = new FrameLayout(this);
        thumb = new Ui.ThumbView(this);
        thumb.setOnClickListener(v -> openLast());
        thumb.setOnLongClickListener(v -> {
            openEditor(true);
            return true;
        });
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(dp(54), dp(54), Gravity.START | Gravity.CENTER_VERTICAL);
        tl.leftMargin = dp(30);
        controls.addView(thumb, tl);
        shutter = new Views.ShutterView(this, dp(4));
        shutter.setOnClickListener(v -> onShutter());
        controls.addView(shutter, new FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER));
        flipBtn = new Ui.IconView(this, Ui.IC_FLIP);
        flipBtn.setOnClickListener(v -> flipCamera());
        flipBtn.setOnLongClickListener(v -> {
            showLensPicker();
            return true;
        });
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(dp(50), dp(50), Gravity.END | Gravity.CENTER_VERTICAL);
        fl.rightMargin = dp(32);
        controls.addView(flipBtn, fl);
        bottom.addView(controls, new LinearLayout.LayoutParams(-1, dp(104)));
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        sheetHost = new FrameLayout(this);
        sheetHost.setVisibility(View.GONE);
        root.addView(sheetHost, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);

        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            insetTop = i.top;
            insetBottom = i.bottom;
            topBar.setPadding(dp(12), i.top + dp(6), dp(12), dp(6));
            bottom.setPadding(0, dp(18), 0, i.bottom + dp(4));
            statusLp.topMargin = i.top + dp(60);
            statusText.setLayoutParams(statusLp);
            layoutPreview();
            return ins;
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot || r - l != or - ol) layoutPreview();
        });
        refreshParamUi();
        refreshChips();
    }
}
