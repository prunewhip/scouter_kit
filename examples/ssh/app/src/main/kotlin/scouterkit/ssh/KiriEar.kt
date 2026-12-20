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

    @Synchronized
    override fun text(samples: FloatArray): String {
        if (closed) return ""
        val s = recognizer.createStream()
        try {
            s.acceptWaveform(FloatArray(4800) + samples + FloatArray(4800), 16000)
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
