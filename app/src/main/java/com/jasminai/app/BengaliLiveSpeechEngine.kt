package com.jasminai.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * App-owned microphone capture with hardware AEC/NS and Sarvam Saaras v4 STT.
 * Unlike Android SpeechRecognizer, AudioRecord gives this app an audio session
 * to which AcousticEchoCanceler can be attached.
 */
class BengaliLiveSpeechEngine(
    context: Context,
    private val onPartial: (String) -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "JASMIN_LIVE_ASR"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 320 // 20 ms
        private const val SILENCE_END_FRAMES = 25 // 500 ms; preserve quiet word endings
        private const val MIN_SPEECH_FRAMES = 18
        private const val VOICE_START_FRAMES = 3
        private const val MIN_VOICED_FRAMES = 6
        private const val MAX_SEGMENT_FRAMES = 1000 // 20 seconds
        private const val PRE_ROLL_FRAMES = 15 // 300 ms
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val sttInFlight = AtomicBoolean(false)
    // Network STT runs away from the capture thread so AudioRecord never stops reading.
    private val sttExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "JasminSpeechRecognition").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var gainControl: AutomaticGainControl? = null
    @Volatile private var originalAudioMode: Int? = null
    @Volatile private var originalSpeakerphone: Boolean? = null

    private fun status(value: String) {
        mainHandler.post { if (running.get()) onStatus(value) }
    }

    private fun fail(value: String) {
        mainHandler.post { if (running.get()) onError(value) }
    }

    suspend fun start() {
        withContext(Dispatchers.IO) {
            if (!running.compareAndSet(false, true)) return@withContext
            try {
                val minBuffer = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) error("AudioRecord buffer unavailable: $minBuffer")

                val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                originalAudioMode = audioManager.mode
                @Suppress("DEPRECATION")
                originalSpeakerphone = audioManager.isSpeakerphoneOn
                audioManager.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                run { audioManager.isSpeakerphoneOn = true }

                val bufferBytes = maxOf(minBuffer, FRAME_SAMPLES * 2 * 4)
                val input = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (input.state != AudioRecord.STATE_INITIALIZED) {
                    input.release()
                    error("AudioRecord initialization failed")
                }
                recorder = input

                if (AcousticEchoCanceler.isAvailable()) {
                    try {
                        echoCanceler = AcousticEchoCanceler.create(input.audioSessionId)?.apply { enabled = true }
                    } catch (effectError: Exception) {
                        Log.w(TAG, "AEC could not attach to capture session", effectError)
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    try {
                        noiseSuppressor = NoiseSuppressor.create(input.audioSessionId)?.apply { enabled = true }
                    } catch (effectError: Exception) {
                        Log.w(TAG, "Noise suppressor unavailable for this session", effectError)
                    }
                }
                // AGC can recover quieter speech at a distance. It is enabled only when
                // the device exposes the hardware effect; validate in real rooms because
                // some devices may also raise ambient noise.
                if (AutomaticGainControl.isAvailable()) {
                    try {
                        gainControl = AutomaticGainControl.create(input.audioSessionId)?.apply { enabled = true }
                    } catch (effectError: Exception) {
                        Log.w(TAG, "Automatic gain control unavailable for this session", effectError)
                    }
                }

                input.startRecording()
                Log.i(TAG, "AudioRecord started; AEC=${echoCanceler?.enabled}, NS=${noiseSuppressor?.enabled}, AGC=${gainControl?.enabled}")
                status("LISTENING...")
                captureThread = Thread({ captureLoop(input) }, "JasminAudioCapture").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                running.set(false)
                releaseAudio()
                throw e
            }
        }
    }

    private fun captureLoop(input: AudioRecord) {
        val frame = ShortArray(FRAME_SAMPLES)
        val preRoll = ArrayDeque<ShortArray>()
        var speechFrames = ArrayList<ShortArray>()
        var inSpeech = false
        var silenceFrames = 0
        var voiceStartFrames = 0
        var voicedFrames = 0
        var noiseFloor = 180.0

        while (running.get()) {
            if (muted.get()) {
                try { Thread.sleep(40) } catch (_: InterruptedException) {}
                continue
            }

            val count = try {
                input.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
            } catch (e: Exception) {
                Log.e(TAG, "AudioRecord read failed", e)
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                fail("MIC ERROR: AUDIO_CAPTURE ($detail)")
                break
            }
            if (count <= 0) {
                if (count < 0) {
                    Log.e(TAG, "AudioRecord returned read error: $count")
                    fail("MIC ERROR: AUDIO_READ_$count")
                    break
                }
                continue
            }

            val copy = frame.copyOf(count)
            var sum = 0.0
            for (i in 0 until count) {
                val sample = frame[i].toDouble()
                sum += sample * sample
            }
            val rms = sqrt(sum / count)
            // RMS alone mistakes fans, traffic and handling noise for speech.
            // Add a zero-crossing gate: speech normally has a bounded crossing rate,
            // while low-frequency rumble and broadband hiss tend to fall outside it.
            var crossings = 0
            for (i in 1 until count) {
                if ((frame[i - 1] < 0 && frame[i] >= 0) ||
                    (frame[i - 1] >= 0 && frame[i] < 0)) crossings++
            }
            val zeroCrossingRate = crossings.toDouble() / (count - 1).coerceAtLeast(1)
            // Be less aggressive: VOICE_COMMUNICATION + device noise suppression can
            // reduce speech RMS substantially on some phones. Keep the adaptive floor
            // bounded so ambient noise cannot permanently raise the speech threshold.
            val threshold = maxOf(150.0, minOf(420.0, noiseFloor * 1.35))
            val speechLike = zeroCrossingRate in 0.004..0.48
            val voice = rms > threshold && speechLike

            if (!inSpeech) {
                if (!voice) {
                    noiseFloor = (noiseFloor * 0.99) + (minOf(rms, 240.0) * 0.01)
                    voiceStartFrames = 0
                } else {
                    voiceStartFrames++
                }
                preRoll.addLast(copy)
                while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                if (voiceStartFrames >= VOICE_START_FRAMES) {
                    inSpeech = true
                    voicedFrames = voiceStartFrames
                    mainHandler.post {
                        if (running.get()) onSpeechStarted()
                    }
                    silenceFrames = 0
                    speechFrames = ArrayList()
                    preRoll.forEach { speechFrames.add(it) }
                    preRoll.clear()
                    status("HEARING YOUR VOICE...")
                }
            } else {
                speechFrames.add(copy)
                if (voice) {
                    silenceFrames = 0
                    voicedFrames++
                } else {
                    silenceFrames++
                }

                val segmentLimit = speechFrames.size >= MAX_SEGMENT_FRAMES
                if (silenceFrames >= SILENCE_END_FRAMES || segmentLimit) {
                    val accepted = speechFrames.size >= MIN_SPEECH_FRAMES &&
                        voicedFrames >= MIN_VOICED_FRAMES
                    val audio = if (accepted) makeWav(speechFrames) else null
                    inSpeech = false
                    silenceFrames = 0
                    voiceStartFrames = 0
                    voicedFrames = 0
                    speechFrames = ArrayList()
                    preRoll.clear()

                    if (audio != null && running.get()) {
                        status("LISTENING...")
                        // Never let noisy segments build an STT backlog. One request at a
                        // time keeps a stale transcript from being delivered seconds later.
                        if (sttInFlight.compareAndSet(false, true)) {
                            try {
                                sttExecutor.execute {
                                    try {
                                        val transcript = transcribe(audio)
                                        if (running.get() && !muted.get() && transcript.isNotBlank()) {
                                            mainHandler.post { if (running.get()) onFinal(transcript) }
                                        }
                                    } finally {
                                        sttInFlight.set(false)
                                    }
                                }
                            } catch (e: java.util.concurrent.RejectedExecutionException) {
                                sttInFlight.set(false)
                                Log.w(TAG, "STT queue rejected a speech segment", e)
                            }
                        } else {
                            Log.i(TAG, "Skipped speech segment while STT request is still running")
                        }
                    } else if (running.get()) {
                        status("LISTENING...")
                    }
                }
            }
        }
    }

    private fun makeWav(frames: List<ShortArray>): ByteArray {
        val pcmSize = frames.sumOf { it.size } * 2
        val output = ByteArrayOutputStream(pcmSize + 44)
        val header = DataOutputStream(output)
        header.writeBytes("RIFF")
        writeLeInt(header, 36 + pcmSize)
        header.writeBytes("WAVE")
        header.writeBytes("fmt ")
        writeLeInt(header, 16)
        writeLeShort(header, 1)
        writeLeShort(header, 1)
        writeLeInt(header, SAMPLE_RATE)
        writeLeInt(header, SAMPLE_RATE * 2)
        writeLeShort(header, 2)
        writeLeShort(header, 16)
        header.writeBytes("data")
        writeLeInt(header, pcmSize)
        frames.forEach { samples ->
            samples.forEach { sample ->
                header.writeByte(sample.toInt() and 0xff)
                header.writeByte((sample.toInt() shr 8) and 0xff)
            }
        }
        header.flush()
        return output.toByteArray()
    }

    private fun writeLeInt(out: DataOutputStream, value: Int) {
        out.writeByte(value and 0xff)
        out.writeByte((value shr 8) and 0xff)
        out.writeByte((value shr 16) and 0xff)
        out.writeByte((value shr 24) and 0xff)
    }

    private fun writeLeShort(out: DataOutputStream, value: Int) {
        out.writeByte(value and 0xff)
        out.writeByte((value shr 8) and 0xff)
    }

    private fun transcribe(wav: ByteArray): String {
        var connection: HttpURLConnection? = null
        val requestStartedAt = android.os.SystemClock.elapsedRealtime()
        return try {
            val url = URL("${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/stt")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connection = this
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 25000
                doOutput = true
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(wav) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "STT HTTP $code: $body")
                status("VOICE SERVICE ERROR: HTTP $code — MICROPHONE STILL ACTIVE")
                ""
            } else {
                val json = JSONObject(body)
                json.optString("transcript").trim()
            }
        } catch (e: Exception) {
            Log.e(TAG, "STT request failed", e)
            status("VOICE NETWORK ERROR — MICROPHONE STILL ACTIVE")
            ""
        } finally {
            connection?.disconnect()
            Log.i(TAG, "STT request completed in ${android.os.SystemClock.elapsedRealtime() - requestStartedAt} ms")
        }
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
        Log.i(TAG, "Microphone muted=$value")
        if (!value) status("LISTENING...")
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        captureThread?.interrupt()
        sttExecutor.shutdownNow()
        try { recorder?.stop() } catch (_: Exception) {}
        releaseAudio()
    }

    private fun releaseAudio() {
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { gainControl?.release() } catch (_: Exception) {}
        echoCanceler = null
        noiseSuppressor = null
        gainControl = null
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        originalAudioMode?.let { audioManager.mode = it }
        originalSpeakerphone?.let {
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = it }
        }
        originalAudioMode = null
        originalSpeakerphone = null
        captureThread = null
    }
}
