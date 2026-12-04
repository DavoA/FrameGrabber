package com.dave.framegrabber.ui.main

import com.dave.framegrabber.ui.tc

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.inputmethod.EditorInfo
import android.text.style.StyleSpan
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.dave.framegrabber.R
import com.dave.framegrabber.core.TimeUtil
import com.dave.framegrabber.telegram.TgStore
import com.dave.framegrabber.tgclient.Tg
import com.dave.framegrabber.tgclient.TgDownloads
import com.dave.framegrabber.tgclient.TgKeys
import com.dave.framegrabber.ui.hideKeyboard
import com.dave.framegrabber.ui.toast
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Page «Канал»: your Telegram channel inside the app, through your own account (TDLib).
 * Login: api keys (my.telegram.org) → phone → code → 2-step password. Then the feed: posts
 * (albums grouped), captions with hashtags, and ⬇ for every video — it is downloaded by the app
 * (in the background, with a notification) into Movies/FrameGrabber/Telegram and shows up in «Плеер».
 */
class FeedTab(private val s: MainScreen) {

    /** One post on the screen: a single message or an album. */
    class Post(val ids: List<Long>, val date: Int, val caption: TdApi.FormattedText?, val media: List<Media>)
    class Media(val msgId: Long, val thumb: TdApi.File?, val mini: ByteArray?, val w: Int, val h: Int,
                val big: TdApi.File?, val video: TdApi.Video?)

    private val act = s.act
    private val d = act.resources.displayMetrics.density
    private val loginScroll = s.h<ScrollView>(R.id.feedLogin)
    private val loginBox = s.h<LinearLayout>(R.id.feedLoginBox)
    private val main = s.h<View>(R.id.feedMain)
    private val list = s.h<ListView>(R.id.feedList)
    private val title = s.h<TextView>(R.id.txtFeedTitle)
    private val sub = s.h<TextView>(R.id.txtFeedSub)
    private val keys = TgKeys(act)
    private val searchRow = s.h<View>(R.id.feedSearchRow)
    private val searchEdit = s.h<EditText>(R.id.editFeedSearch)
    private val hitsText = s.h<TextView>(R.id.txtFeedHits)
    private val btnDown = s.h<View>(R.id.btnFeedDown)
    private val btnFavs = s.h<android.widget.ImageButton>(R.id.btnFeedFavs)
    private val favs = com.dave.framegrabber.tgclient.FeedFavs(act)
    /** «Любимые»: only the posts marked ♥ are shown; [saved] keeps the whole feed meanwhile. */
    private var favMode = false
    /** New posts came while the favorites were shown: refresh when going back. */
    private var missedNew = false

    /** Search mode: what is searched (null = the normal feed) and where the next page starts. */
    private var query: String? = null
    private var nextFrom = 0L
    private var found = 0
    /** The feed as it was before a search (so closing the search returns to the same place). */
    private var saved: Saved? = null
    private class Saved(val posts: List<Post>, val oldest: Long, val end: Boolean, val pos: Int, val top: Int)

    private val posts = ArrayList<Post>()
    private var chatId = 0L
    private var chatName = ""
    private var oldest = 0L
    private var loading = false
    private var reachedEnd = false
    private var loadError: String? = null
    private var shownState: Tg.State? = null
    private var visible = false
    /** Older posts load only when YOU scroll up (not while the list lays itself out). */
    private var userScrolled = false

    private val net = Executors.newFixedThreadPool(3)
    private val thumbs = object : LruCache<Int, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(k: Int, b: Bitmap) = b.byteCount
    }
    private val pendingThumbs = HashSet<Int>()
    /** Full-size photos already downloaded: file id → path (fetched ahead while you scroll). */
    private val bigPaths = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val pendingBig = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())
    private val prefetchExec = Executors.newFixedThreadPool(2)
    private val galleryExec = Executors.newFixedThreadPool(2)

    /** Downloads a post's full photo in the background, so it opens in full quality at once. */
    private fun prefetchBig(f: TdApi.File) {
        if (bigPaths.containsKey(f.id)) return
        if (f.local.isDownloadingCompleted && java.io.File(f.local.path).exists()) { bigPaths[f.id] = f.local.path; return }
        if (!pendingBig.add(f.id)) return
        prefetchExec.execute {
            Tg.fetch(f, 2)?.let { bigPaths[f.id] = it }
            pendingBig.remove(f.id)
        }
    }
    private val adapter = Adapter()
    private val refreshRows = Runnable { adapter.notifyDataSetChanged() }

    init {
        // like Telegram: newest post at the bottom, scroll UP for older ones
        list.isStackFromBottom = true
        list.adapter = adapter
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: AbsListView, st: Int) {
                act.bgView.scrolling = st != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                if (st != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) userScrolled = true
            }
            override fun onScroll(v: AbsListView, first: Int, count: Int, total: Int) {
                // ↓ shows when the newest post is more than a few posts away
                val far = total > 0 && first + count < total - 2
                if (far && btnDown.visibility != View.VISIBLE) {
                    btnDown.visibility = View.VISIBLE; btnDown.alpha = 0f; btnDown.scaleX = 0.6f; btnDown.scaleY = 0.6f
                    btnDown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
                } else if (!far && btnDown.visibility == View.VISIBLE) {
                    btnDown.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(150).withEndAction { btnDown.visibility = View.GONE }.start()
                }
                if (userScrolled && posts.isNotEmpty() && first <= 2) loadMore()
            }
        })
        s.h<View>(R.id.btnFeedRefresh).setOnClickListener { refreshInPlace() }
        s.h<View>(R.id.btnFeedMenu).setOnClickListener { menu() }
        btnDown.setOnClickListener {
            // close by: glide; far: jump
            if (adapter.count - list.lastVisiblePosition < 8) list.smoothScrollToPosition(adapter.count - 1)
            else list.setSelection(adapter.count - 1)
        }
        btnFavs.setOnClickListener { if (favMode) closeFavs() else openFavs() }
        s.h<View>(R.id.btnFeedQueue).setOnClickListener { openQueue() }
        s.h<View>(R.id.btnFeedSearch).setOnClickListener {
            if (favMode) closeFavs()
            searchRow.visibility = View.VISIBLE
            searchEdit.requestFocus()
            (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(searchEdit, 0)
        }
        searchEdit.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_DONE) {
                search(searchEdit.text.toString()); true
            } else false
        }
        s.h<View>(R.id.btnFeedSearchClose).setOnClickListener { closeSearch() }
        s.h<View>(R.id.btnFeedOlder).setOnClickListener { step(older = true) }
        s.h<View>(R.id.btnFeedNewer).setOnClickListener { step(older = false) }
        Tg.stateListeners += { if (visible) render() }
        // a new post in the channel (e.g. just published from the app): it appears at the bottom by itself
        Tg.messageListeners += { m -> onNewMessage(m) }
        // a post deleted in Telegram disappears here too
        Tg.deleteListeners += { chat, ids -> onDeleted(chat, ids) }
        // a caption fixed (here with ✏, or anywhere): the post shows the new text
        Tg.rawListeners += { u ->
            if (u is TdApi.UpdateMessageContent && u.chatId == chatId && chatId != 0L)
                s.ui.post { onContentChanged(u.messageId, u.newContent) }
        }
        TgDownloads.listeners += { if (visible) { s.ui.removeCallbacks(refreshRows); s.ui.postDelayed(refreshRows, 250) } }
        // a post being published from the app: its progress at the bottom of the feed
        com.dave.framegrabber.tgclient.TgPublish.listeners += { showUpload() }
        s.ui.post { showUpload() }   // (after all fields are set up)
    }

    /** The page was opened. */
    fun onShown() {
        visible = true
        Tg.start(act)
        render()
        adapter.notifyDataSetChanged()   // downloads deleted meanwhile show «⬇ Скачать» again
    }

    fun onHidden() { visible = false }

    // ================================================================ login steps

    private fun render() {
        val st = Tg.state
        if (st == Tg.State.READY) {
            loginScroll.visibility = View.GONE
            main.visibility = View.VISIBLE
            if (channel().isEmpty()) { askChannel(); return }
            if (chatId == 0L && !loading) reload()
            shownState = st
            return
        }
        main.visibility = View.GONE
        loginScroll.visibility = View.VISIBLE
        if (st == shownState && st != Tg.State.ERROR) return
        shownState = st
        loginBox.removeAllViews()
        title("Мой канал в приложении")
        when (st) {
            Tg.State.UNSUPPORTED -> text("Этот телефон 32-битный, а Telegram-модуль приложения собран только для 64-битных телефонов (почти все телефоны после 2017 года). Здесь лента недоступна.")
            Tg.State.NO_KEYS -> keysForm()
            Tg.State.STARTING, Tg.State.LOGGING_OUT -> spinner(if (st == Tg.State.STARTING) "Подключаюсь к Telegram…" else "Выхожу из аккаунта…")
            Tg.State.WAIT_PHONE -> step(
                "Вход через твой аккаунт Telegram. Номер — в международном формате, например +374…",
                "Номер телефона", InputType.TYPE_CLASS_PHONE, "Получить код"
            ) { v, done -> Tg.sendPhone(v, done) }
            Tg.State.WAIT_CODE -> step(
                "Telegram прислал код — он придёт сообщением в самом Telegram (чат «Telegram»), реже — SMS.",
                "Код", InputType.TYPE_CLASS_NUMBER, "Войти"
            ) { v, done -> Tg.sendCode(v, done) }
            Tg.State.WAIT_PASSWORD -> step(
                "На аккаунте стоит облачный пароль (двухэтапная проверка)." +
                    (if (Tg.passwordHint.isNotBlank()) "\nПодсказка: ${Tg.passwordHint}" else ""),
                "Облачный пароль", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "Войти"
            ) { v, done -> Tg.sendPassword(v, done) }
            Tg.State.ERROR -> {
                text(Tg.lastError ?: "Ошибка Telegram", R.color.danger)
                button("Попробовать снова", primary = true) { Tg.restart(act) }
                button("Изменить api_id / api_hash") { keys.apiId = 0; Tg.restart(act) }
            }
            Tg.State.READY -> {}
        }
    }

    private fun keysForm() {
        text("Чтобы приложение могло зайти в Telegram от твоего имени, нужны личные ключи — их выдаёт сам Telegram, один раз и бесплатно:\n\n" +
            "1. Открой my.telegram.org и войди по номеру.\n" +
            "2. «API development tools» → заполни App title (любое, например FrameGrabber) и Short name → Create.\n" +
            "3. Скопируй сюда App api_id и App api_hash.\n\n" +
            "Ключи и вход хранятся только на этом телефоне.")
        button("Открыть my.telegram.org") {
            runCatching { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps"))) }
        }
        val id = input("api_id", InputType.TYPE_CLASS_NUMBER)
        val hash = input("api_hash", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        button("Сохранить и продолжить", primary = true) {
            val i = id.text.toString().trim().toIntOrNull() ?: 0
            val h = hash.text.toString().trim()
            if (i <= 0 || !h.matches(Regex("[0-9a-fA-F]{32}"))) { act.toast("api_id — число, api_hash — 32 символа (цифры и a–f)"); return@button }
            keys.apiId = i; keys.apiHash = h
            hash.hideKeyboard()
            Tg.restart(act)
        }
    }

    private fun step(info: String, hint: String, type: Int, action: String, send: (String, (String?) -> Unit) -> Unit) {
        text(info)
        val e = input(hint, type)
        val err = text("", R.color.danger).apply { visibility = View.GONE }
        lateinit var b: Button
        b = button(action, primary = true) {
            val v = e.text.toString()
            if (v.isBlank()) return@button
            b.isEnabled = false; b.text = "…"
            e.hideKeyboard()
            send(v) { error ->
                b.isEnabled = true; b.text = action
                if (error != null) { err.text = error; err.visibility = View.VISIBLE }
            }
        }
        e.setOnEditorActionListener { _, _, _ -> b.performClick(); true }
        if (Tg.state != Tg.State.WAIT_PHONE) button("Начать заново") { Tg.logOut() }
    }

    private fun title(t: String) = loginBox.addView(TextView(act, null, 0, R.style.CardTitle).apply { text = t })

    private fun text(t: String, color: Int = R.color.textDim): TextView = TextView(act).apply {
        text = t; textSize = 14f; setTextColor(act.tc(color)); setLineSpacing(0f, 1.15f)
        setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
        loginBox.addView(this)
    }

    private fun input(hint: String, type: Int): EditText = EditText(act, null, 0, R.style.Input).apply {
        this.hint = hint; inputType = type
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * d).toInt() }
        loginBox.addView(this)
    }

    private fun button(t: String, primary: Boolean = false, click: () -> Unit): Button =
        Button(act, null, 0, if (primary) R.style.BtnPrimary else R.style.BtnSecondary).apply {
            text = t
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * d).toInt() }
            setOnClickListener { click() }
            loginBox.addView(this)
        }

    private fun spinner(t: String) {
        val row = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt()) }
        row.addView(ProgressBar(act).apply { layoutParams = LinearLayout.LayoutParams((28 * d).toInt(), (28 * d).toInt()) })
        row.addView(TextView(act).apply { text = t; setTextColor(act.tc(R.color.textDim)); setPadding((12 * d).toInt(), 0, 0, 0) })
        loginBox.addView(row)
    }

    // ================================================================ channel / menu

    /** The channel to show: the one picked here, else the posting channel's @name. */
    private fun channel(): String = keys.feedChannel.ifBlank {
        TgStore(act).chatUsername.removePrefix("@").ifBlank { TgStore(act).chat.takeIf { it.startsWith("@") }?.removePrefix("@").orEmpty() }
    }

    private fun askChannel() {
        val e = EditText(act, null, 0, R.style.Input).apply {
            hint = "@имя_канала"; setText(channel().takeIf { it.isNotEmpty() }?.let { "@$it" } ?: "")
        }
        val box = FrameLayout(act).apply { setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0); addView(e) }
        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("Какой канал показывать?")
            .setMessage("Публичное имя канала (или ссылка t.me/…)")
            .setView(box)
            .setPositiveButton("Показать") { _, _ ->
                val v = e.text.toString().trim().substringAfterLast("t.me/").substringBefore("/").removePrefix("@")
                if (v.isNotEmpty()) { keys.feedChannel = v; chatId = 0; reload() }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun menu() {
        val items = arrayOf("Очередь постов", "Статистика канала", "Другой канал", "Загрузки", "Выйти из аккаунта Telegram")
        AlertDialog.Builder(act, R.style.DialogTheme).setItems(items) { _, i ->
            when (i) {
                0 -> openQueue()
                1 -> openStats()
                2 -> askChannel()
                3 -> showDownloads()
                4 -> AlertDialog.Builder(act, R.style.DialogTheme)
                    .setMessage("Выйти из аккаунта в приложении? Скачанные видео останутся.")
                    .setPositiveButton("Выйти") { _, _ -> posts.clear(); chatId = 0; adapter.notifyDataSetChanged(); Tg.logOut() }
                    .setNegativeButton("Отмена", null).show()
            }
        }.show()
    }

    /** Models, studios, tags over all the channel's posts (tap a name → search here). */
    private fun openStats() {
        if (chatId == 0L) { act.toast("Сначала дождись загрузки канала"); return }
        act.startActivityForResult(
            Intent(act, com.dave.framegrabber.ui.telegram.StatsActivity::class.java)
                .putExtra(com.dave.framegrabber.ui.telegram.StatsActivity.EXTRA_CHAT, chatId)
                .putExtra(com.dave.framegrabber.ui.telegram.StatsActivity.EXTRA_TITLE, title.text.toString()),
            com.dave.framegrabber.MainActivity.REQ_STATS
        )
    }

    /** Downloads: progress, queue; tap one → pause / continue / cancel / watch. */
    private fun showDownloads() {
        val jobs = TgDownloads.jobs.toList().reversed()
        if (jobs.isEmpty()) { act.toast("Загрузок пока нет"); return }
        val lines = jobs.map { j ->
            val st = when (j.stage) {
                "queued" -> "в очереди"
                "downloading" -> "${(j.fraction * 100).toInt()}% · ${size(j.done)} из ${size(j.total)}"
                "paused" -> "⏸ пауза · ${(j.fraction * 100).toInt()}%"
                "copying" -> "сохраняю…"
                "joining" -> "соединяю части… ${(j.fraction * 100).toInt()}%"
                "finished" -> if (j.isJoin) "✓ соединено" else "✓ скачано"
                "cancelled" -> "отменено"
                else -> "ошибка: ${j.error}"
            }
            (if (j.isJoin) "🔗 " else "") + "${j.name}\n$st"
        }.toTypedArray()
        AlertDialog.Builder(act, R.style.DialogTheme).setTitle("Загрузки").setItems(lines) { _, i ->
            val j = jobs[i]
            val actions = buildList {
                when (j.stage) {
                    "downloading", "queued" -> { add("Пауза"); add("Отменить") }
                    "paused" -> { add("Продолжить"); add("Отменить") }
                    "finished" -> add("Смотреть")
                }
            }
            if (actions.isEmpty()) return@setItems
            AlertDialog.Builder(act, R.style.DialogTheme).setTitle(j.name).setItems(actions.toTypedArray()) { _, k ->
                when (actions[k]) {
                    "Пауза" -> TgDownloads.pause(j.key)
                    "Продолжить" -> TgDownloads.resume(j.key)
                    "Отменить" -> TgDownloads.cancel(j.key)
                    "Смотреть" -> (j.uri ?: TgDownloads.saved(act, j.key))?.let { s.playerTab.play(it, name = j.name) }
                }
            }.show()
        }.setPositiveButton("Закрыть", null)
            .setNeutralButton("Пауза всем") { _, _ -> TgDownloads.jobs.filter { it.stage == "downloading" || it.stage == "queued" }.forEach { TgDownloads.pause(it.key) } }
            .show()
    }

    // ================================================================ feed loading

    private fun reload() {
        if (Tg.state != Tg.State.READY) { render(); return }
        val name = channel()
        if (name.isEmpty()) { askChannel(); return }
        posts.clear(); oldest = 0; reachedEnd = false; loadError = null; chatId = 0; userScrolled = false
        query = null; saved = null; searchRow.visibility = View.GONE; hits = emptyList(); hit = -1; pendingJump = 0
        favMode = false; missedNew = false; favIcon()
        title.text = "@$name"; sub.text = "Загрузка…"
        adapter.notifyDataSetChanged()
        loading = true
        net.execute {
            val r = Tg.call(TdApi.SearchPublicChat(name))
            s.ui.post {
                loading = false
                val chat = r as? TdApi.Chat
                if (chat == null) {
                    loadError = Tg.errorOf(r) ?: "Канал не найден"
                    sub.text = loadError
                    adapter.notifyDataSetChanged()
                    return@post
                }
                chatId = chat.id; chatName = name
                title.text = chat.title.ifBlank { "@$name" }
                sub.text = "@$name"
                Tg.send(TdApi.OpenChat(chat.id)) {}
                loadMore()
            }
        }
    }

    // ================================================================ live updates

    private fun onNewMessage(m: TdApi.Message) {
        if (chatId == 0L || m.chatId != chatId) return
        if (favMode) { missedNew = true; return }
        if (posts.any { m.id in it.ids }) return
        val media = mediaOf(m)
        val cap = captionOf(m.content)?.takeIf { it.text.isNotBlank() }
        if (media == null && cap == null) return
        albumOf[m.id] = m.mediaAlbumId
        val atBottom = list.lastVisiblePosition >= adapter.count - 2
        val first = posts.firstOrNull()
        if (first != null && m.mediaAlbumId != 0L && albumOf[first.ids.last()] == m.mediaAlbumId)
            posts[0] = Post(first.ids + m.id, first.date, first.caption ?: cap, first.media + listOfNotNull(media))
        else posts.add(0, Post(listOf(m.id), m.date, cap, listOfNotNull(media)))
        adapter.notifyDataSetChanged()
        if (atBottom) list.setSelection(adapter.count - 1)
    }

    /** Deletes the post (all its photos and videos) from the channel itself, after asking. */
    private fun askDelete(post: Post) {
        val n = post.ids.size
        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("Удалить пост из канала?")
            .setMessage("Он исчезнет из Telegram для всех" + (if (n > 1) " — все $n сообщения поста (фото и видео)" else "") + ". Отменить нельзя.")
            .setPositiveButton("Удалить") { _, _ ->
                Tg.send(TdApi.DeleteMessages(chatId, post.ids.toLongArray(), true)) { r ->
                    val err = Tg.errorOf(r)
                    if (err != null) act.toast("Не удалось удалить: $err")
                    else { onDeleted(chatId, post.ids.toLongArray()); act.toast("Пост удалён") }
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    /** Removes deleted messages (a post goes when none of its messages is left). */
    private fun onDeleted(chat: Long, ids: LongArray) {
        if (chat != chatId || chatId == 0L) return
        val gone = ids.toHashSet()
        fun strip(list: MutableList<Post>): Boolean {
            var changed = false
            val it = list.listIterator()
            while (it.hasNext()) {
                val p = it.next()
                if (p.ids.none { id -> id in gone }) continue
                changed = true
                val left = p.ids.filter { id -> id !in gone }
                if (left.isEmpty()) it.remove()
                else it.set(Post(left, p.date, p.caption, p.media.filter { m -> m.msgId !in gone }))
            }
            return changed
        }
        saved?.let { sv -> val l = sv.posts.toMutableList(); if (strip(l)) saved = Saved(l, sv.oldest, sv.end, sv.pos, sv.top) }
        val a = anchor()
        if (strip(posts)) { adapter.notifyDataSetChanged(); restore(a) }
    }

    /** What you are looking at: a post (its ids) and how far from the top of the list it is. */
    private class Anchor(val ids: List<Long>, val top: Int, val atBottom: Boolean)

    private fun anchor(): Anchor? {
        val first = list.firstVisiblePosition
        val atBottom = list.lastVisiblePosition >= adapter.count - 1
        // the first post row on screen (row 0 is the «loading» line)
        for (pos in maxOf(first, 1) until minOf(list.lastVisiblePosition + 1, adapter.count)) {
            val idx = posts.size - pos
            if (idx !in posts.indices) continue
            return Anchor(posts[idx].ids, list.getChildAt(pos - first)?.top ?: 0, atBottom)
        }
        return null
    }

    private fun restore(a: Anchor?) {
        if (a == null) return
        if (a.atBottom) { list.setSelection(adapter.count - 1); return }
        // same post, else the nearest older one still there
        val i = posts.indexOfFirst { p -> p.ids.any { it in a.ids } }.takeIf { it >= 0 }
            ?: posts.indexOfFirst { p -> p.ids.first() < a.ids.first() }.takeIf { it >= 0 }
            ?: return
        list.setSelectionFromTop(posts.size - i, a.top)
    }

    /**
     * «Обновить»: reads again everything already loaded (new posts, deleted ones, edits) and keeps
     * you at the same post.
     */
    private fun refreshInPlace() {
        if (Tg.state != Tg.State.READY || chatId == 0L) { reload(); return }
        if (favMode) { loadFavs(); return }
        if (loading) return
        val chat = chatId
        val until = oldest
        loading = true
        sub.text = "Обновляю…"
        net.execute {
            val got = ArrayList<TdApi.Message>()
            var cursor = 0L
            var error: String? = null
            var empty = 0
            while (true) {
                val r = Tg.call(TdApi.GetChatHistory(chat, cursor, 0, 100, false))
                val m = r as? TdApi.Messages ?: run { error = Tg.errorOf(r); null } ?: break
                if (m.messages.isEmpty()) { if (++empty >= 2) break else continue }
                empty = 0
                got += m.messages
                cursor = m.messages.last().id
                if (until != 0L && cursor <= until) break
            }
            val grouped = group(got)
            s.ui.post {
                loading = false
                sub.text = "@$chatName"
                if (chat != chatId) return@post
                if (got.isEmpty()) { error?.let { act.toast(it) }; return@post }
                val a = anchor()
                posts.clear(); posts += grouped
                oldest = got.last().id
                adapter.notifyDataSetChanged()
                restore(a)
                act.toast("Лента обновлена")
            }
        }
    }

    // ================================================================ upload of a post from the app

    private val upload = s.h<LinearLayout>(R.id.feedUpload)
    private var upTitle: TextView? = null
    private var upStage: TextView? = null
    private var upBar: android.widget.ProgressBar? = null
    private var upCancel: TextView? = null
    private var upWasRunning = false
    private val hideUpload = Runnable { upload.animate().alpha(0f).setDuration(250).withEndAction { upload.visibility = View.GONE; upload.alpha = 1f }.start() }

    private fun buildUpload() {
        if (upTitle != null) return
        val top = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(ImageView(act).apply { setImageResource(R.drawable.ic_send); setColorFilter(act.tc(R.color.accent)) },
            LinearLayout.LayoutParams((20 * d).toInt(), (20 * d).toInt()).apply { marginEnd = (10 * d).toInt() })
        upTitle = TextView(act).apply { textSize = 14.5f; setTextColor(act.tc(R.color.text)); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
        top.addView(upTitle, LinearLayout.LayoutParams(0, -2, 1f))
        upCancel = TextView(act).apply {
            text = "Отменить"; textSize = 13f; setTextColor(act.tc(R.color.textDim))
            setPadding((10 * d).toInt(), (6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
        }
        top.addView(upCancel)
        upload.addView(top)
        upBar = android.widget.ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(act.tc(R.color.accent))
        }
        upload.addView(upBar, LinearLayout.LayoutParams(-1, (8 * d).toInt()).apply { topMargin = (8 * d).toInt() })
        upStage = TextView(act).apply { textSize = 12.5f; setTextColor(act.tc(R.color.textDim)); setPadding(0, (4 * d).toInt(), 0, 0) }
        upload.addView(upStage)
        // tap the card: the queue screen (what's left, what didn't go)
        upload.setOnClickListener { if (com.dave.framegrabber.tgclient.PostQueue.items(act).isNotEmpty()) openQueue() }
    }

    private fun showUpload() {
        val P = com.dave.framegrabber.tgclient.TgPublish
        if (!P.running && !upWasRunning) return
        buildUpload()
        s.ui.removeCallbacks(hideUpload)
        upload.alpha = 1f
        upload.visibility = View.VISIBLE
        if (P.running) {
            upWasRunning = true
            val q = com.dave.framegrabber.tgclient.PostQueue.label(act)
            upTitle!!.text = if (q != null) "$q · ${P.what}" else "Заливаю пост: ${P.what}"
            upBar!!.isIndeterminate = false
            upBar!!.progress = (P.fraction * 1000).toInt()
            val pct = (P.fraction * 100).toInt()
            // the plain «Загружаю…» stage gets the nicer line; any other (waiting, Telegram processing,
            // retry…) is shown as it is
            upStage!!.text = if (P.bytesTotal > 0 && !P.waitingNet && P.stage.startsWith("Загружаю")) {
                val left = P.etaSec
                "$pct% · ${mbs(P.bytesDone)} из ${mbs(P.bytesTotal)}" +
                    (if (P.speedBps >= 0) " · ↑ ${P.speedText(P.speedBps)}" else "") +
                    (if (left >= 0) " · осталось ${eta(left)}" else " · считаю, сколько осталось…") +
                    P.stage.substringAfter('\n', "").let { if (it.isNotEmpty()) "\n$it" else "" }
            } else P.stage
            upCancel!!.visibility = View.VISIBLE
            upCancel!!.setOnClickListener {
                AlertDialog.Builder(act, R.style.DialogTheme).setMessage("Остановить публикацию? То, что уже ушло в канал, будет удалено.")
                    .setPositiveButton("Остановить") { _, _ -> P.cancel() }
                    .setNegativeButton("Нет", null).show()
            }
        } else {
            // finished: say how it went, then hide
            upWasRunning = false
            upBar!!.progress = if (P.error == null) 1000 else upBar!!.progress
            upTitle!!.text = if (P.error == null) "Пост в канале ✓" else "Пост не опубликован"
            upStage!!.text = P.error ?: P.doneText ?: ""
            upCancel!!.visibility = View.GONE
            s.ui.postDelayed(hideUpload, if (P.error == null) 4000 else 8000)
        }
    }

    private fun openQueue() = act.startActivity(Intent(act, com.dave.framegrabber.ui.telegram.QueueActivity::class.java))

    private fun mbs(b: Long) = if (b >= 1L shl 30) String.format(Locale.US, "%.2f ГБ", b / (1L shl 30).toDouble())
        else String.format(Locale.US, "%.0f МБ", b / (1L shl 20).toDouble())

    private fun eta(sec: Long) = when {
        sec < 60 -> "меньше минуты"
        sec < 3600 -> "${(sec + 30) / 60} мин"
        else -> "${sec / 3600} ч ${(sec % 3600) / 60} мин"
    }

    // ================================================================ ✏ fixing a caption

    private fun editCaption(post: Post) {
        val chat = chatId
        if (chat == 0L) return
        net.execute {
            val ms = (Tg.call(TdApi.GetMessages(chat, post.ids.toLongArray())) as? TdApi.Messages)?.messages?.filterNotNull().orEmpty()
            // the message that carries the caption; no caption at all: the first photo gets one
            val target = ms.firstOrNull { captionOf(it.content)?.text?.isNotBlank() == true }
                ?: ms.firstOrNull { it.content is TdApi.MessagePhoto } ?: ms.firstOrNull()
            s.ui.post {
                if (target == null) { act.toast("Не нашёл этот пост в канале"); return@post }
                act.startActivity(com.dave.framegrabber.ui.telegram.PostActivity.editIntent(act, chat, target.id,
                    captionOf(target.content)?.text.orEmpty()))
            }
        }
    }

    private fun onContentChanged(id: Long, c: TdApi.MessageContent) {
        val cap = captionOf(c)?.takeIf { it.text.isNotBlank() }
        fun fix(l: MutableList<Post>): Boolean {
            val i = l.indexOfFirst { id in it.ids }
            if (i < 0) return false
            val p = l[i]
            l[i] = Post(p.ids, p.date, cap ?: p.caption, p.media)
            return true
        }
        val shown = fix(posts)
        saved?.posts?.let { (it as? MutableList<Post>)?.let(::fix) }
        if (shown) adapter.notifyDataSetChanged()
    }

    // ================================================================ «Любимые»

    private fun favIcon() {
        btnFavs.setImageResource(if (favMode) R.drawable.ic_heart else R.drawable.ic_heart_outline)
        btnFavs.imageTintList = if (favMode) android.content.res.ColorStateList.valueOf(act.tc(R.color.accent)) else null
    }

    private fun toggleFav(post: Post, icon: ImageView) {
        if (chatId == 0L) return
        val on = favs.toggle(chatId, post.ids)
        icon.animate().scaleX(1.35f).scaleY(1.35f).setDuration(110).withEndAction {
            icon.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }.start()
        icon.setImageResource(if (on) R.drawable.ic_heart else R.drawable.ic_heart_outline)
        icon.setColorFilter(act.tc(if (on) R.color.accent else R.color.textDim))
        if (!on && favMode) {
            // unmarked while looking at the favorites: it leaves the list
            posts.remove(post)
            adapter.notifyDataSetChanged()
            sub.text = "♥ Любимые · ${posts.size}"
        }
        act.toast(if (on) "Добавлено в любимые" else "Убрано из любимых")
    }

    private fun openFavs() {
        if (chatId == 0L) { act.toast("Сначала дождись загрузки канала"); return }
        if (favs.count(chatId) == 0) { act.toast("Любимых пока нет — нажми ♡ под постом"); return }
        if (query != null) closeSearch()
        saved = Saved(ArrayList(posts), oldest, reachedEnd, list.firstVisiblePosition, list.getChildAt(0)?.top ?: 0)
        favMode = true; missedNew = false
        favIcon()
        posts.clear()
        loadFavs()
    }

    /** Fetches every favorite post from Telegram (albums whole), oldest at the top like the feed. */
    private fun loadFavs() {
        val chat = chatId
        val all = favs.list(chat).flatMap { it.ids }.distinct()
        loading = true
        sub.text = "♥ Любимые…"
        adapter.notifyDataSetChanged()
        net.execute {
            val got = ArrayList<TdApi.Message>()
            var error: String? = null
            all.chunked(100).forEach { part ->
                val r = Tg.call(TdApi.GetMessages(chat, part.toLongArray()))
                val m = r as? TdApi.Messages
                if (m == null) error = Tg.errorOf(r) else got += m.messages.filterNotNull()
            }
            val ms = got.distinctBy { it.id }.sortedByDescending { it.id }
            val grouped = group(ms)
            s.ui.post {
                loading = false
                if (chat != chatId || !favMode) return@post
                // posts deleted from the channel leave the favorites
                if (error == null) favs.keepOnly(chat, ms.map { it.id }.toSet())
                posts.clear(); posts += grouped
                sub.text = "♥ Любимые · ${posts.size}"
                adapter.notifyDataSetChanged()
                list.setSelection(adapter.count - 1)
                error?.let { act.toast(it) }
            }
        }
    }

    private fun closeFavs() {
        if (!favMode) return
        favMode = false
        favIcon()
        sub.text = "@$chatName"
        val sv = saved; saved = null
        posts.clear()
        if (sv != null) { posts += sv.posts; oldest = sv.oldest; reachedEnd = sv.end }
        adapter.notifyDataSetChanged()
        if (sv != null) list.setSelectionFromTop(sv.pos, sv.top)
        if (missedNew) { missedNew = false; refreshInPlace() }
    }

    // ================================================================ search (like Telegram)

    /** Found message ids, newest first; [hit] = the one shown now. */
    private var hits: List<Long> = emptyList()
        set(v) { field = v; hitSet = v.toHashSet() }
    private var hitSet: Set<Long> = emptySet()
    private var hit = -1
    private var pendingJump = 0L

    /**
     * Telegram's own search over the channel (words, #tags, names), shown like in Telegram: the
     * whole feed stays, the found posts are marked and ▲ ▼ jump between them (older / newer).
     */
    fun search(text: String) {
        val q = text.trim()
        if (q.isEmpty() || chatId == 0L) return
        if (favMode) closeFavs()
        searchEdit.hideKeyboard()
        searchRow.visibility = View.VISIBLE
        if (searchEdit.text.toString() != q) searchEdit.setText(q)
        query = q; hits = emptyList(); hit = -1
        hitsText.text = "…"
        val chat = chatId
        net.execute {
            val ids = ArrayList<Long>()
            var from = 0L
            var err: String? = null
            for (page in 0 until 20) {
                val r = Tg.call(TdApi.SearchChatMessages(chat, null, q, null, from, 0, 100, TdApi.SearchMessagesFilterEmpty()))
                val res = r as? TdApi.FoundChatMessages ?: run { err = Tg.errorOf(r); null } ?: break
                res.messages.forEach { ids += it.id }
                if (res.nextFromMessageId == 0L || res.messages.isEmpty()) break
                from = res.nextFromMessageId
            }
            s.ui.post {
                if (chat != chatId || query != q) return@post
                // one mark per post: found messages of the same album count once
                hits = ids.distinct()
                if (hits.isEmpty()) { hitsText.text = "0"; act.toast(err ?: "Ничего не найдено"); adapter.notifyDataSetChanged(); return@post }
                jump(0)
            }
        }
    }

    /** ▲ = an older found post, ▼ = a newer one. */
    private fun step(older: Boolean) {
        if (hits.isEmpty()) return
        val n = if (older) hit + 1 else hit - 1
        if (n !in hits.indices) { act.toast(if (older) "Это самый старый найденный пост" else "Это самый новый найденный пост"); return }
        jump(n)
    }

    private fun jump(n: Int) {
        hit = n
        hitsText.text = "${n + 1} / ${hits.size}"
        adapter.notifyDataSetChanged()
        jumpToId(hits[n])
    }

    /** Scrolls to the post with this message; older posts are loaded first if needed. */
    private fun jumpToId(id: Long) {
        val idx = posts.indexOfFirst { id in it.ids }
        if (idx >= 0) {
            pendingJump = 0
            list.setSelectionFromTop(posts.size - idx, (8 * d).toInt())
            return
        }
        if (reachedEnd) { act.toast("Этот пост не нашёлся в ленте"); return }
        pendingJump = id
        if (hits.isNotEmpty()) hitsText.text = "${hit + 1} / ${hits.size} …" else sub.text = "Листаю к посту…"
        loadMore(untilId = id)
    }

    /** The post with this message, outlined (from a model's page). */
    private var focusId = 0L

    fun jumpToMessage(id: Long) {
        if (chatId == 0L) return
        if (favMode) closeFavs()
        closeSearch()
        focusId = id
        adapter.notifyDataSetChanged()
        jumpToId(id)
    }

    /** A model's page: her photo, name and all her posts. */
    fun openModel(name: String) {
        if (chatId == 0L) return
        act.startActivityForResult(com.dave.framegrabber.ui.telegram.ModelActivity.intent(act, chatId, name), com.dave.framegrabber.MainActivity.REQ_STATS)
    }

    private fun closeSearch() {
        searchEdit.hideKeyboard()
        searchEdit.setText("")
        searchRow.visibility = View.GONE
        query = null; hits = emptyList(); hit = -1; pendingJump = 0
        adapter.notifyDataSetChanged()
    }

    private fun loadMore(untilId: Long = 0L) {
        if (loading || reachedEnd || chatId == 0L || favMode) return
        loading = true
        adapter.notifyDataSetChanged()
        val chat = chatId
        val from = oldest
        net.execute {
            // the first request may return just a few messages from the local cache: ask until a page is full
            val got = ArrayList<TdApi.Message>()
            var cursor = from
            var error: String? = null
            var tries = 0
            // (when jumping to a found post: keep reading until it is reached)
            while ((got.size < 30 || (untilId != 0L && cursor > untilId)) && tries < 400) {
                tries++
                val r = Tg.call(TdApi.GetChatHistory(chat, cursor, 0, if (untilId != 0L) 100 else 50, false))
                val m = r as? TdApi.Messages ?: run { error = Tg.errorOf(r); null } ?: break
                if (m.messages.isEmpty()) break
                got += m.messages
                cursor = m.messages.last().id
            }
            val grouped = group(got)
            s.ui.post {
                loading = false
                if (chat != chatId) return@post
                val firstPage = posts.isEmpty()
                // keep what you are looking at in place while older posts appear above it
                val keepPos = list.firstVisiblePosition
                val keepTop = list.getChildAt(0)?.top ?: 0
                var added = 0
                if (got.isEmpty()) { reachedEnd = true; loadError = error }
                else {
                    oldest = got.last().id
                    // an album cut by the page edge: glue its halves together
                    val last = posts.lastOrNull()
                    if (last != null && grouped.isNotEmpty() && sameAlbum(last, grouped.first())) {
                        val f = grouped.removeAt(0)
                        posts[posts.size - 1] = Post(last.ids + f.ids, last.date, last.caption ?: f.caption, last.media + f.media)
                    }
                    posts += grouped
                    added = grouped.size
                }
                adapter.notifyDataSetChanged()
                if (firstPage) list.setSelection(adapter.count - 1)
                else if (added > 0) list.setSelectionFromTop(keepPos + added, keepTop)
                if (pendingJump != 0L) {
                    val id = pendingJump
                    if (posts.any { id in it.ids } || reachedEnd) {
                        if (hits.isNotEmpty()) hitsText.text = "${hit + 1} / ${hits.size}" else sub.text = "@$chatName"
                        jumpToId(id)
                    }
                }
            }
        }
    }

    private val albumOf = HashMap<Long, Long>()
    private fun sameAlbum(a: Post, b: Post) = albumOf[a.ids.last()]?.let { it != 0L && it == albumOf[b.ids.first()] } ?: false

    /** Newest first; messages of one album → one post (photos in the album's order). */
    private fun group(ms: List<TdApi.Message>): ArrayList<Post> {
        val out = ArrayList<Post>()
        var i = 0
        while (i < ms.size) {
            val album = ms[i].mediaAlbumId
            var j = i + 1
            if (album != 0L) while (j < ms.size && ms[j].mediaAlbumId == album) j++
            val part = ms.subList(i, j).reversed()   // album items oldest → newest = their order in the post
            part.forEach { albumOf[it.id] = it.mediaAlbumId }
            val caption = part.firstNotNullOfOrNull { captionOf(it.content)?.takeIf { c -> c.text.isNotBlank() } }
            val media = part.mapNotNull { mediaOf(it) }
            if (caption != null || media.isNotEmpty()) out += Post(part.map { it.id }, part.first().date, caption, media)
            i = j
        }
        return out
    }

    private fun captionOf(c: TdApi.MessageContent): TdApi.FormattedText? = when (c) {
        is TdApi.MessageText -> c.text
        is TdApi.MessagePhoto -> c.caption
        is TdApi.MessageVideo -> c.caption
        is TdApi.MessageAnimation -> c.caption
        is TdApi.MessageDocument -> c.caption
        else -> null
    }

    private fun mediaOf(m: TdApi.Message): Media? = when (val c = m.content) {
        is TdApi.MessagePhoto -> {
            val sizes = c.photo.sizes.sortedBy { it.width }
            val small = sizes.firstOrNull { it.width >= 320 } ?: sizes.lastOrNull()
            val big = sizes.lastOrNull()
            small?.let { Media(m.id, it.photo, c.photo.minithumbnail?.data, it.width, it.height, big?.photo, null) }
        }
        is TdApi.MessageVideo -> Media(m.id, c.video.thumbnail?.file, c.video.minithumbnail?.data,
            c.video.width, c.video.height, null, c.video)
        is TdApi.MessageAnimation -> Media(m.id, c.animation.thumbnail?.file, c.animation.minithumbnail?.data,
            c.animation.width, c.animation.height, null, null)
        is TdApi.MessageDocument -> {
            val doc = c.document
            // a video sent as a file: still downloadable
            if (doc.mimeType.startsWith("video/")) {
                val v = TdApi.Video(0, 0, 0, doc.fileName, doc.mimeType, false, false, doc.minithumbnail, doc.thumbnail, doc.document)
                Media(m.id, doc.thumbnail?.file, doc.minithumbnail?.data, 16, 9, null, v)
            } else null
        }
        else -> null
    }

    // ================================================================ images

    private fun thumbInto(iv: ImageView, f: TdApi.File?, mini: ByteArray?) {
        iv.tag = f?.id
        val cached = f?.let { thumbs.get(it.id) }
        if (cached != null) { iv.setImageBitmap(cached); return }
        // tiny blurred preview while the real one loads
        iv.setImageBitmap(mini?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() })
        if (f == null || !pendingThumbs.add(f.id)) return
        net.execute {
            val path = Tg.fetch(f, 16)
            val bmp = path?.let { decode(it, 480) }
            s.ui.post {
                pendingThumbs.remove(f.id)
                if (bmp != null) { thumbs.put(f.id, bmp); s.ui.removeCallbacks(refreshRows); s.ui.postDelayed(refreshRows, 120) }
            }
        }
    }

    private fun decode(path: String, max: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= max && o.outHeight / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * The post's photos full screen, swiped left / right like a gallery (counter «2 / 6»).
     * Swipe down or ✕ closes; a tap hides / shows the counter.
     */
    private fun openGallery(items: List<Media>, start: Int) {
        if (items.isEmpty()) return
        // the shared full-screen pager (swipe, zoom); full photos come from Telegram (or were fetched ahead)
        com.dave.framegrabber.ui.widget.PhotoPager.show(act, items.size, start,
            preview = { i ->
                val m = items[i]
                m.big?.let { bigPaths[it.id] }?.takeIf { i == start }?.let { decode(it, FULL) }
                    ?: m.thumb?.let { thumbs.get(it.id) }
                    ?: m.mini?.let { b -> runCatching { BitmapFactory.decodeByteArray(b, 0, b.size) }.getOrNull() }
            },
            full = { i ->
                val f = items[i].big ?: items[i].thumb
                f?.let { file -> (bigPaths[file.id] ?: Tg.fetch(file, 32)?.also { bigPaths[file.id] = it })?.let { decode(it, FULL) } }
            })
    }

    // ================================================================ list

    private fun key(m: Media) = "$chatId:${m.msgId}"

    private fun videoTap(m: Media) {
        val v = m.video ?: return
        val k = key(m)
        TgDownloads.saved(act, k)?.let { s.playerTab.play(it, name = v.fileName.ifBlank { null }); return }
        TgDownloads.active(k)?.let { j ->
            val paused = j.stage == "paused"
            AlertDialog.Builder(act, R.style.DialogTheme).setTitle(j.name)
                .setItems(arrayOf(if (paused) "Продолжить" else "Пауза", "Отменить загрузку")) { _, i ->
                    if (i == 1) TgDownloads.cancel(k) else if (paused) TgDownloads.resume(k) else TgDownloads.pause(k)
                }.show()
            return
        }
        TgDownloads.start(act, k, v)
        act.toast(if (TgDownloads.active(k)?.stage == "queued") "В очереди — начнётся, когда закончатся текущие" else "Скачиваю — прогресс в уведомлении")
    }

    private inner class Adapter : BaseAdapter() {
        // row 0 = «loading / first post» on top, then oldest → newest (posts[] is newest first)
        override fun getCount() = posts.size + 1
        override fun getItem(p: Int) = p
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (p == 0) 1 else 0

        override fun getView(p: Int, cv: View?, parent: ViewGroup): View =
            if (p == 0) footer() else postView(posts[posts.size - p], parent.width)
    }

    private fun footer(): View {
        val t = TextView(act).apply {
            gravity = Gravity.CENTER; setPadding(0, (18 * d).toInt(), 0, (18 * d).toInt())
            setTextColor(act.tc(R.color.textDim)); textSize = 13f
            text = when {
                loading -> "Загрузка…"
                loadError != null -> loadError
                favMode && posts.isEmpty() -> "Нет любимых постов"
                favMode -> "♥ Любимые посты: ${posts.size}"
                reachedEnd && posts.isEmpty() -> "Постов нет"
                reachedEnd -> "Это самый первый пост"
                else -> ""
            }
        }
        return t
    }

    private fun postView(post: Post, listW: Int): View {
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (12 * d).toInt())
            layoutParams = AbsListView.LayoutParams(-1, -2)
        }
        val outer = FrameLayout(act).apply { setPadding(0, 0, 0, (10 * d).toInt()); addView(card) }

        val w = (if (listW > 0) listW - list.paddingStart - list.paddingEnd else act.resources.displayMetrics.widthPixels) - (20 * d).toInt()
        if (post.media.isNotEmpty()) card.addView(mediaGrid(post.media, w))

        // videos: one line each with length, size and the download state
        val videos = post.media.filter { it.video != null }
        videos.forEachIndexed { i, m -> card.addView(videoRow(m, if (videos.size > 1) "Part ${i + 1}" else "Видео")) }
        if (videos.size > 1) card.addView(partsRow(videos))

        // the found post you jumped to (search ▲ ▼) is outlined
        if ((hit in hits.indices && hits[hit] in post.ids) || focusId in post.ids) card.foreground = act.getDrawable(R.drawable.fg_selected)

        // videos only (Part 1, Part 2…): their own caption isn't needed under the download rows
        val onlyVideos = post.media.isNotEmpty() && post.media.all { it.video != null }
        if (!onlyVideos) post.caption?.let { c ->
            card.addView(TextView(act).apply {
                text = styled(c)
                textSize = 14.5f
                setTextColor(act.tc(R.color.text))
                setLineSpacing(0f, 1.12f)
                movementMethod = LinkMovementMethod.getInstance()
                setPadding((4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt(), 0)
            })
        }
        // bottom line: 🗑 (delete the post from the channel) … date
        val bottom = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, (4 * d).toInt(), 0, 0) }
        bottom.addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_delete)
            setColorFilter(act.tc(R.color.textDim))
            setBackgroundResource(R.drawable.btn_icon_glass)
            val p = (7 * d).toInt(); setPadding(p, p, p, p)
            contentDescription = "Удалить пост"
            setOnClickListener { askDelete(post) }
        }, LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt()))
        // ✏: fix the caption (studio, models, tags) of a post with photos
        if (post.media.any { it.video == null }) bottom.addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_edit); setColorFilter(act.tc(R.color.textDim))
            setBackgroundResource(R.drawable.btn_icon_glass)
            val p = (7 * d).toInt(); setPadding(p, p, p, p)
            contentDescription = "Исправить подпись"
            setOnClickListener { editCaption(post) }
        }, LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt()).apply { marginStart = (8 * d).toInt() })
        val fav = favs.isFav(chatId, post.ids)
        bottom.addView(ImageView(act).apply {
            setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
            setColorFilter(act.tc(if (fav) R.color.accent else R.color.textDim))
            setBackgroundResource(R.drawable.btn_icon_glass)
            val p = (6 * d).toInt(); setPadding(p, p, p, p)
            contentDescription = if (fav) "Убрать из любимых" else "В любимые"
            setOnClickListener { toggleFav(post, this) }
        }, LinearLayout.LayoutParams((32 * d).toInt(), (32 * d).toInt()).apply { marginStart = (8 * d).toInt() })
        bottom.addView(TextView(act).apply {
            text = DATE.format(Date(post.date * 1000L))
            textSize = 11.5f
            setTextColor(act.tc(R.color.textDim))
            gravity = Gravity.END
            setPadding(0, 0, (4 * d).toInt(), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(bottom)
        return outer
    }

    /** Telegram-like layout: 1 item wide, 2 side by side, 3+ in rows of 3 (first row of 2 if needed). */
    private fun mediaGrid(media: List<Media>, w: Int): View {
        val gap = (3 * d).toInt()
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        if (media.size == 1) {
            val m = media[0]
            val ratio = if (m.w > 0 && m.h > 0) (m.h.toFloat() / m.w).coerceIn(0.5f, 1.25f) else 0.75f
            box.addView(tile(m, w, (w * ratio).toInt(), media))
            return box
        }
        val rows = ArrayList<List<Media>>()
        var rest = media
        if (media.size % 3 == 1 && media.size > 1) { rows += rest.take(2); rest = rest.drop(2) }
        if (rest.size % 3 == 2) { rows += rest.take(2); rest = rest.drop(2) }
        while (rest.isNotEmpty()) { rows += rest.take(3); rest = rest.drop(3) }
        rows.forEachIndexed { ri, row ->
            val line = LinearLayout(act).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { if (ri > 0) topMargin = gap }
            }
            val cw = (w - gap * (row.size - 1)) / row.size
            val ch = if (row.size == 2) (cw * 1.1f).toInt() else cw
            row.forEachIndexed { ci, m ->
                line.addView(tile(m, cw, ch, media).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = if (ci > 0) gap else 0 })
            }
            box.addView(line)
        }
        return box
    }

    private fun tile(m: Media, w: Int, h: Int, all: List<Media>): View {
        val f = FrameLayout(act).apply {
            layoutParams = LinearLayout.LayoutParams(w, h)
            setBackgroundResource(R.drawable.bg_thumb)
            clipToOutline = true
        }
        val iv = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(iv, FrameLayout.LayoutParams(-1, -1))
        thumbInto(iv, m.thumb, m.mini)
        val v = m.video
        if (v != null) {
            val k = key(m)
            val saved = TgDownloads.saved(act, k) != null
            f.addView(ImageView(act).apply {
                setImageResource(if (saved) R.drawable.ic_play else R.drawable.ic_download)
                setColorFilter(0xFFFFFFFF.toInt())
                setBackgroundResource(R.drawable.bg_badge)
                val p = (10 * d).toInt(); setPadding(p, p, p, p)
            }, FrameLayout.LayoutParams((46 * d).toInt(), (46 * d).toInt(), Gravity.CENTER))
            if (v.duration > 0) f.addView(TextView(act).apply {
                text = TimeUtil.format(v.duration * 1_000_000L)
                textSize = 11f; setTextColor(0xFFFFFFFF.toInt()); typeface = Typeface.DEFAULT_BOLD
                setBackgroundResource(R.drawable.bg_badge)
                setPadding((6 * d).toInt(), (2 * d).toInt(), (6 * d).toInt(), (2 * d).toInt())
            }, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply { setMargins((6 * d).toInt(), (6 * d).toInt(), 0, 0) })
            f.setOnClickListener { videoTap(m) }
        } else if (m.big != null) {
            prefetchBig(m.big)
            f.setOnClickListener {
                val photos = all.filter { it.video == null && (it.big != null || it.thumb != null) }
                openGallery(photos, photos.indexOf(m).coerceAtLeast(0))
            }
        }
        return f
    }

    /** Name for the joined video: the parts' file name without «part 1» / «(часть 1 из 2)». */
    private fun joinName(videos: List<Media>): String {
        val n = videos.first().video!!.fileName.substringBeforeLast('.')
            .replace(Regex("""\s*\(часть \d+ из \d+\)"""), "")
            .replace(Regex("""[\s_.-]*part[\s_.-]*\d+""", RegexOption.IGNORE_CASE), "")
            .trim()
        return n.ifBlank { "telegram_${videos.first().msgId}" }
    }

    /** A post with Part 1, Part 2…: download all (and join them into one video like the original). */
    private fun partsRow(videos: List<Media>): View {
        val postKey = key(videos.first())
        val keys = videos.map { key(it) }
        val joined = TgDownloads.joined(act, postKey)
        val joinJob = TgDownloads.active("join:$postKey")
        val savedCount = keys.count { TgDownloads.saved(act, it) != null }
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_row)
            setPadding((12 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() }
        }
        row.addView(TextView(act).apply {
            textSize = 13f
            setTextColor(act.tc(if (joined != null) R.color.accent else R.color.text))
            text = when {
                joinJob != null -> "Соединяю части… ${(joinJob.fraction * 100).toInt()}%"
                joined != null -> "✓ Соединено в одно видео"
                savedCount == keys.size -> "Все ${keys.size} части скачаны"
                TgDownloads.jobs.any { j -> j.key in keys && j.stage == "queued" } -> "Части в очереди на скачивание…"
                else -> "Целиком: ${keys.size} части · ${size(videos.sumOf { maxOf(it.video!!.video.size, it.video!!.video.expectedSize) })}"
            }
        })
        val buttons = LinearLayout(act).apply { gravity = Gravity.END; setPadding(0, (6 * d).toInt(), 0, 0) }
        fun btn(t: String, click: () -> Unit) = buttons.addView(Button(act, null, 0, R.style.BtnSecondary).apply {
            text = t; textSize = 13f; gravity = Gravity.CENTER
            minHeight = (38 * d).toInt(); minimumHeight = (38 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = (6 * d).toInt() }
            setOnClickListener { click() }
        })
        val parts = videos.map { key(it) to it.video!! }
        when {
            joinJob != null -> {}
            joined != null -> {
                btn("▶ Целиком") { s.playerTab.play(joined, name = joinName(videos)) }
                if (savedCount > 0) btn("Удалить части") {
                    AlertDialog.Builder(act, R.style.DialogTheme).setMessage("Удалить скачанные части ($savedCount)? Целое видео останется.")
                        .setPositiveButton("Удалить") { _, _ -> TgDownloads.deleteParts(act, keys) }
                        .setNegativeButton("Отмена", null).show()
                }
            }
            savedCount == keys.size -> btn("Соединить") { TgDownloads.join(act, postKey, keys, joinName(videos)); act.toast("Соединяю — прогресс в уведомлении") }
            else -> {
                btn("⬇ Все части") { TgDownloads.startAll(act, postKey, parts, null); act.toast("Части добавлены в загрузки") }
                btn("⬇ И соединить") { TgDownloads.startAll(act, postKey, parts, joinName(videos)); act.toast("Скачаю все части и соединю в одно видео") }
            }
        }
        if (buttons.childCount > 0) row.addView(buttons)
        return row
    }

    private fun videoRow(m: Media, label: String): View {
        val v = m.video!!
        val k = key(m)
        val job = TgDownloads.active(k)
        val saved = TgDownloads.saved(act, k)
        val total = maxOf(v.video.size, v.video.expectedSize)
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_row)
            setPadding((12 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() }
        }
        val top = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        val info = "🎬 $label · ${size(total)}"
        top.addView(TextView(act).apply {
            text = when {
                job != null && job.stage == "copying" -> "Сохраняю в галерею…"
                job != null && job.stage == "queued" -> "$label · в очереди"
                job != null && job.stage == "paused" -> "$label · ⏸ ${(job.fraction * 100).toInt()}%"
                job != null -> "${(job.fraction * 100).toInt()}% · ${size(job.done)} из ${size(job.total)}"
                else -> info
            }
            textSize = 13f; setTextColor(act.tc(if (saved != null) R.color.accent else R.color.text))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        top.addView(Button(act, null, 0, R.style.BtnSecondary).apply {
            text = when {
                job != null && job.stage == "paused" -> "▶ Дальше"
                job != null -> "⏸ / ✕"
                saved != null -> "▶ Смотреть"
                else -> "⬇ Скачать"
            }
            minHeight = (38 * d).toInt(); minimumHeight = (38 * d).toInt(); textSize = 13f
            gravity = Gravity.CENTER
            setOnClickListener { videoTap(m) }
        })
        row.addView(top)
        if (job != null) row.addView(ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = (job.fraction * 1000).toInt()
            isIndeterminate = job.stage == "copying" || job.stage == "queued"
            progressTintList = android.content.res.ColorStateList.valueOf(act.tc(R.color.primaryBright))
            layoutParams = LinearLayout.LayoutParams(-1, (6 * d).toInt()).apply { topMargin = (6 * d).toInt() }
        })
        else TgDownloads.jobs.lastOrNull { it.key == k && it.stage == "failed" }?.let { j ->
            row.addView(TextView(act).apply { text = "Ошибка: ${j.error}"; textSize = 12f; setTextColor(act.tc(R.color.danger)) })
        }
        return row
    }

    /** Caption: hashtags in the accent color, bold/italic kept, the separator dimmed. */
    private fun styled(c: TdApi.FormattedText): CharSequence {
        val sp = SpannableString(c.text)
        val accent = act.tc(R.color.accent)
        c.entities?.forEach { e ->
            val end = (e.offset + e.length).coerceAtMost(sp.length)
            if (e.offset < 0 || e.offset >= end) return@forEach
            when (e.type) {
                is TdApi.TextEntityTypeBold -> sp.setSpan(StyleSpan(Typeface.BOLD), e.offset, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                is TdApi.TextEntityTypeItalic -> sp.setSpan(StyleSpan(Typeface.ITALIC), e.offset, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                else -> {}
            }
        }
        // «Studio - Model A & Model B»: each name is tappable = search the channel for it
        val nameColor = act.tc(R.color.primaryBright)
        // the studio (first) → search; a model → her page
        nameRanges(c.text).forEachIndexed { i, (st, en) ->
            val name = c.text.substring(st, en)
            sp.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) { if (i == 0) search(name) else openModel(name) }
                override fun updateDrawState(ds: TextPaint) { ds.color = nameColor; ds.isUnderlineText = false; ds.isFakeBoldText = true }
            }, st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // a #tag: tap = search the channel for it
        Regex("#[\\p{L}\\p{N}_]+").findAll(c.text).forEach {
            val tag = it.value
            sp.setSpan(object : ClickableSpan() {
                override fun onClick(w: View) { search(tag) }
                override fun updateDrawState(ds: TextPaint) { ds.color = accent; ds.isUnderlineText = false }
            }, it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        Regex("—{4,}").findAll(c.text).forEach {
            sp.setSpan(ForegroundColorSpan(act.tc(R.color.textDim)), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    /** Where the studio and each model are in the caption's first line (start, end). */
    private fun nameRanges(text: String): List<Pair<Int, Int>> {
        var pos = 0
        for (raw in text.split('\n')) {
            val line = raw
            val lineStart = pos
            pos += raw.length + 1
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            if (t.all { it == '-' || it == '—' || it == '–' || it == ' ' }) return emptyList()
            val sep = Regex("""\s+[-–—]\s+""").find(line) ?: return emptyList()
            val out = ArrayList<Pair<Int, Int>>()
            fun add(from: Int, to: Int) {
                var a = from; var b = to
                while (a < b && line[a].isWhitespace()) a++
                while (b > a && line[b - 1].isWhitespace()) b--
                if (b > a) out += (lineStart + a) to (lineStart + b)
            }
            add(0, sep.range.first)
            var start = sep.range.last + 1
            while (true) {
                val amp = line.indexOf('&', start)
                if (amp < 0) { add(start, line.length); break }
                add(start, amp); start = amp + 1
            }
            return out
        }
        return emptyList()
    }

    private fun size(b: Long): String = when {
        b <= 0 -> "?"
        b >= 1L shl 30 -> String.format(Locale.US, "%.2f ГБ", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(Locale.US, "%.0f МБ", b / (1L shl 20).toDouble())
        else -> String.format(Locale.US, "%.0f КБ", b / 1024.0)
    }

    companion object {
        /** Longest side of a photo opened full screen (Telegram photos are at most 2560). */
        private const val FULL = 2560
        private val DATE = SimpleDateFormat("d MMM yyyy, HH:mm", Locale("ru"))
    }
}
