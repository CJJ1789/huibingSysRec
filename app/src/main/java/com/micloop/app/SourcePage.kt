package com.micloop.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.list.MochiListPickerRow
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.list.MochiListButton
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.list.MochiListSliderRow
import ui.feice.mochi.navigation.MochiLazyLargeTitleScaffold
import ui.feice.mochi.navigation.MochiNavigator

/** 每一路音源的额外延迟预设（0 = 完全不推迟）。 */
private val PRESET_MS = listOf(0, 20, 60, 100)

private fun nearestPreset(latencyMs: Int): Int {
    var best = 0
    var bestDiff = Int.MAX_VALUE
    PRESET_MS.forEachIndexed { i, ms ->
        val d = abs(latencyMs - ms)
        if (d < bestDiff) {
            bestDiff = d
            best = i
        }
    }
    return best
}

private val FX_KEYS = listOf(
    "fx.classic", "fx.electric", "fx.distortion", "fx.noise", "fx.robot", "fx.demon", "fx.echo",
)

/** 第二页：音频来源（任意 app + 本地音频文件 + 真实麦克风 + 降噪 / 炸麦） */
@Composable
fun SourcePage(state: AppState, nav: MochiNavigator) {
    val t = state.texts
    val apps = state.apps
    val appMap = remember(apps) { apps.associateBy { it.pkg } }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri -> if (uri != null) state.importMusic(uri) },
    )
    MochiLazyLargeTitleScaffold(
        title = t["source.title"],
        subtitle = t["source.subtitle"],
        actions = { SessionBarAction(state) },
    ) {
        item {
            SourceAppsSection(
                state = state,
                appMap = appMap,
                onAdd = { nav.push("pick/source") },
            )
        }
        item {
            MusicFileSection(
                state = state,
                onPickFile = { filePicker.launch(arrayOf("*/*")) },
            )
        }
        item {
            // 真实麦克风由守护进程的子进程直接采集，App 自身不需要申请录音权限
            MicSection(state)
        }
        item {
            DspSection(state)
        }
    }
}

@Composable
private fun SourceAppsSection(
    state: AppState,
    appMap: Map<String, AppInfo>,
    onAdd: () -> Unit,
) {
    val t = state.texts
    val dragGains = remember { mutableStateMapOf<String, Float>() }
    MochiListSection(
        header = t.f("section.sources", state.sources.size),
        footer = t["source.footer"],
    ) {
        if (state.sources.isEmpty()) {
            MochiListRow(
                title = t["source.empty"],
                subtitle = t["source.empty.hint"],
                leading = { MochiLucideIcon("smartphone") },
            )
        }
        state.sources.forEach { sel ->
            val info = appMap[sel.pkg]
            MochiListRow(
                title = sel.label,
                subtitle = if (info != null) t.f("source.uid", info.uid) else t["source.uninstalled"],
                leading = {
                    if (info != null) {
                        AppIcon(info)
                    } else {
                        MochiLucideIcon("smartphone")
                    }
                },
                trailing = {
                    MochiSwitch(
                        checked = true,
                        onCheckedChange = { if (!it && info != null) state.toggleSource(info) },
                        enabled = info != null,
                    )
                },
                enabled = info != null,
            )
            val shown = dragGains[sel.pkg] ?: sel.gain.toFloat()
            MochiListSliderRow(
                value = shown,
                onValueChange = { dragGains[sel.pkg] = it },
                valueRange = 0f..100f,
                title = t.f("source.gain", sel.label),
                valueText = "${shown.roundToInt()}%",
                leading = {
                    MochiLucideIcon(if (shown <= 0.5f) "volume-x" else "volume-2")
                },
                onValueChangeFinished = {
                    val g = (dragGains.remove(sel.pkg) ?: sel.gain.toFloat()).roundToInt()
                    state.setSourceGain(sel.pkg, g)
                },
            )
            LatencyControls(
                label = sel.label,
                title = t["source.latency"],
                latencyMs = sel.latencyMs,
                enabled = info != null,
                onChange = { ms -> state.setSourceLatency(sel.pkg, ms) },
            )
        }
        MochiListRow(
            title = t["source.add"],
            subtitle = t["source.add.subtitle"],
            leading = { MochiLucideIcon("plus") },
            chevron = true,
            onClick = onAdd,
        )
    }
}

@Composable
private fun MusicFileSection(
    state: AppState,
    onPickFile: () -> Unit,
) {
    val t = state.texts
    var dragging by remember { mutableStateOf<Float?>(null) }
    val hasFile = state.musicPath.isNotEmpty()
    val shown = dragging ?: state.musicGain.toFloat()

    MochiListSection(
        header = t["section.music"],
        footer = t["music.footer"],
    ) {
        MochiListRow(
            title = if (state.musicName.isNotEmpty()) state.musicName else t["music.none"],
            subtitle = if (hasFile) t["music.change"] else t["music.pick"],
            leading = { MochiLucideIcon("file-music") },
            chevron = true,
            onClick = onPickFile,
        )
        MochiListRow(
            title = t["music.loop"],
            subtitle = if (hasFile) t["music.loop.on"] else t["music.loop.off"],
            leading = { MochiLucideIcon("repeat") },
            trailing = {
                MochiSwitch(
                    checked = state.loop,
                    onCheckedChange = { state.updateLoop(it) },
                    enabled = hasFile,
                )
            },
            enabled = hasFile,
        )
        MochiListSliderRow(
            value = shown,
            onValueChange = { dragging = it },
            valueRange = 0f..100f,
            title = t["music.gain"],
            valueText = "${shown.roundToInt()}%",
            enabled = hasFile,
            leading = { MochiLucideIcon(if (shown <= 0.5f) "volume-x" else "volume-2") },
            onValueChangeFinished = {
                val g = (dragging ?: state.musicGain.toFloat()).roundToInt()
                dragging = null
                state.updateMusicGain(g)
            },
        )
        if (hasFile) {
            MochiListButton(
                text = t["music.remove"],
                onClick = { state.clearMusic() },
                destructive = true,
                centered = true,
            )
        }
    }
}

@Composable
private fun MicSection(state: AppState) {
    val t = state.texts
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = dragging ?: state.micGain.toFloat()
    // 运行中只显示麦克风当前归属/电平这一行动态状态，其余说明文案去掉
    val micNow = if (state.running &&
        (state.sessionMessage.contains("麦克风") || state.sessionMessage.contains("Microphone"))
    ) {
        t.f("mic.current", state.sessionMessage)
    } else {
        null
    }

    MochiListSection(
        header = t["section.mic"],
        footer = micNow,
    ) {
        MochiListRow(
            title = t["mic.row"],
            subtitle = if (state.micEnabled) t["mic.on"] else t["mic.off"],
            leading = { MochiLucideIcon(if (state.micEnabled) "mic" else "mic-off") },
            trailing = {
                MochiSwitch(
                    checked = state.micEnabled,
                    onCheckedChange = { on -> state.updateMicEnabled(on) },
                )
            },
        )
        MochiListSliderRow(
            value = shown,
            onValueChange = { dragging = it },
            valueRange = 0f..100f,
            title = t["mic.gain"],
            valueText = "${shown.roundToInt()}%",
            enabled = state.micEnabled,
            leading = { MochiLucideIcon(if (shown <= 0.5f) "volume-x" else "mic") },
            onValueChangeFinished = {
                val g = (dragging ?: state.micGain.toFloat()).roundToInt()
                dragging = null
                state.updateMicGain(g)
            },
        )
        LatencyControls(
            label = t["mic.row"],
            title = t["source.latency"],
            latencyMs = state.micLatency,
            enabled = state.micEnabled,
            onChange = { ms -> state.updateMicLatency(ms) },
        )
    }
}

/** 降噪 / 炸麦：同时开启时先降噪再炸麦（与 MeowMic 的处理顺序一致） */
@Composable
private fun DspSection(state: AppState) {
    val t = state.texts
    var denoiseDrag by remember { mutableStateOf<Float?>(null) }
    var explodeDrag by remember { mutableStateOf<Float?>(null) }
    val denoiseShown = denoiseDrag ?: state.denoiseLevel.toFloat()
    val explodeShown = explodeDrag ?: state.explodeLevel.toFloat()
    val fx = FX_KEYS[state.explodeEffect.coerceIn(0, FX_KEYS.lastIndex)]
    val fxName = t[fx]

    // 麦克风没开就没有可处理的信号：降噪 / 炸麦整块禁用
    val micOn = state.micEnabled

    MochiListSection(header = t["section.dsp"]) {
        MochiListRow(
            title = t["dsp.denoise"],
            subtitle = if (state.denoiseOn) t["dsp.denoise.on"] else t["dsp.denoise.off"],
            leading = { MochiLucideIcon("audio-waveform") },
            trailing = {
                MochiSwitch(
                    checked = state.denoiseOn,
                    onCheckedChange = { if (micOn) state.updateDenoise(it) },
                    enabled = micOn,
                )
            },
            enabled = micOn,
            onClick = { if (micOn) state.updateDenoise(!state.denoiseOn) },
        )
        MochiListSliderRow(
            value = denoiseShown,
            onValueChange = { denoiseDrag = it },
            valueRange = 0f..100f,
            title = t["dsp.denoise.level"],
            valueText = "${denoiseShown.roundToInt()}%",
            enabled = micOn && state.denoiseOn,
            leading = { MochiLucideIcon("wind") },
            onValueChangeFinished = {
                val g = (denoiseDrag ?: state.denoiseLevel.toFloat()).roundToInt()
                denoiseDrag = null
                state.updateDenoiseLevel(g)
            },
        )
        MochiListRow(
            title = t["dsp.explode"],
            subtitle = if (state.explodeOn) t["dsp.explode.on"] else t["dsp.explode.off"],
            leading = { MochiLucideIcon("zap") },
            trailing = {
                MochiSwitch(
                    checked = state.explodeOn,
                    onCheckedChange = { if (micOn) state.updateExplode(it) },
                    enabled = micOn,
                )
            },
            enabled = micOn,
            onClick = { if (micOn) state.updateExplode(!state.explodeOn) },
        )
        MochiListSliderRow(
            value = explodeShown,
            onValueChange = { explodeDrag = it },
            valueRange = 1f..100f,
            title = t["dsp.explode.level"],
            valueText = "${explodeShown.roundToInt()}%",
            enabled = micOn && state.explodeOn,
            leading = { MochiLucideIcon("flame") },
            onValueChangeFinished = {
                val g = (explodeDrag ?: state.explodeLevel.toFloat()).roundToInt()
                explodeDrag = null
                state.updateExplodeLevel(g)
            },
        )
        MochiListRow(
            title = t["dsp.explode.effect"],
            subtitle = t.f("dsp.explode.effect.hint", fxName),
            value = fxName,
            leading = { MochiLucideIcon("sparkles") },
            chevron = true,
            enabled = micOn && state.explodeOn,
            onClick = {
                if (micOn && state.explodeOn) {
                    state.updateExplodeEffect((state.explodeEffect + 1) % FX_KEYS.size)
                }
            },
        )
    }
}

/**
 * 单一路音源自己的额外延迟：这一路音频整体往后推多少毫秒（0 = 不推迟）。
 * 每路一套，互不影响——麦克风可以 0，音乐可以多等一点。
 */
@Composable
private fun LatencyControls(
    label: String,
    title: String,
    latencyMs: Int,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    val presets = persistentListOf("0 ms", "20 ms", "60 ms", "100 ms")
    var dragging by remember(label) { mutableStateOf<Float?>(null) }
    val shown = dragging ?: latencyMs.toFloat()

    MochiListPickerRow(
        title = label,
        options = presets,
        selectedIndex = nearestPreset(latencyMs),
        onSelect = { onChange(PRESET_MS[it]) },
        leading = { MochiLucideIcon("gauge") },
        enabled = enabled,
    )
    MochiListSliderRow(
        value = shown,
        onValueChange = { dragging = it },
        valueRange = Store.MIN_LATENCY_MS.toFloat()..Store.MAX_LATENCY_MS.toFloat(),
        title = title,
        valueText = "${shown.roundToInt()} ms",
        leading = { MochiLucideIcon("timer") },
        enabled = enabled,
        onValueChangeFinished = {
            val ms = (dragging ?: latencyMs.toFloat()).roundToInt()
            dragging = null
            onChange(ms)
        },
    )
}
