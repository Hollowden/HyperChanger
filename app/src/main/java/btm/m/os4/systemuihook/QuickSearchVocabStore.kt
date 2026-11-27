// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import org.json.JSONArray
import org.json.JSONObject

internal data class VocabEntry(
    val word: String,
    val ukPhone: String = "",
    val usPhone: String = "",
    val examTags: List<String> = emptyList(),
    val primaryTranslation: String = "",
    val meanings: List<String> = emptyList(),
    val specialFields: List<String> = emptyList(),
    val phrases: List<String> = emptyList(),
    val examples: List<String> = emptyList(),
    val lookupCount: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val lastLookupAt: Long = System.currentTimeMillis(),
    val repetitions: Int = 0,
    val intervalDays: Double = 0.0,
    val easeFactor: Double = 2.5,
    val nextReviewAt: Long = 0L,
) {
    val normalizedKey: String get() = word.trim().lowercase(Locale.ROOT)
    val isMastered: Boolean get() = repetitions >= 3 && intervalDays >= 7.0
    fun isDue(nowMs: Long = System.currentTimeMillis()): Boolean = nextReviewAt <= nowMs

    fun toJson(): JSONObject = JSONObject().apply {
        put("word", word)
        put("ukPhone", ukPhone)
        put("usPhone", usPhone)
        put("examTags", JSONArray(examTags))
        put("primaryTranslation", primaryTranslation)
        put("meanings", JSONArray(meanings))
        put("specialFields", JSONArray(specialFields))
        put("phrases", JSONArray(phrases))
        put("examples", JSONArray(examples))
        put("lookupCount", lookupCount)
        put("createdAt", createdAt)
        put("lastLookupAt", lastLookupAt)
        put("repetitions", repetitions)
        put("intervalDays", intervalDays)
        put("easeFactor", easeFactor)
        put("nextReviewAt", nextReviewAt)
    }

    companion object {
        private fun JSONObject.stringList(key: String): List<String> {
            val arr = optJSONArray(key) ?: return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }

        fun fromJson(o: JSONObject): VocabEntry? {
            val w = o.optString("word").trim()
            if (w.isEmpty()) return null
            val now = System.currentTimeMillis()
            return VocabEntry(
                word = w,
                ukPhone = o.optString("ukPhone"),
                usPhone = o.optString("usPhone"),
                examTags = o.stringList("examTags"),
                primaryTranslation = o.optString("primaryTranslation"),
                meanings = o.stringList("meanings"),
                specialFields = o.stringList("specialFields"),
                phrases = o.stringList("phrases"),
                examples = o.stringList("examples"),
                lookupCount = o.optInt("lookupCount", 1).coerceAtLeast(1),
                createdAt = o.optLong("createdAt", now),
                lastLookupAt = o.optLong("lastLookupAt", now),
                repetitions = o.optInt("repetitions", 0).coerceAtLeast(0),
                intervalDays = o.optDouble("intervalDays", 0.0).coerceAtLeast(0.0),
                easeFactor = o.optDouble("easeFactor", 2.5).coerceIn(1.3, 3.0),
                nextReviewAt = o.optLong("nextReviewAt", 0L),
            )
        }
    }
}

internal enum class VocabReviewQuality {
    FORGOT,
    HARD,
    GOOD,
    EASY,
}

/**
 * 轻量级本地生词本存储（JSON 原子写盘，零常驻后台线程/零功耗），
 * 内置 SM-2 艾宾浩斯间隔重复算法。
 */
internal object QuickSearchVocabStore {
    private const val FILE_NAME = "quick_search_vocab_v1.json"
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private val lock = Any()

    private fun storeFile(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    fun loadAll(context: Context): List<VocabEntry> = synchronized(lock) {
        val file = storeFile(context)
        if (!file.exists()) return emptyList()
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(VocabEntry::fromJson)?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(context: Context, entries: List<VocabEntry>) {
        val arr = JSONArray()
        entries.forEach { arr.put(it.toJson()) }
        val file = storeFile(context)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun contains(context: Context, word: String): Boolean {
        val key = word.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return false
        return loadAll(context).any { it.normalizedKey == key }
    }

    fun upsert(context: Context, incoming: VocabEntry): List<VocabEntry> = synchronized(lock) {
        val now = System.currentTimeMillis()
        val list = loadAll(context).toMutableList()
        val key = incoming.normalizedKey
        val idx = list.indexOfFirst { it.normalizedKey == key }
        if (idx >= 0) {
            val old = list[idx]
            list[idx] = old.copy(
                word = incoming.word.ifBlank { old.word },
                ukPhone = incoming.ukPhone.ifBlank { old.ukPhone },
                usPhone = incoming.usPhone.ifBlank { old.usPhone },
                examTags = incoming.examTags.ifEmpty { old.examTags },
                primaryTranslation = incoming.primaryTranslation.ifBlank { old.primaryTranslation },
                meanings = incoming.meanings.ifEmpty { old.meanings },
                specialFields = incoming.specialFields.ifEmpty { old.specialFields },
                phrases = incoming.phrases.ifEmpty { old.phrases },
                examples = incoming.examples.ifEmpty { old.examples },
                lookupCount = old.lookupCount + 1,
                lastLookupAt = now,
            )
        } else {
            list.add(
                0,
                incoming.copy(
                    createdAt = now,
                    lastLookupAt = now,
                    nextReviewAt = now,
                ),
            )
        }
        // 最近查过的词排在前列
        val sorted = list.sortedByDescending { it.lastLookupAt }
        saveLocked(context, sorted)
        sorted
    }

    fun remove(context: Context, word: String): List<VocabEntry> = synchronized(lock) {
        val key = word.trim().lowercase(Locale.ROOT)
        val list = loadAll(context).filterNot { it.normalizedKey == key }
        saveLocked(context, list)
        list
    }

    fun review(context: Context, word: String, quality: VocabReviewQuality): List<VocabEntry> = synchronized(lock) {
        val now = System.currentTimeMillis()
        val key = word.trim().lowercase(Locale.ROOT)
        val list = loadAll(context).toMutableList()
        val idx = list.indexOfFirst { it.normalizedKey == key }
        if (idx < 0) return list
        val cur = list[idx]
        val updated = when (quality) {
            VocabReviewQuality.FORGOT -> cur.copy(
                repetitions = 0,
                intervalDays = 0.0,
                easeFactor = max(1.3, cur.easeFactor - 0.2),
                nextReviewAt = now + 5L * 60L * 1000L, // 5 分钟后重背
            )
            VocabReviewQuality.HARD -> {
                val nextDays = if (cur.intervalDays < 1.0) 0.5 else max(1.0, cur.intervalDays * 1.2)
                cur.copy(
                    repetitions = max(1, cur.repetitions),
                    intervalDays = nextDays,
                    easeFactor = max(1.3, cur.easeFactor - 0.12),
                    nextReviewAt = now + (nextDays * DAY_MS).toLong(),
                )
            }
            VocabReviewQuality.GOOD -> {
                val nextRep = cur.repetitions + 1
                val nextDays = when (nextRep) {
                    1 -> 1.0
                    2 -> 3.0
                    else -> max(4.0, cur.intervalDays * cur.easeFactor)
                }
                cur.copy(
                    repetitions = nextRep,
                    intervalDays = nextDays,
                    nextReviewAt = now + (nextDays * DAY_MS).toLong(),
                )
            }
            VocabReviewQuality.EASY -> {
                val nextRep = max(2, cur.repetitions + 1)
                val nextDays = when (cur.repetitions) {
                    0 -> 4.0
                    1 -> 10.0
                    else -> max(10.0, cur.intervalDays * cur.easeFactor * 1.3)
                }
                cur.copy(
                    repetitions = nextRep,
                    intervalDays = nextDays,
                    easeFactor = min(3.0, cur.easeFactor + 0.15),
                    nextReviewAt = now + (nextDays * DAY_MS).toLong(),
                )
            }
        }
        list[idx] = updated
        saveLocked(context, list)
        list
    }

    fun formatIntervalHint(entry: VocabEntry, quality: VocabReviewQuality): String = when (quality) {
        VocabReviewQuality.FORGOT -> "5分钟"
        VocabReviewQuality.HARD -> {
            val d = if (entry.intervalDays < 1.0) 0.5 else max(1.0, entry.intervalDays * 1.2)
            if (d < 1.0) "12小时" else "${d.toInt()}天"
        }
        VocabReviewQuality.GOOD -> {
            val d = when (entry.repetitions + 1) {
                1 -> 1.0
                2 -> 3.0
                else -> max(4.0, entry.intervalDays * entry.easeFactor)
            }
            "${d.toInt()}天"
        }
        VocabReviewQuality.EASY -> {
            val d = when (entry.repetitions) {
                0 -> 4.0
                1 -> 10.0
                else -> max(10.0, entry.intervalDays * entry.easeFactor * 1.3)
            }
            "${d.toInt()}天"
        }
    }

    fun exportWordList(entries: List<VocabEntry>): String = buildString {
        entries.forEach { e ->
            append(e.word)
            val trans = e.meanings.firstOrNull() ?: e.primaryTranslation
            if (trans.isNotBlank()) {
                append("\t").append(trans.replace("\n", " "))
            }
            append("\n")
        }
    }
}
