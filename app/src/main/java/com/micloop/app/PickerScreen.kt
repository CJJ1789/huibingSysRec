package com.micloop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import ui.feice.mochi.navigation.MochiBackButton
import ui.feice.mochi.basic.MochiBarButton
import ui.feice.mochi.basic.MochiSearchBar
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.list.MochiListSection
import ui.feice.mochi.navigation.MochiLazyCompactTitleScaffold

/** 应用选择页：target=true 选替换目标，否则选音频来源。可搜索（名称/包名/拼音/首字母）、可多选。 */
@Composable
fun AppPickerScreen(state: AppState, target: Boolean) {
    val t = state.texts
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val allApps = remember(refresh) { Store.loadApps(context, force = true) }
    val list = remember(allApps, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter { Store.matches(it, q) }
        }
    }
    val selected = if (target) state.targets else state.sources
    val selectedPkgs = selected.map { it.pkg }.toSet()

    MochiLazyCompactTitleScaffold(
        title = if (target) t["pick.target"] else t["pick.source"],
        subtitle = t.f("pick.selected", selected.size),
        navigationIcon = { MochiBackButton() },
        actions = { MochiBarButton(text = t["action.refresh"], onClick = { refresh++ }) },
        searchBar = {
            MochiSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = t["pick.search"],
            )
        },
    ) {
        item(key = "apps") {
            MochiListSection(
                footer = if (target) t["pick.footer.target"] else t["pick.footer.source"],
                animateHeight = false,
            ) {
                if (list.isEmpty()) {
                    MochiListRow(
                        title = t["pick.empty"],
                        subtitle = t["pick.empty.hint"],
                        leading = { MochiLucideIcon("search") },
                    )
                }
                list.forEach { info ->
                    val checked = info.pkg in selectedPkgs
                    MochiListRow(
                        title = info.label,
                        subtitle = info.pkg,
                        leading = { AppIcon(info) },
                        trailing = {
                            MochiSwitch(
                                checked = checked,
                                onCheckedChange = {
                                    if (target) state.toggleTarget(info) else state.toggleSource(info)
                                },
                            )
                        },
                        onClick = {
                            if (target) state.toggleTarget(info) else state.toggleSource(info)
                        },
                    )
                }
            }
        }
    }
}
