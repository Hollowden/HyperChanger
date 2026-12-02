// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.view.View
import android.view.animation.DecelerateInterpolator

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
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
    content.animate()
        .scaleX(.90f)
        .scaleY(.90f)
        .translationX(deltaX)
        .translationY(deltaY)
        .setDuration(150L)
        .setInterpolator(DecelerateInterpolator())
        .start()
    overlay.animate()
        .alpha(0f)
        .setDuration(150L)
        .withEndAction(finish)
        .start()
}
