package com.medatlas.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Resume position, completed mark, bookmark/note — সব ফোনেই save থাকে। */
object VideoStore {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("medatlas_video", Context.MODE_PRIVATE)

    fun savePosition(ctx: Context, id: String, posMs: Long, durMs: Long) {
        if (durMs <= 0) return
        val e = prefs(ctx).edit()
        if (posMs >= durMs * 95 / 100) {
            e.putBoolean("done_$id", true).remove("pos_$id")
        } else if (posMs > 10_000) {
            e.putLong("pos_$id", posMs)
        }
        e.apply()
    }

    fun resumePosition(ctx: Context, id: String): Long =
        if (isCompleted(ctx, id)) 0L else prefs(ctx).getLong("pos_$id", 0L)

    fun markCompleted(ctx: Context, id: String) {
        prefs(ctx).edit().putBoolean("done_$id", true).remove("pos_$id").apply()
    }

    fun isCompleted(ctx: Context, id: String): Boolean =
        prefs(ctx).getBoolean("done_$id", false)

    data class Bookmark(val posMs: Long, val note: String)

    fun bookmarks(ctx: Context, id: String): List<Bookmark> {
        val raw = prefs(ctx).getString("bm_$id", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Bookmark(o.getLong("p"), o.optString("n"))
            }.sortedBy { it.posMs }
        } catch (_: Exception) { emptyList() }
    }

    fun addBookmark(ctx: Context, id: String, posMs: Long, note: String) {
        val list = bookmarks(ctx, id).toMutableList()
        list.add(Bookmark(posMs, note))
        saveBookmarks(ctx, id, list)
    }

    fun removeBookmark(ctx: Context, id: String, posMs: Long) {
        saveBookmarks(ctx, id, bookmarks(ctx, id).filter { it.posMs != posMs })
    }

    private fun saveBookmarks(ctx: Context, id: String, list: List<Bookmark>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("p", it.posMs).put("n", it.note)) }
        prefs(ctx).edit().putString("bm_$id", arr.toString()).apply()
    }
}
