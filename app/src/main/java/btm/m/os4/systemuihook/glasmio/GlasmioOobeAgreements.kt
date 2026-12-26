// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook.glasmio

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.os4.systemuihook.LegalPage
import btm.m.os4.systemuihook.tr
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.core.LocalGlassColors
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList

/**
 * 沉浸式 Glasmio 液态玻璃协议确认页（已彻底移除动态验证码门槛）：
 * - 上方：柔和渐变沉浸背景 + 简洁标题与使用提示
 * - 中部：26dp 连续超圆角 GlasmioGroupedList 展示《用户协议》《免责声明》《隐私政策》阅读入口
 * - 下方：必选勾选卡片「我已阅读并同意以上协议与声明…」+ 液态玻璃「继续」主按钮（未勾选不可继续）
 */
@Composable
internal fun GlasmioOobeAgreementsPage(
    accepted: Boolean,
    back: () -> Unit,
    open: (LegalPage) -> Unit,
    toggleAcceptance: () -> Unit,
    next: () -> Unit,
) {
    val colors = LocalGlassColors.current
    val ambientBrush = remember(colors.isDark, colors.accent, colors.groupedBackground) {
        Brush.verticalGradient(
            colors = listOf(
                colors.accent.copy(alpha = if (colors.isDark) 0.22f else 0.14f),
                colors.groupedBackground,
                colors.groupedBackground,
            ),
        )
    }

    GlasmioShellBackdropHost(
        modifier = Modifier.fillMaxSize(),
        sampledContent = {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(colors.groupedBackground)
                    .background(ambientBrush),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp)
                        .padding(top = 68.dp, bottom = 128.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp, bottom = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(colors.accent.copy(alpha = if (colors.isDark) 0.22f else 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            SfIcon(
                                systemName = "info.circle",
                                contentDescription = null,
                                size = 32.dp,
                                tint = colors.accent,
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = tr("协议与声明", "协议与声明"),
                            style = IosTypography.largeTitle,
                            color = colors.content,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = tr(
                                "oobe_agreements_immersive_hint",
                                "在开始使用 HyperChanger 前，请查阅以下协议与安全声明，并勾选下方确认选项后继续。",
                            ),
                            style = IosTypography.subheadline,
                            color = colors.secondaryContent,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }

                    GlasmioGroupCard(title = tr("请查阅以下文档", "请查阅以下文档")) {
                        GlasmioArrowPreferenceRow(
                            title = tr("用户协议", "用户协议"),
                            summary = tr("oobe_agreement_summary", "了解软件使用规范与权利义务"),
                            onClick = { open(LegalPage.AGREEMENT) },
                        )
                        GlasmioArrowPreferenceRow(
                            title = tr("免责声明", "免责声明"),
                            summary = tr("oobe_disclaimer_summary", "了解系统适配范围与模块风险提示"),
                            onClick = { open(LegalPage.DISCLAIMER) },
                        )
                        GlasmioArrowPreferenceRow(
                            title = tr("隐私政策", "隐私政策"),
                            summary = tr("oobe_privacy_summary", "了解本地配置与隐私保护说明"),
                            onClick = { open(LegalPage.PRIVACY) },
                        )
                    }

                    GlasmioAgreementCheckCard(
                        checked = accepted,
                        text = tr(
                            "我已阅读并同意《用户协议》《免责声明》及《隐私政策》，知晓本模块仅适用于 HyperOS 4，了解在非目标系统运行引发的崩溃与无法开机等风险，自愿承担相应责任。",
                            "我已阅读并同意《用户协议》《免责声明》及《隐私政策》，知晓本模块仅适用于 HyperOS 4，了解在非目标系统运行引发的崩溃与无法开机等风险，自愿承担相应责任。",
                        ),
                        onToggle = toggleAcceptance,
                    )
                }
            }
        },
        overlayContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                GlasmioTopBarBackButton(
                    contentDescription = tr("返回", "返回"),
                    onClick = back,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = 8.dp),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 18.dp),
                ) {
                    GlasmioPrimaryPillButton(
                        text = tr("继续", "继续"),
                        enabled = accepted,
                        onClick = { if (accepted) next() },
                    )
                }
            }
        },
    )
}

/** 沉浸式必选勾选卡片：使用标准 toggleable(Role.Checkbox) 兼顾整卡触控、弹性动效与无障碍状态语义。 */
@Composable
internal fun GlasmioAgreementCheckCard(
    checked: Boolean,
    text: String,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalGlassColors.current
    val checkScale by animateFloatAsState(
        targetValue = if (checked) 1f else 0.92f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "agreementCheckScale",
    )
    val badgeBg by animateColorAsState(
        targetValue = if (checked) colors.accent else Color.Transparent,
        label = "agreementBadgeBg",
    )
    val badgeBorder by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.secondaryContent.copy(alpha = 0.55f),
        label = "agreementBadgeBorder",
    )

    GlasmioGroupedList(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    role = Role.Checkbox,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onValueChange = { onToggle() },
                )
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(24.dp)
                    .graphicsLayer {
                        scaleX = checkScale
                        scaleY = checkScale
                    }
                    .clip(CircleShape)
                    .background(badgeBg)
                    .border(1.8.dp, badgeBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) {
                    val checkmarkTint = if (colors.accent.luminance() > 0.179f) Color.Black else Color.White
                    SfIcon(
                        systemName = "checkmark",
                        contentDescription = null,
                        size = 14.dp,
                        tint = checkmarkTint,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = text,
                style = IosTypography.subheadline.copy(
                    fontSize = 14.5.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = if (checked) colors.content else colors.secondaryContent,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
