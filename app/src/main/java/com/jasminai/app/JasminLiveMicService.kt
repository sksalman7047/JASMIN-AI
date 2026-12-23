package com.jasminai.app

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var engine: BengaliLiveSpeechEngine? = null
    @Volatile private var muted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, JasminVoiceNotification.ACTION_END -> {
                stopEngine(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
            }
            ACTION_SET_MUTED, JasminVoiceNotification.ACTION_MUTE -> {
                val requestedMuted = intent.hasExtra(EXTRA_MUTED)
                muted = if (requestedMuted) intent.getBooleanExtra(EXTRA_MUTED, false) else !muted
                engine?.setMuted(muted)
                JasminVoiceNotification.show(this, muted)
                publish(EVENT_STATUS, if (muted) "MICROPHONE MUTED" else "LISTENING...")
                return START_NOT_STICKY
            }
            ACTION_START, null -> startMic()
        }
        return START_NOT_STICKY
    }

    private fun startMic() {
        if (engine != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            publish(EVENT_ERROR, "Microphone permission is missing."); stopSelf(); return
        }
        try {
            val notification = JasminVoiceNotification.build(this, muted)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(JasminVoiceNotification.NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Foreground microphone start failed", e)
            publish(EVENT_ERROR, "Could not start microphone service: ${e.message}")
            stopSelf(); return
        }
        val live = BengaliLiveSpeechEngine(
            context = applicationContext,
            onPartial = { text -> publish(EVENT_PARTIAL, text) },
            onSpeechStarted = { publish(EVENT_SPEECH_STARTED, "") },
            onFinal = { text -> publish(EVENT_FINAL, text) },
            onStatus = { text -> publish(EVENT_STATUS, text) },
            onError = { text ->
                publish(EVENT_ERROR, text); stopEngine(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        )
        engine = live
        live.setMuted(muted)
        serviceScope.launch {
            try {
                live.start()
                publish(EVENT_STATUS, "LISTENING...")
            } catch (e: Exception) {
                Log.e(TAG, "AudioRecord startup failed", e)
                publish(EVENT_ERROR, "VOICE START FAILED: ${e.message ?: e.javaClass.simpleName}")
                stopEngine(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
    }

    private fun publish(type: String, text: String) {
        sendBroadcast(Intent(ACTION_EVENT).setPackage(packageName).putExtra(EXTRA_TYPE, type).putExtra(EXTRA_TEXT, text))
    }
    private fun stopEngine() {
        val old = engine; engine = null
        try { old?.stop() } catch (e: Exception) { Log.w(TAG, "Engine stop error", e) }
        publish(EVENT_STOPPED, "")
    }
    override fun onDestroy() { stopEngine(); serviceScope.cancel(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
