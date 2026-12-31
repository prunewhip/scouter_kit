package scouterkit.ssh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.SoundPool
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

// Plays Radio Kiri's drives (KiriDrive.kt), one into the next without a gap. Everything is mixed live: the music's
// layers loop under the scenes and bow to the voices; the lines, songs and rewards start on their own sample.
//
// The steering wheel (its own media session, or Car mode's keys when that is on):
//   Back      the last line again, at once. Quickly again: the line before. The same line a second time: slower.
//   Next      say it: the music stops, a bell, and what is said is graded, kindly (KiriEar.kt); again while talking: that
//             was it. Quickly twice: the next scene. (While there is no ear yet, or nothing to say: one line on.)
//             Hands-free, the bell opens the ear by itself, and Next is only needed when nothing was heard.
//             In a sing-along Next and Back go from song to song.
//   Play      pause, and on again from the start of the line. A call or the navigation's voice does the same.
// A drive is short and then the show rests. While it does, Back is the last lesson again, Next a new one, and Play
// whatever is best now (usually a little practice).
object KiriPlayer {
    private const val RATE = KiriBook.RATE
    private const val BLOCK = 480 // 10 ms
    private const val HOP = 480 // the loudness curve of a line, a value per 10 ms
    private const val DOUBLE = 1500L // a second press this soon means more than the first
    private const val SKIP = 700L // and so soon it skips a question: not somebody who presses again to be sure
    private const val TWICE = 200L // one press, sent twice
    const val NEXT = 1
    const val BACK = 2
    const val PLAY = 3
    const val PAUSE = 4
    private const val STOP = 5
    private const val TOGGLE = 6
    private val WORDS = listOf("", "next", "back", "play", "pause", "stop", "play or pause")
    private const val AHEAD = 35L * RATE // decoded this far ahead...
    private const val BEHIND = 45L * RATE // ...and kept this far back
    private const val SLOW = 0.82f
    private const val SURE = 0.7f // a piece counts while it is still being sung
    private const val PATIENCE = 8000L // Next was pressed: so long for the first word
    private const val AUTO = -9
    private const val NEW = Int.MAX_VALUE // the next new one, whichever that is once the book is read
    private const val AGAIN = NEW - 1 // the last one
    private const val BOW = 16f // how deep the music bows to a voice
    private const val WHEEL = 3 * 60_000L // resting this long, the wheel is the music's again
    private const val KEEP = 30 * 60_000L // paused this long, it is put away

    // A decoded sound: 16 bit, mono or stereo. env: how loud a voice is over time (10 ms steps, from 60 ms before).
    private class Pcm(val x: ShortArray, val channels: Int, val env: FloatArray?) {
        val frames = x.size / channels
    }

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var session: MediaSession? = null
    private var focus: AudioFocusRequest? = null
    private var wake: PowerManager.WakeLock? = null
    private var resume = false // paused by a call or the navigation: goes on by itself
    private var pausedAt = 0L

    @Volatile var playing = false
        private set
    @Volatile var drive: KiriDrive? = null
        private set
    @Volatile var loading = false // the book and the music are being read
        private set
    @Volatile var problem: String? = null
        private set
    @Volatile private var next: KiriDrive? = null
    @Volatile private var wanted = AUTO // what the next drive is: a lesson, practice, or chosen by KiriState
    @Volatile private var bed = 0.5f // the music under the voices
    @Volatile private var tempo = 1f // the whole show slower or faster, at the same pitch
    @Volatile var done: KiriDrive? = null // the one that ended last: what it brought is on the page
        private set
    @Volatile var willHear = false // the ear and the microphone are there
        private set
    private val lock = Any() // a change of drive and the place in it belong together
    @Volatile var resting = false // a drive is over and nothing plays until a button says so
        private set
    @Volatile private var pos = 0L // the next frame to mix
    @Volatile private var jump = -1L
    @Volatile private var floor = 0L // where the last jump went: nothing earlier is heard any more
    @Volatile private var speed = 1f
    @Volatile private var queued = 0L // frames handed to Android and not yet heard
    @Volatile private var mixer: Thread? = null
    @Volatile private var loader: Thread? = null
    private val pcm: MutableMap<String, Pcm> = ConcurrentHashMap()
    private val loops: MutableMap<String, Pcm> = ConcurrentHashMap()
    private val wakeLoader = Object()

    var onChange: (() -> Unit)? = null // the page, on the main thread

    val position: Double get() = jump.let { if (it >= 0) it else max(pos - queued, floor) }.toDouble() / RATE
    val cue: KiriDrive.Cue? get() = drive?.let { it.cues.getOrNull(it.cueAt(position)) }

    // ---- start, pause, stop (main thread)

    fun prepare(c: Context) {
        if (app == null) app = c.applicationContext
        KiriState.open(c.applicationContext)
    }

    fun play(c: Context) {
        prepare(c)
        if (playing) return
        val a = app ?: return
        if (!takeFocus(a)) {
            problem = "Another app holds the sound (a call?)"
            changed()
            return
        }
        problem = null
        resume = false
        resting = false
        idle = false
        tune()
        Learn.session?.finish()
        if (!KiriService.alive) serve(a)
        openSession(a)
        told = false
        if (wake == null) wake = a.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vox:kiri").apply { setReferenceCounted(false) }
        wake?.acquire(4 * 3600_000L)
        playing = true
        wakeEar()
        main.removeCallbacks(putAway)
        main.removeCallbacks(quiet)
        if (loader == null) loader = Thread({ load(a) }, "kiri-load").apply { start() }
        synchronized(wakeLoader) { wakeLoader.notifyAll() }
        startMixer()
        main.removeCallbacks(tick)
        main.post(tick)
        show()
    }

    private fun serve(a: Context) {
        runCatching { a.startForegroundService(Intent(a, KiriService::class.java)) }
            .onFailure { Log.w(ScouterService.TAG, "kiri: no foreground service: ${it.message}") }
    }

    // The page is in front: only now may Android give the service the microphone for later, when it is not.
    fun seen(c: Context) {
        prepare(c)
        if (playing && !KiriService.hears && mayHear(c)) serve(c.applicationContext)
        wakeEar()
    }

    private fun startMixer() {
        if (mixer != null) return
        mixer = Thread({ mix() }, "kiri-mix").apply { start() }
    }

    // Paused: the line it was in starts again afterwards.
    fun pause(again: Boolean = false) {
        if (!playing) return
        val asked = asking?.takeIf { score == null }
        quit(asked != null)
        playing = false
        resume = again
        pausedAt = SystemClock.elapsedRealtime()
        drive?.let { d ->
            settle()
            if (asked == null) leap(d.cues.getOrNull(said(d, d.cueAt(position)))?.at ?: 0.0) // else it asks again
        }
        if (!again) dropFocus()
        wake?.release()
        main.removeCallbacks(putAway)
        main.postDelayed(putAway, KEEP)
        KiriState.save()
        show()
    }

    fun toggle(c: Context) = if (playing) pause() else play(c)

    private val putAway = Runnable { if (!playing) stop() }

    // Put away: the sounds are freed, the place in the drive is kept while the app lives.
    fun stop() {
        pause()
        onAir?.let { KiriState.quizTaken(it) }
        main.removeCallbacks(tick)
        dropFocus()
        loader?.interrupt()
        loader = null
        session?.release()
        session = null
        card = null
        pcm.clear()
        loops.clear()
        closeEar()
        app?.let { it.stopService(Intent(it, KiriService::class.java)) }
        changed()
    }

    // A drive of one's own choice, at once: that lesson (rolled afresh), or a new one.
    fun play(c: Context, lesson: Int) {
        prepare(c)
        quit()
        drive?.let { KiriState.quizTaken(it) } // left before its end: what was answered is kept
        wanted = lesson
        next = null
        forget()
        synchronized(lock) {
            drive = null
            leap(0.0)
        }
        if (playing) show() else play(c)
    }

    private fun forget() {
        last = -1
        replay = -1
        knew = null
        speed = 1f
    }

    fun repeatLesson(c: Context) {
        prepare(c)
        play(c, AGAIN)
    }

    fun newLesson(c: Context) {
        prepare(c)
        play(c, NEW)
    }

    // On to the next lesson, from wherever this one is: three quick presses of Next, or the page's button. One that was
    // not played to its end is left out: not learned, and still in the list.
    fun nextLesson(c: Context) {
        val d = onAir ?: return newLesson(c)
        taps = 0
        calm = SystemClock.uptimeMillis() + 1200
        val over = atEnd(d)
        if (over) finished(d) else KiriState.skip(d.lesson)
        val to = KiriState.new
        Log.i(ScouterService.TAG, "kiri: on to ${if (to >= 0) "lesson ${to + 1}" else KiriDrive.titleOf(to)}${if (over) "" else ", from the middle of ${d.lesson + 1}"}")
        onward = !over
        play(c, to)
    }

    private fun atEnd(d: KiriDrive) = d.signOff > 0 && (if (d === drive) now() else asking?.let { d.cues[it.line].at } ?: d.signOff) >= d.signOff - 0.02

    @Volatile var onward = false // the next drive begins with a word about it
        private set
    private var taps = 0 // of Next, one right after the other
    private var calm = 0L // and those that come after the third are not meant for the new lesson

    // The test of a part, again or for the first time.
    fun test(c: Context, n: Int) {
        prepare(c)
        play(c, KiriDrive.TEST - n)
    }

    // One of the stories by itself, as far as it is known.
    fun story(c: Context, n: Int) {
        prepare(c)
        play(c, KiriDrive.STORY - n)
    }

    // Everything learned so far, asked; what is known is said at the end.
    fun quiz(c: Context) {
        prepare(c)
        play(c, KiriDrive.QUIZZES)
    }

    // The n-th drive: what was asked for, else the big quiz or a new lesson when it is time for one, else practice.
    private fun roll(n: Int, lesson: Int = AUTO): KiriDrive {
        willHear = app?.let { KiriEar.ready(it) && mayHear(it) } ?: false
        val which = when {
            lesson == NEW -> KiriState.new
            lesson == AGAIN -> KiriState.redo() ?: max(KiriState.lastLesson, 0) // the one that keeps going wrong, as the cat said
            lesson != AUTO -> min(lesson, KiriBook.lessons.size - 1)
            else -> KiriState.auto
        }
        KiriState.begins(which)
        return KiriDrive(n, which, KiriState.little).also { onward = false }
    }

    // The music's loudness and the pace, as set on the page: heard at once.
    fun tune() {
        bed = mapOf("medium" to 0.8f, "loud" to 1.1f)[KiriState.music] ?: 0.5f
        tempo = mapOf("slow" to 0.9f, "normal" to 1.22f, "fast" to 1.35f)[KiriState.pace] ?: 1.1f
    }

    // The drive is over: quiet, until a button.
    private fun rest(d: KiriDrive) {
        finished(d)
        if (!playing || drive !== d) return // a button was faster
        done = d
        playing = false
        resting = true
        drive = null
        pos = 0
        floor = 0
        jump = -1
        pausedAt = SystemClock.elapsedRealtime()
        dropFocus()
        wake?.release()
        main.removeCallbacks(putAway)
        main.postDelayed(putAway, KEEP)
        main.postDelayed(quiet, WHEEL)
        show()
    }

    // Resting: the player's notification goes too. Nothing of Kiri's ever asks for attention.
    private val quiet = Runnable { if (!playing) app?.let {
        closeEar()
        it.stopService(Intent(it, KiriService::class.java))
    } }

    // Again from the top, rolled afresh, with the settings as they are now (Ren's voice, the sounds).
    fun restart() {
        quit()
        val d = drive ?: return
        if (!KiriBook.ready) return
        next = null
        val n = KiriDrive(d.n, d.lesson, d.last)
        forget()
        synchronized(lock) {
            drive = n
            leap(0.0)
        }
        changed()
    }

    // One sound by itself, for the page (the bell, a phrase, a voice): the show pauses for it.
    private var sampler: MediaPlayer? = null

    fun sample(c: Context, s: KiriSound?) {
        if (s == null) return
        pause()
        sampler?.release()
        sampler = null
        val p = MediaPlayer()
        runCatching {
            p.setAudioAttributes(attrs)
            c.assets.openFd("kiri/${s.file}").use { p.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            p.setVolume(0.7f, 0.7f)
            p.setOnCompletionListener {
                if (sampler === it) sampler = null
                it.release()
            }
            p.prepare()
            p.start()
            sampler = p
        }.onFailure {
            p.release()
            Log.w(ScouterService.TAG, "kiri: ${s.name} cannot be played: ${it.message}")
        }
    }

    // ---- the wheel

    private var last = -1 // the line the ticker saw last
    private var replay = -1
    private var backAt = -DOUBLE
    private var nextAt = -DOUBLE
    private var keyAt = 0L
    private var keyCode = 0
    private var idle = false // it waited so long that it paused by itself
    private var knew: Pair<String, Long>? = null

    // Skips what is only a sound: the last thing said.
    private fun said(d: KiriDrive, from: Int): Int {
        var i = from
        while (i > 0 && d.cues[i].who == "snd") i--
        return max(i, 0)
    }

    private fun leap(at: Double, pace: Float = 1f) {
        speed = pace
        jump = max((at * RATE).toLong() - RATE / 100, 0L)
        synchronized(wakeLoader) { wakeLoader.notifyAll() }
    }

    // Presses faster than the mixer's next block build on each other.
    private fun now(): Double = jump.let { if (it >= 0) it.toDouble() / RATE + 0.011 else position }

    fun back() {
        click(BACK)
        quit()
        val d = drive ?: return
        if (atEnd(d)) { // "Back is the lesson again"
            finished(d)
            return app?.let { repeatLesson(it) } ?: Unit
        }
        val t = SystemClock.uptimeMillis()
        val quick = t - backAt < DOUBLE
        if (sings(d)) { // this song again; at its beginning, or quickly again: the one before
            backAt = t
            val here = now()
            val i = d.parts.indexOfLast { it <= here + 0.05 }
            return hop(d, d.parts.getOrNull(if (quick || i >= 0 && here - d.parts[i] < 2) i - 1 else i) ?: d.parts.firstOrNull() ?: 0.0)
        }
        settle()
        val here = now()
        var i = said(d, d.cueAt(here))
        if (quick || here - d.cues[i].at < 0.7) i = said(d, max(i - 1, 0))
        val slow = !quick && replay == i
        replay = i
        backAt = t
        knew = null
        if (!quick) for (k in i downTo max(i - 2, 0)) {
            val key = d.cues[k].key ?: continue
            KiriState.back(key)
            break
        }
        last = i
        leap(d.cues[i].at, if (slow) SLOW else 1f)
        Log.i(ScouterService.TAG, "kiri: back to line $i${if (slow) ", slower" else ""}")
        changed()
    }

    fun next() {
        click(NEXT)
        val c = app ?: return
        val t = SystemClock.uptimeMillis()
        if (t < calm) return
        taps = if (t - nextAt < SKIP) taps + 1 else 1
        val quick = t - nextAt < if (held && asking != null) SKIP else DOUBLE
        nextAt = t
        replay = -1
        drive?.takeIf { sings(it) && !(atEnd(it) && taps == 1) }?.let { d ->
            val here = now()
            return hop(d, d.parts.firstOrNull { it > here + 0.3 } ?: d.signOff)
        }
        if (taps >= 3 || drive.let { it != null && it.host == null && atEnd(it) }) return nextLesson(c)
        if (quick && held && asking != null) return skip()
        if (quick) quit()
        val d = drive ?: return
        when {
            quick -> {
                knew = null
                val here = now()
                leap(d.parts.firstOrNull { it > here + 0.3 } ?: d.cues.last().at)
            }
            listener != null -> {
                if (spokeAt > 0) listener?.stop() // that was it; before a word is said it only means: yes, now
                return
            }
            d.host != null && asking != null && !holding && !again -> home() // the cat's praise is cut short: on
            speak(c) -> return
            else -> {
                settle()
                val i = d.cueAt(now())
                d.cues[i].key?.let { knew = it to t + DOUBLE }
                if (i + 1 < d.cues.size) leap(d.cues[i + 1].at) else if (d.host != null) home() else leap(d.seconds)
            }
        }
        Log.i(ScouterService.TAG, "kiri: next ${if (quick) "scene" else "line"}")
        changed()
    }

    private fun sings(d: KiriDrive) = d.host == null && d.lesson == KiriDrive.SINGS

    private fun hop(d: KiriDrive, at: Double) {
        last = -1
        leap(at)
        Log.i(ScouterService.TAG, "kiri: song ${d.parts.count { it <= at + 0.05 }} of ${d.parts.size}")
        changed()
    }

    // ---- say it, and be graded

    @Volatile var asking: KiriDrive.Ask? = null // being said or graded now
        private set
    @Volatile var heard = "" // what was understood of it
        private set
    @Volatile var stars = 0
        private set
    @Volatile private var ear: KiriEar? = null
    private var waking = false
    private var listener: VoiceListener? = null
    private var turn = 0 // which listening it is: what comes late from an older one is dropped
    @Volatile var aim: Int? = null // the one piece of it that is said again by itself
        private set
    @Volatile var score: KiriSounds.Score? = null // the last answer's
        private set
    @Volatile var holding = false // the bell rang: it waits for Next
        private set
    @Volatile var won = 0 // the points the last answer brought
        private set
    private var tries = 0
    private var combo = 0 // good ones in a row
    private var again = false // after the cat's words: the bell, and the player once more
    private var past = false // the answer was told already: on after it
    private var listened = 0
    private var began = 0.0 // the ear opened there
    private var begins = 0.0 // and the tune begins
    private val rings = ArrayList<KiriDrive.Ring>() // the pieces heard so far, while it is still being sung
    val landed get() = rings.map { it.piece }
    var testPress = true // and Next is pressed by itself
    var testLive = false // a debug build's test: check while it is being said, however slow the phone is; else its answers are only read whole
    private var coming: String? = null // what went wrong before and is asked again now
    private var held = false // it was asked with a bell, and waits for this answer
    private var nth = 0 // how often the bell was followed by nothing
    private var near = 0f // how close the last try was
    private var bellAt = 0L
    private var spokeAt = 0L // when speech began; 0: it has not
    private var belled = -1.0 // hands-free: where in the music the bell rang as the ear opened; else -1
    private var chatter = false // hands-free: something else was heard, a passenger or the radio, and let pass once
    private var told = false // that the ear is not here yet
    var testMic: ((Context, String, Int, Int) -> Mic)? = null // a debug build's test speaks through this, and presses Next itself

    // That test again: at the first piece, or the first whole phrase, the player is to say.
    fun testTurn(whole: Boolean) {
        val d = onAir ?: return
        val i = d.cues.indices.firstOrNull { i -> d.cues[i].text == KiriDrive.OPEN && d.askAt(i).let { it != null && if (whole) it.piece == null && it.mode != KiriDrive.MEAN else it.piece != null && it.mode == KiriDrive.HOW } } ?: return
        if (asking != null) quit()
        leap(d.cues[i].at)
    }

    fun testQuiz() {
        val d = onAir ?: return
        if (d.quizAt < 0) return
        if (asking != null) quit()
        leap(d.quizAt - 0.2)
    }

    fun testEnd() {
        val d = onAir ?: return
        if (asking != null) quit()
        leap(d.signOff - 0.5)
    }

    // The drive that goes on: the one playing, or the one an aside interrupts.
    val onAir: KiriDrive? get() = drive?.let { it.host ?: it }
    val fraction: Float get() {
        val d = drive ?: return 0f
        val h = d.host ?: return (position / d.seconds).toFloat()
        return ((asking?.let { h.cues[it.line].at } ?: h.signOff) / h.seconds).toFloat()
    }
    val listening get() = listener != null
    val hears get() = ear != null

    fun mayHear(c: Context) = c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // The ear is loaded while the show is on (a second or two, some 300 MB).
    fun wakeEar() {
        val a = app ?: return
        if (ear != null || waking || !playing || !KiriEar.ready(a)) return
        waking = true
        Thread({
            val t0 = SystemClock.elapsedRealtime()
            val e = runCatching { KiriEar(a) }.onFailure { Log.w(ScouterService.TAG, "kiri: no ear: ${it.message}") }.getOrNull()
            main.post {
                waking = false
                if (loader == null) e?.release() else ear = e
                if (e != null) Log.i(ScouterService.TAG, "kiri: the ear is ready in ${SystemClock.elapsedRealtime() - t0} ms")
                changed()
            }
        }, "kiri-ear").start()
    }

    // A microphone that hears one of the book's own lines (the emulator has none): 0.6 s of quiet, the line, quiet.
    fun lineMic(c: Context, line: String): Mic = object : Mic {
        private var x = FloatArray(0)
        private var at = 0
        override fun start(): String? {
            val p = decode(c, KiriBook.said[line] ?: return "no such line: $line", false)
            x = FloatArray(9600) + FloatArray(p.frames / 3) { i -> (0..2).sumOf { p.x[(3 * i + it) * p.channels].toInt() } / 3 / 32768f }
            return null
        }
        override fun read(out: FloatArray): Int {
            Thread.sleep(50)
            val n = min(800, out.size)
            for (i in 0 until n) out[i] = x.getOrElse(at + i) { 0f }
            at += n
            return n
        }
        override fun stop() {}
    }

    private fun closeEar() {
        val e = ear ?: return
        ear = null
        Thread({ e.release() }, "kiri-ear-off").start() // it may be reading the last words
    }

    private fun swap(d: KiriDrive, at: Double = 0.0) {
        last = -1
        replay = -1
        synchronized(lock) {
            drive = d
            leap(at)
        }
        show()
    }

    // False: there is nothing to say yet, or no ear (the cat says so once).
    private fun speak(c: Context): Boolean {
        val d = drive ?: return false
        if (!KiriBook.ready) return false
        val h = d.host ?: d
        val a = (if (d.host != null) asking else d.askAt(d.cueAt(now()))) ?: return false
        if (ear == null) {
            if (told) return false
            told = true
            asking = a
            again = false
            swap(KiriDrive.answer(h, a, 0, "unready", 0, null, false, null, emptyList()))
            return true
        }
        if (d.host == null) fresh()
        listen(c, h, a)
        return true
    }

    private fun fresh() {
        tries = 0
        aim = null
        past = false
        near = 0f
        chatter = false
        bellAt = SystemClock.elapsedRealtime()
    }

    // The bell. Hands-free the ear opens with it; else, or when nothing was heard, it waits for Next.
    private fun bell(h: KiriDrive, a: KiriDrive.Ask) {
        val c = app
        if (!KiriState.free || c == null || ear == null) return hold(h, a)
        bellAt = SystemClock.elapsedRealtime()
        held = true
        Log.i(ScouterService.TAG, "kiri: hands-free for ${a.key}${(aim ?: a.piece)?.let { "/$it" } ?: ""}")
        listen(c, h, a, true)
    }

    // The bell rings, and the show waits here until Next is pressed. Nothing for a while: a gentle word, twice; then only
    // the music; after some minutes it pauses, and Play asks again.
    private fun hold(h: KiriDrive, a: KiriDrive.Ask, n: Int = 0) {
        if (n == 0) bellAt = SystemClock.elapsedRealtime()
        asking = a
        again = false
        nth = n
        held = true
        holding = true
        Log.i(ScouterService.TAG, "kiri: waits for ${a.key}${(aim ?: a.piece)?.let { "/$it" } ?: ""} ($n)")
        phase().let { swap(KiriDrive.hold(h, a, aim, n, it), it) }
        if (testMic != null && testPress) main.postDelayed({ if (holding && asking === a) next() }, 1500)
    }

    // Where in the round of the music it is: what comes next starts there, and the beat never stumbles.
    private fun phase() = now() % (KiriBook.loopFrames.toDouble() / RATE)

    private fun listen(c: Context, h: KiriDrive, a: KiriDrive.Ask, free: Boolean = false) {
        val e = ear ?: return home()
        asking = a
        holding = false
        again = false
        heard = ""
        stars = 0
        score = null
        spokeAt = 0
        val my = ++turn
        Log.i(ScouterService.TAG, "kiri: listens for ${a.key}${(aim ?: a.piece)?.let { "/$it" } ?: ""}, time ${++listened}")
        rings.clear()
        phase().let {
            belled = if (free) it else -1.0
            swap(KiriDrive.listening(h, a, aim, false, it, it, rings, belled), it)
        }
        val l = VoiceListener(e.also { it.live = if (testMic == null) null else testLive }, true, false, onPartial = { t -> main.post { soFar(my, t) } },
            onPhrase = { t ->
                val s = max(e.seconds - VoiceListener.AROUND, 0.1)
                val c = e.curve
                main.post { understood(my, t, s, c) }
            },
            onEnd = { why -> main.post { silent(my, why) } },
            onSpeaking = { on -> if (on && spokeAt == 0L) spokeAt = SystemClock.elapsedRealtime() }, flushOnStop = true,
            onLive = {
                main.post {
                    if (my == turn && drive?.host != null) {
                        began = phase()
                        begins = ceil((began + 0.05) / KiriBook.BEAT) * KiriBook.BEAT + KiriBook.BEAT
                        swap(KiriDrive.listening(h, a, aim, true, began, begins, rings, belled), began)
                    }
                }
                patient(my)
            },
            mic = LateMic(testMic?.invoke(c, a.key + ((aim ?: a.piece)?.let { "/$it" } ?: ""), a.mode, tries) ?: HubMic(c, "kiri"), SystemClock.elapsedRealtime() + if (free) 700 else 450), every = 350,
            lift = VoiceListener.SOFT, room = false)
        listener = l
        l.start()
    }

    // What the car still plays (Bluetooth is late) is not what is said: the first moments are dropped.
    private class LateMic(private val mic: Mic, private val from: Long) : Mic {
        override fun start() = mic.start()
        override fun read(out: FloatArray): Int {
            val n = mic.read(out)
            return if (n > 0 && SystemClock.elapsedRealtime() < from) 0 else n
        }
        override fun stop() = mic.stop()
    }

    // While it is still being sung: each piece that is right rings at once, and when all of it is there it need not wait for
    // the silence after it.
    private fun soFar(my: Int, t: String) {
        val a = asking ?: return
        val h = drive?.host ?: return
        if (my != turn || a.mode == KiriDrive.MEAN && aim == null) return
        val p = KiriBook.phrases.getValue(a.key)
        val i = aim ?: a.piece
        val all = if (i == null) p.chunks else listOf(i)
        val there = KiriSounds.shares(all.map { p.parts[it].ja }, t)
        val new = all.indices.filter { there[it] >= SURE && all[it] !in landed }
        if (new.isEmpty()) return
        val now = now()
        for ((n, k) in new.withIndex()) rings += KiriDrive.Ring(now + 0.05 + n * KiriBook.BEAT / 2, all[k])
        Log.i(ScouterService.TAG, "kiri: so far ${a.show}: ${rings.size} of ${all.size}")
        swap(KiriDrive.listening(h, a, aim, true, began, begins, rings, belled), now)
        if (rings.size == all.size) main.postDelayed({ if (my == turn) listener?.stop() }, 500)
    }

    // So long for the first word; and as long again after an "um".
    private fun patient(my: Int) {
        val at = SystemClock.elapsedRealtime() + PATIENCE
        quietAt = at
        main.postDelayed({ if (my == turn && spokeAt == 0L && quietAt == at) listener?.stop() }, PATIENCE)
    }

    private var quietAt = 0L

    private fun understood(my: Int, t: String, took: Double, curve: FloatArray) {
        val a = asking ?: return
        val h = drive?.host ?: return
        if (my != turn) return
        val p = KiriBook.phrases.getValue(a.key)
        val i = aim ?: a.piece
        val bits = p.bits(i).takeIf { it.size > 1 } ?: emptyList() // what it is made of
        val names = bits.map { p.parts[it].ja }
        val want = i?.let { p.parts.getOrNull(it)?.ja } ?: p.ja
        val text = KiriSounds.withoutLost(t)
        // the ear's two readings: the better one
        val best = text.split('\n').maxByOrNull { x -> KiriSounds.grade(want, x) + if (bits.isEmpty()) 0f else KiriSounds.shares(names, x).min() } ?: text
        val now = KiriSounds.grade(want, best)
        val there = if (bits.isEmpty()) listOf(now) else KiriSounds.shares(names, best)
        val big = if (i == null) KiriSounds.shares(p.chunks.map { p.parts[it].ja }, best) else listOf(now) // the same by longer pieces
        // a piece is short, and another one of the same phrase sounds a little like it: then it has to be the nearer one
        val other = if (i == null) 0f else (if (i < p.cut) p.pieces.indices - i else p.chunks - i).maxOfOrNull { KiriSounds.grade(p.parts[it].ja, best) } ?: 0f
        val said = now >= KiriSounds.GOOD && (now >= 0.85f || now >= other - 0.05f) && big.min() >= KiriSounds.PART && there.min() >= KiriSounds.BIT
        val meaning = a.mode == KiriDrive.MEAN && aim == null
        val right = if (meaning) KiriSounds.meant(p.words(a.piece), text) else said
        // close, or half of it: a guess that counts, for half
        val close = !right && if (meaning) KiriSounds.meant(p.all, text) else if (i == null) KiriSounds.close(p.ja, p.chunks.map { p.parts[it].ja }, best)
            else now >= KiriSounds.NEARLY && now >= other - 0.05f
        val lost = !right && !close && KiriSounds.lost(t)
        if (!right && !close && !lost && listener != null && KiriSounds.thinking(t)) { // "um...": no answer yet
            Log.i(ScouterService.TAG, "kiri: only \"${t.replace("\n", "\" / \"")}\": goes on listening")
            spokeAt = 0
            return patient(my)
        }
        if (belled >= 0 && !chatter && tries == 0 && !meaning && !right && !close && !lost && now < 0.3f && there.max() < 0.3f && listener != null) {
            Log.i(ScouterService.TAG, "kiri: not for me: \"${t.replace("\n", "\" / \"")}\": goes on listening")
            chatter = true
            spokeAt = 0
            return patient(my)
        }
        turn++
        listener?.stop()
        listener = null
        tries++
        heard = best
        near = now
        Log.i(ScouterService.TAG, "kiri: said ${a.key}${i?.let { "/$it" } ?: ""} (asked ${a.mode}), heard \"${t.replace("\n", "\" / \"")}\", near ${two(near)}, pieces ${there.joinToString(" ") { two(it) }}, ${if (right) "right" else if (close) "close" else if (lost) "gives up" else "not yet"}, try $tries")
        if (lost) return teach(h, a, "given", emptyList(), null)
        if (meaning && said && !close && !right && tries == 1) return fix(h, a, "english", emptyList(), "english") // the Japanese, not what it means
        found(h, a, right || close)
        wrong = if (right) null else Wrong(h, a, named(a), t, SystemClock.elapsedRealtime())
        if (!meaning) if (i != null) KiriState.piece("${a.key}/$i", right) else for ((n, x) in big.withIndex()) KiriState.piece("${a.key}/${p.chunks[n]}", x >= KiriSounds.PART)
        val weak = there.indices.minBy { there[it] }
        val had = if (meaning || bits.isEmpty()) emptyList() else there.indices.filter { there[it] >= KiriSounds.PART }.map { bits[it] }
        when {
            right -> finish(h, a, there, weak, if (meaning) 1f else near, took, if (meaning || i != null) null else KiriSounds.sway(p.curve, curve))
            // A question, or the second try after Ren: the answer, and on. What is not known is not learned by being asked again.
            meaning || tested(a) || tries > 1 -> {
                val s = if (!close) null else KiriSounds.score(if (meaning) 1f else max(near, KiriSounds.GOOD), took, h.length(a, aim) / tempo, waited(), null)
                teach(h, a, if (close) "half" else if (tested(a) || meaning) "told" else "tried", had, s, if (meaning || i != null) emptyList() else big)
            }
            bits.isEmpty() -> fix(h, a, "again", emptyList(), "part_again", near >= 0.35f)
            there.max() < KiriSounds.PART -> fix(h, a, "far", emptyList(), if (near < 0.3f) "other" else "far")
            else -> {
                aim = bits[weak]
                fix(h, a, "part", had - bits[weak], "part_fix", true)
            }
        }
    }

    // How long after the bell the answer began, in seconds.
    private fun waited() = max((if (spokeAt > 0) spokeAt else SystemClock.elapsedRealtime()) - bellAt, 0L) / 1000.0

    // It is one of a quiz's or a test's questions (not one of before that was brought back).
    private fun quizzes(h: KiriDrive, a: KiriDrive.Ask) = question(a) && (h.exam || coming == null && h.quizAt > 0 && a.line < h.cues.size && h.cues[a.line].at > h.quizAt)

    // There the first answer to each question counts.
    private fun found(h: KiriDrive, a: KiriDrive.Ask, counts: Boolean) {
        if (!quizzes(h, a) || named(a) in h.results) return
        h.results[named(a)] = counts
        if (a.piece == null) KiriState.found(a.key, counts)
    }

    // Right after Ren, and not right yet: one more try, of the part that was missing.
    private fun fix(h: KiriDrive, a: KiriDrive.Ask, kind: String, had: List<Int>, words: String, partly: Boolean = false) {
        stars = 1
        again = true
        swap(KiriDrive.fix(h, a, kind, aim, had, words, partly))
    }

    // Not known, or only half of it: the answer is told, and on it goes. It is tricky from now on, and asked again another
    // time. half: what the half that was right is worth. there: how much of each longer piece there was.
    private fun teach(h: KiriDrive, a: KiriDrive.Ask, words: String, had: List<Int>, half: KiriSounds.Score?, there: List<Float> = emptyList()) {
        val lost = words == "given"
        if (lost) found(h, a, false)
        missed(h, a, there, lost)
        KiriState.slipped(a.key)
        combo = 0
        score = half
        won = 0
        stars = if (half != null) 2 else 0
        if (half != null) {
            won = max(half.sum / 20 * 10, 10)
            h.asked++
            h.earned += won
            KiriState.addLight(won)
            KiriState.spoke(a.show, 1)
        }
        if (a.piece == null && a.mode != KiriDrive.MEAN && !h.exam) h.mine.putIfAbsent(a.key, false)
        if (h.moved.add(a.key)) KiriState.back(a.key)
        again = false
        holding = false
        aim = null
        past = coming == null && (tested(a) || a.mode == KiriDrive.MEAN) // the next line would only say it once more
        Log.i(ScouterService.TAG, "kiri: tells ${a.show} ($words), +$won")
        val weak = if (a.piece != null || there.isEmpty()) null else KiriBook.phrases.getValue(a.key).chunks[there.indices.minBy { there[it] }]
        swap(KiriDrive.teach(h, a, words, half != null, had, weak, !h.exam))
    }

    // It waits for an answer, or listens to one: then "I don't know" can be said, or pressed on the page.
    val asks: Boolean get() = held && asking != null && (holding || again || listener != null)

    // The last answer was taken for wrong, and it is still about it: "It misheard me" can be pressed for a while. Honest:
    // no points, the question is left out of the grade, its words are not sure, and it still comes back to be practiced.
    private class Wrong(val h: KiriDrive, val a: KiriDrive.Ask, val name: String, val heard: String, val at: Long)
    @Volatile private var wrong: Wrong? = null
    private const val MISHEARD = 30_000L
    val misheardNow: Boolean get() = wrong?.let { asking === it.a && SystemClock.elapsedRealtime() - it.at < MISHEARD } == true

    fun misheard() {
        click(NEXT)
        val w = wrong?.takeIf { misheardNow } ?: return
        wrong = null
        if (w.h.results.remove(w.name) != null) w.h.excused += w.name
        KiriState.misheard()
        Log.i(ScouterService.TAG, "kiri: misheard ${w.a.show}: heard \"${w.heard.replace("\n", "\" / \"")}\"")
        turn++
        listener?.stop()
        listener = null
        home()
    }

    fun lost() {
        click(NEXT)
        wrong = null
        if (!asks) return
        val a = asking ?: return
        val h = drive?.host ?: return
        turn++
        listener?.stop()
        listener = null
        tries++
        heard = ""
        teach(h, a, "given", emptyList(), null)
    }

    private fun two(x: Float) = "%.2f".format(java.util.Locale.ROOT, x)

    private fun tested(a: KiriDrive.Ask) = question(a) && (!a.hint || onAir?.let { quizzes(it, a) } == true)
    private fun question(a: KiriDrive.Ask) = a.mode == KiriDrive.HOW || a.mode == KiriDrive.QUIZ || a.mode == KiriDrive.MEAN
    private fun named(a: KiriDrive.Ask) = (a.piece?.let { KiriBook.named(a.key, it) } ?: a.key) + if (a.mode == KiriDrive.MEAN) "?" else ""

    // It is remembered, and asked again: later in this drive, then in the next ones, until it is right at once. Of a whole
    // phrase only the pieces that were missing (there: how much of each there was).
    private fun missed(h: KiriDrive, a: KiriDrive.Ask, there: List<Float>, lost: Boolean) {
        val p = KiriBook.phrases.getValue(a.key)
        val one = aim
        // a piece that only holds the phrase together (a polite ending) is never asked for by itself
        fun quiet(i: Int) = p.chunk(i) in p.quiet || i in p.quiet
        val ids = when {
            a.piece?.let { quiet(it) } == true || a.piece == null && a.mode != KiriDrive.MEAN && one != null && quiet(one) -> emptyList()
            a.mode == KiriDrive.MEAN || a.piece != null -> listOf(named(a))
            one != null -> listOf(KiriBook.named(a.key, one))
            else -> p.chunks.filterIndexed { n, _ -> there.getOrElse(n) { 0f } < KiriSounds.PART }.takeIf { it.isNotEmpty() && it.size < p.chunks.size }
                ?.filter { it !in p.quiet }?.map { KiriBook.named(a.key, it) }?.ifEmpty { null } ?: listOf(a.key)
        }
        for (id in ids) {
            val left = KiriState.missed(id, lost)
            h.pending[id] = h.cues[a.line].at
            h.slipped += id
            h.caught -= id
            Log.i(ScouterService.TAG, "kiri: $id is tricky: $left more")
        }
    }

    // A new part is about to begin, or the drive to end: here something comes back that went wrong a while ago in this
    // drive. What went wrong on another day waits for the end: in the middle of a lesson it would only be a question out
    // of nowhere. And a lesson never asks for what a later one teaches. False: nothing comes back.
    private fun comeback(h: KiriDrive, at: Double, end: Boolean): Boolean {
        val c = app ?: return false
        if (h.exam || h.lesson == KiriDrive.SINGS || !end && h.quizAt > 0 && at > h.quizAt - 1 || h.deaf || ear == null || !KiriState.waits || !mayHear(c)) return false
        val line = h.cues.indexOfFirst { it.at >= at - 0.01 }.takeIf { it >= 0 } ?: return false
        val now = h.pending.entries.firstOrNull { (end || at - it.value > 40) && (h.brought[it.key] ?: 0) < 1 }?.key
        val id = now ?: (if (h.olds < 2 && end) KiriState.tricky(h.before).firstOrNull { it.id !in h.brought && it.id !in h.caught && it.id !in h.slipped }?.id else null)
            ?: return false
        h.pending.remove(id)
        h.brought[id] = (h.brought[id] ?: 0) + 1
        if (now == null) h.olds++
        fresh()
        coming = id
        asking = KiriDrive.Ask(id.trimEnd('?'), if (id.endsWith("?")) KiriDrive.MEAN else KiriDrive.HOW, line, line, false)
        again = true
        held = true
        score = null
        Log.i(ScouterService.TAG, "kiri: brings back $id, ${KiriState.left(id)} more")
        swap(KiriDrive.comeback(h, id, now != null))
        return true
    }

    // Right: the score, the points (a first try counts double), and whether it came from memory.
    private fun finish(h: KiriDrive, a: KiriDrive.Ask, there: List<Float>, weak: Int, close: Float, took: Double, sway: Pair<Float, Float>?) {
        val first = tries == 1
        val whole = a.piece == null && a.mode != KiriDrive.MEAN
        val s = KiriSounds.score(close, took, h.length(a, aim) / tempo, waited(), sway?.first)
        score = s
        stars = if (s.sum >= 80) 3 else 2
        combo++
        won = if (first) s.sum else max(s.sum / 20 * 10, 10)
        h.asked++
        h.earned += won
        KiriState.addLight(won)
        KiriState.spoke(a.show, stars)
        val memory = first && whole && !a.hint && a.key !in h.slipped
        val more = ArrayList<String>()
        if (first && tested(a)) {
            val p = KiriBook.phrases.getValue(a.key)
            val off = (listOf(named(a)) + if (whole) p.chunks.map { KiriBook.named(a.key, it) } else emptyList()).filter { h.caught.add(it) && KiriState.caught(it) == 0 }
            if (off.isNotEmpty()) more += "caught"
            for (id in off) Log.i(ScouterService.TAG, "kiri: $id is not tricky any more")
        }
        if (whole && !h.exam) h.mine[a.key] = memory || h.mine[a.key] == true
        if (memory) more += if (KiriState.own(a.key) == KiriState.OWN) "yours" else "memory"
        if ((memory || !first && whole) && h.moved.add(a.key)) if (memory) KiriState.knows(a.key) else KiriState.back(a.key)
        val polish = weak.takeIf { whole && first && there[weak] < KiriSounds.CLEAR }
        val pace = took / (h.length(a, aim) / tempo + 0.25)
        if (whole && more.isEmpty() && polish == null && s.beat < KiriSounds.RHYTHM / 2) more += if (pace > 1.7) "tip_slow" else if (pace < 0.6) "tip_fast" else "tip_tune"
        val pool = if (a.mode == KiriDrive.MEAN) "right" else if (whole && s.beat > 0.85 * KiriSounds.RHYTHM) "groove" else if (stars == 3) "great" else "good"
        Log.i(ScouterService.TAG, "kiri: done with ${a.show} after $tries: ${s.sum} of 100 (close ${s.close}, rhythm ${s.beat}, quick ${s.quick}${sway?.let { ", on the tune ${two(it.first)} at ${two(it.second)}" } ?: ""}), +$won${if (memory) ", from memory" else ""}")
        swap(KiriDrive.answer(h, a, stars, pool, combo - 1, s, whole, polish, more))
    }

    // Next was pressed and nothing was said, or it could not be heard.
    private fun silent(my: Int, why: String) {
        val a = asking ?: return
        val h = drive?.host ?: return
        if (my != turn) return
        turn++
        listener = null
        stars = 0
        Log.i(ScouterService.TAG, "kiri: nothing said for ${a.show}: $why")
        val deaf = why.isNotEmpty()
        if (deaf) h.deaf = true // the show goes on without waiting
        else if (belled >= 0) return hold(h, a, 1) // hands-free, and nobody spoke: a gentle word, and it waits
        again = !deaf
        swap(KiriDrive.answer(h, a, 0, if (deaf) "deaf" else "none", 0, null, false, null, emptyList()))
    }

    // Two quick presses: never mind this one. It comes back another day.
    private fun skip() {
        val a = asking ?: return
        val h = drive?.host ?: return
        if (score == null) {
            h.passedOver++
            if (h.moved.add(a.key)) KiriState.back(a.key)
            if (tries == 0 && tested(a)) h.slipped += named(a).also { KiriState.missed(it) } // not again today
            if (a.piece == null && !h.exam) h.mine.putIfAbsent(a.key, false)
        }
        combo = 0
        Log.i(ScouterService.TAG, "kiri: skips ${a.show}")
        quit()
        changed()
    }

    // An aside has played to its end.
    private fun asideOver(d: KiriDrive) {
        if (drive !== d || !playing) return
        val h = d.host ?: return
        val a = asking
        when {
            listener != null -> listener?.stop() // nobody stopped talking: what there is
            a != null && again -> bell(h, a)
            a != null && holding -> if (nth < 2) hold(h, a, nth + 1) else {
                pause()
                idle = true
            }
            else -> home()
        }
    }

    // Back to the drive: the line after what was asked, or the one a review came before.
    private fun home(asked: Boolean = false) {
        val h = drive?.host ?: return
        val at = asking?.let { h.cues[if (asked && !past) it.start else if (past && !asked) min(it.line + 1, h.cues.size - 1) else it.line].at } ?: h.signOff
        asking?.let { h.hears(min(h.cues[it.line].at, max(at, 0.0)), max(at, 0.0)) } // the gap it was answered in
        past = false
        asking = null
        again = false
        holding = false
        held = false
        if (coming != null && at >= h.signOff - 0.01) h.reviewed = false // the last words are still to come
        coming = null
        score = null
        aim = null
        swap(h, max(at, 0.0))
        last = h.cueAt(at) - 1
    }

    // Leaves what is being said or graded.
    private fun quit(asked: Boolean = false) {
        turn++
        listener?.stop()
        listener = null
        val h = drive?.host
        if (asked && h != null) coming?.let { // a pause: it comes again
            h.pending[it] = -100.0
            h.brought[it] = 0
        }
        home(asked)
    }

    // Before the last line: how the speaking went, and the points, counted up.
    private fun review(h: KiriDrive) {
        if (drive !== h || !playing) return
        if (comeback(h, h.signOff, true)) return
        asking = null
        again = false
        val now = KiriBook.rank(KiriState.light)
        val rules = !KiriState.rules && h.earned > 0
        if (rules) KiriState.rules = true
        Log.i(ScouterService.TAG, "kiri: ${h.earned} points for ${h.asked} answers, ${h.average} on average, ${KiriState.light} in all, ${now?.name}" +
            if (h.results.isNotEmpty()) "; the quiz: knows ${h.results.values.count { it }} of ${h.outOf}" else "")
        swap(KiriDrive.review(h, now?.takeIf { it.says.isNotEmpty() && KiriState.light - h.earned < it.from }, rules))
    }

    // One Next on a phrase, and no second one after it: that phrase is known.
    private fun settle() {
        val (key, until) = knew ?: return
        if (SystemClock.uptimeMillis() < until) return
        knew = null
        KiriState.knows(key)
    }

    // A media key; true when it was Kiri's. Car mode asks first: Kiri has the wheel while it plays, and Play for half
    // an hour after a pause.
    fun key(code: Int): Boolean {
        val a = action(code) ?: return false
        if (resting) { // only just now, and nobody else plays: then the wheel still asks for more here
            if (SystemClock.elapsedRealtime() - pausedAt > WHEEL || others()) return false
        } else {
            if (drive == null) return false
            val ago = SystemClock.elapsedRealtime() - pausedAt
            if (!playing) when (a) {
                NEXT, BACK -> if (ago > (if (idle) KEEP else WHEEL) || others()) return false
                STOP -> return false
                else -> if (ago > KEEP) return false
            }
        }
        main.post { press(code) }
        return true
    }

    private fun others() = app?.getSystemService(AudioManager::class.java)?.isMusicActive != false

    // What a button means, whatever the car calls it; null: none of the wheel's.
    private fun action(code: Int): Int? = when (code) {
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> BACK
        KeyEvent.KEYCODE_MEDIA_PLAY -> PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> PAUSE
        KeyEvent.KEYCODE_MEDIA_STOP -> STOP
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> TOGGLE
        else -> null
    }

    // The time is when it arrives here: over Bluetooth Android sends a car's buttons with the time 0, every one of them.
    private fun press(code: Int) {
        val a = action(code) ?: return
        val t = SystemClock.uptimeMillis()
        if (a == keyCode && t - keyAt < TWICE) return // a car that sends one press twice
        keyAt = t
        keyCode = a
        presses++
        wheel = "${WORDS[a]} at ${java.text.SimpleDateFormat("h:mm:ss", java.util.Locale.US).format(java.util.Date())}"
        Log.i(ScouterService.TAG, "kiri: the wheel: ${WORDS[a]}, press $presses")
        val c = app ?: return
        if (resting) return when (a) {
            NEXT -> click(NEXT).also { newLesson(c) }
            BACK -> click(BACK).also { repeatLesson(c) }
            PAUSE, STOP -> {}
            else -> click(PLAY).also { play(c) }
        }
        when (a) {
            NEXT -> if (playing) next() else wakeUp(c)
            BACK -> if (playing) back() else wakeUp(c)
            PLAY -> if (!playing) wakeUp(c)
            PAUSE, STOP -> if (playing) click(PAUSE).also { pause() }
            else -> if (playing) click(PAUSE).also { pause() } else wakeUp(c)
        }
    }

    // Any button after a pause: on it goes, and what was asked is asked again.
    private fun wakeUp(c: Context) {
        click(PLAY)
        play(c)
    }

    // ---- a press is heard at once, whatever it leads to

    @Volatile var wheel = "" // the last button that came from the car, and when (the Sound sheet says it)
        private set
    private var presses = 0
    private var pool: SoundPool? = null
    private val clicks = HashMap<Int, Pair<Int, Float>>()

    private fun loadClicks(c: Context) {
        if (pool != null || !KiriBook.ready) return
        val p = SoundPool.Builder().setMaxStreams(3).setAudioAttributes(attrs).build()
        pool = p
        var ready = 0
        p.setOnLoadCompleteListener { _, _, status -> if (status == 0 && ++ready == 3) Log.i(ScouterService.TAG, "kiri: the buttons can be heard") }
        for ((a, name) in listOf(NEXT to "tap_next", BACK to "tap_back", PLAY to "tap_play")) {
            val s = KiriBook.sfx[name] ?: continue
            runCatching { c.assets.openFd("kiri/${s.file}").use { clicks[a] = p.load(it, 1) to s.gain.coerceAtMost(1f) } }
                .onFailure { Log.w(ScouterService.TAG, "kiri: $name cannot be loaded: ${it.message}") }
        }
    }

    fun click(a: Int) {
        app?.let { loadClicks(it) }
        val (id, gain) = clicks[if (a == NEXT || a == BACK) a else PLAY] ?: return
        pool?.play(id, gain, gain, 1, 0, 1f)
    }

    // ---- what is heard, ten times a second

    private val tick = object : Runnable {
        override fun run() {
            if (!playing) return
            main.postDelayed(this, 100)
            val d = drive ?: return
            settle()
            if (jump >= 0) return
            if (d.host == null) d.hears(position)
            if (d.host == null) d.parts.firstOrNull { it > position && it < position + 0.25 }?.let { if (comeback(d, it, false)) return }
            val i = d.cueAt(position)
            if (i == last) return
            if (speed != 1f && i != replay) speed = 1f
            val seen = if (i > last && i - last < 4) last + 1 else i
            for (k in seen..i) d.cues.getOrNull(k)?.let { count(d, it, k) }
            last = i
            show()
            // a question was asked: the bell, and it waits
            val c = app ?: return
            if (d.host != null || d.deaf || ear == null || !KiriState.waits || !mayHear(c)) return
            val a = (seen..i).firstOrNull { k -> d.cues[k].text == KiriDrive.OPEN || d.cues[k].text == KiriDrive.YOURS && d.cues.getOrNull(k - 1)?.text == KiriDrive.OPEN }
                ?.let { d.askAt(it) } ?: return
            fresh()
            bell(d, a)
        }
    }

    private fun count(d: KiriDrive, c: KiriDrive.Cue, i: Int) {
        if (c.key != null && d.lesson != KiriDrive.SINGS) KiriState.heard(c.key)
        if (c.text == KiriDrive.CAPSULE) d.prize?.let { KiriState.won(it) }
        if (c.mode == KiriDrive.FACT) d.fact?.let { KiriState.told(it) }
        if (i % 12 == 11) KiriState.save()
    }

    private fun finished(d: KiriDrive) {
        KiriState.finished(d)
        forget()
        Log.i(ScouterService.TAG, "kiri: drive ${d.n} finished: ${d.title}")
        show()
    }

    private fun changed() {
        if (Looper.myLooper() == Looper.getMainLooper()) onChange?.invoke() else main.post { onChange?.invoke() }
    }

    // ---- sounds: decoded a little ahead, dropped a little behind

    private fun load(c: Context) {
        val me = Thread.currentThread()
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        try {
            loading = true
            changed()
            val t0 = SystemClock.elapsedRealtime()
            KiriBook.load(c)
            main.post { loadClicks(c) }
            val four = Executors.newFixedThreadPool(4)
            try {
                val todo = KiriBook.loops.values.filter { it.name !in loops }
                four.invokeAll(todo.map { s -> Callable { loops.put(s.name, decode(c, s, false)) } }).forEach { it.get() }
            } finally {
                four.shutdownNow()
            }
            KiriBook.sfx["fire"]?.let { if (it.file !in pcm) pcm[it.file] = decode(c, it, false) }
            Log.i(ScouterService.TAG, "kiri: the music is ready in ${SystemClock.elapsedRealtime() - t0} ms")
            loading = false
            while (loader === me) {
                var d = drive
                if (d == null) {
                    if (!playing) { // resting
                        synchronized(wakeLoader) { wakeLoader.wait(2000) }
                        continue
                    }
                    d = roll(KiriState.drives + 1, wanted)
                    wanted = AUTO
                    drive = d
                    tell(d)
                    main.post { show() }
                }
                // The next drive, once this one's last lines run: this one counts by then.
                if (d.host == null && !d.last && next == null && pos > ((d.seconds - 8) * RATE).toLong()) {
                    KiriState.finished(d)
                    val n = roll(d.n + 1)
                    tell(n)
                    if (drive === d) next = n
                }
                if (!fetch(c, d)) synchronized(wakeLoader) { wakeLoader.wait(if (playing) 200 else 2000) }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            Log.e(ScouterService.TAG, "kiri: loading failed", e)
            problem = "The sounds could not be read: ${e.message}"
            main.post { pause() }
        } finally {
            loading = false
            if (loader === me) loader = null
            changed()
        }
    }

    private fun tell(d: KiriDrive) {
        Log.i(ScouterService.TAG, "kiri: drive ${d.n} \"${d.title}\", ${d.cues.size} lines, ${d.seconds.toInt()} s, ${d.missing} missing")
    }

    // The nearest sound that is not there yet. False: all there (and the far ones dropped).
    private fun fetch(c: Context, d: KiriDrive): Boolean {
        val at = jump.let { if (it >= 0) it else pos }
        val keep = HashSet<String>()
        KiriBook.sfx["fire"]?.let { keep += it.file }
        var want: KiriDrive.Event? = null
        for (e in d.events) {
            if (e.from > at + AHEAD) break
            if (e.to < at - BEHIND) continue
            keep += e.sound.file
            if (want == null && e.to >= at && e.sound.file !in pcm) want = e
        }
        if (want == null) want = d.events.firstOrNull { it.to >= at - BEHIND && it.to < at && it.sound.file !in pcm }
        d.host?.let { h -> // where it goes back to
            val back = ((asking?.let { h.cues[it.line].at } ?: h.signOff) * RATE).toLong()
            for (e in h.events) if (e.from < back + AHEAD && e.to > back - BEHIND) {
                keep += e.sound.file
                if (want == null && e.to >= back && e.sound.file !in pcm) want = e
            }
        }
        next?.let { n ->
            for (e in n.events) {
                if (e.from > AHEAD) break
                keep += e.sound.file
                if (want == null && e.sound.file !in pcm) want = e
            }
        }
        val e = want
        if (e == null) {
            pcm.keys.retainAll(keep)
            return false
        }
        pcm[e.sound.file] = try {
            decode(c, e.sound, e.voice)
        } catch (x: Exception) { // one line lost is better than a show that stops
            Log.w(ScouterService.TAG, "kiri: ${e.sound.name} cannot be decoded: ${x.message}")
            Pcm(ShortArray(0), 1, null)
        }
        return true
    }

    private fun decode(c: Context, s: KiriSound, voice: Boolean): Pcm {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            c.assets.openFd("kiri/${s.file}").use { ex.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            val format = ex.getTrackFormat(0)
            ex.selectTrack(0)
            val dec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var out = ShortArray(((s.seconds + 0.3) * RATE).toInt() * channels)
            var n = 0
            val info = MediaCodec.BufferInfo()
            var fed = false
            var idle = 0
            while (true) {
                if (!fed) {
                    val i = dec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val size = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            fed = true
                        } else {
                            dec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    channels = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    idle = 0
                    val b = dec.getOutputBuffer(o)!!
                    b.position(info.offset).limit(info.offset + info.size)
                    val sb = b.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val k = sb.remaining()
                    if (n + k > out.size) out = out.copyOf(max(n + k, out.size * 3 / 2))
                    sb.get(out, n, k)
                    n += k
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (++idle > 400) error("the decoder does not answer")
            }
            val x = out.copyOf(n)
            return Pcm(x, channels, if (voice) loudness(x, channels, s.gain) else null)
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            ex.release()
        }
    }

    // The loudness (RMS over 80 ms, smoothed over 120 ms) every 10 ms, from 60 ms before the sound to 60 ms after it.
    private fun loudness(x: ShortArray, ch: Int, gain: Float): FloatArray {
        val hops = x.size / ch / HOP + 1
        val e = FloatArray(hops) { h ->
            var sum = 0.0
            var k = 0
            var i = h * HOP * ch
            while (i < min((h + 1) * HOP * ch, x.size)) {
                val v = x[i] / 32768.0
                sum += v * v
                k++
                i += 16 * ch
            }
            if (k == 0) 0f else (sum / k).toFloat()
        }
        val rms = FloatArray(hops) { h -> sqrt((max(h - 4, 0) until min(h + 4, hops)).sumOf { e[it].toDouble() } / 8).toFloat() * gain }
        return FloatArray(hops + 12) { i -> (i - 12..i).sumOf { (rms.getOrNull(it) ?: 0f).toDouble() }.toFloat() / 13 }
    }

    // ---- the mix

    private fun mix() {
        val me = Thread.currentThread()
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val shape = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val least = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        var track: AudioTrack? = null
        try {
            val tr = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(shape).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(least * 3 / 2, RATE / 10 * 4)).build() // half as much again: for the faster paces
            track = tr
            val names = ArrayList<String>()
            val bus = FloatArray(BLOCK * 2)
            val out = ShortArray(BLOCK * 2)
            var written = 0L
            var pace = 1f
            var rise = 0 // blocks of fading in left: 2, 1, 0
            var open = 0 // events before this one are over for good (until a jump)
            var of: KiriDrive? = null
            var held: KiriDrive? = null // waits before its last line for the review
            tr.play()
            while (mixer === me && playing) {
                val (d, to) = synchronized(lock) { drive to jump }
                if (d == null || loading || loops.size < KiriBook.loops.size) {
                    Thread.sleep(20)
                    continue
                }
                if (names.isEmpty()) names += KiriBook.loops.keys
                val was = of
                of = d
                if (was !== d && to < 0) open = 0
                if (to >= 0) held = null
                if (d.host == null && to < 0 && !d.reviewed && d.signOff > 0 && pos >= (d.signOff * RATE).toLong()) {
                    d.reviewed = true
                    held = d
                    main.post { review(d) }
                }
                if (held === d) {
                    Thread.sleep(5)
                    continue
                }
                if (d.host != null && to < 0 && pos >= (d.seconds * RATE).toLong()) {
                    if (!d.over) {
                        d.over = true
                        main.post { asideOver(d) }
                    }
                    Thread.sleep(5)
                    continue
                }
                if (to < 0 && pos >= (d.seconds * RATE).toLong()) { // into the next drive, on the next sample
                    if (d.last) {
                        while (tr.playbackHeadPosition.toLong() and 0xffffffffL < written && playing) Thread.sleep(20) // the last of it is heard
                        main.post { rest(d) }
                        break
                    }
                    val n = next
                    if (n == null) {
                        Thread.sleep(10)
                        continue
                    }
                    synchronized(lock) {
                        if (drive === d && jump < 0) { // else a button was faster
                            drive = n
                            next = null
                            pos = 0
                            floor = 0
                            main.post { finished(d) }
                        }
                    }
                    continue
                }
                if (to < 0 && !there(d, open, pos)) {
                    Thread.sleep(5)
                    rise = 2
                    continue
                }
                val want = speed * tempo
                if (want != pace) {
                    pace = want
                    runCatching { tr.playbackParams = PlaybackParams().setSpeed(want).setPitch(1f) }
                        .onSuccess { Log.i(ScouterService.TAG, "kiri: the pace is $want") }
                        .onFailure { Log.w(ScouterService.TAG, "kiri: no pace of $want: ${it.message}") }
                }
                val x = if (to >= 0) was else d // a jump: the old place fades out first
                if (x != null && (to < 0 || there(x, open, pos))) {
                    open = render(x, pos, open, names, bus)
                    for (i in 0 until BLOCK) { // out on a jump, in after one
                        val f = (if (to >= 0) 1f - i / BLOCK.toFloat() else 1f) * (if (rise > 0) ((2 - rise) * BLOCK + i) / (2f * BLOCK) else 1f)
                        out[2 * i] = squash(bus[2 * i] * f)
                        out[2 * i + 1] = squash(bus[2 * i + 1] * f)
                    }
                    if (rise > 0) rise--
                    val k = tr.write(out, 0, out.size)
                    if (k < 0) error("the sound output failed ($k)")
                    written += BLOCK
                    pos += BLOCK
                }
                if (to >= 0) {
                    pos = to
                    floor = to
                    open = 0
                    rise = 2
                    if (jump == to) jump = -1
                }
                queued = max(written - (tr.playbackHeadPosition.toLong() and 0xffffffffL), 0L)
            }
            tr.pause()
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            Log.e(ScouterService.TAG, "kiri: the player stopped", e)
            problem = "The sound stopped: ${e.message}"
            main.post { pause() }
        } finally {
            track?.release()
            // Paused: the jump to the line's start is taken here, as nothing mixes now.
            val to = jump
            if (to >= 0) {
                pos = to
                floor = to
                if (jump == to) jump = -1
            }
            queued = 0
            if (mixer === me) mixer = null
            main.post { if (playing) startMixer() }
        }
    }

    private fun there(d: KiriDrive, from: Int, at: Long): Boolean {
        for (i in from until d.events.size) {
            val e = d.events[i]
            if (e.from >= at + BLOCK) break
            if (e.to > at && e.sound.file !in pcm) return false
        }
        return true
    }

    // Beyond 0.7 the peaks are bent, not cut.
    private fun squash(v: Float): Short {
        val a = abs(v)
        val y = if (a > 0.7f) 0.7f + 0.2f * tanh((a - 0.7f) / 0.2f) else a
        return ((if (v < 0) -y else y) * 32767f).toInt().toShort()
    }

    // One block into [bus]; returns the first event that may still sound.
    private fun render(d: KiriDrive, at: Long, from: Int, names: List<String>, bus: FloatArray): Int {
        bus.fill(0f)
        val t0 = at.toDouble() / RATE
        val t1 = (at + BLOCK).toDouble() / RATE
        // the voices' loudness now: the music bows to it
        var first = from
        var voice0 = 0f
        var voice1 = 0f
        for (i in from until d.events.size) {
            val e = d.events[i]
            if (e.from > at + BLOCK + 8 * HOP) break
            if (e.to + 8 * HOP < at) {
                if (i == first) first++
                continue
            }
            val env = pcm[e.sound.file]?.env ?: continue
            val h = ((at - e.from) / HOP).toInt() + 6
            voice0 = max(voice0, (env.getOrNull(h) ?: 0f) * e.gain)
            voice1 = max(voice1, (env.getOrNull(h + 1) ?: 0f) * e.gain)
        }
        val bow0 = bed / (1f + BOW * voice0)
        val bow1 = bed / (1f + BOW * voice1)
        val round = KiriBook.loopFrames
        for (name in names) {
            val p = loops[name] ?: continue
            val g = (KiriBook.loops[name]?.gain ?: 1f) / 32768f
            val a = d.layer(name, t0) * bow0 * g
            val b = d.layer(name, t1) * bow1 * g
            if (a > 0f || b > 0f) add(p, (at % round).toInt(), round, a, b, 0.5f, 0.5f, 0, bus)
        }
        val f0 = d.fire(t0)
        val f1 = d.fire(t1)
        if (f0 > 0f || f1 > 0f) KiriBook.sfx["fire"]?.let { s ->
            val p = pcm[s.file]
            if (p != null && p.frames > 0) add(p, (at % p.frames).toInt(), p.frames, f0 * bow0 * s.gain / 32768f, f1 * bow1 * s.gain / 32768f, 0.5f, 0.5f, 0, bus)
        }
        for (i in first until d.events.size) {
            val e = d.events[i]
            if (e.from >= at + BLOCK) break
            val p = pcm[e.sound.file] ?: continue
            val skip = (at - e.from).toInt()
            if (skip >= p.frames) continue
            val g = e.gain * e.sound.gain / 32768f
            val angle = (e.pan + 1) * PI / 4
            add(p, max(skip, 0), 0, g, g, cos(angle).toFloat(), sin(angle).toFloat(), max(-skip, 0), bus)
        }
        return first
    }

    // Adds a sound from frame [at] (round > 0: looping there), its loudness going from [a] to [b] over the block.
    private fun add(p: Pcm, at: Int, round: Int, a: Float, b: Float, left: Float, right: Float, start: Int, bus: FloatArray) {
        val x = p.x
        val stereo = p.channels == 2
        val l = if (stereo) 1f else left * 1.414f
        val r = if (stereo) 1f else right * 1.414f
        var k = at
        for (i in start until BLOCK) {
            if (round > 0 && k >= round) k -= round
            if (k >= p.frames) {
                if (round > 0) {
                    k++
                    continue
                }
                break
            }
            val g = a + (b - a) * i / BLOCK
            if (stereo) {
                bus[2 * i] += x[2 * k] * g
                bus[2 * i + 1] += x[2 * k + 1] * g
            } else {
                val v = x[k] * g
                bus[2 * i] += v * l
                bus[2 * i + 1] += v * r
            }
            k++
        }
    }

    // ---- Android: the sound's focus, the media session, the headphones pulled out

    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    private fun takeFocus(c: Context): Boolean {
        if (focus != null) return true
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        resume = false
                        pause()
                        dropFocus()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (playing) pause(again = true)
                    AudioManager.AUDIOFOCUS_GAIN -> if (resume) app?.let { play(it) }
                }
            }, main).build()
        if (c.getSystemService(AudioManager::class.java).requestAudioFocus(f) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        focus = f
        return true
    }

    private fun dropFocus() {
        val f = focus ?: return
        focus = null
        app?.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(f)
    }

    fun token(): MediaSession.Token? = session?.sessionToken

    private fun openSession(c: Context) {
        if (session != null) return
        val s = MediaSession(c, "Radio Kiri")
        s.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(intent: Intent): Boolean {
                val e: KeyEvent = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)) ?: return false
                if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) press(e.keyCode)
                return true
            }

            override fun onSkipToNext() = press(KeyEvent.KEYCODE_MEDIA_NEXT)
            override fun onSkipToPrevious() = press(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            override fun onFastForward() = press(KeyEvent.KEYCODE_MEDIA_NEXT)
            override fun onRewind() = press(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            override fun onPlay() = press(KeyEvent.KEYCODE_MEDIA_PLAY)
            override fun onPause() = press(KeyEvent.KEYCODE_MEDIA_PAUSE)
            override fun onStop() = press(KeyEvent.KEYCODE_MEDIA_STOP)
        }, main)
        s.isActive = true
        session = s
    }

    // The car's screen at a glance: what is said or to be said, and what to do. A question never shows its answer. With "Ears
    // only" it is just the lesson's name.
    private fun glance(): Pair<String, String> {
        val d = drive ?: return if (resting) "Next: new lesson" to "Play: more. Back: lesson again" else "Radio Kiri" to "Japanese for the road"
        val name = onAir?.title ?: d.title
        if (!playing) return name to "Paused"
        if (!KiriState.words || !KiriBook.ready) return name to "Radio Kiri"
        val c = cue ?: return name to "Radio Kiri"
        val a = asking.takeIf { d.host != null }
        val show = (if (a != null && c.mode != KiriDrive.FIX) (aim ?: a.piece)?.let { "${a.key}/$it" } ?: a.key else c.show)
            ?: if (c.mode == KiriDrive.LISTEN) d.cueAt(position).let { i -> (i downTo max(i - 6, 0)).firstNotNullOfOrNull { d.cues[it].show } } else null // it stays up while the cat talks about it
        val p = KiriBook.phrases[show?.substringBefore('/').orEmpty()]
        val part = show?.substringAfter('/', "")?.toIntOrNull()?.let { p?.parts?.getOrNull(it) }
        val sounds = part?.read ?: p?.read.orEmpty()
        val en = part?.en ?: p?.en.orEmpty()
        return when {
            c.mode == KiriDrive.FACT -> d.fact.orEmpty() to "A true story"
            c.mode == KiriDrive.SUM -> "+${(onAir ?: d).earned} points" to name
            p == null || c.mode == KiriDrive.FOUND -> name to "Radio Kiri"
            c.mode == KiriDrive.GRADE -> score.let { if (it == null) "Nothing heard" to "Radio Kiri" else "${"★".repeat(stars)} ${it.sum} of 100" to en }
            c.mode == KiriDrive.FIX -> sounds to en
            a != null -> {
                val what = if (aim != null || a.mode == KiriDrive.TURN || a.mode == KiriDrive.SLOWLY) sounds else if (a.mode == KiriDrive.MEAN) "$sounds = ?" else "\"${en.trimEnd('.')}\" = ?"
                what to if (c.mode == KiriDrive.HOLD) "Press Next, then say it" else if (c.mode == KiriDrive.SPEAK) "Say it now!" else "Your turn is next"
            }
            c.mode == KiriDrive.MEAN -> "$sounds = ?" to "In English?"
            c.mode == KiriDrive.QUIZ || c.mode == KiriDrive.HOW -> "\"${en.trimEnd('.')}\" = ?" to "In Japanese?"
            else -> sounds to if (c.text == KiriDrive.YOURS) "Your turn: $en" else en
        }
    }

    // Who is on the car's screen: Ren, or Hana in her lessons, in front of the moon.
    private val covers = HashMap<Boolean, Bitmap>()

    private fun cover(c: Context, hana: Boolean): Bitmap = covers.getOrPut(hana) {
        val n = 320
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val v = Canvas(b)
        v.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 0f, n.toFloat(), 0xFF1B1B4B.toInt(), 0xFF5A2A5E.toInt(), Shader.TileMode.CLAMP) })
        v.drawCircle(n * 0.24f, n * 0.24f, n * 0.15f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFEDC2.toInt() })
        fun put(id: Int, x: Float, w: Float, h: Float) = c.getDrawable(id)?.let {
            it.setBounds((x - w / 2).toInt(), (n - h).toInt(), (x + w / 2).toInt(), n)
            it.draw(v)
        }
        put(if (hana) R.drawable.kiri_hana else R.drawable.kiri_ren, n * 0.46f, n * 0.86f * 240 / 270, n * 0.86f)
        put(R.drawable.kiri_cat, n * 0.82f, n * 0.36f, n * 0.36f)
        b
    }

    private var card: List<Any>? = null // what the car shows now: sent again only when it changes

    // The car's and the lock screen's now-playing card, and the page.
    private fun show() {
        val s = session
        if (s != null) {
            val d = drive
            val (title, about) = glance()
            val hana = onAir?.hana == true
            val long = ((d?.seconds ?: 0.0) * 1000).toLong()
            val shown = listOf<Any>(s, title, about, hana, long)
            if (shown != card) {
                card = shown
                val b = MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, about)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, onAir?.title ?: "Radio Kiri")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, long)
                app?.let { c -> runCatching { cover(c, hana) }.onSuccess { b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                s.setMetadata(b.build())
                if (BuildConfig.DEBUG) Log.i(ScouterService.TAG, "kiri: the car shows: $title | $about")
            }
            s.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_FAST_FORWARD or
                    PlaybackState.ACTION_REWIND or PlaybackState.ACTION_STOP)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, (now() * 1000).toLong(), if (playing) speed * tempo else 0f).build())
        }
        changed()
    }
}

// Keeps Radio Kiri playing with the screen off; its notification is the player.
class KiriService : Service() {
    companion object {
        private const val CHANNEL = "kiri"
        private const val NOTE = 61
        @Volatile var alive = false
            private set
        @Volatile var hears = false // it may use the microphone with the screen off
            private set
    }

    // Headphones pulled out, or the car gone: quiet, not out loud.
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = KiriPlayer.pause()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Radio Kiri", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, KiriActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val style = Notification.MediaStyle()
        KiriPlayer.token()?.let { style.setMediaSession(it) }
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(Icon.createWithResource(this, R.drawable.ic_kiri_note)).setContentTitle("Radio Kiri")
            .setContentText("Japanese by ear, on to anime").setContentIntent(open).setStyle(style).setOngoing(true).build()
        val media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        for (type in if (KiriPlayer.mayHear(this)) listOf(media or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, media) else listOf(media)) try {
            startForeground(NOTE, note, type)
            alive = true
            hears = type != media
            return START_NOT_STICKY
        } catch (e: Exception) { // the microphone: only for a service started while Vox is in front
            Log.w(ScouterService.TAG, "kiri: Android did not let the player's service start (type $type): ${e.message}")
        }
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!KiriPlayer.playing) KiriPlayer.stop()
    }

    override fun onDestroy() {
        alive = false
        hears = false
        runCatching { unregisterReceiver(noisy) }
        super.onDestroy()
    }
}
