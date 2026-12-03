// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.text.method.TransformationMethod
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import java.util.Locale

/** The platform continues to update both timestamps and dispatch transport button clicks. */
internal class ReferenceMediaDetails(
    private val elapsed: TextView?,
    private val total: TextView?,
    previous: ImageView?,
    next: ImageView?,
    private val width: Int,
) {
    private val savedTransform = total?.transformationMethod
    private val buttons = listOfNotNull(previous, next).associateWith { it.imageAlpha to it.foreground }
    private val remaining = object : TransformationMethod {
        private fun seconds(text: CharSequence?): Long? {
            val parts = text?.split(':') ?: return null
            if (parts.size !in 2..3) return null
            return parts.fold(0L) { sum, part -> sum * 60 + (part.trim().toLongOrNull() ?: return null) }
        }
        override fun getTransformation(source: CharSequence?, view: View?): CharSequence {
            val end = seconds(source) ?: return source ?: ""
            val now = seconds(elapsed?.text) ?: return source ?: ""
            val left = (end - now).coerceAtLeast(0)
            return if (left >= 3600) String.format(Locale.getDefault(), "−%d:%02d:%02d", left/3600, left/60%60, left%60)
                else String.format(Locale.getDefault(), "−%d:%02d", left/60, left%60)
        }
        override fun onFocusChanged(view: View?, source: CharSequence?, focused: Boolean, direction: Int, previous: Rect?) {}
    }
    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            total?.let { it.text = it.text }
        }
        override fun afterTextChanged(s: Editable?) {}
    }

    init {
        total?.transformationMethod = remaining
        elapsed?.addTextChangedListener(watcher)
        buttons.keys.forEach { button ->
            button.imageAlpha = 0
            button.foreground = object : Drawable() {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    pathEffect = android.graphics.CornerPathEffect(5f)
                }
                private val triangles = Path().apply {
                    for (x in listOf(-54f, 0f)) {
                        moveTo(x, -34f)
                        lineTo(x + 56f, 0f)
                        lineTo(x, 34f)
                        close()
                    }
                }
                override fun draw(canvas: Canvas) {
                    val scale = minOf(width / 980f, bounds.width() / 110f, bounds.height() / 68f)
                    canvas.save()
                    canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
                    canvas.scale(if (button === previous) -scale else scale, scale)
                    canvas.drawPath(triangles, paint)
                    canvas.restore()
                }
                override fun setAlpha(alpha: Int) { paint.alpha = alpha }
                override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
                @Deprecated("Deprecated in Android")
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
        }
    }

    fun restore() {
        elapsed?.removeTextChangedListener(watcher)
        total?.transformationMethod = savedTransform
        for ((button, values) in buttons) {
            button.imageAlpha = values.first
            button.foreground = values.second
        }
    }
}
