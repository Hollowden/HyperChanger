// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService

internal const val KEY_CC_LIQUID_GLASS = "control_center_liquid_glass"
internal const val KEY_LIQUID_GLASS_ENABLED = "liquid_glass_enabled"

internal fun isLiquidGlassEnabled(preferences: SharedPreferences): Boolean {
    if (!ModuleSafetyRuntime.allows(SafetySection.GLASS)) return false
    if (preferences.getBoolean(KEY_CLEAR_FROST_ENABLED, false)) return false
    return preferences.getBoolean(KEY_LIQUID_GLASS_ENABLED, false)
}

internal fun readControlCenterLiquidGlass(preferences: SharedPreferences): Boolean =
    isLiquidGlassEnabled(preferences) && ModuleSafetyRuntime.allows(SafetySection.CONTROL_CENTER)

internal fun setLiquidGlassEnabled(context: Context, service: XposedService?, enabled: Boolean) {
    val prefs = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    prefs.edit().apply {
        putBoolean(KEY_LIQUID_GLASS_ENABLED, enabled)
        if (enabled) putBoolean(KEY_CLEAR_FROST_ENABLED, false)
    }.apply()
    service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.edit()?.apply {
        putBoolean(KEY_LIQUID_GLASS_ENABLED, enabled)
        if (enabled) putBoolean(KEY_CLEAR_FROST_ENABLED, false)
    }?.apply()
}

internal fun syncFixedGlassStyles(context: Context, service: XposedService) {
    val prefs = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    migrateMeiloxGlassProfile(prefs)
    val remote = service.getRemotePreferences(REMOTE_PREFERENCE_GROUP)
    val clearFrostEnabled = prefs.getBoolean(KEY_CLEAR_FROST_ENABLED, false)
    val liquidGlassEnabled = !clearFrostEnabled && prefs.getBoolean(KEY_LIQUID_GLASS_ENABLED, false)
    val edit = remote.edit()
    for (slot in SoftGlassSlot.entries) edit.putString(slot.key, slot.read(prefs).id)
    edit.putFloat(KEY_MEILOX_GLASS_DIFFUSION, readMeiloxGlassDiffusion(prefs))
    val tuning = readMeiloxGlassTuning(prefs)
    edit.putFloat(KEY_MEILOX_REFRACTION_SCALE, tuning.refractionScale)
        .putFloat(KEY_MEILOX_BORDER_OPACITY, tuning.borderOpacity)
        .putFloat(KEY_MEILOX_BOTTOM_SHADE, tuning.bottomShade)
        .putInt(KEY_MEILOX_PROFILE_VERSION, 2)
    edit.putBoolean(KEY_LIQUID_GLASS_ENABLED, liquidGlassEnabled)
    edit.putBoolean(KEY_CLEAR_FROST_ENABLED, clearFrostEnabled)
    edit.remove(KEY_CC_LIQUID_GLASS).apply()
}
