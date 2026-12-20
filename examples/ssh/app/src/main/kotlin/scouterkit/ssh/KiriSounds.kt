package scouterkit.ssh

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

// How near what was heard is to what was asked, by sound: 1 the same, 0 nothing alike. Tuned on 420 clips of English
// voices reading "oh mah chee" and the like: GOOD lets 95% of them pass in quiet, 92% in road noise, and 3% of English
// that has nothing to do with it; native speech scores 1. No Android in here: tools/kiri_sounds_test.kt checks it alone.
object KiriSounds {
    const val GREAT = 0.72f
    const val GOOD = 0.5f
    const val SECOND = 0.4f // good enough on the second try

    private const val KANA = "あ a い i う u え e お o か ka き ki く ku け ke こ ko が ka ぎ ki ぐ ku げ ke ご ko さ sa し Ci す su せ se そ so " +
        "ざ sa じ Ci ず su ぜ se ぞ so た ta ち Ci つ su て te と to だ ta ぢ Ci づ su で te ど to な na に ni ぬ nu ね ne の no " +
        "は ha ひ hi ふ hu へ he ほ ho ば pa び pi ぶ pu べ pe ぼ po ぱ pa ぴ pi ぷ pu ぺ pe ぽ po ま ma み mi む mu め me も mo " +
        "や ya ゆ yu よ yo ら ra り ri る ru れ re ろ ro わ wa を o ん n ぁ a ぃ i ぅ u ぇ e ぉ o ゃ ya ゅ yu ょ yo " +
        // the kanji of the phrases, and what the model writes instead of them
        "待 ma 少 Co 々 Co 大 tai 丈 Co 夫 pu 申 mo 訳 wake 一 iCi 度 to 願 neka 致 ita 御 o 下 kuta 座 sa 著 Co 書 Co 情 Co 住 Cu 所 Co 体 tai " +
        "調 Co 台 tai 打 ta 段 ta 前 mae 日 ni 他 ta 言 i 回 kai 条 Co 道 to 早 haya 使 sai 町 maCi 街 maCi 正 Co 小 Co 将 Co 賞 Co 証 Co 章 Co " +
        "上 Co 畏 kaCiko"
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
