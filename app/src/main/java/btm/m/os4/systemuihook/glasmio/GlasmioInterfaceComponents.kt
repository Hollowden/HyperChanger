// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook.glasmio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.glass.LocalGlassBackdrop
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.preference.GlasmioPreferenceEntry
import io.github.neoruaa.glasmio.preference.GlasmioPreferenceGroupTitle
import io.github.neoruaa.glasmio.ui.GlasmioButton
import io.github.neoruaa.glasmio.ui.GlasmioButtonSize
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenu
import io.github.neoruaa.glasmio.ui.GlasmioCascadingMenuItem
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioSlider
import io.github.neoruaa.glasmio.ui.GlasmioSliderTrackConfiguration
import io.github.neoruaa.glasmio.ui.GlasmioSwitch

/** Glasmio 分组列表卡片容器：26dp 连续超圆角 + ControlLens 背景折射支持。 */
@Composable
internal fun GlasmioGroupCard(
    title: String,
    insideMargin: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        if (title.isNotBlank()) {
            GlasmioPreferenceGroupTitle(title = title)
        }
        GlasmioGroupedList(modifier = Modifier.fillMaxWidth()) {
            if (insideMargin == PaddingValues(0.dp)) {
                content()
            } else {
                Column(Modifier.fillMaxWidth().padding(insideMargin), content = content)
            }
        }
    }
}

/**
 * Glasmio 开关偏好项：
 * - 使用原生 63×28dp 弹性液态透镜 GlasmioSwitch，完整保留 endActions 与整行点击切换；
 * - 对整行补充 ToggleableState/Role.Switch 语义，并对内部 GlasmioSwitch 隐藏重复无障碍节点，消除 TalkBack 双焦点（O7）。
 */
@Composable
internal fun GlasmioSwitchPreferenceRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    startAction: (@Composable () -> Unit)? = null,
    endActions: @Composable RowScope.() -> Unit = {},
    bottomAction: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    Column(modifier.fillMaxWidth()) {
        GlasmioPreferenceEntry(
            title = {
                Text(
                    text = title,
                    style = IosTypography.body,
                    color = LocalGlassColors.current.content,
                )
            },
            description = summary,
            icon = startAction,
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    endActions()
                    GlasmioSwitch(
                        checked = checked,
                        onCheckedChange = onCheckedChange,
                        enabled = enabled,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            },
            onClick = { onCheckedChange(!checked) },
            isEnabled = enabled,
            modifier = Modifier.semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            },
        )
        if (bottomAction != null) {
            Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                bottomAction()
            }
        }
    }
}

/** Glasmio 箭头跳转偏好项。 */
@Composable
internal fun GlasmioArrowPreferenceRow(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    startAction: (@Composable () -> Unit)? = null,
    endActions: @Composable RowScope.() -> Unit = {},
    bottomAction: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val colors = LocalGlassColors.current
    Column(modifier.fillMaxWidth()) {
        GlasmioPreferenceEntry(
            title = {
                Text(
                    text = title,
                    style = IosTypography.body,
                    color = colors.content,
                )
            },
            description = summary,
            icon = startAction,
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    endActions()
                    SfIcon(
                        systemName = "chevron.right",
                        contentDescription = null,
                        size = 15.dp,
                        tint = colors.tertiaryContent,
                    )
                }
            },
            onClick = onClick,
            isEnabled = enabled,
        )
        if (bottomAction != null) {
            Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                bottomAction()
            }
        }
    }
}

/**
 * Glasmio 液态玻璃滑块偏好项：
 * - 对非法/非有限 value 与 valueRange 做兜底保护，防止 GlasmioSlider.require 崩溃；
 * - steps ∈ [1, 1000] 直接启用原生 GlasmioSliderTrackConfiguration 离散刻度吸附，避免拖动值与设置值漂移；
 * - 避免无标题时数值重复渲染。
 */
@Composable
internal fun GlasmioSliderPreferenceRow(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    valueText: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val start = valueRange.start
    val end = valueRange.endInclusive
    val span = end - start
    val validRange = start.isFinite() && end.isFinite() && span.isFinite() && span > 0f
    val safeRange = if (validRange) valueRange else 0f..1f
    val safeValue = if (value.isFinite()) {
        value.coerceIn(safeRange.start, safeRange.endInclusive)
    } else {
        safeRange.start
    }
    val interactive = enabled && validRange
    val trackConfiguration = remember(steps) {
        if (steps in 1..1000) {
            GlasmioSliderTrackConfiguration(
                numberOfTicks = steps + 2,
                allowsTickValuesOnly = true,
            )
        } else {
            null
        }
    }
    val changeValue: (Float) -> Unit = { raw ->
        if (steps > 1000 && validRange) {
            val intervals = steps.toLong() + 1L
            val fraction = (raw.toDouble() - start) / span.toDouble()
            val index = kotlin.math.round(fraction.coerceIn(0.0, 1.0) * intervals)
            onValueChange((start + span.toDouble() * index / intervals).toFloat().coerceIn(start, end))
        } else {
            onValueChange(raw.coerceIn(safeRange.start, safeRange.endInclusive))
        }
    }
    val hasTitle = !title.isNullOrBlank()

    GlasmioListRow(
        title = if (hasTitle) title.orEmpty() else valueText.orEmpty(),
        subtitle = if (hasTitle) valueText else null,
        enabled = interactive,
        modifier = modifier.then(
            if (onClick != null) Modifier.clickable(enabled = interactive, onClick = onClick) else Modifier
        ),
        adjustment = {
            // 不传外部 LayerBackdrop，使用 GlasmioSlider 默认的 emptyBackdrop()，
            // 自动读取 GlasmioGroupedList 的 controlLensCardBackground，彻底避免自采样循环。
            GlasmioSlider(
                value = safeValue,
                onValueChange = changeValue,
                valueRange = safeRange,
                trackConfiguration = trackConfiguration,
                enabled = interactive,
                onValueChangeFinished = onValueChangeFinished,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

/** Glasmio 液态玻璃级联下拉菜单偏好项：点击后从锚点弹性展开 GlasmioCascadingMenu。 */
@Composable
internal fun GlasmioDropdownPreferenceRow(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showValueOnEnd: Boolean = false,
    disabledIndices: Set<Int> = emptySet(),
    onSelectedIndexChange: (Int) -> Unit,
) {
    val colors = LocalGlassColors.current
    var expanded by remember { mutableStateOf(false) }
    var anchorBounds by remember { mutableStateOf<Rect?>(null) }
    val safeSelected = selectedIndex.coerceIn(0, items.lastIndex.coerceAtLeast(0))
    val selectedText = items.getOrNull(safeSelected).orEmpty()
    val available = enabled && items.isNotEmpty()
    val currentOnSelectedIndexChange by rememberUpdatedState(onSelectedIndexChange)
    val currentItems by rememberUpdatedState(items)
    val currentDisabledIndices by rememberUpdatedState(disabledIndices)
    val currentAvailable by rememberUpdatedState(available)

    LaunchedEffect(available) {
        if (!available) expanded = false
    }

    Box(modifier.fillMaxWidth()) {
        GlasmioPreferenceEntry(
            title = {
                Text(
                    text = title,
                    style = IosTypography.body,
                    color = colors.content,
                )
            },
            description = selectedText.takeUnless { showValueOnEnd },
            trailingContent = {
                Row(
                    modifier = Modifier.onGloballyPositioned { coords ->
                        if (coords.isAttached) anchorBounds = coords.boundsInWindow()
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showValueOnEnd && selectedText.isNotEmpty()) {
                        Text(
                            text = selectedText,
                            modifier = Modifier.widthIn(max = 140.dp),
                            style = IosTypography.subheadline,
                            color = colors.secondaryContent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    SfIcon(
                        systemName = "arrow.up.arrow.down",
                        contentDescription = null,
                        size = 15.dp,
                        tint = colors.secondaryContent,
                    )
                }
            },
            onClick = if (available) ({ expanded = true }) else null,
            isEnabled = available,
        )

        val validAnchor = anchorBounds?.takeIf { it.width > 0f && it.height > 0f }
        if (expanded && available && validAnchor != null) {
            val menuItems = remember(items, safeSelected, disabledIndices) {
                items.mapIndexed { index, label ->
                    GlasmioCascadingMenuItem(
                        title = label,
                        checked = index == safeSelected,
                        enabled = index !in disabledIndices,
                        // 使用 rememberUpdatedState 防止退场动画结束后执行过期闭包
                        onClick = {
                            if (currentAvailable &&
                                currentItems.getOrNull(index) == label &&
                                index !in currentDisabledIndices
                            ) {
                                currentOnSelectedIndexChange(index)
                            }
                        },
                    )
                }
            }
            GlasmioCascadingMenu(
                anchorBounds = validAnchor,
                items = menuItems,
                title = title,
                expandedDescription = title,
                collapsedDescription = title,
                onDismiss = { expanded = false },
                backdrop = LocalBlurBackdrop.current,
                morphFromAnchor = false,
            )
        }
    }
}

/** 顶部液态玻璃圆形返回按钮（42.dp 视觉 + 48.dp 最小无障碍触控热区，优先采样页面真实 Backdrop）。 */
@Composable
internal fun GlasmioTopBarBackButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pageBackdrop = LocalGlasmioPageBackdrop.current ?: LocalGlassBackdrop.current
    Box(
        modifier = modifier
            .padding(start = 6.dp)
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlasmioIconButton(
            onClick = onClick,
            backdrop = pageBackdrop,
            size = 42.dp,
        ) {
            SfIcon(
                symbol = SfSymbol.ChevronBack,
                contentDescription = contentDescription,
                size = 19.dp,
                tint = LocalGlassColors.current.content,
            )
        }
    }
}

/** 顶部液态玻璃圆形重启/刷新按钮（42.dp 视觉 + 48.dp 最小无障碍触控热区，优先采样页面真实 Backdrop）。 */
@Composable
internal fun GlasmioTopBarRefreshButton(
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pageBackdrop = LocalGlasmioPageBackdrop.current ?: LocalGlassBackdrop.current
    Box(
        modifier = modifier
            .padding(end = 6.dp)
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        GlasmioIconButton(
            onClick = onClick,
            enabled = enabled,
            backdrop = pageBackdrop,
            size = 42.dp,
        ) {
            SfIcon(
                symbol = SfSymbol.ArrowClockwise,
                contentDescription = contentDescription,
                size = 19.dp,
                tint = LocalGlassColors.current.content,
            )
        }
    }
}

/** 液态玻璃强调胶囊主按钮（GlasmioButton）。 */
@Composable
internal fun GlasmioPrimaryPillButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlasmioButton(
        onClick = onClick,
        enabled = enabled,
        emphasis = GlassEmphasis.Prominent,
        size = GlasmioButtonSize.Large,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = IosTypography.headline,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
