package com.jasminai.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Continuous Bengali streaming recognition. The AudioRecord session stays open
 * between utterances; endpoint detection resets only the decoder stream.
 */
class BengaliLiveSpeechEngine(
    context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "JASMIN_LIVE_ASR"
        private const val SAMPLE_RATE = 16000
        private const val MODEL_DIR = "sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09"
        private const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$MODEL_DIR.tar.bz2"
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var recognizer: OnlineRecognizer? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL

    suspend fun start() {
        withContext(Dispatchers.IO) {
            if (running.get()) return@withContext
            appContext.getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
                .edit().putString("last_stage", "MODEL_PREPARE").commit()
            Log.i(TAG, "VOICE_DIAG stage=MODEL_PREPARE")
            onStatus("বাংলা ভয়েস মডেল প্রস্তুত হচ্ছে...")
            val modelDir = ensureModel()
            appContext.getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
                .edit().putString("last_stage", "RECOGNIZER_INIT").commit()
            Log.i(TAG, "VOICE_DIAG stage=RECOGNIZER_INIT")
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(modelDir, "encoder.onnx").absolutePath,
                        decoder = File(modelDir, "decoder.onnx").absolutePath,
                        joiner = File(modelDir, "joiner.onnx").absolutePath
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    numThreads = 2,
                    provider = "cpu",
                    modelType = "zipformer2"
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.4f, 0.0f),
                    rule2 = EndpointRule(true, 0.85f, 0.0f),
                    rule3 = EndpointRule(false, 0.0f, 20.0f)
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search"
            )
            recognizer = OnlineRecognizer(config = config)
            appContext.getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
                .edit().putString("last_stage", "AUDIO_START").commit()
            Log.i(TAG, "VOICE_DIAG stage=AUDIO_START")
            startAudio()
            appContext.getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
                .edit().putString("last_stage", "LISTENING_STARTED").commit()
            Log.i(TAG, "VOICE_DIAG stage=LISTENING_STARTED")
        }
    }

    private fun ensureModel(): File {
        val root = File(appContext.filesDir, "speech-models")
        val target = File(root, MODEL_DIR)
        val required = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")

        fun isValidModel(directory: File): Boolean {
            val encoder = File(directory, "encoder.onnx")
            val decoder = File(directory, "decoder.onnx")
            val joiner = File(directory, "joiner.onnx")
            val tokens = File(directory, "tokens.txt")
            return encoder.isFile && encoder.length() > 1024L &&
                decoder.isFile && decoder.length() > 1024L &&
                joiner.isFile && joiner.length() > 1024L &&
                tokens.isFile && tokens.length() > 100L
        }

        if (isValidModel(target)) {
            Log.i(TAG, "Using verified Bengali model at ${target.absolutePath}")
            return target
        }

        if (target.exists()) {
            Log.w(TAG, "Existing Bengali model is incomplete; removing it")
            target.deleteRecursively()
        }
        if (!root.exists() && !root.mkdirs()) error("Cannot create model directory")

        val archive = File(root, "$MODEL_DIR.tar.bz2")
        val downloadTemp = File(root, "$MODEL_DIR.tar.bz2.download")
        val staging = File(root, "$MODEL_DIR.tmp")
        archive.delete()
        downloadTemp.delete()
        staging.deleteRecursively()

        onStatus("বাংলা ভয়েস মডেল ডাউনলোড হচ্ছে (প্রায় ৯০ MB)...")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 120000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "JASMIN-AI-Android")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                error("Model download failed: HTTP ${connection.responseCode}")
            }
            connection.inputStream.use { input ->
                FileOutputStream(downloadTemp).use { output -> input.copyTo(output) }
            }
            if (!downloadTemp.isFile || downloadTemp.length() < 1_000_000L) {
                error("Bengali model download is incomplete (${downloadTemp.length()} bytes)")
            }
            if (!downloadTemp.renameTo(archive)) {
                downloadTemp.copyTo(archive, overwrite = true)
                downloadTemp.delete()
            }
        } finally {
            connection.disconnect()
            downloadTemp.delete()
        }

        onStatus("বাংলা ভয়েস মডেল ইনস্টল হচ্ছে...")
        if (!staging.mkdirs()) error("Cannot create model extraction directory")
        try {
            BZip2CompressorInputStream(BufferedInputStream(archive.inputStream())).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        val out = File(staging, entry.name)
                        val canonicalRoot = staging.canonicalPath + File.separator
                        if (out.canonicalPath != staging.canonicalPath &&
                            !out.canonicalPath.startsWith(canonicalRoot)
                        ) error("Invalid model archive path")
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { output ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = tar.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                }
            }

            val extracted = File(staging, MODEL_DIR)
            if (!isValidModel(extracted)) {
                error("Downloaded Bengali model is incomplete or corrupted")
            }

            if (target.exists()) target.deleteRecursively()
            if (!extracted.renameTo(target)) {
                extracted.copyRecursively(target, overwrite = true)
            }
            if (!isValidModel(target)) {
                target.deleteRecursively()
                error("Bengali model installation verification failed")
            }
            Log.i(TAG, "Bengali model downloaded and verified successfully")
            return target
        } finally {
            staging.deleteRecursively()
            archive.delete()
        }
    }

    private fun startAudio() {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) error("AudioRecord buffer unavailable: $minBuffer")
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, SAMPLE_RATE / 2)
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("Microphone could not be initialized")
        }

        try {
            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }
            record.startRecording()
            audioRecord = record
            running.set(true)
            worker = thread(name = "JasminBengaliASR", start = true) { processAudio(record) }
            onStatus("LISTENING...")
            Log.i(TAG, "Continuous AudioRecord started; AEC=${echoCanceler?.enabled}, NS=${noiseSuppressor?.enabled}")
        } catch (e: Exception) {
            echoCanceler?.release()
            noiseSuppressor?.release()
            record.release()
            throw e
        }
    }

    private fun processAudio(record: AudioRecord) {
        val asr = recognizer ?: return
        val stream = asr.createStream()
        val buffer = ShortArray(1600) // 100 ms at 16 kHz
        var lastPartial = ""
        try {
            while (running.get()) {
                val count = record.read(buffer, 0, buffer.size)
                if (count <= 0) continue
                val samples = FloatArray(count) { buffer[it] / 32768.0f }
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (asr.isReady(stream)) asr.decode(stream)

                if (muted.get()) continue
                val result = asr.getResult(stream).text.trim()
                if (result.isNotBlank() && result != lastPartial) {
                    lastPartial = result
                    onPartial(result)
                }
                if (asr.isEndpoint(stream)) {
                    val finalText = asr.getResult(stream).text.trim()
                    asr.reset(stream)
                    lastPartial = ""
                    if (finalText.isNotBlank()) onFinal(finalText)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Audio recognition failed", e)
                onError(e.message ?: "Audio recognition failed")
            }
        } finally {
            stream.release()
        }
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
        Log.i(TAG, "Microphone input muted=$value")
    }

    fun stop() {
        muted.set(false)
        running.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { worker?.join(500) } catch (_: InterruptedException) {}
        audioRecord?.release()
        audioRecord = null
        echoCanceler?.release()
        echoCanceler = null
        noiseSuppressor?.release()
        noiseSuppressor = null
        try { audioManager.mode = previousAudioMode } catch (_: Exception) {}
        recognizer?.release()
        recognizer = null
        worker = null
    }
}
