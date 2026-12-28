// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.View
import kotlin.math.roundToInt

/** Draw the calibrated desktop scene in the ROM's existing control-center background slot. */
internal class ControlCenterSceneBackground(private val backgrounds: ControlCenterGlassBackgrounds) {
    private val destination = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var source: Bitmap? = null
    private var target: View? = null
    private var revealedWidth = 0f
    private var opacity = 0
    private var shadeAlpha = 0

    fun update(
        view: View?,
        frame: Bitmap?,
        progress: Float,
        notificationCover: Float = 0f,
        backgroundShadeAlpha: Int = 0,
    ) {
        val next = view?.takeIf { frame != null && it.width > 0 && it.height > 0 }
        val nextAlpha = (255 * progress.coerceIn(0f, 1f)).roundToInt()
        val nextShade = backgroundShadeAlpha.coerceIn(0, 255)
        val changed = next !== target || frame !== source || nextAlpha != opacity ||
            notificationCover != revealedWidth || nextShade != shadeAlpha
        if (!changed) return
        if (next !== target) {
            target?.let(backgrounds::release)
            target = next
            if (next != null) backgrounds.claim(next, false, render = ::draw)
        }
        source = frame
        opacity = nextAlpha
        revealedWidth = notificationCover
        shadeAlpha = nextShade
        next?.invalidate()
    }

    private fun draw(canvas: Canvas): Boolean {
        val view = target ?: return false
        val frame = source ?: return false
        val fade = (opacity * (1f - revealedWidth).coerceIn(0f, 1f)).roundToInt()
        if (fade <= 0) return true
        destination.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        paint.alpha = fade
        canvas.drawBitmap(frame, null as Rect?, destination, paint)
        if (shadeAlpha > 0) {
            paint.color = Color.BLACK
            paint.alpha = (shadeAlpha * fade / 255f).roundToInt()
            canvas.drawRect(destination, paint)
        }
        return true
    }

    companion object {
        // The backdrop worker serializes these calls. The tone curve and blur depend
        // only on the output size, so live scene updates can use the same filter.
        private var preparedWidth = 0
        private var preparedHeight = 0
        private var preparedEffect: RenderEffect? = null

        fun prepare(frame: Bitmap, screenWidth: Int, screenHeight: Int): Bitmap? {
            val width = (screenWidth / 4f).roundToInt().coerceAtLeast(1)
            val height = (screenHeight / 4f).roundToInt().coerceAtLeast(1)
            val effect = preparedEffect?.takeIf { width == preparedWidth && height == preparedHeight }
                ?: createEffect(width, height).also {
                    preparedWidth = width
                    preparedHeight = height
                    preparedEffect = it
                }
            return ControlCenterBackdropFilter.render(frame, width, height, effect)
        }

        private fun createEffect(width: Int, height: Int): RenderEffect {
            val tone = RuntimeShader(TONE)
            tone.setFloatUniform("height", height.toFloat())
            val radius = ((minOf(width, height) * .0149f - .5f) / .57735f).coerceAtLeast(1f)
            return RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(tone, "scene"),
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
            )
        }

        // Convert the sampled scene directly to the reference tone. Output is opaque.
        const val TONE = """
            uniform shader scene;
            uniform float height;
            half4 main(float2 p) {
                half3 rgb = scene.eval(p).rgb;
                half luma = dot(rgb, half3(.2126, .7152, .0722));
                half t = half(clamp(2.0 * p.y / height, 0.0, 2.0));
                half3 floorColor = mix(half3(.0442,.0605,.0434), half3(.1362,.1353,.1216), min(t,1.0));
                floorColor = mix(floorColor, half3(.1254,.1579,.1594), max(t-1.0,0.0));
                return half4(clamp(floorColor + .2099*luma + .454*(rgb-luma), 0.0, 1.0), 1.0);
            }
        """
    }
}
