// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.Rect
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.hardware.HardwareBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Blurs each captured frame once on the capture worker and keeps the result on the GPU. */
internal object ControlCenterBackdropFilter {
    private val colorSpace = ColorSpace.get(ColorSpace.Named.SRGB)

    // Both callers already run on the serial backdrop worker; cache up to 6 radii
    // so CONTROL (13dp) and MEILOX dual-level (4dp + 9dp) never thrash RenderEffect creation.
    private val blurEffectCache = LinkedHashMap<Int, RenderEffect>(6)

    fun blur(source: Bitmap, radius: Float): Bitmap? {
        val safeRadius = radius.coerceAtLeast(0.5f)
        val key = (safeRadius * 100f).toInt()
        val effect = blurEffectCache[key]
            ?: RenderEffect.createBlurEffect(safeRadius, safeRadius, Shader.TileMode.CLAMP).also {
                if (blurEffectCache.size >= 6) blurEffectCache.remove(blurEffectCache.keys.first())
                blurEffectCache[key] = it
            }
        return render(source, source.width, source.height, effect)
    }

    fun render(source: Bitmap, width: Int, height: Int, effect: RenderEffect): Bitmap? {
        val node = RenderNode("ControlCenterGlassBackdrop").apply {
            setPosition(0, 0, width, height)
            setRenderEffect(effect)
        }
        node.beginRecording().drawBitmap(source, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        node.endRecording()

        val usage = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        return HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, usage).use { output ->
            HardwareBufferRenderer(output).use { renderer ->
                renderer.setContentRoot(node)
                val completed = CompletableFuture<HardwareBufferRenderer.RenderResult>()
                renderer.obtainRenderRequest().setColorSpace(colorSpace)
                    .draw(Runnable::run) { completed.complete(it) }
                val result = try {
                    completed.get(120L, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    completed.thenAccept { it.fence.close() }
                    return null
                }
                result.fence.use { fence ->
                    if (result.status != HardwareBufferRenderer.RenderResult.SUCCESS ||
                        !fence.await(Duration.ofMillis(65L))) return null
                    Bitmap.wrapHardwareBuffer(output, colorSpace)
                }
            }
        }
    }
}
