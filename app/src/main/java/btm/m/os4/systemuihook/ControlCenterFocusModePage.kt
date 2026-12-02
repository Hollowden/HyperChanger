// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun ControlCenterFocusModePage(back: () -> Unit) = AppPage(
    tr("cc_focus_default_dnd_name", "勿扰模式"), back, restartScopes = setOf(ScopeApplication.SYSTEM_UI),
) { padding, scroll ->
    val context = LocalContext.current
    val store = remember(context) { ControlCenterFocusModeSettingsStore(context) }
    val service by HookApplication.service.collectAsState()
    var enabled by remember(store) { mutableStateOf(store.enabled) }
    AppList(padding, scroll) {
        item {
            Card(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp) {
                SwitchPreference(title = tr("cc_dnd_capsule", "勿扰模式胶囊"),
                    summary = tr("cc_dnd_capsule_hint", "点按整张卡片即可打开或关闭系统勿扰模式。"),
                    checked = enabled, onCheckedChange = {
                        store.update(service, it)
                        enabled = it
                    })
            }
        }
    }
}
