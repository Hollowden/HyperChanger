// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.widget.SeekBar
import kotlin.math.roundToInt

/** Keep MiPlay's gestures and volume binding on its own SeekBar. */
internal class ReferenceVolumeSkin(private val slider: SeekBar, private val icon: View?, width: Int) {
    private val originalTrack = slider.progressDrawable
    private val originalThumb = slider.thumb
    private val originalForeground = slider.foreground
    private val padding = intArrayOf(slider.paddingLeft, slider.paddingTop, slider.paddingRight, slider.paddingBottom)
    private val iconVisibility = icon?.visibility

    init {
        val unit = width / 980f
        fun rail(color: Int) = GradientDrawable().apply {
            cornerRadius = 11 * unit
            setColor(color)
        }
        val track = LayerDrawable(arrayOf(rail(0x55FFFFFF), ClipDrawable(rail(0xCCFFFFFF.toInt()), Gravity.LEFT, ClipDrawable.HORIZONTAL)))
        track.setId(1, android.R.id.progress)
        for (i in 0..1) {
            track.setLayerHeight(i, (20 * unit).roundToInt().coerceAtLeast(1))
            track.setLayerGravity(i, Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL)
        }
        slider.setPadding((75 * unit).roundToInt(), 0, (100 * unit).roundToInt(), 0)
        slider.thumb = null
        slider.progressDrawable = track
        slider.foreground = object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA8FFFFFF.toInt() }
            private val cone = Path().apply {
                moveTo(0f, -8f); lineTo(9f, -8f); lineTo(23f, -19f)
                lineTo(23f, 19f); lineTo(9f, 8f); lineTo(0f, 8f); close()
            }
            override fun draw(canvas: Canvas) {
                canvas.save()
                canvas.translate(bounds.left + 6 * unit, bounds.exactCenterY())
                canvas.scale(unit, unit)
                paint.style = Paint.Style.FILL
                canvas.drawPath(cone, paint)
                canvas.translate(bounds.width() / unit - 68, 0f)
                canvas.drawPath(cone, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.strokeCap = Paint.Cap.ROUND
                for (r in 12..28 step 8) canvas.drawArc(24f-r, -r.toFloat(), 24f+r, r.toFloat(), -39f, 78f, false, paint)
                canvas.restore()
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Android")
            override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        icon?.visibility = View.INVISIBLE
    }

    fun restore() {
        slider.progressDrawable = originalTrack
        slider.thumb = originalThumb
        slider.foreground = originalForeground
        slider.setPadding(padding[0], padding[1], padding[2], padding[3])
        if (iconVisibility != null) icon?.visibility = iconVisibility
    }
}
