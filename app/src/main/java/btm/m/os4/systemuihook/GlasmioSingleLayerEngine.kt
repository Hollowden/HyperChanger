// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 迁自独立模拟库 `MeiloX Morph Sim`（已实机验收）的纯 GPU 单层液态玻璃形变核心：
 * - 48 射线 CASDF 连续超圆角解析融合轮廓（单帧 < 0.12ms，零 CPU 高斯网格、零 FP16 上传）；
 * - 带 SDF 剪枝早退优化的 `GLASMIO_SINGLE_GLASS_SURFACE_AGSL` 单层液态玻璃着色器；
 * - 75dp 凸透镜门户折射着色器 `GLASMIO_SINGLE_PORTAL_AGSL`。
 */

internal data class GlasmioSingleContour(
    val incoming: RectF,
    val incomingRadiusX: Float,
    val incomingRadiusY: Float,
    val outgoing: RectF?,
    val outgoingRadiusX: Float,
    val outgoingRadiusY: Float,
    val unionSmoothness: Float,
    private val workspace: GlasmioSingleContourWorkspace? = null,
) {
    private val incomingField = GlasmioRoundedField(incoming, incomingRadiusX, incomingRadiusY)
    private val outgoingField = outgoing?.let { GlasmioRoundedField(it, outgoingRadiusX, outgoingRadiusY) }
    private val blendRadius = unionSmoothness.coerceAtLeast(0f)
    private val localWorkspace by lazy(LazyThreadSafetyMode.NONE) { GlasmioSingleContourWorkspace() }

    fun path(): Path = (workspace ?: localWorkspace).path(this)

    fun distance(x: Float, y: Float): Float {
        val a = incomingField.distance(x, y)
        val source = outgoingField ?: return a
        val b = source.distance(x, y)
        if (abs(a - b) >= blendRadius) return min(a, b)
        val normalA = incomingField.gradient(x, y)
        val normalB = source.gradient(x, y)
        val alignment = normalA.x * normalB.x + normalA.y * normalB.y
        val radius = blendRadius * (0.5f - 0.5f * alignment).coerceIn(0f, 1f)
        if (radius <= 0.000001f || abs(a - b) >= radius) return min(a, b)
        val weight = (0.5f + 0.5f * (a - b) / radius).coerceIn(0f, 1f)
        return a + (b - a) * weight - radius * weight * (1f - weight)
    }

    fun exteriorBounds(): RectF {
        val source = outgoing
        val base = if (source == null) RectF(incoming) else RectF(
            min(incoming.left, source.left),
            min(incoming.top, source.top),
            max(incoming.right, source.right),
            max(incoming.bottom, source.bottom),
        )
        val aspect = max(incomingField.cornerAspect, outgoingField?.cornerAspect ?: 1f)
        val pad = if (source == null) 0.001f else blendRadius * 0.25f * aspect + 0.001f
        base.inset(-pad, -pad)
        return base
    }
}

internal class GlasmioSingleContourWorkspace {
    private var geometry: GlasmioSingleContour? = null
    private var pathGeometry: GlasmioSingleContour? = null
    private var curveGeometry: GlasmioSingleContour? = null
    private var reusablePath: Path? = null
    private val incomingWorkspace by lazy(LazyThreadSafetyMode.NONE) { GlasmioSingleContourWorkspace() }
    private val outgoingWorkspace by lazy(LazyThreadSafetyMode.NONE) { GlasmioSingleContourWorkspace() }

    private val points = FloatArray(SampleCount * 2)
    private val tangents = FloatArray(SampleCount * 2)
    private val controls = FloatArray(SampleCount * 4)
    private val radii = FloatArray(SampleCount)
    private var independentRays = SampleCount
    private var hasSeeds = false

    fun resetSeeds() {
        hasSeeds = false
        geometry = null
        pathGeometry = null
        curveGeometry = null
    }

    private fun vertices(contour: GlasmioSingleContour): FloatArray {
        if (geometry == contour) return points
        val source = contour.outgoing
        val sourceArea = source?.let { it.width() * it.height() } ?: 0f
        val destinationArea = contour.incoming.width() * contour.incoming.height()
        val weight = if (sourceArea + destinationArea > 0f) sourceArea / (sourceArea + destinationArea) else 0f
        val centerX = if (source != null) {
            contour.incoming.centerX() * (1f - weight) + source.centerX() * weight
        } else contour.incoming.centerX()
        val centerY = if (source != null) {
            contour.incoming.centerY() * (1f - weight) + source.centerY() * weight
        } else contour.incoming.centerY()
        val exterior = contour.exteriorBounds()
        val centerDistance = contour.distance(centerX, centerY)

        independentRays = if (source == null) QuarterTurn + 1 else SampleCount
        repeat(independentRays) { index ->
            val dx = Directions[index * 2]
            val dy = Directions[index * 2 + 1]
            val horizontal = when {
                dx > 0.000001f -> (exterior.right - centerX) / dx
                dx < -0.000001f -> (exterior.left - centerX) / dx
                else -> Float.POSITIVE_INFINITY
            }
            val vertical = when {
                dy > 0.000001f -> (exterior.bottom - centerY) / dy
                dy < -0.000001f -> (exterior.top - centerY) / dy
                else -> Float.POSITIVE_INFINITY
            }
            val radius = solveRadius(
                contour, centerX, centerY, dx, dy,
                min(horizontal, vertical).coerceAtLeast(RootTolerance), centerDistance,
                if (hasSeeds) radii[index] else Float.NaN,
            )
            radii[index] = radius
            points[index * 2] = centerX + dx * radius
            points[index * 2 + 1] = centerY + dy * radius
        }
        for (index in independentRays until SampleCount) {
            val radius = radii[firstQuadrantRay(index)]
            radii[index] = radius
            points[index * 2] = centerX + Directions[index * 2] * radius
            points[index * 2 + 1] = centerY + Directions[index * 2 + 1] * radius
        }
        hasSeeds = true
        geometry = contour
        return points
    }

    fun path(contour: GlasmioSingleContour): Path {
        if (pathGeometry == contour) return requireNotNull(reusablePath)
        val path = reusablePath ?: Path().also { reusablePath = it }
        path.rewind()
        val bounds = contour.incoming
        if (contour.outgoing == null &&
            abs(contour.incomingRadiusX - bounds.width() / 2f) <= RootTolerance &&
            abs(contour.incomingRadiusY - bounds.height() / 2f) <= RootTolerance
        ) {
            path.addOval(bounds, Path.Direction.CW)
        } else if (contour.outgoing != null && contour.unionSmoothness <= 0.5f) {
            val incomingPath = incomingWorkspace.path(
                GlasmioSingleContour(bounds, contour.incomingRadiusX, contour.incomingRadiusY, null, 0f, 0f, 0f),
            )
            val outgoingPath = outgoingWorkspace.path(
                GlasmioSingleContour(contour.outgoing, contour.outgoingRadiusX, contour.outgoingRadiusY, null, 0f, 0f, 0f),
            )
            path.op(incomingPath, outgoingPath, Path.Op.UNION)
        } else {
            vertices(contour)
            val ctrl = controlPoints(contour)
            path.moveTo(points[0], points[1])
            repeat(SampleCount) { index ->
                val c = (index + 1) % SampleCount * 2
                val control = index * 4
                path.cubicTo(
                    ctrl[control], ctrl[control + 1],
                    ctrl[control + 2], ctrl[control + 3],
                    points[c], points[c + 1],
                )
            }
            path.close()
        }
        pathGeometry = contour
        return path
    }

    private fun controlPoints(contour: GlasmioSingleContour): FloatArray {
        if (curveGeometry == contour) return controls
        vertices(contour)
        repeat(independentRays) { index ->
            val offset = index * 2
            val x = points[offset]
            val y = points[offset + 1]
            val nx = contour.distance(x + TangentProbe, y) - contour.distance(x - TangentProbe, y)
            val ny = contour.distance(x, y + TangentProbe) - contour.distance(x, y - TangentProbe)
            val length = sqrt(nx * nx + ny * ny)
            if (length > 0.000001f) {
                tangents[offset] = -ny / length
                tangents[offset + 1] = nx / length
            } else {
                val before = (index + SampleCount - 1) % SampleCount * 2
                val after = (index + 1) % SampleCount * 2
                val dx = points[after] - points[before]
                val dy = points[after + 1] - points[before + 1]
                val span = sqrt(dx * dx + dy * dy).coerceAtLeast(0.000001f)
                tangents[offset] = dx / span
                tangents[offset + 1] = dy / span
            }
        }
        for (index in independentRays until SampleCount) {
            val reference = firstQuadrantRay(index) * 2
            tangents[index * 2] = if (index > 2 * QuarterTurn) -tangents[reference] else tangents[reference]
            tangents[index * 2 + 1] = if (index < 3 * QuarterTurn) -tangents[reference + 1] else tangents[reference + 1]
        }
        repeat(SampleCount) { index ->
            val a = index * 2
            val b = (index + 1) % SampleCount * 2
            val dx = points[b] - points[a]
            val dy = points[b + 1] - points[a + 1]
            val chord = sqrt(dx * dx + dy * dy)
            val dot = (tangents[a] * tangents[b] + tangents[a + 1] * tangents[b + 1]).coerceIn(-1f, 1f)
            val handle = 2f * chord / (3f * (1f + sqrt((1f + dot) / 2f)))
            val offset = index * 4
            controls[offset] = points[a] + tangents[a] * handle
            controls[offset + 1] = points[a + 1] + tangents[a + 1] * handle
            controls[offset + 2] = points[b] - tangents[b] * handle
            controls[offset + 3] = points[b + 1] - tangents[b + 1] * handle
        }
        curveGeometry = contour
        return controls
    }

    private fun solveRadius(
        contour: GlasmioSingleContour,
        cx: Float, cy: Float, dx: Float, dy: Float,
        limit: Float, centerDistance: Float, seed: Float,
    ): Float {
        var low = 0f
        var high = limit
        var below = centerDistance
        var above = contour.distance(cx + dx * high, cy + dy * high)
        repeat(3) {
            if (above < 0f) {
                high *= 1.5f
                above = contour.distance(cx + dx * high, cy + dy * high)
            }
        }
        if (abs(above) < 0.000001f) return high
        if (seed > low && seed < high) {
            val value = contour.distance(cx + dx * seed, cy + dy * seed)
            if (value <= 0f) { low = seed; below = value } else { high = seed; above = value }
        }
        repeat(14) { iteration ->
            if (high - low <= RootTolerance * 2f) return (low + high) / 2f
            val secant = (low * above - high * below) / (above - below)
            val radius = if (iteration % 3 == 2 || !secant.isFinite() || secant <= low || secant >= high) {
                (low + high) / 2f
            } else secant
            val value = contour.distance(cx + dx * radius, cy + dy * radius)
            if (abs(value) < 0.25f) return radius
            if (value <= 0f) { low = radius; below = value } else { high = radius; above = value }
        }
        return (low + high) / 2f
    }

    private companion object {
        const val SampleCount = 48
        const val QuarterTurn = SampleCount / 4
        const val RootTolerance = 1f / 8f
        const val TangentProbe = RootTolerance * 4f

        fun firstQuadrantRay(index: Int): Int {
            val halfTurn = SampleCount / 2
            val ray = index % halfTurn
            return min(ray, halfTurn - ray)
        }

        val Directions = FloatArray(SampleCount * 2).apply {
            repeat(SampleCount) { index ->
                val angle = index * (2.0 * PI / SampleCount)
                this[index * 2] = cos(angle).toFloat()
                this[index * 2 + 1] = sin(angle).toFloat()
            }
        }
    }
}

internal class GlasmioRoundedField(
    bounds: RectF,
    radiusXIn: Float,
    radiusYIn: Float,
    private val normalMix: Float = 0.5f,
) {
    private val centerX = bounds.centerX()
    private val centerY = bounds.centerY()
    private val radiusX = radiusXIn.coerceAtLeast(0.01f)
    private val radiusY = radiusYIn.coerceAtLeast(0.01f)
    private val radius = min(radiusX, radiusY)
    private val inverseAxisX = radius / radiusX
    private val inverseAxisY = radius / radiusY
    private val halfWidth = bounds.width() / 2f * inverseAxisX
    private val halfHeight = bounds.height() / 2f * inverseAxisY
    private val expandedRadius = radius * CornerExpansion
    private val curvatureX = (2.8915570351735034f - 1.4457785175867517f * (halfWidth * 2f) / expandedRadius).coerceIn(0f, 1f)
    private val curvatureY = (2.8915570351735034f - 1.4457785175867517f * (halfHeight * 2f) / expandedRadius).coerceIn(0f, 1f)
    private val baseRadius = radius * (CornerExpansion - CornerAdjustment * max(curvatureX, curvatureY))
    private val circular = curvatureX == 1f && curvatureY == 1f
    val cornerAspect = max(radiusX, radiusY) / radius

    fun distance(x: Float, y: Float): Float {
        val qx = abs((x - centerX) * inverseAxisX) - halfWidth
        val qy = abs((y - centerY) * inverseAxisY) - halfHeight
        val circularX = qx + baseRadius
        val circularY = qy + baseRadius
        val interior = min(max(circularX, circularY), 0f)
        if (circular) {
            val dx = max(circularX, 0f)
            val dy = max(circularY, 0f)
            return interior + sqrt(dx * dx + dy * dy) - radius
        }
        val ux = (qx + expandedRadius) / expandedRadius
        val uy = (qy + expandedRadius) / expandedRadius
        val zx = max(ux, 0f)
        val zy = max(uy, 0f)
        val maximum = max(zx, zy)
        val t = if (maximum > 0f) min(zx, zy) / maximum else 0f
        val length = sqrt(zx * zx + zy * zy)
        val polynomial = ((((-0.9260540008544922f * t + 3.1560099124908447f) * t -
            3.6412200927734375f) * t + 1.268030047416687f) * t + 0.2685309946537018f) * t * t
        val continuous = length + 1f - 1f / (1f - polynomial * min(length, 1f))
        val ax = max(CornerExpansion * ux - CornerAdjustment, 0f)
        val ay = max(CornerExpansion * uy - CornerAdjustment, 0f)
        val correction = 0.3458344340324402f - continuous + 0.6541655659675598f * sqrt(ax * ax + ay * ay)
        val weight = ((if (zx < zy) 1f else -1f) * (t - 1f) + 0.5f).coerceIn(0f, 1f)
        val corner = continuous - 1f + correction * (curvatureX + (curvatureY - curvatureX) * weight)
        return interior + expandedRadius * corner
    }

    fun gradient(x: Float, y: Float): PointF {
        val localX = (x - centerX) * inverseAxisX
        val localY = (y - centerY) * inverseAxisY
        val qx = abs(localX) - halfWidth + baseRadius
        val qy = abs(localY) - halfHeight + baseRadius
        var nx = max(qx, 0f)
        var ny = max(qy, 0f)
        val cornerLength = sqrt(nx * nx + ny * ny)
        if (cornerLength > 0.000001f) {
            nx /= cornerLength
            ny /= cornerLength
        } else if (qx > qy) {
            nx = 1f; ny = 0f
        } else {
            nx = 0f; ny = 1f
        }
        if (localX < 0f) nx = -nx
        if (localY < 0f) ny = -ny

        var ovalX = localX
        var ovalY = localY * halfWidth / halfHeight.coerceAtLeast(0.000001f)
        val ovalLength = sqrt(ovalX * ovalX + ovalY * ovalY)
        if (ovalLength > 0.000001f) {
            ovalX /= ovalLength
            ovalY /= ovalLength
        } else {
            ovalX = nx; ovalY = ny
        }
        if (normalMix == 0.5f) {
            nx += ovalX
            ny += ovalY
        } else {
            nx += (ovalX - nx) * normalMix
            ny += (ovalY - ny) * normalMix
        }
        val length = sqrt(nx * nx + ny * ny)
        if (length <= 0.000001f) return PointF(0f, 0f)
        return PointF(nx / length * inverseAxisX, ny / length * inverseAxisY)
    }

    private companion object {
        const val CornerExpansion = 1.5286649465560913f
        const val CornerAdjustment = 0.5286649465560913f
    }
}

internal fun isGlasmioOutgoingBuried(
    outgoing: RectF,
    incoming: RectF,
    radiusX: Float,
    radiusY: Float,
    smoothing: Float,
): Boolean {
    if (outgoing.isEmpty || incoming.isEmpty) return false
    val field = GlasmioRoundedField(incoming, radiusX, radiusY)
    val centerDistance = field.distance(outgoing.centerX(), outgoing.centerY())
    val halfDiagonal = hypot(outgoing.width() * 0.5f, outgoing.height() * 0.5f)
    val safetyMargin = halfDiagonal * field.cornerAspect + maxOf(smoothing * 4f, 4f)
    return centerDistance <= -safetyMargin
}

private const val GLASMIO_SHARED_SDF_AGSL = """
float2 nativeGlassSafeNormal(float2 v) {
    return v / max(length(v), 0.000001);
}

float3 nativeGlassRoundedField(float2 point, float2 halfExtent, float2 radii, float normalMix) {
    if (min(abs(radii.x), abs(radii.y)) <= 0.000001) {
        float2 edge = abs(point) - halfExtent;
        float2 signs = float2(point.x < 0.0 ? -1.0 : 1.0, point.y < 0.0 ? -1.0 : 1.0);
        float2 normal = signs * (edge.x > edge.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        float2 oval = nativeGlassSafeNormal(float2(point.x, point.y * halfExtent.x / max(halfExtent.y, 0.000001)));
        return float3(max(edge.x, edge.y), nativeGlassSafeNormal(mix(normal, oval, normalMix)));
    }
    float2 r = max(abs(radii), float2(0.001));
    float radius = min(r.x, r.y);
    float2 inverseAxis = radius / r;
    float2 local = point * inverseAxis;
    float2 extent = halfExtent * inverseAxis;
    float expandedRadius = radius * 1.5286649465560913;
    float2 curvature = clamp(2.8915570351735034 -
        1.4457785175867517 * (extent * 2.0) / expandedRadius, 0.0, 1.0);
    float baseRadius = mix(expandedRadius, radius, max(curvature.x, curvature.y));
    float2 edge = abs(local) - extent;
    float2 circle = edge + baseRadius;
    float interior = min(max(circle.x, circle.y), 0.0);
    float2 z = max((edge + expandedRadius) / expandedRadius, 0.0);
    float largest = max(z.x, z.y);
    float t = largest > 0.0 ? clamp(min(z.x, z.y) / largest, 0.0, 1.0) : 0.0;
    float d = length(z);
    float polynomial = ((((-0.926054 * t + 3.15601) * t - 3.64122) * t +
        1.26803) * t + 0.268531) * t * t;
    float raw = d + 1.0 - 1.0 / (1.0 - polynomial * clamp(d, 0.0, 1.0));
    float alternate = 0.3458344340324402 +
        0.6541655659675598 * length(max(1.5286649465560913 * z - 0.528665, 0.0));
    float weight = clamp((z.y > z.x ? 1.0 : -1.0) * (t - 1.0) + 0.5, 0.0, 1.0);
    float corrected = mix(mix(raw, alternate, curvature.x), mix(raw, alternate, curvature.y), weight);
    float distance = interior + expandedRadius * float(half(corrected - 1.0));
    float2 positiveNormal = nativeGlassSafeNormal(max(circle, 0.0));
    if (positiveNormal.x + positiveNormal.y <= 0.0)
        positiveNormal = circle.x > circle.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
    float2 normal = positiveNormal * float2(local.x < 0.0 ? -1.0 : 1.0, local.y < 0.0 ? -1.0 : 1.0);
    float2 oval = nativeGlassSafeNormal(float2(local.x, local.y * extent.x / max(extent.y, 0.000001)));
    normal = nativeGlassSafeNormal(mix(normal, oval, normalMix));
    return float3(distance, normal * inverseAxis);
}

float3 liquidAnalyticFieldGradient(float2 point, float normalMix) {
    float3 a = float3(0.0);
    float3 b = float3(0.0);
    for (int lobe = 0; lobe < 2; ++lobe) {
        float2 c = lobe == 0 ? center : secondaryCenter;
        float2 hs = lobe == 0 ? halfSize : secondaryHalfSize;
        float2 cr = lobe == 0 ? cornerRadii : secondaryRadii;
        float3 f = nativeGlassRoundedField(point - c, hs, cr, normalMix);
        if (lobe == 0) {
            a = f;
            if (secondaryEnabled < 0.5) return a;
        } else {
            b = f;
        }
    }
    float k = smoothing * clamp(0.5 - 0.5 * dot(a.yz, b.yz), 0.0, 1.0);
    if (k <= 0.000001) return a.x < b.x ? a : b;
    float h = clamp(0.5 + 0.5 * (a.x - b.x) / k, 0.0, 1.0);
    return float3(mix(a.x, b.x, h) - k * h * (1.0 - h), mix(a.yz, b.yz, h));
}
"""

/**
 * 带 SDF 早退剪枝优化的单层液态玻璃着色器：
 * - 直连控制中心共享 `backdrop`/`sharpBackdrop`，零额外抓屏模糊；
 * - 100% 复用原生 `CONTROL_CENTER_GLASS_OPTICS` 折射、色彩、清透混色（`clearGlass`）、
 *   上下极点高光与极细暗色 contact 轮廓线，确保展开/收回与原卡片交接时零材质跳变！
 */
internal const val GLASMIO_SINGLE_GLASS_SURFACE_AGSL = """
uniform shader backdrop;
uniform shader fillBackdrop;
uniform shader rawBackdrop;
uniform float4 backdropBounds;
uniform float2 center;
uniform float2 halfSize;
uniform float2 cornerRadii;
uniform float secondaryEnabled;
uniform float2 secondaryCenter;
uniform float2 secondaryHalfSize;
uniform float2 secondaryRadii;
uniform float smoothing;
uniform float lensHeight;
uniform float lensAmount;
uniform float outputAlpha;
uniform float density;
uniform float shadowAlpha;
uniform float glassMode;
uniform float meiloxDiffusion;
uniform float sceneBrightness;
$GLASMIO_SHARED_SDF_AGSL
$MEILOX_AIR_OPTICS_FUNCTIONS_AGSL

half4 sampleBg(float2 p) {
    return backdrop.eval(clamp(p, backdropBounds.xy, backdropBounds.zw));
}

half4 sampleFillBg(float2 p) {
    return fillBackdrop.eval(clamp(p, backdropBounds.xy, backdropBounds.zw));
}

half4 sampleRawBg(float2 p) {
    return rawBackdrop.eval(clamp(p, backdropBounds.xy, backdropBounds.zw));
}

half4 main(float2 coord) {
    if (outputAlpha <= 0.002) return half4(0.0);

    float3 shapeField = liquidAnalyticFieldGradient(coord, 0.0);
    float sd = shapeField.x;
    float2 shapeN = nativeGlassSafeNormal(shapeField.yz);

    // 模式 2：1:1 正宗 MeiloX / Glasmio (iOS 27 QuartzCore AIR)，与静态 CONTROL_CENTER_GLASS_OPTICS 100% 同源
    if (glassMode > 1.5) {
        float safeDensity = max(density, 0.5);
        float4 shadowResult = float4(0.0);
        if (shadowAlpha > 0.002 && sd < 56.0 * safeDensity) {
            // 1:1 复刻 Glasmio NavigationGlassMaterial.RegularMedium 外阴影（radius=24dp, offsetY=8dp, opacity=0.6*0.3）
            float shadowSd = liquidAnalyticFieldGradient(coord - float2(0.0, 8.0 * safeDensity), 0.0).x;
            float sA = clamp(meiloxGaussianTail(shadowSd / (24.0 * safeDensity)) * 0.18 * shadowAlpha, 0.0, 0.35);
            shadowResult = float4(0.0, 0.0, 0.0, sA);
        }
        if (sd > 0.5333333333 * safeDensity + 1.5) {
            return half4(shadowResult * outputAlpha);
        }

        float minExtentDp = (min(halfSize.x, halfSize.y) * 2.0) / safeDensity;
        float innerH = max(min(minExtentDp * 0.25, 20.0) * safeDensity, lensHeight);
        float innerAmt = lensHeight > 0.5
            ? min(-min(minExtentDp * 0.5, 60.0) * safeDensity, lensAmount)
            : -min(minExtentDp * 0.5, 60.0) * safeDensity;
        float outerH = max(16.0, minExtentDp * 0.2) * safeDensity;
        float outerAmt = max(16.0, minExtentDp * 0.25) * safeDensity;

        float3 original = float3(sampleRawBg(coord).rgb) * sceneBrightness;

        float innerDisp = meiloxDisplacement(sd, 1.0 / max(innerH, 0.001), innerAmt);
        float2 innerPt = coord + shapeN * innerDisp;
        float innerMainWeight = meiloxMainBlurMix(sd + innerDisp, minExtentDp, safeDensity);
        float3 innerRaw = float3(sampleRawBg(innerPt).rgb) * sceneBrightness;
        float3 innerMain = float3(sampleBg(innerPt).rgb) * sceneBrightness;
        float3 innerColor = mix(innerRaw, innerMain, innerMainWeight);

        float fillOff = meiloxLod(8.0 * safeDensity) * 0.25;
        float3 fillColor = (float3(sampleFillBg(coord - float2(fillOff)).rgb) +
            float3(sampleFillBg(coord + float2(fillOff)).rgb)) * (0.5 * sceneBrightness);

        float outerWeight = meiloxRefractionWeight(sd, -safeDensity, 0.0, 0.6);
        float3 outerColor = innerColor;
        if (outerWeight > 0.001) {
            float outerDisp = meiloxDisplacement(sd, 1.0 / max(outerH, 0.001), outerAmt);
            outerColor = float3(sampleBg(coord + shapeN * outerDisp).rgb) * sceneBrightness;
        }

        float shiftedSd = 0.0;
        if (sd < 1.0 && sd >= -36.0 * safeDensity) {
            shiftedSd = liquidAnalyticFieldGradient(coord - float2(0.0, 8.0 * safeDensity), 0.0).x;
        }

        float4 glassRgba = meiloxEvaluateAirGlass(
            innerColor, fillColor, outerColor, original, shadowResult, outerWeight,
            sd, shiftedSd, shapeN, minExtentDp, safeDensity,
            1.0, meiloxDiffusion, 1.0, 0.0
        );
        return half4(glassRgba * outputAlpha);
    }

    float aa = 0.75;
    float coverage = 1.0 - smoothstep(-aa, aa, sd);

    // 二级悬浮弹层外柔和阴影（主面板源卡片过渡壳 shadowAlpha == 0，完全跳过计算）
    half4 shadowOut = half4(0.0);
    if (shadowAlpha > 0.002 && coverage < 0.998 && sd < 38.0 * density) {
        float shadowSd = liquidAnalyticFieldGradient(coord - float2(0.0, 7.0 * density), 0.0).x;
        float shadowFalloff = meiloxGaussianTail(shadowSd / (14.0 * density));
        float contactFalloff = 0.0;
        if (sd < 10.0 * density) {
            float contactSd = liquidAnalyticFieldGradient(coord - float2(0.0, 1.5 * density), 0.0).x;
            contactFalloff = meiloxGaussianTail(contactSd / (3.2 * density));
        }
        float sA = clamp((shadowFalloff * 0.30 + contactFalloff * 0.14) * shadowAlpha * outputAlpha, 0.0, 0.45);
        shadowOut = half4(half3(0.0), half(sA));
    }
    if (coverage <= 0.002) return shadowOut;

    float inside = max(-sd, 0.0);
    half outScale = half(coverage * outputAlpha);

    // 模式 0/1：1:1 复用原有 CONTROL_CENTER_GLASS_OPTICS（中心平坦区早退剪枝）
    float clearGlass = glassMode > 0.5 ? 1.0 : 0.0;
    float scale = max(density / 2.7, 0.5);
    float depth = inside / scale;
    float2 sampleCoord = coord;
    if (depth < 34.0 || (lensHeight > 0.5 && inside < lensHeight)) {
        float minExtent = min(halfSize.x, halfSize.y) * 2.0;
        float bend = min(108.1 * scale, 0.57 * minExtent) * exp(-pow(max(depth, 0.0001) / 8.92, 1.75));
        if (lensHeight > 0.5 && abs(lensAmount) > 0.05 && inside < lensHeight) {
            float u = clamp(inside / lensHeight, 0.0, 1.0);
            bend += -lensAmount * (1.0 - sqrt(clamp(u * (2.0 - u), 0.0, 1.0))) * 0.30;
        }
        sampleCoord = coord - bend * shapeN;
    }

    half4 bg = sampleBg(sampleCoord);
    half3 luma = half3(0.2126, 0.7152, 0.0722);
    half gray = dot(bg.rgb, luma);
    half3 color = half3(0.244, 0.245, 0.253) + 0.526 * bg.rgb - 0.219 * gray;
    color = mix(color, bg.rgb, half(clearGlass)) * half(sceneBrightness);

    float face = 1.0;
    float contact = 0.0;
    half3 reflected = color;
    if (depth < 28.0) {
        face = clamp(0.5 + (depth - 1.61) / max(1.59, 1.0 / scale), 0.0, 1.0);
        float tail = max(depth - 2.40, 0.0);
        float pole = abs(shapeN.y);
        float energy = pow(max(pole, 0.0001), 3.09) * (0.49 * exp(-tail / 1.14) + 0.10 * exp(-tail / 6.69));
        reflected = min(half3(1.0), color + (color + half3(0.51)) * half(energy));
        contact = (1.0 - face) * (1.0 - 0.322 - 0.671 * pole * pole);
    }

    half4 fg = half4(reflected * half(face) * outScale, half(face + contact) * outScale);
    return fg + shadowOut * (half(1.0) - fg.a);
}
"""

/** 1:1 复刻 Glasmio `LiquidMenuPortalShader`（75dp 凸透镜内部门户折射）。 */
internal const val GLASMIO_SINGLE_PORTAL_AGSL = """
uniform shader content;
uniform float2 contentOrigin;
uniform float4 drawingBounds;
uniform float2 center;
uniform float2 halfSize;
uniform float2 cornerRadii;
uniform float secondaryEnabled;
uniform float2 secondaryCenter;
uniform float2 secondaryHalfSize;
uniform float2 secondaryRadii;
uniform float smoothing;
uniform float height;
uniform float amount;
$GLASMIO_SHARED_SDF_AGSL

half4 main(float2 coord) {
    float2 point = coord + contentOrigin;
    if (point.x < drawingBounds.x || point.y < drawingBounds.y ||
        point.x > drawingBounds.z || point.y > drawingBounds.w) return half4(0.0);
    float3 field = liquidAnalyticFieldGradient(point, 0.5);
    float inside = -field.x;
    float aa = max(abs(field.y) + abs(field.z), 0.0001);
    float coverage = inside < -5.0 ? 0.0 : clamp(inside / aa + 0.5, 0.0, 1.0);
    if (coverage < 0.0039215686) return half4(0.0);
    float t = clamp(inside / max(height, 0.0001), 0.0, 1.0);
    float profile = sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
    float innerAA = clamp((height - inside) / aa + 0.5, 0.0, 1.0);
    return content.eval(coord + amount * field.yz * (1.0 - profile) * innerAA) * half(coverage);
}
"""

/**
 * 专供分组展开（专注模式多胶囊 / 快捷中心多卡片）使用的唯一源卡片过渡单层视图：
 * - 展开初段与收回末段，在原源卡片已被隐藏（`INVISIBLE`）的前提下，只绘制**唯一一层**
 *   随 `sourceLobe` 真实圆角形变的液态玻璃与源卡片纯前景；
 * - 展开完成（`sourceOpacity <= 0.01f`）后完全零绘制开销，彻底避免与展开后的多张子卡片叠层。
 */
internal class GlasmioCardShellOverlayView(
    context: android.content.Context,
    private val host: View,
    private val useLiquidGlass: Boolean,
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val shader = if (useLiquidGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(GLASMIO_SINGLE_GLASS_SURFACE_AGSL) }.getOrNull()
    } else null
    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val backdropMatrix = Matrix()
    private val hostScreen = IntArray(2)
    private val fgNode = RenderNode("GlasmioCardShellFg")
    private val shellPath = Path()
    private val lobeRect = RectF()

    private var cachedBackdropBitmap: Bitmap? = null
    private var localBackdropShader: BitmapShader? = null
    private var cachedFillBitmap: Bitmap? = null
    private var localFillShader: BitmapShader? = null
    private var cachedRawBitmap: Bitmap? = null
    private var localRawShader: BitmapShader? = null
    private var sourceFgBitmap: Bitmap? = null
    private var fgNodeRecorded = false

    private var lobeRadiusX = 0f
    private var lobeRadiusY = 0f
    private var shellAlpha = 0f
    private var fgBlur = 0f
    private var fgZoom = 1f
    private var lensHeight = 0f
    private var lensAmount = 0f

    init {
        isClickable = false
        isFocusable = false
    }

    fun setSourceForeground(bitmap: Bitmap?) {
        sourceFgBitmap?.recycle()
        sourceFgBitmap = bitmap
        fgNodeRecorded = false
        invalidate()
    }

    fun updateFrame(frame: GlasmioLiquidMorphFrame) {
        lobeRect.set(frame.sourceLobe)
        lobeRadiusX = frame.sourceRadiusX
        lobeRadiusY = frame.sourceRadiusY
        shellAlpha = frame.sourceOpacity.coerceIn(0f, 1f)
        fgBlur = frame.sourceBlur
        fgZoom = frame.sourceZoom
        lensHeight = frame.lensHeight * shellAlpha
        lensAmount = frame.lensAmount * shellAlpha
        visibility = if (shellAlpha > 0.008f && !lobeRect.isEmpty) VISIBLE else GONE
        if (visibility == VISIBLE) invalidate()
    }

    fun release() {
        sourceFgBitmap?.recycle()
        sourceFgBitmap = null
        cachedBackdropBitmap = null
        localBackdropShader = null
        cachedFillBitmap = null
        localFillShader = null
        cachedRawBitmap = null
        localRawShader = null
        fgNodeRecorded = false
    }

    override fun onDraw(canvas: Canvas) {
        if (shellAlpha <= 0.008f || lobeRect.isEmpty) return

        // 1. 唯一一层源卡片玻璃外壳（与展开后的子卡片群在 alpha 上严格互补，零双层叠加）
        val s = shader
        val resolved = if (useLiquidGlass && s != null && canvas.isHardwareAccelerated) resolveBackdrop() else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && s != null && resolved != null) {
            val (bgShader, fillShader, rawShader, shared) = resolved
            val minX = shared.crop.left - hostScreen[0].toFloat() + 0.5f
            val minY = shared.crop.top - hostScreen[1].toFloat() + 0.5f
            val maxX = shared.crop.right - hostScreen[0].toFloat() - 0.5f
            val maxY = shared.crop.bottom - hostScreen[1].toFloat() - 0.5f

            s.setInputShader("backdrop", bgShader)
            s.setInputShader("fillBackdrop", fillShader)
            s.setInputShader("rawBackdrop", rawShader)
            s.setFloatUniform("backdropBounds", minX, minY, maxX.coerceAtLeast(minX + 1f), maxY.coerceAtLeast(minY + 1f))
            s.setFloatUniform("center", lobeRect.centerX(), lobeRect.centerY())
            s.setFloatUniform("halfSize", lobeRect.width() * 0.5f, lobeRect.height() * 0.5f)
            s.setFloatUniform("cornerRadii", lobeRadiusX, lobeRadiusY)
            s.setFloatUniform("secondaryEnabled", 0f)
            s.setFloatUniform("secondaryCenter", lobeRect.centerX(), lobeRect.centerY())
            s.setFloatUniform("secondaryHalfSize", lobeRect.width() * 0.5f, lobeRect.height() * 0.5f)
            s.setFloatUniform("secondaryRadii", lobeRadiusX, lobeRadiusY)
            s.setFloatUniform("smoothing", 0f)
            s.setFloatUniform("lensHeight", lensHeight)
            s.setFloatUniform("lensAmount", lensAmount)
            s.setFloatUniform("outputAlpha", shellAlpha)
            s.setFloatUniform("density", density)
            // 主面板原卡片无外投影，shadowAlpha 归零确保交还原卡片时 0 阴影闪烁
            s.setFloatUniform("shadowAlpha", 0f)
            s.setFloatUniform(
                "glassMode",
                when (shared.style) {
                    FixedGlassStyle.CONTROL -> 0f
                    FixedGlassStyle.CLEAR -> 1f
                    FixedGlassStyle.MEILOX -> 2f
                },
            )
            s.setFloatUniform("meiloxDiffusion", shared.diffusion)
            s.setFloatUniform("sceneBrightness", shared.sceneBrightness)

            surfacePaint.shader = s
            val pad = 2f * density
            canvas.drawRect(
                lobeRect.left - pad,
                lobeRect.top - pad,
                lobeRect.right + pad,
                lobeRect.bottom + pad,
                surfacePaint,
            )
        } else {
            fallbackPaint.color = Color.argb((175 * shellAlpha).roundToInt(), 36, 40, 50)
            canvas.drawRoundRect(lobeRect, lobeRadiusX, lobeRadiusY, fallbackPaint)
        }

        // 2. 源卡片纯前景（图标 + 文字）裁剪在壳内随 sourceLobe 平滑缩放淡入/淡出
        val bmp = sourceFgBitmap ?: return
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val sx = (lobeRect.width() / bw) * fgZoom
        val sy = (lobeRect.height() / bh) * fgZoom

        shellPath.rewind()
        shellPath.addRoundRect(lobeRect, lobeRadiusX, lobeRadiusY, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(shellPath)
        if (canvas.isHardwareAccelerated && fgBlur > 0.05f) {
            if (!fgNodeRecorded) {
                fgNode.setPosition(0, 0, bmp.width, bmp.height)
                val rec = fgNode.beginRecording(bmp.width, bmp.height)
                rec.drawBitmap(bmp, 0f, 0f, bitmapPaint)
                fgNode.endRecording()
                fgNodeRecorded = true
            }
            fgNode.alpha = shellAlpha
            fgNode.setRenderEffect(RenderEffect.createBlurEffect(fgBlur, fgBlur, Shader.TileMode.CLAMP))
            canvas.save()
            canvas.translate(lobeRect.centerX(), lobeRect.centerY())
            canvas.scale(sx, sy)
            canvas.translate(-bw * 0.5f, -bh * 0.5f)
            canvas.drawRenderNode(fgNode)
            canvas.restore()
        } else {
            bitmapPaint.alpha = (shellAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(lobeRect.centerX(), lobeRect.centerY())
            canvas.scale(sx, sy)
            canvas.translate(-bw * 0.5f, -bh * 0.5f)
            canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
            canvas.restore()
            bitmapPaint.alpha = 255
        }
        canvas.restore()
    }

    private data class ResolvedShellBackdrop(
        val main: BitmapShader,
        val fill: BitmapShader,
        val raw: BitmapShader,
        val shared: ControlCenterSharedBackdrop,
    )

    private fun resolveBackdrop(): ResolvedShellBackdrop? {
        val shared = currentControlCenterBackdrop() ?: return null
        if (shared.bitmap.isRecycled) return null
        val s = if (cachedBackdropBitmap === shared.bitmap && localBackdropShader != null) {
            requireNotNull(localBackdropShader)
        } else {
            cachedBackdropBitmap = shared.bitmap
            BitmapShader(shared.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                }
            }.also { localBackdropShader = it }
        }
        val fillBmp = shared.fillBitmap?.takeIf { !it.isRecycled }
        val fillS = if (fillBmp != null) {
            if (cachedFillBitmap === fillBmp && localFillShader != null) {
                requireNotNull(localFillShader)
            } else {
                cachedFillBitmap = fillBmp
                BitmapShader(fillBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                    }
                }.also { localFillShader = it }
            }
        } else s
        val rawBmp = shared.rawBitmap?.takeIf { !it.isRecycled }
        val rawS = if (rawBmp != null) {
            if (cachedRawBitmap === rawBmp && localRawShader != null) {
                requireNotNull(localRawShader)
            } else {
                cachedRawBitmap = rawBmp
                BitmapShader(rawBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                    }
                }.also { localRawShader = it }
            }
        } else s
        host.getLocationOnScreen(hostScreen)
        backdropMatrix.reset()
        backdropMatrix.setScale(1f / shared.scaleX, 1f / shared.scaleY)
        backdropMatrix.postTranslate(
            shared.crop.left - hostScreen[0].toFloat(),
            shared.crop.top - hostScreen[1].toFloat(),
        )
        s.setLocalMatrix(backdropMatrix)
        if (fillS !== s) fillS.setLocalMatrix(backdropMatrix)
        if (rawS !== s) rawS.setLocalMatrix(backdropMatrix)
        return ResolvedShellBackdrop(s, fillS, rawS, shared)
    }
}

/** 安全抓取任意 View（如专注模式 overlayRow / 快捷卡片 widgetRoot）的纯前景像素（不含玻璃底）。 */
internal fun capturePureForegroundBitmap(view: View?, fallbackW: Int, fallbackH: Int): Bitmap? {
    val v = view ?: return null
    val w = v.width.takeIf { it > 0 } ?: fallbackW.coerceAtLeast(1)
    val h = v.height.takeIf { it > 0 } ?: fallbackH.coerceAtLeast(1)
    if (w <= 0 || h <= 0) return null
    return runCatching {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        v.draw(canvas)
        bmp
    }.getOrNull()
}
