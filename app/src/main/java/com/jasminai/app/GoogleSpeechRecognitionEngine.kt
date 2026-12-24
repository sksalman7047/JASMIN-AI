package com.jasminai.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Uses the device's configured speech-recognition service (normally Google Speech Services).
 * No Sarvam socket, subscription key, or server-side STT quota is involved.
 */
class GoogleSpeechRecognitionEngine(
    context: Context,
    private val onPartial: (String) -> Unit,
    private val onSpeechStarted: () -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    companion object {
        private const val TAG = "JASMIN_GOOGLE_ASR"
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var muted = false
    @Volatile private var restartPending = false
    private var consecutiveErrors = 0

    private val restartRunnable = Runnable {
        restartPending = false
        if (running.get() && !muted) startListening()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            running.set(false)
            onFatalError("Google Speech Recognition is unavailable. Install or enable Google Speech Services.")
            return
        }
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).also { speech ->
                speech.setRecognitionListener(listener)
            }
            startListening()
        } catch (error: Exception) {
            running.set(false)
            Log.e(TAG, "Could not initialize speech recognizer", error)
            onFatalError("Speech recognizer initialization failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-IN")
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        if (Build.VERSION.SDK_INT >= 34) {
            putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
            putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, "balanced")
            putStringArrayListExtra(
                RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                arrayListOf("bn-IN", "hi-IN", "en-IN")
            )
            putStringArrayListExtra(
                RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES,
                arrayListOf("bn-IN", "hi-IN", "en-IN")
            )
        }
    }

    private fun startListening() {
        if (!running.get() || muted) return
        try {
            recognizer?.startListening(buildIntent())
            onStatus("LISTENING...")
        } catch (error: Exception) {
            Log.e(TAG, "startListening failed", error)
            scheduleRestart("Speech service restarting...")
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
            onStatus("LISTENING...")
        }

        override fun onBeginningOfSpeech() {
            onSpeechStarted()
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            onStatus("PROCESSING SPEECH...")
        }

        override fun onError(error: Int) {
            if (!running.get() || muted) return
            Log.w(TAG, "SpeechRecognizer error=$error")
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    running.set(false)
                    onFatalError("Microphone permission is missing.")
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart("LISTENING...")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_CLIENT,
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_AUDIO -> scheduleRestart("RECONNECTING SPEECH RECOGNITION...")
                else -> scheduleRestart("RECONNECTING SPEECH RECOGNITION...")
            }
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotBlank() && running.get()) {
                consecutiveErrors = 0
                onFinal(text)
            }
            scheduleRestart("LISTENING...", 250L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotBlank() && running.get()) onPartial(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun scheduleRestart(status: String, delayMs: Long = 700L) {
        if (!running.get() || muted || restartPending) return
        restartPending = true
        consecutiveErrors++
        onStatus(status)
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs.coerceAtMost(2500L))
    }

    fun setMuted(value: Boolean) {
        muted = value
        if (value) {
            handler.removeCallbacks(restartRunnable)
            restartPending = false
            try { recognizer?.cancel() } catch (_: Exception) {}
            onStatus("MICROPHONE MUTED")
        } else if (running.get()) {
            scheduleRestart("LISTENING...", 250L)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        handler.removeCallbacksAndMessages(null)
        restartPending = false
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }
}
