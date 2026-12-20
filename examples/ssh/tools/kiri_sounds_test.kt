package scouterkit.ssh

import kotlin.math.abs
import kotlin.system.exitProcess

// KiriSounds against the scores it was tuned with: what was asked, what the speech model wrote, how near that is.
// kotlinc app/src/main/kotlin/scouterkit/ssh/KiriSounds.kt tools/kiri_sounds_test.kt -include-runtime -d t.jar && java -jar t.jar
private val measured = listOf(
    Triple("お待ちください。", "お待ください", 0.8550f),
    Triple("大丈夫です。", "体調ブーです", 1.0000f),
    Triple("申し訳ございません。", "k go", 0.2935f),
    Triple("もう一度お願いします。", "もう一度願がします", 0.9156f),
    Triple("お待ち", "o mahi", 0.7377f),
    Triple("ました", "ま日", 0.4864f),
    Triple("です", "this", 0.8222f),
    Triple("ください", "ふさい", 0.6409f),
    Triple("ください", "ふdaai", 0.6409f),
    Triple("もう一度", "もic一 do", 0.7895f),
    Triple("大丈夫", "daijo boo", 1.0000f),
    Triple("お待ち", "ま", 0.5541f),
    Triple("ください", "hudasai", 0.8864f),
    Triple("ました", "we come on move over", 0.0000f),
    Triple("お待ち", "omachchi", 1.0000f),
    Triple("ください", "please", 0.5091f),
    Triple("ございません", "うざいません", 0.8519f),
    Triple("少々", "ch shall", 0.4519f),
    Triple("もう一度", "mo each ch do", 0.8821f),
    Triple("申し訳ございません。", "mo she wake goesaias sin", 0.8749f),
    Triple("ください", "ださい", 0.7545f),
    Triple("いたしました", "i did humbly", 0.5021f),
    Triple("ください", "huaraii", 0.4943f),
    Triple("もう一度", "mo y chi do", 0.9411f),
    Triple("ください", "hudaaiai", 0.6818f),
    Triple("少々お待ちください。", "著書お待ちください", 1.0000f),
    Triple("お待たせいたしました。", "o mata say ta maha", 0.6939f),
    Triple("もう一度お願いします。", "moicchi the only guy sh mars", 0.7565f),
    Triple("大丈夫です。", "大ジ buddes", 0.9183f),
    Triple("もう一度お願いします。", "o each ch doone guy she mo", 0.7266f),
    Triple("かしこまり", "car chcoomari", 0.9289f),
    Triple("大丈夫", "大丈夫", 1.0000f),
    Triple("かしこまり", "kachi cori", 0.8400f),
    Triple("申し訳ございません。", "もしは経向ざません", 0.7957f),
    Triple("お待たせ", "o might taay", 0.7625f),
    Triple("ました", "ま日", 0.4864f),
    Triple("少々お待ちください。", "jo show or machiku dsaiai", 0.9464f),
    Triple("お待ち", "엄mar", 0.5541f),
    Triple("お願いします", "oh ney guy she must", 0.8349f),
    Triple("お待ち", "おま", 0.6459f),
    Triple("お待ちください。", "omachchi kuddaai", 0.8550f),
    Triple("少々", "zx", 0.4037f),
    Triple("です", "yes", 0.6741f),
    Triple("大丈夫", "daijibu", 0.9318f),
    Triple("ください", "hudaさ", 0.8227f),
    Triple("お待ちください。", "omomachi kaiai", 0.6708f),
    Triple("お待ち", "ま", 0.5541f),
    Triple("申し訳ございません。", "mo she w hego a maan", 0.7281f),
    Triple("大丈夫です。", "it's all right", 0.4454f),
    Triple("少々", "zhou shou", 0.8519f),
    Triple("お待たせいたしました。", "thank you for waiting", 0.3778f),
    Triple("お願いします", "おomeカします", 0.9221f),
    Triple("お待たせいたしました。", "お待たせいたしました", 1.0000f),
    Triple("かしこまりました。", "kaashhi co marri mashta", 0.9579f),
    Triple("お待ち", "how待", 0.6172f),
    Triple("お待たせ", "for my task", 0.7688f),
    Triple("申し訳ございません。", "turn left in five hundred feet", 0.2100f),
    Triple("もう一度お願いします。", "mo一chiとま", 0.5696f),
    Triple("少々", "thank you", 0.0398f),
    Triple("大丈夫です。", "大丈ブーです", 1.0000f),
    Triple("ください", "ふ段さ", 0.8227f),
    Triple("少々", "zhoushahou", 0.8065f),
    Triple("大丈夫", "大丈夫", 1.0000f),
    Triple("少々", "s show", 0.8037f),
    Triple("いたしました", "pick up the order at the counter", 0.1982f),
    Triple("もう一度お願いします。", "moicchi donnega shmas", 0.8464f),
    Triple("少々", "show show", 1.0000f),
    Triple("お待ち", "omachhi", 0.9426f),
    Triple("ください", "gu dasai", 1.0000f),
    Triple("お願いします", "onnate guy she mars", 0.7819f),
    Triple("お待ちください。", "お待ちください。", 1.0000f),
    Triple("お待ち", "お待ち", 1.0000f),
    Triple("ください", "ください", 1.0000f),
    Triple("少々お待ちください。", "少々お待ちください。", 1.0000f),
    Triple("少々", "少々", 1.0000f),
    Triple("お待ち", "お待ち", 1.0000f),
    Triple("ください", "ください", 1.0000f),
    Triple("大丈夫です。", "大丈夫です。", 1.0000f),
    Triple("大丈夫", "大丈夫", 1.0000f),
    Triple("です", "です", 1.0000f),
    Triple("申し訳ございません。", "申し訳ございません。", 1.0000f),
    Triple("申し訳", "申し訳", 1.0000f),
    Triple("ございません", "ございません", 1.0000f),
    Triple("かしこまりました。", "かしこまりました。", 1.0000f),
    Triple("かしこまり", "かしこまり", 1.0000f),
    Triple("ました", "ました", 1.0000f),
    Triple("もう一度お願いします。", "もう一度お願いします。", 1.0000f),
    Triple("もう一度", "もう一度", 1.0000f),
    Triple("お願いします", "お願いします", 1.0000f),
    Triple("お待たせいたしました。", "お待たせいたしました。", 1.0000f),
    Triple("お待たせ", "お待たせ", 1.0000f),
    Triple("いたしました", "いたしました", 1.0000f),
    Triple("申し訳ございません。", "答えません", 0.5065f),
    Triple("お待ちください。", "オーマチ クダサイ", 1.0000f),
    Triple("大丈夫です。", "Daijōbu desu", 0.9606f),
    Triple("少々", "しょーしょー", 1.0000f),
    Triple("です", "", 0.0000f),
    Triple("たせ", "達成", 1.0000f),
)

// How much of each piece of a phrase was there.
private val shared = listOf(
    Triple(listOf("お待ち", "ください"), "oachhi kasaiai", listOf(0.738f, 0.755f)),
    Triple(listOf("お待ち", "ください"), "o my chku daai", listOf(0.810f, 0.755f)),
    Triple(listOf("お待ち", "ください"), "o ma k", listOf(0.646f, 0.382f)),
    Triple(listOf("お待ち", "ください"), "oh may karai", listOf(0.580f, 0.618f)),
    Triple(listOf("お待ち", "ください"), "ommatchi kdaai", listOf(1.000f, 0.691f)),
    Triple(listOf("大丈夫", "です"), "taij budds", listOf(0.936f, 0.793f)),
    Triple(listOf("大丈夫", "です"), "djo boes", listOf(0.827f, 0.600f)),
    Triple(listOf("大丈夫", "です"), "th j buddes", listOf(0.809f, 0.896f)),
    Triple(listOf("大丈夫", "です"), "大丈 bo dares", listOf(0.955f, 0.896f)),
    Triple(listOf("大丈夫", "です"), "daijo bos", listOf(0.955f, 0.496f)),
    Triple(listOf("申し", "わけ", "ござい", "ません"), "bo shhiwaakeko zos sin", listOf(0.815f, 1.000f, 0.843f, 0.654f)),
    Triple(listOf("申し", "わけ", "ござい", "ません"), "bo shhiaake go z ma", listOf(0.815f, 0.848f, 0.816f, 0.492f)),
    Triple(listOf("申し", "わけ", "ござい", "ません"), "moうシはけございません", listOf(1.000f, 0.848f, 1.000f, 1.000f)),
    Triple(listOf("申し", "わけ", "ござい", "ません"), "mo shwakegoai maan", listOf(0.896f, 1.000f, 0.738f, 0.708f)),
    Triple(listOf("申し", "わけ", "ござい", "ません"), "mo shhiwaake gozain maan", listOf(1.000f, 1.000f, 1.000f, 0.708f)),
    Triple(listOf("かし", "こまり", "ました"), "ha sh koma remashha", listOf(0.711f, 0.951f, 0.733f)),
    Triple(listOf("かし", "こまり", "ました"), "sh kri maashta", listOf(0.496f, 0.664f, 0.931f)),
    Triple(listOf("かし", "こまり", "ました"), "kaah she coomari maashar", listOf(0.926f, 0.951f, 0.733f)),
    Triple(listOf("かし", "こまり", "ました"), "kaashhi co marrimared her", listOf(1.000f, 1.000f, 0.654f)),
    Triple(listOf("かし", "こまり", "ました"), "ka sh coomari maashah", listOf(0.896f, 0.951f, 0.733f)),
    Triple(listOf("もう", "一度", "お願い", "します"), "mo shma", listOf(0.835f, 0.462f, 0.200f, 0.467f)),
    Triple(listOf("もう", "一度", "お願い", "します"), "も一ど願します", listOf(0.835f, 1.000f, 0.835f, 1.000f)),
    Triple(listOf("もう", "一度", "お願い", "します"), "o each door ne guy she mars", listOf(0.365f, 0.843f, 0.859f, 0.881f)),
    Triple(listOf("もう", "一度", "お願い", "します"), "noicchi do ne chimas", listOf(0.659f, 1.000f, 0.518f, 0.931f)),
    Triple(listOf("もう", "一度", "お願い", "します"), "moicchi deega shmas", listOf(0.835f, 0.908f, 0.541f, 0.862f)),
    Triple(listOf("おま", "たせ", "いたし", "ました"), "omta said tahi maashta", listOf(0.835f, 0.926f, 0.738f, 0.931f)),
    Triple(listOf("おま", "たせ", "いたし", "ました"), "omomaar say ytahiashashta", listOf(0.882f, 0.630f, 0.908f, 0.733f)),
    Triple(listOf("おま", "たせ", "いたし", "ました"), "omatasah shmaashta", listOf(1.000f, 0.896f, 0.554f, 0.931f)),
    Triple(listOf("おま", "たせ", "いたし", "ました"), "엄마た sayしました", listOf(0.200f, 1.000f, 0.554f, 1.000f)),
    Triple(listOf("おま", "たせ", "いたし", "ました"), "omoma yash", listOf(0.882f, 0.200f, 0.200f, 0.610f)),
)

// Loudness curves: Ren's, somebody's, and how well the rhythm sits (loosely sung, only said, sung by another voice, read by a beginner).
private class Sway(val ref: String, val got: String, val fit: Float, val tempo: Float)
private val swayed = listOf(
    Sway("0 0 0 0 0 1 4 7 10 16 21 22 22 23 23 24 24 24 24 23 22 21 18 13 9 10 11 13 17 21 22 22 21 20 15 7 2 3 3 2 1 3 9 15 19 19 20 19 18 18 19 19 18 15 11 13 20 23 24 22 15 4 0 2 5 8 11 14 16 16 15 12 12 13 14 15 15 15 13 8 2 0 0 0 3 11 16 17 17 17 18 15 9 12 20 24 24 22 14 5 1 0 3 11 20 24 24 22 20 19 20 20 19 17 14 12 10 5 1 0 0 0 0 0 0",
        "0 0 0 0 0 0 3 8 14 17 17 16 19 23 24 24 23 21 19 19 20 22 22 20 16 15 17 17 15 16 20 23 23 23 22 19 18 19 19 17 17 18 18 19 19 20 19 19 19 19 19 17 15 14 15 19 23 24 24 23 18 9 3 6 11 14 14 16 18 19 19 19 19 19 18 18 18 18 18 18 17 15 8 2 2 6 13 16 17 16 10 8 16 23 21 16 13 13 13 10 8 12 16 18 18 16 15 13 11 7 3 1 1 0 0 0 0 0 0 0 0 0 0 0", 0.644f, 0.960f),
    Sway("0 0 0 0 0 1 4 7 10 16 21 22 22 23 23 24 24 24 24 23 22 21 18 13 9 10 11 13 17 21 22 22 21 20 15 7 2 3 3 2 1 3 9 15 19 19 20 19 18 18 19 19 18 15 11 13 20 23 24 22 15 4 0 2 5 8 11 14 16 16 15 12 12 13 14 15 15 15 13 8 2 0 0 0 3 11 16 17 17 17 18 15 9 12 20 24 24 22 14 5 1 0 3 11 20 24 24 22 20 19 20 20 19 17 14 12 10 5 1 0 0 0 0 0 0",
        "0 0 0 0 0 0 2 7 11 14 14 13 17 22 24 24 24 22 18 15 15 15 13 13 15 16 16 15 14 15 15 15 14 13 11 9 12 17 20 19 13 4 3 9 13 10 3 1 4 9 10 4 5 12 15 11 8 9 11 8 5 7 12 14 12 8 3 0 0 0 0 0 0 0 0", 0.315f, 0.813f),
    Sway("0 0 0 0 0 2 9 17 22 24 24 24 24 24 24 23 20 17 16 15 11 6 2 1 4 11 17 19 19 19 19 18 18 19 19 20 21 21 21 20 18 13 6 3 6 10 11 10 5 1 0 0 0 1 0 3 7 11 11 11 9 4 4 10 15 15 12 6 1 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0",
        "0 0 0 0 1 3 3 6 15 22 24 24 24 24 24 24 21 18 18 18 17 17 15 12 11 12 15 18 21 23 23 23 23 22 22 21 20 19 17 18 20 22 21 15 7 5 13 18 19 19 18 18 18 18 18 17 16 16 16 17 17 18 13 4 3 9 9 7 11 14 14 14 13 12 11 10 8 4 2 0 0 0 0 0 0 0 0 0 0", 0.798f, 1.042f),
    Sway("0 0 0 0 0 1 5 10 14 17 17 14 10 12 18 23 24 22 15 4 0 2 6 9 12 14 16 17 17 16 16 15 14 13 14 15 14 9 3 0 0 1 5 11 15 16 16 16 16 13 9 12 20 23 24 20 12 3 0 0 3 12 20 23 23 22 21 20 20 20 19 16 13 12 10 6 2 0 0 0 0 0 0",
        "0 0 0 5 16 23 23 21 17 15 16 21 24 24 23 19 10 6 10 17 21 19 16 15 18 17 9 2 1 5 8 10 12 17 21 23 21 17 10 8 15 22 24 22 19 13 9 12 16 18 18 16 14 15 19 20 20 19 18 16 14 11 7 3 1 0 0 0 0 0 0", 0.649f, 0.813f),
)
private fun curve(s: String) = s.split(" ").map { it.toFloat() }.toFloatArray()

fun main() {
    var bad = 0
    for ((parts, heard, want) in shared) {
        val got = KiriSounds.shares(parts, heard)
        if (got.size != want.size || got.zip(want).any { (a, b) -> abs(a - b) > 0.02f }) {
            bad++
            println("$parts / $heard: $got, not $want")
        }
    }
    // the score: said as Ren says it, at once: all of it; slowly and late: less; worth something as long as it is right
    for ((got, want) in listOf(KiriSounds.score(1f, 1.5, 1.5, 2.0).sum to 100, KiriSounds.score(0.5f, 6.0, 1.5, 20.0).sum to 10, KiriSounds.score(0.75f, 1.6, 1.5, 4.0).sum to 80, KiriSounds.score(1f, 0.9, 0.0, 3.0).sum to 100,
        KiriSounds.score(1f, 1.5, 1.5, 2.0, 0.5f).sum to 70, KiriSounds.score(1f, 1.5, 1.5, 2.0, 0.8f).sum to 100))
        if (got != want) {
            bad++
            println("a score of $got, not $want")
        }
    for ((want, heard, score) in measured) {
        val got = KiriSounds.grade(want, heard)
        if (abs(got - score) > 0.002f) {
            bad++
            println("$want / $heard: $got, not $score (${KiriSounds.sound(want)} / ${KiriSounds.sound(heard)})")
        }
    }
    for ((words, heard, right) in listOf(Triple(listOf("wait", "hold on"), "to wait", true), Triple(listOf("wait"), "please", false), Triple(listOf("no", "isn't"), "there isn't one", true)))
        if (KiriSounds.means(words, heard) != right) {
            bad++
            println("$words in $heard: not $right")
        }
    for ((words, heard, right) in listOf(Triple(listOf("please", "plese", "pleas"), "ple", true), Triple(listOf("done", "did", "finished", "past", "over"), "down", true), Triple(listOf("wait", "hold on", "stay"), "please", false), Triple(listOf("please", "plese", "pleas"), "wait", false), Triple(listOf("wait", "hold on", "stay"), "x\nwait", true), Triple(listOf("please", "plese", "pleas"), "turn left in 500 feet", false), Triple(listOf("done", "did", "finished", "past", "over"), "okay", false), Triple(listOf("wait", "hold on", "stay"), "", false)))
        if (KiriSounds.meant(words, heard) != right) {
            bad++
            println("$words meant by $heard: not $right")
        }
    // "I don't know", as the ear writes it; an answer next to it still counts; "um" is no answer yet
    for ((heard, rest) in listOf("i don't know" to "", "I don’t know." to ".", "um i don't know" to "um", "i don't know wait" to "wait", "no idea" to "", "i'm not sure" to "", "i can't remember" to "",
        "分かりません" to "", "please wait" to null, "not" to null, "no worries" to null, "お待ちください" to null, "少々お待ち" to null, "お願いします" to null, "もう一度" to null))
        if (KiriSounds.lost(heard) != (rest != null) || rest != null && KiriSounds.withoutLost(heard) != rest) {
            bad++
            println("$heard: lost ${KiriSounds.lost(heard)}, the rest \"${KiriSounds.withoutLost(heard)}\"")
        }
    for ((heard, um) in listOf("um" to true, "oh it means" to true, "うん" to true, "変" to true, "and" to true, "" to false, "wait" to false, "お待ち" to false, "it's fine" to false))
        if (KiriSounds.thinking(heard) != um) {
            bad++
            println("$heard: thinking ${KiriSounds.thinking(heard)}")
        }
    for ((heard, close) in listOf("お待ち" to true, "ください" to true, "お待ちください" to true, "turn left in 500 feet" to false, "okay" to false, "thank you" to false))
        if (KiriSounds.close("少々お待ちください。", listOf("少々", "お待ち", "ください"), heard) != close) {
            bad++
            println("$heard: close ${!close}")
        }
    for (x in swayed) {
        val (fit, tempo) = KiriSounds.sway(curve(x.ref), curve(x.got))
        if (abs(fit - x.fit) > 0.02f || abs(tempo - x.tempo) > 0.06f) {
            bad++
            println("a rhythm of $fit at $tempo, not ${x.fit} at ${x.tempo}")
        }
    }
    // a curve: loud, then 12 dB less, is 24 and then 12
    val c = KiriSounds.curve(FloatArray(6400) { (if (it < 3200) 0.4f else 0.1f) * if (it % 2 == 0) 1 else -1 })
    if (c.size != 20 || abs(c[3] - 24f) > 0.1f || abs(c[15] - 12f) > 0.1f) {
        bad++
        println("a curve of ${c.toList()}")
    }
    println("${measured.size} scores, ${swayed.size} rhythms, ${shared.size} phrases in pieces, $bad wrong")
    if (bad > 0) exitProcess(1)
}
