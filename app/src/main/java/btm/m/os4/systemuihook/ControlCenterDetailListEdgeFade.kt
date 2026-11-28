// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 为控制中心二级展开详情面板（WLAN、蓝牙、热点等）提供与「系统设置顶栏」完全同款的小米原生硬件渐进模糊：
 * 1. 移除/消除顶栏与列表、底栏与列表之间的原生硬裁切边界与分割线；
 * 2. 通过扩展 `content (FrameLayout)` 上下负边距并同步为列表补充 `paddingTop / paddingBottom`（`clipToPadding = false`），
 *    让列表卡片向上平滑滑入标题栏（`detail_header`）背面、向下平滑滑入「更多设置」（`more_button`）背面，
 *    同时保持初始打开及滚到底时首尾卡片位置一像素不偏；
 * 3. 在 `content` 顶层叠加两块不拦截触摸的原生硬件梯度模糊遮罩（调用小米原生 `setMiBackgroundBlurMode(1)` +
 *    `setMiViewBlurMode(1)` + `setMiBackgroundBlurType(2)` + `setBackgroundGradientBlurParams(..., 1)`），
 *    并将 `detail_header` 与 `more_button` 抬升至 `translationZ = +4f` 保持锐利清晰；
 * 4. 跟随列表真实越界滚动量平滑控制上下梯度模糊层的 `alpha`（停在顶/底无内容穿透时完全透明无多余模糊）。
 */
internal object ControlCenterDetailListEdgeFade {
    private const val BLUR_RADIUS_DP = 10f
    private const val BLUR_HEIGHT_FACTOR = 1.16f
    private const val RAMP_DISTANCE_DP = 24f
    private const val OVERLAY_TAG_TOP = "hc_detail_top_grad_blur"
    private const val OVERLAY_TAG_BOTTOM = "hc_detail_bottom_grad_blur"

    private val setBlurType: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurType", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val setBlurMode: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val setViewBlurMode: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiViewBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val setGradientBlurParams: Method? by lazy {
        runCatching {
            View::class.java.getMethod(
                "setBackgroundGradientBlurParams",
                FloatArray::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    private fun isNativeGradientBlurAvailable(): Boolean =
        setBlurType != null && setBlurMode != null && setViewBlurMode != null && setGradientBlurParams != null

    private class BlurLayerState(
        val view: View,
        var lastRadius: Float = -1f,
        var lastHeight: Int = -1,
        var lastAlpha: Float = -1f,
        var failed: Boolean = false,
    )

    private class DividerBackup(
        val view: View,
        val origAlpha: Float,
    )

    private class PanelBinding(
        val panelRoot: ViewGroup,
        val scaleContent: ViewGroup,
        val detailHeader: View,
        val contentHost: FrameLayout,
        val moreButton: View?,
        val topBlur: BlurLayerState,
        val bottomBlur: BlurLayerState,
        val preDrawListener: ViewTreeObserver.OnPreDrawListener,
        val attachListener: View.OnAttachStateChangeListener,
        // 原始布局参数备份（用于关闭开关时无损还原）
        val origScaleClipChildren: Boolean,
        val origScaleClipPadding: Boolean,
        val origScaleShowDividers: Int,
        val origScaleDividerDrawable: Drawable?,
        val origContentTopMargin: Int,
        val origContentBottomMargin: Int,
        val origContentClipChildren: Boolean,
        val origContentClipPadding: Boolean,
        val origHeaderZ: Float,
        val origMoreZ: Float,
        // 当前生效的穿透高度
        var appliedTopOverlap: Int = 0,
        var appliedBottomOverlap: Int = 0,
        // 当前绑定的内容列表及其原始 padding 备份
        var currentDetailContent: ViewGroup? = null,
        var origDetailContentPaddingBottom: Int = 0,
        var origDetailContentClipPadding: Boolean = true,
        var origDetailContentClipChildren: Boolean = true,
        var currentScrollView: View? = null,
        var origScrollPaddingLeft: Int = 0,
        var origScrollPaddingTop: Int = 0,
        var origScrollPaddingRight: Int = 0,
        var origScrollPaddingBottom: Int = 0,
        var origScrollClipPadding: Boolean = true,
        var origScrollClipChildren: Boolean = true,
        var origScrollBarStyle: Int = View.SCROLLBARS_INSIDE_OVERLAY,
        val hiddenDividers: MutableList<DividerBackup> = mutableListOf(),
        var attachedToVto: Boolean = false,
    )

    private val bindings = WeakHashMap<ViewGroup, PanelBinding>()
    private val touchedRoots = WeakHashMap<View, Boolean>()
    @Volatile private var lastEnabledState = false

    fun hasTouched(root: View): Boolean = synchronized(touchedRoots) { touchedRoots.containsKey(root) }

    fun applyToPanel(root: View, enabled: Boolean) {
        lastEnabledState = enabled
        if (!isNativeGradientBlurAvailable()) return
        if (enabled) {
            synchronized(touchedRoots) { touchedRoots[root] = true }
        } else if (!hasTouched(root)) {
            return
        }
        val rootGroup = root as? ViewGroup ?: return
        val resolved = resolveDetailPanelParts(rootGroup)
        if (resolved == null) {
            if (!enabled) {
                synchronized(touchedRoots) { touchedRoots.remove(root) }
            }
            return
        }
        if (enabled) {
            attach(rootGroup, resolved)
        } else {
            detach(resolved.contentHost)
            synchronized(touchedRoots) { touchedRoots.remove(root) }
        }
    }

    private data class DetailPanelParts(
        val scaleContent: ViewGroup,
        val detailHeader: View,
        val contentHost: FrameLayout,
        val moreButton: View?,
    )

    /** 精确识别控制中心二级详情面板（DetailPanelBinding: scale_content -> detail_header / content / more_button），绝不误伤音量或媒体面板。 */
    private fun resolveDetailPanelParts(root: ViewGroup): DetailPanelParts? {
        val contentHost = findViewByResName(root, "content", 0) as? FrameLayout ?: return null
        val scaleContent = contentHost.parent as? ViewGroup ?: return null
        val detailHeader = findChildByResName(scaleContent, "detail_header") ?: return null
        val moreButton = findChildByResName(scaleContent, "more_button")
            ?: (0 until scaleContent.childCount)
                .map { scaleContent.getChildAt(it) }
                .firstOrNull { it.javaClass.name.contains("DetailPanelMoreButton", ignoreCase = true) }
        // 排除音量 / 滑块类面板
        val rootCls = root.javaClass.name
        if (rootCls.contains("Volume", ignoreCase = true) || rootCls.contains("Media", ignoreCase = true)) {
            return null
        }
        return DetailPanelParts(scaleContent, detailHeader, contentHost, moreButton)
    }

    private fun resEntryName(v: View): String? {
        if (v.id == View.NO_ID) return null
        return runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
    }

    private fun findChildByResName(parent: ViewGroup, targetName: String): View? {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (resEntryName(child) == targetName) return child
        }
        return null
    }

    private fun findViewByResName(v: View, targetName: String, depth: Int): View? {
        if (depth > 6) return null
        if (resEntryName(v) == targetName) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findViewByResName(v.getChildAt(i), targetName, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun isDetailScrollableList(v: View): Boolean {
        val cls = v.javaClass.name
        if (cls.contains("Volume", ignoreCase = true) || cls.contains("Slider", ignoreCase = true)) return false
        return cls.contains("RecyclerView", ignoreCase = true) ||
            v is android.widget.AbsListView ||
            v is android.widget.ScrollView ||
            cls.contains("NestedScrollView", ignoreCase = true)
    }

    private fun findFirstScrollableList(v: View, depth: Int): View? {
        if (depth > 8 || v.visibility == View.GONE) return null
        if (v.tag == OVERLAY_TAG_TOP || v.tag == OVERLAY_TAG_BOTTOM) return null
        if (isDetailScrollableList(v)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findFirstScrollableList(v.getChildAt(i), depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun createBlurOverlayView(contentHost: FrameLayout, tag: String, gravity: Int): View {
        val existing = (0 until contentHost.childCount)
            .map { contentHost.getChildAt(it) }
            .firstOrNull { it.tag == tag }
        if (existing != null) return existing
        return View(contentHost.context).apply {
            this.tag = tag
            isClickable = false
            isFocusable = false
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.INVISIBLE
            alpha = 0f
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1,
                gravity,
            )
            contentHost.addView(this, lp)
        }
    }

    private fun attach(panelRoot: ViewGroup, parts: DetailPanelParts) {
        val existing = synchronized(bindings) { bindings[parts.contentHost] }
        if (existing != null) {
            ensureVtoRegistered(existing)
            syncScrollTarget(existing)
            updatePanelLayoutAndBlur(existing, forceReapply = true)
            return
        }

        val scaleContent = parts.scaleContent
        val contentHost = parts.contentHost
        val detailHeader = parts.detailHeader
        val moreButton = parts.moreButton
        val contentLp = contentHost.layoutParams as? ViewGroup.MarginLayoutParams ?: return

        val topView = createBlurOverlayView(contentHost, OVERLAY_TAG_TOP, Gravity.TOP)
        val bottomView = createBlurOverlayView(contentHost, OVERLAY_TAG_BOTTOM, Gravity.BOTTOM)

        val linearScale = scaleContent as? LinearLayout
        lateinit var binding: PanelBinding
        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            if (lastEnabledState) {
                syncScrollTarget(binding)
                updatePanelLayoutAndBlur(binding, forceReapply = false)
            }
            true
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                binding.attachedToVto = false
                ensureVtoRegistered(binding)
                syncScrollTarget(binding)
                updatePanelLayoutAndBlur(binding, forceReapply = true)
            }

            override fun onViewDetachedFromWindow(v: View) {
                removeVtoListener(binding)
            }
        }

        binding = PanelBinding(
            panelRoot = panelRoot,
            scaleContent = scaleContent,
            detailHeader = detailHeader,
            contentHost = contentHost,
            moreButton = moreButton,
            topBlur = BlurLayerState(topView),
            bottomBlur = BlurLayerState(bottomView),
            preDrawListener = preDrawListener,
            attachListener = attachListener,
            origScaleClipChildren = scaleContent.clipChildren,
            origScaleClipPadding = scaleContent.clipToPadding,
            origScaleShowDividers = linearScale?.showDividers ?: LinearLayout.SHOW_DIVIDER_NONE,
            origScaleDividerDrawable = linearScale?.dividerDrawable,
            origContentTopMargin = contentLp.topMargin,
            origContentBottomMargin = contentLp.bottomMargin,
            origContentClipChildren = contentHost.clipChildren,
            origContentClipPadding = contentHost.clipToPadding,
            origHeaderZ = detailHeader.translationZ,
            origMoreZ = moreButton?.translationZ ?: 0f,
        )
        synchronized(bindings) { bindings[contentHost] = binding }

        // 移除 scaleContent 上可能存在的原生分割线与硬边界
        linearScale?.showDividers = LinearLayout.SHOW_DIVIDER_NONE
        hideThinDividerViews(scaleContent, binding)
        scaleContent.clipChildren = false
        scaleContent.clipToPadding = false
        contentHost.clipChildren = true
        contentHost.clipToPadding = false
        detailHeader.translationZ = binding.origHeaderZ + 4f
        moreButton?.translationZ = binding.origMoreZ + 4f

        // 监听 contentHost 切换不同详情页（WLAN <-> 蓝牙 <-> 热点）时自动重新绑定新列表并保持模糊层置顶
        contentHost.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                if (child == null || child.tag == OVERLAY_TAG_TOP || child.tag == OVERLAY_TAG_BOTTOM) return
                child.post {
                    if (lastEnabledState && contentHost.isAttachedToWindow) {
                        syncScrollTarget(binding)
                        updatePanelLayoutAndBlur(binding, forceReapply = true)
                    }
                }
            }

            override fun onChildViewRemoved(parent: View?, child: View?) = Unit
        })

        contentHost.addOnAttachStateChangeListener(attachListener)
        if (contentHost.isAttachedToWindow) {
            ensureVtoRegistered(binding)
        }
        syncScrollTarget(binding)
        updatePanelLayoutAndBlur(binding, forceReapply = true)
    }

    /** 隐藏详情容器内纯色薄横线分割 View（如顶底 divider_line），保留所有实际内容与卡片。 */
    private fun hideThinDividerViews(container: ViewGroup, binding: PanelBinding) {
        val maxDividerPx = (3f * container.resources.displayMetrics.density).roundToInt().coerceAtLeast(3)
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child === binding.detailHeader || child === binding.contentHost || child === binding.moreButton) continue
            if (child is ViewGroup) continue
            val name = resEntryName(child)?.lowercase().orEmpty()
            val isNamedDivider = name.contains("divider") || name.contains("line")
            val isThinBar = child.layoutParams != null &&
                child.layoutParams.height in 1..maxDividerPx &&
                child.background != null
            if (isNamedDivider || isThinBar) {
                if (binding.hiddenDividers.none { it.view === child }) {
                    binding.hiddenDividers.add(DividerBackup(child, child.alpha))
                }
                if (child.alpha != 0f) child.alpha = 0f
            }
        }
    }

    private fun restoreCurrentScrollTarget(binding: PanelBinding) {
        binding.currentDetailContent?.let { dc ->
            dc.setPadding(dc.paddingLeft, dc.paddingTop, dc.paddingRight, binding.origDetailContentPaddingBottom)
            dc.clipToPadding = binding.origDetailContentClipPadding
            dc.clipChildren = binding.origDetailContentClipChildren
        }
        binding.currentScrollView?.let { sv ->
            sv.setPadding(
                binding.origScrollPaddingLeft,
                binding.origScrollPaddingTop,
                binding.origScrollPaddingRight,
                binding.origScrollPaddingBottom,
            )
            if (sv is ViewGroup) {
                sv.clipToPadding = binding.origScrollClipPadding
                sv.clipChildren = binding.origScrollClipChildren
            }
            sv.scrollBarStyle = binding.origScrollBarStyle
        }
        binding.currentDetailContent = null
        binding.currentScrollView = null
    }

    /** 检测 contentHost 内最新加载的 QSDetailContent 与可滚动列表，切换详情页时自动换绑。 */
    private fun syncScrollTarget(binding: PanelBinding) {
        val host = binding.contentHost
        // 确保两层原生渐变模糊始终位于 contentHost 最顶层（高于列表、低于高 translationZ 的 header/moreButton）
        val count = host.childCount
        if (count >= 2) {
            if (host.getChildAt(count - 2) !== binding.topBlur.view) binding.topBlur.view.bringToFront()
            if (host.getChildAt(count - 1) !== binding.bottomBlur.view) binding.bottomBlur.view.bringToFront()
        }

        val activeScroll = findFirstScrollableList(host, 0)
        if (activeScroll === binding.currentScrollView) return

        // 切到了新页面或当前页没有滚动列表：先还原旧列表
        restoreCurrentScrollTarget(binding)
        if (activeScroll == null) return

        // 寻找位于 contentHost 内的 QSDetailContent 容器（其自带 paddingBottom 需要移交到列表 paddingBottom）
        var dc: ViewGroup? = null
        var cursor: View? = activeScroll.parent as? View
        while (cursor != null && cursor !== host) {
            if (cursor is ViewGroup && cursor.javaClass.name.contains("QSDetailContent", ignoreCase = true)) {
                dc = cursor
                break
            }
            cursor = cursor.parent as? View
        }

        binding.currentDetailContent = dc
        if (dc != null) {
            binding.origDetailContentPaddingBottom = dc.paddingBottom
            binding.origDetailContentClipPadding = dc.clipToPadding
            binding.origDetailContentClipChildren = dc.clipChildren
        } else {
            binding.origDetailContentPaddingBottom = 0
        }

        binding.currentScrollView = activeScroll
        binding.origScrollPaddingLeft = activeScroll.paddingLeft
        binding.origScrollPaddingTop = activeScroll.paddingTop
        binding.origScrollPaddingRight = activeScroll.paddingRight
        binding.origScrollPaddingBottom = activeScroll.paddingBottom
        if (activeScroll is ViewGroup) {
            binding.origScrollClipPadding = activeScroll.clipToPadding
            binding.origScrollClipChildren = activeScroll.clipChildren
        }
        binding.origScrollBarStyle = activeScroll.scrollBarStyle
        // 重置已应用的重叠值，迫使下一次 updatePanelLayoutAndBlur 重新为新列表写入 padding
        binding.appliedTopOverlap = -1
        binding.appliedBottomOverlap = -1
    }

    private fun updatePanelLayoutAndBlur(binding: PanelBinding, forceReapply: Boolean) {
        val scrollView = binding.currentScrollView
        if (scrollView == null || !scrollView.isAttachedToWindow) {
            // 当前详情页没有列表（例如单开关页），恢复 content 原始边距并隐藏模糊层
            resetContentMargins(binding)
            hideBlurLayer(binding.topBlur)
            hideBlurLayer(binding.bottomBlur)
            return
        }

        val header = binding.detailHeader
        val headerLp = header.layoutParams as? ViewGroup.MarginLayoutParams
        val topOverlap = if (header.visibility == View.VISIBLE && header.height > 0) {
            header.height + (headerLp?.topMargin ?: 0) + (headerLp?.bottomMargin ?: 0)
        } else {
            0
        }

        val more = binding.moreButton
        val moreLp = more?.layoutParams as? ViewGroup.MarginLayoutParams
        val footerOverlap = if (more != null && more.visibility == View.VISIBLE && more.height > 0) {
            more.height + (moreLp?.topMargin ?: 0) + (moreLp?.bottomMargin ?: 0)
        } else {
            0
        }
        val extraContentBottomPad = binding.origDetailContentPaddingBottom

        if (topOverlap <= 0 && footerOverlap <= 0) {
            hideBlurLayer(binding.topBlur)
            hideBlurLayer(binding.bottomBlur)
            return
        }

        // 1. 扩展 contentHost 上下负边距，彻底消除顶底硬裁切线；同时补偿列表 padding 保持首尾原位不偏移
        val needRelayout = binding.appliedTopOverlap != topOverlap || binding.appliedBottomOverlap != footerOverlap
        if (needRelayout) {
            val wasAtTop = !scrollView.canScrollVertically(-1)
            val contentLp = binding.contentHost.layoutParams as? ViewGroup.MarginLayoutParams
            if (contentLp != null) {
                val targetTopMargin = binding.origContentTopMargin - topOverlap
                val targetBottomMargin = binding.origContentBottomMargin - footerOverlap
                if (contentLp.topMargin != targetTopMargin || contentLp.bottomMargin != targetBottomMargin) {
                    contentLp.topMargin = targetTopMargin
                    contentLp.bottomMargin = targetBottomMargin
                    binding.contentHost.layoutParams = contentLp
                }
            }
            binding.currentDetailContent?.let { dc ->
                if (dc.paddingBottom != 0) {
                    dc.setPadding(dc.paddingLeft, dc.paddingTop, dc.paddingRight, 0)
                }
                dc.clipToPadding = false
                dc.clipChildren = false
            }
            if (scrollView is ViewGroup) {
                scrollView.clipToPadding = false
                scrollView.clipChildren = false
            }
            scrollView.scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            val targetScrollPadTop = binding.origScrollPaddingTop + topOverlap
            val targetScrollPadBottom = binding.origScrollPaddingBottom + footerOverlap + extraContentBottomPad
            if (scrollView.paddingTop != targetScrollPadTop || scrollView.paddingBottom != targetScrollPadBottom) {
                scrollView.setPadding(
                    binding.origScrollPaddingLeft,
                    targetScrollPadTop,
                    binding.origScrollPaddingRight,
                    targetScrollPadBottom,
                )
            }
            // 若原本停在最顶部，避免增加 paddingTop 后首项视觉下移/偏移，重新对齐到第 0 项
            if (wasAtTop) {
                scrollView.post {
                    runCatching {
                        scrollView.javaClass.getMethod("scrollToPosition", Int::class.javaPrimitiveType)
                            .invoke(scrollView, 0)
                    }.onFailure {
                        scrollView.scrollTo(0, 0)
                    }
                }
            }
            binding.appliedTopOverlap = topOverlap
            binding.appliedBottomOverlap = footerOverlap
        }

        // 确保顶栏和底栏始终浮在模糊层之上
        val targetHeaderZ = binding.origHeaderZ + 4f
        if (header.translationZ != targetHeaderZ) header.translationZ = targetHeaderZ
        if (more != null) {
            val targetMoreZ = binding.origMoreZ + 4f
            if (more.translationZ != targetMoreZ) more.translationZ = targetMoreZ
        }

        // 2. 隐藏列表内部可能刷出来的细横线分割项（qs_detail_item_divider，高 <= 3dp 且无子视图）
        hideListInternalDividers(scrollView)

        // 3. 根据列表真实越过 topOverlap / (height - footerOverlap) 的像素量平滑驱动上下原生渐变模糊层
        val density = scrollView.resources.displayMetrics.density
        val rampPx = (RAMP_DISTANCE_DP * density).coerceAtLeast(1f)
        val (topAlpha, bottomAlpha) = computeEdgeAlphas(
            scrollView = scrollView,
            topLineY = binding.origScrollPaddingTop + topOverlap,
            bottomLineY = scrollView.height - (binding.origScrollPaddingBottom + footerOverlap),
            rampPx = rampPx,
        )

        val topBlurH = if (topOverlap > 0) (topOverlap * BLUR_HEIGHT_FACTOR).roundToInt() else 0
        val bottomBlurH = if (footerOverlap > 0) (footerOverlap * BLUR_HEIGHT_FACTOR).roundToInt() else 0
        val baseRadiusPx = BLUR_RADIUS_DP * density

        applyGradientBlurLayer(
            state = binding.topBlur,
            heightPx = topBlurH,
            radiusPx = min(baseRadiusPx, topBlurH * 0.45f),
            alpha = topAlpha,
            topToBottom = true,
            forceReapply = forceReapply,
        )
        applyGradientBlurLayer(
            state = binding.bottomBlur,
            heightPx = bottomBlurH,
            radiusPx = min(baseRadiusPx, bottomBlurH * 0.45f),
            alpha = bottomAlpha,
            topToBottom = false,
            forceReapply = forceReapply,
        )
    }

    /** 隐藏列表内单独的分割线 View（例如 qs_detail_item_divider：非 ViewGroup、无文字、高度仅 1~3dp），保留文本分组标题与卡片。 */
    private fun hideListInternalDividers(scrollView: View) {
        val vg = scrollView as? ViewGroup ?: return
        val maxLinePx = (3f * vg.resources.displayMetrics.density).roundToInt().coerceAtLeast(3)
        for (i in 0 until vg.childCount) {
            val child = vg.getChildAt(i)
            if (child is ViewGroup) continue
            if (child.javaClass == View::class.java && child.height in 1..maxLinePx && child.alpha != 0f) {
                child.alpha = 0f
            }
        }
    }

    private fun computeEdgeAlphas(
        scrollView: View,
        topLineY: Int,
        bottomLineY: Int,
        rampPx: Float,
    ): Pair<Float, Float> {
        val canUp = scrollView.canScrollVertically(-1)
        val canDown = scrollView.canScrollVertically(1)
        var overflowTop = 0f
        var overflowBottom = 0f

        if (scrollView is ViewGroup && scrollView.childCount > 0) {
            var minTop = Int.MAX_VALUE
            var maxBottom = Int.MIN_VALUE
            for (i in 0 until scrollView.childCount) {
                val child = scrollView.getChildAt(i)
                if (child.visibility == View.GONE || child.alpha <= 0.01f) continue
                val t = child.top + child.translationY.roundToInt()
                val b = child.bottom + child.translationY.roundToInt()
                if (t < minTop) minTop = t
                if (b > maxBottom) maxBottom = b
            }
            if (minTop != Int.MAX_VALUE && minTop < topLineY) {
                overflowTop = (topLineY - minTop).toFloat()
            }
            if (maxBottom != Int.MIN_VALUE && maxBottom > bottomLineY) {
                overflowBottom = (maxBottom - bottomLineY).toFloat()
            }
        }

        val topAlpha = when {
            overflowTop > 0.5f -> (overflowTop / rampPx).coerceIn(0f, 1f)
            canUp -> 1f
            else -> 0f
        }
        val bottomAlpha = when {
            overflowBottom > 0.5f -> (overflowBottom / rampPx).coerceIn(0f, 1f)
            canDown -> 1f
            else -> 0f
        }
        return topAlpha to bottomAlpha
    }

    /** 与 SettingsTitleBarBlurHooks 完全同款的小米原生硬件梯度模糊配置。 */
    private fun applyGradientBlurLayer(
        state: BlurLayerState,
        heightPx: Int,
        radiusPx: Float,
        alpha: Float,
        topToBottom: Boolean,
        forceReapply: Boolean,
    ) {
        if (state.failed) return
        if (heightPx <= 1 || radiusPx <= 0.5f) {
            hideBlurLayer(state)
            return
        }
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        val lp = state.view.layoutParams
        if (lp != null && lp.height != heightPx) {
            lp.height = heightPx
            state.view.layoutParams = lp
        }
        if (clampedAlpha <= 0.005f) {
            if (state.lastAlpha != 0f) {
                state.view.alpha = 0f
                state.lastAlpha = 0f
            }
            if (state.view.visibility != View.INVISIBLE) {
                state.view.visibility = View.INVISIBLE
            }
            return
        }
        if (forceReapply || abs(state.lastRadius - radiusPx) > 0.25f || state.lastHeight != heightPx) {
            runCatching {
                setBlurMode?.invoke(state.view, 1)
                setViewBlurMode?.invoke(state.view, 1)
                setBlurType?.invoke(state.view, 2)
                val params = if (topToBottom) {
                    floatArrayOf(0f, 0f, radiusPx, 0f, heightPx.toFloat(), 0f)
                } else {
                    floatArrayOf(0f, 0f, 0f, 0f, heightPx.toFloat(), radiusPx)
                }
                setGradientBlurParams?.invoke(state.view, params, 1)
                state.lastRadius = radiusPx
                state.lastHeight = heightPx
            }.onFailure {
                state.failed = true
                hideBlurLayer(state)
                return
            }
        }
        if (abs(state.lastAlpha - clampedAlpha) > 0.01f) {
            state.view.alpha = clampedAlpha
            state.lastAlpha = clampedAlpha
        }
        if (state.view.visibility != View.VISIBLE) {
            state.view.visibility = View.VISIBLE
        }
    }

    private fun hideBlurLayer(state: BlurLayerState) {
        state.view.visibility = View.INVISIBLE
        state.view.alpha = 0f
        if (state.lastRadius >= 0f || state.failed) {
            runCatching { setBlurType?.invoke(state.view, 0) }
            runCatching { setViewBlurMode?.invoke(state.view, 0) }
            runCatching { setBlurMode?.invoke(state.view, 0) }
        }
        state.lastRadius = -1f
        state.lastHeight = -1
        state.lastAlpha = 0f
    }

    private fun resetContentMargins(binding: PanelBinding) {
        if (binding.appliedTopOverlap == 0 && binding.appliedBottomOverlap == 0) return
        val lp = binding.contentHost.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) {
            lp.topMargin = binding.origContentTopMargin
            lp.bottomMargin = binding.origContentBottomMargin
            binding.contentHost.layoutParams = lp
        }
        binding.appliedTopOverlap = 0
        binding.appliedBottomOverlap = 0
    }

    private fun ensureVtoRegistered(binding: PanelBinding) {
        if (binding.attachedToVto) return
        val vto = binding.contentHost.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(binding.preDrawListener)
            binding.attachedToVto = true
        }
    }

    private fun removeVtoListener(binding: PanelBinding) {
        if (!binding.attachedToVto) return
        val vto = binding.contentHost.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(binding.preDrawListener)
        }
        binding.attachedToVto = false
    }

    private fun detach(contentHost: ViewGroup) {
        val binding = synchronized(bindings) { bindings.remove(contentHost) } ?: return
        removeVtoListener(binding)
        contentHost.removeOnAttachStateChangeListener(binding.attachListener)
        contentHost.setOnHierarchyChangeListener(null)
        hideBlurLayer(binding.topBlur)
        hideBlurLayer(binding.bottomBlur)
        runCatching { contentHost.removeView(binding.topBlur.view) }
        runCatching { contentHost.removeView(binding.bottomBlur.view) }
        restoreCurrentScrollTarget(binding)
        resetContentMargins(binding)
        binding.scaleContent.clipChildren = binding.origScaleClipChildren
        binding.scaleContent.clipToPadding = binding.origScaleClipPadding
        (binding.scaleContent as? LinearLayout)?.let {
            it.showDividers = binding.origScaleShowDividers
            it.dividerDrawable = binding.origScaleDividerDrawable
        }
        binding.contentHost.clipChildren = binding.origContentClipChildren
        binding.contentHost.clipToPadding = binding.origContentClipPadding
        binding.detailHeader.translationZ = binding.origHeaderZ
        binding.moreButton?.translationZ = binding.origMoreZ
        binding.hiddenDividers.forEach { it.view.alpha = it.origAlpha }
        binding.hiddenDividers.clear()
    }
}
