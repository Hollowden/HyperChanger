// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import android.content.res.Resources
import android.content.res.TypedArray
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 融合设备中心详细页面（com.milink.service / CirculateWorldActivity）圆角控制：
 * 统一跟随「控制中心圆角 -> 展开面板内部条圆角」（expandedPanelItem），
 * 覆盖「附近与个人设备」卡片、「智能家居」设备卡片及底部「前往米家」按钮条。
 *
 * 采用 Resources / TypedArray 维度精准替换，零后台常驻、无重复叠加，
 * 且自动同步高光描边与裁剪轮廓。
 */
internal object CirculateWorldRadiusHooks {
    private const val TAG = "CirculateWorldRadius"
    private val installed = AtomicBoolean(false)

    private val TARGET_DIMEN_NAMES = setOf(
        "circulate_card_corner_radius",
        "circulate_device_item_radius",
        "mj_radius_controlcard",
        "circulate_mijia_btn_corner_radius",
        "circulate_more_device_radius",
        "circulate_option_bg_radius",
        "circulate_sticker_radius",
        "circulate_audio_card_corner",
        "circulate_audio_card_expanded_corner",
        "circulate_headset_detail_card_corner_radius",
        "circulate_headset_detail_card_corner_radius_land",
        "circulate_headset_detail_more_setttings_radius",
        "circulate_card_mirror_tv_bar_button_radius",
        "circulate_tv_screen_big_card_bg_radius",
        "sound_card_circulatable_item_radius",
        "appcirculate_fragment_circulate_device_card_radius",
        "circulate_tv_card_stop_screen_bg_radius",
        "circulate_tv_control_card_stop_screen_bg_radius",
    )

    @Volatile
    private var cachedSettings: ControlCenterRadiusSettings = ControlCenterRadiusSettings()
    private val resourceMatchCache = ConcurrentHashMap<Int, Boolean>()

    private fun activeOffsetDp(): Int {
        val s = cachedSettings
        return if (s.enabled) s.expandedPanelItem else 0
    }

    private fun isTargetDimen(resources: Resources?, resId: Int): Boolean {
        if (resources == null || resId == 0) return false
        resourceMatchCache[resId]?.let { return it }
        val matched = runCatching {
            resources.getResourceEntryName(resId) in TARGET_DIMEN_NAMES
        }.getOrDefault(false)
        if (resourceMatchCache.size < 2048) {
            resourceMatchCache[resId] = matched
        }
        return matched
    }

    private fun adjustPx(originalPx: Float, resources: Resources): Float {
        val offsetDp = activeOffsetDp()
        if (offsetDp == 0) return originalPx
        val density = resources.displayMetrics.density
        return (originalPx + offsetDp * density).coerceAtLeast(0f)
    }

    fun install(module: XposedModule, classLoader: ClassLoader, preferences: SharedPreferences) {
        if (!installed.compareAndSet(false, true)) return
        cachedSettings = ControlCenterRadiusPreferences.read(preferences)
        runCatching {
            preferences.registerOnSharedPreferenceChangeListener { prefs, key ->
                if (key == null || key.startsWith("control_center_radius_")) {
                    cachedSettings = ControlCenterRadiusPreferences.read(prefs)
                }
            }
        }

        // 1. 拦截代码直接通过 Resources.getDimension* 读取的卡片/按钮圆角
        runCatching {
            module.hook(Resources::class.java.getMethod("getDimension", Int::class.javaPrimitiveType))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("milink-circulate-radius:getDimension")
                .intercept { chain ->
                    val orig = chain.proceed() as Float
                    if (activeOffsetDp() == 0) return@intercept orig
                    val res = chain.thisObject as? Resources ?: return@intercept orig
                    val id = chain.getArg(0) as Int
                    if (isTargetDimen(res, id)) adjustPx(orig, res) else orig
                }
        }.onFailure { HookModuleLogger.log(module, Log.DEBUG, TAG, "getDimension hook unavailable", it) }

        listOf("getDimensionPixelSize", "getDimensionPixelOffset").forEach { methodName ->
            runCatching {
                module.hook(Resources::class.java.getMethod(methodName, Int::class.javaPrimitiveType))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("milink-circulate-radius:$methodName")
                    .intercept { chain ->
                        val orig = chain.proceed() as Int
                        if (activeOffsetDp() == 0) return@intercept orig
                        val res = chain.thisObject as? Resources ?: return@intercept orig
                        val id = chain.getArg(0) as Int
                        if (isTargetDimen(res, id)) adjustPx(orig.toFloat(), res).roundToInt() else orig
                    }
            }.onFailure { HookModuleLogger.log(module, Log.DEBUG, TAG, "$methodName hook unavailable", it) }
        }

        // 2. 拦截 XML <shape>/<corners android:radius="@dimen/..."/> 与自定义属性通过 TypedArray 读取的圆角
        runCatching {
            module.hook(TypedArray::class.java.getMethod("getDimension", Int::class.javaPrimitiveType, Float::class.javaPrimitiveType))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("milink-circulate-radius:ta-getDimension")
                .intercept { chain ->
                    val orig = chain.proceed() as Float
                    if (activeOffsetDp() == 0) return@intercept orig
                    val ta = chain.thisObject as? TypedArray ?: return@intercept orig
                    val index = chain.getArg(0) as Int
                    val resId = runCatching { ta.getResourceId(index, 0) }.getOrDefault(0)
                    val res = runCatching { ta.resources }.getOrNull() ?: return@intercept orig
                    if (isTargetDimen(res, resId)) adjustPx(orig, res) else orig
                }
        }.onFailure { HookModuleLogger.log(module, Log.DEBUG, TAG, "TypedArray.getDimension hook unavailable", it) }

        listOf("getDimensionPixelSize", "getDimensionPixelOffset").forEach { methodName ->
            runCatching {
                module.hook(TypedArray::class.java.getMethod(methodName, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("milink-circulate-radius:ta-$methodName")
                    .intercept { chain ->
                        val orig = chain.proceed() as Int
                        if (activeOffsetDp() == 0) return@intercept orig
                        val ta = chain.thisObject as? TypedArray ?: return@intercept orig
                        val index = chain.getArg(0) as Int
                        val resId = runCatching { ta.getResourceId(index, 0) }.getOrDefault(0)
                        val res = runCatching { ta.resources }.getOrNull() ?: return@intercept orig
                        if (isTargetDimen(res, resId)) adjustPx(orig.toFloat(), res).roundToInt() else orig
                    }
            }.onFailure { HookModuleLogger.log(module, Log.DEBUG, TAG, "TypedArray.$methodName hook unavailable", it) }
        }

        HookModuleLogger.log(module, Log.INFO, TAG, "Installed CirculateWorld radius hooks (milink.service)")
    }
}
