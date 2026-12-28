// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 仿 MeiloX「设置 → 外观 → 液态玻璃」的实时交互预览卡片与弥散度滑块：
 * - 上方 220dp 实景预览卡支持手指上下拖拽滚动多彩图文背景，实时演示 MeiloX (iOS 27 AIR)
 *   双级模糊 + 内外双射线折射 + DARKEN/LIGHTEN 弥散融合 + CAColorMatrix 色彩高光；
 * - 下方「清晰 (0%) ↔ 标准 (50%) ↔ 染色 (100%)」滑块带 50% 磁吸刻度，实时同步到控制中心/通知中心。
 */
@Composable
internal fun MeiloxGlassPreviewSection(
    onDiffusionChanged: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val service by HookApplication.service.collectAsStateWithLifecycle()
    val prefs = remember(context) { context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE) }
    var diffusion by remember(prefs) { mutableFloatStateOf(readMeiloxGlassDiffusion(prefs)) }
    var tuning by remember(prefs) { mutableStateOf(readMeiloxGlassTuning(prefs)) }
    var darkPreview by rememberSaveable { mutableStateOf(true) }

    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_MEILOX_GLASS_DIFFUSION) {
                diffusion = readMeiloxGlassDiffusion(prefs)
            }
            if (key == null || key == KEY_MEILOX_REFRACTION_SCALE || key == KEY_MEILOX_BORDER_OPACITY ||
                key == KEY_MEILOX_BOTTOM_SHADE) {
                tuning = readMeiloxGlassTuning(prefs)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun applyDiffusion(raw: Float, snap: Boolean) {
        val clamped = normalizeMeiloxGlassDiffusion(raw)
        val finalVal = if (snap && abs(clamped - DEFAULT_MEILOX_GLASS_DIFFUSION) < 0.025f) {
            DEFAULT_MEILOX_GLASS_DIFFUSION
        } else clamped
        diffusion = finalVal
        writeMeiloxGlassDiffusion(context, service, finalVal)
        onDiffusionChanged()
    }

    fun applyTuning(next: MeiloxGlassTuning) {
        tuning = next.normalized()
        writeMeiloxGlassTuning(context, service, tuning)
        onDiffusionChanged()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "MeiloX 液态玻璃实时预览",
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (darkPreview) "底图：深色" else "底图：浅色",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { darkPreview = !darkPreview }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "重置 50%",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { applyDiffusion(DEFAULT_MEILOX_GLASS_DIFFUSION, snap = true) }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        AndroidView(
            factory = { ctx ->
                MeiloxLivePreviewView(ctx).apply {
                    updateParams(diffusion, darkPreview, tuning)
                }
            },
            update = { view ->
                view.updateParams(diffusion, darkPreview, tuning)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(216.dp)
                .clip(RoundedCornerShape(26.dp)),
        )

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "清晰",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { applyDiffusion(0f, snap = false) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
            val pct = (diffusion * 100f).roundToInt()
            val tag = when {
                pct <= 10 -> "清晰 (Clear)"
                pct in 45..55 -> "标准 (Default)"
                pct >= 90 -> "染色 (Tinted)"
                else -> "自定义弥散"
            }
            Text(
                text = "弥散度 $pct% · $tag",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Text(
                text = "染色",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { applyDiffusion(1f, snap = false) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }

        Slider(
            value = diffusion,
            onValueChange = { applyDiffusion(it, snap = true) },
            valueRange = 0f..1f,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
        )

        Text(
            text = "折射强度 ${(tuning.refractionScale * 100f).roundToInt()}%",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Slider(
            value = tuning.refractionScale,
            onValueChange = { applyTuning(tuning.copy(refractionScale = it)) },
            valueRange = 0.5f..1.2f,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        )
        Text(
            text = "边框高光 ${(tuning.borderOpacity * 100f).roundToInt()}%",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Slider(
            value = tuning.borderOpacity,
            onValueChange = { applyTuning(tuning.copy(borderOpacity = it)) },
            valueRange = 0f..1.5f,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        )
        Text(
            text = "底部压暗 ${(tuning.bottomShade * 100f).roundToInt()}%",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Slider(
            value = tuning.bottomShade,
            onValueChange = { applyTuning(tuning.copy(bottomShade = it)) },
            valueRange = 0f..1.5f,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        )

        Text(
            text = "可上下滑动预览卡观察边缘双射线折射与弥散变化；在下方「各位置的液态玻璃样式」中选择「MeiloX 液态玻璃」即可实时应用，与原版控制中心玻璃完全共存。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

private const val MEILOX_PREVIEW_GLASS_AGSL = """
uniform shader scene;
uniform shader fillScene;
uniform shader rawScene;
uniform float4 bounds;
uniform float4 shape;
uniform float radius;
uniform float density;
uniform float isDark;
uniform float diffusion;
uniform float refractionScale;
uniform float borderOpacity;
uniform float bottomShade;
$MEILOX_AIR_OPTICS_FUNCTIONS_AGSL

half4 sampleMain(float2 pt) {
    return scene.eval(clamp(pt, bounds.xy, bounds.zw));
}

half4 sampleFill(float2 pt) {
    return fillScene.eval(clamp(pt, bounds.xy, bounds.zw));
}

half4 sampleRaw(float2 pt) {
    return rawScene.eval(clamp(pt, bounds.xy, bounds.zw));
}

half4 main(float2 coord) {
    float safeDensity = max(density, 0.5);
    float2 center = coord - shape.xy - shape.zw * 0.5;
    float2 halfSize = shape.zw * 0.5;
    float3 field = meiloxBoundaryField(center, halfSize, radius);
    float sd = field.z;
    float2 normal = field.xy;

    // 1:1 复刻 Glasmio NavigationGlassMaterial.RegularMedium 外阴影（radius=24dp, offsetY=8dp, opacity=0.6*0.3=0.18）
    float4 shadowResult = float4(0.0);
    if (sd < 56.0 * safeDensity) {
        float shadowSd = meiloxBoundaryField(center - float2(0.0, 8.0 * safeDensity), halfSize, radius).z;
        float sAlpha = clamp(meiloxGaussianTail(shadowSd / (24.0 * safeDensity)) * 0.18, 0.0, 0.30);
        shadowResult = float4(0.0, 0.0, 0.0, sAlpha);
    }
    if (sd > 0.5333333333 * safeDensity + 1.5) return half4(shadowResult);

    float minExtentDp = min(shape.z, shape.w) / safeDensity;
    float innerH = min(minExtentDp * 0.25, 20.0) * safeDensity;
    float innerAmt = -min(minExtentDp * 0.5, 60.0) * safeDensity;
    float outerH = max(16.0, minExtentDp * 0.2) * safeDensity;
    float outerAmt = max(16.0, minExtentDp * 0.25) * safeDensity;

    float3 original = float3(sampleRaw(coord).rgb);

    float innerDisp = meiloxDisplacement(sd, 1.0 / max(innerH, 0.001), innerAmt * refractionScale);
    float2 innerPt = coord + normal * innerDisp;
    float innerMainWeight = meiloxMainBlurMix(sd + innerDisp, minExtentDp, safeDensity);
    float3 innerColor = mix(float3(sampleRaw(innerPt).rgb), float3(sampleMain(innerPt).rgb), innerMainWeight);

    float fillOff = meiloxLod(8.0 * safeDensity) * 0.25;
    float3 fillColor = (float3(sampleFill(coord - float2(fillOff)).rgb) +
        float3(sampleFill(coord + float2(fillOff)).rgb)) * 0.5;

    float outerWeight = meiloxRefractionWeight(sd, -safeDensity, 0.0, 0.6);
    float3 outerColor = innerColor;
    if (outerWeight > 0.001) {
        float outerDisp = meiloxDisplacement(sd, 1.0 / max(outerH, 0.001), outerAmt * refractionScale);
        outerColor = float3(sampleMain(coord + normal * outerDisp).rgb);
    }

    float shiftedSd = 0.0;
    if (sd < 1.0 && sd >= -36.0 * safeDensity) {
        shiftedSd = meiloxBoundaryField(center - float2(0.0, 8.0 * safeDensity), halfSize, radius).z;
    }

    float4 glassRgba = meiloxEvaluateAirGlassTuned(
        innerColor, fillColor, outerColor, original, shadowResult, outerWeight,
        sd, shiftedSd, normal, minExtentDp, safeDensity,
        isDark, diffusion, 1.0, 0.0, borderOpacity, bottomShade
    );
    return half4(glassRgba);
}
"""

private class MeiloxLivePreviewView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val shader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(MEILOX_PREVIEW_GLASS_AGSL) }.getOrNull()
    } else null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2f * density
    }

    private val shaderMatrix = Matrix()
    private val rawMatrix = Matrix()
    private val circleRect = RectF()
    private val pillRect = RectF()

    private var rawSceneBmp: Bitmap? = null
    private var mainBlurBmp: Bitmap? = null
    private var fillBlurBmp: Bitmap? = null
    private var rawShader: BitmapShader? = null
    private var mainShader: BitmapShader? = null
    private var fillShader: BitmapShader? = null

    private var builtW = 0
    private var builtH = 0
    private var builtDark = true

    private var diffusion = DEFAULT_MEILOX_GLASS_DIFFUSION
    private var tuning = MeiloxGlassTuning()
    private var isDark = true
    private var scrollOffsetPx = 0f
    private var maxScrollPx = 0f
    private var lastTouchY = 0f

    fun updateParams(nextDiffusion: Float, nextDark: Boolean, nextTuning: MeiloxGlassTuning = MeiloxGlassTuning()) {
        var changed = false
        if (diffusion != nextDiffusion) {
            diffusion = nextDiffusion
            changed = true
        }
        if (isDark != nextDark) {
            isDark = nextDark
            changed = true
        }
        val normalizedTuning = nextTuning.normalized()
        if (tuning != normalizedTuning) {
            tuning = normalizedTuning
            changed = true
        }
        if (changed) invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchY = event.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastTouchY
                lastTouchY = event.y
                scrollOffsetPx = (scrollOffsetPx - dy).coerceIn(0f, maxScrollPx)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        recycleBitmaps()
    }

    private fun recycleBitmaps() {
        rawSceneBmp?.let { if (!it.isRecycled) it.recycle() }
        mainBlurBmp?.let { if (!it.isRecycled) it.recycle() }
        fillBlurBmp?.let { if (!it.isRecycled) it.recycle() }
        rawSceneBmp = null
        mainBlurBmp = null
        fillBlurBmp = null
        rawShader = null
        mainShader = null
        fillShader = null
        builtW = 0
        builtH = 0
    }

    private fun ensureSceneBitmaps(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (builtW == w && builtH == h && builtDark == isDark &&
            rawSceneBmp != null && mainShader != null && fillShader != null
        ) return

        recycleBitmaps()
        builtW = w
        builtH = h
        builtDark = isDark

        // 构建高度 2.2 倍的丰富可滚动场景图，供上下滑动直观检验液态折射
        val sceneH = (h * 2.2f).roundToInt().coerceAtLeast(h + 1)
        maxScrollPx = (sceneH - h).toFloat()
        scrollOffsetPx = scrollOffsetPx.coerceIn(0f, maxScrollPx)

        val raw = Bitmap.createBitmap(w, sceneH, Bitmap.Config.ARGB_8888)
        drawRichPreviewScene(Canvas(raw), w.toFloat(), sceneH.toFloat(), isDark)
        rawSceneBmp = raw

        // 离线生成 5dp（主折射）与 8dp（弥散填充）双级纹理 + 原始清透纹理，与 Glasmio/控制中心 100% 同源
        val halfW = (w / 2).coerceAtLeast(1)
        val halfH = (sceneH / 2).coerceAtLeast(1)
        val downsampled = Bitmap.createScaledBitmap(raw, halfW, halfH, true)
        val blurredMain = if (Build.VERSION.SDK_INT >= 34) {
            ControlCenterBackdropFilter.blur(downsampled, (5f * density * 0.5f).coerceAtLeast(1f))
        } else null
        val blurredFill = if (Build.VERSION.SDK_INT >= 34) {
            ControlCenterBackdropFilter.blur(downsampled, (8f * density * 0.5f).coerceAtLeast(1.5f))
        } else null

        val finalMain = blurredMain ?: downsampled.copy(Bitmap.Config.ARGB_8888, false)
        val finalFill = blurredFill ?: downsampled.copy(Bitmap.Config.ARGB_8888, false)
        if (downsampled !== finalMain && downsampled !== finalFill) downsampled.recycle()

        mainBlurBmp = finalMain
        fillBlurBmp = finalFill

        rawShader = BitmapShader(raw, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            }
        }
        mainShader = BitmapShader(finalMain, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            }
        }
        fillShader = BitmapShader(finalFill, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            }
        }
    }

    private fun drawRichPreviewScene(canvas: Canvas, w: Float, h: Float, dark: Boolean) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // 1. 顶部多色风景光场（类 Apple Park 预览色彩层次）
        val heroH = h * 0.52f
        p.shader = LinearGradient(
            0f, 0f, w, heroH,
            if (dark) intArrayOf(0xFF14213D.toInt(), 0xFF2B1E4A.toInt(), 0xFF1B3A4B.toInt(), 0xFF1E222B.toInt())
            else intArrayOf(0xFFDCECFB.toInt(), 0xFFFCE7F3.toInt(), 0xFFDCFCE7.toInt(), 0xFFF3EFE8.toInt()),
            floatArrayOf(0f, 0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, heroH, p)

        // 彩色光斑（检验边缘折射与色度补偿）
        val orbs = if (dark) {
            listOf(
                Triple(w * 0.22f, heroH * 0.36f, 0xCCFF4D79.toInt()),
                Triple(w * 0.78f, heroH * 0.30f, 0xCC38BDF8.toInt()),
                Triple(w * 0.52f, heroH * 0.68f, 0xCC34D399.toInt()),
                Triple(w * 0.18f, heroH * 0.78f, 0xCCF59E0B.toInt()),
            )
        } else {
            listOf(
                Triple(w * 0.22f, heroH * 0.36f, 0xCCFB7185.toInt()),
                Triple(w * 0.78f, heroH * 0.30f, 0xCC38BDF8.toInt()),
                Triple(w * 0.52f, heroH * 0.68f, 0xCC4ADE80.toInt()),
                Triple(w * 0.18f, heroH * 0.78f, 0xCCFBBF24.toInt()),
            )
        }
        val orbR = minOf(w, heroH) * 0.38f
        for ((ox, oy, col) in orbs) {
            p.shader = RadialGradient(ox, oy, orbR, col, col and 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawCircle(ox, oy, orbR, p)
        }

        // 彩虹弧带（高对比斜条，肉眼最易观察液态边缘弯曲折射！）
        p.shader = null
        val rainbowColors = intArrayOf(
            0xFFEF4444.toInt(), 0xFFF97316.toInt(), 0xFFEAB308.toInt(),
            0xFF22C55E.toInt(), 0xFF3B82F6.toInt(), 0xFFA855F7.toInt(),
        )
        val bandH = 8f * density
        val bandTop = heroH * 0.44f
        rainbowColors.forEachIndexed { idx, col ->
            p.color = col
            val y = bandTop + idx * bandH
            canvas.drawRoundRect(w * 0.08f, y, w * 0.92f, y + bandH * 0.86f, bandH * 0.5f, bandH * 0.5f, p)
        }

        // 2. 下半部分模拟真实高对比图文卡片与彩色图标
        p.color = if (dark) 0xFF15181F.toInt() else 0xFFF2EFEA.toInt()
        canvas.drawRect(0f, heroH, w, h, p)

        val rows = listOf(
            Triple("液态玻璃边缘折射", "双射线内聚 + 外沿 1dp 切面反光", 0xFF3B82F6.toInt()),
            Triple("弥散度实时调节", "DARKEN / LIGHTEN 双级柔和弥散", 0xFF10B981.toInt()),
            Triple("自适应色彩高光", "Apple CAColorMatrix 柔和不发白", 0xFFF43F5E.toInt()),
            Triple("控制中心共存样式", "独立切换原版与 MeiloX 液态玻璃", 0xFF8B5CF6.toInt()),
        )
        val rowPadX = 18f * density
        val rowH = 54f * density
        val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xF5FFFFFF.toInt() else 0xFF18181B.toInt()
            textSize = 14f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val subP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0x99FFFFFF.toInt() else 0x8C18181B.toInt()
            textSize = 11.5f * density
        }
        val cardP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFF232733.toInt() else 0xFFFFFFFF.toInt()
        }
        val cardTop = heroH + 14f * density
        val cardBottom = (cardTop + rows.size * rowH + 12f * density).coerceAtMost(h - 12f * density)
        canvas.drawRoundRect(rowPadX, cardTop, w - rowPadX, cardBottom, 18f * density, 18f * density, cardP)

        rows.forEachIndexed { idx, (t, s, badgeCol) ->
            val y0 = cardTop + 10f * density + idx * rowH
            p.color = badgeCol
            canvas.drawRoundRect(
                rowPadX + 14f * density, y0 + 8f * density,
                rowPadX + 44f * density, y0 + 38f * density,
                9f * density, 9f * density, p,
            )
            canvas.drawText(t, rowPadX + 56f * density, y0 + 21f * density, titleP)
            canvas.drawText(s, rowPadX + 56f * density, y0 + 38f * density, subP)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        ensureSceneBitmaps(w, h)

        val raw = rawSceneBmp ?: return
        // 1. 绘制可滚动背景层
        canvas.save()
        canvas.translate(0f, -scrollOffsetPx)
        canvas.drawBitmap(raw, 0f, 0f, bgPaint)
        canvas.restore()

        // 2. 底部悬浮 MeiloX 风格双液态玻璃控件（圆形按钮 + 宽胶囊）
        val inset = 16f * density
        val barH = 48f * density
        val top = h - inset - barH
        val gap = 10f * density
        circleRect.set(inset, top, inset + barH, top + barH)
        pillRect.set(circleRect.right + gap, top, w - inset, top + barH)

        drawGlassCapsule(canvas, circleRect, barH * 0.5f)
        drawGlassCapsule(canvas, pillRect, barH * 0.5f)

        // 3. 前景图标与文字
        val fgColor = if (isDark) 0xF5FFFFFF.toInt() else 0xF01C1C1E.toInt()
        val subColor = if (isDark) 0xB3FFFFFF.toInt() else 0x991C1C1E.toInt()

        // 左圆筛选三条横线图标
        iconPaint.color = fgColor
        val cx = circleRect.centerX()
        val cy = circleRect.centerY()
        canvas.drawLine(cx - 7f * density, cy - 4.5f * density, cx + 7f * density, cy - 4.5f * density, iconPaint)
        canvas.drawLine(cx - 5f * density, cy, cx + 5f * density, cy, iconPaint)
        canvas.drawLine(cx - 2.5f * density, cy + 4.5f * density, cx + 2.5f * density, cy + 4.5f * density, iconPaint)

        // 右胶囊文字
        textPaint.color = fgColor
        subTextPaint.color = subColor
        val textX = pillRect.left + 18f * density
        val textY = pillRect.centerY() + 5f * density
        canvas.drawText("MeiloX 液态玻璃", textX, textY, textPaint)
        val pctStr = "${(diffusion * 100f).roundToInt()}%"
        val pctW = subTextPaint.measureText(pctStr)
        canvas.drawText(pctStr, pillRect.right - 16f * density - pctW, textY - 0.5f * density, subTextPaint)
    }

    private fun drawGlassCapsule(canvas: Canvas, rect: RectF, radius: Float) {
        val s = shader
        val rShader = rawShader
        val mShader = mainShader
        val fShader = fillShader
        val mBmp = mainBlurBmp
        val fBmp = fillBlurBmp
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            canvas.isHardwareAccelerated && s != null &&
            rShader != null && mShader != null && fShader != null && mBmp != null && fBmp != null &&
            !mBmp.isRecycled && !fBmp.isRecycled
        ) {
            val scaleX = width.toFloat() / mBmp.width.coerceAtLeast(1)
            val sceneH = rawSceneBmp?.height?.toFloat() ?: height.toFloat()
            val scaleY = sceneH / mBmp.height.coerceAtLeast(1)
            shaderMatrix.reset()
            shaderMatrix.setScale(scaleX, scaleY)
            shaderMatrix.postTranslate(0f, -scrollOffsetPx)
            mShader.setLocalMatrix(shaderMatrix)
            fShader.setLocalMatrix(shaderMatrix)
            rawMatrix.reset()
            rawMatrix.setTranslate(0f, -scrollOffsetPx)
            rShader.setLocalMatrix(rawMatrix)

            s.setInputShader("scene", mShader)
            s.setInputShader("fillScene", fShader)
            s.setInputShader("rawScene", rShader)
            s.setFloatUniform("bounds", 0.5f, 0.5f, width - 0.5f, height - 0.5f)
            s.setFloatUniform("shape", rect.left, rect.top, rect.width(), rect.height())
            s.setFloatUniform("radius", radius)
            s.setFloatUniform("density", density)
            s.setFloatUniform("isDark", if (isDark) 1f else 0f)
            s.setFloatUniform("diffusion", diffusion)
            s.setFloatUniform("refractionScale", tuning.refractionScale)
            s.setFloatUniform("borderOpacity", tuning.borderOpacity)
            s.setFloatUniform("bottomShade", tuning.bottomShade)

            glassPaint.shader = s
            val pad = 40f * density
            canvas.drawRect(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad + 10f * density, glassPaint)
        } else {
            fallbackPaint.color = if (isDark) 0x9920232C.toInt() else 0xCCFFFFFF.toInt()
            canvas.drawRoundRect(rect, radius, radius, fallbackPaint)
        }
    }
}
