package scouterkit.ssh

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import scouterkit.ssh.ListenLook.caps
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Listen's Memory place: what was said, kept so it can be found and acted on. From the top: a search (the notes first, then
// the lines), what waits to be written up, the promises still open (a tap on the circle ticks one off), what was kept on
// purpose, and every conversation by day with its title and gist. Everything opens the words it came from: the
// conversation in chapters, each with its notes over its lines. models: opens the page the language models are on;
// delete: asks, then deletes a conversation (its lines, how many).
class MemoryPage(private val a: Activity, private val models: () -> Unit,
                 private val delete: (ListenDb.Conversation, Int, () -> Unit) -> Unit) {
    private companion object {
        const val DAY = 86_400_000L
        const val LINES = 200 // shown at once
        const val MARK = 0x660A84FF // the tint, over the line that was looked for
    }

    // The page's contents, read in the background.
    private class Data(val waiting: Int, val waitMs: Long, val model: Boolean, val names: Map<String, String>,
                       val people: List<Pair<String, String>>, val todo: List<List<ListenDb.Memo>>, val pins: List<ListenDb.Memo>,
                       val moments: List<ListenDb.Moment>, val items: Map<Long, List<ListenDb.Memo>>, val more: Boolean)

    // A stretch of a conversation: a chapter with its notes, or lines nothing was written about (moment null).
    private class Part(val moment: ListenDb.Moment?, val items: List<ListenDb.Memo>, val lines: List<ListenDb.Line>)

    private class Talk(val conv: ListenDb.Conversation, val parts: List<Part>, val lines: Int, val names: Map<String, String>)

    private val main = Handler(Looper.getMainLooper())
    private val settings = Settings(a)
    val view = FrameLayout(a)

    // The page.
    private val home = column()
    private val people = column()
    private val status = column()
    private val todo = column()
    private val kept = column()
    private val days = column()
    private val sections = column()
    private val found = column()
    private val search = input("Search what was said and noted…", EditorInfo.IME_ACTION_SEARCH) { find() }
    private val add = input("The gate code is 4521", EditorInfo.IME_ACTION_DONE) { keep(MemoryNotes.PIN) }
    private var progText: TextView? = null
    private var progBar: Progress? = null
    private var data: Data? = null
    private var back = 7 // days shown
    private var who = "" // only what this person was part of ("" everyone)
    private val whole = HashSet<String>() // the lists opened to their end
    private var undo: Pair<String, List<Long>>? = null // the last note ticked off or removed
    private var seen = 0 // Memory.changes when the page was read
    private var ran = false // whether notes were being written then
    private var loading = false
    private var again = false
    private var query = "" // the search shown

    // A conversation.
    private val reading = column()
    private val talkList = column()
    private val talkScroll = ScrollView(a)
    private var conv = 0L // the conversation shown (0: the page)
    private var talk: Talk? = null
    private var target = 0L // the line it was opened for, marked
    private var targetAt = 0L // when that was said (or its chapter began)
    private var jump = false // go there at the next drawing
    private val opened = HashMap<Long, Int>() // how many lines of a part are shown, by when its first line was said
    private var spot: Pair<TextView, Int>? = null // where the marked line is drawn
    private var asked = false // notes were asked for here: say how that went

    init {
        // The page: the search stays on top, the rest scrolls.
        home.addView(search, lp().apply { leftMargin = a.dp(14); rightMargin = a.dp(14); topMargin = a.dp(4); bottomMargin = a.dp(8) })
        for (s in listOf(status, people, todo, kept, days)) sections.addView(s)
        val all = column().apply { setPadding(a.dp(16), a.dp(4), a.dp(16), a.dp(24)) }
        all.addView(found)
        all.addView(sections)
        home.addView(ScrollView(a).apply {
            isFillViewport = true
            addView(all)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // A conversation: the way back stays on top.
        reading.visibility = View.GONE
        reading.addView(a.text("‹  Back", 15f, Ui.ACCENT, Ui.BOLD).apply {
            setPadding(a.dp(18), a.dp(8), a.dp(18), a.dp(10))
            isClickable = true
            setOnClickListener { @Suppress("DEPRECATION") a.onBackPressed() }
        }, lp(ViewGroup.LayoutParams.WRAP_CONTENT))
        talkList.setPadding(a.dp(16), a.dp(2), a.dp(16), a.dp(24))
        talkScroll.addView(talkList)
        reading.addView(talkScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        for (v in listOf(home, reading)) view.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun column() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    private fun input(tip: String, action: Int, go: () -> Unit) = EditText(a).apply {
        setTextColor(Ui.TEXT)
        setHintTextColor(Ui.FAINT)
        textSize = 15.5f
        hint = tip
        background = rounded(Ui.RAISED, a.dp(22).toFloat())
        setPadding(a.dp(16), a.dp(11), a.dp(16), a.dp(11))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = action
        setOnEditorActionListener { _, _, _ -> go(); true }
    }

    private fun faint(words: String) = a.text(words, 13f, Ui.FAINT).apply { setPadding(0, a.dp(6), 0, a.dp(2)) }

    // ------------------------------------------------ times

    private fun clock(t: Long) = SimpleDateFormat("h:mm a", Locale.US).format(Date(t))

    private fun day(t: Long): String = when (MemoryNotes.daysTo(t, System.currentTimeMillis())) {
        0 -> "today"
        -1 -> "yesterday"
        else -> SimpleDateFormat("EEE MMM d", Locale.US).format(Date(t))
    }

    private fun until(due: Long): String = when (val n = MemoryNotes.daysTo(due, System.currentTimeMillis())) {
        0 -> "for today"
        1 -> "for tomorrow"
        in 2..6 -> "by " + SimpleDateFormat("EEEE", Locale.US).format(Date(due))
        else -> (if (n < 0) "was for " else "by ") + SimpleDateFormat("EEE MMM d", Locale.US).format(Date(due))
    }

    private fun minutes(ms: Long): String {
        val m = (ms + 30_000) / 60_000
        return if (m < 1) "under a minute" else if (m < 60) "about $m min" else "about ${m / 60} h ${m % 60} min"
    }

    // ------------------------------------------------ reading it in

    // Shown, or shown again: everything as it is now.
    fun refresh() {
        if (loading) {
            again = true
            return
        }
        loading = true
        seen = Memory.changes.get()
        ran = Memory.running
        val id = conv
        Thread {
            val page = runCatching { load() }.onFailure { Log.w(ScouterService.TAG, "memory page: $it") }.getOrNull()
            val t = if (id != 0L) runCatching { loadTalk(id) }.getOrNull() else null
            main.post {
                loading = false
                if (page != null) {
                    data = page
                    draw()
                }
                if (id != 0L && id == conv) {
                    talk = t
                    drawTalk()
                }
                if (again) {
                    again = false
                    refresh()
                }
            }
        }.start()
    }

    // Each second while it shows.
    fun tick() {
        if (Memory.changes.get() != seen || Memory.running != ran) refresh() else if (ran) progress()
    }

    private fun load(): Data {
        val db = ListenDb.get(a)
        val now = System.currentTimeMillis()
        val m = Memory.model(a)
        val waiting = Memory.waiting(a)
        val first = db.firstMoment()
        var from = ListenDb.dayStart(now - back * DAY)
        var moments = db.moments(from, Long.MAX_VALUE)
        while (moments.isEmpty() && first > 0L && first < from) { // nothing lately: as far back as there is
            from = ListenDb.dayStart(from - 14 * DAY)
            moments = db.moments(from, Long.MAX_VALUE)
        }
        // Promises for the days around now first, by day; then the others, newest first.
        val open = Memory.stillOpen(db, now - 60 * DAY)
        val soon = open.filter { due(it) > now - 7 * DAY && due(it) < now + 7 * DAY }.sortedBy { due(it) }
        return Data(waiting.size, if (m == null) 0L else waiting.sumOf { Memory.estimateMs(a, m, it.second) }, m != null, db.names(),
            db.personList().map { it.first to it.second.ifBlank { "Unnamed" } }, soon + open.filter { it !in soon }, db.pins(), moments,
            db.memosOf(moments).groupBy { it.moment }, first > 0L && first < from)
    }

    private fun due(g: List<ListenDb.Memo>): Long = g.map { it.due }.firstOrNull { it > 0L } ?: 0L

    // ------------------------------------------------ the page

    private fun draw() {
        val d = data ?: return
        drawStatus(d)
        drawPeople(d)
        drawTodo(d)
        if (!add.hasFocus()) drawKept(d) // not under someone who is typing in it
        drawDays(d)
    }

    // Everyone, or one person: what they promised and the conversations they were in.
    private fun drawPeople(d: Data) {
        people.removeAllViews()
        if (d.people.size < 2 || d.moments.isEmpty()) return
        val chips = ArrayList<View>()
        for ((id, name) in listOf("" to "Everyone") + d.people) chips += a.chip(name, who == id) {
            who = id
            draw()
        }
        people.addView(a.chipRow(*chips.toTypedArray()), lp().apply { bottomMargin = a.dp(12) })
    }

    private fun drawStatus(d: Data) {
        status.removeAllViews()
        progText = null
        progBar = null
        if (Memory.running) {
            val c = a.card()
            c.addView(a.caps("writing it up", Ui.ACCENT))
            progText = a.text("", 14.5f, Ui.TEXT, Ui.BOLD).apply { setPadding(0, a.dp(4), 0, a.dp(8)) }.also { c.addView(it) }
            progBar = Progress(a).also { c.addView(it, lp()) }
            c.addView(a.chipRow(a.chip("Stop", false) { Memory.stop() }))
            status.addView(c)
            progress()
            return
        }
        if (!d.model) {
            val v = if (!LlmModels.usable()) a.banner("info", "This phone or build cannot run the language models that write notes.", null)
                else a.banner("spark", "Notes about conversations need a language model: LFM2.5 2.6B (1.6 GB), or the 1.2B (0.7 GB) on a full phone.",
                    "Get it") { models() }
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = a.dp(16)
            status.addView(v)
            return
        }
        val problem = Memory.problem
        if (d.waiting == 0 && problem.isEmpty()) return
        val c = a.card()
        c.addView(a.caps("not written up yet"))
        if (d.waiting > 0) c.addView(a.text((if (d.waiting == 1) "1 conversation" else "${d.waiting} conversations") + " · " + minutes(d.waitMs),
            16f, Ui.TEXT, Ui.BOLD).apply { setPadding(0, a.dp(4), 0, 0) })
        c.addView(if (problem.isNotEmpty()) a.text(problem, 13f, Ui.WARN).apply { setPadding(0, a.dp(4), 0, 0) }
            else faint(if (settings.memoryOn) "Vox does it on its own while the phone charges with its screen off."
                else "It waits until you ask."))
        if (d.waiting > 0) c.addView(a.chipRow(a.chip("Write now", true) {
            Memory.start(a, true)
            refresh()
        }))
        status.addView(c)
    }

    private fun progress() {
        progText?.text = Memory.writing.ifEmpty { "Starting…" } + if (Memory.leftMs > 1500) " · " + Think.eta(Memory.leftMs) else ""
        progBar?.fraction = Memory.fraction
    }

    // ---- promises

    private fun drawTodo(d: Data) {
        todo.removeAllViews()
        val list = d.todo.filter { who.isEmpty() || it[0].who == who }
        val (mine, others) = list.partition { it[0].who == Speakers.ME }
        val c = a.card()
        if (who.isEmpty() || who == Speakers.ME) {
            c.addView(a.caps(if (mine.isEmpty()) "to do" else "to do · ${mine.size}"))
            if (mine.isEmpty()) c.addView(faint("Nothing open. What you say you will do is listed here; so is “hey vox, remember to …”."))
            promises(c, "mine", mine, d.names)
        }
        if (others.isNotEmpty()) {
            c.addView(a.caps("promised by others · ${others.size}").apply { if (c.childCount > 0) setPadding(0, a.dp(16), 0, 0) })
            promises(c, "others", others, d.names)
        }
        undo?.let { (what, ids) ->
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, a.dp(10), 0, 0)
            }
            row.addView(a.text(what, 12.5f, Ui.MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = a.dp(8) })
            row.addView(a.chip("Undo", false) {
                undo = null
                set(ids, 0L)
            })
            c.addView(row)
        }
        if (c.childCount > 0) todo.addView(c)
    }

    private fun promises(c: LinearLayout, key: String, list: List<List<ListenDb.Memo>>, names: Map<String, String>) {
        val shown = if (key in whole) list else list.take(5)
        for (g in shown) c.addView(promise(g, names))
        if (list.size > shown.size) c.addView(a.chipRow(a.chip("Show all ${list.size}", false) {
            whole += key
            draw()
        }))
    }

    // One promise (said once or more): a circle to tick, what, whose, when; a tap goes to where it was said, a hold removes it.
    private fun promise(g: List<ListenDb.Memo>, names: Map<String, String>): View {
        val m = g[0]
        val done = m.done > 0L
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dot = View(a).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (done) Ui.ACCENT else 0)
                setStroke(a.dp(2), if (done) Ui.ACCENT else Ui.MUTED)
            }
        }
        row.addView(FrameLayout(a).apply {
            addView(dot, FrameLayout.LayoutParams(a.dp(22), a.dp(22), Gravity.CENTER_VERTICAL or Gravity.START))
            contentDescription = if (done) "Done: ${m.text}. Open it again" else "Tick off: ${m.text}"
            isClickable = true
            setOnClickListener {
                undo = if (done) null else "Done: ${m.text}" to g.map { it.id }
                set(g.map { it.id }, if (done) 0L else System.currentTimeMillis())
            }
        }, LinearLayout.LayoutParams(a.dp(40), a.dp(46)))
        val t = column().apply { setPadding(0, a.dp(7), 0, a.dp(7)) }
        t.addView(a.text(m.text, 15.5f, if (done) Ui.MUTED else Ui.TEXT))
        val due = due(g)
        val late = !done && due > 0L && MemoryNotes.daysTo(due, System.currentTimeMillis()) <= 0
        t.addView(a.text(listOfNotNull(if (m.who == Speakers.ME) null else Memory.whose(m, names), if (due > 0L) until(due) else null,
            (if (m.line == 0L) "noted " else "said ") + day(m.at) + if (g.size > 1) ", ${g.size} times" else "").joinToString(" · "),
            12.5f, if (late) Ui.WARN else Ui.MUTED))
        link(t, m)
        t.setOnLongClickListener {
            remove(g)
            true
        }
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    // A tap on a note goes to the line it came from.
    private fun link(v: View, m: ListenDb.Memo) {
        if (m.conv == 0L) return
        v.isClickable = true
        v.setOnClickListener { show(m.conv, m.line, m.at) }
    }

    private fun remove(g: List<ListenDb.Memo>) {
        a.dialog().setTitle("Remove this note?").setMessage(g[0].text + "\n\nThe words it came from stay.")
            .setPositiveButton("Remove") { _, _ ->
                undo = "Removed: ${g[0].text}" to g.map { it.id }
                set(g.map { it.id }, -1L)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun set(ids: List<Long>, done: Long) {
        Thread {
            runCatching { ListenDb.get(a).setDone(ids, done) }
            main.post { refresh() }
        }.start()
    }

    // ---- kept on purpose

    private fun drawKept(d: Data) {
        kept.removeAllViews()
        (add.parent as? ViewGroup)?.removeView(add)
        val c = a.card()
        c.addView(a.caps(if (d.pins.isEmpty()) "remember" else "remember · ${d.pins.size}"))
        val shown = if ("pins" in whole) d.pins else d.pins.take(4)
        for (m in shown) c.addView(note(m, "kept " + day(m.at)))
        if (d.pins.size > shown.size) c.addView(a.chipRow(a.chip("Show all ${d.pins.size}", false) {
            whole += "pins"
            draw()
        }))
        if (d.pins.isEmpty()) c.addView(faint("Say “hey vox, remember that …”, or type it here."))
        c.addView(add, lp().apply { topMargin = a.dp(8) })
        c.addView(a.chipRow(a.chip("Remember it", true) { keep(MemoryNotes.PIN) }, a.chip("It is a to-do", false) { keep(MemoryNotes.PROMISE) }))
        kept.addView(c)
    }

    private fun keep(kind: String) {
        val words = add.text.toString().trim()
        if (words.isEmpty()) return
        // "Remember to call Leo" typed in full: as if it had been said.
        val k = MemoryNotes.kept(words) ?: MemoryNotes.Kept(kind, words)
        add.setText("")
        hideKeys()
        Thread {
            runCatching { Memory.keep(a, k) }
            main.post { refresh() }
        }.start()
    }

    // A note as a row: its words, a line under it; a tap goes to where it was said, a hold removes it.
    private fun note(m: ListenDb.Memo, under: String): View {
        val t = column().apply { setPadding(0, a.dp(7), 0, a.dp(7)) }
        t.addView(a.text(m.text, 15f, Ui.TEXT))
        if (under.isNotEmpty()) t.addView(a.text(under, 12.5f, Ui.MUTED))
        link(t, m)
        t.setOnLongClickListener {
            remove(listOf(m))
            true
        }
        return t
    }

    // ---- the days

    private fun drawDays(d: Data) {
        days.removeAllViews()
        val list = d.moments.filter { who.isEmpty() || who in it.people }.sortedByDescending { it.started }
        var last = 0L
        for (m in list) {
            val start = ListenDb.dayStart(m.started)
            if (start != last) days.addView(a.text(day(m.started).replaceFirstChar { it.uppercase(Locale.US) }, 20f, Ui.TEXT, Ui.BLACK).apply {
                setPadding(a.dp(4), a.dp(14), 0, a.dp(8))
            })
            last = start
            days.addView(chapter(m, d.items[m.id] ?: emptyList(), d.names, dated = false))
        }
        if (list.isEmpty()) days.addView(faint(if (d.moments.isEmpty()) "No conversation is written up yet. Each gets a title, what it was " +
            "about, who promised what and what was decided, and a tap shows the words." else "Nothing with them in these days.")
            .apply { setPadding(a.dp(4), a.dp(8), a.dp(4), a.dp(12)) })
        if (d.more) days.addView(a.chipRow(a.chip("Show earlier days", false) {
            back += 14
            refresh()
        }).apply { setPadding(0, 0, 0, a.dp(12)) })
        val c = a.card()
        c.addToggle(a.toggle("Write conversations up on its own", "While the phone charges with its screen off; nothing leaves the phone",
            settings.memoryOn) { settings.memoryOn = it })
        c.addToggle(a.toggle("The older ones too", "Not only the last two weeks", settings.memoryAll) {
            settings.memoryAll = it
            refresh()
        })
        days.addView(c)
    }

    // A chapter's card: when, with whom, its title and gist, what was decided. A tap opens it.
    private fun chapter(m: ListenDb.Moment, items: List<ListenDb.Memo>, names: Map<String, String>, dated: Boolean): View {
        val c = a.card()
        val with = m.people.filter { it != Speakers.ME }.mapNotNull { names[it] }.joinToString(", ")
        c.addView(a.caps((if (dated) day(m.started) + " · " else "") + clock(m.started) + (if (with.isEmpty()) "" else " · $with"), Ui.FAINT, 10f))
        c.addView(a.text(m.title.ifEmpty { "Conversation" }, 16.5f, Ui.TEXT, Ui.BOLD).apply { setPadding(0, a.dp(3), 0, 0) })
        if (m.gist.isNotEmpty()) c.addView(a.text(m.gist, 14f, Ui.MUTED).apply { setPadding(0, a.dp(2), 0, 0) })
        for (k in items.filter { it.kind == MemoryNotes.DECISION }) c.addView(a.text("Decided: ${k.text}", 14f, Ui.TEXT).apply {
            setPadding(0, a.dp(5), 0, 0)
        })
        fun count(kind: String, one: String): String? {
            val n = items.count { it.kind == kind }
            return if (n == 0) null else if (n == 1) "1 $one" else "$n ${one}s"
        }
        val counts = listOfNotNull(count(MemoryNotes.PROMISE, "promise"), count(MemoryNotes.FACT, "fact"))
        if (counts.isNotEmpty()) c.addView(a.caps(counts.joinToString(" · "), Ui.ACCENT, 10f).apply { setPadding(0, a.dp(8), 0, 0) })
        c.isClickable = true
        c.setOnClickListener { show(m.conv, 0L, m.started) }
        return c
    }

    // ------------------------------------------------ the search

    private fun hideKeys() {
        search.clearFocus()
        add.clearFocus()
        a.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun find() {
        val q = search.text.toString().trim()
        if (q.isEmpty()) return clear()
        hideKeys()
        query = q
        sections.visibility = View.GONE
        found.removeAllViews()
        found.addView(faint("Looking…"))
        Thread {
            val db = ListenDb.get(a)
            val names = db.names()
            val notes = runCatching { Memory.find(a, q, 10) }.getOrDefault(emptyList())
            val items = db.memosOf(notes.mapNotNull { it.moment }).groupBy { it.moment }
            val lines = runCatching { Search.find(a, q, 40) }.getOrDefault(emptyList())
            Log.i(ScouterService.TAG, "memory: found ${notes.size} notes, ${lines.size} lines")
            main.post {
                if (query != q) return@post
                found.removeAllViews()
                found.addView(a.chipRow(a.chip("‹ Everything", false) { clear() }))
                if (notes.isEmpty() && lines.isEmpty()) {
                    found.addView(faint("Nothing found for “$q”."))
                    if (LlmModels.usable() && !LlmModels.ready(a, LlmModels.EMBED)) found.addView(a.banner("spark",
                        "Vox can search by meaning too (“dentist” finds the dental office): EmbeddingGemma.", "Get it") { models() })
                }
                val memos = notes.mapNotNull { it.memo }
                if (memos.isNotEmpty()) {
                    val c = a.card()
                    c.addView(a.caps("notes · ${memos.size}"))
                    for (m in memos) c.addView(if (m.kind == MemoryNotes.PROMISE) promise(listOf(m), names)
                        else note(m, (if (m.kind == MemoryNotes.PIN) "kept " else m.kind + " · ") + day(m.at)))
                    found.addView(c)
                }
                for (n in notes) n.moment?.let { found.addView(chapter(it, items[it.id] ?: emptyList(), names, dated = true)) }
                if (lines.isNotEmpty()) {
                    val c = a.card()
                    c.addView(a.caps("said · ${lines.size}"))
                    for (h in lines) {
                        val l = h.line
                        val name = names[l.person.ifEmpty { l.voice }] ?: "Someone"
                        val t = column().apply { setPadding(0, a.dp(8), 0, a.dp(8)) }
                        t.addView(a.text("$name · ${day(l.start)}, ${clock(l.start)}" + if (h.meaning && !h.words) " · by meaning" else "", 12.5f,
                            ListenLook.color(name), Ui.BOLD))
                        t.addView(a.text(l.text, 15f, Ui.TEXT))
                        t.isClickable = true
                        t.setOnClickListener { show(l.conv, l.id, l.start) }
                        c.addView(t)
                    }
                    found.addView(c)
                }
            }
        }.start()
    }

    private fun clear() {
        query = ""
        search.setText("")
        hideKeys()
        found.removeAllViews()
        sections.visibility = View.VISIBLE
    }

    // Back: a conversation closes first, then the search. False: there was nothing to close.
    fun back(): Boolean {
        if (conv != 0L) {
            conv = 0L
            talk = null
            reading.visibility = View.GONE
            home.visibility = View.VISIBLE
            refresh()
            return true
        }
        if (query.isEmpty()) return false
        clear()
        return true
    }

    // ------------------------------------------------ a conversation

    // Opens one; line: the line to go to, at: when it was said (or when the chapter to go to began).
    fun show(id: Long, line: Long = 0L, at: Long = 0L) {
        hideKeys()
        if (id != conv) {
            opened.clear()
            asked = false
            talk = null
            talkList.removeAllViews()
            talkList.addView(faint("…"))
            talkScroll.scrollTo(0, 0)
        }
        conv = id
        target = line
        targetAt = at
        jump = true
        home.visibility = View.GONE
        reading.visibility = View.VISIBLE
        refresh()
    }

    private fun loadTalk(id: Long): Talk? {
        val db = ListenDb.get(a)
        val c = db.conversation(id) ?: return null
        val lines = db.linesOf(id)
        val moments = db.momentsOf(id)
        val items = db.memosOf(moments).groupBy { it.moment }
        // Each chapter has the lines from its first to the next one's; what comes before the first has no notes.
        val parts = ArrayList<Part>()
        val before = if (moments.isEmpty()) lines else lines.filter { it.start < moments[0].started }
        for (some in before.chunked(LINES)) parts += Part(null, emptyList(), some)
        for ((i, m) in moments.withIndex()) {
            val end = if (i + 1 < moments.size) moments[i + 1].started else Long.MAX_VALUE
            parts += Part(m, items[m.id] ?: emptyList(), lines.filter { it.start >= m.started && it.start < end })
        }
        return Talk(c, parts, lines.size, db.names())
    }

    private fun drawTalk() {
        talkList.removeAllViews()
        spot = null
        val t = talk
        if (t == null) {
            talkList.addView(faint("This conversation is not there any more."))
            return
        }
        val c = t.conv
        talkList.addView(a.text(c.title.ifEmpty { "Conversation" }, 22f, Ui.TEXT, Ui.BLACK).apply { setPadding(a.dp(2), 0, 0, 0) })
        talkList.addView(a.caps("${day(c.started)} · ${clock(c.started)} – ${clock(c.ended)} · ${t.lines} lines", Ui.FAINT, 10f).apply {
            setPadding(a.dp(2), a.dp(4), 0, a.dp(4))
        })
        val written = t.parts.any { it.moment != null }
        talkList.addView(a.chipRow(a.chip(if (written) "Write the notes again" else "Write notes", !written) { write(c.id) },
            a.chip("Copy", false) { copy(t) },
            a.chip("Delete", false) { delete(c, t.lines) { @Suppress("DEPRECATION") a.onBackPressed() } }))
        if (Memory.running) talkList.addView(faint("Writing: " + Memory.writing.ifEmpty { "starting" } + "…"))
        else if (asked && Memory.problem.isNotEmpty()) talkList.addView(a.text(Memory.problem, 13f, Ui.WARN).apply {
            setPadding(a.dp(2), a.dp(6), 0, 0)
        })
        var goal: View? = null
        val single = t.parts.size == 1 // its title and times are the conversation's, just above
        for (p in t.parts) {
            val key = p.lines.firstOrNull()?.start ?: p.moment?.started ?: 0L
            val at = if (target != 0L) p.lines.indexOfFirst { it.id == target } else -1
            // Open: where the line looked for is, and the beginning of a conversation without notes.
            if (at >= 0) opened[key] = maxOf(opened[key] ?: 0, at + LINES / 2)
            else if (!written && target == 0L && p === t.parts[0] && key !in opened) opened[key] = LINES
            val card = column()
            p.moment?.let { m ->
                val box = a.card()
                if (!single) {
                    box.addView(a.caps(clock(m.started) + " – " + clock(m.ended), Ui.FAINT, 10f))
                    box.addView(a.text(m.title.ifEmpty { "Conversation" }, 16.5f, Ui.TEXT, Ui.BOLD).apply { setPadding(0, a.dp(3), 0, 0) })
                }
                if (m.gist.isNotEmpty()) box.addView(a.text(m.gist, 14.5f, Ui.TEXT).apply { setPadding(0, a.dp(2), 0, 0) })
                for ((kind, label) in listOf(MemoryNotes.PROMISE to "promises", MemoryNotes.DECISION to "decisions", MemoryNotes.FACT to "facts")) {
                    val list = p.items.filter { it.kind == kind }
                    if (list.isEmpty()) continue
                    box.addView(a.caps(label).apply { setPadding(0, a.dp(14), 0, 0) })
                    for (k in list) box.addView(if (kind == MemoryNotes.PROMISE) promise(listOf(k), t.names) else note(k, ""))
                }
                card.addView(box)
            }
            val shown = minOf(opened[key] ?: 0, p.lines.size)
            if (shown > 0) words(card, p.lines.subList(0, shown), t.names)
            val more = p.lines.size - shown
            val chips = ArrayList<View>()
            if (more > 0) chips += a.chip(when {
                shown > 0 -> "$more more lines"
                p.moment != null -> "Show the words (${p.lines.size} lines)"
                else -> "${clock(key)} · ${p.lines.size} lines"
            }, false) {
                opened[key] = shown + LINES
                drawTalk()
            }
            if (shown > 0 && p.moment != null) chips += a.chip("Hide the words", false) {
                opened[key] = 0
                target = 0L
                drawTalk()
            }
            if (chips.isNotEmpty()) card.addView(a.chipRow(*chips.toTypedArray()).apply { setPadding(0, 0, 0, a.dp(14)) })
            if (p !== t.parts[0] && p.moment != null && targetAt in p.moment.started..p.moment.ended) goal = card
            talkList.addView(card)
        }
        // Just opened: to the line it was opened for, or its chapter.
        if (!jump) return
        jump = false
        val place = spot
        if (place != null) go(place.first, place.second) else goal?.let { go(it, 0) }
    }

    // Scrolls so that a view (a text: the place in it) is near the top, once it is laid out.
    private fun go(v: View, offset: Int) {
        talkScroll.post {
            var y = -a.dp(if (v is TextView) 120 else 8)
            var p: View? = v
            while (p != null && p !== talkList) {
                y += p.top
                p = p.parent as? View
            }
            if (v is TextView) v.layout?.let { y += it.getLineTop(it.getLineForOffset(offset)) }
            talkScroll.scrollTo(0, maxOf(0, y))
        }
    }

    // The words, a paragraph for each turn: who, when, what; the line looked for is marked. A hold keeps or copies one.
    private fun words(box: LinearLayout, lines: List<ListenDb.Line>, names: Map<String, String>) {
        var i = 0
        while (i < lines.size) {
            val by = lines[i].person.ifEmpty { lines[i].voice }
            var j = i + 1
            while (j < lines.size && lines[j].person.ifEmpty { lines[j].voice } == by && lines[j].start - lines[j - 1].end < 60_000L) j++
            val turn = lines.subList(i, j)
            val name = names[by] ?: "Someone"
            val said = SpannableStringBuilder()
            var at = -1
            for (l in turn) {
                if (said.isNotEmpty()) said.append(' ')
                val from = said.length
                said.append(l.text)
                if (l.id == target) {
                    at = from
                    said.setSpan(BackgroundColorSpan(MARK), from, said.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            box.addView(a.text("$name · ${clock(turn[0].start)}", 12.5f, ListenLook.color(name), Ui.BOLD).apply {
                setPadding(a.dp(4), a.dp(6), 0, a.dp(1))
            })
            val tv = a.text("", 15f, Ui.TEXT).apply {
                text = said
                setPadding(a.dp(4), 0, a.dp(4), a.dp(6))
                setOnLongClickListener {
                    a.dialog().setItems(arrayOf("Remember this", "Copy")) { _, which ->
                        if (which == 1) clip(said.toString()) else Thread {
                            val k = MemoryNotes.Kept(MemoryNotes.PIN, MemoryNotes.short(said.toString(), 300))
                            val fresh = runCatching { Memory.keep(a, k, turn[0].start) }.getOrDefault(false)
                            main.post { toast(if (fresh) "Remembered" else "Remembered already") }
                        }.start()
                    }.setNegativeButton("Cancel", null).show()
                    true
                }
            }
            if (at >= 0) spot = tv to at
            box.addView(tv)
            i = j
        }
    }

    private fun write(id: Long) {
        asked = true
        if (!Memory.start(a, true, id)) toast("It is writing already: ask again when it is done")
        refresh()
    }

    private fun copy(t: Talk) {
        val sb = StringBuilder()
        sb.append(t.conv.title.ifEmpty { "Conversation" }).append("\n").append(SimpleDateFormat("EEEE, MMMM d, yyyy h:mm a", Locale.US)
            .format(Date(t.conv.started))).append("\n")
        for (p in t.parts) {
            p.moment?.let { m ->
                sb.append("\n").append(m.title).append("\n").append(m.gist).append("\n")
                for (k in p.items) sb.append("- ").append(k.kind).append(": ")
                    .append(if (k.kind == MemoryNotes.PROMISE) Memory.whose(k, t.names) + ", " else "").append(k.text).append("\n")
            }
            sb.append("\n")
            for (l in p.lines) sb.append("[").append(clock(l.start)).append("] ").append(t.names[l.person.ifEmpty { l.voice }] ?: "Someone")
                .append(": ").append(l.text).append("\n")
        }
        clip(sb.toString())
    }

    private fun clip(words: String) {
        a.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("Vox", words))
        toast("Copied")
    }

    private fun toast(words: String) = Toast.makeText(a, words, Toast.LENGTH_SHORT).show()
}
