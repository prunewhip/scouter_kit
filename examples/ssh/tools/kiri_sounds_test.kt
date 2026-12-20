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
)

fun main() {
    var bad = 0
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
    println("${measured.size} scores, $bad wrong")
    if (bad > 0) exitProcess(1)
}
