package com.micloop.app.daemon;

/**
 * 谱减降噪（纯 Java 实现，参考 MeowMic 的降噪链路）。
 *
 * MeowMic 桌面版用 RNNoise / DeepFilterNet 神经网络模型；Android 端不引入原生模型库，
 * 这里用同样「分析 → 噪声估计 → 掩蔽 → 重建」的谱减法完成降噪，
 * 再配合 MeowMic 的噪声门（NoiseGate）一起工作，参数与强度映射保持一致。
 *
 * 处理规格：48kHz、双声道、帧长 1024、50% 重叠（hop 512），汉宁窗。
 * 每路输出与输入严格同样本数（不足处补静音），不会改变外层 20ms 分块节奏。
 */
final class SpectralDenoiser {

    private static final int N = 1024;
    private static final int HOP = 512;
    private static final int BINS = N / 2 + 1;

    private final double[] window = new double[N];
    private final double[] gainPrev = new double[BINS];
    private final double[] noisePow = new double[BINS];
    private boolean noiseInit = false;

    private final double[] pendL = new double[HOP];
    private final double[] pendR = new double[HOP];
    private int pendCount = 0;

    private final double[] histL = new double[N];
    private final double[] histR = new double[N];
    private final double[] olaL = new double[N];
    private final double[] olaR = new double[N];

    private final double[] reL = new double[N];
    private final double[] imL = new double[N];
    private final double[] reR = new double[N];
    private final double[] imR = new double[N];

    /** 复用的工作缓冲，避免音频线程频繁分配内存。 */
    private final double[] powBuf = new double[BINS];
    private final double[] gainBuf = new double[BINS];
    private float[] tmpOut = null;

    /** 与谱减输出对齐的 1 个 hop 延迟线：输出队列暂时没有数据时用它顶上，避免断音。 */
    private final double[] dryL = new double[HOP];
    private final double[] dryR = new double[HOP];
    private int dryPos = 0;

    /** 输出队列（每声道），容量 4 个 hop。 */
    private final double[] qL = new double[HOP * 4];
    private final double[] qR = new double[HOP * 4];
    private int qHead = 0;
    private int qCount = 0;

    private volatile float level = 0.7f;
    private volatile boolean enabled = true;

    SpectralDenoiser(float level) {
        this.level = clamp(level);
        for (int i = 0; i < N; i++) {
            window[i] = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (N - 1));
        }
        for (int i = 0; i < BINS; i++) {
            gainPrev[i] = 1.0;
            noisePow[i] = 1e-10;
        }
    }

    private static float clamp(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    void setLevel(float level) {
        this.level = clamp(level);
    }

    void setEnabled(boolean on) {
        if (on != enabled) {
            enabled = on;
            reset();
        }
    }

    void reset() {
        pendCount = 0;
        qHead = 0;
        qCount = 0;
        dryPos = 0;
        java.util.Arrays.fill(histL, 0);
        java.util.Arrays.fill(histR, 0);
        java.util.Arrays.fill(olaL, 0);
        java.util.Arrays.fill(olaR, 0);
        java.util.Arrays.fill(dryL, 0);
        java.util.Arrays.fill(dryR, 0);
        java.util.Arrays.fill(gainPrev, 1.0);
        java.util.Arrays.fill(noisePow, 1e-10);
        noiseInit = false;
    }

    /**
     * 就地处理交错双声道 PCM（float，归一化 [-1,1]）。
     * 输出与输入长度一致。
     */
    void process(float[] interleaved, int frames) {
        if (!enabled) return;
        if (level <= 0.001f) return;
        if (tmpOut == null || tmpOut.length < frames * 2) {
            tmpOut = new float[frames * 2];
        }
        float[] out = tmpOut;
        for (int i = 0; i < frames; i++) {
            // 延迟线：始终保存「一个 hop 之前」的干声，与谱减输出的时间轴对齐
            double dl = dryL[dryPos];
            double dr = dryR[dryPos];
            dryL[dryPos] = interleaved[i * 2];
            dryR[dryPos] = interleaved[i * 2 + 1];
            dryPos++;
            if (dryPos == HOP) dryPos = 0;

            pendL[pendCount] = interleaved[i * 2];
            pendR[pendCount] = interleaved[i * 2 + 1];
            pendCount++;
            if (pendCount == HOP) {
                processHop();
                pendCount = 0;
            }
            if (qCount > 0) {
                out[i * 2] = (float) qL[qHead];
                out[i * 2 + 1] = (float) qR[qHead];
                qHead = (qHead + 1) % qL.length;
                qCount--;
            } else {
                out[i * 2] = (float) dl;
                out[i * 2 + 1] = (float) dr;
            }
        }
        System.arraycopy(out, 0, interleaved, 0, frames * 2);
    }

    private void processHop() {
        // 1) 滑动窗口
        System.arraycopy(histL, HOP, histL, 0, N - HOP);
        System.arraycopy(histR, HOP, histR, 0, N - HOP);
        System.arraycopy(pendL, 0, histL, N - HOP, HOP);
        System.arraycopy(pendR, 0, histR, N - HOP, HOP);

        // 2) 加窗 + FFT
        for (int i = 0; i < N; i++) {
            reL[i] = histL[i] * window[i];
            imL[i] = 0;
            reR[i] = histR[i] * window[i];
            imR[i] = 0;
        }
        fft(reL, imL, false);
        fft(reR, imR, false);

        // 3) 噪声谱估计（缓慢上升 / 快速下降）
        double[] pow = powBuf;
        for (int b = 0; b < BINS; b++) {
            pow[b] = reL[b] * reL[b] + imL[b] * imL[b] + reR[b] * reR[b] + imR[b] * imR[b];
        }
        if (!noiseInit) {
            // 起始时把噪声谱压到很低，避免把开头的声音（可能是音乐）直接当成噪声削掉
            for (int b = 0; b < BINS; b++) {
                noisePow[b] = Math.max(noisePow[b], pow[b] * 1e-3);
            }
            noiseInit = true;
        } else {
            for (int b = 0; b < BINS; b++) {
                if (pow[b] < noisePow[b]) {
                    // 突然安静：快速把噪声谱拉低，避免压掉后面对话
                    noisePow[b] = noisePow[b] * 0.65 + pow[b] * 0.35;
                } else {
                    // 缓慢上升：只有持续存在的稳态噪声才会被估进噪声谱
                    noisePow[b] = noisePow[b] * 0.995 + pow[b] * 0.005;
                }
            }
        }

        // 4) 谱减掩蔽（过减系数 / 谱底随强度变化，并做时频平滑）
        double lv = level;
        double alpha = 1.1 + 2.2 * lv;
        double floor = 0.30 - 0.27 * lv;
        double[] gain = gainBuf;
        for (int b = 0; b < BINS; b++) {
            double r = noisePow[b] / (pow[b] + 1e-12);
            double g = 1.0 - alpha * r;
            if (g < floor) g = floor;
            if (g > 1.0) g = 1.0;
            gain[b] = gainPrev[b] * 0.55 + g * 0.45;
        }
        // 频率方向 3 点平滑，抑制音乐噪声
        for (int b = 0; b < BINS; b++) {
            double s = gain[b];
            double sum = s;
            int cnt = 1;
            if (b > 0) { sum += gain[b - 1]; cnt++; }
            if (b < BINS - 1) { sum += gain[b + 1]; cnt++; }
            gainPrev[b] = sum / cnt;
        }

        // 5) 应用掩蔽 + IFFT
        for (int b = 0; b < BINS; b++) {
            double g = gainPrev[b];
            reL[b] *= g; imL[b] *= g;
            reR[b] *= g; imR[b] *= g;
            if (b > 0 && b < N - b) {
                reL[N - b] *= g; imL[N - b] *= g;
                reR[N - b] *= g; imR[N - b] *= g;
            }
        }
        fft(reL, imL, true);
        fft(reR, imR, true);

        // 6) 重叠相加（汉宁窗 50% 重叠，归一化 1/1.5）
        for (int i = 0; i < N; i++) {
            olaL[i] += reL[i];
            olaR[i] += reR[i];
        }
        for (int i = 0; i < HOP; i++) {
            double dl = olaL[i] / 1.5;
            double dr = olaR[i] / 1.5;
            // 强度混合：保留一部分原始声音，听感更自然
            double mixL = histL[i] * (1.0 - lv) + dl * lv;
            double mixR = histR[i] * (1.0 - lv) + dr * lv;
            push(mixL, mixR);
        }
        System.arraycopy(olaL, HOP, olaL, 0, N - HOP);
        System.arraycopy(olaR, HOP, olaR, 0, N - HOP);
        java.util.Arrays.fill(olaL, N - HOP, N, 0);
        java.util.Arrays.fill(olaR, N - HOP, N, 0);
    }

    private void push(double l, double r) {
        if (qCount >= qL.length) {
            // 队列满：丢弃最旧的一个样本，保持低延迟
            qHead = (qHead + 1) % qL.length;
            qCount--;
        }
        int tail = (qHead + qCount) % qL.length;
        qL[tail] = l;
        qR[tail] = r;
        qCount++;
    }

    // ------------------------------------------------------------ FFT

    private static void fft(double[] re, double[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j &= ~bit;
            j |= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = 2.0 * Math.PI / len * (inverse ? 1.0 : -1.0);
            double wlenR = Math.cos(ang);
            double wlenI = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double wr = 1.0;
                double wi = 0.0;
                int half = len / 2;
                for (int j = 0; j < half; j++) {
                    int u = i + j;
                    int v = i + j + half;
                    double tr = re[v] * wr - im[v] * wi;
                    double ti = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - tr;
                    im[v] = im[u] - ti;
                    re[u] += tr;
                    im[u] += ti;
                    double nwr = wr * wlenR - wi * wlenI;
                    wi = wr * wlenI + wi * wlenR;
                    wr = nwr;
                }
            }
        }
        if (inverse) {
            for (int i = 0; i < n; i++) {
                re[i] /= n;
                im[i] /= n;
            }
        }
    }
}
