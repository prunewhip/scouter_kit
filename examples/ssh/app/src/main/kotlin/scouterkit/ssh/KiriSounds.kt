package scouterkit.ssh

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// How near what was heard is to what was asked, by sound: 1 the same, 0 nothing alike. Tuned on 420 clips of English
// voices reading "oh mah chee" and the like: GOOD lets 95% of them pass in quiet, 92% in road noise, and 3% of English
// that has nothing to do with it; native speech scores 1. No Android in here: tools/kiri_sounds_test.kt checks it alone.
object KiriSounds {
    const val GREAT = 0.72f
    const val GOOD = 0.5f
    const val PART = 0.4f // and of a whole phrase every piece has to be there: else half of one passes every second time
    const val BIT = 0.2f // and something of every bit of it
    const val CLEAR = 0.6f // a piece below this could be clearer

    private const val KANA = "あ a い i う u え e お o か ka き ki く ku け ke こ ko が ka ぎ ki ぐ ku げ ke ご ko さ sa し Ci す su せ se そ so " +
        "ざ sa じ Ci ず su ぜ se ぞ so た ta ち Ci つ su て te と to だ ta ぢ Ci づ su で te ど to な na に ni ぬ nu ね ne の no " +
        "は ha ひ hi ふ hu へ he ほ ho ば pa び pi ぶ pu べ pe ぼ po ぱ pa ぴ pi ぷ pu ぺ pe ぽ po ま ma み mi む mu め me も mo " +
        "や ya ゆ yu よ yo ら ra り ri る ru れ re ろ ro わ wa を o ん n ぁ a ぃ i ぅ u ぇ e ぉ o ゃ ya ゅ yu ょ yo " +
        // the kanji of the phrases, and what the model writes instead of them
        "待 ma 少 Co 々 Co 大 tai 丈 Co 夫 pu 申 mo 訳 wake 一 iCi 度 to 願 neka 致 ita 御 o 下 kuta 座 sa 著 Co 書 Co 情 Co 住 Cu 所 Co 体 tai " +
        "調 Co 台 tai 打 ta 段 ta 前 mae 日 ni 他 ta 言 i 回 kai 条 Co 道 to 早 haya 使 sai 町 maCi 街 maCi 正 Co 小 Co 将 Co 賞 Co 証 Co 章 Co " +
        "上 Co 畏 kaCiko 達 ta 成 se 多 ta " +
        "困 koma 貸 ka 菓 ka 歌 ka 歳 sai 災 sai 才 sai 財 sai 在 sai 際 sai 愛 ito 帽 po 負 ma 消 Co 勝 Co 者 Ca 東 to 療 ryo 五 ko 第 tai 同 to 女 Co 時 Ci 感 kan " +
        "猫 neko 根 ne 魚 sakana 肴 sakana 坂 saka 中 naka 食 ta 美 o 味 i 客 kyaku 脚 kyaku 様 sama 侍 samurai 寒 samu 来 ki 着 ki 切 ki 聞 ki 茶 Ca 飲 no 呑 no 熱 asu 暑 asu 厚 asu 水 misu 見 mi 安 an 心 Cin 信 Cin 居 i 有 a 今 ima 本 hon 当 to 免 men 勿 moCi 論 ron"
    private val kana: Map<Char, String> = KANA.split(" ").chunked(2).associate { it[0][0] to it[1] }

    // English spelling to the same rough sounds, in this order. C: sh, ch and j, all one.
    private val latin = listOf("tch" to "C", "sch" to "C", "sh" to "C", "ch" to "C", "zh" to "C", "j" to "C", "tion" to "Con", "igh" to "ai", "who" to "hu",
        "wh" to "w", "th" to "t", "ph" to "h", "ck" to "k", "qu" to "k", "ts" to "s", "ce" to "se", "ci" to "si", "cy" to "si", "ee" to "i", "ea" to "i",
        "oo" to "u", "ou" to "u", "ow" to "o", "ay" to "e", "ey" to "e", "c" to "k", "q" to "k", "x" to "s", "g" to "k", "z" to "s", "d" to "t",
        "b" to "p", "v" to "p", "f" to "h", "l" to "r")
    private val breath = Regex("(?<=[aiueo])h")
    private val drawl = Regex("(?<=[aiueo])r(?![aiueo])") // "mar" is how it writes "mah"
    private val why = Regex("y(?![aiueo])")
    private val glide = Regex("(?<=[Cskthpmr])i(?=y[auo])")
    private val twice = Regex("(.)\\1+")

    private fun letters(s: String): String {
        var x = s
        for ((a, b) in latin) x = x.replace(a, b)
        return x.replace(breath, "").replace(drawl, "").replace(why, "i")
    }

    fun sound(text: String): String {
        val out = StringBuilder()
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) out.append(letters(word.toString()))
            word.setLength(0)
        }
        for (ch in Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)) {
            if (ch in 'a'..'z') {
                word.append(ch)
                continue
            }
            flush()
            val c = if (ch in 'ァ'..'ヶ') ch - 0x60 else ch
            if (c == 'っ' || c == 'ー') continue
            if (c in '\u3040'..'\u30ff' || c in '\u4e00'..'\u9fff' || c == '々') out.append(kana[c] ?: "?") // ?: a sound, which is not known
        }
        flush()
        return out.toString().replace(glide, "").replace("Cy", "C").replace(twice, "$1")
    }

    private const val VOWELS = "aiueo"
    private val alike: Map<String, Float> = HashMap<String, Float>().apply {
        for ((pair, cost) in listOf("Cs" to .25f, "Ct" to .5f, "st" to .6f, "sh" to .6f, "Ch" to .6f, "mn" to .3f, "tr" to .4f, "kt" to .6f, "hk" to .5f,
            "hp" to .5f, "pt" to .6f, "mp" to .5f, "nr" to .6f, "rw" to .5f, "yC" to .5f, "pw" to .5f, "wh" to .5f, "ys" to .6f, "yt" to .6f, "pk" to .7f)) {
            put(pair, cost)
            put(pair.reversed(), cost)
        }
    }
    private val near = setOf("ie", "ei", "uo", "ou", "ae", "ea", "ao", "oa", "au", "ua")

    private fun weight(c: Char) = when (c) {
        in VOWELS -> .35f
        'h' -> .25f
        'y', 'w' -> .4f
        else -> 1f
    }

    private fun swap(a: Char, b: Char): Float = when {
        a == b -> 0f
        a == '?' || b == '?' -> .5f * weight(if (a == '?') b else a)
        a in VOWELS && b in VOWELS -> if ("$a$b" in near) .2f else .3f
        a in VOWELS || b in VOWELS -> .9f
        else -> alike["$a$b"] ?: 1f
    }

    // Both as sound() gives them. What is said before and after costs little.
    fun near(want: String, got: String): Float {
        if (want.isEmpty() || got.isEmpty()) return 0f
        val edge = .35f
        var p = FloatArray(got.length + 1)
        for (j in got.indices) p[j + 1] = p[j] + edge * weight(got[j])
        for ((i, a) in want.withIndex()) {
            val q = FloatArray(got.length + 1)
            q[0] = p[0] + .8f * weight(a)
            val extra = if (i == want.length - 1) edge else .7f
            for ((j, b) in got.withIndex()) q[j + 1] = min(p[j] + swap(a, b), min(p[j + 1] + .8f * weight(a), q[j] + extra * weight(b)))
            p = q
        }
        return max(0f, 1f - p[got.length] / want.sumOf { weight(it).toDouble() }.toFloat())
    }

    fun grade(want: String, heard: String) = near(sound(want), sound(heard))

    // Half of a phrase, or something close to it: it counts, for half. parts: its longer pieces. Of 600 phrases said by
    // learners 95% come this far at least, of English and small talk 2%.
    fun close(want: String, parts: List<String>, heard: String) =
        grade(want, heard) >= GOOD || parts.any { p -> sound(p).let { it.length > 4 && near(it, sound(heard)) >= ALONE } }

    // How much of each piece of a phrase was there, from one way of laying what was heard along the whole of it. Tuned on
    // the same clips: with GOOD, PART and BIT together 8% of half phrases pass (48% without), and 92% of whole ones.
    fun shares(parts: List<String>, heard: String): List<Float> {
        val pieces = parts.map { sound(it) }
        val want = pieces.joinToString("")
        val got = sound(heard)
        if (got.isEmpty()) return pieces.map { 0f }
        val edge = .1f
        val cost = Array(want.length + 1) { FloatArray(got.length + 1) }
        val step = Array(want.length + 1) { CharArray(got.length + 1) }
        for (j in got.indices) {
            cost[0][j + 1] = cost[0][j] + edge * weight(got[j])
            step[0][j + 1] = '+'
        }
        for ((i, a) in want.withIndex()) {
            cost[i + 1][0] = cost[i][0] + .8f * weight(a)
            step[i + 1][0] = '-'
            val extra = if (i == want.length - 1) edge else .5f
            for ((j, b) in got.withIndex()) {
                val same = cost[i][j] + swap(a, b)
                val less = cost[i][j + 1] + .8f * weight(a)
                val more = cost[i + 1][j] + extra * weight(b)
                val best = min(same, min(less, more))
                cost[i + 1][j + 1] = best
                step[i + 1][j + 1] = if (less == best) '-' else if (more == best) '+' else '='
            }
        }
        val own = pieces.flatMapIndexed { n, p -> List(p.length) { n } }
        val lost = FloatArray(pieces.size)
        var i = want.length
        var j = got.length
        while (i > 0 || j > 0) when (step[i][j]) {
            '=' -> lost[own[i - 1]] += swap(want[--i], got[--j])
            '-' -> lost[own[i - 1]] += .8f * weight(want[--i])
            else -> j--
        }
        return pieces.mapIndexed { n, p -> if (p.isEmpty()) 1f else max(0f, 1f - lost[n] / p.sumOf { weight(it).toDouble() }.toFloat()) }
    }

    // What an answer is worth, out of a hundred: 60 for how close it was, 25 for the rhythm, 15 for how soon it came.
    class Score(val close: Int, val beat: Int, val quick: Int) {
        val sum = max(((close + beat + quick) / 10f).roundToInt() * 10, 10)
    }

    // near: 0 to 1. took, beat: how long it was, and how long it is on the beat (seconds; 0: an answer in English, there is
    // nothing to keep time with). after: how long after the bell it began.
    // fit: how well the rhythm of a whole phrase sat on Ren's (sway); a piece is too short for that: its length counts.
    fun score(near: Float, took: Double, beat: Double, after: Double, fit: Float? = null): Score {
        val r = if (beat > 0) took / (beat + 0.25) else 1.0 // the detector leaves a bit of quiet around it
        val time = if (fit != null) (fit - 0.5) / 0.26 else if (r < 0.55) (r - 0.25) / 0.3 else if (r > 1.5) (3 - r) / 1.5 else 1.0
        return Score((CLOSE * ((near - 0.3f) / 0.7f).coerceIn(0f, 1f)).roundToInt(), (RHYTHM * time.coerceIn(0.0, 1.0)).roundToInt(), (QUICK * ((12 - after) / 7).coerceIn(0.0, 1.0)).roundToInt())
    }

    const val ALONE = 0.6f // one piece of a phrase, where all of it was asked for
    const val NEARLY = 0.42f // a piece by itself: not right, but close
    const val CLOSE = 50
    const val RHYTHM = 35
    const val QUICK = 15

    // How loud it is from moment to moment: 0 to 24 dB, in steps of 20 ms. x: 16 kHz, without the low end.
    fun curve(x: FloatArray): FloatArray {
        val n = x.size / 320
        if (n < 3) return FloatArray(0)
        val e = FloatArray(n) { i ->
            var sum = 0.0
            for (k in i * 320 until (i + 1) * 320) sum += x[k] * x[k].toDouble()
            sqrt(sum / 320).toFloat() + 1e-9f
        }
        val top = e.sortedArray()[(0.95 * (n - 1)).toInt()]
        val d = FloatArray(n) { (20 * log10(e[it] / top) + 24).coerceIn(0f, 24f) }
        return FloatArray(n) { 0.25f * d[max(it - 1, 0)] + 0.5f * d[it] + 0.25f * d[min(it + 1, n - 1)] }
    }

    // How well the rhythm of got sits on that of ref (curves), and how much longer it took: both the loudness and the
    // moments where a sound begins, at the best tempo and offset. Sung with Ren's rhythm, or loosely so: 0.74 to 0.9;
    // only said: 0.3 to 0.6. Words do not matter, nor how late the car's speakers are.
    fun sway(ref: FloatArray, got: FloatArray): Pair<Float, Float> {
        var best = -1f
        var tempo = 1f
        if (ref.size < 10 || got.size < 10) return 0f to 1f
        val begins = starts(got)
        val from = starts(ref)
        for (k in -9..9) {
            val s = exp(k / 9.0 * ln(1.45)).toFloat()
            val m = (ref.size * s).toInt()
            fun scaled(x: FloatArray) = centred(FloatArray(m) { i ->
                val at = min(i / s, x.size - 1f)
                val j = min(at.toInt(), x.size - 2)
                x[j] + (x[j + 1] - x[j]) * (at - j)
            })
            val a = scaled(ref)
            val b = scaled(from)
            for (o in -15..max(got.size - m, 0) + 15) {
                if (min(o + m, got.size) - max(o, 0) < 0.7f * m) continue
                val c = (alike(a, got, o) + alike(b, begins, o)) / 2
                if (c > best) {
                    best = c
                    tempo = s
                }
            }
        }
        return best to tempo
    }

    private fun starts(x: FloatArray): FloatArray {
        val o = FloatArray(x.size) { if (it == 0 || it == x.size - 1) 0f else max(x[it + 1] - x[it - 1], 0f) }
        val w = FloatArray(9) { exp(-0.5 * ((it - 4) / 1.6) * ((it - 4) / 1.6)).toFloat() }
        val sum = w.sum()
        return FloatArray(x.size) { i -> w.indices.sumOf { k -> (w[k] * o.getOrElse(i + k - 4) { 0f }).toDouble() }.toFloat() / sum }
    }

    private fun centred(x: FloatArray): FloatArray {
        val mean = x.average().toFloat()
        val y = FloatArray(x.size) { x[it] - mean }
        val size = sqrt(y.sumOf { (it * it).toDouble() }).toFloat() + 1e-9f
        return FloatArray(x.size) { y[it] / size }
    }

    // a: centred, of size 1; the part of b that begins at o.
    private fun alike(a: FloatArray, b: FloatArray, o: Int): Float {
        var sum = 0f
        var squares = 0f
        var both = 0f
        for (i in a.indices) {
            val x = if (i + o in b.indices) b[i + o] else 0f
            sum += x
            squares += x * x
            both += x * a[i]
        }
        return both / (sqrt(max(squares - sum * sum / a.size, 0f)) + 1e-9f)
    }

    // The meaning, in English: one of its words, or something that sounds much like one (road noise clips short words).
    fun meant(words: List<String>, heard: String) = heard.split('\n').any { line ->
        val got = sound(line)
        means(words, line) || got.length in 2..14 && words.any { w -> sound(w).let { it.length >= 3 && near(it, got) >= 0.7f } }
    }

    // "I don't know", in so many words, taken out of what was heard: the rest may still be an answer ("I don't know, wait?").
    private val lost = Regex("\\b(i )?(really )?(dont|do not|cannot|\\w+'t) (know|remember|recall)( it| that| this)?\\b|\\b(i )?(dunno|forgot)( it)?\\b|\\b(i have |i've )?(got )?no (idea|clue)\\b|\\b(i'?m )?not sure\\b|\\b(i )?give up\\b|[わ分]かりません|知りません")
    private val lostByEar = listOf("アイドンノー", "アイドントノー", "ノーアイディア").map { sound(it) }

    fun withoutLost(heard: String) = heard.split('\n').joinToString("\n") { line ->
        val got = sound(line)
        val kana = line.any { it in 'ァ'..'ヶ' || it in 'ぁ'..'ん' }
        if (kana && lostByEar.any { abs(it.length - got.length) <= 2 && near(it, got) >= 0.8f }) "" else plain(line).replace(lost, " ").trim()
    }

    fun lost(heard: String) = withoutLost(heard) != heard.split('\n').joinToString("\n") { plain(it) }

    private fun plain(line: String) = line.replace('’', '\'').lowercase(Locale.ROOT).trim()

    // Only a sound made while thinking, or the beginning of an answer: no answer yet.
    private val filler = ("um umm uh uhh uhm hmm hm mm mmm mhm er erm ah oh eh so like well it it's its means mean is this that that's a the i i'm think maybe let me see all o and andmed armed him hen pm tim " + // the last ones: how the ear writes um and hmm
        "うん うーん ん んー んん え えー えっと あ あー あの は ふん む 変 変ん").split(" ").toSet()

    fun thinking(heard: String) = heard.isNotBlank() && heard.split('\n').all { line ->
        line.lowercase(Locale.ROOT).split(Regex("[^\\p{L}'ー]+")).filter { it.isNotEmpty() }.all { it in filler }
    }

    // An English answer: any of the words that count (means, from the book) is enough.
    fun means(words: List<String>, heard: String): Boolean {
        val h = " " + heard.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}' ]"), " ").replace(Regex("\\s+"), " ").trim() + " "
        return words.any { h.contains(" $it") }
    }
}
