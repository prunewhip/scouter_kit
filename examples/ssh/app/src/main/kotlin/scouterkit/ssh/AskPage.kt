package scouterkit.ssh

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import scouterkit.ssh.ListenLook.caps
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Ask: a chat with the language model on the phone. About what was said (Think: the lines a question needs, in parts
// when they are many; a time to look in; Deep: the deepest model writes and checks; "find <words>": the lines
// themselves) or General (the model on its own, no transcript). One page for the app's Ask tab and Listen's Ask
// place; the chat is kept while the app runs. titled: a large title on top (the tab).
class AskPage(private val a: Activity, private val titled: Boolean) {
    // One message of the chat: yours (mine) or Vox's, with what Vox read (evidence), its notes, its check.
    class Msg(val mine: Boolean, var text: String, val question: String = "") {
        var meta = ""
        var feedback = ""
        var notes: List<String> = emptyList()
        var evidence = ""
        var deep = false
    }

    companion object {
        val chat = ArrayList<Msg>()
        private var deep = false
        private var scope = "auto"
        private var general = false
        private var asking = false // one question at a time, whichever page asked it
    }

    private val main = Handler(Looper.getMainLooper())
    private val chatScroll: ScrollView
    private val chatList = column().apply { setPadding(a.dp(14), a.dp(4), a.dp(14), a.dp(12)) }
    private val scopeRow = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(a.dp(12), a.dp(2), a.dp(12), a.dp(6))
    }
    private val whoRow = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(a.dp(12), 0, a.dp(12), a.dp(6))
    }
    private val whoScroll = HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
        addView(whoRow)
    }
    private val progBox: LinearLayout
    private val progBar = Progress(a)
    private val progText = a.text("", 12.5f, Ui.ACCENT, Ui.BOLD)
    private val input: EditText
    private val bar: LinearLayout
    private var answerView: TextView? = null
    val view: LinearLayout = column()

    init {
        if (titled) view.addView(a.header("Ask", "Questions for the AI model on this phone").apply {
            setPadding(a.dp(22), a.dp(24), a.dp(22), a.dp(8))
        })
        // What to ask about: what was said, or the model on its own.
        view.addView(a.segmented(listOf("said" to "What was said", "general" to "General"), if (general) "general" else "said") {
            general = it == "general"
            showScopes()
            loadWho()
            if (chat.isEmpty()) drawChat()
        }.apply { (layoutParams as? ViewGroup.MarginLayoutParams)?.apply { leftMargin = a.dp(14); rightMargin = a.dp(14) } })
        // The time to look in, and how hard to think.
        view.addView(HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            addView(scopeRow)
        })
        // Whose lines to read.
        view.addView(whoScroll)
        chatScroll = ScrollView(a).apply { addView(chatList) }
        view.addView(chatScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // While Vox works: what it does, the bar, the time left, Stop.
        progBox = column().apply {
            setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(6))
            visibility = View.GONE
        }
        val pr = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        pr.addView(progText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pr.addView(a.chip("Stop", false) { Think.cancel() })
        progBox.addView(pr)
        progBox.addView(progBar, lp().apply { topMargin = a.dp(6) })
        view.addView(progBox)
        // The input bar.
        bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(10))
        }
        input = EditText(a).apply {
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.FAINT)
            textSize = 15.5f
            background = rounded(Ui.RAISED, a.dp(22).toFloat())
            setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12))
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { _, _, _ -> send(); true }
        }
        bar.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val go = FrameLayout(a).apply {
            background = accentGradient(a.dp(22).toFloat())
            isClickable = true
            setOnClickListener { send() }
            addView(IconView(a, "next", 22, Ui.ON_ACCENT), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        bar.addView(go, LinearLayout.LayoutParams(a.dp(44), a.dp(44)).apply { leftMargin = a.dp(8) })
        view.addView(bar)
        showScopes()
        loadWho()
        drawChat()
    }

    // Room under the input bar (the main screen's floating tab bar; none while the keyboard is up).
    fun room(px: Int) {
        if (bar.paddingBottom != a.dp(10) + px) bar.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(10) + px)
    }

    // Shown again: the chat as it is now (it is shared with the other Ask page).
    fun refresh() {
        if (!asking) progBox.visibility = View.GONE
        loadWho()
        drawChat()
    }

    private fun column() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    private fun showScopes() {
        scopeRow.removeAllViews()
        input.hint = if (general) "Ask the model anything…" else "Ask anything said… (or: find <words>)"
        if (!general) for (sc in Think.SCOPES) {
            val on = sc.key == scope
            scopeRow.addView(a.chip(sc.label, on) {
                scope = sc.key
                showScopes()
                if (chat.isEmpty()) drawChat()
            }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = a.dp(6) })
        }
        scopeRow.addView(a.chip(if (deep) "Deep: on" else "Deep: off", deep) {
            deep = !deep
            showScopes()
        })
    }

    // Who: a chip per named person and one for the voices not named (the TV, people passing by), remembered
    // (Think.who). Not in General.
    private fun loadWho() {
        if (general) return run { whoScroll.visibility = View.GONE }
        Thread {
            val people = runCatching { ListenDb.get(a).personList() }.getOrDefault(emptyList())
            main.post { drawWho(people) }
        }.start()
    }

    private fun drawWho(people: List<Triple<String, String, Boolean>>) {
        whoRow.removeAllViews()
        whoScroll.visibility = if (general) View.GONE else View.VISIBLE
        val named = people.map { it.first }.toSet()
        val chosen = Think.who(a, named)
        whoRow.addView(a.caps("who", Ui.FAINT).apply { setPadding(a.dp(4), 0, a.dp(8), 0) })
        for ((id, name) in people.map { it.first to it.second.ifBlank { "Unnamed" } } + (Think.OTHERS to "Others")) {
            val on = id in chosen
            whoRow.addView(a.chip(name, on) {
                val next = if (on) chosen - id else chosen + id
                if (next.isNotEmpty()) {
                    Think.setWho(a, next)
                    drawWho(people)
                }
            }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = a.dp(6) })
        }
    }

    // The chat, or (empty) what there is to ask about, and questions to start with.
    private fun drawChat() {
        chatList.removeAllViews()
        if (chat.isEmpty()) {
            if (!titled) chatList.addView(a.text("Ask Vox", 24f, Ui.TEXT, Ui.BLACK).apply { setPadding(a.dp(2), a.dp(10), 0, a.dp(2)) })
            chatList.addView(a.text(if (general) "The model on its own: no transcript, and nothing leaves the phone. It can be " +
                "wrong about facts, so check what matters." else "About anything said, on this phone. Big questions read the " +
                "Memory's notes first; Deep reads every line, in parts. Listen pauses while Vox thinks and catches up after.",
                13f, Ui.MUTED)
                .apply { setPadding(a.dp(2), a.dp(if (titled) 6 else 0), 0, a.dp(8)) })
            val sug = column()
            fun ideas(list: List<String>) {
                for (q in list) sug.addView(a.text(q, 14.5f, Ui.TEXT).apply {
                    background = rounded(Ui.SURFACE, a.dp(16).toFloat())
                    setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
                    isClickable = true
                    setOnClickListener { input.setText(q); send() }
                }, lp().apply { topMargin = a.dp(6) })
            }
            if (general) {
                chatList.addView(a.caps("try", Ui.FAINT).apply { setPadding(a.dp(2), a.dp(6), 0, a.dp(4)) })
                chatList.addView(sug)
                ideas(listOf("Explain how a heat pump works, simply", "Write a short thank-you text", "Three quick dinner ideas"))
                return
            }
            val today = a.card()
            today.addView(a.caps("today"))
            val tInfo = a.text("…", 14f, Ui.TEXT).apply { setPadding(0, a.dp(4), 0, 0) }
            today.addView(tInfo)
            chatList.addView(today)
            val week = a.card()
            week.addView(a.caps("this week"))
            val wInfo = a.text("…", 14f, Ui.TEXT).apply { setPadding(0, a.dp(4), 0, 0) }
            week.addView(wInfo)
            chatList.addView(week)
            chatList.addView(a.caps("try", Ui.FAINT).apply { setPadding(a.dp(2), a.dp(6), 0, a.dp(4)) })
            chatList.addView(sug)
            Thread {
                val now = System.currentTimeMillis()
                val t = Think.info(a, ListenDb.dayStart(now), now + 1)
                val w = Think.span("week", "", now)?.let { Think.info(a, it.first, it.second) } ?: ""
                val people = ListenDb.get(a).personList().filter { it.first != Speakers.ME }.map { it.second }
                main.post {
                    tInfo.text = t
                    wInfo.text = w
                    val list = mutableListOf("Summarize today", "What did I promise to do?", "Action items this week",
                        "Any decisions made this week?", "What was talked about yesterday?")
                    people.firstOrNull()?.let { list.add(2, "What did $it talk about today?") }
                    ideas(list)
                }
            }.start()
            return
        }
        for (m in chat) chatList.addView(bubble(m))
        chatList.addView(a.chip("New chat", false) {
            if (asking) return@chip
            chat.clear()
            drawChat()
        }.apply { setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8)) }, lp(ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(12) })
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(m: Msg): View {
        if (m.mine) {
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            row.addView(a.text(m.text, 15f, Ui.TEXT).apply {
                background = rounded(Ui.RAISED, a.dp(18).toFloat(), a.dp(1), Ui.ACCENT2)
                setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = a.dp(48); topMargin = a.dp(12)
            })
            return row
        }
        val col = column().apply { setPadding(0, a.dp(12), a.dp(24), 0) }
        val head = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Avatar(a, "Vox", 26))
        head.addView(a.caps("vox" + if (m.deep) " · deep" else "", Ui.ACCENT).apply { setPadding(a.dp(8), 0, 0, 0) })
        col.addView(head)
        val body = a.text(m.text, 15.5f, Ui.TEXT).apply {
            setTextIsSelectable(true)
            setPadding(a.dp(2), a.dp(6), 0, 0)
            setLineSpacing(0f, 1.15f)
        }
        col.addView(body)
        if (m === chat.lastOrNull() && asking) answerView = body
        if (m.feedback.isNotEmpty()) col.addView(a.text("✓ Checked: ${m.feedback}", 12.5f, Ui.GOOD).apply {
            setPadding(a.dp(2), a.dp(6), 0, 0)
        })
        if (m.meta.isNotEmpty()) col.addView(a.caps(m.meta, Ui.FAINT, 9.5f).apply { setPadding(a.dp(2), a.dp(6), 0, 0) })
        if (m.meta.isNotEmpty()) {
            val work = a.text(m.notes.joinToString("\n\n"), 12.5f, Ui.MUTED).apply {
                visibility = View.GONE
                setTextIsSelectable(true)
                setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8))
                background = rounded(Ui.SURFACE, a.dp(12).toFloat())
            }
            val chips = mutableListOf<View>(a.chip("Copy", false) {
                val cm = a.getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Vox", m.text))
            })
            if (m.notes.isNotEmpty()) chips.add(0, a.chip("Show work (${m.notes.size})", false) {
                work.visibility = if (work.visibility == View.GONE) View.VISIBLE else View.GONE
            })
            if (m.evidence.isNotEmpty()) chips.add(0, a.chip("Double-check", false) { recheck(m) })
            col.addView(a.chipRow(*chips.toTypedArray()))
            col.addView(work, lp().apply { topMargin = a.dp(6) })
        }
        return col
    }

    private fun progress(label: String, fraction: Float, etaMs: Long) {
        progBox.visibility = View.VISIBLE
        progText.text = label + if (etaMs > 1500) " · " + Think.eta(etaMs) else ""
        progBar.fraction = fraction
    }

    private fun send() {
        val q = input.text.toString().trim()
        if (q.isEmpty() || asking) return
        if (!LlmModels.usable()) return run { input.error = "This phone or build cannot run the models" }
        if (LlmModels.ALL.none { it.role != "embed" && LlmModels.ready(a, it) }) {
            chat += Msg(true, q)
            chat += Msg(false, "Download a model first (Listen, More, AI models), then ask again.")
            input.setText("")
            return drawChat()
        }
        input.setText("")
        // "find …": the lines themselves (words or meaning), no model.
        if (q.startsWith("find ", ignoreCase = true)) {
            val what = q.substring(5).trim()
            chat += Msg(true, q)
            val ans = Msg(false, "Finding…")
            chat += ans
            drawChat()
            Thread {
                val hits = runCatching { Search.find(a, what, 40) }.getOrDefault(emptyList())
                val names = ListenDb.get(a).names()
                val fmt = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
                main.post {
                    ans.text = if (hits.isEmpty()) "Nothing found for \"$what\"." else hits.joinToString("\n\n") { h ->
                        "${fmt.format(Date(h.line.start))} · ${names[h.line.person.ifEmpty { h.line.voice }] ?: "Someone"}" +
                            (if (h.meaning && !h.words) " (by meaning)" else "") + "\n${h.line.text}"
                    }
                    ans.meta = "${hits.size} found"
                    drawChat()
                }
            }.start()
            return
        }
        val history = chat.filter { !it.mine && it.question.isNotEmpty() }.map { it.question to it.text }
        chat += Msg(true, q)
        val ans = Msg(false, "", q).apply { deep = AskPage.deep }
        chat += ans
        asking = true
        drawChat()
        answerView?.text = "…"
        progress("Starting…", 0f, 0)
        val d = deep
        val sc = scope
        val gen = general
        Thread {
            val r = runCatching {
                val onStep = { st: Think.Step -> main.post { progress(st.label, st.fraction, st.etaMs) }; Unit }
                val onText = { t: String -> main.post { answerView?.text = t.ifEmpty { "…" } }; Unit }
                if (gen) Think.general(a, q, history, d, onStep, onText)
                else Think.run(a, q, history, sc, d, check = false, onStep = onStep, onText = onText)
            }.getOrElse { e -> Think.Result("It stopped: ${e.message}", "", emptyList(), 0, 0, "", 0, "", true) }
            main.post {
                asking = false
                progBox.visibility = View.GONE
                if (r == null) ans.text = "Download a model first (Listen, More, AI models)."
                else {
                    ans.text = r.answer
                    ans.feedback = r.feedback
                    ans.notes = r.notes
                    ans.evidence = r.evidence
                    val secs = r.ms / 1000
                    ans.meta = listOfNotNull(r.model, if (gen) "general" else null, if (r.chapters > 0) "${r.chapters} notes" else null,
                        if (r.lines > 0) "${r.lines} lines" else null,
                        if (r.parts > 1) "${r.parts} parts" else null, "${secs / 60}:${"%02d".format(secs % 60)}",
                        if (r.stopped) "stopped" else null).joinToString(" · ")
                }
                answerView = null
                drawChat()
            }
        }.start()
    }

    // The check pass on an earlier answer: what it found (feedback) and the corrected answer.
    private fun recheck(m: Msg) {
        if (asking || m.evidence.isEmpty()) return
        asking = true
        progress("Double-checking against what was said…", 0.5f, 0)
        Thread {
            val r = runCatching { Think.check(a, m.question, m.text, m.evidence, m.deep) { } }.getOrNull()
            main.post {
                asking = false
                progBox.visibility = View.GONE
                if (r != null) {
                    m.feedback = r.first
                    m.text = r.second
                }
                drawChat()
            }
        }.start()
    }
}
