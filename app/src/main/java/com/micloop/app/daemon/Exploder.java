package com.micloop.app.daemon;

/**
 * 炸麦（爆炸模式）效果器 —— 逐条移植 MeowMic 的 explode.rs：
 *   0 经典爆音  Classic：方波失真 + 音量放大
 *   1 电流声    Electric：高频方波调制 + 噪音门限
 *   2 破音      Distortion：削波失真
 *   3 白噪音    WhiteNoise：均匀噪音叠加
 *   4 机器人    Robot：ring modulation
 *   5 恶魔声    Demon：ring modulation + 软削波 + 延迟回声
 *   6 回音      Echo：多重延迟回声
 *
 * 与 Rust 原版一致，模块内部使用 i16 范围（±32767）的浮点样本；
 * 外层负责 normalized ↔ i16 的换算（见 DspChain）。
 */
final class Exploder {

    static final int EFFECT_CLASSIC = 0;
    static final int EFFECT_ELECTRIC = 1;
    static final int EFFECT_DISTORTION = 2;
    static final int EFFECT_WHITE_NOISE = 3;
    static final int EFFECT_ROBOT = 4;
    static final int EFFECT_DEMON = 5;
    static final int EFFECT_ECHO = 6;

    private static final int DELAY_LEN = 24000; // 500ms @ 48kHz
    private static final double SAMPLE_RATE = 48000.0;

    private final double[] delayL = new double[DELAY_LEN];
    private final double[] delayR = new double[DELAY_LEN];
    private int delayPos = 0;
    private int lastEffect = 0;
    private int noiseState = 12345;
    /** 连续相位计数器：避免每 20ms 分块重置相位造成咔哒声。 */
    private long phase = 0;
    private volatile int effect = EFFECT_CLASSIC;
    private volatile double intensity = 50.0;
    private volatile boolean enabled = false;

    void setEnabled(boolean on) {
        if (on != enabled) {
            enabled = on;
            clearDelay();
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    void setIntensity(int value) {
        intensity = Math.max(1, Math.min(100, value));
    }

    void setEffect(int value) {
        int v = Math.max(0, Math.min(6, value));
        if (v != effect) {
            effect = v;
            clearDelay();
        }
    }

    private void clearDelay() {
        java.util.Arrays.fill(delayL, 0);
        java.util.Arrays.fill(delayR, 0);
        delayPos = 0;
    }

    private double nextNoise() {
        noiseState = noiseState * 1103515245 + 12345;
        int val = (noiseState >>> 16) & 0x7FFF;
        return (val / 16384.0) - 1.0;
    }

    /**
     * 就地处理双声道 i16 范围样本。
     * samples 交错存放 L,R，frames 为帧数。
     */
    void process(double[] samples, int frames) {
        if (!enabled) {
            clearDelay();
            return;
        }
        double intensityNow = intensity;
        int fx = effect;
        if (fx != lastEffect) {
            clearDelay();
            lastEffect = fx;
        }
        switch (fx) {
            case EFFECT_ELECTRIC:
                processElectric(samples, frames, intensityNow);
                break;
            case EFFECT_DISTORTION:
                processDistortion(samples, frames, intensityNow);
                break;
            case EFFECT_WHITE_NOISE:
                processWhiteNoise(samples, frames, intensityNow);
                break;
            case EFFECT_ROBOT:
                processRobot(samples, frames, intensityNow);
                break;
            case EFFECT_DEMON:
                processDemon(samples, frames, intensityNow);
                break;
            case EFFECT_ECHO:
                processEcho(samples, frames, intensityNow);
                break;
            case EFFECT_CLASSIC:
            default:
                processClassic(samples, frames, intensityNow);
                break;
        }
    }

    /** 经典爆音：方波失真 + 音量放大 */
    private void processClassic(double[] s, int frames, double intensity) {
        double mapped = 50.0 + intensity * 0.5;
        double gain = 1.0 + Math.pow(mapped / 100.0, 0.6) * 49.0;
        double clip = 32000.0 - Math.pow(mapped / 100.0, 1.5) * 31800.0;
        for (int i = 0; i < frames * 2; i++) {
            double boosted = s[i] * gain;
            double clipped = Math.max(-clip, Math.min(clip, boosted));
            s[i] = clipped / clip * 32767.0;
        }
    }

    /** 电流声：高频方波调制 + 噪音门限（滋滋声） */
    private void processElectric(double[] s, int frames, double intensity) {
        double mix = intensity / 100.0;
        double modFreq = 1000.0 + mix * 2000.0;
        double modAmount = 0.5 + mix * 0.5;
        double gateThreshold = 2000.0 - mix * 1500.0;
        double noiseInject = mix * 6000.0;
        for (int f = 0; f < frames; f++) {
            double t = (phase + f) / SAMPLE_RATE;
            double square = Math.sin(modFreq * t) > 0.0 ? 1.0 : -1.0;
            for (int ch = 0; ch < 2; ch++) {
                int i = f * 2 + ch;
                double v = s[i];
                double modulated = v * (1.0 - modAmount + modAmount * square);
                double noise = Math.abs(v) < gateThreshold ? nextNoise() * noiseInject : 0.0;
                s[i] = Math.max(-32767.0, Math.min(32767.0, modulated + noise));
            }
        }
        phase += frames;
    }

    /** 破音：削波失真，音量适中 */
    private void processDistortion(double[] s, int frames, double intensity) {
        double threshold = 32767.0 - (intensity / 100.0) * 28000.0;
        double gain = 1.0 + (intensity / 100.0) * 3.0;
        for (int i = 0; i < frames * 2; i++) {
            double boosted = s[i] * gain;
            if (Math.abs(boosted) > threshold) {
                double sign = boosted >= 0.0 ? 1.0 : -1.0;
                double excess = Math.abs(boosted) - threshold;
                double compressed = threshold + excess * 0.1;
                s[i] = sign * compressed;
            } else {
                s[i] = boosted;
            }
        }
    }

    /** 白噪音：均匀噪音叠加（像收音机无信号） */
    private void processWhiteNoise(double[] s, int frames, double intensity) {
        double noiseAmount = intensity / 100.0 * 12000.0;
        for (int i = 0; i < frames * 2; i++) {
            double noise = nextNoise() * noiseAmount;
            double mixed = s[i] * 0.5 + noise * 0.5;
            s[i] = Math.max(-32767.0, Math.min(32767.0, mixed));
        }
    }

    /** 机器人声：金属质感变声（ring modulation） */
    private void processRobot(double[] s, int frames, double intensity) {
        double modFreq = 50.0 + (intensity / 100.0) * 150.0;
        double modAmount = intensity / 100.0;
        for (int f = 0; f < frames; f++) {
            double t = (phase + f) / SAMPLE_RATE;
            double modulator = Math.sin(2.0 * Math.PI * modFreq * t);
            double factor = 1.0 - modAmount + modAmount * modulator;
            for (int ch = 0; ch < 2; ch++) {
                int i = f * 2 + ch;
                s[i] = Math.max(-32767.0, Math.min(32767.0, s[i] * factor));
            }
        }
        phase += frames;
    }

    /** 回音：简单延迟回声，强度控制延迟时间和反馈量 */
    private void processEcho(double[] s, int frames, double intensity) {
        double mix = Math.min(intensity / 60.0, 1.0);
        if (mix < 0.05) return;
        double delayMs = 10.0 + mix * 70.0;
        int delaySamples = Math.min((int) (delayMs / 1000.0 * 48000.0), DELAY_LEN - 1);
        double feedback = mix * 0.4;
        double wetGain = mix * 0.8;
        for (int f = 0; f < frames; f++) {
            int readPos = (delayPos + DELAY_LEN - delaySamples) % DELAY_LEN;
            for (int ch = 0; ch < 2; ch++) {
                double[] delay = ch == 0 ? delayL : delayR;
                int i = f * 2 + ch;
                double v = s[i];
                double delayed = delay[readPos];
                delay[delayPos] = v + delayed * feedback;
                s[i] = Math.max(-32767.0, Math.min(32767.0, v + delayed * wetGain));
            }
            delayPos = (delayPos + 1) % DELAY_LEN;
        }
    }

    /** 恶魔声：低沉沙哑 + 金属质感 + 延迟回声 */
    private void processDemon(double[] s, int frames, double intensity) {
        double mix = intensity / 100.0;
        double modFreq = 30.0 + mix * 40.0;
        double ringMix = 0.3 + mix * 0.4;
        double delayMs = 30.0 + mix * 20.0;
        int delaySamples = Math.min((int) (delayMs / 1000.0 * SAMPLE_RATE), DELAY_LEN - 1);
        double feedback = 0.2 + mix * 0.3;
        double delayMix = 0.15 + mix * 0.25;
        double drive = 1.0 + mix * 2.0;
        for (int f = 0; f < frames; f++) {
            double t = (phase + f) / SAMPLE_RATE;
            double modulator = Math.sin(2.0 * Math.PI * modFreq * t);
            int readPos = (delayPos + DELAY_LEN - delaySamples) % DELAY_LEN;
            for (int ch = 0; ch < 2; ch++) {
                double[] delay = ch == 0 ? delayL : delayR;
                int i = f * 2 + ch;
                double v = s[i];
                double ringOut = v * ((1.0 - ringMix) + ringMix * modulator);
                double driven = ringOut * drive;
                double distorted;
                if (driven > 8000.0) {
                    distorted = 8000.0 + (driven - 8000.0) * 0.2;
                } else if (driven < -8000.0) {
                    distorted = -8000.0 + (driven + 8000.0) * 0.2;
                } else {
                    distorted = driven;
                }
                double delayed = delay[readPos];
                delay[delayPos] = distorted + delayed * feedback;
                s[i] = Math.max(-32767.0, Math.min(32767.0,
                        distorted * (1.0 - delayMix) + delayed * delayMix));
            }
            delayPos = (delayPos + 1) % DELAY_LEN;
        }
        phase += frames;
    }
}
