package com.micloop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.list.MochiListIconTile
import ui.feice.mochi.list.MochiListLeadingStyle
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.navigation.MochiLazyLargeTitleScaffold
import ui.feice.mochi.navigation.MochiNavigator
import ui.feice.mochi.theme.MochiTheme

/** 第一页：替换目标（默认开启「快手直播伴侣」） */
@Composable
fun TargetPage(state: AppState, nav: MochiNavigator) {
    val t = state.texts
    val apps = state.apps
    val appMap = remember(apps) { apps.associateBy { it.pkg } }
    val defaultTarget = remember(apps) { apps.firstOrNull { it.label.contains("快手直播伴侣") } }

    MochiLazyLargeTitleScaffold(
        title = t["target.title"],
        subtitle = t["target.subtitle"],
        actions = { SessionBarAction(state) },
    ) {
        item {
            SessionStatusSection(state, nav)
        }
        item {
            MochiListSection(
                header = t.f("section.targets", state.targets.size),
                footer = t["target.footer"],
            ) {
                if (state.targets.isEmpty()) {
                    MochiListRow(
                        title = t["target.empty"],
                        subtitle = if (defaultTarget == null) {
                            t["target.empty.missing"]
                        } else {
                            t["target.empty.found"]
                        },
                        leading = { MochiLucideIcon("smartphone") },
                    )
                }
                state.targets.forEach { sel ->
                    val info = appMap[sel.pkg]
                    MochiListRow(
                        title = sel.label,
                        subtitle = if (info != null) t.f("target.uid", info.uid) else t["target.uninstalled"],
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
                                onCheckedChange = { if (!it && info != null) state.toggleTarget(info) },
                                enabled = info != null,
                            )
                        },
                        enabled = info != null,
                    )
                }
                MochiListRow(
                    title = t["target.add"],
                    subtitle = t["target.add.subtitle"],
                    leading = { MochiLucideIcon("plus") },
                    chevron = true,
                    onClick = { nav.push("pick/target") },
                )
            }
        }
    }
}

/** 状态卡：待机 / 启动中 / 运行中 / 出错 + Root / Shizuku 授权 + 日志入口 */
@Composable
fun SessionStatusSection(state: AppState, nav: MochiNavigator) {
    val t = state.texts
    val cs = MochiTheme.colorScheme
    val title: String
    val detail: String
    val icon: String
    val container: Color
    val content: Color
    when (state.sessionState) {
        MicController.STATE_RUNNING -> {
            title = t["status.running"]
            detail = state.sessionMessage.ifBlank { t["status.running.detail"] }
            icon = "audio-lines"
            container = cs.primary
            content = cs.onPrimary
        }
        MicController.STATE_STARTING -> {
            title = t["status.starting"]
            detail = state.sessionMessage.ifBlank { t["status.starting.detail"] }
            icon = "loader-circle"
            container = cs.tertiary
            content = cs.onTertiary
        }
        MicController.STATE_ERROR -> {
            title = t["status.error"]
            detail = state.sessionMessage.ifBlank { t["status.error.detail"] }
            icon = "circle-exclamation-point"
            container = cs.error
            content = cs.onError
        }
        else -> {
            title = t["status.idle"]
            detail = t["status.idle.detail"]
            icon = "power"
            container = cs.secondaryContainer
            content = cs.onSecondaryContainer
        }
    }

    MochiListSection(header = t["section.session"]) {
        MochiListRow(
            title = title,
            subtitle = detail,
            leading = {
                MochiListIconTile(
                    containerColor = container,
                    contentColor = content,
                ) {
                    MochiLucideIcon(icon, size = 16.dp)
                }
            },
            leadingStyle = MochiListLeadingStyle.Tile,
        )
        MochiListRow(
            title = t["row.root"],
            subtitle = if (state.rootOk) t["row.root.recheck"] else t["row.root.need"],
            leading = { MochiLucideIcon("shield-check") },
            chevron = true,
            onClick = { state.checkRoot() },
        )
        MochiListRow(
            title = t["row.shizuku"],
            subtitle = state.shizukuState,
            leading = { MochiLucideIcon("smartphone") },
            chevron = true,
            onClick = { state.requestShizuku() },
        )
        MochiListRow(
            title = t["row.logs"],
            subtitle = t["row.logs.subtitle"],
            leading = { MochiLucideIcon("scroll-text") },
            chevron = true,
            onClick = { nav.push("logs") },
        )
    }
}
