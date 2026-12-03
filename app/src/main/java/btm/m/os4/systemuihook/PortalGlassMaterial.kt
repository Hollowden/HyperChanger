// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import android.content.res.Configuration
import android.view.View

internal fun resolvePortalGlass(preferences: SharedPreferences, settings: PortalAppearanceSettings): SoftGlassSettings =
    SoftGlassSlot.PORTAL.read(preferences).nativeSettings.let {
        if (isLiquidGlassEnabled(preferences)) it else it.copy(enabled = false)
    }

/** Portal has no native MiGlass recipe; use the verified OS4 42-slot floating-surface recipe.
 * The shared tuning function owns all fifteen optical adjustments, including glass blur.
 */
internal object PortalGlassMaterial {
    private val baseline = floatArrayOf(
        .67f, .16f, .09f, 0f, .24f, 1.4f, -.02f, .3f, .6f, 1f,
        .03f, 1f, 1f, 1f, .1f, .2f, .3f, 1f, 1f, 72f, 3.8f, 80f, 800f,
        1.2f, 1f, -.4f, .6f, -.8f, 1.4f, .7f, .8f, 1.15f, 4f, 2f,
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
    )

    fun apply(view: View, glass: SoftGlassSettings, backgroundRadius: Int = 80) {
        val intType = Int::class.javaPrimitiveType
        val effectiveBgRadius = if (glass.fixedStyle == FixedGlassStyle.CLEAR) {
            0
        } else {
            softGlassBlur(backgroundRadius, glass.refractionBlur)
        }
        View::class.java.getMethod("setMiBackgroundBlurRadius", intType).invoke(view, effectiveBgRadius)
        View::class.java.getMethod("setMiViewBlurMode", intType).invoke(view, 1)
        View::class.java.getMethod("setMiGlassBlurRadius", intType, intType)
            .invoke(view, softGlassBlur(36, glass.refractionBlur), softGlassBlur(72, glass.refractionBlur))
        View::class.java.getMethod("setMiViewMaterialType", intType).invoke(view, 1)
        if (view.width > 0 && view.height > 0) {
            runCatching {
                View::class.java.getMethod("setMiGlassSdfMaxSize", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                    .invoke(view, view.width.toFloat(), view.height.toFloat())
            }
        }
        val recipe = glass.fixedStyle?.nativeToken(baseline) ?: tuneSoftGlass(baseline, glass)
        View::class.java.getMethod("setMiGlass", FloatArray::class.java)
            .invoke(view, recipe)
        view.invalidate()
    }

    /** 将清透磨砂材质（背景模糊 + 混色 + 可选高光描边）统一应用到任意悬浮卡片/侧边栏/传送门视图。 */
    fun applyClearFrost(view: View, clearFrost: ClearFrostSettings, backgroundRadius: Int = 80) {
        val intType = Int::class.javaPrimitiveType
        val systemDark = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isLight = resolveClearFrostIsLight(systemDark, isControlCenter = false, clearFrost)
        val radius = (backgroundRadius * clearFrost.backgroundBlur / 100f).toInt().coerceIn(0, 400)
        clear(view)
        View::class.java.getMethod("setMiBackgroundBlurMode", intType).invoke(view, 1)
        View::class.java.getMethod("setMiBackgroundBlurRadius", intType).invoke(view, radius)
        View::class.java.getMethod("setMiViewBlurMode", intType).invoke(view, 1)
        runCatching { View::class.java.getMethod("clearMiBackgroundBlendColor").invoke(view) }
        val points = resolveClearFrostElementBlendPoints(clearFrost, isLight, isControlCenter = false)
        val addBlend = runCatching {
            View::class.java.getMethod("addMiBackgroundBlendColor", intType, intType)
        }.getOrNull()
        if (addBlend != null && points != null) {
            for (pt in points) {
                runCatching { addBlend.invoke(view, pt.x, pt.y) }
            }
        }
        val stroke = buildClearFrostBloomStrokePx(clearFrost, isLight, view.resources.displayMetrics.density)
        runCatching {
            View::class.java.getMethod("setMiBloomStroke", FloatArray::class.java)
                .invoke(view, stroke)
        }
        view.invalidate()
    }

    fun clear(view: View) {
        runCatching { View::class.java.getMethod("setMiGlass", FloatArray::class.java).invoke(view, floatArrayOf()) }
        runCatching { View::class.java.getMethod("setMiViewMaterialType", Int::class.javaPrimitiveType).invoke(view, 0) }
    }
}
