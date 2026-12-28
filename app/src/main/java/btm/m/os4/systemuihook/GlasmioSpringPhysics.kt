// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.animation.Interpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 1:1 复刻 NEORUAA/Glasmio (MeiloX) `LiquidMenuSpringSpec(dampingRatio, response)` 的
 * 闭式二阶阻尼弹簧解析插值器（供少量标准 View 动画兼容使用）。
 */
internal class GlasmioSpringInterpolator(
    private val dampingRatio: Float,
    responseSec: Float,
    private val durationSec: Float,
) : Interpolator {
    private val omega = (2.0 * PI / responseSec.coerceAtLeast(0.05f)).toFloat()
    private val alpha = dampingRatio * omega
    private val frequency = if (dampingRatio >= 0.9999f) 0f else omega * sqrt(1f - dampingRatio * dampingRatio)

    override fun getInterpolation(input: Float): Float {
        if (input <= 0f) return 0f
        if (input >= 1f) return 1f
        val t = input * durationSec
        val decay = exp(-alpha * t)
        val value = if (dampingRatio >= 0.9999f) {
            1f - decay * (1f + omega * t)
        } else {
            val cosine = cos(frequency * t)
            val sine = sin(frequency * t)
            1f - decay * (cosine + (alpha / frequency) * sine)
        }
        return if (input > 0.94f) {
            val blend = (input - 0.94f) / 0.06f
            value + (1f - value) * blend
        } else value
    }

    companion object {
        fun fromStiffness(stiffness: Float, dampingRatio: Float, durationSec: Float): GlasmioSpringInterpolator {
            val response = (2.0 * PI / sqrt(stiffness.coerceAtLeast(1f).toDouble())).toFloat()
            return GlasmioSpringInterpolator(dampingRatio, response, durationSec)
        }
    }
}

internal val GLASMIO_POPUP_OPEN_SPRING = GlasmioSpringInterpolator(dampingRatio = 0.75f, responseSec = 0.35f, durationSec = 0.52f)
internal val GLASMIO_POPUP_CLOSE_SPRING = GlasmioSpringInterpolator(dampingRatio = 0.80f, responseSec = 0.49f, durationSec = 0.34f)

// ============================================================================
// 1:1 移植 NEORUAA/Glasmio `LiquidMenuSpringSpec` & `LiquidMenuSpring`
// ============================================================================

internal data class GlasmioLiquidSpringSpec(val dampingRatio: Float, val response: Float) {
    val omega = (2.0 * PI / response.coerceAtLeast(0.01f)).toFloat()
    val alpha = dampingRatio * omega
    val frequency = if (dampingRatio >= 0.9999f) 0f else omega * sqrt(1f - dampingRatio * dampingRatio)

    companion object {
        fun fromStiffness(dampingRatio: Float, stiffness: Float): GlasmioLiquidSpringSpec {
            val response = (2.0 * PI / sqrt(stiffness.coerceAtLeast(1f).toDouble())).toFloat()
            return GlasmioLiquidSpringSpec(dampingRatio, response)
        }
    }
}

/** 1:1 移植 `LiquidMenuSpring`：闭式解析二阶阻尼振子，支持速度无损 retarget 与冲量注入。 */
internal class GlasmioLiquidSpring(
    private val valueTolerance: Float = 0.2f,
    private val velocityTolerance: Float = 3f,
) {
    var value = 0f
        private set
    var velocity = 0f
        private set
    private var destination = 0f
    private var spec = GlasmioLiquidSpringSpec(1f, 0.3f)

    val isSettled: Boolean
        get() = abs(value - destination) < valueTolerance && abs(velocity) < velocityTolerance

    fun reset(value: Float) {
        this.value = value
        destination = value
        velocity = 0f
    }

    fun target(value: Float, spec: GlasmioLiquidSpringSpec) {
        destination = value
        this.spec = spec
    }

    /** AnimationKit 在重定目标时将 `omega^2 * delta * retargetImpulse` 注入当前速度，产生标志性 Q 弹惯性。 */
    fun target(value: Float, spec: GlasmioLiquidSpringSpec, retargetImpulse: Float) {
        velocity += (value - destination) * spec.omega * spec.omega * retargetImpulse
        target(value, spec)
    }

    fun finish() {
        value = destination
        velocity = 0f
    }

    fun advance(seconds: Float, snapWhenSettled: Boolean = true) {
        if (value == destination && velocity == 0f) return
        val omega = spec.omega
        val displacement = value - destination
        val alpha = spec.alpha
        val decay = exp(-alpha * seconds)
        if (spec.dampingRatio >= 0.9999f) {
            val coefficient = velocity + omega * displacement
            val nextDisplacement = decay * (displacement + coefficient * seconds)
            velocity = decay * (velocity - omega * coefficient * seconds)
            value = destination + nextDisplacement
        } else {
            val frequency = spec.frequency
            val cosine = cos(frequency * seconds)
            val sine = sin(frequency * seconds)
            val coefficient = (velocity + alpha * displacement) / frequency
            val nextDisplacement = decay * (displacement * cosine + coefficient * sine)
            velocity = decay * (
                -alpha * (displacement * cosine + coefficient * sine) +
                    frequency * (-displacement * sine + coefficient * cosine)
                )
            value = destination + nextDisplacement
        }
        if (snapWhenSettled && isSettled) finish()
    }
}

// ============================================================================
// 1:1 移植 NEORUAA/Glasmio `LiquidMenuMorphMotion.kt`（全部 18 个独立物理通道）
// ============================================================================

internal class GlasmioLiquidMorphFrame {
    val bounds = RectF()
    var radiusX = 0f
    var radiusY = 0f
    val sourceLobe = RectF()
    var sourceRadiusX = 0f
    var sourceRadiusY = 0f
    var smoothing = 0f
    var contentProgress = 0f
    var lensProgress = 0f
    var sourceOpacity = 1f
    var sourceBlur = 0f
    var sourceZoom = 1f
    var contentBlur = 0f
    var contentZoom = 1f
    var portalBlur = 0f
    var lensHeight = 0f
    var lensAmount = 0f
}

/**
 * 严格 1:1 移植 `io.github.neoruaa.glasmio.glass.LiquidMenuMorphMotion`：
 * 完整保留 `x, y, width, height, radiusX, radiusY, sourceX, sourceY, sourceWidth, sourceHeight,
 * sourceScale, incomingScale, kick, sourceKick, content, sourceContent, lens, portalBlur, smoothing`
 * 全部独立通道、精确时间轴节点与所有物理参数。
 */
internal class GlasmioLiquidMorphMotion {
    private val source = RectF()
    private val destination = RectF()
    private var sourceCornerRadius = 0f
    private var destinationRadius = 0f
    private var portalZoomReferenceHeight = 0f
    private var density = 1f
    var expanded = false
        private set
    private var elapsed = 0f
    private var correctionApplied = false
    private var smoothingReleased = false
    private var lensReleased = false
    private var closingKickReleased = false
    private var sourceKickReleased = false
    private var portalBlurReleased = false
    private var initialized = false

    private val x = GlasmioLiquidSpring()
    private val y = GlasmioLiquidSpring()
    private val width = GlasmioLiquidSpring()
    private val height = GlasmioLiquidSpring()
    private val radiusX = GlasmioLiquidSpring()
    private val radiusY = GlasmioLiquidSpring()
    private val sourceX = GlasmioLiquidSpring()
    private val sourceY = GlasmioLiquidSpring()
    private val sourceWidth = GlasmioLiquidSpring()
    private val sourceHeight = GlasmioLiquidSpring()
    private val sourceScale = GlasmioLiquidSpring(0.0005f, 0.01f)
    private val incomingScale = GlasmioLiquidSpring(0.0005f, 0.01f)
    private val kick = GlasmioLiquidSpring()
    private val sourceKick = GlasmioLiquidSpring()
    private val content = GlasmioLiquidSpring(0.001f, 0.01f)
    private val sourceContent = GlasmioLiquidSpring(0.001f, 0.01f)
    private val lens = GlasmioLiquidSpring(0.001f, 0.01f)
    private val portalBlur = GlasmioLiquidSpring(0.001f, 0.01f)
    private val smoothing = GlasmioLiquidSpring(0.05f, 1f)

    private val channels = arrayOf(
        x, y, width, height, radiusX, radiusY,
        sourceX, sourceY, sourceWidth, sourceHeight, sourceScale, incomingScale,
        kick, sourceKick, content, sourceContent, lens, portalBlur, smoothing,
    )

    val frame = GlasmioLiquidMorphFrame()

    fun initialize(
        sourceRect: RectF,
        targetRect: RectF,
        targetRadius: Float,
        density: Float,
        sourceRadius: Float = minOf(sourceRect.width(), sourceRect.height()) * 0.5f,
    ) {
        this.source.set(sourceRect)
        this.destination.set(targetRect)
        this.density = density.coerceAtLeast(1f)
        val minSourceDim = minOf(sourceRect.width(), sourceRect.height()).coerceAtLeast(1f)
        this.sourceCornerRadius = sourceRadius.coerceIn(0f, minSourceDim * 0.5f)
        val minTargetDim = minOf(targetRect.width(), targetRect.height()).coerceAtLeast(1f)
        this.destinationRadius = targetRadius.coerceIn(0f, minTargetDim * 0.5f)
        this.portalZoomReferenceHeight = targetRect.height().coerceAtLeast(1f)

        val diameter = initialIncomingDiameter()
        val baseSide = destination.width().coerceAtLeast(1f)
        val startCx = aligned(source.centerX() - baseSide * 0.5f) + baseSide * 0.5f
        val startCy = aligned(source.centerY() - baseSide * 0.5f) + baseSide * 0.5f
        x.reset(startCx)
        y.reset(startCy)
        width.reset(baseSide)
        height.reset(baseSide)
        radiusX.reset(baseSide * 0.5f)
        radiusY.reset(baseSide * 0.5f)
        incomingScale.reset((diameter / baseSide).coerceAtLeast(0.02f))

        sourceX.reset(source.centerX())
        sourceY.reset(source.centerY())
        sourceWidth.reset(source.width().coerceAtLeast(1f))
        sourceHeight.reset(source.height().coerceAtLeast(1f))
        sourceScale.reset(1f)

        kick.reset(0f)
        sourceKick.reset(0f)
        content.reset(0f)
        sourceContent.reset(1f)
        lens.reset(1f)
        portalBlur.reset(0f)
        smoothing.reset(0f)

        expanded = false
        elapsed = 0f
        correctionApplied = false
        smoothingReleased = false
        lensReleased = false
        closingKickReleased = false
        sourceKickReleased = false
        portalBlurReleased = false
        initialized = true
        calculateFrame()
    }

    fun retarget(expand: Boolean) {
        if (!initialized) return
        expanded = expand
        portalZoomReferenceHeight = destination.height().coerceAtLeast(1f)
        elapsed = 0f
        correctionApplied = false
        smoothingReleased = expand
        lensReleased = false
        closingKickReleased = false
        sourceKickReleased = expand
        portalBlurReleased = false
        portalBlur.target(1f, BlurInSpring)
        lens.target(1f, LensOnSpring)
        if (expand) {
            val pivotX = boundedCenter(
                source.centerX() * 0.75f + destination.centerX() * 0.25f,
                destination.left,
                destination.right,
                minOf(source.width(), source.height()) / 8f,
            )
            val pivotY = boundedCenter(
                source.centerY() * 0.75f + destination.centerY() * 0.25f,
                destination.top,
                destination.bottom,
                minOf(source.width(), source.height()) / 8f,
            )
            val minSrc = minOf(source.width(), source.height()).coerceAtLeast(1f)
            sourceX.target(pivotX, EjectSpring)
            sourceY.target(pivotY, EjectSpring)
            sourceWidth.target(minSrc, CollapseSpring)
            sourceHeight.target(minSrc, CollapseSpring)
            sourceScale.target(0.25f, EjectSpring)

            x.target(destination.centerX(), EjectSpring)
            y.target(destination.centerY(), EjectSpring)
            width.target(destination.width(), EjectSpring)
            height.target(destination.height(), EjectSpring)
            incomingScale.target(1f, EjectSpring)
            // Drive the corner radius toward the real destination radius from the first frame.
            // Targeting the full width here made the card become a pill or circle before its
            // bounds had expanded, then CorrectionDelay retargeted it 70 ms later and caused
            // the visible radius flash reported during detail-panel transitions.
            radiusX.target(destinationRadius, EjectSpring)
            radiusY.target(destinationRadius, EjectSpring)
            kick.target(kickAmount(-80f), KickSpring)
            sourceKick.target(0f, KickSpring)
            sourceContent.target(0f, EjectSpring)
            content.target(1f, EjectSpring)
            smoothing.target(0f, SmoothingReleaseSpring)
        } else {
            val diameter = initialIncomingDiameter()
            val baseSide = destination.width().coerceAtLeast(1f)
            val collapseScale = (diameter / baseSide).coerceAtLeast(0.02f)
            // 收回时菜单叶目标圆角向源卡片真实圆角对齐（避免宽/方卡片在收回途中短暂缩成正圆球）
            val collapseRawRadius = (sourceCornerRadius / collapseScale).coerceIn(destinationRadius, baseSide * 0.5f)
            x.target(source.centerX(), AbsorbSpring)
            y.target(source.centerY(), AbsorbSpring)
            width.target(baseSide, AbsorbSpring)
            height.target(baseSide, AbsorbSpring)
            incomingScale.target(collapseScale, AbsorbSpring)
            radiusX.target(collapseRawRadius, AbsorbSpring)
            radiusY.target(collapseRawRadius, AbsorbSpring)

            sourceX.target(source.centerX(), AbsorbSpring)
            sourceY.target(source.centerY(), AbsorbSpring)
            // 宽胶囊收回采用对称临界阻尼（已于独立模拟库实机验收），消除 sourceWidth * sourceScale 末段异常膨胀
            sourceWidth.target(source.width().coerceAtLeast(1f), AbsorbSizeSpring)
            sourceHeight.target(source.height().coerceAtLeast(1f), AbsorbSizeSpring)
            sourceScale.target(1f, AbsorbSourceScaleSpring)

            kick.target(kickAmount(-80f), KickSpring)
            sourceKick.target(kickAmount(40f), KickSpring)
            content.target(0f, AbsorbSpring)
            sourceContent.target(1f, AbsorbSpring)
            smoothing.target(20f * density, AbsorbSmoothingSpring)
        }
        calculateFrame()
    }

    fun advanceBy(seconds: Float): Boolean {
        if (!initialized) return true
        var remaining = seconds.coerceIn(0f, 0.05f)
        while (remaining > 0f) {
            applyTimelineActions()
            val nextAction = minOf(
                if (expanded && !correctionApplied) CorrectionDelay else Float.POSITIVE_INFINITY,
                if (!lensReleased) opticalReleaseDelay() else Float.POSITIVE_INFINITY,
                if (!portalBlurReleased) opticalReleaseDelay() else Float.POSITIVE_INFINITY,
                if (!expanded && !smoothingReleased) AbsorbSmoothingReleaseDelay else Float.POSITIVE_INFINITY,
                if (!expanded && !closingKickReleased) AbsorbEjecteeUnkickDelay else Float.POSITIVE_INFINITY,
                if (!expanded && !sourceKickReleased) AbsorbSourceUnkickDelay else Float.POSITIVE_INFINITY,
            )
            val step = minOf(remaining, (nextAction - elapsed).coerceAtLeast(0f))
            if (step <= 0f) {
                applyTimelineActions()
                break
            }
            for (spring in channels) {
                spring.advance(step, snapWhenSettled = expanded)
            }
            elapsed += step
            remaining -= step
        }
        applyTimelineActions()
        calculateFrame()
        val timelineFinished = smoothingReleased && (expanded || sourceKickReleased) && portalBlurReleased && lensReleased
        val settled = timelineFinished && (
            channels.all { it.isSettled } ||
                (!expanded && visuallyCollapsed())
            )
        if (settled) {
            for (spring in channels) spring.finish()
            calculateFrame()
        }
        return settled
    }

    private fun applyTimelineActions() {
        if (!portalBlurReleased && elapsed + 1e-6f >= opticalReleaseDelay()) {
            portalBlurReleased = true
            portalBlur.target(0f, BlurOutSpring)
        }
        if (!lensReleased && elapsed + 1e-6f >= opticalReleaseDelay()) {
            lensReleased = true
            lens.target(0f, if (expanded) EjectLensOffSpring else AbsorbLensOffSpring)
        }
        if (!expanded) {
            if (!closingKickReleased && elapsed + 1e-6f >= AbsorbEjecteeUnkickDelay) {
                closingKickReleased = true
                kick.target(0f, KickSpring)
            }
            if (!sourceKickReleased && elapsed + 1e-6f >= AbsorbSourceUnkickDelay) {
                sourceKickReleased = true
                sourceKick.target(0f, KickSpring)
            }
            if (!smoothingReleased && elapsed + 1e-6f >= AbsorbSmoothingReleaseDelay) {
                smoothingReleased = true
                smoothing.target(0f, SmoothingReleaseSpring)
            }
            return
        }
        if (!correctionApplied && elapsed + 1e-6f >= CorrectionDelay) {
            correctionApplied = true
            kick.target(0f, KickSpring)
        }
    }

    private fun visuallyCollapsed(): Boolean {
        if (!x.isSettled || !sourceScale.isSettled || !sourceWidth.isSettled || !sourceHeight.isSettled) return false
        return frame.contentProgress < 0.025f &&
            frame.sourceOpacity > 0.96f &&
            abs(kick.value) < 0.6f &&
            abs(sourceKick.value) < 0.6f &&
            frame.smoothing < 0.6f &&
            frame.lensProgress < 0.03f
    }

    private fun calculateFrame() {
        val progress = content.value.coerceIn(0f, 1f)
        val scaleIn = incomingScale.value.coerceAtLeast(0.001f)
        val w = (width.value * scaleIn).coerceAtLeast(1f)
        val h = (height.value * scaleIn).coerceAtLeast(1f)
        val left = x.value - w * 0.5f
        val top = y.value + kick.value * scaleIn - h * 0.5f
        frame.bounds.set(left, top, left + w, top + h)

        val srcScale = sourceScale.value.coerceAtLeast(0.01f)
        val sw = (sourceWidth.value * srcScale).coerceAtLeast(1f)
        val sh = (sourceHeight.value * srcScale).coerceAtLeast(1f)
        val scx = sourceX.value
        val scy = sourceY.value + sourceKick.value * srcScale
        frame.sourceLobe.set(scx - sw * 0.5f, scy - sh * 0.5f, scx + sw * 0.5f, scy + sh * 0.5f)
        val halfMin = minOf(sw, sh) * 0.5f
        val restingSrcR = sourceCornerRadius.coerceAtMost(halfMin)
        // 仅在缩得很小（srcScale < 0.6）时保持水滴圆润，回弹到原尺寸区间直接精准锁定原卡片真实圆角（如 28dp）
        val roundBlend = ((0.60f - srcScale) / 0.35f).coerceIn(0f, 1f)
        val srcRadius = restingSrcR + (halfMin - restingSrcR) * roundBlend
        frame.sourceRadiusX = srcRadius
        frame.sourceRadiusY = srcRadius

        val lensDimension = if (expanded) minOf(source.width(), source.height()) else minOf(destination.width(), destination.height())
        val lensFactor = lens.value.coerceIn(0f, 1f) * (lensDimension / (250f * density)).coerceAtMost(1f)
        val lensHeight = 75f * density * lensFactor

        frame.radiusX = (radiusX.value * scaleIn).coerceIn(0f, w * 0.5f)
        frame.radiusY = (radiusY.value * scaleIn).coerceIn(0f, h * 0.5f)
        frame.smoothing = smoothing.value.coerceAtLeast(0f)
        frame.contentProgress = progress
        frame.lensProgress = lens.value.coerceIn(0f, 1f)
        val srcAlpha = sourceContent.value.coerceIn(0f, 1f)
        frame.sourceOpacity = srcAlpha
        frame.sourceBlur = 4f * density * (1f - srcAlpha)
        val pb = portalBlur.value.coerceAtLeast(0f)
        val zoom = 1f + (portalZoomScale() - 1f) * pb
        frame.sourceZoom = zoom
        frame.contentBlur = 4f * density * (1f - progress)
        frame.contentZoom = zoom
        frame.portalBlur = 4f * density * pb
        frame.lensHeight = lensHeight
        frame.lensAmount = minOf(-lensHeight, -0.001f * density)
    }

    private fun initialIncomingDiameter(): Float {
        val maxTarget = maxOf(destination.width(), destination.height()).coerceAtLeast(1f)
        return (destination.width() * 0.5f * source.height() / maxTarget).coerceAtLeast(1f)
    }

    private fun boundedCenter(value: Float, start: Float, end: Float, inset: Float): Float {
        val minimum = start + inset
        val maximum = end - inset
        return if (minimum <= maximum) value.coerceIn(minimum, maximum) else start + (end - start) * 0.5f
    }

    private fun aligned(value: Float): Float {
        val pts = value / density
        return (if (pts < 0f) ceil(pts - 0.5f) else floor(pts + 0.5f)) * density
    }

    private fun kickAmount(points: Float): Float {
        val heightPts = destination.height() / density
        val heightFactor = ((heightPts - 60f) / 140f).coerceIn(0.5f, 1f)
        val anchorY = ((source.centerY() - destination.top) / destination.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
        return points * density * heightFactor * (2f * anchorY - 1f)
    }

    private fun opticalReleaseDelay(): Float = if (expanded) EjectOpticalReleaseDelay else AbsorbOpticalReleaseDelay

    private fun portalZoomScale(): Float {
        val heightFactor = ((portalZoomReferenceHeight / density - 215f) / 305f).coerceIn(0f, 1f)
        return 1.65f + (1.2f - 1.65f) * heightFactor
    }

    private companion object {
        const val GeometrySpeed = 0.7f
        const val CorrectionDelay = 0.1f * GeometrySpeed
        const val EjectOpticalReleaseDelay = 0.12f * GeometrySpeed
        const val AbsorbOpticalReleaseDelay = 0.1f * GeometrySpeed
        const val AbsorbEjecteeUnkickDelay = 0.1f * GeometrySpeed
        const val AbsorbSourceUnkickDelay = 0.15f * GeometrySpeed
        const val AbsorbSmoothingReleaseDelay = 0.1f * GeometrySpeed
        val CollapseSpring = GlasmioLiquidSpringSpec(1f, 0.3f * GeometrySpeed)
        val EjectSpring = GlasmioLiquidSpringSpec(0.75f, 0.5f * GeometrySpeed)
        val KickSpring = GlasmioLiquidSpringSpec(1f, 0.2f * GeometrySpeed)
        val BlurInSpring = GlasmioLiquidSpringSpec(1f, 0.3f * GeometrySpeed)
        val BlurOutSpring = GlasmioLiquidSpringSpec(0.8f, 0.45f * GeometrySpeed)
        val LensOnSpring = GlasmioLiquidSpringSpec(1f, 0.2f * GeometrySpeed)
        val EjectLensOffSpring = GlasmioLiquidSpringSpec(1f, 0.6f * GeometrySpeed)
        val AbsorbLensOffSpring = GlasmioLiquidSpringSpec(1f, 0.4f * GeometrySpeed)
        val AbsorbSpring = GlasmioLiquidSpringSpec(0.8f, 0.7f * GeometrySpeed)
        val AbsorbSizeSpring = GlasmioLiquidSpringSpec(1f, 0.42f * GeometrySpeed)
        val AbsorbSourceScaleSpring = GlasmioLiquidSpringSpec(0.95f, 0.55f * GeometrySpeed)
        val AbsorbSmoothingSpring = GlasmioLiquidSpringSpec(1f, 0.1f * GeometrySpeed)
        val SmoothingReleaseSpring = GlasmioLiquidSpringSpec(1f, 0.6f * GeometrySpeed)
    }
}

/** Choreographer 驱动的实时物理循环器，零掉帧、支持随时中途打断反向吸收。 */
internal class GlasmioMorphRunner(
    private val motion: GlasmioLiquidMorphMotion,
    private val onFrame: (GlasmioLiquidMorphFrame) -> Unit,
    private val onSettled: (expanded: Boolean) -> Unit,
) : Choreographer.FrameCallback {
    private var running = false
    private var lastFrameNanos = 0L
    private var closingElapsedSec = 0f

    fun animateTo(expand: Boolean) {
        if (!expand && running && !motion.expanded) return
        closingElapsedSec = 0f
        motion.retarget(expand)
        onFrame(motion.frame)
        if (!running) {
            running = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun cancel() {
        if (!running) return
        running = false
        closingElapsedSec = 0f
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastFrameNanos == 0L) 1f / 120f
        else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0.0001f, 0.05f)
        lastFrameNanos = frameTimeNanos
        val settled = motion.advanceBy(dt)
        if (!motion.expanded) closingElapsedSec += dt
        val hardDone = !motion.expanded && closingElapsedSec >= 0.65f
        onFrame(motion.frame)
        if (settled || hardDone) {
            running = false
            closingElapsedSec = 0f
            onSettled(motion.expanded)
        } else {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
}

// ============================================================================
// 1:1 移植 NEORUAA/Glasmio `LiquidMenuPortalShader`（AGSL 75dp 凸透镜折射 + 双叶 SDFUnion）
// ============================================================================

private const val GLASMIO_PORTAL_SHADER_AGSL = """
uniform shader content;
uniform float4 drawingBounds;
uniform float2 center;
uniform float2 halfSize;
uniform float2 cornerRadii;
uniform float secondaryEnabled;
uniform float2 secondaryCenter;
uniform float2 secondaryHalfSize;
uniform float2 secondaryRadii;
uniform float smoothing;
uniform float height;
uniform float amount;

float2 nativeGlassSafeNormal(float2 v) {
    return v / max(length(v), 0.000001);
}

float3 nativeGlassRoundedField(float2 point, float2 halfExtent, float2 radii, float normalMix) {
    if (min(abs(radii.x), abs(radii.y)) <= 0.000001) {
        float2 edge = abs(point) - halfExtent;
        float2 signs = float2(point.x < 0.0 ? -1.0 : 1.0, point.y < 0.0 ? -1.0 : 1.0);
        float2 normal = signs * (edge.x > edge.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        float2 oval = nativeGlassSafeNormal(float2(point.x, point.y * halfExtent.x / max(halfExtent.y, 0.000001)));
        return float3(max(edge.x, edge.y), nativeGlassSafeNormal(mix(normal, oval, normalMix)));
    }
    float2 r = max(abs(radii), float2(0.001));
    float radius = min(r.x, r.y);
    float2 inverseAxis = radius / r;
    float2 local = point * inverseAxis;
    float2 extent = halfExtent * inverseAxis;
    float expandedRadius = radius * 1.5286649465560913;
    float2 curvature = clamp(2.8915570351735034 -
        1.4457785175867517 * (extent * 2.0) / expandedRadius, 0.0, 1.0);
    float baseRadius = mix(expandedRadius, radius, max(curvature.x, curvature.y));
    float2 edge = abs(local) - extent;
    float2 circle = edge + baseRadius;
    float interior = min(max(circle.x, circle.y), 0.0);
    float2 z = max((edge + expandedRadius) / expandedRadius, 0.0);
    float largest = max(z.x, z.y);
    float t = largest > 0.0 ? clamp(min(z.x, z.y) / largest, 0.0, 1.0) : 0.0;
    float d = length(z);
    float polynomial = ((((-0.926054 * t + 3.15601) * t - 3.64122) * t +
        1.26803) * t + 0.268531) * t * t;
    float raw = d + 1.0 - 1.0 / (1.0 - polynomial * clamp(d, 0.0, 1.0));
    float alternate = 0.3458344340324402 +
        0.6541655659675598 * length(max(1.5286649465560913 * z - 0.528665, 0.0));
    float weight = clamp((z.y > z.x ? 1.0 : -1.0) * (t - 1.0) + 0.5, 0.0, 1.0);
    float corrected = mix(mix(raw, alternate, curvature.x), mix(raw, alternate, curvature.y), weight);
    float distance = interior + expandedRadius * float(half(corrected - 1.0));
    float2 positiveNormal = nativeGlassSafeNormal(max(circle, 0.0));
    if (positiveNormal.x + positiveNormal.y <= 0.0)
        positiveNormal = circle.x > circle.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
    float2 normal = positiveNormal * float2(local.x < 0.0 ? -1.0 : 1.0, local.y < 0.0 ? -1.0 : 1.0);
    float2 oval = nativeGlassSafeNormal(float2(local.x, local.y * extent.x / max(extent.y, 0.000001)));
    normal = nativeGlassSafeNormal(mix(normal, oval, normalMix));
    return float3(distance, normal * inverseAxis);
}

float3 liquidAnalyticFieldGradient(float2 point) {
    float3 a = nativeGlassRoundedField(point - center, halfSize, cornerRadii, 0.5);
    if (secondaryEnabled < 0.5) return a;
    float3 b = nativeGlassRoundedField(point - secondaryCenter, secondaryHalfSize, secondaryRadii, 0.5);
    float k = smoothing * clamp(0.5 - 0.5 * dot(a.yz, b.yz), 0.0, 1.0);
    if (k <= 0.000001) return a.x < b.x ? a : b;
    float h = clamp(0.5 + 0.5 * (a.x - b.x) / k, 0.0, 1.0);
    return float3(mix(a.x, b.x, h) - k * h * (1.0 - h), mix(a.yz, b.yz, h));
}

half4 main(float2 coord) {
    if (coord.x < drawingBounds.x || coord.y < drawingBounds.y ||
        coord.x > drawingBounds.z || coord.y > drawingBounds.w) return half4(0.0);
    float3 field = liquidAnalyticFieldGradient(coord);
    float inside = -field.x;
    float aa = max(abs(field.y) + abs(field.z), 0.0001);
    float coverage = inside < -5.0 ? 0.0 : clamp(inside / aa + 0.5, 0.0, 1.0);
    if (coverage < 0.0039215686) return half4(0.0);
    float t = clamp(inside / max(height, 0.0001), 0.0, 1.0);
    float profile = sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
    float innerAA = clamp((height - inside) / aa + 0.5, 0.0, 1.0);
    return content.eval(coord + amount * field.yz * (1.0 - profile) * innerAA) * half(coverage);
}
"""

private val glasmioBlurActive = java.util.WeakHashMap<View, Boolean>()

/** Android 12+ 原生 GPU RenderEffect 动态高斯模糊，半径小于 0.5px 时自动清除。 */
internal fun applyGlasmioBlurEffect(view: View, radiusPx: Float) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val clamped = radiusPx.coerceIn(0f, 36f)
    if (clamped < 0.5f) {
        if (glasmioBlurActive.remove(view) == true) {
            view.setRenderEffect(null)
        }
    } else {
        glasmioBlurActive[view] = true
        view.setRenderEffect(RenderEffect.createBlurEffect(clamped, clamped, Shader.TileMode.CLAMP))
    }
}

/**
 * 1:1 复刻 `LiquidMenuMorphSurface` 的门户光学透镜 + 高斯模糊串联效果：
 * 先对内容执行 `portalBlur` 高斯模糊，再经 `LiquidMenuPortalShader` 按双叶 SDF 轮廓做 `75dp` 凸透镜折射变形。
 */
internal class GlasmioPortalLensEffect {
    private val shader: RuntimeShader? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(GLASMIO_PORTAL_SHADER_AGSL) }.getOrNull()
    } else null
    private var active = false

    fun apply(
        view: View,
        incomingLocal: RectF,
        radiusX: Float,
        radiusY: Float,
        secondaryLocal: RectF?,
        secondaryRadiusX: Float,
        secondaryRadiusY: Float,
        smoothing: Float,
        lensHeight: Float,
        lensAmount: Float,
        portalBlur: Float,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val hasLens = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shader != null && lensHeight > 0.5f
        val hasBlur = portalBlur > 0.5f
        if (!hasLens && !hasBlur) {
            clear(view)
            return
        }
        if (!hasLens) {
            active = true
            val clamped = portalBlur.coerceIn(0.5f, 36f)
            view.setRenderEffect(RenderEffect.createBlurEffect(clamped, clamped, Shader.TileMode.CLAMP))
            return
        }
        val s = shader!!
        val sec = secondaryLocal ?: incomingLocal
        val left = if (secondaryLocal != null) minOf(incomingLocal.left, secondaryLocal.left) else incomingLocal.left
        val top = if (secondaryLocal != null) minOf(incomingLocal.top, secondaryLocal.top) else incomingLocal.top
        val right = if (secondaryLocal != null) maxOf(incomingLocal.right, secondaryLocal.right) else incomingLocal.right
        val bottom = if (secondaryLocal != null) maxOf(incomingLocal.bottom, secondaryLocal.bottom) else incomingLocal.bottom
        val pad = smoothing * 0.35f + 2f
        s.setFloatUniform("drawingBounds", left - pad, top - pad, right + pad, bottom + pad)
        s.setFloatUniform("center", incomingLocal.centerX(), incomingLocal.centerY())
        s.setFloatUniform("halfSize", (incomingLocal.width() * 0.5f).coerceAtLeast(1f), (incomingLocal.height() * 0.5f).coerceAtLeast(1f))
        s.setFloatUniform("cornerRadii", radiusX.coerceAtLeast(0.5f), radiusY.coerceAtLeast(0.5f))
        s.setFloatUniform("secondaryEnabled", if (secondaryLocal != null && smoothing > 0.5f) 1f else 0f)
        s.setFloatUniform("secondaryCenter", sec.centerX(), sec.centerY())
        s.setFloatUniform("secondaryHalfSize", (sec.width() * 0.5f).coerceAtLeast(1f), (sec.height() * 0.5f).coerceAtLeast(1f))
        s.setFloatUniform("secondaryRadii", secondaryRadiusX.coerceAtLeast(0.5f), secondaryRadiusY.coerceAtLeast(0.5f))
        s.setFloatUniform("smoothing", smoothing.coerceAtLeast(0f))
        s.setFloatUniform("height", lensHeight)
        s.setFloatUniform("amount", lensAmount)
        val warp = RenderEffect.createRuntimeShaderEffect(s, "content")
        val finalEffect = if (hasBlur) {
            val clamped = portalBlur.coerceIn(0.5f, 36f)
            val blur = RenderEffect.createBlurEffect(clamped, clamped, Shader.TileMode.DECAL)
            RenderEffect.createChainEffect(warp, blur)
        } else warp
        active = true
        view.setRenderEffect(finalEffect)
    }

    fun clear(view: View) {
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            view.setRenderEffect(null)
        }
    }
}

// ============================================================================
// 1:1 移植 NEORUAA/Glasmio `MenuPanelMotion.kt`（菜单拖拽果冻拉伸与松手 Q 弹回晃）
// ============================================================================

internal class GlasmioMenuPanelFlex(
    private val view: View,
    private val density: Float,
    private val pivotFractionY: Float = 0f,
    private val pivotOverrideX: Float? = null,
    private val pivotOverrideY: Float? = null,
    private val boundsWidth: Float? = null,
    private val boundsHeight: Float? = null,
) : Choreographer.FrameCallback {
    private val scaleX = GlasmioLiquidSpring(0.0002f, 0.002f)
    private val scaleY = GlasmioLiquidSpring(0.0002f, 0.002f)
    private val translationX = GlasmioLiquidSpring(0.1f * density, density)
    private val translationY = GlasmioLiquidSpring(0.1f * density, density)
    private val verticalTracking = GlasmioLiquidSpring(0.1f * density, density)
    private val channels = arrayOf(scaleX, scaleY, translationX, translationY)

    private var active = false
    private var dragging = false
    private var originX = 0f
    private var originY = 0f
    private var currentX = 0f
    private var currentY = 0f
    private var lastFrameNanos = 0L

    fun onTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                originX = event.rawX
                originY = event.rawY
                currentX = originX
                currentY = originY
                verticalTracking.reset(0f)
                retarget()
                ensureRunning()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return
                currentX = event.rawX
                currentY = event.rawY
                verticalTracking.target(currentY - originY, PulseSpring)
                retarget()
                ensureRunning()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return
                dragging = false
                verticalTracking.reset(0f)
                retarget()
                ensureRunning()
            }
        }
    }

    fun cancel() {
        if (active) {
            active = false
            Choreographer.getInstance().removeFrameCallback(this)
        }
        dragging = false
        for (c in channels) c.reset(0f)
        verticalTracking.reset(0f)
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
    }

    private fun ensureRunning() {
        if (!active) {
            active = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun retarget() {
        val w = (boundsWidth ?: view.width.toFloat()).coerceAtLeast(1f)
        val h = (boundsHeight ?: view.height.toFloat()).coerceAtLeast(1f)
        var targetSx = 1f
        var targetSy = 1f
        var targetTx = 0f
        var targetTy = 0f
        if (dragging) {
            val tx = currentX - originX
            val ty = currentY - originY
            fun stretch(distance: Float, dimension: Float): Float =
                if (distance == 0f) 0f
                else (abs(distance) / dimension * 40f * density) / (6000f * density)
            fun soften(s: Float): Float {
                val edge = s.coerceIn(0.9f, 1.1f)
                val shoulder = 0.2f / 3f
                return edge + shoulder * tanh((s - edge) * 0.55f / shoulder)
            }
            val dx = stretch(tx, w)
            val dy = stretch(ty, h)
            val pivotDir = 1f - 2f * pivotFractionY
            val pulse = verticalTracking.velocity * pivotDir / (8000f * density)
            val verticalPulse = pulse * 32f * density
            targetSx = soften((1f + dx - dy) * (1f - pulse * 50f * density / w))
            targetSy = soften((1f + dy - dx) * (1f + verticalPulse / h))
            targetTx = w * dx * sign(tx)
            targetTy = h * dy * sign(ty) + verticalPulse * pivotDir * 0.7f
        }
        val spring = if (dragging) TrackingSpring else ReleaseSpring
        scaleX.target(targetSx - 1f, spring, RetargetImpulse)
        scaleY.target(targetSy - 1f, spring, RetargetImpulse)
        translationX.target(targetTx, spring, RetargetImpulse)
        translationY.target(targetTy, spring, RetargetImpulse)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active) return
        val dt = if (lastFrameNanos == 0L) 1f / 120f else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
        lastFrameNanos = frameTimeNanos
        verticalTracking.advance(dt)
        retarget()
        for (c in channels) c.advance(dt)
        applyToView()
        if (!dragging && channels.all { it.isSettled } && verticalTracking.isSettled) {
            for (c in channels) c.finish()
            applyToView()
            active = false
        } else {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun applyToView() {
        val w = view.width.coerceAtLeast(1).toFloat()
        val h = view.height.coerceAtLeast(1).toFloat()
        view.pivotX = pivotOverrideX ?: (w * 0.5f)
        view.pivotY = pivotOverrideY ?: (h * pivotFractionY)
        val sx = 1f + scaleX.value
        val sy = 1f + scaleY.value
        view.scaleX = sx
        view.scaleY = sy
        view.translationX = translationX.value * sx
        view.translationY = translationY.value * sy
    }

    private companion object {
        const val RetargetImpulse = 0.016f
        val TrackingSpring = GlasmioLiquidSpringSpec(0.5f, 0.15f)
        val ReleaseSpring = GlasmioLiquidSpringSpec(0.5f, 0.60f)
        val PulseSpring = GlasmioLiquidSpringSpec(0.548f, 0.574f)
    }
}

// ============================================================================
// 1:1 移植 NEORUAA/Glasmio `InteractiveHighlight` + `applyGlassDragScale`
// ============================================================================

private class GlasmioPressHighlightDrawable(
    private val cornerRadiusPx: Float,
) : Drawable() {
    var touchX = 0f
    var touchY = 0f
    var glowProgress = 0f
    var dissipation = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val boundsF = RectF()

    override fun draw(canvas: Canvas) {
        val g = glowProgress.coerceIn(0f, 1f)
        if (g <= 0.005f) return
        val b = bounds
        if (b.isEmpty) return
        boundsF.set(b)
        val w = boundsF.width()
        val h = boundsF.height()
        val baseRadius = maxOf(w, h) * (0.68f + 0.35f * dissipation.coerceIn(0f, 1f))
        val cx = touchX.coerceIn(0f, w)
        val cy = touchY.coerceIn(0f, h)

        val centerAlpha = (0x52 * g).toInt().coerceIn(0, 255)
        val midAlpha = (0x24 * g).toInt().coerceIn(0, 255)
        paint.shader = RadialGradient(
            cx,
            cy,
            baseRadius.coerceAtLeast(1f),
            intArrayOf(
                (centerAlpha shl 24) or 0x00FFFFFF,
                (midAlpha shl 24) or 0x00FFFFFF,
                0x00FFFFFF,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )

        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(boundsF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        canvas.clipPath(clipPath)
        canvas.drawRect(boundsF, paint)
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 1:1 复刻 Glasmio `InteractiveHighlight` + `GlassSurface.applyGlassDragScale`：
 * - 用 Choreographer 驱动 5 个真实二阶阻尼弹簧（pressProgress / offsetX / offsetY / glow / dissipation）；
 * - 按下以 damping=0.5, stiffness=300f 弹润抬起并随手指拖动果冻拉伸偏移，松手时带着惯性速度 Q 弹回晃；
 * - 径向柔光以 stiffness=3947.84f 瞬时点亮，松手以 stiffness=157.91f 向四周扩散消散。
 */
internal fun attachGlasmioPressFeedback(
    view: View,
    cornerRadiusPx: Float,
    pressScale: Float = 1.045f,
) {
    val density = view.resources.displayMetrics.density
    val highlight = GlasmioPressHighlightDrawable(cornerRadiusPx)
    view.foreground = highlight

    val pressSpringSpec = GlasmioLiquidSpringSpec.fromStiffness(0.5f, 300f)
    val glowInSpec = GlasmioLiquidSpringSpec.fromStiffness(1.0f, 3947.8418f)
    val glowOutSpec = GlasmioLiquidSpringSpec.fromStiffness(1.0f, 157.91367f)

    val pressProgress = GlasmioLiquidSpring(0.001f, 0.01f)
    val offsetX = GlasmioLiquidSpring(0.1f, 1f)
    val offsetY = GlasmioLiquidSpring(0.1f, 1f)
    val glowProgress = GlasmioLiquidSpring(0.001f, 0.01f)
    val dissipation = GlasmioLiquidSpring(0.001f, 0.01f)
    val allSprings = arrayOf(pressProgress, offsetX, offsetY, glowProgress, dissipation)

    var downX = 0f
    var downY = 0f
    var pressed = false
    var running = false
    var lastNanos = 0L

    val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastNanos == 0L) 1f / 120f else ((frameTimeNanos - lastNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
            lastNanos = frameTimeNanos
            for (s in allSprings) s.advance(dt)

            // 1:1 复刻 GlassSurface.kt `applyGlassDragScale`（允许过冲以产生真实 Q 弹回晃）
            val w = view.width.coerceAtLeast(1).toFloat()
            val h = view.height.coerceAtLeast(1).toFloat()
            val maxDim = maxOf(w, h)
            val minDim = minOf(w, h)
            val lift = maxOf((pressScale - 1f), (4f * density) / h)
            val baseScale = 1f + lift * pressProgress.value
            val ox = offsetX.value
            val oy = offsetY.value
            view.pivotX = w * 0.5f
            view.pivotY = h * 0.5f
            view.translationX = minDim * tanh(0.05f * ox / minDim)
            view.translationY = minDim * tanh(0.05f * oy / minDim)
            val maxDragScale = (4f * density) / h
            val angle = atan2(oy, ox)
            view.scaleX = baseScale + maxDragScale * abs(cos(angle) * ox / maxDim) * (w / h).coerceAtMost(1f)
            view.scaleY = baseScale + maxDragScale * abs(sin(angle) * oy / maxDim) * (h / w).coerceAtMost(1f)

            highlight.glowProgress = glowProgress.value
            highlight.dissipation = dissipation.value
            view.invalidate()

            if (!pressed && allSprings.all { it.isSettled }) {
                for (s in allSprings) s.finish()
                view.scaleX = 1f
                view.scaleY = 1f
                view.translationX = 0f
                view.translationY = 0f
                highlight.glowProgress = 0f
                highlight.dissipation = 0f
                view.invalidate()
                running = false
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    fun startLoop() {
        if (!running) {
            running = true
            lastNanos = 0L
            Choreographer.getInstance().postFrameCallback(callback)
        }
    }

    view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) {
            if (running) {
                running = false
                Choreographer.getInstance().removeFrameCallback(callback)
            }
        }
    })

    view.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                downX = event.x
                downY = event.y
                highlight.touchX = downX
                highlight.touchY = downY
                pressProgress.target(1f, pressSpringSpec)
                glowProgress.target(1f, glowInSpec)
                dissipation.reset(0f)
                offsetX.reset(0f)
                offsetY.reset(0f)
                startLoop()
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressed) {
                    highlight.touchX = event.x
                    highlight.touchY = event.y
                    offsetX.reset(event.x - downX)
                    offsetY.reset(event.y - downY)
                    startLoop()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pressed) {
                    pressed = false
                    pressProgress.target(0f, pressSpringSpec)
                    glowProgress.target(0f, glowOutSpec)
                    dissipation.target(1f, glowOutSpec)
                    offsetX.target(0f, pressSpringSpec)
                    offsetY.target(0f, pressSpringSpec)
                    startLoop()
                }
            }
        }
        false
    }
}
