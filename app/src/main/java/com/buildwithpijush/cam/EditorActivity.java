package com.buildwithpijush.cam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PijushCam editor: Lightroom-style photo development (RAW DNG too) and video grading with LOG
 * input transforms, scopes, trim / speed / crop / audio, all on the GPU with a live preview.
 */
public class EditorActivity extends Activity implements EditGl.Listener {

    private static final int REQ_PICK = 11, REQ_CUBE = 12;
    private static final int ACCENT = EditUi.ACCENT;
    private static final String FOLDER = "DCIM/PijushCam";
    private static final int PREVIEW_LONG = 2560;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService baker = Executors.newSingleThreadExecutor();
    private final ExecutorService geomExec = Executors.newSingleThreadExecutor();
    private final ExecutorService scopeExec = Executors.newSingleThreadExecutor();
    private final AtomicInteger bakeGen = new AtomicInteger(), geomGen = new AtomicInteger(), loadGen = new AtomicInteger();
    private SharedPreferences prefs;

    // ---- source
    private Uri source;
    private boolean isVideo, isRaw;
    private Bitmap srcPreview;
    private Bitmap thumbBase;          // small geometry-baked copy for look thumbnails
    private int metaRot;
    private DngReader.Raw raw;
    private int vCodedW, vCodedH, vFps = 30;
    private long vDurUs;
    private String srcName = "";

    // ---- edit state
    private Develop dev = new Develop();
    private final ArrayList<String> undo = new ArrayList<>(), redo = new ArrayList<>();
    private String lastSnap;
    private String bakedKey = "";
    private Grade.Lut lut;
    private int[] histogram;

    // ---- UI
    private TextureView tv;
    private EditGl gl;
    private FrameLayout previewBox;
    private EditUi.CropView cropView;
    private EditUi.ScopeView scopeView;
    private TextView infoText, titleView, undoBtn, redoBtn, scopeBtn;
    private LinearLayout transport, panel, tabRow;
    private ScrollView panelScroll;
    private TextView playBtn, timeText;
    private EditUi.TimelineView timeline;
    private final List<TextView> tabViews = new ArrayList<>();
    private String tab = "LIGHT";
    private int scopeMode = -1;
    private boolean cropMode, clipWarn;
    private int hslBand = 0, wheelSel = 0, primSel = 0, curveCh = 0;
    private float zoom = 1f, panX = 0f, panY = 0f;
    private int insetBottom;

    // ---- video player
    private MediaPlayer mp;
    private Surface videoSurface;
    private boolean playing, mpReady;
    private volatile boolean cancelExport;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CrashLog.install(this);
        getWindow().setDecorFitsSystemWindows(false);
        prefs = getSharedPreferences("editor", MODE_PRIVATE);
        buildUi();
        gl = new EditGl(this);
        Intent in = getIntent();
        Uri u = in.getData();
        if (u == null && Intent.ACTION_SEND.equals(in.getAction())) {
            u = streamExtra(in);
        }
        if (u != null) load(u);
        else pick();
    }

    @SuppressWarnings("deprecation")
    private static Uri streamExtra(Intent in) {
        Object o = in.getParcelableExtra(Intent.EXTRA_STREAM);
        return o instanceof Uri ? (Uri) o : null;
    }

    @Override
    protected void onPause() {
        super.onPause();
        pausePlayer();
    }

    @Override
    protected void onDestroy() {
        cancelExport = true;
        releasePlayer();
        if (gl != null) gl.release();
        worker.shutdown();
        baker.shutdown();
        geomExec.shutdown();
        scopeExec.shutdown();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (undo.isEmpty()) {
            super.onBackPressed();
            return;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Edit chhod ke jaayein?")
                .setMessage("Export nahi kiya to badlav save nahi honge.")
                .setPositiveButton("Haan, bahar", (d, w) -> finish())
                .setNegativeButton("Ruko", null)
                .show();
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            toast("File picker nahi khula");
            finish();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK) {
            if (res != RESULT_OK || data == null || data.getData() == null) {
                if (source == null) finish();
                return;
            }
            load(data.getData());
        } else if (req == REQ_CUBE && res == RESULT_OK && data != null && data.getData() != null) {
            Uri cu = data.getData();
            worker.execute(() -> {
                try {
                    String name = LutStore.importUri(this, cu);
                    Grade.Lut l = LutStore.load(this, name);
                    main.post(() -> {
                        dev.lookId = "cube:" + name;
                        dev.custom = l;
                        changed(true);
                        if ("PRESETS".equals(tab)) selectTab(tab);
                        toast("LUT import ho gaya: " + name);
                    });
                } catch (Exception e) {
                    main.post(() -> toast("LUT import fail: " + e.getMessage()));
                }
            });
        }
    }

    // ======================================================================== loading
    private void load(Uri u) {
        final int gen = loadGen.incrementAndGet();
        geomGen.incrementAndGet();
        bakeGen.incrementAndGet();
        releasePlayer();
        source = u;
        dev = new Develop();
        undo.clear();
        redo.clear();
        lastSnap = null;
        bakedKey = "";
        lut = null;
        raw = null;
        srcPreview = null;
        thumbBase = null;
        zoom = 1f;
        panX = panY = 0f;
        cropMode = false;
        String type = getContentResolver().getType(u);
        String name = LutStore.displayName(this, u);
        srcName = name != null ? name : "";
        String low = srcName.toLowerCase(Locale.US);
        isVideo = type != null ? type.startsWith("video/") : low.endsWith(".mp4") || low.endsWith(".mov");
        boolean dng = "image/x-adobe-dng".equals(type) || low.endsWith(".dng");
        isRaw = false;
        titleView.setText(srcName.isEmpty() ? (isVideo ? "Video" : "Photo") : srcName);
        infoText.setText("Khul raha hai…");
        infoText.setVisibility(View.VISIBLE);
        transport.setVisibility(isVideo ? View.VISIBLE : View.GONE);
        worker.execute(() -> {
            try {
                if (isVideo) {
                    loadVideoInfo(u);
                    main.post(() -> {
                        if (gen != loadGen.get()) return;
                        if (srcName.contains("_LOG")) {
                            dev.input = Develop.IN_PLOG;
                            dev.toneMap = Develop.TM_FILMIC;
                        }
                        dev.trimStartUs = 0;
                        dev.trimEndUs = vDurUs;
                        timeline.setRange(vDurUs, 0, vDurUs);
                        infoText.setVisibility(View.GONE);
                        setupTabs();
                        gl.startVideo(vCodedW, vCodedH, metaRot);
                        afterLoad();
                    });
                    loadThumbs(u, gen);
                } else {
                    Bitmap bm = null;
                    metaRot = 0;
                    if (dng) {
                        try {
                            bm = loadDng(u);
                        } catch (Exception | OutOfMemoryError e) {
                            CrashLog.note("dng read", e);
                            raw = null;
                            main.post(() -> toast("Ye DNG seedha nahi khula, normal mode me khol raha hoon"));
                        }
                    }
                    if (bm == null) bm = decodePhoto(u, PREVIEW_LONG);
                    final Bitmap fb = bm;
                    main.post(() -> {
                        if (gen != loadGen.get()) return;
                        srcPreview = fb;
                        if (raw != null) {
                            isRaw = true;
                            dev.raw = true;
                            dev.input = Develop.IN_PLOG;
                            dev.toneMap = Develop.TM_FILMIC;
                            dev.auto(smallPixels(fb, 128));
                        }
                        infoText.setVisibility(View.GONE);
                        setupTabs();
                        afterLoad();
                    });
                }
            } catch (Exception e) {
                CrashLog.note("editor load", e);
                main.post(() -> {
                    infoText.setText("File nahi khuli: " + e.getMessage());
                    infoText.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private void afterLoad() {
        lastSnap = dev.toText(true);
        updateUndoButtons();
        refreshGeometry();
        changed(false);
        requestBake(false);
        computeHistogram();
    }

    private Bitmap decodePhoto(Uri u, int maxLong) throws Exception {
        Bitmap bm = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), u), (dec, info, src) -> {
            dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            float s = Math.min(1f, maxLong / (float) Math.max(w, h));
            if (s < 1f) dec.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
        });
        if (bm.getConfig() != Bitmap.Config.ARGB_8888) bm = bm.copy(Bitmap.Config.ARGB_8888, false);
        return bm;
    }

    /** Reads the DNG (kept for export) and makes a fast half-size preview in PijushLog. */
    private Bitmap loadDng(Uri u) throws Exception {
        byte[] bytes;
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new IllegalStateException("file nahi khuli");
            bytes = LutStore.readAll(in, 400 * 1024 * 1024);
        }
        DngReader.Raw r = DngReader.read(bytes);
        raw = r;
        metaRot = r.rotation();
        int[] half = RawPipeline.developLogHalf(r.data, rawParams(r));
        int w = (r.width & ~1) / 2, h = (r.height & ~1) / 2;
        Bitmap bm = Bitmap.createBitmap(half, w, h, Bitmap.Config.ARGB_8888);
        if (Math.max(w, h) > PREVIEW_LONG) {
            float s = PREVIEW_LONG / (float) Math.max(w, h);
            Bitmap sc = Bitmap.createScaledBitmap(bm, Math.round(w * s), Math.round(h * s), true);
            bm.recycle();
            bm = sc;
        }
        return bm;
    }

    static RawPipeline.Params rawParams(DngReader.Raw r) {
        RawPipeline.Params p = new RawPipeline.Params();
        p.width = r.width;
        p.height = r.height;
        p.cfa = r.cfa;
        p.black = r.black;
        p.white = r.white;
        p.wb = r.wbGains();
        p.ccm = r.ccm;
        p.shading = r.shading;
        p.shadingRows = r.shadingRows;
        p.shadingCols = r.shadingCols;
        return p;
    }

    private void loadVideoInfo(Uri u) throws Exception {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(this, u);
            vCodedW = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1920);
            vCodedH = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 1080);
            metaRot = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
            vDurUs = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0) * 1000L;
        } finally {
            mmr.release();
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(this, u, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/") && f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    vFps = Math.max(1, f.getInteger(MediaFormat.KEY_FRAME_RATE));
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            ex.release();
        }
        if (vDurUs <= 0) vDurUs = 1_000_000;
    }

    private void loadThumbs(Uri u, int gen) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(this, u);
            int n = 10;
            Bitmap[] t = new Bitmap[n];
            for (int i = 0; i < n; i++) {
                long at = vDurUs * i / n + vDurUs / (2 * n);
                t[i] = mmr.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160);
                if (i == n / 2 && t[i] != null) {
                    final Bitmap mid = t[i];
                    main.post(() -> {
                        if (gen != loadGen.get()) return;
                        thumbBase = mid;
                        computeHistogramFrom(mid);
                    });
                }
                final Bitmap[] partial = t.clone();
                main.post(() -> {
                    if (gen == loadGen.get()) timeline.setThumbs(partial);
                });
            }
        } catch (Exception e) {
            CrashLog.note("video thumbs", e);
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return s == null ? def : Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static int[] smallPixels(Bitmap b, int longSide) {
        float s = Math.min(1f, longSide / (float) Math.max(b.getWidth(), b.getHeight()));
        Bitmap sm = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * s)), Math.max(1, Math.round(b.getHeight() * s)), true);
        int[] px = new int[sm.getWidth() * sm.getHeight()];
        sm.getPixels(px, 0, sm.getWidth(), 0, 0, sm.getWidth(), sm.getHeight());
        return px;
    }

    // ======================================================================== edit plumbing
    /** Every control calls this. done = finger lifted (undo step + full-quality LUT). */
    private void changed(boolean done) {
        DevelopRenderer.Params p = DevelopRenderer.Params.from(dev);
        gl.setParams(p);
        if (isVideo) gl.setVideoTiming(dev.trimStartUs, dev.trimEndUs, dev.speed, dev.fadeIn, dev.fadeOut);
        requestBake(!done);
        if (done) snapshot();
        if (isVideo) updatePlayerAudio();
    }

    private void requestBake(boolean draft) {
        final Develop d = dev.copy();
        final String key = d.globalKey() + (draft ? "#d" : "");
        if (key.equals(bakedKey)) return;
        bakedKey = key;
        final int gen = bakeGen.incrementAndGet();
        baker.execute(() -> {
            if (gen != bakeGen.get()) return;
            Grade.Lut l = d.isGlobalIdentity() ? null : d.bake(draft ? 17 : 33);
            main.post(() -> {
                if (gen != bakeGen.get()) return;
                lut = l;
                gl.setLut(l);
            });
        });
    }

    private void snapshot() {
        String s = dev.toText(true);
        if (s.equals(lastSnap)) return;
        if (lastSnap != null) undo.add(lastSnap);
        if (undo.size() > 60) undo.remove(0);
        redo.clear();
        lastSnap = s;
        updateUndoButtons();
    }

    private void doUndo() {
        if (undo.isEmpty()) return;
        redo.add(lastSnap);
        lastSnap = undo.remove(undo.size() - 1);
        restore(lastSnap);
    }

    private void doRedo() {
        if (redo.isEmpty()) return;
        undo.add(lastSnap);
        lastSnap = redo.remove(redo.size() - 1);
        restore(lastSnap);
    }

    private void restore(String text) {
        Develop nd = new Develop();
        nd.raw = dev.raw;
        nd.trimStartUs = dev.trimStartUs;
        nd.trimEndUs = dev.trimEndUs;
        nd.applyText(text);
        loadCustomLut(nd);
        dev = nd;
        updateUndoButtons();
        syncTimeline();
        refreshGeometry();
        changed(false);
        requestBake(false);
        selectTab(tab);
    }

    private void syncTimeline() {
        if (!isVideo) return;
        if (dev.trimEndUs <= 0 || dev.trimEndUs > vDurUs) dev.trimEndUs = vDurUs;
        dev.trimStartUs = Math.max(0, Math.min(dev.trimStartUs, dev.trimEndUs - 100_000));
        timeline.setRange(vDurUs, dev.trimStartUs, dev.trimEndUs);
    }

    private void loadCustomLut(Develop d) {
        d.custom = null;
        if (d.lookId.startsWith("cube:")) {
            try {
                d.custom = LutStore.load(this, d.lookId.substring(5));
            } catch (Exception e) {
                d.lookId = "natural";
            }
        }
    }

    private void updateUndoButtons() {
        undoBtn.setAlpha(undo.isEmpty() ? 0.3f : 1f);
        redoBtn.setAlpha(redo.isEmpty() ? 0.3f : 1f);
    }

    // ---------------------------------------------------------------- geometry
    private void refreshGeometry() {
        if (isVideo) {
            gl.setGeometry(dev, !cropMode);
            main.postDelayed(this::layoutCrop, 60);
            return;
        }
        final Bitmap src = srcPreview;
        if (src == null) return;
        final Develop d = dev.copy();
        final boolean crop = !cropMode;
        final int rot = metaRot;
        final int gen = geomGen.incrementAndGet();
        geomExec.execute(() -> {
            if (gen != geomGen.get()) return;
            Bitmap g = PhotoExport.bakeGeometry(src, rot, d, crop, PREVIEW_LONG);
            Bitmap sm = PhotoExport.small(g);
            Bitmap th = Bitmap.createScaledBitmap(sm, Math.max(1, sm.getWidth() / 4), Math.max(1, sm.getHeight() / 4), true);
            main.post(() -> {
                if (gen != geomGen.get()) return;
                gl.setPhoto(g, sm);
                thumbBase = th;
                layoutCrop();
            });
        });
    }

    /** Where the picture sits in the preview (same fit as EditGl). */
    private RectF imageRect() {
        int[] os = gl.outputSize();
        float vw = tv.getWidth(), vh = tv.getHeight();
        if (vw <= 0 || vh <= 0 || os[0] <= 0) return new RectF();
        float ia = os[0] / (float) os[1], wa = vw / vh;
        float w = vw, h = vh;
        if (ia > wa) h = vw / ia;
        else w = vh * ia;
        float l = (vw - w) / 2f, t = (vh - h) / 2f;
        return new RectF(l, t, l + w, t + h);
    }

    private void layoutCrop() {
        if (!cropMode) {
            cropView.setVisibility(View.GONE);
            return;
        }
        int[] os = gl.outputSize();
        cropView.setVisibility(View.VISIBLE);
        cropView.setImageRect(imageRect(), os[0] / (float) Math.max(1, os[1]));
        cropView.setCrop(dev.cropL, dev.cropT, dev.cropR, dev.cropB);
        cropView.setAspect(aspectRatio(dev.aspect));
    }

    private float aspectRatio(int idx) {
        float r = Geometry.ASPECT_RATIOS[Math.max(0, Math.min(Geometry.ASPECT_RATIOS.length - 1, idx))];
        if (r == -1f) {
            Geometry g = isVideo ? new Geometry(vCodedW, vCodedH, metaRot, dev, false)
                    : srcPreview != null ? new Geometry(srcPreview.getWidth(), srcPreview.getHeight(), metaRot, dev, false) : null;
            r = g != null ? (float) (g.dispW / g.dispH) : 1f;
        }
        return r;
    }

    private void applyAspect(int idx) {
        dev.aspect = idx;
        float r = aspectRatio(idx);
        Geometry g = isVideo ? new Geometry(vCodedW, vCodedH, metaRot, dev, false)
                : new Geometry(srcPreview.getWidth(), srcPreview.getHeight(), metaRot, dev, false);
        float[] c = r > 0 ? Geometry.fitAspect(r, g.dispW, g.dispH) : new float[]{dev.cropL, dev.cropT, dev.cropR, dev.cropB};
        dev.cropL = c[0];
        dev.cropT = c[1];
        dev.cropR = c[2];
        dev.cropB = c[3];
        cropView.setAspect(r);
        cropView.setCrop(c[0], c[1], c[2], c[3]);
        snapshot();
    }

    // ---------------------------------------------------------------- EditGl callbacks
    @Override
    public void onVideoSurface(Surface s) {
        main.post(() -> setupPlayer(s));
    }

    @Override
    public void onScopeFrame(int[] argb, int w, int h) {
        final int mode = scopeMode;
        if (mode < 0) return;
        scopeExec.execute(() -> {
            int ow = 256, oh = 144;
            int[] out = new int[ow * oh];
            Scopes.render(mode, argb, w, h, out, ow, oh);
            Bitmap b = Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888);
            main.post(() -> {
                if (scopeMode == mode) scopeView.set(b, Scopes.NAMES[mode]);
            });
        });
    }

    @Override
    public void onVideoFrameSize(int w, int h) {
        main.post(this::layoutCrop);
    }

    // ======================================================================== video player
    private void setupPlayer(Surface s) {
        videoSurface = s;
        releasePlayer();
        try {
            mp = new MediaPlayer();
            mp.setDataSource(this, source);
            mp.setSurface(s);
            mp.setOnPreparedListener(p -> {
                mpReady = true;
                mp.seekTo(dev.trimStartUs / 1000, MediaPlayer.SEEK_CLOSEST);
                updatePlayerAudio();
            });
            mp.setOnCompletionListener(p -> {
                playing = false;
                playBtn.setText("▶");
            });
            mp.setOnErrorListener((p, what, extra) -> {
                toast("Video preview error " + what);
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            CrashLog.note("player", e);
            toast("Video preview nahi chala: " + e.getMessage());
        }
    }

    private void releasePlayer() {
        main.removeCallbacks(tick);
        if (mp != null) {
            try {
                mp.release();
            } catch (Exception ignored) {
            }
        }
        mp = null;
        mpReady = false;
        playing = false;
        if (playBtn != null) playBtn.setText("▶");
    }

    private void togglePlay() {
        if (mp == null || !mpReady) return;
        if (playing) {
            pausePlayer();
            return;
        }
        long pos = mp.getCurrentPosition() * 1000L;
        if (pos < dev.trimStartUs || pos >= dev.trimEndUs - 50_000) mp.seekTo(dev.trimStartUs / 1000, MediaPlayer.SEEK_CLOSEST);
        try {
            PlaybackParams pp = new PlaybackParams();
            pp.setSpeed(dev.speed);
            mp.setPlaybackParams(pp);   // also starts playback
        } catch (Exception e) {
            CrashLog.note("speed", e);
        }
        mp.start();
        playing = true;
        playBtn.setText("❚❚");
        updatePlayerAudio();
        main.removeCallbacks(tick);
        main.post(tick);
    }

    private void pausePlayer() {
        if (mp != null && playing) {
            try {
                mp.pause();
            } catch (Exception ignored) {
            }
        }
        playing = false;
        if (playBtn != null) playBtn.setText("▶");
        main.removeCallbacks(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (mp == null || !playing) return;
            long pos = mp.getCurrentPosition() * 1000L;
            if (pos >= dev.trimEndUs) {
                mp.seekTo(dev.trimStartUs / 1000, MediaPlayer.SEEK_CLOSEST);
                pos = dev.trimStartUs;
            }
            timeline.setPosition(pos);
            timeText.setText(fmtTime(pos - dev.trimStartUs) + " / " + fmtTime((long) ((dev.trimEndUs - dev.trimStartUs))));
            updatePlayerAudio();
            main.postDelayed(this, 40);
        }
    };

    /** Player volume and the picture fade for the current position (preview of fades / mute / volume). */
    private void updatePlayerAudio() {
        if (mp == null || !mpReady) return;
        float f = 1f;
        if (dev.fadeIn > 0 || dev.fadeOut > 0) {
            long pos = mp.getCurrentPosition() * 1000L;
            float sp = Math.max(0.05f, dev.speed);
            float t = (pos - dev.trimStartUs) / 1e6f / sp, total = (dev.trimEndUs - dev.trimStartUs) / 1e6f / sp;
            f = VideoExport.fade(t, total, dev.fadeIn, dev.fadeOut);
        }
        gl.setFadeMul(f);
        float v = dev.mute || Math.abs(dev.speed - 1f) > 0.01f ? 0f : Math.min(1f, dev.volume) * f;
        try {
            mp.setVolume(v, v);
        } catch (Exception ignored) {
        }
    }

    private static String fmtTime(long us) {
        long ms = Math.max(0, us / 1000);
        return String.format(Locale.US, "%d:%02d.%d", ms / 60000, (ms / 1000) % 60, (ms / 100) % 10);
    }

    // ======================================================================== UI
    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show();
    }

    /** Dialog dismiss that cannot crash after the screen was closed. */
    private void safeDismiss(AlertDialog d) {
        try {
            if (d != null && d.isShowing() && !isDestroyed()) d.dismiss();
        } catch (Exception ignored) {
        }
    }

    private TextView chip(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12.5f);
        t.setTypeface(EditUi.BOLD);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(13), dp(8), dp(13), dp(8));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(0xFF242424);
        t.setBackground(g);
        t.setOnClickListener(l);
        return t;
    }

    private void setChip(TextView t, boolean on) {
        GradientDrawable g = (GradientDrawable) t.getBackground();
        g.setColor(on ? ACCENT : 0xFF242424);
        t.setTextColor(on ? Color.BLACK : Color.WHITE);
    }

    private TextView iconBtn(String glyph, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(glyph);
        t.setTextColor(Color.WHITE);
        t.setTextSize(19);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(l);
        t.setPadding(dp(8), dp(4), dp(8), dp(4));
        return t;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0B0B0B);

        // ---- top bar
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(2), dp(8), dp(2));
        top.addView(iconBtn("←", v -> onBackPressed()), new LinearLayout.LayoutParams(dp(42), dp(42)));
        titleView = new TextView(this);
        titleView.setTextColor(0xCCFFFFFF);
        titleView.setTextSize(12.5f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        top.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
        undoBtn = iconBtn("↶", v -> doUndo());
        redoBtn = iconBtn("↷", v -> doRedo());
        top.addView(undoBtn, new LinearLayout.LayoutParams(dp(40), dp(42)));
        top.addView(redoBtn, new LinearLayout.LayoutParams(dp(40), dp(42)));
        TextView cmp = iconBtn("◐", null);
        cmp.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                gl.setCompare(true);
                infoText.setText("ORIGINAL");
                infoText.setVisibility(View.VISIBLE);
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                gl.setCompare(false);
                infoText.setVisibility(View.GONE);
            }
            return true;
        });
        top.addView(cmp, new LinearLayout.LayoutParams(dp(40), dp(42)));
        scopeBtn = iconBtn("▦", v -> cycleScope());
        top.addView(scopeBtn, new LinearLayout.LayoutParams(dp(40), dp(42)));
        TextView more = iconBtn("⋮", this::showMenu);
        top.addView(more, new LinearLayout.LayoutParams(dp(36), dp(42)));
        TextView exp = chip("EXPORT", v -> showExportDialog());
        setChip(exp, true);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(-2, -2);
        elp.leftMargin = dp(4);
        top.addView(exp, elp);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        // ---- preview
        previewBox = new FrameLayout(this);
        tv = new TextureView(this);
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                gl.attach(s, w, h);
                main.postDelayed(EditorActivity.this::layoutCrop, 100);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
                gl.resize(w, h);
                main.postDelayed(EditorActivity.this::layoutCrop, 50);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
                gl.detach();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture s) {
            }
        });
        previewBox.addView(tv, new FrameLayout.LayoutParams(-1, -1));
        setupPreviewGestures();
        cropView = new EditUi.CropView(this);
        cropView.setVisibility(View.GONE);
        cropView.setListener((l, t, r, b, done) -> {
            dev.cropL = l;
            dev.cropT = t;
            dev.cropR = r;
            dev.cropB = b;
            if (done) snapshot();
        });
        previewBox.addView(cropView, new FrameLayout.LayoutParams(-1, -1));
        scopeView = new EditUi.ScopeView(this);
        scopeView.setVisibility(View.GONE);
        scopeView.setOnClickListener(v -> cycleScope());
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(176), dp(104), Gravity.TOP | Gravity.END);
        slp.setMargins(dp(8), dp(8), dp(8), dp(8));
        previewBox.addView(scopeView, slp);
        infoText = new TextView(this);
        infoText.setTextColor(Color.WHITE);
        infoText.setTextSize(13);
        infoText.setTypeface(EditUi.BOLD);
        infoText.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable ib = new GradientDrawable();
        ib.setCornerRadius(dp(14));
        ib.setColor(0xAA000000);
        infoText.setBackground(ib);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        ilp.topMargin = dp(10);
        previewBox.addView(infoText, ilp);
        root.addView(previewBox, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- video transport
        transport = new LinearLayout(this);
        transport.setGravity(Gravity.CENTER_VERTICAL);
        transport.setPadding(dp(6), dp(2), dp(6), 0);
        playBtn = iconBtn("▶", v -> togglePlay());
        playBtn.setTextSize(20);
        transport.addView(playBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout tcol = new LinearLayout(this);
        tcol.setOrientation(LinearLayout.VERTICAL);
        timeText = new TextView(this);
        timeText.setTextColor(0xAAFFFFFF);
        timeText.setTextSize(10.5f);
        timeText.setPadding(dp(14), 0, 0, 0);
        tcol.addView(timeText);
        timeline = new EditUi.TimelineView(this);
        timeline.setListener(new EditUi.TimelineListener() {
            @Override
            public void onScrub(long us, boolean done) {
                if (mp != null && mpReady) {
                    pausePlayer();
                    mp.seekTo(us / 1000, MediaPlayer.SEEK_CLOSEST);
                    main.postDelayed(EditorActivity.this::updatePlayerAudio, 60);
                }
                timeText.setText(fmtTime(us));
            }

            @Override
            public void onTrim(long s, long e, boolean done) {
                boolean endMoved = e != dev.trimEndUs && s == dev.trimStartUs;
                dev.trimStartUs = s;
                dev.trimEndUs = e;
                timeText.setText("Trim " + fmtTime(s) + " – " + fmtTime(e) + "  (" + fmtTime(e - s) + ")");
                if (mp != null && mpReady) {
                    pausePlayer();
                    // show the frame at the handle being dragged; when released go back to the start
                    long at = done ? s : (endMoved ? e : s);
                    mp.seekTo(at / 1000, MediaPlayer.SEEK_CLOSEST);
                }
                gl.setVideoTiming(s, e, dev.speed, dev.fadeIn, dev.fadeOut);
                if (done) {
                    snapshot();
                    if ("TRIM".equals(tab)) selectTab(tab);
                }
            }
        });
        tcol.addView(timeline, new LinearLayout.LayoutParams(-1, -2));
        transport.addView(tcol, new LinearLayout.LayoutParams(0, -2, 1f));
        transport.setVisibility(View.GONE);
        root.addView(transport, new LinearLayout.LayoutParams(-1, -2));

        // ---- tool panel
        panelScroll = new ScrollView(this);
        panelScroll.setVerticalScrollBarEnabled(false);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(4), dp(14), dp(10));
        panelScroll.addView(panel);
        int panelH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.34f);
        root.addView(panelScroll, new LinearLayout.LayoutParams(-1, panelH));

        // ---- tabs
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        tabRow = new LinearLayout(this);
        tabRow.setPadding(dp(6), dp(4), dp(6), dp(4));
        hs.addView(tabRow);
        hs.setBackgroundColor(0xFF141414);
        root.addView(hs, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            insetBottom = i.bottom;
            root.setPadding(0, i.top, 0, i.bottom);
            return ins;
        });
        updateUndoButtons();
    }

    private void setupPreviewGestures() {
        final ScaleGestureDetector sgd = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (cropMode) return false;
                zoom = Math.max(1f, Math.min(6f, zoom * d.getScaleFactor()));
                clampPan();
                gl.setZoom(zoom, panX, panY);
                return true;
            }
        });
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (cropMode || zoom <= 1f) return false;
                panX -= dx / tv.getWidth() * 2f;
                panY += dy / tv.getHeight() * 2f;
                clampPan();
                gl.setZoom(zoom, panX, panY);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (cropMode) return false;
                if (zoom > 1.05f) {
                    zoom = 1f;
                    panX = panY = 0f;
                } else {
                    zoom = 2.5f;
                    panX = -(e.getX() / tv.getWidth() * 2f - 1f) * (zoom - 1f);
                    panY = (e.getY() / tv.getHeight() * 2f - 1f) * (zoom - 1f);
                    clampPan();
                }
                gl.setZoom(zoom, panX, panY);
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (isVideo && !cropMode) togglePlay();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (cropMode) return;
                gl.setCompare(true);
                infoText.setText("ORIGINAL");
                infoText.setVisibility(View.VISIBLE);
            }
        });
        tv.setOnTouchListener((v, e) -> {
            sgd.onTouchEvent(e);
            gd.onTouchEvent(e);
            if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                if (infoText.getText().toString().equals("ORIGINAL")) {
                    gl.setCompare(false);
                    infoText.setVisibility(View.GONE);
                    infoText.setText("");
                }
            }
            return true;
        });
    }

    private void clampPan() {
        float m = zoom - 1f;
        panX = Math.max(-m, Math.min(m, panX));
        panY = Math.max(-m, Math.min(m, panY));
    }

    private void cycleScope() {
        scopeMode = scopeMode >= Scopes.VECTORSCOPE ? -1 : scopeMode + 1;
        gl.setScopeMode(scopeMode);
        scopeView.setVisibility(scopeMode < 0 ? View.GONE : View.VISIBLE);
        scopeBtn.setTextColor(scopeMode < 0 ? Color.WHITE : ACCENT);
        if (scopeMode >= 0) toast(Scopes.NAMES[scopeMode]);
    }

    private void showMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, (clipWarn ? "✓ " : "") + "Clipping warning (red/blue)");
        pm.getMenu().add(0, 2, 0, "Copy settings");
        pm.getMenu().add(0, 3, 0, "Paste settings");
        pm.getMenu().add(0, 4, 0, "Save as preset…");
        pm.getMenu().add(0, 5, 0, "Grade ko .cube LUT banao (DaVinci)");
        pm.getMenu().add(0, 6, 0, "Reset all");
        pm.getMenu().add(0, 7, 0, "Dusri file kholo");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1:
                    clipWarn = !clipWarn;
                    gl.setClipWarn(clipWarn);
                    break;
                case 2:
                    copySettings();
                    break;
                case 3:
                    pasteSettings();
                    break;
                case 4:
                    savePreset();
                    break;
                case 5:
                    exportCube();
                    break;
                case 6:
                    resetAll();
                    break;
                case 7:
                    pick();
                    break;
                default:
                    break;
            }
            return true;
        });
        pm.show();
    }

    // ======================================================================== tabs
    private void setupTabs() {
        List<String> tabs = new ArrayList<>(Arrays.asList("PRESETS"));
        if (isVideo || isRaw) tabs.add("PROFILE");
        tabs.addAll(Arrays.asList("LIGHT", "COLOR", "MIXER", "GRADING", "PRIMARIES", "CURVE", "EFFECTS", "DETAIL", "CROP"));
        if (isVideo) tabs.addAll(Arrays.asList("TRIM", "AUDIO"));
        tabRow.removeAllViews();
        tabViews.clear();
        for (String t : tabs) {
            TextView v = new TextView(this);
            v.setText(t);
            v.setTextSize(12.5f);
            v.setTypeface(EditUi.BOLD);
            v.setLetterSpacing(0.06f);
            v.setPadding(dp(13), dp(10), dp(13), dp(10));
            v.setOnClickListener(x -> selectTab(t));
            tabRow.addView(v);
            tabViews.add(v);
        }
        selectTab(isVideo && dev.input != Develop.IN_SRGB ? "PROFILE" : "LIGHT");
    }

    private void selectTab(String t) {
        tab = t;
        for (TextView v : tabViews) v.setTextColor(v.getText().toString().equals(t) ? ACCENT : 0x99FFFFFF);
        boolean wasCrop = cropMode;
        cropMode = "CROP".equals(t);
        if (cropMode != wasCrop) {
            if (cropMode) {
                zoom = 1f;
                panX = panY = 0f;
                gl.setZoom(1f, 0f, 0f);
            }
            refreshGeometry();
        }
        panel.removeAllViews();
        switch (t) {
            case "PRESETS": buildPresets(); break;
            case "PROFILE": buildProfile(); break;
            case "LIGHT": buildLight(); break;
            case "COLOR": buildColor(); break;
            case "MIXER": buildMixer(); break;
            case "GRADING": buildGrading(); break;
            case "PRIMARIES": buildPrimaries(); break;
            case "CURVE": buildCurve(); break;
            case "EFFECTS": buildEffects(); break;
            case "DETAIL": buildDetail(); break;
            case "CROP": buildCrop(); break;
            case "TRIM": buildTrim(); break;
            case "AUDIO": buildAudio(); break;
            default: break;
        }
        panelScroll.scrollTo(0, 0);
    }

    interface FSet {
        void set(float v);
    }

    private EditUi.EditSlider slider(String label, float min, float max, float def, float value, float display,
                                     int decimals, String suffix, FSet set) {
        EditUi.EditSlider s = new EditUi.EditSlider(this, label, min, max, def, value, display, decimals, suffix);
        s.setListener((v, done) -> {
            set.set(v);
            changed(done);
        });
        panel.addView(s, new LinearLayout.LayoutParams(-1, -2));
        return s;
    }

    /** -100..100 style slider for a -1..1 field. */
    private EditUi.EditSlider pct(String label, float value, FSet set) {
        return slider(label, -1f, 1f, 0f, value, 100f, 0, "", set);
    }

    private void note(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(0x88FFFFFF);
        v.setTextSize(11.5f);
        v.setPadding(0, dp(6), 0, dp(6));
        panel.addView(v);
    }

    private void section(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(ACCENT);
        v.setTextSize(11.5f);
        v.setTypeface(EditUi.BOLD);
        v.setLetterSpacing(0.1f);
        v.setPadding(0, dp(12), 0, dp(2));
        panel.addView(v);
    }

    interface ISet {
        void set(int i);
    }

    private List<TextView> chips(String[] labels, int sel, ISet set) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        List<TextView> list = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int k = i;
            TextView c = chip(labels[i], null);
            c.setOnClickListener(v -> {
                for (int j = 0; j < list.size(); j++) setChip(list.get(j), j == k);
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                set.set(k);
            });
            setChip(c, i == sel);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, dp(4), dp(8), dp(4));
            row.addView(c, lp);
            list.add(c);
        }
        hs.addView(row);
        panel.addView(hs);
        return list;
    }

    private void buttons(String[] labels, Runnable[] actions) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < labels.length; i++) {
            final Runnable r = actions[i];
            TextView c = chip(labels[i], v -> r.run());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, dp(4), dp(8), dp(4));
            row.addView(c, lp);
        }
        hs.addView(row);
        panel.addView(hs);
    }

    // ---------------------------------------------------------------- PRESETS
    private void buildPresets() {
        buttons(new String[]{"✦ AUTO", "Reset all", "Import .cube", "Save preset"},
                new Runnable[]{this::autoTone, this::resetAll, this::importCube, this::savePreset});
        section("LOOKS");
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        hs.addView(row);
        panel.addView(hs);
        List<String> ids = new ArrayList<>(), names = new ArrayList<>();
        for (Grade.Look l : Grade.LOOKS) {
            ids.add(l.id);
            names.add(l.name);
        }
        for (String n : LutStore.list(this)) {
            ids.add("cube:" + n);
            names.add("▣ " + n);
        }
        final List<ImageView> imgs = new ArrayList<>();
        final List<TextView> labels = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            final String id = ids.get(i);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(0xFF222222);
            card.addView(iv, new LinearLayout.LayoutParams(dp(72), dp(72)));
            TextView tl = new TextView(this);
            tl.setText(names.get(i));
            tl.setTextSize(10.5f);
            tl.setSingleLine(true);
            tl.setMaxWidth(dp(76));
            tl.setGravity(Gravity.CENTER);
            tl.setTextColor(id.equals(dev.lookId) ? ACCENT : 0xCCFFFFFF);
            card.addView(tl);
            card.setPadding(dp(3), dp(4), dp(3), dp(4));
            card.setOnClickListener(v -> {
                selectLook(id);
                for (int j = 0; j < labels.size(); j++) labels.get(j).setTextColor(ids.get(j).equals(dev.lookId) ? ACCENT : 0xCCFFFFFF);
            });
            if (id.startsWith("cube:")) {
                card.setOnLongClickListener(v -> {
                    confirm("LUT delete karein?", id.substring(5), () -> {
                        LutStore.delete(this, id.substring(5));
                        if (dev.lookId.equals(id)) selectLook("natural");
                        selectTab("PRESETS");
                    });
                    return true;
                });
            }
            row.addView(card);
            imgs.add(iv);
            labels.add(tl);
        }
        makeLookThumbs(ids, imgs);
        slider("Look strength", 0f, 1f, 1f, dev.lookStrength, 100f, 0, "%", v -> dev.lookStrength = v);
        section("MY PRESETS");
        List<String> ps = presetNames();
        if (ps.isEmpty()) {
            note("Abhi koi preset nahi. Apna edit 'Save preset' se save karo, phir kisi bhi photo/video pe ek tap me lagao.");
        } else {
            HorizontalScrollView ph = new HorizontalScrollView(this);
            ph.setHorizontalScrollBarEnabled(false);
            LinearLayout pr = new LinearLayout(this);
            for (String n : ps) {
                TextView c = chip(n, v -> applyPreset(n));
                c.setOnLongClickListener(v -> {
                    confirm("Preset delete karein?", n, () -> {
                        deletePreset(n);
                        selectTab("PRESETS");
                    });
                    return true;
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.setMargins(0, dp(4), dp(8), dp(4));
                pr.addView(c, lp);
            }
            ph.addView(pr);
            panel.addView(ph);
            note("Lamba dabao = delete");
        }
        buttons(new String[]{"Copy settings", "Paste settings", "Export grade .cube"},
                new Runnable[]{this::copySettings, this::pasteSettings, this::exportCube});
    }

    private void makeLookThumbs(List<String> ids, List<ImageView> imgs) {
        final Bitmap base = thumbBase;
        if (base == null) return;
        final Develop d0 = dev.copy();
        worker.execute(() -> {
            int w = base.getWidth(), h = base.getHeight();
            int[] src = new int[w * h];
            base.getPixels(src, 0, w, 0, 0, w, h);
            for (int i = 0; i < ids.size(); i++) {
                Develop d = d0.copy();
                d.lookId = ids.get(i);
                d.lookStrength = 1f;
                loadCustomLut(d);
                int[] px = src.clone();
                if (!d.isGlobalIdentity()) d.bake(17).applyArgb(px, 0, px.length);
                Bitmap b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
                final int k = i;
                main.post(() -> {
                    if (k < imgs.size()) imgs.get(k).setImageBitmap(b);
                });
            }
        });
    }

    private void selectLook(String id) {
        dev.lookId = id;
        loadCustomLut(dev);
        if (id.startsWith("cube:") && dev.custom == null) {
            toast("LUT load nahi hua");
            dev.lookId = "natural";
        }
        changed(true);
    }

    private void autoTone() {
        Bitmap b = srcPreview != null ? srcPreview : thumbBase;
        if (b == null) return;
        dev.auto(smallPixels(b, 160));
        changed(true);
        toast("Auto lagaya — sliders se aur adjust karo");
    }

    private void resetAll() {
        Develop nd = new Develop();
        nd.raw = dev.raw;
        nd.input = dev.input;
        nd.toneMap = dev.toneMap;
        nd.trimStartUs = dev.trimStartUs;
        nd.trimEndUs = dev.trimEndUs;
        if (dev.raw) {
            Bitmap b = srcPreview;
            if (b != null) nd.auto(smallPixels(b, 128));
        }
        dev = nd;
        syncTimeline();
        refreshGeometry();
        changed(true);
        selectTab(tab);
    }

    private void importCube() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_CUBE);
    }

    private void copySettings() {
        prefs.edit().putString("clipboard", dev.toText(false)).apply();
        toast("Settings copy ho gayi (crop/trim chhod ke)");
    }

    private void pasteSettings() {
        String s = prefs.getString("clipboard", null);
        if (s == null) {
            toast("Pehle kisi edit ki settings copy karo");
            return;
        }
        int in = dev.input, tm = dev.toneMap;
        boolean r = dev.raw;
        dev.applyText(s);
        if (r) {
            dev.raw = true;
            dev.input = in;
            dev.toneMap = tm;
        }
        loadCustomLut(dev);
        changed(true);
        selectTab(tab);
        toast("Settings paste ho gayi");
    }

    private List<String> presetNames() {
        String s = prefs.getString("presetNames", "");
        List<String> out = new ArrayList<>();
        for (String n : s.split("\n")) if (!n.trim().isEmpty()) out.add(n);
        return out;
    }

    private void savePreset() {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("Preset ka naam");
        et.setSingleLine(true);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Preset save karo")
                .setView(et)
                .setPositiveButton("Save", (d, w) -> {
                    String n = et.getText().toString().replace('\n', ' ').trim();
                    if (n.isEmpty()) n = "Preset " + (presetNames().size() + 1);
                    List<String> ns = presetNames();
                    if (!ns.contains(n)) ns.add(n);
                    prefs.edit().putString("presetNames", String.join("\n", ns)).putString("preset_" + n, dev.toText(false)).apply();
                    toast("✓ Preset: " + n);
                    if ("PRESETS".equals(tab)) selectTab(tab);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void applyPreset(String n) {
        String s = prefs.getString("preset_" + n, null);
        if (s == null) return;
        int in = dev.input, tm = dev.toneMap;
        boolean r = dev.raw;
        Develop nd = new Develop();
        // presets are looks: keep this file's geometry, trim and input profile
        nd.applyText(dev.toText(true));
        nd.applyText(s);
        nd.raw = r;
        nd.trimStartUs = dev.trimStartUs;
        nd.trimEndUs = dev.trimEndUs;
        if (r || isVideo) {
            nd.input = in;
            nd.toneMap = tm;
        }
        loadCustomLut(nd);
        dev = nd;
        changed(true);
        toast("Preset lagaya: " + n);
    }

    private void deletePreset(String n) {
        List<String> ns = presetNames();
        ns.remove(n);
        prefs.edit().putString("presetNames", String.join("\n", ns)).remove("preset_" + n).apply();
    }

    private void confirm(String title, String msg, Runnable yes) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("Haan", (d, w) -> yes.run())
                .setNegativeButton("Nahi", null)
                .show();
    }

    private void exportCube() {
        final Develop d = dev.copy();
        worker.execute(() -> {
            try {
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String from = d.input != Develop.IN_SRGB ? " (" + Develop.IN_NAMES[d.input] + ")" : "";
                String name = ("PijushCam Grade " + stamp + from + ".cube").replaceAll("[^A-Za-z0-9 ._()-]", "_");
                Grade.Lut l = d.bake(33);
                LutStore.saveCube(this, name, l.toCube("PijushCam grade" + from));
                main.post(() -> toast("✓ " + name + "\n→ " + LutStore.EXPORT_FOLDER
                        + "\nDaVinci / Premiere / LumaFusion me lagao. (LUT me colour + tone aata hai; Clarity, Shadows jaise local effects nahi.)"));
            } catch (Exception e) {
                main.post(() -> toast("Save fail: " + e.getMessage()));
            }
        });
    }

    // ---------------------------------------------------------------- PROFILE (LOG / RAW)
    private void buildProfile() {
        if (isRaw) {
            section("RAW (DNG)");
            note("Ye RAW file hai: Exposure, Highlights aur White balance me poori sensor latitude milegi. "
                    + "Neeche display curve chuno.");
        } else {
            section("CAMERA LOG PROFILE");
            chips(Develop.IN_NAMES, dev.input, i -> {
                dev.input = i;
                if (i != Develop.IN_SRGB && dev.toneMap == Develop.TM_STANDARD && prefs.getBoolean("autoFilmic", true)) {
                    dev.toneMap = Develop.TM_FILMIC;
                }
                changed(true);
                selectTab("PROFILE");
            });
            note("LOG footage flat dikhta hai: yahan sahi camera profile chuno, app use Rec.709 me badal dega "
                    + "(sahi colour gamut ke saath). PijushCam ki FLAT LOG videos apne aap pehchaan li jaati hain.");
        }
        section("DISPLAY TRANSFORM");
        chips(Develop.TM_NAMES, dev.toneMap, i -> {
            dev.toneMap = i;
            changed(true);
        });
        note("Filmic = cinema jaisa contrast aur highlights ka soft roll-off. Standard = neutral, kam contrast.");
        section("TIP");
        note("▦ button se Waveform / Parade / Vectorscope kholo: skin tone vectorscope ki line ke paas, "
                + "aur waveform 0–100 ke beech rakho. Phir LIGHT, GRADING aur PRIMARIES me grade karo.");
    }

    // ---------------------------------------------------------------- LIGHT
    private void buildLight() {
        slider("Exposure", -4f, 4f, 0f, dev.exposure, 1f, 2, " EV", v -> dev.exposure = v);
        pct("Contrast", dev.contrast, v -> dev.contrast = v);
        pct("Highlights", dev.highlights, v -> dev.highlights = v);
        pct("Shadows", dev.shadows, v -> dev.shadows = v);
        pct("Whites", dev.whites, v -> dev.whites = v);
        pct("Blacks", dev.blacks, v -> dev.blacks = v);
        note("Highlights / Shadows Lightroom ki tarah local hain: aas-paas ki roshni dekh ke kaam karte hain, flat nahi karte.");
    }

    // ---------------------------------------------------------------- COLOR
    private void buildColor() {
        pct("Temperature", dev.temp, v -> dev.temp = v).setGradient(0xFF3D7BFF, 0xFFDDDDDD, 0xFFFFB13D);
        pct("Tint", dev.tint, v -> dev.tint = v).setGradient(0xFF3DCC5A, 0xFFDDDDDD, 0xFFE04FD8);
        pct("Vibrance", dev.vibrance, v -> dev.vibrance = v);
        pct("Saturation", dev.saturation, v -> dev.saturation = v);
        note("Vibrance skin tones ko bachata hai; Saturation sab rangon pe barabar lagta hai.");
    }

    // ---------------------------------------------------------------- MIXER
    private void buildMixer() {
        EditUi.SwatchRow sw = new EditUi.SwatchRow(this);
        sw.setSelected(hslBand);
        sw.setListener(i -> {
            hslBand = i;
            selectTab("MIXER");
        });
        panel.addView(sw, new LinearLayout.LayoutParams(-1, -2));
        final int b = hslBand;
        int c = Develop.BAND_COLOR[b];
        int prev = Develop.BAND_COLOR[(b + 7) % 8], next = Develop.BAND_COLOR[(b + 1) % 8];
        section(Develop.BANDS[b].toUpperCase(Locale.US));
        pct("Hue", dev.hue[b], v -> dev.hue[b] = v).setGradient(prev, c, next);
        pct("Saturation", dev.sat[b], v -> dev.sat[b] = v).setGradient(0xFF808080, c);
        pct("Luminance", dev.lum[b], v -> dev.lum[b] = v).setGradient(0xFF101010, c, 0xFFF0F0F0);
        buttons(new String[]{"Reset " + Develop.BANDS[b], "Reset all colours"}, new Runnable[]{() -> {
            dev.hue[b] = dev.sat[b] = dev.lum[b] = 0f;
            changed(true);
            selectTab("MIXER");
        }, () -> {
            Arrays.fill(dev.hue, 0f);
            Arrays.fill(dev.sat, 0f);
            Arrays.fill(dev.lum, 0f);
            changed(true);
            selectTab("MIXER");
        }});
        note("Example: Blue saturation − aur luminance − = gehra aasmaan. Orange luminance + = skin bright.");
    }

    // ---------------------------------------------------------------- GRADING (3-way)
    private void buildGrading() {
        String[] names = {"Shadows", "Midtones", "Highlights", "Global"};
        chips(names, wheelSel, i -> {
            wheelSel = i;
            selectTab("GRADING");
        });
        final int k = wheelSel;
        EditUi.WheelView wv = new EditUi.WheelView(this);
        wv.set(dev.wheels[k][0], dev.wheels[k][1], names[k]);
        wv.setListener((h, s, done) -> {
            dev.wheels[k][0] = h;
            dev.wheels[k][1] = s;
            changed(done);
        });
        panel.addView(wv, new LinearLayout.LayoutParams(-1, -2));
        pct("Luminance", dev.wheels[k][2], v -> dev.wheels[k][2] = v);
        slider("Blending", 0f, 1f, 0.5f, dev.blending, 100f, 0, "", v -> dev.blending = v);
        pct("Balance", dev.balance, v -> dev.balance = v);
        note("Classic cinema: Shadows me teal, Highlights me orange. Wheel pe double-tap = reset.");
    }

    // ---------------------------------------------------------------- PRIMARIES (lift / gamma / gain)
    private void buildPrimaries() {
        String[] names = {"Lift", "Gamma", "Gain", "Offset"};
        chips(names, primSel, i -> {
            primSel = i;
            selectTab("PRIMARIES");
        });
        final int k = primSel;
        EditUi.WheelView wv = new EditUi.WheelView(this);
        wv.set(dev.prim[k][0], dev.prim[k][1], names[k]);
        wv.setListener((h, s, done) -> {
            dev.prim[k][0] = h;
            dev.prim[k][1] = s * 0.6f;
            changed(done);
        });
        wv.set(dev.prim[k][0], Math.min(1f, dev.prim[k][1] / 0.6f), names[k]);
        panel.addView(wv, new LinearLayout.LayoutParams(-1, -2));
        pct(names[k] + " (master)", dev.prim[k][2], v -> dev.prim[k][2] = v);
        note("DaVinci jaisa: Lift = blacks, Gamma = mids, Gain = whites, Offset = sab par. Colour wheel se tint, slider se brightness.");
    }

    // ---------------------------------------------------------------- CURVE
    private void buildCurve() {
        String[] names = {"RGB", "Red", "Green", "Blue"};
        final int[] colors = {Color.WHITE, 0xFFFF5252, 0xFF69F0AE, 0xFF448AFF};
        chips(names, curveCh, i -> {
            curveCh = i;
            selectTab("CURVE");
        });
        final int c = curveCh;
        EditUi.CurveView cv = new EditUi.CurveView(this);
        cv.set(dev.curves[c], colors[c]);
        if (histogram != null) {
            float[] h = new float[64];
            int mx = 1;
            for (int v : histogram) mx = Math.max(mx, v);
            for (int i = 0; i < 64; i++) h[i] = (float) Math.sqrt(histogram[i] / (float) mx);
            cv.setHistogram(h);
        }
        cv.setListener((pts, done) -> {
            dev.curves[c] = pts;
            changed(done);
        });
        panel.addView(cv, new LinearLayout.LayoutParams(-1, -2));
        buttons(new String[]{"Reset", "Medium contrast", "Strong contrast", "Matte fade"}, new Runnable[]{
                () -> setCurve(c, Develop.ident()),
                () -> setCurve(c, new float[]{0, 0, 0.25f, 0.21f, 0.75f, 0.8f, 1, 1}),
                () -> setCurve(c, new float[]{0, 0, 0.25f, 0.17f, 0.75f, 0.85f, 1, 1}),
                () -> setCurve(c, new float[]{0, 0.07f, 0.3f, 0.28f, 0.75f, 0.78f, 1, 0.95f})});
        note("Tap = point add, kheencho = badlo, point pe double-tap = hatao.");
    }

    private void setCurve(int c, float[] pts) {
        dev.curves[c] = pts;
        changed(true);
        selectTab("CURVE");
    }

    // ---------------------------------------------------------------- EFFECTS
    private void buildEffects() {
        pct("Texture", dev.texture, v -> dev.texture = v);
        pct("Clarity", dev.clarity, v -> dev.clarity = v);
        pct("Dehaze", dev.dehaze, v -> dev.dehaze = v);
        section("VIGNETTE");
        pct("Amount", dev.vignette, v -> dev.vignette = v);
        slider("Midpoint", 0f, 1f, 0.5f, dev.vigMidpoint, 100f, 0, "", v -> dev.vigMidpoint = v);
        slider("Feather", 0f, 1f, 0.5f, dev.vigFeather, 100f, 0, "", v -> dev.vigFeather = v);
        section("GRAIN");
        slider("Amount", 0f, 1f, 0f, dev.grain, 100f, 0, "", v -> dev.grain = v);
        slider("Size", 0f, 1f, 0.35f, dev.grainSize, 100f, 0, "", v -> dev.grainSize = v);
        section("FILM");
        slider("Fade (matte blacks)", 0f, 1f, 0f, dev.fade, 100f, 0, "", v -> dev.fade = v);
    }

    // ---------------------------------------------------------------- DETAIL
    private void buildDetail() {
        section("SHARPENING");
        slider("Amount", 0f, 1f, 0f, dev.sharpen, 150f, 0, "", v -> dev.sharpen = v);
        slider("Masking", 0f, 1f, 0.3f, dev.sharpenMask, 100f, 0, "", v -> dev.sharpenMask = v);
        section("NOISE REDUCTION");
        slider("Luminance", 0f, 1f, 0f, dev.nrLuma, 100f, 0, "", v -> dev.nrLuma = v);
        slider("Color", 0f, 1f, 0f, dev.nrColor, 100f, 0, "", v -> dev.nrColor = v);
        note("Double-tap karke zoom karo, detail check karo. Masking badhao to sirf edges sharpen honge, noise nahi.");
    }

    // ---------------------------------------------------------------- CROP
    private void buildCrop() {
        chips(Geometry.ASPECTS, dev.aspect, this::applyAspect);
        buttons(new String[]{"⟲ 90°", "⟳ 90°", "⇋ Flip", "⇅ Flip", "Reset"}, new Runnable[]{
                () -> rotate(-1), () -> rotate(1),
                () -> {
                    dev.flipH = !dev.flipH;
                    float l = dev.cropL;
                    dev.cropL = 1f - dev.cropR;
                    dev.cropR = 1f - l;
                    refreshGeometry();
                    snapshot();
                },
                () -> {
                    dev.flipV = !dev.flipV;
                    float t = dev.cropT;
                    dev.cropT = 1f - dev.cropB;
                    dev.cropB = 1f - t;
                    refreshGeometry();
                    snapshot();
                },
                () -> {
                    dev.rot90 = 0;
                    dev.flipH = dev.flipV = false;
                    dev.straighten = 0;
                    dev.aspect = 0;
                    dev.cropL = dev.cropT = 0;
                    dev.cropR = dev.cropB = 1;
                    geometryChanged();
                    selectTab("CROP");
                }});
        EditUi.EditSlider st = new EditUi.EditSlider(this, "Straighten", -45f, 45f, 0f, dev.straighten, 1f, 1, "°");
        st.setListener((v, done) -> {
            dev.straighten = v;
            refreshGeometry();
            if (done) snapshot();
        });
        panel.addView(st, new LinearLayout.LayoutParams(-1, -2));
        note("Box ke kone / kinare kheencho. Reels ke liye 9:16 chuno aur box ko jahan chahiye wahan khiskao.");
    }

    private void rotate(int dir) {
        dev.rot90 = ((dev.rot90 + dir) % 4 + 4) % 4;
        geometryChanged();
    }

    private void geometryChanged() {
        if (dev.aspect != 0) {
            applyAspect(dev.aspect);
        } else {
            dev.cropL = dev.cropT = 0;
            dev.cropR = dev.cropB = 1;
        }
        refreshGeometry();
        snapshot();
    }

    // ---------------------------------------------------------------- TRIM & SPEED (video)
    private void buildTrim() {
        section("TRIM");
        note("Start " + fmtTime(dev.trimStartUs) + "   ·   End " + fmtTime(dev.trimEndUs)
                + "   ·   Length " + fmtTime(dev.trimEndUs - dev.trimStartUs) + "\nTimeline ke narangi handles kheench ke trim karo.");
        section("SPEED");
        final float[] speeds = {0.25f, 0.5f, 1f, 1.5f, 2f, 4f};
        String[] sl = {"0.25×", "0.5×", "1×", "1.5×", "2×", "4×"};
        int sel = 2;
        for (int i = 0; i < speeds.length; i++) if (Math.abs(speeds[i] - dev.speed) < 0.01f) sel = i;
        chips(sl, sel, i -> {
            dev.speed = speeds[i];
            changed(true);
            if (playing) {
                pausePlayer();
                togglePlay();
            }
        });
        note("Slow motion ke liye 60fps video best hai. Speed badalne pe awaaz hat jaati hai.");
        section("FADE");
        slider("Fade in", 0f, 3f, 0f, dev.fadeIn, 1f, 1, " s", v -> dev.fadeIn = v);
        slider("Fade out", 0f, 3f, 0f, dev.fadeOut, 1f, 1, " s", v -> dev.fadeOut = v);
    }

    // ---------------------------------------------------------------- AUDIO (video)
    private void buildAudio() {
        chips(new String[]{"Awaaz ON", "Mute"}, dev.mute ? 1 : 0, i -> {
            dev.mute = i == 1;
            changed(true);
        });
        slider("Volume", 0f, 2f, 1f, dev.volume, 100f, 0, "%", v -> dev.volume = v);
        note("Preview me 100% tak sunai deta hai; export me 200% tak lagta hai. Fade in/out TRIM tab me hai aur awaaz pe bhi lagta hai.");
    }

    // ---------------------------------------------------------------- histogram for the curve view
    private void computeHistogram() {
        if (srcPreview != null) computeHistogramFrom(srcPreview);
    }

    private void computeHistogramFrom(Bitmap b) {
        final Bitmap src = b;
        final Develop d = dev.copy();
        worker.execute(() -> {
            int[] px = smallPixels(src, 160);
            Develop probe = new Develop();
            probe.input = d.input;
            probe.toneMap = d.toneMap;
            int[] h = new int[64];
            float[] c = new float[3];
            boolean ident = probe.isGlobalIdentity();
            for (int p : px) {
                c[0] = ((p >> 16) & 255) / 255f;
                c[1] = ((p >> 8) & 255) / 255f;
                c[2] = (p & 255) / 255f;
                if (!ident) probe.evalColor(c);
                float y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                h[Math.max(0, Math.min(63, (int) (y * 64f)))]++;
            }
            main.post(() -> histogram = h);
        });
    }

    // ======================================================================== export
    private void showExportDialog() {
        if (source == null) return;
        pausePlayer();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        final int[] a = {prefs.getInt(isVideo ? "vq" : "pq", isVideo ? 0 : 2), prefs.getInt(isVideo ? "vc" : "ps", 0),
                prefs.getInt("vb", 0)};
        if (isVideo) {
            addChoice(box, "Resolution", new String[]{"Source", "4K", "1080p", "720p"}, a, 0);
            addChoice(box, "Codec", new String[]{"HEVC (chhoti file)", "H.264 (sab jagah chale)"}, a, 1);
            addChoice(box, "Quality", new String[]{"Auto", "High", "Max"}, a, 2);
        } else {
            addChoice(box, "JPEG quality", new String[]{"80", "90", "95", "100"}, a, 0);
            addChoice(box, "Size", new String[]{"Full", "4096 px", "2048 px"}, a, 1);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(isVideo ? "Video export" : "Photo export")
                .setView(box)
                .setPositiveButton("EXPORT", (dd, w) -> {
                    if (isVideo) prefs.edit().putInt("vq", a[0]).putInt("vc", a[1]).putInt("vb", a[2]).apply();
                    else prefs.edit().putInt("pq", a[0]).putInt("ps", a[1]).apply();
                    export(a.clone());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addChoice(LinearLayout box, String title, String[] opts, int[] store, int idx) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xCCFFFFFF);
        t.setTextSize(13);
        t.setPadding(0, dp(10), 0, dp(4));
        box.addView(t);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        LinearLayout row = new LinearLayout(this);
        List<TextView> list = new ArrayList<>();
        for (int i = 0; i < opts.length; i++) {
            final int k = i;
            TextView c = chip(opts[i], null);
            c.setOnClickListener(v -> {
                store[idx] = k;
                for (int j = 0; j < list.size(); j++) setChip(list.get(j), j == k);
            });
            setChip(c, i == Math.min(store[idx], opts.length - 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, dp(8), 0);
            row.addView(c, lp);
            list.add(c);
        }
        if (store[idx] >= opts.length) store[idx] = 0;
        hs.addView(row);
        box.addView(hs);
    }

    private void export(int[] opt) {
        cancelExport = false;
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setPadding(dp(20), dp(10), dp(20), dp(10));
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(isVideo ? "Video export ho raha hai…" : "Photo export ho rahi hai…")
                .setView(bar)
                .setCancelable(false)
                .setNegativeButton("Cancel", (dd, w) -> cancelExport = true)
                .show();
        final Develop d = dev.copy();
        final boolean video = isVideo;
        final Uri src = source;
        final DngReader.Raw r = raw;
        final int rot = metaRot;
        worker.execute(() -> {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            Uri out = null;
            String note = null;
            try {
                Grade.Lut l = d.isGlobalIdentity() ? null : d.bake(33);
                if (video) {
                    out = insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            "PC_EDIT_" + stamp + ".mp4", "video/mp4");
                    VideoExport.Options o = new VideoExport.Options();
                    o.quality = opt[0];
                    o.codec = opt[1];
                    o.bitrate = opt[2];
                    try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(out, "rw")) {
                        note = VideoExport.run(this, src, pfd.getFileDescriptor(), d, l, o, new VideoExport.Progress() {
                            @Override
                            public void onProgress(float f) {
                                main.post(() -> bar.setProgress(Math.round(f * 1000)));
                            }

                            @Override
                            public boolean cancelled() {
                                return cancelExport;
                            }
                        });
                    }
                } else {
                    int maxLong = opt[1] == 1 ? 4096 : opt[1] == 2 ? 2048 : 6144;
                    Bitmap full;
                    if (r != null) {
                        main.post(() -> bar.setProgress(50));
                        full = developDngFull(r);
                    } else {
                        full = decodePhoto(src, maxLong);
                    }
                    if (cancelExport) throw new InterruptedException("cancelled");
                    main.post(() -> bar.setProgress(250));
                    Bitmap geo = PhotoExport.bakeGeometry(full, rot, d, true, maxLong);
                    if (geo != full) full.recycle();
                    Bitmap done = PhotoExport.render(geo, d, l, f -> main.post(() -> bar.setProgress(300 + Math.round(f * 600))));
                    geo.recycle();
                    if (cancelExport) throw new InterruptedException("cancelled");
                    out = insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            "PC_EDIT_" + stamp + ".jpg", "image/jpeg");
                    int q = opt[0] == 0 ? 80 : opt[0] == 1 ? 90 : opt[0] == 3 ? 100 : 95;
                    try (OutputStream os = getContentResolver().openOutputStream(out)) {
                        done.compress(Bitmap.CompressFormat.JPEG, q, os);
                    }
                    done.recycle();
                    copyExif(src, out, r != null);
                }
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(out, cv, null, null);
                final Uri fin = out;
                final String n2 = note;
                main.post(() -> {
                    safeDismiss(dlg);
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("✓ Save ho gaya")
                            .setMessage("Gallery → " + FOLDER + (n2 != null ? "\n\n" + n2 : ""))
                            .setPositiveButton("Dekho", (x, w) -> openResult(fin, video))
                            .setNeutralButton("Share", (x, w) -> shareResult(fin, video))
                            .setNegativeButton("OK", null)
                            .show();
                });
            } catch (Throwable e) {
                CrashLog.note("export", e);
                if (out != null) {
                    try {
                        getContentResolver().delete(out, null, null);
                    } catch (Exception ignored) {
                    }
                }
                final String msg = e instanceof InterruptedException ? "Export cancel hua" : "Export fail: " + e.getMessage();
                main.post(() -> {
                    safeDismiss(dlg);
                    toast(msg);
                });
            }
        });
    }

    /** Full-resolution RAW development (noise-aware denoise + demosaic) into PijushLog. */
    private Bitmap developDngFull(DngReader.Raw r) {
        RawPipeline.Params p = rawParams(r);
        int w = r.width & ~1, h = r.height & ~1;
        short[] data = r.data;
        float s = r.noiseS, o = r.noiseO;
        if (!(s > 0) || !(o > 0)) {
            float[] est = estimateNoise(r);
            if (est != null) {
                s = est[0];
                o = est[1];
            }
        }
        if (s > 0 && o > 0) {
            RawDenoise.Params dp = new RawDenoise.Params();
            dp.black = r.black;
            dp.white = r.white;
            dp.col = colLayout(r.cfa);
            dp.noiseS = s;
            dp.noiseO = o;
            dp.luma = 0.5f;
            dp.chroma = 0.9f;
            if (r.width != w) data = cropEven(r.data, r.width, w, h);
            data = RawDenoise.run(data, w, h, dp);
            p.width = w;
            p.height = h;
        }
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        RawPipeline.developLog(data, p, (y, argb, rows) -> bmp.setPixels(argb, 0, w, 0, y, w, rows));
        return bmp;
    }

    private static short[] cropEven(short[] d, int stride, int w, int h) {
        short[] o = new short[w * h];
        for (int y = 0; y < h; y++) System.arraycopy(d, y * stride, o, y * w, w);
        return o;
    }

    private static int[] colLayout(int cfa) {
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        return layouts[Math.max(0, Math.min(3, cfa))];
    }

    private static float[] estimateNoise(DngReader.Raw r) {
        int w = r.width & ~1, h = r.height & ~1, qw = w / 2, qh = h / 2;
        float range = r.white - (r.black[0] + r.black[1] + r.black[2] + r.black[3]) / 4f;
        float bsum = r.black[0] + r.black[1] + r.black[2] + r.black[3];
        float[] q = new float[qw * qh];
        for (int y = 0; y < qh; y++) {
            int r0 = y * 2 * r.width, r1 = r0 + r.width;
            for (int x = 0; x < qw; x++) {
                int i = x * 2;
                q[y * qw + x] = ((r.data[r0 + i] & 0xFFFF) + (r.data[r0 + i + 1] & 0xFFFF) + (r.data[r1 + i] & 0xFFFF)
                        + (r.data[r1 + i + 1] & 0xFFFF) - bsum) / (4f * range);
            }
        }
        float[] e = BurstMerger.estimateQuadNoise(q, qw, qh);
        return e == null ? null : new float[]{e[0] * 4f, e[1] * 4f};
    }

    private void copyExif(Uri src, Uri dst, boolean fromRaw) {
        try (InputStream in = getContentResolver().openInputStream(src);
             ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(dst, "rw")) {
            if (in == null || pfd == null) return;
            ExifInterface a = new ExifInterface(in);
            ExifInterface b = new ExifInterface(pfd.getFileDescriptor());
            String[] tags = {ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
                    ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
                    ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_GPS_LATITUDE,
                    ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF};
            for (String t : tags) {
                String v = a.getAttribute(t);
                if (v != null) b.setAttribute(t, v);
            }
            b.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
            b.setAttribute(ExifInterface.TAG_SOFTWARE, "PijushCam Editor");
            b.saveAttributes();
        } catch (Exception e) {
            CrashLog.note("exif copy" + (fromRaw ? " (raw)" : ""), e);
        }
    }

    private Uri insert(Uri collection, String name, String mime) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = getContentResolver().insert(collection, cv);
        if (u == null) throw new IllegalStateException("MediaStore insert fail");
        return u;
    }

    private void shareResult(Uri u, boolean video) {
        try {
            Intent s = new Intent(Intent.ACTION_SEND);
            s.setType(video ? "video/mp4" : "image/jpeg");
            s.putExtra(Intent.EXTRA_STREAM, u);
            s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(s, "Share"));
        } catch (Exception ignored) {
        }
    }

    private void openResult(Uri u, boolean video) {
        try {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(u, video ? "video/mp4" : "image/jpeg");
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(v);
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unused")
    private static void removeFromParent(View v) {
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }
}
