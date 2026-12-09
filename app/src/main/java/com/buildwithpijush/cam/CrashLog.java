package com.buildwithpijush.cam;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Saves crashes to a file (shown on next launch) and keeps the last few errors for the INFO screen. */
final class CrashLog {

    private static final ArrayDeque<String> recent = new ArrayDeque<>();
    private static File file;

    static void install(Context c) {
        file = new File(c.getFilesDir(), "crash.txt");
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String txt = "PijushCam crash " + stamp() + "\n" + Build.MANUFACTURER + " " + Build.MODEL
                        + " Android " + Build.VERSION.RELEASE + "\nthread: " + t.getName() + "\n\n" + sw
                        + "\nRecent:\n" + recentText();
                try (FileOutputStream o = new FileOutputStream(file)) {
                    o.write(txt.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    /** Returns the saved crash report (and deletes it), or null. */
    static String takeCrash() {
        try {
            if (file == null || !file.exists()) return null;
            String s = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            file.delete();
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    static synchronized void note(String msg) {
        Log.w("PijushCam", msg);
        recent.addLast(stamp() + "  " + msg);
        while (recent.size() > 25) recent.removeFirst();
    }

    static void note(String where, Throwable e) {
        note(where + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    static synchronized String recentText() {
        StringBuilder sb = new StringBuilder();
        for (String s : recent) sb.append(s).append('\n');
        return sb.length() == 0 ? "(none)\n" : sb.toString();
    }

    private static String stamp() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }
}
