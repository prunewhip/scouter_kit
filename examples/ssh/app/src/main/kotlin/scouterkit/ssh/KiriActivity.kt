package scouterkit.ssh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

// Radio Kiri under its own icon: the same page as Vox's Japanese tab (KiriPage.kt), filling the screen.
class KiriActivity : Activity() {
    companion object {
        const val PLAY = "play" // started with this extra: the drive begins at once
        private const val SAY = "say" // a debug build: what its microphone hears from now on: "right", "wrong", or "" for the real one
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
            KiriPlayer.testMic = if (how.isEmpty()) null else ({ c, show -> testLine(c, show, how == "right") })
            if (how == "wrong") KiriPlayer.testTurn()
        }
        if (i?.getBooleanExtra(PLAY, false) != true) return
        i.removeExtra(PLAY)
        page.back()
        KiriPlayer.play(this)
    }

    private fun testLine(c: Context, show: String, right: Boolean): Mic {
        val p = KiriBook.phrases.getValue(show.substringBefore('/'))
        val ja = show.substringAfter('/', "").toIntOrNull()?.let { p.parts[it].ja + "。" } ?: p.ja
        return KiriPlayer.lineMic(c, if (right) "ren${KiriState.voice}|1.0|$ja" else "cat|1.0|" + KiriBook.say.getValue("hello")[0])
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
