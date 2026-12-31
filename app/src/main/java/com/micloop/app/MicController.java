package com.micloop.app;

import android.content.Context;
import android.os.Process;

import com.micloop.app.daemon.MicServerMain;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * App 侧控制器（MeKit 文件通信模型）：
 *   App -> 特权 shell 写 /data/local/tmp/.micloop_cmd
 *   Root 守护进程 -> 写 /data/local/tmp/.micloop_ui
 *   App 轮询状态文件更新 UI
 *
 * 特权 shell 有两种来源，按可用性自动选择：
 *   1) Root（su，uid 0）
 *   2) Shizuku（shell，uid 2000）—— 没 Root 时用 Shizuku 授权也能跑
 */
final class MicController {

    public static final int STATE_IDLE = 0;
    public static final int STATE_STARTING = 1;
    public static final int STATE_RUNNING = 2;
    public static final int STATE_ERROR = 3;

    public interface Listener {
        void onStateChanged(int state, String message);
    }

    private static final Object LOCK = new Object();
    private static final ArrayList<Listener> listeners = new ArrayList<Listener>();
    private static final ArrayList<String> logs = new ArrayList<String>();

    // 守护进程 / 麦克风子进程的日志尾巴：以前只写 /data/local/tmp，界面上根本看不到
    private static volatile boolean tailing = false;
    /** 只有「运行日志」页可见时才搬日志，避免后台不停 su。 */
    private static volatile boolean tailWanted = false;
    private static Thread tailThread;
    private static String tailDaemonSeen = "";
    private static String tailChildSeen = "";
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static Context appCtx;
    private static volatile int state = STATE_IDLE;
    private static volatile String message = "";
    private static volatile boolean stopRequested = false;
    private static volatile int generation = 0;
    private static long cmdSeq = 0;
    private static Thread worker;

    private static volatile String lang = "zh";
    private static volatile boolean rootOk = false;
    private static volatile long rootCheckedAt = 0L;

    private MicController() {
    }

    static void setLang(String code) {
        lang = "en".equalsIgnoreCase(code) ? "en" : "zh";
    }

    static void addListener(Listener l) {
        synchronized (LOCK) {
            if (l != null && !listeners.contains(l)) listeners.add(l);
        }
    }

    static void removeListener(Listener l) {
        synchronized (LOCK) {
            listeners.remove(l);
        }
    }

    static int getState() {
        return state;
    }

    static String getMessage() {
        return message == null ? "" : message;
    }

    /**
     * 应用身份指纹（版本号 + 安装时间）。
     * 覆盖安装后这两个值都会变，用来识别「上一版启动的守护进程还在跑」。
     */
    private static String ownerSignature(Context ctx) {
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionCode + "/" + pi.lastUpdateTime;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 记录本次的应用身份；返回 true 表示「上次记录的身份和现在不同」= 刚被更新过。 */
    private static boolean takeOwnerChanged(Context ctx) {
        String now = ownerSignature(ctx);
        if (now == null) return false;
        android.content.SharedPreferences sp = ctx.getSharedPreferences(
                "micloop_owner", Context.MODE_PRIVATE);
        String old = sp.getString("sig", null);
        if (!now.equals(old)) sp.edit().putString("sig", now).apply();
        return old != null && !old.equals(now);
    }

    /**
     * App 被覆盖安装后，上一版启动的守护进程还在后台跑（它是 root/shell 进程，
     * 升级 App 不会连带退出），状态文件也还写着 ACTIVE，于是新版本一打开就显示「运行中/加载中」。
     * 这里把它杀掉并清掉状态文件，回到待机。
     */
    private static void reapStaleDaemon() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                exec("pkill -f 'com.micloop.app.daemon.MicServerMai[n]' >/dev/null 2>&1; "
                        + "rm -f " + MicServerMain.UI_PATH + " " + MicServerMain.CMD_PATH
                        + " " + MicServerMain.UI_PATH + ".t " + MicServerMain.CMD_PATH + ".t", 5000);
                synchronized (LOCK) {
                    state = STATE_IDLE;
                    message = "";
                }
                notifyListeners();
            }
        }, "micloop-reap").start();
    }

    /** App 重开时探测守护进程是否仍在会话中（状态文件里有 ACTIVE/INJECTED 等）。 */
    static void probe(Context ctx) {
        final Context app;
        final int gen;
        synchronized (LOCK) {
            if (state == STATE_STARTING || state == STATE_RUNNING) return;
            appCtx = ctx.getApplicationContext();
            app = appCtx;
            gen = generation;
        }
        if (takeOwnerChanged(app)) {
            // 刚被覆盖安装：先清掉上一版留下的会话，避免误显示「运行中」
            reapStaleDaemon();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String line = stateLine(readState());
                if (line.length() > 0 && isSessionStatus(line) && !line.startsWith("INJECTING|")) {
                    // 状态文件说在跑，还要确认守护进程真的活着（被系统杀掉时会留下过期状态）
                    if (!daemonAlive()) {
                        exec("rm -f " + MicServerMain.UI_PATH + " " + MicServerMain.CMD_PATH, 4000);
                        setState(STATE_IDLE, "", gen);
                        return;
                    }
                    setState(STATE_RUNNING, describe(line), gen);
                    startLogTail();
                }
            }
        }, "micloop-probe").start();
    }

    static void start(Context ctx, Config cfg) {
        synchronized (LOCK) {
            if (state == STATE_STARTING || state == STATE_RUNNING) return;
            appCtx = ctx.getApplicationContext();
            stopRequested = false;
            final int gen = ++generation;
            state = STATE_STARTING;
            message = tr("正在启动特权进程…", "Starting privileged process…");
            logLocked("开始启动：目标=" + java.util.Arrays.toString(cfg.targets)
                    + " 来源=" + java.util.Arrays.toString(cfg.sources)
                    + " 来源音量=" + java.util.Arrays.toString(cfg.sourceGains)
                    + " 音乐=" + (cfg.musicPath == null || cfg.musicPath.isEmpty() ? "-" : cfg.musicPath)
                    + " loop=" + cfg.loop + " 音乐音量=" + cfg.gain
                    + " 麦克风=" + cfg.micEnabled + " 麦克风音量=" + cfg.micGain
                    + " 降噪=" + cfg.denoiseEnabled + "(" + cfg.denoiseLevel + ")"
                    + " 炸麦=" + cfg.explodeEnabled + "(" + cfg.explodeLevel + "," + cfg.explodeEffect + ")");
            final Config fcfg = cfg;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runControl(gen, fcfg);
                }
            }, "micloop-control");
            worker = t;
            t.start();
        }
        notifyListeners();
    }

    static void stop() {
        final int gen;
        synchronized (LOCK) {
            // AppState、MicService.onDestroy 与通知栏「停止」会重复调用；正在停止时直接忽略
            if (stopRequested) return;
            stopRequested = true;
            gen = ++generation;
        }
        log("用户停止内录");
        stopLogTail();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                writeCommand("QUIT", 2500);
                sleep(300);
                SuResult r = exec("pkill -f 'com.micloop.app.daemon.MicServerMai[n]' >/dev/null 2>&1; "
                        + "pkill -f 'com.micloop.app.daemon.MicChildMai[n]' >/dev/null 2>&1; "
                        + "echo killed", 3000);
                log("已请求停止特权守护进程: " + r.output.trim());
                setState(STATE_IDLE, "", gen);
            }
        }, "micloop-stop");
        t.start();
    }

    static void setMusicGain(int pct) {
        final int p = Math.max(0, Math.min(100, pct));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) writeCommand("GAIN|music|" + p, 2000);
                log("本地音频音量：" + p + "%");
            }
        }, "micloop-gain").start();
    }

    static void setSourceGain(final int uid, int pct) {
        final int p = Math.max(0, Math.min(100, pct));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) writeCommand("GAIN|source|" + uid + "|" + p, 2000);
                log("来源 uid=" + uid + " 音量：" + p + "%");
            }
        }, "micloop-gain").start();
    }

    static void setMicGain(int pct) {
        final int p = Math.max(0, Math.min(100, pct));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) writeCommand("GAIN|mic|" + p, 2000);
                log("麦克风音量：" + p + "%");
            }
        }, "micloop-gain").start();
    }

    static void setMicEnabled(final boolean on, final int pct) {
        final int p = Math.max(0, Math.min(100, pct));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) writeCommand(on ? "MIC|1|" + p : "MIC|0", 2000);
                log("麦克风开关：" + (on ? "开" : "关") + " " + p + "%");
            }
        }, "micloop-mic").start();
    }

    /** 降噪开关 / 强度（0-100），内录中实时生效。 */
    static void setDenoise(final boolean on, final int level) {
        final int v = Math.max(0, Math.min(100, level));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) {
                    writeCommand(on ? "DENOISE|1|" + v : "DENOISE|0", 2000);
                }
                log("降噪：" + (on ? "开" : "关") + " 强度=" + v);
            }
        }, "micloop-dsp").start();
    }

    /** 炸麦开关 / 强度（1-100）/ 效果（0-6），内录中实时生效。 */
    static void setExplode(final boolean on, final int level, final int effect) {
        final int v = Math.max(1, Math.min(100, level));
        final int fx = Math.max(0, Math.min(6, effect));
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (state == STATE_RUNNING) {
                    writeCommand(on ? "EXPLODE|1|" + v + "|" + fx : "EXPLODE|0", 2000);
                }
                log("炸麦：" + (on ? "开" : "关") + " 强度=" + v + " 效果=" + fx);
            }
        }, "micloop-dsp").start();
    }

    // ------------------------------------------------------------ 授权检测

    static boolean hasRoot(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && rootCheckedAt > 0 && now - rootCheckedAt < 30000) return rootOk;
        boolean ok = false;
        try {
            java.lang.Process p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            String text = readAll(p);
            ok = text.contains("uid=0");
        } catch (Throwable t) {
            ok = false;
        }
        rootOk = ok;
        rootCheckedAt = now;
        return ok;
    }

    static boolean hasShizuku() {
        return ShizukuBridge.granted();
    }

    static void invalidateAuth() {
        rootCheckedAt = 0L;
    }

    // ------------------------------------------------------------ 启动/轮询主流程

    private static void runControl(int gen, Config cfg) {
        Context ctx = appCtx;
        if (ctx == null) {
            setState(STATE_ERROR, "Context 为空", gen);
            return;
        }
        try {
            String mode = hasRoot(true) ? "root" : (hasShizuku() ? "shizuku" : "none");
            log("授权方式：" + mode);
            if ("none".equals(mode)) {
                setState(STATE_ERROR, tr("未检测到 Root 或 Shizuku 授权", "Neither Root nor Shizuku permission is available"), gen);
                return;
            }

            String scriptText = launcherScriptText(ctx);
            String scriptB64 = android.util.Base64.encodeToString(
                    scriptText.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
            log("启动脚本：/data/local/tmp/.micloop.sh（" + scriptText.length() + " 字节，base64 下发）");
            File ext = ctx.getExternalFilesDir(null);
            File micDir = new File(ext, "mic");
            if (!micDir.exists()) micDir.mkdirs();

            String apk = ctx.getPackageCodePath();
            // 说明：旧版把脚本 cp 到 /data/local/tmp，但脚本来源是 App 私有目录
            // （/data/user/0/com.micloop.app/files/root/micloop.sh，权限 700、属主是 App 自己的 uid），
            // Shizuku 的 shell 进程读不到，cp 失败后 .micloop.sh 要么不存在要么是旧内容 → 启动失败。
            // 现在直接把脚本文本 base64 内联进命令里，由 shell 自己解出来写，完全不依赖可读性。
            // 同时用 setsid 让守护进程脱离当前会话，避免外层 sh 退出 / 被销毁时连带杀掉。
            String launch = "rm -f " + MicServerMain.UI_PATH + " " + MicServerMain.CMD_PATH
                    + " " + MicServerMain.UI_PATH + ".t " + MicServerMain.CMD_PATH + ".t"
                    + " /data/local/tmp/.micloop_daemon.log /data/local/tmp/.micloop_boot.log"
                    + " /data/local/tmp/.micloop_micchild.log /data/local/tmp/.micloop_micchild.out 2>/dev/null; "
                    + "touch " + MicServerMain.UI_PATH + " " + MicServerMain.CMD_PATH + "; "
                    + "chmod 666 " + MicServerMain.UI_PATH + " " + MicServerMain.CMD_PATH + "; "
                    + "echo '" + scriptB64 + "' | base64 -d > /data/local/tmp/.micloop.sh; "
                    + "chmod 755 /data/local/tmp/.micloop.sh; "
                    + "pkill -f 'com.micloop.app.daemon.MicServerMai[n]' >/dev/null 2>&1; "
                    + "SETSID=$(command -v setsid 2>/dev/null); "
                    + "$SETSID sh /data/local/tmp/.micloop.sh 0 " + Process.myUid() + " '"
                    + shQuote(micDir.getAbsolutePath()) + "' " + Process.myPid()
                    + " > /data/local/tmp/.micloop_boot.log 2>&1 & "
                    + "echo LAUNCHED apk=" + apk;
            SuResult lr = exec(launch, 8000);
            log("启动结果 code=" + lr.code + " out=" + oneLine(lr.output));
            if (gen != generation || stopRequested) return;

            // 等守护进程写 IDLE|ready
            long deadline = System.currentTimeMillis() + 15000;
            String lastLine = "";
            boolean ready = false;
            while (!stopRequested && gen == generation) {
                String raw = readState();
                String line = stateLine(raw);
                if (line.length() > 0 && !line.equals(lastLine)) {
                    lastLine = line;
                    log("状态: " + line);
                }
                if (line.startsWith("ERROR|")) {
                    dumpDiagnostics("守护进程启动失败");
                    fail(gen, tr("守护进程启动失败：", "Daemon failed to start: ") + line.substring(6));
                    return;
                }
                if (line.startsWith("IDLE|ready")) {
                    ready = true;
                    break;
                }
                if (System.currentTimeMillis() > deadline) break;
                sleep(300);
            }
            if (gen != generation || stopRequested) return;
            if (!ready) {
                dumpDiagnostics("启动超时");
                fail(gen, tr("启动超时：特权进程未回状态（详见下方日志）",
                        "Start timed out: the privileged process did not report a state (see logs)"));
                return;
            }

            // 发 INJECT 命令
            StringBuilder sb = new StringBuilder();
            sb.append("INJECT|");
            sb.append(joinInts(cfg.targets));
            sb.append('|');
            sb.append(sourceSpecs(cfg));
            sb.append('|');
            sb.append(cfg.musicPath == null || cfg.musicPath.isEmpty() ? "-" : cfg.musicPath);
            sb.append('|').append(cfg.loop ? '1' : '0');
            sb.append('|').append(cfg.gain);
            sb.append('|').append(cfg.micEnabled ? '1' : '0');
            sb.append('|').append(cfg.micGain);
            sb.append('|').append(cfg.denoiseEnabled ? '1' : '0');
            sb.append('|').append(cfg.denoiseLevel);
            sb.append('|').append(cfg.explodeEnabled ? '1' : '0');
            sb.append('|').append(cfg.explodeLevel);
            sb.append('|').append(cfg.explodeEffect);
            // 延迟一律固定（内部常量），不再由 App 下发
            String injectCmd = sb.toString();
            log("发送命令: " + injectCmd);
            boolean sent = writeCommand(injectCmd, 3000);
            if (!sent) {
                dumpDiagnostics("发送 INJECT 失败");
                fail(gen, tr("无法写入特权命令文件", "Cannot write the privileged command file"));
                return;
            }

            // 等注入结果
            long injectDeadline = System.currentTimeMillis() + 12000;
            boolean running = false;
            lastLine = "";
            while (!stopRequested && gen == generation) {
                String raw = readState();
                String line = stateLine(raw);
                if (line.length() > 0 && !line.equals(lastLine)) {
                    lastLine = line;
                    log("状态: " + line);
                }
                if (line.startsWith("ERROR|")) {
                    dumpDiagnostics("注入失败");
                    fail(gen, tr("内录失败：", "Loopback failed: ") + line.substring(6));
                    return;
                }
                if (isSessionStatus(line) && !line.startsWith("INJECTING|")) {
                    running = true;
                    setState(STATE_RUNNING, describe(line), gen);
                    startLogTail();
                }
                if (line.startsWith("ACTIVE|") || System.currentTimeMillis() > injectDeadline) break;
                sleep(300);
            }
            if (gen != generation || stopRequested) return;
            if (!running) {
                dumpDiagnostics("等待注入结果超时");
                fail(gen, tr("等待注入结果超时（详见下方日志）", "Timed out waiting for injection (see logs)"));
                return;
            }

            // 持续监控状态
            while (!stopRequested && gen == generation) {
                String raw = readState();
                String line = stateLine(raw);
                if (line.length() > 0 && !line.equals(lastLine)) {
                    lastLine = line;
                    log("状态: " + line);
                    if (line.startsWith("ERROR|")) {
                        dumpDiagnostics("运行中出错");
                        fail(gen, tr("内录出错：", "Loopback error: ") + line.substring(6));
                        return;
                    }
                    if (line.startsWith("IDLE|quit") || line.startsWith("IDLE|released")) {
                        setState(STATE_IDLE, "", gen);
                        return;
                    }
                    if (isSessionStatus(line) && !line.startsWith("INJECTING|")) {
                        setState(STATE_RUNNING, describe(line), gen);
                        startLogTail();
                    }
                }
                sleep(1200);
            }
        } catch (Throwable t) {
            log("控制线程异常：" + brief(t));
            dumpDiagnostics("异常");
            fail(gen, tr("启动异常：", "Start failed: ") + brief(t));
        }
    }

    private static boolean isSessionStatus(String line) {
        return line.startsWith("INJECTED|") || line.startsWith("ACTIVE|")
                || line.startsWith("CAPTURE_OK|") || line.startsWith("CAPTURE_ERR|")
                || line.startsWith("MIC_OK|") || line.startsWith("MIC_ERR|") || line.startsWith("MIC_OFF|")
                || line.startsWith("INJECTING|");
    }

    private static String sourceSpecs(Config cfg) {
        if (cfg.sources == null || cfg.sources.length == 0) return "-";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cfg.sources.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(cfg.sources[i]).append(':');
            int g = cfg.sourceGains != null && i < cfg.sourceGains.length ? cfg.sourceGains[i] : 100;
            sb.append(Math.max(0, Math.min(100, g)));
        }
        return sb.toString();
    }

    private static String describe(String line) {
        boolean en = "en".equals(lang);
        if (line.startsWith("INJECTED|")) return (en ? "Injected " : "已注入 ") + line.substring(9);
        if (line.startsWith("ACTIVE|")) return (en ? "Writing mixed audio " : "混音写入中 ") + line.substring(7);
        if (line.startsWith("CAPTURE_OK|")) return (en ? "Capture OK " : "采集正常 ") + line.substring(11);
        if (line.startsWith("CAPTURE_ERR|")) return (en ? "Capture warning " : "采集警告 ") + line.substring(12);
        if (line.startsWith("MIC_OK|")) return (en ? "Microphone on " : "麦克风已开启 ") + line.substring(7);
        if (line.startsWith("MIC_ERR|")) return (en ? "Microphone unavailable " : "麦克风不可用 ") + line.substring(8);
        if (line.startsWith("MIC_OFF|")) return en ? "Microphone off" : "麦克风已关闭";
        if (line.startsWith("INJECTING|")) return (en ? "Building audio policy " : "正在建立音频策略 ") + line.substring(10);
        return line;
    }

    private static String tr(String zh, String en) {
        return "en".equals(lang) ? en : zh;
    }

    private static void fail(int gen, String msg) {
        setState(STATE_ERROR, msg, gen);
    }

    private static void dumpDiagnostics(String why) {
        log("---- 诊断信息（" + why + "）----");
        SuResult d = exec("tail -n 80 /data/local/tmp/.micloop_daemon.log 2>/dev/null", 2500);
        if (d.output.trim().length() > 0) {
            String[] lines = d.output.split("\n");
            for (String l : lines) {
                if (l.trim().length() > 0) log("D " + l.trim());
            }
        } else {
            log("D (无 daemon 日志)");
        }
        SuResult b = exec("tail -n 50 /data/local/tmp/.micloop_boot.log 2>/dev/null", 2500);
        if (b.output.trim().length() > 0) {
            String[] lines = b.output.split("\n");
            for (String l : lines) {
                if (l.trim().length() > 0) log("B " + l.trim());
            }
        } else {
            log("B (无 boot 日志)");
        }
    }

    private static String launcherScriptText(Context ctx) {
        String apk = ctx.getPackageCodePath();
        String text = "#!/system/bin/sh\n"
                + "# generated by MicLoop; launcher copied from /data/local/tmp/.micloop.sh\n"
                + "trap '' HUP\n"
                + "APK='" + shQuote(apk) + "'\n"
                + "if [ ! -f \"$APK\" ]; then\n"
                + "  APK=$(pm path com.micloop.app 2>/dev/null | head -n 1 | sed 's/^package://')\n"
                + "fi\n"
                + "if [ -z \"$APK\" ] || [ ! -f \"$APK\" ]; then\n"
                + "  echo 'MicLoop: cannot locate APK' >&2\n"
                + "  exit 11\n"
                + "fi\n"
                + "export CLASSPATH=\"$APK\"\n"
                + "exec /system/bin/app_process /system/bin com.micloop.app.daemon.MicServerMain \"$@\"\n";
        return text;
    }

    /** 守护进程是否真的活着（进程名是 com.micloop.app.daemon.MicServerMain）。 */
    private static boolean daemonAlive() {
        SuResult r = exec("pgrep -f 'com.micloop.app.daemon.MicServerMai[n]' 2>/dev/null", 4000);
        String out = r.output == null ? "" : r.output.trim();
        return out.length() > 0 && out.matches("(?s).*\\d.*");
    }

    private static String readState() {
        SuResult r = exec("cat " + MicServerMain.UI_PATH + " 2>/dev/null", 1800);
        return r.output;
    }

    private static String stateLine(String raw) {
        if (raw == null) return "";
        String[] lines = raw.split("\n");
        for (String l : lines) {
            String s = l.trim();
            if (s.length() == 0) continue;
            if (s.startsWith("#")) continue;
            if (s.equals("BOOTING")) continue;
            return s;
        }
        return "";
    }

    private static boolean writeCommand(String cmd, long timeoutMs) {
        long seq;
        synchronized (LOCK) {
            seq = ++cmdSeq;
        }
        String esc = shQuote(cmd);
        String sh = "echo '" + esc + "' > " + MicServerMain.CMD_PATH + "; "
                + "echo '#" + seq + "' >> " + MicServerMain.CMD_PATH + "; "
                + "chmod 666 " + MicServerMain.CMD_PATH + " 2>/dev/null";
        SuResult r = exec(sh, timeoutMs);
        if (r.code == 0) return true;
        // Shizuku 的 exitValue 有时取不到（远程进程已退出仍抛异常），此时按输出判断：
        // 没有报错文本就认为命令已执行（守护进程本身会轮询这个文件）
        String out = r.output == null ? "" : r.output.trim();
        return out.length() == 0 || !out.contains("Exception");
    }

    /**
     * 执行一条特权命令：优先 Root（su），失败或不可用时用 Shizuku（shell）。
     */
    private static SuResult exec(String cmd, long timeoutMs) {
        SuResult viaRoot = null;
        if (hasRoot(false)) {
            viaRoot = runSu(cmd, timeoutMs);
            if (viaRoot.code == 0 || viaRoot.code == -2) return viaRoot;
        }
        if (ShizukuBridge.granted()) {
            SuResult viaShizuku = runShizuku(cmd, timeoutMs);
            if (viaShizuku.code == 0 || viaRoot == null) return viaShizuku;
        }
        if (viaRoot != null) return viaRoot;
        SuResult r = new SuResult();
        r.code = -1;
        r.output = tr("未检测到 Root 或 Shizuku 授权", "Neither Root nor Shizuku permission is available");
        return r;
    }

    private static SuResult runSu(String cmd, long timeoutMs) {
        SuResult res = new SuResult();
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroy();
                res.code = -2;
                res.output = "TIMEOUT";
                return res;
            }
            res.code = p.exitValue();
            res.output = readAll(p);
        } catch (Throwable t) {
            res.code = -1;
            res.output = brief(t);
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
        return res;
    }

    /**
     * Shizuku 执行一条命令。
     *
     * 关键坑：ShizukuRemoteProcess 在进程还没退出时，exitValue() 抛的是
     * IllegalArgumentException("process hasn't exited")（不是标准的 IllegalThreadStateException），
     * 所以**不能用** Process.waitFor(timeout) / exitValue() —— 那条路径会把异常直接抛出来，
     * 于是"启动结果"永远是 IllegalArgumentException: process hasn't exited，
     * 连 cat 状态文件都读不回来。这里自己轮询，任何异常都兜住。
     */
    private static SuResult runShizuku(String cmd, long timeoutMs) {
        SuResult res = new SuResult();
        java.lang.Process p = null;
        final StringBuilder sb = new StringBuilder();
        Thread reader = null;
        try {
            p = ShizukuBridge.exec(cmd);
            final java.io.InputStream in = p.getInputStream();
            reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[4096];
                    try {
                        while (true) {
                            int n = in.read(buf);
                            if (n < 0) break;
                            if (n == 0) continue;
                            synchronized (sb) {
                                if (sb.length() < 64 * 1024) sb.append(new String(buf, 0, n, "UTF-8"));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "shizuku-read");
            reader.setDaemon(true);
            reader.start();

            boolean exited = false;
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                try {
                    res.code = p.exitValue();
                    exited = true;
                    break;
                } catch (Throwable still) {
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { }
                }
            }
            if (exited) {
                try { reader.join(400); } catch (InterruptedException ignored) { }
            } else {
                res.code = -2;
            }
            synchronized (sb) {
                res.output = sb.toString();
            }
            if (!exited) {
                // 后台启动类命令可能让 shell 一直挂着；已经打印 LAUNCHED 就按已下发处理，
                // 不要 destroy（避免误杀刚拉起的守护进程）；其它命令超时仍清掉。
                String out = res.output == null ? "" : res.output.trim();
                res.code = -2;
                if (!out.contains("LAUNCHED")) {
                    try { p.destroy(); } catch (Throwable ignored) { }
                }
            }
            return res;
        } catch (Throwable t) {
            res.code = -1;
            res.output = brief(t);
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) { }
            }
            return res;
        }
    }

    private static String readAll(java.lang.Process p) {
        StringBuilder sb = new StringBuilder();
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            br.close();
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static final class SuResult {
        int code;
        String output = "";
    }

    private static String joinInts(int[] a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(a[i]);
        }
        return sb.toString();
    }

    private static String shQuote(String s) {
        if (s == null) return "";
        return s.replace("'", "'\\''");
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static String brief(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : t.getClass().getSimpleName() + ": " + m;
    }

    // ------------------------------------------------------------ 状态/日志

    private static void setState(int st, String msg, int gen) {
        if (gen != generation) return;
        boolean changed;
        synchronized (LOCK) {
            changed = (state != st) || !String.valueOf(msg).equals(String.valueOf(message));
            state = st;
            message = msg == null ? "" : msg;
        }
        if (changed) notifyListeners();
    }

    static void log(String msg) {
        synchronized (LOCK) {
            logLocked(msg);
        }
    }

    private static void logLocked(String msg) {
        String line = TIME.format(new Date()) + " " + msg;
        logs.add(line);
        while (logs.size() > 400) logs.remove(0);
        try {
            if (appCtx != null) {
                File dir = appCtx.getExternalFilesDir(null);
                if (dir != null) {
                    File f = new File(dir, "micloop-log.txt");
                    FileOutputStream out = new FileOutputStream(f, true);
                    out.write((line + "\n").getBytes("UTF-8"));
                    out.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 运行日志页进入/离开时调用：只有页面可见才抓日志。 */
    static void setLogTailActive(boolean on) {
        tailWanted = on;
        if (on) {
            startLogTail();
        } else {
            stopLogTail();
        }
    }

    /** 把守护进程与麦克风子进程的日志实时搬进 App 的「运行日志」里（两次 tail 合并成一条命令）。 */
    private static void startLogTail() {
        if (tailing || !tailWanted) return;
        tailing = true;
        tailDaemonSeen = "";
        tailChildSeen = "";
        tailThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (tailing && tailWanted) {
                    tailBoth();
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                }
                tailing = false;
            }
        }, "micloop-tail");
        tailThread.setDaemon(true);
        tailThread.start();
    }

    private static void stopLogTail() {
        tailing = false;
        Thread t = tailThread;
        tailThread = null;
        if (t != null) {
            try { t.join(300); } catch (InterruptedException ignored) {}
        }
    }

    private static void tailBoth() {
        SuResult r = exec("echo @@D; tail -n 40 " + MicServerMain.LOG_PATH + " 2>/dev/null; "
                + "echo @@M; tail -n 40 /data/local/tmp/.micloop_micchild.log 2>/dev/null", 2000);
        String out = r.output == null ? "" : r.output;
        int di = out.indexOf("@@D");
        int mi = out.indexOf("@@M");
        String dPart = di < 0 ? "" : out.substring(di + 3, mi > di ? mi : out.length());
        String mPart = mi < 0 ? "" : out.substring(mi + 3);
        if (dPart.length() > 0) tailDaemonSeen = consume(dPart, "D ", tailDaemonSeen);
        if (mPart.length() > 0) tailChildSeen = consume(mPart, "M ", tailChildSeen);
    }

    /** 把本次 tail 到的内容接在上次看到的那一行后面，返回新的「最后一行」。 */
    private static String consume(String out, String prefix, String lastSeen) {
        if (out == null || out.trim().length() == 0) return lastSeen;
        String[] lines = out.split("\n");
        int start = 0;
        if (lastSeen.length() > 0) {
            for (int i = lines.length - 1; i >= 0; i--) {
                if (lines[i].trim().equals(lastSeen)) {
                    start = i + 1;
                    break;
                }
            }
        }
        String newest = lastSeen;
        for (int i = start; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0) continue;
            log(prefix + line);
            newest = line;
        }
        return newest;
    }

    private static void notifyListeners() {
        List<Listener> copy;
        synchronized (LOCK) {
            copy = new ArrayList<Listener>(listeners);
        }
        final int st = state;
        final String msg = message;
        for (Listener l : copy) {
            try { l.onStateChanged(st, msg); } catch (Throwable ignored) {}
        }
    }

    static List<String> recentLogs(int max) {
        synchronized (LOCK) {
            int from = Math.max(0, logs.size() - max);
            return new ArrayList<String>(logs.subList(from, logs.size()));
        }
    }

    static File getLogFile() {
        if (appCtx == null) return null;
        File dir = appCtx.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, "micloop-log.txt");
    }

    static String getLogPath() {
        File f = getLogFile();
        return f == null ? "(unknown)" : f.getAbsolutePath();
    }
}
