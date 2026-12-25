package com.jasminai.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Fully on-device multilingual ASR. AudioRecord owns the capture session so
 * Android AEC/NS can be attached to the exact session used for recognition.
 * Whisper only transcribes completed utterances; VAD handles speech onset.
 */
class OfflineWhisperRecognitionEngine(
    context: Context,
    private val onPartial: (String) -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    companion object {
        private const val TAG = "JASMIN_OFFLINE_ASR"
        private const val SAMPLE_RATE = 16_000
        private const val MODEL_NAME = "ggml-tiny.bin"
        private const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-tiny.bin?download=true"
        private const val MODEL_SHA256 = "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21"
        private const val SPEECH_RMS_MIN = 360.0
        private const val END_SILENCE_MS = 650L
        private const val MAX_UTTERANCE_MS = 10_000L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class CapturedUtterance(val pcm: ByteArray, val muteGeneration: Long)
    private val utteranceChannel = Channel<CapturedUtterance>(capacity = 1)
    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    @Volatile private var muteGeneration = 0L
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var model: WhisperModel? = null
    @Volatile private var captureJob: Job? = null
    @Volatile private var aecEnabled = false

    suspend fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val modelFile = ensureModelFile()
            onStatus("LOADING OFFLINE VOICE MODEL...")
            model = withContext(Dispatchers.IO) { Whisper.loadModel(appContext, modelFile.absolutePath) }
            if (!running.get()) { model?.let { Whisper.releaseModel(it) }; model = null; return }
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IllegalStateException("Unsupported microphone sample rate")
            val audio = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, SAMPLE_RATE)
            )
            if (audio.state != AudioRecord.STATE_INITIALIZED) {
                audio.release()
                throw IllegalStateException("AudioRecord initialization failed")
            }
            recorder = audio
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audio.audioSessionId)?.also {
                    it.enabled = true
                    aecEnabled = it.enabled
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audio.audioSessionId)?.also { it.enabled = true }
            }
            audio.startRecording()
            if (!running.get()) { cleanupAudio(); model?.let { Whisper.releaseModel(it) }; model = null; return }
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Microphone did not enter recording state")
            }
            Log.i(TAG, "Microphone ready; AEC enabled=$aecEnabled, NS enabled=${noiseSuppressor?.enabled == true}")
            onStatus("LISTENING...")
            val transcriptionJob = scope.launch { transcriptionLoop() }
            val job = scope.launch { captureLoop(audio) }
            captureJob = job
            job.invokeOnCompletion {
                utteranceChannel.close()
                transcriptionJob.invokeOnCompletion {
                    model?.let { try { Whisper.releaseModel(it) } catch (_: Exception) {} }
                    model = null
                }
            }
        } catch (e: CancellationException) {
            running.set(false)
            cleanupAudio()
            model?.let { try { Whisper.releaseModel(it) } catch (_: Exception) {} }
            model = null
        } catch (e: Exception) {
            running.set(false)
            cleanupAudio()
            model?.let { Whisper.releaseModel(it) }
            model = null
            Log.e(TAG, "Offline voice engine startup failed", e)
            onFatalError("OFFLINE VOICE START FAILED: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun ensureModelFile(): File = withContext(Dispatchers.IO) {
        val dir = File(appContext.filesDir, "speech-models").apply { mkdirs() }
        val target = File(dir, MODEL_NAME)
        if (target.exists() && target.length() > 70_000_000L) return@withContext target
        val temp = File(dir, "$MODEL_NAME.download")
        onStatus("DOWNLOADING FREE OFFLINE VOICE MODEL (ABOUT 75 MB)...")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 25_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "JASMIN-AI-Android")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Model download HTTP ${connection.responseCode}")
            }
            val expected = connection.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    var lastPercent = -1
                    while (true) {
                        if (!running.get()) throw CancellationException("Voice engine stopped")
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        total += count
                        if (expected > 0) {
                            val percent = ((total * 100) / expected).toInt()
                            if (percent >= lastPercent + 5) {
                                lastPercent = percent
                                onStatus("DOWNLOADING OFFLINE VOICE MODEL... $percent%")
                            }
                        }
                    }
                    output.fd.sync()
                }
            }
            if (temp.length() < 70_000_000L) throw IllegalStateException("Downloaded voice model is incomplete")
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(MODEL_SHA256, true)) throw IllegalStateException("Offline voice model checksum mismatch")
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) throw IllegalStateException("Could not save offline voice model")
            target
        } finally {
            connection.disconnect()
            if (temp.exists()) temp.delete()
        }
    }

    private suspend fun captureLoop(audio: AudioRecord) {
        val frame = ShortArray(320) // 20 ms at 16 kHz
        var utterance: ByteArrayOutputStream? = null
        var utteranceGeneration = muteGeneration
        var speechStartedAt = 0L
        var lastVoiceAt = 0L
        var noiseFloor = 180.0
        var speechFrames = 0
        var consecutiveReadErrors = 0
        try {
            while (running.get() && scope.isActive) {
                val count = audio.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                if (count < 0) {
                    consecutiveReadErrors++
                    Log.e(TAG, "AudioRecord.read returned $count (consecutive=$consecutiveReadErrors)")
                    if (count == AudioRecord.ERROR_DEAD_OBJECT || consecutiveReadErrors >= 3) {
                        throw IllegalStateException("AudioRecord.read failed with code $count")
                    }
                    delay(25L)
                    continue
                }
                if (count == 0) {
                    delay(10L)
                    continue
                }
                consecutiveReadErrors = 0
                if (muted) {
                    // Discard any partial utterance recorded before TTS mute.
                    utterance = null
                    speechFrames = 0
                    continue
                }
                var sum = 0.0
                for (i in 0 until count) {
                    val sample = frame[i].toDouble()
                    sum += sample * sample
                }
                val rms = sqrt(sum / count)
                val now = android.os.SystemClock.elapsedRealtime()
                val threshold = maxOf(SPEECH_RMS_MIN, noiseFloor * 2.0)
                val voiceFrame = rms > threshold

                if (utterance == null) {
                    if (!voiceFrame) {
                        noiseFloor = (noiseFloor * 0.96) + (rms * 0.04)
                        speechFrames = 0
                        continue
                    }
                    speechFrames++
                    if (speechFrames < 3) continue
                    utterance = ByteArrayOutputStream()
                    utteranceGeneration = muteGeneration
                    speechStartedAt = now - 40L
                    lastVoiceAt = now
                    Log.i(TAG, "VAD speech onset; AEC enabled=$aecEnabled, rms=$rms")
                    if (aecEnabled) onSpeechStarted()
                    onStatus("HEARING YOUR VOICE...")
                } else if (voiceFrame) {
                    lastVoiceAt = now
                }

                val out = utterance ?: continue
                for (i in 0 until count) {
                    val sample = frame[i].toInt()
                    out.write(sample and 0xff)
                    out.write((sample shr 8) and 0xff)
                }

                val duration = now - speechStartedAt
                if ((now - lastVoiceAt >= END_SILENCE_MS && duration >= 350L) || duration >= MAX_UTTERANCE_MS) {
                    val completedPcm = out.toByteArray()
                    utterance = null
                    speechFrames = 0
                    Log.i(TAG, "Utterance captured: durationMs=$duration, bytes=${completedPcm.size}")
                    if (utteranceGeneration != muteGeneration || muted) {
                        Log.d(TAG, "Discarded utterance spanning a microphone mute transition")
                    } else if (!utteranceChannel.trySend(CapturedUtterance(completedPcm, utteranceGeneration)).isSuccess) {
                        Log.w(TAG, "Utterance queue full; transcription worker is behind")
                        onStatus("VOICE PROCESSOR BUSY - PLEASE SPEAK AGAIN")
                    } else {
                        onStatus("LISTENING...")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Microphone capture loop failed", e)
                onFatalError("MIC ERROR: AUDIO_CAPTURE ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun transcriptionLoop() {
        for (captured in utteranceChannel) {
            val pcm = captured.pcm
            val now = android.os.SystemClock.elapsedRealtime()
            val wav = File(appContext.cacheDir, "jasmin-utterance-$now.wav")
            var finalDelivered = false
            try {
                writeWav(wav, pcm)
                onStatus("PROCESSING SPEECH — MICROPHONE REMAINS ACTIVE...")
                val loaded = model ?: throw IllegalStateException("Offline model is not loaded")
                val startedAt = android.os.SystemClock.elapsedRealtime()
                Log.i(TAG, "Whisper decode started: audioBytes=${pcm.size}")
                val result = withContext(Dispatchers.IO) {
                    Whisper.transcribe(
                        loaded, wav.absolutePath,
                        WhisperConfig(language = "auto", threads = 4, printTimestamps = false)
                    )
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                Log.i(TAG, "Whisper transcription took ${elapsed} ms")
                val text = result.text.trim()
                Log.i(TAG, "Whisper result: chars=${text.length}, elapsedMs=$elapsed")
                if (text.isNotBlank() && !muted && captured.muteGeneration == muteGeneration) {
                    finalDelivered = true
                    onFinal(text)
                } else if (text.isNotBlank()) {
                    Log.i(TAG, "Discarded stale transcription after voice-output mute transition")
                } else {
                    onStatus("VOICE NOT CLEAR — PLEASE TRY AGAIN")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Offline transcription failed", e)
                onStatus("VOICE RECOGNITION FAILED — PLEASE TRY AGAIN")
            } finally {
                wav.delete()
                // Do not broadcast LISTENING after a valid transcript: MainActivity may
                // already be handling it and showing THINKING or SPEAKING.
                if (running.get() && !finalDelivered && !muted) onStatus("LISTENING...")
            }
        }
    }

    private fun writeWav(file: File, pcm: ByteArray) {
        val dataSize = pcm.size
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            fun writeInt(value: Int) {
                out.write(value and 0xff); out.write((value shr 8) and 0xff)
                out.write((value shr 16) and 0xff); out.write((value shr 24) and 0xff)
            }
            fun writeShort(value: Int) {
                out.write(value and 0xff); out.write((value shr 8) and 0xff)
            }
            out.write("RIFF".toByteArray(Charsets.US_ASCII)); writeInt(36 + dataSize)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII)); writeInt(16)
            writeShort(1); writeShort(1); writeInt(SAMPLE_RATE); writeInt(SAMPLE_RATE * 2)
            writeShort(2); writeShort(16)
            out.write("data".toByteArray(Charsets.US_ASCII)); writeInt(dataSize)
            out.write(pcm)
        }
    }

    fun setMuted(value: Boolean) {
        if (muted != value) muteGeneration++
        muted = value
        onStatus(if (value) "MICROPHONE MUTED" else "LISTENING...")
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        scope.cancel()
        cleanupAudio()
        if (captureJob == null) {
            model?.let { try { Whisper.releaseModel(it) } catch (_: Exception) {} }
            model = null
        }
        // Otherwise invokeOnCompletion releases the model after any in-flight JNI transcription returns.
    }

    private fun cleanupAudio() {
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        aecEnabled = false
    }
}
