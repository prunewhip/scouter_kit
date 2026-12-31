package scouterkit.ssh

import kotlin.system.exitProcess

// kotlinc app/src/main/kotlin/scouterkit/ssh/KiriWay.kt tools/kiri_way_test.kt -include-runtime -d w.jar && java -jar w.jar
private var bad = 0
private fun check(what: String, got: Any?, want: Any?) {
    if (got.toString() != want.toString()) bad++
    println((if (got.toString() == want.toString()) "ok   " else "FAIL ") + what + if (got.toString() == want.toString()) "" else ": $got, not $want")
}

fun main() {
    val parts = listOf(0..3, 4..8, 9..11, 12..16, 17..20, 21..25)
    val eleven = (0..10).toSet()
    fun next(place: Int, passed: Boolean, done: Collection<Int>, tested: Collection<Int> = emptySet()) = KiriWay.next(place, passed, 26, done, parts, tested)
    check("lesson 2 asks only about 1 and 2, with 11 of them ticked", KiriWay.within(eleven, 1), listOf(0, 1))
    check("before lesson 1 there is nothing", KiriWay.within(eleven - 0, 0), emptyList<Int>())
    check("the first time: lesson 1", next(-1, false, emptySet()), "lesson 1")
    check("left in the middle: the same one again", next(1, false, setOf(0)), "lesson 2")
    check("after lesson 2 comes 3, not 12", next(1, true, eleven), "lesson 3")
    check("skipped: the next one all the same", next(1, true, setOf(0)), "lesson 3")
    check("the end of a part: its test", next(3, true, setOf(0, 1, 2, 3)), "test 1")
    check("that test was taken: on", next(3, true, setOf(0, 1, 2, 3), setOf(0)), "lesson 5")
    check("only skipped through the part: no test about it", next(3, true, setOf(0)), "lesson 5")
    check("another part's test does not come in between", next(4, true, setOf(0, 1, 2, 3, 4)), "lesson 6")
    check("at the end: what was left out", next(25, true, (0..25) - 7, (0..5).toList()), "lesson 8")
    check("all of it: practice", next(25, true, (0..25).toList(), (0..5).toList()), "practice")
    check("heard to the end", KiriWay.played(0.97, 14, 0), true)
    check("a few questions passed over", KiriWay.played(0.8, 14, 4), true)
    check("Next, Next, Next to the end", KiriWay.played(0.12, 14, 0), false)
    check("every question passed over", KiriWay.played(0.7, 14, 12), false)
    check("an old tick without a trace goes", KiriWay.trace(0, 0, 9, 1), false)
    check("said once: it stays", KiriWay.trace(1, 0, 4, 1), true)
    check("only listened, a whole lesson: it stays", KiriWay.trace(0, 0, 40, 1), true)
    println(if (bad == 0) "ALL GOOD" else "$bad FAILED")
    if (bad > 0) exitProcess(1)
}
