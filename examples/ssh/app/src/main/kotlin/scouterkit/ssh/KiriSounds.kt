package scouterkit.ssh

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
        "困 koma 貸 ka 菓 ka 歌 ka 歳 sai 災 sai 才 sai 財 sai 在 sai 際 sai 愛 ito 帽 po 負 ma 消 Co 勝 Co 者 Ca 東 to 療 ryo 五 ko 第 tai 同 to 女 Co 時 Ci 感 kan"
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
    fun score(near: Float, took: Double, beat: Double, after: Double): Score {
        val r = if (beat > 0) took / (beat + 0.25) else 1.0 // the detector leaves a bit of quiet around it
        val time = if (r < 0.55) (r - 0.25) / 0.3 else if (r > 1.5) (3 - r) / 1.5 else 1.0
        return Score((60 * ((near - 0.3f) / 0.7f).coerceIn(0f, 1f)).roundToInt(), (25 * time.coerceIn(0.0, 1.0)).roundToInt(), (15 * ((10 - after) / 7).coerceIn(0.0, 1.0)).roundToInt())
    }

    // The meaning, in English: one of its words, or something that sounds much like one (road noise clips short words).
    fun meant(words: List<String>, heard: String) = heard.split('\n').any { line ->
        val got = sound(line)
        means(words, line) || got.length in 2..14 && words.any { w -> sound(w).let { it.length >= 3 && near(it, got) >= 0.7f } }
    }

    // An English answer: any of the words that count (means, from the book) is enough.
    fun means(words: List<String>, heard: String): Boolean {
        val h = " " + heard.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}' ]"), " ").replace(Regex("\\s+"), " ").trim() + " "
        return words.any { h.contains(" $it") }
    }
}
