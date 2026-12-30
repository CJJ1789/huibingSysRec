package com.micloop.app.daemon;

import android.content.Context;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Process;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次内录会话：按 MeKit 的方式分别为每个目标注册注入策略、为每个来源注册采集策略，
 * 采集到的多路声音（每个来源应用可单独设音量、本地音频、可选的真实麦克风）
 * 先进入 Mixer 软件混音，再统一写入目标的虚拟麦克风。
 */
final class MicSession {

    static final int SAMPLE_RATE = AudioApi.SAMPLE_RATE;
    static final int CHUNK_BYTES = Mixer.OUT_BYTES;   // 3840 = 20ms 立体声 16-bit
    /** 每次采集读 20ms（960 帧），和 Mixer 输出块 / 注入写块保持一致（与 GlassMic 相同）。 */
    static final int CAPTURE_FRAMES = 960;
    /** 每个麦克风归属在没有任何非零样本时试多久就换下一个（秒）。 */
    private static final int SECONDS_PER_ATTRIBUTION = 3;

    final Context context;
    final AudioApi api;
    final Mixer mixer = new Mixer();
    /** 降噪 / 炸麦只作用在真实麦克风这一路上，混音结果不再过 DSP。 */
    final DspChain micDsp;

    final List<AudioApi.TargetHandle> targets = new ArrayList<AudioApi.TargetHandle>();
    final List<Capture> captures = new ArrayList<Capture>();
    final List<String> warnings = new ArrayList<String>();

    final PcmMusicSource music;

    private final Object micLock = new Object();
    private MicSource micSource;
    private volatile int micGainPct = 100;
    /** 真实麦克风这一路自己的额外延迟（毫秒）。 */
    private volatile int micLatencyMs = 0;

    volatile boolean running = true;
    private volatile boolean firstWritePublished = false;
    private volatile long writtenBytes = 0;
    private volatile boolean writeErrorLogged = false;
    private volatile boolean dspErrorLogged = false;
    // 关麦时暂存的效果状态，重开麦时原样恢复
    private volatile boolean hadDenoise = false;
    private volatile boolean hadExplode = false;
    private volatile int denoisePct = 100;
    private volatile int explodePct = 100;
    private volatile int explodeFx = 0;
    private Thread writerThread;

    MicSession(Context context, int[] targetUids, int[] targetLatencyMs,
               int[] sourceUids, int[] sourceGains, int[] sourceLatencyMs, int micLatencyMs,
               String musicPath, boolean loop, int musicGainPct,
               boolean micEnabled, int micGainPct,
               boolean denoiseEnabled, int denoiseLevel,
               boolean explodeEnabled, int explodeLevel, int explodeEffect) throws Exception {
        this.context = context;
        this.api = AudioApi.create(context);
        this.micGainPct = clamp(micGainPct);
        this.micLatencyMs = Math.max(0, Math.min(MAX_LATENCY_MS_VALUE, micLatencyMs));
        this.micDsp = new DspChain(denoiseEnabled, denoiseLevel, explodeEnabled, explodeLevel,
                explodeEffect, CAPTURE_FRAMES);
        MicServerMain.logLine("AudioApi 就绪: " + api.describe());
        MicServerMain.logLine("麦克风 DSP（只作用于麦克风）: " + micDsp.describe());

        // 1) 目标：每个目标一条独立的注入 AudioPolicy + AudioTrack（MeKit 单目标链路）
        for (int ti = 0; ti < targetUids.length; ti++) {
            int uid = targetUids[ti];
            if (uid <= 0) continue;
            int ms = targetLatencyMs != null && ti < targetLatencyMs.length ? targetLatencyMs[ti] : 40;
            int frames = framesForLatency(ms);
            try {
                AudioApi.TargetHandle h = api.openTarget(uid, frames);
                targets.add(h);
                MicServerMain.logLine("目标 uid=" + uid + " 注入缓冲=" + frames + " 帧("
                        + (frames * 1000 / SAMPLE_RATE) + "ms)");
            } catch (Throwable t) {
                MicServerMain.logLine("目标 uid=" + uid + " 打开失败: " + MicServerMain.brief(t));
                warnings.add("target " + uid + ": " + MicServerMain.brief(t));
            }
        }
        if (targets.isEmpty()) {
            throw new IllegalStateException("没有可用的目标注入通道: "
                    + (warnings.isEmpty() ? "无目标" : warnings.get(0)));
        }

        // 2) 来源：每个来源单独一条 MeKit 采集策略 + REMOTE_SUBMIX AudioRecord
        for (int i = 0; i < sourceUids.length; i++) {
            int uid = sourceUids[i];
            if (uid <= 0) continue;
            int gain = i < sourceGains.length ? clamp(sourceGains[i]) : 100;
            int latMs = sourceLatencyMs != null && i < sourceLatencyMs.length
                    ? Math.max(0, Math.min(MAX_LATENCY_MS_VALUE, sourceLatencyMs[i])) : 0;
            try {
                AudioApi.CaptureHandle h = api.openCapture(uid);
                Capture c = new Capture(h, gain, latMs);
                captures.add(c);
            } catch (Throwable t) {
                MicServerMain.logLine("来源 uid=" + uid + " 打开失败: " + MicServerMain.brief(t));
                warnings.add("source " + uid + ": " + MicServerMain.brief(t));
            }
        }

        if (musicPath != null && musicPath.length() > 0 && new File(musicPath).isFile()) {
            Mixer.Track track = mixer.newTrack(clamp(musicGainPct));
            music = new PcmMusicSource(musicPath, loop, mixer, this, track);
        } else {
            music = null;
        }

        // 3) 可选真实麦克风：按需创建，开启后再 start
        if (micEnabled) {
            micSource = new MicSource(this, micGainPct);
        }
        MicServerMain.logLine("音源延迟: " + latencySummary(sourceUids, sourceLatencyMs)
                + " 麦克风=" + micLatencyMs + "ms 目标注入缓冲="
                + (targetLatencyMs != null && targetLatencyMs.length > 0 ? targetLatencyMs[0] : 40) + "ms");
    }

    private static String latencySummary(int[] uids, int[] latMs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < uids.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(uids[i]).append('=');
            sb.append(latMs != null && i < latMs.length ? latMs[i] : 0).append("ms");
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private static int clamp(int pct) {
        return Math.max(0, Math.min(100, pct));
    }

    /** 毫秒 → 注入缓冲帧数（48kHz）。10–200ms，最小 480 帧（10ms）。 */
    static int framesForLatency(int ms) {
        int v = Math.max(10, Math.min(200, ms));
        return v * SAMPLE_RATE / 1000;
    }

    /** 每一路音源延迟的上限（毫秒）。 */
    static final int MAX_LATENCY_MS_VALUE = 200;

    /** 毫秒 → 这一路要压住的帧数（48kHz）。 */
    static int framesForSourceLatency(int ms) {
        int v = Math.max(0, Math.min(MAX_LATENCY_MS_VALUE, ms));
        return v * SAMPLE_RATE / 1000;
    }

    /** 运行中改某一路音源的额外延迟：补静音或丢旧帧，不重建会话。 */
    void setSourceLatency(int uid, int ms) {
        int frames = framesForSourceLatency(ms);
        int hit = 0;
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            if (c.handle.uid != uid) continue;
            try {
                c.track.setLatencyFrames(frames);
                hit++;
                MicServerMain.logLine("来源 uid=" + uid + " 延迟改为 " + ms + "ms(" + frames
                        + " 帧)，当前水位=" + c.track.pendingFrames() + " 帧");
            } catch (Throwable t) {
                MicServerMain.logLine("来源 uid=" + uid + " 改延迟失败: " + MicServerMain.brief(t));
            }
        }
        MicServerMain.logLine("SRCLAT uid=" + uid + " " + ms + "ms hit=" + hit);
    }

    /** 真实麦克风这一路的额外延迟。 */
    void setMicLatency(int ms) {
        micLatencyMs = Math.max(0, Math.min(MAX_LATENCY_MS_VALUE, ms));
        synchronized (micLock) {
            if (micSource != null) micSource.applyLatency(micLatencyMs);
        }
        MicServerMain.logLine("麦克风延迟=" + micLatencyMs + "ms");
    }

    // ------------------------------------------------------------ 运行时调节

    void setMusicGain(int pct) {
        pct = clamp(pct);
        if (music != null) music.setGain(pct);
        MicServerMain.logLine("音乐音量=" + pct);
    }

    void setSourceGain(int uid, int pct) {
        pct = clamp(pct);
        int hit = 0;
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            if (c.handle.uid == uid) {
                c.setGain(pct);
                hit++;
            }
        }
        MicServerMain.logLine("来源 uid=" + uid + " 音量=" + pct + " hit=" + hit);
    }

    void setMicGain(int pct) {
        pct = clamp(pct);
        micGainPct = pct;
        MicSource ms = micSource;
        if (ms != null) ms.track.setGain(pct);
        MicServerMain.logLine("麦克风音量=" + pct);
    }

    void setMicEnabled(boolean enabled) {
        synchronized (micLock) {
            if (!running) return;
            if (enabled) {
                // 重新开麦时把关闭前挂着的效果恢复回来
                if (hadDenoise) micDsp.setDenoise(true, denoisePct);
                if (hadExplode) micDsp.setExplode(true, explodePct, explodeFx);
                hadDenoise = false;
                hadExplode = false;
                if (micSource == null) micSource = new MicSource(this, micGainPct);
                micSource.start();
            } else {
                // 关麦就一并停掉降噪/炸麦：没有输入信号，效果再做任何处理都是错的
                hadDenoise = micDsp.isDenoiseEnabled();
                hadExplode = micDsp.isExplodeEnabled();
                denoisePct = micDsp.denoiseLevel();
                explodePct = micDsp.explodeLevel();
                explodeFx = micDsp.explodeEffect();
                if (hadDenoise || hadExplode) {
                    micDsp.setDenoise(false, denoisePct);
                    micDsp.setExplode(false, explodePct, explodeFx);
                    MicServerMain.logLine("关麦：降噪/炸麦已同步禁用（重开麦会自动恢复）");
                }
                if (micSource != null) micSource.stop(true);
            }
        }
    }

    /** 降噪开关 / 强度（0-100），实时生效。 */
    void setDenoise(boolean on, int level) {
        micDsp.setDenoise(on, level);
        MicServerMain.logLine("降噪 " + (on ? "开" : "关") + " 强度=" + level);
    }

    /** 炸麦开关 / 强度（1-100）/ 效果（0-6），实时生效。 */
    void setExplode(boolean on, int level, int effect) {
        micDsp.setExplode(on, level, effect);
        MicServerMain.logLine("炸麦 " + (on ? "开" : "关") + " 强度=" + level + " 效果=" + effect);
    }

    // ------------------------------------------------------------ 启动/停止

    void start() {
        for (int i = 0; i < captures.size(); i++) {
            final Capture c = captures.get(i);
            try {
                c.handle.record.startRecording();
            } catch (Throwable t) {
                MicServerMain.logLine("来源 uid=" + c.handle.uid + " startRecording 异常: " + MicServerMain.brief(t));
            }
            int st = -1;
            try { st = c.handle.record.getRecordingState(); } catch (Throwable ignored) {}
            if (st != AudioRecord.RECORDSTATE_RECORDING) {
                String err = "uid=" + c.handle.uid + " 采集未启动 state=" + st;
                MicServerMain.logLine("CAPTURE_ERR " + err);
                MicServerMain.publishState("CAPTURE_ERR|" + err);
            } else {
                MicServerMain.logLine("来源 uid=" + c.handle.uid + " 开始录音 channels=" + c.handle.channels
                        + " gain=" + c.track.getGain());
            }
            Thread t = new Thread(c, "micloop-capture-" + c.handle.uid);
            t.setDaemon(true);
            c.thread = t;
            t.start();
        }

        // 只用一个写出线程：每 20ms 取一次混音结果，同时写给所有目标，保证多目标拿到相同声音
        writerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                writerLoop();
            }
        }, "micloop-writer");
        writerThread.setDaemon(true);
        writerThread.start();

        if (music != null) {
            music.start();
        }

        if (micSource != null) {
            try {
                micSource.start();
            } catch (Throwable t) {
                MicServerMain.logLine("麦克风启动异常: " + MicServerMain.brief(t));
                MicServerMain.publishState("MIC_ERR|" + MicServerMain.brief(t));
            }
        }

        MicServerMain.publishState("INJECTED|targets=" + targets.size() + ",sources=" + captures.size()
                + ",mic=" + (micSource != null && micSource.isActive() ? 1 : 0)
                + (music != null ? ",music=1" : "")
                + ",dsp=" + (micDsp.isDenoiseEnabled() || micDsp.isExplodeEnabled() ? "1" : "0")
                + (warnings.isEmpty() ? "" : ",warnings=" + warnings.size()));
    }

    // 写出线程：每 20ms 从 Mixer 取一块（20ms/48k/立体声），DSP 处理后阻塞写入每个目标的注入 AudioTrack。
    // 上一版先检查「目标缓冲至少空出 20ms 才写」，但 createAudioTrackSource 用的是 getMinBufferSize，
    // 部分机型/ROM 的内部缓冲只有 20ms 甚至更小，空位永远凑不够一整块 → 一个字节都写不出去，
    // 表现就是内录彻底没声音。现在改回阻塞写：系统按消费速度自然节流，不会丢样本，
    // 队列积压由 Mixer 的 200ms 上限兜底裁剪（原来把声音切成碎块的是过早裁剪，不是阻塞写）。
    /** 单个目标持续这么久写不进就认为没人在消费注入通道。 */
    private static final long WRITE_STALL_MS = 400;

    private void writerLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); } catch (Throwable ignored) {}
        final int n = targets.size();
        final AudioTrack[] tracks = new AudioTrack[n];
        for (int i = 0; i < n; i++) tracks[i] = targets.get(i).track;

        long nextTickNs = System.nanoTime();
        long lastStatMs = 0L;
        long ticks = 0, writeErrors = 0, stallFlushes = 0;
        while (running) {
            long nowNs = System.nanoTime();
            if (nowNs < nextTickNs) {
                long sleepMs = Math.min(5L, Math.max(1L, (nextTickNs - nowNs) / 1_000_000L));
                try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) {}
                continue;
            }
            nextTickNs += 20_000_000L;
            if (nowNs - nextTickNs > 100_000_000L) nextTickNs = nowNs;   // 落后太多就对齐，不狂补
            ticks++;

            byte[] chunk;
            try {
                chunk = mixer.take();
            } catch (Throwable t) {
                if (!writeErrorLogged) {
                    writeErrorLogged = true;
                    MicServerMain.logLine("Mixer.take 异常: " + MicServerMain.brief(t));
                }
                continue;
            }
            for (int i = 0; i < n && running; i++) {
                AudioTrack track = tracks[i];
                int off = 0;
                long deadline = System.nanoTime() + WRITE_STALL_MS * 1_000_000L;
                boolean stalled = false;
                try {
                    while (off < chunk.length && running) {
                        int w = track.write(chunk, off, chunk.length - off, AudioTrack.WRITE_NON_BLOCKING);
                        if (w < 0) {
                            writeErrors++;
                            if (writeErrors <= 3 || writeErrors % 50 == 0) {
                                MicServerMain.logLine("目标 uid=" + targets.get(i).uid + " write 返回值 " + w);
                            }
                            break;
                        }
                        if (w == 0) {
                            // 目标端还没消费：等一会儿再试。超过 WRITE_STALL_MS 仍写不进说明
                            // 这个目标根本没在录音（没有人读注入通道），flush 一下防止活锁。
                            if (System.nanoTime() > deadline) { stalled = true; break; }
                            try { Thread.sleep(2); } catch (InterruptedException ignored) {}
                            continue;
                        }
                        off += w;
                        deadline = System.nanoTime() + WRITE_STALL_MS * 1_000_000L;
                    }
                } catch (Throwable t) {
                    writeErrors++;
                    if (writeErrors <= 3 || writeErrors % 50 == 0) {
                        MicServerMain.logLine("目标 uid=" + targets.get(i).uid + " write 异常: " + MicServerMain.brief(t));
                    }
                }
                if (off > 0) writtenBytes += off;
                if (stalled) {
                    stallFlushes++;
                    try { track.pause(); } catch (Throwable ignored) {}
                    try { track.flush(); } catch (Throwable ignored) {}
                    try { track.play(); } catch (Throwable ignored) {}
                    if (stallFlushes <= 3 || stallFlushes % 40 == 0) {
                        MicServerMain.logLine("目标 uid=" + targets.get(i).uid + " 注入通道 "
                                + WRITE_STALL_MS + "ms 无人消费，已 flush（第 " + stallFlushes
                                + " 次，通常表示该应用当前没在录音）");
                    }
                }
            }

            if (writtenBytes > 0 && !firstWritePublished) {
                firstWritePublished = true;
                MicServerMain.logLine("注入写入已开始 bytes=" + writtenBytes);
                MicServerMain.publishState("ACTIVE|written=" + writtenBytes);
            }

            long tnow = System.currentTimeMillis();
            if (tnow - lastStatMs >= 5000L) {
                lastStatMs = tnow;
                MicServerMain.logLine("写出状态 ticks=" + ticks + " writeErrors=" + writeErrors
                        + " flush=" + stallFlushes + " 已写约 " + (writtenBytes / 192000) + " 秒音频");
            }
        }
    }

    private final class Capture implements Runnable {
        final AudioApi.CaptureHandle handle;
        final byte[] buf;
        final Mixer.Track track;
        volatile Thread thread;
        volatile long bytes = 0;
        volatile boolean first = true;

        Capture(AudioApi.CaptureHandle h, int gainPct, int latencyMs) {
            this.handle = h;
            int ch = Math.max(1, Math.min(2, h.channels));
            this.buf = new byte[CAPTURE_FRAMES * ch * 2];
            this.track = mixer.newTrack(gainPct);
            // 这一路先压上 latencyMs 的静音水位，之后进来的数据自然被推后同样的时间
            this.track.setLatencyFrames(framesForSourceLatency(latencyMs));
        }

        void setGain(int pct) {
            track.setGain(pct);
        }

        @Override
        public void run() {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); } catch (Throwable ignored) {}
            while (running) {
                int n;
                try {
                    n = handle.record.read(buf, 0, buf.length);
                } catch (Throwable t) {
                    if (running) {
                        MicServerMain.logLine("来源 uid=" + handle.uid + " read 异常: " + MicServerMain.brief(t));
                        MicServerMain.publishState("CAPTURE_ERR|uid=" + handle.uid + " " + MicServerMain.brief(t));
                    }
                    break;
                }
                if (n > 0) {
                    bytes += n;
                    track.add(buf, n, handle.channels);
                    if (first) {
                        first = false;
                        MicServerMain.logLine("CAPTURE_OK uid=" + handle.uid + " first=" + n + "B");
                        MicServerMain.publishState("CAPTURE_OK|uid=" + handle.uid + " bytes=" + n);
                    }
                } else if (n < 0) {
                    if (running) {
                        MicServerMain.logLine("CAPTURE_ERR uid=" + handle.uid + " read=" + n);
                        MicServerMain.publishState("CAPTURE_ERR|uid=" + handle.uid + " read=" + n);
                    }
                    break;
                } else {
                    try { Thread.sleep(2); } catch (InterruptedException ignored) {}
                }
            }
        }
    }

    // ------------------------------------------------------------ 真实麦克风
    //
    // 采集到的真麦样本推入自己的 Mixer.Track，与内录来源混音 → 降噪/炸麦 → 与内录完全相同的注入通道。
    //
    // 归属（attribution）决定「能不能录到声音」：
    //   A. 目标归属：把 attribution 伪装成注入目标应用的 uid + 包名（TargetAttribution）。
    //      Android 10+ 的并发录音互斥（AudioPolicyService::updateUidStates_l）只放行最上层（TOP）uid
    //      及其同 uid 的客户端；目标应用一按说话就是最新 TOP uid，其它 uid 的采集不报错、直接读到全 0。
    //      伪装成同一个 uid 后我们与目标属于同一个 topActive 组，一起放行。只有 Root（uid 0）能伪装
    //      （AudioFlinger::createRecord 只对 audioserver/media/system/root 豁免 uid 校正）。
    //   B. 自身归属：不伪装，用守护进程自己的 uid（Root=0 / Shizuku=2000 都属于系统服务类 uid，
    //      UidPolicy 直接当成 TOP）。目标应用此时走我们注入的虚拟麦（REMOTE_SUBMIX），不占真麦。
    // 轮换策略：按 A（每个目标一个）→ B 依次试，某一路连续 SECONDS_PER_ATTRIBUTION 秒收不到任何非零样本
    // 就换下一路；一旦某一路采到声音就锁定它，不再来回切（避免中途把能用的通道切走）。
    // 「只开麦、不放歌」时目标应用没在录音，此时没有注入消费端，真麦能否被放行完全取决于归属——
    // 所以这里必须保留伪装路径，不能只用自身归属。

    /**
     * 真实麦克风：不再在本进程里开 AudioRecord。
     *
     * 本进程装着内录用的 AudioPolicy 补丁，麦克风 AudioRecord 一旦落在同一份补丁的 uid 上，
     * 读到的就不是真麦克风（数据不动 / 复读），还会把补丁的输入通道搅乱、连带内录哑掉。
     * 所以麦克风交给独立的子进程（MicChildMain）直接读，本进程只通过本地 socket 收 PCM 混音。
     */
    /**
     * 麦克风子进程要伪装成哪个目标的 uid：优先选「此刻正在录音」的那个目标（live 中的那个），
     * 否则用第一个目标。目的：与目标应用同一个 uid → 并发录音规则把两者当同一个 topActive 组一起放行。
     */
    private static java.lang.reflect.Method cachedClientUid;
    private static java.lang.reflect.Method clientUidMethod() {
        if (cachedClientUid != null) return cachedClientUid;
        try {
            java.lang.reflect.Method m = Class.forName("android.media.AudioRecordingConfiguration")
                    .getMethod("getClientUid");
            m.setAccessible(true);
            cachedClientUid = m;
        } catch (Throwable ignored) {
        }
        return cachedClientUid;
    }

    private java.util.List<android.media.AudioRecordingConfiguration> activeRecordings() {
        try {
            if (context == null) return null;
            android.media.AudioManager am = (android.media.AudioManager)
                    context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            return am.getActiveRecordingConfigurations();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int recordingUid(android.media.AudioRecordingConfiguration c) {
        try {
            java.lang.reflect.Method m = clientUidMethod();
            if (m == null || c == null) return -1;
            Object v = m.invoke(c);
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 麦克风子进程要伪装成哪个目标的 uid。
     *
     * 规则必须按「用户目标列表的顺序」挑第一个正在录音的目标，绝不能按系统返回的顺序：
     * 并发录音规则只放行「最后开始录音的那个 uid」，我们伪装的 uid 就是最后那个，
     * 于是其余 uid 全部被静音。如果挑错（比如系统列表里排在前面的是录音机），
     * 我们就会把主目标（直播伴侣）的录音静音 —— 表现就是「一开麦全部没声音」。
     */
    private int pickMasqueradeUid() {
        java.util.List<android.media.AudioRecordingConfiguration> list = activeRecordings();
        java.util.HashSet<Integer> rec = new java.util.HashSet<Integer>();
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                int uid = recordingUid(list.get(i));
                if (uid > 0) rec.add(uid);
            }
        }
        for (int i = 0; i < targets.size(); i++) {
            int uid = targets.get(i).uid;
            if (rec.contains(uid)) return uid;
        }
        return targets.isEmpty() ? 0 : targets.get(0).uid;
    }

    /**
     * 以目标 uid 身份创建 AudioRecord 时，RECORD_AUDIO 的 appops 若被设成「仅前台」，
     * 我们的子进程（不是目标应用进程）就会被拒。root 下用 cmd appops 放开一次。
     */
    private void ensureRecordAudioOp(String pkg) {
        if (pkg == null || pkg.length() == 0) return;
        String[][] tries = new String[][]{
                {"/system/bin/cmd", "appops", "set", pkg, "RECORD_AUDIO", "allow"},
                {"/system/bin/appops", "set", pkg, "RECORD_AUDIO", "allow"},
        };
        for (int i = 0; i < tries.length; i++) {
            try {
                ProcessBuilder pb = new ProcessBuilder(tries[i]);
                pb.redirectErrorStream(true);
                java.lang.Process pr = pb.start();
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(pr.getInputStream()));
                String line = r.readLine();
                int code = pr.waitFor();
                MicServerMain.logLine("appops RECORD_AUDIO allow " + pkg + " -> code=" + code
                        + (line != null && line.length() > 0 ? (" out=" + line) : ""));
                if (code == 0) return;
            } catch (Throwable t) {
                MicServerMain.logLine("appops 设置失败(" + i + "): " + MicServerMain.brief(t));
            }
        }
    }

    /** 把音频层（AudioRecord / AudioFlinger / AudioPolicy / AppOps）最近的日志抓进运行日志。 */
    void dumpAudioLayerLog(String why) {
        try {
            String cmd = "/system/bin/logcat -d -t 80 -s AudioRecord:V AudioFlinger:V "
                    + "AudioPolicyService:W AudioPolicyManager:W AppOps:W PermissionManager:W";
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            java.lang.Process pr = pb.start();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(pr.getInputStream()));
            MicServerMain.logLine("音频层日志(" + why + ")：");
            String line;
            int n = 0;
            while ((line = r.readLine()) != null && n < 80) {
                MicServerMain.logLine("L " + line);
                n++;
            }
            pr.waitFor();
        } catch (Throwable t) {
            MicServerMain.logLine("抓音频层日志失败: " + MicServerMain.brief(t));
        }
    }

    /** 诊断用：把此刻所有活动录音连「有没有被系统静音」一起列出来。 */
    String describeRecordings() {
        java.util.List<android.media.AudioRecordingConfiguration> list = activeRecordings();
        if (list == null) return "查不到活动录音列表";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            android.media.AudioRecordingConfiguration c = list.get(i);
            int uid = recordingUid(c);
            String pkg = "?";
            int src = -1;
            int sess = -1;
            boolean silenced = false;
            if (uid > 0) {
                try { pkg = TargetAttribution.packageForUid(context, uid); } catch (Throwable ignored) { }
            }
            if (pkg == null || pkg.length() == 0) pkg = "?";
            try { src = c.getClientAudioSource(); } catch (Throwable ignored) { }
            try { sess = c.getClientAudioSessionId(); } catch (Throwable ignored) { }
            try { silenced = c.isClientSilenced(); } catch (Throwable ignored) { }
            boolean isTarget = false;
            for (int t = 0; t < targets.size(); t++) {
                if (targets.get(t).uid == uid) { isTarget = true; break; }
            }
            if (sb.length() > 0) sb.append(" | ");
            sb.append("uid=").append(uid).append("/").append(pkg)
                    .append(" src=").append(src).append(" 会话=").append(sess)
                    .append(" 静音=").append(silenced ? "是" : "否");
            if (isTarget) sb.append("[目标]");
        }
        if (sb.length() == 0) return "当前没有任何应用在录音";
        return sb.toString();
    }

    final class MicSource implements Runnable {
        final MicSession session;
        final Mixer.Track track;
        private volatile Thread thread;
        private volatile boolean active = false;
        private volatile long bytes = 0;
        private volatile int lastPeak = 0;
        private volatile String strategyName = "";
        private volatile String childInfo = "";
        private volatile java.lang.Process childProcess;
        /** DSP 用的临时缓冲：单声道 → 交错立体声，处理完再取回单声道。 */
        private final byte[] stBuf = new byte[CAPTURE_FRAMES * 4];
        private final byte[] monBuf = new byte[CAPTURE_FRAMES * 2];

        private void monoToStereo(byte[] src, int len, byte[] dst) {
            int frames = len / 2;
            for (int i = 0; i < frames; i++) {
                byte l = src[i * 2];
                byte h = src[i * 2 + 1];
                dst[i * 4] = l;
                dst[i * 4 + 1] = h;
                dst[i * 4 + 2] = l;
                dst[i * 4 + 3] = h;
            }
        }

        private void stereoToMono(byte[] src, int len, byte[] dst) {
            int frames = len / 2;
            for (int i = 0; i < frames; i++) {
                dst[i * 2] = src[i * 4];
                dst[i * 2 + 1] = src[i * 4 + 1];
            }
        }

        MicSource(MicSession session, int gainPct) {
            this.session = session;
            this.track = session.mixer.newTrack(clamp(gainPct));
        }

        boolean isActive() {
            return active;
        }

        int lastPeak() {
            return lastPeak;
        }

        /** 运行中调整这一路的额外延迟（只动水位，不重开麦克风）。 */
        void applyLatency(int ms) {
            track.setLatencyFrames(framesForSourceLatency(ms));
        }

        synchronized void start() {
            if (active) return;
            track.setLatencyFrames(framesForSourceLatency(session.micLatencyMs));
            active = true;
            bytes = 0;
            lastPeak = 0;
            track.setGain(micGainPct);
            thread = new Thread(this, "micloop-mic");
            thread.setDaemon(true);
            thread.start();
            MicServerMain.logLine("真实麦克风采集启动（独立子进程直接读麦克风） gain=" + track.getGain()
                    + " 延迟=" + session.micLatencyMs + "ms 目标数=" + session.targets.size()
                    + " 降噪=" + (micDsp.isDenoiseEnabled() ? "开" : "关")
                    + " 炸麦=" + (micDsp.isExplodeEnabled() ? "开" : "关"));
        }

        synchronized void stop(boolean publish) {
            if (!active && thread == null) return;
            active = false;
            java.lang.Process p = childProcess;
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
            Thread t = thread;
            if (t != null) {
                try { t.join(500); } catch (InterruptedException ignored) {}
            }
            thread = null;
            childProcess = null;
            int peak = lastPeak;
            lastPeak = 0;
            MicServerMain.logLine("真实麦克风已关闭 本次共收 " + bytes + " 字节("
                    + (bytes / (SAMPLE_RATE * 2)) + "s 左右) 最后来源="
                    + (strategyName.isEmpty() ? "-" : strategyName)
                    + " 最后峰值=" + peak);
            if (publish) MicServerMain.publishState("MIC_OFF|gain=" + track.getGain());
        }

        @Override
        public void run() {
            android.net.LocalServerSocket server = null;
            android.net.LocalSocket link = null;
            int attempt = 0;
            while (running && active) {
                attempt++;
                String sockName = "micloop_mic_" + android.os.Process.myPid() + "_" + attempt;
                try {
                    server = new android.net.LocalServerSocket(sockName);

                    // 用同一个 APK、同一份 CLASSPATH 起子进程；它自己读麦克风。
                    // 归属伪装成「当前正在录音的那个目标应用」的 uid + 包名（同 uid 才不会被并发录音规则
                    // 互相静音 —— root(uid 0) 属于 service uid，会被当成 TOP 并把目标应用的录音静音）。
                    // 只有 root 守护进程才能伪装成功（AudioFlinger 对非 root 会改回调用者 uid）。
                    int masqUid = 0;
                    String masqPkg = "";
                    if (android.os.Process.myUid() == 0) {
                        try { masqUid = pickMasqueradeUid(); } catch (Throwable t) { masqUid = 0; }
                        if (masqUid > 0) {
                            masqPkg = TargetAttribution.packageForUid(session.context, masqUid);
                            if (masqPkg == null) masqPkg = "";
                        }
                    }
                    if (android.os.Process.myUid() == 0 && masqPkg.length() > 0) {
                        session.ensureRecordAudioOp(masqPkg);
                    }
                    String cmd = "/system/bin/app_process /system/bin com.micloop.app.daemon.MicChildMain "
                            + sockName + " " + SAMPLE_RATE + " " + masqUid
                            + (masqPkg.length() > 0 ? (" " + masqPkg) : "");
                    MicServerMain.logLine("启动麦克风子进程: " + cmd
                            + (masqUid > 0
                            ? ("（root 下 setuid 到目标 uid=" + masqUid + " " + masqPkg
                               + "，与目标同 uid 才不会被并发录音规则互相静音）")
                            : "（自身归属 uid，未降权）"));
                    ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
                    pb.redirectErrorStream(true);
                    pb.redirectOutput(new java.io.File("/data/local/tmp/.micloop_micchild.out"));
                    java.lang.Process p = pb.start();
                    childProcess = p;

                    link = server.accept();
                    java.io.InputStream in = link.getInputStream();

                    // 第一行是握手：MIC|来源|采样率|声道
                    StringBuilder head = new StringBuilder();
                    long hsDeadline = System.currentTimeMillis() + 3000;
                    while (System.currentTimeMillis() < hsDeadline) {
                        int c = in.read();
                        if (c < 0) break;
                        if (c == '\n') break;
                        head.append((char) c);
                        if (head.length() > 200) break;
                    }
                    childInfo = head.toString().trim();
                    strategyName = childInfo;
                    MicServerMain.logLine("麦克风子进程握手: " + childInfo);
                    MicServerMain.logLine("录音占用 " + session.describeRecordings());
                    if (!childInfo.startsWith("MIC|")) {
                        MicServerMain.logLine("麦克风子进程没报到，重试");
                        session.dumpAudioLayerLog("子进程起麦失败");
                        MicServerMain.publishState("MIC_ERR|子进程未就绪 " + childInfo);
                        throw new IllegalStateException("handshake: " + childInfo);
                    }
                    MicServerMain.publishState("MIC_OK|streaming " + childInfo);

                    final byte[] buf = new byte[CAPTURE_FRAMES * 2];
                    long statStart = System.currentTimeMillis();
                    long totalFrames = 0;
                    long voicedFrames = 0;
                    long framesForStat = 0;
                    long statSum = 0;
                    long statPeak = 0;
                    long reads = 0;
                    long lastChecksum = Long.MIN_VALUE;
                    int dupRun = 0;
                    int statTicks = 0;
                    long windowPeak = 0;
                    String reason = "仍在采集";

                    while (running && active) {
                        int n = in.read(buf, 0, buf.length);
                        reads++;
                        if (n < 0) {
                            reason = "子进程断开（socket EOF）";
                            break;
                        }
                        if (n == 0) {
                            sleepQuiet(2);
                            continue;
                        }
                        if ((n & 1) == 1) n--;
                        if (n <= 0) continue;

                        bytes += n;
                        // 逐字节相同的连续块 = 不是真实输入
                        long checksum = 0;
                        for (int i = 0; i < n; i++) {
                            checksum = checksum * 31 + (buf[i] & 0xff);
                        }
                        checksum = checksum * 31 + n;
                        if (checksum == lastChecksum) {
                            dupRun++;
                        } else {
                            lastChecksum = checksum;
                            dupRun = 0;
                        }

                        // 降噪 / 炸麦只作用于麦克风：单声道 → 交错立体声 → DSP → 取左声道回单声道
                        if (micDsp.isDenoiseEnabled() || micDsp.isExplodeEnabled()) {
                            monoToStereo(buf, n, stBuf);
                            try {
                                micDsp.process(stBuf, n * 2);
                                stereoToMono(stBuf, n, monBuf);
                                track.add(monBuf, n, 1);
                            } catch (Throwable t) {
                                if (!dspErrorLogged) {
                                    dspErrorLogged = true;
                                    MicServerMain.logLine("麦克风 DSP 异常: " + MicServerMain.brief(t));
                                }
                                track.add(buf, n, 1);
                            }
                        } else {
                            track.add(buf, n, 1);
                        }

                        int frames = n / 2;
                        totalFrames += frames;
                        framesForStat += frames;
                        int peak = 0;
                        long sum = 0;
                        for (int i = 0; i + 1 < n; i += 2) {
                            int v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                            int a = v < 0 ? -v : v;
                            if (a > peak) peak = a;
                            sum += a * a;
                        }
                        statSum += sum;
                        if (peak > statPeak) statPeak = peak;
                        if (peak > windowPeak) windowPeak = peak;
                        if (peak > 0) voicedFrames += frames;
                        lastPeak = (int) windowPeak;

                        if (framesForStat >= SAMPLE_RATE) {
                            long statRms = totalFrames > 0
                                    ? (long) Math.sqrt((double) statSum / Math.max(1L, framesForStat)) : 0;
                            MicServerMain.logLine("麦克风采样 " + childInfo
                                    + " 时长=" + ((System.currentTimeMillis() - statStart) / 1000) + "s"
                                    + " 累计帧=" + totalFrames
                                    + " 有声帧=" + voicedFrames + "("
                                    + (totalFrames > 0 ? (voicedFrames * 100 / totalFrames) : 0) + "%)"
                                    + " 近1秒 peak=" + statPeak + " rms=" + statRms
                                    + " 重复块=" + dupRun
                                    + " 队列积压=" + track.pendingFrames() + "帧 已丢=" + track.droppedFrames() + "帧"
                                    + " 读取=" + reads + "次"
                                    + " gain=" + track.getGain() + "%"
                                    + " dsp=" + (micDsp.isDenoiseEnabled() ? "降噪on" : "降噪off")
                                    + "/" + (micDsp.isExplodeEnabled() ? "炸麦on" : "炸麦off"));
                            MicServerMain.publishState("MIC_OK|peak=" + windowPeak
                                    + " 积压=" + track.pendingFrames() + "帧 " + childInfo);
                            framesForStat = 0;
                            statSum = 0;
                            statPeak = 0;
                            statTicks++;
                            if (statTicks % 3 == 0) {
                                MicServerMain.logLine("录音占用 " + session.describeRecordings());
                                int want = 0;
                                try { want = session.pickMasqueradeUid(); } catch (Throwable ignored) { }
                                if (want > 0 && masqUid > 0 && want != masqUid) {
                                    reason = "归属切换 " + masqUid + " -> " + want;
                                    MicServerMain.logLine("主目标变了：麦克风归属从 uid=" + masqUid
                                            + " 切到 uid=" + want + "，重开子进程");
                                    break;
                                }
                            }
                        }

                        if (dupRun == 40) {
                            reason = "连续 40 块数据完全相同";
                            MicServerMain.logLine("麦克风数据连续 40 块逐字节相同，判定不是真实输入，重开子进程；"
                                    + "录音占用 " + session.describeRecordings());
                            MicServerMain.publishState("MIC_ERR|假输入（数据不动） " + childInfo);
                            break;
                        }
                    }
                    MicServerMain.logLine("麦克风采集结束 " + childInfo + " 结束原因=" + reason
                            + " 总帧=" + totalFrames + " 峰值=" + windowPeak);
                } catch (Throwable t) {
                    if (running && active) {
                        MicServerMain.logLine("麦克风链路异常 " + MicServerMain.brief(t));
                        MicServerMain.publishState("MIC_ERR|" + MicServerMain.brief(t));
                    }
                } finally {
                    if (link != null) {
                        try { link.close(); } catch (Throwable ignored) {}
                        link = null;
                    }
                    if (server != null) {
                        try { server.close(); } catch (Throwable ignored) {}
                        server = null;
                    }
                    java.lang.Process p = childProcess;
                    if (p != null) {
                        try { p.destroy(); } catch (Throwable ignored) {}
                        childProcess = null;
                    }
                }
                if (!running || !active) break;
                sleepQuiet(300);
            }
            MicServerMain.logLine("真实麦克风已停止（最后来源 " + strategyName + "）");
        }

        private void sleepQuiet(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
        }
    }


    void stop() {
        if (!running) return;
        running = false;
        MicServerMain.logLine("MicSession 正在停止...");
        // 写出线程可能正阻塞在 AudioTrack.write：先 pause/flush 让它返回
        for (int i = 0; i < targets.size(); i++) {
            try { targets.get(i).track.pause(); } catch (Throwable ignored) {}
            try { targets.get(i).track.flush(); } catch (Throwable ignored) {}
        }
        synchronized (micLock) {
            if (micSource != null) {
                try { micSource.stop(false); } catch (Throwable ignored) {}
            }
        }
        if (music != null) {
            try { music.stop(); } catch (Throwable ignored) {}
        }
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            try { c.handle.record.stop(); } catch (Throwable ignored) {}
            Thread t = c.thread;
            if (t != null) {
                try { t.join(300); } catch (InterruptedException ignored) {}
            }
            try { c.handle.record.release(); } catch (Throwable ignored) {}
            try { api.unregister(c.handle.policy); } catch (Throwable ignored) {}
        }
        captures.clear();

        Thread wt = writerThread;
        if (wt != null) {
            try { wt.join(300); } catch (InterruptedException ignored) {}
        }
        for (int i = 0; i < targets.size(); i++) {
            AudioApi.TargetHandle h = targets.get(i);
            try { h.track.stop(); } catch (Throwable ignored) {}
            try { h.track.release(); } catch (Throwable ignored) {}
            try { api.unregister(h.policy); } catch (Throwable ignored) {}
        }
        targets.clear();
        MicServerMain.logLine("MicSession 已停止");
    }
}