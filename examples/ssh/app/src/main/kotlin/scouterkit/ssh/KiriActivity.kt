package scouterkit.ssh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent

// Radio Kiri under its own icon: the same page as Vox's Japanese tab (KiriPage.kt), filling the screen.
class KiriActivity : Activity() {
    companion object {
        const val PLAY = "play" // started with this extra: the drive begins at once
        private const val TEST = "test" // a debug build: the test of this part
        private const val STORY = "story" // a debug build: this story, all of it
        private const val LESSON = "lesson" // a debug build: this lesson
        private const val QUIZ = "quiz" // a debug build: the big quiz, over so many lessons
        private const val SHEET = "sheet" // a debug build: opens this sheet of the page (KiriPage.sheet), or closes it: ""
        private const val WHEEL = "wheel" // a debug build: "next", "back", or "lesson" (Next, three times quickly)
        private const val WAITS = "waits" // a debug build: yes or no, stops at the bells
        private const val FREE = "free" // a debug build: yes or no, hands-free
        private const val SING = "sing" // a debug build: the sing-along, over so many lessons
        private const val PACE = "pace" // a debug build: slow, easy, normal or fast
        private const val SAY = "say" // a debug build: what its microphone hears from now on: "right", "wrong", "half", "quiz" (does not know the first one, knows half of the next whole phrase), "live" (right, and checked while it is being said), or "" for the real one
    }

    private lateinit var page: KiriPage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = KiriPage.NIGHT
        window.navigationBarColor = KiriPage.GROUND
        page = KiriPage(this)
        setContentView(page.view)
        startIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startIfAsked(intent)
    }

    private fun startIfAsked(i: Intent?) {
        if (BuildConfig.DEBUG) i?.getStringExtra(SAY)?.let { how ->
            KiriPlayer.testPress = true
            var first = true
            var half = how == "quiz"
            KiriPlayer.testMic = if (how.isEmpty()) null else ({ c, show, mode, _ ->
                val now = if (how != "quiz") (if (first) how else "right") else if (first) "lost" else if (half && '/' !in show) "half".also { half = false } else "right"
                first = false
                testLine(c, show, mode, now)
            })
            if (how == "wrong" || how == "half") KiriPlayer.testTurn(how == "half")
            KiriPlayer.testLive = how == "live"
            if (how == "end") KiriPlayer.testEnd()
            if (how == "exam") KiriPlayer.testQuiz()
        }
        // A button of the wheel, sent the way Android's Bluetooth does: with the time 0. Nothing is said to it.
        if (BuildConfig.DEBUG) i?.getStringExtra(WHEEL)?.let { what ->
            KiriPlayer.testPress = false
            KiriPlayer.testMic = { _, _, _, _ -> Silence() }
            val code = if (what == "back") KeyEvent.KEYCODE_MEDIA_PREVIOUS else KeyEvent.KEYCODE_MEDIA_NEXT
            val audio = getSystemService(android.media.AudioManager::class.java)
            for (n in 0 until if (what == "lesson") 3 else 1) window.decorView.postDelayed({
                for (way in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(way, code))
            }, 350L * n)
        }
        if (BuildConfig.DEBUG) i?.getStringExtra(SHEET)?.let { if (it.isEmpty()) page.back() else page.sheet(it) }
        if (BuildConfig.DEBUG) i?.getStringExtra(WAITS)?.let { KiriState.waits = it == "yes" }
        if (BuildConfig.DEBUG) i?.getStringExtra(FREE)?.let { KiriState.free = it == "yes" }
        if (BuildConfig.DEBUG) i?.getIntExtra(SING, 0)?.takeIf { it > 0 }?.let {
            KiriState.pretend(it)
            KiriPlayer.play(this, KiriDrive.SINGS)
        }
        if (BuildConfig.DEBUG) i?.getStringExtra(PACE)?.let {
            KiriState.pace = it
            KiriPlayer.tune()
        }
        if (BuildConfig.DEBUG) i?.getIntExtra(QUIZ, 0)?.takeIf { it > 0 }?.let {
            KiriState.pretend(it)
            KiriPlayer.quiz(this)
        }
        if (BuildConfig.DEBUG) i?.getIntExtra(STORY, -1)?.takeIf { it >= 0 }?.let { n -> // all its lines are known
            KiriState.pretend(KiriBook.stories[n].keys.maxOf { k -> KiriBook.lessons.indexOfFirst { it.key == k } } + 1)
            KiriPlayer.story(this, n)
        }
        if (BuildConfig.DEBUG) i?.getIntExtra(TEST, -1)?.takeIf { it >= 0 }?.let { KiriPlayer.test(this, it) }
        if (BuildConfig.DEBUG) i?.getIntExtra(LESSON, -1)?.takeIf { it >= 0 }?.let { KiriPlayer.play(this, it) }
        if (i?.getBooleanExtra(PLAY, false) != true) return
        i.removeExtra(PLAY)
        page.back()
        KiriPlayer.play(this)
    }

    // how: "wrong" says something else the first time, "half" only the first piece of a phrase; then it is said right.
    // "end": right, and from the end of the drive on. "exam": right, and from the lesson's quiz on.
    private fun testLine(c: Context, show: String, mode: Int, how: String): Mic {
        val p = KiriBook.phrases.getValue(show.substringBefore('/'))
        val i = show.substringAfter('/', "").toIntOrNull() ?: if (how == "half") 0 else null
        return KiriPlayer.lineMic(c, when {
            how == "lost" -> "cat|${KiriBook.CAT}|" + KiriBook.say.getValue("unsure")[0]
            how == "wrong" -> "cat|${KiriBook.CAT}|" + KiriBook.say.getValue("hello")[0]
            mode == KiriDrive.MEAN -> "cat|${KiriBook.CAT}|" + (i?.let { p.parts[it].en.replaceFirstChar { x -> x.uppercaseChar() } + "." } ?: p.en)
            else -> "ren${KiriState.voice}|${KiriBook.FULL}|" + (i?.let { p.parts[it].ja + "。" } ?: p.ja)
        })
    }

    private class Silence : Mic {
        override fun start(): String? = null
        override fun read(out: FloatArray): Int {
            Thread.sleep(100)
            out.fill(0f, 0, 1600)
            return 1600
        }
        override fun stop() {}
    }

    override fun onResume() {
        super.onResume()
        page.show()
    }

    override fun onPause() {
        super.onPause()
        page.hide()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (page.back()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
}
