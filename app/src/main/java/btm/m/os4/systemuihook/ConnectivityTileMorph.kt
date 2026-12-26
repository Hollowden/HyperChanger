// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 快捷中心二级弹层严格单层无缝形变控制器（迁自已验收的独立模拟库 `MeiloX Morph Sim`）：
 *
 * **彻底根治“多造一层玻璃”**：
 * 1. 展开瞬间先仅抓取原 `tile` 的纯前景内容（图标与文字，剥离其背景玻璃），随即立刻将原 `tile`
 *    置为 `View.INVISIBLE` 并通知 `ControlCenterLiquidGlass` 摘除其玻璃层；
 * 2. 液态玻璃开启时，绝不给外框贴 `CC_FOLDER_GLASS_TAG` 叠第二层玻璃，而是直接零拷贝复用
 *    `currentControlCenterBackdrop()` 实时模糊背景，在唯一形变层上通过剪枝版纯 GPU
 *    `GLASMIO_SINGLE_GLASS_SURFACE_AGSL` 单 Pass 绘制双叶解析融合液态玻璃 + 75dp 凸透镜门户；
 * 3. 液态玻璃关闭时，同样先隐藏原 `tile` 保证单层，并在唯一原生表面上调用 `applyNativeGlass` 放行小米默认柔光玻璃；
 * 4. 严格防重入关闭、收回途中透传非源区点击、0.65s 硬兜底结束，落位瞬间无闪烁交还原 `tile` 可见。
 */
internal class ConnectivityTileMorph(
    private val tile: FrameLayout,
    private val host: FrameLayout,
    private val menu: View,
    private val menuWidth: Int,
    private val menuHeight: Int,
    private val useLiquidGlass: Boolean = true,
    private val applyNativeGlass: ((View) -> Boolean)? = null,
    private val dismiss: () -> Unit,
    private val finished: () -> Unit,
) {
    private val density = tile.resources.displayMetrics.density
    private val hostScreen = IntArray(2).also(host::getLocationOnScreen)
    private val tileWindow = IntArray(2).also(tile::getLocationInWindow)
    private val hostWindow = IntArray(2).also(host::getLocationInWindow)

    private val anchorW = tile.width.coerceAtLeast(1)
    private val anchorH = tile.height.coerceAtLeast(1)
    // 扣除按下瞬间可能残留的 scaleX/scaleY 偏移，使源矩形严格对齐静止中心
    private val anchorCenterX = (tileWindow[0] - hostWindow[0]) + anchorW * tile.scaleX * 0.5f
    private val anchorCenterY = (tileWindow[1] - hostWindow[1]) + anchorH * tile.scaleY * 0.5f
    private val anchorX = anchorCenterX - anchorW * 0.5f
    private val anchorY = anchorCenterY - anchorH * 0.5f

    private val marginPx = (12f * density).roundToInt()
    private val menuX = (if (anchorX + anchorW * 0.5f > host.width * 0.5f) anchorX + anchorW - menuWidth else anchorX)
        .coerceIn(marginPx.toFloat(), (host.width - menuWidth - marginPx).coerceAtLeast(marginPx).toFloat())
    private val opensAbove: Boolean
    private val menuY: Float

    init {
        val maxTop = (host.height - menuHeight - marginPx * 2).coerceAtLeast(marginPx).toFloat()
        if (anchorY <= maxTop) {
            opensAbove = false
            menuY = anchorY.coerceAtLeast(marginPx.toFloat())
        } else {
            opensAbove = true
            menuY = (anchorY + anchorH - menuHeight).coerceIn(marginPx.toFloat(), maxTop)
        }
    }

    private val sourceRect = RectF(anchorX, anchorY, anchorX + anchorW, anchorY + anchorH)
    private val destRect = RectF(menuX, menuY, menuX + menuWidth, menuY + menuHeight)
    private val sourceCornerRadius = resolveSourceCornerRadius()
    private val targetRadius = (32f * density).coerceAtMost(minOf(menuWidth, menuHeight) * 0.45f)

    /** 自动提取原 tile 的真实圆角（28dp 方形卡 / height/2 全胶囊卡），保证收回末段与原形状像素级一致。 */
    private fun resolveSourceCornerRadius(): Float {
        val maxR = minOf(anchorW, anchorH) * 0.5f
        val fromOutline = runCatching {
            val o = Outline()
            tile.outlineProvider?.getOutline(tile, o)
            o.radius
        }.getOrDefault(0f)
        if (fromOutline > 0.5f) return fromOutline.coerceAtMost(maxR)
        val fromBg = (tile.background as? GradientDrawable)?.cornerRadius ?: 0f
        if (fromBg > 0.5f) return fromBg.coerceAtMost(maxR)
        return (28f * density).coerceAtMost(maxR)
    }

    private val motion = GlasmioLiquidMorphMotion()
    private val contourWorkspace = GlasmioSingleContourWorkspace()
    private val contourPath = Path()
    private var sourceForegroundBitmap: Bitmap? = null
    private var tileOriginalVisibility = tile.visibility
    private var restored = false

    // 共享控制中心实时模糊 Backdrop（创建独立轻量 BitmapShader 句柄，绝不污染原 shader 矩阵）
    private var cachedBackdropBitmap: Bitmap? = null
    private var localBackdropShader: BitmapShader? = null
    private var cachedFillBitmap: Bitmap? = null
    private var localFillShader: BitmapShader? = null
    private var cachedRawBitmap: Bitmap? = null
    private var localRawShader: BitmapShader? = null
    private val backdropMatrix = Matrix()

    private val surfaceShader = if (useLiquidGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(GLASMIO_SINGLE_GLASS_SURFACE_AGSL) }.getOrNull()
    } else null
    private val portalShader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(GLASMIO_SINGLE_PORTAL_AGSL) }.getOrNull()
    } else null

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackGlassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val portalNode = RenderNode("CcMorphPortal")
    private val contentNode = RenderNode("CcMorphMenuContent")
    private val sourceFgNode = RenderNode("CcMorphSourceFg")
    private var contentNodeRecorded = false
    private var sourceFgNodeRecorded = false

    // 仅当 useLiquidGlass == false 时用于承载小米原生柔光玻璃的唯一单层背景视图
    private var nativeGlassBox: FrameLayout? = null
    private var nativeOutlineL = 0
    private var nativeOutlineT = 0
    private var nativeOutlineR = 1
    private var nativeOutlineB = 1
    private var nativeOutlineRpx = targetRadius

    private var panelFlex: GlasmioMenuPanelFlex? = null

    private val overlayView = SingleMorphOverlayView(tile.context)

    private val runner = GlasmioMorphRunner(
        motion = motion,
        onFrame = { overlayView.onMotionFrame(it) },
        onSettled = { isExpanded ->
            if (!isExpanded) {
                restore()
            } else {
                overlayView.invalidate()
            }
        },
    )

    fun open() {
        // 1. 仅抓取原 tile 的纯前景（图标 + 文字），剥离其背景玻璃，避免双层叠透
        sourceForegroundBitmap = captureTileForeground(tile)
        tileOriginalVisibility = tile.visibility

        // 2. 挂载唯一单层形变覆盖层与真实可点击的菜单内容 View
        host.addView(
            overlayView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        if (!useLiquidGlass) {
            val box = FrameLayout(tile.context).apply {
                clipToOutline = true
                val nativeOk = applyNativeGlass?.invoke(this) == true
                if (!nativeOk) {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = targetRadius
                        setColor(0xD824262E.toInt())
                        setStroke((1f * density).roundToInt().coerceAtLeast(1), 0x33FFFFFF)
                    }
                }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(
                            nativeOutlineL.coerceIn(0, (view.width - 1).coerceAtLeast(0)),
                            nativeOutlineT.coerceIn(0, (view.height - 1).coerceAtLeast(0)),
                            nativeOutlineR.coerceIn(nativeOutlineL + 1, view.width.coerceAtLeast(1)),
                            nativeOutlineB.coerceIn(nativeOutlineT + 1, view.height.coerceAtLeast(1)),
                            nativeOutlineRpx,
                        )
                    }
                }
            }
            nativeGlassBox = box
            overlayView.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        (menu.parent as? ViewGroup)?.removeView(menu)
        val menuLp = FrameLayout.LayoutParams(menuWidth, menuHeight).apply {
            leftMargin = destRect.left.roundToInt()
            topMargin = destRect.top.roundToInt()
        }
        overlayView.addView(menu, menuLp)
        menu.measure(
            View.MeasureSpec.makeMeasureSpec(menuWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(menuHeight, View.MeasureSpec.EXACTLY),
        )
        menu.layout(
            destRect.left.roundToInt(),
            destRect.top.roundToInt(),
            destRect.right.roundToInt(),
            destRect.bottom.roundToInt(),
        )
        contentNodeRecorded = false
        sourceFgNodeRecorded = false

        panelFlex = GlasmioMenuPanelFlex(
            view = overlayView,
            density = density,
            pivotFractionY = if (opensAbove) 1f else 0f,
            pivotOverrideX = destRect.centerX(),
            pivotOverrideY = if (opensAbove) destRect.bottom else destRect.top,
            boundsWidth = menuWidth.toFloat(),
            boundsHeight = menuHeight.toFloat(),
        )

        // 3. 【核心单层交接】立刻隐藏原 tile 并归零瞬时按压缩放，同时通知 ControlCenterLiquidGlass 摘除原 tile 的玻璃，
        //    确保画面中严格只有唯一一层液态玻璃在形变！
        tile.scaleX = 1f
        tile.scaleY = 1f
        tile.translationX = 0f
        tile.translationY = 0f
        tile.visibility = View.INVISIBLE
        notifyControlCenterOverlayMutated()

        contourWorkspace.resetSeeds()
        motion.initialize(sourceRect, destRect, targetRadius, density, sourceRadius = sourceCornerRadius)
        runner.animateTo(expand = true)
    }

    fun close(immediate: Boolean) {
        if (restored) return
        panelFlex?.cancel()
        if (immediate) {
            runner.cancel()
            restore()
        } else {
            if (!motion.expanded) return
            contentNodeRecorded = false
            runner.animateTo(expand = false)
        }
    }

    private fun restore() {
        if (restored) return
        restored = true
        panelFlex?.cancel()
        runner.cancel()
        // 【核心单层交还】恢复原 tile 可见并刷新，零闪烁无缝交还
        tile.visibility = tileOriginalVisibility
        tile.alpha = 1f
        tile.scaleX = 1f
        tile.scaleY = 1f
        tile.invalidate()
        (menu.parent as? ViewGroup)?.removeView(menu)
        host.removeView(overlayView)
        sourceForegroundBitmap?.recycle()
        sourceForegroundBitmap = null
        cachedBackdropBitmap = null
        localBackdropShader = null
        cachedFillBitmap = null
        localFillShader = null
        cachedRawBitmap = null
        localRawShader = null
        notifyControlCenterOverlayMutated()
        finished()
    }

    /**
     * 仅录制 tile 内部子视图（图标 + 标题 + 状态），不绘制 tile 自身的玻璃/磨砂背景，
     * 杜绝双层背景叠透且绝不在软件 Canvas 上触碰任何 RuntimeShader。
     */
    private fun captureTileForeground(target: ViewGroup): Bitmap {
        val w = target.width.coerceAtLeast(1)
        val h = target.height.coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        for (i in 0 until target.childCount) {
            val child = target.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            canvas.save()
            canvas.translate(child.left.toFloat() + child.translationX, child.top.toFloat() + child.translationY)
            child.draw(canvas)
            canvas.restore()
        }
        return bmp
    }

    private data class ResolvedMorphBackdrop(
        val main: BitmapShader,
        val fill: BitmapShader,
        val raw: BitmapShader,
        val shared: ControlCenterSharedBackdrop,
    )

    private fun resolveBackdropShader(): ResolvedMorphBackdrop? {
        val shared = currentControlCenterBackdrop() ?: return null
        if (shared.bitmap.isRecycled) return null
        val shader = if (cachedBackdropBitmap === shared.bitmap && localBackdropShader != null) {
            requireNotNull(localBackdropShader)
        } else {
            cachedBackdropBitmap = shared.bitmap
            BitmapShader(shared.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                }
            }.also { localBackdropShader = it }
        }
        val fillBmp = shared.fillBitmap?.takeIf { !it.isRecycled }
        val fillShader = if (fillBmp != null) {
            if (cachedFillBitmap === fillBmp && localFillShader != null) {
                requireNotNull(localFillShader)
            } else {
                cachedFillBitmap = fillBmp
                BitmapShader(fillBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                    }
                }.also { localFillShader = it }
            }
        } else shader
        val rawBmp = shared.rawBitmap?.takeIf { !it.isRecycled }
        val rawShader = if (rawBmp != null) {
            if (cachedRawBitmap === rawBmp && localRawShader != null) {
                requireNotNull(localRawShader)
            } else {
                cachedRawBitmap = rawBmp
                BitmapShader(rawBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                    }
                }.also { localRawShader = it }
            }
        } else shader
        host.getLocationOnScreen(hostScreen)
        backdropMatrix.reset()
        backdropMatrix.setScale(1f / shared.scaleX, 1f / shared.scaleY)
        backdropMatrix.postTranslate(
            shared.crop.left - hostScreen[0].toFloat(),
            shared.crop.top - hostScreen[1].toFloat(),
        )
        shader.setLocalMatrix(backdropMatrix)
        if (fillShader !== shader) fillShader.setLocalMatrix(backdropMatrix)
        if (rawShader !== shader) rawShader.setLocalMatrix(backdropMatrix)
        return ResolvedMorphBackdrop(shader, fillShader, rawShader, shared)
    }

    private inner class SingleMorphOverlayView(context: android.content.Context) : FrameLayout(context) {
        private var downX = 0f
        private var downY = 0f
        private var isDraggingPanel = false
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        init {
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false
            isClickable = true
        }

        fun onMotionFrame(frame: GlasmioLiquidMorphFrame) {
            if (restored) return
            nativeGlassBox?.let { box ->
                val incoming = frame.bounds
                val outgoing = frame.sourceLobe
                val useUnion = frame.smoothing > 0.5f && !isGlasmioOutgoingBuried(
                    outgoing, incoming, frame.radiusX, frame.radiusY, frame.smoothing,
                )
                val l = if (useUnion) minOf(incoming.left, outgoing.left) else incoming.left
                val t = if (useUnion) minOf(incoming.top, outgoing.top) else incoming.top
                val r = if (useUnion) maxOf(incoming.right, outgoing.right) else incoming.right
                val b = if (useUnion) maxOf(incoming.bottom, outgoing.bottom) else incoming.bottom
                nativeOutlineL = floor(l).toInt()
                nativeOutlineT = floor(t).toInt()
                nativeOutlineR = ceil(r).toInt()
                nativeOutlineB = ceil(b).toInt()
                nativeOutlineRpx = minOf(frame.radiusX, frame.radiusY)
                    .coerceIn(0f, minOf(r - l, b - t) * 0.5f)
                box.invalidateOutline()
            }
            invalidate()
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (restored) return false

            // 收回途中：点回原 tile 区域可无缝反向重开；点其余任何空白或其他磁贴一律透传放行！
            if (!motion.expanded) {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && sourceRect.contains(ev.x, ev.y)) {
                    runner.animateTo(expand = true)
                    return true
                }
                return false
            }

            val inPanel = motion.frame.bounds.contains(ev.x, ev.y)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    isDraggingPanel = false
                    if (!inPanel) {
                        dismiss()
                        return true
                    }
                    if (motion.frame.contentProgress >= 0.5f) {
                        panelFlex?.onTouch(ev)
                    }
                    return super.dispatchTouchEvent(ev) || true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (motion.frame.contentProgress >= 0.5f) {
                        panelFlex?.onTouch(ev)
                    }
                    val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()).toFloat()
                    if (!isDraggingPanel && dist > touchSlop) {
                        isDraggingPanel = true
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (isDraggingPanel) return true
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    panelFlex?.onTouch(ev)
                    if (isDraggingPanel) {
                        isDraggingPanel = false
                        return true
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (restored) return
            val frame = motion.frame
            val incoming = frame.bounds
            if (incoming.isEmpty) return

            val rx = frame.radiusX
            val ry = frame.radiusY
            val rawOutgoing = frame.sourceLobe
            val incomingBuriedInSource = !motion.expanded &&
                !rawOutgoing.isEmpty &&
                isGlasmioOutgoingBuried(incoming, rawOutgoing, frame.sourceRadiusX, frame.sourceRadiusY, 0f)

            val primaryRect = if (incomingBuriedInSource) rawOutgoing else incoming
            val primaryRx = if (incomingBuriedInSource) frame.sourceRadiusX else rx
            val primaryRy = if (incomingBuriedInSource) frame.sourceRadiusY else ry
            val outgoing = if (incomingBuriedInSource) {
                null
            } else {
                rawOutgoing.takeUnless {
                    it.isEmpty || isGlasmioOutgoingBuried(it, incoming, rx, ry, frame.smoothing)
                }
            }
            val gpuSmoothness = if (outgoing != null) frame.smoothing * 1.45f else 0f

            val contour = GlasmioSingleContour(
                incoming = primaryRect,
                incomingRadiusX = primaryRx,
                incomingRadiusY = primaryRy,
                outgoing = outgoing,
                outgoingRadiusX = frame.sourceRadiusX,
                outgoingRadiusY = frame.sourceRadiusY,
                unionSmoothness = gpuSmoothness,
                workspace = contourWorkspace,
            )
            val bounds = contour.exteriorBounds()
            val path = contourPath.apply {
                rewind()
                addPath(contour.path())
            }

            // A. 【唯一一层玻璃本体】：
            //    - 液态玻璃模式：纯 GPU 剪枝着色器直接采样控制中心共享模糊 Backdrop（零双层、零额外模糊）
            //    - 原生柔光玻璃模式：仅绘制唯一 nativeGlassBox（小米系统原版柔光材质）
            if (useLiquidGlass) {
                drawLiquidGlassSurface(canvas, frame, primaryRect, outgoing, primaryRx, primaryRy, gpuSmoothness, bounds, path)
            } else {
                nativeGlassBox?.let { box ->
                    drawChild(canvas, box, drawingTime)
                }
            }

            // B. 【门户内部内容】：裁剪入 48 射线统一轮廓 path 内，应用 75dp 凸透镜折射 + portalBlur
            val transitionOptics = (frame.contentProgress / 0.1f).coerceIn(0f, 1f)
            val lensHeight = frame.lensHeight * transitionOptics
            val lensAmount = frame.lensAmount * transitionOptics
            val portalBlur = frame.portalBlur * transitionOptics

            canvas.save()
            canvas.clipPath(path)
            val usePortalShader = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                portalShader != null &&
                canvas.isHardwareAccelerated &&
                (lensHeight > 0.01f || portalBlur > 0.01f)

            if (!usePortalShader) {
                drawPortalChildren(canvas, frame)
            } else {
                val guard = abs(lensAmount) + 4f * portalBlur + 4f * density
                val capLeft = (bounds.left - guard).coerceAtLeast(0f)
                val capTop = (bounds.top - guard).coerceAtLeast(0f)
                val capRight = (bounds.right + guard).coerceAtMost(width.toFloat())
                val capBottom = (bounds.bottom + guard).coerceAtMost(height.toFloat())
                val capW = ceil(capRight - capLeft).toInt().coerceAtLeast(1)
                val capH = ceil(capBottom - capTop).toInt().coerceAtLeast(1)

                portalNode.setPosition(0, 0, capW, capH)
                val rec = portalNode.beginRecording(capW, capH)
                rec.translate(-capLeft, -capTop)
                drawPortalChildren(rec, frame)
                portalNode.endRecording()

                val pShader = requireNotNull(portalShader)
                pShader.setFloatUniform("contentOrigin", capLeft, capTop)
                pShader.setFloatUniform("drawingBounds", bounds.left - 1f, bounds.top - 1f, bounds.right + 1f, bounds.bottom + 1f)
                pShader.setFloatUniform("center", primaryRect.centerX(), primaryRect.centerY())
                pShader.setFloatUniform("halfSize", primaryRect.width() * 0.5f, primaryRect.height() * 0.5f)
                pShader.setFloatUniform("cornerRadii", primaryRx, primaryRy)
                pShader.setFloatUniform("secondaryEnabled", if (outgoing != null) 1f else 0f)
                val second = outgoing ?: primaryRect
                pShader.setFloatUniform("secondaryCenter", second.centerX(), second.centerY())
                pShader.setFloatUniform("secondaryHalfSize", second.width() * 0.5f, second.height() * 0.5f)
                pShader.setFloatUniform("secondaryRadii", frame.sourceRadiusX, frame.sourceRadiusY)
                pShader.setFloatUniform("smoothing", gpuSmoothness)
                pShader.setFloatUniform("height", lensHeight)
                pShader.setFloatUniform("amount", lensAmount)

                val warp = RenderEffect.createRuntimeShaderEffect(pShader, "content")
                val chain = if (portalBlur > 0.01f) {
                    val blur = RenderEffect.createBlurEffect(portalBlur, portalBlur, Shader.TileMode.DECAL)
                    RenderEffect.createChainEffect(warp, blur)
                } else warp
                portalNode.setRenderEffect(chain)

                canvas.save()
                canvas.translate(capLeft, capTop)
                canvas.drawRenderNode(portalNode)
                canvas.restore()
            }
            canvas.restore()
        }

        private fun drawLiquidGlassSurface(
            canvas: Canvas,
            frame: GlasmioLiquidMorphFrame,
            incoming: RectF,
            outgoing: RectF?,
            rx: Float,
            ry: Float,
            gpuSmoothness: Float,
            bounds: RectF,
            path: Path,
        ) {
            val shader = surfaceShader
            val resolved = if (shader != null && canvas.isHardwareAccelerated) resolveBackdropShader() else null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shader != null && resolved != null) {
                val (bgShader, fillShader, rawShader, shared) = resolved
                val transitionOptics = (frame.contentProgress / 0.1f).coerceIn(0f, 1f)
                val lensHeight = frame.lensHeight * transitionOptics
                val lensAmount = frame.lensAmount * transitionOptics

                val minX = shared.crop.left - hostScreen[0].toFloat() + 0.5f
                val minY = shared.crop.top - hostScreen[1].toFloat() + 0.5f
                val maxX = shared.crop.right - hostScreen[0].toFloat() - 0.5f
                val maxY = shared.crop.bottom - hostScreen[1].toFloat() - 0.5f

                shader.setInputShader("backdrop", bgShader)
                shader.setInputShader("fillBackdrop", fillShader)
                shader.setInputShader("rawBackdrop", rawShader)
                shader.setFloatUniform("backdropBounds", minX, minY, maxX.coerceAtLeast(minX + 1f), maxY.coerceAtLeast(minY + 1f))
                shader.setFloatUniform("center", incoming.centerX(), incoming.centerY())
                shader.setFloatUniform("halfSize", incoming.width() * 0.5f, incoming.height() * 0.5f)
                shader.setFloatUniform("cornerRadii", rx, ry)
                shader.setFloatUniform("secondaryEnabled", if (outgoing != null) 1f else 0f)
                val second = outgoing ?: incoming
                shader.setFloatUniform("secondaryCenter", second.centerX(), second.centerY())
                shader.setFloatUniform("secondaryHalfSize", second.width() * 0.5f, second.height() * 0.5f)
                shader.setFloatUniform("secondaryRadii", frame.sourceRadiusX, frame.sourceRadiusY)
                shader.setFloatUniform("smoothing", gpuSmoothness)
                shader.setFloatUniform("lensHeight", lensHeight)
                shader.setFloatUniform("lensAmount", lensAmount)
                shader.setFloatUniform("outputAlpha", 1f)
                shader.setFloatUniform("density", density)
                // 阴影随菜单展开进度平滑显现/消退，收回落位贴合原磁贴时归零，杜绝交接阴影跳变
                shader.setFloatUniform("shadowAlpha", (frame.contentProgress * 0.65f).coerceIn(0f, 0.65f))
                shader.setFloatUniform(
                    "glassMode",
                    when (shared.style) {
                        FixedGlassStyle.CONTROL -> 0f
                        FixedGlassStyle.CLEAR -> 1f
                        FixedGlassStyle.MEILOX -> 2f
                    },
                )
                shader.setFloatUniform("meiloxDiffusion", shared.diffusion)
                shader.setFloatUniform("sceneBrightness", shared.sceneBrightness)

                surfacePaint.shader = shader
                val shadowGuard = 40f * density
                canvas.drawRect(
                    bounds.left - shadowGuard,
                    bounds.top - shadowGuard,
                    bounds.right + shadowGuard,
                    bounds.bottom + shadowGuard + 10f * density,
                    surfacePaint,
                )
            } else {
                fallbackGlassPaint.color = Color.argb(185, 32, 36, 46)
                canvas.drawPath(path, fallbackGlassPaint)
            }
        }

        private fun drawPortalChildren(canvas: Canvas, frame: GlasmioLiquidMorphFrame) {
            drawSourceForeground(canvas, frame)
            if (frame.contentProgress <= 0.005f) return

            val w = frame.bounds.width().coerceAtLeast(1f)
            val h = frame.bounds.height().coerceAtLeast(1f)
            val mw = menu.width.toFloat().coerceAtLeast(1f)
            val mh = menu.height.toFloat().coerceAtLeast(1f)
            val zoom = frame.contentZoom
            val sx = (w / mw) * zoom
            val sy = (h / mh) * zoom
            val tx = frame.bounds.left + w * 0.5f * (1f - zoom)
            val ty = frame.bounds.top + h * 0.5f * (1f - zoom)

            if (canvas.isHardwareAccelerated && (frame.contentBlur > 0.05f || frame.contentProgress < 0.995f)) {
                if (!contentNodeRecorded) {
                    contentNode.setPosition(0, 0, menu.width.coerceAtLeast(1), menu.height.coerceAtLeast(1))
                    val rec = contentNode.beginRecording(menu.width.coerceAtLeast(1), menu.height.coerceAtLeast(1))
                    menu.draw(rec)
                    contentNode.endRecording()
                    contentNodeRecorded = true
                }
                contentNode.alpha = frame.contentProgress
                contentNode.setRenderEffect(
                    if (frame.contentBlur > 0.05f) {
                        RenderEffect.createBlurEffect(frame.contentBlur, frame.contentBlur, Shader.TileMode.CLAMP)
                    } else null,
                )
                canvas.save()
                canvas.translate(tx, ty)
                canvas.scale(sx, sy)
                canvas.drawRenderNode(contentNode)
                canvas.restore()
            } else {
                canvas.save()
                canvas.translate(tx, ty)
                canvas.scale(sx, sy)
                menu.draw(canvas)
                canvas.restore()
            }
        }

        private fun drawSourceForeground(canvas: Canvas, frame: GlasmioLiquidMorphFrame) {
            val bmp = sourceForegroundBitmap ?: return
            if (frame.sourceOpacity <= 0.005f) return
            val target = frame.sourceLobe
            if (target.isEmpty) return

            val bw = bmp.width.toFloat().coerceAtLeast(1f)
            val bh = bmp.height.toFloat().coerceAtLeast(1f)
            val sx = (target.width() / bw) * frame.sourceZoom
            val sy = (target.height() / bh) * frame.sourceZoom

            if (canvas.isHardwareAccelerated && frame.sourceBlur > 0.05f) {
                if (!sourceFgNodeRecorded) {
                    sourceFgNode.setPosition(0, 0, bmp.width, bmp.height)
                    val rec = sourceFgNode.beginRecording(bmp.width, bmp.height)
                    rec.drawBitmap(bmp, 0f, 0f, bitmapPaint)
                    sourceFgNode.endRecording()
                    sourceFgNodeRecorded = true
                }
                sourceFgNode.alpha = frame.sourceOpacity
                sourceFgNode.setRenderEffect(
                    RenderEffect.createBlurEffect(frame.sourceBlur, frame.sourceBlur, Shader.TileMode.CLAMP),
                )
                canvas.save()
                canvas.translate(target.centerX(), target.centerY())
                canvas.scale(sx, sy)
                canvas.translate(-bw * 0.5f, -bh * 0.5f)
                canvas.drawRenderNode(sourceFgNode)
                canvas.restore()
            } else {
                bitmapPaint.alpha = (frame.sourceOpacity * 255f).roundToInt().coerceIn(0, 255)
                canvas.save()
                canvas.translate(target.centerX(), target.centerY())
                canvas.scale(sx, sy)
                canvas.translate(-bw * 0.5f, -bh * 0.5f)
                canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
                canvas.restore()
                bitmapPaint.alpha = 255
            }
        }
    }
}
