// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.view.View

/** Background-only views in the notification window; their parent owns input and animations. */
internal open class FixedGlassFace(context: Context, val slot: SoftGlassSlot) : View(context) {
    var fixedGlassEnabled = true
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }
}
