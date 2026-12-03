// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun UnifiedSoftGlassLinkRow(slot: SoftGlassSlot) {
    val context = LocalContext.current
    val service by HookApplication.service.collectAsStateWithLifecycle()
    val prefs = remember(context) { context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE) }
    var style by remember(slot, prefs) { mutableStateOf(slot.read(prefs)) }
    var clearFrostActive by remember(prefs) { mutableStateOf(prefs.getBoolean(KEY_CLEAR_FROST_ENABLED, false)) }
    var liquidGlassActive by remember(prefs) { mutableStateOf(isLiquidGlassEnabled(prefs)) }
    DisposableEffect(slot, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == slot.key) style = slot.read(prefs)
            if (key == null || key == KEY_CLEAR_FROST_ENABLED || key == KEY_LIQUID_GLASS_ENABLED) {
                clearFrostActive = prefs.getBoolean(KEY_CLEAR_FROST_ENABLED, false)
                liquidGlassActive = isLiquidGlassEnabled(prefs)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val baseTitle = tr(slot.title, slot.title)
    val displayTitle = when {
        clearFrostActive -> "$baseTitle（已由清透磨砂接管）"
        !liquidGlassActive -> "$baseTitle（未启用液态玻璃）"
        else -> "液态玻璃 · $baseTitle"
    }
    OverlayDropdownPreference(
        title = displayTitle,
        items = FixedGlassStyle.entries.map { tr(it.label, it.label) },
        selectedIndex = style.ordinal,
        enabled = liquidGlassActive,
        onSelectedIndexChange = { index ->
            val selected = FixedGlassStyle.entries[index]
            prefs.edit().putString(slot.key, selected.id).apply()
            service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.edit()?.putString(slot.key, selected.id)?.apply()
            style = selected
            if (slot == SoftGlassSlot.HOME_DESKTOP || slot == SoftGlassSlot.HOME_DOCK) {
                stageHomeRecentsNativeConfig(context, readHomeRecentsSettings(prefs))
            }
        },
    )
}
