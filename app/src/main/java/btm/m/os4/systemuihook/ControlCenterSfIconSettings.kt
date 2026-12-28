// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONObject

internal const val KEY_CC_SF_ICONS_ENABLED = "control_center_sf_icons_enabled"
internal const val KEY_CC_SF_ICON_ANIMATIONS = "control_center_sf_icon_animations"
private const val KEY_CC_SF_ICON_PREFIX = "control_center_sf_icon_"

internal data class CcSfIconEntry(
    val spec: String,
    val titleKey: String,
    val fallbackTitle: String,
    val drawable: Int,
    val animatedDrawable: Int? = null,
)

internal object CcSfIconCatalog {
    val entries: List<CcSfIconEntry> = listOf(
        CcSfIconEntry("wifi", "cc_sf_icon_wifi", "Wi‑Fi", R.drawable.hc_cc_preview_wlan),
        CcSfIconEntry("bt", "cc_sf_icon_bluetooth", "蓝牙", R.drawable.hc_cc_preview_bt),
        CcSfIconEntry("airplane", "cc_sf_icon_airplane", "飞行模式", R.drawable.hc_cc_preview_airplane),
        CcSfIconEntry("hotspot", "cc_sf_icon_hotspot", "个人热点", R.drawable.hc_cc_preview_hotspot),
        CcSfIconEntry("location", "cc_sf_icon_location", "定位服务", R.drawable.hc_cc_preview_location),
        CcSfIconEntry("flashlight", "cc_sf_icon_flashlight", "手电筒", R.drawable.hc_cc_preview_flashlight),
        CcSfIconEntry("rotation", "cc_sf_icon_rotation", "方向锁定", R.drawable.hc_cc_preview_rotation),
        CcSfIconEntry("mute", "cc_sf_icon_mute", "静音", R.drawable.hc_cc_preview_mute),
        CcSfIconEntry("vibrate", "cc_sf_icon_vibrate", "振动", R.drawable.hc_cc_preview_vibrate),
        CcSfIconEntry("night", "cc_sf_icon_night", "深色模式", R.drawable.hc_cc_preview_night, R.drawable.animated_hc_cc_night),
        CcSfIconEntry("quietmode", "cc_sf_icon_quietmode", "勿扰模式", R.drawable.hc_cc_preview_quietmode),
        CcSfIconEntry("batterysaver", "cc_sf_icon_batterysaver", "省电模式", R.drawable.hc_cc_preview_batterysaver, R.drawable.animated_hc_cc_batterysaver),
        CcSfIconEntry("screenrecordertile", "cc_sf_icon_screen_recording", "屏幕录制", R.drawable.hc_cc_preview_screenrecordertile),
        CcSfIconEntry("autobrightness", "cc_sf_icon_auto_brightness", "自动亮度", R.drawable.hc_cc_preview_autobrightness),
        CcSfIconEntry("papermode", "cc_sf_icon_paper_mode", "护眼模式", R.drawable.hc_cc_preview_papermode),
        CcSfIconEntry("cell", "cc_sf_icon_cell", "移动网络", R.drawable.hc_cc_preview_data),
        CcSfIconEntry("nfc", "cc_sf_icon_nfc", "NFC", R.drawable.hc_cc_preview_nfc),
        CcSfIconEntry("cast", "cc_sf_icon_cast", "投屏", R.drawable.hc_cc_preview_milinkcast),
        CcSfIconEntry("screenrecord", "cc_sf_icon_screen_recording_alias", "屏幕录制（系统别名）", R.drawable.hc_cc_preview_screenrecordertile),
        CcSfIconEntry("screenshot", "cc_sf_icon_screenshot", "截屏", R.drawable.hc_cc_preview_screenshot),
        CcSfIconEntry("sync", "cc_sf_icon_sync", "同步", R.drawable.hc_cc_preview_sync),
        CcSfIconEntry("scanner", "cc_sf_icon_scanner", "扫码", R.drawable.hc_cc_preview_scanner),
    )

    private val bySpec = entries.associateBy { it.spec }
    fun entry(spec: String): CcSfIconEntry? = bySpec[spec]
}

internal data class ControlCenterSfIconSettings(
    val enabled: Boolean = false,
    val animations: Boolean = true,
    val enabledSpecs: Set<String> = CcSfIconCatalog.entries.map { it.spec }.toSet(),
)

internal fun readControlCenterSfIconSettings(preferences: SharedPreferences): ControlCenterSfIconSettings {
    val defaultSpecs = CcSfIconCatalog.entries.map { it.spec }.toSet()
    val selected = defaultSpecs.filterTo(linkedSetOf()) { spec ->
        preferences.getBoolean(KEY_CC_SF_ICON_PREFIX + spec, true)
    }
    return ControlCenterSfIconSettings(
        enabled = preferences.getBoolean(KEY_CC_SF_ICONS_ENABLED, false),
        animations = preferences.getBoolean(KEY_CC_SF_ICON_ANIMATIONS, true),
        enabledSpecs = selected,
    )
}

internal fun completeControlCenterSfIconPreset(values: JSONObject) {
    fun putBoolean(key: String, value: Boolean) {
        if (!values.has(key)) values.put(key, JSONObject().put("type", "boolean").put("value", value))
    }
    putBoolean(KEY_CC_SF_ICONS_ENABLED, false)
    putBoolean(KEY_CC_SF_ICON_ANIMATIONS, true)
    CcSfIconCatalog.entries.forEach { putBoolean(KEY_CC_SF_ICON_PREFIX + it.spec, true) }
}

internal class ControlCenterSfIconSettingsStore(context: Context) {
    private val local = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    var settings: ControlCenterSfIconSettings = readControlCenterSfIconSettings(local)
        private set

    fun syncRemote(service: XposedService) {
        settings = readControlCenterSfIconSettings(local)
        write(service.getRemotePreferences(REMOTE_PREFERENCE_GROUP), settings)
    }

    fun update(service: XposedService?, transform: (ControlCenterSfIconSettings) -> ControlCenterSfIconSettings) {
        val next = transform(settings)
        settings = next.copy(enabledSpecs = next.enabledSpecs.intersect(CcSfIconCatalog.entries.map { it.spec }.toSet()))
        write(local, settings)
        service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.let { write(it, settings) }
    }

    private fun write(preferences: SharedPreferences, value: ControlCenterSfIconSettings) {
        preferences.edit().apply {
            putBoolean(KEY_CC_SF_ICONS_ENABLED, value.enabled)
            putBoolean(KEY_CC_SF_ICON_ANIMATIONS, value.animations)
            CcSfIconCatalog.entries.forEach { putBoolean(KEY_CC_SF_ICON_PREFIX + it.spec, it.spec in value.enabledSpecs) }
        }.apply()
    }
}
