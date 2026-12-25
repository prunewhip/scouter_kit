// The memory's notes (MemoryNotes.kt) without a phone. No arguments: the rules on their own, with the talks of
// memory_talks.txt beside this file and the answers written there; exits 1 when one fails.
//   prompts TALKS DIR        what the model is asked, a file for each talk (NAME.txt), how it is told to answer (system.txt) and
//                            how its answer opens (opening.txt)
//   check TALKS DIR LABEL    a real model's answers (NAME.txt in DIR), read and scored: a table and what is kept of each;
//                            exits 1 under 75% right
// kotlinc MemoryTest.kt ../app/src/main/kotlin/scouterkit/ssh/MemoryNotes.kt -include-runtime -d m.jar && java -jar m.jar
import scouterkit.ssh.MemoryNotes
import scouterkit.ssh.MemoryNotes.Said
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val ME = "me"

private class Talk(val name: String, val lines: List<Said>, val want: List<String>, val answers: List<String>)

private fun at(day: String, hour: Int, minute: Int, second: Int = 0): Long =
    LocalDate.parse(day).atTime(hour, minute, second).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun day(t: Long): LocalDate = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate()

private fun talks(f: File): List<Talk> {
    val out = ArrayList<Talk>()
    var id = 0L
    for (block in ("\n" + f.readText()).split("\n== ").drop(1)) {
        val rows = block.lines()
        val (name, day) = rows[0].split("|").map { it.trim() }
        val lines = ArrayList<Said>()
        for (r in rows.drop(1).filter { it.isNotEmpty() && it[0].isDigit() }) {
            val (clock, rest) = r.split(" ", limit = 2)
            val (who, text) = rest.split(": ", limit = 2)
            val (h, m) = clock.split(":").map { it.toInt() }
            id++
            val t = at(day, h, m, (id % 3).toInt() * 15)
            lines += Said(id, t, t + 4000, who, if (who == ME) "You" else who, text)
        }
        out += Talk(name, lines, rows.filter { it.take(2) in setOf("+ ", "- ", "~ ") },
            listOf("=", "%", "&").map { mark -> rows.filter { it.startsWith(mark) }.joinToString("\n") { it.drop(2) } }.filter { it.isNotEmpty() })
    }
    return out
}

// What a talk's notes lack, or have and should not.
private fun missing(want: List<String>, n: MemoryNotes.Notes): List<String> = want.filter { w ->
    val rest = w.drop(2)
    if (w[0] == '~') rest.split(" ").none { it in (n.title + " " + n.gist).lowercase() }
    else {
        val (head, words) = rest.split(": ", limit = 2)
        val kinds = head.substringBefore(' ').split("/")
        val who = head.substringAfter(' ', "")
        val hit = n.items.any { i ->
            i.kind in kinds && (who.isEmpty() || i.who == who) &&
                words.split(" ").all { any -> any.split("/").any { it in i.text.lowercase() } }
        }
        hit != (w[0] == '+')
    }
}

private var failed = 0

private fun same(what: String, got: Any?, want: Any?) {
    if (got == want) return
    failed++
    println("FAILED $what: $got, not $want")
}

private fun rules(file: File) {
    for (t in talks(file)) for ((k, answer) in t.answers.withIndex()) {
        val n = MemoryNotes.read(answer, t.lines, ME)
        same("${t.name}: the notes ($k)", n?.let { missing(t.want, it) }, emptyList<String>())
        for (i in n?.items ?: emptyList()) same("${t.name}: \"${i.text}\" has its line", t.lines.any { it.id == i.line && it.at == i.at }, true)
    }
    val by = talks(file).associateBy { it.name }

    // A bad answer: numbers nobody said, whose promises, nothing at all.
    val spring = by.getValue("spring launch")
    val bad = MemoryNotes.read("TITLE: Launch\nGIST: They met. It costs \$99,000.\nPROMISES:\n- Everyone: meet next Tuesday (#34)\n" +
        "- Dev will order a cake #20\n- You will draft the press list by Thursday [28]\nDECISIONS:\n* March 3 is out #4, #5\n" +
        "FACTS:\n- Riverside Hall quoted \$12,000 #9\n- The caterer costs \$5,000 #9", spring.lines, ME)!!
    same("a sentence with a number nobody said goes", bad.gist, "They met.")
    same("a promise nobody made goes", bad.items.none { "cake" in it.text }, true)
    same("a wrong number: the line's own words", bad.items.any { it.text.startsWith("Riverside Hall quoted eleven thousand") }, true)
    same("the press list's day", bad.items.first { "press list" in it.text }.due, at("2026-11-26", 23, 59, 59) + 999)
    same("not notes at all", MemoryNotes.read("I cannot help with that.", spring.lines, ME), null)
    same("nothing", MemoryNotes.read("", spring.lines, ME), null)

    // What is kept whatever the model writes: a promise with its day, in the speaker's words.
    fun promises(who: String, text: String, named: Set<String> = emptySet()) = MemoryNotes.plainly(
        listOf(Said(1, at("2026-12-24", 10, 0), at("2026-12-24", 10, 0) + 4000, who, who, text)), ME, named).items.map { it.text }
    for ((text, kept) in listOf(
        "Yeah, I'll call him tomorrow. His name was Leo." to "I'll call him tomorrow", "I can take her on Saturday to try some on." to
        "I can take her on Saturday to try some on", "I'll get some on the way home." to "I'll get some on the way home",
        "I have to renew the car registration by Friday." to "I have to renew the car registration by Friday",
        "I can't make it on Friday." to null, "I'll see you tomorrow." to null, "If it rains I'll stay home tomorrow." to null,
        "I'll be there in ten minutes." to null, "We'll see tomorrow." to null, "Will you call him tomorrow?" to null, "I can see that you're tired today." to null,
        "We went there on Friday." to null, "I'll tell the designer." to null))
        same("promised in \"$text\"", promises(ME, text), listOfNotNull(kept))
    same("another's duty is no promise", promises("Sam", "I have to work on Saturday."), emptyList<String>())
    same("a voice nobody named", promises("Voice 4", "I'll be home tomorrow.", setOf(ME)), emptyList<String>())
    same("the TV's storm is no decision", MemoryNotes.read(by.getValue("kitchen").answers[1], by.getValue("kitchen").lines, ME)!!.items
        .filter { it.kind == "decision" }.map { it.text }, emptyList<String>())
    same("a day nobody said goes", MemoryNotes.read(by.getValue("kitchen").answers[1], by.getValue("kitchen").lines, ME)!!.items
        .first { "calendar" in it.text }.let { it.text to it.due }, "I'll put the concert on my calendar" to 0L)

    // Another real answer to each of these: only the right one's promise, the times that were said, nothing of the form.
    fun kept(talk: String) = by.getValue(talk).let { MemoryNotes.read(it.answers.last(), it.lines, ME)!! }
    same("\"You will call Leo\" is Sam's promise", kept("kitchen").items.filter { "leo" in it.text.lowercase() }.map { it.kind + " " + it.who }, listOf("promise Sam"))
    same("when it was said is no deadline", kept("kitchen").items.first { "calendar" in it.text }.text, "Put the concert on your calendar")
    same("\"please call us\" is asked of the user", kept("clinic call").items.filter { it.kind == "promise" }.map { it.who }, listOf(ME))
    same("\"the fact 3:\" is left out", kept("ride").items.map { it.text }, listOf("Alicia's airport is terminal four",
        "Voice 9 is flying to Denver to see her sister", "The sister just had a baby boy named Theo",
        "There is construction by the bridge causing some Saturday traffic"))
    same("the user is you", kept("ride").gist.startsWith("You confirmed"), true)
    val clock = listOf("Dinner is at half past six, or a quarter to eight.", "The train leaves at 9:40, the bus at noon.", "Okay, seven twenty five then.")
        .mapIndexed { i, s -> Said(i + 1L, at("2026-12-24", 10, i), at("2026-12-24", 10, i) + 4000, "Sam", "Sam", s) }
    same("times said", MemoryNotes.read("TITLE: Times\nFACTS:\n- Dinner is at 6:30 PM #1\n- Dinner may be at 7:45 PM #1\n- The bus leaves at 12:00 #2\n" +
        "- The train leaves at 9:50 #2\n- Then 7:25 PM #3", clock, ME)!!.items.map { it.text }, listOf("Dinner is at 6:30 PM", "Dinner may be at 7:45 PM",
        "The bus leaves at 12:00", "The train leaves at 9:40, the bus at noon.", "Then 7:25 PM"))
    // What is told about someone is no promise; what they were asked and said yes to is.
    fun notes(answer: String, vararg said: Pair<String, String>) = MemoryNotes.read(answer, said.mapIndexed { i, (who, text) ->
        Said(i + 1L, at("2026-12-24", 10, 0, i * 5), at("2026-12-24", 10, 0, i * 5) + 4000, if (who == "You") ME else who, who, text) }, ME)!!
    fun items(n: MemoryNotes.Notes) = n.items.map { "${it.kind} ${it.who}: ${it.text}" }
    same("told about someone", items(notes("TITLE: The party\nFACTS:\n- Sam will be at the party on Friday #2", "You" to "Are we all set for the party?",
        "Maria" to "Sam will be at the party on Friday.", "Sam" to "Yes, I'm looking forward to it.", "You" to "Great.")),
        listOf("fact : Sam will be at the party on Friday"))
    same("a need is no promise", items(notes("TITLE: The car\nFACTS:\n- You are going to need a new battery #2", "You" to "The car is slow to start.",
        "Voice 15" to "You're going to need a new battery.", "You" to "Okay, how much is that?", "Voice 15" to "A hundred and sixty dollars.")),
        listOf("fact : You are going to need a new battery"))
    same("asked and agreed", items(notes("TITLE: The ladder\nDECISIONS:\n- Sam will bring the ladder tomorrow #1", "You" to "Sam, can you bring the ladder tomorrow?",
        "Sam" to "Sure.", "You" to "Thanks.", "Sam" to "No problem.")), listOf("promise Sam: Bring the ladder tomorrow"))
    // The form said twice, what was left open, and a guess at who the user is.
    val guess = notes("TITLE:TITLE: Dental appointment\nGIST: User Nora moved her appointment. The user is Nora.\nPROMISES:\n" +
        "- - you will bring new insurance card (by when? not specified)\n- - None specified\nFACTS:\n- The user is Nora (daughter's name mentioned) #2",
        "Voice 12" to "Northside Dental, this is Karen.", "You" to "It's under the name Nora, she's my daughter.",
        "Voice 12" to "Just bring the new insurance card.", "You" to "I'll bring it.")
    same("one heading", guess.title, "Dental appointment")
    same("the user has no name", guess.gist, "You moved her appointment.")
    same("nothing left open", items(guess), listOf("promise $ME: Bring new insurance card", "fact : It's under the name Nora, she's my daughter."))
    val calendar = notes("TITLE: The concert\nPROMISES:\n- You: Put the concert date (December 30) on your calendar #2", "Sam" to "The concert is on December 30.",
        "You" to "Okay, December 30. I'll put it on the calendar.", "Sam" to "Good.").items.first()
    same("a day in passing", calendar.text to calendar.due, "Put the concert date (December 30) on your calendar" to 0L)

    // What is worth writing up: people with a name, and those they talk with.
    val kitchen = by.getValue("kitchen").lines
    same("with a name", MemoryNotes.worth(kitchen, setOf(ME, "Sam")).size, kitchen.size)
    same("only the TV", MemoryNotes.worth(kitchen, setOf("Priya")).size, 0)
    same("nobody named yet", MemoryNotes.worth(kitchen, emptySet()).size, kitchen.size)
    same("two lines", MemoryNotes.worth(kitchen.take(2), emptySet()).size, 0)

    // Chapters: whole, in order, none too long.
    for (room in listOf(300, 900, 9000)) {
        val c = MemoryNotes.chapters(spring.lines, room)
        same("chapters of $room: every line once", c.flatten().map { it.id }, spring.lines.map { it.id })
        same("chapters of $room: none too long", c.all { it.size == 1 || MemoryNotes.prompt(it).length <= room + 130 }, true)
    }

    // Days, from a Thursday.
    val now = at("2026-12-24", 10, 0)
    for ((text, day) in listOf("by Friday" to "2026-12-25", "tomorrow morning" to "2026-12-25", "next Friday" to "2027-01-01",
            "on January 6" to "2027-01-06", "the 28th" to "2026-12-28", "in two weeks" to "2027-01-07", "tonight" to "2026-12-24",
            "Thursday" to "2026-12-31", "next week" to "", "last Friday" to "", "some day" to ""))
        same("\"$text\"", MemoryNotes.due(text, now), if (day.isEmpty()) 0L else at(day, 23, 59, 59) + 999)
    same("days to New Year's Day", MemoryNotes.daysTo(at("2027-01-01", 1, 0), now), 8)

    // "Remember that ...".
    for ((said, kept) in listOf(
        "Hey Vox, remember that the gate code is 4521." to "pin The gate code is 4521",
        "Hey box, remember to call the dentist tomorrow." to "promise Call the dentist tomorrow",
        "Okay, note to self, buy milk on the way." to "pin Buy milk on the way",
        "Remember that the key is under the mat." to "pin The key is under the mat",
        "Vox, can you remember that my shoe size is ten?" to "pin My shoe size is ten",
        "Hey vox, don't forget to send the invoice on Friday" to "promise Send the invoice on Friday",
        "Please remember that I'm allergic to nuts." to "pin I'm allergic to nuts",
        "Make a note that the filter was changed today." to "pin The filter was changed today",
        "Do you remember that day at the beach?" to null, "Remember that time we went to Paris?" to null,
        "Hey vox, what did Maria say about the trip?" to null, "Hey vox, remember when we went to Paris?" to null,
        "I remember that movie." to null, "Remember this one?" to null))
        same("\"$said\"", MemoryNotes.kept(said)?.let { it.kind + " " + it.text }, kept)

    same("the same promise twice", MemoryNotes.same("Call the plumber tomorrow", "I'll call the plumber about the sink"), true)
    same("two promises", MemoryNotes.same("Call the plumber", "Call the school"), false)
    same("numbers", MemoryNotes.numbers("forty-two thousand for the hall, three hundred and five chairs, 1,200, 6k").containsAll(listOf(42000L, 305L, 1200L, 6000L)), true)
    same("a search", MemoryNotes.fit(MemoryNotes.words("concert date"), "Nora's winter concert is on December 17"), 0.5)
}

fun main(args: Array<String>) {
    when (args.getOrNull(0)) {
        "prompts" -> {
            val dir = File(args[2]).apply { mkdirs() }
            File(dir, "system.txt").writeText(MemoryNotes.SYSTEM)
            File(dir, "opening.txt").writeText(MemoryNotes.OPENING)
            for (t in talks(File(args[1]))) File(dir, t.name.replace(' ', '_') + ".txt").writeText(MemoryNotes.prompt(t.lines))
        }
        "check" -> {
            var right = 0
            var all = 0
            val kept = StringBuilder()
            println("| talk | right | title | missing or wrong |\n|---|---|---|---|")
            for (t in talks(File(args[1]))) {
                val f = File(args[2], t.name.replace(' ', '_') + ".txt")
                val n = if (f.exists()) MemoryNotes.read(f.readText(), t.lines, ME) else null
                val bad = if (n == null) t.want else missing(t.want, n)
                right += t.want.size - bad.size
                all += t.want.size
                println("| ${t.name} | ${t.want.size - bad.size}/${t.want.size} | ${n?.title ?: "no notes"} | ${bad.joinToString("; ")} |")
                if (n != null) kept.append("\n${t.name}: ${n.title}\n${n.gist}\n").append(n.items.joinToString("") { i ->
                    "- ${i.kind} ${i.who.ifEmpty { "-" }}: ${i.text}" + (if (i.due > 0) " (${day(i.due)})" else "") + " < ${i.quote}\n"
                })
            }
            println("\n${args.getOrElse(3) { "" }}: $right of $all right\n\n```$kept```")
            if (right * 100 < all * 75) kotlin.system.exitProcess(1)
        }
        else -> {
            rules(File(args.getOrElse(0) { "tools/memory_talks.txt" }))
            println(if (failed == 0) "memory notes: all right" else "memory notes: $failed failed")
            if (failed > 0) kotlin.system.exitProcess(1)
        }
    }
}
