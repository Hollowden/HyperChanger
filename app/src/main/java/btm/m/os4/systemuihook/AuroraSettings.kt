// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import org.json.JSONObject

internal const val KEY_AURORA_TILES = "aurora_cc_kaltsit_tiles"
// Aurora.1 used the glass flag for both choices. Preserve that pairing only until first edit.
internal fun kaltsitTiles(p: SharedPreferences): Boolean =
    p.getBoolean(KEY_AURORA_TILES, p.getBoolean(KEY_LIQUID_GLASS_ENABLED, false) &&
        !p.getBoolean(KEY_CLEAR_FROST_ENABLED, false) && !p.getBoolean(KEY_SOFT_GLASS_ENABLED, false))

internal const val KEY_AURORA_IDLE_WIDGET = "aurora_idle_widget"
internal const val KEY_LIQUID_GLASS_ENABLED = "aurora_cc_kaltsit"
internal fun isLiquidGlassEnabled(p: SharedPreferences) =
    ModuleSafetyRuntime.allows(SafetySection.GLASS) && p.getBoolean(KEY_LIQUID_GLASS_ENABLED, false) &&
        !p.getBoolean(KEY_CLEAR_FROST_ENABLED, false) && !p.getBoolean(KEY_SOFT_GLASS_ENABLED, false)
internal fun readControlCenterLiquidGlass(p: SharedPreferences) =
    isLiquidGlassEnabled(p) && ModuleSafetyRuntime.allows(SafetySection.CONTROL_CENTER)

internal fun completeAuroraPreset(values: JSONObject) {
    completeMeiloxGlassTuningPreset(values)
    fun ensure(key: String, type: String, fallback: Any) {
        if (!values.has(key)) values.put(key, JSONObject().put("type", type).put("value", fallback))
    }
    for (key in listOf(KEY_LIQUID_GLASS_ENABLED, KEY_DOUYIN_BG_AUDIOMIX_GUARD, KEY_AURORA_IDLE_WIDGET)) {
        ensure(key, "boolean", false)
    }
    ensure(KEY_AURORA_TILES, "boolean", values.optJSONObject(KEY_LIQUID_GLASS_ENABLED)?.optBoolean("value") == true &&
        values.optJSONObject(KEY_CLEAR_FROST_ENABLED)?.optBoolean("value") != true &&
        values.optJSONObject(KEY_SOFT_GLASS_ENABLED)?.optBoolean("value") != true)
    ensure(KEY_CC_CONNECTIVITY_LARGE_SLOTS, "string", "AIRPLANE,MISHARE,WIFI")
    ensure(KEY_MEILOX_GLASS_DIFFUSION, "float", DEFAULT_MEILOX_GLASS_DIFFUSION)
}
