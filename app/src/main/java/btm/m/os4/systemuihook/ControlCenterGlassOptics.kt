// SPDX-License-Identifier: GPL-3.0-only
// Adapted from LiquidTab v2.2.0, mi_home/native/payload/kyant_folder_scene.frag.
// https://github.com/big-dictator/LiquidTab/tree/v2.2.0
// Rounded-rectangle refraction follows Kyant (Copyright 2025 Kyant, Apache-2.0).
package btm.m.os4.systemuihook

internal const val CONTROL_CENTER_GLASS_OPTICS = """
    uniform shader scene;
    uniform shader fillScene;
    uniform shader rawScene;
    uniform shader outgoing;
    uniform float sceneMix;
    uniform float2 oldOffset;
    uniform float2 oldScale;
    uniform float2 origin;
    uniform float4 axes;
    uniform float2 frameSize;
    uniform float2 frameScale;
    uniform float4 shape;
    uniform float radius;
    uniform float density;
    uniform float continuousCorner;
    uniform float solidSelection;
    uniform float glassMode;
    uniform float meiloxDiffusion;
    uniform float meiloxIsDark;
    uniform float meiloxRefractionScale;
    uniform float meiloxBorderOpacity;
    uniform float meiloxBottomShade;
    uniform float sceneBrightness;
    uniform float levelTop;
    $MEILOX_AIR_OPTICS_FUNCTIONS_AGSL

    half4 sampleSceneLocal(float2 localPt) {
        float2 screenPoint = origin + localPt.x * axes.xy + localPt.y * axes.zw;
        float2 samplePoint = clamp(screenPoint, float2(0.5), max(frameSize - 0.5, float2(0.5)));
        half4 b = scene.eval(samplePoint * frameScale);
        if (sceneMix < 1.0) {
            b = mix(outgoing.eval((screenPoint + oldOffset) * oldScale), b, half(sceneMix));
        }
        return b;
    }

    half4 sampleFillLocal(float2 localPt) {
        float2 screenPoint = origin + localPt.x * axes.xy + localPt.y * axes.zw;
        float2 samplePoint = clamp(screenPoint, float2(0.5), max(frameSize - 0.5, float2(0.5)));
        half4 b = fillScene.eval(samplePoint * frameScale);
        if (sceneMix < 1.0) {
            b = mix(outgoing.eval((screenPoint + oldOffset) * oldScale), b, half(sceneMix));
        }
        return b;
    }

    half4 sampleRawLocal(float2 localPt) {
        float2 screenPoint = origin + localPt.x * axes.xy + localPt.y * axes.zw;
        float2 samplePoint = clamp(screenPoint, float2(0.5), max(frameSize - 0.5, float2(0.5)));
        half4 b = rawScene.eval(samplePoint * frameScale);
        if (sceneMix < 1.0) {
            b = mix(outgoing.eval((screenPoint + oldOffset) * oldScale), b, half(sceneMix));
        }
        return b;
    }

    float3 roundedContour(float2 center, float2 halfSize) {
        float2 delta = abs(center) - halfSize + radius;
        float2 outside = max(delta, 0.0);
        float outsideLength = length(outside);
        float2 signs = mix(float2(-1.0), float2(1.0), step(float2(0.0), center));
        float2 n = outsideLength > 0.0001 ? outside / outsideLength :
            (delta.x > delta.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        float sd = outsideLength + min(max(delta.x, delta.y), 0.0) - radius;
        if (continuousCorner < 0.5 || min(delta.x, delta.y) <= 0.0 || radius <= 0.0) {
            return float3(signs * n, sd);
        }

        // A single superellipse matches the measured card corners. Its distance and
        // normal come from the same implicit curve, including at the straight sides.
        const float exponent = 2.46;
        float extent = max(delta.x, delta.y);
        float2 q = delta / extent;
        float2 gradient = pow(q, float2(exponent - 1.0));
        float norm = pow(dot(q, gradient), 1.0 / exponent);
        float gradientLength = max(length(gradient), 0.00001);
        float dist = (extent * norm - radius) * pow(norm, exponent - 1.0) / gradientLength;
        return float3(signs * gradient / gradientLength, dist);
    }

    half4 main(float2 xy) {
        float2 center = xy - shape.xy - shape.zw * 0.5;
        float localPixel = 1.0 / max(0.25, min(length(axes.xy), length(axes.zw)));
        half3 porcelain = half3(0.993, 0.979, 0.994);
        float fill = smoothstep(levelTop - localPixel, levelTop + localPixel, xy.y);

        // 模式 2：1:1 正宗 MeiloX / Glasmio (iOS 27 QuartzCore AIR) 共存液态玻璃
        if (glassMode > 1.5) {
            float safeDensity = max(density, 0.5);
            // 为外侧 0.5333333dp 玻璃厚度暗棱精准预留 0.55dp 绘制空间，避免被 View 边界裁切，绝不侵占内部 1dp 亮边
            float edgeGuard = 0.55 * safeDensity;
            float2 bodyHalf = max(shape.zw * 0.5 - float2(edgeGuard), float2(1.0));
            float bodyRadius = min(max(radius - edgeGuard, 0.0), min(bodyHalf.x, bodyHalf.y));
            float3 mField = meiloxBoundaryField(center, bodyHalf, bodyRadius);
            float sd = mField.z;
            float2 normal = mField.xy;
            if (sd > 0.5333333333 * safeDensity + 1.5) return half4(0.0);

            if (solidSelection > 0.5) {
                float solidCov = meiloxShapeCoverage(sd, normal);
                return half4(porcelain * half(solidCov), half(solidCov));
            }

            float minExtentDp = (min(bodyHalf.x, bodyHalf.y) * 2.0) / safeDensity;
            float innerH = min(minExtentDp * 0.25, 20.0) * safeDensity;
            float innerAmt = -min(minExtentDp * 0.5, 60.0) * safeDensity;
            float outerH = max(16.0, minExtentDp * 0.2) * safeDensity;
            float outerAmt = max(16.0, minExtentDp * 0.25) * safeDensity;

            // 真实背景（供外侧 0.533dp 暗棱背景完成与 RegularHighlight 重建）
            float3 original = float3(sampleRawLocal(xy).rgb) * sceneBrightness;

            // 内折射射线 + 1:1 Glasmio 尺寸/边距动态模糊（raw <-> 5dp main）
            float innerDisp = meiloxDisplacement(sd, 1.0 / max(innerH, 0.001), innerAmt * meiloxRefractionScale);
            float2 innerPt = xy + normal * innerDisp;
            float innerMainWeight = meiloxMainBlurMix(sd + innerDisp, minExtentDp, safeDensity);
            float3 innerRaw = float3(sampleRawLocal(innerPt).rgb) * sceneBrightness;
            float3 innerMain = float3(sampleSceneLocal(innerPt).rgb) * sceneBrightness;
            float3 innerColor = mix(innerRaw, innerMain, innerMainWeight);

            // 8dp 弥散层对称 2-tap 采样（偏移 1:1 对齐 nativeGlassLod(8dp) * 0.25）
            float fillOff = meiloxLod(8.0 * safeDensity) * 0.25;
            float3 fillColor = (float3(sampleFillLocal(xy - float2(fillOff)).rgb) +
                float3(sampleFillLocal(xy + float2(fillOff)).rgb)) * (0.5 * sceneBrightness);

            // 外沿 1dp 反向外折射切面（98% 内部像素早退跳过）
            float outerWeight = meiloxRefractionWeight(sd, -safeDensity, 0.0, 0.6);
            float3 outerColor = innerColor;
            if (outerWeight > 0.001) {
                float outerDisp = meiloxDisplacement(sd, 1.0 / max(outerH, 0.001), outerAmt * meiloxRefractionScale);
                outerColor = float3(sampleSceneLocal(xy + normal * outerDisp).rgb) * sceneBrightness;
            }

            // 8dp 偏移顶部高斯内暗环（完整 36dp 作用范围）
            float shiftedSd = 0.0;
            if (sd < 1.0 && sd >= -36.0 * safeDensity) {
                shiftedSd = meiloxBoundaryField(center - float2(0.0, 8.0 * safeDensity), bodyHalf, bodyRadius).z;
            }

            float4 glassRgba = meiloxEvaluateAirGlassTuned(
                innerColor, fillColor, outerColor, original, float4(0.0), outerWeight,
                sd, shiftedSd, normal, minExtentDp, safeDensity,
                meiloxIsDark, meiloxDiffusion, 1.0, fill, meiloxBorderOpacity,
                meiloxBottomShade * smoothstep(0.55, 1.0,
                    clamp((xy.y - shape.y) / max(shape.w, 1.0), 0.0, 1.0))
            );
            if (fill > 0.001) {
                float bodyCov = meiloxShapeCoverage(sd, normal);
                float4 fillRgba = float4(float3(porcelain) * bodyCov, bodyCov);
                glassRgba = mix(glassRgba, fillRgba, fill);
            }
            return half4(glassRgba);
        }

        // 模式 0/1：100% 保留原有 CONTROL / CLEAR 液态玻璃公式零改动
        float3 contour = roundedContour(center, shape.zw * 0.5);
        float aa = max(0.75 * localPixel, 0.5);
        float coverage = 1.0 - smoothstep(-aa, aa, contour.z);
        if (coverage <= 0.0) return half4(0.0);
        if (solidSelection > 0.5) return half4(porcelain * half(coverage), half(coverage));

        float clearGlass = glassMode > 0.5 ? 1.0 : 0.0;
        // On a 191 px disk the extreme rim samples across the center. Its displacement
        // falls to ~33 px at 10 px in and ~7 px at 16 px in. Keep the interior undisturbed.
        float scale = max(density / 2.7, 0.5 * localPixel);
        float depth = max(-contour.z, 0.0) / scale;
        float bend = min(108.1 * scale, 0.57 * min(shape.z, shape.w)) *
            exp(-pow(max(depth, 0.0001) / 8.92, 1.75));
        half4 backdrop = sampleSceneLocal(xy - bend * contour.xy);

        half3 luma = half3(0.2126, 0.7152, 0.0722);
        // The photographed glass has a neutral floor and transmits more chroma than luma.
        half gray = dot(backdrop.rgb, luma);
        half3 color = half3(0.244, 0.245, 0.253) + 0.526 * backdrop.rgb - 0.219 * gray;

        color = mix(color, backdrop.rgb, half(clearGlass)) * half(sceneBrightness);
        color = mix(color, porcelain, half(fill));

        // Distances below are in pixels of the 1080-wide, 2.7x reference. The contact
        // shadow is outside the face. The two reflections share a single peak at each pole.
        float face = clamp(0.5 + (depth - 1.61) / max(1.59, localPixel / scale), 0.0, 1.0);
        float tail = max(depth - 2.40, 0.0);
        float pole = abs(contour.y);
        float energy = pow(max(pole, 0.0001), 3.09) * (0.49 * exp(-tail / 1.14) + 0.10 * exp(-tail / 6.69));
        half3 reflected = min(half3(1.0), color + (color + half3(0.51)) * half(energy * (1.0 - fill)));
        float contact = (1.0 - face) * (1.0 - 0.322 - 0.671 * pole * pole);
        // A translucent black contact lets the actual panel color show through the contour.
        // The level moves inside the track. Only a solid tile takes over the entire silhouette.
        return half4(reflected * half(face * coverage), half((face + contact) * coverage));
    }
"""
