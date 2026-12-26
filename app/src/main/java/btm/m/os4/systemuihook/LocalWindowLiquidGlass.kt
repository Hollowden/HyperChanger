// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * 同窗口 AGSL 液态玻璃渲染器（参考 LiquidTab / AndroidLiquidGlass 的同窗口内容捕获方案）。
 * 适用于与背景内容处于同一窗口的浮层（如负一屏小组件、下拉搜索卡片），无需 SystemUI 截屏权限。
 * 通过降采样复用 Bitmap、32ms 防抖与离屏自动回收避免额外功耗与内存泄漏。
 */
internal const val KEY_LIQUID_GLASS_APPLY_LOG = "liquid_glass_apply_debug_log_v1"

internal object LocalWindowLiquidGlass {
    private const val MIN_CAPTURE_INTERVAL_MS = 32L
    private const val DOWNSAMPLE = 2
    private val sessions = Collections.synchronizedMap(WeakHashMap<View, GlassSession>())

    private const val AGSL_SOURCE = """
        uniform shader backdrop;
        uniform float2 uSize;
        uniform float uRadius;
        uniform float uRefraction;
        uniform float uEdgeLight;
        uniform float uTintAlpha;
        uniform float uDarkMode;
        uniform float uMeiloxMode;
        uniform float uDiffusion;
        uniform float uDensity;
        $MEILOX_AIR_OPTICS_FUNCTIONS_AGSL

        float sdRoundedBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        float2 boxNormal(float2 p, float2 b, float r) {
            float e = 1.5;
            float dx = sdRoundedBox(p + float2(e, 0.0), b, r) - sdRoundedBox(p - float2(e, 0.0), b, r);
            float dy = sdRoundedBox(p + float2(0.0, e), b, r) - sdRoundedBox(p - float2(0.0, e), b, r);
            float2 g = float2(dx, dy);
            float l = length(g);
            return l > 0.0001 ? g / l : float2(0.0, 1.0);
        }

        half4 sampleLocalBlur(float2 uv, float spread) {
            float2 lo = float2(0.5);
            float2 hi = max(uSize - float2(0.5), float2(0.5));
            float diag = spread * 0.70710678;
            half4 c0 = backdrop.eval(clamp(uv, lo, hi));
            half4 c1 = backdrop.eval(clamp(uv + float2(spread, 0.0), lo, hi));
            half4 c2 = backdrop.eval(clamp(uv - float2(spread, 0.0), lo, hi));
            half4 c3 = backdrop.eval(clamp(uv + float2(0.0, spread), lo, hi));
            half4 c4 = backdrop.eval(clamp(uv - float2(0.0, spread), lo, hi));
            half4 d1 = backdrop.eval(clamp(uv + float2(diag, diag), lo, hi));
            half4 d2 = backdrop.eval(clamp(uv + float2(-diag, diag), lo, hi));
            half4 d3 = backdrop.eval(clamp(uv + float2(diag, -diag), lo, hi));
            half4 d4 = backdrop.eval(clamp(uv + float2(-diag, -diag), lo, hi));
            return c0 * half(0.24) + (c1 + c2 + c3 + c4) * half(0.11) + (d1 + d2 + d3 + d4) * half(0.08);
        }

        half4 main(float2 fragCoord) {
            float2 halfSize = uSize * 0.5;
            float2 p = fragCoord - halfSize;
            float r = clamp(uRadius, 1.0, min(halfSize.x, halfSize.y));

            // 1:1 正宗 MeiloX (iOS 27 AIR) 局部窗口玻璃
            if (uMeiloxMode > 0.5) {
                float safeDensity = max(uDensity, 0.5);
                float edgeGuard = 0.55 * safeDensity;
                float2 bodyHalf = max(halfSize - float2(edgeGuard), float2(1.0));
                float bodyRadius = min(max(r - edgeGuard, 0.0), min(bodyHalf.x, bodyHalf.y));
                float3 mField = meiloxBoundaryField(p, bodyHalf, bodyRadius);
                float sd = mField.z;
                float2 normal = mField.xy;
                if (sd > 0.5333333333 * safeDensity + 1.5) return half4(0.0);

                float minExtentDp = (min(bodyHalf.x, bodyHalf.y) * 2.0) / safeDensity;
                float innerH = min(minExtentDp * 0.25, 20.0) * safeDensity;
                float innerAmt = -min(minExtentDp * 0.5, 60.0) * safeDensity;
                float outerH = max(16.0, minExtentDp * 0.2) * safeDensity;
                float outerAmt = max(16.0, minExtentDp * 0.25) * safeDensity;

                float2 lo = float2(0.5);
                float2 hi = max(uSize - float2(0.5), float2(0.5));
                float3 fallbackBg = uDarkMode > 0.5 ? float3(0.125) : float3(0.95);
                half4 origS = backdrop.eval(clamp(fragCoord, lo, hi));
                float origAlpha = clamp(float(origS.a), 0.0, 1.0);
                float3 original = mix(fallbackBg, float3(origS.rgb), origAlpha);

                float innerDisp = meiloxDisplacement(sd, 1.0 / max(innerH, 0.001), innerAmt);
                float2 innerPt = fragCoord + normal * innerDisp;
                float innerMainWeight = meiloxMainBlurMix(sd + innerDisp, minExtentDp, safeDensity);
                half4 rawS = backdrop.eval(clamp(innerPt, lo, hi));
                half4 mainS = sampleLocalBlur(innerPt, 2.5 * safeDensity);
                half4 fillS = sampleLocalBlur(fragCoord, 4.2 * safeDensity);
                float sampleAlpha = clamp(float(max(max(rawS.a, mainS.a), fillS.a)), 0.0, 1.0);
                float3 innerRaw = mix(fallbackBg, float3(rawS.rgb), clamp(float(rawS.a), 0.0, 1.0));
                float3 innerMain = mix(fallbackBg, float3(mainS.rgb), clamp(float(mainS.a), 0.0, 1.0));
                float3 innerColor = mix(innerRaw, innerMain, innerMainWeight);
                float3 fillColor = mix(fallbackBg, float3(fillS.rgb), clamp(float(fillS.a), 0.0, 1.0));

                float outerWeight = meiloxRefractionWeight(sd, -safeDensity, 0.0, 0.6);
                float3 outerColor = innerColor;
                if (outerWeight > 0.001) {
                    float outerDisp = meiloxDisplacement(sd, 1.0 / max(outerH, 0.001), outerAmt);
                    half4 outS = sampleLocalBlur(fragCoord + normal * outerDisp, 2.5 * safeDensity);
                    outerColor = mix(fallbackBg, float3(outS.rgb), clamp(float(outS.a), 0.0, 1.0));
                }

                float shiftedSd = 0.0;
                if (sd < 1.0 && sd >= -36.0 * safeDensity) {
                    shiftedSd = meiloxBoundaryField(p - float2(0.0, 8.0 * safeDensity), bodyHalf, bodyRadius).z;
                }

                float4 glassRgba = meiloxEvaluateAirGlass(
                    innerColor, fillColor, outerColor, original, float4(0.0), outerWeight,
                    sd, shiftedSd, normal, minExtentDp, safeDensity,
                    uDarkMode, uDiffusion, 1.0, 0.0
                );
                float alphaScale = mix(0.45, 1.0, sampleAlpha);
                return half4(glassRgba * alphaScale);
            }

            float d = sdRoundedBox(p, halfSize, r);
            if (d > 0.5) return half4(0.0);

            float aa = 1.0 - smoothstep(-0.75, 0.5, d);
            float2 n = boxNormal(p, halfSize, r);

            float edgeDist = clamp(-d, 0.0, 48.0);
            float rimFactor = exp(-edgeDist / 16.0);

            // 边缘液态折射与轻微色散偏移
            float2 refrOffset = -n * (rimFactor * uRefraction);
            float2 chroma = n * (rimFactor * 1.4);
            float2 uvR = clamp(fragCoord + refrOffset + chroma, float2(0.0), uSize);
            float2 uvG = clamp(fragCoord + refrOffset, float2(0.0), uSize);
            float2 uvB = clamp(fragCoord + refrOffset - chroma, float2(0.0), uSize);

            // 轻微 4 点柔化采样，消除降采样锯齿并呈现通透玻璃质感
            float2 tap = float2(1.5, 1.5);
            half4 g0 = backdrop.eval(uvG);
            half4 g1 = backdrop.eval(clamp(uvG + float2(tap.x, 0.0), float2(0.0), uSize));
            half4 g2 = backdrop.eval(clamp(uvG - float2(tap.x, 0.0), float2(0.0), uSize));
            half4 g3 = backdrop.eval(clamp(uvG + float2(0.0, tap.y), float2(0.0), uSize));
            half4 g4 = backdrop.eval(clamp(uvG - float2(0.0, tap.y), float2(0.0), uSize));
            half3 baseRgb = (g0.rgb * 0.40 + (g1.rgb + g2.rgb + g3.rgb + g4.rgb) * 0.15);
            half rCh = backdrop.eval(uvR).r;
            half bCh = backdrop.eval(uvB).b;
            half3 rgb = half3(mix(baseRgb.r, rCh, 0.45), baseRgb.g, mix(baseRgb.b, bCh, 0.45));

            // 顶部/边缘菲涅尔镜面高光与液态玻璃轮廓线
            float topLight = clamp(dot(n, normalize(float2(-0.35, -0.94))), 0.0, 1.0);
            float botLight = clamp(dot(n, normalize(float2(0.35, 0.94))), 0.0, 1.0);
            float borderLine = exp(-edgeDist / 2.6);
            float spec = borderLine * (0.34 + 0.56 * topLight + 0.24 * botLight) * uEdgeLight;

            half3 tintColor = uDarkMode > 0.5 ? half3(0.11, 0.12, 0.15) : half3(0.96, 0.98, 1.0);
            float sampleAlpha = clamp(g0.a, 0.0, 1.0);
            half3 glassBody = mix(tintColor, rgb, half(sampleAlpha));
            glassBody = mix(glassBody, tintColor, half(uTintAlpha));
            glassBody += half3(spec);

            float outAlpha = aa * mix(max(uTintAlpha + 0.18, spec * 1.15), 1.0, sampleAlpha);
            return half4(clamp(glassBody, 0.0, 1.0), half(clamp(outAlpha, 0.0, 1.0)));
        }
    """

    private const val RIM_AGSL_SOURCE = """
        uniform float2 uSize;
        uniform float uRadius;
        uniform float uEdgeLight;

        float sdRoundedBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        float2 boxNormal(float2 p, float2 b, float r) {
            float e = 1.5;
            float dx = sdRoundedBox(p + float2(e, 0.0), b, r) - sdRoundedBox(p - float2(e, 0.0), b, r);
            float dy = sdRoundedBox(p + float2(0.0, e), b, r) - sdRoundedBox(p - float2(0.0, e), b, r);
            float2 g = float2(dx, dy);
            float l = length(g);
            return l > 0.0001 ? g / l : float2(0.0, 1.0);
        }

        half4 main(float2 fragCoord) {
            float2 halfSize = uSize * 0.5;
            float2 p = fragCoord - halfSize;
            float r = clamp(uRadius, 1.0, min(halfSize.x, halfSize.y));
            float d = sdRoundedBox(p, halfSize, r);
            if (d > 0.5) return half4(0.0);

            float aa = 1.0 - smoothstep(-0.75, 0.5, d);
            float edgeDist = clamp(-d, 0.0, 32.0);
            float2 n = boxNormal(p, halfSize, r);
            float topLight = clamp(dot(n, normalize(float2(-0.35, -0.94))), 0.0, 1.0);
            float botLight = clamp(dot(n, normalize(float2(0.35, 0.94))), 0.0, 1.0);
            float borderLine = exp(-edgeDist / 2.8);
            float innerSheen = exp(-edgeDist / 14.0) * 0.10;
            float spec = (borderLine * (0.36 + 0.58 * topLight + 0.24 * botLight) + innerSheen * (0.5 + 0.5 * topLight)) * uEdgeLight;
            return half4(half3(1.0), half(clamp(spec * aa, 0.0, 0.85)));
        }
    """

    fun attach(
        target: View,
        sourceRoot: View? = target.rootView,
        cornerRadiusPx: Float = -1f,
        style: FixedGlassStyle = FixedGlassStyle.CONTROL,
        overlayRim: Boolean = false,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val root = sourceRoot ?: return false
        val existing = synchronized(sessions) { sessions[target] }
        if (existing != null) {
            existing.update(root, cornerRadiusPx, style, overlayRim)
            return true
        }
        return runCatching {
            val session = GlassSession(target, root, cornerRadiusPx, style, overlayRim)
            synchronized(sessions) { sessions[target] = session }
            session.install()
            true
        }.getOrDefault(false)
    }

    fun detach(target: View) {
        val session = synchronized(sessions) { sessions.remove(target) } ?: return
        session.release()
    }

    private class GlassSession(
        target: View,
        sourceRoot: View,
        private var explicitRadiusPx: Float,
        private var style: FixedGlassStyle,
        private var overlayRim: Boolean,
    ) {
        private val targetRef = WeakReference(target)
        private var rootRef = WeakReference(sourceRoot)
        private var originalBackground: Drawable? = null
        private var originalForeground: Drawable? = null
        private var bitmap: Bitmap? = null
        private var shader: RuntimeShader? = null
        private var rimShader: RuntimeShader? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shaderMatrix = Matrix()
        private val targetLoc = IntArray(2)
        private val rootLoc = IntArray(2)
        private val outline = Outline()
        private val outlineRect = Rect()
        private var lastCaptureMs = 0L
        private var lastX = Int.MIN_VALUE
        private var lastY = Int.MIN_VALUE
        private var lastW = 0
        private var lastH = 0
        private var capturing = false
        private var installed = false

        private val rimDrawable = object : Drawable() {
            override fun draw(canvas: Canvas) {
                val view = targetRef.get() ?: return
                if (capturing || view.width <= 0 || view.height <= 0) return
                val sh = rimShader ?: return
                val w = view.width.toFloat()
                val h = view.height.toFloat()
                val radius = resolveRadius(view, w, h)
                val clear = style == FixedGlassStyle.CLEAR
                sh.setFloatUniform("uSize", w, h)
                sh.setFloatUniform("uRadius", radius)
                sh.setFloatUniform("uEdgeLight", if (clear) 0.78f else 0.62f)
                rimPaint.shader = sh
                canvas.drawRect(0f, 0f, w, h, rimPaint)
            }

            override fun setAlpha(alpha: Int) { rimPaint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { rimPaint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }

        private val glassDrawable = object : Drawable() {
            override fun draw(canvas: Canvas) {
                val view = targetRef.get() ?: return
                if (capturing || view.width <= 0 || view.height <= 0) return
                val bmp = bitmap
                val sh = shader
                if (bmp == null || bmp.isRecycled || sh == null) return
                val w = view.width.toFloat()
                val h = view.height.toFloat()
                val radius = resolveRadius(view, w, h)
                val dark = (view.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                val clear = style == FixedGlassStyle.CLEAR
                val meilox = style == FixedGlassStyle.MEILOX
                val density = view.resources.displayMetrics.density
                sh.setFloatUniform("uSize", w, h)
                sh.setFloatUniform("uRadius", radius)
                sh.setFloatUniform("uRefraction", if (clear) 16f else 13f)
                sh.setFloatUniform("uEdgeLight", if (clear) 0.72f else 0.56f)
                sh.setFloatUniform("uTintAlpha", if (clear) (if (dark) 0.08f else 0.10f) else (if (dark) 0.24f else 0.22f))
                sh.setFloatUniform("uDarkMode", if (dark) 1f else 0f)
                sh.setFloatUniform("uMeiloxMode", if (meilox) 1f else 0f)
                val liveDiffusion = runCatching {
                    val sp = view.context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, android.content.Context.MODE_PRIVATE)
                    readMeiloxGlassDiffusion(sp)
                }.getOrDefault(DEFAULT_MEILOX_GLASS_DIFFUSION)
                sh.setFloatUniform("uDiffusion", liveDiffusion)
                sh.setFloatUniform("uDensity", density)
                paint.shader = sh
                canvas.drawRect(0f, 0f, w, h, paint)
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }

        private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            captureIfNeeded(force = false)
            true
        }

        private val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerPreDraw()
                v.post { captureIfNeeded(force = true) }
            }

            override fun onViewDetachedFromWindow(v: View) {
                unregisterPreDraw()
                recycleBitmap()
            }
        }

        fun install() {
            val view = targetRef.get() ?: return
            if (installed) return
            installed = true
            shader = RuntimeShader(AGSL_SOURCE)
            if (overlayRim) {
                rimShader = RuntimeShader(RIM_AGSL_SOURCE)
                originalForeground = view.foreground
                view.foreground = rimDrawable
            }
            originalBackground = view.background
            view.background = glassDrawable
            view.addOnAttachStateChangeListener(attachListener)
            if (view.isAttachedToWindow) {
                registerPreDraw()
                view.post { captureIfNeeded(force = true) }
            }
        }

        fun update(sourceRoot: View, cornerRadiusPx: Float, nextStyle: FixedGlassStyle, nextOverlayRim: Boolean) {
            rootRef = WeakReference(sourceRoot)
            explicitRadiusPx = cornerRadiusPx
            style = nextStyle
            overlayRim = nextOverlayRim
            val view = targetRef.get() ?: return
            if (view.background !== glassDrawable) {
                originalBackground = view.background
                view.background = glassDrawable
            }
            if (overlayRim) {
                if (rimShader == null) rimShader = RuntimeShader(RIM_AGSL_SOURCE)
                if (view.foreground !== rimDrawable) {
                    originalForeground = view.foreground
                    view.foreground = rimDrawable
                }
            } else if (view.foreground === rimDrawable) {
                view.foreground = originalForeground
            }
            captureIfNeeded(force = true)
            view.invalidate()
        }

        fun release() {
            val view = targetRef.get()
            unregisterPreDraw()
            view?.removeOnAttachStateChangeListener(attachListener)
            if (view != null && view.background === glassDrawable) {
                view.background = originalBackground
            }
            if (view != null && view.foreground === rimDrawable) {
                view.foreground = originalForeground
            }
            recycleBitmap()
            shader = null
            rimShader = null
            installed = false
        }

        private fun registerPreDraw() {
            val root = rootRef.get() ?: return
            val vto = root.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(preDrawListener)
                vto.addOnPreDrawListener(preDrawListener)
            }
        }

        private fun unregisterPreDraw() {
            val root = rootRef.get() ?: return
            val vto = root.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(preDrawListener)
        }

        private fun recycleBitmap() {
            bitmap?.let { if (!it.isRecycled) it.recycle() }
            bitmap = null
        }

        private fun resolveRadius(view: View, w: Float, h: Float): Float {
            if (explicitRadiusPx > 0f) return explicitRadiusPx
            outline.setEmpty()
            runCatching { view.outlineProvider?.getOutline(view, outline) }
            if (outline.getRect(outlineRect) && outline.radius > 0f) return outline.radius
            return (22f * view.resources.displayMetrics.density).coerceAtMost(minOf(w, h) * 0.5f)
        }

        private fun captureIfNeeded(force: Boolean) {
            if (capturing) return
            val view = targetRef.get() ?: return
            val root = rootRef.get() ?: view.rootView ?: return
            if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) return
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return

            val now = SystemClock.uptimeMillis()
            view.getLocationInWindow(targetLoc)
            root.getLocationInWindow(rootLoc)
            val relX = targetLoc[0] - rootLoc[0]
            val relY = targetLoc[1] - rootLoc[1]
            val moved = relX != lastX || relY != lastY || w != lastW || h != lastH
            if (!force && !moved && !root.isDirty && bitmap != null) return
            if (!force && now - lastCaptureMs < MIN_CAPTURE_INTERVAL_MS) return

            val bw = (w / DOWNSAMPLE).coerceAtLeast(1)
            val bh = (h / DOWNSAMPLE).coerceAtLeast(1)
            val targetBmp = bitmap?.takeIf { !it.isRecycled && it.width == bw && it.height == bh }
                ?: Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
                    recycleBitmap()
                    bitmap = it
                }

            capturing = true
            val prevVis = view.visibility
            try {
                // 捕获同窗口底层内容时临时隐藏自身，防止递归自采样
                view.visibility = View.INVISIBLE
                val canvas = Canvas(targetBmp)
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val invScale = 1f / DOWNSAMPLE
                canvas.scale(invScale, invScale)
                canvas.translate(-relX.toFloat(), -relY.toFloat())
                root.draw(canvas)
            } catch (_: Throwable) {
                return
            } finally {
                view.visibility = prevVis
                capturing = false
            }

            val bmpShader = BitmapShader(targetBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                }
            }
            shaderMatrix.setScale(DOWNSAMPLE.toFloat(), DOWNSAMPLE.toFloat())
            bmpShader.setLocalMatrix(shaderMatrix)
            shader?.setInputShader("backdrop", bmpShader)

            lastCaptureMs = now
            lastX = relX
            lastY = relY
            lastW = w
            lastH = h
            view.invalidate()
        }
    }
}
