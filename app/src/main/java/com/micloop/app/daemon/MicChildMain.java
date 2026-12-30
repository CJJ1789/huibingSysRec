package com.micloop.app.daemon;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Looper;

import java.io.FileWriter;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 独立进程里的「真实麦克风读取器」。
 *
 * 为什么要跟注入目标共用同一个 uid（attribution 伪装）：
 *   Android 10+ 的并发录音规则（AudioPolicyService::updateUidStates_l）在多个录音客户端里
 *   只放行「最后开始录音的那个 TOP uid」。uid < 10000 的服务类 uid（root=0、shell=2000）
 *   会被 isServiceUid() 当成 APP_STATE_TOP，于是 root 的麦克风一开就变成最新的 TOP 客户端，
 *   把快手直播伴侣自己的录音静音 —— 直播端听到的就是「一开麦全部没声音」。
 *   反过来目标后开录音，我们的麦克风又被静音（日志里的假输入）。
 *   所以麦克风要伪装成目标应用的 uid + 包名：两边同 uid 属于同一个 topActive 组，一起放行。
 *
 * 同 uid 的录音会被该 uid 的 AudioPolicy 注入补丁（MIX_ROLE_INJECTOR）接管，读到的是
 * 我们刚注入的混音而不是真话筒。所以再用 AudioRecord.setPreferredDevice() 显式指定
 * 「内置麦克风」这个输入设备：AudioPolicyManager 对显式路由的设备直接用物理输入，
 * 绕开该 uid 的注入补丁，拿到真正的麦克风数据。
 *
 * 参数：MicChildMain <socket 名> [采样率] [伪装 uid] [伪装包名]
 * 输出：先发一行 "MIC|<source 名>|<采样率>|<声道>\n"，之后是连续的 16-bit 小端单声道 PCM。
 */
public final class MicChildMain {

    private static final String LOG_PATH = "/data/local/tmp/.micloop_micchild.log";
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static Context baseContext;
    private static Context forgedContext;
    private static AudioDeviceInfo builtinMic;
    private static int masqUid = 0;
    private static String masqPkg = "";

    private MicChildMain() {
    }

    public static void main(String[] args) {
        String name = args != null && args.length > 0 ? args[0] : null;
        int rate = args != null && args.length > 1 ? parseInt(args[1], 48000) : 48000;
        masqUid = args != null && args.length > 2 ? parseInt(args[2], 0) : 0;
        masqPkg = args != null && args.length > 3 ? args[3].trim() : "";
        openLog();
        log("=== mic child start name=" + name + " rate=" + rate + " uid=" + android.os.Process.myUid()
                + " 目标uid=" + masqUid + "/" + masqPkg);

        HiddenApi.bypass();
        if (masqUid > 0 && android.os.Process.myUid() == 0) {
            // 先把内置麦克风设备对象和系统 Context 取好（setuid 之后就拿不到 system Context 了）
            baseContext = systemContext();
            if (baseContext != null) builtinMic = findBuiltinMic(baseContext);
            // 真正的修法：直接把自己降成目标应用的 uid。
            // attribution 伪装会被 AudioFlinger 改回真实 uid（日志里 uid=0 就是证据），
            // 但 setuid 之后我们的录音客户端本身就是目标 uid，并发录音规则会把我们和目标
            // 当成同一个 uid 组一起放行，不再互相静音。
            boolean dropped = dropToUid(masqUid);
            log("归属准备：setuid=" + dropped + " 当前uid=" + android.os.Process.myUid()
                    + " 内置麦克风=" + (builtinMic == null ? "null" : ("id=" + builtinMic.getId())));
            if (dropped && masqPkg.length() > 0 && baseContext != null) {
                // uid 已经是目标 uid，这里补的只是**包名**：没有包名时 RECORD_AUDIO 的
                // 权限/appops 校验解析不到应用，AudioRecord 直接创建失败（日志里的 Cannot create AudioRecord）。
                forgedContext = TargetAttribution.wrap(baseContext, masqUid, masqPkg);
                log("归属已补齐：uid=" + masqUid + " 包名=" + masqPkg);
            } else if (!dropped && masqPkg.length() > 0 && baseContext != null) {
                forgedContext = TargetAttribution.wrap(baseContext, masqUid, masqPkg);
                log("setuid 失败，退回 attribution 伪装（大概率会被改回 uid 0）");
            }
        } else {
            log("不是 root，无法 setuid，使用自身归属 uid=" + android.os.Process.myUid());
        }

        LocalSocket socket = null;
        AudioRecord record = null;
        int code = 0;
        try {
            if (name == null || name.isEmpty()) throw new IllegalStateException("缺少 socket 名");
            record = open(rate);
            String used = lastSourceName;
            socket = new LocalSocket();
            socket.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
            OutputStream out = socket.getOutputStream();
            int session = -1;
            try { session = record.getAudioSessionId(); } catch (Throwable ignored) { }
            String header = "MIC|" + used + "|" + record.getSampleRate() + "|"
                    + record.getChannelCount() + "|session=" + session
                    + "|uid=" + android.os.Process.myUid() + "\n";
            out.write(header.getBytes("UTF-8"));
            out.flush();
            log("已连接守护进程，开始推送 PCM：" + header.trim()
                    + " 缓冲=" + record.getBufferSizeInFrames() + " 帧");

            final byte[] buf = new byte[1920];
            long total = 0;
            long stampLogged = 0;
            long silenceChecked = 0;
            final int selfSession = session;
            AudioTimestamp stamp = new AudioTimestamp();
            while (true) {
                int n = record.read(buf, 0, buf.length);
                if (n < 0) {
                    log("read 出错 " + n + "，退出");
                    code = 2;
                    break;
                }
                if (n == 0) {
                    try { Thread.sleep(2); } catch (InterruptedException ignored) {}
                    continue;
                }
                out.write(buf, 0, n);
                out.flush();
                total += n;
                if (total / (rate * 2) > silenceChecked) {
                    silenceChecked = total / (rate * 2);
                    checkSilenced(selfSession);
                }
                if (total / (rate * 2) > stampLogged) {
                    stampLogged = total / (rate * 2);
                    String pos = "?";
                    try {
                        if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                                == AudioRecord.SUCCESS) {
                            pos = String.valueOf(stamp.framePosition);
                        }
                    } catch (Throwable ignored) {
                    }
                    log("已推送 " + stampLogged + "s 硬件帧位置=" + pos);
                }
            }
        } catch (Throwable t) {
            log("异常: " + t);
            code = 1;
        } finally {
            if (record != null) {
                try { record.stop(); } catch (Throwable ignored) {}
                try { record.release(); } catch (Throwable ignored) {}
            }
            if (socket != null) {
                try { socket.close(); } catch (Throwable ignored) {}
            }
            log("=== mic child exit " + code);
        }
        System.exit(code);
    }

    /** 真正的降权：setgid + setuid 到目标应用 uid（只有 root 能做）。 */
    private static boolean dropToUid(int uid) {
        try {
            android.system.Os.setgid(uid);
        } catch (Throwable t) {
            log("setgid(" + uid + ") 失败: " + t);
        }
        try {
            android.system.Os.setuid(uid);
        } catch (Throwable t) {
            log("setuid(" + uid + ") 失败: " + t);
            return false;
        }
        int now = android.os.Process.myUid();
        if (now != uid) {
            log("setuid 后 uid 仍为 " + now + "（预期 " + uid + "）");
            return false;
        }
        return true;
    }

    private static AudioManager audioManager;
    private static int lastSilencedState = -1;

    /** 自查：本路麦克风是不是被系统并发录音规则静音了（数据会全 0，但读取照常）。 */
    private static void checkSilenced(int session) {
        if (session <= 0) return;
        try {
            if (audioManager == null) {
                Context ctx = baseContext != null ? baseContext : systemContext();
                audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            }
            if (audioManager == null) return;
            java.util.List<android.media.AudioRecordingConfiguration> list =
                    audioManager.getActiveRecordingConfigurations();
            int state = -1;
            for (int i = 0; list != null && i < list.size(); i++) {
                android.media.AudioRecordingConfiguration c = list.get(i);
                if (c.getClientAudioSessionId() != session) continue;
                boolean silenced = false;
                try { silenced = c.isClientSilenced(); } catch (Throwable ignored) { }
                state = silenced ? 1 : 0;
                break;
            }
            if (state != lastSilencedState) {
                lastSilencedState = state;
                if (state == 1) log("!! 本路麦克风被系统静音（并发录音规则），采到的会是静音数据");
                else if (state == 0) log("本路麦克风未被静音");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String lastSourceName = "MIC(1)";

    /** 先按「伪装成目标 uid + 显式内置麦克风」尝试；全部失败再退回自身 uid 的旧路径。 */
    private static AudioRecord open(int rate) {
        int[] sources = new int[]{
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.DEFAULT,
        };
        // 已经 setuid 成目标应用：优先用「带目标包名归属」的 Builder 路径
        // （只靠 uid 不够，缺包名时权限/appops 校验过不了）
        boolean triedForged = false;
        if (android.os.Process.myUid() != 0) {
            if (forgedContext != null) {
                triedForged = true;
                AudioRecord r = tryAll(sources, rate, forgedContext, true);
                if (r != null) return r;
                log("带包名归属的 Builder 路径失败，改用老构造器（只有 uid、没有包名）");
            }
            AudioRecord r = tryLegacy(sources, rate);
            if (r != null) return r;
        }
        if (forgedContext != null && !triedForged) {
            AudioRecord r = tryAll(sources, rate, forgedContext, true);
            if (r != null) return r;
            log("伪装归属 (uid=" + masqUid + ") 全部失败，退回自身归属");
        }
        AudioRecord r = tryAll(sources, rate, null, false);
        if (r != null) return r;
        throw new IllegalStateException("四种 AudioSource 都打不开麦克风");
    }

    /** 老构造器：不传 Context，attribution 就是本进程 uid（setuid 后 = 目标应用 uid）。 */
    private static AudioRecord tryLegacy(int[] sources, int rate) {
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = 1920;
        if (min < 1920 * 2) min = 1920 * 2;   // 固定 40ms 缓冲（20ms 一块，留一块余量）
        for (int i = 0; i < sources.length; i++) {
            AudioRecord r = null;
            try {
                r = new AudioRecord(sources[i], rate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, min);
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    log("legacy source=" + sources[i] + " 构造失败 STATE_UNINITIALIZED uid="
                            + android.os.Process.myUid());
                    r.release();
                    continue;
                }
                if (builtinMic != null) {
                    boolean ok = false;
                    String err = "";
                    try {
                        ok = r.setPreferredDevice(builtinMic);
                    } catch (Throwable t) {
                        err = String.valueOf(t);
                    }
                    log("legacy source=" + sources[i] + " uid=" + android.os.Process.myUid()
                            + " setPreferredDevice(id=" + builtinMic.getId() + ")=" + ok + err);
                }
                r.startRecording();
                if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    lastSourceName = sourceName(sources[i]);
                    String routed = "?";
                    try {
                        AudioDeviceInfo d = r.getRoutedDevice();
                        routed = d == null ? "null" : ("type=" + d.getType() + ",id=" + d.getId());
                    } catch (Throwable ignored) {
                    }
                    log("麦克风就绪 source=" + lastSourceName + " 采样率=" + r.getSampleRate()
                            + " 声道=" + r.getChannelCount() + " 缓冲=" + r.getBufferSizeInFrames()
                            + "帧 会话=" + r.getAudioSessionId() + " uid=" + android.os.Process.myUid()
                            + " routed=" + routed);
                    if (builtinMic != null && !routed.contains("type=15")) {
                        log("!! 没走物理话筒（routed=" + routed + "），可能读到了本 uid 的注入通道");
                    }
                    return r;
                }
                log("legacy source=" + sources[i] + " startRecording 后状态=" + r.getRecordingState());
                r.release();
            } catch (Throwable t) {
                log("legacy source=" + sources[i] + " 异常: " + t);
                if (r != null) {
                    try { r.release(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static AudioRecord tryAll(int[] sources, int rate, Context ctx, boolean forged) {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = 1920;
        if (min < 1920 * 2) min = 1920 * 2;   // 固定 40ms 缓冲（20ms 一块，留一块余量）

        for (int i = 0; i < sources.length; i++) {
            AudioRecord r = null;
            try {
                AudioRecord.Builder b = new AudioRecord.Builder()
                        .setAudioSource(sources[i])
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(min);
                if (ctx != null) b.setContext(ctx);
                r = b.build();
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    log("source=" + sources[i] + " 构造失败 STATE_UNINITIALIZED forged=" + forged);
                    r.release();
                    continue;
                }
                if (builtinMic != null) {
                    // 显式指定物理内置麦克风：走 explicit routing，绕开该 uid 的注入补丁
                    boolean ok = false;
                    try {
                        ok = r.setPreferredDevice(builtinMic);
                    } catch (Throwable t) {
                        log("setPreferredDevice 异常: " + t);
                    }
                    log("source=" + sources[i] + " forged=" + forged
                            + " setPreferredDevice(id=" + builtinMic.getId() + ")=" + ok);
                }
                r.startRecording();
                if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    lastSourceName = sourceName(sources[i]);
                    String routed = "?";
                    try {
                        AudioDeviceInfo d = r.getRoutedDevice();
                        routed = d == null ? "null" : ("type=" + d.getType() + ",id=" + d.getId());
                    } catch (Throwable ignored) {
                    }
                    log("麦克风就绪 source=" + lastSourceName + " 采样率=" + r.getSampleRate()
                            + " 声道=" + r.getChannelCount() + " 缓冲=" + r.getBufferSizeInFrames()
                            + "帧 会话=" + r.getAudioSessionId()
                            + " forged=" + forged + " routed=" + routed);
                    return r;
                }
                log("source=" + sources[i] + " startRecording 后状态=" + r.getRecordingState());
                r.release();
            } catch (Throwable t) {
                log("source=" + sources[i] + " 异常: " + t);
                if (r != null) {
                    try { r.release(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    /** 取系统 Context（app_process 里跟守护进程同一套做法）。 */
    private static Context systemContext() {
        try {
            try { Looper.prepareMainLooper(); } catch (Throwable ignored) {}
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method cur = at.getDeclaredMethod("currentActivityThread");
            cur.setAccessible(true);
            Object thread = cur.invoke(null);
            if (thread == null) {
                Method systemMain = at.getDeclaredMethod("systemMain");
                systemMain.setAccessible(true);
                thread = systemMain.invoke(null);
            }
            Method getCtx = at.getDeclaredMethod("getSystemContext");
            getCtx.setAccessible(true);
            return (Context) getCtx.invoke(thread);
        } catch (Throwable t) {
            log("获取系统 Context 失败: " + t);
            return null;
        }
    }

    private static AudioDeviceInfo findBuiltinMic(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (devices == null) return null;
            AudioDeviceInfo fallback = null;
            for (int i = 0; i < devices.length; i++) {
                AudioDeviceInfo d = devices[i];
                if (d == null || !d.isSource()) continue;
                if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) return d;
                if (fallback == null && d.getType() == AudioDeviceInfo.TYPE_TELEPHONY) fallback = d;
            }
            return fallback;
        } catch (Throwable t) {
            log("查找内置麦克风失败: " + t);
            return null;
        }
    }

    private static String sourceName(int src) {
        switch (src) {
            case MediaRecorder.AudioSource.MIC: return "MIC(1)";
            case MediaRecorder.AudioSource.VOICE_RECOGNITION: return "VOICE_RECOGNITION(6)";
            case MediaRecorder.AudioSource.VOICE_COMMUNICATION: return "VOICE_COMMUNICATION(7)";
            case MediaRecorder.AudioSource.DEFAULT: return "DEFAULT(0)";
            default: return "source" + src;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static FileWriter logWriter;

    /** setuid 之后本进程就不再是 root，写不了 /data/local/tmp，所以日志 fd 必须提前打开、一直复用。 */
    private static void openLog() {
        try { logWriter = new FileWriter(LOG_PATH, true); } catch (Throwable ignored) { }
    }

    private static void log(String msg) {
        String line = TIME.format(new Date()) + " " + msg + "\n";
        if (logWriter != null) {
            try { logWriter.write(line); logWriter.flush(); return; } catch (Throwable ignored) { }
        }
        try (FileWriter w = new FileWriter(LOG_PATH, true)) {
            w.write(line);
        } catch (Throwable ignored) {}
    }
}