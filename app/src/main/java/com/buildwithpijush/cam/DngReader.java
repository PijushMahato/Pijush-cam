package com.buildwithpijush.cam;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads uncompressed Bayer DNG files (what Android's DngCreator writes, and many other apps):
 * raw data, CFA layout, black/white levels, white balance, colour matrices, orientation,
 * lens-shading gain maps and the noise profile. Pure Java.
 */
public final class DngReader {

    /** A decoded DNG, ready for {@link RawPipeline}. */
    public static final class Raw {
        public int width, height;
        public short[] data;                 // row-major, width*height
        public int cfa;                      // 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR
        public float[] black = new float[4]; // per 2x2 position
        public float white = 1023;
        public float[] neutral = {1, 1, 1};  // AsShotNeutral
        public float[] ccm = {1, 0, 0, 0, 1, 0, 0, 0, 1}; // white-balanced camera RGB -> linear sRGB
        public int orientation = 1;          // TIFF orientation
        public float[] shading;              // rows*cols*4 (R, Ge, Go, B) or null
        public int shadingRows, shadingCols;
        public float noiseS = -1, noiseO = -1;
        public String make = "", model = "";

        /** White-balance gains per channel R, Ge, Go, B (green = 1). */
        public float[] wbGains() {
            float g = neutral[1] > 0 ? neutral[1] : 1;
            float r = neutral[0] > 0 ? g / neutral[0] : 1, b = neutral[2] > 0 ? g / neutral[2] : 1;
            return new float[]{r, 1, 1, b};
        }

        /** Rotation in clockwise degrees needed to display it upright. */
        public int rotation() {
            switch (orientation) {
                case 3:
                    return 180;
                case 6:
                    return 90;
                case 8:
                    return 270;
                default:
                    return 0;
            }
        }
    }

    private final byte[] b;
    private boolean little;

    private DngReader(byte[] b) {
        this.b = b;
    }

    public static Raw read(byte[] file) throws IOException {
        return new DngReader(file).parse();
    }

    // ---------------------------------------------------------------- TIFF structure
    private static final class Entry {
        int tag, type, count;
        int valueOffset; // where the value bytes start
    }

    private final List<Map<Integer, Entry>> ifds = new ArrayList<>();

    private Raw parse() throws IOException {
        if (b.length < 16) throw new IOException("file bahut chhoti hai");
        if (b[0] == 'I' && b[1] == 'I') little = true;
        else if (b[0] == 'M' && b[1] == 'M') little = false;
        else throw new IOException("DNG/TIFF nahi hai");
        if (u16(2) != 42) throw new IOException("TIFF magic galat");
        long off = u32(4);
        int guard = 0;
        while (off != 0 && off < b.length && guard++ < 32) {
            off = readIfd((int) off, 0);
        }
        if (ifds.isEmpty()) throw new IOException("TIFF IFD nahi mila");
        Map<Integer, Entry> main = ifds.get(0);

        // raw image IFD: full resolution CFA
        Map<Integer, Entry> rawIfd = null;
        for (Map<Integer, Entry> ifd : ifds) {
            long sub = ifd.containsKey(254) ? (long) num(ifd.get(254), 0) : 0;
            long photo = ifd.containsKey(262) ? (long) num(ifd.get(262), 0) : -1;
            if (sub == 0 && photo == 32803) {
                rawIfd = ifd;
                break;
            }
        }
        if (rawIfd == null) throw new IOException("is DNG me Bayer RAW nahi mila");
        if (rawIfd.containsKey(259) && num(rawIfd.get(259), 0) != 1) {
            throw new IOException("compressed DNG abhi supported nahi (sirf uncompressed)");
        }
        Raw r = new Raw();
        r.width = (int) num(req(rawIfd, 256), 0);
        r.height = (int) num(req(rawIfd, 257), 0);
        int bits = rawIfd.containsKey(258) ? (int) num(rawIfd.get(258), 0) : 16;
        int spp = rawIfd.containsKey(277) ? (int) num(rawIfd.get(277), 0) : 1;
        if (spp != 1) throw new IOException("CFA DNG me 1 sample/pixel chahiye");
        if (bits != 16 && bits != 8) throw new IOException(bits + "-bit packed DNG supported nahi");
        if ((long) r.width * r.height > 200_000_000L || r.width < 8 || r.height < 8) throw new IOException("size galat");
        r.data = readPixels(rawIfd, r.width, r.height, bits);

        // CFA
        int[] pat = {0, 1, 1, 2};
        Entry cfaE = find(rawIfd, main, 33422);
        Entry dimE = find(rawIfd, main, 33421);
        if (cfaE != null) {
            int dw = 2, dh = 2;
            if (dimE != null && dimE.count >= 2) {
                dh = (int) num(dimE, 0);
                dw = (int) num(dimE, 1);
            }
            if (dw != 2 || dh != 2 || cfaE.count < 4) throw new IOException("sirf 2x2 Bayer CFA supported");
            for (int i = 0; i < 4; i++) pat[i] = (int) num(cfaE, i);
        }
        r.cfa = cfaIndex(pat);
        if (r.cfa < 0) throw new IOException("CFA pattern supported nahi");

        // levels
        Entry bl = find(rawIfd, main, 50714);
        if (bl != null) {
            Entry bld = find(rawIfd, main, 50713);
            int rh = 1, rw = 1;
            if (bld != null && bld.count >= 2) {
                rh = (int) num(bld, 0);
                rw = (int) num(bld, 1);
            }
            for (int y = 0; y < 2; y++) {
                for (int x = 0; x < 2; x++) {
                    int i = rh > 0 && rw > 0 ? ((y % rh) * rw + (x % rw)) : 0;
                    r.black[y * 2 + x] = (float) num(bl, Math.min(i, bl.count - 1));
                }
            }
        }
        Entry wl = find(rawIfd, main, 50717);
        r.white = wl != null ? (float) num(wl, 0) : (bits == 16 ? 65535 : 255);

        // colour
        Entry an = find(main, rawIfd, 50728);
        if (an != null && an.count >= 3) for (int i = 0; i < 3; i++) r.neutral[i] = (float) num(an, i);
        r.ccm = colourMatrix(main, rawIfd, r.neutral);
        Entry ori = find(main, rawIfd, 274);
        if (ori != null) r.orientation = (int) num(ori, 0);
        Entry np = find(rawIfd, main, 51041);
        if (np != null && np.count >= 2) {
            double s = 0, o = 0;
            int pairs = np.count / 2;
            for (int i = 0; i < pairs; i++) {
                s += num(np, i * 2);
                o += num(np, i * 2 + 1);
            }
            r.noiseS = (float) (s / pairs);
            r.noiseO = (float) (o / pairs);
        }
        Entry mk = find(main, rawIfd, 271), md = find(main, rawIfd, 272);
        if (mk != null) r.make = ascii(mk);
        if (md != null) r.model = ascii(md);
        Entry ops = find(rawIfd, main, 51009);
        if (ops != null) {
            try {
                gainMaps(ops, r);
            } catch (RuntimeException ignored) {
                r.shading = null;   // shading is optional; a strange opcode list must not stop the photo
            }
        }
        return r;
    }

    private long readIfd(int off, int depth) throws IOException {
        if (off + 2 > b.length) throw new IOException("IFD offset galat");
        int n = u16(off);
        if (n <= 0 || n > 4000 || off + 2 + n * 12 + 4 > b.length) throw new IOException("IFD toota hua");
        Map<Integer, Entry> map = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int p = off + 2 + i * 12;
            Entry e = new Entry();
            e.tag = u16(p);
            e.type = u16(p + 2);
            e.count = (int) Math.min(Integer.MAX_VALUE, u32(p + 4));
            long size = (long) typeSize(e.type) * e.count;
            e.valueOffset = size <= 4 ? p + 8 : (int) u32(p + 8);
            if (size > 4 && (e.valueOffset < 0 || e.valueOffset + size > b.length)) continue; // broken entry
            map.put(e.tag, e);
        }
        ifds.add(map);
        Entry subs = map.get(330);
        if (subs != null && depth < 3) {
            for (int i = 0; i < subs.count && i < 16; i++) {
                long so = (long) num(subs, i);
                if (so > 0 && so < b.length) readIfd((int) so, depth + 1);
            }
        }
        Entry exif = map.get(34665);
        if (exif != null && depth < 3) {
            long eo = (long) num(exif, 0);
            if (eo > 0 && eo < b.length) {
                try {
                    readIfd((int) eo, depth + 1);
                } catch (IOException ignored) {
                }
            }
        }
        return u32(off + 2 + n * 12);
    }

    private short[] readPixels(Map<Integer, Entry> ifd, int w, int h, int bits) throws IOException {
        short[] out = new short[w * h];
        int bps = bits / 8;
        if (ifd.containsKey(273)) {
            Entry offs = ifd.get(273), cnts = ifd.get(279);
            int rows = ifd.containsKey(278) ? (int) Math.min(h, num(ifd.get(278), 0)) : h;
            if (rows <= 0) rows = h;
            int y = 0;
            for (int s = 0; s < offs.count && y < h; s++) {
                long o = (long) num(offs, s);
                long need = (long) Math.min(rows, h - y) * w * bps;
                if (cnts != null && num(cnts, s) < need) throw new IOException("strip chhoti hai");
                if (o < 0 || o + need > b.length) throw new IOException("strip file ke bahar");
                int p = (int) o;
                for (int yy = 0; yy < rows && y < h; yy++, y++) {
                    int row = y * w;
                    for (int x = 0; x < w; x++) {
                        out[row + x] = (short) (bps == 2 ? u16(p) : (b[p] & 255));
                        p += bps;
                    }
                }
            }
            if (y < h) throw new IOException("RAW data adhoora hai");
        } else if (ifd.containsKey(324)) {
            int tw = (int) num(req(ifd, 322), 0), th = (int) num(req(ifd, 323), 0);
            Entry offs = ifd.get(324);
            int across = (w + tw - 1) / tw;
            for (int t = 0; t < offs.count; t++) {
                long o = (long) num(offs, t);
                int tx = (t % across) * tw, ty = (t / across) * th;
                if (o < 0 || o + (long) tw * th * bps > b.length) throw new IOException("tile file ke bahar");
                int p = (int) o;
                for (int yy = 0; yy < th; yy++) {
                    for (int xx = 0; xx < tw; xx++) {
                        int x = tx + xx, y = ty + yy;
                        if (x < w && y < h) out[y * w + x] = (short) (bps == 2 ? u16(p) : (b[p] & 255));
                        p += bps;
                    }
                }
            }
        } else {
            throw new IOException("RAW data ka pata nahi");
        }
        return out;
    }

    // ---------------------------------------------------------------- colour
    /** Camera (white-balanced) -> linear sRGB, following the DNG spec (forward matrix preferred). */
    private float[] colourMatrix(Map<Integer, Entry> a, Map<Integer, Entry> bIfd, float[] neutral) {
        double[] cm1 = mat(find(a, bIfd, 50721)), cm2 = mat(find(a, bIfd, 50722));
        double[] fm1 = mat(find(a, bIfd, 50964)), fm2 = mat(find(a, bIfd, 50965));
        Entry i1 = find(a, bIfd, 50778), i2 = find(a, bIfd, 50779);
        double t1 = illuminantTemp(i1 != null ? (int) num(i1, 0) : 21);
        double t2 = illuminantTemp(i2 != null ? (int) num(i2, 0) : 21);
        double[] xyzToSrgb = Develop.inv3(Develop.rgbToXyz(new double[]{0.64, 0.33, 0.30, 0.60, 0.15, 0.06}));
        double[] n = {Math.max(1e-6, neutral[0]), Math.max(1e-6, neutral[1]), Math.max(1e-6, neutral[2])};
        // scene colour temperature from the neutral (iterate as the DNG spec describes)
        double g = 0.5;
        if (cm1 != null) {
            double cct = 5000;
            for (int it = 0; it < 8; it++) {
                g = weight(cct, t1, t2, cm2 != null);
                double[] cm = cm2 != null ? lerp(cm1, cm2, g) : cm1;
                double[] xyz = apply(Develop.inv3(cm), n);
                double sum = xyz[0] + xyz[1] + xyz[2];
                if (sum <= 0) break;
                double x = xyz[0] / sum, y = xyz[1] / sum;
                double nn = (x - 0.3320) / (0.1858 - y);
                double next = 449 * nn * nn * nn + 3525 * nn * nn + 6823.3 * nn + 5520.33;
                if (!(next > 1500 && next < 30000)) break;
                cct = next;
            }
            g = weight(cct, t1, t2, cm2 != null);
        }
        double[] m;
        if (fm1 != null) {
            double[] fm = fm2 != null ? lerp(fm1, fm2, g) : fm1;
            // forward matrices go to XYZ D50: adapt to D65 for sRGB
            m = Develop.mul3d(xyzToSrgb, Develop.mul3d(bradford(0.3457, 0.3585, Develop.WX, Develop.WY), fm));
        } else if (cm1 != null) {
            double[] cm = cm2 != null ? lerp(cm1, cm2, g) : cm1;
            double[] camToXyz = Develop.mul3d(Develop.inv3(cm), new double[]{n[0], 0, 0, 0, n[1], 0, 0, 0, n[2]});
            double[] wxyz = apply(camToXyz, new double[]{1, 1, 1});
            double s = wxyz[0] + wxyz[1] + wxyz[2];
            m = Develop.mul3d(xyzToSrgb, Develop.mul3d(bradford(wxyz[0] / s, wxyz[1] / s, Develop.WX, Develop.WY), camToXyz));
        } else {
            return new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        // white must stay white
        float[] f = new float[9];
        for (int r = 0; r < 3; r++) {
            double sum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2];
            for (int c = 0; c < 3; c++) f[r * 3 + c] = (float) (sum != 0 ? m[r * 3 + c] / sum : (r == c ? 1 : 0));
        }
        return f;
    }

    private static double weight(double cct, double t1, double t2, boolean two) {
        if (!two || t1 == t2) return 1;
        double lo = Math.min(t1, t2), hi = Math.max(t1, t2);
        double c = Math.max(lo, Math.min(hi, cct));
        double w = (1 / c - 1 / hi) / (1 / lo - 1 / hi);  // weight of the lower-temperature matrix
        return t1 <= t2 ? w : 1 - w;
    }

    private static double illuminantTemp(int code) {
        switch (code) {
            case 17: return 2856;
            case 3: case 24: return 3200;
            case 15: return 3450;
            case 2: case 14: return 4150;
            case 18: return 4874;
            case 23: case 13: return 5003;
            case 20: return 5503;
            case 19: return 6774;
            case 22: return 7504;
            case 11: return 7500;
            case 1: case 4: case 9: return 5500;
            case 12: return 6430;
            default: return 6504;  // 21 D65, 10 cloudy
        }
    }

    private static double[] bradford(double sx, double sy, double dx, double dy) {
        double[] B = {0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296};
        double[] s = apply(B, new double[]{sx / sy, 1, (1 - sx - sy) / sy});
        double[] d = apply(B, new double[]{dx / dy, 1, (1 - dx - dy) / dy});
        double[] diag = {d[0] / s[0], 0, 0, 0, d[1] / s[1], 0, 0, 0, d[2] / s[2]};
        return Develop.mul3d(Develop.inv3(B), Develop.mul3d(diag, B));
    }

    private static double[] apply(double[] m, double[] v) {
        return new double[]{m[0] * v[0] + m[1] * v[1] + m[2] * v[2], m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
    }

    private static double[] lerp(double[] a, double[] c, double g) {
        double[] o = new double[9];
        for (int i = 0; i < 9; i++) o[i] = a[i] * g + c[i] * (1 - g);
        return o;
    }

    private double[] mat(Entry e) {
        if (e == null || e.count < 9) return null;
        double[] m = new double[9];
        for (int i = 0; i < 9; i++) m[i] = num(e, i);
        return m;
    }

    // ---------------------------------------------------------------- lens shading (OpcodeList2 GainMap)
    private void gainMaps(Entry e, Raw r) {
        int p = e.valueOffset, end = p + e.count;
        int count = be32(p);
        p += 4;
        int rows = -1, cols = -1;
        float[] sh = null;
        int[] chanOf = chanLayout(r.cfa);
        for (int k = 0; k < count && p + 16 <= end; k++) {
            int id = be32(p), bytes = be32(p + 12);
            int q = p + 16;
            p = q + bytes;
            if (id != 9 || p > end) continue; // 9 = GainMap
            int top = be32(q), left = be32(q + 4);
            int planes = be32(q + 20);
            int rowPitch = be32(q + 24), colPitch = be32(q + 28);
            int pv = be32(q + 32), ph = be32(q + 36);
            int mapPlanes = be32(q + 72);
            if (pv < 2 || ph < 2 || pv * ph > 1 << 20 || planes < 1 || mapPlanes < 1) continue;
            if (rowPitch != 2 || colPitch != 2) continue;
            if (sh == null) {
                rows = pv;
                cols = ph;
                sh = new float[rows * cols * 4];
                java.util.Arrays.fill(sh, 1f);
            } else if (pv != rows || ph != cols) {
                continue;
            }
            int chan = chanOf[(top & 1) * 2 + (left & 1)];
            int g = q + 76;
            for (int i = 0; i < pv * ph; i++) sh[i * 4 + chan] = Float.intBitsToFloat(be32(g + i * mapPlanes * 4));
        }
        if (sh != null) {
            r.shading = sh;
            r.shadingRows = rows;
            r.shadingCols = cols;
        }
    }

    /** WB/shading channel (0 R, 1 Ge, 2 Go, 3 B) of each 2x2 position, like RawPipeline. */
    static int[] chanLayout(int cfa) {
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        int[] lay = layouts[Math.max(0, Math.min(3, cfa))];
        int[] chan = new int[4];
        for (int i = 0; i < 4; i++) chan[i] = lay[i] == 0 ? 0 : lay[i] == 2 ? 3 : (i / 2 == 0 ? 1 : 2);
        return chan;
    }

    static int cfaIndex(int[] p) {
        int[][] layouts = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
        for (int i = 0; i < 4; i++) {
            if (layouts[i][0] == p[0] && layouts[i][1] == p[1] && layouts[i][2] == p[2] && layouts[i][3] == p[3]) return i;
        }
        return -1;
    }

    // ---------------------------------------------------------------- low level
    private Entry find(Map<Integer, Entry> a, Map<Integer, Entry> c, int tag) {
        Entry e = a.get(tag);
        if (e == null && c != null) e = c.get(tag);
        if (e == null) {
            for (Map<Integer, Entry> m : ifds) {
                e = m.get(tag);
                if (e != null) break;
            }
        }
        return e;
    }

    private static Entry req(Map<Integer, Entry> m, int tag) throws IOException {
        Entry e = m.get(tag);
        if (e == null) throw new IOException("DNG tag " + tag + " missing");
        return e;
    }

    private static int typeSize(int t) {
        switch (t) {
            case 3: case 8: return 2;
            case 4: case 9: case 11: case 13: return 4;
            case 5: case 10: case 12: return 8;
            default: return 1;
        }
    }

    /** i-th value of an entry as a number (rationals divided out). */
    private double num(Entry e, int i) {
        int p = e.valueOffset + i * typeSize(e.type);
        switch (e.type) {
            case 1: case 7: return b[p] & 255;
            case 6: return b[p];
            case 3: return u16(p);
            case 8: return (short) u16(p);
            case 4: case 13: return u32(p);
            case 9: return (int) u32(p);
            case 5: {
                long n = u32(p), d = u32(p + 4);
                return d == 0 ? 0 : (double) n / d;
            }
            case 10: {
                int n = (int) u32(p), d = (int) u32(p + 4);
                return d == 0 ? 0 : (double) n / d;
            }
            case 11: return Float.intBitsToFloat((int) u32(p));
            case 12: {
                long hi = u32(little ? p + 4 : p), lo = u32(little ? p : p + 4);
                return Double.longBitsToDouble((hi << 32) | lo);
            }
            default: return 0;
        }
    }

    private String ascii(Entry e) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < e.count; i++) {
            int c = b[e.valueOffset + i] & 255;
            if (c == 0) break;
            s.append((char) c);
        }
        return s.toString().trim();
    }

    private int u16(int p) {
        return little ? (b[p] & 255) | ((b[p + 1] & 255) << 8) : ((b[p] & 255) << 8) | (b[p + 1] & 255);
    }

    private long u32(int p) {
        long v = little
                ? (b[p] & 255) | ((b[p + 1] & 255) << 8) | ((b[p + 2] & 255) << 16) | ((long) (b[p + 3] & 255) << 24)
                : ((long) (b[p] & 255) << 24) | ((b[p + 1] & 255) << 16) | ((b[p + 2] & 255) << 8) | (b[p + 3] & 255);
        return v & 0xFFFFFFFFL;
    }

    /** Opcode lists are always big-endian. */
    private int be32(int p) {
        return ((b[p] & 255) << 24) | ((b[p + 1] & 255) << 16) | ((b[p + 2] & 255) << 8) | (b[p + 3] & 255);
    }
}
