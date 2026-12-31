package scouterkit.ssh

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

// Radio Kiri: polite Japanese by ear, for driving. One small phrase a lesson: Daifuku the cat explains a piece of it,
// what it means and how it sounds, Ren chants it on the beat, slowly and then faster, and you chant it back; then the next
// piece, and the whole of it sung. At every bell the show waits until the player presses Next and says it. In between come short practice drives with nothing new, and now and then the big quiz over all of it.
// Whatever is asked is asked in the same plain words ("In Japanese, say: please wait."), then the bell. Everything is on
// one clock, 80 beats a minute in one key, so lines, songs and rewards run into each other without a cut; the player's
// tempo slows or hurries all of it together.
//
// assets/kiri/kiri.json is the book: the sounds, the phrases and the lessons as steps. KiriDrive rolls a drive from it
// (situations and questions: never twice the same) as a list of timed sounds, which the mixer in
// KiriPlayer.kt plays. KiriState remembers what was heard and on how many days.

// lead: where the first beat of a sung line is. count: how many sounds a tapped-out piece has.
class KiriSound(val name: String, val file: String, val seconds: Double, val gain: Float, val lead: Double = 0.0, val count: Int = 0)

object KiriBook {
    const val RATE = 48000
    const val BEAT = 0.75
    const val BAR = 4 * BEAT
    const val SIX = BEAT / 4

    // How fast Ren speaks: slowly, evenly, naturally. Daifuku has one speed.
    const val SLOW = "0.6"
    const val EVEN = "0.7"
    const val FULL = "0.8"
    const val CAT = "1.0"

    // A piece of a phrase. sounds: how to say it, in English sounds ("oh, mah, chee"). beats: how long each of them is.
    class Part(val ja: String, val romaji: String, val en: String, val says: String, val sounds: String, val beats: List<Int>) {
        val read get() = sounds.replace(", ", "-")
    }

    // beats: sixteenths for each sound of it. means: the English words that count as each piece's meaning. ask: it in the middle of a question. over: the phrase this
    // one contains (that one rests once this is learned). note: the explanation to read.
    // join: the pieces that are learned as one; what they make follows after the pieces in parts.
    class Phrase(val key: String, val ja: String, val romaji: String, val en: String, val beats: List<Int>, val parts: List<Part>, val join: List<List<Int>>,
                 val sits: List<Pair<String, String>>, val ask: String, val remind: String, val note: String, val over: String?, val means: List<List<String>>,
                 val tune: List<Int>, val curve: FloatArray, val whole: List<String>, val who: String = "ren", val quiet: List<Int> = emptyList()) { // who: whose voice says it (Hana: the plain ones). quiet: pieces that only hold it together (a polite ending): explained, never asked for alone
        fun words(i: Int?) = (if (i == null) null else means.getOrNull(i)) ?: whole // what counts as the meaning
        val all = (means.flatten() + whole).distinct().filter { it.trim().length > 2 && it !in VAGUE } // and this much is close
        val cut = parts.size - join.size // so many pieces there are
        val pieces = parts.take(cut)
        fun chunk(i: Int) = join.indexOfFirst { i in it }.let { if (it < 0) i else cut + it } // what a piece belongs to
        val chunks = pieces.indices.map { chunk(it) }.distinct() // what is learned and asked for as one
        val askable = chunks.filter { it !in quiet }.ifEmpty { chunks }
        fun bits(i: Int?) = if (i == null) pieces.indices.toList() else if (i >= cut) join[i - cut] else listOf(i) // what it is made of

        // Each syllable of it, or of a piece as it goes in the whole: how long, in sixteenths, and its note. One note for
        // each that is said; a long one is held.
        fun syllables(i: Int?): List<Pair<Int, Int>> {
            var at = pieces.take(bits(i).first()).sumOf { it.beats.sum() }
            return (if (i == null) pieces.flatMap { it.beats } else parts[i].beats).map { n -> (beats.subList(at, at + n).sum() to tune[at]).also { at += n } }
        }
        fun read(i: Int?) = if (i == null) read else parts[i].read
        val read get() = pieces.joinToString(" ") { it.read }
        val sixteenths get() = beats.sum()
        val sounds get() = beats.size
    }

    class Capsule(val tier: String, val weight: Int, val name: String, val says: String)
    class Lesson(val title: String, val key: String, val fact: Int?, val steps: JSONArray)
    class Word(val ja: String, val romaji: String, val en: String)
    class Story(val title: String, val keys: List<String>) // its lines, one a lesson; their tunes are one song
    private val VAGUE = setOf("not", "the", "was", "are", "why", "one", "end", "did", "yes", "his", "have", "there", "will", "does", "so", "too", "much")
    class Rank(val from: Int, val name: String, val says: String) // the job at the inn that so many points bring
    class Fact(val title: String, val lines: List<String>) // a true thing about Japan: the lessons' first, then practice's

    var loopFrames = 0
        private set
    var loops: Map<String, KiriSound> = emptyMap()
        private set
    var sfx: Map<String, KiriSound> = emptyMap()
        private set
    var said: Map<String, KiriSound> = emptyMap()
        private set
    var sung: Map<String, KiriSound> = emptyMap()
        private set
    var voices: Map<String, String> = emptyMap() // Ren's: id to name
        private set
    var shift: Map<String, Int> = emptyMap() // how much lower each of them sings, in half tones
        private set
    var scenes: Map<String, Map<String, Float>> = emptyMap() // how loud each layer of the music is
        private set
    var phrases: Map<String, Phrase> = emptyMap()
        private set
    var capsules: List<Capsule> = emptyList()
        private set
    var say: Map<String, List<String>> = emptyMap() // Daifuku's lines picked by chance
        private set
    var own = 0 // so many of the facts belong to lessons, the first ones
        private set
    var stories: List<Story> = emptyList()
        private set
    var goal = 3000 // the words of anime level: every lesson known
        private set
    var words: Map<String, Word> = emptyMap() // in the order they come
        private set
    var wordsOf: Map<String, List<Pair<String, Int>>> = emptyMap() // a phrase's words, and the piece each is in
        private set
    var units: List<Story> = emptyList() // the parts of the way: after each comes a test of all its lessons
        private set
    var redo: Map<String, String> = emptyMap() // a phrase that keeps going wrong: what the cat says of its lesson
        private set
    var streak: Map<String, String> = emptyMap()
        private set
    var gaps: List<Int> = emptyList()
        private set
    var lessons: List<Lesson> = emptyList()
        private set
    var questions: List<String> = emptyList() // "Question one."
        private set
    var points: Map<String, String> = emptyMap() // the sum said out loud, "160"
        private set
    var scores: Map<String, String> = emptyMap() // one answer's, "80"
        private set
    var mine: Map<String, List<String>> = emptyMap() // each phrase: said from memory; not yet
        private set
    var know: Map<String, String> = emptyMap() // what the big quiz found, "5/7"
        private set
    var ranks: List<Rank> = emptyList()
        private set
    var facts: List<Fact> = emptyList()
        private set

    fun rank(points: Int): Rank? = ranks.lastOrNull { it.from <= points }

    @Volatile var ready = false
        private set

    // The name a piece goes by wherever it is said: the first phrase that has it.
    fun named(key: String, i: Int): String {
        val ja = phrases.getValue(key).let { it.parts[it.chunk(i)].ja }
        for ((k, p) in phrases) for (c in p.chunks) if (p.parts[c].ja == ja) return "$k/$c"
        return "$key/$i"
    }

    private fun JSONArray.ints() = List(length()) { getInt(it) }
    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun <T> JSONArray.rows(f: JSONArray.() -> T): List<T> = List(length()) { getJSONArray(it).f() }
    private fun <T> JSONObject.map(f: JSONObject.(String) -> T): Map<String, T> {
        val m = LinkedHashMap<String, T>()
        for (k in keys()) m[k] = f(k)
        return m
    }

    private fun sounds(o: JSONObject) = o.map { k ->
        val a = getJSONArray(k)
        KiriSound(k, a.getString(0), a.getDouble(1), a.getDouble(2).toFloat(), a.optDouble(3, 0.0), a.optInt(4))
    }

    @Synchronized
    fun load(c: Context) {
        if (ready) return
        val b = JSONObject(c.assets.open("kiri/kiri.json").bufferedReader().use { it.readText() })
        loopFrames = b.getInt("loopFrames")
        loops = sounds(b.getJSONObject("loops"))
        sfx = sounds(b.getJSONObject("sfx"))
        said = sounds(b.getJSONObject("said"))
        sung = sounds(b.getJSONObject("sung"))
        voices = b.getJSONObject("voices").map { getString(it) }
        shift = b.getJSONObject("shift").map { getInt(it) }
        scenes = b.getJSONObject("scenes").map { name -> getJSONObject(name).map { getDouble(it).toFloat() } }
        phrases = b.getJSONObject("phrases").map { k ->
            val p = getJSONObject(k)
            val beats = p.getJSONArray("beats")
            Phrase(k, p.getString("ja"), p.getString("ro"), p.getString("en"), List(beats.length()) { beats.getInt(it) },
                p.getJSONArray("parts").rows { Part(getString(0), getString(1), getString(2), getString(3), getString(4), getJSONArray(5).ints()) },
                p.optJSONArray("join")?.rows { ints() } ?: emptyList(),
                p.getJSONArray("sits").rows { getString(0) to getString(1) }, p.getString("ask"), p.getString("remind"),
                p.getString("note"), p.optString("over").ifEmpty { null }, p.getJSONArray("means").rows { strings() },
                p.getJSONArray("tune").ints(), p.getJSONArray("curve").let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }, p.getJSONArray("whole").strings(), p.optString("who", "ren"), p.optJSONArray("quiet")?.ints() ?: emptyList())
        }
        capsules = b.getJSONArray("capsules").rows { Capsule(getString(0), getInt(1), getString(2), getString(3)) }
        say = b.getJSONObject("say").map { getJSONArray(it).strings() }
        streak = b.getJSONObject("streak").map { getString(it) }
        redo = b.getJSONObject("redo").map { getString(it) }
        own = b.getInt("own")
        fun lists(k: String) = b.getJSONArray(k).let { a -> List(a.length()) { i -> a.getJSONObject(i).let { Story(it.getString("title"), it.getJSONArray("keys").strings()) } } }
        stories = lists("stories")
        units = lists("units")
        gaps = b.getJSONArray("gaps").let { a -> List(a.length()) { a.getInt(it) } }
        lessons = b.getJSONArray("lessons").let { a -> List(a.length()) { i -> a.getJSONObject(i).let { Lesson(it.getString("title"), it.getString("key"), it.optInt("fact", -1).takeIf { n -> n >= 0 }, it.getJSONArray("steps")) } } }
        goal = b.optInt("goal", 3000)
        val w = LinkedHashMap<String, Word>()
        wordsOf = lessons.associate { l ->
            l.key to (b.getJSONObject("phrases").getJSONObject(l.key).optJSONArray("words")?.rows { getString(0).also { w.putIfAbsent(it, Word(it, getString(1), getString(2))) } to getInt(3) } ?: emptyList())
        }
        words = w
        questions = b.getJSONArray("questions").strings()
        points = b.getJSONObject("points").map { getString(it) }
        scores = b.getJSONObject("scores").map { getString(it) }
        mine = b.getJSONObject("mine").map { getJSONArray(it).strings() }
        know = b.getJSONObject("know").map { getString(it) }
        ranks = b.getJSONArray("ranks").rows { Rank(getInt(0), getString(1), getString(2)) }
        facts = b.getJSONArray("facts").rows { Fact(getString(0), getJSONArray(1).strings()) }
        check(b.getInt("bpm") == (60 / BEAT).toInt()) { "the book's music has another tempo" }
        ready = true
    }
}

// What the player has heard, on which days, and what Back and Next said about it. One small file.
object KiriState {
    // tries, good, best: said out loud and graded (best: the stars, 1 to 3). quiz: what the last big quiz found, 1 known,
    // 0 not yet, -1 not asked. own: on how many days it was said right from memory, at the first try.
    class Phrase(val days: Map<String, Int>, val back: Int, val next: Int, val tries: Int, val good: Int, val best: Int, val quiz: Int, val own: Int) {
        val times get() = days.values.sum()
    }

    const val OWN = 3 // so many days from memory, and it is yours
    const val PRIZE = 70 // a drive's average that earns a capsule

    private var j = JSONObject()
    private var file: File? = null
    @Volatile var version = 0 // changes when anything here does
        private set

    @Synchronized
    fun open(c: Context) {
        if (file != null) return
        val f = File(c.filesDir, "kiri.json")
        if (f.exists()) runCatching { j = JSONObject(f.readText()) }.onFailure {
            Log.w(ScouterService.TAG, "kiri: the progress file cannot be read (${it.message}): kept as kiri.bad.json")
            f.renameTo(File(c.filesDir, "kiri.bad.json"))
        }
        // The first version's episodes taught two phrases at once: the small lessons start at the first one. Prizes,
        // points and choices stay.
        if (j.optInt("v") < 2) for (k in listOf("phrases", "drives", "episodes", "told")) j.remove(k)
        // Points were handed out for listening, finishing and luck: they are counted again, for what was said right only.
        if (j.optInt("v") < 4) {
            val p = obj(j, "phrases")
            j.put("light", p.keys().asSequence().map { p.getJSONObject(it) }.sumOf { 60 * it.optInt("good") })
            for (k in listOf("rules", "pieces")) j.remove(k)
        }
        // Lessons were counted; now there are stories between them, and each is known by its phrase.
        if (j.optInt("v") < 5) {
            val old = listOf("wait", "moment", "fine", "sorry", "certainly", "again", "waited")
            val out = (j.optJSONArray("skipped") ?: JSONArray()).let { a -> List(a.length()) { a.getInt(it) } }
            val done = old.take(j.optInt("lessons"))
            j.put("done", JSONArray(done.filterIndexed { i, _ -> i !in out })).put("skipped", JSONArray(done.filterIndexed { i, _ -> i in out }))
            old.getOrNull(if (j.has("last")) j.optInt("last") else done.size - 1)?.let { j.put("last", it) } ?: j.remove("last")
            j.remove("lessons")
        }
        // Pressing Next through a lesson used to count as playing it: those without a trace of it are not ticked any more.
        if (j.optInt("v") < 6) {
            val all = strings("done")
            val taken = list("quizzes").let { a -> List(a.length()) { a.getJSONObject(it).optString("of") } }
            val pieces = obj(j, "pieces").let { o -> o.keys().asSequence().filter { o.getJSONObject(it).optInt("tries") > 0 }.map { it.substringBefore('/') }.toSet() }
            val kept = all.filter { k ->
                val p = obj(j, "phrases").optJSONObject(k)
                val days = p?.optJSONObject("days")?.let { x -> x.keys().asSequence().map { x.getInt(it) }.toList() }.orEmpty()
                KiriWay.trace((p?.optInt("tries") ?: 0) + if (k in pieces) 1 else 0, taken.count { it == k }, days.sum(), days.size)
            }
            j.put("done", JSONArray(kept))
            (j.optString("last").takeIf { it in kept } ?: kept.lastOrNull())?.let { j.put("at", it).put("passed", true) }
            if (kept.size < all.size) Log.i(ScouterService.TAG, "kiri: ${all.size - kept.size} lessons were only skipped through: not ticked any more")
        }
        j.put("v", 6)
        file = f
    }

    @Synchronized
    fun save() {
        val f = file ?: return
        val tmp = File(f.path + ".tmp")
        runCatching {
            tmp.writeText(j.toString())
            if (!tmp.renameTo(f)) error("rename")
        }.onFailure { Log.w(ScouterService.TAG, "kiri: progress not saved: ${it.message}") }
    }

    private fun obj(o: JSONObject, k: String) = o.optJSONObject(k) ?: JSONObject().also { o.put(k, it) }
    private fun list(k: String) = j.optJSONArray(k) ?: JSONArray().also { j.put(k, it) }
    private fun strings(k: String) = list(k).let { a -> List(a.length()) { a.getString(it) } }
    private fun phraseJson(key: String) = obj(obj(j, "phrases"), key)

    private fun keep(k: String, v: Any) {
        j.put(k, v)
        version++
        save()
    }

    val drives: Int
        @Synchronized get() = j.optInt("drives") // finished
    private val done: List<String> // the lessons played to their end, by their phrase
        get() = strings("done")
    private val skipped: List<String> // those left out with the button: not learned, still there to play
        get() = strings("skipped")

    val learned: Int // the lanterns lit
        @Synchronized get() = done.size
    val place: Int // the lesson begun last, picked or in its turn: what is asked, and what comes next, goes by it; -1: none yet
        @Synchronized get() = KiriBook.lessons.indexOfFirst { it.key == j.optString("at") }
    val new: Int // what comes next: the lesson after that one, or the test of its part; at the end those left out; then practice
        @Synchronized get() = KiriWay.next(place, j.optBoolean("passed"), KiriBook.lessons.size, played, parts, tested).let { it.lesson ?: it.test?.let { n -> KiriDrive.TEST - n } ?: KiriDrive.PRACTICE }

    private val parts: List<IntRange> // the lessons of each part, by their place
        get() = KiriBook.units.map { u -> u.keys.map { k -> KiriBook.lessons.indexOfFirst { it.key == k } }.let { it.min()..it.max() } }
    private val tested: List<Int>
        get() = KiriBook.units.indices.filter { unit(it) in strings("tested") }
    private fun unit(n: Int) = "unit$n"

    // The lesson is the last one of its part: its test comes next.
    @Synchronized
    fun lastOfPart(lesson: Int): Boolean {
        val n = parts.indexOfFirst { it.last == lesson }
        return n >= 0 && KiriWay.testDue(n, played + lesson, parts, tested)
    }

    val lastLesson: Int // the one Back and "Repeat lesson" play; -1: none yet
        @Synchronized get() = KiriBook.lessons.indexOfFirst { it.key == j.optString("last") }

    @Synchronized
    fun knows(lesson: Int) = KiriBook.lessons.getOrNull(lesson)?.key in done

    @Synchronized
    fun skip(lesson: Int) {
        if (lesson in KiriDrive.TESTS) KiriBook.units.indices.firstOrNull { KiriDrive.TEST - it == lesson }?.let { if (unit(it) !in strings("tested")) list("tested").put(unit(it)) }
        val k = KiriBook.lessons.getOrNull(lesson)?.key ?: return
        j.put("passed", true)
        if (k !in done && k !in skipped) list("skipped").put(k)
        version++
        save()
    }

    // The phrases to practice and to ask for: of the lessons played to their end, never of one that was left, and none
    // behind that place (the one the player is at). Never none.
    @Synchronized
    fun met(upTo: Int = place): List<String> = KiriWay.within(played, upTo).ifEmpty { listOf(0) }.map { KiriBook.lessons[it].key }

    val light: Int
        @Synchronized get() = j.optInt("light") // the points
    val prizes: List<String>
        @Synchronized get() = strings("prizes")

    var voice: String
        @Synchronized get() = j.optString("voice", "11")
        @Synchronized set(v) = keep("voice", v)
    var level: String // the rewards: calm, arcade, pachinko
        @Synchronized get() = j.optString("level", "arcade")
        @Synchronized set(v) = keep("level", v)
    var music: String // under the voices: soft, medium, loud
        @Synchronized get() = j.optString("music", "soft")
        @Synchronized set(v) = keep("music", v)
    var pace: String // the whole show, music and all: slow, easy, normal, fast
        @Synchronized get() = j.optString("pace", "easy")
        @Synchronized set(v) = keep("pace", v)
    var little: Boolean // stops after each drive
        @Synchronized get() = j.optBoolean("little", true)
        @Synchronized set(v) = keep("little", v)
    var told: Boolean // the rules were shown once
        @Synchronized get() = j.optBoolean("told")
        @Synchronized set(v) = keep("told", v)
    var waits: Boolean // at every bell, until Next is pressed; else the show just goes on
        @Synchronized get() = j.optBoolean("waits", true)
        @Synchronized set(v) = keep("waits", v)
    var free: Boolean // hands-free: at the bell the ear opens by itself, no button
        @Synchronized get() = j.optBoolean("free")
        @Synchronized set(v) = keep("free", v)
    var rules: Boolean // what the points are for was said once
        @Synchronized get() = j.optBoolean("rules")
        @Synchronized set(v) = keep("rules", v)
    var words: Boolean
        @Synchronized get() = j.optBoolean("words", true)
        @Synchronized set(v) = keep("words", v)

    // Days in a row with a drive, up to today (or up to yesterday: today can still be added). No guilt, no reminders.
    @Synchronized
    fun streak(withToday: Boolean = false): Int {
        val days = strings("days").toSet()
        var d = LocalDate.now()
        var n = 0
        if (withToday || d.toString() in days) n++
        d = d.minusDays(1)
        while (d.toString() in days) {
            n++
            d = d.minusDays(1)
        }
        return n
    }

    val today: Boolean // a drive was finished today
        @Synchronized get() = LocalDate.now().toString() in strings("days")

    // What Play starts when nothing was asked for: a new lesson (or a test) when it is time for one; else practice, and
    // after a practice drive the songs, in turn.
    val auto: Int
        @Synchronized get() = if (readyForNew()) new else if (j.optBoolean("sing") && singable) KiriDrive.SINGS else KiriDrive.PRACTICE
    val singable: Boolean // two songs make a sing-along
        @Synchronized get() = met().size >= 2

    // A new phrase by itself: one a day, after a practice drive of the last one, and not while that one is still hard:
    // it was said from memory once, or three practice drives went by.
    @Synchronized
    fun readyForNew(): Boolean {
        if (new < 0) return new in KiriDrive.TESTS
        if (place >= 0 && !j.optBoolean("passed")) return true // left in the middle: that one again
        val last = KiriBook.lessons.getOrNull(lastLesson)?.key ?: return true
        if (last !in done) return true
        val p = phrase(last)
        val hard = p != null && (p.back >= 3 || p.tries > 0 && p.own == 0 && j.optInt("since") < 3)
        return !hard && j.optInt("since") >= 1 && LocalDate.now().toString() != j.optString("taught")
    }

    // The big quiz by itself: after every second lesson, and after the last one, once it has been practiced.
    @Synchronized
    fun readyForQuiz(): Boolean {
        val more = learned - j.optInt("quizzed")
        return learned >= 2 && j.optInt("since") >= 1 && (more >= 2 || more > 0 && learned >= KiriBook.lessons.size)
    }

    // What the last big quiz found: the phrases known, and those asked.
    @Synchronized
    fun quizzed(): Pair<List<String>, List<String>> {
        val asked = KiriBook.lessons.map { it.key }.filter { (phrase(it)?.quiz ?: -1) >= 0 }
        return asked.filter { phrase(it)?.quiz == 1 } to asked
    }

    @Synchronized
    fun found(key: String, known: Boolean) {
        phraseJson(key).put("quiz", if (known) 1 else 0)
        version++
    }

    val facts: List<String> // the true stories heard, by title
        @Synchronized get() = strings("facts")

    @Synchronized
    fun told(fact: String) {
        if (fact in facts) return
        list("facts").put(fact)
        version++
    }

    // The quizzes and tests taken: the day, of what (a lesson's phrase, "unit0" a part, "" everything), how many questions,
    // how many of them right, the points, what was missed, and whether it was played to its end: only then it has a grade.
    class Quiz(val day: LocalDate, val of: String, val right: Int, val asked: Int, val points: Int, val missed: List<String>, val whole: Boolean) {
        val test get() = of.startsWith("unit")
        val share get() = right.toFloat() / max(asked, 1)
        val grade get() = if (whole) KiriState.grade(right, asked) else "–"
        val title: String get() = if (of.isEmpty()) "Big quiz" else if (test) "Test: " + KiriBook.units.getOrNull(of.drop(4).toIntOrNull() ?: -1)?.title.orEmpty()
            else "Quiz: " + KiriBook.phrases[of]?.en.orEmpty().trimEnd('.')
    }

    fun grade(right: Int, asked: Int): String = (right * 100 / max(asked, 1)).let { if (it == 100) "A+" else if (it >= 85) "A" else if (it >= 70) "B" else if (it >= 50) "C" else "Not yet" }

    val quizzes: List<Quiz> // the newest first
        @Synchronized get() = list("quizzes").let { a ->
            List(a.length()) { i -> a.getJSONObject(a.length() - 1 - i).let { q ->
                Quiz(LocalDate.parse(q.getString("day")), q.optString("of"), q.getInt("right"), q.getInt("asked"), q.optInt("points"),
                    q.optJSONArray("missed")?.let { m -> List(m.length()) { m.getString(it) } } ?: emptyList(), q.optBoolean("whole", true))
            } }
        }

    // end: it was played to its end. One that was left before is kept too, for as far as it went, without a grade; of a
    // lesson only the whole quiz counts.
    @Synchronized
    fun quizTaken(d: KiriDrive, end: Boolean = false) {
        if (d.kept || d.results.isEmpty() || !end && !d.exam) return
        d.kept = true
        val of = if (d.lesson >= 0) KiriBook.lessons[d.lesson].key else if (d.lesson in KiriDrive.TESTS) unit(KiriDrive.TEST - d.lesson) else ""
        if (end && d.lesson in KiriDrive.TESTS && of !in strings("tested")) list("tested").put(of)
        val a = list("quizzes")
        a.put(JSONObject().put("day", LocalDate.now().toString()).put("of", of).put("right", d.results.values.count { it }).put("asked", if (end) d.outOf else d.results.size)
            .put("points", d.earned).put("whole", end).put("missed", JSONArray(d.results.filter { !it.value }.keys.toList())))
        while (a.length() > 200) a.remove(0)
        version++
        save()
    }

    // A phrase that went wrong so often since its lesson was played last that the lesson is worth playing again; or none.
    @Synchronized
    fun redo(): Int? = KiriWay.within(played, place).map { it to (obj(j, "phrases").optJSONObject(KiriBook.lessons[it].key)?.optInt("slips") ?: 0) }
        .filter { it.second >= OFTEN }.maxByOrNull { it.second }?.first

    @Synchronized
    fun begins(lesson: Int) {
        val k = KiriBook.lessons.getOrNull(lesson)?.key ?: return
        j.put("at", k).put("passed", false)
        if ((obj(j, "phrases").optJSONObject(k)?.optInt("slips") ?: 0) > 0) phraseJson(k).put("slips", 0)
        version++
    }

    @Synchronized
    fun slipped(key: String) {
        val p = phraseJson(key)
        p.put("slips", p.optInt("slips") + 1)
    }

    private const val OFTEN = 3

    // A debug build's test: so many lessons are learned, and the first one keeps going wrong.
    @Synchronized
    fun pretend(lessons: Int) {
        j.remove("skipped")
        j.put("done", JSONArray(KiriBook.lessons.take(lessons).map { it.key })).put("at", KiriBook.lessons[lessons - 1].key).put("passed", true)
        phraseJson(KiriBook.lessons[0].key).put("slips", OFTEN)
        version++
    }

    @Synchronized
    fun phrase(key: String): Phrase? {
        val p = obj(j, "phrases").optJSONObject(key) ?: return null
        val d = p.optJSONObject("days") ?: JSONObject()
        return Phrase(d.keys().asSequence().associateWith { d.getInt(it) }, p.optInt("back"), p.optInt("next"), p.optInt("tries"), p.optInt("good"), p.optInt("best"), p.optInt("quiz", -1), p.optJSONArray("own")?.length() ?: 0)
    }

    @Synchronized
    fun heard(key: String) {
        val d = obj(phraseJson(key), "days")
        val today = LocalDate.now().toString()
        d.put(today, d.optInt(today) + 1)
        version++
    }

    @Synchronized
    fun addLight(n: Int) {
        j.put("light", light + n)
        version++
    }

    // Back on a phrase: bring it round sooner, and it is not known after all. Next: it is known.
    @Synchronized
    fun back(key: String) {
        val p = phraseJson(key)
        p.put("back", p.optInt("back") + 1).put("next", max(p.optInt("next") - 2, 0))
        version++
    }

    @Synchronized
    fun knows(key: String) {
        val p = phraseJson(key)
        p.put("next", p.optInt("next") + 1).put("back", max(p.optInt("back") - 1, 0))
        version++
    }

    // Said right from memory, at the first try: on how many days now. A second time on one day does not count.
    @Synchronized
    fun own(key: String): Int {
        val p = phraseJson(key)
        val a = p.optJSONArray("own") ?: JSONArray().also { p.put("own", it) }
        val today = LocalDate.now().toString()
        if ((0 until a.length()).none { a.getString(it) == today }) a.put(today)
        confirm(key, null)
        version++
        return a.length()
    }

    // Pressed "It misheard me": counted, to be seen on the Progress page.
    @Synchronized
    fun misheard() {
        val today = LocalDate.now().toString()
        obj(j, "misheard").let { it.put(today, it.optInt(today) + 1) }
        version++
        save()
    }

    val misheards: Pair<Int, Int> // all, and today
        @Synchronized get() = obj(j, "misheard").let { o -> o.keys().asSequence().sumOf { o.getInt(it) } to o.optInt(LocalDate.now().toString()) }

    // ---- the way to anime: words known for sure (from memory, on two different days) and words met

    // Right from memory today: the words of the phrase, or of that piece of it.
    @Synchronized
    fun confirm(key: String, piece: Int?) {
        val p = KiriBook.phrases[key] ?: return
        val bits = p.bits(piece)
        val today = LocalDate.now().toString()
        for ((w, i) in KiriBook.wordsOf[key].orEmpty()) if (i in bits) {
            val a = obj(j, "sure").optJSONArray(w) ?: JSONArray().also { obj(j, "sure").put(w, it) }
            if ((0 until a.length()).none { a.getString(it) == today }) a.put(today)
        }
    }

    // The words of the lessons played.
    val wordsMet: List<String>
        @Synchronized get() = KiriBook.lessons.filter { it.key in done }.flatMap { l -> KiriBook.wordsOf[l.key].orEmpty().map { it.first } }.distinct()

    // Words right from memory on two different days, or in a phrase that was.
    val wordsSure: List<String>
        @Synchronized get() {
            val own = KiriBook.lessons.filter { (phrase(it.key)?.own ?: 0) >= 2 }.flatMap { l -> KiriBook.wordsOf[l.key].orEmpty().map { it.first } }.toSet()
            return KiriBook.words.keys.filter { it in own || (obj(j, "sure").optJSONArray(it)?.length() ?: 0) >= 2 }
        }

    fun allSure(key: String): Boolean = wordsSure.let { s -> KiriBook.wordsOf[key].orEmpty().all { it.first in s } }

    // The lessons played, by their place.
    val played: List<Int>
        @Synchronized get() = KiriBook.lessons.indices.filter { KiriBook.lessons[it].key in done }

    // The first day played; and day by day, the words met and the words sure.
    val first: LocalDate
        @Synchronized get() = strings("days").minOrNull()?.let { LocalDate.parse(it) } ?: LocalDate.now()

    val path: List<Triple<LocalDate, Int, Int>>
        @Synchronized get() = obj(j, "path").let { o -> o.keys().asSequence().sorted().map { d -> o.getJSONArray(d).let { Triple(LocalDate.parse(d), it.getInt(0), it.getInt(1)) } }.toList() }

    // A piece of a phrase, said by itself or as a part of it.
    @Synchronized
    fun piece(show: String, right: Boolean) {
        val x = obj(obj(j, "pieces"), show)
        x.put("tries", x.optInt("tries") + 1)
        if (right) x.put("good", x.optInt("good") + 1)
    }

    // Said and graded: show is the phrase ("wait") or the piece ("wait/1"), stars 0 (nothing heard) to 3.
    @Synchronized
    fun spoke(show: String, stars: Int) {
        val p = phraseJson(show.substringBefore('/'))
        p.put("tries", p.optInt("tries") + 1)
        if (stars >= 2) p.put("good", p.optInt("good") + 1)
        p.put("best", max(p.optInt("best"), stars))
        version++
        save()
    }

    // What goes wrong, until it does not: a phrase ("wait"), a piece ("wait/1"), or with a question mark what that means.
    // left: in so many drives it has still to be right at the first try; until then it comes back, in the same drive and in
    // the next ones. miss: how often it went wrong so far; what often did stays for longer.
    // lost: how many of the misses were an "I don't know".
    class Tricky(val id: String, val left: Int, val miss: Int, val lost: Int)

    @Synchronized
    fun tricky(): List<Tricky> = obj(j, "tricky").let { t -> t.keys().asSequence().map { k -> t.getJSONObject(k).let { Tricky(k, it.optInt("left"), it.optInt("miss"), it.optInt("lost")) } } }
        .filter { it.left > 0 && !quiet(it.id) }.sortedWith(compareByDescending<Tricky> { it.left }.thenByDescending { it.miss }).toList()

    private fun quiet(id: String) = id.trimEnd('?').substringAfter('/', "").toIntOrNull()?.let { it in KiriBook.phrases[id.substringBefore('/')]?.quiet.orEmpty() } == true

    // What of it may come back in that drive: only of lessons played to their end, and none behind that place.
    @Synchronized
    fun tricky(upTo: Int): List<Tricky> = tricky().filter { x ->
        val of = KiriBook.lessons.indexOfFirst { it.key == x.id.trimEnd('?').substringBefore('/') }
        knows(of) && of <= upTo
    }

    // The pieces the lessons up to that place have explained, as they are written.
    @Synchronized
    fun told(upTo: Int): Set<String> = KiriWay.within(played, upTo).flatMap { l -> KiriBook.phrases[KiriBook.lessons[l].key]?.parts.orEmpty().map { it.ja } }.toSet()

    @Synchronized
    fun left(id: String): Int = obj(j, "tricky").optJSONObject(id)?.optInt("left") ?: 0

    @Synchronized
    fun missed(id: String, lost: Boolean = false): Int {
        val x = obj(obj(j, "tricky"), id)
        if (lost) x.put("lost", x.optInt("lost") + 1)
        val miss = x.optInt("miss") + 1
        val left = min(if (x.optInt("left") > 0) x.optInt("left") + 1 else if (miss > 3) 3 else 2, 3)
        x.put("miss", miss).put("left", left)
        version++
        save()
        return left
    }

    // Right at the first try, without help; a drive counts once. How often it still has to be; -1: it was not tricky.
    @Synchronized
    fun caught(id: String): Int {
        val x = obj(j, "tricky").optJSONObject(id)?.takeIf { it.optInt("left") > 0 } ?: return -1
        x.put("left", x.optInt("left") - 1)
        version++
        return x.optInt("left")
    }

    // All that is tricky about a phrase.
    @Synchronized
    fun trouble(p: KiriBook.Phrase): Int = (p.chunks.map { KiriBook.named(p.key, it) } + p.key).sumOf { left(it) + left("$it?") }

    // The piece of a phrase that goes wrong most when it is said; null: none does.
    @Synchronized
    fun weak(key: String, pieces: List<Int>): Int? = pieces.filter { left(KiriBook.named(key, it)) > 0 }.maxByOrNull { left(KiriBook.named(key, it)) } ?: pieces.mapNotNull { i ->
        val x = obj(j, "pieces").optJSONObject("$key/$i") ?: return@mapNotNull null
        i to (x.optInt("good") + 1f) / (x.optInt("tries") + 2f)
    }.filter { it.second < 0.5f }.minByOrNull { it.second }?.first

    @Synchronized
    fun won(prize: String) {
        if (prize in prizes) return
        list("prizes").put(prize)
        version++
    }

    @Synchronized
    fun finished(d: KiriDrive) {
        if (d.counted) return
        d.counted = true
        quizTaken(d, true)
        val today = LocalDate.now().toString()
        j.put("drives", max(drives, d.n))
        if (today !in strings("days")) list("days").put(today)
        d.results.filter { it.value }.keys.forEach { id -> confirm(id.substringBefore('/').removeSuffix("?"), id.substringAfter('/', "").removeSuffix("?").toIntOrNull()) }
        if (d.lesson == KiriDrive.PRACTICE || d.lesson == KiriDrive.SINGS) j.put("sing", d.lesson == KiriDrive.PRACTICE)
        if (d.lesson == KiriDrive.SINGS) { // only heard: it says nothing about what is known, or when it is due
        } else if (d.lesson >= 0) {
            val k = KiriBook.lessons[d.lesson].key
            if (k !in done && d.played) {
                list("done").put(k)
                j.put("taught", today).put("since", 0)
            }
            if (d.played) list("skipped").let { a -> (a.length() - 1 downTo 0).forEach { if (a.getString(it) == k) a.remove(it) } }
            if (k == j.optString("at")) j.put("passed", true)
            j.put("last", k)
            Log.i(ScouterService.TAG, "kiri: lesson ${d.lesson + 1} ${if (d.played) "played" else "only skipped through"}: ${(d.share * 100).toInt()}% heard, ${d.passedOver} of ${d.bells} questions passed over")
        } else {
            if (d.lesson == KiriDrive.QUIZZES) j.put("quizzed", learned)
            j.put("since", j.optInt("since") + 1)
            for ((k, n) in d.heard) if (n >= 3) { // a Back is answered once the phrase has come round again
                val p = phraseJson(k)
                p.put("back", max(p.optInt("back") - 2, 0))
            }
        }
        obj(j, "path").put(today, JSONArray(listOf(wordsMet.size, wordsSure.size)))
        d.prize?.let { won(it) }
        version++
        save()
    }
}

// lesson: which one, or PRACTICE. last: the show stops after it. host, aside: not a drive but a moment away from one
// (the player says something, the cat answers): the mixer plays it like any other, then goes back to the host.
class KiriDrive(val n: Int, val lesson: Int, val last: Boolean, seed: Long = System.nanoTime(), val host: KiriDrive? = null, aside: (KiriDrive.() -> Unit)? = null) {
    class Event(val at: Double, val sound: KiriSound, val gain: Float, val pan: Float, val voice: Boolean) {
        val from = (at * KiriBook.RATE).toLong()
        val to = from + (sound.seconds * KiriBook.RATE).toLong() + 2400
    }

    // key: a phrase said here. show: the phrase ("wait") or the piece ("wait/1") to put on the screen. mode: what you
    // do meanwhile.
    class Cue(val at: Double, val who: String, val text: String, val key: String?, val show: String?, val mode: Int)

    // What the player is to say: show, a phrase or a piece; mode, what kind of question it answers; line, the line the
    // drive goes on with afterwards (the answer); start, the line the question begins with; hint, Ren has only just said it.
    class Ask(val show: String, val mode: Int, val line: Int, val start: Int, val hint: Boolean) {
        val key get() = show.substringBefore('/')
        val piece get() = show.substringAfter('/', "").toIntOrNull()
    }

    class Mark(val at: Double, val read: String, val n: Int) // a note of the tune: the syllable of what it belongs to
    class Ring(val at: Double, val piece: Int) // a piece was right, while the rest is still being sung

    class Turn(val at: Double, val layers: Map<String, Float>, val fade: Double)
    class Fire(val at: Double, val level: Float)

    private val rng = Random(seed)
    private val book = KiriBook
    private val ren = "ren" + KiriState.voice.let { if (it in book.voices) it else "11" }
    private val low = KiriBook.shift[ren.drop(3)] ?: 0
    private val casino = mapOf("calm" to 0.4f, "pachinko" to 1.15f)[KiriState.level] ?: 0.75f
    private val shiny = KiriState.level == "pachinko"

    val events = ArrayList<Event>()
    val cues = ArrayList<Cue>()
    val marks = ArrayList<Mark>()
    val turns = ArrayList<Turn>()
    val fires = ArrayList<Fire>()
    val parts = ArrayList<Double>() // where a scene starts: two quick Nexts go there
    val heard = LinkedHashMap<String, Int>()
    val title: String = titleOf(lesson)
    var prize: String? = null
        private set
    @Volatile var counted = false // KiriState has it
    @Volatile var over = false // an aside: played to its end
    @Volatile var reviewed = lesson == SINGS // the cat has said how the speaking went (nothing is asked in a sing-along)
    @Volatile var asked = 0 // answers in this drive
    @Volatile var earned = 0 // the points for them
    val average get() = if (asked == 0) 0 else earned / asked
    val moved = HashSet<String>() // phrases whose next day the grades have changed already
    val pending = LinkedHashMap<String, Double>() // what went wrong, and when: it is asked again in a while
    val slipped = HashSet<String>() // all that went wrong today
    val caught = HashSet<String>() // what was right at the first try: it counts once
    val brought = HashMap<String, Int>() // asked again, so often
    @Volatile var olds = 0 // from other drives, so many
    val mine = LinkedHashMap<String, Boolean>() // each phrase asked for: was it said from memory?
    @Volatile var deaf = false // the microphone gave nothing
    val results = LinkedHashMap<String, Boolean>() // the big quiz: each question answered, by its name in the tricky list, and whether it counted
    var kept = false // and it is in the list of quizzes
    var questions = 0 // so many there are
        private set
    val excused = mutableSetOf<String>() // "It misheard me": left out
    val outOf get() = max(questions - excused.size, results.size) // the grade is of so many
    var quizAt = -1.0 // a lesson: its quiz begins there
        private set
    val exam get() = lesson == QUIZZES || lesson in TESTS // nothing but questions
    var fact: String? = null // the true story told in it
    var hana = false // Hana talks in it: she is on the stage
        private set
    var signOff = -1.0 // where the last line begins
        private set
    var missing = 0 // lines the book has no sound for (a check looks at this)
        private set
    val seconds: Double

    private var t = 0.0
    private var run = 0
    private val sits = HashMap<String, ArrayDeque<Pair<String, String>>>()
    private val hard = HashSet<String>()
    private var recapped = false // something from before was explained: said once

    // The last lesson it may ask about, whatever was played: a lesson's own place; a test's or a story's end; else the
    // place the player is at. before: what a lesson may ask about besides itself.
    val reach: Int = when {
        lesson >= 0 -> lesson
        lesson in TESTS -> placeOf(book.units[TEST - lesson].keys)
        lesson in STORIES -> placeOf(book.stories[STORY - lesson].keys)
        else -> KiriState.place
    }
    val before get() = if (lesson >= 0) lesson - 1 else reach
    private fun placeOf(keys: List<String>) = keys.maxOf { k -> book.lessons.indexOfFirst { it.key == k } }

    // What of it was heard, second by second: a lesson that was only skipped through is not a lesson played.
    private val ears = java.util.BitSet()
    var passedOver = 0 // questions skipped with Next
    fun hears(from: Double, to: Double = from) = ears.set(max(from, 0.0).toInt(), max(to, from).toInt() + 1)
    val bells get() = cues.count { it.text == YOURS }
    val share get() = max(signOff, 1.0).toInt().let { ears.get(0, it).cardinality().toDouble() / it }
    val played get() = KiriWay.played(share, bells, passedOver)
    private val known: List<String>

    init {
        if (aside != null) {
            known = emptyList()
            aside(this)
        } else {
            known = knownNow()
            whole()
        }
        seconds = t + if (aside != null) 0.05 else 1.6 * BEAT
        events.sortBy { it.from }
        cues.sortBy { it.at }
        turns.sortBy { it.at }
    }

    private fun knownNow(): List<String> {
        val met = if (lesson < 0) KiriState.met(reach) else KiriWay.within(KiriState.played, before).map { book.lessons[it].key } // picked from the list, it may be the first one ever
        val inside = met.mapNotNull { book.phrases.getValue(it).over }
        return met.filter { it !in inside }
    }

    private fun whole() {
        scene("sneak", 0.0, 1.2)
        cue("snd", STATION)
        fx("tune_in", gain = 0.8f)
        t = 2 * BEAT
        if (!KiriState.today) book.streak[KiriState.streak(withToday = true).toString()]?.let { cat(it) }
        if (KiriPlayer.onward) one("onward")
        if (lesson >= 0) play(book.lessons[lesson].steps) else if (lesson == QUIZZES) exam(KiriState.met(reach), "exam")
        else if (lesson in TESTS) exam(book.units[TEST - lesson].keys.filter { it in KiriState.met(reach) }.ifEmpty { KiriState.met(reach) }, "test") else if (lesson in STORIES) retell(STORY - lesson) else if (lesson == SINGS) concert() else practice()
        snap(BEAT)
        scene("off", t, 1.5 * BEAT)
        fx("lift", t, 0.6f)
    }

    // ---- time

    private fun snap(step: Double) {
        t = ceil(t / step - 1e-6) * step
    }

    // To the next bar; a longer wait is filled by the drums.
    private fun bar() {
        val from = t
        snap(BAR)
        if (t - from < 0.3) t += BAR
        val long = t - from >= 2 * BEAT
        fx(if (long) "fill" else "lift", t - (if (long) 2 * BEAT else BEAT), 0.6f)
    }

    // ---- parts

    private fun line(who: String, text: String, speed: String = KiriBook.CAT): KiriSound? {
        val s = book.said["${if (who == "ren") ren else who}|$speed|$text"]
        if (s == null) {
            missing++
            Log.w(ScouterService.TAG, "kiri: no sound for $who $speed $text")
        }
        return s
    }

    private fun put(s: KiriSound?, gain: Float, at: Double = t): Double {
        if (s == null) return 0.5
        events += Event(max(at, 0.0), s, gain, 0f, true)
        return s.seconds
    }

    private fun fx(name: String, at: Double = t, gain: Float = 1f) {
        val s = book.sfx[name]
        if (s == null) {
            missing++
            return
        }
        val money = name == "coins" || name == "cascade" || name == "jackpot" || name == "tick" || name.startsWith("reveal")
        events += Event(max(at, 0.0), s, if (money) gain * casino else gain, 0f, false)
    }

    // A right answer, or a phrase well heard: two notes up, each one in a row a step higher.
    private fun yes(at: Double = t, gain: Float = 0.6f) {
        run = min(run + 1, 15)
        fx("yes_%02d".format(java.util.Locale.ROOT, run), at, gain)
        if (shiny) fx("coins", at + SIX, 0.3f)
    }

    private fun cue(who: String, text: String, key: String? = null, at: Double = t, show: String? = key, mode: Int = LISTEN) {
        cues += Cue(max(at, 0.0), who, text, key, show, mode)
        if (key != null) heard[key] = (heard[key] ?: 0) + 1
    }

    private fun scene(name: String, at: Double = Double.NaN, fade: Double = BEAT) {
        if (at.isNaN() && name != "along" && name != "sneak") {
            if (parts.isNotEmpty() && name == "walk") { // a longer breath: something new begins
                t += BEAT
                snap(BEAT)
            }
            parts += t
        }
        turns += Turn(if (at.isNaN()) t else at, book.scenes[name] ?: emptyMap(), fade)
    }

    private fun phrase(key: String) = book.phrases.getValue(key)
    private fun piece(key: String, i: Int) = phrase(key).parts[i]
    private fun <T> pick(l: List<T>) = l[rng.nextInt(l.size)]

    // ---- lines

    // Every line has quiet after it: half a second after the cat's, longer after the Japanese, so it can sink in.
    private fun speak(who: String, text: String, speed: String = if (who == "ren") KiriBook.FULL else KiriBook.CAT,
                      key: String? = null, show: String? = key, mode: Int = LISTEN) {
        val s = line(who, text, speed)
        if (who == "hana") hana = true
        snap(SIX)
        cue(who, text, key, show = show, mode = mode)
        t += put(s, 1f) + if (who == "cat") 0.5 else 0.9
    }

    private fun cat(text: String, show: String? = null, mode: Int = LISTEN) = speak("cat", text, show = show, mode = mode)
    private fun one(what: String, show: String? = null, mode: Int = LISTEN) = cat(pick(book.say.getValue(what)), show, mode)
    private fun say(key: String, speed: String = KiriBook.FULL, mode: Int = LISTEN) = speak(phrase(key).who, phrase(key).ja, speed, key, mode = mode)
    private fun part(key: String, i: Int, speed: String = KiriBook.FULL, mode: Int = LISTEN) =
        speak(phrase(key).who, piece(key, i).ja + "。", speed, show = "$key/$i", mode = mode)

    // The bell, and a gap that is yours. Just before it Vox takes over, and waits for Next (OPEN; KiriPlayer.tick).
    private fun yourTurn(show: String?, beats: Int = 6, mode: Int = TURN, text: String = YOURS) {
        snap(2 * SIX)
        if (text == YOURS) cue("snd", OPEN, at = t - 0.15, show = show, mode = mode)
        cue("snd", text, show = show, mode = mode)
        fx("cue", gain = 0.8f)
        t += beats * BEAT
    }

    // What to say, always in the same words.
    private fun prompt(key: String, mode: Int) = cat("In Japanese, say: ${phrase(key).ask}.", key, mode)

    // Beats to think and say the whole phrase in: more for a longer one.
    private fun room(key: String) = ceil((2.2 + 0.35 * phrase(key).sounds) / BEAT).toInt()

    // ---- on the beat: Ren chants it, then you do

    // The tune without words, a note for each syllable. good: of these syllables it rings, the others are only tapped.
    private fun guide(key: String, i: Int?, slow: Boolean, gain: Float, step: Double = SIX, good: ((Int) -> Boolean)? = null): Double {
        val p = phrase(key)
        var at = t
        for ((n, x) in p.syllables(i).withIndex()) {
            if (good == null || good(n)) fx("${if (good == null) "note" else "hit"}_${74 + x.second + low}", at, gain) else fx("tick", at, gain)
            marks += Mark(at, p.read(i), n)
            at += x.first * step * if (slow) 2 else 1
        }
        return at - t
    }

    // One time round, in whole bars, with room to breathe.
    private fun round(key: String, i: Int?, slow: Boolean) = if (slow && phrase(key).syllables(i).sumOf { it.first } > 7) 2 * BAR else BAR

    // What was said, played back twice as fast: what was right rings out.
    private fun echo(ask: Ask, good: Collection<Int>): Double {
        val p = phrase(ask.key)
        val of = p.bits(ask.piece).flatMap { b -> p.parts[b].beats.map { b } }
        return guide(ask.key, ask.piece, false, 0.7f, SIX / 2) { of[it] in good }
    }

    // A piece, or the whole phrase, on the bar, with its tune.
    private fun beat(key: String, i: Int? = null, slow: Boolean = false, times: Int = 2, mode: Int = if (i == null) ALONG else TAP) {
        bar()
        scene("along")
        val text = if (i == null) phrase(key).ja.trimEnd('。') else piece(key, i).ja
        val s = book.sung["$ren|${if (i == null) (if (slow) "slow|" else "") else if (slow) "tap|" else "quick|"}$text"]
        if (s == null) missing++
        repeat(times) {
            cue("ren", if (i == null) phrase(key).ja else text, if (i == null) key else null, show = if (i == null) key else "$key/$i", mode = mode)
            if (s != null) put(s, 1f, t - s.lead)
            guide(key, i, slow, 0.4f)
            t += round(key, i, slow)
        }
    }

    // What a piece means and how it sounds; then chanted slowly, and a little faster, and each time it is your turn.
    private fun explain(key: String, i: Int) {
        val show = "$key/$i"
        part(key, i, KiriBook.SLOW)
        cat(piece(key, i).says, show)
        cat("It sounds like: ${piece(key, i).sounds}.", show)
        for (slow in listOf(true, false)) {
            one(if (slow) "slow" else "fast", show)
            beat(key, i, slow)
            yourTurn(show, 4, if (slow) SLOWLY else TURN)
        }
    }

    // A bit of a long one: what it is, how it sounds, chanted slowly; then it is your turn.
    private fun bit(key: String, i: Int) {
        val show = "$key/$i"
        part(key, i, KiriBook.SLOW)
        cat(piece(key, i).says, show)
        cat("It sounds like: ${piece(key, i).sounds}.", show)
        one("slow", show)
        beat(key, i, true)
        yourTurn(show, 4, SLOWLY)
    }

    // A piece from an earlier lesson: only when that one was not played (this one was picked from the list), or when it goes
    // a little differently here. Nothing is ever asked that was not told.
    private fun recap(key: String, i: Int) {
        if (piece(key, i).ja in KiriState.told(before)) return
        scene("walk")
        if (!recapped) one("recap", "$key/$i")
        recapped = true
        bit(key, i)
    }

    // Its bits put together: slowly, then faster; then it is your turn.
    private fun join(key: String, i: Int) {
        val show = "$key/$i"
        cat(piece(key, i).says, show)
        one("join", show)
        beat(key, i, true, 1)
        beat(key, i, false, 1)
        yourTurn(show, 5)
    }

    private fun solo(key: String) {
        beat(key, times = 1)
        yourTurn(key, room(key))
    }

    // ---- the questions: what to do in plain words, the bell, then the answer

    // What does this mean?
    private fun mean(key: String, i: Int) {
        val show = "$key/$i"
        one("what", show, MEAN)
        part(key, i, KiriBook.EVEN, mode = MEAN)
        yourTurn(show, 5, MEAN)
        cat(piece(key, i).en.replaceFirstChar { it.uppercaseChar() } + ".", show)
    }

    // How do you say this?
    private fun how(key: String, i: Int) {
        cat("In Japanese, say: ${piece(key, i).en}.", "$key/$i", HOW)
        yourTurn("$key/$i", 5, HOW)
        beat(key, i, times = 1)
        scene("walk")
    }

    // One piece: the one that went wrong when it was said, once; else any.
    private fun ask(key: String) {
        val weak = KiriState.weak(key, phrase(key).askable)?.takeIf { hard.add("$key/$it") }
        val lost = phrase(key).askable.firstOrNull { KiriState.left(KiriBook.named(key, it) + "?") > 0 && hard.add("$key/$it?") } // what it means
        val i = weak ?: lost ?: pick(phrase(key).askable)
        if (weak == null && (lost != null || rng.nextBoolean())) mean(key, i) else how(key, i)
    }

    // Something happens, the cat says what to say, you say it, then Ren does. Never the same one twice in a drive.
    private fun sit(key: String) {
        val left = sits.getOrPut(key) { ArrayDeque() }
        if (left.isEmpty()) left.addAll(phrase(key).sits.shuffled(rng))
        val (what, joke) = left.removeFirst()
        one("picture", key, QUIZ) // a new scene: nobody should wonder whether it was missed before
        act(key, what, joke)
    }

    private fun act(key: String, what: String, joke: String) {
        cat(what, key, QUIZ)
        prompt(key, QUIZ)
        yourTurn(key, room(key), QUIZ)
        say(key)
        cat(joke)
    }

    // Asked before it is heard: what is still there? Then Ren says it, and the cat says what it was.
    private fun recall(key: String) {
        prompt(key, HOW)
        yourTurn(key, room(key), HOW)
        beat(key, times = 1)
        t += BEAT
        snap(BEAT)
        scene("walk", t) // not a new part: nothing comes between it and what it was
        cat(phrase(key).remind, key)
    }

    // One true thing about Japan: the lesson's own, or (in practice) the next one not told yet.
    private fun story(n: Int? = null) {
        val own = book.own
        val told = KiriState.facts
        val f = book.facts[n ?: (own until book.facts.size).firstOrNull { book.facts[it].title !in told } ?: (own + rng.nextInt(book.facts.size - own))]
        fact = f.title
        scene("walk")
        one("fact", mode = FACT)
        for (x in f.lines) cat(x, mode = FACT)
    }

    // ---- the stories: one line a lesson, and each time the story so far

    // Each line in Japanese, a moment to see it, then what it was; then one of the older ones is asked.
    private fun tale(all: List<String>) {
        val keys = upToHere(all)
        if (keys.size < 2) return
        one("tale")
        for (k in keys) {
            say(k, KiriBook.EVEN)
            t += 2 * BEAT
            cat(phrase(k).en, k)
        }
        happened((keys.dropLast(1).ifEmpty { keys }).shuffled(rng)[0])
    }

    // The lines of a story that were taught: those of the lessons played, and the one of this lesson.
    private fun upToHere(keys: List<String>) = KiriState.met(reach).let { met -> keys.filter { it in met || lesson >= 0 && it == book.lessons[lesson].key } }

    // A whole line: what does it mean? Asked in the same words as everything else.
    private fun happened(key: String) {
        one("what", key, MEAN)
        say(key, KiriBook.EVEN, MEAN)
        yourTurn(key, 6, MEAN)
        cat(phrase(key).en, key)
    }

    // Sung as one song, line by line, twice. The second time the last line is yours.
    private fun ballad(keys: List<String>) {
        one("ballad")
        bar()
        scene("song", fade = 0.02)
        for (n in 0..1) for ((i, k) in keys.withIndex()) {
            val yours = n == 1 && i == keys.size - 1
            guide(k, null, false, if (yours) 0.6f else 0.4f)
            if (yours) {
                turns += Turn(t, book.scenes.getValue("yours"), 0.05)
                turns += Turn(t + BAR, book.scenes.getValue("song"), 0.05)
                cue("snd", YOURS, show = k, mode = TURN)
            } else {
                cue("ren", phrase(k).ja, k, if (n == 0 && i == 0) t else t - 0.15, mode = ALONG)
                sing(k, t)
            }
            t += BAR
        }
        scene("walk", fade = 0.3)
        t += 1.5 * BEAT
    }

    // A story by itself, as far as it is known: only in Japanese, then what happened, then the song.
    private fun retell(n: Int) {
        val met = KiriState.met(reach)
        val keys = book.stories[n].keys.filter { it in met }.ifEmpty { book.stories[n].keys.take(1) }
        scene("walk")
        one("tale_full")
        for (k in keys) {
            say(k, KiriBook.EVEN)
            t += 2 * BEAT
        }
        for (k in keys.shuffled(rng).take(2)) {
            scene("walk")
            happened(k)
        }
        ballad(keys)
        end()
    }

    // The sing-along: every song so far, one into the next, and nothing is asked. What it means, Ren, Ren, you, Ren; at the
    // end all of them once more without a stop. The songs of one part stay in their order: a story stays a story. The parts
    // come in any order, those with something tricky first. On the wheel Next and Back go from song to song.
    private fun concert() {
        val met = KiriState.met(reach)
        val keys = book.units.map { u -> u.keys.filter { it in met } }.filter { it.isNotEmpty() }.shuffled(rng)
            .sortedByDescending { u -> u.sumOf { min(KiriState.trouble(phrase(it)), 3) }.toFloat() / u.size }.flatten().take(24)
        val round = generateSequence { keys }.take(ceil(6.0 / keys.size).toInt()).flatten().toList() // a short list goes round again
        one("sing")
        for ((n, k) in round.withIndex()) {
            bar()
            scene("song", fade = 0.02)
            cat(phrase(k).en, k)
            bar()
            for (i in 0..3) {
                val yours = i == 2
                guide(k, null, false, if (yours) 0.6f else 0.4f)
                if (yours) {
                    turns += Turn(t, book.scenes.getValue("yours"), 0.05)
                    turns += Turn(t + BAR, book.scenes.getValue("song"), 0.05)
                    cue("snd", YOURS, show = k, mode = TURN)
                    if (n == 0) put(line("cat", "Your turn!"), 0.9f, t - 0.75)
                } else {
                    cue("ren", phrase(k).ja, k, if (i == 0) t else t - 0.15, mode = ALONG)
                    sing(k, t)
                }
                t += BAR
            }
        }
        bar()
        one("sing_all")
        bar()
        for (k in keys) {
            scene("song", fade = 0.02)
            guide(k, null, false, 0.4f)
            cue("ren", phrase(k).ja, k, mode = ALONG)
            sing(k, t)
            t += BAR
        }
        scene("along", fade = 0.3)
        t += 1.5 * BEAT
        signOff = t
        one(if (last) "sing_end" else "more")
    }

    // ---- the big quiz: every phrase in a situation where it is needed, and up to three single words in between, in any
    // order. Each answer goes into the results; what was missed is told at once, and listed as tricky.

    private fun exam(of: List<String>, intro: String) {
        // what is tricky first; a test of a short part also asks for some of the others
        fun List<String>.tricky() = shuffled(rng).sortedByDescending { KiriState.trouble(phrase(it)) }
        val keys = (of.tricky() + if (intro == "test" && of.size < 5) (KiriState.met(reach) - of.toSet()).tricky().take(5 - of.size) else emptyList()).take(7)
        val words = keys.flatMap { k -> phrase(k).askable.map { k to it } }.shuffled(rng).sortedByDescending { (k, i) ->
            KiriState.left(KiriBook.named(k, i)) + KiriState.left(KiriBook.named(k, i) + "?") }.distinctBy { (k, i) -> piece(k, i).ja }.take(3)
        val lines = book.stories.flatMap { it.keys }
        val ask = (keys.map { it to null } + words).shuffled(rng)
        scene("sneak")
        one(intro)
        one(if (!KiriPlayer.willHear) "exam_loud" else if (KiriState.free && KiriState.waits) "exam_free" else "exam_ear")
        if (KiriPlayer.willHear) one("unsure")
        for ((n, x) in ask.withIndex()) {
            val (key, i) = x
            question(n, ask.size)
            if (i != null) {
                one("word", mode = FOUND)
                if (rng.nextBoolean()) mean(key, i) else how(key, i)
            } else if (key in lines && rng.nextBoolean()) happened(key) else sit(key)
        }
        end() // what it found is said there
    }

    private fun question(n: Int, of: Int) {
        questions++
        scene("walk")
        if (n == of - 1) one("last_question", mode = FOUND) else cat(book.questions[min(n, book.questions.size - 1)], mode = FOUND)
    }

    // After a lesson, and only from it, the easy ones first: what its phrase means, what a word of it means, a word said,
    // and the phrase said where its story needs it (what: that line of the story, joke: how it went on).
    private fun quiz(key: String, what: String, joke: String) {
        scene("sneak")
        quizAt = t
        one("lesson_quiz", mode = FOUND)
        val words = phrase(key).askable.shuffled(rng)
        for (n in 0..3) {
            question(n, 4)
            when (n) {
                0 -> happened(key)
                1 -> mean(key, words[0])
                2 -> how(key, words.last())
                else -> if (what.isEmpty()) sit(key) else {
                    one("remember", key, QUIZ)
                    act(key, what, joke)
                }
            }
        }
    }

    // ---- what comes back, and when

    // The phrases to bring back: overdue first. Back on the wheel brings one sooner, Next sends it away for longer.
    private fun due(count: Int): List<String> {
        val today = LocalDate.now()
        val ranked = known.map { k ->
            val p = KiriState.phrase(k)
            val days = p?.days?.keys?.sorted() ?: emptyList()
            val since = days.lastOrNull()?.let { ChronoUnit.DAYS.between(LocalDate.parse(it), today).toDouble() } ?: 2.0
            val gap = if (days.isEmpty()) 1 else book.gaps[min(days.size + (p?.next ?: 0) / 2, book.gaps.size) - 1]
            k to since / gap + 0.5 * min(p?.back ?: 0, 4) + 0.6 * min(KiriState.trouble(phrase(k)), 5) - 0.02 * (p?.times ?: 0) + rng.nextDouble() * 0.4
        }.sortedByDescending { it.second }.map { it.first }
        return List(count) { ranked[it % ranked.size] }
    }

    // Nothing new: one or two phrases that are due. Each is said and explained first, then come the questions.
    private fun practice() {
        val (a, b) = due(2)
        scene("sneak")
        one("hello")
        scene("walk")
        one("cold")
        recall(a)
        one("quiz")
        ask(a)
        sit(a)
        if (b != a) {
            scene("walk")
            one("also")
            recall(b)
            sit(b)
        }
        story()
        one("singing")
        song(b)
        one("solo")
        solo(b)
        end()
    }

    // ---- set pieces

    // Three times with Ren, on the beat: slowly, slowly, and as it goes.
    private fun along(key: String, fire: List<Double>?) {
        for ((i, slow) in listOf(true, true, false).withIndex()) {
            beat(key, null, slow, 1)
            if (fire != null) {
                fx("sizzle", gain = 0.7f)
                fires += Fire(t, fire[i].toFloat())
            }
        }
        scene("walk")
    }

    private fun sing(key: String, at: Double, gain: Float = 1f) {
        val s = book.sung["$ren|${phrase(key).ja.trimEnd('。')}"]
        if (s == null) missing++ else put(s, gain, at - s.lead)
    }

    // The tune alone, then Ren with it, twice: it is in the ear before it is taken apart.
    private fun hook(key: String) {
        bar()
        scene("song", fade = 0.02)
        for (n in 0..2) {
            guide(key, null, false, if (n == 0) 0.6f else 0.4f)
            if (n == 0) cue("snd", "the tune") else {
                cue("ren", phrase(key).ja, key, mode = ALONG)
                sing(key, t)
            }
            t += BAR
        }
    }

    // Ren's tune: he sings, you sing, then together. The tune is always there to sing to.
    private fun song(key: String) {
        bar()
        val plan = listOf("tune", "ren", "ren", "you", "ren", "you", "all", "all")
        scene("song", fade = 0.02)
        for ((i, who) in plan.withIndex()) {
            guide(key, null, false, if (who == "tune" || who == "you") 0.6f else 0.4f)
            when (who) {
                "tune" -> cue("snd", "the tune")
                "you" -> {
                    turns += Turn(t, book.scenes.getValue("yours"), 0.05)
                    turns += Turn(t + BAR, book.scenes.getValue("song"), 0.05)
                    cue("snd", YOURS, show = key, mode = TURN)
                    if (plan.indexOf("you") == i) put(line("cat", "Your turn!"), 0.9f, t - 0.75)
                }
                else -> {
                    cue("ren", phrase(key).ja, key, t - 0.15, mode = ALONG)
                    sing(key, t)
                    if (plan.indexOf("all") == i) put(line("cat", "Everybody!"), 0.9f, t - 0.75)
                }
            }
            t += BAR
        }
        scene("walk", fade = 0.3)
        t += 1.5 * BEAT
    }

    // Three prompts, two phrases, a gap for you each time; on the music's bars.
    private fun lantern(text: String) {
        snap(2 * SIX)
        cue("snd", LANTERN)
        fx("lantern", gain = 0.8f)
        t += 3 * BEAT
        cat(text)
    }

    // The next one not found yet, the plain ones first: a good average earns it, not luck.
    private fun capsule() {
        val have = KiriState.prizes
        val got = book.capsules.firstOrNull { it.name !in have } ?: return
        one("prize", mode = SUM)
        cue("snd", CAPSULE)
        fx("capsule", gain = 0.8f)
        t += 2 * BEAT
        fx("reveal_" + got.tier)
        t += (mapOf("N" to 1.0, "R" to 1.5, "SR" to 2.0, "SSR" to 4.0, "UR" to 9.0)[got.tier] ?: 1.0) * BEAT
        prize = got.name
        cat(got.says)
    }

    private fun end() {
        signOff = t
        one(if (!last) "more" else if (KiriState.lastOfPart(lesson)) "enough_test" else "enough")
    }

    // ---- a lesson, step by step

    private fun play(steps: JSONArray) {
        var leave = false // the rules of the first lesson: only until it was played once
        for (n in 0 until steps.length()) {
            val s = steps.getJSONObject(n)
            if (s.getString("op") == "first") leave = s.getBoolean("on") && KiriState.knows(lesson)
            if (leave || s.getString("op") == "first") continue
            val key = s.optString("key")
            val i = s.optInt("i")
            val speed = s.optDouble("speed", KiriBook.FULL.toDouble()).toString()
            when (val op = s.getString("op")) {
                "scene" -> scene(s.getString("name"))
                "fire" -> fires += Fire(t, s.getDouble("level").toFloat())
                "cat" -> cat(s.getString("text"))
                "one" -> one(s.getString("what"))
                "say" -> s.optString("who").let { if (it.isEmpty()) say(key, speed) else speak(it, phrase(key).ja, speed, key) } // whose phrase it is, or as told
                "part" -> part(key, i, speed)
                "piece" -> explain(key, i)
                "bit" -> bit(key, i)
                "known" -> recap(key, i)
                "join" -> join(key, i)
                "mean" -> mean(key, i)
                "how" -> how(key, i)
                "sit" -> sit(key)
                "solo" -> solo(key)
                "hook" -> hook(key)
                "ears" -> if (KiriPlayer.willHear && KiriState.waits) {
                    one(if (KiriState.free) "ears_free" else "ears_on")
                    one("unsure")
                } else one("ears_off")
                "fact" -> story(s.getInt("n"))
                "bell" -> yourTurn(null, 2, text = BELL)
                "along" -> along(key, s.optJSONArray("fire")?.let { f -> List(f.length()) { f.getDouble(it) } })
                "song" -> song(key)
                "quiz" -> quiz(key, s.optString("scene"), s.optString("after"))
                "tale" -> tale(s.getJSONArray("keys").let { a -> List(a.length()) { a.getString(it) } })
                "ballad" -> upToHere(s.getJSONArray("keys").let { a -> List(a.length()) { a.getString(it) } }).let { if (it.size > 1) ballad(it) }
                "lantern" -> lantern(s.getString("text"))
                "warm" -> if (known.isNotEmpty()) {
                    one("warm")
                    recall(due(1)[0])
                }
                "end" -> end()
                else -> Log.w(ScouterService.TAG, "kiri: unknown step $op")
            }
        }
    }

    // ---- what the mixer asks

    // A layer's loudness at a moment: each scene's change runs over its own fade.
    fun layer(name: String, at: Double): Float {
        var g = 0.0
        var was = 0f
        for (x in turns) {
            if (x.at > at) break
            val now = x.layers[name] ?: 0f
            if (now != was) g += (now - was) * min((at - x.at) / x.fade, 1.0)
            was = now
        }
        return max(g, 0.0).toFloat()
    }

    fun fire(at: Double): Float {
        var g = 0.0
        var was = 0f
        for (x in fires) {
            if (x.at > at) break
            g += (x.level - was) * min((at - x.at) / 0.35, 1.0)
            was = x.level
        }
        return max(g, 0.0).toFloat()
    }

    fun cueAt(at: Double): Int {
        var i = 0
        while (i + 1 < cues.size && cues[i + 1].at <= at + 0.02) i++
        return i
    }

    // What there is to say at line i: the question's answer, or the phrase last heard. Null: nothing yet.
    fun askAt(i: Int): Ask? {
        val c = cues.getOrNull(i) ?: return null
        val end = cues.size - 1
        if (c.mode !in listOf(LISTEN, ALONG, TAP, FACT) || c.text == YOURS || cues.getOrNull(i + 1)?.text == YOURS) {
            val g = (i..min(i + 6, end)).firstOrNull { cues[it].text == YOURS || it > i && cues[it].key != null }
            val show = g?.let { cues[it].show }
            if (g != null && show != null) {
                val line = if (cues[g].text == YOURS) min(g + 1, end) else g
                var start = min(i, g) // the question's first line; a turn after Ren's chant: the chant
                while (start > 0 && cues[start - 1].show == show && (cues[start - 1].mode == cues[g].mode || cues[start].who == "snd")) start--
                val key = show.substringBefore('/')
                return Ask(show, cues[g].mode, line, start, (max(g - 5, 0) until g).any { ja(cues[it].who) && cues[it].key == key })
            }
        }
        val show = (i downTo max(i - 12, 0)).firstNotNullOfOrNull { cues[it].show } ?: return null
        return Ask(show, TURN, if (ja(c.who)) min(i + 1, end) else i, i, true)
    }

    // How long what is asked lasts on the beat, in seconds; 0: it is asked for in English.
    fun length(ask: Ask, aim: Int?): Double =
        if (ask.mode == MEAN && aim == null) 0.0 else phrase(ask.key).syllables(aim ?: ask.piece).sumOf { it.first } * SIX * if (ask.mode == SLOWLY) 2 else 1

    companion object {
        const val PRACTICE = -1
        const val QUIZZES = -2 // the big quiz
        const val SINGS = -3 // the sing-along
        const val STORY = -10 // the first story by itself; the next one is -11
        val STORIES = -19..STORY
        const val TEST = -20 // the first part's test; the next one is -21
        val TESTS = -39..TEST
        fun ja(who: String) = who == "ren" || who == "hana" // the Japanese voices: Ren, and Hana, his friend who talks plain

        // Quiet, for the player to speak in; the bell once the microphone hears (live).
        // The bell, and it waits for Next: the music goes on, and the ticks give the rhythm of what is to be said. nth: 0 the
        // bell, 1 and 2 a gentle word first, after that only the music for a while. from: where in the music the drive was.
        fun hold(host: KiriDrive, ask: Ask, aim: Int?, nth: Int, from: Double) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            t = from
            scene("along", 0.0, 0.01)
            if (nth > 0) one(if (nth == 1) "nudge" else "ready", ask.show, HOLD)
            snap(BEAT)
            cue("snd", YOURS, show = ask.show, mode = HOLD)
            if (nth < 2) fx("cue", gain = 0.8f)
            if (nth < 2 && ask.mode != MEAN) {
                val i = aim ?: ask.piece
                t += BEAT
                bar()
                while (t < from + 14) { // its tune, over and over: to hum along until it is your turn
                    guide(ask.key, i, ask.mode == SLOWLY, 0.45f)
                    t += round(ask.key, i, ask.mode == SLOWLY)
                }
            } else t += if (nth < 2) 12.0 else 180.0
        }

        // While the player sings. live: the ear is open. Two quick ticks, and from begin on the tune, softly, to sing to; rings:
        // the pieces that were right already. Made anew for each of those, with all that was in it: nothing is cut. The notes in
        // the microphone cost little, and alone they are not taken for speech (measured: /ear/guide.py).
        fun listening(host: KiriDrive, ask: Ask, aim: Int?, live: Boolean, from: Double, begin: Double, rings: List<Ring>, bell: Double = -1.0) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            t = from
            scene("listen", 0.0, 0.01)
            cue("snd", if (live) EAR else SOON, show = ask.show, mode = SPEAK)
            // hands-free: the bell rang as the ear opened, and rings out
            val rang = bell >= 0 && bell <= from && from - bell < 3
            if (rang) fx("cue", bell, 0.8f)
            if (live && ask.mode == MEAN && aim == null) { if (!rang) fx("cue", gain = 0.8f) } else if (live) {
                for (k in 0..1) fx("tick", begin - BEAT + k * 2 * SIX, 1f)
                val i = aim ?: ask.piece
                t = begin
                while (t < from + 24) {
                    guide(ask.key, i, ask.mode == SLOWLY, 0.45f)
                    t += round(ask.key, i, ask.mode == SLOWLY)
                }
                for (r in rings) for ((n, x) in phrase(ask.key).syllables(r.piece).take(3).withIndex()) fx("hit_${74 + x.second + low}", r.at + n * SIX / 2, 0.45f)
            }
            t = from + 24
        }

        // Right, or not graded. score: out of a hundred. polish: the piece that could be clearer. more: what else there is to say.
        fun answer(host: KiriDrive, ask: Ask, stars: Int, pool: String, combo: Int, score: KiriSounds.Score?, whole: Boolean, polish: Int?, more: List<String>) =
            KiriDrive(host.n, host.lesson, host.last, host = host) {
                scene("sneak", 0.0, 0.4)
                cue("snd", GRADED, show = ask.show, mode = GRADE)
                if (stars >= 2) {
                    run = combo
                    t = 0.02
                    val sung = if (score != null && ask.mode != MEAN) echo(ask, phrase(ask.key).pieces.indices.toList()) else 0.0 // how it went, as a tune
                    yes(0.02 + sung)
                    // a piece: coins, or a win; the whole phrase pays more, and a really good one is the jackpot
                    val well = (score?.sum ?: 0) + if (whole) 0 else -10
                    if (score != null) fx(if (well >= 90) "jackpot" else if (well >= 80) "cascade" else if (well >= 70) "win" else "coins", sung + 2 * SIX, 0.75f)
                    t = sung + BEAT * if (well >= 90) 5 else if (well >= 80) 3 else 2
                }
                one(pool, ask.show, GRADE)
                if (score != null && whole) cat(book.scores[score.sum.toString()].orEmpty(), ask.show, GRADE)
                if (polish != null) {
                    one("polish", ask.show, GRADE)
                    part(ask.key, polish, KiriBook.SLOW, GRADE)
                }
                for (x in more) {
                    one(x, ask.show, GRADE)
                    if (x == "tip_tune") beat(ask.key, null, false, 1, GRADE)
                }
            }

        // Not right yet, right after Ren: kindly, what was there and how the rest goes, on the beat; then the bell, once more.
        // kind: part (aim is the piece to say alone; had, those that were right), again (a piece once more), far (all of it),
        // english (it was said in Japanese, and what it means was the question).
        fun fix(host: KiriDrive, ask: Ask, kind: String, aim: Int?, had: List<Int>, words: String, partly: Boolean) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.4)
            val show = if (aim != null) "${ask.key}/$aim" else ask.show
            cue("snd", GRADED, show = show, mode = FIX)
            if (partly && had.isNotEmpty()) { // what was right rings, what was not is only a tap
                t = 0.02
                t += echo(ask, had)
                fx("coins", t, 0.35f)
                t += BEAT
            } else {
                fx(if (partly) "almost" else "miss", 0.02, 0.8f)
                t = BEAT * if (partly) 1.5 else 1.0
            }
            for ((n, i) in had.withIndex()) {
                if (n == 0) one("part_ok", "${ask.key}/$i", FIX)
                part(ask.key, i, KiriBook.EVEN, FIX)
            }
            one(words, show, FIX)
            val i = aim ?: ask.piece
            if (kind == "english") {
                if (i != null) part(ask.key, i, KiriBook.EVEN, FIX) else say(ask.key, KiriBook.EVEN, FIX)
            } else {
                if (i != null) cat("It sounds like: ${piece(ask.key, i).sounds}.", show, FIX)
                beat(ask.key, i, true, 1, FIX)
                if (kind == "part") one("part_you", show, FIX)
            }
        }

        // Not known, or only half of it: the answer is told, and what it is made of, and on it goes. Nothing is to be repeated;
        // it is asked again another time. half: it counts, and what was right (had) rings. weak: the piece of a phrase to look at.
        fun teach(host: KiriDrive, ask: Ask, words: String, half: Boolean, had: List<Int>, weak: Int?, later: Boolean) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.4)
            val show = ask.show
            cue("snd", GRADED, show = show, mode = FIX)
            if (half) {
                t = 0.02 + if (had.isNotEmpty()) echo(ask, had) else 0.0
                yes(t)
                fx("coins", t + 2 * SIX, 0.6f)
                t += 2 * BEAT
            } else {
                fx(if (words == "given") "almost" else "miss", 0.02, 0.7f)
                t = BEAT * 1.5
            }
            one(words, show, FIX)
            val i = ask.piece
            if (i != null) {
                part(ask.key, i, KiriBook.SLOW, FIX)
                cat(piece(ask.key, i).says, show, FIX)
                part(ask.key, i, KiriBook.EVEN, FIX)
            } else {
                say(ask.key, KiriBook.SLOW, FIX)
                cat(phrase(ask.key).en, show, FIX)
                if (weak != null) {
                    part(ask.key, weak, KiriBook.SLOW, FIX)
                    cat(piece(ask.key, weak).says, "${ask.key}/$weak", FIX)
                }
                beat(ask.key, null, false, 1, FIX)
            }
            if (later) one("later", show, FIX)
        }

        fun comeback(host: KiriDrive, id: String, now: Boolean) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.4)
            t = BEAT
            val show = id.trimEnd('?')
            val key = show.substringBefore('/')
            val i = show.substringAfter('/', "").toIntOrNull()
            one(if (now) "back_now" else "back_old", show, HOW)
            if (id.endsWith("?")) {
                one("what", show, MEAN)
                if (i != null) part(key, i, KiriBook.EVEN, MEAN) else say(key, KiriBook.EVEN, MEAN)
            } else if (i != null) cat("In Japanese, say: ${piece(key, i).en}.", show, HOW) else prompt(key, HOW)
        }

        // Before the last line: how the speaking went, or what the big quiz found; then the points, counted up. rank: the
        // job they just brought. rules: what points are for, said the first time.
        fun review(host: KiriDrive, rank: KiriBook.Rank?, rules: Boolean) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.1)
            if (host.exam || host.results.isNotEmpty()) {
                val all = host.outOf
                val (yes, no) = host.results.keys.partition { host.results[it] == true }
                if (host.results.isEmpty()) one("exam_deaf") else {
                    one(if (host.lesson >= 0) "quiz_over" else if (host.lesson in TESTS) "test_over" else "exam_over")
                    cue("snd", VERDICT)
                    fx(if (yes.size == all) "jackpot" else if (yes.isEmpty()) "soclose" else "cascade", gain = 0.7f)
                    t += (if (yes.size == all) 5 else 2) * BEAT
                    speak("cat", book.know["${yes.size}/$all"].orEmpty(), mode = FOUND)
                    one(when (KiriState.grade(yes.size, all)) { "A+" -> "grade_ap"; "A" -> "grade_a"; "B" -> "grade_b"; "C" -> "grade_c"; else -> "grade_no" }, mode = FOUND)
                    fun name(id: String) = id.trimEnd('?').split('/').let { x ->
                        if (x.size == 1) phrase(x[0]).en else piece(x[0], x[1].toInt()).en.replaceFirstChar { it.uppercaseChar() } + "." }
                    fun names(ids: List<String>) = ids.map { name(it) }.distinct().take(4).forEach { cat(it) }
                    if (host.exam && yes.isNotEmpty() && no.isNotEmpty()) {
                        one("exam_know")
                        names(yes)
                        one("exam_more")
                        names(no)
                        one("exam_back")
                    }
                }
            } else for ((k, yes) in host.mine.entries.sortedByDescending { it.value }.take(2)) cat(book.mine.getValue(k)[if (yes) 0 else 1], k)
            KiriState.redo()?.let {
                Log.i(ScouterService.TAG, "kiri: suggests lesson ${it + 1} again")
                cat(book.redo.getValue(book.lessons[it].key), book.lessons[it].key)
            }
            snap(BEAT)
            cue("snd", TALLY, mode = SUM)
            fx("coins", gain = 0.8f)
            t += BEAT
            val sum = book.points[host.earned.toString()]
            if (sum != null) cat(sum, mode = SUM) else if (host.earned > 0) one("more_points", mode = SUM)
            if (rules) one("points", mode = SUM)
            if (host.asked >= 3 && host.average >= KiriState.PRIZE) capsule() else if (book.capsules.any { it.name !in KiriState.prizes }) one("prize_no", mode = SUM)
            if (rank != null) {
                cue("snd", RANK, mode = SUM)
                fx("lantern", gain = 0.8f)
                t += 2 * BEAT
                cat(rank.says, mode = SUM)
            }
        }

        const val LISTEN = 0
        const val ALONG = 1 // say it with Ren
        const val TURN = 2 // say it alone
        const val QUIZ = 3 // something happens: what do you say?
        const val MEAN = 4 // what does this mean?
        const val HOW = 5 // how do you say this?
        const val SLOWLY = 6 // say it slowly, a tick for each sound
        const val TAP = 7 // tapped out, sound by sound
        const val SPEAK = 8 // Vox listens to what is said
        const val GRADE = 9 // and the cat says how it was
        const val FACT = 10 // a true story about Japan
        const val SUM = 11 // the points, counted up
        const val HOLD = 13 // the bell rang: it waits for Next
        const val FIX = 14 // not right yet: how it goes
        const val FOUND = 12 // the big quiz: which question it is, and what it found

        const val STATION = "the station"
        const val BELL = "the bell"
        const val YOURS = "your turn"
        const val OPEN = "a question is asked" // here Vox takes over and waits
        const val TALLY = "the points"
        const val RANK = "promoted"
        const val VERDICT = "the verdict"
        const val LANTERN = "a lantern lights"
        const val CAPSULE = "the capsule"
        const val SOON = "the ear opens"
        const val EAR = "listening"
        const val GRADED = "the grade"
        private const val BEAT = KiriBook.BEAT
        private const val BAR = KiriBook.BAR
        private const val SIX = KiriBook.SIX

        fun titleOf(lesson: Int): String = KiriBook.lessons.getOrNull(lesson)?.let { "Lesson ${lesson + 1}: ${it.title}" } ?: if (lesson == QUIZZES) "The big quiz: what do you know?" else if (lesson in TESTS) "Test ${TEST - lesson + 1}: ${KiriBook.units[TEST - lesson].title}" else if (lesson in STORIES) "Story: ${KiriBook.stories[STORY - lesson].title}" else if (lesson == SINGS) "Sing-along: all your songs" else "Practice: what you know"
    }
}
