// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONObject

internal const val KEY_CC_CONNECTIVITY_LARGE_SLOTS = "control_center_connectivity_large_slots"
internal val connectivitySlotNames = listOf("AIRPLANE", "MISHARE", "WIFI", "CELL", "BLUETOOTH", "HOTSPOT", "EXTRA")

internal fun normalizeConnectivitySlots(slots: List<String>): List<String> =
    (slots.filter { it in connectivitySlotNames }.distinct() + listOf("AIRPLANE", "MISHARE", "WIFI"))
        .distinct().take(3)


internal data class ControlCenterConnectivityWidgetSettings(
    val largeSlots: List<String> = listOf("AIRPLANE", "MISHARE", "WIFI"),
)

internal fun readControlCenterConnectivityWidgetSettings(
    preferences: SharedPreferences,
): ControlCenterConnectivityWidgetSettings = ControlCenterConnectivityWidgetSettings(
    largeSlots = normalizeConnectivitySlots(
        preferences.getString(KEY_CC_CONNECTIVITY_LARGE_SLOTS, "AIRPLANE,MISHARE,WIFI").orEmpty().split(","),
    ),
)

internal fun completeControlCenterConnectivityWidgetPreset(values: JSONObject) {
    if (!values.has(KEY_CC_CONNECTIVITY_LARGE_SLOTS)) {
        values.put(KEY_CC_CONNECTIVITY_LARGE_SLOTS, JSONObject().put("type", "string").put("value", "AIRPLANE,MISHARE,WIFI"))
    }
}

internal class ControlCenterConnectivityWidgetSettingsStore(private val local: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE))

    var settings: ControlCenterConnectivityWidgetSettings = readControlCenterConnectivityWidgetSettings(local)
        private set

    fun syncRemote(service: XposedService) {
        settings = readControlCenterConnectivityWidgetSettings(local)
        write(service.getRemotePreferences(REMOTE_PREFERENCE_GROUP))
    }

    fun update(
        service: XposedService?,
        transform: (ControlCenterConnectivityWidgetSettings) -> ControlCenterConnectivityWidgetSettings,
    ) {
        val next = transform(settings).let {
            it.copy(
                largeSlots = normalizeConnectivitySlots(it.largeSlots),
            )
        }
        settings = next
        write(local)
        service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.let(::write)
    }

    private fun write(preferences: SharedPreferences) {
        preferences.edit()
            .putString(KEY_CC_CONNECTIVITY_LARGE_SLOTS, settings.largeSlots.joinToString(","))
            .apply()
    }
}
