// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import org.json.JSONObject

internal enum class FixedGlassStyle(val id: String, val label: String) {
    CONTROL("control", "控制中心玻璃"),
    CLEAR("clear", "桌面全透玻璃"),
    // Keep the preference id for backward compatibility. The implementation is the Glasmio/iOS
    // 27 AIR recipe used by both the module app and the native SystemUI adapter.
    MEILOX("meilox", "Glasmio 液态玻璃");

    // HGLS and the assistant apply relative factors to the surface supplied by their host.
    val nativeAdjustments: Map<String, Int> by lazy {
        when (this) {
            CLEAR -> mapOf("darker" to -100, "alpha" to -100, "burn" to -100)
            MEILOX -> mapOf("saturation" to 25, "background_saturation" to 15, "light" to 5, "edge" to 10, "darker" to -68, "alpha" to -55, "burn" to -65)
            CONTROL -> mapOf("saturation" to -40, "background_saturation" to -15, "light" to -45, "edge" to -55, "darker" to -55)
        }
    }
    val nativeSettings by lazy {
        val blur = when (this) {
            CLEAR -> 0
            MEILOX -> 58
            CONTROL -> 100
        }
        val opacity = when (this) {
            CLEAR -> 0
            MEILOX -> 45
            CONTROL -> 100
        }
        SoftGlassSettings(
            enabled = true,
            refractionBlur = blur,
            backgroundOpacity = opacity,
            adjustments = nativeAdjustments,
            fixedStyle = this,
        )
    }

    // The MiGlass API accepts a 42-float material token, not an AGSL program. Set absolute
    // optical slots so a themed/dark host token cannot multiply a second material into it.
    fun nativeToken(original: FloatArray): FloatArray = original.copyOf().also {
        FIXED_NATIVE_GLASS_BASE.copyInto(it)
        when (this) {
            CLEAR -> {
                it[4] = 0f
                it[5] = 1f
                it[6] = 0f
                it[7] = 0f
                it[14] = 0f
                it[19] = 1f
                it[21] = 32f
                it[28] = .6f
            }
            MEILOX -> {
                it[4] = .125f
                it[5] = 1.0f
                it[6] = 0f
                it[7] = -.18f
                it[14] = .25f
                it[19] = 1.8f
                it[21] = 36f
                it[28] = .55f
            }
            CONTROL -> {
                it[4] = .244f
                it[5] = .526f
                it[6] = 0f
                it[7] = .219f
                it[14] = .49f
                it[19] = 2.4f
                it[21] = 32f
                it[28] = .49f
            }
        }
        it[32] = 1.33f
        it[33] = 1f
        it[34] = 0f
        it[35] = 0f
    }
}

// HyperOS 4 BionicsToken layout shared by all native adapters. Preserve any vendor
// extension after these 42 slots and return a new token for each native invocation.
internal val FIXED_NATIVE_GLASS_BASE = floatArrayOf(
    .67f, .16f, .09f, 0f, .24f, 1.4f, -.02f, .3f, .6f, 1f,
    .03f, 1f, 1f, 1f, .1f, .2f, .3f, 1f, 1f, 72f, 3.8f, 80f, 800f,
    1.2f, 1f, -.4f, .6f, -.8f, 1.4f, .7f, .8f, 1.15f, 4f, 2f,
    0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
)

internal enum class SoftGlassSlot(val id: String, val title: String, val default: FixedGlassStyle = FixedGlassStyle.CONTROL) {
    CONTROL_CENTER("control_center", "控制中心"), NOTIFICATION_CENTER("shade", "通知中心"),
    LOCKSCREEN_ROWS("lock_rows", "锁屏通知"), HEADS_UP("heads_up", "悬浮通知"),
    IOS_NOTIFICATION_CLOCK("clock", "通知中心大时钟"), CLEAR_BUTTON("clear_button", "通知清除按钮"),
    CONTROL_CENTER_TOP_BUTTONS("top_buttons", "控制中心顶部按钮"),
    EXPANDED_ISLAND("island", "超级岛展开态"), VOLUME_PANEL("volume", "音量面板"),
    LOCKSCREEN_SHORTCUT("shortcuts", "锁屏快捷按钮"),
    NOTIFICATION_SHORTCUT("notif_shortcuts", "通知中心快捷按钮"),
    LOCKSCREEN_CAPSULE("capsule", "锁屏音乐胶囊"),
    PIN_KEYS("pin_keys", "锁屏密码按键"), LOCKSCREEN_WIDGET("lock_widget", "锁屏小组件"), SIDEBAR("sidebar", "侧边栏"), HOME_DESKTOP("desktop", "桌面", FixedGlassStyle.CLEAR),
    HOME_DOCK("dock", "桌面 Dock 栏", FixedGlassStyle.CLEAR), ASSISTANT_WIDGET("widget", "负一屏小部件"),
    PORTAL("portal", "传送门"), XIAOAI("xiaoai", "超级小爱悬浮输入框"), SEARCH("search", "下拉搜索翻译");

    val key = FIXED_GLASS_PREFIX + id
    fun resolve(value: String?) = FixedGlassStyle.entries.firstOrNull { it.id == value } ?: default
    fun read(p: SharedPreferences) = resolve(runCatching { p.getString(key, null) }.getOrNull())
}
internal const val FIXED_GLASS_PREFIX = "fixed_glass_style_"

internal fun completeFixedGlassPreset(values: JSONObject) {
    for (slot in SoftGlassSlot.entries) {
        val selected = slot.resolve(values.optJSONObject(slot.key)?.optString("value"))
        values.put(slot.key, JSONObject().put("type", "string").put("value", selected.id))
    }
    values.remove("soft_glass_custom_presets_v1")
    values.remove("soft_glass_applied_preset_v1")
    values.remove("soft_glass_unified_mode_v1")
    values.keys().asSequence().filter { it.startsWith("soft_glass_slot_plan_v1_") }.toList().forEach(values::remove)
}
