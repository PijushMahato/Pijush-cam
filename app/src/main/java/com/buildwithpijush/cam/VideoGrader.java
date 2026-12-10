package com.buildwithpijush.cam;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;

/**
 * Re-encodes a video with a grade: decoder -> GPU (LUT, grain, vignette) -> encoder -> MP4,
 * audio copied untouched. Runs on the calling (background) thread.
 */
final class VideoGrader {

    interface Progress {
        void onProgress(float fraction);

        boolean cancelled();
    }

    private static final String TAG = "PijushCam.VG";
    private static final long TIMEOUT_US = 10_000;

    static void run(Context ctx, Uri in, FileDescriptor out, Grade.Lut lut, float grain, float vignette,
                    float denoise, float sharpen, Progress progress) throws Exception {
        MediaExtractor vx = new MediaExtractor();
        MediaCodec dec = null, enc = null;
        MediaMuxer mux = null;
        EglCore egl = null;
        EGLSurface es = null;
        GradeRenderer ren = null, ren2 = null;
        int fbo = 0, midTex = 0;
        SurfaceTexture st = null;
        Surface decOut = null, encIn = null;
        HandlerThread ht = new HandlerThread("vg-frames");
        ht.start();
        boolean muxStarted = false;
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
            vx.selectTrack(vTrack);
            int w = vf.getInteger(MediaFormat.KEY_WIDTH), h = vf.getInteger(MediaFormat.KEY_HEIGHT);
            long durUs = vf.containsKey(MediaFormat.KEY_DURATION) ? vf.getLong(MediaFormat.KEY_DURATION) : 0;
            int fps = vf.containsKey(MediaFormat.KEY_FRAME_RATE) ? vf.getInteger(MediaFormat.KEY_FRAME_RATE) : 30;
            int rot = 0;
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
                rot = vf.getInteger(MediaFormat.KEY_ROTATION);
            } else {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(ctx, in);
                    String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                    if (r != null) rot = Integer.parseInt(r);
                } catch (Exception ignored) {
                } finally {
                    mmr.release();
                }
            }

            // encoder
            String outMime = maxBitrate(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h, fps) > 0
                    ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            int maxBr = maxBitrate(outMime, w, h, fps);
            long wanted = (long) (w * (long) h * fps * 0.2);
            int bitrate = (int) Math.max(8_000_000L, Math.min(maxBr > 0 ? maxBr : 60_000_000, wanted));
            MediaFormat ef = MediaFormat.createVideoFormat(outMime, w, h);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, fps));
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            enc = MediaCodec.createEncoderByType(outMime);
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encIn = enc.createInputSurface();
            enc.start();

            // GPU
            egl = new EglCore();
            es = egl.window(encIn);
            egl.makeCurrent(es);
            ren = new GradeRenderer(true, 2);
            ren.setLut(lut);
            int tex = GradeRenderer.createExternalTexture();
            // strong denoise = two passes: fine pass into a texture, then a wider pass + look
            final boolean twoPass = denoise > 0.45f;
            if (twoPass) {
                ren2 = new GradeRenderer(false, 2);
                ren2.setLut(lut);
                int[] ids = new int[1];
                GLES20.glGenTextures(1, ids, 0);
                midTex = ids[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, midTex);
                GradeRenderer.texParams(GLES20.GL_TEXTURE_2D, GLES20.GL_NEAREST);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE, null);
                GLES20.glGenFramebuffers(1, ids, 0);
                fbo = ids[0];
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D, midTex, 0);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            }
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

            // decoder
            dec = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
            dec.configure(vf, decOut, null, 0);
            dec.start();

            // muxer
            mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            mux.setOrientationHint(rot);
            int muxA = -1, muxV = -1;
            if (af != null) {
                try {
                    muxA = mux.addTrack(af);
                } catch (Exception e) {
                    Log.w(TAG, "audio track skipped", e);
                    muxA = -1;
                }
            }

            GradeRenderer.Params pp = new GradeRenderer.Params();
            GradeRenderer.Params p1 = new GradeRenderer.Params();
            p1.denoise = Math.min(1f, denoise * 1.1f);
            p1.texelX = 1f / w;
            p1.texelY = 1f / h;
            pp.lut = lut != null;
            pp.grain = grain;
            pp.vignette = vignette;
            pp.sharpen = sharpen;
            pp.denoise = twoPass ? Math.min(1f, (denoise - 0.45f) * 1.6f) : Math.min(1f, denoise * 1.1f);
            pp.step = twoPass ? 2f : 1f;
            pp.texelX = 1f / w;
            pp.texelY = 1f / h;
            float[] m = new float[16];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo einfo = new MediaCodec.BufferInfo();
            boolean inDone = false, decDone = false, encDone = false;
            long frame = 0;
            while (!encDone) {
                if (progress.cancelled()) throw new InterruptedException("cancelled");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(TIMEOUT_US);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int sz = b == null ? -1 : vx.readSampleData(b, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, vx.getSampleTime(), 0);
                            vx.advance();
                        }
                    }
                }
                if (!decDone) {
                    int oi = dec.dequeueOutputBuffer(info, TIMEOUT_US);
                    if (oi >= 0) {
                        boolean render = info.size > 0;
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        dec.releaseOutputBuffer(oi, render);
                        if (render) {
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
                            st.getTransformMatrix(m);
                            pp.time = (frame++ % 1000) / 10f;
                            if (twoPass) {
                                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                                ren.draw(tex, m, w, h, p1);
                                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                                // the intermediate already has the right orientation: draw it 1:1
                                ren2.draw(midTex, GradeRenderer.IDENTITY, w, h, pp);
                            } else {
                                ren.draw(tex, m, w, h, pp);
                            }
                            egl.presentationTime(es, info.presentationTimeUs * 1000L);
                            egl.swap(es);
                            if (durUs > 0) progress.onProgress(Math.min(0.99f, info.presentationTimeUs / (float) durUs));
                        }
                        if (eos) {
                            enc.signalEndOfInputStream();
                            decDone = true;
                        }
                    }
                }
                // drain encoder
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

            // audio: copy samples as they are
            if (muxA >= 0 && muxStarted) {
                MediaExtractor ax = new MediaExtractor();
                try {
                    ax.setDataSource(ctx, in, null);
                    ax.selectTrack(aTrack);
                    ByteBuffer buf = ByteBuffer.allocate(1 << 20);
                    MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                    while (true) {
                        int sz = ax.readSampleData(buf, 0);
                        if (sz < 0) break;
                        int flags = (ax.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        ai.set(0, sz, ax.getSampleTime(), flags);
                        mux.writeSampleData(muxA, buf, ai);
                        ax.advance();
                    }
                } finally {
                    ax.release();
                }
            }
            progress.onProgress(1f);
        } finally {
            try {
                if (mux != null) {
                    if (muxStarted) mux.stop();
                    mux.release();
                }
            } catch (Exception e) {
                Log.w(TAG, "mux close", e);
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
                if (ren2 != null) ren2.release();
                if (midTex != 0) GLES20.glDeleteTextures(1, new int[]{midTex}, 0);
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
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

    static int maxBitrate(String mime, int w, int h, int fps) {
        int best = -1;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (!t.equalsIgnoreCase(mime)) continue;
                    try {
                        MediaCodecInfo.VideoCapabilities vc = info.getCapabilitiesForType(t).getVideoCapabilities();
                        if (vc != null && vc.areSizeAndRateSupported(w, h, fps)) {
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
}
