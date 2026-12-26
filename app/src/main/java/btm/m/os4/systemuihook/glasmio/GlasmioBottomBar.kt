// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook.glasmio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.glass.render.Backdrop
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.ui.CompactBottomControlSize
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBar
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBarStyle
import io.github.neoruaa.glasmio.ui.GlasmioTabItem
import io.github.neoruaa.glasmio.ui.NavigationBarSurfaceHeight

/**
 * 纯正 Glasmio 悬浮液态玻璃底部导航栏：
 * - 左侧主胶囊：GlasmioNavigationBar（支持拖拽实时光学放大透镜切换「首页 / 设置」，窄屏自动让位）
 * - 右侧独立圆球：GlasmioIconButton 搜索按钮（首页可见，优先保障圆形尺寸不被窄屏挤压）
 * - 直接映射 searchProgress 避免二次动画滞后
 */
@Composable
internal fun GlasmioMainBottomBar(
    selectedTabOrdinal: Int,
    homeLabel: String,
    settingsLabel: String,
    searchLabel: String,
    showSearchButton: Boolean,
    onSelectTabOrdinal: (Int) -> Unit,
    onSearch: () -> Unit,
    onSearchPositioned: (Rect) -> Unit,
    searchProgress: Float,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
) {
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val compactProgress = remember { mutableFloatStateOf(0f) }
    val exitFraction = FastOutSlowInEasing.transform((searchProgress / 0.65f).coerceIn(0f, 1f))
    val tabs = remember(homeLabel, settingsLabel) {
        listOf(
            GlasmioTabItem(
                key = 0,
                label = homeLabel,
                symbol = SfSymbol.HouseFilled,
                contentDescription = homeLabel,
            ),
            GlasmioTabItem(
                key = 1,
                label = settingsLabel,
                symbol = SfSymbol.Gearshape,
                contentDescription = settingsLabel,
            ),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = navInset + 10.dp, start = 18.dp, end = 18.dp)
            .graphicsLayer {
                translationY = exitFraction * (NavigationBarSurfaceHeight + navInset + 28.dp).toPx()
                alpha = 1f - exitFraction
            }
            .then(if (exitFraction >= 0.99f) Modifier.clearAndSetSemantics {} else Modifier),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 334.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlasmioNavigationBar(
                items = tabs,
                selectedKey = selectedTabOrdinal.coerceIn(0, 1),
                onSelected = onSelectTabOrdinal,
                onReselect = {},
                onExpand = {},
                compactProgress = compactProgress,
                compactSize = CompactBottomControlSize,
                backdrop = backdrop,
                style = GlasmioNavigationBarStyle.Portrait,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = 264.dp),
            )
            AnimatedVisibility(
                visible = showSearchButton,
                enter = fadeIn(tween(220)) + scaleIn(tween(240, easing = FastOutSlowInEasing), initialScale = 0.8f),
                exit = fadeOut(tween(180)) + scaleOut(tween(200, easing = FastOutSlowInEasing), targetScale = 0.8f),
            ) {
                GlasmioIconButton(
                    enabled = showSearchButton && exitFraction < 0.05f,
                    onClick = onSearch,
                    backdrop = backdrop,
                    size = NavigationBarSurfaceHeight,
                    modifier = Modifier.onGloballyPositioned { coords ->
                        if (coords.isAttached) onSearchPositioned(coords.boundsInWindow())
                    },
                ) {
                    SfIcon(
                        symbol = SfSymbol.Search,
                        contentDescription = searchLabel,
                        size = 24.dp,
                        tint = LocalGlassColors.current.content,
                    )
                }
            }
        }
    }
}
