package scouterkit.ssh

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

// Loud and quiet: how Listen hears a loud voice near the phone and a soft one across the room in the same minute.
// No Android in here (tools/LevelTest.kt runs it on a PC; tools/speech_eval.py holds the same sums and measures them on
// public recordings):
//   Room     the room's own quiet level, from the last half minute
//   Boost    what the speech detectors hear: louder in a quiet room, never so loud that a voice distorts
//   Tape     the last minute as recorded, to cut the phrases from
//   Phrases  the two detectors' phrases put together: nothing lost, nothing written twice
//   even     a phrase before the recognizer: only what it could not read is brought up
object Level {
    const val RATE = 16000
    const val BLOCK = 1600 // 100 ms: the microphone's blocks, and what levels are measured on

    fun db(rms: Double) = if (rms <= 1e-9) -100f else (20 * log10(rms)).toFloat().coerceAtLeast(-100f)

    fun rms(a: FloatArray, from: Int = 0, to: Int = a.size): Double {
        var s = 0.0
        for (i in from until to) s += a[i] * a[i]
        return if (to > from) sqrt(s / (to - from)) else 0.0
    }

    // Near full scale the sound bends instead of clipping hard.
    fun limit(x: Float): Float {
        val a = abs(x)
        return if (a <= 0.8f) x else Math.copySign(0.8f + 0.2f * tanh((a - 0.8f) / 0.2f), x)
    }

    // The automatic part of the boost: lifts a quiet room (its floor) to about -58 dBFS, at most +18 dB.
    fun autoGain(floorDb: Float) = (-58f - floorDb).coerceIn(0f, 18f)

    // The room's quiet level (dBFS): the 10th percentile of the last 30 s of 100 ms levels, so it follows a new room
    // both ways within half a minute, and people talking do not raise it. Digital silence (another app has the
    // microphone, a recording just starting) is no room at all and is left out: it once drove the level to -100 and the
    // boost to its most for minutes after.
    class Room(start: Float = -70f) {
        private val last = FloatArray(300)
        private var n = 0
        private var since = 0
        @Volatile var floor = start
            private set

        fun add(levelDb: Float): Float {
            if (levelDb <= -95f) return floor
            last[n % last.size] = levelDb
            n++
            since++
            val have = min(n, last.size)
            if (have >= 20 && since >= 10) { // once a second
                since = 0
                floor = percentile(last, have, 0.10).coerceIn(-100f, -20f)
            }
            return floor
        }
    }

    // The value a fraction p of the first n are under (between neighbours, as numpy's default).
    fun percentile(a: FloatArray, n: Int, p: Double): Float {
        if (n == 0) return 0f
        val s = a.copyOf(n).also { it.sort() }
        val at = p * (n - 1)
        val i = at.toInt()
        val f = (at - i).toFloat()
        return if (i + 1 < n) s[i] + (s[i + 1] - s[i]) * f else s[i]
    }

    // What the detectors hear, block by block: louder by boostDb, but a voice never above TOP. A loud voice in a quiet
    // room used to come out +18 dB over full scale, so bent that the detector missed whole sentences of it; now the
    // boost backs off within 10 ms and comes back 30 dB a second, in time for a soft reply.
    class Boost {
        private var held = -100f
        private var last = Float.NaN
        @Volatile var gainDb = 0f
            private set

        fun apply(block: FloatArray, n: Int, levelDb: Float, boostDb: Float, out: FloatArray) {
            if (n <= 0) return
            held = max(levelDb, held - BACK * n / RATE)
            val g = min(boostDb, max(0f, TOP - held))
            val a = 10f.pow((if (last.isNaN()) g else last) / 20f)
            val b = 10f.pow(g / 20f)
            val ramp = if (b > a) n else min(n, 160)
            for (i in 0 until n) out[i] = limit(block[i] * if (i < ramp) a + (b - a) * (i + 1) / ramp else b)
            last = g
            gainDb = g
        }

        companion object {
            const val TOP = -24f // dBFS, a block's level
            const val BACK = 30f // dB a second
        }
    }

    // A whole recording as the detectors would hear it (the hearing check's other settings).
    fun boosted(x: FloatArray, boostDb: Float): FloatArray {
        val out = FloatArray(x.size)
        val b = Boost()
        val from = FloatArray(BLOCK)
        val to = FloatArray(BLOCK)
        for (at in x.indices step BLOCK) {
            val n = min(BLOCK, x.size - at)
            System.arraycopy(x, at, from, 0, n)
            b.apply(from, n, db(rms(from, 0, n)), boostDb, to)
            System.arraycopy(to, 0, out, at, n)
        }
        return out
    }

    // The last `size` samples as recorded, by their position since the start.
    class Tape(val size: Int) {
        private val a = FloatArray(size)
        var total = 0L
            private set

        @Synchronized
        fun add(src: FloatArray, n: Int) {
            for (i in 0 until n) a[((total + i) % size).toInt()] = src[i]
            total += n
        }

        @Synchronized
        fun slice(from: Long, to: Long): FloatArray {
            val f = max(max(from, 0L), total - size + 1)
            val t = min(to, total)
            if (t <= f) return FloatArray(0)
            return FloatArray((t - f).toInt()) { a[((f + it) % size).toInt()] }
        }
    }

    // The phrases of the two detectors (the usual one, and the keener one for soft voices) as they end, in samples
    // since the start: what to write down, each moment once.
    //   - A phrase of the first detector goes out at once, with 0.25 s before it and 0.35 s after (it ends after more
    //     quiet than that, so soft last words are in it); where the keener one heard its beginning first, it begins there.
    //   - What only the keener one heard goes out as a quiet phrase: the part the first one did not cover, when at
    //     least 0.3 s of it rises above the room. (It used to go whole or not at all: a soft reply right after a loud
    //     voice was dropped with it, and a phrase the first detector was still in the middle of was written twice.)
    class Phrases(private val room: () -> Float, private val emit: (from: Long, to: Long, quiet: Boolean) -> Unit) {
        private val levels = FloatArray(1024) { -100f } // 100 ms each: the last 100 s
        private val mains = ArrayDeque<LongArray>() // the first detector's phrases, the last minute
        private val quiets = ArrayList<LongArray>() // the keener one's, waiting to be compared
        private var lastEnd = 0L // where the first detector's last phrase ended
        private var mainFrom = -1L // the phrase each is in now began about here
        private var keenFrom = -1L
        private var joinFrom = -1L // the keener one's beginning when the first one's phrase began

        // A block of n samples came (its level); total: all samples so far, with it.
        fun heard(total: Long, n: Int, levelDb: Float) {
            var p = (total - n) / BLOCK
            while (p <= (total - 1) / BLOCK) levels[(p++ % levels.size).toInt()] = levelDb
        }

        // What each detector does now (after the block went in, before its ended phrases are taken).
        fun speaking(total: Long, main: Boolean, keen: Boolean) {
            if (!keen) keenFrom = -1 else if (keenFrom < 0) keenFrom = max(0L, total - RATE / 2)
            if (!main) mainFrom = -1 else if (mainFrom < 0) {
                mainFrom = max(0L, total - RATE / 2)
                joinFrom = keenFrom
            }
        }

        private fun loud(block: Long) = levels[(block % levels.size).toInt()] >= room() + OVER

        // The first detector's phrase (its own start and end) ended.
        fun main(start: Long, end: Long, total: Long) {
            var a = start
            if (joinFrom in 0 until a) {
                // Its beginning, where the keener one was already hearing something above the room.
                val from = max(max(joinFrom, lastEnd), a - RATE * 5)
                var p = from / BLOCK
                while (p * BLOCK < a && !loud(p)) p++
                if (p * BLOCK < a) a = min(a, max(from, (p - 1) * BLOCK))
            }
            joinFrom = -1
            mains.addLast(longArrayOf(a, end))
            // Cut for its length (20 s), not at a pause: the next one begins right after.
            val after = if (end - start >= RATE * 39L / 2) BLOCK.toLong() else AFTER
            emit(max(max(a - BEFORE, lastEnd), 0L), min(end + after, total), false)
            lastEnd = end
        }

        fun keen(start: Long, end: Long) {
            quiets += longArrayOf(start, end)
        }

        // The quiet phrases that can be judged now: 1.5 s after they ended, and the first detector not in the middle of
        // a phrase that began before their end (at most 25 s are waited).
        fun settle(total: Long) {
            val it = quiets.iterator()
            while (it.hasNext()) {
                val q = it.next()
                val age = total - q[1]
                if (age < RATE * 3 / 2 || (mainFrom in 0 until q[1] && age < RATE * 25L)) continue
                it.remove()
                for (part in uncovered(q[0], q[1])) quietPart(part[0], part[1], total)
            }
            while (mains.isNotEmpty() && total - mains.first()[1] > RATE * 60L) mains.removeFirst()
        }

        private fun uncovered(from: Long, to: Long): List<LongArray> {
            var parts = listOf(longArrayOf(from, to))
            for (m in mains) parts = parts.flatMap { p ->
                if (m[1] <= p[0] || m[0] >= p[1]) listOf(p)
                else listOf(longArrayOf(p[0], m[0]), longArrayOf(m[1], p[1])).filter { it[1] > it[0] }
            }
            return parts
        }

        private fun quietPart(from: Long, to: Long, total: Long) {
            if (to - from < RATE * 6 / 10) return
            var first = -1L
            var last = -1L
            var n = 0
            var p = (from + BLOCK - 1) / BLOCK
            while ((p + 1) * BLOCK <= to) {
                if (loud(p)) {
                    if (first < 0) first = p
                    last = p
                    n++
                }
                p++
            }
            if (n < 3) return
            val a = max(from, first * BLOCK - BLOCK)
            val b = min(to, last * BLOCK + BLOCK * 2)
            // Room around it, without the first detector's words on either side.
            val before = mains.filter { it[1] <= a }.maxOfOrNull { it[1] } ?: 0L
            val after = mains.filter { it[0] >= b }.minOfOrNull { it[0] } ?: Long.MAX_VALUE
            emit(max(a - BEFORE, before), min(min(b + AFTER, after), total), true)
        }

        // Nobody speaks and nothing waits.
        val idle get() = mainFrom < 0 && keenFrom < 0 && quiets.isEmpty()

        // The detectors start again at this position.
        fun clear(total: Long) {
            mains.clear()
            quiets.clear()
            mainFrom = -1
            keenFrom = -1
            joinFrom = -1
            lastEnd = total
        }

        companion object {
            const val BEFORE = RATE / 4L
            const val AFTER = RATE * 35L / 100
            const val OVER = 7f // dB above the room: someone, not the room
        }
    }

    // ------------------------------------------------ a phrase before the recognizer

    private const val FRAME = 320 // 20 ms

    // The levels (dB) of a phrase's 20 ms frames, without the rumble under 100 Hz.
    private fun frames(x: FloatArray): FloatArray {
        val a = exp(-2 * Math.PI * 100 / RATE)
        var y = 0.0
        var before = 0.0
        return FloatArray(x.size / FRAME) { f ->
            var s = 0.0
            for (i in f * FRAME until (f + 1) * FRAME) {
                y = a * (y + x[i] - before)
                before = x[i].toDouble()
                s += y * y
            }
            (10 * log10(max(s / FRAME, 1e-10))).toFloat()
        }
    }

    private fun smooth(v: FloatArray, w: Int): FloatArray {
        val sum = DoubleArray(v.size + 1)
        for (i in v.indices) sum[i + 1] = sum[i] + v[i]
        return FloatArray(v.size) { i ->
            val lo = max(0, i - w)
            val hi = min(v.size, i + w + 1)
            ((sum[hi] - sum[lo]) / (hi - lo)).toFloat()
        }
    }

    // The phrase as the recognizer should get it. Parakeet's features have a floor (its log of the energy is cut off):
    // speech near it, a soft voice or the soft end of a phrase that began loud, loses the detail words are read from.
    // So a phrase whose loudest speech is under LOW comes up to LIFT (no further: the room's noise then stays under that
    // floor, which measured better than bringing it to full level), and parts of a phrase more than SPREAD under its
    // loudest speech come up to that. A phrase that needs neither is returned as it is (the same array).
    fun even(x: FloatArray): FloatArray {
        val lv = frames(x)
        if (lv.size < 10) return x
        // The speech around each moment: the loudest frame within a quarter second, so words keep their own shape.
        val env = FloatArray(lv.size) { i ->
            var m = -100f
            for (k in max(0, i - 12)..min(lv.size - 1, i + 12)) m = max(m, lv[k])
            m
        }
        val noise = percentile(lv, lv.size, 0.10)
        val top = percentile(env, env.size, 0.95)
        if (top < -90f) return x
        val base = if (top < LOW) LIFT - top else 0f
        val gain = FloatArray(lv.size) { i ->
            if (env[i] <= noise + 8f) Float.NaN else min(MOST, base + max(0f, top - env[i] - SPREAD))
        }
        if (base == 0f && gain.none { it >= 1f }) return x
        if (gain.all { it.isNaN() }) return x
        // Pauses: between their neighbours' gains, so the room's noise does not jump.
        var i = 0
        while (i < gain.size) {
            if (!gain[i].isNaN()) { i++; continue }
            var j = i
            while (j < gain.size && gain[j].isNaN()) j++
            val l = if (i > 0) gain[i - 1] else gain[j]
            val r = if (j < gain.size) gain[j] else l
            for (k in i until j) gain[k] = l + (r - l) * (k - i + 1) / (j - i + 1)
            i = j
        }
        val g = smooth(smooth(gain, 5), 5)
        // Each frame's gain at its middle, in a line between them.
        val out = FloatArray(x.size)
        for (k in x.indices) {
            val at = ((k - FRAME / 2f) / FRAME).coerceIn(0f, g.size - 1f)
            val f = at.toInt()
            val d = if (f + 1 < g.size) g[f] + (g[f + 1] - g[f]) * (at - f) else g[f]
            out[k] = limit(x[k] * exp(d * LN10_20))
        }
        return out
    }

    private const val LN10_20 = 0.11512925f
    const val LOW = -62f
    const val LIFT = -55f
    const val SPREAD = 12f
    const val MOST = 36f

    // Someone surely speaks in it: at least 0.4 s well above its own quiet moments. (Such a phrase read as nothing is
    // read once more, a little louder: int8 models return nothing for some phrases at one exact level.)
    fun clear(x: FloatArray): Boolean {
        val lv = frames(x)
        if (lv.size < 50) return false // under a second
        val noise = percentile(lv, lv.size, 0.10)
        return lv.count { it >= noise + 12f } >= 20
    }

    fun louder(x: FloatArray, times: Float) = FloatArray(x.size) { limit(x[it] * times) }
}
