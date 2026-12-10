package com.buildwithpijush.cam;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.util.Log;
import android.view.Surface;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Our own MP4 recorder: video encoder fed by the GPU (input surface), microphone -> AAC, and a muxer.
 * Audio and video are both stamped on System.nanoTime(), so the tracks always line up
 * (no "4 hour video with one frozen frame").
 */
final class VideoRecorder {

    private static final String TAG = "PijushCam.Rec";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int BYTES_PER_FRAME = 2 * CHANNELS;
    private static final int MAX_EARLY = 400;

    private static final class Sample {
        final boolean video;
        final byte[] data;
        final long pts;
        final int flags;

        Sample(boolean video, byte[] data, long pts, int flags) {
            this.video = video;
            this.data = data;
            this.pts = pts;
            this.flags = flags;
        }
    }

    private final MediaCodec venc;
    private final Surface input;
    private final MediaMuxer muxer;
    private MediaCodec aenc;
    private AudioRecord mic;

    private final Object lock = new Object();
    private int vTrack = -1, aTrack = -1;
    private boolean muxStarted, closed;
    private boolean audioWanted;
    private long lastVPts = -1, lastAPts = -1;
    private long videoSamples;
    private final ArrayDeque<Sample> early = new ArrayDeque<>();

    private Thread vThread, aThread;
    private volatile boolean stopAudio;
    private volatile long stopRequestedAt;

    VideoRecorder(FileDescriptor fd, String mime, int width, int height, int fps, int bitrate,
                  int orientation, boolean audio) throws IOException {
        venc = MediaCodec.createEncoderByType(mime);
        try {
            venc.configure(videoFormat(mime, width, height, fps, bitrate, true), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            Log.w(TAG, "configure with colour keys failed, retrying plain", e);
            venc.reset();
            venc.configure(videoFormat(mime, width, height, fps, bitrate, false), null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        input = venc.createInputSurface();
        muxer = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(orientation);
        audioWanted = audio && setupAudio();
    }

    private static MediaFormat videoFormat(String mime, int w, int h, int fps, int bitrate, boolean colour) {
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (colour) {
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }
        return f;
    }

    private boolean setupAudio() {
        try {
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return false;
            mic = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 4, SAMPLE_RATE * BYTES_PER_FRAME / 4));
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                mic.release();
                mic = null;
                return false;
            }
            MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, 256_000);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return true;
        } catch (Exception e) {
            CrashLog.note("audio setup", e);
            if (mic != null) {
                mic.release();
                mic = null;
            }
            if (aenc != null) {
                aenc.release();
                aenc = null;
            }
            return false;
        }
    }

    Surface inputSurface() {
        return input;
    }

    boolean hasAudio() {
        return audioWanted;
    }

    void start() {
        venc.start();
        vThread = new Thread(this::videoLoop, "rec-video");
        vThread.start();
        if (audioWanted) {
            try {
                aenc.start();
                mic.startRecording();
                aThread = new Thread(this::audioLoop, "rec-audio");
                aThread.start();
            } catch (Exception e) {
                CrashLog.note("audio start", e);
                dropAudio();
            }
        }
    }

    /**
     * Finishes the file. Call after the GPU stopped drawing into the input surface.
     * @return true if a playable video was written
     */
    boolean stop() {
        stopRequestedAt = System.currentTimeMillis();
        try {
            venc.signalEndOfInputStream();
        } catch (Exception e) {
            Log.w(TAG, "eos", e);
        }
        stopAudio = true;
        join(vThread, 5000);
        join(aThread, 3000);
        boolean ok;
        synchronized (lock) {
            if (!muxStarted && vTrack >= 0) {
                audioWanted = false;
                startMuxerIfReady();
            }
            ok = muxStarted && videoSamples > 0;
            try {
                if (muxStarted) muxer.stop();
            } catch (Exception e) {
                CrashLog.note("muxer stop", e);
                ok = false;
            }
            closed = true;
            try {
                muxer.release();
            } catch (Exception ignored) {
            }
        }
        releaseCodecs();
        return ok;
    }

    /** Throws everything away (error before or during start). */
    void abort() {
        stopAudio = true;
        try {
            venc.signalEndOfInputStream();
        } catch (Exception ignored) {
        }
        join(vThread, 1500);
        join(aThread, 1500);
        synchronized (lock) {
            closed = true;
            try {
                if (muxStarted) muxer.stop();
            } catch (Exception ignored) {
            }
            try {
                muxer.release();
            } catch (Exception ignored) {
            }
        }
        releaseCodecs();
    }

    private void releaseCodecs() {
        try {
            venc.stop();
        } catch (Exception ignored) {
        }
        venc.release();
        input.release();
        if (aenc != null) {
            try {
                aenc.stop();
            } catch (Exception ignored) {
            }
            aenc.release();
            aenc = null;
        }
        if (mic != null) {
            try {
                mic.stop();
            } catch (Exception ignored) {
            }
            mic.release();
            mic = null;
        }
    }

    private static void join(Thread t, long ms) {
        if (t == null) return;
        try {
            t.join(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------ video
    private void videoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                if (stopRequestedAt > 0 && System.currentTimeMillis() - stopRequestedAt > 4000) break;
                int idx = venc.dequeueOutputBuffer(info, 10_000);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (lock) {
                        if (vTrack < 0 && !closed) {
                            vTrack = muxer.addTrack(venc.getOutputFormat());
                            startMuxerIfReady();
                        }
                    }
                    continue;
                }
                if (idx < 0) continue;
                ByteBuffer b = venc.getOutputBuffer(idx);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                if (info.size > 0 && b != null) write(true, b, info);
                venc.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (Exception e) {
            CrashLog.note("video encoder", e);
        }
    }

    // ------------------------------------------------------------------ audio
    private void audioLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        AudioTimestamp ts = new AudioTimestamp();
        long frames = 0;
        long baseNs = Long.MIN_VALUE;
        boolean eosSent = false;
        try {
            while (true) {
                if (!eosSent) {
                    int in = aenc.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer ib = aenc.getInputBuffer(in);
                        if (stopAudio || ib == null) {
                            aenc.queueInputBuffer(in, 0, 0, ptsUs(baseNs, frames), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        } else {
                            ib.clear();
                            int want = Math.min(ib.capacity(), 4096) / BYTES_PER_FRAME * BYTES_PER_FRAME;
                            int n = mic.read(ib, want);
                            if (baseNs == Long.MIN_VALUE && n > 0) {
                                // when did frame 0 enter the mic? Prefer the audio HAL's own clock.
                                if (mic.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                                    baseNs = ts.nanoTime - ts.framePosition * 1_000_000_000L / SAMPLE_RATE;
                                } else {
                                    baseNs = System.nanoTime() - (long) (n / BYTES_PER_FRAME) * 1_000_000_000L / SAMPLE_RATE;
                                }
                            }
                            if (n > 0) {
                                aenc.queueInputBuffer(in, 0, n, ptsUs(baseNs, frames), 0);
                                frames += n / BYTES_PER_FRAME;
                            } else {
                                aenc.queueInputBuffer(in, 0, 0, ptsUs(baseNs, frames), 0);
                            }
                        }
                    }
                }
                // drain
                while (true) {
                    int idx = aenc.dequeueOutputBuffer(info, eosSent ? 10_000 : 0);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized (lock) {
                            if (aTrack < 0 && !closed && audioWanted && !muxStarted) {
                                aTrack = muxer.addTrack(aenc.getOutputFormat());
                                startMuxerIfReady();
                            }
                        }
                        continue;
                    }
                    if (idx < 0) continue;
                    ByteBuffer b = aenc.getOutputBuffer(idx);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && b != null) write(false, b, info);
                    aenc.releaseOutputBuffer(idx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
                if (eosSent && stopRequestedAt > 0 && System.currentTimeMillis() - stopRequestedAt > 2500) return;
            }
        } catch (Exception e) {
            CrashLog.note("audio encoder", e);
            dropAudio();
        }
    }

    private static long ptsUs(long baseNs, long frames) {
        long base = baseNs == Long.MIN_VALUE ? System.nanoTime() : baseNs;
        return base / 1000L + frames * 1_000_000L / SAMPLE_RATE;
    }

    /** Audio failed: carry on with video only (only possible before the muxer has started). */
    private void dropAudio() {
        synchronized (lock) {
            if (!muxStarted) {
                audioWanted = false;
                aTrack = -1;
                early.removeIf(s -> !s.video);
                startMuxerIfReady();
            }
        }
    }

    // ------------------------------------------------------------------ muxing
    private void write(boolean video, ByteBuffer buf, MediaCodec.BufferInfo info) {
        synchronized (lock) {
            if (closed) return;
            if (!video && !audioWanted) return;
            long pts = info.presentationTimeUs;
            if (video) {
                if (pts <= lastVPts) pts = lastVPts + 1;
                lastVPts = pts;
                videoSamples++;
            } else {
                if (pts <= lastAPts) pts = lastAPts + 1;
                lastAPts = pts;
            }
            if (muxStarted) {
                MediaCodec.BufferInfo o = new MediaCodec.BufferInfo();
                o.set(info.offset, info.size, pts, info.flags);
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                muxer.writeSampleData(video ? vTrack : aTrack, buf, o);
                return;
            }
            byte[] copy = new byte[info.size];
            buf.position(info.offset);
            buf.limit(info.offset + info.size);
            buf.get(copy);
            early.add(new Sample(video, copy, pts, info.flags));
            if (early.size() > MAX_EARLY && audioWanted && aTrack < 0) {
                CrashLog.note("audio track never came, recording video only");
                audioWanted = false;
                early.removeIf(s -> !s.video);
                startMuxerIfReady();
            }
        }
    }

    /** Caller holds the lock. */
    private void startMuxerIfReady() {
        if (muxStarted || closed || vTrack < 0 || (audioWanted && aTrack < 0)) return;
        muxer.start();
        muxStarted = true;
        MediaCodec.BufferInfo o = new MediaCodec.BufferInfo();
        while (!early.isEmpty()) {
            Sample s = early.poll();
            if (!s.video && aTrack < 0) continue;
            o.set(0, s.data.length, s.pts, s.flags);
            muxer.writeSampleData(s.video ? vTrack : aTrack, ByteBuffer.wrap(s.data), o);
        }
    }
}
