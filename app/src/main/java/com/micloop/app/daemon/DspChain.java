package com.micloop.app.daemon;

/**
 * 混音后的声音处理链（顺序与 MeowMic audio_engine.rs 一致）：
 *
 *   降噪（谱减） → 噪声门（NoiseGate） → 炸麦（Explode） → 软限幅（炸麦开启时跳过） → 80Hz 高通
 *
 * 用户要求「同时开启时先算降噪再算炸麦」，正好对应 MeowMic 的处理顺序：
 * 降噪在前，底噪先被压掉，再进炸麦，避免杂音被炸麦放大成刺耳的爆音。
 *
 * 输入是麦克风这一路的 20ms / 48kHz / 立体声 16-bit PCM（3840 字节）。
 */
final class DspChain {

    private final SpectralDenoiser denoiser;
    private final Exploder exploder;
    private final NoiseGate gate = new NoiseGate();
    private final SoftLimiter limiter = new SoftLimiter();
    private final HighPassFilter hpfL = new HighPassFilter(80.0, 48000.0);
    private final HighPassFilter hpfR = new HighPassFilter(80.0, 48000.0);

    private final float[] work;
    private final double[] wide;
    private final int frames;

    private volatile boolean denoiseEnabled;
    private volatile int denoiseLevel;
    private volatile boolean explodeEnabled;
    private volatile int explodeLevel;
    private volatile int explodeEffect;

    DspChain(boolean denoiseOn, int denoiseLevel, boolean explodeOn, int explodeLevel, int explodeEffect, int frames) {
        this.frames = frames;
        this.work = new float[frames * 2];
        this.wide = new double[frames * 2];
        this.denoiseLevel = clampPct(denoiseLevel);
        this.denoiseEnabled = denoiseOn;
        this.explodeLevel = Math.max(1, Math.min(100, explodeLevel));
        this.explodeEffect = Math.max(0, Math.min(6, explodeEffect));
        this.explodeEnabled = explodeOn;

        this.denoiser = new SpectralDenoiser(this.denoiseLevel / 100f);
        this.denoiser.setEnabled(denoiseOn);
        this.exploder = new Exploder();
        this.exploder.setIntensity(this.explodeLevel);
        this.exploder.setEffect(this.explodeEffect);
        this.exploder.setEnabled(explodeOn);
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    void setDenoise(boolean on, int level) {
        this.denoiseLevel = clampPct(level);
        this.denoiseEnabled = on;
        this.denoiser.setLevel(this.denoiseLevel / 100f);
        this.denoiser.setEnabled(on);
    }

    void setExplode(boolean on, int level, int effect) {
        this.explodeLevel = Math.max(1, Math.min(100, level));
        this.explodeEffect = Math.max(0, Math.min(6, effect));
        this.explodeEnabled = on;
        this.exploder.setIntensity(this.explodeLevel);
        this.exploder.setEffect(this.explodeEffect);
        this.exploder.setEnabled(on);
    }

    /** 当前降噪强度（0-100），关麦时用来暂存/恢复。 */
    int denoiseLevel() {
        return denoiseLevel;
    }

    /** 当前炸麦强度（1-100）。 */
    int explodeLevel() {
        return explodeLevel;
    }

    /** 当前炸麦效果下标（0-6）。 */
    int explodeEffect() {
        return explodeEffect;
    }

    boolean isDenoiseEnabled() {
        return denoiseEnabled;
    }

    boolean isExplodeEnabled() {
        return explodeEnabled;
    }

    String describe() {
        return "denoise=" + (denoiseEnabled ? ("1/" + denoiseLevel) : "0")
                + " explode=" + (explodeEnabled ? ("1/" + explodeLevel + "/" + explodeEffect) : "0");
    }

    /** 只处理前 len 字节（麦克风读到的长度通常小于缓冲区）。 */
    synchronized void process(byte[] pcm, int len) {
        int frames = Math.min(this.frames, Math.max(0, len) / 4);
        if (frames <= 0) return;

        // 降噪、炸麦都没开：完全直通（不做 float 转换、不做软限幅），保持原始音质
        if (!denoiseEnabled && !explodeEnabled) return;

        // 0) 16-bit → normalized float
        for (int i = 0; i < frames * 2; i++) {
            int lo = pcm[i * 2] & 0xff;
            int hi = pcm[i * 2 + 1];
            work[i] = (short) (lo | (hi << 8)) / 32768f;
        }

        // 1) 降噪（谱减）
        if (denoiseEnabled) {
            denoiser.process(work, frames);

            // 2) 噪声门：阈值与 MeowMic 一致（0.001 + suppress * 0.009）
            gate.setThreshold((float) (0.001 + (denoiseLevel / 100.0) * 0.009));
            gate.process(work, frames);

            for (int i = 0; i < frames * 2; i++) {
                float v = work[i];
                if (!Float.isFinite(v) || Math.abs(v) < 1e-10f) work[i] = 0f;
            }
        }

        // 3) 炸麦：换算到 i16 范围再处理（与 MeowMic 一致）
        if (explodeEnabled) {
            for (int i = 0; i < frames * 2; i++) {
                wide[i] = work[i] * 32767.0;
            }
            exploder.process(wide, frames);
            for (int i = 0; i < frames * 2; i++) {
                double v = wide[i] / 32767.0;
                work[i] = (float) (Double.isFinite(v) ? v : 0.0);
            }
        }

        // 4) 软限幅（炸麦开启时跳过，保留炸麦本身的失真）
        if (!explodeEnabled) {
            limiter.process(work, frames);
        } else {
            for (int i = 0; i < frames * 2; i++) {
                if (!Float.isFinite(work[i])) work[i] = 0f;
            }
        }

        // 5) 80Hz 高通（切掉低频隆隆声 / 直流偏移）
        hpfL.processChannel(work, frames, 0);
        hpfR.processChannel(work, frames, 1);

        // 6) normalized → 16-bit
        for (int i = 0; i < frames * 2; i++) {
            float v = work[i];
            if (!Float.isFinite(v)) v = 0f;
            if (v > 0.999969f) v = 0.999969f;
            else if (v < -1f) v = -1f;
            int s = Math.round(v * 32768f);
            if (s > 32767) s = 32767;
            else if (s < -32768) s = -32768;
            pcm[i * 2] = (byte) s;
            pcm[i * 2 + 1] = (byte) (s >> 8);
        }
    }

    // ------------------------------------------------------------ 子模块（移植自 MeowMic dsp/）

    /** 噪声门：低于阈值平滑衰减，attack 0.15 / release 0.03（按 5ms 子块计算，贴近 MeowMic 的帧率）。 */
    static final class NoiseGate {
        private float state = 1.0f;
        private float threshold = 0.01f;
        private static final float ATTACK = 0.15f;
        private static final float RELEASE = 0.03f;
        private static final int SUB_FRAMES = 240; // 5ms @48kHz

        void setThreshold(float t) {
            threshold = t;
        }

        void process(float[] frame, int frames) {
            for (int start = 0; start < frames; start += SUB_FRAMES) {
                int end = Math.min(frames, start + SUB_FRAMES);
                int n = (end - start) * 2;
                double sum = 0;
                for (int f = start; f < end; f++) {
                    sum += frame[f * 2] * (double) frame[f * 2];
                    sum += frame[f * 2 + 1] * (double) frame[f * 2 + 1];
                }
                float rms = (float) Math.sqrt(sum / n);
                float target = rms > threshold ? 1.0f : 0.0f;
                float speed = target > state ? ATTACK : RELEASE;
                state += (target - state) * speed;
                if (state < 0.99f) {
                    for (int f = start; f < end; f++) {
                        frame[f * 2] *= state;
                        frame[f * 2 + 1] *= state;
                    }
                }
            }
        }
    }

    /** 软限幅：阈值 0.73、压缩比 10:1、硬限 0.92。 */
    static final class SoftLimiter {
        private static final float THRESHOLD = 0.73f;
        private static final float RATIO = 10.0f;
        private static final float HARD_LIMIT = 0.92f;

        void process(float[] frame, int frames) {
            int n = frames * 2;
            for (int i = 0; i < n; i++) {
                float v = frame[i];
                if (!Float.isFinite(v)) {
                    frame[i] = 0f;
                    continue;
                }
                float abs = Math.abs(v);
                if (abs > THRESHOLD) {
                    float compressed = THRESHOLD + (abs - THRESHOLD) / RATIO;
                    float sign = v >= 0 ? 1f : -1f;
                    frame[i] = sign * Math.min(compressed, HARD_LIMIT);
                }
            }
        }
    }

    /** 一阶 IIR 高通：y[n] = α * (y[n-1] + x[n] - x[n-1])。 */
    static final class HighPassFilter {
        private double xPrev = 0.0;
        private double yPrev = 0.0;
        private final double alpha;

        HighPassFilter(double cutoffHz, double sampleRate) {
            double rc = 1.0 / (2.0 * Math.PI * cutoffHz);
            double dt = 1.0 / sampleRate;
            alpha = rc / (rc + dt);
        }

        void processChannel(float[] frame, int frames, int channel) {
            for (int f = 0; f < frames; f++) {
                int i = f * 2 + channel;
                double x = frame[i];
                double y = alpha * (yPrev + x - xPrev);
                frame[i] = (float) y;
                xPrev = x;
                yPrev = y;
            }
            if (!Double.isFinite(xPrev) || Math.abs(xPrev) < 1e-10) xPrev = 0;
            if (!Double.isFinite(yPrev) || Math.abs(yPrev) < 1e-10) yPrev = 0;
        }
    }
}
