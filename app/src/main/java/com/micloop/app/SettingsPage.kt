package com.micloop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.basic.MochiConfirmationDialog
import ui.feice.mochi.basic.MochiDialogAction
import ui.feice.mochi.basic.MochiDialogActionRole
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.list.MochiListIconTile
import ui.feice.mochi.list.MochiListLeadingStyle
import ui.feice.mochi.list.MochiListPickerRow
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.navigation.MochiLazyLargeTitleScaffold
import ui.feice.mochi.navigation.MochiNavigator

private val LOOK_VALUES = listOf("mochi", "material", "ios", "nothing")
private val SHADE_VALUES = listOf("system", "light", "dark")
private val LIST_VALUES = listOf("grouped", "separate")
private val TOPBAR_VALUES = listOf("frosted", "gradient", "solid", "translucent")
private val LANG_VALUES = listOf(LangSetting.SYSTEM, LangSetting.ZH, LangSetting.EN)

/** 第三页：UI 设置 + 语言 + 关于 + 鸣谢名单 */
@Composable
fun SettingsPage(state: AppState, nav: MochiNavigator) {
    val t = state.texts
    val uriHandler = LocalUriHandler.current
    val colorEditable = state.look == "mochi" || state.look == "material"
    var confirmReset by remember { mutableStateOf(false) }

    fun open(url: String): () -> Unit = {
        try {
            uriHandler.openUri(url)
        } catch (_: Throwable) {
        }
    }

    MochiLazyLargeTitleScaffold(
        title = t["settings.title"],
        subtitle = t["settings.subtitle"],
        actions = { SessionBarAction(state) },
    ) {
        item {
            MochiListSection(
                header = t["section.ui"],
                footer = t["ui.footer"],
            ) {
                MochiListPickerRow(
                    title = t["ui.look"],
                    options = persistentListOf("Mochi", "Material", "iOS", "Nothing"),
                    selectedIndex = LOOK_VALUES.indexOf(state.look).coerceAtLeast(0),
                    onSelect = { state.updateLook(LOOK_VALUES[it]) },
                    leading = { MochiLucideIcon("palette") },
                )
                MochiListPickerRow(
                    title = t["ui.shade"],
                    options = persistentListOf(t["shade.system"], t["shade.light"], t["shade.dark"]),
                    selectedIndex = SHADE_VALUES.indexOf(state.shade).coerceAtLeast(0),
                    onSelect = { state.updateShade(SHADE_VALUES[it]) },
                    leading = { MochiLucideIcon("sun-moon") },
                )
                MochiListRow(
                    title = t["ui.wallpaper"],
                    subtitle = if (colorEditable) t["ui.wallpaper.on"] else t["ui.wallpaper.off"],
                    leading = { MochiLucideIcon("droplet") },
                    trailing = {
                        MochiSwitch(
                            checked = state.wallpaper,
                            onCheckedChange = { state.updateWallpaper(it) },
                            enabled = colorEditable,
                        )
                    },
                    enabled = colorEditable,
                )
                MochiListRow(
                    title = t["ui.glass"],
                    subtitle = if (colorEditable) t["ui.glass.on"] else t["ui.glass.off"],
                    leading = { MochiLucideIcon("sparkles") },
                    trailing = {
                        MochiSwitch(
                            checked = state.glass,
                            onCheckedChange = { state.updateGlass(it) },
                            enabled = colorEditable,
                        )
                    },
                    enabled = colorEditable,
                )
                MochiListPickerRow(
                    title = t["ui.list"],
                    options = persistentListOf(t["list.grouped"], t["list.separate"]),
                    selectedIndex = LIST_VALUES.indexOf(state.listStyle).coerceAtLeast(0),
                    onSelect = { state.updateListStyle(LIST_VALUES[it]) },
                    leading = { MochiLucideIcon("rows-3") },
                )
                MochiListPickerRow(
                    title = t["ui.topbar"],
                    options = persistentListOf(
                        t["topbar.frosted"], t["topbar.gradient"],
                        t["topbar.solid"], t["topbar.translucent"],
                    ),
                    selectedIndex = TOPBAR_VALUES.indexOf(state.topBar).coerceAtLeast(0),
                    onSelect = { state.updateTopBar(TOPBAR_VALUES[it]) },
                    leading = { MochiLucideIcon("panel-top") },
                )
                MochiListPickerRow(
                    title = t["ui.language"],
                    options = persistentListOf(t["lang.system"], t["lang.zh"], t["lang.en"]),
                    selectedIndex = LANG_VALUES.indexOf(state.lang).coerceAtLeast(0),
                    onSelect = { state.updateLang(LANG_VALUES[it]) },
                    leading = { MochiLucideIcon("languages") },
                )
            }
        }
        if (colorEditable) {
            item { ThemeColorSection(state) }
        }
        item {
            MochiListSection(header = t["section.about"], footer = t["update.desc"]) {
                MochiListRow(
                    title = t["about.version"],
                    value = BuildConfig.VERSION_NAME,
                    leading = { MochiLucideIcon("layers") },
                )
                MochiListRow(
                    title = t["about.update"],
                    subtitle = when {
                        state.updateChecking -> t["update.checking"]
                        state.updateLatest != null -> t.f("update.available", state.updateLatest!!)
                        state.updateMessage != null -> state.updateMessage
                        else -> null
                    },
                    value = if (state.updateLatest != null) state.updateLatest else null,
                    leading = { MochiLucideIcon("refresh-cw") },
                    chevron = true,
                    onClick = {
                        if (state.updateLatest != null) state.openUpdatePage() else state.checkUpdate()
                    },
                )
                MochiListRow(
                    title = t["about.logs"],
                    leading = { MochiLucideIcon("scroll-text") },
                    chevron = true,
                    onClick = { nav.push("logs") },
                )
            }
        }
        item {
            MochiListSection(footer = t["reset.all.desc"]) {
                MochiListRow(
                    title = t["reset.all"],
                    leading = { MochiLucideIcon("rotate-ccw") },
                    chevron = true,
                    onClick = { confirmReset = true },
                )
            }
        }
        item {
            MochiListSection(header = t["section.credits"], footer = t["credits.footer"]) {
                CreditRow(
                    t["credit.wang"], t["credit.wang.desc"], "star", Color(0xFFE85D75),
                    avatarRes = R.drawable.credit_wang,
                    onClick = open("https://v.kuaishou.com/J2I1AzrH"),
                )
                CreditRow(
                    t["credit.self"], t["credit.self.desc"], "mic", Color(0xFF22C55E),
                    avatarRes = R.drawable.credit_self,
                    onClick = open("https://v.kuaishou.com/ngP7L6KI"),
                )
                CreditRow(
                    t["credit.feice"], t["credit.feice.desc"], "heart", Color(0xFF3B6CF6),
                    avatarRes = R.drawable.credit_feice11,
                    onClick = open("https://github.com/feice11/mochi-compose"),
                )
                CreditRow(
                    t["credit.kyant"], t["credit.kyant.desc"], "droplet", Color(0xFF8B5CF6),
                    avatarRes = R.drawable.credit_kyant0,
                    onClick = open("https://github.com/Kyant0"),
                )
                CreditRow(
                    t["credit.lucide"], t["credit.lucide.desc"], "sparkles", Color(0xFFF59E0B),
                    avatarRes = R.drawable.credit_lucide,
                    onClick = open("https://lucide.dev"),
                )
                CreditRow(
                    t["credit.meowmic"], t["credit.meowmic.desc"], "audio-lines", Color(0xFFEC4899),
                    avatarRes = R.drawable.credit_meowmic,
                    onClick = open("https://github.com/NanCheng-L/MeowMic"),
                )
                CreditRow(
                    t["credit.liquid"], t["credit.liquid.desc"], "layers", Color(0xFF64748B),
                    onClick = open("https://liquid.refract.im"),
                )
            }
        }
    }

    MochiConfirmationDialog(
        visible = confirmReset,
        onDismissRequest = { confirmReset = false },
        title = t["reset.dialog.title"],
        message = t["reset.dialog.message"],
        actions = persistentListOf(
            MochiDialogAction(
                label = t["reset.dialog.cancel"],
                role = MochiDialogActionRole.Cancel,
                onClick = { confirmReset = false },
            ),
            MochiDialogAction(
                label = t["reset.dialog.ok"],
                role = MochiDialogActionRole.Destructive,
                onClick = {
                    confirmReset = false
                    state.resetAll()
                },
            ),
        ),
    )
}

@Composable
private fun CreditRow(
    name: String,
    desc: String,
    icon: String,
    color: Color,
    avatarRes: Int? = null,
    onClick: (() -> Unit)? = null,
) {
    MochiListRow(
        title = name,
        subtitle = desc,
        leading = {
            if (avatarRes != null) {
                Avatar(avatarRes, size = 32.dp)
            } else {
                MochiListIconTile(
                    containerColor = color,
                    contentColor = Color.White,
                ) {
                    MochiLucideIcon(icon, size = 16.dp)
                }
            }
        },
        leadingStyle = MochiListLeadingStyle.Tile,
        chevron = onClick != null,
        onClick = onClick,
    )
}
