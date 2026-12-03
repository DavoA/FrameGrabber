package com.dave.framegrabber.tgclient

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * «История» of posts sent from the app (queue and single posts): photos kept, caption, the video —
 * so a post or a whole earlier queue can be sent again. The last [KEEP] posts are kept.
 */
object PostHistory {
    const val KEEP = 50

    class Entry(
        val id: String,
        val batch: String,           // posts of one queue share it; a single post has its own
        val time: Long,
        val title: String,
        val caption: String,
        val photos: List<String>,
        val video: String?,
        val videoName: String,
        val ok: Boolean,
        val error: String?,
    )

    fun dir(ctx: Context) = File(ctx.filesDir, "posthistory").apply { mkdirs() }
    private fun file(ctx: Context) = File(dir(ctx), "history.json")

    @Synchronized
    fun list(ctx: Context): List<Entry> = runCatching {
        val a = JSONArray(file(ctx).readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val ph = o.getJSONArray("photos")
            Entry(o.getString("id"), o.optString("batch"), o.optLong("time"), o.optString("title"), o.optString("caption"),
                (0 until ph.length()).map { ph.getString(it) }, o.optString("video").ifEmpty { null }, o.optString("vname"),
                o.optBoolean("ok"), o.optString("error").ifEmpty { null })
        }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun save(ctx: Context, l: List<Entry>) {
        val a = JSONArray()
        l.forEach { e ->
            a.put(JSONObject().put("id", e.id).put("batch", e.batch).put("time", e.time).put("title", e.title)
                .put("caption", e.caption).put("photos", JSONArray(e.photos)).put("video", e.video ?: "")
                .put("vname", e.videoName).put("ok", e.ok).put("error", e.error ?: ""))
        }
        val f = file(ctx); val tmp = File(f.path + ".tmp")
        tmp.writeText(a.toString()); tmp.renameTo(f)
    }

    /** A post just went (or didn't): its photos are copied here. The newest first; old ones go. */
    @Synchronized
    fun record(ctx: Context, batch: String?, title: String, caption: String, photos: List<File>, video: String?,
               videoName: String, ok: Boolean, error: String?) {
        runCatching {
            val id = System.currentTimeMillis().toString(36) + "_" + (0..9999).random()
            val d = File(dir(ctx), id).apply { mkdirs() }
            val copies = photos.filter { it.exists() }.mapIndexed { i, f ->
                File(d, "p$i." + f.extension.ifEmpty { "jpg" }).also { f.copyTo(it, overwrite = true) }.path
            }
            val t = title.ifBlank { caption.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { videoName } }
            val l = mutableListOf(Entry(id, batch ?: id, System.currentTimeMillis(), t, caption, copies, video, videoName, ok, error))
            l += list(ctx)
            l.drop(KEEP).forEach { File(dir(ctx), it.id).deleteRecursively() }
            save(ctx, l.take(KEEP))
        }
    }

    @Synchronized
    fun remove(ctx: Context, ids: Set<String>) {
        val l = list(ctx)
        l.filter { it.id in ids }.forEach { File(dir(ctx), it.id).deleteRecursively() }
        save(ctx, l.filterNot { it.id in ids })
    }

    @Synchronized
    fun clear(ctx: Context) { dir(ctx).deleteRecursively() }
}
