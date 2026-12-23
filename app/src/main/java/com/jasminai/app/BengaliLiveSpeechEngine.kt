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
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Continuous 16 kHz PCM capture streamed to Sarvam Saaras v4 Realtime through
 * the Jasmin backend. Partial transcripts enable early barge-in. The Sarvam
 * API key remains on the backend and is never shipped in the Android app.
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
        private const val FRAME_SAMPLES = 320
        private const val FRAMES_PER_PACKET = 5
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val socketReady = CountDownLatch(1)
    private val providerReady = AtomicBoolean(false)
    @Volatile private var speechStartedAtMs: Long? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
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
                val request = Request.Builder()
                    .url(BuildConfig.JASMIN_API_BASE_URL.trimEnd('/').replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/stt-realtime")
                    .build()
                socket = httpClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        Log.i(TAG, "Jasmin realtime STT proxy connected; waiting for provider session")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val event = JSONObject(text)
                            when (event.optString("event")) {
                                "proxy.ready" -> {
                                    providerReady.set(true)
                                    Log.i(TAG, "Sarvam realtime STT session ready")
                                    socketReady.countDown()
                                }
                                "vad.speech_start" -> {
                                    speechStartedAtMs = SystemClock.elapsedRealtime()
                                    Log.i(TAG, "vad.speech_start received")
                                    mainHandler.post { if (running.get()) onSpeechStarted() }
                                }
                                "transcript.partial" -> {
                                    val transcript = event.optString("text").trim()
                                    if (transcript.isNotBlank()) mainHandler.post {
                                        if (running.get()) onPartial(transcript)
                                    }
                                }
                                "transcript.final" -> {
                                    val receivedAt = SystemClock.elapsedRealtime()
                                    val transcript = event.optString("text").trim()
                                    val speechStartedAt = speechStartedAtMs
                                    speechStartedAtMs = null
                                    Log.i(TAG, "transcript.final received: vadToFinalMs=" + (speechStartedAt?.let { receivedAt - it }) + ", chars=" + transcript.length)
                                    if (transcript.isNotBlank()) mainHandler.post {
                                        if (running.get()) {
                                            Log.i(TAG, "transcript.final callback dispatch delay: " + (SystemClock.elapsedRealtime() - receivedAt) + "ms")
                                            onFinal(transcript)
                                        }
                                    }
                                }
                                "error" -> {
                                    val message = event.optString("message", "Realtime speech recognition error")
                                    Log.e(TAG, "Realtime STT error: $message")
                                    if (event.optBoolean("is_fatal", false)) {
                                        socketReady.countDown()
                                        fail("VOICE ERROR: $message")
                                    }
                                }
                                "session.begin" -> Log.i(TAG, "Sarvam realtime session began")
                                "session.end" -> Log.i(TAG, "Sarvam realtime session ended")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Invalid realtime STT event", e)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        socketReady.countDown()
                        Log.e(TAG, "Realtime STT socket failed: ${t.message}", t)
                        fail("VOICE NETWORK ERROR: ${t.message ?: "Realtime STT disconnected"}")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        Log.w(TAG, "Realtime STT socket closed: $code $reason")
                        if (running.get()) fail("VOICE ERROR: Realtime STT connection closed ($code)")
                    }
                })

                if (!socketReady.await(15, TimeUnit.SECONDS)) error("Realtime STT connection timed out")
                if (!providerReady.get()) error("Realtime STT provider did not become ready")
                if (!running.get()) return@withContext

                val minBuffer = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) error("AudioRecord buffer unavailable: $minBuffer")

                val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                originalAudioMode = audioManager.mode
                @Suppress("DEPRECATION")
                originalSpeakerphone = audioManager.isSpeakerphoneOn
                audioManager.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                run { audioManager.isSpeakerphoneOn = true }

                val input = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, FRAME_SAMPLES * 2 * 8)
                )
                if (input.state != AudioRecord.STATE_INITIALIZED) {
                    input.release()
                    error("AudioRecord initialization failed")
                }
                recorder = input

                if (AcousticEchoCanceler.isAvailable()) {
                    try { echoCanceler = AcousticEchoCanceler.create(input.audioSessionId)?.apply { enabled = true } }
                    catch (e: Exception) { Log.w(TAG, "AEC unavailable", e) }
                }
                if (NoiseSuppressor.isAvailable()) {
                    try { noiseSuppressor = NoiseSuppressor.create(input.audioSessionId)?.apply { enabled = true } }
                    catch (e: Exception) { Log.w(TAG, "Noise suppressor unavailable", e) }
                }
                if (AutomaticGainControl.isAvailable()) {
                    try { gainControl = AutomaticGainControl.create(input.audioSessionId)?.apply { enabled = true } }
                    catch (e: Exception) { Log.w(TAG, "AGC unavailable", e) }
                }

                input.startRecording()
                Log.i(TAG, "Realtime AudioRecord started; AEC=${echoCanceler?.enabled}, NS=${noiseSuppressor?.enabled}, AGC=${gainControl?.enabled}")
                status("LISTENING...")
                captureThread = Thread({ captureLoop(input) }, "JasminRealtimeAudio").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                running.set(false)
                releaseAudio()
                try { socket?.close(1011, "startup failed") } catch (_: Exception) {}
                socket = null
                throw e
            }
        }
    }

    private fun captureLoop(input: AudioRecord) {
        val frame = ShortArray(FRAME_SAMPLES)
        val packet = ByteArrayOutputStream(FRAMES_PER_PACKET * FRAME_SAMPLES * 2)
        val littleEndian = ByteArray(FRAME_SAMPLES * 2)
        var frames = 0

        while (running.get()) {
            if (muted.get()) {
                try { Thread.sleep(40) } catch (_: InterruptedException) {}
                continue
            }
            val count = try {
                input.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
            } catch (e: Exception) {
                Log.e(TAG, "AudioRecord read failed", e)
                fail("MIC ERROR: AUDIO_CAPTURE (${e.message ?: e.javaClass.simpleName})")
                break
            }
            if (count <= 0) {
                if (count < 0) {
                    Log.e(TAG, "AudioRecord returned fatal read code=$count")
                    fail("MIC ERROR: AUDIO_READ_$count")
                    break
                }
                continue
            }
            for (i in 0 until count) {
                val sample = frame[i].toInt()
                littleEndian[i * 2] = (sample and 0xff).toByte()
                littleEndian[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
            }
            packet.write(littleEndian, 0, count * 2)
            frames++
            if (frames >= FRAMES_PER_PACKET) {
                val encoded = Base64.encodeToString(packet.toByteArray(), Base64.NO_WRAP)
                packet.reset()
                frames = 0
                val sent = socket?.send(
                    JSONObject().put("event", "audio_input").put("audio", encoded).toString()
                ) ?: false
                if (!sent) Log.w(TAG, "Realtime STT audio packet was not queued")
            }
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
        try { socket?.send(JSONObject().put("event", "end").toString()) } catch (_: Exception) {}
        try { socket?.close(1000, "user stopped") } catch (_: Exception) {}
        socket = null
        try { recorder?.stop() } catch (_: Exception) {}
        releaseAudio()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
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
