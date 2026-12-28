// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import btm.m.os4.systemuihook.InterfaceSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun ControlCenterSfIconPage(back: () -> Unit) = AppPage(
    tr("cc_sf_icon_page_title", "控制中心 SF 风格图标"),
    back,
    restartScopes = setOf(ScopeApplication.SYSTEM_UI),
) { padding, scroll ->
    val context = androidx.compose.ui.platform.LocalContext.current
    val service by HookApplication.service.collectAsState()
    val store = remember(context) { ControlCenterSfIconSettingsStore(context) }
    var settings by remember { mutableStateOf(store.settings) }
    val listState = rememberLazyListState()
    LaunchedEffect(service) {
        service?.let(store::syncRemote)
        settings = store.settings
    }
    AppList(padding, scroll, 28, state = listState) {
        item {
            Card(Modifier.fillMaxWidth(), cornerRadius = 22.5f.dp) {
                SwitchPreference(
                    title = tr("cc_sf_icons_enable", "启用 SF 风格图标替换"),
                    summary = tr("cc_sf_icons_enable_summary", "只替换图标外观，不改变磁贴点击、状态和系统逻辑"),
                    checked = settings.enabled,
                    onCheckedChange = { value ->
                        settings = settings.copy(enabled = value)
                        store.update(service, { settings })
                    },
                )
                SwitchPreference(
                    title = tr("cc_sf_icons_animations", "启用图标状态动画"),
                    summary = tr("cc_sf_icons_animations_summary", "夜间模式和省电模式使用专用过渡动画"),
                    checked = settings.animations,
                    enabled = settings.enabled,
                    onCheckedChange = { value ->
                        settings = settings.copy(animations = value)
                        store.update(service, { settings })
                    },
                )
            }
        }
        item { Text(tr("cc_sf_icons_list_title", "可替换的控制中心图标")) }
        items(CcSfIconCatalog.entries.size) { index ->
            val entry = CcSfIconCatalog.entries[index]
            SwitchPreference(
                title = tr(entry.titleKey, entry.fallbackTitle),
                checked = entry.spec in settings.enabledSpecs,
                enabled = settings.enabled,
                onCheckedChange = { value ->
                    val next = settings.enabledSpecs.toMutableSet().apply {
                        if (value) add(entry.spec) else remove(entry.spec)
                    }
                    settings = settings.copy(enabledSpecs = next)
                    store.update(service, { settings })
                },
            )
        }
    }
}
