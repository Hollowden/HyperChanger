// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.view.View
import java.util.WeakHashMap

/** Main-thread bridge between MediaPanelAnimator progress and the native glass surface. */
internal object ControlCenterMediaMorphRuntime {
    private val progressByContent = WeakHashMap<View, Float>()

    @Synchronized
    fun update(content: View, progress: Float) {
        progressByContent[content] = progress.coerceIn(0f, 1f)
    }

    @Synchronized
    fun progressFor(view: View): Float? {
        var current: View? = view
        while (current != null) {
            progressByContent[current]?.let { return it }
            current = current.parent as? View
        }
        return null
    }

    @Synchronized
    fun clear(content: View) {
        progressByContent.remove(content)
    }

    /** Clear only the animation state that scheduled this cleanup. A new expand/collapse
     * animation may start before the old 180 ms grace period expires. */
    @Synchronized
    fun clearIf(content: View, expectedProgress: Float) {
        val current = progressByContent[content] ?: return
        if (kotlin.math.abs(current - expectedProgress.coerceIn(0f, 1f)) < 0.001f) {
            progressByContent.remove(content)
        }
    }
}
