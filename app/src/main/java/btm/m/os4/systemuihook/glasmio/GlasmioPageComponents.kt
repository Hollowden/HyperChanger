// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook.glasmio

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousRoundedRectangle
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlassAppearance
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.NavigationGlassMaterial
import io.github.neoruaa.glasmio.glass.glassBackdropSource
import io.github.neoruaa.glasmio.glass.navigationGlassBackground
import io.github.neoruaa.glasmio.glass.progressiveBlurBackdrop
import io.github.neoruaa.glasmio.glass.rememberNavigationInnerShadows
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.LayerBackdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberLayerBackdrop
import io.github.neoruaa.glasmio.glass.trackBackdropPosition
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.ui.GlasmioIconButton

/**
 * 为 AppPage 内容层提供安全的页面级 LayerBackdrop 录制与上下文隔离：
 * - 返回的 pageBackdrop 由内容层（兄弟节点）录制，供顶栏渐进模糊与顶栏圆钮实时采样；
 * - 内容层内部自动恢复安全的外层纯色 Backdrop，彻底杜绝内容层中的 Switch/Slider 循环采样。
 */
@Composable
internal fun rememberGlasmioPageBackdrop(): LayerBackdrop = rememberLayerBackdrop()

@Composable
internal fun GlasmioPageRecordedContent(
    pageBackdrop: LayerBackdrop,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val outerBackdrop = LocalGlassBackdrop.current
    Box(
        modifier = modifier
            .glassBackdropSource(pageBackdrop)
            .trackBackdropPosition(pageBackdrop),
    ) {
        GlasmioBackdropProvider(backdrop = outerBackdrop) {
            CompositionLocalProvider(LocalBlurBackdrop provides pageBackdrop) {
                content()
            }
        }
    }
}

/**
 * 顶部液态玻璃渐进模糊背景（绘制期读取 progress，滚动全程零 Brush 分配）：
 * - 使用 Glasmio 官方 progressiveBlurBackdrop 采样当前页面真实滚动内容；
 * - 叠加缓存的与页面底色一致的柔和顶部渐变，确保大标题收起后状态栏与小标题清晰易读。
 */
@Composable
internal fun GlasmioTopBarBackground(
    backdrop: Backdrop,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = LocalGlassColors.current
    val clamped = progress.coerceIn(0f, 1f)
    val tintColor = colors.groupedBackground
    val topAlpha = if (colors.isDark) 0.72f else 0.78f
    val midAlpha = if (colors.isDark) 0.42f else 0.48f
    val fadeBrush = remember(tintColor, topAlpha, midAlpha) {
        Brush.verticalGradient(
            0f to tintColor.copy(alpha = topAlpha),
            0.62f to tintColor.copy(alpha = midAlpha),
            1f to Color.Transparent,
        )
    }

    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .progressiveBlurBackdrop(
                    backdrop = backdrop,
                    active = clamped > 0.01f,
                    alpha = { clamped },
                    maxRadius = 12.dp,
                ),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = clamped }
                .background(fadeBrush),
        )
    }
}

/**
 * 通用顶栏液态玻璃自定义图标按钮（用于接管 GlassToolbarIconButton）：
 * - 42.dp 精致液态玻璃圆钮视觉尺寸 + 48.dp 最小无障碍触控热区；
 * - 优先采样当前页面真实的 LocalGlasmioPageBackdrop，列表滚过顶栏下方时实时折射。
 */
@Composable
internal fun GlasmioTopBarIconActionButton(
    painter: Painter,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalGlassColors.current
    val pageBackdrop = LocalGlasmioPageBackdrop.current ?: LocalGlassBackdrop.current
    Box(
        modifier = modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlasmioIconButton(
            onClick = onClick,
            enabled = enabled,
            backdrop = pageBackdrop,
            size = 42.dp,
        ) {
            Image(
                painter = painter,
                contentDescription = contentDescription,
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(
                    colors.content.copy(alpha = if (enabled) 1f else 0.38f),
                ),
            )
        }
    }
}

/**
 * 设置页顶部模块状态液态玻璃大卡片：
 * - 26.dp 连续曲率超圆角 + 自适应深浅色高光描边；
 * - 在线展示柔和绿/强调色弥散光晕与 SF 认证徽章，离线展示柔和警示红光晕；
 * - 弹性按压缩放反馈，点击直达 LSPosed 管理器。
 */
@Composable
internal fun GlasmioServiceStatusCard(
    online: Boolean,
    monetEnabled: Boolean,
    title: String,
    subtitle: String,
    versionLine: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalGlassColors.current
    val isDark = colors.isDark
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "serviceCardScale",
    )

    val statusTint = when {
        !online -> if (isDark) Color(0xFFFF453A) else Color(0xFFD93025)
        monetEnabled -> colors.accent
        isDark -> Color(0xFF30D158)
        else -> Color(0xFF24A148)
    }
    val shape = remember { ContinuousRoundedRectangle(26.dp) }
    val borderBrush = remember(statusTint, isDark) {
        Brush.linearGradient(
            colors = listOf(
                statusTint.copy(alpha = if (isDark) 0.42f else 0.30f),
                Color.White.copy(alpha = if (isDark) 0.16f else 0.65f),
                statusTint.copy(alpha = if (isDark) 0.18f else 0.14f),
            ),
        )
    }
    val glowBrush = remember(statusTint, isDark) {
        Brush.horizontalGradient(
            colors = listOf(
                statusTint.copy(alpha = if (isDark) 0.24f else 0.15f),
                statusTint.copy(alpha = if (isDark) 0.08f else 0.05f),
                Color.Transparent,
            ),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(colors.elevatedBackground)
            .background(glowBrush)
            .border(1.dp, borderBrush, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(statusTint.copy(alpha = if (isDark) 0.24f else 0.16f))
                    .border(
                        width = 1.dp,
                        color = statusTint.copy(alpha = if (isDark) 0.45f else 0.28f),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                SfIcon(
                    systemName = if (online) "checkmark.seal.fill" else "exclamationmark.triangle.fill",
                    contentDescription = null,
                    size = 24.dp,
                    tint = statusTint,
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = IosTypography.title3.copy(fontWeight = FontWeight.Bold),
                        color = colors.content,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusTint),
                    )
                }
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = IosTypography.subheadline.copy(lineHeight = 18.sp),
                        color = colors.secondaryContent,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (versionLine.isNotBlank()) {
                    Text(
                        text = versionLine,
                        style = IosTypography.footnote,
                        color = colors.tertiaryContent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            SfIcon(
                systemName = "chevron.right",
                contentDescription = null,
                size = 15.dp,
                tint = colors.tertiaryContent,
            )
        }
    }
}

/**
 * 全局模态弹窗（WindowDialog）专用的 Glasmio 液态玻璃表面修饰符：
 * - 采样 LocalBlurBackdrop（由页面或主壳录制层提供），在独立的 DialogLayout 浮层中实时折射底层内容；
 * - 使用 Glasmio 官方 navigationGlassBackground + 34.dp 连续曲率超圆角与内阴影，深浅色自适应。
 */
@Composable
internal fun rememberGlasmioDialogShape(cornerRadius: Dp = 34.dp): Shape =
    remember(cornerRadius) { ContinuousRoundedRectangle(cornerRadius) }

@Composable
internal fun Modifier.glasmioDialogSurface(
    shape: Shape,
    backdrop: Backdrop = LocalBlurBackdrop.current,
): Modifier {
    val colors = LocalGlassColors.current
    val appearance = LocalGlassAppearance.current
    val innerShadows = rememberNavigationInnerShadows(true)
    val borderColor = if (colors.isDark) {
        Color.White.copy(alpha = 0.16f)
    } else {
        Color.White.copy(alpha = 0.72f)
    }
    return this
        .navigationGlassBackground(
            backdrop = backdrop,
            shape = { shape },
            containerColor = colors.container,
            navigationMaterial = true,
            innerShadows = innerShadows,
            isDark = colors.isDark,
            blurRadius = NavigationGlassMaterial.RegularMedium.frostRadius,
            appearance = appearance,
            material = NavigationGlassMaterial.RegularMedium,
        )
        .border(0.8.dp, borderColor, shape)
}

/**
 * 首页搜索面板专用的 Glasmio 液态玻璃卡片/输入胶囊修饰符：
 * - 统一搜索输入框、结果卡片的连续曲率圆角与液态玻璃高光描边；
 * - 采样页面级/搜索级安全 Backdrop，杜绝循环引用。
 */
@Composable
internal fun Modifier.glasmioSearchGlassSurface(
    shape: Shape,
    backdrop: Backdrop = LocalBlurBackdrop.current,
): Modifier {
    val colors = LocalGlassColors.current
    val appearance = LocalGlassAppearance.current
    val innerShadows = rememberNavigationInnerShadows(true)
    val borderColor = if (colors.isDark) {
        Color.White.copy(alpha = 0.14f)
    } else {
        Color.White.copy(alpha = 0.68f)
    }
    return this
        .navigationGlassBackground(
            backdrop = backdrop,
            shape = { shape },
            containerColor = colors.container,
            navigationMaterial = true,
            innerShadows = innerShadows,
            isDark = colors.isDark,
            blurRadius = NavigationGlassMaterial.RegularMedium.frostRadius,
            appearance = appearance,
            material = NavigationGlassMaterial.RegularMedium,
        )
        .border(0.75.dp, borderColor, shape)
}

/** 首页搜索右下角悬浮液态玻璃关闭按钮（GlasmioIconButton，含搜索 ↔ 关闭图标平滑过渡）。 */
@Composable
internal fun GlasmioSearchCloseCircleButton(
    size: Dp,
    closeProgress: Float,
    enabled: Boolean,
    openDescription: String,
    closeDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    backdrop: Backdrop = LocalBlurBackdrop.current,
) {
    val colors = LocalGlassColors.current
    val clamped = closeProgress.coerceIn(0f, 1f)
    GlasmioIconButton(
        onClick = onClick,
        enabled = enabled,
        backdrop = backdrop,
        size = size,
        modifier = modifier,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (clamped < 0.98f) {
                SfIcon(
                    symbol = SfSymbol.Search,
                    contentDescription = if (clamped < 0.5f) openDescription else null,
                    size = 22.dp,
                    tint = colors.content.copy(alpha = 1f - clamped),
                )
            }
            if (clamped > 0.02f) {
                SfIcon(
                    systemName = "xmark",
                    contentDescription = if (clamped >= 0.5f) closeDescription else null,
                    size = 20.dp,
                    tint = colors.content.copy(alpha = clamped),
                )
            }
        }
    }
}
