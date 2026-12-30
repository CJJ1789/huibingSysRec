package com.micloop.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ui.feice.mochi.navigation.MochiBackButton
import ui.feice.mochi.basic.MochiBarButton
import ui.feice.mochi.basic.Text
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.navigation.MochiLazyCompactTitleScaffold
import ui.feice.mochi.theme.MochiTheme

/** 运行日志：每秒刷新，可一键复制 */
@Composable
fun LogScreen(state: AppState) {
    val t = state.texts
    val clipboard = LocalClipboardManager.current
    // 只在日志页可见时抓日志，离开就停，避免后台持续 su 费性能
    DisposableEffect(Unit) {
        MicController.setLogTailActive(true)
        onDispose { MicController.setLogTailActive(false) }
    }

    val logs by produceState(initialValue = MicController.recentLogs(200)) {
        while (true) {
            value = MicController.recentLogs(200)
            delay(1000)
        }
    }

    MochiLazyCompactTitleScaffold(
        title = t["log.title"],
        subtitle = t.f("log.subtitle", logs.size),
        navigationIcon = { MochiBackButton() },
        actions = {
            MochiBarButton(
                text = t["action.copy"],
                onClick = {
                    clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                    state.notice = t["log.copied"]
                },
            )
        },
    ) {
        item {
            MochiListSection(footer = t.f("log.footer", MicController.getLogPath())) {
                if (logs.isEmpty()) {
                    MochiListRow(
                        title = t["log.empty"],
                        subtitle = t["log.empty.hint"],
                    )
                } else {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                logs.forEach { line ->
                                    Text(
                                        text = line,
                                        style = MochiTheme.textStyles.footnote,
                                        color = MochiTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
