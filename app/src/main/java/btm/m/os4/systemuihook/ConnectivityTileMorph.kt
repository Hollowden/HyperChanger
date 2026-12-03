// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Moves the actual glass tile. Its slot in the grid keeps the same measured size. */
internal class ConnectivityTileMorph(
    private val tile: FrameLayout,
    private val host: FrameLayout,
    private val menu: View,
    private val menuWidth: Int,
    private val menuHeight: Int,
    private val dismiss: () -> Unit,
    private val finished: () -> Unit,
) {
    private val parent = tile.parent as ViewGroup
    private val slot = View(tile.context)
    private val index = parent.indexOfChild(tile)
    private val slotParams = tile.layoutParams
    private val originalOutline = tile.outlineProvider
    private val face = List(tile.childCount) { tile.getChildAt(it) }
    private val size = tile.width
    private val surfaceHost = FrameLayout(tile.context)
    private val position = IntArray(2).also(tile::getLocationInWindow)
    private val origin = IntArray(2).also(host::getLocationInWindow)
    private val x = position[0] - origin[0]
    private val y = position[1] - origin[1]
    private val menuX = (if (x + size / 2 > host.width / 2) x + size - menuWidth else x)
        .coerceIn(0, host.width - menuWidth)
    private val startRadius = Outline().also { originalOutline?.getOutline(tile, it) }.radius.coerceAtLeast(0f)
    private var radius = startRadius
    private var progress = 0f
    private var animator: ValueAnimator? = null
    private var restored = false

    fun open() {
        parent.removeView(tile)
        parent.addView(slot, index, slotParams)
        host.addView(surfaceHost, FrameLayout.LayoutParams(-1, -1))
        surfaceHost.setOnClickListener { dismiss() }
        surfaceHost.addView(tile, FrameLayout.LayoutParams(size, size))
        tile.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        tile.addView(menu, FrameLayout.LayoutParams(menuWidth, menuHeight))
        frame(0f)
        animateTo(1f)
    }

    fun close(immediate: Boolean) {
        if (restored) return
        if (immediate) {
            animator?.removeAllListeners()
            animator?.cancel()
            restore()
        } else animateTo(0f)
    }

    private fun animateTo(target: Float) {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = (340 * kotlin.math.abs(target - progress)).toLong()
            addUpdateListener { frame(it.animatedValue as Float) }
            if (target == 0f) addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = restore()
            })
            start()
        }
    }

    private fun frame(value: Float) {
        progress = value
        val first = (value / .38f).coerceIn(0f, 1f)
        val second = ((value - .38f) / .62f).coerceIn(0f, 1f)
        val diameter = size * .78f
        fun dimension(start: Float, middle: Float, end: Float) =
            start + (middle - start) * first + (end - middle) * second
        val lp = tile.layoutParams as FrameLayout.LayoutParams
        lp.width = dimension(size.toFloat(), diameter, menuWidth.toFloat()).roundToInt()
        lp.height = dimension(size.toFloat(), diameter, menuHeight.toFloat()).roundToInt()
        lp.leftMargin = dimension(x.toFloat(), x + (size - diameter) / 2, menuX.toFloat()).roundToInt()
        lp.topMargin = dimension(y.toFloat(), y + (size - diameter) / 2, y.toFloat()).roundToInt()
        tile.layoutParams = lp
        radius = dimension(startRadius, diameter / 2, size * .19f)
        tile.invalidateOutline()
        for (child in face) {
            child.alpha = 1f - first
            child.visibility = if (first < 1f) View.VISIBLE else View.INVISIBLE
        }
        menu.alpha = second
        menu.visibility = if (second > 0f) View.VISIBLE else View.INVISIBLE
    }

    private fun restore() {
        if (restored) return
        restored = true
        tile.removeView(menu)
        surfaceHost.removeView(tile)
        host.removeView(surfaceHost)
        parent.removeView(slot)
        tile.outlineProvider = originalOutline
        for (child in face) {
            child.alpha = 1f
            child.visibility = View.VISIBLE
        }
        parent.addView(tile, index, slotParams)
        finished()
    }
}
