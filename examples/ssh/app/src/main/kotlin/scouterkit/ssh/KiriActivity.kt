package scouterkit.ssh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

// Radio Kiri under its own icon: the same page as Vox's Japanese tab (KiriPage.kt), filling the screen.
class KiriActivity : Activity() {
    companion object {
        const val PLAY = "play" // started with this extra: the drive begins at once
        private const val QUIZ = "quiz" // a debug build: the big quiz, over so many lessons
        private const val WAITS = "waits" // a debug build: yes or no, stops at the bells
        private const val PACE = "pace" // a debug build: slow, easy, normal or fast
        private const val SAY = "say" // a debug build: what its microphone hears from now on: "right", "wrong", "half", or "" for the real one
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
            var first = true
            KiriPlayer.testMic = if (how.isEmpty()) null else ({ c, show, mode, _ -> testLine(c, show, mode, if (first) how else "right").also { first = false } })
            if (how == "wrong" || how == "half") KiriPlayer.testTurn(how == "half")
            KiriPlayer.testLive = how == "end"
            if (how == "end") KiriPlayer.testEnd()
        }
        if (BuildConfig.DEBUG) i?.getStringExtra(WAITS)?.let { KiriState.waits = it == "yes" }
        if (BuildConfig.DEBUG) i?.getStringExtra(PACE)?.let {
            KiriState.pace = it
            KiriPlayer.tune()
        }
        if (BuildConfig.DEBUG) i?.getIntExtra(QUIZ, 0)?.takeIf { it > 0 }?.let {
            KiriState.pretend(it)
            KiriPlayer.quiz(this)
        }
        if (i?.getBooleanExtra(PLAY, false) != true) return
        i.removeExtra(PLAY)
        page.back()
        KiriPlayer.play(this)
    }

    // how: "wrong" says something else the first time, "half" only the first piece of a phrase; then it is said right.
    // "end": right, and from the end of the drive on.
    private fun testLine(c: Context, show: String, mode: Int, how: String): Mic {
        val p = KiriBook.phrases.getValue(show.substringBefore('/'))
        val i = show.substringAfter('/', "").toIntOrNull() ?: if (how == "half") 0 else null
        return KiriPlayer.lineMic(c, when {
            how == "wrong" -> "cat|${KiriBook.CAT}|" + KiriBook.say.getValue("hello")[0]
            mode == KiriDrive.MEAN -> "cat|${KiriBook.CAT}|" + (i?.let { p.parts[it].en.replaceFirstChar { x -> x.uppercaseChar() } + "." } ?: p.en)
            else -> "ren${KiriState.voice}|${KiriBook.FULL}|" + (i?.let { p.parts[it].ja + "。" } ?: p.ja)
        })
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
