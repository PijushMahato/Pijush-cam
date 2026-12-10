package com.buildwithpijush.cam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Colour-grade any photo or video: look + strength + basic adjustments + grain + vignette. */
public class EditorActivity extends Activity {

    private static final int REQ_PICK = 11, REQ_CUBE = 12;
    private static final int ACCENT = 0xFFFF7A1A;
    private static final String FOLDER = "DCIM/PijushCam";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger previewGen = new AtomicInteger();

    private Uri source;
    private boolean isVideo;
    private Bitmap base;          // downscaled original for preview
    private final Grade grade = new Grade();
    private float grain = 0f, vignette = 0f, denoise = 0f, sharpen = 0f;

    private ImageView image;
    private TextView title;
    private LinearLayout lookRow;
    private final List<TextView> lookChips = new ArrayList<>();
    private final List<String> lookIds = new ArrayList<>();
    private TextView logChip;
    private volatile boolean cancelExport;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CrashLog.install(this);
        getWindow().setDecorFitsSystemWindows(false);
        buildUi();
        Intent in = getIntent();
        Uri u = in.getData();
        if (u == null && Intent.ACTION_SEND.equals(in.getAction())) {
            u = in.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        if (u != null) load(u);
        else pick();
    }

    @Override
    protected void onDestroy() {
        cancelExport = true;
        worker.execute(GpuPhoto::releaseCurrent); // GPU context lives on the worker thread
        worker.shutdown();
        super.onDestroy();
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            Toast.makeText(this, "File picker nahi khula", Toast.LENGTH_LONG).show();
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
                    main.post(() -> {
                        rebuildLookRow();
                        selectLook("cube:" + name);
                        toast("LUT import ho gaya: " + name);
                    });
                } catch (Exception e) {
                    main.post(() -> toast("LUT import fail: " + e.getMessage()));
                }
            });
        }
    }

    // ------------------------------------------------------------------ loading
    private void load(Uri u) {
        source = u;
        String type = getContentResolver().getType(u);
        String name = LutStore.displayName(this, u);
        isVideo = type != null ? type.startsWith("video/") : (name != null && name.toLowerCase(Locale.US).endsWith(".mp4"));
        title.setText((isVideo ? "VIDEO  " : "PHOTO  ") + (name != null ? name : ""));
        grade.logInput = name != null && name.contains("_LOG");
        logChip.setText(grade.logInput ? "SOURCE: PIJUSHLOG" : "SOURCE: NORMAL");
        setChip(logChip, grade.logInput);
        worker.execute(() -> {
            try {
                Bitmap bm;
                if (isVideo) {
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(this, u);
                        bm = mmr.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1280, 1280);
                        if (bm == null) bm = mmr.getFrameAtTime(0);
                    } finally {
                        mmr.release();
                    }
                } else {
                    bm = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), u), (dec, info, src) -> {
                        dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                        float s = Math.min(1f, 1280f / Math.max(w, h));
                        dec.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                    });
                }
                if (bm == null) throw new IllegalStateException("preview nahi bana");
                if (bm.getConfig() != Bitmap.Config.ARGB_8888) bm = bm.copy(Bitmap.Config.ARGB_8888, false);
                final Bitmap fb = bm;
                main.post(() -> {
                    base = fb;
                    refreshPreview();
                });
            } catch (Exception e) {
                CrashLog.note("editor load", e);
                main.post(() -> toast("File nahi khuli: " + e.getMessage()));
            }
        });
    }

    // ------------------------------------------------------------------ preview
    private void refreshPreview() {
        if (base == null) return;
        final int gen = previewGen.incrementAndGet();
        final GpuPhoto.Fx fx = currentFx();
        final Grade g = grade.copy();
        final Bitmap src = base;
        worker.execute(() -> {
            if (gen != previewGen.get()) return;
            fx.lut = lutFor(g);
            Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
            GpuPhoto.run(src, out, fx);
            if (gen != previewGen.get()) return;
            main.post(() -> image.setImageBitmap(out));
        });
    }

    /** Snapshot of the spatial settings (LUT is filled in on the worker). */
    private GpuPhoto.Fx currentFx() {
        GpuPhoto.Fx fx = new GpuPhoto.Fx();
        fx.denoise = denoise;
        fx.sharpen = sharpen;
        fx.grain = grain;
        fx.vignette = vignette;
        fx.seed = 7;
        return fx;
    }

    // LUT cache so dragging a slider that does not change the colours does not rebuild it
    private Grade lastGrade;
    private Grade.Lut lastLut;

    private Grade.Lut lutFor(Grade g) {
        if (g.isIdentity()) return null;
        if (lastGrade != null && sameGrade(lastGrade, g)) return lastLut;
        lastLut = g.build();
        lastGrade = g;
        return lastLut;
    }

    private static boolean sameGrade(Grade a, Grade b) {
        return a.lookId.equals(b.lookId) && a.strength == b.strength && a.exposure == b.exposure
                && a.contrast == b.contrast && a.temperature == b.temperature && a.tint == b.tint
                && a.saturation == b.saturation && a.logInput == b.logInput && a.custom == b.custom;
    }

    // ------------------------------------------------------------------ export
    private void export() {
        if (source == null) return;
        cancelExport = false;
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setPadding(dp(20), dp(10), dp(20), dp(10));
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(isVideo ? "Video export ho raha hai…" : "Photo export ho rahi hai…")
                .setView(bar)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> cancelExport = true)
                .show();
        final Grade g = grade.copy();
        final GpuPhoto.Fx fx = currentFx();
        worker.execute(() -> {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            Uri out = null;
            try {
                Grade.Lut lut = lutFor(g);
                fx.lut = lut;
                if (isVideo) {
                    out = insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            "PC_EDIT_" + stamp + ".mp4", "video/mp4");
                    try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(out, "rw")) {
                        VideoGrader.run(this, source, pfd.getFileDescriptor(), lut, fx.grain, fx.vignette,
                                fx.denoise, fx.sharpen, new VideoGrader.Progress() {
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
                    Bitmap full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), source),
                            (dec, info, src) -> {
                                dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                                // two full-size bitmaps must fit in memory: cap at ~28 MP
                                float s = Math.min(1f, 6144f / Math.max(w, h));
                                if (s < 1f) dec.setTargetSize(Math.round(w * s), Math.round(h * s));
                            });
                    if (full.getConfig() != Bitmap.Config.ARGB_8888) full = full.copy(Bitmap.Config.ARGB_8888, false);
                    main.post(() -> bar.setProgress(300));
                    if (cancelExport) throw new InterruptedException("cancelled");
                    Bitmap done = Bitmap.createBitmap(full.getWidth(), full.getHeight(), Bitmap.Config.ARGB_8888);
                    GpuPhoto.run(full, done, fx);
                    full.recycle();
                    main.post(() -> bar.setProgress(900));
                    out = insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            "PC_EDIT_" + stamp + ".jpg", "image/jpeg");
                    try (OutputStream os = getContentResolver().openOutputStream(out)) {
                        done.compress(Bitmap.CompressFormat.JPEG, 95, os);
                    }
                    done.recycle();
                }
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(out, cv, null, null);
                final Uri done = out;
                main.post(() -> {
                    dlg.dismiss();
                    toast("✓ Saved → " + FOLDER);
                    openResult(done);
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
                    dlg.dismiss();
                    toast(msg);
                });
            }
        });
    }

    private void openResult(Uri u) {
        try {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(u, isVideo ? "video/mp4" : "image/jpeg");
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(v);
        } catch (Exception ignored) {
        }
    }

    private void saveCube() {
        final Grade g = grade.copy();
        worker.execute(() -> {
            try {
                String name = "PijushCam Edit " + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".cube";
                LutStore.saveCube(this, name, g.build().toCube("PijushCam custom grade"));
                main.post(() -> toast("✓ " + name + " → " + LutStore.EXPORT_FOLDER));
            } catch (Exception e) {
                main.post(() -> toast("Save fail: " + e.getMessage()));
            }
        });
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

    // ------------------------------------------------------------------ UI
    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private TextView chip(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(0xFF222222);
        g.setStroke(dp(1), 0x55FFFFFF);
        t.setBackground(g);
        t.setOnClickListener(l);
        return t;
    }

    private void setChip(TextView t, boolean on) {
        GradientDrawable g = (GradientDrawable) t.getBackground();
        g.setColor(on ? ACCENT : 0xFF222222);
        g.setStroke(dp(1), on ? ACCENT : 0x55FFFFFF);
        t.setTextColor(on ? Color.BLACK : Color.WHITE);
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        return lp;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0B0B0B);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(13);
        title.setSingleLine(true);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        top.addView(chip("OPEN", v -> pick()), chipLp());
        TextView exp = chip("EXPORT", v -> export());
        setChip(exp, true);
        top.addView(exp, chipLp());
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout imgBox = new FrameLayout(this);
        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imgBox.addView(image, new FrameLayout.LayoutParams(-1, -1));
        TextView hint = new TextView(this);
        hint.setText("Dabaa ke rakho = original");
        hint.setTextColor(0x99FFFFFF);
        hint.setTextSize(11);
        imgBox.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        image.setOnTouchListener((v, e) -> {
            if (base == null) return false;
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                image.setTag(image.getDrawable());
                image.setImageBitmap(base);
            } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                refreshPreview();
            }
            return true;
        });
        root.addView(imgBox, new LinearLayout.LayoutParams(-1, 0, 1.15f));

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        lookRow = new LinearLayout(this);
        lookRow.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(lookRow);
        root.addView(hs, new LinearLayout.LayoutParams(-1, -2));
        rebuildLookRow();

        ScrollView sv = new ScrollView(this);
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12), dp(4), dp(12), dp(12));
        sv.addView(controls);

        LinearLayout toggles = new LinearLayout(this);
        toggles.setOrientation(LinearLayout.HORIZONTAL);
        logChip = chip("SOURCE: NORMAL", v -> {
            grade.logInput = !grade.logInput;
            logChip.setText(grade.logInput ? "SOURCE: PIJUSHLOG" : "SOURCE: NORMAL");
            setChip(logChip, grade.logInput);
            refreshPreview();
        });
        toggles.addView(logChip, chipLp());
        toggles.addView(chip("IMPORT .CUBE", v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_CUBE);
        }), chipLp());
        toggles.addView(chip("SAVE AS .CUBE", v -> saveCube()), chipLp());
        HorizontalScrollView ts = new HorizontalScrollView(this);
        ts.setHorizontalScrollBarEnabled(false);
        ts.addView(toggles);
        controls.addView(ts);

        addSlider(controls, "Look strength", 0, 100, 100, v -> grade.strength = v / 100f);
        addSlider(controls, "Exposure", -200, 200, 0, v -> grade.exposure = v / 100f);
        addSlider(controls, "Contrast", -100, 100, 0, v -> grade.contrast = v / 100f);
        addSlider(controls, "Temperature", -100, 100, 0, v -> grade.temperature = v / 100f);
        addSlider(controls, "Tint", -100, 100, 0, v -> grade.tint = v / 100f);
        addSlider(controls, "Saturation", -100, 100, 0, v -> grade.saturation = v / 100f);
        addSlider(controls, "Denoise", 0, 100, 0, v -> denoise = v / 100f);
        addSlider(controls, "Sharpen / Soften", -100, 100, 0, v -> sharpen = v / 100f);
        addSlider(controls, "Film grain", 0, 100, 0, v -> grain = v / 100f);
        addSlider(controls, "Vignette", 0, 100, 0, v -> vignette = v / 100f);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(dp(6), i.top + dp(4), dp(6), i.bottom);
            return ins;
        });
    }

    interface IntSetter {
        void set(int v);
    }

    private void addSlider(LinearLayout parent, String name, int min, int max, int def, IntSetter setter) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = new TextView(this);
        label.setTextColor(Color.WHITE);
        label.setTextSize(12);
        row.addView(label, new LinearLayout.LayoutParams(dp(118), -2));
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(def - min);
        label.setText(name + "  " + def);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                int v = p + min;
                label.setText(name + "  " + v);
                setter.set(v);
                if (user) refreshPreview();
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                refreshPreview();
            }
        });
        row.addView(sb, new LinearLayout.LayoutParams(0, dp(40), 1f));
        // tap the label to reset
        label.setOnClickListener(v -> {
            sb.setProgress(def - min);
            setter.set(def);
            label.setText(name + "  " + def);
            refreshPreview();
        });
        parent.addView(row);
    }

    private void rebuildLookRow() {
        lookRow.removeAllViews();
        lookChips.clear();
        lookIds.clear();
        for (Grade.Look l : Grade.LOOKS) addLookChip(l.id, l.name);
        for (String n : LutStore.list(this)) addLookChip("cube:" + n, "▣ " + n);
        highlightLook();
    }

    private void addLookChip(String id, String name) {
        TextView t = chip(name, v -> selectLook(id));
        lookRow.addView(t, chipLp());
        lookChips.add(t);
        lookIds.add(id);
    }

    private void selectLook(String id) {
        if (id.startsWith("cube:")) {
            try {
                grade.custom = LutStore.load(this, id.substring(5));
            } catch (Exception e) {
                toast("LUT load fail: " + e.getMessage());
                return;
            }
        } else {
            grade.custom = null;
        }
        grade.lookId = id;
        highlightLook();
        refreshPreview();
    }

    private void highlightLook() {
        for (int i = 0; i < lookChips.size(); i++) setChip(lookChips.get(i), lookIds.get(i).equals(grade.lookId));
    }
}
