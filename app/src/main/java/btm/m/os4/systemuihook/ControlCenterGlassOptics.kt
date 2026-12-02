// SPDX-License-Identifier: GPL-3.0-only
// Adapted from LiquidTab v2.2.0, mi_home/native/payload/kyant_folder_scene.frag.
// https://github.com/big-dictator/LiquidTab/tree/v2.2.0
// Rounded-rectangle refraction follows Kyant (Copyright 2025 Kyant, Apache-2.0).
package btm.m.os4.systemuihook

internal const val CONTROL_CENTER_GLASS_OPTICS = """
    uniform shader scene;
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
    uniform float clearGlass;
    uniform float sceneBrightness;
    uniform float levelTop;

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
        float3 contour = roundedContour(center, shape.zw * 0.5);
        float localPixel = 1.0 / max(0.25, min(length(axes.xy), length(axes.zw)));
        float aa = max(0.75 * localPixel, 0.5);
        float coverage = 1.0 - smoothstep(-aa, aa, contour.z);
        if (coverage <= 0.0) return half4(0.0);

        half3 porcelain = half3(0.993, 0.979, 0.994);
        if (solidSelection > 0.5) return half4(porcelain * half(coverage), half(coverage));

        // On a 191 px disk the extreme rim samples across the center. Its displacement
        // falls to ~33 px at 10 px in and ~7 px at 16 px in. Keep the interior undisturbed.
        float scale = max(density / 2.7, 0.5 * localPixel);
        float depth = max(-contour.z, 0.0) / scale;
        float bend = min(108.1 * scale, 0.57 * min(shape.z, shape.w)) *
            exp(-pow(depth / 8.92, 1.75));
        float2 refracted = xy - bend * contour.xy;
        float2 screenPoint = origin + refracted.x * axes.xy + refracted.y * axes.zw;
        float2 samplePoint = clamp(screenPoint, float2(0.5), max(frameSize - 0.5, float2(0.5)));
        half4 backdrop = scene.eval(samplePoint * frameScale);
        if (sceneMix < 1.0) {
            backdrop = mix(outgoing.eval((screenPoint + oldOffset) * oldScale), backdrop, half(sceneMix));
        }

        half3 luma = half3(0.2126, 0.7152, 0.0722);
        // The photographed glass has a neutral floor and transmits more chroma than luma.
        half gray = dot(backdrop.rgb, luma);
        half3 color = half3(0.244, 0.245, 0.253) + 0.526 * backdrop.rgb - 0.219 * gray;

        color = mix(color, backdrop.rgb, half(clearGlass)) * half(sceneBrightness);

        float fill = smoothstep(levelTop - localPixel, levelTop + localPixel, xy.y);
        color = mix(color, porcelain, half(fill));

        // Distances below are in pixels of the 1080-wide, 2.7x reference. The contact
        // shadow is outside the face. The two reflections share a single peak at each pole.
        float face = clamp(0.5 + (depth - 1.61) / max(1.59, localPixel / scale), 0.0, 1.0);
        float tail = max(depth - 2.40, 0.0);
        float pole = abs(contour.y);
        float energy = pow(pole, 3.09) * (0.49 * exp(-tail / 1.14) + 0.10 * exp(-tail / 6.69));
        half3 reflected = min(half3(1.0), color + (color + half3(0.51)) * half(energy * (1.0 - fill)));
        float contact = (1.0 - face) * (1.0 - 0.322 - 0.671 * pole * pole);
        // A translucent black contact lets the actual panel color show through the contour.
        // The level moves inside the track. Only a solid tile takes over the entire silhouette.
        return half4(reflected * half(face * coverage), half((face + contact) * coverage));
    }
"""
