package com.buildwithpijush.cam;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Video export: decode -> GPU develop (geometry, grade, local tone, detail, grain, fades) ->
 * encode, with trim, speed (frames dropped or stretched), and audio copied or re-encoded with
 * volume and fades. Runs on the calling background thread.
 */
final class VideoExport {

    static final class Options {
        int quality = 0;  // 0 source, 1 4K, 2 1080p, 3 720p
        int codec = 0;    // 0 HEVC (falls back to H.264), 1 H.264
        int bitrate = 0;  // 0 auto, 1 high, 2 max
    }

    interface Progress {
        void onProgress(float f);

        boolean cancelled();
    }

    private static final long TIMEOUT_US = 10_000;

    private VideoExport() {
    }

    /** Returns a short note for the user (e.g. why audio was dropped) or null. */
    static String run(Context ctx, Uri in, FileDescriptor out, Develop d, Grade.Lut lut, Options o, Progress pr) throws Exception {
        MediaExtractor vx = new MediaExtractor();
        MediaCodec dec = null, enc = null;
        MediaMuxer mux = null;
        EglCore egl = null;
        EGLSurface es = null;
        DevelopRenderer ren = null;
        SurfaceTexture st = null;
        Surface decOut = null, encIn = null;
        HandlerThread ht = new HandlerThread("vx-frames");
        ht.start();
        boolean muxStarted = false;
        String note = null;
        try {
            vx.setDataSource(ctx, in, null);
            int vTrack = -1, aTrack = -1;
            MediaFormat vf = null, af = null;
            for (int i = 0; i < vx.getTrackCount(); i++) {
                MediaFormat f = vx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (vTrack < 0 && mime.startsWith("video/")) {
                    vTrack = i;
                    vf = f;
                } else if (aTrack < 0 && mime.startsWith("audio/")) {
                    aTrack = i;
                    af = f;
                }
            }
            if (vTrack < 0) throw new IllegalArgumentException("video track nahi mila");
            int cw = vf.getInteger(MediaFormat.KEY_WIDTH), ch = vf.getInteger(MediaFormat.KEY_HEIGHT);
            int fps = vf.containsKey(MediaFormat.KEY_FRAME_RATE) ? Math.max(1, vf.getInteger(MediaFormat.KEY_FRAME_RATE)) : 30;
            long durUs = vf.containsKey(MediaFormat.KEY_DURATION) ? vf.getLong(MediaFormat.KEY_DURATION) : 0;
            int metaRot = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : -1;
            if (metaRot < 0 || durUs <= 0) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(ctx, in);
                    if (metaRot < 0) {
                        String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                        metaRot = r != null ? Integer.parseInt(r) : 0;
                    }
                    if (durUs <= 0) {
                        String du = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        durUs = du != null ? Long.parseLong(du) * 1000L : 0;
                    }
                } catch (Exception ignored) {
                    if (metaRot < 0) metaRot = 0;
                } finally {
                    mmr.release();
                }
            }
            if (metaRot < 0) metaRot = 0;
            final long t0 = Math.max(0, d.trimStartUs);
            final long t1 = d.trimEndUs > 0 ? (durUs > 0 ? Math.min(d.trimEndUs, durUs) : d.trimEndUs) : (durUs > 0 ? durUs : Long.MAX_VALUE / 4);
            if (t1 - t0 < 100_000) throw new IllegalArgumentException("trim bahut chhota hai");
            final float speed = Math.max(0.25f, Math.min(4f, d.speed));

            // ---- output size from the geometry (in display orientation) and the quality choice
            Geometry g = new Geometry(cw, ch, metaRot, d, true);
            int gw = g.outWidth(), gh = g.outHeight();
            int targetShort = o.quality == 1 ? 2160 : o.quality == 2 ? 1080 : o.quality == 3 ? 720 : 0;
            float scale = targetShort > 0 ? targetShort / (float) Math.min(gw, gh) : 1f;
            int[] size = {even(gw * scale), even(gh * scale)};
            String mime = pickCodec(o.codec, size, fps);
            if (mime == null) throw new IllegalStateException("encoder ye size support nahi karta: " + size[0] + "x" + size[1]);
            final int ow = size[0], oh = size[1];
            int maxBr = VideoGrader.maxBitrate(mime, ow, oh, fps);
            double bpp = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime) ? 0.12 : 0.2;
            long br = (long) (ow * (long) oh * fps * bpp);
            if (o.bitrate == 1) br = br * 8 / 5;
            if (o.bitrate == 2 && maxBr > 0) br = maxBr;
            int bitrate = (int) Math.max(4_000_000L, Math.min(maxBr > 0 ? maxBr : 150_000_000L, br));

            // ---- audio plan
            boolean wantAudio = af != null && !d.mute;
            if (wantAudio && Math.abs(speed - 1f) > 0.01f) {
                wantAudio = false;
                note = "Speed badalne pe awaaz hata di gayi";
            }
            boolean passthrough = wantAudio && d.volume == 1f && d.fadeIn <= 0f && d.fadeOut <= 0f;
            AudioOut aout = null;
            if (wantAudio && !passthrough) {
                try {
                    aout = transcodeAudio(ctx, in, aTrack, t0, t1, d.volume, d.fadeIn, d.fadeOut, pr);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    CrashLog.note("audio transcode", e);
                    passthrough = true;
                    note = "Volume/fade audio pe nahi lag paya, original awaaz rakhi";
                }
            }

            // ---- encoder
            MediaFormat ef = MediaFormat.createVideoFormat(mime, ow, oh);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            enc = MediaCodec.createEncoderByType(mime);
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encIn = enc.createInputSurface();
            enc.start();

            // ---- GPU
            egl = new EglCore();
            es = egl.window(encIn);
            egl.makeCurrent(es);
            ren = new DevelopRenderer(true, 2);
            ren.setLut(lut);
            int tex = DevelopRenderer.createExternalTexture();
            st = new SurfaceTexture(tex);
            final Object lock = new Object();
            final boolean[] avail = {false};
            st.setOnFrameAvailableListener(s -> {
                synchronized (lock) {
                    avail[0] = true;
                    lock.notifyAll();
                }
            }, new Handler(ht.getLooper()));
            decOut = new Surface(st);

            // ---- decoder (we rotate ourselves, so ask the decoder not to)
            vx.selectTrack(vTrack);
            vx.seekTo(t0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) vf.setInteger(MediaFormat.KEY_ROTATION, 0);
            dec = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
            dec.configure(vf, decOut, null, 0);
            dec.start();

            // ---- muxer
            mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxA = -1, muxV = -1;
            if (passthrough) {
                try {
                    muxA = mux.addTrack(af);
                } catch (Exception e) {
                    CrashLog.note("audio track", e);
                }
            } else if (aout != null && aout.format != null) {
                muxA = mux.addTrack(aout.format);
            }

            DevelopRenderer.Params p = DevelopRenderer.Params.from(d);
            p.lut = lut != null;
            p.imageW = ow;
            p.imageH = oh;
            p.texelX = 1f / cw;
            p.texelY = 1f / ch;
            float[] stM = new float[16];
            float[] geoM = g.texMatrix();
            boolean first = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo einfo = new MediaCodec.BufferInfo();
            boolean inDone = false, decDone = false, encDone = false;
            long lastOutUs = -1;
            final long frameUs = 1_000_000L / fps;
            final float totalOut = (t1 - t0) / 1e6f / speed;
            int written = 0;
            while (!encDone) {
                if (pr.cancelled()) throw new InterruptedException("cancelled");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(TIMEOUT_US);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int sz = b == null ? -1 : vx.readSampleData(b, 0);
                        long ts = vx.getSampleTime();
                        if (sz < 0 || ts > t1 + 1_500_000L) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ts, 0);
                            vx.advance();
                        }
                    }
                }
                if (!decDone) {
                    int oi = dec.dequeueOutputBuffer(info, TIMEOUT_US);
                    if (oi >= 0) {
                        long pts = info.presentationTimeUs;
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        boolean inRange = info.size > 0 && pts >= t0 && pts <= t1;
                        dec.releaseOutputBuffer(oi, inRange);
                        if (inRange) {
                            synchronized (lock) {
                                long until = System.currentTimeMillis() + 2500;
                                while (!avail[0]) {
                                    long left = until - System.currentTimeMillis();
                                    if (left <= 0) throw new RuntimeException("decoder frame timeout");
                                    lock.wait(left);
                                }
                                avail[0] = false;
                            }
                            st.updateTexImage();
                            st.getTransformMatrix(stM);
                            if (first) {
                                first = false;
                                int applied = EditGl.appliedRotation(stM);
                                if (applied != 0) {
                                    boolean swap = applied == 90 || applied == 270;
                                    Geometry g2 = new Geometry(swap ? ch : cw, swap ? cw : ch,
                                            ((metaRot - applied) % 360 + 360) % 360, d, true);
                                    geoM = g2.texMatrix();
                                }
                            }
                            long outUs = (long) ((pts - t0) / speed);
                            boolean keep = !(speed > 1.01f && lastOutUs >= 0 && outUs - lastOutUs < frameUs * 9 / 10);
                            if (keep) {
                                float[] tm = EditGl.mul(stM, geoM);
                                if (p.needsBase()) {
                                    ren.prepareBase(tex, tm, ow / (float) oh, g.outWidth() / (float) DevelopRenderer.BASE_LONG,
                                            g.outHeight() / (float) DevelopRenderer.BASE_LONG, 1f / cw, 1f / ch, lut != null);
                                }
                                p.fadeMul = fade(outUs / 1e6f, totalOut, d.fadeIn, d.fadeOut);
                                p.grainSeed = (written % 997) * 0.37f + 1f;
                                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                                GLES20.glViewport(0, 0, ow, oh);
                                ren.draw(tex, tm, DevelopRenderer.IDENTITY, p);
                                egl.presentationTime(es, outUs * 1000L);
                                egl.swap(es);
                                lastOutUs = outUs;
                                written++;
                            }
                            pr.onProgress(Math.min(0.98f, (pts - t0) / (float) Math.max(1, t1 - t0)));
                        }
                        if (eos || pts > t1) {
                            enc.signalEndOfInputStream();
                            decDone = true;
                        }
                    }
                }
                // drain the encoder
                while (true) {
                    int eo = enc.dequeueOutputBuffer(einfo, decDone ? TIMEOUT_US : 0);
                    if (eo == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (eo == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxV = mux.addTrack(enc.getOutputFormat());
                        mux.start();
                        muxStarted = true;
                        continue;
                    }
                    if (eo < 0) continue;
                    ByteBuffer ob = enc.getOutputBuffer(eo);
                    if ((einfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) einfo.size = 0;
                    if (einfo.size > 0 && muxStarted && ob != null) {
                        ob.position(einfo.offset);
                        ob.limit(einfo.offset + einfo.size);
                        mux.writeSampleData(muxV, ob, einfo);
                    }
                    enc.releaseOutputBuffer(eo, false);
                    if ((einfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encDone = true;
                        break;
                    }
                }
            }
            if (!muxStarted || written == 0) throw new IllegalStateException("koi frame export nahi hua");

            // ---- audio
            if (muxA >= 0) {
                if (passthrough) {
                    MediaExtractor ax = new MediaExtractor();
                    try {
                        ax.setDataSource(ctx, in, null);
                        ax.selectTrack(aTrack);
                        ax.seekTo(t0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        ByteBuffer buf = ByteBuffer.allocate(1 << 20);
                        MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                        while (true) {
                            int sz = ax.readSampleData(buf, 0);
                            if (sz < 0) break;
                            long ts = ax.getSampleTime();
                            if (ts > t1) break;
                            if (ts >= t0) {
                                int flags = (ax.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                ai.set(0, sz, ts - t0, flags);
                                mux.writeSampleData(muxA, buf, ai);
                            }
                            ax.advance();
                        }
                    } finally {
                        ax.release();
                    }
                } else if (aout != null) {
                    MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                    for (int i = 0; i < aout.data.size(); i++) {
                        byte[] b = aout.data.get(i);
                        ai.set(0, b.length, aout.pts.get(i), aout.flags.get(i));
                        mux.writeSampleData(muxA, ByteBuffer.wrap(b), ai);
                    }
                }
            }
            pr.onProgress(1f);
            return note;
        } finally {
            try {
                if (mux != null) {
                    if (muxStarted) mux.stop();
                    mux.release();
                }
            } catch (Exception e) {
                CrashLog.note("mux close", e);
            }
            try {
                if (dec != null) {
                    dec.stop();
                    dec.release();
                }
            } catch (Exception ignored) {
            }
            try {
                if (enc != null) {
                    enc.stop();
                    enc.release();
                }
            } catch (Exception ignored) {
            }
            try {
                if (ren != null) ren.release();
                if (egl != null) {
                    egl.destroy(es);
                    egl.release();
                }
            } catch (Exception ignored) {
            }
            if (st != null) st.release();
            if (decOut != null) decOut.release();
            if (encIn != null) encIn.release();
            vx.release();
            ht.quitSafely();
        }
    }

    static float fade(float t, float total, float fadeIn, float fadeOut) {
        float f = 1f;
        if (fadeIn > 0f) f = Math.min(f, Math.max(0f, t / fadeIn));
        if (fadeOut > 0f) f = Math.min(f, Math.max(0f, (total - t) / fadeOut));
        return Math.max(0f, Math.min(1f, f));
    }

    private static int even(float v) {
        return Math.max(2, Math.round(v / 2f) * 2);
    }

    /** Picks a codec that takes this size (aligning / shrinking if needed). size is updated. */
    private static String pickCodec(int pref, int[] size, int fps) {
        String[] order = pref == 1
                ? new String[]{MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC}
                : new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC};
        int w = size[0], h = size[1];
        for (int attempt = 0; attempt < 8; attempt++) {
            for (String m : order) {
                if (VideoGrader.maxBitrate(m, w, h, fps) > 0) {
                    size[0] = w;
                    size[1] = h;
                    return m;
                }
                int aw = Math.round(w / 16f) * 16, ah = Math.round(h / 16f) * 16;
                if (aw > 0 && ah > 0 && VideoGrader.maxBitrate(m, aw, ah, fps) > 0) {
                    size[0] = aw;
                    size[1] = ah;
                    return m;
                }
            }
            w = even(w * 0.8f);
            h = even(h * 0.8f);
            if (Math.min(w, h) < 144) break;
        }
        return null;
    }

    // ================================================================ audio (volume + fades)
    static final class AudioOut {
        MediaFormat format;
        final List<byte[]> data = new ArrayList<>();
        final List<Long> pts = new ArrayList<>();
        final List<Integer> flags = new ArrayList<>();
    }

    static AudioOut transcodeAudio(Context ctx, Uri in, int track, long t0, long t1, float volume,
                                   float fadeIn, float fadeOut, Progress pr) throws Exception {
        MediaExtractor ax = new MediaExtractor();
        MediaCodec dec = null, enc = null;
        AudioOut out = new AudioOut();
        try {
            ax.setDataSource(ctx, in, null);
            ax.selectTrack(track);
            ax.seekTo(t0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            MediaFormat af = ax.getTrackFormat(track);
            dec = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
            dec.configure(af, null, null, 0);
            dec.start();
            int rate = af.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? af.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int chIn = af.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? af.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            boolean floatPcm = false;
            final float total = (t1 - t0) / 1e6f;
            short[] pend = new short[1 << 16];
            int pendLen = 0;
            long framesOut = 0;
            int chOut = Math.min(2, chIn);
            boolean inDone = false, decDone = false, encEosSent = false, encDone = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!encDone) {
                if (pr.cancelled()) throw new InterruptedException("cancelled");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(TIMEOUT_US);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int sz = b == null ? -1 : ax.readSampleData(b, 0);
                        long ts = ax.getSampleTime();
                        if (sz < 0 || ts > t1 + 200_000L) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ts, 0);
                            ax.advance();
                        }
                    }
                }
                if (!decDone) {
                    int oi = dec.dequeueOutputBuffer(info, TIMEOUT_US);
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = dec.getOutputFormat();
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) chIn = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == 4;
                        chOut = Math.min(2, chIn);
                    } else if (oi >= 0) {
                        ByteBuffer ob = dec.getOutputBuffer(oi);
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            ByteBuffer le = ob.slice().order(ByteOrder.nativeOrder());
                            int frames = info.size / ((floatPcm ? 4 : 2) * chIn);
                            if (pendLen + frames * chOut > pend.length) {
                                short[] np = new short[Math.max(pend.length * 2, pendLen + frames * chOut)];
                                System.arraycopy(pend, 0, np, 0, pendLen);
                                pend = np;
                            }
                            for (int f = 0; f < frames; f++) {
                                long t = info.presentationTimeUs + f * 1_000_000L / rate;
                                if (t < t0 || t > t1) continue;
                                float gain = volume * fade((t - t0) / 1e6f, total, fadeIn, fadeOut);
                                for (int c = 0; c < chOut; c++) {
                                    int idx = (f * chIn + c);
                                    float v = floatPcm ? le.getFloat(idx * 4) * 32767f : le.getShort(idx * 2);
                                    int s = Math.round(v * gain);
                                    pend[pendLen++] = (short) Math.max(-32768, Math.min(32767, s));
                                }
                            }
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decDone = true;
                        dec.releaseOutputBuffer(oi, false);
                    }
                }
                if (enc == null && (pendLen > 0 || decDone)) {
                    MediaFormat ef = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, chOut);
                    ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                    ef.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
                    ef.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 16);
                    enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                    enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    enc.start();
                }
                if (enc != null) {
                    // feed PCM
                    while (pendLen > 0 || (decDone && !encEosSent)) {
                        int ii = enc.dequeueInputBuffer(0);
                        if (ii < 0) break;
                        ByteBuffer ib = enc.getInputBuffer(ii);
                        if (pendLen == 0) {
                            enc.queueInputBuffer(ii, 0, 0, framesOut * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encEosSent = true;
                            break;
                        }
                        ib.clear();
                        ShortBuffer sb = ib.order(ByteOrder.nativeOrder()).asShortBuffer();
                        int n = Math.min(pendLen, (sb.capacity() / chOut) * chOut);
                        sb.put(pend, 0, n);
                        enc.queueInputBuffer(ii, 0, n * 2, framesOut * 1_000_000L / rate, 0);
                        framesOut += n / chOut;
                        System.arraycopy(pend, n, pend, 0, pendLen - n);
                        pendLen -= n;
                    }
                    // drain AAC
                    while (true) {
                        int eo = enc.dequeueOutputBuffer(info, 0);
                        if (eo == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (eo == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            out.format = enc.getOutputFormat();
                            continue;
                        }
                        if (eo < 0) continue;
                        ByteBuffer ob = enc.getOutputBuffer(eo);
                        boolean cfg = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (!cfg && info.size > 0 && ob != null) {
                            byte[] b = new byte[info.size];
                            ob.position(info.offset);
                            ob.get(b, 0, info.size);
                            out.data.add(b);
                            out.pts.add(info.presentationTimeUs);
                            out.flags.add(info.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        }
                        enc.releaseOutputBuffer(eo, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encDone = true;
                            break;
                        }
                    }
                } else if (decDone) {
                    break;   // no audio at all in range
                }
            }
            if (out.format == null) throw new IllegalStateException("audio encoder ne format nahi diya");
            return out;
        } finally {
            try {
                if (dec != null) {
                    dec.stop();
                    dec.release();
                }
            } catch (Exception ignored) {
            }
            try {
                if (enc != null) {
                    enc.stop();
                    enc.release();
                }
            } catch (Exception ignored) {
            }
            ax.release();
        }
    }
}
