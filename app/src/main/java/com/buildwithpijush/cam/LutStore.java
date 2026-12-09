package com.buildwithpijush.cam;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Imported .cube LUTs (kept in app storage) and exporting our looks as .cube files. */
final class LutStore {

    static final String EXPORT_FOLDER = "Download/PijushCam LUTs";

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "luts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** Names (without .cube) of imported LUTs. */
    static List<String> list(Context c) {
        List<String> out = new ArrayList<>();
        File[] fs = dir(c).listFiles();
        if (fs == null) return out;
        Arrays.sort(fs);
        for (File f : fs) {
            String n = f.getName();
            if (n.toLowerCase(Locale.US).endsWith(".cube")) out.add(n.substring(0, n.length() - 5));
        }
        return out;
    }

    static Grade.Lut load(Context c, String name) throws IOException {
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(new File(dir(c), name + ".cube")),
                StandardCharsets.UTF_8)) {
            return Grade.Lut.parseCube(r);
        }
    }

    /** Copies a .cube from the picker into app storage after checking it parses. Returns its name. */
    static String importUri(Context c, Uri uri) throws IOException {
        byte[] data;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("file nahi khuli");
            data = readAll(in, 64 * 1024 * 1024);
        }
        String text = new String(data, StandardCharsets.UTF_8);
        Grade.Lut.parseCube(new StringReader(text)); // validates
        String name = displayName(c, uri);
        if (name == null) name = "LUT";
        if (name.toLowerCase(Locale.US).endsWith(".cube")) name = name.substring(0, name.length() - 5);
        name = name.replaceAll("[^A-Za-z0-9 _.-]", "_").trim();
        if (name.isEmpty()) name = "LUT";
        File f = new File(dir(c), name + ".cube");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(data);
        }
        return name;
    }

    static boolean delete(Context c, String name) {
        return new File(dir(c), name + ".cube").delete();
    }

    /** Saves every built-in look (plus the PijushLog conversion) as .cube files in Downloads. */
    static int exportAll(Context c) throws IOException {
        int n = 0;
        for (Grade.Look look : Grade.LOOKS) {
            if (look.id.equals("natural")) continue;
            Grade g = new Grade();
            g.lookId = look.id;
            saveCube(c, "PijushCam " + look.name + ".cube", g.build().toCube("PijushCam " + look.name));
            Grade lg = g.copy();
            lg.logInput = true;
            saveCube(c, "PijushCam " + look.name + " (from PijushLog).cube",
                    lg.build().toCube("PijushCam " + look.name + " from PijushLog"));
            n += 2;
        }
        Grade conv = new Grade();
        conv.logInput = true;
        saveCube(c, "PijushLog to Normal.cube", conv.build().toCube("PijushLog to Normal"));
        return n + 1;
    }

    static Uri saveCube(Context c, String fileName, String content) throws IOException {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName.replaceAll("[^A-Za-z0-9 ._()-]", "_"));
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_FOLDER);
        Uri u = c.getContentResolver().insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
        if (u == null) throw new IOException("Downloads me save nahi hua");
        try (OutputStream o = c.getContentResolver().openOutputStream(u)) {
            if (o == null) throw new IOException("write fail");
            o.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return u;
    }

    static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {
        }
        return null;
    }

    static byte[] readAll(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) {
            bo.write(buf, 0, r);
            if (bo.size() > max) throw new IOException("file bahut badi hai");
        }
        return bo.toByteArray();
    }
}
