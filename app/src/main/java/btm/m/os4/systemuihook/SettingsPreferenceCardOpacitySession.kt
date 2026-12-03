// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.NinePatchDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal class SettingsPreferenceCardOpacitySession(
    val root: View,
    private val devicePage: Boolean,
) {
    private val homeRecyclerId = root.resources.getIdentifier("scroll_headers", "id", root.context.packageName)
    private val subRecyclerId = root.resources.getIdentifier("recycler_view", "id", root.context.packageName)
    private val scopeId = if (devicePage) {
        root.resources.getIdentifier("prefs_container", "id", root.context.packageName)
    } else {
        0
    }
    private var recycler: View? = null
    private var decorationCount: Method? = null
    private var decorationAt: Method? = null
    private var backgroundField: Field? = null
    private var background: Drawable? = null
    private var originalAlpha = 255
    private var opacity = 100
    private var lastExtraScanAtMs = 0L
    private var lastExtraScanOpacity = -1
    // 兼容设置子页中不走 CardItemDecoration 的独立大圆角白卡片（例如「更多设置」底部的「在查找其他设置吗？」推荐卡片）
    private val extraCardDrawables = WeakHashMap<Drawable, Int>()
    private val extraCardViews = WeakHashMap<View, Int>()
    private val observer = root.viewTreeObserver
    private val listener = ViewTreeObserver.OnPreDrawListener {
        applyOpacity()
        true
    }

    init {
        observer.addOnPreDrawListener(listener)
    }

    fun update(value: Int) {
        opacity = value
        applyOpacity()
    }

    private fun isLightMode(): Boolean =
        root.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES

    private fun findRecycler(): View? {
        if (devicePage) {
            val scope = root.findViewById<View>(scopeId)
            return scope?.findViewById(subRecyclerId)
        }
        // 兼容设置主页（scroll_headers）与各设置子页（recycler_view）
        return (if (homeRecyclerId != 0) root.findViewById<View>(homeRecyclerId) else null)
            ?: (if (subRecyclerId != 0) root.findViewById<View>(subRecyclerId) else null)
    }

    private fun applyOpacity() {
        val list = findRecycler()
        if (list !== recycler) {
            restore()
            recycler = list
            decorationCount = list?.let { runCatching { it.javaClass.getMethod("getItemDecorationCount") }.getOrNull() }
            decorationAt = list?.let { runCatching { it.javaClass.getMethod("getItemDecorationAt", Int::class.javaPrimitiveType) }.getOrNull() }
            backgroundField = null
        }
        val drawable = list?.let(::findCardBackground)
        if (drawable !== background) {
            restoreDecorationBackground()
            if (drawable != null) {
                background = drawable.mutate()
                originalAlpha = drawable.alpha
            }
        }
        // 白天模式下 MIUI 原生纯白卡片即使 55% 不透明度也会形成沉重大白块；
        // 对非「我的设备」的设置页按 0.28x 轻透收敛，保留温和分组感同时呈现类似深色模式的通透背景视觉。
        val effectiveOpacity = if (!devicePage && isLightMode() && opacity < 100) {
            (opacity * 0.28f).roundToInt().coerceIn(0, 100)
        } else {
            opacity
        }
        background?.let { surface ->
            val alpha = originalAlpha * effectiveOpacity / 100
            if (surface.alpha != alpha) {
                surface.alpha = alpha
                list?.invalidate()
            }
        }
        if (!devicePage) {
            val now = android.os.SystemClock.uptimeMillis()
            if (effectiveOpacity != lastExtraScanOpacity || now - lastExtraScanAtMs >= 250L) {
                lastExtraScanOpacity = effectiveOpacity
                lastExtraScanAtMs = now
                if (list is ViewGroup) {
                    applyExtraCardOpacities(list, list.width, effectiveOpacity)
                }
                if (root is ViewGroup && root !== list) {
                    applyExtraCardOpacities(root, (list?.width ?: root.width), effectiveOpacity, skipSubtree = list)
                }
            }
        }
    }

    private fun applyExtraCardOpacities(
        container: ViewGroup,
        refWidth: Int,
        effectiveOpacity: Int,
        skipSubtree: View? = null,
    ) {
        if (refWidth <= 0) return
        val minW = (refWidth * 0.65f).toInt()
        val minH = (36f * container.resources.displayMetrics.density).toInt()

        fun isSolidCardDrawable(d: Drawable): Boolean {
            if (d is RippleDrawable) return false
            if (d is GradientDrawable || d is ColorDrawable || d is NinePatchDrawable) return true
            val cn = d.javaClass.name
            if (cn.contains("Smooth", ignoreCase = true) ||
                cn.contains("RoundRect", ignoreCase = true) ||
                cn.contains("Card", ignoreCase = true) ||
                cn.contains("MaterialShape", ignoreCase = true) ||
                cn.contains("Recommend", ignoreCase = true)
            ) {
                return true
            }
            if (d is android.graphics.drawable.DrawableWrapper) {
                return d.drawable?.let(::isSolidCardDrawable) == true
            }
            if (d is android.graphics.drawable.LayerDrawable) {
                for (i in 0 until d.numberOfLayers) {
                    val layer = d.getDrawable(i) ?: continue
                    if (isSolidCardDrawable(layer)) return true
                }
                return false
            }
            if (d is android.graphics.drawable.StateListDrawable) {
                val cur = d.current
                return cur != null && cur !== d && isSolidCardDrawable(cur)
            }
            return false
        }

        fun visit(v: View, depth: Int) {
            if (depth > 6 || v.visibility == View.GONE || v === skipSubtree) return
            val cn = v.javaClass.name
            // 跳过顶栏与底部悬浮搜索，绝不误伤标题栏和搜索胶囊
            if (cn.contains("ActionBar", ignoreCase = true) || cn.contains("SettingsSearch", ignoreCase = true)) return
            val isFullRootLike = v === root || (v.width >= root.width && v.height >= (root.height * 0.92f).toInt())
            if (v !== container && !isFullRootLike && v is ViewGroup && v.width >= minW && v.height >= minH) {
                // 兼容 CardView（miuix.cardview / androidx.cardview）
                if (cn.contains("CardView", ignoreCase = true)) {
                    runCatching {
                        val getBg = v.javaClass.getMethod("getCardBackgroundColor")
                        val setBg = v.javaClass.getMethod("setCardBackgroundColor", Int::class.javaPrimitiveType)
                        val csl = getBg.invoke(v) as? ColorStateList
                        if (csl != null) {
                            val origColor = extraCardViews.getOrPut(v) { csl.defaultColor }
                            val origA = Color.alpha(origColor)
                            if (origA > 0) {
                                val targetA = origA * effectiveOpacity / 100
                                val targetColor = Color.argb(targetA, Color.red(origColor), Color.green(origColor), Color.blue(origColor))
                                if (csl.defaultColor != targetColor) {
                                    setBg.invoke(v, targetColor)
                                }
                            }
                        }
                    }
                }
                val bg = v.background
                if (bg != null && bg !== background && isSolidCardDrawable(bg)) {
                    val mutated = if (extraCardDrawables.containsKey(bg)) {
                        bg
                    } else {
                        val m = bg.mutate()
                        if (m !== bg) v.background = m
                        extraCardDrawables.putIfAbsent(m, m.alpha)
                        m
                    }
                    val origA = extraCardDrawables[mutated] ?: 255
                    val targetA = origA * effectiveOpacity / 100
                    if (mutated.alpha != targetA) {
                        mutated.alpha = targetA
                        v.invalidate()
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    visit(v.getChildAt(i), depth + 1)
                }
            }
        }
        visit(container, 0)
    }

    private fun findCardBackground(list: View): Drawable? = runCatching {
        val count = decorationCount?.invoke(list) as? Int ?: return null
        for (index in 0 until count) {
            val decoration = decorationAt?.invoke(list, index) ?: continue
            val clsName = decoration.javaClass.name
            val fieldName = when (clsName) {
                "miuix.recyclerview.card.CardItemDecoration" -> "mGroupDrawable"
                "miuix.preference.PreferenceFragment\$FrameDecoration" -> "mCardGroupBackground"
                else -> continue
            }
            val field = if (backgroundField?.declaringClass == decoration.javaClass) {
                backgroundField!!
            } else {
                decoration.javaClass.getDeclaredField(fieldName).apply {
                    isAccessible = true
                    backgroundField = this
                }
            }
            return field.get(decoration) as? Drawable
        }
        null
    }.getOrNull()

    private fun restoreDecorationBackground() {
        background?.let { surface ->
            if (surface.alpha != originalAlpha) {
                surface.alpha = originalAlpha
                recycler?.invalidate()
            }
        }
        background = null
    }

    private fun restore() {
        restoreDecorationBackground()
        extraCardDrawables.entries.toList().forEach { (d, origA) ->
            runCatching {
                if (d.alpha != origA) d.alpha = origA
            }
        }
        extraCardDrawables.clear()
        extraCardViews.entries.toList().forEach { (v, origColor) ->
            runCatching {
                v.javaClass.getMethod("setCardBackgroundColor", Int::class.javaPrimitiveType).invoke(v, origColor)
            }
        }
        extraCardViews.clear()
    }

    fun remove() {
        val activeObserver = if (observer.isAlive) observer else root.viewTreeObserver
        activeObserver.removeOnPreDrawListener(listener)
        restore()
    }
}
