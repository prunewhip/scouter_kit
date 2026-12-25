package scouterkit.ssh

import android.content.Context
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.Vad
import java.io.File

// The live speech model for voice control: NVIDIA's Parakeet unified 0.6B, streaming in 240 ms chunks (NeMo, int8,
// as sherpa-onnx converted it; CC-BY-4.0): words come while they are said. Its files (663 MB) at a commit, each checked
// by its SHA-256: sherpa-onnx's release page replaces its archives (2026-12-25, with the weights in a file of their own).
object LiveModel {
    const val NAME = "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-streaming-240ms"
    private const val HF = "https://huggingface.co/csukuangfj2/$NAME/resolve/188005017eb5516adf14e7355fbd919e6a36d704"
    private val parts = listOf(
        VoiceModel.Part("encoder.int8.onnx", "$HF/encoder.int8.onnx", 654046150, "73daf5bbfdf5523f6feb772fddc6b155c78992b893a2fb497b97aaac0c9121de"),
        VoiceModel.Part("decoder.int8.onnx", "$HF/decoder.int8.onnx", 7257777, "34fea72425d2506600772ba191a6d3f99c0710abdb68d9a3dc89fa8cb2aa473a"),
        VoiceModel.Part("joiner.int8.onnx", "$HF/joiner.int8.onnx", 1735860, "869f43f7d24595c55581ad3bf249a935fb8a71389fbdaa7504b9f46f93140f8a"),
        VoiceModel.Part("tokens.txt", "$HF/tokens.txt", 8952, "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
    )
    val bytes = parts.sumOf { it.size }

    @Volatile var progress = -1L // bytes in place while downloading, else -1
    @Volatile var problem: String? = null

    fun dir(c: Context) = File(c.filesDir, "voice/$NAME")
    fun file(c: Context, name: String) = File(dir(c), name)
    // Marked when whole: also one unpacked from the archive (up to 1.53), whatever its files' sizes.
    fun ready(c: Context) = File(dir(c), ".complete").exists() && parts.all { file(c, it.name).length() > 0 }

    // What is missing, going on from a partial file; blocks. Null when ready, else why not.
    fun download(c: Context): String? {
        problem = null
        return try {
            if (!ready(c)) {
                oldArchive(c).delete()
                VoiceModel.fetch(dir(c), parts) { progress = it }
                File(dir(c), ".complete").writeText(NAME)
            }
            null
        } catch (e: Exception) {
            problem = e.message ?: "the download stopped"
            problem
        } finally {
            progress = -1
        }
    }

    fun delete(c: Context) {
        dir(c).deleteRecursively()
        oldArchive(c).delete()
    }

    // A download stopped half way before 1.54: up to 500 MB nothing would use.
    private fun oldArchive(c: Context) = File(c.filesDir, "voice/$NAME.tar.bz2.part")
}

// Live speech to text: samples in (16 kHz mono, any block size), the words so far (partial) and each phrase when it
// ends (final). Two engines: the streaming Parakeet (words at each 240 ms chunk, phrase ends from its own endpoint
// rules), or, until that model is there, the phrase Parakeet with Silero VAD read again every 250 ms (slower, never
// nothing).
interface LiveRecognizer {
    val name: String
    // Feeds samples; calls partial(text) when the words so far changed and final(text) when a phrase ended.
    fun feed(samples: FloatArray, n: Int, partial: (String) -> Unit, final: (String) -> Unit)
    // Ends the phrase under way now (push to talk let go): its text, or "".
    fun flush(): String
    // Held (the left TouchBar): everything from now until flush() is one phrase, never cut at a pause.
    fun hold(on: Boolean) {}
    fun release()
}

// The streaming Parakeet: loads in a few seconds (kept while voice control can be used).
class StreamingRecognizer(c: Context, trailingSilence: Float = 0.6f) : LiveRecognizer {
    override val name = "Parakeet live"
    private val rec: OnlineRecognizer
    private var stream: OnlineStream
    private var last = ""

    init {
        fun f(n: String) = LiveModel.file(c, n).path
        rec = OnlineRecognizer(null, OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = f("encoder.int8.onnx"), decoder = f("decoder.int8.onnx"),
                    joiner = f("joiner.int8.onnx")),
                tokens = f("tokens.txt"), numThreads = 4),
            // a phrase ends at trailingSilence of quiet after words (commands are short), at 2.4 s of quiet
            // with none, or after 20 s
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, trailingSilence, 0f),
                rule3 = EndpointRule(false, 0f, 20f)),
            enableEndpoint = true, decodingMethod = "greedy_search"))
        stream = rec.createStream()
    }

    @Synchronized
    override fun feed(samples: FloatArray, n: Int, partial: (String) -> Unit, final: (String) -> Unit) {
        stream.acceptWaveform(if (n == samples.size) samples else samples.copyOf(n), 16000)
        while (rec.isReady(stream)) rec.decode(stream)
        val t = rec.getResult(stream).text.trim()
        if (t != last) {
            last = t
            if (t.isNotEmpty()) partial(t)
        }
        if (!holding && rec.isEndpoint(stream)) {
            if (t.isNotEmpty()) final(t)
            rec.reset(stream)
            last = ""
        }
    }

    @Volatile private var holding = false
    override fun hold(on: Boolean) { holding = on }

    @Synchronized
    override fun flush(): String {
        // what is still in the model's look-ahead comes out with a little silence
        stream.acceptWaveform(FloatArray(8000), 16000)
        while (rec.isReady(stream)) rec.decode(stream)
        val t = rec.getResult(stream).text.trim()
        rec.reset(stream)
        last = ""
        return t
    }

    @Synchronized
    override fun release() {
        runCatching { stream.release() }
        rec.release()
    }
}

// The fallback: the phrase Parakeet (Parakeet.use) with Silero VAD, the phrase so far read again every 250 ms from
// a quarter second in (the old listener waited half a second and read every 0.6 s). Commands come one after another
// without waiting for a prompt, so a phrase's soft start ("sc" of scroll, "h" of help) must not be lost: the VAD is
// more sensitive than the push-to-talk one, and the phrase read is our own buffer from 0.5 s before the VAD heard
// speech (its own segment starts where it heard it: "scroll up" came out as "roll up").
class PhraseRecognizer(private val engine: VoiceEngine) : LiveRecognizer {
    override val name = "Parakeet (phrases)"
    private val vad = Vad(null, engine.vadConfig.copy(sileroVadModelConfig = engine.vadConfig.sileroVadModelConfig.copy(
        threshold = 0.4f, minSpeechDuration = 0.12f, minSilenceDuration = 0.7f)))
    private val window = FloatArray(512)
    private var fill = 0
    private val before = Floats()
    private val phrase = Floats()
    private var speaking = false
    private var lastPartialAt = 0L
    private var holding = false

    // Held: the phrase starts now (with the last 0.6 s before the press) and runs to the release, whatever the VAD
    // says: a sentence with pauses is read whole, with its context ("then" stays "then", not a lone "Ten").
    @Synchronized
    override fun hold(on: Boolean) {
        if (on == holding) return
        holding = on
        if (on && !speaking) {
            speaking = true
            phrase.clear()
            phrase.add(before.toArray(), before.size)
            before.clear()
        }
    }

    @Synchronized
    override fun feed(samples: FloatArray, n: Int, partial: (String) -> Unit, final: (String) -> Unit) {
        for (i in 0 until n) {
            window[fill++] = samples[i]
            if (fill == window.size) {
                vad.acceptWaveform(window.copyOf())
                fill = 0
            }
        }
        if (speaking) phrase.add(samples, n) else {
            before.add(samples, n)
            before.keepLast(9600)
        }
        if (!speaking && vad.isSpeechDetected()) {
            speaking = true
            phrase.clear()
            phrase.add(before.toArray(), before.size)
            before.clear()
        }
        val now = android.os.SystemClock.elapsedRealtime()
        // the words so far, read again every 250 ms (every 700 ms once the phrase is past 6 s: a long hold)
        if (speaking && now - lastPartialAt > (if (phrase.size > 96_000) 700 else 250) && phrase.size > 4000) {
            lastPartialAt = now
            val t = engine.text(phrase.toArray())
            if (t.isNotEmpty()) partial(t)
        }
        while (!vad.empty()) {
            val seg = vad.front()
            vad.pop()
            if (holding) continue // held: no phrase ends at a pause; the release reads it all
            // our buffer (from before the VAD heard it) when it holds the phrase, else the VAD's segment
            val audio = if (speaking && phrase.size >= seg.samples.size) phrase.toArray() else seg.samples
            speaking = false
            phrase.clear()
            val t = engine.text(audio)
            if (t.isNotEmpty()) final(t)
        }
    }

    @Synchronized
    override fun flush(): String {
        val t = if (speaking && phrase.size > 3200) engine.text(phrase.toArray()) else ""
        speaking = false
        phrase.clear()
        vad.reset()
        return t
    }

    @Synchronized
    override fun release() {
        runCatching { vad.release() }
        Parakeet.done("vc")
    }
}
