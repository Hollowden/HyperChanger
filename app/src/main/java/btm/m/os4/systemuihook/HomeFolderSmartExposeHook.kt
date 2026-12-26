// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedModule
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.pow

private const val SMART_EXPOSE_TAG = "HCFolderSmartExpose"
private const val SMART_EXPOSE_STATS_PREFS = "hc_folder_smart_expose_stats"
private const val KEY_STATS_JSON = "daily_stats_v1"
private const val KEY_LAST_EVENT_TS = "last_event_ts"
private const val KEY_STABLE_ORDER = "stable_order_v1"
private const val KEY_LAST_RANK_UPDATE_TS = "last_rank_update_ts"
private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L

/**
 * 过滤非用户应用（桌面、系统界面、输入法、安全中心等），避免占用外显名额。
 */
private val IGNORED_PACKAGES = setOf(
    "com.miui.home",
    "com.android.systemui",
    "com.miui.securitycenter",
    "android",
    "com.android.launcher3",
    "com.miui.miwallpaper",
    "com.miui.aod",
    "com.miui.personalassistant",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.lbe.security.miui",
)

private data class DailyAppUsage(
    var validCount: Int = 0,
    var validDurationMs: Long = 0L,
    var lastUsedMs: Long = 0L,
)

private data class RankedAppScore(
    val packageName: String,
    val score: Double,
    val totalValidCount: Int,
)

/**
 * 桌面文件夹智能外显优化 Hook（运行在 com.miui.securitycenter 的 AiService 中）。
 *
 * 原理：
 * HyperOS 4 桌面 (com.miui.home) 在开启文件夹「智能外显」后，会通过 Binder 调用
 * com.miui.securitycenter/com.miui.apppredict.service.AiService 的 IAppPredict 接口获取预测排序列表。
 * 本模块在 AiService 回调出口动态拦截，用「常用排序（14 天衰减）+ 手动置顶/排除 + 位置稳定防抖」
 * 替换原预测名单；无数据应用不输出，由桌面自动沿用手动顺序。
 *
 * 省电设计：
 * - 零常驻服务、零定时轮询、零无障碍、零唤醒锁；
 * - 借用桌面请求事件懒触发，15 分钟内直接返回内存缓存；
 * - 仅增量查询上次之后的 UsageEvents，时间戳相减判断 15 秒门槛；
 * - 每日仅持久化聚合后的小数据（有效次数、有效时长、最后使用时间）。
 */
internal object HomeFolderSmartExposeHook {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hc-folder-smart-expose").apply { isDaemon = true }
    }

    @Volatile
    private var installed = false

    private val stateLock = Any()
    private var statsLoaded = false
    // packageName -> (dayIndex -> DailyAppUsage)
    private val dailyStats = HashMap<String, HashMap<Long, DailyAppUsage>>()
    private var lastEventTs: Long = 0L
    private var lastQueryWallMs: Long = 0L
    private var lastRankUpdateTs: Long = 0L
    private var stableOrder: MutableList<String> = mutableListOf()
    private var cachedJson: String? = null
    private var cachedFingerprint: String? = null

    fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        preferences: SharedPreferences,
    ) {
        if (installed) return
        val aiStubClass = runCatching {
            classLoader.loadClass("com.miui.apppredict.service.AiService\$a")
        }.getOrNull() ?: return

        val callbackInterface = runCatching {
            classLoader.loadClass("com.miui.apppredict.IAppPredictCallBack")
        }.getOrNull() ?: return

        // 动态查找 AiService$a 中签名为 (String, IAppPredictCallBack) 的方法，不依赖混淆名
        val requestMethod = aiStubClass.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == 2 &&
                types[0] == String::class.java &&
                callbackInterface.isAssignableFrom(types[1])
        } ?: run {
            HookModuleLogger.log(
                module,
                Log.WARN,
                SMART_EXPOSE_TAG,
                "Could not locate AiService request method; auto-disabling smart expose hook",
            )
            return
        }

        // 动态查找 IAppPredictCallBack 中唯一参数为 (String) 的回调方法，不依赖混淆名
        val callbackMethod = callbackInterface.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == 1 && types[0] == String::class.java
        } ?: run {
            HookModuleLogger.log(
                module,
                Log.WARN,
                SMART_EXPOSE_TAG,
                "Could not locate IAppPredictCallBack(String) method; auto-disabling smart expose hook",
            )
            return
        }

        val contextField = aiStubClass.declaredFields.firstOrNull { field ->
            Context::class.java.isAssignableFrom(field.type)
        }?.apply { isAccessible = true }

        runCatching {
            module.hook(requestMethod).intercept { chain ->
                val settings = readHomeFolderSmartExposeSettings(preferences)
                if (!settings.enabled) {
                    return@intercept chain.proceed()
                }
                val callback = chain.args.getOrNull(1)
                val context = contextField?.let { field ->
                    runCatching { field.get(chain.thisObject) as? Context }.getOrNull()
                }
                if (callback == null || context == null) {
                    return@intercept chain.proceed()
                }

                // 在后台单线程懒计算并直接回调桌面，同时跳过原生 MLKit 预测以节省电量
                worker.execute {
                    runCatching {
                        val json = computeOrGetCachedResult(context.applicationContext ?: context, settings)
                        callbackMethod.invoke(callback, json)
                    }.onFailure { err ->
                        HookModuleLogger.log(
                            module,
                            Log.WARN,
                            SMART_EXPOSE_TAG,
                            "Smart expose callback failed, falling back",
                            err,
                        )
                    }
                }
                null
            }
            installed = true
            HookModuleLogger.log(
                module,
                Log.INFO,
                SMART_EXPOSE_TAG,
                "Installed folder smart expose hook on ${aiStubClass.name}.${requestMethod.name}",
            )
        }.onFailure { err ->
            HookModuleLogger.log(
                module,
                Log.ERROR,
                SMART_EXPOSE_TAG,
                "Failed to hook AiService for folder smart expose",
                err,
            )
        }
    }

    private fun computeOrGetCachedResult(
        context: Context,
        settings: HomeFolderSmartExposeSettings,
    ): String {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            ensureLoadedLocked(context)

            val queryCooldownMs = settings.queryCooldownMinutes * 60_000L
            val fingerprint = settings.configFingerprint
            val withinQueryCooldown = cachedJson != null &&
                lastQueryWallMs > 0L &&
                (now - lastQueryWallMs) < queryCooldownMs

            // 冷却期内且配置未变化：直接返回内存缓存，零系统调用、零磁盘写入
            if (withinQueryCooldown && cachedFingerprint == fingerprint) {
                return cachedJson!!
            }

            var statsChanged = false
            if (!withinQueryCooldown) {
                statsChanged = ingestIncrementalUsageEventsLocked(context, settings, now)
                lastQueryWallMs = now
            }

            val rankChanged = updateStableOrderIfNeededLocked(settings, now)

            if (statsChanged || rankChanged) {
                persistStateLocked(context)
            }

            val finalPackages = buildFinalOutputListLocked(settings)
            val json = encodeAppPredictJson(finalPackages)
            cachedJson = json
            cachedFingerprint = fingerprint
            return json
        }
    }

    private fun ensureLoadedLocked(context: Context) {
        if (statsLoaded) return
        statsLoaded = true
        val prefs = context.getSharedPreferences(SMART_EXPOSE_STATS_PREFS, Context.MODE_PRIVATE)
        lastEventTs = prefs.getLong(KEY_LAST_EVENT_TS, 0L)
        lastRankUpdateTs = prefs.getLong(KEY_LAST_RANK_UPDATE_TS, 0L)

        val savedOrder = prefs.getString(KEY_STABLE_ORDER, "") ?: ""
        stableOrder = savedOrder.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()

        val rawJson = prefs.getString(KEY_STATS_JSON, null)
        if (!rawJson.isNullOrBlank()) {
            runCatching {
                val root = JSONObject(rawJson)
                val pkgIter = root.keys()
                while (pkgIter.hasNext()) {
                    val pkg = pkgIter.next()
                    val daysObj = root.optJSONObject(pkg) ?: continue
                    val dayMap = HashMap<Long, DailyAppUsage>()
                    val dayIter = daysObj.keys()
                    while (dayIter.hasNext()) {
                        val dayKey = dayIter.next()
                        val dayIdx = dayKey.toLongOrNull() ?: continue
                        val entry = daysObj.optJSONObject(dayKey) ?: continue
                        dayMap[dayIdx] = DailyAppUsage(
                            validCount = entry.optInt("c", 0),
                            validDurationMs = entry.optLong("d", 0L),
                            lastUsedMs = entry.optLong("l", 0L),
                        )
                    }
                    if (dayMap.isNotEmpty()) {
                        dailyStats[pkg] = dayMap
                    }
                }
            }
        }
    }

    /**
     * 增量查询 UsageEvents，使用时间戳相减还原有效前台会话：
     * - 同包名连续切页自动合并；
     * - 持续 >= minValidSeconds 才算有效使用；
     * - dedupMinutes 内反复进入只累加时长，不重复计数；
     * - 自动清理超过 windowDays 的过期数据。
     */
    private fun ingestIncrementalUsageEventsLocked(
        context: Context,
        settings: HomeFolderSmartExposeSettings,
        now: Long,
    ): Boolean {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return false

        val windowMs = settings.windowDays * ONE_DAY_MS
        val minStart = now - windowMs
        val queryStart = if (lastEventTs > minStart && lastEventTs < now) lastEventTs else minStart
        if (now <= queryStart) return false

        val events = runCatching { usm.queryEvents(queryStart, now) }.getOrNull() ?: return false
        val event = UsageEvents.Event()

        val minValidMs = settings.minValidSeconds * 1000L
        val dedupMs = settings.dedupMinutes * 60_000L

        var activePkg: String? = null
        var activeStartTs = 0L
        var maxSeenTs = lastEventTs
        var changed = false

        fun finishSession(pkg: String?, startTs: Long, endTs: Long) {
            if (pkg.isNullOrEmpty() || pkg in IGNORED_PACKAGES) return
            val duration = endTs - startTs
            if (duration < minValidMs) return
            // 防止异常超长会话（如屏幕常亮异常）污染，单次上限 4 小时
            val clampedDuration = min(duration, 4L * 60L * 60L * 1000L)
            val dayIdx = endTs / ONE_DAY_MS
            val dayMap = dailyStats.getOrPut(pkg) { HashMap() }
            val usage = dayMap.getOrPut(dayIdx) { DailyAppUsage() }

            // 5 分钟内反复进入去重：仅累加时长，不重复增加有效次数
            val lastUsed = findLatestUsedTs(dayMap)
            if (lastUsed <= 0L || (startTs - lastUsed) >= dedupMs) {
                usage.validCount += 1
            }
            usage.validDurationMs += clampedDuration
            if (endTs > usage.lastUsedMs) {
                usage.lastUsedMs = endTs
            }
            changed = true
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val ts = event.timeStamp
            if (ts > maxSeenTs) maxSeenTs = ts
            val pkg = event.packageName ?: continue

            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (activePkg == null) {
                        activePkg = pkg
                        activeStartTs = ts
                    } else if (activePkg != pkg) {
                        // 切换到新应用：结算上一个应用的前台会话
                        finishSession(activePkg, activeStartTs, ts)
                        activePkg = pkg
                        activeStartTs = ts
                    }
                    // 若 activePkg == pkg（同一应用内切换 Activity），合并为同一会话，不重置 activeStartTs
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED,
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    if (activePkg != null && (event.eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE || activePkg == pkg)) {
                        finishSession(activePkg, activeStartTs, ts)
                        activePkg = null
                        activeStartTs = 0L
                    }
                }
            }
        }

        if (maxSeenTs > lastEventTs) {
            lastEventTs = maxSeenTs
            changed = true
        }

        // 清理超过统计窗口的旧天记录
        val cutoffDay = (now / ONE_DAY_MS) - settings.windowDays.toLong()
        val pkgIterator = dailyStats.entries.iterator()
        while (pkgIterator.hasNext()) {
            val entry = pkgIterator.next()
            val dayIterator = entry.value.entries.iterator()
            while (dayIterator.hasNext()) {
                if (dayIterator.next().key < cutoffDay) {
                    dayIterator.remove()
                    changed = true
                }
            }
            if (entry.value.isEmpty()) {
                pkgIterator.remove()
                changed = true
            }
        }

        return changed
    }

    private fun findLatestUsedTs(dayMap: Map<Long, DailyAppUsage>): Long {
        var latest = 0L
        for (u in dayMap.values) {
            if (u.lastUsedMs > latest) latest = u.lastUsedMs
        }
        return latest
    }

    /**
     * 计算最近 N 天带时间衰减的得分，并应用位置稳定规则：
     * - 距离上次调序不足 rankCooldownHours（默认 6 小时）时，保持原顺序不动；
     * - 达到冷却后，候选应用需满足：有效使用次数 >= minValidCountToReplace（默认 3 次），
     *   且分数超过原位置应用 replaceMarginPercent%（默认 30%）才允许换位。
     */
    private fun updateStableOrderIfNeededLocked(
        settings: HomeFolderSmartExposeSettings,
        now: Long,
    ): Boolean {
        val rankCooldownMs = settings.rankCooldownHours * 60L * 60L * 1000L
        if (stableOrder.isNotEmpty() && lastRankUpdateTs > 0L && (now - lastRankUpdateTs) < rankCooldownMs) {
            return false
        }

        val todayIdx = now / ONE_DAY_MS
        val scoreMap = HashMap<String, RankedAppScore>()

        for ((pkg, dayMap) in dailyStats) {
            if (pkg in IGNORED_PACKAGES) continue
            var weightedCount = 0.0
            var weightedMinutes = 0.0
            var totalCount = 0
            for ((dayIdx, usage) in dayMap) {
                val ageDays = (todayIdx - dayIdx).coerceAtLeast(0L)
                if (ageDays >= settings.windowDays) continue
                // 每日 0.85 衰减：今天 1.0，7 天前 ~0.32，13 天前 ~0.12
                val weight = 0.85.pow(ageDays.toDouble())
                weightedCount += usage.validCount * weight
                val cappedMinutes = min(usage.validDurationMs / 60_000.0, 120.0)
                weightedMinutes += cappedMinutes * weight
                totalCount += usage.validCount
            }
            if (totalCount > 0) {
                val score = weightedCount * 10.0 + weightedMinutes * 0.5
                scoreMap[pkg] = RankedAppScore(pkg, score, totalCount)
            }
        }

        if (scoreMap.isEmpty()) return false

        // 首次冷启动（尚无稳定列表）：直接按分数降序建立基线
        if (stableOrder.isEmpty()) {
            stableOrder = scoreMap.values
                .sortedByDescending { it.score }
                .map { it.packageName }
                .toMutableList()
            lastRankUpdateTs = now
            return true
        }

        // 已有稳定列表：执行温和冒泡替换（候选需满足 >= minValidCount 且分数 > 原位置 * (1 + margin%)）
        val marginFactor = 1.0 + settings.replaceMarginPercent / 100.0
        val nextOrder = stableOrder.filter { it in scoreMap }.toMutableList()
        val existingSet = nextOrder.toHashSet()

        // 新晋达标应用追加到末尾参与竞争
        val newcomers = scoreMap.values
            .filter { it.packageName !in existingSet && it.totalValidCount >= settings.minValidCountToReplace }
            .sortedByDescending { it.score }
            .map { it.packageName }
        nextOrder.addAll(newcomers)

        // 自前向后做稳定的超越判定：只有明显超越前一位才前移
        var swapped = true
        var passes = 0
        while (swapped && passes < nextOrder.size) {
            swapped = false
            passes++
            for (i in 1 until nextOrder.size) {
                val prevPkg = nextOrder[i - 1]
                val currPkg = nextOrder[i]
                val prevScore = scoreMap[prevPkg]?.score ?: 0.0
                val curr = scoreMap[currPkg] ?: continue
                if (curr.totalValidCount >= settings.minValidCountToReplace &&
                    curr.score > prevScore * marginFactor
                ) {
                    nextOrder[i - 1] = currPkg
                    nextOrder[i] = prevPkg
                    swapped = true
                }
            }
        }

        val changed = nextOrder != stableOrder
        stableOrder = nextOrder
        lastRankUpdateTs = now
        return changed
    }

    /**
     * 合成最终输出给桌面的排序列表：
     * 1. 手动置顶应用（按用户设定顺序绝对排在最前）；
     * 2. 稳定常用排序列表（剔除置顶与排除项）；
     * 3. 无数据应用不输出，桌面自动沿用文件夹内手动顺序。
     */
    private fun buildFinalOutputListLocked(settings: HomeFolderSmartExposeSettings): List<String> {
        val result = ArrayList<String>(settings.pinnedPackages.size + stableOrder.size)
        val seen = HashSet<String>()
        val excluded = settings.excludedPackages.toSet()

        for (pkg in settings.pinnedPackages) {
            if (pkg.isNotEmpty() && pkg !in excluded && seen.add(pkg)) {
                result.add(pkg)
            }
        }
        for (pkg in stableOrder) {
            if (pkg.isNotEmpty() && pkg !in excluded && seen.add(pkg)) {
                result.add(pkg)
            }
        }
        return result
    }

    private fun encodeAppPredictJson(packages: List<String>): String {
        val root = JSONObject()
        val array = JSONArray()
        for (pkg in packages) {
            val item = JSONObject()
            item.put("package_name", pkg)
            item.put("is_xspace", false)
            array.put(item)
        }
        root.put("app_list", array)
        return root.toString()
    }

    private fun persistStateLocked(context: Context) {
        val root = JSONObject()
        for ((pkg, dayMap) in dailyStats) {
            val daysObj = JSONObject()
            for ((dayIdx, usage) in dayMap) {
                val entry = JSONObject()
                entry.put("c", usage.validCount)
                entry.put("d", usage.validDurationMs)
                entry.put("l", usage.lastUsedMs)
                daysObj.put(dayIdx.toString(), entry)
            }
            root.put(pkg, daysObj)
        }
        val prefs = context.getSharedPreferences(SMART_EXPOSE_STATS_PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_STATS_JSON, root.toString())
            .putLong(KEY_LAST_EVENT_TS, lastEventTs)
            .putString(KEY_STABLE_ORDER, stableOrder.joinToString(","))
            .putLong(KEY_LAST_RANK_UPDATE_TS, lastRankUpdateTs)
            .apply()
    }
}
