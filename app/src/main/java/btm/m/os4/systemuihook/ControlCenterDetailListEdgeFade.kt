// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.reflect.Method
import java.util.Optional
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 为控制中心二级展开详情面板（WLAN、蓝牙、移动数据等）中的滚动列表提供顶部与底部边缘虚化渐隐，
 * 用硬件加速 AGSL 柔和虚化 + Alpha 羽化替代生硬的边界裁切；在最顶/最底静止时自动退回清晰，绝不误糊完整卡片。
 */
internal object ControlCenterDetailListEdgeFade {
    private const val FADE_HEIGHT_DP = 36f
    private const val RAMP_DISTANCE_DP = 24f

    private const val EDGE_FADE_AGSL = """
uniform shader content;
uniform float height;
uniform float fadePx;
uniform float topStrength;
uniform float bottomStrength;

half4 sampleSoft(float2 coord, float blurAmt) {
    if (blurAmt <= 0.05) return content.eval(coord);
    half4 c = content.eval(coord) * 0.36;
    c += content.eval(coord + float2(0.0, -blurAmt)) * 0.20;
    c += content.eval(coord + float2(0.0,  blurAmt)) * 0.20;
    c += content.eval(coord + float2(-blurAmt * 0.7, 0.0)) * 0.12;
    c += content.eval(coord + float2( blurAmt * 0.7, 0.0)) * 0.12;
    return c;
}

half4 main(float2 coord) {
    float f = max(fadePx, 1.0);
    float topT = clamp(coord.y / f, 0.0, 1.0);
    float bottomT = clamp((height - coord.y) / f, 0.0, 1.0);
    float topAlpha = mix(1.0, smoothstep(0.0, 1.0, topT), topStrength);
    float bottomAlpha = mix(1.0, smoothstep(0.0, 1.0, bottomT), bottomStrength);
    float alpha = topAlpha * bottomAlpha;
    if (alpha >= 0.999) return content.eval(coord);
    float blurAmt = (1.0 - alpha) * 4.5;
    return sampleSoft(coord, blurAmt) * half(alpha);
}
"""

    private class Binding(
        val view: View,
        val scrollListener: ViewTreeObserver.OnScrollChangedListener,
        val layoutListener: View.OnLayoutChangeListener,
        val attachListener: View.OnAttachStateChangeListener,
        var shader: RuntimeShader? = null,
        var lastHeight: Float = -1f,
        var lastTop: Float = -1f,
        var lastBottom: Float = -1f,
        val origFadingEnabled: Boolean = view.isVerticalFadingEdgeEnabled,
        val origFadingLength: Int = view.verticalFadingEdgeLength,
    )

    private val bindings = WeakHashMap<View, Binding>()
    private val touchedRoots = WeakHashMap<View, Boolean>()
    private val scrollMetricMethods = ConcurrentHashMap<Class<*>, Triple<Optional<Method>, Optional<Method>, Optional<Method>>>()

    fun hasTouched(root: View): Boolean = synchronized(touchedRoots) { touchedRoots.containsKey(root) }

    fun applyToPanel(root: View, enabled: Boolean) {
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

    private fun attach(view: View) {
        val existing = synchronized(bindings) { bindings[view] }
        if (existing != null) {
            updateEffect(existing)
            return
        }
        lateinit var binding: Binding
        val scrollListener = ViewTreeObserver.OnScrollChangedListener { updateEffect(binding) }
        val layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            // 列表异步填充新项（如 WLAN 扫描结果）时自身高度可能不变但 scrollRange 变化，
            // updateEffect 内部带 (height, topS, bottomS) 幂等去重，开销接近于 0。
            v.post { updateEffect(binding) }
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                runCatching { v.viewTreeObserver.addOnScrollChangedListener(scrollListener) }
                v.post { updateEffect(binding) }
            }

            override fun onViewDetachedFromWindow(v: View) {
                runCatching { v.viewTreeObserver.removeOnScrollChangedListener(scrollListener) }
            }
        }
        binding = Binding(view, scrollListener, layoutListener, attachListener)
        synchronized(bindings) { bindings[view] = binding }
        view.addOnLayoutChangeListener(layoutListener)
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) {
            runCatching { view.viewTreeObserver.addOnScrollChangedListener(scrollListener) }
        }
        updateEffect(binding)
        view.post { updateEffect(binding) }
        view.postDelayed({ if (view.isAttachedToWindow) updateEffect(binding) }, 180L)
        view.postDelayed({ if (view.isAttachedToWindow) updateEffect(binding) }, 450L)
    }

    private fun detach(view: View) {
        val binding = synchronized(bindings) { bindings.remove(view) } ?: return
        runCatching { view.viewTreeObserver.removeOnScrollChangedListener(binding.scrollListener) }
        view.removeOnLayoutChangeListener(binding.layoutListener)
        view.removeOnAttachStateChangeListener(binding.attachListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { view.setRenderEffect(null) }
        } else {
            view.isVerticalFadingEdgeEnabled = binding.origFadingEnabled
            view.setFadingEdgeLength(binding.origFadingLength)
        }
    }

    private fun computeStrengths(view: View, rampPx: Float): Pair<Float, Float> {
        val metrics = scrollMetricMethods.computeIfAbsent(view.javaClass) { cls ->
            fun findMethod(name: String): Optional<Method> {
                var c: Class<*>? = cls
                while (c != null) {
                    val m = runCatching { c.getDeclaredMethod(name) }.getOrNull()
                    if (m != null) {
                        m.isAccessible = true
                        return Optional.of(m)
                    }
                    c = c.superclass
                }
                return Optional.empty()
            }
            Triple(
                findMethod("computeVerticalScrollOffset"),
                findMethod("computeVerticalScrollExtent"),
                findMethod("computeVerticalScrollRange"),
            )
        }
        val offset = metrics.first.orElse(null)?.let { runCatching { (it.invoke(view) as? Number)?.toFloat() }.getOrNull() }
        val extent = metrics.second.orElse(null)?.let { runCatching { (it.invoke(view) as? Number)?.toFloat() }.getOrNull() }
        val range = metrics.third.orElse(null)?.let { runCatching { (it.invoke(view) as? Number)?.toFloat() }.getOrNull() }
        if (offset != null && extent != null && range != null && range > 0f && extent > 0f) {
            val maxScroll = (range - extent).coerceAtLeast(0f)
            if (maxScroll <= 1f) return 0f to 0f
            val topS = if (view.canScrollVertically(-1)) (offset / rampPx).coerceIn(0.15f, 1f) else 0f
            val remainBottom = (maxScroll - offset).coerceAtLeast(0f)
            val bottomS = if (view.canScrollVertically(1)) (remainBottom / rampPx).coerceIn(0.15f, 1f) else 0f
            return topS to bottomS
        }
        val topS = if (view.canScrollVertically(-1)) 1f else 0f
        val bottomS = if (view.canScrollVertically(1)) 1f else 0f
        return topS to bottomS
    }

    private fun updateEffect(binding: Binding) {
        val view = binding.view
        val h = view.height.toFloat()
        if (h <= 2f) return
        val density = view.resources.displayMetrics.density
        val fadePx = (FADE_HEIGHT_DP * density).coerceAtMost(h * 0.28f)
        val rampPx = (RAMP_DISTANCE_DP * density).coerceAtLeast(1f)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (!view.isVerticalFadingEdgeEnabled) {
                view.isVerticalFadingEdgeEnabled = true
                view.setFadingEdgeLength(fadePx.roundToInt())
            }
            return
        }

        val (topS, bottomS) = computeStrengths(view, rampPx)
        if (abs(binding.lastHeight - h) < 0.5f &&
            abs(binding.lastTop - topS) < 0.015f &&
            abs(binding.lastBottom - bottomS) < 0.015f
        ) {
            return
        }
        binding.lastHeight = h
        binding.lastTop = topS
        binding.lastBottom = bottomS

        if (topS <= 0.005f && bottomS <= 0.005f) {
            runCatching { view.setRenderEffect(null) }
            return
        }
        runCatching {
            val shader = binding.shader ?: RuntimeShader(EDGE_FADE_AGSL).also { binding.shader = it }
            shader.setFloatUniform("height", h)
            shader.setFloatUniform("fadePx", fadePx)
            shader.setFloatUniform("topStrength", topS)
            shader.setFloatUniform("bottomStrength", bottomS)
            view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
        }
    }
}
