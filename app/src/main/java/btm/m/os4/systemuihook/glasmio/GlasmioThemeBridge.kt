// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook.glasmio

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.neoruaa.glasmio.core.DefaultGlassDiffusion
import io.github.neoruaa.glasmio.core.GlassAppearance
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.core.glasmioColorScheme
import io.github.neoruaa.glasmio.core.normalizeGlassDiffusion
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.LayerBackdrop

/**
 * 当前 AppPage 专属的真实页面内容 Backdrop（由 AppPage 的滚动内容层录制），
 * 仅限同页面浮层（顶部渐进模糊栏、顶栏返回/刷新/动作圆钮）安全消费，绝不可传回被采样内容层内部。
 */
internal val LocalGlasmioPageBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 将宿主深浅色、强调色与弥散度无损桥接到 GlasmioTheme，
 * 并通过顶层纯色 GlasmioBackdropHost 安全提供 LocalGlassBackdrop / LocalBlurBackdrop，
 * 确保任意深度的 Glasmio 开关、滑块、按钮与级联菜单都能正常渲染。
 */
@Composable
internal fun GlasmioAppThemeWrapper(
    isDark: Boolean,
    accentColor: Color,
    diffusion: Float = DefaultGlassDiffusion,
    content: @Composable () -> Unit,
) {
    val resolvedAccent = if (accentColor.alpha > 0f) accentColor else {
        if (isDark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    }
    val glassColors = remember(isDark, resolvedAccent) {
        defaultGlassColors(isDark = isDark, accent = resolvedAccent)
    }
    val materialScheme = remember(isDark, resolvedAccent) {
        glasmioColorScheme(isDark = isDark, accent = resolvedAccent)
    }
    val normalizedDiffusion = normalizeGlassDiffusion(diffusion)
    val appearance = remember(normalizedDiffusion) {
        GlassAppearance(
            liquidGlassEnabled = true,
            reduceTransparency = false,
            adaptiveColorScheme = false,
            glassDiffusion = normalizedDiffusion,
        )
    }

    GlasmioTheme(
        isDark = isDark,
        colorScheme = materialScheme,
        colors = glassColors,
        appearance = appearance,
    ) {
        GlasmioBackdropHost(
            sampledColor = glassColors.groupedBackground,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize()) {
                content()
            }
        }
    }
}

/**
 * 隔离主页面内容层（sampledContent）与悬浮液态玻璃覆盖层（overlayContent，如底部导航栏）：
 * - 在 sampledContent 内部通过公开 API GlasmioBackdropProvider 恢复外层安全纯色 Backdrop，
 *   彻底避免使用 @RestrictTo 内部 API，并从签名层面阻断将 shellBackdrop 传回被采样控件；
 * - 单独保留 LocalBlurBackdrop = shellBackdrop 供独立 Popup 窗口中的级联菜单与浮层弹窗跨窗采样真实页面内容。
 */
@Composable
internal fun GlasmioShellBackdropHost(
    modifier: Modifier = Modifier,
    sampledContent: @Composable BoxScope.() -> Unit,
    overlayContent: @Composable BoxScope.(LayerBackdrop) -> Unit,
) {
    val outerBackdrop = LocalGlassBackdrop.current
    GlasmioBackdropHost(
        modifier = modifier,
        sampledContent = { shellBackdrop ->
            val scope = this
            GlasmioBackdropProvider(backdrop = outerBackdrop) {
                CompositionLocalProvider(LocalBlurBackdrop provides shellBackdrop) {
                    sampledContent(scope)
                }
            }
        },
        overlayContent = overlayContent,
    )
}
