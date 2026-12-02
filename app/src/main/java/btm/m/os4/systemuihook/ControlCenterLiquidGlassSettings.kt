// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService

internal const val KEY_CC_LIQUID_GLASS = "control_center_liquid_glass"

internal fun readControlCenterLiquidGlass(@Suppress("UNUSED_PARAMETER") preferences: SharedPreferences): Boolean =
    ModuleSafetyRuntime.allows(SafetySection.GLASS) && ModuleSafetyRuntime.allows(SafetySection.CONTROL_CENTER)

internal fun syncFixedGlassStyles(context: Context, service: XposedService) {
    val prefs = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    val remote = service.getRemotePreferences(REMOTE_PREFERENCE_GROUP)
    val edit = remote.edit()
    for (slot in SoftGlassSlot.entries) edit.putString(slot.key, slot.read(prefs).id)
    edit.remove(KEY_CC_LIQUID_GLASS).apply()
}
