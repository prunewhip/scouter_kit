package scouterkit.ssh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Radio Kiri's own screen, with its own icon next to Vox's. Made to be glanced at: one big button starts the drive and
// the steering wheel does the rest. Below it, for when the car is parked: what is learned so far, what the capsules
// held, Ren's voice and the sounds.
class KiriActivity : Activity() {
    companion object {
        const val PLAY = "play" // started with this extra: the drive begins at once
        private const val NIGHT = 0xFF0B0C24.toInt()
        private const val PANEL = 0xFF171840.toInt()
        private const val LAMP = 0xFFFFB347.toInt()
        private const val GOLD = 0xFFF2B84B.toInt()
        private const val MIST = 0xFFB9BEE0.toInt()
        private const val INK = 0xFF14122B.toInt()
        private val TIERS = mapOf("N" to MIST, "R" to 0xFF6FC3FF.toInt(), "SR" to 0xFFC79BFF.toInt(), "SSR" to GOLD, "UR" to 0xFFFF7A9C.toInt())
        private val LEVELS = listOf("calm" to "Calm", "arcade" to "Arcade", "pachinko" to "Pachinko")
        const val LANTERNS = 108
    }

    private lateinit var body: LinearLayout
    private lateinit var stage: KiriStage
    private lateinit var headline: TextView
    private lateinit var sub: TextView
    private lateinit var words: TextView
    private lateinit var go: TextView
    private lateinit var bar: KiriBar
    private lateinit var below: LinearLayout
    private var seen = -1
    private var asked = -1 // the drive that was rated already

    private val tick = object : Runnable {
        override fun run() {
            paint()
            stage.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KiriPlayer.prepare(this)
        body = page()
        window.statusBarColor = NIGHT
        window.navigationBarColor = NIGHT
        window.decorView.setBackgroundColor(NIGHT)
        (body.parent as View).setBackgroundColor(NIGHT)

        stage = KiriStage(this)
        body.addView(stage, lp(h = dp(290)))
        headline = text("Radio Kiri", 25f, Ui.TEXT, Ui.BLACK).apply { gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0) }
        sub = text("", 15f, MIST).apply { gravity = Gravity.CENTER; setPadding(0, dp(2), 0, dp(14)) }
        words = text("", 22f, LAMP, Ui.BOLD).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(14)); minLines = 2 }
        bar = KiriBar(this, LAMP, PANEL)
        body.addView(headline)
        body.addView(sub)
        body.addView(words)
        body.addView(bar)
        go = text("Start the drive", 24f, INK, Ui.BLACK).apply {
            gravity = Gravity.CENTER
            background = ripple(rounded(LAMP, dp(30).toFloat()), dp(30).toFloat())
            setPadding(dp(16), dp(28), dp(16), dp(28))
            setOnClickListener { KiriPlayer.toggle(this@KiriActivity) }
            pressable(0.98f)
        }
        body.addView(go, lp().apply { topMargin = dp(18) })
        body.addView(rowOf(side("Back") { KiriPlayer.back() }, side("Next") { KiriPlayer.skip() }), lp().apply { topMargin = dp(10) })
        body.addView(text("On the road, use the steering wheel: Back says it again, Next moves on.", 14f, MIST).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(22))
        })
        below = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(below)
        startIfAsked(intent)
        if (!KiriBook.ready) Thread { // the phrases and prizes below need the book
            runCatching { KiriBook.load(applicationContext) }.onFailure { android.util.Log.e(ScouterService.TAG, "kiri: the book cannot be read", it) }
            runOnUiThread { if (!isDestroyed) showBelow() }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startIfAsked(intent)
    }

    private fun startIfAsked(i: Intent?) {
        if (i?.getBooleanExtra(PLAY, false) != true) return
        i.removeExtra(PLAY)
        KiriPlayer.play(this)
    }

    override fun onResume() {
        super.onResume()
        KiriPlayer.onChange = { paint() }
        showBelow()
        stage.post(tick)
    }

    override fun onPause() {
        super.onPause()
        stage.removeCallbacks(tick)
        stage.live = false
        KiriPlayer.onChange = null
    }

    private fun side(label: String, onClick: () -> Unit) = text(label, 19f, Ui.TEXT, Ui.BOLD).apply {
        gravity = Gravity.CENTER
        background = ripple(rounded(PANEL, dp(24).toFloat()), dp(24).toFloat())
        setPadding(dp(12), dp(20), dp(12), dp(20))
        setOnClickListener { onClick() }
        pressable(0.97f)
    }

    // ---- the part that moves

    private fun paint() {
        val d = KiriPlayer.drive
        val on = KiriPlayer.playing
        stage.live = on && !KiriPlayer.loading
        stage.lit = KiriState.episodes
        headline.text = d?.title ?: "Radio Kiri"
        sub.text = KiriPlayer.problem ?: when {
            on && KiriPlayer.loading -> "Lighting the lanterns…"
            d == null -> if (KiriState.drives == 0) "Polite Japanese, by ear. No reading, no typing." else "Drive ${KiriState.drives + 1} is ready"
            else -> "Drive ${d.n}, ${max(1L, Math.round(d.seconds / 60))} minutes"
        }
        go.text = if (on) "Pause" else if (d == null) "Start the drive" else "Keep driving"
        bar.fraction = if (d == null) 0f else (KiriPlayer.position / d.seconds).toFloat()
        val c = KiriPlayer.cue
        stage.who = if (on) c?.who ?: "" else ""
        words.visibility = if (KiriState.words && d != null) View.VISIBLE else View.GONE
        if (c != null && c.who != "snd") words.text = c.text
        if (!on && seen != KiriState.version || on && KiriState.drives != asked && seen != KiriState.version) showBelow()
    }

    // ---- parked: what is learned, won and set

    private fun panel(label: String, hint: String? = null) = card(label, hint).apply { background = rounded(PANEL, dp(24).toFloat()) }

    private fun stat(value: String, label: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = rounded(PANEL, dp(20).toFloat())
        setPadding(dp(6), dp(14), dp(6), dp(14))
        addView(text(value, 26f, GOLD, Ui.BLACK).apply { gravity = Gravity.CENTER })
        addView(text(label, 12.5f, MIST).apply { gravity = Gravity.CENTER })
    }

    private fun showBelow() {
        seen = KiriState.version
        asked = KiriState.drives
        below.removeAllViews()
        val heard = KiriBook.phrases.values.filter { KiriState.phrase(it.key) != null }
        below.addView(rowOf(stat("${KiriState.episodes}", "of $LANTERNS lanterns"), stat("%,d".format(KiriState.light), "light"),
            stat("${heard.size}", if (heard.size == 1) "phrase met" else "phrases met")), lp().apply { bottomMargin = dp(16) })
        if (!KiriBook.ready) return
        feelCard()?.let { below.addView(it) }
        below.addView(phrasesCard(heard))
        below.addView(shelfCard())
        below.addView(settingsCard())
        below.addView(text("Voices: VOICEVOX:玄野武宏, VOICEVOX:青山龍星, VOICEVOX:雀松朱司, VOICEVOX:離途, VOICEVOX:麒ヶ島宗麟, " +
            "VOICEVOX:ずんだもん, VOICEVOX:四国めたん; Daifuku: Kokoro.", 12f, 0xFF7C80A8.toInt()).apply { setPadding(dp(6), 0, dp(6), dp(10)) })
    }

    private fun feelCard(): View? {
        val n = KiriState.drives
        if (n == 0 || KiriPlayer.playing || KiriState.rated(n)) return null
        return panel("How was drive $n?").apply {
            addView(rowOf(*listOf("easy" to "Too easy", "right" to "Just right", "hard" to "Too much").map { (key, label) ->
                chip(label, false) {
                    KiriState.rate(n, key)
                    showBelow()
                }.apply { gravity = Gravity.CENTER; setPadding(dp(6), dp(14), dp(6), dp(14)) }
            }.toTypedArray()))
        }
    }

    // A phrase is carried in on the days it is heard: five different days, each further from the last.
    private fun phrasesCard(heard: List<KiriBook.Phrase>): View = panel("Your phrases").apply {
        if (heard.isEmpty()) addView(text("The first two arrive in the first drive.", 15f, MIST))
        for ((i, p) in heard.withIndex()) {
            val s = KiriState.phrase(p.key) ?: continue
            val days = s.days.size
            val full = KiriBook.gaps.size
            if (i > 0) addView(View(context), lp(h = dp(16)))
            addView(text(p.ja, 20f, Ui.TEXT, Ui.BOLD))
            addView(text(p.en, 15f, MIST))
            addView(KiriBar(context, if (days >= full) GOLD else LAMP, NIGHT).apply { fraction = min(days, full) / full.toFloat() }, lp().apply { topMargin = dp(8) })
            addView(text(if (days >= full) "Yours. Heard ${s.times} times." else "Heard ${s.times} times, on $days of $full days", 13f, MIST).apply { setPadding(0, dp(5), 0, 0) })
        }
    }

    private fun shelfCard(): View = panel("Capsule shelf").apply {
        val have = KiriState.prizes
        addView(text("${have.size} of ${KiriBook.capsules.size} found", 15f, MIST).apply { setPadding(0, 0, 0, dp(6)) })
        for (c in KiriBook.capsules) {
            val got = c.name in have
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
                addView(text(c.tier, 13f, if (got) INK else 0xFF6A6E9A.toInt(), Ui.BLACK).apply {
                    gravity = Gravity.CENTER
                    background = rounded(if (got) TIERS[c.tier] ?: MIST else NIGHT, dp(9).toFloat())
                    setPadding(0, dp(4), 0, dp(4))
                }, lp(dp(48)))
                addView(text(if (got) c.name else "Not found yet", 16f, if (got) Ui.TEXT else 0xFF6A6E9A.toInt(), Ui.MEDIUM).apply { setPadding(dp(12), 0, 0, 0) })
            })
        }
    }

    private fun settingsCard(): View = panel("Your show", "A new voice or sound level starts this drive again from the top.").apply {
        addView(text("Ren's voice", 16f, Ui.TEXT, Ui.MEDIUM))
        addView(segmented(KiriBook.voices.toList(), KiriState.voice) {
            KiriState.voice = it
            KiriPlayer.restart()
        })
        addView(text("Casino sounds", 16f, Ui.TEXT, Ui.MEDIUM).apply { setPadding(0, dp(10), 0, 0) })
        addView(segmented(LEVELS, KiriState.level) {
            KiriState.level = it
            KiriPlayer.restart()
        })
        addToggle(toggle("Show the words", "For when you are parked", KiriState.words) { KiriState.words = it })
    }
}

// A bar in the show's colours.
class KiriBar(context: Context, private val fill: Int, private val empty: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var fraction = 0f
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), context.dp(7))

    override fun onDraw(c: Canvas) {
        val r = height / 2f
        p.color = empty
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
        if (fraction <= 0f) return
        p.color = fill
        c.drawRoundRect(0f, 0f, max(height.toFloat(), width * min(fraction, 1f)), height.toFloat(), r, r, p)
    }
}

// The inn at night. Mist drifts; while the show plays, Ren and Daifuku move on the music's beat, whoever speaks a
// little more; a string of lanterns lights up, one per finished episode.
class KiriStage(context: Context) : View(context) {
    private val inn: Drawable = context.getDrawable(R.drawable.kiri_inn)!!
    private val ren: Drawable = context.getDrawable(R.drawable.kiri_ren)!!
    private val cat: Drawable = context.getDrawable(R.drawable.kiri_cat)!!
    private val mist = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wave = Path()
    private var drift = 0f
    private var at = 0L
    var who = ""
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
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, view.context.dp(28).toFloat())
        }
        contentDescription = "Ren and Daifuku the cat in front of the inn in the mist"
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = System.nanoTime()
        if (live && at != 0L) drift += min((now - at) / 1e9f, 0.1f)
        at = now
        // the inn, over the whole stage, a little to the right
        val k = max(w / 360f, h / 260f)
        val iw = 360f * k
        val ih = 260f * k
        val left = (w - iw) * 0.75f
        inn.setBounds(left.toInt(), (h - ih).toInt(), (left + iw).toInt(), h.toInt())
        inn.draw(c)
        lanterns(c, w, h)
        fog(c, w, h, 0.66f, 0.05f, 46, 9f)
        // on the beat: down on it, up after
        val beat = if (live) KiriPlayer.position / KiriBook.BEAT else 0.0
        val bounce = if (live) abs(sin(beat * PI)).toFloat() else 0f
        val d = resources.displayMetrics.density
        figure(c, ren, w * 0.27f, h + 4 * d, h * 0.86f * 240f / 270f, h * 0.86f, bounce * (if (who == "ren") 7f else 3f) * d)
        figure(c, cat, w * 0.79f, h - 8 * d, h * 0.42f, h * 0.42f, bounce * (if (who == "cat") 10f else 4f) * d)
        fog(c, w, h, 0.9f, 0.035f, 70, -14f)
        if (live) postInvalidateOnAnimation()
    }

    private fun figure(c: Canvas, what: Drawable, x: Float, foot: Float, w: Float, h: Float, up: Float) {
        what.setBounds(0, 0, w.toInt(), h.toInt())
        c.save()
        c.translate(x - w / 2, foot - h - up)
        what.draw(c)
        c.restore()
    }

    private fun lanterns(c: Canvas, w: Float, h: Float) {
        val d = resources.displayMetrics.density
        val n = 12
        val on = if (lit > 0 && lit % n == 0) n else lit % n // this stretch of the road
        line.style = Paint.Style.STROKE
        line.strokeWidth = 1.2f * d
        line.color = 0x66FFFFFF
        wave.reset()
        wave.moveTo(0f, 12 * d)
        wave.quadTo(w / 2, 46 * d, w, 12 * d)
        c.drawPath(wave, line)
        line.style = Paint.Style.FILL
        for (i in 0 until n) {
            val t = (i + 0.5f) / n
            val x = w * t
            val y = (1 - t) * (1 - t) * 12 * d + 2 * t * (1 - t) * 46 * d + t * t * 12 * d + 8 * d
            if (i < on) {
                line.color = 0x44FFB347
                c.drawCircle(x, y, 11 * d, line)
                line.color = 0xFFFFB347.toInt()
            } else line.color = 0xFF34376B.toInt()
            c.drawOval(x - 5 * d, y - 6 * d, x + 5 * d, y + 6 * d, line)
        }
    }

    private fun fog(c: Canvas, w: Float, h: Float, level: Float, size: Float, alpha: Int, speed: Float) {
        mist.color = (alpha shl 24) or 0xDDE0FF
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
