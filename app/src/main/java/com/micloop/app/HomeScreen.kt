package com.micloop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.basic.MochiTabItem
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.navigation.MochiNavigator
import ui.feice.mochi.navigation.MochiTabScaffold

/** 三个分页：替换目标 / 音频来源 / 设置与鸣谢 */
@Composable
fun HomeScreen(state: AppState, nav: MochiNavigator) {
    val t = state.texts
    val tabs = remember(t.code) {
        persistentListOf(
            MochiTabItem(
                label = t["tab.target"],
                icon = { tint: Color -> MochiLucideIcon("target", tint = tint) },
            ),
            MochiTabItem(
                label = t["tab.source"],
                icon = { tint: Color -> MochiLucideIcon("audio-lines", tint = tint) },
            ),
            MochiTabItem(
                label = t["tab.settings"],
                icon = { tint: Color -> MochiLucideIcon("settings", tint = tint) },
            ),
        )
    }
    MochiTabScaffold(items = tabs) { index ->
        when (index) {
            0 -> TargetPage(state, nav)
            1 -> SourcePage(state, nav)
            else -> SettingsPage(state, nav)
        }
    }
}
