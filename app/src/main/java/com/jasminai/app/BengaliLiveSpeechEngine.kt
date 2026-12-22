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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Continuous multilingual speech input using Android's speech service.
 * Uses system recognition instead of loading a native sherpa/ONNX model,
 * which previously crashed while constructing OnlineRecognizer.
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
        private const val PREFS = "jasmin_voice_diag"
        private const val STAGE_KEY = "last_stage"
        private const val ERROR_KEY = "last_error"
        private const val RESTART_DELAY_MS = 500L
        private const val NO_MATCH_RESTART_DELAY_MS = 1100L
        private const val EXTRA_ENABLE_LANGUAGE_SWITCH =
            "android.speech.extra.ENABLE_LANGUAGE_SWITCH"
        private const val EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES =
            "android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES"
        private const val EXTRA_ENABLE_LANGUAGE_DETECTION =
            "android.speech.extra.ENABLE_LANGUAGE_DETECTION"
        private const val EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES =
            "android.speech.extra.LANGUAGE_DETECTION_ALLOWED_LANGUAGES"
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var restartPending = false

    private fun saveStage(stage: String, error: String? = null) {
        val edit = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(STAGE_KEY, stage)
        if (error != null) edit.putString(ERROR_KEY, error.take(500))
        edit.commit()
        Log.i(TAG, "VOICE_DIAG stage=$stage")
    }

    suspend fun start() {
        withContext(Dispatchers.Main.immediate) {
            if (running.get()) return@withContext
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                error("এই ফোনে Android Speech Recognition service পাওয়া যায়নি")
            }

            saveStage("ANDROID_RECOGNIZER_INIT")
            running.set(true)

            try {
                val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
                speechRecognizer = recognizer
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (running.get()) {
                            saveStage("CALLBACK_READY_FOR_SPEECH")
                            onStatus("LISTENING...")
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        saveStage("CALLBACK_BEGINNING_OF_SPEECH")
                        Log.d(TAG, "Speech input detected")
                        onStatus("HEARING YOUR VOICE...")
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        if (running.get() && rmsdB > -2f) {
                            Log.d(TAG, "Microphone audio level detected: $rmsdB dB")
                        }
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        if (running.get()) {
                            saveStage("CALLBACK_END_OF_SPEECH")
                            onStatus("PROCESSING SPEECH...")
                        }
                    }

                    override fun onError(error: Int) {
                        Log.w(TAG, "Android speech recognition error=$error")
                        if (!running.get()) return
                        val detail = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
                            SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "PERMISSION"
                            SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
                            SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
                            SpeechRecognizer.ERROR_SERVER -> "SERVER"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
                            else -> "UNKNOWN"
                        }
                        saveStage("ANDROID_RECOGNIZER_ERROR", "code=$error ($detail)")

                        if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            // No speech match is a normal outcome in continuous listening,
                            // not a microphone failure. Give the recognizer a short quiet gap.
                            onStatus("শুনছি...")
                            scheduleRestart(NO_MATCH_RESTART_DELAY_MS)
                            return
                        }

                        onStatus("VOICE INPUT RETRYING...")
                        if (error != SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                            onError("Android speech recognition error $error: $detail")
                        }
                        scheduleRestart()
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        saveStage(if (text.isBlank()) "CALLBACK_RESULTS_EMPTY" else "CALLBACK_RESULTS_RECEIVED")
                        if (text.isNotBlank() && !muted.get() && running.get()) {
                            onFinal(text)
                        }
                        scheduleRestart()
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (text.isNotBlank() && !muted.get() && running.get()) {
                            saveStage("CALLBACK_PARTIAL_RESULTS")
                            onPartial(text)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                saveStage("ANDROID_RECOGNIZER_READY")
                startListeningInternal()
            } catch (e: Exception) {
                running.set(false)
                saveStage("ANDROID_RECOGNIZER_START_FAILED", e.message ?: e.javaClass.simpleName)
                try { speechRecognizer?.destroy() } catch (_: Exception) {}
                speechRecognizer = null
                throw e
            }
        }
    }

    private fun buildRecognitionIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)

            // Allow a little more time for natural pauses before Android closes
            // the current recognition segment and reports NO_MATCH.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3200L)

            // Android 14+ providers may automatically switch between the
            // three requested languages when their speech models are installed.
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putStringArrayListExtra(
                    EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                    arrayListOf("bn-IN", "en-IN", "hi-IN")
                )
                putExtra(EXTRA_ENABLE_LANGUAGE_SWITCH, "balanced")
                putStringArrayListExtra(
                    EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES,
                    arrayListOf("bn-IN", "en-IN", "hi-IN")
                )
            }
        }

    private fun startListeningInternal() {
        if (!running.get()) return
        val recognizer = speechRecognizer ?: return
        try {
            restartPending = false
            recognizer.startListening(buildRecognitionIntent())
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            saveStage("ANDROID_START_LISTENING_FAILED", e.message ?: e.javaClass.simpleName)
            onError(e.message ?: "Could not start Android speech recognition")
            scheduleRestart()
        }
    }

    private fun scheduleRestart(delayMs: Long = RESTART_DELAY_MS) {
        if (!running.get() || restartPending) return
        restartPending = true
        mainHandler.postDelayed({
            restartPending = false
            if (running.get()) {
                // onResults/onError already terminate the previous recognition session.
                // Calling cancel() here can emit ERROR_CLIENT and schedule a second restart.
                startListeningInternal()
            }
        }, delayMs)
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
        Log.i(TAG, "Microphone input muted=$value")
    }

    fun stop() {
        running.set(false)
        restartPending = false
        mainHandler.removeCallbacksAndMessages(null)
        val recognizer = speechRecognizer
        speechRecognizer = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try { recognizer?.cancel() } catch (_: Exception) {}
            try { recognizer?.destroy() } catch (_: Exception) {}
        } else {
            mainHandler.post {
                try { recognizer?.cancel() } catch (_: Exception) {}
                try { recognizer?.destroy() } catch (_: Exception) {}
            }
        }
        // Preserve the last diagnostic stage so MainActivity can show it
        // after the app is reopened. MainActivity clears it after displaying.
    }
}
