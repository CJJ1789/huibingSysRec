package com.micloop.app.daemon;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地音频文件播放器（可选）：MediaExtractor + MediaCodec 解码 → 转立体声 16-bit →
 * 线性插值重采样到 48kHz → 按实时速度送入 Mixer 与来源应用声音混音。
 */
final class PcmMusicSource {

    private final String path;
    private final boolean loop;
    private final Mixer mixer;
    private final MicSession session;
    private final Mixer.Track track;
    private final AtomicLong produced = new AtomicLong();

    private volatile boolean stopped;
    private Thread thread;

    PcmMusicSource(String path, boolean loop, Mixer mixer, MicSession session, Mixer.Track track) {
        this.path = path;
        this.loop = loop;
        this.mixer = mixer;
        this.session = session;
        this.track = track;
    }

    void setGain(int pct) {
        track.setGain(pct);
    }

    void start() {
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop();
            }
        }, "micloop-music");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        stopped = true;
        Thread t = thread;
        if (t != null) {
            try {
                t.join(600);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void runLoop() {
        while (!stopped && session.running) {
            MediaExtractor extractor = new MediaExtractor();
            MediaCodec codec = null;
            try {
                extractor.setDataSource(path);
                int trackIndex = -1;
                MediaFormat fmt = null;
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat f = extractor.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        trackIndex = i;
                        fmt = f;
                        break;
                    }
                }
                if (trackIndex < 0) {
                    MicServerMain.logLine("MUSIC_ERROR: 音频文件里没有音轨");
                    return;
                }
                extractor.selectTrack(trackIndex);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                int sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                        ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
                int channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                        ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
                codec = MediaCodec.createDecoderByType(mime);
                codec.configure(fmt, null, null, 0);
                codec.start();
                decode(codec, extractor, sampleRate, channels);
            } catch (Throwable t) {
                if (!stopped) {
                    MicServerMain.logLine("MUSIC_ERROR: " + MicServerMain.brief(t));
                }
                return;
            } finally {
                if (codec != null) {
                    try {
                        codec.stop();
                    } catch (Throwable ignored) {
                    }
                    try {
                        codec.release();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    extractor.release();
                } catch (Throwable ignored) {
                }
            }
            if (!loop) break;
            sleepQuiet(40);
        }
        if (!stopped) {
            MicServerMain.logLine("MUSIC_END");
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void decode(MediaCodec codec, MediaExtractor extractor, int inRate, int inCh) throws Exception {
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        boolean floatOut = false;
        Resampler rs = new Resampler(inRate, inCh);

        while (!outputDone && !stopped && session.running) {
            if (!inputDone) {
                int inIdx = codec.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    java.nio.ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    int size = extractor.readSampleData(inBuf, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
            }

            int outIdx = codec.dequeueOutputBuffer(info, 10000);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                int rate = of.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                        ? of.getInteger(MediaFormat.KEY_SAMPLE_RATE) : inRate;
                int ch = of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                        ? of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : inCh;
                if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    floatOut = of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
                }
                rs = new Resampler(rate, ch);
            } else if (outIdx >= 0) {
                java.nio.ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset);
                    outBuf.limit(info.offset + info.size);
                    byte[] data = new byte[info.size];
                    outBuf.get(data);
                    rs.push(data, floatOut);
                }
                codec.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }
            }
        }
    }

    private void emitChunk(short[] pcm) throws Exception {
        // 节流：最多领先写入线程 2 块（约 40ms），实现按实时速度播放
        while (!stopped && (produced.get() - mixer.takenChunks()) > 2) {
            Thread.sleep(4);
        }
        if (stopped) return;
        byte[] bytes = new byte[MicSession.CHUNK_BYTES];
        for (int i = 0; i < pcm.length; i++) {
            bytes[i * 2] = (byte) pcm[i];
            bytes[i * 2 + 1] = (byte) (pcm[i] >> 8);
        }
        track.add(bytes, bytes.length, 2);
        produced.incrementAndGet();
    }

    /** 任意采样率/声道 → 48kHz 立体声 16-bit，线性插值，跨缓冲连续 */
    private final class Resampler {
        private final double step;   // 输入采样率 / 48000
        private final int inCh;
        private double pos = 0;      // 下一个输出帧在 [上一帧]+本缓冲 中的位置
        private float prevL = 0f;
        private float prevR = 0f;
        private final short[] chunk = new short[MicSession.CHUNK_BYTES / 2];
        private int fill = 0;

        Resampler(int inRate, int inCh) {
            int r = inRate > 0 ? inRate : 48000;
            this.step = r / (double) MicSession.SAMPLE_RATE;
            this.inCh = Math.max(1, inCh);
        }

        void push(byte[] data, boolean floatPcm) throws Exception {
            int bytesPerSample = floatPcm ? 4 : 2;
            int frameBytes = bytesPerSample * inCh;
            int n = data.length / frameBytes;
            if (n <= 0) return;

            float[] vL = new float[n + 1];
            float[] vR = new float[n + 1];
            vL[0] = prevL;
            vR[0] = prevR;
            for (int i = 0; i < n; i++) {
                int base = i * frameBytes;
                float l;
                float r;
                if (floatPcm) {
                    l = readFloat(data, base);
                    r = inCh >= 2 ? readFloat(data, base + 4) : l;
                } else {
                    l = readShort(data, base) / 32768f;
                    r = inCh >= 2 ? readShort(data, base + 2) / 32768f : l;
                }
                vL[i + 1] = l;
                vR[i + 1] = r;
            }

            while (pos < n) {
                int i0 = (int) pos;
                float frac = (float) (pos - i0);
                float l = vL[i0] + (vL[i0 + 1] - vL[i0]) * frac;
                float r = vR[i0] + (vR[i0 + 1] - vR[i0]) * frac;
                chunk[fill++] = toShort(l);
                chunk[fill++] = toShort(r);
                if (fill >= chunk.length) {
                    emitChunk(chunk);
                    fill = 0;
                }
                pos += step;
            }
            prevL = vL[n];
            prevR = vR[n];
            pos -= n;
        }

        private float readShort(byte[] d, int o) {
            return (short) ((d[o] & 0xff) | (d[o + 1] << 8));
        }

        private float readFloat(byte[] d, int o) {
            int v = (d[o] & 0xff)
                    | ((d[o + 1] & 0xff) << 8)
                    | ((d[o + 2] & 0xff) << 16)
                    | (d[o + 3] << 24);
            return Float.intBitsToFloat(v);
        }

        private short toShort(float f) {
            if (f > 1f) f = 1f;
            else if (f < -1f) f = -1f;
            return (short) (f * 32767f);
        }
    }
}