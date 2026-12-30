package com.micloop.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.Locale

/**
 * UI 与底层（Store / MicController / MicService）之间的唯一状态持有者。
 * 全部字段都是 Compose 状态，方便界面直接订阅。
 */
class AppState(context: Context) {
    private val app: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    // ---------------- 语言 ----------------
    var lang by mutableStateOf(Store.lang(app)); private set
    /** 主题色（壁纸取色关闭时用来生成配色） */
    var seedColor by mutableIntStateOf(Store.seedColor(app)); private set

    /** 当前语言的文案表；语言状态变化时界面会自动重组 */
    val texts: Texts
        get() = Texts.of(lang, Locale.getDefault())

    // ---------------- 内录配置 ----------------
    var targets by mutableStateOf(Store.targets(app)); private set
    var sources by mutableStateOf(Store.sources(app)); private set
    var musicPath by mutableStateOf(Store.musicPath(app)); private set
    var musicName by mutableStateOf(Store.musicName(app)); private set
    var loop by mutableStateOf(Store.musicLoop(app)); private set
    var musicGain by mutableIntStateOf(Store.musicGain(app)); private set
    var micEnabled by mutableStateOf(Store.micEnabled(app)); private set
    var micGain by mutableIntStateOf(Store.micGain(app)); private set
    var micLatency by mutableIntStateOf(Store.micLatency(app)); private set

    // ---------------- 降噪 / 炸麦 ----------------
    var denoiseOn by mutableStateOf(Store.denoiseOn(app)); private set
    var denoiseLevel by mutableIntStateOf(Store.denoiseLevel(app)); private set
    var explodeOn by mutableStateOf(Store.explodeOn(app)); private set
    var explodeLevel by mutableIntStateOf(Store.explodeLevel(app)); private set
    var explodeEffect by mutableIntStateOf(Store.explodeEffect(app)); private set

    // ---------------- 出厂重置 ----------------

    /** 还原出厂设置：停止内录、删除导入的本地音频、清空所有偏好，然后重新读回默认值。 */
    fun resetAll() {
        if (running || starting) stopSession()
        try {
            if (musicPath.isNotEmpty()) File(musicPath).delete()
        } catch (_: Throwable) {
        }
        Store.resetAll(app)
        Store.ensureDefaultTarget(app)

        lang = Store.lang(app)
        seedColor = Store.seedColor(app)
        targets = Store.targets(app)
        sources = Store.sources(app)
        musicPath = Store.musicPath(app)
        musicName = Store.musicName(app)
        loop = Store.musicLoop(app)
        musicGain = Store.musicGain(app)
        micEnabled = Store.micEnabled(app)
        micGain = Store.micGain(app)
        micLatency = Store.micLatency(app)
        denoiseOn = Store.denoiseOn(app)
        denoiseLevel = Store.denoiseLevel(app)
        explodeOn = Store.explodeOn(app)
        explodeLevel = Store.explodeLevel(app)
        explodeEffect = Store.explodeEffect(app)
        look = Store.look(app)
        shade = Store.shade(app)
        wallpaper = Store.wallpaperColors(app)
        glass = Store.glass(app)
        listStyle = Store.listStyle(app)
        topBar = Store.topBarStyle(app)

        MicController.setLang(resolveLangCode())
        notice = texts["notice.resetDone"]
    }

    // ---------------- UI 设置 ----------------
    var look by mutableStateOf(Store.look(app)); private set
    var shade by mutableStateOf(Store.shade(app)); private set
    var wallpaper by mutableStateOf(Store.wallpaperColors(app)); private set
    var glass by mutableStateOf(Store.glass(app)); private set
    var listStyle by mutableStateOf(Store.listStyle(app)); private set
    var topBar by mutableStateOf(Store.topBarStyle(app)); private set

    // ---------------- 运行状态 ----------------
    var sessionState by mutableIntStateOf(MicController.getState()); private set
    var sessionMessage by mutableStateOf(MicController.getMessage()); private set
    var rootState by mutableStateOf("—"); private set
    var rootOk by mutableStateOf(false); private set
    var shizukuState by mutableStateOf("—"); private set
    var shizukuAvailable by mutableStateOf(false); private set
    var shizukuGranted by mutableStateOf(false); private set

    val running: Boolean get() = sessionState == MicController.STATE_RUNNING
    val starting: Boolean get() = sessionState == MicController.STATE_STARTING

    /** 一次性提示（Toast），UI 用 LaunchedEffect 消费后清空 */
    var notice by mutableStateOf<String?>(null)

    val apps: List<AppInfo>
        get() = Store.loadApps(app)

    private val listener = MicController.Listener { st, msg ->
        main.post {
            sessionState = st
            sessionMessage = msg ?: ""
        }
    }

    init {
        Store.ensureDefaultTarget(app)
        targets = Store.targets(app)
        MicController.setLang(resolveLangCode())
        MicController.addListener(listener)
        MicController.probe(app)
        ShizukuBridge.setListener { _, granted ->
            main.post {
                shizukuGranted = granted
                shizukuAvailable = ShizukuBridge.available()
                shizukuState = shizukuText()
                if (granted) notice = texts["notice.shizukuGranted"]
                else notice = texts["notice.shizukuDenied"]
                MicController.invalidateAuth()
            }
        }
        checkAuth()
    }

    private fun resolveLangCode(): String = texts.code

    private fun postNotice(msg: String) {
        main.post { notice = msg }
    }

    // ---------------- 目标 ----------------

    fun toggleTarget(info: AppInfo) {
        val list = targets.toMutableList()
        val idx = list.indexOfFirst { it.pkg == info.pkg }
        if (idx >= 0) list.removeAt(idx) else list.add(SelectedApp(info.pkg, info.label, 100))
        Store.setTargets(app, list)
        targets = list
        if (running || starting) {
            stopSession()
            postNotice(texts["notice.targetChanged"])
        }
    }

    fun isTarget(pkg: String): Boolean = targets.any { it.pkg == pkg }

    /** 真实麦克风这一路的额外延迟（毫秒）。 */
    fun updateMicLatency(ms: Int) {
        Store.setMicLatency(app, ms)
        micLatency = Store.micLatency(app)
        if (running) MicController.setMicLatency(ms)
    }

    /**
     * 单一路音源的额外延迟（毫秒）。运行中直接补/丢缓冲帧，不用重启会话；
     * 没在跑就只存下来，下次启动会话时生效。
     */
    fun setSourceLatency(pkg: String, latencyMs: Int) {
        Store.setSourceLatency(app, pkg, latencyMs)
        sources = Store.sources(app)
        if (running) {
            val uid = Store.uidOf(app, pkg)
            if (uid > 0) MicController.setSourceLatency(uid, latencyMs)
        }
    }

    // ---------------- 来源 ----------------

    fun isSource(pkg: String): Boolean = sources.any { it.pkg == pkg }

    fun toggleSource(info: AppInfo) {
        val list = sources.toMutableList()
        val idx = list.indexOfFirst { it.pkg == info.pkg }
        if (idx >= 0) list.removeAt(idx) else list.add(SelectedApp(info.pkg, info.label, 100))
        Store.setSources(app, list)
        sources = list
        if (running || starting) {
            stopSession()
            postNotice(texts["notice.sourceChanged"])
        }
    }

    fun setSourceGain(pkg: String, gain: Int) {
        val g = gain.coerceIn(0, 100)
        Store.setSourceGain(app, pkg, g)
        sources = Store.sources(app)
        if (running) {
            val uid = Store.uidOf(app, pkg)
            if (uid > 0) MicController.setSourceGain(uid, g)
        }
    }

    // ---------------- 本地音频 ----------------

    fun importMusic(uri: Uri) {
        Thread {
            try {
                var name = "audio"
                try {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c ->
                            if (c.moveToFirst()) {
                                val n = c.getString(0)
                                if (!n.isNullOrBlank()) name = n
                            }
                        }
                } catch (_: Throwable) {
                }
                val out = File(app.filesDir, "bgm_import.dat")
                val input = app.contentResolver.openInputStream(uri)
                if (input == null) {
                    postNotice(texts["notice.importFail"])
                    return@Thread
                }
                input.use { ins ->
                    out.outputStream().use { o -> ins.copyTo(o) }
                }
                Store.setMusic(app, out.absolutePath, name)
                main.post {
                    musicPath = out.absolutePath
                    musicName = name
                    notice = texts.f("notice.imported", name)
                }
                if (running) {
                    main.post {
                        stopSession()
                        notice = texts["notice.musicChanged"]
                    }
                }
            } catch (t: Throwable) {
                postNotice(texts.f("notice.importError", t.message ?: t.javaClass.simpleName))
            }
        }.start()
    }

    fun clearMusic() {
        if (running || starting) {
            stopSession()
            postNotice(texts["notice.musicRemoved"])
        }
        val p = musicPath
        try {
            if (p.isNotEmpty()) File(p).delete()
        } catch (_: Throwable) {
        }
        Store.setMusic(app, "", "")
        musicPath = ""
        musicName = ""
    }

    fun updateLoop(v: Boolean) {
        Store.setMusicLoop(app, v)
        loop = v
        if (running) postNotice(texts["notice.loopNext"])
    }

    fun updateMusicGain(g: Int) {
        val v = g.coerceIn(0, 100)
        Store.setMusicGain(app, v)
        musicGain = v
        if (running) MicController.setMusicGain(v)
    }

    // ---------------- 真实麦克风 ----------------

    fun updateMicEnabled(on: Boolean) {
        Store.setMicEnabled(app, on)
        micEnabled = on
        if (running) MicController.setMicEnabled(on, micGain)
    }

    fun updateMicGain(g: Int) {
        val v = g.coerceIn(0, 100)
        Store.setMicGain(app, v)
        micGain = v
        if (running) MicController.setMicGain(v)
    }

    // ---------------- 降噪 / 炸麦 ----------------

    fun updateDenoise(on: Boolean) {
        // 麦克风没开就没有可处理的信号，开关一律不生效（界面也已经禁用）
        if (on && !micEnabled) return
        Store.setDenoiseOn(app, on)
        denoiseOn = on
        if (running) MicController.setDenoise(on, denoiseLevel)
    }

    fun updateDenoiseLevel(g: Int) {
        val v = g.coerceIn(0, 100)
        Store.setDenoiseLevel(app, v)
        denoiseLevel = v
        if (running) MicController.setDenoise(denoiseOn, v)
    }

    fun updateExplode(on: Boolean) {
        if (on && !micEnabled) return
        Store.setExplodeOn(app, on)
        explodeOn = on
        if (running) MicController.setExplode(on, explodeLevel, explodeEffect)
    }

    fun updateExplodeLevel(g: Int) {
        val v = g.coerceIn(1, 100)
        Store.setExplodeLevel(app, v)
        explodeLevel = v
        if (running) MicController.setExplode(explodeOn, v, explodeEffect)
    }

    fun updateExplodeEffect(idx: Int) {
        val v = idx.coerceIn(0, 6)
        Store.setExplodeEffect(app, v)
        explodeEffect = v
        if (running) MicController.setExplode(explodeOn, explodeLevel, v)
    }

    // ---------------- 会话 ----------------

    fun startSession() {
        val cfg = Store.config(app)
        if (cfg.targets.isEmpty()) {
            notice = texts["notice.needTarget"]
            return
        }
        val hasSource = cfg.sources.isNotEmpty() || !cfg.musicPath.isNullOrEmpty() || cfg.micEnabled
        if (!hasSource) {
            notice = texts["notice.needSource"]
            return
        }
        if (!rootOk && !shizukuGranted) {
            notice = texts["notice.authMissing"]
            return
        }
        try {
            val intent = Intent(app, MicService::class.java)
            app.startForegroundService(intent)
        } catch (t: Throwable) {
            notice = texts.f("notice.startFail", t.message ?: t.javaClass.simpleName)
        }
    }

    fun stopSession() {
        MicController.stop()
        try {
            app.stopService(Intent(app, MicService::class.java))
        } catch (_: Throwable) {
        }
    }

    // ---------------- 授权（Root / Shizuku） ----------------

    private fun shizukuText(): String = when {
        !shizukuAvailable -> texts["shizuku.absent"]
        shizukuGranted -> texts["shizuku.granted"]
        else -> texts["shizuku.denied"]
    }

    fun checkAuth() {
        rootState = texts["shizuku.checking"]
        shizukuState = texts["shizuku.checking"]
        Thread {
            val ok = MicController.hasRoot(true)
            val shizukuUp = ShizukuBridge.available()
            val shizukuOk = ShizukuBridge.granted()
            main.post {
                rootOk = ok
                rootState = if (ok) texts["auth.granted"] else texts["auth.denied"]
                shizukuAvailable = shizukuUp
                shizukuGranted = shizukuOk
                shizukuState = when {
                    !shizukuUp -> texts["shizuku.absent"]
                    shizukuOk -> texts["shizuku.granted"]
                    else -> texts["shizuku.denied"]
                }
                MicController.invalidateAuth()
            }
        }.start()
    }

    /** 兼容旧调用名 */
    fun checkRoot() = checkAuth()

    fun requestShizuku() {
        if (!ShizukuBridge.available()) {
            notice = texts["notice.shizukuAbsent"]
            checkAuth()
            return
        }
        if (ShizukuBridge.granted()) {
            notice = texts["notice.shizukuGranted"]
            checkAuth()
            return
        }
        ShizukuBridge.requestPermission(REQUEST_SHIZUKU)
        notice = texts["notice.shizukuRequested"]
    }

    // ---------------- UI 设置 ----------------

    fun updateLook(v: String) {
        Store.setLook(app, v); look = v
    }

    fun updateShade(v: String) {
        Store.setShade(app, v); shade = v
    }

    /** 选一个主题色：自动关掉壁纸取色，让手动选的颜色生效。 */
    fun updateSeedColor(argb: Int) {
        Store.setSeedColor(app, argb)
        seedColor = argb
        if (wallpaper) updateWallpaper(false)
    }

    fun updateWallpaper(v: Boolean) {
        Store.setWallpaperColors(app, v); wallpaper = v
    }

    fun updateGlass(v: Boolean) {
        Store.setGlass(app, v); glass = v
    }

    fun updateListStyle(v: String) {
        Store.setListStyle(app, v); listStyle = v
    }

    fun updateTopBar(v: String) {
        Store.setTopBarStyle(app, v); topBar = v
    }

    fun updateLang(v: String) {
        Store.setLang(app, v)
        lang = v
        MicController.setLang(resolveLangCode())
        // 切换语言后刷新一次状态文字
        rootState = if (rootOk) texts["auth.granted"] else texts["auth.denied"]
        shizukuState = shizukuText()
    }

    companion object {
        const val REQUEST_SHIZUKU = 4211
    }
}
