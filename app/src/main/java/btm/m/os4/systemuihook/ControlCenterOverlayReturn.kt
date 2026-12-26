// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.view.View
import android.view.animation.PathInterpolator

private val overlayReturnInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

/** The shared exit animation for expanded Control Center content. */
internal fun animateControlCenterOverlayReturn(
    mainPanel: View?,
    overlay: View,
    content: View,
    deltaX: Float,
    deltaY: Float,
    scaleMainPanel: Boolean = true,
    finish: () -> Unit,
) {
    overlay.animate().cancel()
    content.animate().cancel()
    mainPanel?.let {
        it.animate().cancel()
        it.visibility = View.VISIBLE
        val reveal = it.animate().alpha(1f)
        if (scaleMainPanel) reveal.scaleX(1f).scaleY(1f)
        reveal
            .setDuration(200L)
            .setInterpolator(overlayReturnInterpolator)
            .start()
    }
    content.animate()
        .scaleX(.88f)
        .scaleY(.88f)
        .translationX(deltaX)
        .translationY(deltaY)
        .setDuration(200L)
        .setInterpolator(overlayReturnInterpolator)
        .start()
    overlay.animate()
        .alpha(0f)
        .setDuration(180L)
        .setInterpolator(overlayReturnInterpolator)
        .withEndAction(finish)
        .start()
}
