package scouterkit.ssh

// Where you are on the way through Kiri's lessons, and what may be asked there. The rule: a lesson asks only about itself
// and the ones before it, whatever else was played before; and after it comes the one after it. Lessons are their places
// in the list, from 0. No Android in here: tools/kiri_way_test.kt runs it by itself.
internal object KiriWay {
    class Step(val lesson: Int? = null, val test: Int? = null) { // a lesson, the test of a part, or neither: practice
        override fun toString() = lesson?.let { "lesson ${it + 1}" } ?: test?.let { "test ${it + 1}" } ?: "practice"
    }

    // What may be asked about on the way to that place: the lessons played, none behind it.
    fun within(done: Collection<Int>, upTo: Int): List<Int> = done.filter { it <= upTo }.sorted()

    // What comes next. place: the lesson begun last, -1 for none yet; passed: it was left behind (played or skipped).
    fun next(place: Int, passed: Boolean, size: Int, done: Collection<Int>, parts: List<IntRange>, tested: Collection<Int>): Step {
        if (place < 0) return Step(lesson = 0)
        if (!passed) return Step(lesson = place)
        val part = parts.indexOfFirst { place in it }
        if (part >= 0 && place == parts[part].last && testDue(part, done, parts, tested)) return Step(test = part)
        if (place + 1 < size) return Step(lesson = place + 1)
        return Step(lesson = (0 until size).firstOrNull { it !in done })
    }

    fun testDue(part: Int, done: Collection<Int>, parts: List<IntRange>, tested: Collection<Int>) =
        part !in tested && parts[part].count { it in done } >= 2

    // A lesson counts as played when most of it was heard and most of its questions were not passed over. Pressing Next
    // all the way through is a way to get on, not a way to learn it.
    fun played(heard: Double, questions: Int, passedOver: Int) = heard >= 0.6 && passedOver * 2 <= questions

    // Before version 6 it did count. Of those lessons stay the ones there is a trace of: something was said, the quiz was
    // answered, or the phrase was heard as often as only a whole lesson plays it.
    fun trace(tries: Int, quizzes: Int, times: Int, days: Int) = tries > 0 || quizzes > 0 || times >= WHOLE || days >= 3
    const val WHOLE = 25
}
