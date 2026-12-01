// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONObject

// 使用新键名：旧键 lockscreen_island_transition_optimized 曾默认开启并强制 noAnim，
// 换键可确保已保存为 true 的旧值不会让实验性提前交接在升级后继续生效。
internal const val KEY_LOCKSCREEN_ISLAND_TRANSITION = "lockscreen_island_early_screen_state"

internal fun completeLockscreenIslandTransitionPreset(values: JSONObject) {
    if (!values.has(KEY_LOCKSCREEN_ISLAND_TRANSITION)) {
        values.put(KEY_LOCKSCREEN_ISLAND_TRANSITION, JSONObject().put("type", "boolean").put("value", false))
    }
}

internal class LockscreenIslandTransitionSettingsStore(context: Context) {
    private val local = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    var enabled = local.getBoolean(KEY_LOCKSCREEN_ISLAND_TRANSITION, false)
        private set

    fun syncRemote(service: XposedService) {
        enabled = local.getBoolean(KEY_LOCKSCREEN_ISLAND_TRANSITION, false)
        write(service.getRemotePreferences(REMOTE_PREFERENCE_GROUP))
    }

    fun update(service: XposedService?, value: Boolean) {
        enabled = value
        write(local)
        service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.let(::write)
    }

    private fun write(preferences: SharedPreferences) {
        preferences.edit().putBoolean(KEY_LOCKSCREEN_ISLAND_TRANSITION, enabled).apply()
    }
}
