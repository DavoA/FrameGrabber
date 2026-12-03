package com.dave.framegrabber.tgclient

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.net.TrafficStats
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.dave.framegrabber.R
import com.dave.framegrabber.ui.tc
import com.dave.framegrabber.ui.toast
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * A GIF made in the app → the channel, as a Telegram «GIF» (animation), through the account.
 * Shows speed and, at the end, how much really went over the network (to check the mobile traffic).
 */
object GifSend {
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    fun start(a: Activity, uri: Uri, name: String, lengthUs: Long) {
        if (Tg.state != Tg.State.READY) { a.toast("Сначала войди в Telegram во вкладке «Канал»"); Tg.start(a); return }
        val d = a.resources.displayMetrics.density
        val edit = EditText(a).apply {
            hint = "Подпись (можно пусто)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(a.tc(R.color.text)); setHintTextColor(a.tc(R.color.textDim)); maxLines = 5
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding((22 * d).toInt(), (8 * d).toInt(), (22 * d).toInt(), 0)
            addView(edit)
        }
        AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle("GIF в канал")
            .setMessage(name)
            .setView(box)
            .setPositiveButton("Отправить") { _, _ -> send(a, uri, name, lengthUs, edit.text.toString().trim()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun send(a: Activity, uri: Uri, name: String, lengthUs: Long, caption: String) {
        val d = a.resources.displayMetrics.density
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; isIndeterminate = true
            progressTintList = android.content.res.ColorStateList.valueOf(a.tc(R.color.accent))
        }
        val txt = TextView(a).apply { textSize = 13f; setTextColor(a.tc(R.color.textDim)); setPadding(0, (8 * d).toInt(), 0, 0); text = "Готовлю…" }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding((22 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), 0)
            addView(bar); addView(txt)
        }
        val dlg = AlertDialog.Builder(a, R.style.DialogTheme)
            .setTitle("Отправляю GIF")
            .setView(box)
            .setPositiveButton("Скрыть", null)   // Telegram goes on sending by itself
            .setCancelable(false)
            .show()
        val app = a.applicationContext
        fun show(s: String, f: Float = -1f) = ui.post {
            txt.text = s
            if (f >= 0) { bar.isIndeterminate = false; bar.progress = (f * 1000).toInt() }
        }
        io.execute {
            val tmp = File(app.getExternalFilesDir(null) ?: app.filesDir, "upload-gif").apply { mkdirs() }
            val file = File(tmp, "gif-${System.currentTimeMillis()}.gif")
            val result = runCatching {
                // a copy of its own: Telegram reads a real file, and a fresh name every time
                app.contentResolver.openInputStream(uri)?.use { i -> file.outputStream().use { i.copyTo(it, 1 shl 16) } }
                    ?: throw IllegalStateException("GIF не открывается")
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, o)
                val channel = com.dave.framegrabber.telegram.TgStore(app).chatUsername.removePrefix("@").ifBlank { TgKeys(app).feedChannel }
                if (channel.isBlank()) throw IllegalStateException("Не знаю @имя канала")
                show("Ищу канал…")
                val chat = Tg.call(TdApi.SearchPublicChat(channel), 90) as? TdApi.Chat ?: throw IllegalStateException("Канал @$channel не найден")

                val total = file.length().coerceAtLeast(1)
                var fileId = 0
                var uploaded = 0L
                val sentOk = ConcurrentHashMap<Long, Long>()
                val failed = ConcurrentHashMap<Long, String>()
                val listener: (TdApi.Object) -> Unit = { u ->
                    when (u) {
                        is TdApi.UpdateFile -> if (u.file.id == fileId) uploaded = u.file.remote.uploadedSize
                        is TdApi.UpdateMessageSendSucceeded -> if (u.message.chatId == chat.id) sentOk[u.oldMessageId] = u.message.id
                        is TdApi.UpdateMessageSendFailed -> if (u.message.chatId == chat.id) failed[u.oldMessageId] = Tg.errorOf(u.error) ?: u.error.message
                    }
                }
                Tg.rawListeners += listener
                val uid = Process.myUid()
                val tx0 = TrafficStats.getUidTxBytes(uid)
                try {
                    val content = TdApi.InputMessageAnimation(
                        TdApi.InputAnimation(TdApi.InputFileLocal(file.path), null, IntArray(0),
                            (lengthUs / 1_000_000).toInt().coerceAtLeast(1), o.outWidth.coerceAtLeast(0), o.outHeight.coerceAtLeast(0)),
                        TdApi.FormattedText(caption, emptyArray()), false, false)
                    val m = Tg.call(TdApi.SendMessage(chat.id, null, null, null, null, content), 120) as? TdApi.Message
                        ?: throw IllegalStateException("Telegram не принял GIF")
                    (m.content as? TdApi.MessageAnimation)?.animation?.animation?.id?.let { fileId = it }
                    var lastTx = tx0; var lastT = System.currentTimeMillis()
                    var idleSince = System.currentTimeMillis()
                    while (true) {
                        sentOk[m.id]?.let { return@runCatching (TrafficStats.getUidTxBytes(uid) - tx0) }
                        failed[m.id]?.let { throw IllegalStateException(it) }
                        Thread.sleep(1000)
                        val now = System.currentTimeMillis()
                        val tx = TrafficStats.getUidTxBytes(uid)
                        val speed = if (tx >= 0 && lastTx >= 0) (tx - lastTx) * 1000 / (now - lastT).coerceAtLeast(1) else -1
                        if (speed > 16 * 1024) idleSince = now
                        lastTx = tx; lastT = now
                        val done = if (tx0 >= 0 && tx >= 0) maxOf(uploaded, minOf(tx - tx0, total)) else uploaded
                        show("${mb(done)} из ${mb(total)}" + (if (speed >= 0) " · ↑ ${TgPublish.speedText(speed)}" else "") +
                            (if (!Net.online) "\nНет интернета — жду" else ""), done.toFloat() / total)
                        if (Net.online && now - idleSince > 5 * 60_000) {
                            Tg.call(TdApi.DeleteMessages(chat.id, longArrayOf(m.id), true))
                            throw IllegalStateException("GIF не отправлялся 5 минут — отменил, попробуй ещё раз")
                        }
                    }
                    0L
                } finally { Tg.rawListeners -= listener }
            }
            file.delete()
            ui.post {
                if (dlg.isShowing) dlg.dismiss()
                result.onSuccess { net ->
                    val msg = "GIF в канале ✓" + if (net > 0) "\nУшло по сети: ${mb(net)}" else ""
                    if (!a.isFinishing && !a.isDestroyed) AlertDialog.Builder(a, R.style.DialogTheme).setMessage(msg)
                        .setPositiveButton("OK", null).show()
                    else app.toast(msg)
                }.onFailure { e -> app.toast("GIF не отправлен: ${e.message}") }
            }
        }
    }

    private fun mb(b: Long) = String.format(java.util.Locale.US, "%.1f МБ", b / 1048576.0)
}
