// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookBuilder
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable

/** Adjust only the overlay's blur radius; keep card materials and blend animations intact. */
internal class PersonalAssistantWallpaperHooks(
    private val module: XposedModule,
    private val hookDeoptimized: (Executable) -> HookBuilder,
) {
    private val installed = mutableSetOf<String>()
    private var backgroundHooks: PersonalAssistantBackgroundHooks? = null
    @Volatile private var effectiveSettings = PersonalAssistantSettings()
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun resolveEffectiveSettings(preferences: SharedPreferences): PersonalAssistantSettings {
        val settings = readPersonalAssistantSettings(preferences)
        // 开启「去除背景壁纸模糊」或将自定义模糊值调为 0 时，即使背景模式为「系统默认」，
        // 也自动启用纯净桌面壁纸底图：既避免透出桌面图标/小组件，又为同窗口 MiGlass 柔光玻璃提供真实采样底图。
        val effectiveBackgroundMode = when {
            settings.backgroundMode != 0 -> settings.backgroundMode
            settings.removeWallpaperBlur -> 1
            settings.customBlurActive && settings.wallpaperBlurRadius == 0 -> 1
            else -> 0
        }
        return settings.copy(backgroundMode = effectiveBackgroundMode)
    }

    fun install(classLoader: ClassLoader, preferences: SharedPreferences) {
        effectiveSettings = resolveEffectiveSettings(preferences)
        if (prefListener == null) {
            prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key.startsWith("personal_assistant_")) {
                    effectiveSettings = resolveEffectiveSettings(preferences)
                    backgroundHooks?.updateSettings(effectiveSettings)
                }
            }.also { preferences.registerOnSharedPreferenceChangeListener(it) }
        }
        for (name in listOf("blurView", "blurOverlayWindow")) {
            if (name in installed) continue
            runCatching {
                val adapter = classLoader.loadClass("com.miui.personalassistant.device.DeviceBlurBlendAdapter")
                val method = adapter.getDeclaredMethod(name, java.lang.Float.TYPE)
                check(method.returnType == java.lang.Void.TYPE)
                val nativeMax = adapter.getDeclaredField("maxBlurRadius")
                    .apply { check(type == java.lang.Float.TYPE); isAccessible = true }
                hookDeoptimized(method).setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("hyperchanger:personal-assistant:wallpaper:$name")
                    .intercept { chain ->
                        val cur = effectiveSettings
                        if (!cur.removeWallpaperBlur && !cur.customBlurActive && cur.backgroundMode == 0) {
                            return@intercept chain.proceed()
                        }
                        val instance = chain.thisObject
                        val arg = chain.getArg(0) as Float
                        val replacing = backgroundHooks?.replacesBackground(instance) == true
                        if (replacing) {
                            if (arg <= 0.001f) {
                                chain.proceed(arrayOf(0.0f))
                            } else if (name == "blurOverlayWindow") {
                                chain.proceed(arrayOf(1.0f))
                            } else {
                                val originalMax = nativeMax.getFloat(instance)
                                val keepAliveMax = (1.5f / arg.coerceAtLeast(0.01f)).coerceAtMost(originalMax.coerceAtLeast(2f))
                                nativeMax.setFloat(instance, keepAliveMax)
                                try { chain.proceed() } finally { nativeMax.setFloat(instance, originalMax) }
                            }
                        } else if (cur.removeWallpaperBlur) {
                            if (arg <= 0.001f) {
                                chain.proceed(arrayOf(0.0f))
                            } else if (name == "blurOverlayWindow") {
                                chain.proceed(arrayOf(1.0f))
                            } else {
                                val originalMax = nativeMax.getFloat(instance)
                                val keepAliveMax = (1.5f / arg.coerceAtLeast(0.01f)).coerceAtMost(originalMax.coerceAtLeast(2f))
                                nativeMax.setFloat(instance, keepAliveMax)
                                try { chain.proceed() } finally { nativeMax.setFloat(instance, originalMax) }
                            }
                        } else if (cur.customBlurActive) {
                            val originalMax = nativeMax.getFloat(instance)
                            if (name == "blurOverlayWindow") {
                                val target = cur.windowBlurRadius(arg, originalMax)
                                val safe = if (arg > 0.001f && target < 1.0f) 1.0f else target
                                chain.proceed(arrayOf(safe))
                            } else {
                                val rawMax = cur.wallpaperBlurRadius.toFloat()
                                val targetMax = if (arg > 0.001f && rawMax * arg < 1.0f) {
                                    (1.5f / arg.coerceAtLeast(0.01f)).coerceAtMost(originalMax.coerceAtLeast(2f))
                                } else rawMax
                                nativeMax.setFloat(instance, targetMax)
                                try { chain.proceed() } finally { nativeMax.setFloat(instance, originalMax) }
                            }
                        } else chain.proceed()
                    }
                installed += name
                HookModuleLogger.log(module, ModuleLog.INFO, TAG, "Installed overlay wallpaper hook: $name")
            }.onFailure {
                HookModuleLogger.log(module, ModuleLog.WARN, TAG, "Could not install overlay wallpaper hook: $name", it)
            }
        }
        if (installed.containsAll(listOf("blurView", "blurOverlayWindow")) && backgroundHooks == null) {
            runCatching {
                PersonalAssistantBackgroundHooks(module, hookDeoptimized, classLoader, effectiveSettings).also {
                    backgroundHooks = it
                    it.install()
                }
            }.onFailure {
                HookModuleLogger.log(module, ModuleLog.WARN, TAG, "Could not install replacement background", it)
            }
        }
    }

    private companion object { const val TAG = "PersonalAssistantWallpaper" }
}
