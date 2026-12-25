package scouterkit.ssh

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.max

// Radio Kiri's ear: what the player said (SenseVoice, on the phone; nothing leaves it), and how near that is to the
// phrase. The model writes a beginner's Japanese partly in Latin letters, as it sounds to it ("omachhi kdaai"), so the
// grade is by sound, not by spelling: both sides become rough sounds (KiriSounds), vowels weigh little, and the usual
// mix-ups of a beginner cost little.
class KiriEar(c: Context) : Transcriber {
    private val recognizer = OfflineRecognizer(null, OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            senseVoice = OfflineSenseVoiceModelConfig(model = File(ToneModel.dir(c), "model.int8.onnx").path, language = "ja",
                useInverseTextNormalization = false),
            tokens = File(ToneModel.dir(c), "tokens.txt").path, numThreads = 2)))

    // A beginner stops to think between two words: what is said ends at 0.9 s of quiet.
    override val vadConfig = VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = File(dir(c), VAD).path, threshold = 0.4f,
        minSilenceDuration = 0.9f, minSpeechDuration = 0.15f, windowSize = 512, maxSpeechDuration = 10f), sampleRate = 16000)

    private var closed = false
    @Volatile var seconds = 0.0 // how long the last of it was
        private set
    @Volatile var curve = FloatArray(0) // and how loud from moment to moment: its rhythm
        private set
    @Volatile private var took = 0L // ms it needed to read it
    @Volatile var live: Boolean? = null // a debug build's test: read while it is being said, always or never

    // Heard twice, with quiet around it and without: a line for each, as road noise seldom spoils both the same way (the
    // better one counts: 91 to 95% of a beginner's phrases pass at 5 to 10 dB over the road, of one reading 84 to 87%).
    @Synchronized
    override fun text(samples: FloatArray): String {
        if (closed) return ""
        val from = android.os.SystemClock.elapsedRealtime()
        seconds = samples.size / 16000.0
        val x = calm(samples)
        curve = KiriSounds.curve(x)
        val t = listOf(read(FloatArray(4800) + x + FloatArray(4800)), read(x)).filter { it.isNotEmpty() }.distinct().joinToString("\n")
        took = android.os.SystemClock.elapsedRealtime() - from
        Log.i(ScouterService.TAG, "kiri: ${samples.size / 16} ms of speech read in $took ms")
        return t
    }

    @Synchronized
    override fun partial(samples: FloatArray): String {
        if (closed || !(live ?: (took <= SLOW))) return "" // a slow phone: the answer itself would come late
        val from = android.os.SystemClock.elapsedRealtime()
        val t = read(calm(samples))
        took = 2 * (android.os.SystemClock.elapsedRealtime() - from) // an answer is read twice
        return t
    }

    // The road's rumble out: everything below 250 Hz, gently, twice.
    private fun calm(samples: FloatArray): FloatArray {
        val x = samples.copyOf()
        val a = (1 / (1 + 2 * Math.PI * 250 / 16000)).toFloat()
        repeat(2) {
            var before = 0f
            var out = 0f
            for (i in x.indices) {
                out = a * (out + x[i] - before)
                before = x[i]
                x[i] = out
            }
        }
        return x
    }

    private fun read(x: FloatArray): String {
        val s = recognizer.createStream()
        try {
            s.acceptWaveform(x, 16000)
            recognizer.decode(s)
            return recognizer.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }

    @Synchronized
    override fun release() {
        if (closed) return
        closed = true
        recognizer.release()
    }

    companion object {
        private const val VAD = "silero_vad.onnx"
        private const val SLOW = 800L // ms
        private val vad = VoiceModel.parts.filter { it.name == VAD }
        val megabytes = ((ToneModel.bytes + vad.sumOf { it.size }) / 1_000_000).toInt()

        @Volatile var fetching = false
            private set
        @Volatile var problem: String? = null
            private set
        val percent: Int get() = (max(ToneModel.progress, 0L) * 100 / ToneModel.bytes).toInt()

        private fun dir(c: Context) = File(c.filesDir, "voice/kiri")
        fun ready(c: Context) = ToneModel.ready(c) && vad.all { File(dir(c), it.name).length() == it.size }

        // Fetches what is missing: by itself where the network costs nothing, else when asked. done: on its own thread.
        fun fetch(c: Context, asked: Boolean, done: () -> Unit) {
            val a = c.applicationContext
            if (fetching || ready(a) || ToneModel.progress >= 0) return
            if (!asked && a.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false) return
            fetching = true
            problem = null
            Thread({
                try {
                    VoiceModel.fetch(dir(a), vad) {}
                    if (!ToneModel.ready(a)) problem = ToneModel.download(a)
                } catch (e: Exception) {
                    problem = e.message ?: "the download stopped"
                } finally {
                    fetching = false
                }
                Log.i(ScouterService.TAG, "kiri: the ear is ${if (ready(a)) "here" else "not here: $problem"}")
                done()
            }, "kiri-ear-fetch").start()
        }
    }
}
