package scouterkit.ssh

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Vox's memory of what was said. When a conversation is over, the phone's language model writes it up in chapters: a
// title, the gist, who promised what, what was decided, facts, each with the line it comes from (MemoryNotes: what no line
// says is not kept). By itself only while the phone rests: on its charger, the screen off, cool, silent; at once when
// asked ("Write now"). What is kept on purpose, typed or said ("remember that ..."), needs no model. The Memory page
// (MemoryPage.kt) shows it, Ask reads it before the lines (Think.kt), and nothing leaves the phone.
object Memory {
    private const val DAYS = 14 // how far back it writes (Settings.memoryAll: all the way)
    private const val DAY_MS = 86_400_000L

    @Volatile var writing = "" // what is being written up, for the page ("" nothing)
        private set
    @Volatile var fraction = 0f
        private set
    @Volatile var leftMs = 0L
        private set
    @Volatile var problem = "" // why the last writing ended before its time ("" it did not)
        private set
    val changes = AtomicInteger(0) // goes up whenever the notes change: the page looks again

    private val going = AtomicBoolean(false)
    @Volatile private var thread: Thread? = null
    @Volatile private var asked = false // someone wants it now, whatever the phone is doing
    @Volatile private var stopped = false
    @Volatile private var lastTick = 0L

    val running: Boolean get() = going.get()

    // The model it writes with: the 2.6B (better notes than the 1.2B, far quicker than the 8B), else what there is.
    fun model(c: Context): LlmModels.Model? = if (answers.isNotEmpty()) LlmModels.MID else if (!LlmModels.usable()) null else
        LlmModels.MID.takeIf { LlmModels.ready(c, it) } ?: LlmModels.deep(c)

    // Ready answers in place of the model's, for tools/tour.sh (a debug build on an emulator, which runs no model):
    // files/memory_answers.txt, blocks of "== some words of the conversation" and the answer under it.
    @Volatile private var answers: List<Pair<String, String>> = emptyList()

    fun standIn(c: Context) {
        val f = File(c.filesDir, "memory_answers.txt")
        if (BuildConfig.DEBUG && f.exists()) answers = ("\n" + f.readText()).split("\n== ").drop(1)
            .map { it.substringBefore('\n').trim() to it.substringAfter('\n') }
    }

    // ------------------------------------------------ when

    // Each second from Listen's worker; once a minute it looks whether this is a time to write.
    fun tick(c: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTick < 60_000 || going.get()) return
        lastTick = now
        if (Settings(c).memoryOn && resting(c) && free() && model(c) != null && waiting(c).isNotEmpty()) start(c, false)
    }

    // The conversations of the last two weeks (or all) that are over and not written up, newest first, each with its
    // characters.
    fun waiting(c: Context): List<Pair<ListenDb.Conversation, Int>> {
        val now = System.currentTimeMillis()
        return ListenDb.get(c).unwritten(if (Settings(c).memoryAll) 0L else now - DAYS * DAY_MS, now - ListenDb.GAP_MS)
    }

    // About how long a conversation of so many characters takes.
    fun estimateMs(c: Context, m: LlmModels.Model, chars: Int): Long {
        val chapters = chars / MemoryNotes.CHAPTER + 1
        return Llm.estimateMs(c, m, chars / 3 + 260 * chapters, 260 * chapters)
    }

    // The phone has nothing better to do.
    private fun resting(c: Context): Boolean {
        val pm = c.getSystemService(PowerManager::class.java) ?: return false
        if (pm.isInteractive || pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return false
        if (c.getSystemService(AudioManager::class.java)?.isMusicActive == true) return false
        val b = battery(c) ?: return false
        return b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 && b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) >= 30 &&
            b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) < 380 // 38.0 C
    }

    private fun battery(c: Context): Intent? = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun hot(c: Context) = (battery(c)?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) >= 430 ||
        (c.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE

    // The model is free, nobody speaks and no speech waits to be written down.
    private fun free() = Llm.busy.get() == 0 && !LlmCheck.running && Meetings.current == null && Meetings.writing.isEmpty() &&
        !Listen.speaking && Listen.waiting < 1.0

    // ------------------------------------------------ writing

    // Writes up what waits (asked: now; conv: that conversation only, every voice in it). False: it is at it already.
    fun start(c: Context, asked: Boolean, conv: Long = 0L): Boolean {
        if (!going.compareAndSet(false, true)) {
            if (asked) this.asked = true
            return false
        }
        this.asked = asked
        stopped = false
        problem = ""
        val app = c.applicationContext
        val t = Thread({
            try {
                work(app, conv)
            } catch (e: Throwable) {
                Log.w(ScouterService.TAG, "memory: stopped: $e")
                problem = "It stopped: ${e.message}"
            } finally {
                writing = ""
                fraction = 0f
                leftMs = 0L
                thread = null
                going.set(false)
                changes.incrementAndGet()
            }
        }, "memory")
        thread = t
        t.start()
        return true
    }

    fun stop() {
        stopped = true
        atWork?.let { Llm.stop(it) }
    }

    private fun work(c: Context, only: Long) {
        val db = ListenDb.get(c)
        val prefs = c.getSharedPreferences("memory", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("joined", false)) {
            val n = db.joinConversations(System.currentTimeMillis() - ListenDb.GAP_MS)
            prefs.edit().putBoolean("joined", true).apply()
            if (n > 0) Log.i(ScouterService.TAG, "memory: $n one-line conversations joined to the one before")
        }
        val m = model(c)
        if (m == null) {
            problem = "It needs a language model (More, AI models: LFM2.5 2.6B)."
            return
        }
        val list = if (only != 0L) listOfNotNull(db.conversation(only)).map { it to db.linesOf(it.id).sumOf { l -> l.text.length + 30 } }
            else waiting(c)
        val all = list.sumOf { estimateMs(c, m, it.second) }.coerceAtLeast(1L)
        var done = 0L
        var written = 0
        val t0 = SystemClock.elapsedRealtime()
        val span = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
        for ((n, item) in list.withIndex()) {
            val (conv, chars) = item
            writing = span.format(Date(conv.started)) + if (list.size > 1) " · ${n + 1} of ${list.size}" else ""
            val mine = estimateMs(c, m, chars)
            val ok = write(c, conv, m, only != 0L) { part ->
                fraction = (done + mine * part) / all
                leftMs = (all - done - (mine * part).toLong()).coerceAtLeast(0L)
            }
            if (!ok) break
            done += mine
            written++
        }
        if (written > 0) Log.i(ScouterService.TAG, "memory: $written conversations looked at in ${(SystemClock.elapsedRealtime() - t0) / 1000} s" +
            if (written < list.size) ", ${list.size - written} left" else "")
    }

    // One conversation, chapter by chapter; a chapter that was written before stays as it is. picked: this one was asked
    // for, so every voice in it counts, named or not, and it is written anew. False: it had to end before the conversation.
    private fun write(c: Context, conv: ListenDb.Conversation, m: LlmModels.Model, picked: Boolean, on: (Float) -> Unit): Boolean {
        val db = ListenDb.get(c)
        val names = db.names()
        val named = if (picked) emptySet() else db.personList().map { it.first }.toSet()
        val said = MemoryNotes.worth(db.linesOf(conv.id).map { l ->
            val who = l.person.ifEmpty { l.voice }
            MemoryNotes.Said(l.id, l.start, l.end, who, names[who] ?: "", l.text)
        }, named)
        if (said.isEmpty()) {
            db.dropMoments(conv.id, emptySet())
            db.setNoted(conv.id, -1L, "")
            if (picked) problem = "Too little was said there for notes."
            return true
        }
        val chapters = MemoryNotes.chapters(said)
        val have = if (picked) emptyList() else db.momentsOf(conv.id)
        val titles = ArrayList<String>()
        for ((n, ch) in chapters.withIndex()) {
            on(n.toFloat() / chapters.size)
            val from = ch.first().at
            val to = ch.last().at
            var title = have.firstOrNull { it.started == from && it.ended == to }?.title
            if (title == null) {
                val notes = ask(c, m, ch, named) ?: return false
                db.saveMoment(conv.id, from, to, notes, ch.map { it.who }.filter { it.isNotEmpty() }.toSet())
                changes.incrementAndGet()
                title = notes.title
            }
            titles += title
        }
        db.dropMoments(conv.id, chapters.map { it.first().at }.toSet())
        db.setNoted(conv.id, System.currentTimeMillis(),
            titles.filter { it.isNotEmpty() }.distinct().take(3).joinToString(" · "))
        if (Settings(c).listenFiles) runCatching { Transcripts.write(c, ListenDb.dayStart(conv.started)) }
        return true
    }

    // ---- the model, which others have the first call on

    private val turn = Any() // held while the model writes for the memory
    @Volatile private var atWork: LlmModels.Model? = null
    @Volatile private var aside = false
    private var restUntil = 0L

    // Someone else wants the model (a question, a meeting's notes: Llm.chat) or, with wait false, looks at Listen: the
    // chapter being written is left, to be written again later. What was asked for goes on beside someone looking.
    fun stepAside(wait: Boolean) {
        val m = atWork ?: return
        if (Thread.currentThread() === thread || (!wait && asked)) return
        aside = true
        Llm.stop(m)
        if (wait) synchronized(turn) {}
    }

    // A chapter's notes. Null: it is time to end.
    private fun ask(c: Context, m: LlmModels.Model, chapter: List<MemoryNotes.Said>, named: Set<String>): MemoryNotes.Notes? {
        val user = MemoryNotes.prompt(chapter)
        val thinks = m.thinks && m.prefill.isEmpty() // then its answer cannot be opened for it
        var tries = 0
        while (ready(c)) {
            val t0 = SystemClock.elapsedRealtime()
            aside = false
            atWork = m
            var left = false
            val answer = try {
                synchronized(turn) {
                    // Someone who came between "ready" and here sees atWork, or is seen by busy: one of the two waits.
                    left = aside || stopped || Llm.busy.get() > 0
                    if (left) null else answers.firstOrNull { it.first in user }?.second ?: Llm.chat(c, m, MemoryNotes.SYSTEM, user,
                        maxTokens = if (thinks) 2500 else 700, temp = if (tries == 0) 0.2f else 0.5f,
                        onText = { if (aside || stopped) Llm.stop(m) }, opening = if (thinks) "" else MemoryNotes.OPENING)
                        ?.let { if (thinks || it.isEmpty()) it else "${MemoryNotes.OPENING} $it" }
                }
            } finally {
                atWork = null
            }
            if (stopped) return null
            if (left || aside) continue
            if (answer == null) {
                problem = "The model did not load."
                return null
            }
            // By itself it works half the time, so the phone stays cool.
            if (!asked) restUntil = SystemClock.elapsedRealtime() + minOf(60_000L, SystemClock.elapsedRealtime() - t0)
            MemoryNotes.read(answer, chapter, Speakers.ME, named)?.let { return it }
            // Nothing usable twice: what can be told without it.
            if (++tries == 2) return MemoryNotes.plainly(chapter, Speakers.ME, named)
        }
        return null
    }

    // Waits for the model and for speech to be written down first. False: it is time to end.
    private fun ready(c: Context): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (!stopped) {
            val now = SystemClock.elapsedRealtime()
            if (!asked) {
                if (!Settings(c).memoryOn || !resting(c) || now - t0 > 180_000) return false
                if (now >= restUntil && free()) return true
            } else {
                if (hot(c)) {
                    problem = "The phone is too warm: the rest is written up later."
                    return false
                }
                // People who keep talking are not waited for longer than half a minute.
                if (free() || (now - t0 > 30_000 && Llm.busy.get() == 0 && !LlmCheck.running && Meetings.writing.isEmpty())) return true
            }
            Thread.sleep(500)
        }
        return false
    }

    // ------------------------------------------------ kept on purpose

    // "Remember that ..." said at `at` (its line's time), or typed. False: kept already.
    fun keep(c: Context, k: MemoryNotes.Kept, at: Long = System.currentTimeMillis()): Boolean {
        val todo = k.kind == MemoryNotes.PROMISE
        val fresh = ListenDb.get(c).keep(k.kind, if (todo) Speakers.ME else "", k.text, at,
            if (todo) MemoryNotes.due(k.text, at) else 0L)
        if (fresh) changes.incrementAndGet()
        return fresh
    }

    // The promises still open, made since then. One a conversation's notes have for the very day it was made ("I'll get milk
    // on the way home") is let go two days later.
    fun stillOpen(db: ListenDb, since: Long): List<List<ListenDb.Memo>> {
        val now = System.currentTimeMillis()
        return grouped(db.promises(since).filter { it.moment == 0L || it.due == 0L || MemoryNotes.daysTo(it.due, it.at) > 0 ||
            MemoryNotes.daysTo(it.due, now) >= -2 })
    }

    // Promises said more than once are one: each group's newest first.
    fun grouped(list: List<ListenDb.Memo>): List<List<ListenDb.Memo>> {
        val out = ArrayList<ArrayList<ListenDb.Memo>>()
        for (m in list) {
            val g = out.firstOrNull { it[0].who == m.who && MemoryNotes.same(it[0].text, m.text) }
            if (g != null) g += m else out += arrayListOf(m)
        }
        return out
    }

    // ------------------------------------------------ finding, and what Ask reads

    class Found(val moment: ListenDb.Moment?, val memo: ListenDb.Memo?, val score: Double)

    // The notes that answer a search, best first: by their words, and chapters by meaning too.
    fun find(c: Context, query: String, limit: Int): List<Found> {
        val words = MemoryNotes.words(query)
        if (words.isEmpty()) return emptyList()
        val db = ListenDb.get(c)
        val moments = db.moments(0L, Long.MAX_VALUE)
        val out = ArrayList<Found>()
        val fits = moments.associate { it.id to MemoryNotes.fit(words, it.title + " " + it.gist) }
        for (k in db.memos()) {
            val fit = MemoryNotes.fit(words, k.text)
            if (fit >= 0.6) out += Found(null, k, fit + if (k.kind == MemoryNotes.PIN) 0.3 else 0.1)
        }
        // One word alone: by its meaning only when no note has the word itself.
        val known = out.isNotEmpty() || fits.values.any { it >= 0.5 }
        val asVector = if ((words.size >= 2 || !known) && Settings(c).listenMeaning && moments.any { it.vec != null })
            Llm.vector(c, query, true) else null
        val near = HashMap<Long, Float>()
        if (asVector != null) for (m in moments) m.vec?.takeIf { it.size == 260 }?.let { near[m.id] = Llm.dot(asVector, it) }
        val floor = maxOf(0.30f, (near.values.maxOrNull() ?: 1f) - 0.08f)
        for (m in moments) {
            val fit = fits[m.id] ?: 0.0
            val like = near[m.id]?.takeIf { it >= floor } ?: 0f
            if (fit >= 0.5 || like > 0f) out += Found(m, null, (if (fit >= 0.5) fit else 0.0) + like)
        }
        return out.sortedByDescending { it.score }.take(limit)
    }

    // The notes of a stretch of time as rows for the model, each with its time, and the conversations they stand for.
    class Page(val rows: List<Pair<Long, String>>, val convs: Set<Long>)

    // keep: whose chapters (the ids of who spoke in one).
    fun page(c: Context, from: Long, to: Long, keep: (Set<String>) -> Boolean): Page {
        val db = ListenDb.get(c)
        val moments = db.moments(from, to, whole = true)
        val mine = moments.filter { keep(it.people) }
        val items = db.memosOf(mine).groupBy { it.moment }
        val names = db.names()
        return Page(mine.map { it.started to row(it, items[it.id] ?: emptyList(), names) }, moments.map { it.conv }.toSet())
    }

    private fun row(m: ListenDb.Moment, items: List<ListenDb.Memo>, names: Map<String, String>): String {
        val from = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US).format(Date(m.started))
        val who = m.people.mapNotNull { names[it] }.joinToString(", ")
        return "[$from] " + m.title + (if (who.isNotEmpty()) " (with $who)" else "") + (if (m.gist.isNotEmpty()) ". ${m.gist}" else "") +
            items.joinToString("") { "\n- " + row(it, names) }
    }

    // Whose it is, as shown (one's own before "You" is a person Vox knows by voice).
    fun whose(k: ListenDb.Memo, names: Map<String, String>): String =
        names[k.who]?.ifBlank { null } ?: if (k.who == Speakers.ME) "You" else "Someone"

    private fun row(k: ListenDb.Memo, names: Map<String, String>): String = when (k.kind) {
        MemoryNotes.PROMISE -> whose(k, names) + " promised: " + k.text +
            (if (k.due > 0) " (by " + SimpleDateFormat("EEE MMM d", Locale.US).format(Date(k.due)) + ")" else "") +
            if (k.done > 0) " (done)" else ""
        MemoryNotes.DECISION -> "decided: " + k.text
        MemoryNotes.PIN -> "to remember: " + k.text
        else -> k.text
    }

    private val PROMISES = Regex("\\b(promis\\w*|commit\\w*|to.?dos?|tasks?|action items?|follow.?ups?|remember|forget|supposed to|" +
        "said (?:i|he|she|they|we)(?:'d| would| will|'ll))\\b", RegexOption.IGNORE_CASE)

    // Rows for a question about what is still to be done: the open promises of the last month, whenever it asks about, and
    // what was kept on purpose. Empty for other questions.
    fun openFor(c: Context, question: String, keep: (Set<String>) -> Boolean): List<String> {
        if (!PROMISES.containsMatchIn(question)) return emptyList()
        val db = ListenDb.get(c)
        val names = db.names()
        val day = SimpleDateFormat("EEE MMM d", Locale.US)
        val open = stillOpen(db, System.currentTimeMillis() - 30 * DAY_MS).map { it[0] }
            .filter { keep(setOf(it.who)) || (it.who == Speakers.ME && Speakers.ME !in names) }.take(40)
        return open.map { "[said ${day.format(Date(it.at))}] " + row(it, names) + " (still open)" } +
            db.pins().take(20).map { "[kept ${day.format(Date(it.at))}] " + row(it, names) }
    }

    // Rows for a question about one thing: the chapters that match it best.
    fun rowsFor(c: Context, question: String, span: Pair<Long, Long>?, keep: (Set<String>) -> Boolean): List<Pair<Long, String>> {
        val found = find(c, question, 8)
        val db = ListenDb.get(c)
        val names = db.names()
        val moments = found.mapNotNull { it.moment }
            .filter { keep(it.people) && (span == null || it.started in span.first until span.second) }.take(3)
        val items = db.memosOf(moments).groupBy { it.moment }
        val pins = found.mapNotNull { it.memo }.filter { it.kind == MemoryNotes.PIN }.take(3)
        return moments.map { it.started to row(it, items[it.id] ?: emptyList(), names) } + pins.map { it.at to row(it, names) }
    }
}
