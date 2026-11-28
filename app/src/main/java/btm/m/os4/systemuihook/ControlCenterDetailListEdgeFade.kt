// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 为控制中心二级展开详情面板（WLAN、蓝牙、移动数据等）中的滚动列表提供硬件加速渐进模糊 + 边缘羽化渐隐：
 * - 使用 13-tap 双环圆盘渐进高斯模糊 + 顶部/底部彻底归零的平滑 Alpha 渐隐，完全融化生硬的上下裁切线；
 * - 直接基于子 View 像素级越界量与 OnPreDrawListener 实时自愈守护，滚动/惯性回弹/异步加载全程紧贴不消失；
 * - 列表停在最顶或最底且无内容越界时，对应边缘自动恢复完全清晰，绝不误糊完整卡片。
 */
internal object ControlCenterDetailListEdgeFade {
    private const val FADE_HEIGHT_DP = 46f
    private const val DEAD_EDGE_DP = 5f
    private const val RAMP_DISTANCE_DP = 26f
    private const val MAX_BLUR_DP = 6.0f

    private const val EDGE_FADE_AGSL = """
uniform shader content;
uniform float topEdge;
uniform float bottomEdge;
uniform float fadePx;
uniform float deadEdgePx;
uniform float maxBlurPx;
uniform float topStrength;
uniform float bottomStrength;

half4 sampleBlur(float2 coord, float r) {
    if (r <= 0.25) return content.eval(coord);
    float r1 = r * 0.50;
    float d2 = r * 0.7071;
    half4 c = content.eval(coord) * 0.20;
    // 内环 4 点
    c += content.eval(coord + float2( 0.0, -r1)) * 0.09;
    c += content.eval(coord + float2( 0.0,  r1)) * 0.09;
    c += content.eval(coord + float2(-r1,  0.0)) * 0.08;
    c += content.eval(coord + float2( r1,  0.0)) * 0.08;
    // 外环 8 点
    c += content.eval(coord + float2( 0.0, -r))  * 0.07;
    c += content.eval(coord + float2( 0.0,  r))  * 0.07;
    c += content.eval(coord + float2(-r,   0.0)) * 0.05;
    c += content.eval(coord + float2( r,   0.0)) * 0.05;
    c += content.eval(coord + float2(-d2, -d2))  * 0.055;
    c += content.eval(coord + float2( d2, -d2))  * 0.055;
    c += content.eval(coord + float2(-d2,  d2))  * 0.055;
    c += content.eval(coord + float2( d2,  d2))  * 0.055;
    return c;
}

half4 main(float2 coord) {
    float span = max(fadePx - deadEdgePx, 1.0);
    float topT = clamp(((coord.y - topEdge) - deadEdgePx) / span, 0.0, 1.0);
    float bottomT = clamp(((bottomEdge - coord.y) - deadEdgePx) / span, 0.0, 1.0);

    // 三次平滑曲线，在真实上下裁切线（含 padding）最后 deadEdgePx 内彻底归零，消除硬裁切线
    float topCurve = topT * topT * (3.0 - 2.0 * topT);
    float bottomCurve = bottomT * bottomT * (3.0 - 2.0 * bottomT);

    float topAlpha = mix(1.0, topCurve, topStrength);
    float bottomAlpha = mix(1.0, bottomCurve, bottomStrength);
    float alpha = topAlpha * bottomAlpha;

    if (alpha >= 0.998) return content.eval(coord);
    if (alpha <= 0.002) return half4(0.0);

    float blurFactor = pow(1.0 - alpha, 1.15);
    half4 blurred = sampleBlur(coord, blurFactor * maxBlurPx);
    return blurred * half(alpha);
}
"""

    private class Binding(
        val scrollView: View,
        val targetView: View,
        val preDrawListener: ViewTreeObserver.OnPreDrawListener,
        val attachListener: View.OnAttachStateChangeListener,
        var shader: RuntimeShader? = null,
        var lastEffect: RenderEffect? = null,
        var lastTopEdge: Float = -1f,
        var lastBottomEdge: Float = -1f,
        var lastTop: Float = -1f,
        var lastBottom: Float = -1f,
        var attachedToVto: Boolean = false,
        val origFadingEnabled: Boolean = scrollView.isVerticalFadingEdgeEnabled,
        val origFadingLength: Int = scrollView.verticalFadingEdgeLength,
    )

    private val bindings = WeakHashMap<View, Binding>()
    private val touchedRoots = WeakHashMap<View, Boolean>()
    private val observedContentHosts = WeakHashMap<ViewGroup, Boolean>()
    @Volatile private var lastEnabledState = false

    fun hasTouched(root: View): Boolean = synchronized(touchedRoots) { touchedRoots.containsKey(root) }

    fun applyToPanel(root: View, enabled: Boolean) {
        lastEnabledState = enabled
        if (enabled) {
            synchronized(touchedRoots) { touchedRoots[root] = true }
        } else if (!hasTouched(root)) {
            return
        }
        visit(root, enabled, 0)
        if (!enabled) {
            synchronized(touchedRoots) { touchedRoots.remove(root) }
        }
    }

    private fun visit(v: View, enabled: Boolean, depth: Int) {
        if (depth > 10 || v.visibility == View.GONE) return
        if (isDetailScrollableList(v)) {
            if (enabled) attach(v) else detach(v)
            return
        }
        if (v is ViewGroup) {
            // 监听详情页内容容器（如 DetailPanelBinding.content / QSDetailContent）动态挂载，切换 WLAN/蓝牙时新列表秒挂渐进模糊
            if (enabled && (v.javaClass.name.contains("QSDetailContent", ignoreCase = true) ||
                    v.id != View.NO_ID && runCatching { v.resources.getResourceEntryName(v.id) == "content" }.getOrDefault(false))
            ) {
                val shouldObserve = synchronized(observedContentHosts) {
                    if (observedContentHosts.containsKey(v)) false else {
                        observedContentHosts[v] = true
                        true
                    }
                }
                if (shouldObserve) {
                    v.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                        override fun onChildViewAdded(parent: View?, child: View?) {
                            child?.post {
                                if (child.isAttachedToWindow) {
                                    visit(child, lastEnabledState, depth + 1)
                                }
                            }
                        }

                        override fun onChildViewRemoved(parent: View?, child: View?) = Unit
                    })
                }
            }
            for (i in 0 until v.childCount) {
                visit(v.getChildAt(i), enabled, depth + 1)
            }
        }
    }

    private fun isDetailScrollableList(v: View): Boolean {
        val cls = v.javaClass.name
        if (cls.contains("Volume", ignoreCase = true) || cls.contains("Slider", ignoreCase = true)) return false
        return cls.contains("RecyclerView", ignoreCase = true) ||
            v is android.widget.AbsListView ||
            v is android.widget.ScrollView ||
            cls.contains("NestedScrollView", ignoreCase = true)
    }

    /** 若列表被 SpringBackLayout 包裹，将模糊羽化直接施加在 SpringBackLayout 视口层上，回弹越界也不会漏出硬边。 */
    private fun resolveViewportTarget(scrollView: View): View {
        val parent = scrollView.parent as? View ?: return scrollView
        return if (parent.javaClass.name.contains("SpringBackLayout", ignoreCase = true)) parent else scrollView
    }

    private fun attach(scrollView: View) {
        val existing = synchronized(bindings) { bindings[scrollView] }
        if (existing != null) {
            ensureVtoRegistered(existing)
            updateEffect(existing, forceReapply = true)
            return
        }
        val targetView = resolveViewportTarget(scrollView)
        lateinit var binding: Binding
        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            updateEffect(binding, forceReapply = false)
            true
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                binding.attachedToVto = false
                ensureVtoRegistered(binding)
                updateEffect(binding, forceReapply = true)
            }

            override fun onViewDetachedFromWindow(v: View) {
                removeVtoListener(binding)
            }
        }
        binding = Binding(scrollView, targetView, preDrawListener, attachListener)
        synchronized(bindings) { bindings[scrollView] = binding }
        targetView.addOnAttachStateChangeListener(attachListener)
        if (targetView.isAttachedToWindow) {
            ensureVtoRegistered(binding)
        }
        updateEffect(binding, forceReapply = true)
    }

    private fun ensureVtoRegistered(binding: Binding) {
        if (binding.attachedToVto) return
        val vto = binding.targetView.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(binding.preDrawListener)
            binding.attachedToVto = true
        }
    }

    private fun removeVtoListener(binding: Binding) {
        if (!binding.attachedToVto) return
        val vto = binding.targetView.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(binding.preDrawListener)
        }
        binding.attachedToVto = false
    }

    private fun detach(scrollView: View) {
        val binding = synchronized(bindings) { bindings.remove(scrollView) } ?: return
        removeVtoListener(binding)
        binding.targetView.removeOnAttachStateChangeListener(binding.attachListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { binding.targetView.setRenderEffect(null) }
        } else {
            scrollView.isVerticalFadingEdgeEnabled = binding.origFadingEnabled
            scrollView.setFadingEdgeLength(binding.origFadingLength)
        }
    }

    /** 基于真实子 View 越界像素 + canScrollVertically + 回弹偏移精确计算上下渐隐强度，彻底免疫 miuix RecyclerView 估算偏差。 */
    private fun computeStrengths(binding: Binding, rampPx: Float): Pair<Float, Float> {
        val list = binding.scrollView
        val target = binding.targetView
        val canUp = list.canScrollVertically(-1)
        val canDown = list.canScrollVertically(1)

        // 若 SpringBackLayout 正在阻尼越界拖动（scrollY != 0），直接计入越界量
        val springY = if (target !== list) target.scrollY.toFloat() else 0f

        var overflowTop = if (springY > 0f) springY else 0f
        var overflowBottom = if (springY < 0f) -springY else 0f

        if (list is ViewGroup && list.childCount > 0) {
            var minTop = Int.MAX_VALUE
            var maxBottom = Int.MIN_VALUE
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                if (child.visibility == View.GONE) continue
                val t = child.top + child.translationY.roundToInt()
                val b = child.bottom + child.translationY.roundToInt()
                if (t < minTop) minTop = t
                if (b > maxBottom) maxBottom = b
            }
            if (minTop != Int.MAX_VALUE) {
                val clipTop = if (list.clipToPadding) list.paddingTop else 0
                if (minTop < clipTop) {
                    overflowTop = maxOf(overflowTop, (clipTop - minTop).toFloat())
                }
            }
            if (maxBottom != Int.MIN_VALUE) {
                val clipBottom = if (list.clipToPadding) list.height - list.paddingBottom else list.height
                if (maxBottom > clipBottom) {
                    overflowBottom = maxOf(overflowBottom, (maxBottom - clipBottom).toFloat())
                }
            }
        }

        val topS = when {
            overflowTop > 0.5f -> (overflowTop / rampPx).coerceIn(0.25f, 1f)
            canUp -> 1f
            else -> 0f
        }
        val bottomS = when {
            overflowBottom > 0.5f -> (overflowBottom / rampPx).coerceIn(0.25f, 1f)
            canDown -> 1f
            else -> 0f
        }
        return topS to bottomS
    }

    private fun updateEffect(binding: Binding, forceReapply: Boolean) {
        val target = binding.targetView
        val list = binding.scrollView
        val h = target.height.toFloat()
        if (h <= 2f) return
        // 精确计算真实上下裁切边界（兼容 RecyclerView / SpringBackLayout 自身的 paddingTop / paddingBottom）
        val listOffsetY = if (target !== list) list.top.toFloat() else 0f
        val clipTop = listOffsetY + if (list is ViewGroup && list.clipToPadding) list.paddingTop.toFloat() else 0f
        val clipBottom = (listOffsetY + list.height.toFloat() -
            if (list is ViewGroup && list.clipToPadding) list.paddingBottom.toFloat() else 0f)
            .coerceIn(clipTop + 2f, h)
        val visibleSpan = (clipBottom - clipTop).coerceAtLeast(2f)

        val density = target.resources.displayMetrics.density
        val fadePx = (FADE_HEIGHT_DP * density).coerceAtMost(visibleSpan * 0.30f)
        val deadEdgePx = (DEAD_EDGE_DP * density).coerceAtMost(fadePx * 0.22f)
        val rampPx = (RAMP_DISTANCE_DP * density).coerceAtLeast(1f)
        val maxBlurPx = (MAX_BLUR_DP * density).coerceIn(4f, 24f)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (!list.isVerticalFadingEdgeEnabled) {
                list.isVerticalFadingEdgeEnabled = true
                list.setFadingEdgeLength(fadePx.roundToInt())
            }
            return
        }

        val (topS, bottomS) = computeStrengths(binding, rampPx)
        val needActive = topS > 0.005f || bottomS > 0.005f
        val unchanged = !forceReapply &&
            abs(binding.lastTopEdge - clipTop) < 0.5f &&
            abs(binding.lastBottomEdge - clipBottom) < 0.5f &&
            abs(binding.lastTop - topS) < 0.015f &&
            abs(binding.lastBottom - bottomS) < 0.015f

        if (unchanged) {
            // 若系统动画/重绘意外清除了 RenderEffect，立即原地自愈重挂，绝不消失
            if (needActive && binding.lastEffect != null) {
                runCatching { target.setRenderEffect(binding.lastEffect) }
            }
            return
        }

        binding.lastTopEdge = clipTop
        binding.lastBottomEdge = clipBottom
        binding.lastTop = topS
        binding.lastBottom = bottomS

        if (!needActive) {
            binding.lastEffect = null
            runCatching { target.setRenderEffect(null) }
            return
        }
        runCatching {
            val shader = binding.shader ?: RuntimeShader(EDGE_FADE_AGSL).also { binding.shader = it }
            shader.setFloatUniform("topEdge", clipTop)
            shader.setFloatUniform("bottomEdge", clipBottom)
            shader.setFloatUniform("fadePx", fadePx)
            shader.setFloatUniform("deadEdgePx", deadEdgePx)
            shader.setFloatUniform("maxBlurPx", maxBlurPx)
            shader.setFloatUniform("topStrength", topS)
            shader.setFloatUniform("bottomStrength", bottomS)
            val effect = RenderEffect.createRuntimeShaderEffect(shader, "content")
            binding.lastEffect = effect
            target.setRenderEffect(effect)
        }
    }
}
