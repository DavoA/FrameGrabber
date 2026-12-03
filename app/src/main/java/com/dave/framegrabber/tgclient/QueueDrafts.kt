package com.dave.framegrabber.tgclient

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * «Черновики очереди»: composed queues saved under a name, as many as wanted; one button moves a
 * draft into the working queue ([PostQueue]). Photos are copied into the draft's own folder.
 */
object QueueDrafts {

    class Draft(val id: String, var name: String, val created: Long, val items: MutableList<PostQueue.Item>)

    private fun root(ctx: Context) = File(ctx.filesDir, "postqueue/drafts").apply { mkdirs() }

    @Synchronized
    fun list(ctx: Context): List<Draft> = root(ctx).listFiles()?.mapNotNull { d ->
        runCatching {
            val o = JSONObject(File(d, "draft.json").readText())
            val a = o.getJSONArray("items")
            Draft(d.name, o.optString("name"), o.optLong("created"), (0 until a.length()).map { i ->
                val x = a.getJSONObject(i); val ph = x.getJSONArray("photos")
                PostQueue.Item(x.getString("id"), x.optString("title"), x.optString("vname"),
                    (0 until ph.length()).map { ph.getString(it) }, x.optString("caption"),
                    x.optString("video").ifEmpty { null }, fresh = x.optBoolean("fresh"))
            }.toMutableList())
        }.getOrNull()
    }?.sortedByDescending { it.created } ?: emptyList()

    @Synchronized
    private fun write(ctx: Context, d: Draft) {
        val a = JSONArray()
        d.items.forEach { it ->
            a.put(JSONObject().put("id", it.id).put("title", it.title).put("vname", it.videoName)
                .put("photos", JSONArray(it.photos)).put("caption", it.caption).put("video", it.video ?: "").put("fresh", it.fresh))
        }
        File(File(root(ctx), d.id).apply { mkdirs() }, "draft.json")
            .writeText(JSONObject().put("name", d.name).put("created", d.created).put("items", a).toString())
    }

    /** A new draft: the posts' photos copied in. */
    @Synchronized
    fun save(ctx: Context, name: String, items: List<PostQueue.Item>): Draft {
        val id = "d" + System.currentTimeMillis().toString(36)
        val dir = File(root(ctx), id).apply { mkdirs() }
        val copied = items.mapIndexed { k, it ->
            val pd = File(dir, "p$k").apply { mkdirs() }
            val ph = it.photos.mapIndexed { i, path ->
                File(pd, "photo$i." + File(path).extension.ifEmpty { "jpg" }).also { f -> runCatching { File(path).copyTo(f, overwrite = true) } }.path
            }
            PostQueue.Item(it.id, it.title, it.videoName, ph, it.caption, it.video, fresh = it.fresh)
        }
        val d = Draft(id, name, System.currentTimeMillis(), copied.toMutableList())
        write(ctx, d)
        return d
    }

    fun update(ctx: Context, d: Draft) = write(ctx, d)

    @Synchronized
    fun delete(ctx: Context, id: String) { File(root(ctx), id).deleteRecursively() }

    /** Into the working queue (now), then the draft is gone. */
    fun launch(ctx: Context, d: Draft) {
        if (d.items.isEmpty()) { delete(ctx, d.id); return }
        val stamp = System.currentTimeMillis().toString(36)
        PostQueue.add(ctx, d.items.mapIndexed { k, it ->
            PostQueue.Item("${stamp}_$k", it.title, it.videoName, it.photos, it.caption, it.video, fresh = it.fresh)
        }, start = true)
        delete(ctx, d.id)
    }
}
