package com.micloop.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.theme.MochiTheme

/** 调色盘里的颜色（壁纸取色关闭时手动选的主题色）。 */
private val THEME_SWATCHES: List<Int> = listOf(
    0xFF2B6A5A, 0xFF0E7490, 0xFF2563EB, 0xFF7C3AED, 0xFFDB2777, 0xFFE11D48,
    0xFFEA580C, 0xFFCA8A04, 0xFF16A34A, 0xFF0D9488, 0xFF475569, 0xFF111827,
).map { it.toInt() }

private fun Int.toColor(): Color = Color(this)

/**
 * 主题色调色盘：壁纸取色（Wallpaper）关闭后，配色由这里选的颜色生成。
 * 点任意一个色块会顺手把「壁纸取色」关掉，避免选了颜色却不生效。
 */
@Composable
fun ThemeColorSection(state: AppState) {
    val t = state.texts
    val cs = MochiTheme.colorScheme
    MochiListSection(
        header = t["section.themeColor"],
        footer = if (state.wallpaper) t["theme.color.wallpaper"] else t["theme.color.custom"],
    ) {
        MochiListRow(
            title = t["theme.color"],
            subtitle = if (state.wallpaper) t["theme.color.wallpaper"] else t["theme.color.custom"],
            leading = {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color(state.seedColor)),
                )
            },
        )
        val rows = THEME_SWATCHES.chunked(6)
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                row.forEach { argb ->
                    val selected = argb == state.seedColor
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(argb.toColor())
                            .then(
                                if (selected) {
                                    Modifier.border(2.dp, cs.onSurface, CircleShape)
                                } else {
                                    Modifier
                                }
                            )
                            .clickable { state.updateSeedColor(argb) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            MochiLucideIcon("check", tint = Color.White, size = 16.dp)
                        }
                    }
                }
            }
        }
    }
}
