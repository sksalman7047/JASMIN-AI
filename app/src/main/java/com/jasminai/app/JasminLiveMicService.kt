package com.jasminai.app

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class JasminLiveMicService : Service() {
    companion object {
        const val ACTION_START = "com.jasminai.app.LIVE_MIC_START"
        const val ACTION_STOP = "com.jasminai.app.LIVE_MIC_STOP"
        const val ACTION_SET_MUTED = "com.jasminai.app.LIVE_MIC_SET_MUTED"
        const val ACTION_EVENT = "com.jasminai.app.LIVE_MIC_EVENT"
        const val EXTRA_TYPE = "event_type"
        const val EXTRA_TEXT = "event_text"
        const val EXTRA_MUTED = "muted"
        const val EXTRA_API_KEY = "gemini_api_key"
        const val EXTRA_MEMORY = "memory_text"
        const val EXTRA_HISTORY = "history_json"
        const val EVENT_STATUS = "status"
        const val EVENT_SPEECH_STARTED = "speech_started"
        const val EVENT_PARTIAL = "partial"
        const val EVENT_FINAL = "final"
        const val EVENT_INPUT_TRANSCRIPT = "input_transcript"
        const val EVENT_OUTPUT_TRANSCRIPT = "output_transcript"
        const val EVENT_AUDIO_STARTED = "audio_started"
        const val EVENT_INTERRUPTED = "interrupted"
        const val EVENT_TURN_COMPLETE = "turn_complete"
        const val EVENT_ERROR = "error"
        const val EVENT_QUOTA = "quota"
        const val EVENT_STOPPED = "stopped"
        private const val TAG = "JASMIN_GEMINI_LIVE"
        private const val SAMPLE_RATE = 16_000
        private const val OUTPUT_RATE = 24_000
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    @Volatile private var audioStartedForTurn = false
    @Volatile private var offlineEngine: OfflineWhisperRecognitionEngine? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var ns: NoiseSuppressor? = null
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var previousAudioMode: Int? = null
    @Volatile private var previousSpeakerphoneState: Boolean? = null
    private var client: OkHttpClient? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var quotaFallbackPending = false
    private var apiKey = ""
    private var memory = ""
    private var historyJson = "[]"

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(applicationContext) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (ttsReady) {
                val bengali = tts?.setLanguage(Locale("bn", "IN")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                if (bengali < TextToSpeech.LANG_AVAILABLE) tts?.setLanguage(Locale.US)
                if (quotaFallbackPending) speakQuotaFallback()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, JasminVoiceNotification.ACTION_END -> {
                try { offlineEngine?.stop() } catch (_: Exception) {}
                offlineEngine = null
                stopLive("User stopped voice session")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_MUTED, JasminVoiceNotification.ACTION_MUTE -> {
                muted = if (intent.hasExtra(EXTRA_MUTED)) intent.getBooleanExtra(EXTRA_MUTED, false) else !muted
                offlineEngine?.setMuted(muted)
                JasminVoiceNotification.show(this, muted)
                publish(EVENT_STATUS, if (muted) "MICROPHONE MUTED" else "LISTENING...")
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (!running.get()) {
                    try { offlineEngine?.stop() } catch (_: Exception) {}
                    offlineEngine = null
                    restoreAudioRouting()
                    apiKey = intent?.getStringExtra(EXTRA_API_KEY).orEmpty()
                    memory = intent?.getStringExtra(EXTRA_MEMORY).orEmpty()
                    historyJson = intent?.getStringExtra(EXTRA_HISTORY).orEmpty().ifBlank { "[]" }
                    startLive()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startLive() {
        if (apiKey.isBlank()) {
            publish(EVENT_ERROR, "Google Gemini API Key is missing.")
            stopSelf()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            publish(EVENT_ERROR, "Microphone permission is missing.")
            stopSelf()
            return
        }
        try {
            val notification = JasminVoiceNotification.build(this, muted)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            publish(EVENT_ERROR, "Could not start microphone foreground service: ${e.message}")
            stopSelf()
            return
        }

        running.set(true)
        configureAudio()
        publish(EVENT_STATUS, "CONNECTING TO GEMINI LIVE...")
        val base = BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(base + "/api/live-audio")
            .header("X-Gemini-API-Key", apiKey)
            .build()
        socket = client?.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val history = try { JSONArray(historyJson) } catch (_: Exception) { JSONArray() }
                val start = JSONObject()
                    .put("event", "start")
                    .put("memory", memory)
                    .put("history", history)
                webSocket.send(start.toString())
                publish(EVENT_STATUS, "WAITING FOR GEMINI LIVE...")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val event = JSONObject(text)
                    when (event.optString("event")) {
                        "ready" -> startCapture()
                        "input_transcript" -> publish(EVENT_INPUT_TRANSCRIPT, event.optString("text"))
                        "output_transcript" -> publish(EVENT_OUTPUT_TRANSCRIPT, event.optString("text"))
                        "interrupted" -> {
                            audioStartedForTurn = false
                            flushPlayback()
                            publish(EVENT_INTERRUPTED, "")
                        }
                        "turn_complete" -> {
                            audioStartedForTurn = false
                            publish(EVENT_TURN_COMPLETE, "")
                        }
                        "quota" -> {
                            publish(EVENT_QUOTA, event.optString("message"))
                            stopLive("Gemini Free Tier quota reached", publishStopped = false)
                            announceQuotaThenStartOffline()
                        }
                        "error", "closed" -> {
                            val message = event.optString("message", "Gemini Live connection closed.")
                            publish(EVENT_ERROR, message)
                            stopLive(message, publishStopped = false)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                        "warning" -> publish(EVENT_STATUS, event.optString("message"))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Invalid backend event", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!running.get()) return
                val pcm = bytes.toByteArray()
                if (pcm.isEmpty()) return
                try {
                    val output = ensureTrack()
                    if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                    if (!audioStartedForTurn) {
                        audioStartedForTurn = true
                        publish(EVENT_AUDIO_STARTED, "")
                    }
                    var offset = 0
                    while (offset < pcm.size && running.get()) {
                        val written = output.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (written <= 0) break
                        offset += written
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Gemini audio playback failed", e)
                    publish(EVENT_ERROR, "Audio playback failed: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!running.get()) return
                val detail = t.message ?: "Cannot connect to Gemini Live."
                Log.e(TAG, "Live WebSocket failed; HTTP=${response?.code}", t)
                if (response?.code == 429 || detail.contains("quota", true) || detail.contains("429")) {
                    publish(EVENT_QUOTA, "Gemini Free Tier limit শেষ হয়েছে। Quota reset হলে আবার কথা বলতে পারবে।")
                    stopLive("Gemini quota reached", publishStopped = false)
                    announceQuotaThenStartOffline()
                    return
                } else {
                    publish(EVENT_ERROR, "Gemini Live connection failed: $detail")
                }
                stopLive("WebSocket failed", publishStopped = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (running.get()) {
                    publish(EVENT_STATUS, "Gemini Live session closed: $reason")
                    stopLive("WebSocket closed", publishStopped = false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        })
    }

    private fun configureAudio() {
        try {
            val manager = getSystemService(AUDIO_SERVICE) as AudioManager
            audioManager = manager
            previousAudioMode = manager.mode
            previousSpeakerphoneState = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.isSpeakerphoneOn = true
        } catch (e: Exception) {
            Log.w(TAG, "Audio routing setup failed", e)
        }
    }

    private fun startCapture() {
        if (!running.get() || recorder != null) return
        serviceScope.launch {
            try {
                val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) throw IllegalStateException("Unsupported 16 kHz microphone format")
                val audio = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min * 2, 4096)
                )
                if (audio.state != AudioRecord.STATE_INITIALIZED) {
                    audio.release()
                    throw IllegalStateException("AudioRecord initialization failed")
                }
                recorder = audio
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(audio.audioSessionId)?.apply { enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(audio.audioSessionId)?.apply { enabled = true }
                audio.startRecording()
                if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("Microphone did not start recording")
                publish(EVENT_STATUS, "LISTENING...")
                val thread = Thread({
                    val frame = ShortArray(320)
                    val bytes = ByteArray(640)
                    while (running.get()) {
                        val count = try { audio.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING) } catch (_: Exception) { -1 }
                        if (count <= 0) {
                            if (running.get()) Log.w(TAG, "AudioRecord read returned $count")
                            continue
                        }
                        if (muted) continue
                        val byteCount = count * 2
                        for (i in 0 until count) {
                            val sample = frame[i].toInt()
                            bytes[i * 2] = (sample and 0xff).toByte()
                            bytes[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
                        }
                        val frameBytes = bytes.copyOf(byteCount)
                        val sent = socket?.send(ByteString.of(*frameBytes)) ?: false
                        if (!sent && running.get()) {
                            Log.w(TAG, "Could not send microphone PCM frame")
                        }
                    }
                }, "JasminGeminiLiveMic").apply { isDaemon = true }
                captureThread = thread
                thread.start()
            } catch (e: Exception) {
                Log.e(TAG, "Microphone capture failed", e)
                publish(EVENT_ERROR, "Microphone start failed: ${e.message ?: e.javaClass.simpleName}")
                stopLive("Microphone error", publishStopped = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun ensureTrack(): AudioTrack {
        track?.let { if (it.state == AudioTrack.STATE_INITIALIZED) return it }
        val min = AudioTrack.getMinBufferSize(OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalStateException("Unsupported 24 kHz audio output")
        val created = AudioTrack(
            AudioManager.STREAM_MUSIC,
            OUTPUT_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min * 2, 8192),
            AudioTrack.MODE_STREAM
        )
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            throw IllegalStateException("AudioTrack initialization failed")
        }
        track = created
        return created
    }

    private fun flushPlayback() {
        try {
            track?.pause()
            track?.flush()
            if (running.get()) track?.play()
        } catch (e: Exception) {
            Log.w(TAG, "Could not flush interrupted audio", e)
        }
    }

    private fun announceQuotaThenStartOffline() {
        val wasMuted = muted
        muted = true
        speakQuotaFallback()
        android.os.Handler(mainLooper).postDelayed({
            if (!wasMuted) muted = false
            startOfflineFallback()
        }, 5500L)
    }

    private fun startOfflineFallback() {
        if (offlineEngine != null) return
        publish(EVENT_STATUS, "GEMINI LIMIT REACHED — STARTING LOCAL VOICE COMMANDS...")
        configureAudio()
        val engine = OfflineWhisperRecognitionEngine(
            context = applicationContext,
            onPartial = { text -> publish(EVENT_PARTIAL, text) },
            onSpeechStarted = { publish(EVENT_SPEECH_STARTED, "") },
            onFinal = { text -> publish(EVENT_FINAL, text) },
            onStatus = { text -> publish(EVENT_STATUS, text) },
            onFatalError = { text ->
                publish(EVENT_ERROR, "OFFLINE VOICE FALLBACK FAILED: $text")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        )
        offlineEngine = engine
        engine.setMuted(muted)
        serviceScope.launch {
            try {
                engine.start()
            } catch (e: Exception) {
                publish(EVENT_ERROR, "OFFLINE VOICE FALLBACK FAILED: ${e.message}")
            }
        }
    }

    private fun speakQuotaFallback() {
        if (!ttsReady) {
            quotaFallbackPending = true
            return
        }
        quotaFallbackPending = false
        try {
            tts?.speak(
                "জেমিনি ফ্রি লিমিট শেষ হয়েছে। এখন আমি ফোনের কিছু কাজ করতে পারব। নতুন AI প্রশ্নের উত্তর কোটা রিসেট হলে দিতে পারব।",
                TextToSpeech.QUEUE_FLUSH,
                null,
                "jasmin-quota-fallback"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Device TTS fallback unavailable", e)
        }
    }

    private fun publish(type: String, text: String) {
        sendBroadcast(Intent(ACTION_EVENT).setPackage(packageName).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_TEXT, text))
    }

    private fun restoreAudioRouting() {
        try {
            audioManager?.let { manager ->
                previousSpeakerphoneState?.let { manager.isSpeakerphoneOn = it }
                previousAudioMode?.let { manager.mode = it }
            }
        } catch (_: Exception) {}
        audioManager = null
        previousAudioMode = null
        previousSpeakerphoneState = null
    }

    private fun stopLive(reason: String, publishStopped: Boolean = true) {
        if (!running.getAndSet(false)) {
            restoreAudioRouting()
            if (publishStopped) publish(EVENT_STOPPED, "")
            return
        }
        Log.i(TAG, "Stopping Gemini Live audio: $reason")
        try { captureThread?.interrupt() } catch (_: Exception) {}
        captureThread = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { aec?.release() } catch (_: Exception) {}
        try { ns?.release() } catch (_: Exception) {}
        aec = null
        ns = null
        try { track?.pause(); track?.flush(); track?.release() } catch (_: Exception) {}
        track = null
        try { socket?.close(1000, "service stopped") } catch (_: Exception) {}
        socket = null
        try { client?.dispatcher?.executorService?.shutdown() } catch (_: Exception) {}
        client = null
        restoreAudioRouting()
        if (publishStopped) publish(EVENT_STOPPED, "")
    }

    override fun onDestroy() {
        try { offlineEngine?.stop() } catch (_: Exception) {}
        offlineEngine = null
        stopLive("service destroyed", publishStopped = false)
        restoreAudioRouting()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
