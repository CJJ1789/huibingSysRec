package com.micloop.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ui.feice.mochi.basic.MochiBarButton
import ui.feice.mochi.basic.Text
import ui.feice.mochi.theme.MochiTheme

/** Drawable → ImageBitmap（给列表里的小应用图标用） */
private fun Drawable.toImageBitmap(size: Int): ImageBitmap? {
    return try {
        if (this is BitmapDrawable && bitmap != null) {
            bitmap.asImageBitmap()
        } else {
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            setBounds(0, 0, size, size)
            draw(canvas)
            bmp.asImageBitmap()
        }
    } catch (_: Throwable) {
        null
    }
}

@Composable
fun AppIcon(info: AppInfo, modifier: Modifier = Modifier, size: Dp = 28.dp) {
    val bmp = remember(info.pkg) { info.icon?.toImageBitmap(96) }
    val shape = remember(size) { RoundedCornerShape(size * 0.235f) }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = modifier
                .size(size)
                .clip(shape),
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(MochiTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = info.label.take(1),
                color = MochiTheme.colorScheme.onSecondaryContainer,
                style = MochiTheme.textStyles.footnote,
            )
        }
    }
}

/** 圆形头像（鸣谢名单用真实头像，代替内置图标） */
@Composable
fun Avatar(resId: Int, modifier: Modifier = Modifier, size: Dp = 32.dp) {
    Image(
        painter = painterResource(resId),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier
            .size(size)
            .clip(CircleShape),
    )
}

/** 三页右上角统一的「开始 / 停止」按钮 */
@Composable
fun SessionBarAction(state: AppState) {
    val t = state.texts
    when {
        state.running -> MochiBarButton(text = t["action.stop"], onClick = { state.stopSession() })
        state.starting -> MochiBarButton(text = t["action.starting"], onClick = {}, enabled = false)
        else -> MochiBarButton(text = t["action.start"], onClick = { state.startSession() })
    }
}

/** 页面底部的一行小提示（用 Mochi 的脚注样式） */
@Composable
fun FootNote(text: String) {
    Text(
        text = text,
        style = MochiTheme.textStyles.footnote,
        color = MochiTheme.colorScheme.onSurfaceVariant,
    )
}