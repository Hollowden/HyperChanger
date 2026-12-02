// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.core.graphics.PathParser
import io.github.libxposed.service.XposedService
import org.json.JSONObject

internal const val KEY_CC_FOCUS_MODE_ENABLED = "control_center_focus_mode_enabled"
private const val OLD_MODE_LIST = "control_center_focus_mode_list_v2"
private const val OLD_ACTIVE_MODE = "control_center_focus_mode_active_id"

internal fun completeControlCenterFocusModePreset(values: JSONObject) {
    values.remove(OLD_MODE_LIST)
    values.remove(OLD_ACTIVE_MODE)
    if (!values.has(KEY_CC_FOCUS_MODE_ENABLED)) {
        values.put(KEY_CC_FOCUS_MODE_ENABLED, JSONObject().put("type", "boolean").put("value", true))
    }
}

internal class ControlCenterFocusModeSettingsStore(context: Context) {
    private val local = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    val enabled get() = local.getBoolean(KEY_CC_FOCUS_MODE_ENABLED, true)

    fun syncRemote(service: XposedService) {
        write(local, enabled)
        write(service.getRemotePreferences(REMOTE_PREFERENCE_GROUP), enabled)
    }

    fun update(service: XposedService?, enabled: Boolean) {
        write(local, enabled)
        service?.let { write(it.getRemotePreferences(REMOTE_PREFERENCE_GROUP), enabled) }
    }

    private fun write(p: SharedPreferences, enabled: Boolean) {
        p.edit().putBoolean(KEY_CC_FOCUS_MODE_ENABLED, enabled)
            .remove(OLD_MODE_LIST).remove(OLD_ACTIVE_MODE).apply()
    }
}

internal object CcFocusIcons {
    private const val ARROW_UP_DOWN_PATH =
        "M2.397 4.7384 L4.5688 2.5665 L5.0075 2.1278 L5.4266 2.5469 L7.5985 4.7187 L8.531 5.6512 " +
            "C8.8282 5.9485 9.3102 5.9485 9.6075 5.6512 C9.9047 5.354 9.9047 4.872 9.6075 4.5747 " +
            "L8.675 3.6423 L6.5031 1.4704 L5.5706 0.5379 C5.3595 0.3267 5.0551 0.2656 4.7899 0.3544 " +
            "C4.6561 0.3855 4.5291 0.4532 4.4248 0.5575 L3.4924 1.49 L1.3205 3.6619 L0.388 4.5943 " +
            "C0.0907 4.8916 0.0907 5.3736 0.388 5.6708 C0.6853 5.9681 1.1672 5.9681 1.4645 5.6708 " +
            "L2.397 4.7384 Z M2.397 11.257 L4.5688 13.4289 L5.0075 13.8675 L5.4266 13.4485 " +
            "L7.5985 11.2766 L8.531 10.3441 C8.8282 10.0468 9.3102 10.0468 9.6075 10.3441 " +
            "C9.9047 10.6414 9.9047 11.1233 9.6075 11.4206 L8.675 12.3531 L6.5031 14.525 " +
            "L5.5706 15.4574 C5.3594 15.6686 5.0551 15.7298 4.7899 15.6409 C4.6561 15.6098 " +
            "4.5291 15.5421 4.4248 15.4378 L3.4924 14.5053 L1.3205 12.3335 L0.388 11.401 " +
            "C0.0907 11.1037 0.0907 10.6217 0.388 10.3245 C0.6853 10.0272 1.1672 10.0272 1.4645 10.3245 " +
            "L2.397 11.257 Z"

    // Material Symbols Rounded bedtime-fill, viewBox 0 -960 960 960.
    private val moon by lazy { PathParser.createPathFromPathData(
        "M484-80q-84 0-157.5-32t-128-86.5Q144-253 112-326.5T80-484q0-132 77.5-238T361-868q17-5 31 5t12 27" +
            "q-7 88 23.5 169.5T521-522q63 63 145 94t170 24q17-2 26.5 13t4.5 32q-40 125-145.5 202T484-80Z"
    ) }
    private val arrows by lazy { PathParser.createPathFromPathData(ARROW_UP_DOWN_PATH) }

    fun moonDrawable(color: Int): Drawable = VectorPathDrawable(moon, 0f, -960f, 960f, 960f, color)
    fun arrowUpDownDrawable(color: Int): Drawable = VectorPathDrawable(arrows, 0f, 0f, 10f, 16f, color)

    private class VectorPathDrawable(
        private val sourcePath: Path,
        private val viewportMinX: Float,
        private val viewportMinY: Float,
        private val viewportW: Float,
        private val viewportH: Float,
        color: Int,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }
        private val transformed = Path()
        private val matrix = Matrix()

        override fun draw(canvas: Canvas) {
            val b: Rect = bounds
            if (b.isEmpty) return
            val scale = minOf(b.width() / viewportW, b.height() / viewportH)
            val dx = b.left + (b.width() - viewportW * scale) * 0.5f
            val dy = b.top + (b.height() - viewportH * scale) * 0.5f
            matrix.reset()
            matrix.postTranslate(-viewportMinX, -viewportMinY)
            matrix.postScale(scale, scale)
            matrix.postTranslate(dx, dy)
            sourcePath.transform(matrix, transformed)
            transformed.fillType = Path.FillType.EVEN_ODD
            canvas.drawPath(transformed, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = 96
        override fun getIntrinsicHeight(): Int = 96
    }
}
