// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService

internal const val KEY_HOME_FOLDER_SMART_EXPOSE_ENABLED = "home_folder_smart_expose_enabled"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_PINNED = "home_folder_smart_expose_pinned"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_EXCLUDED = "home_folder_smart_expose_excluded"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_SECONDS = "home_folder_smart_expose_min_valid_seconds"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_DEDUP_MINUTES = "home_folder_smart_expose_dedup_minutes"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_WINDOW_DAYS = "home_folder_smart_expose_window_days"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_QUERY_COOLDOWN_MINUTES = "home_folder_smart_expose_query_cooldown_minutes"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_RANK_COOLDOWN_HOURS = "home_folder_smart_expose_rank_cooldown_hours"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_COUNT = "home_folder_smart_expose_min_valid_count"
internal const val KEY_HOME_FOLDER_SMART_EXPOSE_REPLACE_MARGIN_PERCENT = "home_folder_smart_expose_replace_margin_percent"

/**
 * 桌面文件夹智能外显优化配置。
 * 方案：常用排序（14 天衰减）+ 手动置顶/排除 + 位置稳定防抖 + 懒计算零后台耗电。
 */
internal data class HomeFolderSmartExposeSettings(
    val enabled: Boolean = false,
    val pinnedPackages: List<String> = emptyList(),
    val excludedPackages: List<String> = emptyList(),
    val minValidSeconds: Int = 15,
    val dedupMinutes: Int = 5,
    val windowDays: Int = 14,
    val queryCooldownMinutes: Int = 15,
    val rankCooldownHours: Int = 6,
    val minValidCountToReplace: Int = 3,
    val replaceMarginPercent: Int = 30,
) {
    /** 用于快速检测配置是否发生变化（不含统计数据本身） */
    val configFingerprint: String
        get() = buildString {
            append(enabled).append('|')
            append(pinnedPackages.joinToString(",")).append('|')
            append(excludedPackages.joinToString(",")).append('|')
            append(minValidSeconds).append('|')
            append(dedupMinutes).append('|')
            append(windowDays).append('|')
            append(queryCooldownMinutes).append('|')
            append(rankCooldownHours).append('|')
            append(minValidCountToReplace).append('|')
            append(replaceMarginPercent)
        }
}

private fun parsePackageList(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(',', '\n', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}

private fun encodePackageList(list: List<String>): String =
    list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

internal fun readHomeFolderSmartExposeSettings(prefs: SharedPreferences): HomeFolderSmartExposeSettings {
    val pinned = parsePackageList(prefs.getString(KEY_HOME_FOLDER_SMART_EXPOSE_PINNED, ""))
    val pinnedSet = pinned.toSet()
    val excluded = parsePackageList(prefs.getString(KEY_HOME_FOLDER_SMART_EXPOSE_EXCLUDED, ""))
        .filterNot { it in pinnedSet }
    return HomeFolderSmartExposeSettings(
        enabled = prefs.getBoolean(KEY_HOME_FOLDER_SMART_EXPOSE_ENABLED, false),
        pinnedPackages = pinned,
        excludedPackages = excluded,
        minValidSeconds = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_SECONDS, 15).coerceIn(5, 60),
        dedupMinutes = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_DEDUP_MINUTES, 5).coerceIn(1, 30),
        windowDays = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_WINDOW_DAYS, 14).coerceIn(3, 30),
        queryCooldownMinutes = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_QUERY_COOLDOWN_MINUTES, 15).coerceIn(5, 60),
        rankCooldownHours = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_RANK_COOLDOWN_HOURS, 6).coerceIn(1, 24),
        minValidCountToReplace = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_COUNT, 3).coerceIn(1, 10),
        replaceMarginPercent = prefs.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_REPLACE_MARGIN_PERCENT, 30).coerceIn(10, 100),
    )
}

internal class HomeFolderSmartExposeSettingsStore(context: Context) {
    private val local = context.getSharedPreferences(REMOTE_PREFERENCE_GROUP, Context.MODE_PRIVATE)

    var settings = readHomeFolderSmartExposeSettings(local)
        private set

    fun reload() {
        settings = readHomeFolderSmartExposeSettings(local)
    }

    fun syncRemote(service: XposedService) {
        val remote = service.getRemotePreferences(REMOTE_PREFERENCE_GROUP)
        settings = HomeFolderSmartExposeSettings(
            enabled = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_ENABLED)) {
                remote.getBoolean(KEY_HOME_FOLDER_SMART_EXPOSE_ENABLED, false)
            } else {
                settings.enabled
            },
            pinnedPackages = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_PINNED)) {
                parsePackageList(remote.getString(KEY_HOME_FOLDER_SMART_EXPOSE_PINNED, ""))
            } else {
                settings.pinnedPackages
            },
            excludedPackages = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_EXCLUDED)) {
                parsePackageList(remote.getString(KEY_HOME_FOLDER_SMART_EXPOSE_EXCLUDED, ""))
            } else {
                settings.excludedPackages
            },
            minValidSeconds = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_SECONDS)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_SECONDS, 15).coerceIn(5, 60)
            } else {
                settings.minValidSeconds
            },
            dedupMinutes = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_DEDUP_MINUTES)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_DEDUP_MINUTES, 5).coerceIn(1, 30)
            } else {
                settings.dedupMinutes
            },
            windowDays = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_WINDOW_DAYS)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_WINDOW_DAYS, 14).coerceIn(3, 30)
            } else {
                settings.windowDays
            },
            queryCooldownMinutes = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_QUERY_COOLDOWN_MINUTES)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_QUERY_COOLDOWN_MINUTES, 15).coerceIn(5, 60)
            } else {
                settings.queryCooldownMinutes
            },
            rankCooldownHours = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_RANK_COOLDOWN_HOURS)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_RANK_COOLDOWN_HOURS, 6).coerceIn(1, 24)
            } else {
                settings.rankCooldownHours
            },
            minValidCountToReplace = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_COUNT)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_COUNT, 3).coerceIn(1, 10)
            } else {
                settings.minValidCountToReplace
            },
            replaceMarginPercent = if (remote.contains(KEY_HOME_FOLDER_SMART_EXPOSE_REPLACE_MARGIN_PERCENT)) {
                remote.getInt(KEY_HOME_FOLDER_SMART_EXPOSE_REPLACE_MARGIN_PERCENT, 30).coerceIn(10, 100)
            } else {
                settings.replaceMarginPercent
            },
        )
        write(local, settings)
        write(remote, settings)
    }

    fun update(service: XposedService?, transform: (HomeFolderSmartExposeSettings) -> HomeFolderSmartExposeSettings) {
        val raw = transform(settings)
        val pinned = raw.pinnedPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val pinnedSet = pinned.toSet()
        val excluded = raw.excludedPackages.map { it.trim() }.filter { it.isNotEmpty() && it !in pinnedSet }.distinct()
        settings = raw.copy(
            pinnedPackages = pinned,
            excludedPackages = excluded,
            minValidSeconds = raw.minValidSeconds.coerceIn(5, 60),
            dedupMinutes = raw.dedupMinutes.coerceIn(1, 30),
            windowDays = raw.windowDays.coerceIn(3, 30),
            queryCooldownMinutes = raw.queryCooldownMinutes.coerceIn(5, 60),
            rankCooldownHours = raw.rankCooldownHours.coerceIn(1, 24),
            minValidCountToReplace = raw.minValidCountToReplace.coerceIn(1, 10),
            replaceMarginPercent = raw.replaceMarginPercent.coerceIn(10, 100),
        )
        write(local, settings)
        service?.getRemotePreferences(REMOTE_PREFERENCE_GROUP)?.let { write(it, settings) }
    }

    private fun write(prefs: SharedPreferences, value: HomeFolderSmartExposeSettings) {
        prefs.edit()
            .putBoolean(KEY_HOME_FOLDER_SMART_EXPOSE_ENABLED, value.enabled)
            .putString(KEY_HOME_FOLDER_SMART_EXPOSE_PINNED, encodePackageList(value.pinnedPackages))
            .putString(KEY_HOME_FOLDER_SMART_EXPOSE_EXCLUDED, encodePackageList(value.excludedPackages))
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_SECONDS, value.minValidSeconds)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_DEDUP_MINUTES, value.dedupMinutes)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_WINDOW_DAYS, value.windowDays)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_QUERY_COOLDOWN_MINUTES, value.queryCooldownMinutes)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_RANK_COOLDOWN_HOURS, value.rankCooldownHours)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_MIN_VALID_COUNT, value.minValidCountToReplace)
            .putInt(KEY_HOME_FOLDER_SMART_EXPOSE_REPLACE_MARGIN_PERCENT, value.replaceMarginPercent)
            .apply()
    }
}
