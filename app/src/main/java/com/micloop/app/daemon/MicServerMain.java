package com.micloop.app.daemon;

import android.content.Context;
import android.os.Looper;
import android.os.Process;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Root 守护进程入口（照 MeKit MicServerMain 的启动模型）：
 *   1. Looper.prepareMainLooper()
 *   2. ActivityThread.currentActivityThread()==null 时反射 ActivityThread.systemMain()
 *   3. getSystemContext()
 *   4. 解除隐藏 API 限制、检查 uid 与 MODIFY_AUDIO_ROUTING
 *   5. 通过 /data/local/tmp 下的文件收发状态与命令（不依赖 stdin/stdout）
 *
 * 命令格式（扩展 MeKit 的单来源 INJECT）：
 *   INJECT|<目标uid列表>|<来源uid:音量列表>|<本地音频路径或->|<loop 0/1>|<音乐音量>|<麦克风0/1>|<麦克风音量>|<降噪0/1>|<降噪强度>|<炸麦0/1>|<炸麦强度>|<炸麦效果>|<目标缓冲毫秒列表>|<来源延迟毫秒列表>|<麦克风延迟毫秒>
 *   GAIN|music|<0-100>        调节本地音频音量
 *   GAIN|source|<uid>|<0-100> 调节某个来源应用的音量
 *   GAIN|mic|<0-100>          调节真实麦克风音量
 *   MIC|1|<0-100> / MIC|0     运行时开启/关闭真实麦克风混音
 *   DENOISE|<0/1>|<0-100>     降噪开关 / 强度
 *   EXPLODE|<0/1>|<1-100>|<0-6> 炸麦开关 / 强度 / 效果
 *   SRCLAT|<uid>|<0-200>      某一路来源的额外延迟
 *   MICLAT|<0-200>            麦克风这一路的额外延迟
 *   RELEASE / QUIT / PING
 *
 * 状态写入 /data/local/tmp/.micloop_ui：
 *   IDLE|starting / IDLE|ready / INJECTED|... / CAPTURE_OK|... / CAPTURE_ERR|...
 *   MIC_OK|... / MIC_ERR|... / MIC_OFF|... / ACTIVE|... / ERROR|... / IDLE|released / IDLE|quit
 */
public final class MicServerMain {

    public static final String UI_PATH = "/data/local/tmp/.micloop_ui";
    public static final String CMD_PATH = "/data/local/tmp/.micloop_cmd";
    public static final String LOG_PATH = "/data/local/tmp/.micloop_daemon.log";

    private static final Object LOG_LOCK = new Object();
    private static final Object STATE_LOCK = new Object();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static Context systemContext;
    private static MicSession current;

    private MicServerMain() {
    }

    public static void main(String[] args) {
        int code = 0;
        try {
            run(args);
        } catch (Throwable t) {
            logLine("FATAL: " + brief(t));
            logStack(t);
            publishState("ERROR|" + brief(t));
            code = 1;
        } finally {
            try {
                if (current != null) current.stop();
            } catch (Throwable ignored) {
            }
        }
        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
        System.exit(code);
    }

    private static void run(String[] args) throws Exception {
        String argInfo = args == null ? "null" : java.util.Arrays.toString(args);
        logLine("=== MicServerMain start " + argInfo + " ===");
        int managerUid = 0;
        int appUid = -1;
        String micDir = "";
        try {
            if (args != null && args.length > 0) managerUid = Integer.parseInt(args[0].trim());
            if (args != null && args.length > 1) appUid = Integer.parseInt(args[1].trim());
            if (args != null && args.length > 2) micDir = args[2];
        } catch (Throwable ignored) {
        }
        logLine("managerUid=" + managerUid + " appUid=" + appUid + " micDir=" + micDir);

        publishState("IDLE|starting");

        // 1) 主 Looper（MeKit 同款顺序）
        Looper.prepareMainLooper();

        // 2) ActivityThread.systemMain() + getSystemContext()
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method currentThread = at.getDeclaredMethod("currentActivityThread");
        currentThread.setAccessible(true);
        Object thread = currentThread.invoke(null);
        logLine("currentActivityThread=" + (thread != null));
        if (thread == null) {
            try {
                Method systemMain = at.getDeclaredMethod("systemMain");
                systemMain.setAccessible(true);
                thread = systemMain.invoke(null);
                logLine("systemMain 返回 " + (thread != null));
            } catch (Throwable t) {
                logLine("systemMain 失败: " + brief(t));
                logStack(t);
            }
            if (thread == null) {
                thread = currentThread.invoke(null);
            }
        }
        if (thread == null) {
            throw new IllegalStateException("ActivityThread 为空，无法取得 system context");
        }

        // 3) 解除隐藏 API 限制（MeKit 在 systemMain 之后调用）
        HiddenApi.bypass();
        logLine("hidden api bypass done");

        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        systemContext = (Context) getSystemContext.invoke(thread);
        if (systemContext == null) {
            throw new IllegalStateException("system context null");
        }
        logLine("systemContext ok: " + systemContext.getPackageName());

        // 4) uid / 权限检查（MeKit 同款）
        int uid = Process.myUid();
        logLine("Process.myUid()=" + uid);
        if (uid != 0 && uid != 2000) {
            throw new IllegalStateException("need root or Shell (uid=" + uid + ")");
        }
        int perm = systemContext.checkCallingOrSelfPermission("android.permission.MODIFY_AUDIO_ROUTING");
        logLine("MODIFY_AUDIO_ROUTING=" + perm);
        if (perm != 0) {
            throw new IllegalStateException("MODIFY_AUDIO_ROUTING denied (" + perm + ")");
        }

        // 5) 预检 AudioPolicy 反射可用性，错误能直接显示在 UI
        try {
            AudioApi probe = AudioApi.create(systemContext);
            logLine("AudioApi probe ok: " + probe.describe());
        } catch (Throwable t) {
            logLine("AudioApi probe failed: " + brief(t));
            logStack(t);
            throw new IllegalStateException("audiopolicy unavailable: " + brief(t));
        }

        // 6) 就绪，进入文件命令循环
        publishState("IDLE|ready");
        String lastCmd = "";
        boolean alive = true;
        while (alive) {
            String raw = readText(CMD_PATH);
            if (raw != null) {
                String cmd = firstCommandLine(raw);
                if (cmd.length() > 0 && !cmd.equals(lastCmd)) {
                    lastCmd = cmd;
                    logLine("CMD: " + cmd);
                    try {
                        alive = handleCommand(cmd);
                    } catch (Throwable t) {
                        logLine("命令执行异常: " + brief(t));
                        logStack(t);
                        publishState("ERROR|" + brief(t));
                    }
                }
            }
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
        }
        logLine("=== MicServerMain exit ===");
    }

    private static boolean handleCommand(String cmd) throws Exception {
        if (cmd.startsWith("INJECT|")) {
            handleInject(cmd);
            return true;
        }
        if (cmd.startsWith("GAIN|")) {
            String body = cmd.substring("GAIN|".length()).trim();
            String[] gp = body.split("\\|");
            if (gp.length >= 2 && gp[0].trim().equalsIgnoreCase("music")) {
                int gain = clampPct(parseInt(gp[1].trim(), 100));
                if (current != null) current.setMusicGain(gain);
                logLine("GAIN music " + gain + " current=" + (current != null));
                return true;
            }
            if (gp.length >= 3 && gp[0].trim().equalsIgnoreCase("source")) {
                int uid = parseInt(gp[1].trim(), -1);
                int gain = clampPct(parseInt(gp[2].trim(), 100));
                if (current != null && uid > 0) current.setSourceGain(uid, gain);
                logLine("GAIN source uid=" + uid + " " + gain + " current=" + (current != null));
                return true;
            }
            if (gp.length >= 2 && gp[0].trim().equalsIgnoreCase("mic")) {
                int gain = clampPct(parseInt(gp[1].trim(), 100));
                if (current != null) current.setMicGain(gain);
                logLine("GAIN mic " + gain + " current=" + (current != null));
                return true;
            }
        }
        if (cmd.startsWith("MIC|")) {
            String[] mp = cmd.substring("MIC|".length()).trim().split("\\|");
            boolean on = mp.length > 0 && "1".equals(mp[0].trim());
            int gain = mp.length > 1 ? clampPct(parseInt(mp[1].trim(), 100)) : -1;
            if (current == null) {
                publishState("MIC_ERR|未开始内录会话");
                return true;
            }
            if (gain >= 0) current.setMicGain(gain);
            current.setMicEnabled(on);
            logLine("MIC " + (on ? "on" : "off") + " gain=" + gain);
            return true;
        }
        if (cmd.startsWith("DENOISE|")) {
            String[] dp = cmd.substring("DENOISE|".length()).trim().split("\\|");
            boolean on = dp.length > 0 && "1".equals(dp[0].trim());
            int level = dp.length > 1 ? clampPct(parseInt(dp[1].trim(), 70)) : 70;
            if (current != null) current.setDenoise(on, level);
            logLine("DENOISE " + (on ? "on" : "off") + " level=" + level + " current=" + (current != null));
            return true;
        }
        if (cmd.startsWith("EXPLODE|")) {
            String[] ep = cmd.substring("EXPLODE|".length()).trim().split("\\|");
            boolean on = ep.length > 0 && "1".equals(ep[0].trim());
            int level = ep.length > 1 ? Math.max(1, clampPct(parseInt(ep[1].trim(), 60))) : 60;
            int effect = ep.length > 2 ? Math.max(0, Math.min(6, parseInt(ep[2].trim(), 0))) : 0;
            if (current != null) current.setExplode(on, level, effect);
            logLine("EXPLODE " + (on ? "on" : "off") + " level=" + level + " effect=" + effect
                    + " current=" + (current != null));
            return true;
        }
        if (cmd.startsWith("SRCLAT|")) {
            String[] lp = cmd.substring("SRCLAT|".length()).trim().split("\\|");
            if (lp.length >= 2) {
                int uid = parseInt(lp[0].trim(), -1);
                int ms = Math.max(0, Math.min(200, parseInt(lp[1].trim(), 0)));
                if (current != null && uid > 0) current.setSourceLatency(uid, ms);
                logLine("SRCLAT uid=" + uid + " " + ms + "ms current=" + (current != null));
            }
            return true;
        }
        if (cmd.startsWith("MICLAT|")) {
            int ms = Math.max(0, Math.min(200, parseInt(cmd.substring("MICLAT|".length()).trim(), 0)));
            if (current != null) current.setMicLatency(ms);
            logLine("MICLAT " + ms + "ms current=" + (current != null));
            return true;
        }
        if (cmd.equals("RELEASE")) {
            stopCurrent();
            publishState("IDLE|released");
            return true;
        }
        if (cmd.equals("QUIT")) {
            stopCurrent();
            publishState("IDLE|quit");
            return false;
        }
        if (cmd.equals("PING")) {
            if (current == null) publishState("IDLE|ready");
            else publishState("INJECTED|alive");
            return true;
        }
        logLine("忽略未知命令: " + cmd);
        return true;
    }

    private static void handleInject(String cmd) {
        String[] p = splitPreserve(cmd, '|', 16);
        if (p.length < 5) {
            publishState("ERROR|INJECT 参数不足");
            return;
        }
        int[] targets = parseIntList(p[1]);
        SourceSpec spec = parseSourceSpecs(p[2]);
        int[] sources = spec.uids;
        int[] sourceGains = spec.gains;
        String music = p[3];
        if (music == null || music.equals("-")) music = null;
        boolean loop = p.length > 4 && "1".equals(p[4].trim());
        int musicGain = p.length > 5 ? clampPct(parseInt(p[5].trim(), 100)) : 100;
        boolean micEnabled = p.length > 6 && "1".equalsIgnoreCase(p[6].trim());
        int micGain = p.length > 7 ? clampPct(parseInt(p[7].trim(), 100)) : 100;
        boolean denoiseOn = p.length > 8 && "1".equalsIgnoreCase(p[8].trim());
        int denoiseLevel = p.length > 9 ? clampPct(parseInt(p[9].trim(), 70)) : 70;
        boolean explodeOn = p.length > 10 && "1".equalsIgnoreCase(p[10].trim());
        int explodeLevel = p.length > 11 ? Math.max(1, clampPct(parseInt(p[11].trim(), 60))) : 60;
        int explodeEffect = p.length > 12 ? Math.max(0, Math.min(6, parseInt(p[12].trim(), 0))) : 0;
        // 第 14 段：与 targets 一一对应的注入缓冲毫秒数（内部固定 40ms）
        int[] targetLatencyMs = p.length > 13 ? parseLatencyList(p[13]) : new int[0];
        // 第 15 段：与 sources 一一对应的音源额外延迟毫秒数（0–200）
        int[] sourceLatencyMs = p.length > 14 ? parseLatencyList(p[14]) : new int[0];
        // 第 16 段：真实麦克风这一路的额外延迟毫秒数（0–200）
        int micLatencyMs = p.length > 15 ? Math.max(0, Math.min(200, parseInt(p[15].trim(), 0))) : 0;
        if (targets.length == 0) {
            publishState("ERROR|没有目标 uid");
            return;
        }

        stopCurrent();
        publishState("INJECTING|targets=" + targets.length + ",sources=" + sources.length
                + ",mic=" + (micEnabled ? 1 : 0)
                + ",dsp=" + (denoiseOn || explodeOn ? 1 : 0));
        logLine("开始新会话 targets=" + java.util.Arrays.toString(targets)
                + " sources=" + java.util.Arrays.toString(sources)
                + " sourceGains=" + java.util.Arrays.toString(sourceGains)
                + " music=" + music + " loop=" + loop + " musicGain=" + musicGain
                + " mic=" + micEnabled + " micGain=" + micGain
                + " 目标缓冲=" + java.util.Arrays.toString(targetLatencyMs)
                + " 音源延迟=" + java.util.Arrays.toString(sourceLatencyMs) + " 麦克风延迟=" + micLatencyMs
                + " denoise=" + denoiseOn + "/" + denoiseLevel
                + " explode=" + explodeOn + "/" + explodeLevel + "/" + explodeEffect);
        try {
            MicSession s = new MicSession(systemContext, targets, targetLatencyMs, sources, sourceGains,
                    sourceLatencyMs, micLatencyMs,
                    music, loop, musicGain, micEnabled, micGain,
                    denoiseOn, denoiseLevel, explodeOn, explodeLevel, explodeEffect);
            current = s;
            s.start();
        } catch (Throwable t) {
            current = null;
            logLine("INJECT 失败: " + brief(t));
            logStack(t);
            publishState("ERROR|" + brief(t));
        }
    }

    private static final class SourceSpec {
        int[] uids = new int[0];
        int[] gains = new int[0];
    }

    /** 解析 "10353:80,10400:100"（也兼容旧的纯 uid 列表，默认音量 100）。 */
    private static SourceSpec parseSourceSpecs(String s) {
        SourceSpec out = new SourceSpec();
        if (s == null) return out;
        s = s.trim();
        if (s.length() == 0 || s.equals("-")) return out;
        String[] parts = s.split(",");
        List<Integer> uids = new ArrayList<Integer>();
        List<Integer> gains = new ArrayList<Integer>();
        for (String raw : parts) {
            String item = raw.trim();
            if (item.length() == 0) continue;
            int uid;
            int gain = 100;
            int colon = item.indexOf(':');
            try {
                if (colon >= 0) {
                    uid = Integer.parseInt(item.substring(0, colon).trim());
                    gain = clampPct(parseInt(item.substring(colon + 1).trim(), 100));
                } else {
                    uid = Integer.parseInt(item);
                }
            } catch (Throwable ignored) {
                continue;
            }
            if (uid > 0 && !uids.contains(uid)) {
                uids.add(uid);
                gains.add(gain);
            }
        }
        out.uids = new int[uids.size()];
        out.gains = new int[gains.size()];
        for (int i = 0; i < uids.size(); i++) {
            out.uids[i] = uids.get(i);
            out.gains[i] = gains.get(i);
        }
        return out;
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static void stopCurrent() {
        if (current != null) {
            try { current.stop(); } catch (Throwable t) { logLine("stop 异常: " + brief(t)); }
            current = null;
        }
    }

    // ------------------------------------------------------------ 状态/日志/文件

    public static void publishState(String line) {
        if (line == null) return;
        String text = line + "\n#" + (System.currentTimeMillis() / 1000L) + "\n";
        synchronized (STATE_LOCK) {
            File tmp = new File(UI_PATH + ".t");
            File dst = new File(UI_PATH);
            try {
                writeBytes(tmp, text.getBytes("UTF-8"));
                makeWorldRw(tmp);
                if (!tmp.renameTo(dst)) {
                    writeBytes(dst, text.getBytes("UTF-8"));
                    makeWorldRw(dst);
                    tmp.delete();
                } else {
                    makeWorldRw(dst);
                }
            } catch (Throwable t) {
                logLine("写状态失败: " + brief(t));
            }
        }
        // 状态也打印一份到 boot log，便于排查
        System.out.println("STATE " + line);
    }

    public static void logLine(String msg) {
        String ts;
        synchronized (TIME) {
            ts = TIME.format(new Date());
        }
        String line = ts + " " + msg;
        System.out.println(line);
        synchronized (LOG_LOCK) {
            try {
                FileOutputStream out = new FileOutputStream(LOG_PATH, true);
                out.write((line + "\n").getBytes("UTF-8"));
                out.close();
                File f = new File(LOG_PATH);
                f.setReadable(true, false);
                f.setWritable(true, false);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void logStack(Throwable t) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.OutputStreamWriter(bos, "UTF-8"));
            t.printStackTrace(pw);
            pw.flush();
            String s = bos.toString("UTF-8");
            String[] lines = s.split("\n");
            for (int i = 0; i < lines.length && i < 18; i++) {
                logLine("  at " + lines[i].trim());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void makeWorldRw(File f) {
        try {
            f.setReadable(true, false);
            f.setWritable(true, false);
            f.setExecutable(false, false);
        } catch (Throwable ignored) {
        }
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        FileOutputStream out = new FileOutputStream(f, false);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static String readText(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) return null;
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String firstCommandLine(String raw) {
        String[] lines = raw.split("\n");
        for (String l : lines) {
            String s = l.trim();
            if (s.length() == 0) continue;
            if (s.startsWith("#")) continue;
            return s;
        }
        return "";
    }

    private static String[] splitPreserve(String s, char sep, int limit) {
        List<String> out = new ArrayList<String>();
        int start = 0;
        while (out.size() < limit - 1) {
            int idx = s.indexOf(sep, start);
            if (idx < 0) break;
            out.add(s.substring(start, idx));
            start = idx + 1;
        }
        out.add(s.substring(start));
        return out.toArray(new String[0]);
    }

    private static int[] parseIntList(String s) {
        if (s == null) return new int[0];
        s = s.trim();
        if (s.length() == 0 || s.equals("-")) return new int[0];
        String[] parts = s.split(",");
        List<Integer> vals = new ArrayList<Integer>();
        for (String p : parts) {
            try {
                int v = Integer.parseInt(p.trim());
                if (v > 0 && !vals.contains(v)) vals.add(v);
            } catch (Throwable ignored) {
            }
        }
        int[] out = new int[vals.size()];
        for (int i = 0; i < out.length; i++) out[i] = vals.get(i);
        return out;
    }

    /** 延迟列表：必须保留 0 与位置（0 也是合法延迟），不能像 uid 列表那样去重/过滤。 */
    private static int[] parseLatencyList(String s) {
        if (s == null) return new int[0];
        s = s.trim();
        if (s.length() == 0 || s.equals("-")) return new int[0];
        String[] parts = s.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Math.max(0, Math.min(200, parseInt(parts[i].trim(), 0)));
        }
        return out;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    public static String brief(Throwable t) {
        if (t == null) return "unknown";
        while (t instanceof InvocationTargetException && t.getCause() != null) {
            t = t.getCause();
        }
        String m = t.getMessage();
        String name = t.getClass().getSimpleName();
        String s = (m == null || m.length() == 0) ? name : name + ": " + m;
        if (s.length() > 260) s = s.substring(0, 260) + "...";
        return s;
    }
}
