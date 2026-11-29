// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import helium314.keyboard.latin.utils.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Dictation on the phone, without the network: NVIDIA's Parakeet TDT 0.6B v3 (25 European languages, with
 * punctuation and capitals) run by sherpa-onnx. The microphone is read here, a voice activity detector (Silero) cuts
 * the speech at each pause, and each piece is recognized and handed to [onText], in order, on the main thread; the
 * text comes at each pause, not word by word. The model (about 670 MB) is not in the APK but in [modelDir], downloaded
 * once from an address given in the settings ([downloadModel]); it is loaded when dictation starts, which takes a few
 * seconds the first time (meanwhile the speech is recorded), and kept for [KEEP_LOADED_MS] after the last piece.
 */
class ParakeetDictation(
    private val context: Context,
    private val onText: (String) -> Unit,
    /** the end, after the last [onText]; with an error message if it failed */
    private val onEnd: (String?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false

    fun start() {
        Thread(::record, TAG).start()
    }

    /** stops listening; what was said until now is still recognized */
    fun stop() {
        stopRequested = true
    }

    /** stops at once, dropping what was not recognized yet */
    fun cancel() {
        cancelled = true
        stopRequested = true
    }

    @SuppressLint("MissingPermission") // dictation is only on with the microphone permission
    private fun record() {
        val dir = modelDir(context)
        val bufferSize = maxOf(AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT), SAMPLE_RATE * 2)
        val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, bufferSize)
        val vad = Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = File(dir, VAD).path, threshold = 0.5f,
                minSilenceDuration = PAUSE_S, minSpeechDuration = 0.25f, windowSize = WINDOW, maxSpeechDuration = 20f),
            sampleRate = SAMPLE_RATE, numThreads = 1))
        try {
            audio.startRecording()
            Log.i(TAG, "listening")
            val shorts = ShortArray(WINDOW)
            val samples = FloatArray(WINDOW)
            var lastSpeech = SystemClock.elapsedRealtime()
            while (!stopRequested && SystemClock.elapsedRealtime() - lastSpeech < MAX_SILENCE) {
                val read = audio.read(shorts, 0, WINDOW)
                if (read < 0) throw IllegalStateException("microphone error $read")
                for (i in 0 until read) samples[i] = shorts[i] / 32768f
                vad.acceptWaveform(if (read == WINDOW) samples else samples.copyOf(read))
                if (vad.isSpeechDetected()) lastSpeech = SystemClock.elapsedRealtime()
                recognizeSegments(vad)
            }
            audio.stop()
            vad.flush()
            recognizeSegments(vad)
            recognizer.execute { main.post { onEnd(null) } }
        } catch (e: Exception) {
            Log.w(TAG, "offline dictation failed", e)
            main.post { onEnd(e.message ?: e.toString()) }
        } finally {
            audio.release()
            vad.release()
        }
    }

    /** the pieces of speech ended by a pause go to the recognizer, which works on its own thread */
    private fun recognizeSegments(vad: Vad) {
        while (!vad.empty()) {
            val samples = vad.front().samples
            vad.pop()
            if (cancelled) continue
            recognizer.execute {
                if (cancelled) return@execute
                val text = recognize(context, samples)
                if (text.isNotBlank() && !cancelled) main.post { if (!cancelled) onText(text.trim()) }
            }
        }
    }

    /** the state of [downloadModel] */
    sealed interface ModelDownload {
        data object Idle : ModelDownload
        data class Running(val percent: Int) : ModelDownload
        data class Failed(val reason: String) : ModelDownload
    }

    companion object {
        private const val TAG = "ParakeetDictation"
        private const val SAMPLE_RATE = 16000
        /** samples given to the voice detector at a time, the window of Silero at 16 kHz */
        private const val WINDOW = 512
        /** a pause this long ends a piece of speech, which is then recognized */
        private const val PAUSE_S = 0.6f
        private const val MAX_SILENCE = 30_000L
        private const val KEEP_LOADED_MS = 5 * 60_000L
        private const val VAD = "silero_vad.onnx"
        private val MODEL_FILES = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt", VAD)

        fun modelDir(context: Context) = File(context.filesDir, "parakeet")

        val modelDownload = MutableStateFlow<ModelDownload>(ModelDownload.Idle)

        /**
         * Downloads the files of the model from [address], a folder with them, on a thread of its own: each to a .part
         * file first, so a model is only there once complete; files already there are kept, so a failed download goes
         * on where it stopped (by file).
         */
        fun downloadModel(context: Context, address: String) {
            if (modelDownload.value is ModelDownload.Running) return
            modelDownload.value = ModelDownload.Running(0)
            Thread({
                try {
                    val dir = modelDir(context).apply { mkdirs() }
                    val base = address.trim().trimEnd('/') + "/"
                    val missing = MODEL_FILES.filterNot { File(dir, it).isFile }
                    val total = missing.sumOf { size(base + it) }.coerceAtLeast(1)
                    var done = 0L
                    for (name in missing) {
                        val part = File(dir, "$name.part")
                        val connection = open(base + name, "GET")
                        connection.inputStream.use { input ->
                            part.outputStream().use { output ->
                                val buffer = ByteArray(1 shl 16)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    output.write(buffer, 0, read)
                                    done += read
                                    modelDownload.value = ModelDownload.Running((done * 100 / total).toInt().coerceAtMost(99))
                                }
                            }
                        }
                        if (!part.renameTo(File(dir, name))) throw IOException("can't save $name")
                    }
                    Log.i(TAG, "model downloaded")
                    modelDownload.value = ModelDownload.Idle
                } catch (e: Exception) {
                    Log.w(TAG, "model download failed", e)
                    modelDownload.value = ModelDownload.Failed(e.message ?: e.toString())
                }
            }, "$TAG-download").start()
        }

        private fun open(address: String, method: String) = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            if (responseCode != HttpURLConnection.HTTP_OK) throw IOException("${address.substringAfterLast('/')}: HTTP $responseCode")
        }

        private fun size(address: String) = open(address, "HEAD").run {
            contentLengthLong.also { disconnect() }.coerceAtLeast(0)
        }

        /** whether the model is on the phone and the library is in the APK (only for 64 bit ARM) */
        fun isAvailable(context: Context): Boolean {
            val dir = modelDir(context)
            return MODEL_FILES.all { File(dir, it).isFile } && libraryLoads
        }

        private val libraryLoads by lazy {
            try {
                System.loadLibrary("sherpa-onnx-jni")
                true
            } catch (e: Throwable) {
                Log.w(TAG, "no sherpa-onnx library", e)
                false
            }
        }

        /** recognition, and loading and releasing the model, one at a time and in order */
        private val recognizer = Executors.newSingleThreadExecutor()
        private var model: OfflineRecognizer? = null
        private val releaser = Handler(Looper.getMainLooper())
        private val release = Runnable {
            recognizer.execute {
                model?.release()
                model = null
                Log.i(TAG, "model released")
            }
        }

        /** on the [recognizer] thread */
        private fun recognize(context: Context, samples: FloatArray): String {
            releaser.removeCallbacks(release)
            val m = model ?: load(context).also { model = it }
            val stream = m.createStream()
            try {
                stream.acceptWaveform(samples, SAMPLE_RATE)
                m.decode(stream)
                return m.getResult(stream).text
            } finally {
                stream.release()
                releaser.postDelayed(release, KEEP_LOADED_MS)
            }
        }

        private fun load(context: Context): OfflineRecognizer {
            val dir = modelDir(context)
            val start = SystemClock.elapsedRealtime()
            val m = OfflineRecognizer(null, OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(encoder = File(dir, "encoder.int8.onnx").path,
                        decoder = File(dir, "decoder.int8.onnx").path, joiner = File(dir, "joiner.int8.onnx").path),
                    tokens = File(dir, "tokens.txt").path, numThreads = 4, modelType = "nemo_transducer"),
                decodingMethod = "greedy_search"))
            Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - start} ms")
            return m
        }
    }
}
