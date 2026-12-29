// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.RenderNode
import android.view.View
import android.widget.ImageView
import io.github.libxposed.api.XposedInterface.ExceptionMode
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/** Owns the background draw slot and suspends the corresponding native material while claimed. */
internal class ControlCenterGlassBackgrounds(private val module: HyperSystemUiModule) {
    private class Effect(val viewField: Field, val nodeSetter: Method, val off: Any)
    private class Claim(
        val node: RenderNode,
        val nativeValues: Array<Any?>,
        val restoreWillNotDraw: Boolean,
        val replaceImage: Boolean,
        val foreground: ((Canvas) -> Unit)?,
        val render: (Canvas) -> Boolean,
        val row: RowFace?,
    )

    // The ROM draws this private drawable inside its own animation bounds and stack clip.
    // Substitute it only during onDraw so setters and ripple/tint state keep their original object.
    private class RowFace(val drawFace: (Canvas, Rect, Int) -> Boolean) : Drawable() {
        var stock: Drawable? = null
        override fun draw(canvas: Canvas) {
            val original = stock ?: return
            original.bounds = bounds
            if (!drawFace(canvas, bounds, original.alpha)) original.draw(canvas)
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun installNotificationDraw(clazz: Class<*>) {
        val field = clazz.getDeclaredField("mBackground").apply { isAccessible = true }
        val onDraw = clazz.getDeclaredMethod("onDraw", Canvas::class.java)
        module.hookDeoptimized(onDraw).setExceptionMode(ExceptionMode.PROTECTIVE)
            .setId("fixed-glass:notification-row-face").intercept { chain ->
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                val face = claims[view]?.row ?: return@intercept chain.proceed()
                val canvas = chain.getArg(0) as Canvas
                if (!canvas.isHardwareAccelerated || face.stock != null) return@intercept chain.proceed()
                val stock = field.get(view) as? Drawable ?: return@intercept chain.proceed()
                face.stock = stock
                field.set(view, face)
                try { chain.proceed() } finally {
                    field.set(view, stock)
                    face.stock = null
                }
            }
    }

    private val claims = ConcurrentHashMap<View, Claim>()
    private val nodes = ConcurrentHashMap<RenderNode, Claim>()
    private lateinit var effects: List<Effect>
    private lateinit var getRenderNode: Method
    private var installed = false

    fun prepare() {
        if (!installed) install()
    }

    fun claim(view: View, replaceImage: Boolean, foreground: ((Canvas) -> Unit)? = null, rowDraw: ((Canvas, Rect, Int) -> Boolean)? = null, render: (Canvas) -> Boolean) {
        if (claims.containsKey(view)) return
        if (!installed) install()
        val node = getRenderNode.invoke(view) as RenderNode
        val initial = Array(effects.size) { index -> effects[index].viewField.get(view) }
        val claim = Claim(node, initial, view.willNotDraw(), replaceImage, foreground, render, rowDraw?.let(::RowFace))
        // Leave the drawable and View fields intact for the vendor's outline and state code.
        var applied = 0
        try {
            effects.forEach { effect ->
                effect.nodeSetter.invoke(node, effect.off)
                applied++
            }
            nodes[node] = claim
            claims[view] = claim
            if (claim.restoreWillNotDraw) view.setWillNotDraw(false)
        } catch (error: Exception) {
            nodes.remove(node)
            claims.remove(view)
            for (index in 0 until applied) {
                effects[index].nodeSetter.invoke(node, initial[index])
            }
            if (claim.restoreWillNotDraw) view.setWillNotDraw(true)
            throw error
        }
        view.invalidate()
    }

    fun release(view: View) {
        val claim = claims.remove(view) ?: return
        nodes.remove(claim.node)
        synchronized(claim) {
            effects.forEachIndexed { index, effect ->
                effect.nodeSetter.invoke(claim.node, claim.nativeValues[index])
            }
        }
        if (claim.restoreWillNotDraw) view.setWillNotDraw(true)
        view.invalidate()
    }

    private fun install() {
        val view = View::class.java
        val canvas = Canvas::class.java
        val drawBackground = view.getDeclaredMethod("drawBackground", canvas)
        val draw = view.getMethod("draw", canvas)
        val imageDraw = ImageView::class.java.getDeclaredMethod("onDraw", canvas)
        getRenderNode = view.getMethod("getRenderNode")
        val effectSpecs = listOf(
            Triple("mMaterialType", "setMiViewMaterialType", "setMiViewMaterialType"),
            Triple("mBackgroundBlurMode", "setBackgroundBlurMode", "setMiBackgroundBlurMode"),
            Triple("mViewBlurMode", "setViewBlurMode", "setMiViewBlurMode"),
            Triple("mNeedPassWindowBlur", "setPassWindowBlurEnabled", "setPassWindowBlurEnabled"),
            Triple("mMixEffectEnabled", "setMixEffectEnabled", "setMixEffectEnabled"),
        )
        val viewSetters = mutableListOf<Method>()
        effects = effectSpecs.map { (fieldName, nodeSetter, viewSetter) ->
            val field = view.getDeclaredField(fieldName).apply { isAccessible = true }
            viewSetters += view.getMethod(viewSetter, field.type)
            Effect(
                field,
                RenderNode::class.java.getMethod(nodeSetter, field.type),
                if (field.type == Boolean::class.javaPrimitiveType) false else 0,
            )
        }

        // These callers may otherwise bypass the hook through an ART-inlined copy.
        module.deoptimize(draw)
        effects.forEachIndexed { index, effect ->
            module.hookDeoptimized(effect.nodeSetter).setExceptionMode(ExceptionMode.PROTECTIVE)
                .setId("control-center:glass-exclusive:" + effect.nodeSetter.name)
                .intercept { chain ->
                    val node = chain.thisObject as? RenderNode ?: return@intercept chain.proceed()
                    val current = nodes[node] ?: return@intercept chain.proceed()
                    // The View setters use this return value to update their logical mode.
                    synchronized(current) {
                        val requested = chain.getArg(0)
                        val changed = current.nativeValues[index] != requested
                        current.nativeValues[index] = requested
                        changed
                    }
                }
            module.deoptimize(viewSetters[index])
        }
        module.hookDeoptimized(drawBackground).setExceptionMode(ExceptionMode.PROTECTIVE)
            .setId("control-center:glass-background").intercept { chain ->
                val target = chain.thisObject as? View ?: return@intercept chain.proceed()
                val current = claims[target] ?: return@intercept chain.proceed()
                val drawing = chain.getArg(0) as Canvas
                if (!drawing.isHardwareAccelerated) return@intercept chain.proceed()
                if (current.row != null) return@intercept null
                val save = drawing.save()
                val rendered = try {
                    drawing.translate(target.scrollX.toFloat(), target.scrollY.toFloat())
                    current.render(drawing)
                } finally {
                    drawing.restoreToCount(save)
                }
                if (rendered) null else {
                    release(target)
                    chain.proceed()
                }
            }
        module.hookDeoptimized(imageDraw).setExceptionMode(ExceptionMode.PROTECTIVE)
            .setId("control-center:glass-button-background-image").intercept { chain ->
                val target = chain.thisObject as? View ?: return@intercept chain.proceed()
                val current = claims[target]
                val canvas = chain.getArg(0) as Canvas
                if (current == null || !canvas.isHardwareAccelerated) return@intercept chain.proceed()
                when {
                    current.replaceImage -> null
                    current.foreground != null -> { current.foreground.invoke(canvas); null }
                    else -> chain.proceed()
                }
            }
        installed = true
    }
}
