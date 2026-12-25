package scouterkit.ssh

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// The notes Vox keeps of a conversation (Memory.kt has the phone's language model write them): what the model is given
// and asked, how its answer is read, and how much of it is believed. No Android in here (tools/MemoryTest.kt runs it on a
// PC, on its own and on what the models really answer).
// Every note is tied to a line that was said: the one the model names when the words fit it, else the one that fits best;
// a note that fits none is dropped. A number, a day or a time nobody said is not repeated (the line itself is kept instead),
// a promise is given to the one who made it, or to nobody, wherever the model lists it, and what nobody settled is a fact,
// not a decision. A promise with its day ("I'll call him tomorrow") is kept in the speaker's own words, whatever the model
// left out.
object MemoryNotes {
    const val PROMISE = "promise" // someone will do something (a to-do of one's own too)
    const val DECISION = "decision"
    const val FACT = "fact"
    const val PIN = "pin" // kept on purpose: typed, or said ("remember that ...")

    // A line as the notes read it. who: a person's or a voice's id ("" nobody known); name: how it is shown.
    class Said(val id: Long, val at: Long, val end: Long, val who: String, val name: String, val text: String)

    // line, at, quote: the line it comes from. due: the end of the day it was promised for (0: no day said).
    class Item(val kind: String, val who: String, val text: String, val line: Long, val at: Long, val quote: String, val due: Long)

    class Notes(val title: String, val gist: String, val items: List<Item>)

    // ------------------------------------------------ what the model is given

    // The lines worth writing up. With people named (their ids), a conversation none of them speaks in is the TV or
    // people passing by, and a voice without a name counts only within a minute of one with a name. Empty: too little
    // was said for notes.
    fun worth(lines: List<Said>, named: Set<String>): List<Said> {
        val times = lines.filter { it.who in named }.map { it.at }
        val kept = if (named.isEmpty()) lines else lines.filter { l -> l.who in named || times.any { abs(it - l.at) <= 60_000 } }
        return if (kept.size < 4 || kept.sumOf { it.text.trim().split(' ').size } < 40) emptyList() else kept
    }

    const val CHAPTER = 9000 // characters: about 3,000 tokens

    // A conversation in chapters of at most `room` characters as the model sees them, each ending at the longest pause
    // in its last 40%.
    fun chapters(lines: List<Said>, room: Int = CHAPTER): List<List<Said>> {
        val out = ArrayList<List<Said>>()
        var from = 0
        while (from < lines.size) {
            var to = from
            var size = 0
            while (to < lines.size) {
                size += row(to - from + 1, lines[to]).length + 1
                if (size > room && to > from) break
                to++
            }
            if (to < lines.size) {
                var cut = to
                var pause = Long.MIN_VALUE
                for (i in from + max(1, (to - from) * 6 / 10)..to) { // i: the next chapter's first line
                    val p = lines[i].at - lines[i - 1].end
                    if (p > pause) {
                        pause = p
                        cut = i
                    }
                }
                to = cut
            }
            out += lines.subList(from, to)
            from = to
        }
        return out
    }

    private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DAY = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US)

    private fun local(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())

    private fun row(n: Int, l: Said) = "$n [${CLOCK.format(local(l.at))}] ${l.name.ifEmpty { "Someone" }}: ${l.text}"

    fun prompt(chapter: List<Said>): String = "Conversation, ${DAY.format(local(chapter.first().at))}:\n" +
        chapter.withIndex().joinToString("\n") { (i, l) -> row(i + 1, l) } +
        "\n\nNow write its notes: TITLE, GIST, PROMISES, DECISIONS, FACTS."

    // What its answer opens with, written for it: a small model then keeps to the form.
    const val OPENING = "TITLE:"

    const val SYSTEM = "You write short notes about a conversation, so it can be found again later. Each line is: number " +
        "[time] who: words. \"You\" is the user. Write exactly these sections, plain text, no other text:\n" +
        "TITLE: what it was about, in 3 to 7 words.\n" +
        "GIST: one or two sentences.\n" +
        "PROMISES: what someone said they will do later, one per line, \"- who: what (by when, if said) #number\", or \"- none\".\n" +
        "DECISIONS: one per line, \"- what was decided #number\", or \"- none\".\n" +
        "FACTS: names, dates, numbers and places worth remembering, one per line, \"- the fact #number\", or \"- none\".\n" +
        "#number is the number of the line it comes from. At most 6 per section. Only what the lines say; never invent."

    // ------------------------------------------------ reading its answer

    private const val MOST = 6 // of a kind in a chapter

    private val HEADING = Regex("^#{1,4}\\s+")
    private val HEAD = Regex("^(TITLE|GIST|SUMMARY|PROMISES?|ACTION ITEMS?|DECISIONS?|FACTS?)\\s*(?::\\s*(.*))?$", RegexOption.IGNORE_CASE)
    private val BULLET = Regex("^(?:(?:[-*•–—]+|\\d{1,2}[.)])\\s+)+")
    private val LABEL = Regex("^(?:the )?(?:fact|decision|promise)s?\\s*#?\\d*\\s*[.:)\\-–]\\s+", RegexOption.IGNORE_CASE) // "the fact 1: ..."
    private val NONE = Regex("^\\W*(?:none|nothing|n/?a|no (?:[a-z]+ ){0,2}(?:promises|decisions|facts|steps))(?: (?:were |was )?(?:made|said|stated|" +
        "given|mentioned|noted|specified|finali[sz]ed|confirmed|recorded))?\\W*$", RegexOption.IGNORE_CASE)
    private val UNSAID = Regex("\\s*[\\[(][^\\[\\]()]*\\b(?:not (?:specified|said|stated|mentioned|given|clear)|unspecified|unknown|by when|" +
        "no (?:date|day|time|deadline))\\b[^\\[\\]()]*[\\])]", RegexOption.IGNORE_CASE) // "(by when? not specified)"

    // The model's answer, checked against the lines it was given. me: the user's own id; named: whose promises are kept in
    // any case (empty: everyone's). Null: nothing in it to keep.
    fun read(answer: String, lines: List<Said>, me: String, named: Set<String> = emptySet()): Notes? {
        var title = ""
        val gist = ArrayList<String>()
        val raw = ArrayList<Pair<String, String>>()
        var part = ""
        for (l in answer.lines()) {
            var t = l.replace("**", "").replace("__", "").trim().replace(HEADING, "")
            val h = HEAD.matchEntire(t.replace(BULLET, ""))
            if (h != null) {
                part = h.groupValues[1].uppercase(Locale.US).take(4)
                t = h.groupValues[2].trim()
                while (t.startsWith(h.groupValues[1] + ":", ignoreCase = true)) t = t.substring(h.groupValues[1].length + 1).trim() // "TITLE: TITLE: ..."
                if (part == "TITL" && title.isNotEmpty()) break // it begins all over again
            }
            if (t.isEmpty()) continue
            when (part) {
                "TITL" -> if (title.isEmpty()) title = t.replace(REFS, "").trim()
                "GIST", "SUMM" -> gist += t.replace(BULLET, "").replace(REFS, "").trim()
                "PROM", "ACTI" -> raw += PROMISE to t
                "DECI" -> raw += DECISION to t
                "FACT" -> raw += FACT to t
            }
        }
        val bags = lines.map { words(it.name.replace(VOICE, " ") + " " + it.text) }
        val known = Known(lines.flatMap { numbers(it.text) }.toSet(), daysSaid(lines), timesSaid(lines))
        val items = ArrayList<Item>()
        for ((kind, t) in raw) {
            val i = item(kind, t, lines, bags, known, me) ?: continue
            if (items.count { it.kind == i.kind } >= MOST) continue
            // Said twice, or a fact that is one of the promises or decisions already.
            if (items.any { (i.kind == FACT || (it.kind == i.kind && it.who == i.who)) && same(it.text, i.text) }) continue
            items += i
        }
        val g = you(gist.joinToString(" ").split(SENTENCES).filter { it.isNotBlank() && told(it, known) && !NAMED.containsMatchIn(it) }
            .joinToString(" "))
        val name = you(title.trim(' ', '"', '\'', '.', '“', '”')).take(80)
        if (name.isEmpty() && g.isEmpty() && items.isEmpty()) return null
        for (p in promised(lines, me, named))
            if (items.none { it.kind == PROMISE && (it.line == p.line || (it.who == p.who && same(it.text, p.text))) }) items += p
        return Notes(name.ifEmpty { short(g.ifEmpty { lines.firstOrNull()?.text ?: "" }, 60) }, g, items)
    }

    // Notes without the model's help: the first words for a title, and what was promised with its day.
    fun plainly(lines: List<Said>, me: String, named: Set<String>) =
        Notes(short(lines.firstOrNull()?.text ?: "", 60), "", promised(lines, me, named))

    // "I'll call him tomorrow", in the speaker's own words. A question, an "if" or a "maybe", a goodbye and minutes from now
    // are not promises; what is only for the same day has to be said outright ("I'll", not "I can").
    private fun promised(lines: List<Said>, me: String, named: Set<String>): List<Item> {
        val out = ArrayList<Item>()
        for (l in lines) {
            if (l.who.isEmpty() || (named.isNotEmpty() && l.who !in named)) continue
            for (s in l.text.trim().split(SENTENCES)) {
                val p = plain(s)
                if (s.endsWith("?") || LOOSE.containsMatchIn(p)) continue
                if (!OWN.containsMatchIn(p) && !(l.who == me && MUST.containsMatchIn(p))) continue
                val until = due(p, l.at)
                if (until == 0L || (daysTo(until, l.at) == 0 && !OUTRIGHT.containsMatchIn(p))) continue
                val t = tidy(s.replace(OPENER, ""))
                if ((words(t) - WHEN).isEmpty()) continue
                out += Item(PROMISE, l.who, short(t, 200).replaceFirstChar { it.uppercase(Locale.US) }, l.id, l.at, short(l.text, 400), until)
            }
        }
        return out
    }

    // A text cut at a word, with "…" where it goes on.
    fun short(s: String, most: Int): String {
        val t = s.trim()
        if (t.length <= most) return t
        val at = t.lastIndexOf(' ', most - 1)
        return t.substring(0, if (at > most / 2) at else most - 1).trimEnd(' ', ',', ';', ':', '.') + "…"
    }

    private const val MARK = "(?:#|\\blines?\\s+#?)\\s*\\d{1,4}\\b"
    private val REFS = Regex("\\s*[\\[(]*\\s*$MARK(?:\\s*(?:,|;|and|&|-|–)?\\s*$MARK|\\s*(?:,|;|and|&|-|–)\\s*\\d{1,4}\\b)*\\s*[\\])]*",
        RegexOption.IGNORE_CASE)
    private val COUNT = Regex("\\d{1,4}")
    private val LAST = Regex("\\s*[\\[(](\\d{1,4}(?:\\s*(?:,|;|and|&|-|–)\\s*\\d{1,4})*)[\\])]\\s*$")
    private val PAREN = Regex("\\s*\\([^()]*\\)\\s*$")
    private val INNER = Regex("\\([^()]*\\)(?=.*\\w)")
    private val VOICE = Regex("\\bvoice \\d+\\b", RegexOption.IGNORE_CASE) // a label, not a number
    private val TIME = Regex("\\s*[\\[(]?\\s*\\b(?:(?:by|at|around|before|until|from) )?(\\d{1,2}):(\\d{2}) ?([AP]M)\\b\\s*[\\])]?",
        RegexOption.IGNORE_CASE)
    private val TIMES = Regex("\\b(\\d{1,2}):(\\d{2})\\b")
    private const val NOT = "(?!'t\\b| not\\b| never\\b)" // "i can" is not in "i can't"
    private val FIRST = Regex("\\b(?:i'll|i will|i'm going to|i am going to|i'm gonna|i can|i could|i should|i need to|i have to|i gotta|" +
        "i've got to|i got to|i promise|let me|we'll|we will)\\b$NOT")
    private val OWN = Regex("\\b(?:i'll|i will|i'm going to|i am going to|i'm gonna|i can|i promise|let me|we'll|we will)\\b$NOT")
    private val OUTRIGHT = Regex("\\b(?:i'll|i will|i promise|we'll|we will)\\b$NOT")
    private val MUST = Regex("\\bi (?:need to|have to|gotta|got to|must|should)\\b$NOT|\\bi've got to\\b") // one's own to-do
    private val LOOSE = Regex("\\b(?:if|unless|maybe|perhaps|might|we'll see|see (?:you|ya)|talk to you|be (?:right )?back|(?:have|got) to (?:say|admit)|" +
        "in (?:an?|\\w+|a few|a couple of) (?:seconds?|minutes?|hours?))\\b")
    private val OPENER = Regex("^(?:(?:okay|ok|yeah|yep|yes|sure|alright|all right|right|well|so|and|but|oh|perfect|great|good|fine|cool|no|um|uh)\\b[ ,.!]+)+",
        RegexOption.IGNORE_CASE)
    private val DECIDES = Regex("\\b(?:let's|agreed?|decid\\w+|deal|settled|sounds good|works(?= for| great| fine|[.,!]|$)|" +
        "(?:is|are|that's|it's) (?:good|fine)|fine (?:by|with) me|go(?:ing)? with|(?:all|you're|we're) set|do (?:it|that|this|both)|" +
        "pick(?:ed)?|choos\\w+|chosen?|book(?:ed)?|confirm\\w*|approv\\w+)\\b")
    private val ASKS = Regex("\\b(?:(?:can|could|would|will) you|please(?= \\w)|you(?: should| need to| have to|'ll have to)|don't forget|remember to|" +
        "make sure|need you to|let's|we should|we need to|we have to)\\b")
    private val YOURS = Regex("\\b(?:(?:can|could|would|will) you|please(?= \\w)|you(?: should| need to| have to|'ll have to)|need you to)\\b")
    private val TASK = Regex("^\\p{L}[\\p{L}\\p{N}' .-]{0,30}? (?:will|(?:is|are) going to|agreed to|promised to|offered to) ", RegexOption.IGNORE_CASE)
    private val WILL = Regex("\\b(?:will|going to|gonna)\\b|\\w'll\\b")

    // What was said in a chapter: its numbers, its days and its clock times.
    private class Known(val numbers: Set<Long>, val days: Set<String>, val times: Set<Int>)

    // sure: a promise only when someone made it, or was asked for it: "Sam will be at the party" is told about Sam.
    private fun item(kind: String, raw: String, lines: List<Said>, bags: List<Set<String>>, known: Known, me: String, sure: Boolean = false): Item? {
        var t = raw.replace(BULLET, "").replace(LABEL, "").trim()
        if (NONE.matches(t)) return null
        // The lines it names, taken out of the text; and a line's own time the model copied along.
        var refs = REFS.findAll(t).flatMap { COUNT.findAll(it.value) }.map { it.value.toInt() }.toList()
        t = t.replace(REFS, " ").replace(UNSAID, "")
        if (refs.isEmpty()) LAST.find(t)?.let { m ->
            refs = COUNT.findAll(m.groupValues[1]).map { it.value.toInt() }.toList()
            t = t.substring(0, m.range.first)
        }
        if (t.count { it == '(' } > t.count { it == ')' }) t = t.trimEnd() + ")"
        val clocks = lines.map { CLOCK.format(local(it.at)) }.toSet()
        t = TIME.replace(t) { m ->
            val (h, mm, half) = m.destructured
            if ("${h.toInt()}:$mm ${half.uppercase(Locale.US)}" in clocks && h.toInt() * 100 + mm.toInt() !in known.times) "" else m.value
        }
        t = tidy(t)
        if (t.length < 4) return null
        // "You will call the plumber" among the decisions: the promise of whoever said so.
        if (kind != PROMISE && TASK.containsMatchIn(t) && !speaker(t, lines, me)?.first.isNullOrEmpty())
            item(PROMISE, raw, lines, bags, known, me, true)?.let { if (it.who.isNotEmpty()) return it }
        var who = ""
        var named = false
        if (kind == PROMISE) speaker(t, lines, me)?.let { (id, rest) ->
            who = id
            named = true
            t = rest.replace(TO, "")
        }
        val bag = words(t.replace(VOICE, " "))
        val at = source(bag, refs, lines, bags)
        if (at < 0) return null
        val from = lines[at]
        fun has(r: Regex, i: Int) = r.containsMatchIn(plain(lines[i].text))
        fun around(before: Int, after: Int) = max(0, at - before)..min(lines.size - 1, at + after)
        var until = 0L
        if (kind == PROMISE) {
            val here = named && around(3, 3).any { lines[it].who == who }
            // "I'll do it" is its speaker's; "please call us" is not, but the other one's when just one is there; what was
            // asked of someone is theirs when they are there to say yes; nobody said they would, nor was asked: no promise.
            val sentence = plain(from.text.split(SENTENCES).maxByOrNull { s -> words(s).count { it in bag } } ?: "")
            if (has(FIRST, at)) who = from.who
            else if (who.isNotEmpty() && who == from.who && YOURS.containsMatchIn(sentence) &&
                around(2, 2).none { lines[it].who == who && has(FIRST, it) })
                who = around(2, 3).map { lines[it].who }.filter { it != from.who && it.isNotEmpty() }.distinct().singleOrNull() ?: ""
            else if (!here || (around(2, 2).none { lines[it].who == who && has(FIRST, it) } &&
                    !(around(2, 0).any { has(ASKS, it) } && around(0, 3).any { lines[it].who == who }))) {
                if (sure || !has(WILL, at)) return null
                if (!here) who = ""
            }
            // The day the model gives, when it is one said there: in the line itself, or beside it by someone who asks,
            // promises or only says when. Else the one in the very sentence that promises it. ("Put the concert (December 17) on
            // the calendar" is not for that day.)
            val near = around(2, 2).filter { it == at || has(FIRST, it) || has(ASKS, it) || '?' in lines[it].text ||
                lines[it].text.trim().split(' ').size <= 6 }.map { due(lines[it].text, from.at) }
            until = due(t.replace(INNER, " "), from.at)
            if (until == 0L || until !in near) {
                if (until > 0L) { // a day nobody said: without it, or the words themselves
                    t = t.replace(PAREN, "")
                    if (due(t, from.at) > 0L) t = short(from.text, 200)
                }
                until = plain(from.text).split(SENTENCES)
                    .firstOrNull { FIRST.containsMatchIn(it) || ASKS.containsMatchIn(it) }?.let { due(it, from.at) } ?: 0L
            }
        }
        if (NAMED.containsMatchIn(t)) t = short(from.text, 200)
        // A number, a day or a time nobody said: without the brackets it is in, or the words themselves.
        if (!told(t, known, until, from.at)) t = t.replace(PAREN, "")
        if (t.length < 4 || !told(t, known, until, from.at)) t = short(from.text, 200)
        val sort = if (kind == DECISION && around(2, 4).none { has(DECIDES, it) }) FACT else kind
        return Item(sort, who, you(t).replaceFirstChar { it.uppercase(Locale.US) }, from.id, from.at, short(from.text, 400), until)
    }

    private const val NAME = "\\p{Lu}[\\p{L}\\p{N}]+"
    private val USER = Regex("\\b(?:[Tt]he user(?: $NAME)?|User $NAME)(?:(['’]s)\\b| (is|was|has)\\b|(?= (?:\\w+ed|and|will|can|had|did|said|told|got|" +
        "went|made|took|gave|left|bought|sent|found|met|paid|saw|put|set)\\b)|(?=[,.;]|$))")
    private val NAMED = Regex("\\b(?:[Tt]he user(?:['’]s name)?|[Yy]ou) (?:is|was|are|were) $NAME(?: $NAME)?(?=\\s*(?:[.,;(]|$)| (?:and|who)\\b)")

    // "The user called" is "You called" here, and so is "User Nora called": the model guesses at the name. (NAMED: a guess
    // at who the user is, never kept.)
    private fun you(s: String) = USER.replace(s) { m ->
        val w = if (m.groupValues[1].isNotEmpty()) "your" else "you" + when (m.groupValues[2].lowercase(Locale.US)) {
            "is" -> " are"
            "was" -> " were"
            "has" -> " have"
            else -> ""
        }
        if (m.value[0] in "TU") w.replaceFirstChar { it.uppercase(Locale.US) } else w
    }

    // Every number, day and clock time in it was said. until: the day a promise is for; its date, or its weekday, is right then.
    private fun told(s: String, known: Known, until: Long = 0L, at: Long = 0L): Boolean {
        var p = plain(s).replace(VOICE, " ")
        if (until > 0L && due(p, at) == until) p = p.replace(DATE, " ").replace(DAYS, " ")
        return spoken(p.replace(TIMES, " "), known.numbers) && DAYS.findAll(p).all { it.groupValues[1] in known.days } &&
            TIMES.findAll(p).all { it.groupValues[1].toInt() * 100 + it.groupValues[2].toInt() in known.times }
    }

    // The clock times said, as hour * 100 + minutes: "six thirty", "2:15", "half past four"; an hour alone is that hour.
    private fun timesSaid(lines: List<Said>): Set<Int> {
        val out = HashSet<Int>()
        for (l in lines) {
            val w = Regex("[a-z]+|\\d+").findAll(plain(l.text)).map { it.value }.toList()
            val n = w.map { it.toIntOrNull() ?: SMALL[it]?.toInt() ?: -1 }
            for ((i, h) in n.withIndex()) {
                if (w[i] == "noon" || w[i] == "midnight") out += 1200
                if (h !in 0..23) continue
                out += h * 100
                val m = n.getOrElse(i + 1) { -1 }
                if (m in 0..59) out += h * 100 + m
                if (m in 20..50 && m % 10 == 0 && n.getOrElse(i + 2) { -1 } in 1..9) out += h * 100 + m + n[i + 2]
                val part = if (i < 2) 0 else when (w[i - 2]) {
                    "half" -> 30
                    "quarter" -> 15
                    else -> 0
                }
                if (part > 0 && (w[i - 1] == "past" || w[i - 1] == "after")) out += h * 100 + part
                if (part > 0 && (w[i - 1] == "to" || w[i - 1] == "till")) out += (if (h > 1) h - 1 else 12) * 100 + 60 - part
            }
        }
        return out
    }

    // The weekdays and months said, or meant ("tomorrow" on a Thursday: Friday).
    private fun daysSaid(lines: List<Said>): Set<String> {
        val out = HashSet<String>()
        for (l in lines) {
            for (m in DAYS.findAll(plain(l.text))) out += m.groupValues[1]
            val d = due(l.text, l.at)
            if (d > 0L) {
                out += local(d).dayOfWeek.name.lowercase(Locale.US)
                out += local(d).month.name.lowercase(Locale.US)
            }
        }
        return out
    }

    private val SENTENCES = Regex("(?<=[.!?])\\s+")

    private fun plain(s: String) = s.lowercase(Locale.US).replace('’', '\'')

    private fun tidy(s: String) = s.replace(Regex("\\(\\s*\\)|\\[\\s*\\]"), " ").replace(Regex("\\s+"), " ")
        .replace(Regex(" ([.,;:!?)])"), "$1").trim(' ', '-', '–', '—', ',', ';', ':', '.', '"', '“', '”')

    private val WHO = Regex("^(\\p{L}[\\p{L}\\p{N}' .-]{0,30}?)(?:\\s*:\\s*|\\s+(?:will|(?:is|are) going to|agreed to|promised to|offered to|has to|needs to)\\s+)(.+)$",
        RegexOption.IGNORE_CASE)
    private val TO = Regex("^(?:will|to|is going to) (?=\\w)", RegexOption.IGNORE_CASE)
    private val ME = setOf("you", "i", "me", "user", "the user")
    private val NOBODY = setOf("someone", "somebody", "unknown", "speaker", "they")

    // "Maria: book the hall", "You will call": whose it is by the model, and what. Null: no speaker's name in front.
    private fun speaker(t: String, lines: List<Said>, me: String): Pair<String, String>? {
        val m = WHO.find(t) ?: return null
        val n = m.groupValues[1].trim().lowercase(Locale.US)
        val rest = m.groupValues[2].trim()
        if (n in NOBODY) return "" to rest
        for (l in lines) {
            val name = l.name.lowercase(Locale.US)
            if (l.who.isNotEmpty() && name.isNotEmpty() && (name == n || name.startsWith("$n ") || n.startsWith("$name "))) return l.who to rest
        }
        return if (n in ME) me to rest else null
    }

    // The line a note comes from: the one it names (or the neighbour that clearly has more of its words), when these lines
    // have half of its words; else the line anywhere that has half of them, two at least; else the better one of two that
    // have them together (a question and its answer). -1: none.
    private fun source(bag: Set<String>, refs: List<Int>, lines: List<Said>, bags: List<Set<String>>): Int {
        if (bag.isEmpty()) return -1
        fun own(i: Int) = bag.count { it in bags[i] }
        for (r in refs) {
            val at = r - 1
            if (at !in lines.indices) continue
            val near = max(0, at - 2)..min(lines.size - 1, at + 2)
            if (bag.count { w -> near.any { w in bags[it] } } * 2 < bag.size) continue
            var best = at
            for (i in near) if (own(i) > own(best)) best = i
            return if (own(at) == 0 || own(best) >= own(at) + 2) best else at
        }
        var best = 0
        for (i in lines.indices) if (own(i) > own(best)) best = i
        if (own(best) >= 2 && own(best) * 2 >= bag.size) return best
        var pair = -1
        var most = 1
        for (i in 1 until lines.size) if (own(i) > 0 && own(i - 1) > 0) {
            val n = bag.count { it in bags[i - 1] || it in bags[i] }
            if (n > most) {
                most = n
                pair = i
            }
        }
        if (pair < 0 || most * 2 < bag.size) return -1
        return if (own(pair - 1) > own(pair)) pair - 1 else pair
    }

    // ------------------------------------------------ words

    private val STOP = ("the a an and or but of to in on at for from by with is are was were be been am do does did have has " +
        "had will would can could should shall may might it its this that these those there here i im ill ive id me my mine you " +
        "your youre youll youve he she his her hers him they them their theyll theyre we us our well weve were lets let so just " +
        "then than as if not no yes yeah okay ok um uh about going gonna go get got also too very really what who when where how " +
        "said says say agreed decided promised wants want need needs someone am pm oclock st nd rd th").split(' ').toSet()
    private val ROOTS = mapOf("sent" to "send", "bought" to "buy", "brought" to "bring", "made" to "make", "paid" to "pay",
        "told" to "tell", "took" to "take", "taken" to "take", "gave" to "give", "given" to "give", "met" to "meet", "found" to "find",
        "left" to "leave", "kept" to "keep", "written" to "write", "wrote" to "write", "chose" to "choose", "chosen" to "choose",
        "children" to "child", "people" to "person")

    // A text's words that carry its meaning, brought to one form ("boxes", "box"; "eleven thousand", "11,000").
    fun words(s: String): Set<String> {
        val out = LinkedHashSet<String>()
        for (w in s.lowercase(Locale.US).replace("'", "").replace("’", "").split(Regex("[^\\p{L}]+")))
            if (w.length > 1 && w !in STOP && w !in SMALL && w !in SCALE) out += root(w)
        for (n in spelled(s)) if (n > 1) out += n.toString()
        for ((_, n) in digits(s)) if (n > 1) out += n.toString()
        return out
    }

    private fun root(word: String): String {
        var w = ROOTS[word] ?: word
        w = when {
            w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
            w.length > 4 && (w.endsWith("ied") || w.endsWith("ies")) -> w.dropLast(3) + "y"
            w.length > 4 && (w.endsWith("ed") || w.endsWith("es")) -> w.dropLast(2)
            w.length > 3 && w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }
        if (w.length > 3 && w.endsWith("e")) w = w.dropLast(1)
        if (w.length > 3 && w[w.length - 1] == w[w.length - 2] && w[w.length - 1] !in "aeiou") w = w.dropLast(1)
        return w
    }

    private val WHEN by lazy { // (lazy: words() needs what is set further down)
        words("today tonight tomorrow morning afternoon evening night week month day later soon monday tuesday wednesday thursday " +
            "friday saturday sunday")
    }

    // The same thing twice, whatever day it is said for: most of the shorter one's words are in the other.
    fun same(a: String, b: String): Boolean {
        val x = words(a) - WHEN
        val y = words(b) - WHEN
        val n = min(x.size, y.size)
        val both = x.count { it in y }
        return if (n < 2) n == 1 && x == y else both * 10 >= n * 7
    }

    // How much of a search's words a text has, 0 ... 1.
    fun fit(query: Set<String>, text: String): Double {
        if (query.isEmpty()) return 0.0
        val t = words(text)
        return query.count { it in t }.toDouble() / query.size
    }

    // ------------------------------------------------ numbers

    private val SMALL = HashMap<String, Long>().apply {
        for ((i, w) in ("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen " +
            "seventeen eighteen nineteen").split(' ').withIndex()) put(w, i.toLong())
        for ((i, w) in "twenty thirty forty fifty sixty seventy eighty ninety".split(' ').withIndex()) put(w, (i + 2) * 10L)
        for ((i, w) in ("first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth thirteenth fourteenth " +
            "fifteenth sixteenth seventeenth eighteenth nineteenth twentieth").split(' ').withIndex()) put(w, i + 1L)
        put("thirtieth", 30L)
    }
    private val DIGITS = Regex("(\\d{1,3}(?:,\\d{3})+|\\d+)\\s?(k\\b|thousand\\b|million\\b)?", RegexOption.IGNORE_CASE)

    // Each number written with digits: as written, and with its "k", "thousand" or "million".
    private fun digits(s: String): List<Pair<Long, Long>> = DIGITS.findAll(s).map { m ->
        val n = m.groupValues[1].replace(",", "").take(12).toLong()
        n to n * when (m.groupValues[2].lowercase(Locale.US)) {
            "" -> 1L
            "million" -> 1_000_000L
            else -> 1000L
        }
    }.toList()

    // Every number in a text, written with digits or as words.
    fun numbers(s: String): Set<Long> = digits(s).flatMap { listOf(it.first, it.second) }.toSet() + spelled(s)

    private val SCALE = setOf("hundred", "thousand", "million")

    // The numbers written as words ("forty-two thousand": 42000).
    private fun spelled(s: String): Set<Long> {
        val out = HashSet<Long>()
        var total = 0L
        var now = 0L
        var any = false
        fun flush() {
            if (any) out += total + now
            total = 0
            now = 0
            any = false
        }
        for (w in s.lowercase(Locale.US).split(Regex("[^a-z]+"))) {
            val v = SMALL[w]
            when {
                v != null -> {
                    // "forty" "two" and "two hundred" "fifty" go on; "three" "five" are two numbers.
                    if (now > 0 && !(now % 100 == 0L || (now % 10 == 0L && v < 10))) flush()
                    now += v
                    any = true
                }
                w == "hundred" -> { now = max(1L, now) * 100; any = true }
                w == "thousand" -> { total += max(1L, now) * 1000; now = 0; any = true }
                w == "million" -> { total += max(1L, now) * 1_000_000; now = 0; any = true }
                w == "and" && any -> {}
                else -> flush()
            }
        }
        flush()
        return out
    }

    // Every number in the text is one that was said.
    private fun spoken(s: String, said: Set<Long>) = digits(s).all { (n, whole) -> n == 0L || n in said || whole in said }

    // ------------------------------------------------ days

    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val DATE = Regex("\\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sept?(?:ember)?|oct(?:ober)?|" +
        "nov(?:ember)?|dec(?:ember)?)\\.? (?:the )?(\\d{1,2})(?:st|nd|rd|th)?\\b")
    private val IN = Regex("\\bin (an?|one|two|three|four|five|six|seven|ten|\\d{1,2}) (day|week|month)s?\\b")
    private val WEEKDAY = Regex("\\b(last |next )?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b")
    private val THE = Regex("\\bthe (\\d{1,2})(?:st|nd|rd|th)\\b")
    private val SOON = Regex("\\b(?:today|tonight|this (?:morning|afternoon|evening)|end of (?:the )?day|on (?:the|my) way (?:home|back)|" +
        "in (?:an?|\\w+) (?:hours?|minutes?))\\b")
    // (Not "march" and "may": words as well.)
    private val DAYS = Regex("\\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday|january|february|april|june|july|august|september|" +
        "october|november|december)s?\\b")

    // The end of the day a text names, for something said at that time ("by Friday", "tomorrow", "on December 28",
    // "in two weeks"); 0: no day, or only a vague one ("next week").
    fun due(text: String, said: Long): Long {
        val t = text.lowercase(Locale.US)
        val day = local(said).toLocalDate()
        val d: LocalDate? = date(t, day)
        return if (d == null) 0L else d.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() - 1
    }

    private fun date(t: String, day: LocalDate): LocalDate? {
        DATE.find(t)?.let { m ->
            val month = MONTHS.indexOf(m.groupValues[1].take(3)) + 1
            val n = m.groupValues[2].toInt()
            val d = runCatching { LocalDate.of(day.year, month, n) }.getOrNull() ?: return null
            return if (d.isBefore(day)) runCatching { LocalDate.of(day.year + 1, month, n) }.getOrNull() else d
        }
        if ("day after tomorrow" in t) return day.plusDays(2)
        if (Regex("\\btomorrow\\b").containsMatchIn(t)) return day.plusDays(1)
        IN.find(t)?.let { m ->
            val n = m.groupValues[1].let { w -> if (w == "a" || w == "an") 1L else w.toLongOrNull() ?: SMALL[w] ?: return null }
            return when (m.groupValues[2]) {
                "day" -> day.plusDays(n)
                "week" -> day.plusWeeks(n)
                else -> day.plusMonths(n)
            }
        }
        WEEKDAY.find(t)?.let { m ->
            if (m.groupValues[1] == "last ") return null
            val want = DayOfWeek.valueOf(m.groupValues[2].uppercase(Locale.US)).value
            val ahead = (want - day.dayOfWeek.value + 7) % 7
            val d = day.plusDays(if (ahead == 0) 7L else ahead.toLong())
            // "next Friday" said on a Monday is not this week's.
            val sunday = day.plusDays(7L - day.dayOfWeek.value)
            return if (m.groupValues[1] == "next " && !d.isAfter(sunday)) d.plusDays(7) else d
        }
        THE.find(t)?.let { m ->
            val n = m.groupValues[1].toInt()
            for (k in 0L..2L) {
                val d = runCatching { day.plusMonths(k).withDayOfMonth(n) }.getOrNull() ?: continue
                if (!d.isBefore(day)) return d
            }
            return null
        }
        return if (SOON.containsMatchIn(t)) day else null
    }

    // Days from the day of `now` to the day a time is in: 0 today, 1 tomorrow, -1 yesterday.
    fun daysTo(at: Long, now: Long): Int = ChronoUnit.DAYS.between(local(now).toLocalDate(), local(at).toLocalDate()).toInt()

    // ------------------------------------------------ "remember that ..."

    class Kept(val kind: String, val text: String)

    private const val LEAD = "^\\W*(?:(?:okay|ok|so|and|um|uh|well|alright|all right|now|oh|hey|hi)[ ,.]+)*"
    // The name as the recognizer may write it.
    private val TOLD = Regex(LEAD + "(?:vox|box|fox|vocks|voks)[ ,.!:]+(?:(?:can|could|will|would) you )?(?:please[ ,]+)?" +
        "(?:remember|don'?t (?:let me )?forget|make a note|take a note|write down|keep in mind|note)(?: down)?\\b[ ,:.]*(that\\b|this\\b|to\\b|of\\b)?[ ,:.]*(.+)$",
        RegexOption.IGNORE_CASE)
    private val ALONE = Regex(LEAD + "(?:please[ ,]+)?(?:remember (that|this)\\b|note to self\\b|(?:make|take) a note\\b)[ ,:.]*(that\\b|this\\b|to\\b|of\\b)?[ ,:.]*(.+)$",
        RegexOption.IGNORE_CASE)
    private val TALK = Regex("^(?:time|day|night|one|guy|girl|man|woman|kid|place|movie|show|song|episode|scene|when|was|is|for)\\b",
        RegexOption.IGNORE_CASE)

    private val ASKED = Regex("\\b(?:can|could|will|would) you\\b", RegexOption.IGNORE_CASE)

    // What a sentence asks to keep: a thing to know (PIN) or to do ("remember to ...": a promise to oneself). Only when it
    // begins with it (after "hey vox"): "do you remember that day" is talk. Null: nothing.
    fun kept(sentence: String): Kept? {
        val s = sentence.replace('’', '\'').trim()
        if (s.endsWith("?") && !ASKED.containsMatchIn(s)) return null // "remember when we ...?" is a question
        val told = TOLD.find(s)
        val m = told ?: ALONE.find(s) ?: return null
        val n = m.groupValues.size
        val link = m.groupValues[n - 2].lowercase(Locale.US)
        val what = tidy(m.groupValues[n - 1].trimEnd('?', '!', ' '))
        if (words(what).isEmpty() || what.split(' ').size < 2) return null
        if (told == null && TALK.containsMatchIn(what)) return null
        return Kept(if (link == "to") PROMISE else PIN, what.replaceFirstChar { it.uppercase(Locale.US) })
    }
}
