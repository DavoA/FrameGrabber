package com.dave.framegrabber.ui.telegram

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.dave.framegrabber.R
import com.dave.framegrabber.core.FrameRender
import com.dave.framegrabber.data.AppTheme
import com.dave.framegrabber.data.Projects
import com.dave.framegrabber.split.SplitPlan
import com.dave.framegrabber.telegram.PostCaption
import com.dave.framegrabber.telegram.PostLog
import com.dave.framegrabber.tgclient.PostQueue
import com.dave.framegrabber.tgclient.Tg
import com.dave.framegrabber.tgclient.TgPublish
import com.dave.framegrabber.ui.tc
import com.dave.framegrabber.ui.toast
import com.dave.framegrabber.ui.widget.SynthwaveView
import java.io.File
import java.util.concurrent.Executors

/**
 * «Очередь постов»: pick videos that have frames (in the order they should go out), compose a post
 * for each one ([PostActivity] in queue mode, one after another), then they are uploaded to the
 * channel by themselves, one after another ([PostQueue]). Also shows how the queue is doing.
 */
class QueueActivity : Activity() {

    private class Video(val s: Projects.Summary, val size: Long, val reachable: Boolean, var cover: Bitmap? = null)

    private val d get() = resources.displayMetrics.density
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: LinearLayout
    private lateinit var historyBox: LinearLayout
    private lateinit var draftsBox: LinearLayout
    private val openDrafts = HashSet<String>()
    private var historyOpen = false
    private lateinit var listBox: LinearLayout
    private lateinit var btnNext: Button
    private lateinit var bottom: View

    private val videos = mutableListOf<Video>()
    /** Picked videos in the order of tapping = order of upload. */
    private val picked = mutableListOf<Video>()
    /** Composing: which picked video is on the post page now, and what was composed so far. */
    private var step = -1

    private val onQueue: () -> Unit = { ui.removeCallbacks(redrawStatus); ui.postDelayed(redrawStatus, 300) }
    /** What the status card shows; when only the progress changed, the card isn't rebuilt (taps don't get lost). */
    private var statusKey = ""
    private var liveSub: TextView? = null
    private var liveBar: ProgressBar? = null
    private fun statusKeyNow() = PostQueue.items(this).joinToString { "${it.id}${it.state}${it.fresh}" } + PostQueue.held(this) + TgPublish.running
    private val redrawStatus = Runnable {
        if (isDestroyed) return@Runnable
        if (statusKeyNow() == statusKey && liveSub != null) {
            liveSub?.text = TgPublish.stage
            liveBar?.progress = (TgPublish.fraction * 1000).toInt()
            return@Runnable
        }
        buildStatus(); if (!TgPublish.running) buildHistory()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        val root = FrameLayout(this).apply { setBackgroundColor(tc(R.color.bg)) }
        val bg = SynthwaveView(this).apply { visibility = View.GONE }
        root.addView(bg, FrameLayout.LayoutParams(-1, -1))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        AppTheme.apply(this, bg, AppTheme.get(this), animate = false)
        if (Build.VERSION.SDK_INT >= 30) content.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (4 * d).toInt()) }
        bar.addView(ImageButton(this, null, 0, R.style.IconBtn).apply {
            setImageResource(R.drawable.ic_arrow_back); contentDescription = "Назад"
            layoutParams = LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt())
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "Очередь постов"; textSize = 19f; setTextColor(tc(R.color.text)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding((12 * d).toInt(), 0, 0, 0)
        })
        content.addView(bar)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((14 * d).toInt(), 0, (14 * d).toInt(), (20 * d).toInt()) }
        status = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(status)
        draftsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(draftsBox)
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(historyBox)
        body.addView(TextView(this).apply {
            text = "Выбери видео в том порядке, в котором их заливать. Потом для каждого откроется страница поста: кадры, студия, модели, теги. Посты уйдут в канал сразу, один за другим; большие видео разрежутся на части."
            textSize = 13f; setTextColor(tc(R.color.textDim)); setLineSpacing(0f, 1.1f)
            setPadding((4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt(), (8 * d).toInt())
        })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listBox)
        content.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottomBar = LinearLayout(this).apply { setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (12 * d).toInt()) }
        btnNext = Button(this, null, 0, R.style.BtnPrimary).apply {
            gravity = Gravity.CENTER
            setOnClickListener { startComposing() }
        }
        bottomBar.addView(btnNext, LinearLayout.LayoutParams(-1, -2))
        bottom = bottomBar
        content.addView(bottomBar)

        Tg.start(this)
        PostQueue.listeners += onQueue
        TgPublish.listeners += onQueue
        buildStatus()
        buildDrafts()
        buildHistory()
        updateNext()
        load()
    }

    override fun onDestroy() {
        PostQueue.listeners -= onQueue
        TgPublish.listeners -= onQueue
        io.shutdownNow()
        super.onDestroy()
    }

    // ================================================================ the queue now

    private fun buildStatus() {
        status.removeAllViews()
        statusKey = statusKeyNow(); liveSub = null; liveBar = null
        val items = PostQueue.items(this)
        if (items.isEmpty()) return
        val card = LinearLayout(this, null, 0, R.style.Card)
        val active = PostQueue.active(this)
        val held = PostQueue.held(this)
        val failed = items.count { it.state == PostQueue.State.FAILED }
        val done = items.count { it.state == PostQueue.State.DONE }
        val waitingN = items.count { it.state == PostQueue.State.WAITING }
        val sending = items.any { it.state == PostQueue.State.SENDING }
        card.addView(TextView(this, null, 0, R.style.CardTitle).apply {
            text = when {
                held && waitingN > 0 && !sending -> if (done + failed == 0) "Сохранена, ждёт запуска: $waitingN" else "На паузе: ждут $waitingN"
                held && sending -> "Пауза после текущего поста"
                active -> "Заливается: ${done + failed} из ${items.size} готово"
                failed > 0 -> "Готово: ушло $done из ${items.size}"
                else -> "Готово: все ${items.size} в канале ✓"
            }
        })
        items.forEachIndexed { i, it ->
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt()) }
            val (icon, color) = when (it.state) {
                PostQueue.State.WAITING -> (if (held) "⏸" else "⏳") to R.color.textDim
                PostQueue.State.SENDING -> "⬆" to R.color.accent
                PostQueue.State.DONE -> "✓" to R.color.accent
                PostQueue.State.FAILED -> "✕" to R.color.danger
            }
            row.addView(TextView(this).apply { text = icon; textSize = 16f; setTextColor(tc(color)); gravity = Gravity.CENTER },
                LinearLayout.LayoutParams((30 * d).toInt(), -2))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = "${i + 1}. " + it.title.ifBlank { it.videoName }; textSize = 14f; setTextColor(tc(R.color.text)); maxLines = 2
            })
            val sub = when (it.state) {
                PostQueue.State.WAITING -> if (held) "ждёт запуска" else "ждёт очереди"
                PostQueue.State.SENDING -> if (TgPublish.running) TgPublish.stage else "начинаю…"
                PostQueue.State.DONE -> it.result ?: "в канале"
                PostQueue.State.FAILED -> "не ушёл: " + (it.error ?: "ошибка")
            }
            col.addView(TextView(this).apply {
                text = sub; textSize = 12f; setTextColor(tc(if (it.state == PostQueue.State.FAILED) R.color.danger else R.color.textDim))
                if (it.state == PostQueue.State.SENDING) liveSub = this
            })
            // «🔁 свежая копия»: a switch-like button — the video goes as new files (for a post that got stuck)
            if (it.video != null && it.state != PostQueue.State.DONE) col.addView(TextView(this).apply {
                val on = it.fresh
                val canTap = it.state != PostQueue.State.SENDING
                text = if (on) "🔁 Свежая копия видео: ВКЛ" else "🔁 Свежая копия видео: ВЫКЛ"
                textSize = 12.5f
                setTextColor(if (on) android.graphics.Color.WHITE else tc(R.color.text))
                background = GradientDrawable().apply {
                    cornerRadius = 16 * d
                    if (on) setColor(tc(R.color.accent)) else setStroke((1.2f * d).toInt(), tc(R.color.accent))
                }
                alpha = if (canTap) 1f else 0.5f
                setPadding((12 * d).toInt(), (6 * d).toInt(), (12 * d).toInt(), (6 * d).toInt())
                isClickable = canTap
                if (canTap) setOnClickListener { _ ->
                    PostQueue.setFresh(this@QueueActivity, it.id, !on); buildStatus()
                    toast(if (!on) "Видео этого поста уйдёт свежей копией" else "Видео уйдёт как есть")
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (6 * d).toInt() })
            if (it.state == PostQueue.State.SENDING && TgPublish.running) col.addView(
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    liveBar = this
                    max = 1000; progress = (TgPublish.fraction * 1000).toInt()
                    progressTintList = android.content.res.ColorStateList.valueOf(tc(R.color.accent))
                }, LinearLayout.LayoutParams(-1, (6 * d).toInt()).apply { topMargin = (4 * d).toInt() })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            if (it.state == PostQueue.State.WAITING || it.state == PostQueue.State.FAILED) row.addView(TextView(this).apply {
                text = "✕"; textSize = 15f; setTextColor(tc(R.color.textDim)); gravity = Gravity.CENTER
                contentDescription = "Убрать из очереди"
                setOnClickListener { _ -> PostQueue.remove(this@QueueActivity, it.id); buildStatus() }
            }, LinearLayout.LayoutParams((36 * d).toInt(), (36 * d).toInt()))
            card.addView(row)
        }
        val btns = LinearLayout(this).apply { setPadding(0, (8 * d).toInt(), 0, 0) }
        fun btn(t: String, f: () -> Unit) = Button(this, null, 0, R.style.BtnSecondary).apply {
            text = t; gravity = Gravity.CENTER; maxLines = 1; setOnClickListener { f() }
        }
        // the one button: start a saved queue / go on after a pause; or pause a running one
        if (held && waitingN > 0) {
            card.addView(Button(this, null, 0, R.style.BtnPrimary).apply {
                text = if (done + failed == 0) "▶ Начать очередь" else "▶ Продолжить"; gravity = Gravity.CENTER
                setOnClickListener {
                    if (Tg.state != Tg.State.READY) toast("Telegram подключается — очередь начнётся сама, как только сможет")
                    PostQueue.hold(this@QueueActivity, false); buildStatus()
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * d).toInt() })
        } else if (active) btns.addView(btn("⏸ Пауза") { PostQueue.hold(this, true); buildStatus() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })
        if (active) btns.addView(btn(if (held && !sending) "Удалить очередь" else "Остановить очередь") {
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setMessage("Остановить? Пост, который сейчас заливается, отменится (то, что из него уже ушло, удалится), остальные уберутся из очереди.")
                .setPositiveButton("Остановить") { _, _ -> PostQueue.stopAll(this); buildStatus() }
                .setNegativeButton("Нет", null).show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (failed > 0) btns.addView(btn("Залить заново ($failed)") { PostQueue.retryFailed(this); buildStatus() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = (6 * d).toInt() })
        if (!active) btns.addView(btn("Очистить") { PostQueue.clearFinished(this); buildStatus() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = (6 * d).toInt() })
        card.addView(btns)
        status.addView(card)
    }

    // ================================================================ «Черновики»: saved queues, as many as wanted

    private fun saveDraft(items: List<PostQueue.Item>, prefix: String) {
        val def = "$prefix · " + dayFmt.format(java.util.Date())
        val edit = android.widget.EditText(this).apply {
            setText(def); selectAll(); setTextColor(tc(R.color.text)); setSingleLine()
        }
        val box = LinearLayout(this).apply { setPadding((22 * d).toInt(), (8 * d).toInt(), (22 * d).toInt(), 0); addView(edit, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Название черновика")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                com.dave.framegrabber.tgclient.QueueDrafts.save(this, edit.text.toString().trim().ifEmpty { def }, items)
                buildDrafts()
                toast("Черновик сохранён — запустишь кнопкой «▶ Запустить»")
            }
            .setCancelable(false)
            .show()
    }

    private fun buildDrafts() {
        draftsBox.removeAllViews()
        val drafts = com.dave.framegrabber.tgclient.QueueDrafts.list(this)
        if (drafts.isEmpty()) return
        draftsBox.addView(TextView(this).apply {
            text = "Черновики очереди (${drafts.size})"
            textSize = 15f; setTextColor(tc(R.color.text)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding((4 * d).toInt(), (14 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
        })
        drafts.forEach { dr ->
            val card = LinearLayout(this, null, 0, R.style.Card)
            val open = dr.id in openDrafts
            card.addView(TextView(this, null, 0, R.style.CardTitle).apply {
                text = (if (open) "▾ " else "▸ ") + dr.name
                setOnClickListener { if (!openDrafts.remove(dr.id)) openDrafts += dr.id; buildDrafts() }
            })
            card.addView(TextView(this).apply {
                text = "Постов: ${dr.items.size} · сохранён ${dayFmt.format(java.util.Date(dr.created))}"
                textSize = 12f; setTextColor(tc(R.color.textDim))
            })
            if (open) dr.items.forEachIndexed { k, it ->
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, (6 * d).toInt(), 0, (4 * d).toInt()) }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply { text = "${k + 1}. " + it.title.ifBlank { it.videoName }; textSize = 14f; setTextColor(tc(R.color.text)); maxLines = 2 })
                if (it.video != null) col.addView(TextView(this).apply {
                    val on = it.fresh
                    text = if (on) "🔁 Свежая копия видео: ВКЛ" else "🔁 Свежая копия видео: ВЫКЛ"
                    textSize = 12f
                    setTextColor(if (on) android.graphics.Color.WHITE else tc(R.color.text))
                    background = GradientDrawable().apply { cornerRadius = 14 * d; if (on) setColor(tc(R.color.accent)) else setStroke((1.2f * d).toInt(), tc(R.color.accent)) }
                    setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
                    setOnClickListener { _ -> it.fresh = !on; com.dave.framegrabber.tgclient.QueueDrafts.update(this@QueueActivity, dr); buildDrafts() }
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (4 * d).toInt() })
                else col.addView(TextView(this).apply { text = "только фото"; textSize = 12f; setTextColor(tc(R.color.textDim)) })
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(TextView(this).apply {
                    text = "✕"; textSize = 15f; setTextColor(tc(R.color.textDim)); gravity = Gravity.CENTER
                    contentDescription = "Убрать из черновика"
                    setOnClickListener { _ ->
                        dr.items.remove(it)
                        if (dr.items.isEmpty()) com.dave.framegrabber.tgclient.QueueDrafts.delete(this@QueueActivity, dr.id)
                        else com.dave.framegrabber.tgclient.QueueDrafts.update(this@QueueActivity, dr)
                        buildDrafts()
                    }
                }, LinearLayout.LayoutParams((36 * d).toInt(), (36 * d).toInt()))
                card.addView(row)
            }
            val btns = LinearLayout(this).apply { setPadding(0, (8 * d).toInt(), 0, 0) }
            btns.addView(Button(this, null, 0, R.style.BtnPrimary).apply {
                text = "▶ Запустить"; gravity = Gravity.CENTER; maxLines = 1
                setOnClickListener {
                    if (Tg.state != Tg.State.READY) toast("Telegram подключается — очередь начнётся сама, как только сможет")
                    if (PostQueue.active(this@QueueActivity)) toast("Посты черновика встали в конец текущей очереди")
                    com.dave.framegrabber.tgclient.QueueDrafts.launch(this@QueueActivity, dr)
                    buildDrafts(); buildStatus()
                }
            }, LinearLayout.LayoutParams(0, -2, 1.4f))
            btns.addView(Button(this, null, 0, R.style.BtnSecondary).apply {
                text = "Удалить"; gravity = Gravity.CENTER; maxLines = 1
                setOnClickListener {
                    AlertDialog.Builder(this@QueueActivity, R.style.DialogTheme).setMessage("Удалить черновик «${dr.name}»?")
                        .setPositiveButton("Удалить") { _, _ -> com.dave.framegrabber.tgclient.QueueDrafts.delete(this@QueueActivity, dr.id); buildDrafts() }
                        .setNegativeButton("Нет", null).show()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = (6 * d).toInt() })
            card.addView(btns)
            draftsBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })
        }
    }

    // ================================================================ «История»: earlier posts, again

    private val dayFmt = java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale("ru"))

    private fun buildHistory() {
        historyBox.removeAllViews()
        val all = com.dave.framegrabber.tgclient.PostHistory.list(this)
        if (all.isEmpty()) return
        val batches = all.groupBy { it.batch }.values.toList()   // newest first (the list is)
        historyBox.addView(TextView(this).apply {
            text = (if (historyOpen) "▾ " else "▸ ") + "История — прошлые посты и очереди (${all.size})"
            textSize = 15f; setTextColor(tc(R.color.text)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding((4 * d).toInt(), (14 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
            setOnClickListener { historyOpen = !historyOpen; buildHistory() }
        })
        if (!historyOpen) return
        batches.forEach { b ->
            val card = LinearLayout(this, null, 0, R.style.Card)
            val okN = b.count { it.ok }
            card.addView(TextView(this, null, 0, R.style.CardTitle).apply {
                text = dayFmt.format(java.util.Date(b.last().time)) + " · " + (if (b.size == 1) "пост" else "очередь: ${b.size}") +
                    (if (okN < b.size) " · не ушло: ${b.size - okN}" else "")
            })
            b.reversed().forEach { e ->   // in the order they went
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, (5 * d).toInt(), 0, (5 * d).toInt()) }
                val notSent = e.error?.let { it.startsWith("отменён") || it.contains("не отправлялся") } == true
                row.addView(TextView(this).apply {
                    text = when { e.ok -> "✓"; notSent -> "⏹"; else -> "✕" }; textSize = 15f; gravity = Gravity.CENTER
                    setTextColor(tc(when { e.ok -> R.color.accent; notSent -> R.color.textDim; else -> R.color.danger }))
                }, LinearLayout.LayoutParams((26 * d).toInt(), -2))
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply { text = e.title; textSize = 14f; setTextColor(tc(R.color.text)); maxLines = 2 })
                col.addView(TextView(this).apply {
                    text = (if (e.video != null) "фото + видео" else "только фото") + (e.error?.let { " · $it" } ?: "")
                    textSize = 11.5f; setTextColor(tc(R.color.textDim)); maxLines = 2
                })
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(TextView(this).apply {
                    text = "↻"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(tc(R.color.accent))
                    contentDescription = "Повторить"
                    setOnClickListener { redoMenu(e) }
                }, LinearLayout.LayoutParams((40 * d).toInt(), (40 * d).toInt()))
                card.addView(row)
            }
            if (b.size > 1) card.addView(Button(this, null, 0, R.style.BtnSecondary).apply {
                text = "↻ Повторить всю очередь (${b.size})"; gravity = Gravity.CENTER
                setOnClickListener { redo(b.reversed()) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
            historyBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })
        }
        historyBox.addView(TextView(this).apply {
            text = "Очистить историю"; textSize = 13f; setTextColor(tc(R.color.textDim)); gravity = Gravity.CENTER
            setPadding(0, (12 * d).toInt(), 0, (4 * d).toInt())
            setOnClickListener {
                AlertDialog.Builder(this@QueueActivity, R.style.DialogTheme).setMessage("Удалить всю историю постов (сохранённые фото)? В канале ничего не изменится.")
                    .setPositiveButton("Удалить") { _, _ -> com.dave.framegrabber.tgclient.PostHistory.clear(this@QueueActivity); buildHistory() }
                    .setNegativeButton("Нет", null).show()
            }
        })
    }

    private fun redoMenu(e: com.dave.framegrabber.tgclient.PostHistory.Entry) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(e.title)
            .setItems(arrayOf("↻ Повторить как было", "✏ Изменить и повторить", "Убрать из истории")) { _, w ->
                when (w) {
                    0 -> redo(listOf(e))
                    1 -> redoEdit(e)
                    else -> { com.dave.framegrabber.tgclient.PostHistory.remove(this, setOf(e.id)); buildHistory() }
                }
            }.show()
    }

    private fun videoOk(u: String?): Boolean = u != null && runCatching {
        contentResolver.openAssetFileDescriptor(Uri.parse(u), "r")?.use { true } ?: false
    }.getOrDefault(false)

    /** Back into the queue as new posts (the video as a fresh copy, so Telegram takes it for new). */
    private fun redo(entries: List<com.dave.framegrabber.tgclient.PostHistory.Entry>) {
        val stamp = System.currentTimeMillis().toString(36)
        val lost = entries.count { it.video != null && !videoOk(it.video) }
        val items = entries.mapIndexedNotNull { k, e ->
            if (e.photos.none { File(it).exists() }) return@mapIndexedNotNull null
            PostQueue.Item(id = "${stamp}_r$k", title = e.title, videoName = e.videoName, photos = e.photos.filter { File(it).exists() },
                caption = e.caption, video = e.video?.takeIf { videoOk(it) }, fresh = true)
        }
        if (items.isEmpty()) { toast("Фото этих постов не сохранились"); return }
        askStart(items, if (lost > 0) "Видео не найдено на телефоне у постов: $lost — они уйдут только с фото." else null)
    }

    private var redoEntry: com.dave.framegrabber.tgclient.PostHistory.Entry? = null

    private fun redoEdit(e: com.dave.framegrabber.tgclient.PostHistory.Entry) {
        val photos = e.photos.filter { File(it).exists() }
        if (photos.isEmpty()) { toast("Фото этого поста не сохранились"); return }
        redoEntry = e
        val (st, ms, tg) = PostActivity.parseCaption(e.caption)
        val vUri = e.video?.takeIf { videoOk(it) }?.let(Uri::parse)
        @Suppress("DEPRECATION")
        startActivityForResult(PostActivity.queueIntent(this, photos, photos.map { 0L }, e.videoName, "", vUri, 1, 1,
            intArrayOf(1), true, PostActivity.Companion.Prefill(st, ms, tg, photos, vUri != null)), REQ_REDO)
    }

    private fun askStart(items: List<PostQueue.Item>, note: String?) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Повторить: ${items.size}" + if (items.size == 1) " пост" else " постов")
            .setMessage((note?.let { "$it\n\n" } ?: "") + "Видео уйдёт свежей копией (новый файл), чтобы Telegram точно его принял.")
            .setPositiveButton("▶ Сейчас") { _, _ -> PostQueue.add(this, items, start = true); buildStatus(); toast("Поставлено в очередь") }
            .setNeutralButton("💾 В черновик") { _, _ -> saveDraft(items, "Повтор") }
            .setNegativeButton("Отмена", null).show()
    }

    // ================================================================ videos with frames

    private fun load() {
        listBox.removeAllViews()
        listBox.addView(ProgressBar(this), LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = (30 * d).toInt() })
        io.execute {
            val list = runCatching { Projects.list(this).filter { it.frames >= PostCaption.PHOTOS } }.getOrDefault(emptyList())
                .map { s -> val sz = sizeOf(s.uri); Video(s, sz, sz > 0) }
            runOnUiThread { if (!isDestroyed) { videos.clear(); videos += list; buildList() } }
            list.forEach { v ->
                v.cover = FrameRender.decodeFile(Projects.cover(this, v.s.id), 200)
                    ?: Projects.load(this, v.s.id)?.frames?.firstOrNull()?.let { FrameRender.decodeFile(File(Projects.dir(this, v.s.id), it.file), 200) }
                runOnUiThread { if (!isDestroyed) buildList() }
            }
        }
    }

    private fun sizeOf(u: Uri): Long = runCatching {
        if (u.scheme == "file") File(u.path!!).let { if (it.exists()) it.length() else -1L }
        else contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1L
    }.getOrDefault(-1L)

    private fun buildList() {
        listBox.removeAllViews()
        if (videos.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Нет видео с ${PostCaption.PHOTOS}+ снятыми кадрами. Открой видео, сними кадры — и оно появится здесь."
                textSize = 14f; setTextColor(tc(R.color.textDim)); gravity = Gravity.CENTER
                setPadding((20 * d).toInt(), (30 * d).toInt(), (20 * d).toInt(), 0)
            })
            return
        }
        val limit = SplitPlan.TELEGRAM_LIMIT
        videos.forEach { v ->
            val n = picked.indexOf(v) + 1
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((10 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                if (n > 0) foreground = getDrawable(R.drawable.fg_selected)
                setOnClickListener { toggle(v) }
            }
            row.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(R.drawable.bg_thumb); clipToOutline = true
                v.cover?.let { setImageBitmap(it) }
            }, LinearLayout.LayoutParams((84 * d).toInt(), (56 * d).toInt()))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((12 * d).toInt(), 0, (8 * d).toInt(), 0) }
            col.addView(TextView(this).apply { text = v.s.name; textSize = 14f; setTextColor(tc(R.color.text)); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            col.addView(TextView(this).apply {
                textSize = 12f
                text = "${v.s.frames} кадров · " + when {
                    !v.reachable -> "видео не найдено — только фото"
                    v.size > limit -> "${gb(v.size)} — разрежется на части"
                    else -> gb(v.size)
                }
                setTextColor(tc(if (!v.reachable) R.color.warn else R.color.textDim))
            })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                gravity = Gravity.CENTER; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
                if (n > 0) {
                    text = n.toString(); setTextColor(android.graphics.Color.WHITE)
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tc(R.color.accent)) }
                } else background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke((1.5f * d).toInt(), tc(R.color.textDim)) }
            }, LinearLayout.LayoutParams((28 * d).toInt(), (28 * d).toInt()))
            listBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })
        }
    }

    private fun gb(b: Long) = if (b >= 1L shl 30) String.format(java.util.Locale.US, "%.2f ГБ", b / (1L shl 30).toDouble())
        else String.format(java.util.Locale.US, "%.0f МБ", b / (1L shl 20).toDouble())

    private fun toggle(v: Video) {
        if (!picked.remove(v)) picked += v
        buildList(); updateNext()
    }

    private fun updateNext() {
        btnNext.isEnabled = picked.isNotEmpty()
        btnNext.alpha = if (picked.isEmpty()) 0.45f else 1f
        btnNext.text = if (picked.isEmpty()) "Выбери видео" else "Далее · постов: ${picked.size}"
    }

    // ================================================================ composing, one post after another

    /** One post of the queue while composing: what its page was filled with. */
    private class Draft(
        var opened: Boolean = false, var ready: Boolean = false,
        var studio: String = "", var models: List<String> = emptyList(), var tags: List<String> = emptyList(),
        var files: List<String> = emptyList(), var hashes: List<Long> = emptyList(), var video: Boolean = true,
        var text: String = "", var title: String = "", var videoKey: String = "",
    )
    private val drafts = mutableListOf<Draft>()

    private fun startComposing() {
        if (picked.isEmpty()) return
        if (Tg.state != Tg.State.READY) {
            AlertDialog.Builder(this, R.style.DialogTheme).setTitle("Нужен вход в Telegram")
                .setMessage("Очередь заливает через твой аккаунт. Войди во вкладке «Канал» (один раз), потом вернись сюда.")
                .setPositiveButton("OK", null).show()
            return
        }
        drafts.clear(); repeat(picked.size) { drafts += Draft() }
        step = 0
        openStep()
    }

    /** The next post that isn't ready yet (after [from], then from the start), or -1. */
    private fun nextUnready(from: Int): Int {
        for (k in from + 1 until drafts.size) if (!drafts[k].ready) return k
        for (k in 0..minOf(from, drafts.size - 1)) if (!drafts[k].ready) return k
        return -1
    }

    private fun openStep() {
        val v = picked[step]
        val dr = drafts[step]
        btnNext.isEnabled = false; btnNext.text = "Открываю пост ${step + 1}…"
        io.execute {
            val p = Projects.load(this, v.s.id)
            val frames = p?.frames.orEmpty()
            val dir = Projects.dir(this, v.s.id)
            val key = dr.videoKey.ifEmpty {
                val dur = if (v.reachable) runCatching {
                    MediaMetadataRetriever().run {
                        try { setDataSource(this@QueueActivity, v.s.uri); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
                        finally { release() }
                    }
                }.getOrDefault(0L) * 1000 else 0L
                PostLog.videoKey(maxOf(v.size, 0), dur)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                updateNext()
                dr.videoKey = key
                if (frames.size < PostCaption.PHOTOS) {
                    toast("У «${v.s.name}» меньше ${PostCaption.PHOTOS} кадров — убираю из очереди")
                    removeStep(); return@runOnUiThread
                }
                dr.opened = true
                val steps = IntArray(drafts.size) { k -> when { drafts[k].ready -> 2; drafts[k].opened -> 1; else -> 0 } }
                val last = drafts.indices.none { k -> k != step && !drafts[k].ready }
                val pre = if (dr.studio.isEmpty() && dr.models.isEmpty() && dr.tags.isEmpty() && dr.files.isEmpty()) null
                    else PostActivity.Companion.Prefill(dr.studio, dr.models, dr.tags, dr.files, dr.video)
                @Suppress("DEPRECATION")
                startActivityForResult(PostActivity.queueIntent(this,
                    frames.map { File(dir, it.file).path }, frames.map { it.timeUs },
                    v.s.name, key, if (v.reachable) v.s.uri else null, step + 1, picked.size, steps, last, pre), REQ_POST)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_REDO) {
            val e = redoEntry ?: return
            redoEntry = null
            if (resultCode != RESULT_OK || data == null) return
            val files = data.getStringArrayListExtra(PostActivity.RES_FILES).orEmpty()
            if (files.isEmpty()) return
            askStart(listOf(PostQueue.Item(
                id = System.currentTimeMillis().toString(36) + "_e", title = data.getStringExtra(PostActivity.RES_TITLE) ?: e.title,
                videoName = e.videoName, photos = files, caption = data.getStringExtra(PostActivity.RES_TEXT) ?: e.caption,
                video = if (data.getBooleanExtra(PostActivity.RES_VIDEO, false)) e.video else null, fresh = true)), null)
            return
        }
        if (requestCode != REQ_POST || step < 0 || step >= drafts.size) return
        val dr = drafts[step]
        if (data != null) {
            dr.studio = data.getStringExtra(PostActivity.RES_STUDIO).orEmpty()
            dr.models = data.getStringArrayListExtra(PostActivity.RES_MODELS).orEmpty()
            dr.tags = data.getStringArrayListExtra(PostActivity.RES_TAGS).orEmpty()
            dr.files = data.getStringArrayListExtra(PostActivity.RES_FILES).orEmpty()
            dr.hashes = data.getLongArrayExtra(PostActivity.RES_HASHES)?.toList().orEmpty()
            dr.video = data.getBooleanExtra(PostActivity.RES_VIDEO, true)
            dr.text = data.getStringExtra(PostActivity.RES_TEXT).orEmpty()
            dr.title = data.getStringExtra(PostActivity.RES_TITLE).orEmpty()
            dr.ready = resultCode == RESULT_OK || (dr.ready && data.getBooleanExtra(PostActivity.RES_VALID, false))
        }
        when (resultCode) {
            RESULT_OK -> {
                val n = nextUnready(step)
                if (n < 0) finishComposing() else { step = n; openStep() }
            }
            PostActivity.RESULT_JUMP -> {
                val k = data?.getIntExtra(PostActivity.RES_JUMP, -1) ?: -1
                if (k in drafts.indices) { step = k; openStep() } else openStep()
            }
            else -> askAfterBack()
        }
    }

    /** Back from a post page: what now? (what was typed there is kept) */
    private fun askAfterBack() {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Пост ${step + 1} из ${picked.size}")
            .setItems(arrayOf("Вернуться к этому посту", "Убрать это видео из очереди", "Отменить всю очередь")) { _, i ->
                when (i) {
                    0 -> openStep()
                    1 -> removeStep()
                    else -> { step = -1; drafts.clear(); toast("Очередь не создана") }
                }
            }
            .setOnCancelListener { openStep() }
            .show()
    }

    private fun removeStep() {
        if (step !in drafts.indices) return
        drafts.removeAt(step); picked.removeAt(step)
        buildList(); updateNext()
        if (drafts.isEmpty()) { step = -1; toast("Очередь не создана"); return }
        val n = nextUnready(maxOf(step - 1, -1))
        if (n < 0) { finishComposing(); return }
        step = n; openStep()
    }

    private fun finishComposing() {
        step = -1
        val ready = drafts.indices.filter { drafts[it].ready }
        if (ready.isEmpty()) { toast("Ни одного поста не составлено"); return }
        val stamp = System.currentTimeMillis().toString(36)
        val items = ready.map { k ->
            val dr = drafts[k]; val v = picked[k]
            PostQueue.Item(
                id = "${stamp}_$k", title = dr.title.ifBlank { v.s.name }, videoName = v.s.name,
                photos = dr.files, caption = dr.text, video = if (dr.video && v.reachable) v.s.uri.toString() else null,
            )
        }
        // remembered once, now: names for the hints, tag use, and «это уже было» for the future
        val store = com.dave.framegrabber.telegram.TgStore(this)
        val log = PostLog(this)
        val lib = com.dave.framegrabber.telegram.TagLibrary(this)
        ready.forEach { k ->
            val dr = drafts[k]
            runCatching {
                store.rememberUsed(dr.studio, dr.models)
                lib.countUse(dr.tags)
                log.add(PostLog.Post(System.currentTimeMillis(), store.chat, 0, null, dr.studio, dr.models, dr.tags,
                    picked[k].s.name, dr.videoKey, dr.hashes))
            }
        }
        val n = items.size
        drafts.clear(); picked.clear()
        buildList(); updateNext()
        // now, or saved for later (one button «▶ Начать» here)
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("Постов: $n")
            .setItems(arrayOf("▶ Начать заливку сейчас", "💾 Сохранить как черновик")) { _, w ->
                if (w == 0) {
                    PostQueue.add(this, items, start = true)
                    buildStatus()
                    AlertDialog.Builder(this, R.style.DialogTheme)
                        .setTitle("Очередь запущена ✓")
                        .setMessage("Они уйдут в канал по очереди, сразу один за другим. Прогресс — здесь, внизу ленты и в уведомлении; приложение можно закрыть.")
                        .setPositiveButton("OK", null).show()
                } else saveDraft(items, "Черновик")
            }
            .setCancelable(false)
            .show()
    }

    companion object { private const val REQ_POST = 41; private const val REQ_REDO = 42 }
}
