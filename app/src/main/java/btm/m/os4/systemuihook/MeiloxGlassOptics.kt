// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import org.json.JSONObject
import kotlin.math.abs

internal const val KEY_MEILOX_GLASS_DIFFUSION = "meilox_glass_diffusion_v1"
internal const val DEFAULT_MEILOX_GLASS_DIFFUSION = 0.72f
internal const val KEY_MEILOX_REFRACTION_SCALE = "meilox_refraction_scale_v1"
internal const val KEY_MEILOX_BORDER_OPACITY = "meilox_border_opacity_v1"
internal const val KEY_MEILOX_BOTTOM_SHADE = "meilox_bottom_shade_v1"
internal const val KEY_MEILOX_PROFILE_VERSION = "meilox_glass_profile_version"
internal const val DEFAULT_MEILOX_REFRACTION_SCALE = 0.84f
internal const val DEFAULT_MEILOX_BORDER_OPACITY = 1.10f
internal const val DEFAULT_MEILOX_BOTTOM_SHADE = 1.20f

private const val LEGACY_MEILOX_DIFFUSION = 0.5f
private const val LEGACY_MEILOX_REFRACTION = 1f
private const val LEGACY_MEILOX_BORDER = 1f
private const val LEGACY_MEILOX_SHADE = 1f

private fun hasUntouchedLegacyMeiloxProfile(preferences: SharedPreferences): Boolean {
    if (preferences.getInt(KEY_MEILOX_PROFILE_VERSION, 0) >= 2) return false
    val diffusion = runCatching { preferences.getFloat(KEY_MEILOX_GLASS_DIFFUSION, LEGACY_MEILOX_DIFFUSION) }
        .getOrDefault(LEGACY_MEILOX_DIFFUSION)
    val refraction = runCatching { preferences.getFloat(KEY_MEILOX_REFRACTION_SCALE, LEGACY_MEILOX_REFRACTION) }
        .getOrDefault(LEGACY_MEILOX_REFRACTION)
    val border = runCatching { preferences.getFloat(KEY_MEILOX_BORDER_OPACITY, LEGACY_MEILOX_BORDER) }
        .getOrDefault(LEGACY_MEILOX_BORDER)
    val shade = runCatching { preferences.getFloat(KEY_MEILOX_BOTTOM_SHADE, LEGACY_MEILOX_SHADE) }
        .getOrDefault(LEGACY_MEILOX_SHADE)
    return abs(diffusion - LEGACY_MEILOX_DIFFUSION) < 0.025f &&
        abs(refraction - LEGACY_MEILOX_REFRACTION) < 0.025f &&
        abs(border - LEGACY_MEILOX_BORDER) < 0.025f &&
        abs(shade - LEGACY_MEILOX_SHADE) < 0.025f
}

internal fun normalizeMeiloxGlassDiffusion(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1f) else DEFAULT_MEILOX_GLASS_DIFFUSION

internal fun normalizeMeiloxRefractionScale(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0.5f, 1.2f) else DEFAULT_MEILOX_REFRACTION_SCALE

internal fun normalizeMeiloxBorderOpacity(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1.5f) else DEFAULT_MEILOX_BORDER_OPACITY

internal fun normalizeMeiloxBottomShade(value: Float): Float =
    if (value.isFinite()) value.coerceIn(0f, 1.5f) else DEFAULT_MEILOX_BOTTOM_SHADE

/**
 * Move untouched v1 defaults to the darker, more diffused Glasmio reference profile once.
 * Deliberate user tuning is preserved and the marker prevents later installs from overwriting it.
 */
internal fun migrateMeiloxGlassProfile(preferences: SharedPreferences?) {
    if (preferences == null || preferences.getInt(KEY_MEILOX_PROFILE_VERSION, 0) >= 2) return
    val untouched = hasUntouchedLegacyMeiloxProfile(preferences)
    runCatching {
        preferences.edit().apply {
            if (untouched) {
                putFloat(KEY_MEILOX_GLASS_DIFFUSION, DEFAULT_MEILOX_GLASS_DIFFUSION)
                putFloat(KEY_MEILOX_REFRACTION_SCALE, DEFAULT_MEILOX_REFRACTION_SCALE)
                putFloat(KEY_MEILOX_BORDER_OPACITY, DEFAULT_MEILOX_BORDER_OPACITY)
                putFloat(KEY_MEILOX_BOTTOM_SHADE, DEFAULT_MEILOX_BOTTOM_SHADE)
            }
            putInt(KEY_MEILOX_PROFILE_VERSION, 2)
        }.apply()
    }
}

internal fun readMeiloxGlassDiffusion(preferences: SharedPreferences?): Float {
    if (preferences == null) return DEFAULT_MEILOX_GLASS_DIFFUSION
    if (hasUntouchedLegacyMeiloxProfile(preferences)) return DEFAULT_MEILOX_GLASS_DIFFUSION
    val raw = runCatching { preferences.getFloat(KEY_MEILOX_GLASS_DIFFUSION, DEFAULT_MEILOX_GLASS_DIFFUSION) }
        .getOrDefault(DEFAULT_MEILOX_GLASS_DIFFUSION)
    return normalizeMeiloxGlassDiffusion(raw)
}

internal data class MeiloxGlassTuning(
    val refractionScale: Float = DEFAULT_MEILOX_REFRACTION_SCALE,
    val borderOpacity: Float = DEFAULT_MEILOX_BORDER_OPACITY,
    val bottomShade: Float = DEFAULT_MEILOX_BOTTOM_SHADE,
) {
    fun normalized() = copy(
        refractionScale = normalizeMeiloxRefractionScale(refractionScale),
        borderOpacity = normalizeMeiloxBorderOpacity(borderOpacity),
        bottomShade = normalizeMeiloxBottomShade(bottomShade),
    )
}

internal fun readMeiloxGlassTuning(preferences: SharedPreferences?): MeiloxGlassTuning {
    if (preferences == null) return MeiloxGlassTuning()
    if (hasUntouchedLegacyMeiloxProfile(preferences)) return MeiloxGlassTuning()
    return MeiloxGlassTuning(
        refractionScale = runCatching { preferences.getFloat(KEY_MEILOX_REFRACTION_SCALE, DEFAULT_MEILOX_REFRACTION_SCALE) }
            .getOrDefault(DEFAULT_MEILOX_REFRACTION_SCALE),
        borderOpacity = runCatching { preferences.getFloat(KEY_MEILOX_BORDER_OPACITY, DEFAULT_MEILOX_BORDER_OPACITY) }
            .getOrDefault(DEFAULT_MEILOX_BORDER_OPACITY),
        bottomShade = runCatching { preferences.getFloat(KEY_MEILOX_BOTTOM_SHADE, DEFAULT_MEILOX_BOTTOM_SHADE) }
            .getOrDefault(DEFAULT_MEILOX_BOTTOM_SHADE),
    ).normalized()
}

internal fun writeMeiloxGlassTuning(
    context: Context,
    service: XposedService?,
    tuning: MeiloxGlassTuning,
) {
    val safe = tuning.normalized()
    val write: (SharedPreferences) -> Unit = { prefs ->
        prefs.edit()
            .putFloat(KEY_MEILOX_REFRACTION_SCALE, safe.refractionScale)
            .putFloat(KEY_MEILOX_BORDER_OPACITY, safe.borderOpacity)
            .putFloat(KEY_MEILOX_BOTTOM_SHADE, safe.bottomShade)
            .putInt(KEY_MEILOX_PROFILE_VERSION, 2)
            .apply()
    }
    write(context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE))
    service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.let(write)
}

internal fun completeMeiloxGlassTuningPreset(values: JSONObject) {
    fun put(key: String, value: Float) {
        if (!values.has(key)) values.put(key, JSONObject().put("type", "float").put("value", value))
    }
    put(KEY_MEILOX_REFRACTION_SCALE, DEFAULT_MEILOX_REFRACTION_SCALE)
    put(KEY_MEILOX_BORDER_OPACITY, DEFAULT_MEILOX_BORDER_OPACITY)
    put(KEY_MEILOX_BOTTOM_SHADE, DEFAULT_MEILOX_BOTTOM_SHADE)
}

internal fun writeMeiloxGlassDiffusion(
    context: Context,
    service: XposedService?,
    diffusion: Float,
) {
    val safe = normalizeMeiloxGlassDiffusion(diffusion)
    val prefs = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)
    prefs.edit().putFloat(KEY_MEILOX_GLASS_DIFFUSION, safe)
        .putInt(KEY_MEILOX_PROFILE_VERSION, 2).apply()
    service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.edit()
        ?.putFloat(KEY_MEILOX_GLASS_DIFFUSION, safe)
        ?.putInt(KEY_MEILOX_PROFILE_VERSION, 2)
        ?.apply()
}

/**
 * 1:1 复刻自 MeiloX / NEORUAA Glasmio（iOS 27 QuartzCore AIR 液态玻璃）共享 AGSL 核心库：
 * 1. iOS 27 `supercircle_sdf` 连续超圆轮廓与边界法线（`GlassSdf.kt`）；
 * 2. 内凹 + 外凸双射线折射与按尺寸/边距连续变化的 `5dp` 主模糊 + `8dp` 弥散层（`NavigationGlassGeometry.kt` + `NavigationGlassFilter.kt`）；
 * 3. `DARKEN/LIGHTEN` + `normal` 弥散融合 + 非线性高亮滚降 + 色度补偿 + 黑白场映射 + `faceFill`（`GlassDiffusion.kt` + `NavigationMaterialRenderer.kt`）；
 * 4. 形状外侧 `0.5333333dp` 玻璃厚度暗棱（`NativeGlassEdges.kt` `nativeGlassStrokeKeyFill` + `nativeGlassBackgroundCompletion`，绝不侵占内部亮边）与 `8dp` 偏移顶部高斯内暗环（`36dp` 范围）；
 * 5. Apple 实测 `RegularHighlight` 4x5 `CAColorMatrix` 0° 正上下 `1dp` 锋利亮棱 + `8dp` 丝绒光晕（`HighlightStyle.kt` + `NativeVibrantColorMatrix.kt`，保留完整未截断峰值 `cov` 与预乘 Over 合成）。
 *
 * 所有静态卡片、单层形变覆盖层、设置页实时预览与局部窗口玻璃均 100% 共享此份方程，保证全链路零色差零跳变。
 */
internal const val MEILOX_AIR_OPTICS_FUNCTIONS_AGSL = """
float2 meiloxSafeNormal(float2 v) {
    return v / max(length(v), 0.000001);
}

// 1:1 复刻 Glasmio `GlassSdf.kt` (`NativeGlassRoundedDistance` + `NativeGlassRoundedNormal`)
// 返回 float3(normal.x, normal.y, signedDistance)，内部为负、外部为正
float3 meiloxBoundaryField(float2 local, float2 halfExtent, float radius) {
    if (radius <= 0.000001) {
        float2 edge = abs(local) - halfExtent;
        float2 signs = float2(local.x < 0.0 ? -1.0 : 1.0, local.y < 0.0 ? -1.0 : 1.0);
        float2 normal = signs * (edge.x > edge.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        return float3(normal, max(edge.x, edge.y));
    }
    float r = max(radius, 0.001);
    float expandedRadius = r * 1.5286649465560913;
    float2 curvature = clamp(2.8915570351735034 -
        1.4457785175867517 * (halfExtent * 2.0) / expandedRadius, 0.0, 1.0);
    float baseRadius = mix(expandedRadius, r, max(curvature.x, curvature.y));
    float2 edge = abs(local) - halfExtent;
    float2 circle = edge + baseRadius;
    float interior = min(max(circle.x, circle.y), 0.0);
    float2 z = max((edge + expandedRadius) / expandedRadius, 0.0);
    float largest = max(z.x, z.y);
    float t = largest > 0.0 ? clamp(min(z.x, z.y) / largest, 0.0, 1.0) : 0.0;
    float d = length(z);
    float polynomial = ((((-0.926054 * t + 3.15601) * t - 3.64122) * t +
        1.26803) * t + 0.268531) * t * t;
    float raw = d + 1.0 - 1.0 / max(1.0 - polynomial * clamp(d, 0.0, 1.0), 0.0001);
    float alternate = 0.3458344340324402 +
        0.6541655659675598 * length(max(1.5286649465560913 * z - 0.528665, 0.0));
    float weight = clamp((z.y > z.x ? 1.0 : -1.0) * (t - 1.0) + 0.5, 0.0, 1.0);
    float corrected = mix(mix(raw, alternate, curvature.x), mix(raw, alternate, curvature.y), weight);
    float distance = interior + expandedRadius * (corrected - 1.0);
    float2 positiveNormal = meiloxSafeNormal(max(circle, 0.0));
    if (positiveNormal.x + positiveNormal.y <= 0.0) {
        positiveNormal = circle.x > circle.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
    }
    float2 normal = meiloxSafeNormal(positiveNormal * float2(local.x < 0.0 ? -1.0 : 1.0, local.y < 0.0 ? -1.0 : 1.0));
    return float3(normal, distance);
}

float meiloxDisplacement(float signedDistance, float inverseHeight, float signedAmount) {
    if (inverseHeight <= 0.000001 || abs(signedAmount) <= 0.000001) return 0.0;
    float u = clamp(-signedDistance * inverseHeight, 0.0, 1.0);
    return signedAmount * (1.0 - clamp(sqrt(u * (2.0 - u)), 0.0, 1.0));
}

float meiloxRefractionWeight(float signedDistance, float threshold0, float threshold1, float opacity) {
    float width = threshold1 - threshold0;
    float progress = width != 0.0 ? clamp((signedDistance - threshold0) / width, 0.0, 1.0)
        : step(threshold1, signedDistance);
    return opacity * progress;
}

float meiloxLod(float radiusPx) {
    float scaledRadius = max(radiusPx, 0.0) * 1.6;
    return max(log2(scaledRadius < 2.0 ? (1.0 + scaledRadius * 0.5) : scaledRadius), 0.0);
}

// 1:1 复刻 Glasmio `NavigationGlassGeometry.kt:50-55` + `NavigationGlassFilter.kt:631-636`
float meiloxMainBlurMix(float displacedSd, float minExtentDp, float density) {
    float sizeProgress = clamp((minExtentDp - 64.0) / 96.0, 0.0, 1.0);
    float dist0 = -minExtentDp * 0.5;
    float alpha0 = 0.8 * sizeProgress;
    float alpha1 = 0.4 * sizeProgress;
    float d = displacedSd / max(density, 0.00001);
    float opacity = d < -1.0
        ? mix(alpha0, alpha1, clamp((d - dist0) / max(-1.0 - dist0, 0.00001), 0.0, 1.0))
        : (d < 0.0 ? mix(alpha1, 0.5, d + 1.0) : 1.0);
    float mainRadius = 5.0 * density;
    return clamp(meiloxLod(mainRadius * opacity) / max(meiloxLod(mainRadius), 0.0001), 0.0, 1.0);
}

float meiloxGaussianTail(float value) {
    float x = clamp(value, -2.0, 2.0);
    float q = x * x;
    return (((0.00295448 * q - 0.03445430) * q + 0.168213) * q - 0.560546) * x + 0.5;
}

float meiloxHighlightStrip(float depth, float height, float curvature, float aa) {
    float u = clamp(depth / max(height, 0.000001), 0.0, 1.0);
    float profile = mix(u < 1.0 ? 1.0 : 0.0, 1.0 - u, curvature);
    return profile * clamp(depth / aa + 0.5, 0.0, 1.0)
        * clamp((height - depth) / aa + 0.5, 0.0, 1.0);
}

float meiloxHighlightAngular(float alignment, float threshold) {
    return clamp((alignment - threshold) / max(1.0 - threshold, 0.000001), 0.0, 1.0);
}

float meiloxHighlightBias(float coverage, float bias) {
    return coverage / max(1.0 + bias * (1.0 - coverage), 0.000001);
}

float meiloxShapeCoverage(float sd, float2 normal) {
    float aa = max(abs(normal.x) + abs(normal.y), 0.0001);
    return clamp(0.5 - sd / aa, 0.0, 1.0);
}

// 1:1 复刻 Glasmio `NativeGlassEdges.kt:26-35`（严格绘制在形状外侧 sd ∈ [0, +0.5333333dp]，绝不啃内部亮边！）
float meiloxStrokeKeyFill(float sd, float2 normal, float coverage, float density, float threshold) {
    float aa = max(abs(normal.x) + abs(normal.y), 0.0001);
    float height = 0.5333333333 * density;
    float strip = (1.0 - coverage) * clamp((height - sd) / aa + 0.5, 0.0, 1.0);
    float key = strip * meiloxHighlightAngular(normal.x, threshold);
    float fill = strip * meiloxHighlightAngular(-normal.x, threshold);
    return meiloxHighlightBias(key, 0.5) + meiloxHighlightBias(fill, 0.5);
}

// 1:1 复刻 Glasmio `NativeGlassEdges.kt:36-41`（8dp 偏移顶部高斯内暗环，完整 36dp 作用范围）
float meiloxRingCoverage(float shiftedSd, float coverage, float density) {
    float a = shiftedSd / (5.0 * density) * 0.7071067812;
    float b = (shiftedSd + 4.0 * density) / (5.0 * density) * 0.7071067812;
    return clamp(meiloxGaussianTail(a) - meiloxGaussianTail(b), 0.0, 1.0) * 0.06 * coverage;
}

// 1:1 复刻 Glasmio `HighlightStyle.kt:106-123`（正上下 0° 对称 1dp 锐光条 + 8dp 丝绒光晕；保留完整未截断峰值 cov！）
float meiloxCasdfHighlightCoverage(float sd, float2 normal, float density) {
    float depth = -sd;
    if (depth < -5.0 || depth >= 8.0 * density + 1.0) return 0.0;
    float2 n = meiloxSafeNormal(normal);
    float aa = max(abs(n.x) + abs(n.y), 0.0001);
    // angle = 0 rad => lightDir = (0, -1) => alignment = -n.y
    float alignment = -n.y;
    float direct = meiloxHighlightStrip(depth, density, 0.75, aa);
    float diffuse = meiloxHighlightStrip(depth, 8.0 * density, 1.0, aa);
    float spread = 0.17364818;        // cos(1.3962634016) = cos(80 deg)
    float diffuseSpread = 0.61566148; // cos(1.3962634016 * 0.65) = cos(52 deg)
    float key = direct * meiloxHighlightAngular(alignment, spread);
    float fill = direct * meiloxHighlightAngular(-alignment, spread);
    float diffuseKey = diffuse * meiloxHighlightAngular(alignment, diffuseSpread);
    float diffuseFill = diffuse * meiloxHighlightAngular(-alignment, diffuseSpread);
    return key + fill + meiloxHighlightBias(diffuseKey, 11.3333333333)
        + meiloxHighlightBias(diffuseFill, 11.3333333333);
}

// 1:1 复刻 Glasmio `NavigationMaterialRenderer.kt:350-370` + `GlassDiffusion.kt:45-83`
// 保留扩展动态范围（不提前 clamp），让高亮边缘的 white=1.125/1.03 完整传递至 RegularHighlight
float3 meiloxApplyFace(float3 color, float minExtentDp, float isDark, float diffusion) {
    float d = clamp(diffusion, 0.0, 1.0);
    float lower = clamp(2.0 * d, 0.0, 1.0);
    float upper = clamp((d - 0.5) * 2.0, 0.0, 1.0);
    float3 lumaVec = float3(0.2126, 0.7152, 0.0722);
    float lum = dot(color, lumaVec);
    if (isDark > 0.5) {
        float baseRollOff = minExtentDp > 128.0 ? 0.65 : 0.40;
        float clearRollOff = mix(0.40, 0.55, clamp((minExtentDp - 64.0) / 40.0, 0.0, 1.0));
        float rollOff = d >= 0.5 ? baseRollOff : mix(clearRollOff, baseRollOff, lower);
        if (rollOff > 0.0) {
            float gain = clamp(1.0 - lum * rollOff, 0.0, 1.0);
            color = mix(float3(lum * gain), color * gain, 1.0 + 0.3 * (1.0 - gain));
            lum = dot(color, lumaVec);
        }
        // black = 0.125, white = 1.125, saturation = 1.3
        color = float3(lum * (1.125 - 0.125) + 0.125) + (color - float3(lum)) * 1.3;
        if (upper > 0.001) {
            color = mix(color, float3(0.125), 0.5 * upper);
        }
    } else {
        // black = 0.4, white = 1.03, saturation = 1.2
        color = float3(lum * (1.03 - 0.40) + 0.40) + (color - float3(lum)) * 1.2;
        float lightFillAlpha = d < 0.5 ? (0.2 * lower) : (0.2 + 0.3 * upper);
        color = mix(color, float3(1.0), lightFillAlpha);
    }
    return color;
}

// 1:1 复刻 Glasmio `NativeVibrantColorMatrix.RegularHighlight`（Apple 实测 4x5 CAColorMatrix + 预乘 Over）
float4 meiloxVibrantHighlightOver(float4 completed, float3 original, float hlMask) {
    if (hlMask <= 0.0005) return completed;
    float3 actual = completed.rgb + (1.0 - completed.a) * original;
    float3 transformed = float3(
        dot(float3(1.1201999187, -0.1894000024, -0.0189999994), actual) + 0.1471000016,
        dot(float3(-0.0562999994, 0.9870999455, -0.0190999992), actual) + 0.1471000016,
        dot(float3(-0.0562999994, -0.1893000007, 1.1574000120), actual) + 0.1471000016
    );
    float3 straight = clamp(transformed, float3(-0.75), float3(1.2));
    float4 light = float4(straight * hlMask, hlMask);
    return light + completed * (1.0 - light.a);
}

// 1:1 复刻 Glasmio `NativeGlassCompletion.kt` + `NavigationGlassFilter.kt` + `NativeGlassEdges.kt` 完整合成管线
// 返回合法预乘 float4(rgb, alpha)，可直接输出给 Android Canvas SrcOver
float4 meiloxEvaluateAirGlassTuned(
    float3 innerColor,
    float3 fillColor,
    float3 outerColor,
    float3 original,
    float4 shadowResult,
    float outerWeight,
    float sd,
    float shiftedSd,
    float2 normal,
    float minExtentDp,
    float density,
    float isDark,
    float diffusion,
    float highlightIntensity,
    float fillMask,
    float borderOpacity,
    float bottomShade
) {
    float coverage = meiloxShapeCoverage(sd, normal);
    float keyThreshold = mix(-0.27563736, 0.25881904, isDark); // cos(1.850049) / cos(1.308997)
    float key = (coverage < 1.0 && fillMask < 0.999)
        ? meiloxStrokeKeyFill(sd, normal, coverage, density, keyThreshold) * (1.0 - fillMask) * borderOpacity
        : 0.0;
    float ring = (coverage > 0.0 && sd >= -36.0 * density && fillMask < 0.999)
        ? meiloxRingCoverage(shiftedSd, coverage, density) * (1.0 - fillMask) * borderOpacity
        : 0.0;

    if (coverage <= 0.0 && key <= 0.000001 && shadowResult.a <= 0.000001 && ring <= 0.000001) {
        return float4(0.0);
    }

    float4 faceResult = float4(original, 1.0);
    if (coverage > 0.0) {
        float d = clamp(diffusion, 0.0, 1.0);
        float lower = clamp(2.0 * d, 0.0, 1.0);
        float upper = clamp((d - 0.5) * 2.0, 0.0, 1.0);
        float minMaxScale = d < 0.5 ? (0.75 + 0.25 * lower) : 1.0;
        float minMax = 0.9 * minMaxScale;
        float normalW = d < 0.5 ? (0.5 * lower) : (0.5 + 0.5 * upper);

        // 1. DARKEN (深色) / LIGHTEN (浅色) + normal 弥散层融合
        float3 color = innerColor;
        float3 minMaxColor = isDark > 0.5 ? min(color, fillColor) : max(color, fillColor);
        color = mix(color, minMaxColor, minMax);
        color = mix(color, fillColor, normalW);

        // 2. 外沿 1dp 反向外折射切面叠加
        if (outerWeight > 0.001) {
            color = mix(color, outerColor, outerWeight);
        }

        // 3. QuartzCore AIR Face 色彩管线
        faceResult = float4(meiloxApplyFace(color, minExtentDp, isDark, diffusion), 1.0);
        faceResult.rgb = mix(faceResult.rgb, faceResult.rgb * (1.0 - 0.20 * bottomShade), bottomShade);
    }

    // 4. 覆盖率 + 投影 + 8dp 偏移顶部高斯内暗环
    float4 covered = mix(shadowResult, faceResult, coverage);
    covered.rgb *= (1.0 - ring);
    covered.a = covered.a * (1.0 - ring) + ring;

    // 5. 外侧 0.5333333dp 左右微暗折射描边完成（NativeGlassEdges.kt:42-57，适配 RGBA8 非负预乘 SrcOver）
    float4 completed = covered;
    if (key > 0.000001) {
        float alpha = covered.a;
        float3 color = covered.rgb;
        if (alpha < 1.0) {
            float3 originalFace = meiloxApplyFace(original, minExtentDp, isDark, diffusion);
            float3 corrected = min(originalFace, original);
            float3 completion = mix(original, corrected, key);
            color += (1.0 - alpha) * completion;
        }
        color *= float3(1.0) + (-0.3 * key) * (float3(3.0) - 2.0 * color);
        float extendedAlpha = clamp(alpha + (1.0 - alpha) * key, 0.0, 1.0);
        if (alpha < 1.0) {
            // 解出非负预乘 (relRgb, extendedAlpha)，确保 RGBA8 Canvas SrcOver 到 original 后与 F16 精确一致
            float3 rel = color - (1.0 - extendedAlpha) * original;
            if (min(min(rel.r, rel.g), rel.b) < 0.0) {
                float3 needA = float3(
                    original.r > 0.0001 ? 1.0 - color.r / original.r : 0.0,
                    original.g > 0.0001 ? 1.0 - color.g / original.g : 0.0,
                    original.b > 0.0001 ? 1.0 - color.b / original.b : 0.0
                );
                extendedAlpha = clamp(max(extendedAlpha, max(max(needA.r, needA.g), needA.b)), 0.0, 1.0);
                rel = color - (1.0 - extendedAlpha) * original;
            }
            color = rel;
        }
        completed = float4(color, extendedAlpha);
    }

    // 6. 0° 正上下 1dp 锋利高光棱 + 8dp 丝绒漫反射光晕（RegularHighlight 4x5 CAColorMatrix）
    float hlMask = meiloxCasdfHighlightCoverage(sd, normal, density) * highlightIntensity * (1.0 - fillMask);
    if (hlMask > 0.0005) {
        completed = meiloxVibrantHighlightOver(completed, original, hlMask);
    }

    float outA = clamp(completed.a, 0.0, 1.0);
    float3 outRgb = clamp(completed.rgb, float3(0.0), float3(outA));
    return float4(outRgb, outA);
}

// Compatibility overload for the existing single-layer and preview shaders. Their material
// contract keeps the original refraction, edge, and bottom-shade defaults.
float4 meiloxEvaluateAirGlass(
    float3 innerColor,
    float3 fillColor,
    float3 outerColor,
    float3 original,
    float4 shadowResult,
    float outerWeight,
    float sd,
    float shiftedSd,
    float2 normal,
    float minExtentDp,
    float density,
    float isDark,
    float diffusion,
    float highlightIntensity,
    float fillMask
) {
    return meiloxEvaluateAirGlassTuned(
        innerColor, fillColor, outerColor, original, shadowResult, outerWeight,
        sd, shiftedSd, normal, minExtentDp, density, isDark, diffusion,
        highlightIntensity, fillMask, 1.0, 0.0
    );
}
"""
