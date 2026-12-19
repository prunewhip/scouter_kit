package scouterkit.ssh

import android.app.Activity
import android.content.Intent
import android.os.Bundle

// Radio Kiri under its own icon: the same page as Vox's Japanese tab (KiriPage.kt), filling the screen.
class KiriActivity : Activity() {
    companion object {
        const val PLAY = "play" // started with this extra: the drive begins at once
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
        if (i?.getBooleanExtra(PLAY, false) != true) return
        i.removeExtra(PLAY)
        page.back()
        KiriPlayer.play(this)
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
