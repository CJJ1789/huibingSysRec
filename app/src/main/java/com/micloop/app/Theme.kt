package com.micloop.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import ui.feice.mochi.effect.overscroll.ProvideMochiOverscroll
import ui.feice.mochi.ios.Ios
import ui.feice.mochi.m3.Material
import ui.feice.mochi.nothing.Nothing
import ui.feice.mochi.theme.MochiGlass
import ui.feice.mochi.theme.MochiGlassStyle
import ui.feice.mochi.theme.MochiListStyle
import ui.feice.mochi.theme.MochiLookColors
import ui.feice.mochi.theme.MochiLooks
import ui.feice.mochi.theme.MochiTheme
import ui.feice.mochi.theme.MochiTopBarStyle

/** 按「设置」页里的选择组合 Mochi 外观：look + 深浅色 + 壁纸取色 + 玻璃 + 列表样式 + 顶栏样式 */
@Composable
fun AppTheme(state: AppState, content: @Composable () -> Unit) {
    val dark = when (state.shade) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val look = remember(
        state.look, state.wallpaper, state.glass, state.listStyle, state.topBar, state.seedColor,
    ) {
        val base = when (state.look) {
            "ios" -> MochiLooks.Ios
            "material" -> MochiLooks.Material
            "nothing" -> MochiLooks.Nothing
            else -> MochiLooks.Mochi
        }
        base.customize {
            if (state.look == "mochi" || state.look == "material") {
                colors = if (state.wallpaper) {
                    MochiLookColors.Wallpaper
                } else {
                    MochiLookColors.seed(Color(state.seedColor))
                }
                glass = if (state.glass) MochiGlass(style = MochiGlassStyle.Regular) else null
            }
            lists = if (state.listStyle == "separate") MochiListStyle.Separate else MochiListStyle.Grouped
            topBar = when (state.topBar) {
                "solid" -> MochiTopBarStyle.SolidFade
                "translucent" -> MochiTopBarStyle.TranslucentFade
                "gradient" -> MochiTopBarStyle.GradientBlur
                else -> MochiTopBarStyle.Frosted
            }
        }
    }
    MochiTheme(look = look, isDark = dark) {
        ProvideMochiOverscroll { content() }
    }
}