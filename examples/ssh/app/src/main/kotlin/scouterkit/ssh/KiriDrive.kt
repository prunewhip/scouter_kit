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
// what it means and how it sounds, then asks a question or two, then the next piece; Ren says the Japanese, always in
// the one voice. In between come short practice drives with nothing new. Everything is on one clock, 100 beats a minute
// in one key, so lines, songs and rewards run into each other without a cut.
//
// assets/kiri/kiri.json is the book: the sounds, the phrases and the lessons as steps. KiriDrive rolls a drive from it
// (situations, questions, reels, capsule: never twice the same) as a list of timed sounds, which the mixer in
// KiriPlayer.kt plays. KiriState remembers what was heard and on how many days.

// lead: where the first beat of a sung line is. count: how many sounds a tapped-out piece has.
class KiriSound(val name: String, val file: String, val seconds: Double, val gain: Float, val lead: Double = 0.0, val count: Int = 0)

object KiriBook {
    const val RATE = 48000
    const val BEAT = 0.6
    const val BAR = 4 * BEAT
    const val SIX = BEAT / 4

    // A piece of a phrase. sounds: how to say it, in English sounds ("oh, mah, chee").
    class Part(val ja: String, val romaji: String, val en: String, val says: String, val sounds: String) {
        val read get() = sounds.replace(", ", "-")
    }

    // means: the English words that count as each piece's meaning. over: the phrase this one contains (that one rests once this is learned). note: the explanation to read.
    class Phrase(val key: String, val ja: String, val romaji: String, val en: String, val sixteenths: Int, val parts: List<Part>,
                 val sits: List<Pair<String, String>>, val yells: List<String>, val remind: String, val note: String, val over: String?, val means: List<List<String>>) {
        val read get() = parts.joinToString(" ") { it.read }
    }

    class Capsule(val tier: String, val weight: Int, val name: String, val says: String)
    class Lesson(val title: String, val key: String, val steps: JSONArray)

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
    var scenes: Map<String, Map<String, Float>> = emptyMap() // how loud each layer of the music is
        private set
    var phrases: Map<String, Phrase> = emptyMap()
        private set
    var reels: List<String> = emptyList()
        private set
    var spin: Map<String, String> = emptyMap()
        private set
    var capsules: List<Capsule> = emptyList()
        private set
    var say: Map<String, List<String>> = emptyMap() // Daifuku's lines picked by chance
        private set
    var streak: Map<String, String> = emptyMap()
        private set
    var gaps: List<Int> = emptyList()
        private set
    var lessons: List<Lesson> = emptyList()
        private set

    @Volatile var ready = false
        private set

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
        scenes = b.getJSONObject("scenes").map { name -> getJSONObject(name).map { getDouble(it).toFloat() } }
        phrases = b.getJSONObject("phrases").map { k ->
            val p = getJSONObject(k)
            val beats = p.getJSONArray("beats")
            Phrase(k, p.getString("ja"), p.getString("ro"), p.getString("en"), (0 until beats.length()).sumOf { beats.getInt(it) },
                p.getJSONArray("parts").rows { Part(getString(0), getString(1), getString(2), getString(3), getString(4)) },
                p.getJSONArray("sits").rows { getString(0) to getString(1) }, p.getJSONArray("yell").strings(), p.getString("remind"),
                p.getString("note"), p.optString("over").ifEmpty { null }, p.getJSONArray("means").rows { strings() })
        }
        reels = b.getJSONArray("reels").strings()
        spin = b.getJSONObject("spin").map { getString(it) }
        capsules = b.getJSONArray("capsules").rows { Capsule(getString(0), getInt(1), getString(2), getString(3)) }
        say = b.getJSONObject("say").map { getJSONArray(it).strings() }
        streak = b.getJSONObject("streak").map { getString(it) }
        gaps = b.getJSONArray("gaps").let { a -> List(a.length()) { a.getInt(it) } }
        lessons = b.getJSONArray("lessons").let { a -> List(a.length()) { i -> a.getJSONObject(i).let { Lesson(it.getString("title"), it.getString("key"), it.getJSONArray("steps")) } } }
        ready = true
    }
}

// What the player has heard, on which days, and what Back and Next said about it. One small file.
object KiriState {
    // tries, good, best: said out loud and graded (best: the stars, 1 to 3).
    class Phrase(val days: Map<String, Int>, val back: Int, val next: Int, val tries: Int, val good: Int, val best: Int) {
        val times get() = days.values.sum()
    }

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
        j.put("v", 2)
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
    val lessons: Int
        @Synchronized get() = j.optInt("lessons") // learned: the lanterns lit
    val lastLesson: Int
        @Synchronized get() = j.optInt("last", lessons - 1) // the one Back and "Repeat lesson" play; -1: none yet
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
    var little: Boolean // stops after each drive
        @Synchronized get() = j.optBoolean("little", true)
        @Synchronized set(v) = keep("little", v)
    var told: Boolean // the rules were shown once
        @Synchronized get() = j.optBoolean("told")
        @Synchronized set(v) = keep("told", v)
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

    // A new phrase by itself: one a day, after a practice drive of the last one, and not while that one is still hard.
    @Synchronized
    fun readyForNew(): Boolean {
        val n = lessons
        if (n >= KiriBook.lessons.size) return false
        if (n == 0) return true
        val hard = (phrase(KiriBook.lessons[n - 1].key)?.back ?: 0) >= 3
        return !hard && j.optInt("since") >= 1 && LocalDate.now().toString() != j.optString("taught")
    }

    @Synchronized
    fun phrase(key: String): Phrase? {
        val p = obj(j, "phrases").optJSONObject(key) ?: return null
        val d = p.optJSONObject("days") ?: JSONObject()
        return Phrase(d.keys().asSequence().associateWith { d.getInt(it) }, p.optInt("back"), p.optInt("next"), p.optInt("tries"), p.optInt("good"), p.optInt("best"))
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

    // Said and graded: show is the phrase ("wait") or the piece ("wait/1"), stars 0 (nothing heard) to 3.
    @Synchronized
    fun spoke(show: String, stars: Int) {
        val p = phraseJson(show.substringBefore('/'))
        val x = obj(obj(j, "pieces"), show)
        for (o in listOf(p, x)) {
            o.put("tries", o.optInt("tries") + 1)
            if (stars >= 2) o.put("good", o.optInt("good") + 1)
        }
        p.put("best", max(p.optInt("best"), stars))
        version++
        save()
    }

    // The piece of a phrase that goes wrong most when it is said; null: none does.
    @Synchronized
    fun weak(key: String, pieces: Int): Int? = (0 until pieces).mapNotNull { i ->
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
        val today = LocalDate.now().toString()
        j.put("drives", max(drives, d.n))
        if (today !in strings("days")) list("days").put(today)
        if (d.lesson >= 0) {
            if (d.lesson == lessons) j.put("lessons", lessons + 1).put("taught", today).put("since", 0)
            j.put("last", d.lesson)
        } else {
            j.put("since", j.optInt("since") + 1)
            for ((k, n) in d.heard) if (n >= 3) { // a Back is answered once the phrase has come round again
                val p = phraseJson(k)
                p.put("back", max(p.optInt("back") - 2, 0))
            }
        }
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
    // drive goes on with afterwards (the answer); first, for "which one": it is the first.
    class Ask(val show: String, val mode: Int, val line: Int, val first: Boolean) {
        val key get() = show.substringBefore('/')
        val piece get() = show.substringAfter('/', "").toIntOrNull()
    }

    class Turn(val at: Double, val layers: Map<String, Float>, val fade: Double)
    class Fire(val at: Double, val level: Float)

    private val rng = Random(seed)
    private val book = KiriBook
    private val ren = "ren" + KiriState.voice.let { if (it in book.voices) it else "11" }
    private val casino = mapOf("calm" to 0.4f, "pachinko" to 1.15f)[KiriState.level] ?: 0.75f
    private val shiny = KiriState.level == "pachinko"

    val events = ArrayList<Event>()
    val cues = ArrayList<Cue>()
    val turns = ArrayList<Turn>()
    val fires = ArrayList<Fire>()
    val parts = ArrayList<Double>() // where a scene starts: two quick Nexts go there
    val heard = LinkedHashMap<String, Int>()
    val title: String = titleOf(lesson)
    var prize: String? = null
        private set
    @Volatile var counted = false // KiriState has it
    @Volatile var over = false // an aside: played to its end
    @Volatile var reviewed = false // the cat has said how the speaking went
    @Volatile var asked = 0 // said out loud and graded in this drive
    @Volatile var good = 0
    val moved = HashSet<String>() // phrases whose next day the grades have changed already
    var signOff = -1.0 // where the last line begins
        private set
    var missing = 0 // lines the book has no sound for (a check looks at this)
        private set
    val seconds: Double

    private var t = 0.0
    private var run = 0
    private val sits = HashMap<String, ArrayDeque<Pair<String, String>>>()
    private val hard = HashSet<String>()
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
        val met = book.lessons.take(if (lesson >= 0) lesson else max(KiriState.lessons, 1)).map { it.key }
        val inside = met.mapNotNull { book.phrases.getValue(it).over }
        return met.filter { it !in inside }
    }

    private fun whole() {
        scene("sneak", 0.0, 1.2)
        cue("snd", STATION)
        fx("tune_in", gain = 0.8f)
        t = 2 * BEAT
        if (!KiriState.today) book.streak[KiriState.streak(withToday = true).toString()]?.let { cat(it) }
        if (lesson >= 0) play(book.lessons[lesson].steps) else practice()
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

    private fun line(who: String, text: String, speed: String = "1.0"): KiriSound? {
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
        if (at.isNaN() && name != "along" && name != "sneak") parts += t
        turns += Turn(if (at.isNaN()) t else at, book.scenes[name] ?: emptyMap(), fade)
    }

    private fun phrase(key: String) = book.phrases.getValue(key)
    private fun piece(key: String, i: Int) = phrase(key).parts[i]
    private fun <T> pick(l: List<T>) = l[rng.nextInt(l.size)]

    // ---- lines

    private fun speak(who: String, text: String, speed: String = "1.0", hit: Boolean = false, key: String? = null, show: String? = key, mode: Int = LISTEN) {
        val s = line(who, text, speed)
        snap(if (hit) 2 * SIX else SIX)
        cue(who, text, key, show = show, mode = mode)
        if (hit) {
            yes()
            t += SIX
        }
        t += put(s, 1f) + 0.1
    }

    private fun cat(text: String, show: String? = null, mode: Int = LISTEN) = speak("cat", text, show = show, mode = mode)
    private fun one(what: String) = cat(pick(book.say.getValue(what)))
    private fun say(key: String, speed: String = "1.0", hit: Boolean = false) = speak("ren", phrase(key).ja, speed, hit, key)
    private fun part(key: String, i: Int, speed: String = "1.0", hit: Boolean = false, mode: Int = LISTEN) =
        speak("ren", piece(key, i).ja + "。", speed, hit, show = "$key/$i", mode = mode)

    // The bell, and a gap that is yours.
    private fun yourTurn(show: String?, beats: Int = 6, mode: Int = TURN, text: String = YOURS) {
        snap(2 * SIX)
        cue("snd", text, show = show, mode = mode)
        fx("cue", gain = 0.8f)
        t += beats * BEAT
    }

    // ---- explaining: what a piece means, how it sounds, tapped out on the beat, you, and once more

    private fun explain(key: String, i: Int) {
        val p = piece(key, i)
        val show = "$key/$i"
        part(key, i, "0.8")
        cat(p.says, show)
        cat("It sounds like: ${p.sounds}.", show)
        snap(2 * SIX)
        cue("ren", p.ja, show = show, mode = TAP)
        val s = book.sung["$ren|tap|${p.ja}"]
        if (s == null) missing++ else put(s, 1f, t - s.lead)
        val count = s?.count ?: 4
        for (k in 0 until count) fx("tick", t + k * 2 * SIX, 0.4f)
        t += (count + 1) * 2 * SIX
        yourTurn(show, 4)
        part(key, i, hit = true)
    }

    // ---- the questions: think, then hear it

    // What does this mean?
    private fun mean(key: String, i: Int) {
        part(key, i, "0.9", mode = MEAN)
        yourTurn("$key/$i", 4, MEAN)
        yes()
        cat(piece(key, i).en.replaceFirstChar { it.uppercaseChar() } + ".", "$key/$i")
    }

    // How do you say this?
    private fun how(key: String, i: Int) {
        val en = piece(key, i).en
        cat("How do you say: $en?", "$key/$i", HOW)
        yourTurn("$key/$i", 5, HOW)
        part(key, i, hit = true)
    }

    // Which of the two means this?
    private fun which(key: String, i: Int, j: Int) {
        val en = piece(key, i).en
        val first = rng.nextBoolean()
        cat("Which one means: $en?", "$key/$i", WHICH)
        val (a, b) = if (first) i to j else j to i
        speak("ren", piece(key, a).ja + "。", "0.9", show = "$key/$i", mode = WHICH)
        snap(BEAT)
        speak("ren", piece(key, b).ja + "。", "0.9", show = "$key/$i", mode = WHICH)
        yourTurn("$key/$i", 3, WHICH)
        yes()
        cat(pick(book.say.getValue(if (first) "first" else "second")), "$key/$i")
    }

    // One piece: the one that went wrong when it was said, once; else any.
    private fun ask(key: String) {
        val weak = KiriState.weak(key, phrase(key).parts.size)?.takeIf { hard.add("$key/$it") }
        val i = weak ?: rng.nextInt(phrase(key).parts.size)
        if (weak == null && rng.nextBoolean()) mean(key, i) else how(key, i)
    }

    // Something happens, you say the phrase, then Ren does. Never the same one twice in a drive.
    private fun sit(key: String) {
        val left = sits.getOrPut(key) { ArrayDeque() }
        if (left.isEmpty()) left.addAll(phrase(key).sits.shuffled(rng))
        val (what, joke) = left.removeFirst()
        cat(what, mode = QUIZ)
        yourTurn(key, mode = QUIZ)
        say(key, hit = true)
        cat(joke)
    }

    private fun remind(key: String) {
        say(key, "0.9")
        cat(phrase(key).remind, key)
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
            k to since / gap + 0.5 * min(p?.back ?: 0, 4) - 0.02 * (p?.times ?: 0) + rng.nextDouble() * 0.4
        }.sortedByDescending { it.second }.map { it.first }
        return List(count) { ranked[it % ranked.size] }
    }

    // Nothing new: one or two phrases that are due. Each is said and explained first, then come the questions.
    private fun practice() {
        val (a, b) = due(2)
        scene("sneak")
        one("hello")
        scene("walk")
        remind(a)
        one("quiz")
        ask(a)
        ask(a)
        sit(a)
        if (b != a) {
            one("also")
            remind(b)
            ask(b)
        }
        sit(b)
        one("nice")
        spin()
        song(a)
        one("last")
        if (b != a) {
            one("quick")
            quick(a, b)
        } else sit(b)
        one("prize")
        capsule()
        end()
    }

    // ---- set pieces

    // Three times with Ren, slow to natural, a chime after each whatever you did.
    private fun along(key: String, fire: List<Double>?) {
        scene("along")
        for ((i, speed) in listOf("0.8", "0.9", "1.0").withIndex()) {
            snap(2 * SIX)
            cue("ren", phrase(key).ja, key, mode = ALONG)
            fx("cue", gain = 0.7f)
            t += BEAT / 2
            t += put(line("ren", phrase(key).ja, speed), 1f) + 0.05
            snap(SIX)
            yes()
            if (fire != null) {
                fx("sizzle", gain = 0.7f)
                fires += Fire(t, fire[i].toFloat())
            }
            t += BEAT
        }
        fx("coins", gain = 0.7f)
        one("nice")
        scene("walk")
    }

    // Reels to follow by ear: each stops on the beat.
    private fun spin() {
        val luck = rng.nextDouble()
        val kind = if (luck < 0.3) "three" else if (luck < 0.8) "two" else "none"
        val s = book.reels.shuffled(rng)
        val got = when (kind) {
            "three" -> listOf(s[0], s[0], s[0])
            "two" -> listOf(s[0], s[0], s[1])
            else -> s.take(3)
        }
        snap(BEAT)
        scene("spin")
        cue("snd", REELS)
        for ((i, sym) in got.withIndex()) {
            val ticks = if (i == 0) 8 else 4
            for (k in 0 until ticks) fx("tick", t + k * SIX, 0.8f)
            t += ticks * SIX
            cue("cat", sym)
            fx(if (got.take(i + 1).all { it == got[0] }) listOf("yes_04", "yes_06", "yes_10")[i] else "yes_02", gain = 0.6f)
            put(line("cat", sym), 1f, t + SIX / 2)
            t += 2 * BEAT
        }
        cue("snd", if (kind == "three") JACKPOT else "the spin")
        fx(mapOf("three" to "jackpot", "two" to "cascade").getOrDefault(kind, "soclose"), gain = 0.85f)
        t += mapOf("three" to 7, "two" to 3).getOrDefault(kind, 2) * BEAT
        cat(book.spin.getValue(kind))
        scene("walk")
    }

    private fun sing(key: String, at: Double, gain: Float = 1f) {
        val s = book.sung["$ren|${phrase(key).ja.trimEnd('。')}"]
        if (s == null) missing++ else put(s, gain, at - s.lead)
    }

    // Ren's tune: he sings, you sing, then together.
    private fun song(key: String) {
        bar()
        val plan = listOf("tune", "ren", "ren", "you", "ren", "you", "ren", "ren")
        scene("song", fade = 0.02)
        for ((i, who) in plan.withIndex()) {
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
                    if (phrase(key).sixteenths <= 8) sing(key, t + 2 * BEAT, 0.6f) // a short one leaves half a bar: it echoes
                    if (plan.size - i == 2) put(line("cat", "Everybody!"), 0.9f, t - 0.75)
                }
            }
            t += BAR
        }
        fx("cascade", gain = 0.7f)
        yes()
        scene("walk", fade = 0.3)
        t += 1.5 * BEAT
    }

    // Four prompts, two phrases, a gap for you each time; on the music's bars.
    private fun quick(vararg keys: String) {
        bar()
        scene("rush", fade = 0.02)
        cue("snd", "quick round")
        t += BAR
        for ((key, yell) in keys.flatMap { k -> phrase(k).yells.shuffled(rng).take(2).map { k to it } }.shuffled(rng)) {
            val s = line("cat", yell)
            cue("cat", yell, mode = QUIZ)
            put(s, 1f)
            fx("cue", t + ceil((s?.seconds ?: 1.0) / BEAT - 0.1) * BEAT, 0.7f)
            t += 2 * BAR
            cue("ren", phrase(key).ja, key, t - 0.15)
            sing(key, t)
            yes(gain = 0.5f)
            t += BAR
        }
        cue("snd", JACKPOT)
        fx("jackpot", gain = 0.85f)
        scene("walk", t + 2 * BEAT, 2 * BEAT)
        t += 7 * BEAT
    }

    private fun lantern(text: String) {
        snap(2 * SIX)
        cue("snd", LANTERN)
        fx("lantern", gain = 0.8f)
        t += 3 * BEAT
        cat(text)
    }

    private fun capsule() {
        val have = KiriState.prizes
        val left = book.capsules.filter { it.name !in have }.ifEmpty { book.capsules }
        var w = rng.nextInt(left.sumOf { it.weight })
        val got = left.first { c -> (w < c.weight).also { w -= c.weight } }
        scene("sneak")
        snap(BEAT)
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
        one(if (last) "enough" else "more")
    }

    // ---- a lesson, step by step

    private fun play(steps: JSONArray) {
        for (n in 0 until steps.length()) {
            val s = steps.getJSONObject(n)
            val key = s.optString("key")
            val i = s.optInt("i")
            val speed = s.optDouble("speed", 1.0).toString()
            when (val op = s.getString("op")) {
                "scene" -> scene(s.getString("name"))
                "fire" -> fires += Fire(t, s.getDouble("level").toFloat())
                "cat" -> cat(s.getString("text"))
                "one" -> one(s.getString("what"))
                "say" -> say(key, speed, s.optBoolean("hit"))
                "part" -> part(key, i, speed)
                "piece" -> explain(key, i)
                "mean" -> mean(key, i)
                "how" -> how(key, i)
                "which" -> which(key, i, s.getInt("j"))
                "sit" -> sit(key)
                "turn" -> yourTurn(key)
                "bell" -> yourTurn(null, 2, text = BELL)
                "along" -> along(key, s.optJSONArray("fire")?.let { f -> List(f.length()) { f.getDouble(it) } })
                "spin" -> spin()
                "song" -> song(key)
                "lantern" -> lantern(s.getString("text"))
                "capsule" -> capsule()
                "warm" -> {
                    one("warm")
                    val k = due(1)[0]
                    remind(k)
                    sit(k)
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
        if (c.mode !in listOf(LISTEN, ALONG, TAP) || c.text == YOURS || cues.getOrNull(i + 1)?.text == YOURS) {
            val g = (i..min(i + 3, end)).firstOrNull { cues[it].text == YOURS || it > i && cues[it].key != null }
            val show = g?.let { cues[it].show }
            if (g != null && show != null) {
                val line = if (cues[g].text == YOURS) min(g + 1, end) else g
                return Ask(show, cues[g].mode, line, cues[line].text in book.say["first"].orEmpty())
            }
        }
        val show = (i downTo max(i - 12, 0)).firstNotNullOfOrNull { cues[it].show } ?: return null
        return Ask(show, TURN, if (c.who == "ren") min(i + 1, end) else i, false)
    }

    companion object {
        const val PRACTICE = -1

        // Quiet, for the player to speak in; the bell once the microphone hears (live).
        fun listening(host: KiriDrive, ask: Ask, live: Boolean) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            cue("snd", if (live) EAR else SOON, show = ask.show, mode = SPEAK)
            fx(if (live) "cue" else "tick", 0.02, 0.8f)
            t = 40.0
        }

        // The cat's answer. stars: 3 and 2 good, 1 close, 0 nothing heard; below: pool says why. combo: good ones in a
        // row before it. again: the phrase once more, slowly (its hard piece first), as the player has another try.
        fun answer(host: KiriDrive, ask: Ask, stars: Int, pool: String, combo: Int, again: Boolean, hard: Int?) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.4)
            cue("snd", GRADED, show = ask.show, mode = GRADE)
            if (stars >= 2) {
                run = combo
                yes(0.02)
                if (stars == 3) fx("coins", 2 * SIX, 0.6f)
                t = BEAT
            }
            cat(pick(book.say.getValue(pool)), ask.show, GRADE)
            if (again) {
                val i = ask.piece ?: hard
                if (i != null) part(ask.key, i, "0.8")
                if (ask.piece == null) say(ask.key, "0.8")
                t += 0.35 // the car's Bluetooth is late: the last of it is out before Vox listens
            }
        }

        // Before the last line: how the speaking went.
        fun review(host: KiriDrive) = KiriDrive(host.n, host.lesson, host.last, host = host) {
            scene("sneak", 0.0, 0.1)
            val g = host.good
            cat(pick(book.say.getValue(if (g >= host.asked) "spoke_all" else if (2 * g >= host.asked) "spoke_most" else "spoke_some")))
        }

        const val LISTEN = 0
        const val ALONG = 1 // say it with Ren
        const val TURN = 2 // say it alone
        const val QUIZ = 3 // something happens: what do you say?
        const val MEAN = 4 // what does this mean?
        const val HOW = 5 // how do you say this?
        const val WHICH = 6 // which of the two is it?
        const val TAP = 7 // tapped out, sound by sound
        const val SPEAK = 8 // Vox listens to what is said
        const val GRADE = 9 // and the cat says how it was

        const val STATION = "the station"
        const val BELL = "the bell"
        const val REELS = "the reels"
        const val YOURS = "your turn"
        const val JACKPOT = "jackpot"
        const val LANTERN = "a lantern lights"
        const val CAPSULE = "the capsule"
        const val SOON = "the ear opens"
        const val EAR = "listening"
        const val GRADED = "the grade"
        private const val BEAT = KiriBook.BEAT
        private const val BAR = KiriBook.BAR
        private const val SIX = KiriBook.SIX

        fun titleOf(lesson: Int): String = KiriBook.lessons.getOrNull(lesson)?.let { "Lesson ${lesson + 1}: ${it.title}" } ?: "Practice: what you know"
    }
}
