// Loud and quiet speech (Level.kt) on made-up signals, against the numbers its port in speech_eval.py gives (its
// selftest checks the same ones: the two stay the same sums). Not part of the app: compiled on its own with Level.kt:
// kotlinc LevelTest.kt ../app/src/main/kotlin/scouterkit/ssh/{Level,Space}.kt -include-runtime -d t.jar && java -jar t.jar
// Also whether a download goes on the phone (Space.kt).
import scouterkit.ssh.Level
import scouterkit.ssh.Space
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

var failures = 0
fun check(what: String, ok: Boolean, got: Any? = "") {
    if (!ok) {
        println("FAIL $what: $got")
        failures++
    }
}

// Speech-like: two tones, 4 syllables a second, one level (dB) per second, over a faint noise.
fun voice(vararg dbs: Int): FloatArray {
    var seed = 12345L
    return FloatArray(dbs.size * 16000) { i ->
        seed = (seed * 1103515245 + 12345) and 0x7fffffff
        val noise = (seed.toDouble() / 0x7fffffff * 2 - 1) * 1e-4
        val t = i / 16000.0
        val env = max(0.0, sin(2 * PI * 4 * t))
        (10.0.pow(dbs[i / 16000] / 20.0) * env * (sin(2 * PI * 220 * t) + 0.5 * sin(2 * PI * 950 * t)) + noise).toFloat()
    }
}

fun levels(x: FloatArray) = (0 until x.size / 16000).map { Level.db(Level.rms(x, it * 16000, (it + 1) * 16000)) }

fun near(what: String, got: List<Float>, vararg want: Double) =
    check(what, got.size == want.size && got.zip(want.toList()).all { (g, w) -> abs(g - w) < 0.1 }, got)

fun main() {
    // A phrase before the recognizer: left alone unless a part of it could not be read.
    for (v in listOf(voice(-20, -20, -20, -20), voice(-50, -50, -50, -50), FloatArray(32000), FloatArray(100)))
        check("left alone", Level.even(v) === v)
    near("very soft", levels(Level.even(voice(-75, -75, -75, -75))), -58.81, -58.92, -58.87, -58.92)
    val both = voice(-20, -20, -55, -55)
    near("loud then soft, before", levels(both), -28.06, -28.06, -63.03, -63.04)
    near("loud then soft", levels(Level.even(both)), -28.06, -28.06, -41.33, -40.05)
    check("clear speech", Level.clear(both))
    check("too soft to be sure", !Level.clear(voice(-75, -75, -75, -75)))
    check("silence", !Level.clear(FloatArray(32000)))

    // The room: its quiet level under people talking, no digital silence, a new room within half a minute.
    val room = Level.Room()
    for (i in 0 until 600) room.add(if (i % 10 < 7) -30f else -66f)
    check("the room under talk", abs(room.floor + 66f) < 0.1f, room.floor)
    for (i in 0 until 600) room.add(-100f)
    check("no digital silence", abs(room.floor + 66f) < 0.1f, room.floor)
    for (i in 0 until 300) room.add(-48f)
    check("a louder room", abs(room.floor + 48f) < 0.1f, room.floor)
    for (i in 0 until 60) room.add(-72f)
    check("a quieter one", abs(room.floor + 72f) < 0.1f, room.floor)
    check("the boost for a room", Level.autoGain(-72f) == 14f && Level.autoGain(-90f) == 18f && Level.autoGain(-50f) == 0f)

    // What the detectors hear: a soft voice louder, a loud one as it is, and soft again soon after.
    val x = voice(-60, -20, -60, -60)
    val heard = Level.boosted(x, 24f)
    val lv = levels(heard)
    check("soft: +24 dB", abs(lv[0] - levels(x)[0] - 24f) < 0.5f, lv)
    check("loud: not bent", lv[1] < -20f && heard.all { abs(it) <= 1f }, lv)
    check("soft again within 1.3 s", abs(lv[3] - levels(x)[3] - 24f) < 0.5f, lv)

    // The two detectors' phrases put together. levels: (from s, to s, dB) over a room at -70; main, keen: what each heard.
    fun run(secs: Int, said: List<Triple<Double, Double, Int>>, main: List<Pair<Double, Double>>, keen: List<Pair<Double, Double>>): String {
        val out = ArrayList<String>()
        val p = Level.Phrases({ -70f }) { a, b, quiet -> out += "%.2f-%.2f%s".format(java.util.Locale.US, a / 16000.0, b / 16000.0, if (quiet) "q" else "") }
        for (k in 0 until secs * 10) {
            val total = (k + 1) * 1600L
            val now = total / 16000.0
            p.heard(total, 1600, said.firstOrNull { k / 10.0 >= it.first && k / 10.0 < it.second }?.third?.toFloat() ?: -70f)
            fun talks(list: List<Pair<Double, Double>>) = list.any { now >= it.first + 0.3 && now < it.second + 0.6 }
            p.speaking(total, talks(main), talks(keen))
            fun ended(e: Double) = e + 0.6 <= now && now < e + 0.7
            for ((a, b) in main) if (ended(b)) p.main((a * 16000).toLong(), (b * 16000).toLong(), total)
            for ((a, b) in keen) if (ended(b)) p.keen((a * 16000).toLong(), (b * 16000).toLong())
            p.settle(total)
        }
        return out.joinToString(" ")
    }
    val loud = Triple(2.0, 4.0, -30)
    fun phrases(what: String, got: String, want: String) = check(what, got == want, "$got, want $want")
    phrases("one voice, both heard it", run(8, listOf(loud), listOf(2.0 to 4.0), listOf(1.9 to 4.1)), "1.75-4.35")
    phrases("a soft reply right after", run(12, listOf(loud, Triple(4.5, 6.0, -55)), listOf(2.0 to 4.0), listOf(1.9 to 6.0)), "1.75-4.35 4.15-6.35q")
    phrases("begins soft, goes on loud", run(12, listOf(Triple(2.0, 3.5, -55), Triple(3.5, 6.0, -30)), listOf(3.5 to 6.0), listOf(2.0 to 6.1)), "1.65-6.35")
    phrases("only a soft voice", run(8, listOf(Triple(2.0, 4.0, -55)), emptyList(), listOf(2.0 to 4.0)), "1.75-4.35q")
    phrases("nobody, the room only", run(8, emptyList(), emptyList(), listOf(2.0 to 4.0)), "")
    phrases("still talking: not twice", run(14, listOf(Triple(2.0, 9.0, -30)), listOf(2.5 to 9.0), listOf(2.0 to 4.0, 4.7 to 9.0)), "1.65-9.35")

    // The tape: the last samples by their position.
    val tape = Level.Tape(1000)
    for (i in 0 until 30) tape.add(FloatArray(100) { (i * 100 + it).toFloat() }, 100)
    check("the tape", tape.slice(2500, 2503).toList() == listOf(2500f, 2501f, 2502f), tape.slice(2500, 2503).toList())
    check("too old", tape.slice(0, 1500).isEmpty() && tape.slice(2999, 5000).size == 1)

    // A download on a nearly full phone: the speech model goes on it, the 2.6B after it no more, the 1.2B does.
    check("room for the speech model", Space.lacking(661_835_310, 2_040_000_000) == null)
    check("room for the 1.2B", Space.lacking(695_755_488, 1_378_000_000) == null)
    val full = "the phone is too full: this needs 1.6 GB, 1.3 GB are free. Free up 716 MB and try again"
    check("none for the 2.6B", Space.lacking(1_593_894_944, 1_378_000_000) == full, Space.lacking(1_593_894_944, 1_378_000_000))
    check("a small file on a full phone", Space.lacking(6_000_000, 30_000_000) == null && Space.lacking(6_000_000, 10_000_000) != null)
    check("everything there already", Space.lacking(0, 0) == null)

    println(if (failures == 0) "ok" else "$failures failed")
    if (failures > 0) kotlin.system.exitProcess(1)
}
