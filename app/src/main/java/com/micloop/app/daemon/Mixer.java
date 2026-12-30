package com.micloop.app.daemon;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 多路 PCM 混音器（48kHz 立体声 16-bit）。
 *
 * 每个来源应用 / 本地音频都对应一个 Track；采集线程把 PCM 推进自己的 Track，
 * 写出线程每 20ms 从所有 Track 各取 960 帧相加、饱和后写入目标的虚拟麦克风。
 * 某一路暂时没数据就按静音处理，不会阻塞其它来源。
 *
 * 延迟固定为最低：某路积压超过 80ms 就裁掉最旧的、保留最新 40ms（同时打日志），
 * 避免队列越积越多把声音拖得“慢半拍”；同时保留 40ms 余量，不做更激进裁剪以免切碎。
 */
final class Mixer {

    static final int OUT_FRAMES = 960;                 // 20ms @48k（与 GlassMic 的采集/注入块一致）
    static final int OUT_BYTES = OUT_FRAMES * 4;       // stereo 16-bit

    private final Object trackLock = new Object();
    private final List<Track> tracks = new ArrayList<Track>();
    private final Object countLock = new Object();
    private final int[] acc = new int[OUT_FRAMES * 2];
    private final byte[] out = new byte[OUT_BYTES];
    private long takenChunks = 0;

    Track newTrack(int gainPct) {
        Track t = new Track(gainPct);
        synchronized (trackLock) {
            tracks.add(t);
        }
        return t;
    }

    long takenChunks() {
        synchronized (countLock) {
            return takenChunks;
        }
    }

    byte[] take() {
        synchronized (countLock) {
            takenChunks++;
        }
        Arrays.fill(acc, 0);
        List<Track> copy;
        synchronized (trackLock) {
            copy = new ArrayList<Track>(tracks);
        }
        for (int i = 0; i < copy.size(); i++) {
            try {
                copy.get(i).pull(acc, OUT_FRAMES);
            } catch (Throwable ignored) {
            }
        }
        int n = OUT_FRAMES * 2;
        for (int i = 0; i < n; i++) {
            int v = acc[i];
            if (v > 32767) v = 32767;
            else if (v < -32768) v = -32768;
            out[i * 2] = (byte) v;
            out[i * 2 + 1] = (byte) (v >> 8);
        }
        return out;
    }

    /** 一路音频的环形缓冲。存的是交错后的立体声 short（L,R,L,R...）。 */
    static final class Track {
        private final Object lock = new Object();
        private final short[] ring;
        private int head = 0;
        private int count = 0;
        private volatile int gainPct;

        // 积压上限：超过 80ms 就裁到 40ms，把延迟封顶在可接受的小范围内
        private static final int TRIM_MAX_FRAMES = 3840;    // 80ms @48k
        private static final int TRIM_KEEP_FRAMES = 1920;   // 40ms @48k
        private long lastTrimLogMs = 0L;
        private long droppedFrames = 0;

        Track(int gainPct) {
            this.gainPct = Math.max(0, Math.min(100, gainPct));
            // 环形缓冲本身不需要很大：正常只占用 10~30ms，超出的部分会被裁剪掉
            this.ring = new short[48000 * 2];
        }

        /** 环形缓冲里还没被写线程取走的帧数（≈ 积压量，用来判断麦克风这一路是不是被堵住）。 */
        int pendingFrames() {
            synchronized (lock) {
                return count / 2;
            }
        }

        long droppedFrames() {
            synchronized (lock) {
                return droppedFrames;
            }
        }

        void setGain(int pct) {
            gainPct = Math.max(0, Math.min(100, pct));
        }

        int getGain() {
            return gainPct;
        }

        /** 推入 PCM。channels=1 时复制成左右声道；channels=2 时按立体声。 */
        void add(byte[] data, int len, int channels) {
            if (data == null || len < 2) return;
            if (channels < 1) channels = 1;
            if (channels > 2) channels = 2;
            int frameBytes = channels * 2;
            len -= len % frameBytes;
            int frames = len / frameBytes;
            if (frames <= 0) return;

            short[] tmp = new short[frames * 2];
            for (int i = 0; i < frames; i++) {
                int base = i * frameBytes;
                short l = (short) ((data[base] & 0xff) | (data[base + 1] << 8));
                short r = channels == 2
                        ? (short) ((data[base + 2] & 0xff) | (data[base + 3] << 8))
                        : l;
                tmp[i * 2] = l;
                tmp[i * 2 + 1] = r;
            }

            synchronized (lock) {
                int maxSamples = ring.length - 2; // 保证偶数
                if (tmp.length > maxSamples) {
                    int drop = tmp.length - maxSamples;
                    int startFrame = drop / 2;
                    int copyFrames = maxSamples / 2;
                    short[] cut = new short[copyFrames * 2];
                    System.arraycopy(tmp, startFrame * 2, cut, 0, cut.length);
                    tmp = cut;
                }
                if (count + tmp.length > ring.length) {
                    int drop = count + tmp.length - ring.length;
                    drop += drop & 1; // 对齐到帧，避免左右声道错位
                    if (drop > count) drop = count;
                    head = (head + drop) % ring.length;
                    count -= drop;
                }
                for (int i = 0; i < tmp.length; i++) {
                    ring[(head + count + i) % ring.length] = tmp[i];
                }
                count += tmp.length;
            }
        }

        /** 取 frames 帧累加进 acc。数据不足的部分按静音（0）处理。 */
        void pull(int[] acc, int frames) {
            int gain = gainPct;
            synchronized (lock) {
                // 积压超过上限：丢掉最旧的帧，只保留最新一小段 —— 延迟封顶
                if (count > TRIM_MAX_FRAMES * 2) {
                    int keep = TRIM_KEEP_FRAMES * 2;
                    int drop = count - keep;
                    drop += drop & 1;
                    if (drop > count) drop = count;
                    head = (head + drop) % ring.length;
                    count -= drop;
                    droppedFrames += drop / 2;
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastTrimLogMs > 2000L) {
                        lastTrimLogMs = nowMs;
                        MicServerMain.logLine("Mixer 裁剪积压 " + (drop / 2) + " 帧，保留 " + (count / 2) + " 帧");
                    }
                }
                for (int i = 0; i < frames; i++) {
                    int l = 0;
                    int r = 0;
                    if (count >= 2) {
                        l = ring[head];
                        r = ring[(head + 1) % ring.length];
                        head = (head + 2) % ring.length;
                        count -= 2;
                    }
                    if (gain != 100) {
                        l = (l * gain) / 100;
                        r = (r * gain) / 100;
                    }
                    acc[i * 2] += l;
                    acc[i * 2 + 1] += r;
                }
            }
        }
    }
}
