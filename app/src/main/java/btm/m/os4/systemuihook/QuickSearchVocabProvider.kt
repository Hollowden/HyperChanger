// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import org.json.JSONObject

internal const val VOCAB_PROVIDER_AUTHORITY = BuildConfig.APPLICATION_ID + ".vocab"

/**
 * 供系统「搜索」(com.android.quicksearchbox) 与本应用跨进程同步生词本的轻量 ContentProvider。
 * 仅允许本应用与 com.android.quicksearchbox 调用，零后台常驻开销。
 */
class QuickSearchVocabProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun isAllowedCaller(): Boolean {
        val ctx = context ?: return false
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID || uid == Process.ROOT_UID) return true
        val pkgs = ctx.packageManager.getPackagesForUid(uid) ?: return false
        return pkgs.any { it == "com.android.quicksearchbox" || it == ctx.packageName }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val out = Bundle()
        val ctx = context ?: return out
        if (!isAllowedCaller()) {
            out.putBoolean("ok", false)
            return out
        }
        when (method) {
            "upsert" -> {
                val raw = extras?.getString("entry_json") ?: arg
                val entry = raw?.let { runCatching { VocabEntry.fromJson(JSONObject(it)) }.getOrNull() }
                if (entry != null) {
                    val all = QuickSearchVocabStore.upsert(ctx, entry)
                    out.putBoolean("ok", true)
                    out.putBoolean("saved", true)
                    out.putInt("total", all.size)
                } else {
                    out.putBoolean("ok", false)
                }
            }
            "remove" -> {
                val word = arg ?: extras?.getString("word")
                if (!word.isNullOrBlank()) {
                    val all = QuickSearchVocabStore.remove(ctx, word)
                    out.putBoolean("ok", true)
                    out.putBoolean("saved", false)
                    out.putInt("total", all.size)
                }
            }
            "contains" -> {
                val word = arg ?: extras?.getString("word")
                out.putBoolean("ok", true)
                out.putBoolean("saved", !word.isNullOrBlank() && QuickSearchVocabStore.contains(ctx, word))
            }
            "stats" -> {
                val all = QuickSearchVocabStore.loadAll(ctx)
                val now = System.currentTimeMillis()
                out.putBoolean("ok", true)
                out.putInt("total", all.size)
                out.putInt("due", all.count { it.isDue(now) })
                out.putInt("mastered", all.count { it.isMastered })
            }
        }
        return out
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
