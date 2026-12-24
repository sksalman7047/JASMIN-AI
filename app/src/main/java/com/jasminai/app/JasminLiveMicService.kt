package com.jasminai.app

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class JasminLiveMicService : Service() {
    companion object {
        const val ACTION_START = "com.jasminai.app.LIVE_MIC_START"
        const val ACTION_STOP = "com.jasminai.app.LIVE_MIC_STOP"
        const val ACTION_SET_MUTED = "com.jasminai.app.LIVE_MIC_SET_MUTED"
        const val ACTION_EVENT = "com.jasminai.app.LIVE_MIC_EVENT"
        const val EXTRA_TYPE = "event_type"
        const val EXTRA_TEXT = "event_text"
        const val EXTRA_MUTED = "muted"
        const val EVENT_STATUS = "status"
        const val EVENT_SPEECH_STARTED = "speech_started"
        const val EVENT_PARTIAL = "partial"
        const val EVENT_FINAL = "final"
        const val EVENT_ERROR = "error"
        const val EVENT_STOPPED = "stopped"
        private const val TAG = "JASMINLiveMicService"
        private const val MAX_RECONNECT_ATTEMPTS = 2
        private const val MAX_MIC_RECOVERY_ATTEMPTS = 1
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var engine: OfflineWhisperRecognitionEngine? = null
    @Volatile private var muted = false
    @Volatile private var userRequestedStop = false
    @Volatile private var reconnecting = false
    private var reconnectAttempts = 0
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneState: Boolean? = null
    private var audioManager: AudioManager? = null

    /**
     * Put both capture and playback in Android communication mode so the
     * platform AEC can use the downlink reference instead of treating
     * Jasmin's loudspeaker output as unrelated room noise.
     */
    private fun configureCommunicationAudio() {
        try {
            val manager = getSystemService(AUDIO_SERVICE) as AudioManager
            audioManager = manager
            if (previousAudioMode == null) previousAudioMode = manager.mode
            if (previousSpeakerphoneState == null) previousSpeakerphoneState = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.isSpeakerphoneOn = true
            Log.i(TAG, "Communication audio configured: mode=${manager.mode}, speakerphone=${manager.isSpeakerphoneOn}")
        } catch (e: Exception) {
            Log.e(TAG, "Could not configure communication audio routing", e)
            publish(EVENT_STATUS, "AUDIO ROUTING WARNING: ${e.message ?: "unknown"}")
        }
    }

    private fun restoreAudioMode() {
        try {
            val manager = audioManager ?: return
            previousSpeakerphoneState?.let { manager.isSpeakerphoneOn = it }
            previousAudioMode?.let { manager.mode = it }
            Log.i(TAG, "Previous audio routing restored")
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore previous audio routing", e)
        } finally {
            previousAudioMode = null
            previousSpeakerphoneState = null
            audioManager = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, JasminVoiceNotification.ACTION_END -> {
                userRequestedStop = true
                reconnecting = false
                Log.i(TAG, "Microphone stop requested by user/notification")
                stopEngine("user requested stop")
                restoreAudioMode()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_MUTED, JasminVoiceNotification.ACTION_MUTE -> {
                val requestedMuted = intent.hasExtra(EXTRA_MUTED)
                muted = if (requestedMuted) intent.getBooleanExtra(EXTRA_MUTED, false) else !muted
                engine?.setMuted(muted)
                JasminVoiceNotification.show(this, muted)
                publish(EVENT_STATUS, if (muted) "MICROPHONE MUTED" else "LISTENING...")
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                userRequestedStop = false
                startMic()
            }
        }
        return START_NOT_STICKY
    }

    private fun startMic() {
        if (userRequestedStop || engine != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            publish(EVENT_ERROR, "Microphone permission is missing.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        try {
            val notification = JasminVoiceNotification.build(this, muted)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Foreground microphone start failed", e)
            publish(EVENT_ERROR, "Could not start microphone service: ${e.message}")
            stopSelf()
            return
        }

        configureCommunicationAudio()
        Log.i(TAG, "Starting offline Whisper/AEC engine; reconnectAttempt=$reconnectAttempts")
        val live = OfflineWhisperRecognitionEngine(
            context = applicationContext,
            onPartial = { text -> publish(EVENT_PARTIAL, text) },
            onSpeechStarted = { publish(EVENT_SPEECH_STARTED, "") },
            onFinal = { text -> publish(EVENT_FINAL, text) },
            onStatus = { text -> publish(EVENT_STATUS, text) },
            onFatalError = { text -> handleEngineError(text) }
        )
        engine = live
        live.setMuted(muted)

        serviceScope.launch {
            try {
                live.start()
                if (engine !== live || userRequestedStop) return@launch
                reconnecting = false
                publish(EVENT_STATUS, "LISTENING...")
                serviceScope.launch {
                    delay(30_000)
                    if (engine === live && !reconnecting) reconnectAttempts = 0
                }
            } catch (e: Exception) {
                Log.e(TAG, "Live microphone engine startup failed", e)
                val detail = e.message ?: e.javaClass.simpleName
                handleEngineError(
                    if (detail.contains("timed out", true) || detail.contains("provider", true) || detail.contains("socket", true))
                        "VOICE NETWORK ERROR: $detail"
                    else "VOICE START FAILED: $detail"
                )
            }
        }
    }

    private fun handleEngineError(message: String) {
        val failedEngine = engine
        if (failedEngine == null || userRequestedStop) {
            Log.d(TAG, "Ignoring late microphone error after stop: $message")
            return
        }

        val micFailure = message.startsWith("MIC ERROR", true)
        val retryable = message.startsWith("VOICE NETWORK ERROR", true) ||
            message.contains("connection closed", true) ||
            message.contains("connection timed out", true) ||
            message.contains("provider did not become ready", true) ||
            message.startsWith("MIC ERROR: AUDIO_READ_", true) ||
            message.startsWith("MIC ERROR: AUDIO_CAPTURE", true)
        val retryLimit = if (micFailure) MAX_MIC_RECOVERY_ATTEMPTS else MAX_RECONNECT_ATTEMPTS

        if (retryable && reconnectAttempts < retryLimit && !reconnecting) {
            reconnectAttempts += 1
            reconnecting = true
            Log.w(TAG, "Recoverable microphone failure; reconnect attempt $reconnectAttempts/$retryLimit: $message")
            publish(EVENT_STATUS, "RECOVERING MICROPHONE AFTER AUDIO ERROR...")
            engine = null
            try { failedEngine.stop() } catch (e: Exception) { Log.w(TAG, "Old microphone engine cleanup failed", e) }
            serviceScope.launch {
                delay(if (micFailure) 1500L else 500L * reconnectAttempts)
                if (userRequestedStop || engine != null) {
                    reconnecting = false
                    return@launch
                }
                reconnecting = false
                startMic()
            }
            return
        }

        Log.e(TAG, "Microphone stopped after unrecoverable/exhausted failure: $message")
        publish(EVENT_ERROR, message)
        stopEngine("fatal error")
        restoreAudioMode()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publish(type: String, text: String) {
        sendBroadcast(Intent(ACTION_EVENT).setPackage(packageName).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_TEXT, text))
    }

    private fun stopEngine(reason: String, publishStopped: Boolean = true) {
        Log.i(TAG, "Stopping microphone engine: $reason")
        val old = engine
        engine = null
        try { old?.stop() } catch (e: Exception) { Log.w(TAG, "Engine stop error", e) }
        if (publishStopped) publish(EVENT_STOPPED, "")
    }

    override fun onDestroy() {
        Log.i(TAG, "Microphone service destroyed")
        stopEngine("service destroyed", publishStopped = false)
        restoreAudioMode()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
