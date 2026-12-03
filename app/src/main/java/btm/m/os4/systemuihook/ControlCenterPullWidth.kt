// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.animation.ValueAnimator
import android.graphics.Path
import android.graphics.Matrix
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import btm.m.os4.systemuihook.hypermusiccover.Xp
import java.lang.ref.WeakReference

/** Couple the grid width to the ROM's already damped first-row displacement. */
internal class ControlCenterPullWidth {
    private val transform = Matrix()
    private var controller: WeakReference<Any>? = null
    private var grid: WeakReference<View>? = null
    private var applied = 1f

    private var released = false
    private var recovery: ValueAnimator? = null
    // At 30 fps the grid keeps narrowing for 2–3 frames after the vertical
    // peak. The middle of the return is fastest, followed by a shallow tail.
    private val recoveryCurve = PathInterpolator(Path().apply {
        moveTo(0f, 0f)
        cubicTo(.055f, -.044f, .12f, -.066f, .20f, -.066f)
        cubicTo(.35f, -.066f, .45f, .32f, .56f, .53f)
        cubicTo(.72f, .86f, .84f, 1f, 1f, 1f)
    })

    fun beginDrag() {
        if (!released) return
        released = false
        recovery?.cancel()
        recovery = null
    }

    fun release(owner: Any?) {
        if (released || owner == null || controller?.get() !== owner || applied == 1f) return
        val target = grid?.get() ?: return
        released = true
        recovery = ValueAnimator.ofFloat(applied, 1f).apply {
            duration = 430L
            interpolator = recoveryCurve
            addUpdateListener { applyScale(target, it.animatedValue as Float) }
            start()
        }
    }

    fun update(owner: Any?, displacement: Float) {
        if (owner == null || !displacement.isFinite()) return
        if (controller?.get() !== owner) reset()
        if (released) return
        if (displacement <= 0f && applied == 1f) return

        var target = grid?.get()
        if (target == null || !target.isAttachedToWindow) {
            reset()
            val root = Xp.tryCallNoArgMethod(owner, "getView") as? ViewGroup ?: return
            target = (0 until root.childCount).asSequence().map(root::getChildAt).firstOrNull { child ->
                child.id != View.NO_ID && runCatching {
                    child.resources.getResourceEntryName(child.id)
                }.getOrNull() == "main_panel_container"
            } ?: return
            grid = WeakReference(target)
            controller = WeakReference(owner)
        }
        val width = target.width
        if (width <= 0) return
        val pull = displacement.coerceAtLeast(0f)
        val scale = 1f - 0.046f * pull / (width * 0.25f + pull)
        applyScale(target, scale)
    }

    private fun applyScale(target: View, scale: Float) {
        if (scale == applied) return
        applied = scale
        transform.setScale(scale, 1f, target.width * 0.5f, 0f)
        target.animationMatrix = if (scale == 1f) null else transform
    }

    fun reset() {
        beginDrag()
        if (applied != 1f) grid?.get()?.animationMatrix = null
        applied = 1f
        grid = null
        controller = null
    }
}
