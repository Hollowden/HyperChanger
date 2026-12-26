// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import btm.m.os4.systemuihook.SeamlessCard as Card

private data class LaunchableAppEntry(
    val packageName: String,
    val label: String,
)

private enum class SmartExposeAppPickerMode {
    PINNED,
    EXCLUDED,
}

/**
 * 「桌面 → 文件夹」页面中的「智能外显优化」设置区块。
 * 自包含配置读写与远程同步，改完后自动热同步到手机管家 AiService。
 */
@Composable
internal fun HomeFolderSmartExposePreferences() {
    val context = LocalContext.current
    val service by HookApplication.service.collectAsStateWithLifecycle()
    val store = remember(context) { HomeFolderSmartExposeSettingsStore(context) }
    var settings by remember(store) { mutableStateOf(store.settings) }
    var showAdvanced by remember { mutableStateOf(false) }
    var pickerMode by remember { mutableStateOf<SmartExposeAppPickerMode?>(null) }
    var installedApps by remember { mutableStateOf<List<LaunchableAppEntry>>(emptyList()) }

    fun updateSettings(transform: (HomeFolderSmartExposeSettings) -> HomeFolderSmartExposeSettings) {
        store.update(service, transform)
        settings = store.settings
    }

    // 仅在打开应用选择器或已配置置顶/排除列表时，于 IO 线程懒加载可启动应用名称
    val needAppLabels = pickerMode != null ||
        settings.pinnedPackages.isNotEmpty() ||
        settings.excludedPackages.isNotEmpty()
    LaunchedEffect(needAppLabels) {
        if (needAppLabels && installedApps.isEmpty()) {
            installedApps = withContext(Dispatchers.IO) {
                loadLaunchableApps(context.packageManager)
            }
        }
    }

    val labelMap = remember(installedApps) {
        installedApps.associate { it.packageName to it.label }
    }

    Group(tr("智能外显优化", "智能外显优化")) {
        InterfaceSwitchPreference(
            title = tr("启用文件夹智能外显优化", "启用文件夹智能外显优化"),
            summary = tr(
                "按 14 天有效使用常用度排序，支持置顶与排除；15 分钟懒计算缓存，零后台轮询耗电",
                "按 14 天有效使用常用度排序，支持置顶与排除；15 分钟懒计算缓存，零后台轮询耗电",
            ),
            checked = settings.enabled,
            onCheckedChange = { enabled ->
                updateSettings { it.copy(enabled = enabled) }
            },
        )

        AnimatedVisibility(visible = settings.enabled) {
            Column {
                val pinnedSummary = if (settings.pinnedPackages.isEmpty()) {
                    tr("未设置，按常用度自然排序", "未设置，按常用度自然排序")
                } else {
                    settings.pinnedPackages.joinToString("、") { pkg -> labelMap[pkg] ?: pkg }
                }
                BasicComponent(
                    title = tr("手动置顶应用（固定前排）", "手动置顶应用（固定前排）"),
                    summary = pinnedSummary,
                    onClick = { pickerMode = SmartExposeAppPickerMode.PINNED },
                )

                val excludedSummary = if (settings.excludedPackages.isEmpty()) {
                    tr("未设置", "未设置")
                } else {
                    settings.excludedPackages.joinToString("、") { pkg -> labelMap[pkg] ?: pkg }
                }
                BasicComponent(
                    title = tr("排除参与前排的应用", "排除参与前排的应用"),
                    summary = excludedSummary,
                    onClick = { pickerMode = SmartExposeAppPickerMode.EXCLUDED },
                )

                InterfaceSwitchPreference(
                    title = tr("展开高级防抖与省电参数", "展开高级防抖与省电参数"),
                    summary = tr(
                        "当前：%d 秒门槛 · %d 分钟冷却 · %d 小时稳态 · +%d%% 超越换位",
                        "当前：%d 秒门槛 · %d 分钟冷却 · %d 小时稳态 · +%d%% 超越换位",
                    ).format(
                        settings.minValidSeconds,
                        settings.queryCooldownMinutes,
                        settings.rankCooldownHours,
                        settings.replaceMarginPercent,
                    ),
                    checked = showAdvanced,
                    onCheckedChange = { showAdvanced = it },
                )

                AnimatedVisibility(visible = showAdvanced) {
                    Column {
                        ParameterIntSlide(
                            title = tr("有效使用门槛（秒）", "有效使用门槛（秒）"),
                            value = settings.minValidSeconds,
                            range = 5..60,
                            defaultValue = 15,
                        ) { v -> updateSettings { it.copy(minValidSeconds = v) } }

                        ParameterIntSlide(
                            title = tr("反复进入去重窗口（分钟）", "反复进入去重窗口（分钟）"),
                            value = settings.dedupMinutes,
                            range = 1..30,
                            defaultValue = 5,
                        ) { v -> updateSettings { it.copy(dedupMinutes = v) } }

                        ParameterIntSlide(
                            title = tr("统计衰减周期（天）", "统计衰减周期（天）"),
                            value = settings.windowDays,
                            range = 3..30,
                            defaultValue = 14,
                        ) { v -> updateSettings { it.copy(windowDays = v) } }

                        ParameterIntSlide(
                            title = tr("省电查询冷却（分钟）", "省电查询冷却（分钟）"),
                            value = settings.queryCooldownMinutes,
                            range = 5..60,
                            defaultValue = 15,
                        ) { v -> updateSettings { it.copy(queryCooldownMinutes = v) } }

                        ParameterIntSlide(
                            title = tr("前排防乱跳间隔（小时）", "前排防乱跳间隔（小时）"),
                            value = settings.rankCooldownHours,
                            range = 1..24,
                            defaultValue = 6,
                        ) { v -> updateSettings { it.copy(rankCooldownHours = v) } }

                        ParameterIntSlide(
                            title = tr("候选最少有效次数", "候选最少有效次数"),
                            value = settings.minValidCountToReplace,
                            range = 1..10,
                            defaultValue = 3,
                        ) { v -> updateSettings { it.copy(minValidCountToReplace = v) } }

                        ParameterIntSlide(
                            title = tr("超越换位分数幅度（%）", "超越换位分数幅度（%）"),
                            value = settings.replaceMarginPercent,
                            range = 10..100,
                            defaultValue = 30,
                        ) { v -> updateSettings { it.copy(replaceMarginPercent = v) } }
                    }
                }
            }
        }
    }

    val activeMode = pickerMode
    if (activeMode != null) {
        val currentSelection = when (activeMode) {
            SmartExposeAppPickerMode.PINNED -> settings.pinnedPackages
            SmartExposeAppPickerMode.EXCLUDED -> settings.excludedPackages
        }
        SmartExposeAppPickerDialog(
            title = when (activeMode) {
                SmartExposeAppPickerMode.PINNED -> tr("选择置顶应用（按勾选顺序固定前排）", "选择置顶应用（按勾选顺序固定前排）")
                SmartExposeAppPickerMode.EXCLUDED -> tr("选择排除应用（不参与前排外显）", "选择排除应用（不参与前排外显）")
            },
            apps = installedApps,
            initialSelected = currentSelection,
            onDismiss = { pickerMode = null },
            onConfirm = { selected ->
                updateSettings { current ->
                    when (activeMode) {
                        SmartExposeAppPickerMode.PINNED -> current.copy(pinnedPackages = selected)
                        SmartExposeAppPickerMode.EXCLUDED -> current.copy(excludedPackages = selected)
                    }
                }
                pickerMode = null
            },
        )
    }
}

@Composable
private fun SmartExposeAppPickerDialog(
    title: String,
    apps: List<LaunchableAppEntry>,
    initialSelected: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember(initialSelected) { mutableStateOf(initialSelected) }

    val filtered = remember(apps, query, selected) {
        val q = query.trim().lowercase()
        val selectedSet = selected.toSet()
        val base = if (q.isEmpty()) {
            apps
        } else {
            apps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
        }
        // 已勾选应用优先排在顶部，方便查看与取消
        base.sortedWith(compareByDescending<LaunchableAppEntry> { it.packageName in selectedSet }.thenBy { it.label })
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(10.dp))
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = tr("搜索应用名称或包名", "搜索应用名称或包名"),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        val checked = app.packageName in selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = if (checked) {
                                        selected.filterNot { it == app.packageName }
                                    } else {
                                        selected + app.packageName
                                    }
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                state = ToggleableState(checked),
                                onClick = {
                                    selected = if (checked) {
                                        selected.filterNot { it == app.packageName }
                                    } else {
                                        selected + app.packageName
                                    }
                                },
                            )
                            Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(
                                    text = app.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = app.packageName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 11.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    if (selected.isNotEmpty()) {
                        TextButton(
                            text = tr("清空", "清空"),
                            onClick = { selected = emptyList() },
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    TextButton(
                        text = tr("取消", "取消"),
                        onClick = onDismiss,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        text = tr("确定", "确定"),
                        onClick = { onConfirm(selected) },
                    )
                }
            }
        }
    }
}

private fun loadLaunchableApps(pm: PackageManager): List<LaunchableAppEntry> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
    val map = LinkedHashMap<String, LaunchableAppEntry>()
    for (info in resolved) {
        val pkg = info.activityInfo?.packageName ?: continue
        if (pkg in map) continue
        val label = runCatching { info.loadLabel(pm)?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: pkg
        map[pkg] = LaunchableAppEntry(packageName = pkg, label = label)
    }
    return map.values.sortedBy { it.label.lowercase() }
}
