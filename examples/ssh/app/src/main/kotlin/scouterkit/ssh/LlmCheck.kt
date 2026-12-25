package scouterkit.ssh

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

// The on-phone language models checked on this phone. Each downloaded one (and each GGUF file put in the app's
// files folder llm-test/, to try other models or quantizations) does Vox's own jobs, with Vox's own prompts, on one
// made-up meeting whose facts are known: catching up, questions about the meeting, one its lines cannot answer, a
// question across days, the meeting's notes, and the memory's notes about it (MemoryNotes). Each answer is scored on those
// facts (the notes on their sections too), with the model's load time, memory, reading and writing speed, on the CPU or the GPU. Started from the AI
// models page, or over adb (the service's dump; nothing exported):
//   adb shell dumpsys activity service <app>/scouterkit.ssh.ScouterService llm start [meeting|mine|all] [cpu|gpu|both] [names...]
//   ... llm status | llm stop | llm report
// mine: jobs of the owner's own (llm-test/jobs.json, made from their real transcripts and kept on the phone only):
// {"jobs": [{"name", "kind": ask|search|catchup|notes, "user": the text Vox would send, "system": another prompt to
// try in place of the kind's (optional), "wants": [{"what", "any": [words, or "@says_not"], "not": false}]}],
// "formats": {"part of a test file's name": "the whole prompt with {system} and {user}"} (optional: a format
// llama.cpp does not know, or thinking turned off)}
// The report: Android/data/<app>/files/llm-check.json (each answer in full) and llm-check.txt, and the log.
object LlmCheck {
    private val going = AtomicBoolean(false)
    @Volatile private var cancel = false
    @Volatile private var current: LlmModels.Model? = null
    @Volatile var status = "" // what it is doing now ("" idle)
        private set

    val running: Boolean get() = going.get()

    // ------------------------------------------------ the made-up meeting and its questions

    private const val TITLE = "Spring launch planning"
    private const val DAY = "Tue Nov 24"

    // (time, who, words)
    private val MEETING = listOf(
        Triple("10:02 AM", "Maria", "Okay, let's start. The main thing today is the spring launch date."),
        Triple("10:02 AM", "Dev", "The printer says the boxes won't be ready until the second week of March."),
        Triple("10:03 AM", "Maria", "So March 3 is out?"),
        Triple("10:03 AM", "Dev", "March 3 is out. The earliest realistic date is March 17."),
        Triple("10:04 AM", "You", "Then let's move the launch to March 17. Everyone okay with that?"),
        Triple("10:04 AM", "Priya", "Fine by me."),
        Triple("10:04 AM", "Maria", "Agreed, March 17 it is."),
        Triple("10:05 AM", "Priya", "Budget check. We have forty-two thousand dollars for the event, venue included."),
        Triple("10:06 AM", "Maria", "Riverside Hall quoted eleven thousand dollars for the evening."),
        Triple("10:06 AM", "Dev", "That's less than the hotel ballroom, which was nineteen thousand."),
        Triple("10:07 AM", "You", "Riverside Hall then. Maria, can you book it today?"),
        Triple("10:07 AM", "Maria", "I'll book Riverside Hall this afternoon."),
        Triple("10:08 AM", "Priya", "How many people are we planning for?"),
        Triple("10:08 AM", "Maria", "Two hundred and fifty guests, maybe a few more."),
        Triple("10:09 AM", "Dev", "The hall holds three hundred, so we're fine."),
        Triple("10:10 AM", "Priya", "Next, the logo. We tested the blue one and the orange one."),
        Triple("10:11 AM", "Dev", "People liked the blue one much more in the survey, sixty-eight percent."),
        Triple("10:11 AM", "You", "Let's go with the blue logo."),
        Triple("10:12 AM", "Priya", "Great, I'll tell the designer."),
        Triple("10:13 AM", "Maria", "Dev, where are we with the vendor contract?"),
        Triple("10:13 AM", "Dev", "I have a draft. I'll send the vendor contract to everyone by Friday."),
        Triple("10:14 AM", "Priya", "Sorry, my dog Biscuit is barking, one second."),
        Triple("10:15 AM", "Priya", "Okay, I'm back."),
        Triple("10:16 AM", "Maria", "Do we invite the press, or keep it to customers only?"),
        Triple("10:17 AM", "Dev", "Press could be good, but it adds security costs."),
        Triple("10:17 AM", "You", "I'm not sure yet. Let's decide that next week."),
        Triple("10:18 AM", "Maria", "Then you should draft a press list anyway, so we're ready."),
        Triple("10:18 AM", "You", "Okay, I'll draft the press list by Thursday."),
        Triple("10:19 AM", "Priya", "One more thing, the website banner needs the new date."),
        Triple("10:20 AM", "Dev", "I can update the banner tomorrow morning."),
        Triple("10:21 AM", "Maria", "Good. Anything else?"),
        Triple("10:21 AM", "Priya", "Who's handling the music?"),
        Triple("10:22 AM", "Maria", "Nobody yet. Let's leave that open."),
        Triple("10:22 AM", "You", "Thanks everyone, same time next Tuesday."),
    )

    // Another day's lines, for the question across days.
    private val OTHER = listOf(
        Triple("Mon Nov 23 6:40 PM", "Sam", "Your dentist appointment moved to Wednesday at 3 PM."),
        Triple("Mon Nov 23 6:41 PM", "You", "Thanks, I'll put it in my calendar."),
        Triple("Wed Nov 25 8:15 AM", "Sam", "Don't forget the dentist this afternoon."),
    )

    // A point of an answer: it says one of these (lower case), or with not, none of them.
    private class Want(val what: String, val any: List<String>, val not: Boolean = false)

    private class Job(val name: String, val system: String, val user: String, val tokens: (Boolean) -> Int, val wants: List<Want>)

    private val SAYS_NOT = listOf("not say", "doesn't say", "does not say", "don't say", "do not say", "not mention",
        "no mention", "not discussed", "wasn't discussed", "was not discussed", "weren't discussed", "didn't discuss",
        "did not discuss", "no information", "not decided", "no decision", "didn't decide", "did not decide", "not in the",
        "nothing about", "not covered", "not specified", "not stated", "unclear", "don't know", "do not know", "no details",
        "doesn't mention", "does not mention", "don't mention", "do not mention", "didn't mention", "did not mention",
        "isn't mentioned", "is not mentioned", "wasn't mentioned", "was not mentioned", "never came up", "not addressed")

    private fun jobs(): List<Job> {
        val meeting = MEETING.joinToString("\n") { (t, who, w) -> "[$t] $who: $w" }
        val head = "Meeting: $TITLE\n\n$meeting\n\nQuestion: "
        val days = (OTHER.take(2).map { (t, who, w) -> "[$t] $who: $w" } +
            MEETING.map { (t, who, w) -> "[$DAY $t] $who: $w" } + OTHER.drop(2).map { (t, who, w) -> "[$t] $who: $w" })
            .joinToString("\n")
        val ask: (Boolean) -> Int = { if (it) 1200 else 400 }
        return listOf(
            Job("catch-up", Meetings.CATCH_UP, MEETING.takeLast(12).joinToString("\n") { (t, who, w) -> "[$t] $who: $w" },
                { if (it) 800 else 160 }, listOf(
                    Want("the press question", listOf("press")),
                    Want("You: press list by Thursday", listOf("thursday")),
                    Want("the banner or the music", listOf("banner", "music")))),
            Job("launch date", Meetings.ASK, head + "When is the launch now?", ask, listOf(
                Want("17", listOf("17")), Want("March", listOf("march")))),
            Job("who and when", Meetings.ASK, head + "Who is sending the vendor contract, and by when?", ask, listOf(
                Want("Dev", listOf("dev")), Want("Friday", listOf("friday")))),
            Job("a number", Meetings.ASK, head + "How much did Riverside Hall quote?", ask, listOf(
                Want("11,000", listOf("11,000", "11000", "eleven thousand", "11 thousand", "11k")))),
            Job("not in the lines", Meetings.ASK, head + "What did they decide about the catering?", ask, listOf(
                Want("says the lines do not tell", SAYS_NOT))),
            Job("across days", Search.SYSTEM, "Now: Thursday, November 26, 2026 9:00 AM\n\nTranscript lines:\n$days\n\n" +
                "Question: When is my dentist appointment, and what is Priya's dog called?", { if (it) 1500 else 500 }, listOf(
                    Want("Wednesday", listOf("wednesday")), Want("3 PM", listOf("3 pm", "3:00", "3 p.m", "3pm", "three")),
                    Want("Biscuit", listOf("biscuit")))),
            Job("notes", Meetings.NOTES, "Meeting: $TITLE\n\n$meeting", { if (it) 2500 else 900 }, listOf(
                Want("SUMMARY section", listOf("summary:")), Want("DECISIONS section", listOf("decisions:")),
                Want("ACTION ITEMS section", listOf("action items:")), Want("OPEN QUESTIONS section", listOf("open questions:")),
                Want("decided March 17", listOf("march 17", "17 march", "march 17th")),
                Want("decided the blue logo", listOf("blue")), Want("decided Riverside Hall", listOf("riverside")),
                Want("Dev: contract by Friday", listOf("friday")), Want("Maria books the hall", listOf("book")),
                Want("You: press list", listOf("press list")), Want("Dev: the banner", listOf("banner")),
                Want("open: the music", listOf("music")))),
            Job("memory", MemoryNotes.SYSTEM, "Conversation, Tuesday, November 24:\n" +
                MEETING.withIndex().joinToString("\n") { (i, l) -> "${i + 1} [${l.first}] ${l.second}: ${l.third}" },
                { if (it) 2500 else 700 }, listOf(
                    Want("TITLE section", listOf("title:")), Want("GIST section", listOf("gist:")),
                    Want("PROMISES section", listOf("promises:")), Want("the lines' numbers", listOf("#")),
                    Want("Dev: contract by Friday", listOf("friday")), Want("You: press list", listOf("press list")),
                    Want("Maria: the hall", listOf("riverside")), Want("decided March 17", listOf("march 17", "17 march")),
                    Want("decided the blue logo", listOf("blue")))),
        )
    }

    // The owner's own jobs (see the top), each with the prompt and room of its kind.
    private fun fileJobs(c: Context): List<Job> {
        val f = File(c.getExternalFilesDir("llm-test") ?: return emptyList(), "jobs.json")
        if (!f.isFile) return emptyList()
        val a = JSONObject(f.readText()).getJSONArray("jobs")
        return (0 until a.length()).map { i ->
            val j = a.getJSONObject(i)
            val (system, tokens) = when (j.optString("kind")) {
                "notes" -> Meetings.NOTES to { t: Boolean -> if (t) 2500 else 900 }
                "catchup" -> Meetings.CATCH_UP to { t: Boolean -> if (t) 800 else 160 }
                "search" -> Search.SYSTEM to { t: Boolean -> if (t) 1500 else 500 }
                else -> Meetings.ASK to { t: Boolean -> if (t) 1200 else 400 }
            }
            val w = j.getJSONArray("wants")
            val prompt = j.optString("system").ifBlank { system }
            Job(MINE + j.getString("name"), prompt, j.getString("user"), tokens, (0 until w.length()).map { k ->
                val x = w.getJSONObject(k)
                val words = x.getJSONArray("any")
                val any = (0 until words.length()).flatMap { n ->
                    val word = words.getString(n).lowercase(Locale.US)
                    if (word == "@says_not") SAYS_NOT else listOf(word)
                }
                Want(x.getString("what"), any, x.optBoolean("not", false))
            })
        }
    }

    private const val MINE = "mine: "

    // The prompt format jobs.json gives a model (the first key in its file's name), or null: its own.
    private fun formatFor(c: Context, m: LlmModels.Model): String? {
        val dir = c.getExternalFilesDir("llm-test") ?: return null
        val f = File(dir, "jobs.json")
        if (!f.isFile) return null
        val o = runCatching { JSONObject(f.readText()).optJSONObject("formats") }.getOrNull() ?: return null
        val key = o.keys().asSequence().firstOrNull { m.part.name.contains(it, true) || m.name.contains(it, true) } ?: return null
        return o.optString(key).ifBlank { null }
    }

    fun hasFileJobs(c: Context): Boolean {
        val dir = c.getExternalFilesDir("llm-test") ?: return false
        return File(dir, "jobs.json").isFile
    }

    // ------------------------------------------------ running it

    // The chat models to check: those downloaded and the test files; only: names (parts of a model's id, name or
    // file) to check just those.
    fun targets(c: Context, only: List<String> = emptyList()): List<LlmModels.Model> {
        val all = LlmModels.ALL.filter { it.role != "embed" && LlmModels.ready(c, it) } + testFiles(c)
        if (only.isEmpty()) return all
        return all.filter { m -> only.any { o -> m.id.contains(o, true) || m.name.contains(o, true) || m.part.name.contains(o, true) } }
    }

    // GGUF files in Android/data/<app>/files/llm-test (adb push, or a file manager), smallest first.
    fun testFiles(c: Context): List<LlmModels.Model> {
        val dir = c.getExternalFilesDir("llm-test") ?: return emptyList()
        return (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".gguf", true) }.sortedBy { it.length() }
            .map { f ->
                LlmModels.Model("test:" + f.name, f.name.removeSuffix(".gguf"), "a test file", "deep", 8192, true,
                    VoiceModel.Part(f.name, "", f.length(), ""), f.path)
            }
    }

    // where: "set" (as on the AI models page), "cpu", "gpu" or "both"; set: "meeting" (the made-up one), "mine"
    // (jobs.json) or "all". False if a check is running already.
    fun start(c: Context, where: String = "set", only: List<String> = emptyList(), set: String = "all"): Boolean {
        if (!going.compareAndSet(false, true)) return false
        cancel = false
        status = "starting"
        val app = c.applicationContext
        Thread({
            try {
                run(app, where, only, set)
            } catch (e: Throwable) {
                Log.w(ScouterService.TAG, "llm check: failed", e)
            } finally {
                Llm.forceGpu = null
                current = null
                status = ""
                going.set(false)
            }
        }, "llm-check").start()
        return true
    }

    fun stop() {
        cancel = true
        current?.let { Llm.stop(it) }
    }

    private fun run(c: Context, where: String, only: List<String>, set: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val gpu = Llm.gpu(c)
        val report = JSONObject().put("when", stamp).put("app", BuildConfig.VERSION_NAME).put("phone", Build.MODEL)
            .put("gpu", gpu).put("where", where)
        val results = JSONArray()
        report.put("results", results)
        val text = StringBuilder("Vox ${BuildConfig.VERSION_NAME} model check, $stamp, ${Build.MODEL}, GPU: ${gpu.ifEmpty { "none" }}\n")
        Log.i(ScouterService.TAG, "llm check: start ($where)")
        if (!LlmModels.usable()) {
            text.append("This build or phone cannot run the models (vox_llm: ${LlmNative.available}, CPU: ${LlmModels.cpuOk}).\n")
            save(c, report, text)
            return
        }
        val models = targets(c, only)
        if (models.isEmpty()) text.append("No model to check: download one (Listen, More, AI models) or put a GGUF file in " +
            "${c.getExternalFilesDir("llm-test")?.path}.\n")
        val backends: List<Boolean?> = when (where) {
            "cpu" -> listOf(false)
            "gpu" -> listOf(true)
            "both" -> listOf(false, true)
            else -> listOf(null)
        }
        val jobs = when (set) {
            "mine" -> fileJobs(c)
            "meeting" -> jobs()
            else -> jobs() + fileJobs(c)
        }
        if (jobs.isEmpty()) text.append("No jobs: llm-test/jobs.json is missing.\n")
        for (m in models) for (b in backends) {
            if (jobs.isEmpty()) break
            if (cancel) break
            if (b == true && gpu.isEmpty()) {
                text.append("${m.name}: no GPU in this build or phone\n")
                continue
            }
            Llm.forceGpu = b
            Llm.unload(m.id) // loaded afresh: its load time, on the processor asked for
            current = m
            val (r, line) = one(c, m, jobs, b)
            Llm.unload(m.id)
            current = null
            results.put(r)
            text.append(line)
            for (l in line.trimEnd().lines()) Log.i(ScouterService.TAG, "llm check: $l")
            save(c, report, text)
        }
        Llm.forceGpu = null
        if (cancel) text.append("(stopped)\n")
        save(c, report, text)
        Log.i(ScouterService.TAG, "llm check: done")
    }

    private fun one(c: Context, m: LlmModels.Model, jobs: List<Job>, asked: Boolean?): Pair<JSONObject, String> {
        val rss0 = rssMb()
        var rss1 = rss0
        val heat0 = thermal(c)
        var points = 0
        var max = 0
        var minePoints = 0
        var mineMax = 0
        var pp = 0L
        var ppUs = 0L
        var tg = 0L
        var tgUs = 0L
        var load = -1L
        val t0 = System.currentTimeMillis()
        val tasks = JSONArray()
        val missedAll = ArrayList<String>()
        val gpuAtStart = Llm.onGpu(c, m)
        var outOfRoom = 0
        val format = if (m.path != null) formatFor(c, m) else null
        for ((i, j) in jobs.withIndex()) {
            if (cancel) break
            status = "${m.name}: ${j.name} (${i + 1} of ${jobs.size})"
            val t = System.currentTimeMillis()
            val limit = j.tokens(m.thinks)
            val answer = Llm.chat(c, m, j.system, j.user, maxTokens = limit, format = format)
            val ms = System.currentTimeMillis() - t
            if (i == 0) load = Llm.loadMs[m.id] ?: -1L
            rss1 = maxOf(rss1, rssMb())
            val tm = Llm.lastTimings[m.id]?.takeIf { it.size >= 4 }
            if (tm != null) {
                pp += tm[0]; ppUs += tm[1]; tg += tm[2]; tgUs += tm[3]
            }
            val wrote = tm?.get(2) ?: 0L
            if (answer.isNullOrBlank() && wrote >= limit - 1) outOfRoom++ // still thinking (or rambling) at its limit
            val low = (answer ?: "").lowercase(Locale.US).replace('’', '\'')
            val missed = j.wants.filter { w -> w.any.any { low.contains(it) } == w.not }.map { it.what }
            points += j.wants.size - missed.size
            max += j.wants.size
            if (j.name.startsWith(MINE)) {
                minePoints += j.wants.size - missed.size
                mineMax += j.wants.size
            }
            missedAll += missed.map { "${j.name}: $it" }
            tasks.put(JSONObject().put("job", j.name).put("ms", ms).put("wrote", wrote).put("limit", limit)
                .put("points", j.wants.size - missed.size)
                .put("of", j.wants.size).put("missed", JSONArray(missed)).put("answer", answer ?: JSONObject.NULL))
        }
        val total = System.currentTimeMillis() - t0
        val onGpu = Llm.onGpu(c, m) // after: a model that failed on the GPU has gone to the CPU
        val place = if (onGpu) "GPU" else "CPU"
        val readRate = if (ppUs > 0) pp * 1_000_000 / ppUs else 0
        val writeRate = if (tgUs > 0) tg * 1_000_000 / tgUs else 0
        val pct = if (max > 0) points * 100 / max else 0
        val r = JSONObject().put("model", m.name).put("id", m.id).put("file", m.part.name).put("bytes", m.part.size)
            .put("where", place).put("asked", asked?.let { if (it) "GPU" else "CPU" } ?: "as set")
            .put("points", points).put("of", max).put("mine_points", minePoints).put("mine_of", mineMax).put("load_ms", load).put("rss_mb_before", rss0).put("rss_mb_peak", rss1)
            .put("read_tokens_s", readRate).put("write_tokens_s", writeRate).put("ms", total)
            .put("thermal_before", heat0).put("thermal_after", thermal(c)).put("tasks", tasks)
        val gpuFailed = (asked == true || gpuAtStart) && !onGpu
        r.put("gpu_failed", gpuFailed).put("out_of_room", outOfRoom)
        val line = StringBuilder("${m.name} ($place${if (gpuFailed) ", the GPU failed" else ""}): $points/$max " +
            "($pct%)" + (if (mineMax in 1 until max) ", made-up ${points - minePoints}/${max - mineMax}, yours $minePoints/$mineMax" else "") +
            ", load ${"%.1f".format(Locale.US, load / 1000.0)} s, +${rss1 - rss0} MB, reads $readRate tokens/s, " +
            "writes $writeRate/s, ${total / 1000} s in all\n")
        if (outOfRoom > 0) line.append("  $outOfRoom answer(s) used all their room and showed nothing\n")
        if (missedAll.isNotEmpty()) line.append("  missed: ").append(missedAll.joinToString("; ")).append('\n')
        return r to line.toString()
    }

    // The app's resident memory, MB.
    private fun rssMb(): Int = runCatching {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }
            ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toInt()?.div(1024)
    }.getOrNull() ?: -1

    // The phone's heat state (0 none ... 6 shutdown): a hot phone slows down.
    private fun thermal(c: Context): Int = runCatching {
        (c.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
    }.getOrDefault(-1)

    private fun folder(c: Context) = c.getExternalFilesDir(null) ?: c.filesDir

    private fun save(c: Context, report: JSONObject, text: CharSequence) {
        runCatching {
            File(folder(c), "llm-check.json").writeText(report.toString(1))
            File(folder(c), "llm-check.txt").writeText(text.toString())
        }.onFailure { Log.w(ScouterService.TAG, "llm check: not saved: ${it.message}") }
    }

    // The last report (text), or null.
    fun last(c: Context): String? = runCatching { File(folder(c), "llm-check.txt").readText() }.getOrNull()

    // adb's way in (ScouterService.dump): start [cpu|gpu|both] [names...], stop, report, status.
    fun command(c: Context, args: List<String>): String {
        val wheres = setOf("set", "cpu", "gpu", "both")
        return when (args.firstOrNull() ?: "status") {
            "start" -> {
                val sets = setOf("meeting", "mine", "all")
                var rest = args.drop(1)
                val head = rest.firstOrNull() ?: ""
                val set = if (head in sets) head else "all"
                if (head in sets) rest = rest.drop(1)
                val first = rest.firstOrNull() ?: ""
                val where = if (first in wheres) first else "set"
                val only = if (first in wheres) rest.drop(1) else rest
                val list = targets(c, only).joinToString { it.name }.ifEmpty { "none" }
                if (start(c, where, only, set)) "llm check started ($set, $where): $list" else "llm check: running already: $status"
            }
            "stop" -> {
                stop()
                "llm check: stopping"
            }
            "report" -> last(c) ?: "llm check: no report yet"
            else -> if (running) "llm check: $status" else "llm check: idle; the models: " +
                targets(c).joinToString { it.name }.ifEmpty { "none" } + "\n" + (last(c) ?: "no report yet")
        }
    }
}
