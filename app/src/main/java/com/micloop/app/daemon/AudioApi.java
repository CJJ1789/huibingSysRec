package com.micloop.app.daemon;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 按 MeKit 5.5.0 的反射链路封装 AudioPolicy：
 *   - 目标：MIX_ROLE_INJECTOR + RULE_MATCH_UID -> 注册策略 -> createAudioTrackSource
 *   - 来源：MIX_ROLE_PLAYERS  + RULE_MATCH_UID -> 注册策略 -> 取 registration ->
 *           REMOTE_SUBMIX AudioRecord（addr=registration, fixedVolume）
 *
 * 与 MeKit 原版不同的是：这里把「打开一个目标」「打开一个来源」拆成独立方法，
 * 方便 MicSession 同时打开多个来源并在软件里混音。
 */
final class AudioApi {

    static final int SAMPLE_RATE = 48000;

    final Context context;
    final AudioManager audioManager;

    final Class<?> cRule;
    final Class<?> cRuleBuilder;
    final Class<?> cMix;
    final Class<?> cMixBuilder;
    final Class<?> cPolicy;
    final Class<?> cPolicyBuilder;

    final Constructor<?> ruleBuilderCtor;
    final Constructor<?> mixBuilderCtor;
    final Constructor<?> policyBuilderCtor;

    final Method ruleAddMixRule;
    final Method ruleBuild;
    final Method mixSetFormat;
    final Method mixSetFlags;
    final Method mixBuild;
    final Method policyAddMix;
    final Method policyBuild;

    final Method setTargetMixRole;      // 可能不存在
    final Method setTargetMixType;      // 可能不存在
    final Method registerStatic;        // AudioManager.registerAudioPolicyStatic(AudioPolicy)
    final Method registerInstance;      // AudioManager.registerAudioPolicy(AudioPolicy)
    final Method unregisterInstance;    // AudioManager.unregisterAudioPolicy(AudioPolicy)
    final Method unregisterAsync;       // AudioManager.unregisterAudioPolicyAsync(AudioPolicy)
    final Method unregisterStaticAsync; // AudioManager.unregisterAudioPolicyAsyncStatic(AudioPolicy)
    final Method createAudioTrackSource;

    final int ruleMatchUid;
    final int roleInjector;
    final int rolePlayers;
    final int mixTypeRecorders;
    final int mixTypePlayers;
    final int routeLoopBack;
    final int routeRender;
    final int routeLoopBackRender;
    final int routeFlags;
    final int usageVirtualSource;
    final int sourceRemoteSubmix;

    private AudioApi(Context context, AudioManager am) throws Exception {
        this.context = context;
        this.audioManager = am;

        cRule = Class.forName("android.media.audiopolicy.AudioMixingRule");
        cRuleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        cMix = Class.forName("android.media.audiopolicy.AudioMix");
        cMixBuilder = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        cPolicy = Class.forName("android.media.audiopolicy.AudioPolicy");
        cPolicyBuilder = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");

        Constructor<?> c1 = cRuleBuilder.getDeclaredConstructor();
        c1.setAccessible(true);
        ruleBuilderCtor = c1;
        Constructor<?> c2 = cMixBuilder.getDeclaredConstructor(cRule);
        c2.setAccessible(true);
        mixBuilderCtor = c2;
        Constructor<?> c3 = cPolicyBuilder.getDeclaredConstructor(Context.class);
        c3.setAccessible(true);
        policyBuilderCtor = c3;

        ruleAddMixRule = findMethod(cRuleBuilder, "addMixRule", 2);
        ruleBuild = findMethod(cRuleBuilder, "build", 0);
        mixSetFormat = findMethod(cMixBuilder, "setFormat", 1);
        mixSetFlags = findMethod(cMixBuilder, "setRouteFlags", 1);
        mixBuild = findMethod(cMixBuilder, "build", 0);
        policyAddMix = findMethod(cPolicyBuilder, "addMix", 1);
        policyBuild = findMethod(cPolicyBuilder, "build", 0);

        setTargetMixRole = optionalMethod(cRuleBuilder, "setTargetMixRole", int.class);
        setTargetMixType = optionalMethod(cRuleBuilder, "setTargetMixType", int.class);

        registerStatic = declaredMethod(AudioManager.class, "registerAudioPolicyStatic", cPolicy);
        registerInstance = declaredMethod(AudioManager.class, "registerAudioPolicy", cPolicy);
        unregisterInstance = declaredMethod(AudioManager.class, "unregisterAudioPolicy", cPolicy);
        unregisterAsync = declaredMethod(AudioManager.class, "unregisterAudioPolicyAsync", cPolicy);
        unregisterStaticAsync = declaredMethod(AudioManager.class, "unregisterAudioPolicyAsyncStatic", cPolicy);
        createAudioTrackSource = findMethod(cPolicy, "createAudioTrackSource", 1);

        if (ruleAddMixRule == null || ruleBuild == null || mixBuild == null
                || policyAddMix == null || policyBuild == null) {
            throw new IllegalStateException("AudioPolicy 反射方法不完整");
        }
        if (registerStatic == null && registerInstance == null) {
            throw new IllegalStateException("AudioManager 没有可用的 registerAudioPolicy 方法");
        }

        Integer v;
        v = findIntConstant("RULE_MATCH_UID", cRule, cRuleBuilder, cMix);
        ruleMatchUid = v != null ? v : 4;
        v = findIntConstant("MIX_ROLE_INJECTOR", cRule, cRuleBuilder, cMix, cMixBuilder);
        roleInjector = v != null ? v : -1;
        v = findIntConstant("MIX_ROLE_PLAYERS", cRule, cRuleBuilder, cMix, cMixBuilder);
        rolePlayers = v != null ? v : -1;
        v = findIntConstant("MIX_TYPE_RECORDERS", cMix, cMixBuilder, cRule);
        mixTypeRecorders = v != null ? v : 1;
        v = findIntConstant("MIX_TYPE_PLAYERS", cMix, cMixBuilder, cRule);
        mixTypePlayers = v != null ? v : 0;
        Integer lb = findIntConstant("ROUTE_FLAG_LOOP_BACK", cMix, cMixBuilder);
        Integer r = findIntConstant("ROUTE_FLAG_RENDER", cMix, cMixBuilder);
        routeLoopBack = lb != null ? lb : 2;
        routeRender = r != null ? r : 4;
        v = findIntConstant("ROUTE_FLAG_LOOP_BACK_RENDER", cMix, cMixBuilder);
        routeLoopBackRender = v != null ? v : (routeLoopBack | routeRender);
        // 保留 MeKit 默认组合；实际打开时会按 [LOOP_BACK, LOOP_BACK_RENDER, RENDER] 重试。
        routeFlags = routeLoopBackRender;
        v = findIntConstant("USAGE_VIRTUAL_SOURCE", AudioAttributes.class, AudioAttributes.Builder.class);
        usageVirtualSource = v != null ? v : 15;
        int rs = 9;
        try {
            Field f = MediaRecorder.AudioSource.class.getField("REMOTE_SUBMIX");
            rs = f.getInt(null);
        } catch (Throwable ignored) {
        }
        sourceRemoteSubmix = rs;
    }

    static AudioApi create(Context context) throws Exception {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) throw new IllegalStateException("AudioManager 获取失败");
        return new AudioApi(context, am);
    }

    String describe() {
        return "ruleMatchUid=" + ruleMatchUid
                + " roleInjector=" + roleInjector
                + " rolePlayers=" + rolePlayers
                + " mixTypeRecorders=" + mixTypeRecorders
                + " mixTypePlayers=" + mixTypePlayers
                + " routeFlags=" + routeFlags
                + " loopBack=" + routeLoopBack
                + " render=" + routeRender
                + " loopBackRender=" + routeLoopBackRender
                + " usageVirtualSource=" + usageVirtualSource
                + " remoteSubmix=" + sourceRemoteSubmix
                + " setRole=" + (setTargetMixRole != null)
                + " setType=" + (setTargetMixType != null)
                + " staticReg=" + (registerStatic != null);
    }

    // ------------------------------------------------------------ 目标注入

    /**
     * @param bufferFrames 目标注入通道的缓冲帧数（48000Hz 下 4800=100ms，2880=60ms，1920=40ms）。
     *                     缓冲越小延迟越低，但目标应用成簇读取时更容易断音，所以由每个目标自己选。
     */
    TargetHandle openTarget(int targetUid, int bufferFrames) throws Exception {
        if (targetUid <= 0) throw new IllegalArgumentException("无效目标 uid=" + targetUid);
        Object rule = buildRule(targetUid, roleInjector, mixTypeRecorders);
        Exception last = null;
        int[] candidateFlags = targetRouteCandidates();

        // 某些 ROM 的 AudioPolicy 不允许注入 Mix 使用 RENDER（报错：
        // Input device is not supported with ROUTE_FLAG_RENDER）。
        // 因此先试纯 LOOP_BACK，再试 MeKit 的 LOOP_BACK_RENDER，最后才试 RENDER。
        for (int fi = 0; fi < candidateFlags.length; fi++) {
            int flags = candidateFlags[fi];
            Object policy = null;
            Object mix = null;
            AudioTrack track = null;
            try {
                mix = buildMix(rule, flags);
                policy = buildPolicy(mix);
                register(policy, "target uid=" + targetUid + " flags=0x" + Integer.toHexString(flags));

                if (createAudioTrackSource != null) {
                    try {
                        createAudioTrackSource.setAccessible(true);
                        Object o = createAudioTrackSource.invoke(policy, mix);
                        if (o instanceof AudioTrack) {
                            track = (AudioTrack) o;
                        } else {
                            MicServerMain.logLine("createAudioTrackSource 返回 "
                                    + (o == null ? "null" : o.getClass().getName())
                                    + " uid=" + targetUid + " flags=0x" + Integer.toHexString(flags));
                        }
                    } catch (Throwable t) {
                        MicServerMain.logLine("createAudioTrackSource 异常 uid=" + targetUid
                                + " flags=0x" + Integer.toHexString(flags) + ": " + MicServerMain.brief(t));
                    }
                }

                if (track == null) {
                    String reg = registrationOf(mix);
                    MicServerMain.logLine("目标 uid=" + targetUid + " 回退普通 AudioTrack reg=" + reg
                            + " flags=0x" + Integer.toHexString(flags));
                    track = buildOrdinaryTrack(reg);
                }
                if (track == null) {
                    throw new IllegalStateException("无法创建目标注入 AudioTrack (uid=" + targetUid
                            + ", flags=0x" + Integer.toHexString(flags) + ")");
                }
                for (int i = 0; i < 30 && track.getState() != AudioTrack.STATE_INITIALIZED; i++) {
                    try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                }
                if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                    int st = track.getState();
                    throw new IllegalStateException("目标注入通道未初始化 (state=" + st
                            + ", flags=0x" + Integer.toHexString(flags) + ")");
                }
                // 注入缓冲长度直接决定「声音晚多久才到目标应用」：缓冲里堆着的音频就是延迟。
                // 所以每个目标可以单独选 100ms（无损最稳）/ 60ms（均衡）/ 40ms（低延迟）。
                // 上一版卡到 20ms（960 帧）时，系统侧只要成簇消费一次，写入就被堵死，
                // 混音队列随即被裁成 10ms 一块 → 录音变成「10ms 响、50ms 静音」的碎块，
                // 因此低延迟预设也留了 40ms，而不是贴着一个写块（20ms）。
                int reqFrames = bufferFrames > 0 ? bufferFrames : 4800;
                try {
                    int cur = track.getBufferSizeInFrames();
                    int cap = track.getBufferCapacityInFrames();
                    int want = Math.min(reqFrames, cap > 0 ? cap : reqFrames);
                    if (cur != want) {
                        int r = track.setBufferSizeInFrames(want);
                        MicServerMain.logLine("目标通道缓冲调整 uid=" + targetUid + " frames " + cur
                                + " -> " + r + " (capacity=" + cap + ")");
                    } else {
                        MicServerMain.logLine("目标通道缓冲 uid=" + targetUid + " frames=" + cur
                                + " capacity=" + cap);
                    }
                } catch (Throwable t) {
                    MicServerMain.logLine("目标通道缓冲调整失败 uid=" + targetUid + ": " + MicServerMain.brief(t));
                }
                try {
                    track.play();
                } catch (Throwable t) {
                    MicServerMain.logLine("track.play 异常 uid=" + targetUid + ": " + MicServerMain.brief(t));
                }
                MicServerMain.logLine("目标通道已创建 uid=" + targetUid
                        + " flags=0x" + Integer.toHexString(flags)
                        + " trackState=" + track.getState()
                        + " playState=" + track.getPlayState()
                        + " sampleRate=" + track.getSampleRate()
                        + " channelCount=" + track.getChannelCount());
                return new TargetHandle(targetUid, policy, track);
            } catch (Throwable t) {
                last = t instanceof Exception ? (Exception) t : new IllegalStateException(t);
                MicServerMain.logLine("目标路由 flags=0x" + Integer.toHexString(flags)
                        + " 失败 uid=" + targetUid + ": " + MicServerMain.brief(last));
                if (track != null) {
                    try { track.release(); } catch (Throwable ignored) {}
                }
                if (policy != null) unregister(policy);
            }
        }
        throw new IllegalStateException("目标 uid=" + targetUid
                + " 所有路由标志均失败，最后错误：" + MicServerMain.brief(last));
    }

    private int[] targetRouteCandidates() {
        java.util.LinkedHashSet<Integer> set = new java.util.LinkedHashSet<Integer>();
        set.add(routeLoopBack);
        set.add(routeLoopBackRender);
        set.add(routeRender);
        return toIntArray(set);
    }

    private int[] captureRouteCandidates() {
        java.util.LinkedHashSet<Integer> set = new java.util.LinkedHashSet<Integer>();
        // 保持 MeKit 的尝试顺序：LOOP_BACK_RENDER，再纯 LOOP_BACK，最后 RENDER。
        set.add(routeLoopBackRender);
        set.add(routeLoopBack);
        set.add(routeRender);
        return toIntArray(set);
    }

    private static int[] toIntArray(java.util.Set<Integer> set) {
        int[] a = new int[set.size()];
        int i = 0;
        for (Integer v : set) a[i++] = v;
        return a;
    }

    private AudioTrack buildOrdinaryTrack(String registration) {
        if (registration == null || registration.length() == 0) return null;
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        int buf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (buf < 4096) buf = 4096;
        Method addTag = optionalMethod(AudioAttributes.Builder.class, "addTag", String.class);
        Method setContext = optionalMethod(AudioTrack.Builder.class, "setContext", Context.class);
        int[] modes = new int[]{AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, AudioTrack.PERFORMANCE_MODE_NONE};
        for (int mode : modes) {
            AudioTrack t = null;
            try {
                AudioAttributes.Builder ab = new AudioAttributes.Builder();
                ab.setUsage(usageVirtualSource);
                if (addTag != null) {
                    String tag = registration.startsWith("addr=") ? registration : "addr=" + registration;
                    addTag.invoke(ab, tag);
                }
                AudioTrack.Builder tb = new AudioTrack.Builder()
                        .setAudioAttributes(ab.build())
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(buf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(mode);
                if (setContext != null) setContext.invoke(tb, context);
                t = tb.build();
            } catch (Throwable e) {
                MicServerMain.logLine("普通 AudioTrack 创建异常 mode=" + mode + ": " + MicServerMain.brief(e));
            }
            if (t != null) {
                if (t.getState() == AudioTrack.STATE_INITIALIZED) return t;
                try { t.release(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 来源采集

    CaptureHandle openCapture(int sourceUid) throws Exception {
        if (sourceUid <= 0) throw new IllegalArgumentException("无效来源 uid=" + sourceUid);
        Object rule = buildRule(sourceUid, rolePlayers, mixTypePlayers);
        Exception last = null;
        int[] candidateFlags = captureRouteCandidates();

        for (int fi = 0; fi < candidateFlags.length; fi++) {
            int flags = candidateFlags[fi];
            Object policy = null;
            Object mix = null;
            AudioRecord rec = null;
            try {
                mix = buildMix(rule, flags);
                policy = buildPolicy(mix);
                register(policy, "source uid=" + sourceUid
                        + " flags=0x" + Integer.toHexString(flags));
                String reg = registrationOf(mix);
                if (reg == null || reg.length() == 0) {
                    throw new IllegalStateException("来源 uid=" + sourceUid + " 未取得 mix registration");
                }
                MicServerMain.logLine("来源策略已注册 uid=" + sourceUid + " reg=" + reg
                        + " flags=0x" + Integer.toHexString(flags));

                int channels = 2;
                try {
                    // 优先按混音格式申请 48k 立体声（CHANNEL_IN_STEREO）：左右声道原样保留，不损音质
                    rec = buildRecord(reg, true);
                } catch (Throwable t) {
                    MicServerMain.logLine("来源 uid=" + sourceUid + " 立体声 AudioRecord 失败: "
                            + MicServerMain.brief(t));
                }
                if (rec == null) {
                    try {
                        // 个别 ROM 不接受立体声时退回单声道（单声道会在 Mixer 里复制成左右声道）
                        rec = buildRecord(reg, false);
                    } catch (Throwable t) {
                        MicServerMain.logLine("来源 uid=" + sourceUid + " 单声道回退失败: "
                                + MicServerMain.brief(t));
                    }
                    if (rec != null) channels = 1;
                }
                if (rec == null) {
                    throw new IllegalStateException("无法创建 REMOTE_SUBMIX AudioRecord (uid="
                            + sourceUid + ") reg=" + reg);
                }
                MicServerMain.logLine("来源采集通道已创建 uid=" + sourceUid
                        + " channels=" + channels + " state=" + rec.getState()
                        + " sampleRate=" + rec.getSampleRate()
                        + " flags=0x" + Integer.toHexString(flags));
                return new CaptureHandle(sourceUid, policy, rec, channels);
            } catch (Throwable t) {
                last = t instanceof Exception ? (Exception) t : new IllegalStateException(t);
                MicServerMain.logLine("来源路由 flags=0x" + Integer.toHexString(flags)
                        + " 失败 uid=" + sourceUid + ": " + MicServerMain.brief(last));
                if (rec != null) {
                    try { rec.release(); } catch (Throwable ignored) {}
                }
                if (policy != null) unregister(policy);
            }
        }
        throw new IllegalStateException("来源 uid=" + sourceUid
                + " 所有路由标志均失败，最后错误：" + MicServerMain.brief(last));
    }

    /** stereo=false 时按 MeKit 原版申请 48k 单声道（CHANNEL_IN_MONO=16）；true 时申请立体声。 */
    private AudioRecord buildRecord(String registration, boolean stereo) throws Exception {
        int source = sourceRemoteSubmix;
        AudioAttributes attrs = null;
        try {
            AudioAttributes.Builder ab = new AudioAttributes.Builder();
            Method preset = optionalMethod(AudioAttributes.Builder.class, "setInternalCapturePreset", int.class);
            if (preset == null) preset = optionalMethod(AudioAttributes.Builder.class, "setCapturePreset", int.class);
            if (preset != null) preset.invoke(ab, source);
            Method addTag = optionalMethod(AudioAttributes.Builder.class, "addTag", String.class);
            if (addTag != null) {
                addTag.invoke(ab, "addr=" + registration);
                addTag.invoke(ab, "fixedVolume");
            }
            attrs = ab.build();
        } catch (Throwable t) {
            MicServerMain.logLine("AudioAttributes 构造失败: " + MicServerMain.brief(t));
        }

        if (!stereo) {
            AudioRecord r = buildRecordOnce(attrs, source, AudioFormat.CHANNEL_IN_MONO, true);
            if (r != null) return r;
            return null;
        }
        // 立体声回退：必须用 CHANNEL_IN_STEREO(12)，不能用输出掩码 4
        return buildRecordOnce(attrs, source, AudioFormat.CHANNEL_IN_STEREO, false);
    }

    private AudioRecord buildRecordOnce(AudioAttributes attrs, int source, int channelMask, boolean withContext) throws Exception {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(channelMask)
                .build();
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        // 采集缓冲留 4 倍余量（约 80~100ms）：我们自己的采集线程是阻塞读、拿到就搬走，
        // 所以缓冲大小不影响延迟，只用来吸收系统 RecordThread 成簇投递的抖动，
        // 避免缓冲区溢出把整段声音丢掉（上一版卡在最小缓冲，疑似就是被打成 10ms/60ms 的碎片）。
        if (min <= 0) min = 1920;
        min *= 4;
        Method setAA = optionalMethod(AudioRecord.Builder.class, "setAudioAttributes", AudioAttributes.class);
        Method setCtx = optionalMethod(AudioRecord.Builder.class, "setContext", Context.class);

        // 先走 MeKit 的 AudioAttributes 路径，再退到直接 setAudioSource
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                AudioRecord.Builder b = new AudioRecord.Builder();
                boolean usedAttrs = false;
                if (attempt == 0 && attrs != null && setAA != null) {
                    setAA.invoke(b, attrs);
                    usedAttrs = true;
                } else {
                    b.setAudioSource(source);
                }
                b.setAudioFormat(format).setBufferSizeInBytes(min);
                if (attempt == 0 && withContext && setCtx != null) setCtx.invoke(b, context);
                AudioRecord r = b.build();
                if (r != null && r.getState() == AudioRecord.STATE_INITIALIZED) {
                    return r;
                }
                if (r != null) {
                    try { r.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                if (attempt == 1) {
                    MicServerMain.logLine("AudioRecord.build 失败 mask=" + channelMask + ": " + MicServerMain.brief(t));
                }
            }
        }
        return null;
    }

    private String registrationOf(Object mix) {
        try {
            Method m = findMethod(cMix, "getRegistration", 0);
            if (m == null) return "";
            m.setAccessible(true);
            Object o = m.invoke(mix);
            return o instanceof String ? (String) o : "";
        } catch (Throwable t) {
            MicServerMain.logLine("getRegistration 异常: " + MicServerMain.brief(t));
            return "";
        }
    }

    // ------------------------------------------------------------ 策略构建/注册

    private Object buildRule(int uid, int role, int mixType) throws Exception {
        Object rb = ruleBuilderCtor.newInstance();
        if (setTargetMixRole != null && role >= 0) {
            setTargetMixRole.invoke(rb, role);
        } else if (setTargetMixType != null) {
            setTargetMixType.invoke(rb, mixType);
        } else {
            throw new IllegalStateException("AudioMixingRule.Builder 既没有 setTargetMixRole 也没有 setTargetMixType");
        }
        ruleAddMixRule.invoke(rb, ruleMatchUid, uid);
        return ruleBuild.invoke(rb);
    }

    private Object buildMix(Object rule, int flags) throws Exception {
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        Object mb = mixBuilderCtor.newInstance(rule);
        mixSetFormat.invoke(mb, format);
        mixSetFlags.invoke(mb, flags);
        return mixBuild.invoke(mb);
    }

    private Object buildPolicy(Object mix) throws Exception {
        Object pb = policyBuilderCtor.newInstance(context);
        try {
            Method setLooper = optionalMethod(cPolicyBuilder, "setLooper", Looper.class);
            if (setLooper != null && Looper.myLooper() != null) setLooper.invoke(pb, Looper.myLooper());
        } catch (Throwable ignored) {
        }
        policyAddMix.invoke(pb, mix);
        return policyBuild.invoke(pb);
    }

    private void register(Object policy, String label) throws Exception {
        StringBuilder fail = new StringBuilder();
        if (registerStatic != null) {
            try {
                registerStatic.setAccessible(true);
                Object r = registerStatic.invoke(null, policy);
                int rc = r instanceof Integer ? (Integer) r : -999;
                MicServerMain.logLine("registerAudioPolicyStatic(" + label + ") rc=" + rc);
                if (rc == 0) return;
                fail.append("static=").append(rc);
            } catch (Throwable t) {
                MicServerMain.logLine("registerAudioPolicyStatic 异常(" + label + "): " + MicServerMain.brief(t));
                fail.append("static=").append(MicServerMain.brief(t));
            }
        }
        if (registerInstance != null) {
            try {
                registerInstance.setAccessible(true);
                Object r = registerInstance.invoke(audioManager, policy);
                int rc = r instanceof Integer ? (Integer) r : -999;
                MicServerMain.logLine("registerAudioPolicy(" + label + ") rc=" + rc);
                if (rc == 0) return;
                if (fail.length() > 0) fail.append(' ');
                fail.append("instance=").append(rc);
            } catch (Throwable t) {
                if (fail.length() > 0) fail.append(' ');
                fail.append("instance=").append(MicServerMain.brief(t));
            }
        }
        throw new IllegalStateException("registerAudioPolicy 失败(" + label + "): " + fail);
    }

    void unregister(Object policy) {
        if (policy == null) return;
        try {
            if (unregisterStaticAsync != null) {
                unregisterStaticAsync.setAccessible(true);
                unregisterStaticAsync.invoke(null, policy);
                return;
            }
        } catch (Throwable t) {
            MicServerMain.logLine("unregisterAudioPolicyAsyncStatic 异常: " + MicServerMain.brief(t));
        }
        try {
            if (unregisterAsync != null) {
                unregisterAsync.setAccessible(true);
                unregisterAsync.invoke(audioManager, policy);
                return;
            }
        } catch (Throwable t) {
            MicServerMain.logLine("unregisterAudioPolicyAsync 异常: " + MicServerMain.brief(t));
        }
        try {
            if (unregisterInstance != null) {
                unregisterInstance.setAccessible(true);
                unregisterInstance.invoke(audioManager, policy);
            }
        } catch (Throwable t) {
            MicServerMain.logLine("unregisterAudioPolicy 异常: " + MicServerMain.brief(t));
        }
    }

    // ------------------------------------------------------------ 反射工具

    static final class TargetHandle {
        final int uid;
        final Object policy;
        final AudioTrack track;

        TargetHandle(int uid, Object policy, AudioTrack track) {
            this.uid = uid;
            this.policy = policy;
            this.track = track;
        }
    }

    static final class CaptureHandle {
        final int uid;
        final Object policy;
        final AudioRecord record;
        final int channels;

        CaptureHandle(int uid, Object policy, AudioRecord record, int channels) {
            this.uid = uid;
            this.policy = policy;
            this.record = record;
            this.channels = channels;
        }
    }

    private static Method findMethod(Class<?> cls, String name, int paramCount) {
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (Method m : cls.getMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                    try { m.setAccessible(true); } catch (Throwable ignored) {}
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method declaredMethod(Class<?> cls, String name, Class<?>... types) {
        try {
            Method m = cls.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method optionalMethod(Class<?> cls, String name, Class<?>... types) {
        try {
            Method m = cls.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
        }
        try {
            Method m = cls.getMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer findIntConstant(String name, Class<?>... classes) {
        for (Class<?> cls : classes) {
            if (cls == null) continue;
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    if (Modifier.isStatic(f.getModifiers()) && (f.getType() == int.class || f.getType() == Integer.class)) {
                        return f.getInt(null);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }
}
