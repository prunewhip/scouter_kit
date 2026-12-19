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

// Radio Kiri: polite Japanese by ear, for driving. A show (a burning kitchen, a ghost samurai, a cat who explains)
// in which the same few phrases come round again and again: heard, said along, sung, then asked for. Everything is
// on one clock, 100 beats a minute in one key, so lines, songs and rewards run into each other without a cut.
//
// assets/kiri/kiri.json is the book: the sounds, the phrases, the little scenes and the episodes as steps. KiriDrive
// rolls a drive from it (guests, reels, questions, capsule: never twice the same) as a list of timed sounds, which
// the mixer in KiriPlayer.kt plays. KiriState remembers what was heard and on how many days.

class KiriSound(val name: String, val file: String, val seconds: Double, val gain: Float, val lead: Double = 0.0)

object KiriBook {
    const val RATE = 48000
    const val BEAT = 0.6
    const val BAR = 4 * BEAT
    const val SIX = BEAT / 4

    class Phrase(val key: String, val ja: String, val romaji: String, val en: String, val sixteenths: Int, val yells: List<String>)
    class Bit(val key: String, val guest: String, val what: String, val line: String, val joke: String)
    class Capsule(val tier: String, val weight: Int, val name: String, val says: String)
    class Episode(val title: String, val teaches: List<String>, val steps: JSONArray)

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
    var pan: Map<String, Float> = emptyMap()
        private set
    var scenes: Map<String, Map<String, Float>> = emptyMap() // how loud each layer of the music is
        private set
    var phrases: Map<String, Phrase> = emptyMap()
        private set
    var guests: List<String> = emptyList()
        private set
    var bits: List<Bit> = emptyList()
        private set
    var after: Map<String, List<String>> = emptyMap()
        private set
    var forgive: Map<String, String> = emptyMap()
        private set
    var reels: Map<String, String> = emptyMap()
        private set
    var spin: Map<String, String> = emptyMap()
        private set
    var capsules: List<Capsule> = emptyList()
        private set
    var hello: List<String> = emptyList()
        private set
    var bye: List<String> = emptyList()
        private set
    var youFirst: List<String> = emptyList()
        private set
    var gaps: List<Int> = emptyList()
        private set
    var episodes: List<Episode> = emptyList()
        private set

    @Volatile var ready = false
        private set

    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun <T> JSONObject.map(f: JSONObject.(String) -> T): Map<String, T> {
        val m = LinkedHashMap<String, T>()
        for (k in keys()) m[k] = f(k)
        return m
    }

    private fun sounds(o: JSONObject) = o.map { k ->
        val a = getJSONArray(k)
        KiriSound(k, a.getString(0), a.getDouble(1), a.getDouble(2).toFloat(), if (a.length() > 3) a.getDouble(3) else 0.0)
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
        pan = b.getJSONObject("pan").map { getDouble(it).toFloat() }
        scenes = b.getJSONObject("scenes").map { name -> getJSONObject(name).map { getDouble(it).toFloat() } }
        phrases = b.getJSONObject("phrases").map { k ->
            val p = getJSONObject(k)
            val beats = p.getJSONArray("beats")
            Phrase(k, p.getString("ja"), p.getString("ro"), p.getString("en"), (0 until beats.length()).sumOf { beats.getInt(it) }, p.getJSONArray("yell").strings())
        }
        guests = b.getJSONArray("guests").strings()
        val bs = b.getJSONArray("bits")
        bits = List(bs.length()) { i -> bs.getJSONArray(i).let { Bit(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4)) } }
        after = b.getJSONObject("after").map { getJSONArray(it).strings() }
        forgive = b.getJSONObject("forgive").map { getString(it) }
        reels = b.getJSONObject("reels").map { getString(it) }
        spin = b.getJSONObject("spin").map { getString(it) }
        val cs = b.getJSONArray("capsules")
        capsules = List(cs.length()) { i -> cs.getJSONArray(i).let { Capsule(it.getString(0), it.getInt(1), it.getString(2), it.getString(3)) } }
        hello = b.getJSONArray("hello").strings()
        bye = b.getJSONArray("bye").strings()
        youFirst = b.getJSONArray("youFirst").strings()
        gaps = b.getJSONArray("gaps").let { a -> List(a.length()) { a.getInt(it) } }
        val es = b.getJSONArray("episodes")
        episodes = List(es.length()) { i -> es.getJSONObject(i).let { Episode(it.getString("title"), it.getJSONArray("teaches").strings(), it.getJSONArray("steps")) } }
        ready = true
    }
}

// What the player has heard, on which days, and what Back and Next said about it. One small file.
object KiriState {
    class Phrase(val days: Map<String, Int>, val back: Int, val next: Int) {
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
    private fun phraseJson(key: String) = obj(obj(j, "phrases"), key)

    val drives: Int
        @Synchronized get() = j.optInt("drives") // finished
    val episodes: Int
        @Synchronized get() = j.optInt("episodes") // finished: the lanterns lit
    val light: Int
        @Synchronized get() = j.optInt("light") // the points
    val prizes: List<String>
        @Synchronized get() = list("prizes").let { a -> List(a.length()) { a.getString(it) } }

    var voice: String
        @Synchronized get() = j.optString("voice", "11")
        @Synchronized set(v) { j.put("voice", v); version++; save() }
    var level: String // calm, arcade, pachinko
        @Synchronized get() = j.optString("level", "arcade")
        @Synchronized set(v) { j.put("level", v); version++; save() }
    var told: Boolean // the rules were shown once
        @Synchronized get() = j.optBoolean("told")
        @Synchronized set(v) { j.put("told", v); save() }
    var words: Boolean
        @Synchronized get() = j.optBoolean("words", true)
        @Synchronized set(v) { j.put("words", v); version++; save() }

    @Synchronized
    fun phrase(key: String): Phrase? {
        val p = obj(j, "phrases").optJSONObject(key) ?: return null
        val d = p.optJSONObject("days") ?: JSONObject()
        return Phrase(d.keys().asSequence().associateWith { d.getInt(it) }, p.optInt("back"), p.optInt("next"))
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

    @Synchronized
    fun won(prize: String) {
        if (prize in prizes) return
        list("prizes").put(prize)
        version++
    }

    @Synchronized
    fun finished(d: KiriDrive) {
        j.put("drives", max(drives, d.n))
        if (d.episode >= 0) j.put("episodes", max(episodes, d.episode + 1))
        d.prize?.let { won(it) }
        if (d.episode < 0) for ((k, n) in d.heard) if (n >= 3) { // a Back is answered once the phrase has come round again
            val p = phraseJson(k)
            p.put("back", max(p.optInt("back") - 2, 0))
        }
        version++
        save()
    }
}

class KiriDrive(val n: Int, seed: Long = System.nanoTime()) {
    class Event(val at: Double, val sound: KiriSound, val gain: Float, val pan: Float, val voice: Boolean) {
        val from = (at * KiriBook.RATE).toLong()
        val to = from + (sound.seconds * KiriBook.RATE).toLong() + 2400
    }

    // key: a phrase said here. show: the phrase to put on the screen. mode: what you do meanwhile.
    class Cue(val at: Double, val who: String, val text: String, val key: String?, val show: String?, val mode: Int)
    class Turn(val at: Double, val layers: Map<String, Float>, val fade: Double)
    class Fire(val at: Double, val level: Float)

    private val rng = Random(seed)
    private val book = KiriBook
    private val ren = "ren" + KiriState.voice.let { if (it in book.voices) it else "11" }
    private val casino = mapOf("calm" to 0.4f, "pachinko" to 1.15f)[KiriState.level] ?: 1f
    private val shiny = KiriState.level == "pachinko"

    val events = ArrayList<Event>()
    val cues = ArrayList<Cue>()
    val turns = ArrayList<Turn>()
    val fires = ArrayList<Fire>()
    val parts = ArrayList<Double>() // where a scene starts: two quick Nexts go there
    val heard = LinkedHashMap<String, Int>()
    val episode: Int // -1: an encore
    val title: String
    var prize: String? = null
        private set
    var missing = 0 // lines the book has no sound for (a check looks at this)
        private set
    val seconds: Double

    private var t = 0.0
    private var run = 0
    private var cast = emptyList<String>()
    private val known: List<String>

    init {
        episode = episodeOf(n)
        title = titleOf(n)
        val taught = book.episodes.filterIndexed { i, _ -> 2 * i + 1 < n }.flatMap { it.teaches }
        known = book.phrases.keys.filter { it in taught || KiriState.phrase(it) != null }.ifEmpty { book.episodes[0].teaches }
        scene("sneak", 0.0, 1.2)
        cue("ren", "ラジオ霧。")
        fx("tune_in")
        t = BEAT / 2
        t += put(line("ren", "こちらは、ラジオ、きり。", "0.92"), "ren", 1f) + 0.1
        if (episode >= 0) play(book.episodes[episode].steps) else encore()
        snap(BEAT)
        scene("off", t, 1.5 * BEAT)
        fx("lift", t, 0.8f)
        seconds = t + 1.6 * BEAT
        events.sortBy { it.from }
        cues.sortBy { it.at }
        turns.sortBy { it.at }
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
        fx(if (long) "fill" else "lift", t - (if (long) 2 * BEAT else BEAT), 0.9f)
    }

    // ---- parts

    private fun name(who: String) = if (who == "ren") ren else who

    private fun line(who: String, text: String, speed: String = "1.0"): KiriSound? {
        val s = book.said["${name(who)}|$speed|$text"]
        if (s == null) {
            missing++
            Log.w(ScouterService.TAG, "kiri: no sound for $who $speed $text")
        }
        return s
    }

    private fun put(s: KiriSound?, who: String, gain: Float, at: Double = t): Double {
        if (s == null) return 0.5
        events += Event(max(at, 0.0), s, gain, book.pan[who] ?: 0f, true)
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
    private fun yes(at: Double = t, gain: Float = 0.8f) {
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

    private fun ja(key: String) = book.phrases.getValue(key).ja
    private fun <T> pick(l: List<T>) = l[rng.nextInt(l.size)]

    // ---- lines

    private fun speak(who: String, text: String, speed: String = "1.0", hit: Boolean = false, rest: Double = 0.0, key: String? = null) {
        val s = line(who, text, speed)
        snap(if (hit) 2 * SIX else SIX)
        cue(who, text, key)
        if (hit) {
            yes()
            t += SIX
        }
        t += put(s, who, 1f) + 0.1 + rest * BEAT
    }

    private fun cat(text: String, rest: Double = 0.0) = speak("cat", text, rest = rest)
    private fun say(key: String, who: String = "ren", speed: String = "1.0", hit: Boolean = false) = speak(who, ja(key), speed, hit, key = key)

    private fun yourTurn(key: String) {
        snap(2 * SIX)
        cue("snd", YOURS, show = key, mode = TURN)
        fx("cue", gain = 0.9f)
        t += BAR
    }

    private fun bell() {
        snap(2 * SIX)
        cue("snd", BELL, mode = TURN)
        fx("cue", gain = 0.9f)
        t += 2 * BEAT
    }

    // A guest wants something and Ren has the phrase for it. ask: you go first. flip: the phrase, then the guest.
    private fun bit(key: String, guest: String, ask: Boolean = false, flip: Boolean = false) {
        val b = book.bits.firstOrNull { it.key == key && it.guest == guest } ?: return
        cat(b.what)
        if (flip) {
            say(key, hit = true)
            speak(guest, b.line)
        } else {
            speak(guest, b.line)
            if (ask) yourTurn(key)
            say(key, hit = true)
        }
        cat(b.joke)
    }

    // ---- what comes back, and when

    // The phrases to bring back: overdue first. Back on the wheel brings one sooner, Next sends it away for longer.
    private fun due(count: Int, skip: List<String> = emptyList()): List<String> {
        val today = LocalDate.now()
        val ranked = known.filter { it !in skip }.map { k ->
            val p = KiriState.phrase(k)
            val days = p?.days?.keys?.sorted() ?: emptyList()
            val since = days.lastOrNull()?.let { ChronoUnit.DAYS.between(LocalDate.parse(it), today).toDouble() } ?: 2.0
            val gap = if (days.isEmpty()) 1 else book.gaps[min(days.size + (p?.next ?: 0) / 2, book.gaps.size) - 1]
            k to since / gap + 0.5 * min(p?.back ?: 0, 4) - 0.02 * (p?.times ?: 0) + rng.nextDouble() * 0.4
        }.sortedByDescending { it.second }.map { it.first }
        return if (ranked.isEmpty()) ranked else List(count) { ranked[it % ranked.size] }
    }

    private fun recall(key: String) {
        val options = book.bits.filter { it.key == key }
        if (options.isNotEmpty()) return bit(key, pick(options).guest, ask = true)
        cat(pick(book.phrases.getValue(key).yells)) // no scene of its own: a prompt does it
        yourTurn(key)
        say(key, hit = true)
        cat(book.phrases.getValue(key).en)
    }

    // ---- set pieces

    // Three times with Ren, slow to natural, a chime after each whatever you did.
    private fun along(key: String, fire: List<Double>?) {
        scene("along")
        for ((i, speed) in listOf("0.8", "0.9", "1.0").withIndex()) {
            snap(2 * SIX)
            cue("ren", ja(key), key, mode = ALONG)
            fx("cue", gain = 0.8f)
            t += BEAT / 2
            t += put(line("ren", ja(key), speed), "ren", 1f) + 0.05
            snap(SIX)
            yes()
            if (fire != null) {
                fx("sizzle")
                fires += Fire(t, fire[i].toFloat())
            }
            t += BEAT
        }
        fx("coins", gain = 0.8f)
        speak("ren", "お見事でございます。")
        cat("Well done, he says.")
        scene("walk")
    }

    // Reels to follow by ear: each stops on a word, on the beat, and Daifuku calls it on the next.
    private fun spin() {
        val luck = rng.nextDouble()
        val kind = if (luck < 0.3) "three" else if (luck < 0.8) "two" else "none"
        val s = book.reels.keys.shuffled(rng)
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
            for (k in 0 until ticks) fx("tick", t + k * SIX)
            t += ticks * SIX
            cue("ren", sym)
            fx(if (got.take(i + 1).all { it == got[0] }) listOf("yes_04", "yes_06", "yes_10")[i] else "yes_02", gain = 0.75f)
            put(line("ren", "$sym。"), "ren", 1f, t + SIX / 2)
            put(line("cat", book.reels.getValue(sym)), "cat", 1f, t + BEAT)
            t += 2 * BEAT
        }
        cue("snd", if (kind == "three") JACKPOT else "the spin")
        fx(mapOf("three" to "jackpot", "two" to "cascade").getOrDefault(kind, "soclose"))
        if (kind == "three") cheer(t + BAR)
        t += mapOf("three" to 7, "two" to 3).getOrDefault(kind, 2) * BEAT
        cat(book.spin.getValue(kind))
        scene("walk")
    }

    private fun cheer(at: Double) {
        for ((i, g) in GANG.withIndex()) put(line(g, "おめでとうございます。"), g, 0.55f, at + 0.03 * i)
    }

    private fun sing(who: String, key: String, at: Double, gain: Float) {
        val s = book.sung["${name(who)}|$key"]
        if (s == null) missing++ else put(s, who, gain, at - s.lead)
    }

    // Ren's tune. One phrase: he sings, you sing, the inn joins in. Two: Ren sings the first and they answer.
    private fun song(a: String, b: String?) {
        bar()
        val all = listOf("ren") + GANG
        val r = listOf("ren")
        val you = null to emptyList<String>()
        val tune = "" to emptyList<String>()
        val plan: List<Pair<String?, List<String>>> = if (b != null && b != a) listOf(tune, a to r, b to GANG.drop(1), a to r, you, a to r, b to GANG, you,
            a to r, b to GANG, a to all, b to all)
        else listOf(tune, tune, a to r, a to r, you, a to r, you, a to listOf("ren", "samurai"), a to listOf("ren", "tanuki", "lady"), a to all, a to all)
        scene("song", fade = 0.02)
        var yours = 0
        for ((i, p) in plan.withIndex()) {
            val (key, who) = p
            if (key == null) {
                turns += Turn(t, book.scenes.getValue("yours"), 0.05)
                turns += Turn(t + BAR, book.scenes.getValue("song"), 0.05)
                cue("snd", YOURS, show = a, mode = TURN)
                if (yours++ == 0) put(line("cat", "Your turn!"), "cat", 0.9f, t - 0.75)
            } else if (key.isEmpty()) cue("snd", "the tune")
            else {
                cue(who[0], ja(key), key, t - 0.15, mode = ALONG)
                for ((k, w) in who.withIndex()) sing(w, key, t + 0.010 * k, floatArrayOf(1f, 0.8f, 0.66f, 0.58f)[who.size - 1])
                // a short phrase leaves half a bar: it echoes
                if (book.phrases.getValue(key).sixteenths <= 8) sing(if (who.size > 1) who.last() else "tanuki", key, t + 2 * BEAT, 0.55f)
                if (plan.size - i == 2) put(line("cat", "Everybody!"), "cat", 0.9f, t - 0.75)
            }
            t += BAR
        }
        fx("cascade", gain = 0.8f)
        yes()
        scene("walk", fade = 0.3)
        t += 1.5 * BEAT
    }

    // Daifuku yells a situation. First there is a gap for you, then it speeds up; on the music's half bars.
    private fun lightning(keys: List<String>, old: Int) {
        bar()
        scene("rush", fade = 0.02)
        cue("snd", "lightning round")
        fx("jackpot", gain = 0.35f)
        t += BAR
        val qs = ArrayList(keys.distinct().flatMap { k -> book.phrases.getValue(k).yells.shuffled(rng).take(if (old < 4) 4 else 3).map { k to it } }.shuffled(rng))
        for ((j, k) in due(old, keys).withIndex()) qs.add(min(3 + 2 * j, qs.size), k to pick(book.phrases.getValue(k).yells))
        run = max(run, 4)
        for ((i, q) in qs.withIndex()) {
            val (key, yell) = q
            val s = line("cat", yell)
            cue("cat", yell, mode = QUIZ)
            put(s, "cat", 1f)
            val beats = ceil((s?.seconds ?: 1.0) / BEAT - 0.1)
            if (i < 4) { // a gap that is yours
                fx("cue", t + beats * BEAT, 0.7f)
                t += 6 * BEAT
            } else t += (if (i >= qs.size - 3 && beats <= 2) 2 else 4) * BEAT // then faster
            val who = if (i % 3 != 2) "ren" else pick(GANG)
            cue(who, ja(key), key, t - 0.15)
            sing(who, key, t, 1f)
            yes(gain = 0.65f)
            if (i >= 5) fx("coins", t + 2 * BEAT, 0.35f)
            t += BAR
        }
        cue("snd", JACKPOT)
        fx("jackpot")
        cheer(t + BAR)
        scene("walk", t + 2 * BEAT, 2 * BEAT)
        t += 7 * BEAT
    }

    private fun lantern(text: String) {
        snap(2 * SIX)
        cue("snd", LANTERN)
        fx("lantern")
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
        fx("capsule")
        t += 2 * BEAT
        fx("reveal_" + got.tier)
        t += (mapOf("N" to 1.0, "R" to 1.5, "SR" to 2.0, "SSR" to 4.0, "UR" to 9.0)[got.tier] ?: 1.0) * BEAT
        prize = got.name
        cat(got.says)
    }

    private fun goodbye(lines: List<String>) {
        speak("ren", "またのお越しを、お待ちしております。")
        for (l in lines) cat(l)
    }

    // No new phrases: whatever is due, in new mouths, and you go first.
    private fun encore() {
        scene("sneak")
        cat(pick(book.hello))
        scene("walk")
        val due = due(4)
        for (i in 0 until 3) recall(due[i])
        cat("Smooth. Suspiciously smooth. Have a spin.")
        spin()
        song(due[0], due[1])
        scene("walk")
        recall(due[3])
        cat("Lightning! Everything you know is in here. Which is a lot, by the way.")
        lightning(due.take(2), 5)
        cat("One capsule. Don't let the raccoon see.")
        capsule()
        goodbye(listOf(pick(book.bye)))
    }

    // ---- an episode, step by step

    private fun who(s: String) = if (s.startsWith("$")) cast.getOrElse(s.drop(1).toInt()) { book.guests[0] } else s

    private fun play(steps: JSONArray) {
        for (i in 0 until steps.length()) {
            val cast3 = steps.optJSONArray(i)
            if (cast3 != null) { // who is on tonight
                cast = book.guests.filter { it != cast3.getString(2) }.shuffled(rng).take(cast3.getInt(1))
                continue
            }
            val s = steps.getJSONObject(i)
            val rest = s.optDouble("rest", 0.0)
            val key = if (s.isNull("key")) null else s.optString("key").ifEmpty { null }
            val speed = s.optDouble("speed", 1.0).toString()
            when (val op = s.getString("op")) {
                "scene" -> scene(s.getString("name"))
                "fire" -> fires += Fire(t, s.getDouble("level").toFloat())
                "cat" -> cat(s.getString("text"), rest)
                "ja" -> speak(who(s.getString("who")), s.getString("text"), speed, rest = rest, key = key)
                "say" -> say(key!!, who(s.optString("who", "ren")), speed, s.optBoolean("hit"))
                "bit" -> bit(key!!, who(s.getString("guest")), s.optBoolean("ask"), s.optBoolean("flip"))
                "along" -> along(key!!, s.optJSONArray("fire")?.let { f -> List(f.length()) { f.getDouble(it) } })
                "spin" -> spin()
                "song" -> song(s.getString("a"), s.optString("b").ifEmpty { null })
                "lightning" -> lightning(s.getJSONArray("keys").let { a -> List(a.length()) { a.getString(it) } }, s.optInt("old"))
                "lantern" -> lantern(s.getString("text"))
                "capsule" -> capsule()
                "bell" -> bell()
                "review" -> for (k in due(s.optInt("n", 1), book.episodes[episode].teaches)) {
                    cat(pick(book.youFirst))
                    recall(k)
                }
                "after" -> book.after.getValue(who(s.getString("guest"))).let {
                    speak(who(s.getString("guest")), it[0])
                    cat(it[1])
                }
                "forgive" -> cat(book.forgive.getValue(who(s.getString("guest"))))
                "bye" -> goodbye(s.getJSONArray("lines").let { a -> List(a.length()) { a.getString(it) } })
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

    companion object {
        const val LISTEN = 0
        const val ALONG = 1 // say it with them
        const val TURN = 2 // say it alone
        const val QUIZ = 3 // Daifuku yells a situation: what do you say?
        const val BELL = "the bell"
        const val REELS = "the reels"
        const val YOURS = "your turn"
        const val JACKPOT = "jackpot"
        const val LANTERN = "a lantern lights"
        const val CAPSULE = "the capsule"
        private const val BEAT = KiriBook.BEAT
        private const val BAR = KiriBook.BAR
        private const val SIX = KiriBook.SIX
        private val GANG = listOf("samurai", "tanuki", "lady")

        // Episode, encore, episode, encore... then encores for good, until there are new episodes. -1: an encore.
        private fun episodeOf(n: Int) = if (n % 2 == 1 && n / 2 < KiriBook.episodes.size) n / 2 else -1

        fun titleOf(n: Int): String = episodeOf(n).let { if (it >= 0) "Episode ${it + 1}: ${KiriBook.episodes[it].title}" else "Encore: everything you know, remixed" }
    }
}
