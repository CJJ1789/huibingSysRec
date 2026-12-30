package com.micloop.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.util.Locale

/**
 * 一个被选中的应用（替换目标或音频来源）。
 * latencyMs 只对音频来源有意义：这一路音频整体额外往后推多少毫秒（0 = 完全不推迟）。
 * 每个来源单独设置，因为不同音源对同步的要求不一样（麦克风要跟嘴同步，音乐可以多等一点）。
 */
data class SelectedApp(
    val pkg: String,
    val label: String,
    val gain: Int = 100,
    val latencyMs: Int = 0,
)

/** 启动器里可见的已安装应用（带拼音索引，供搜索用） */
data class AppInfo(
    val pkg: String,
    val label: String,
    val uid: Int,
    val icon: Drawable?,
    val pinyin: String = "",
    val initials: String = "",
)

/** 所有持久化设置：目标/来源/音量、本地音频、麦克风、声音处理、UI 外观 */
object Store {
    /** 每一路音源额外延迟的可调范围（毫秒）：0 = 不推迟，越大越稳但越不同步。 */
    const val MIN_LATENCY_MS = 0
    const val MAX_LATENCY_MS = 200

    /**
     * 写给目标应用的注入缓冲（毫秒），固定值不再暴露给用户：
     * 一块混音数据是 20ms，40ms 刚好能装两块，既不会像 20ms 那样被切碎，也不会拖长延迟。
     */
    const val TARGET_BUFFER_MS = 40

    /** 默认主题色 0xFF2B6A5A（原来的墨绿） */
    val DEFAULT_SEED_COLOR = 0xFF2B6A5A.toInt()

    private const val NAME = "wanghuibing_mic_v27"
    private const val K_TARGETS = "targets_json"
    private const val K_SOURCES = "sources_json"
    private const val K_AUTO_TARGET = "auto_target_done"
    private const val K_MUSIC_PATH = "music_path"
    private const val K_MUSIC_NAME = "music_name"
    private const val K_LOOP = "music_loop"
    private const val K_MUSIC_GAIN = "music_gain"
    private const val K_MIC_ON = "mic_enabled"
    private const val K_MIC_GAIN = "mic_gain"
    private const val K_MIC_LATENCY = "mic_latency"

    // 声音处理（降噪 / 炸麦）
    private const val K_DENOISE_ON = "dsp_denoise_on"
    private const val K_DENOISE_LEVEL = "dsp_denoise_level"
    private const val K_EXPLODE_ON = "dsp_explode_on"
    private const val K_EXPLODE_LEVEL = "dsp_explode_level"
    private const val K_EXPLODE_EFFECT = "dsp_explode_effect"

    // 外观设置
    private const val K_LOOK = "ui_look"
    private const val K_SHADE = "ui_shade"
    private const val K_WALLPAPER = "ui_wallpaper"
    private const val K_GLASS = "ui_glass"
    private const val K_LIST_STYLE = "ui_list_style"
    private const val K_TOP_BAR = "ui_top_bar"
    private const val K_LANG = "ui_lang"
    private const val K_SEED_COLOR = "ui_seed_color"

    @Volatile
    private var cachedApps: List<AppInfo>? = null

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ 应用列表

    /** 启动器可见的应用，按名称排序，排除自身；同时生成拼音索引。 */
    fun loadApps(c: Context, force: Boolean = false): List<AppInfo> {
        cachedApps?.let { if (!force) return it }
        val ctx = c.applicationContext
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (t: Throwable) {
            emptyList()
        }
        val seen = HashSet<String>()
        val list = ArrayList<AppInfo>()
        for (ri in resolved) {
            val ai: ApplicationInfo = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (pkg == ctx.packageName) continue
            if (!seen.add(pkg)) continue
            val label = try {
                ri.loadLabel(pm)?.toString() ?: pkg
            } catch (t: Throwable) {
                pkg
            }
            val icon = try {
                ri.loadIcon(pm)
            } catch (t: Throwable) {
                null
            }
            val py = Pinyin.indexPath(label)
            list.add(AppInfo(pkg, label, ai.uid, icon, py.first, py.second))
        }
        val collator = Collator.getInstance(Locale.CHINA)
        list.sortWith { a, b -> collator.compare(a.label, b.label) }
        cachedApps = list
        return list
    }

    /** 搜索匹配：应用名 / 包名 / 全拼 / 首字母，忽略大小写，ü 与 v/u 通用。 */
    fun matches(info: AppInfo, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        if (info.label.contains(q, ignoreCase = true)) return true
        if (info.pkg.contains(q, ignoreCase = true)) return true
        val key = Pinyin.canonical(q)
        if (key.isEmpty()) return false
        return info.pinyin.contains(key) || info.initials.contains(key)
    }

    /** 默认目标：快手直播伴侣（按应用名匹配）。 */
    fun findKuaishouCompanion(c: Context): AppInfo? {
        val apps = loadApps(c)
        return apps.firstOrNull { it.label.contains("快手直播伴侣") }
            ?: apps.firstOrNull { it.pkg.startsWith("com.kuaishou") && it.label.contains("直播伴侣") }
    }

    /** 首次启动自动把「快手直播伴侣」设为替换目标；没安装则下次启动再试。 */
    fun ensureDefaultTarget(c: Context) {
        val prefs = sp(c)
        if (prefs.getBoolean(K_AUTO_TARGET, false)) return
        if (getSelections(prefs, K_TARGETS).isNotEmpty()) {
            prefs.edit().putBoolean(K_AUTO_TARGET, true).apply()
            return
        }
        val app = findKuaishouCompanion(c) ?: return
        setSelections(c, K_TARGETS, listOf(SelectedApp(app.pkg, app.label, 100)))
        prefs.edit().putBoolean(K_AUTO_TARGET, true).apply()
    }

    fun uidOf(c: Context, pkg: String): Int {
        return try {
            c.applicationContext.packageManager.getPackageUid(pkg, 0)
        } catch (t: Throwable) {
            -1
        }
    }

    // ------------------------------------------------------------ 目标/来源

    fun targets(c: Context): List<SelectedApp> = getSelections(sp(c), K_TARGETS)

    fun setTargets(c: Context, list: List<SelectedApp>) = setSelections(c, K_TARGETS, list)

    fun sources(c: Context): List<SelectedApp> = getSelections(sp(c), K_SOURCES)

    fun setSources(c: Context, list: List<SelectedApp>) = setSelections(c, K_SOURCES, list)

    /** 设置某一路音源的额外延迟。 */
    fun micLatency(c: Context): Int =
        sp(c).getInt(K_MIC_LATENCY, 0).coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS)

    fun setMicLatency(c: Context, ms: Int) =
        sp(c).edit().putInt(K_MIC_LATENCY, ms.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS)).apply()

    fun setSourceLatency(c: Context, pkg: String, latencyMs: Int) {
        val v = latencyMs.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS)
        val list = sources(c).map { if (it.pkg == pkg) it.copy(latencyMs = v) else it }
        setSources(c, list)
    }

    fun setSourceGain(c: Context, pkg: String, gain: Int) {
        val g = gain.coerceIn(0, 100)
        val list = sources(c).map { if (it.pkg == pkg) it.copy(gain = g) else it }
        setSources(c, list)
    }

    private fun getSelections(prefs: SharedPreferences, key: String): List<SelectedApp> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val out = ArrayList<SelectedApp>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("pkg", "")
                if (pkg.isEmpty()) continue
                out.add(
                    SelectedApp(
                        pkg = pkg,
                        label = o.optString("label", pkg),
                        gain = o.optInt("gain", 100).coerceIn(0, 100),
                        latencyMs = o.optInt("latency", 0).coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS),
                    )
                )
            }
        } catch (t: Throwable) {
            // 损坏的数据按空处理
        }
        return out
    }

    private fun setSelections(c: Context, key: String, list: List<SelectedApp>) {
        val arr = JSONArray()
        for (s in list) {
            val o = JSONObject()
            o.put("pkg", s.pkg)
            o.put("label", s.label)
            o.put("gain", s.gain.coerceIn(0, 100))
            o.put("latency", s.latencyMs.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS))
            arr.put(o)
        }
        sp(c).edit().putString(key, arr.toString()).apply()
    }

    // ------------------------------------------------------------ 本地音频 / 麦克风

    fun musicPath(c: Context): String = sp(c).getString(K_MUSIC_PATH, "") ?: ""

    fun musicName(c: Context): String = sp(c).getString(K_MUSIC_NAME, "") ?: ""

    fun setMusic(c: Context, path: String?, name: String?) {
        sp(c).edit().putString(K_MUSIC_PATH, path ?: "").putString(K_MUSIC_NAME, name ?: "").apply()
    }

    fun musicLoop(c: Context): Boolean = sp(c).getBoolean(K_LOOP, true)

    fun setMusicLoop(c: Context, loop: Boolean) = sp(c).edit().putBoolean(K_LOOP, loop).apply()

    fun musicGain(c: Context): Int = sp(c).getInt(K_MUSIC_GAIN, 100).coerceIn(0, 100)

    fun setMusicGain(c: Context, gain: Int) =
        sp(c).edit().putInt(K_MUSIC_GAIN, gain.coerceIn(0, 100)).apply()

    fun micEnabled(c: Context): Boolean = sp(c).getBoolean(K_MIC_ON, false)

    fun setMicEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean(K_MIC_ON, on).apply()

    fun micGain(c: Context): Int = sp(c).getInt(K_MIC_GAIN, 100).coerceIn(0, 100)

    fun setMicGain(c: Context, gain: Int) =
        sp(c).edit().putInt(K_MIC_GAIN, gain.coerceIn(0, 100)).apply()

    // ------------------------------------------------------------ 降噪 / 炸麦

    fun denoiseOn(c: Context): Boolean = sp(c).getBoolean(K_DENOISE_ON, false)

    fun setDenoiseOn(c: Context, on: Boolean) = sp(c).edit().putBoolean(K_DENOISE_ON, on).apply()

    fun denoiseLevel(c: Context): Int = sp(c).getInt(K_DENOISE_LEVEL, 70).coerceIn(0, 100)

    fun setDenoiseLevel(c: Context, v: Int) =
        sp(c).edit().putInt(K_DENOISE_LEVEL, v.coerceIn(0, 100)).apply()

    fun explodeOn(c: Context): Boolean = sp(c).getBoolean(K_EXPLODE_ON, false)

    fun setExplodeOn(c: Context, on: Boolean) = sp(c).edit().putBoolean(K_EXPLODE_ON, on).apply()

    fun explodeLevel(c: Context): Int = sp(c).getInt(K_EXPLODE_LEVEL, 60).coerceIn(1, 100)

    fun setExplodeLevel(c: Context, v: Int) =
        sp(c).edit().putInt(K_EXPLODE_LEVEL, v.coerceIn(1, 100)).apply()

    /** 0..6，对应 经典爆音 / 电流声 / 破音 / 白噪音 / 机器人 / 恶魔声 / 回音 */
    fun explodeEffect(c: Context): Int = sp(c).getInt(K_EXPLODE_EFFECT, 0).coerceIn(0, 6)

    fun setExplodeEffect(c: Context, v: Int) =
        sp(c).edit().putInt(K_EXPLODE_EFFECT, v.coerceIn(0, 6)).apply()

    // ------------------------------------------------------------ UI 设置

    fun look(c: Context): String = sp(c).getString(K_LOOK, "mochi") ?: "mochi"

    fun setLook(c: Context, v: String) = sp(c).edit().putString(K_LOOK, v).apply()

    fun shade(c: Context): String = sp(c).getString(K_SHADE, "system") ?: "system"

    fun setShade(c: Context, v: String) = sp(c).edit().putString(K_SHADE, v).apply()

    fun wallpaperColors(c: Context): Boolean = sp(c).getBoolean(K_WALLPAPER, true)

    fun setWallpaperColors(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_WALLPAPER, v).apply()

    fun glass(c: Context): Boolean = sp(c).getBoolean(K_GLASS, false)

    fun setGlass(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_GLASS, v).apply()

    fun listStyle(c: Context): String = sp(c).getString(K_LIST_STYLE, "grouped") ?: "grouped"

    fun setListStyle(c: Context, v: String) = sp(c).edit().putString(K_LIST_STYLE, v).apply()

    fun topBarStyle(c: Context): String = sp(c).getString(K_TOP_BAR, "frosted") ?: "frosted"

    fun setTopBarStyle(c: Context, v: String) = sp(c).edit().putString(K_TOP_BAR, v).apply()

    /** 主题色（壁纸取色关闭时用它生成配色）；默认是一开始的墨绿。 */
    fun seedColor(c: Context): Int = sp(c).getInt(K_SEED_COLOR, DEFAULT_SEED_COLOR)

    fun setSeedColor(c: Context, argb: Int) = sp(c).edit().putInt(K_SEED_COLOR, argb).apply()

    fun lang(c: Context): String = sp(c).getString(K_LANG, LangSetting.SYSTEM) ?: LangSetting.SYSTEM

    fun setLang(c: Context, v: String) = sp(c).edit().putString(K_LANG, v).apply()

    // ------------------------------------------------------------ 出厂重置

    /** 清空全部持久化设置，所有读取恢复默认值；默认目标会在下次 ensureDefaultTarget 时写回。 */
    fun resetAll(c: Context) {
        sp(c).edit().clear().apply()
    }

    // ------------------------------------------------------------ 生成守护进程配置

    /** 把当前选择转换成守护进程需要的 Config（跳过已卸载的应用）。 */
    @JvmStatic
    fun config(c: Context): Config {
        val ctx = c.applicationContext
        val picked = targets(ctx).mapNotNull { s ->
            val uid = uidOf(ctx, s.pkg)
            if (uid > 0) uid else null
        }
        val src = sources(ctx).mapNotNull { s ->
            val uid = uidOf(ctx, s.pkg)
            if (uid > 0) Triple(uid, s.gain, s.latencyMs.coerceIn(MIN_LATENCY_MS, MAX_LATENCY_MS)) else null
        }
        return Config(
            targets = picked.toIntArray(),
            targetLatencyMs = IntArray(picked.size) { TARGET_BUFFER_MS },
            sources = src.map { it.first }.toIntArray(),
            sourceGains = src.map { it.second }.toIntArray(),
            sourceLatencyMs = src.map { it.third }.toIntArray(),
            micLatencyMs = micLatency(c),
            musicPath = musicPath(ctx),
            loop = musicLoop(ctx),
            gain = musicGain(ctx),
            micEnabled = micEnabled(ctx),
            micGain = micGain(ctx),
            denoiseEnabled = denoiseOn(ctx),
            denoiseLevel = denoiseLevel(ctx),
            explodeEnabled = explodeOn(ctx),
            explodeLevel = explodeLevel(ctx),
            explodeEffect = explodeEffect(ctx),
        )
    }
}
