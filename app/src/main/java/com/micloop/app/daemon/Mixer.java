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
 * 积压上限参考 GlassMic（AudioPolicyMain：注入缓冲 100ms、写出阻塞超时 60ms 才丢弃）：
 * 只有某路积压超过 200ms 才裁掉最旧的、保留最新 120ms（同时打日志），
 * 绝不再像上一版那样一有抖动就把整条队列砍到 10ms —— 那会把声音切成
 * 「10ms 响、50ms 静音」的碎块（用户实测录音波形就是一截一截的）。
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

        // 积压上限：超过 200ms 才裁到 120ms（GlassMic 的注入缓冲就是 100ms，
        // 说明系统侧消费本来就是成簇的，阈值太小会周期性触发裁剪 → 把声音切碎）
        private static final int TRIM_MAX_FRAMES = 9600;    // 200ms @48k
        private static final int TRIM_KEEP_FRAMES = 5760;   // 120ms @48k
        private long lastTrimLogMs = 0L;
        private long droppedFrames = 0;
        /** 这一路额外的延迟水位（帧）。>0 时队列里恒定压着这么多静音，数据整体推后。 */
        private int latencyFrames = 0;

        Track(int gainPct) {
            this.gainPct = Math.max(0, Math.min(100, gainPct));
            // 环形缓冲本身不需要很大：正常只占用 10~30ms，超出的部分会被裁剪掉
            this.ring = new short[48000 * 2];
        }

        /**
         * 把这一路的水位调到 frames 帧：不够就补静音（延迟变大），多了就丢掉最旧的帧（延迟变小）。
         * 混音端按实时速度取走，所以水位稳定在 frames 帧 = 这一路被推迟 frames/48 ms。
         */
        void setLatencyFrames(int frames) {
            frames = Math.max(0, frames);
            synchronized (lock) {
                latencyFrames = frames;
                int pending = count / 2;
                if (pending < frames) {
                    int add = frames - pending;
                    short[] zeros = new short[add * 2];
                    if (count + zeros.length > ring.length) {
                        int drop = count + zeros.length - ring.length;
                        drop += drop & 1;
                        if (drop > count) drop = count;
                        head = (head + drop) % ring.length;
                        count -= drop;
                    }
                    for (int i = 0; i < zeros.length; i++) {
                        ring[(head + count + i) % ring.length] = 0;
                    }
                    count += zeros.length;
                } else if (pending > frames) {
                    int drop = (pending - frames) * 2;
                    drop += drop & 1;
                    if (drop > count) drop = count;
                    head = (head + drop) % ring.length;
                    count -= drop;
                }
            }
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
                // 积压超过上限：丢掉最旧的帧，只保留最新的一小段 —— 延迟封顶，体感 0 延迟
                int trimMax = Math.max(TRIM_MAX_FRAMES, latencyFrames + 4800);
                int trimKeep = Math.max(TRIM_KEEP_FRAMES, latencyFrames + 2400);
                if (count > trimMax * 2) {
                    int keep = trimKeep * 2;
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
