package scouterkit.ssh

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Radio Kiri's page: Vox's Japanese tab, and all of the app under its own icon. A world of its own next to Vox's dark
// cards: the inn at night, one big lantern to press, and a paper note that always says the one thing to do now.
// Before a lesson the arrows beside the lantern go from one lesson to the next, and "All lessons" is the whole list. While
// one plays they are the same buttons as on the steering wheel, so pressing one here teaches the other. All the rest is
// behind Menu, on sheets of paper that slide over the night.
class KiriPage(private val a: Activity) {
    companion object {
        const val NIGHT = 0xFF0B0C24.toInt()
        const val GROUND = 0xFF100E28.toInt()
        const val LAMP = 0xFFFFB347.toInt()
        const val PAPER = 0xFFF8F0DF.toInt()
        const val RED = 0xFFC8402F.toInt() // a seal's
        const val INK = 0xFF1C1A3A.toInt()
        const val SOFT = 0xFF5C5674.toInt() // small print on paper
        const val DUSK = 0xFF2A2659.toInt()
        const val EDGE = 0xFF5A55A0.toInt()
        const val FAINT = 0xFFE2D3B4.toInt() // lines on paper
        private const val MIST = 0xFFB7B4DE.toInt()
        private const val GLOW = 0xFFFFC14D.toInt()
        private val TIERS = mapOf("N" to 0xFF8C8778.toInt(), "R" to 0xFF2F7DB8.toInt(), "SR" to 0xFF8A4FBF.toInt(), "SSR" to 0xFFC28A12.toInt(), "UR" to RED)
        private val LEVELS = listOf(Triple("calm", "Calm", "Soft coins"), Triple("arcade", "Arcade", "Bright and busy"), Triple("pachinko", "Pachinko", "Everything rings"))
        private val PACES = listOf(Triple("slow", "Slow", "Lots of time"), Triple("easy", "Easy", "Relaxed"), Triple("normal", "Normal", "A bit quicker"), Triple("fast", "Fast", "Keeps you busy"))
        private val BEDS = listOf(Triple("soft", "Soft", "Voices first"), Triple("medium", "Medium", "A bit more"), Triple("loud", "Loud", "Like a radio"))
        val SERIF: Typeface = Typeface.create(Typeface.SERIF, 700, false)
        val SERIF_PLAIN: Typeface = Typeface.create(Typeface.SERIF, 400, false)
    }

    val view = FrameLayout(a)
    private val stage = KiriStage(a)
    private val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; clipChildren = false } // the note's tail
    private val count = word("", 14f, 0xFFFFE9B8.toInt(), SERIF)
    private val note = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
    private val paper = KiriNote(PAPER, a.dp(22).toFloat(), a.dp(16).toFloat())
    private val head = word("", 15.5f, RED, SERIF)
    private val big = word("", 25f, INK, SERIF)
    private val mid = word("", 16f, INK, SERIF_PLAIN)
    private val small = word("", 15.5f, SOFT, SERIF_PLAIN)
    private val bar = KiriBar(a, LAMP, DUSK)
    private val episode = word("", 13f, MIST, Ui.REGULAR)
    private val lantern = KiriLantern(a)
    private val goLabel = word("Start", 16f, PAPER, SERIF)
    private val backLabel = word("Say it again", 15f, PAPER, SERIF)
    private val nextLabel = word("Skip", 15f, PAPER, SERIF)
    private val list by lazy { pill("All lessons", 0x402A2659, PAPER, EDGE, 16f) { lessons() } }
    private val practice by lazy { pill("Practice", 0x402A2659, PAPER, EDGE, 16f) { KiriPlayer.play(a, KiriDrive.PRACTICE) } }
    private val backFace = KiriKey(a, false)
    private val nextFace = KiriKey(a, true)
    private var pick: Int? = null // the lesson the arrows stopped at: the lantern starts it
    // and while it plays, in the same places
    private val lost by lazy { pill("I don't know", 0x402A2659, PAPER, EDGE) { if (KiriPlayer.misheardNow) KiriPlayer.misheard() else KiriPlayer.lost() } }
    private val onward by lazy { pill("Next lesson", 0x402A2659, PAPER, EDGE) { KiriPlayer.nextLesson(a) } }
    private val pace by lazy { pill("", 0xB80B0C24.toInt(), PAPER) { faster() } }
    private var sheet: View? = null
    private val ears by lazy { pill("", LAMP, INK) { hear() } }
    private var asked = false
    private var spare = 0 // below the sheets' text: Vox's tab bar
    private var visible = false

    private val tick = object : Runnable {
        override fun run() {
            paint()
            view.postDelayed(this, 500)
        }
    }

    // Sing along: the syllable of the tune that sounds now.
    private val karaoke = object : Runnable {
        override fun run() {
            val d = KiriPlayer.drive
            val text = mid.text.toString()
            val at = KiriPlayer.position
            val m = d?.marks?.lastOrNull { it.at <= at + 0.05 }?.takeIf { KiriPlayer.playing && it.read == text && at - it.at < 0.9 }
            val key = "$text ${m?.n}"
            if (key != sungNow) {
                sungNow = key
                val x = SpannableString(text)
                for ((n, w) in Regex("[^- ]+").findAll(text).withIndex()) {
                    if (n == m?.n) {
                        val from = w.range.first
                        x.setSpan(ForegroundColorSpan(RED), from, w.range.last + 1, 0)
                        x.setSpan(StyleSpan(Typeface.BOLD), from, w.range.last + 1, 0)
                        x.setSpan(UnderlineSpan(), from, w.range.last + 1, 0)
                    }
                }
                if (text.isNotEmpty()) mid.text = x
            }
            view.postDelayed(this, if (m != null) 50 else 150)
        }
    }
    private var sungNow = ""

    init {
        KiriPlayer.prepare(a)
        view.setBackgroundColor(GROUND)
        view.addView(stage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        build()
        view.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (!KiriBook.ready) Thread { // the words and the prizes are in the book
            runCatching { KiriBook.load(a.applicationContext) }.onFailure { android.util.Log.e(ScouterService.TAG, "kiri: the book cannot be read", it) }
            a.runOnUiThread { if (!a.isDestroyed) paint() }
        }.start()
        room(0)
    }

    // Space kept free at the bottom (Vox's tab bar).
    fun room(px: Int) {
        spare = px
        column.setPadding(a.dp(16), a.dp(12), a.dp(16), px + a.dp(10))
    }

    fun show() {
        if (visible) return
        visible = true
        KiriPlayer.onChange = { paint() }
        KiriPlayer.seen(a)
        KiriEar.fetch(a, false) { a.runOnUiThread { arrived() } } // by itself only where it costs nothing
        view.post(tick)
        view.post(karaoke)
        if (!KiriState.told) { // the very first time: the rules, then straight into the first drive
            KiriState.told = true
            view.post { if (sheet == null) how() }
        }
    }

    fun hide() {
        if (!visible) return
        visible = false
        view.removeCallbacks(tick)
        view.removeCallbacks(karaoke)
        stage.live = false
        lantern.live = false
        KiriPlayer.onChange = null
    }

    private fun arrived() {
        KiriPlayer.wakeEar()
        if (visible) paint()
    }

    // The next speed, round and round; heard at once.
    private fun faster() {
        KiriState.pace = PACES[(PACES.indexOfFirst { it.first == KiriState.pace } + 1) % PACES.size].first
        KiriPlayer.tune()
        paint()
    }

    // What is missing for being graded, asked for: the ear (a download), then the microphone.
    private fun hear() {
        if (!KiriEar.ready(a)) KiriEar.fetch(a, true) { a.runOnUiThread { arrived() } }
        if (!KiriPlayer.mayHear(a)) a.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 62)
        paint()
    }

    // A debug build's test: that sheet, by its name.
    fun sheet(name: String) = when (name) {
        "lessons" -> lessons()
        "menu" -> menu()
        "words" -> words()
        "stories" -> stories()
        "progress" -> grades()
        "sound" -> sound()
        else -> how()
    }

    // Closes an open sheet; false when there was none.
    fun back(): Boolean {
        val s = sheet ?: return false
        sheet = null
        val panel = s.findViewWithTag<View>("panel")
        s.animate().alpha(0f).setDuration(180).start()
        panel.animate().translationY(panel.height.toFloat()).setDuration(200).withEndAction { view.removeView(s) }.start()
        return true
    }

    // ---- small pieces

    private fun word(value: String, size: Float, color: Int, face: Typeface, center: Boolean = true) = TextView(a).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = face
        if (center) gravity = Gravity.CENTER
    }

    private fun wide(h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = 0) = lp(h = h).apply { topMargin = a.dp(top) }
    private fun wrap() = lp(ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun pill(label: String, fill: Int, ink: Int, edge: Int = 0, size: Float = 15f, onClick: () -> Unit) = word(label, size, ink, SERIF).apply {
        val r = a.dp(100).toFloat()
        background = ripple(rounded(fill, r, if (edge != 0) a.dp(1) else 0, edge), r)
        setPadding(a.dp(16), a.dp(9), a.dp(16), a.dp(9))
        maxLines = 1
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onClick()
        }
        pressable(0.96f)
    }

    // ---- the night

    private fun build() {
        val top = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(count.apply {
            background = rounded(0xB80B0C24.toInt(), a.dp(100).toFloat())
            setPadding(a.dp(14), a.dp(9), a.dp(16), a.dp(9))
            setOnClickListener { points() }
            pressable(0.96f)
        }, wrap())
        top.addView(pace, wrap().apply { leftMargin = a.dp(8) })
        top.addView(View(a), lp(0, 1, 1f))
        top.addView(pill("Menu", PAPER, INK) { menu() }, wrap())
        column.addView(top)
        column.addView(View(a), lp(h = 0, weight = 1f)) // Ren, Daifuku and the inn show here (the stage behind)

        note.background = paper
        note.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(8))
        big.maxLines = 1
        big.setAutoSizeTextTypeUniformWithConfiguration(15, 25, 1, TypedValue.COMPLEX_UNIT_SP)
        mid.maxLines = 1
        mid.setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, TypedValue.COMPLEX_UNIT_SP)
        small.maxLines = 3
        small.ellipsize = TextUtils.TruncateAt.END
        note.addView(head)
        note.addView(big, lp(h = a.dp(38)))
        note.addView(mid, lp(h = a.dp(26)))
        note.addView(small)
        note.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> stage.foot = v.top }
        column.addView(note, wide(a.dp(134)))

        column.addView(bar, wide(a.dp(6), 12))
        episode.maxLines = 1
        episode.ellipsize = TextUtils.TruncateAt.END
        column.addView(episode, wide(top = 5))

        val keys = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        keys.addView(key(backFace, backLabel, 66) { if (choosing) turn(-1) else KiriPlayer.back() }, lp(0, weight = 1f))
        keys.addView(key(lantern, goLabel, 112) { start() }, lp(0, weight = 1.1f))
        keys.addView(key(nextFace, nextLabel, 66) { if (choosing) turn(1) else KiriPlayer.next() }, lp(0, weight = 1f))
        column.addView(keys, wide(top = 4))
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; minimumHeight = a.dp(40) }
        row.addView(list, lp(0, weight = 1f))
        row.addView(practice, lp(0, weight = 1f).apply { leftMargin = a.dp(8) })
        row.addView(lost, lp(0, weight = 1f))
        row.addView(onward, lp(0, weight = 1f).apply { leftMargin = a.dp(8) })
        column.addView(ears, wide(top = 8))
        column.addView(row, wide(top = 8))
    }

    private fun key(face: View, label: TextView, size: Int, onClick: () -> Unit) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(face, lp(a.dp(size), a.dp(size)))
        addView(label, wide(top = if (size > 100) 0 else 5))
        contentDescription = label.text
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onClick()
        }
        pressable(0.94f)
    }

    // Nothing plays and nothing is paused: the arrows choose a lesson.
    private val choosing get() = KiriPlayer.drive == null && !KiriPlayer.playing

    // The lesson an arrow goes to: beside the one on the note; else back to the last one played, or on to the next.
    private fun beside(step: Int): Int? {
        if (!KiriBook.ready) return null
        val at = pick ?: if (KiriPlayer.done == null) KiriState.auto else -1
        val to = when {
            at >= 0 -> at + step
            step < 0 -> KiriState.lastLesson
            else -> KiriPlayer.done?.lesson?.takeIf { it >= 0 }?.plus(1) ?: KiriState.new.takeIf { it >= 0 } ?: max(KiriState.place, 0)
        }
        return to.takeIf { it in KiriBook.lessons.indices }
    }

    private fun turn(step: Int) {
        KiriPlayer.click(if (step < 0) KiriPlayer.BACK else KiriPlayer.NEXT)
        pick = beside(step) ?: return
        paint()
    }

    private fun start() {
        val p = pick
        KiriPlayer.click(KiriPlayer.PLAY)
        if (choosing && p != null) KiriPlayer.play(a, p) else KiriPlayer.toggle(a)
        if (KiriPlayer.playing && KiriEar.ready(a) && !KiriPlayer.mayHear(a) && !asked) { // once; the button stays
            asked = true
            a.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 62)
        }
    }

    private fun say(t: TextView, s: String) {
        if (t.text.toString() != s) t.text = s
        val v = if (s.isEmpty()) View.GONE else View.VISIBLE
        if (t.visibility != v) t.visibility = v
    }

    // ---- what the note says: always the one thing to do now

    private class Says(val head: String, val big: String, val mid: String = "", val small: String = "", val turn: Boolean = false)

    private fun says(d: KiriDrive?, on: Boolean): Says {
        pick?.let { if (!on && d == null) return lesson(it) }
        KiriPlayer.problem?.let { if (!on) return Says("Something went wrong", "Tap the lantern", small = it) }
        if (on && (KiriPlayer.loading || d == null)) return Says("One second", "Lighting the lanterns")
        if (!on) return when {
            d != null -> Says("Paused", "Tap the lantern", small = "It goes on from the line you were at.")
            KiriPlayer.done != null -> ended(KiriPlayer.done!!)
            KiriState.drives == 0 -> Says("Welcome to the inn", "Tap the lantern", small = "Then just listen. I explain everything.")
            KiriBook.ready && KiriState.auto >= 0 -> lesson(KiriState.auto)
            KiriState.readyForNew() && KiriBook.ready -> Says("Ready when you are", "Tap the lantern", small = KiriDrive.titleOf(KiriState.new))
            KiriState.auto == KiriDrive.SINGS -> Says("Ready when you are", "Tap the lantern", small = "A sing-along: all your songs, no questions.")
            KiriState.today -> Says("Done for today, if you like", "Tap for more", small = "A little practice, nothing new. Or pick a lesson with the arrows.")
            else -> Says("Ready when you are", "Tap the lantern", small = "A little practice. Nothing new.")
        }
        if (d == null) return Says("Listen", "")
        if (d.host != null) spoken(d)?.let { return it }
        val i = d.cueAt(KiriPlayer.position)
        val c = d.cues[i]
        when (c.text) {
            KiriDrive.LANTERN -> return Says("A new lantern lights up", "One more phrase")
            KiriDrive.CAPSULE -> return Says("You won a capsule", d.prize ?: "What is inside?")
            KiriDrive.VERDICT -> return Says("Your grade", "And it is...")
        }
        if (c.mode == KiriDrive.FACT) return Says("A true story", d.fact.orEmpty(), small = c.text)
        if (c.mode == KiriDrive.FOUND) return Says(if (d.lesson >= 0 || d.host?.lesson?.let { it >= 0 } == true) "Quick quiz" else if (d.lesson in KiriDrive.TESTS) "Test" else "Your big quiz", c.text.trimEnd('.'))
        if (c.mode == KiriDrive.SUM) {
            val rank = KiriBook.rank(KiriState.light)
            return if (c.text == KiriDrive.RANK || c.text == rank?.says) Says("You've been promoted!", rank?.name.orEmpty()) else sum(d.host ?: d, "Well done")
        }
        val mine = c.text == KiriDrive.YOURS
        val head = when (c.mode) {
            KiriDrive.TURN -> "Your turn! Say it out loud"
            KiriDrive.ALONG -> "Sing it with Ren"
            KiriDrive.TAP -> "One sound for each tick"
            KiriDrive.QUIZ, KiriDrive.HOW -> if (mine) "Your turn! Say it in Japanese" else "Say it in Japanese"
            KiriDrive.MEAN -> if (mine) "Your turn! What does it mean?" else "What does it mean?"
            KiriDrive.SLOWLY -> "Your turn! Slowly"
            else -> if (c.who == "hana") "Hana says" else "Listen"
        }
        val turn = mine || c.mode == KiriDrive.TURN || c.mode == KiriDrive.SLOWLY || c.mode == KiriDrive.ALONG // gold: now it is you
        if (c.text == KiriDrive.BELL) return Says("That is the bell", "Your turn!", small = "When you hear it, say it out loud.", turn = true)
        // the phrase or the piece of the moment stays up while Daifuku talks about it
        val show = c.show ?: if (turn) null else (i downTo max(i - 6, 0)).firstNotNullOfOrNull { d.cues[it].show }
        val p = show?.let { KiriBook.phrases[it.substringBefore('/')] }
        if (p == null || !KiriState.words) return Says(head, if (mine) "Say it!" else "Just listen", turn = turn)
        val part = show.orEmpty().substringAfter('/', "").toIntOrNull()?.let { p.parts.getOrNull(it) }
        val romaji = part?.romaji ?: p.romaji
        val sounds = part?.read ?: p.read
        val en = part?.en ?: p.en
        return when (c.mode) { // a question never shows its answer
            KiriDrive.QUIZ -> Says(head, en, small = if (mine || c.text.startsWith("In Japanese") || KiriDrive.ja(c.who)) "" else c.text, turn = turn)
            KiriDrive.HOW -> Says(head, en, turn = turn)
            KiriDrive.MEAN -> Says(head, romaji, sounds, turn = turn)
            else -> Says(head, romaji, sounds, en, turn)
        }
    }

    // The lesson the lantern starts.
    private fun lesson(i: Int): Says {
        val p = KiriBook.phrases[KiriBook.lessons[i].key] ?: return Says("Lesson ${i + 1}", "Tap the lantern")
        val known = KiriState.knows(i)
        return Says("Lesson ${i + 1}" + if (known) "  ✓" else if (i == KiriState.new) ": next up" else "", p.en.trimEnd('.'), if (known) p.romaji else "",
            if (KiriState.redo() == i) "This one keeps slipping away. Tap the lantern to hear it again." else if (known) "Tap the lantern to play it again" else "Tap the lantern to start")
    }

    // What a drive brought, and for what.
    private fun sum(d: KiriDrive, head: String) = if (d.asked == 0) Says(head, "Nicely listened", small = "Points come when you say it.")
        else Says(head, "+${d.earned} points", small = "${d.asked} ${if (d.asked == 1) "answer" else "answers"}, ${d.average} of 100 on average.")

    private fun ended(d: KiriDrive): Says {
        if (d.lesson == KiriDrive.SINGS) return Says("What a show!", "Tap for more", small = "Every song you know, sung.")
        if (d.lesson >= 0 && !d.played && !KiriState.knows(d.lesson)) return Says("Lesson ${d.lesson + 1}", "Skipped through", small = "So it isn't ticked yet. The arrow takes you back to it, or on.")
        if (d.results.isEmpty()) return sum(d, if (d.mine.values.any { it }) "Said from memory! Tap for more" else "Done. Tap for more")
        val yes = d.results.values.count { it }
        val no = d.results.filter { !it.value }.keys.map { named(it) }.distinct()
        val all = d.outOf
        return Says(if (d.lesson >= 0) "Your quiz" else if (d.lesson in KiriDrive.TESTS) "Your test" else "Your big quiz", "${KiriState.grade(yes, all)}: $yes of $all right", small = if (no.isEmpty()) "All of them! It's in Progress." else "To practice: " + no.joinToString(", "))
    }

    // While it waits for the player, hears them, and says how it was. The answer stays hidden when it was asked for.
    private fun spoken(d: KiriDrive): Says? {
        val c = d.cues[d.cueAt(KiriPlayer.position)]
        val ask = KiriPlayer.asking ?: return null
        val p = KiriBook.phrases[ask.key] ?: return null
        val i = if (c.mode == KiriDrive.FIX) c.show.orEmpty().substringAfter('/', "").toIntOrNull() else KiriPlayer.aim ?: ask.piece
        val part = i?.let { p.parts.getOrNull(it) }
        val romaji = part?.romaji ?: p.romaji
        val sounds = part?.read ?: p.read
        val en = part?.en ?: p.en
        fun asked(head: String) = when {
            KiriPlayer.aim != null -> Says(head, romaji, sounds, "Just this part", true)
            ask.mode == KiriDrive.MEAN -> Says(head, romaji, small = "What does it mean, in English?", turn = true)
            ask.mode != KiriDrive.TURN && ask.mode != KiriDrive.SLOWLY -> Says(head, en, small = "In Japanese", turn = true)
            !KiriState.words -> Says(head, en, turn = true)
            else -> Says(head, romaji, sounds, if (ask.mode == KiriDrive.SLOWLY) "Slowly, on the beat" else "On the beat", true)
        }
        val heard = KiriPlayer.heard.let { if (it.length > 30) it.take(29).trim() + "…" else it }
        return when (c.mode) {
            KiriDrive.HOLD -> asked("Your turn! Press Next, then say it")
            KiriDrive.SPEAK -> asked(if (c.text != KiriDrive.EAR) "One moment" else if (KiriPlayer.landed.isEmpty()) "I'm listening. Sing it!"
                else "✓ " + KiriPlayer.landed.mapNotNull { n -> p.parts.getOrNull(n)?.romaji }.joinToString("  ✓ "))
            KiriDrive.FIX, KiriDrive.TAP, KiriDrive.ALONG -> if (KiriPlayer.stars == 2) Says("Close! That counts. +${KiriPlayer.won} points", romaji, sounds, en)
                else if (KiriPlayer.stars == 0) Says("Here's the answer", romaji, sounds, en)
                else Says("Good try. Listen", romaji, sounds, if (heard.isEmpty()) en else "I heard: $heard")
            KiriDrive.GRADE -> KiriPlayer.score.let { s ->
                if (s == null && KiriPlayer.hears) asked("Nothing heard") // the answer stays hidden
                else if (s == null) Says("My ears are not here yet", romaji, sounds, en)
                else Says("${"★".repeat(KiriPlayer.stars)}${"☆".repeat(3 - KiriPlayer.stars)}  ${s.sum} of 100", "+${KiriPlayer.won} points", romaji,
                    "Close ${s.close} of ${KiriSounds.CLOSE}, rhythm ${s.beat} of ${KiriSounds.RHYTHM}, quick ${s.quick} of ${KiriSounds.QUICK}")
            }
            else -> null
        }
    }

    private fun paint() {
        val d = KiriPlayer.drive
        val show = KiriPlayer.onAir
        val on = KiriPlayer.playing
        val live = visible && on && !KiriPlayer.loading
        stage.live = live
        stage.all = max(KiriBook.lessons.size, 1)
        stage.lit = KiriState.learned
        lantern.live = live
        lantern.on = on
        val c = if (on) KiriPlayer.cue else null
        stage.who = c?.who ?: ""
        stage.hana = on && (show ?: d)?.hana == true
        val songs = show?.lesson == KiriDrive.SINGS
        say(goLabel, if (on) "Pause" else if (d == null) "Start" else "Keep going")
        val choose = choosing
        if (!choose) pick = null
        for ((face, step) in listOf(backFace to -1, nextFace to 1)) {
            face.skips = !choose
            val key = face.parent as View
            val to = if (choose) beside(step) else null
            val there = !choose || to != null
            key.alpha = if (there) 1f else 0.3f
            key.isEnabled = there
            if (choose) (if (step < 0) backLabel else nextLabel).let { t -> // it keeps its place
                val s = if (to == null) " " else "Lesson ${to + 1}"
                if (t.text.toString() != s) t.text = s
            }
        }
        if (!choose) {
            say(backLabel, if (songs) "Song again" else "Say it again")
            say(nextLabel, if (songs) "Next song" else if (KiriPlayer.listening) "Done" else if (KiriPlayer.hears) "Say it" else "Skip")
        }
        val idle = if (!on) View.VISIBLE else View.GONE
        if (list.visibility != idle) list.visibility = idle
        val v = if (!on && KiriState.learned > 0) View.VISIBLE else View.GONE
        if (practice.visibility != v) practice.visibility = v
        val x = if (!on) View.GONE else if (KiriPlayer.asks || KiriPlayer.misheardNow) View.VISIBLE else View.INVISIBLE // it keeps its place
        say(lost, if (KiriPlayer.misheardNow) "It misheard me" else "I don't know")
        if (lost.visibility != x) lost.visibility = x
        val o = if (on) View.VISIBLE else View.GONE
        if (onward.visibility != o) onward.visibility = o
        say(pace, if (choose) "" else "Speed: ${PACES.firstOrNull { it.first == KiriState.pace }?.second ?: "Easy"}") // before a lesson it is in the menu
        val lacks = when {
            KiriEar.fetching -> "Getting my ears, ${KiriEar.percent}%"
            !KiriEar.ready(a) -> "Grade me (${KiriEar.megabytes} MB)"
            !KiriPlayer.mayHear(a) -> "Let me hear you"
            else -> ""
        }
        say(ears, lacks)
        say(count, "%,d points".format(KiriState.light))
        val all = KiriBook.lessons.size
        bar.fraction = if (choose && all > 0) KiriState.learned.toFloat() / all else KiriPlayer.fraction
        say(episode, show?.title ?: if (all > 0) "${KiriState.learned} of $all lessons learned" else "Japanese for the road, on to anime")
        val s = says(d, on)
        paper.color = if (s.turn) GLOW else PAPER
        head.setTextColor(if (s.turn) INK else RED)
        small.setTextColor(if (s.turn) INK else SOFT)
        say(head, s.head)
        say(big, s.big)
        say(mid, s.mid)
        say(small, s.small)
    }

    // ---- the sheets of paper

    private fun open(title: String, fill: LinearLayout.() -> Unit) {
        val before = sheet?.takeIf { it.contentDescription == title }?.findViewWithTag<ScrollView>("panel")?.scrollY // the same sheet drawn again: it stays where it was
        sheet?.let { view.removeView(it) }
        val cover = FrameLayout(a).apply {
            setBackgroundColor(0xB30B0C24.toInt())
            contentDescription = title
            setOnClickListener { back() }
        }
        val inside = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(24) + spare)
        }
        val top = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(word(title, 28f, INK, SERIF, false), lp(0, weight = 1f))
        top.addView(pill("Close", 0, RED, RED) { back() }, wrap())
        inside.addView(top)
        inside.fill()
        val r = a.dp(28).toFloat()
        val panel = ScrollView(a).apply {
            tag = "panel"
            background = GradientDrawable().apply {
                setColor(PAPER)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            isClickable = true // a tap on the paper does not close it
            addView(inside)
        }
        cover.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { topMargin = a.dp(56) })
        view.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        sheet = cover
        if (before != null) {
            panel.post { panel.scrollTo(0, before) }
            return
        }
        panel.post { inside.findViewWithTag<View>("here")?.let { panel.scrollTo(0, max(it.top - panel.height / 3, 0)) } } // a list opens at where you are
        cover.alpha = 0f
        cover.animate().alpha(1f).setDuration(160).start()
        panel.translationY = a.dp(320).toFloat()
        panel.animate().translationY(0f).setDuration(260).setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
    }

    private fun how(): Unit = open("How to play") {
        val steps = listOf("Pick a lesson" to "The arrows go from one lesson to the next. Tap the lantern to start.",
            "Just listen" to "The cat explains a bit, Ren chants it on the beat. A few minutes, then it stops.",
            "Hear the bell? Your turn" to "It waits for you, as long as you like. The ticks are the rhythm.",
            "Press Next, then say it" to "The forward button on your steering wheel. Not right yet? You hear that part again, and try again. Press it twice to skip.",
            "Missed it? Press Back" to "You hear it again. After a lesson, Back repeats it and Next starts a new one.",
            "Don't know it?" to "Say: I don't know. You hear the answer, and on it goes. It comes back another time. A close guess counts.")
        for ((i, s) in steps.withIndex()) {
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(word("${i + 1}", 24f, PAPER, SERIF).apply { background = rounded(RED, a.dp(25).toFloat()) }, lp(a.dp(50), a.dp(50)))
            val t = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), 0, 0, 0) }
            t.addView(word(s.first, 19f, INK, SERIF, false))
            t.addView(word(s.second, 15f, SOFT, Ui.REGULAR, false))
            if (i == 2) t.addView(pill("Hear the bell", 0, RED, RED) { KiriPlayer.sample(a, KiriBook.sfx["cue"]) }, wrap().apply { topMargin = a.dp(8) })
            row.addView(t, lp(0, weight = 1f))
            addView(row, wide(top = 20))
        }
        val first = KiriState.drives == 0 && KiriPlayer.drive == null
        addView(pill(if (KiriPlayer.playing) "Got it" else if (first) "Start my first lesson" else "Start", RED, PAPER, size = 21f) {
            back()
            KiriPlayer.play(a)
        }.apply { setPadding(a.dp(12), a.dp(18), a.dp(12), a.dp(18)) }, wide(top = 28))
        addView(word("Good to know", 22f, INK, SERIF, false), wide(top = 32))
        for ((what, about) in listOf("Too fast?" to "Tap Speed while it plays, or Speed and sound in the Menu.",
            "Hands-free" to "Turn it on in the Menu before you drive, and at the bell you just say it. No button. Nothing heard? It waits for Next, as always.",
            "Sing-along" to "All your songs, back to back, no questions. Next and Back go from song to song.",
            "Next lesson, now" to "Press Next three times, quickly.",
            "Quizzes and tests" to "A lesson only asks about itself and the ones before it. Four questions at its end. A test after each part. Quiz me asks about the lessons up to the one you're at. Your grades are in Progress.",
            "It misheard me" to "Marked wrong, but you said it right? Tap it. You go on, with no points, and that question is left out of your grade. Honest practice.",
            "Polite, then plain" to "First the polite Japanese of the inn. Then Hana, Ren's friend, says the same things the plain way, the way anime does.")) {
            addView(word(what, 17f, INK, SERIF, false), wide(top = 14))
            addView(word(about, 15f, SOFT, Ui.REGULAR, false), wide(top = 2))
        }
    }

    // Everything that is not a lesson: one row each.
    private fun menu(): Unit = open("Menu") {
        fun item(name: String, about: String, go: () -> Unit) = addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            val r = a.dp(16).toFloat()
            background = ripple(rounded(0, r, a.dp(1), FAINT), r)
            setPadding(a.dp(18), a.dp(12), a.dp(18), a.dp(12))
            addView(word(name, 19f, INK, SERIF, false))
            addView(word(about, 14f, SOFT, Ui.REGULAR, false))
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                go()
            }
        }, wide(top = 10))
        item("All lessons", "The whole list. Tap one to start it") { lessons() }
        if (KiriState.learned > 0) item("Quiz me", KiriState.place.let { if (it > 0) "Questions from lessons 1 to ${it + 1}" else "Questions from lesson 1" }) {
            back()
            KiriPlayer.quiz(a)
        }
        if (KiriState.singable) item("Sing-along", "All your songs, no questions") {
            back()
            KiriPlayer.play(a, KiriDrive.SINGS)
        }
        item("Stories", "The lines you know, told and sung") { stories() }
        item("My words", "Every phrase so far. Tap one to hear it") { words() }
        item("Progress", "Your grades, and how far it is to anime") { grades() }
        if (KiriEar.ready(a) && KiriPlayer.mayHear(a)) item(if (KiriState.free && KiriState.waits) "Hands-free: on" else "Hands-free: off", "On: at the bell just say it, no button") {
            KiriState.free = !KiriState.free || !KiriState.waits
            if (KiriState.free) KiriState.waits = true
            menu() // drawn again
        }
        item("Speed and sound", "How fast, how loud, whose voice") { sound() }
        item("How to play", "The bell, the buttons, and the rest") { how() }
    }

    // All of the lessons, one line each, part by part, with the test after each part. A tap starts it, any of them, in any
    // order: what a later one needs from an earlier one it explains itself.
    private fun lessons(): Unit = open("All lessons") {
        fun row(mark: String, name: String, about: String, right: String, done: Boolean, here: Boolean, go: () -> Unit) = addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val r = a.dp(16).toFloat()
            background = ripple(rounded(if (here) FAINT else 0, r), r)
            setPadding(a.dp(8), a.dp(8), a.dp(12), a.dp(8))
            if (here) tag = "here"
            addView(word(mark, 16f, if (done) PAPER else RED, SERIF).apply { background = rounded(if (done) RED else 0, a.dp(20).toFloat(), a.dp(1), RED) }, lp(a.dp(40), a.dp(40)))
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(a.dp(14), 0, a.dp(8), 0)
                addView(word(name, 18f, INK, SERIF, false))
                if (about.isNotEmpty()) addView(word(about, 14f, SOFT, Ui.REGULAR, false))
            }, lp(0, weight = 1f))
            addView(word(right, 16f, RED, SERIF), wrap())
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                back()
                go()
            }
        }, wide(top = 4))
        addView(word("Tap one to start it.", 15f, SOFT, Ui.REGULAR, false), wide(top = 6))
        val here = pick ?: KiriState.new.takeIf { it >= 0 } ?: KiriState.lastLesson
        val redo = KiriState.redo()
        val grades = KiriState.quizzes.filter { it.whole }.groupBy { it.of } // the newest first
        for ((n, u) in KiriBook.units.withIndex()) {
            addView(word("Part ${n + 1}: ${u.title}", 16f, RED, SERIF, false), wide(top = if (n == 0) 14 else 24))
            for (k in u.keys) {
                val i = KiriBook.lessons.indexOfFirst { it.key == k }
                val p = KiriBook.phrases[k] ?: continue
                val known = KiriState.knows(i)
                row("${i + 1}", p.en.trimEnd('.'), if (i == redo) "Keeps slipping away. Play it again" else if (known) p.romaji else if (i == KiriState.new) "Next up" else "",
                    grades[k]?.first()?.grade.orEmpty(), known, i == here) { KiriPlayer.play(a, i) }
            }
            val grade = grades["unit$n"]?.first()?.grade
            if (u.keys.count { k -> KiriState.knows(KiriBook.lessons.indexOfFirst { it.key == k }) } >= 2)
                row("?", "Test", "Everything in this part", grade.orEmpty(), grade != null, false) { KiriPlayer.test(a, n) }
        }
    }

    // The phrases learned, explained again, piece by piece.
    // A phrase is yours once it was said from memory on three days: a red stamp for each.
    private fun words(): Unit = open("My words") {
        val done = KiriState.learned
        val redo = KiriState.redo()
        if (redo != null) KiriBook.phrases[KiriBook.lessons[redo].key]?.let { p ->
            addView(word("\"${p.en.trimEnd('.')}\" keeps slipping away. Lesson ${redo + 1} again would help.", 16f, INK, SERIF, false), wide(top = 12))
            addView(pill("Redo lesson ${redo + 1}", RED, PAPER) {
                back()
                KiriPlayer.play(a, redo)
            }, wrap().apply { topMargin = a.dp(8) })
        }
        addView(word(if (done == 0) "Nothing here yet. Each lesson you finish adds a phrase." else "${KiriState.learned} of ${KiriBook.lessons.size} learned. ${KiriState.quizzed().let { (yes, all) -> if (all.isEmpty()) "" else "In your last big quiz you knew ${yes.size} of ${all.size}. " }}A stamp for each day you say one from memory. Three, and it's yours. Tap any Japanese to hear it.",
            15f, SOFT, Ui.REGULAR, false), wide(top = 8))
        val tricky = KiriState.tricky()
        if (tricky.isNotEmpty()) {
            addView(word("Tricky for you", 20f, INK, SERIF, false), wide(top = 16))
            addView(word("Daifuku asks these again until you get them at the first try, in a few drives.", 14f, SOFT, Ui.REGULAR, false), wide(top = 4))
            for (x in tricky) {
                val p = KiriBook.phrases[x.id.trimEnd('?').substringBefore('/')] ?: continue
                val part = x.id.trimEnd('?').substringAfter('/', "").toIntOrNull()?.let { p.parts.getOrNull(it) }
                addView(heard(part?.romaji ?: p.romaji, part?.read ?: p.read, part?.en ?: p.en, part?.let { it.ja + "。" } ?: p.ja, 16f), wide(top = 12).apply { leftMargin = a.dp(16) })
                addView(word((if (x.id.endsWith("?")) "What it means. " else "") + "Missed ${times(x.miss)}${if (x.lost > 0) ", you didn't know it ${times(x.lost)}" else ""}. ${x.left} more right and it's off the list.", 14f, RED, SERIF, false),
                    wide(top = 2).apply { leftMargin = a.dp(16) })
            }
        }
        for ((i, l) in KiriBook.lessons.withIndex()) {
            if (!KiriState.knows(i)) continue
            val p = KiriBook.phrases[l.key] ?: continue
            addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 16))
            addView(word("Lesson ${i + 1}", 14f, RED, SERIF, false), wide(top = 14))
            addView(heard(p.romaji, p.read, p.en, p.ja, 20f))
            for (x in p.chunks.map { p.parts[it] }) addView(heard(x.romaji, x.read, x.en, x.ja + "。", 16f), wide(top = 8).apply { leftMargin = a.dp(16) })
            addView(word(p.note, 14f, SOFT, Ui.REGULAR, false), wide(top = 10))
            val s = KiriState.phrase(p.key)
            if (s != null && s.tries > 0) addView(word("You said it ${s.tries} ${if (s.tries == 1) "time" else "times"}, ${s.good} good. Best: ${"★".repeat(s.best)}${"☆".repeat(3 - s.best)}", 15f, INK, SERIF, false), wide(top = 8))
            if (s != null && s.quiz >= 0) addView(word(if (s.quiz == 1) "✓ You knew it in the big quiz" else "To practice: missed in the big quiz", 15f, if (s.quiz == 1) INK else RED, SERIF, false), wide(top = 4))
            l.fact?.let { KiriBook.facts.getOrNull(it) }?.let { addView(tale(it), wide(top = 12)) }
            val own = min(s?.own ?: 0, KiriState.OWN)
            addView(word(if (own == KiriState.OWN) "It's yours" else if (own > 0) "From memory on $own of ${KiriState.OWN} days" else "Not said from memory yet", 15f, if (own == 0) SOFT else INK, SERIF, false), wide(top = 12))
            addView(KiriStamps(a, KiriState.OWN, own), wide(a.dp(26), 6))
            addView(pill("Play this lesson again", 0, RED, RED) {
                back()
                KiriPlayer.play(a, i)
            }, wrap().apply { topMargin = a.dp(10) })
        }
        val told = KiriState.facts
        val more = KiriBook.facts.drop(KiriBook.own).filter { it.title in told }
        if (more.isNotEmpty()) {
            addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 16))
            addView(word("True stories you heard", 20f, INK, SERIF, false), wide(top = 14))
            for (f in more) addView(tale(f), wide(top = 10))
        }
    }

    // The stories: what is known of each, line by line; heard and sung as far as it goes, or its next line learned.
    private fun stories(): Unit = open("Stories") {
        addView(word("A story is one song. Each lesson adds a line. Little ones first, then harder.", 15f, SOFT, Ui.REGULAR, false), wide(top = 8))
        for ((n, x) in KiriBook.stories.withIndex()) {
            val at = x.keys.map { k -> KiriBook.lessons.indexOfFirst { it.key == k } }
            val known = at.count { KiriState.knows(it) }
            addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 20))
            addView(word(x.title, 22f, INK, SERIF, false), wide(top = 14))
            addView(word("$known of ${at.size} lines", 14f, RED, SERIF, false), wide(top = 2))
            for (i in at.filter { KiriState.knows(it) }) KiriBook.phrases[KiriBook.lessons[i].key]?.let { p -> addView(heard(p.romaji, p.read, p.en, p.ja, 17f), wide(top = 12)) }
            if (known > 1) addView(pill("Hear it and sing it", RED, PAPER) {
                back()
                KiriPlayer.story(a, n)
            }, wrap().apply { topMargin = a.dp(14) })
            at.firstOrNull { !KiriState.knows(it) }?.let { i ->
                addView(pill(if (known == 0) "Start this story" else "Learn the next line", if (known > 1) 0 else RED, if (known > 1) RED else PAPER, if (known > 1) RED else 0) {
                    back()
                    KiriPlayer.play(a, i)
                }, wrap().apply { topMargin = a.dp(10) })
            }
        }
    }

    // Every grade so far: how it went over time, part by part, and the tests to take again.
    private fun grades(): Unit = open("Progress") {
        toAnime()
        val all = KiriState.quizzes
        val whole = all.filter { it.whole }
        addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 24))
        addView(word("Grades", 24f, INK, SERIF, false), wide(top = 14))
        KiriState.misheards.takeIf { it.first > 0 }?.let { (n, today) ->
            addView(word("You tapped \"It misheard me\" ${times(n)}${if (today > 0) ", ${times(today)} today" else ""}. Those answers are left out of grades.", 14f, SOFT, Ui.REGULAR, false), wide(top = 4))
        }
        if (whole.isEmpty()) addView(word("Nothing here yet. After each lesson there's a quick quiz, after each part a test. Every grade stays here.", 16f, SOFT, Ui.REGULAR, false), wide(top = 12))
        else {
            val late = whole.take(10)
            addView(word(KiriState.grade(late.sumOf { it.right }, late.sumOf { it.asked }), 44f, RED, SERIF, false), wide(top = 10))
            addView(word("Your last ${if (late.size == 1) "one" else "${late.size}"}, together. ${whole.count { !it.test }} quizzes, ${whole.count { it.test }} tests.", 15f, SOFT, Ui.REGULAR, false))
            addView(KiriChart(a, RED, LAMP, FAINT).apply { of = whole.take(24).reversed().map { it.share to it.test } }, wide(a.dp(120), 14))
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(word(day(whole.take(24).last().day), 13f, SOFT, Ui.REGULAR, false), lp(0, weight = 1f))
            row.addView(word("red: a test   ", 13f, RED, Ui.REGULAR, false), wrap())
            row.addView(word(day(whole.first().day), 13f, SOFT, Ui.REGULAR, false), wrap())
            addView(row, wide(top = 4))
        }
        for ((n, u) in KiriBook.units.withIndex()) {
            val known = u.keys.count { k -> KiriState.knows(KiriBook.lessons.indexOfFirst { it.key == k }) }
            val tests = whole.filter { it.of == "unit$n" }
            addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 20))
            addView(line("Part ${n + 1}: ${u.title}", tests.firstOrNull()?.grade ?: "", 19f), wide(top = 12))
            addView(word("$known of ${u.keys.size} lessons" + if (tests.size > 1) ". Test: ${tests.reversed().takeLast(5).joinToString(" → ") { it.grade }}" else "", 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
            for (k in u.keys) {
                val q = whole.filter { it.of == k }
                if (q.isNotEmpty()) addView(line(KiriBook.phrases[k]?.en.orEmpty().trimEnd('.'), q.reversed().takeLast(4).joinToString(" → ") { it.grade }, 16f), wide(top = 8))
            }
            if (known >= 2) addView(pill(if (tests.isEmpty()) "Take the test" else "Take the test again", if (tests.isEmpty()) RED else 0, if (tests.isEmpty()) PAPER else RED, if (tests.isEmpty()) 0 else RED) {
                back()
                KiriPlayer.test(a, n)
            }, wrap().apply { topMargin = a.dp(10) })
        }
        if (all.isNotEmpty()) {
            addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 20))
            addView(word("One by one", 20f, INK, SERIF, false), wide(top = 12))
            for (q in all.take(20)) {
                addView(line(q.title, q.grade, 16f), wide(top = 12))
                addView(word("${day(q.day)}. ${q.right} of ${q.asked} right${if (q.whole) "" else " so far, stopped early"}, ${q.points} points." +
                    if (q.missed.isEmpty()) "" else " Missed: " + q.missed.map { named(it) }.distinct().joinToString(", ") + ".", 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
            }
        }
        addView(pill("Prizes", 0, RED, RED) { prizes() }, wrap().apply { topMargin = a.dp(20) })
    }

    // How far to anime: every lesson known is anime level. The words met and the words sure, day by day, and where
    // the pace leads; then the words that are sure, and the lessons played whose words are not sure yet.
    private fun LinearLayout.toAnime() {
        val goal = KiriBook.goal
        val met = KiriState.wordsMet
        val sure = KiriState.wordsSure
        val today = java.time.LocalDate.now()
        val start = KiriState.first
        val days = java.time.temporal.ChronoUnit.DAYS.between(start, today) + 1
        val perDay = met.size / max(days, 7L).toFloat() // the first week counts as a week: no wild guesses on day one
        val end = if (met.isEmpty()) null else today.plusDays(kotlin.math.ceil((goal - met.size) / perDay).toLong())
        addView(word("To anime", 24f, INK, SERIF, false), wide(top = 6))
        addView(word("${"%,d".format(met.size)} words met, ${"%,d".format(sure.size)} sure, of about ${"%,d".format(goal)}", 18f, RED, SERIF, false), wide(top = 4))
        addView(word("Anime level is every lesson known: about ${"%,d".format(goal)} words, the ones people say most. More lessons come as you go.", 14f, SOFT, Ui.REGULAR, false), wide(top = 4))
        val path = (listOf(Triple(start, 0, 0)) + KiriState.path.filter { it.first > start } + Triple(today, met.size, sure.size)).reversed().distinctBy { it.first }.reversed()
        addView(KiriPace(a, INK, RED, SOFT, FAINT).apply {
            this.goal = goal
            from = start.toEpochDay()
            to = end?.toEpochDay() ?: (today.toEpochDay() + 1)
            points = path.map { Triple(it.first.toEpochDay(), it.second, it.third) }
        }, wide(a.dp(170), 12))
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(word(day(start), 13f, SOFT, Ui.REGULAR, false), lp(0, weight = 1f))
        row.addView(word("red: sure   gray: met   - - at your pace", 13f, SOFT, Ui.REGULAR, false), wrap())
        addView(row, wide(top = 4))
        addView(word(if (end == null) "Your pace shows after your first lesson."
            else "About ${kotlin.math.round(perDay * 7).toInt()} words a week. At this pace, anime level around ${end.format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.US))}." +
                if (days < 21) " An early guess: it settles after a few weeks." else "", 16f, INK, Ui.REGULAR, false), wide(top = 10))

        addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 20))
        addView(word("Sure: ${sure.size} words", 20f, INK, SERIF, false), wide(top = 12))
        addView(word("Said right from memory on two different days. That's when a word stays.", 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
        if (sure.isEmpty()) addView(word("None yet. Say a phrase right on a second day, and its words land here.", 15f, SOFT, Ui.REGULAR, false), wide(top = 8))
        for (w in sure.takeLast(120).reversed()) KiriBook.words[w]?.let { addView(line(it.romaji, it.en, 16f), wide(top = 6)) }
        if (sure.size > 120) addView(word("And ${sure.size - 120} more.", 14f, SOFT, Ui.REGULAR, false), wide(top = 6))

        val open = KiriState.played.filter { !KiriState.allSure(KiriBook.lessons[it].key) }
        addView(View(a).apply { setBackgroundColor(FAINT) }, wide(a.dp(1), 20))
        addView(word("Done, not sure yet: ${open.size}", 20f, INK, SERIF, false), wide(top = 12))
        addView(word("Lessons you finished. Say them from memory on another day, and their words are sure.", 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
        for (i in open) {
            val k = KiriBook.lessons[i].key
            val p = KiriBook.phrases[k] ?: continue
            val own = KiriState.phrase(k)?.own ?: 0
            val not = KiriBook.wordsOf[k].orEmpty().map { it.first }.distinct().filter { it !in sure }.mapNotNull { KiriBook.words[it]?.romaji }
            addView(line(p.romaji, "${min(own, 2)} of 2 days", 16f), wide(top = 12))
            addView(word(p.en, 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
            if (not.isNotEmpty()) addView(word("Not sure yet: " + not.joinToString(", "), 14f, SOFT, Ui.REGULAR, false), wide(top = 2))
            addView(pill("Practice it", 0, RED, RED, 13f) {
                back()
                KiriPlayer.play(a, i)
            }, wrap().apply { topMargin = a.dp(6) })
        }
    }

    private fun day(d: java.time.LocalDate) = d.format(java.time.format.DateTimeFormatter.ofPattern("MMM d", java.util.Locale.US))

    private fun line(what: String, grade: String, size: Float) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(word(what, size, INK, SERIF, false), lp(0, weight = 1f))
        addView(word(grade, size, RED, SERIF, false), wrap().apply { leftMargin = a.dp(10) })
    }

    private fun times(n: Int) = if (n == 1) "once" else if (n == 2) "twice" else "$n times"

    // What is asked, by its name in the tricky list ("wait/1?"): in English.
    private fun named(id: String): String {
        val p = KiriBook.phrases[id.trimEnd('?').substringBefore('/')] ?: return ""
        return id.trimEnd('?').substringAfter('/', "").toIntOrNull()?.let { p.parts.getOrNull(it) }?.let { "${it.romaji} (${it.en})" } ?: p.en.trimEnd('.')
    }

    private fun tale(f: KiriBook.Fact) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(word("True story: ${f.title}", 15f, RED, SERIF, false))
        addView(word(f.lines.joinToString(" "), 14f, SOFT, Ui.REGULAR, false))
    }

    // The job at the inn, how far it is to the next one, and what points are for.
    private fun points(): Unit = open("Your points") {
        val n = KiriState.light
        val now = KiriBook.rank(n)
        val next = KiriBook.ranks.firstOrNull { it.from > n }
        addView(word(now?.name ?: "Guest", 26f, RED, SERIF, false), wide(top = 14))
        addView(KiriBar(a, RED, FAINT).apply { fraction = if (next == null || now == null) 1f else (n - now.from).toFloat() / (next.from - now.from) }, wide(a.dp(8), 10))
        addView(word("%,d points. ".format(n) + if (next == null) "The whole inn is yours." else "%,d more and you are: ${next.name}.".format(next.from - n), 15f, SOFT, Ui.REGULAR, false), wide(top = 8))
        val streak = KiriState.streak()
        if (streak > 1) addView(word("$streak days in a row", 17f, INK, SERIF, false), wide(top = 10))
        addView(word("How you get them", 19f, INK, SERIF, false), wide(top = 24))
        for ((what, many) in listOf("How close you said it" to "${KiriSounds.CLOSE}", "How well you ride the tune" to "${KiriSounds.RHYTHM}", "How soon after the bell" to "${KiriSounds.QUICK}", "A close guess, or half of it" to "half", "Right on the first try" to "double")) {
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(word(what, 16f, INK, Ui.REGULAR, false), lp(0, weight = 1f))
            row.addView(word(many, 18f, RED, SERIF), wrap())
            addView(row, wide(top = 12))
        }
        addView(word("That is for each answer, a hundred at most. No luck in it. Points never go down, and waiting costs little.", 14f, SOFT, Ui.REGULAR, false), wide(top = 18))
    }

    // Japanese, how it sounds, what it means; a tap says it.
    private fun heard(romaji: String, sounds: String, en: String, ja: String, size: Float) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(word(romaji, size, INK, SERIF, false))
        addView(word("Say: $sounds", 15f, RED, Ui.REGULAR, false))
        addView(word(en, 15f, SOFT, Ui.REGULAR, false))
        setOnClickListener { KiriPlayer.sample(a, KiriBook.said["ren${KiriState.voice}|${KiriBook.FULL}|$ja"]) }
        pressable(0.98f)
    }

    private fun prizes(): Unit = open("Prizes") {
        val have = KiriState.prizes
        addView(word("${have.size} of ${KiriBook.capsules.size} found, ${"%,d".format(KiriState.light)} points. Reach ${KiriState.PRIZE} of 100 on average in a lesson, and the next capsule is yours.", 15f, SOFT, Ui.REGULAR, false), wide(top = 8))
        for (c in KiriBook.capsules) {
            val got = c.name in have
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(word(c.tier, 13f, if (got) PAPER else SOFT, Ui.BLACK).apply {
                background = rounded(if (got) TIERS[c.tier] ?: SOFT else FAINT, a.dp(10).toFloat())
                setPadding(0, a.dp(6), 0, a.dp(6))
            }, lp(a.dp(50)))
            row.addView(word(if (got) c.name else "Not found yet", 18f, if (got) INK else 0xFFA79C84.toInt(), if (got) SERIF else SERIF_PLAIN, false), lp(0, weight = 1f).apply { leftMargin = a.dp(14) })
            addView(row, wide(top = 14))
        }
    }

    private fun sound(): Unit = open("Speed and sound") {
        fun section(label: String, top: Int) = addView(word(label, 19f, INK, SERIF, false), wide(top = top))
        fun choice(name: String, about: String, on: Boolean, pick: () -> Unit) = addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val r = a.dp(16).toFloat()
            background = ripple(rounded(if (on) INK else 0, r, a.dp(1), if (on) INK else FAINT), r)
            setPadding(a.dp(16), a.dp(13), a.dp(16), a.dp(13))
            addView(word(name, 17f, if (on) PAPER else INK, SERIF, false), lp(0, weight = 1f))
            addView(word(about, 14f, if (on) FAINT else SOFT, Ui.REGULAR), wrap())
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                pick()
                sound() // drawn again with the new choice
            }
        }, wide(top = 8))
        section("Speed", 18)
        for ((id, name, about) in PACES) choice(name, about, id == KiriState.pace) {
            KiriState.pace = id
            KiriPlayer.tune()
        }
        addView(word("The music and the voices slow down together.", 14f, SOFT, Ui.REGULAR, false), wide(top = 8))
        section("Steering wheel", 24)
        addView(word(if (KiriPlayer.wheel.isEmpty()) "No button has come from the car yet. Start a lesson, then press one." else "Last button from the car: ${KiriPlayer.wheel}", 14f, SOFT, Ui.REGULAR, false), wide(top = 8))
        section("Being graded", 24)
        addView(word(when {
            !KiriEar.ready(a) -> "I need better ears first: one download, ${KiriEar.megabytes} MB, by itself on Wi-Fi. ${KiriEar.problem?.let { "Last time: $it." } ?: ""}"
            !KiriPlayer.mayHear(a) -> "I'm not allowed to use the microphone yet."
            else -> "Ready. Press Next, then say it. You are heard on this phone only, and nothing is kept but the points."
        }, 15f, SOFT, Ui.REGULAR, false), wide(top = 6))
        if (!KiriEar.ready(a) || !KiriPlayer.mayHear(a)) addView(pill(if (KiriEar.ready(a)) "Allow the microphone" else if (KiriEar.fetching) "Downloading" else "Download now", RED, PAPER) { hear() }, wrap().apply { topMargin = a.dp(10) })
        section("When the bell rings", 24)
        choice("Press, then say it", "It waits for Next", KiriState.waits && !KiriState.free) {
            KiriState.waits = true
            KiriState.free = false
        }
        choice("Hands-free", "Just say it, no button", KiriState.waits && KiriState.free) {
            KiriState.waits = true
            KiriState.free = true
        }
        choice("Keep playing", "It never waits", !KiriState.waits) { KiriState.waits = false }
        section("Music under the voices", 24)
        for ((id, name, about) in BEDS) choice(name, about, id == KiriState.music) {
            KiriState.music = id
            KiriPlayer.tune()
        }
        section("How much at once", 24)
        choice("A little", "Stops after each one", KiriState.little) { KiriState.little = true }
        choice("Keep going", "Until you stop it", !KiriState.little) { KiriState.little = false }
        section("Ren's voice", 24)
        for ((id, name) in KiriBook.voices) choice(name, if (id == KiriState.voice) "Chosen" else "Tap to hear", id == KiriState.voice) {
            if (id != KiriState.voice) {
                KiriState.voice = id
                KiriPlayer.restart()
            }
            KiriBook.phrases["moment"]?.let { KiriPlayer.sample(a, KiriBook.said["ren$id|${KiriBook.FULL}|${it.ja}"]) }
        }
        section("Reward sounds", 24)
        for ((id, name, about) in LEVELS) choice(name, about, id == KiriState.level) {
            if (id != KiriState.level) {
                KiriState.level = id
                KiriPlayer.restart()
            }
            KiriPlayer.sample(a, KiriBook.sfx["coins"])
        }
        section("Words on the screen", 24)
        choice("Show the phrase", "And how to say it", KiriState.words) { KiriState.words = true }
        choice("Ears only", "No words", !KiriState.words) { KiriState.words = false }
        addView(word("A new voice or reward sound starts this lesson from the top. How much at once counts from the next one.", 14f, SOFT, Ui.REGULAR, false), wide(top = 18))
        addView(word("Voices: VOICEVOX:玄野武宏, VOICEVOX:青山龍星, VOICEVOX:離途, VOICEVOX:雀松朱司. Daifuku: Kokoro.",
            12f, SOFT, Ui.REGULAR, false), wide(top = 12))
    }
}

// The note's paper, with a small tail towards the cat; gold while it is your turn.
class KiriNote(paper: Int, private val radius: Float, private val tail: Float) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    var color = paper
        set(v) {
            if (v == field) return
            field = v
            invalidateSelf()
        }

    override fun draw(c: Canvas) {
        val b = bounds
        p.color = color
        c.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), radius, radius, p)
        val x = b.left + b.width() * 0.76f
        path.reset()
        path.moveTo(x - tail, b.top + 1f)
        path.lineTo(x + tail * 0.6f, b.top - tail)
        path.lineTo(x + tail, b.top + 1f)
        path.close()
        c.drawPath(path, p)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

// The lantern that starts and pauses the show; it glows with the music.
class KiriLantern(context: Context) : View(context) {
    private val art: Drawable = context.getDrawable(R.drawable.kiri_lantern)!!
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    var on = false
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }
    var live = false
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w > 0) glow.shader = RadialGradient(w / 2f, h / 2f, w / 2f, intArrayOf(0xCCFFB347.toInt(), 0x66FFB347, 0x00FFB347), floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val beat = if (live) abs(sin(KiriPlayer.position / KiriBook.BEAT * PI)).toFloat() else 0.5f
        glow.alpha = if (on) (150 + 105 * beat).toInt() else 120
        c.drawCircle(w / 2, h / 2, w / 2, glow)
        val s = 0.80f + (if (live) 0.03f * beat else 0f)
        val ah = h * s
        val aw = ah * 100f / 104f
        art.setBounds(((w - aw) / 2).toInt(), ((h - ah) / 2).toInt(), ((w + aw) / 2).toInt(), ((h + ah) / 2).toInt())
        art.draw(c)
        p.color = KiriPage.INK
        val u = h / 112f
        if (on) {
            c.drawRoundRect(w / 2 - 13 * u, h / 2 - 17 * u, w / 2 - 4 * u, h / 2 + 15 * u, 2 * u, 2 * u, p)
            c.drawRoundRect(w / 2 + 4 * u, h / 2 - 17 * u, w / 2 + 13 * u, h / 2 + 15 * u, 2 * u, 2 * u, p)
        } else {
            path.reset()
            path.moveTo(w / 2 - 11 * u, h / 2 - 19 * u)
            path.lineTo(w / 2 + 18 * u, h / 2 - 1 * u)
            path.lineTo(w / 2 - 11 * u, h / 2 + 17 * u)
            path.close()
            c.drawPath(path, p)
        }
        if (live) postInvalidateDelayed(33)
    }
}

// Back or Next, as drawn on a steering wheel; without the bar (skips) they are plain arrows, to choose a lesson with.
class KiriKey(context: Context, private val next: Boolean) : View(context) {
    var skips = true
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = w / 66f
        p.style = Paint.Style.FILL
        p.color = KiriPage.DUSK
        c.drawCircle(w / 2, h / 2, w / 2 - u, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f * u
        p.color = KiriPage.EDGE
        c.drawCircle(w / 2, h / 2, w / 2 - u, p)
        p.style = Paint.Style.FILL
        p.color = KiriPage.PAPER
        c.save()
        if (!next) c.scale(-1f, 1f, w / 2, h / 2)
        path.reset()
        path.moveTo(w / 2 - 10 * u, h / 2 - 11 * u)
        path.lineTo(w / 2 + 7 * u, h / 2)
        path.lineTo(w / 2 - 10 * u, h / 2 + 11 * u)
        path.close()
        c.drawPath(path, p)
        if (skips) c.drawRect(w / 2 + 8 * u, h / 2 - 11 * u, w / 2 + 12 * u, h / 2 + 11 * u, p)
        c.restore()
    }
}

// The days a phrase was heard on, as red stamps.
class KiriStamps(context: Context, private val all: Int, private val got: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val r = height / 2f - d
        for (i in 0 until all) {
            val x = r + d + i * (2 * r + 8 * d)
            p.style = if (i < got) Paint.Style.FILL else Paint.Style.STROKE
            p.strokeWidth = 1.5f * d
            p.color = if (i < got) KiriPage.RED else 0xFFCDBB96.toInt()
            c.drawCircle(x, height / 2f, r, p)
            if (i >= got) continue
            p.color = KiriPage.PAPER // a lantern in the stamp
            c.drawOval(x - r * 0.38f, height / 2f - r * 0.48f, x + r * 0.38f, height / 2f + r * 0.48f, p)
        }
    }
}

// The way to anime: up is the square root of the words, so the first hundred can be seen; across, the days from the
// first one to where the pace leads. Gray: words met; red: words sure; dashed: the pace, on to the goal.
class KiriPace(context: Context, private val ink: Int, private val red: Int, private val soft: Int, private val faint: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var goal = 3000
    var from = 0L
    var to = 1L
    var points: List<Triple<Long, Int, Int>> = emptyList() // the day, words met, words sure

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val top = 18 * d // room for the "anime" label above its line
        val bottom = height - 6 * d // and for the dots at nought
        val right = width - 6 * d
        val span = max(to - from, 1L).toFloat()
        fun x(day: Long) = 6 * d + (right - 6 * d) * ((day - from) / span).coerceIn(0f, 1f)
        fun y(n: Int) = bottom - (bottom - top) * kotlin.math.sqrt(n.coerceIn(0, goal) / goal.toFloat())
        p.style = Paint.Style.FILL
        p.textSize = 11 * d
        for (n in listOf(0, 100, 500, 1000, 2000, goal)) {
            p.color = faint
            c.drawRect(0f, y(n) - d / 2, width.toFloat(), y(n) + d / 2, p)
            if (n > 0) {
                p.color = soft
                c.drawText(if (n == goal) "anime" else "%,d".format(n), 4 * d, y(n) - 3 * d, p)
            }
        }
        if (points.isEmpty()) return
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        fun line(color: Int, w: Float, of: (Triple<Long, Int, Int>) -> Int) {
            p.color = color
            p.strokeWidth = w * d
            val path = Path()
            for ((i, q) in points.withIndex()) if (i == 0) path.moveTo(x(q.first), y(of(q))) else path.lineTo(x(q.first), y(of(q)))
            c.drawPath(path, p)
        }
        val last = points.last()
        if (to > last.first + 1) { // the pace, on to anime
            p.color = soft
            p.strokeWidth = 2 * d
            p.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f)
            c.drawLine(x(last.first), y(last.second), x(to), y(goal), p)
            p.pathEffect = null
        }
        line(soft, 3f) { it.second }
        line(red, 4f) { it.third }
        p.style = Paint.Style.FILL
        p.color = red
        c.drawCircle(x(last.first), y(last.third), 5 * d, p)
        p.color = ink
        c.drawCircle(x(last.first), y(last.second), 3 * d, p)
    }
}

// One column for each quiz, as high as it was right; a test in its own color.
class KiriChart(context: Context, private val test: Int, private val quiz: Int, private val empty: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var of: List<Pair<Float, Boolean>> = emptyList()

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        p.color = empty
        for (k in 0..2) c.drawRect(0f, (height - d) * k / 2, width.toFloat(), (height - d) * k / 2 + d, p)
        val step = min(width.toFloat() / max(of.size, 1), 26 * d)
        for ((i, x) in of.withIndex()) {
            p.color = if (x.second) test else quiz
            c.drawRoundRect(i * step + 2 * d, height * (1 - max(x.first, 0.04f)), (i + 1) * step - 2 * d, height.toFloat(), 3 * d, 3 * d, p)
        }
    }
}

class KiriBar(context: Context, private val fill: Int, private val empty: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var fraction = 0f
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }

    override fun onDraw(c: Canvas) {
        val r = height / 2f
        p.color = empty
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
        if (fraction <= 0f) return
        p.color = fill
        c.drawRoundRect(0f, 0f, max(height.toFloat(), width * min(fraction, 1f)), height.toFloat(), r, r, p)
    }
}

// The inn at night, behind everything. Mist drifts; while the show plays, Ren and Daifuku move on the music's beat,
// whoever speaks a little more; a string of lanterns lights up, one per lesson learned.
class KiriStage(context: Context) : View(context) {
    private val inn: Drawable = context.getDrawable(R.drawable.kiri_inn)!!
    private val ren: Drawable = context.getDrawable(R.drawable.kiri_ren)!!
    private val cat: Drawable = context.getDrawable(R.drawable.kiri_cat)!!
    private val pal: Drawable = context.getDrawable(R.drawable.kiri_hana)!!
    private val mist = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint()
    private var thin: Shader? = null
    private val wave = Path()
    private var drift = 0f
    private var at = 0L
    var who = ""
    var hana = false // Ren's friend, in her lessons
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }
    var foot = 0 // where the note begins: they stand behind it
        set(v) {
            if (v == field) return
            field = v
            val d = resources.displayMetrics.density // the night closes softly behind the note
            edge.shader = LinearGradient(0f, v - 26 * d, 0f, v + 20 * d, KiriPage.GROUND and 0xFFFFFF, KiriPage.GROUND, Shader.TileMode.CLAMP)
            thin = LinearGradient(0f, v - 30 * d, 0f, v + 16 * d, 0x3CDDE0FF, 0x00DDE0FF, Shader.TileMode.CLAMP)
            invalidate()
        }
    var all = 1 // the lessons there are
    var lit = 0
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }
    var live = false
        set(v) {
            if (v == field) return
            field = v
            at = 0
            invalidate()
        }

    init {
        contentDescription = "Ren and Daifuku the cat in front of the inn in the mist"
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val d = resources.displayMetrics.density
        val h = foot + 24 * d
        if (w <= 0f || foot <= 0) return
        val now = System.nanoTime()
        if (live && at != 0L) drift += min((now - at) / 1e9f, 0.1f)
        at = now
        c.drawColor(KiriPage.GROUND)
        val k = max(w / 360f, h / 260f)
        val iw = 360f * k
        val ih = 260f * k
        val left = (w - iw) * 0.72f
        c.save()
        c.clipRect(0f, 0f, w, h)
        inn.setBounds(left.toInt(), (h - ih).toInt(), (left + iw).toInt() + 1, h.toInt() + 1)
        inn.draw(c)
        lanterns(c, w, 62 * d)
        fog(c, w, h, 0.70f, 0.05f, 46, 9f)
        c.drawRect(0f, foot - 26 * d, w, h, edge)
        // on the beat: down on it, up after
        val beat = if (live) KiriPlayer.position / KiriBook.BEAT else 0.0
        val bounce = if (live) abs(sin(beat * PI)).toFloat() else 0f
        val tall = min(h - 78 * d, w * 0.84f)
        if (hana) figure(c, pal, w * 0.62f, h, tall * 0.9f * 240f / 270f, tall * 0.9f, bounce * (if (who == "hana") 7f else 3f) * d)
        figure(c, ren, w * 0.31f, h, tall * 240f / 270f, tall, bounce * (if (who == "ren") 7f else 3f) * d)
        figure(c, cat, w * (if (hana) 0.84f else 0.80f), foot + 6 * d, tall * 0.46f, tall * 0.46f, bounce * (if (who == "cat") 10f else 4f) * d)
        fog(c, w, h, 0.90f, 0.035f, 60, -14f, thin)
        c.restore()
        if (live) postInvalidateDelayed(33)
    }

    private fun figure(c: Canvas, what: Drawable, x: Float, foot: Float, w: Float, h: Float, up: Float) {
        if (h < 1f) return
        what.setBounds(0, 0, w.toInt(), h.toInt())
        c.save()
        c.translate(x - w / 2, foot - h - up)
        what.draw(c)
        c.restore()
    }

    private fun lanterns(c: Canvas, w: Float, top: Float) {
        val d = resources.displayMetrics.density
        val n = all
        val on = min(lit, n)
        val sag = top + 34 * d
        line.style = Paint.Style.STROKE
        line.strokeWidth = 1.2f * d
        line.color = 0x66FFFFFF
        wave.reset()
        wave.moveTo(0f, top)
        wave.quadTo(w / 2, sag, w, top)
        c.drawPath(wave, line)
        line.style = Paint.Style.FILL
        for (i in 0 until n) {
            val t = (i + 0.5f) / n
            val x = w * t
            val y = (1 - t) * (1 - t) * top + 2 * t * (1 - t) * sag + t * t * top + 8 * d
            if (i < on) {
                line.color = 0x44FFB347
                c.drawCircle(x, y, 11 * d, line)
                line.color = KiriPage.LAMP
            } else line.color = 0xFF34376B.toInt()
            c.drawOval(x - 5 * d, y - 6 * d, x + 5 * d, y + 6 * d, line)
        }
    }

    private fun fog(c: Canvas, w: Float, h: Float, level: Float, size: Float, alpha: Int, speed: Float, soft: Shader? = null) {
        mist.shader = soft
        mist.color = if (soft != null) Color.WHITE else Color.argb(alpha, 0xDD, 0xE0, 0xFF)
        wave.reset()
        val y = h * level
        val move = drift * speed * resources.displayMetrics.density / w
        wave.moveTo(0f, h)
        for (i in 0..24) {
            val x = i / 24f
            val up = sin((x * 1.6 + move) * 2 * PI) * 0.6 + sin((x * 2.9 - move * 1.7 + 0.3) * 2 * PI) * 0.4
            wave.lineTo(x * w, y + (up * size * h).toFloat())
        }
        wave.lineTo(w, h)
        wave.close()
        c.drawPath(wave, mist)
    }
}
