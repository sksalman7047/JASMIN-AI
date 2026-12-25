
package com.jasminai.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Notification
import android.os.Build
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import android.os.SystemClock
import android.provider.Settings
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private data class PendingDeviceAction(val kind: String, val target: String, val hour: Int = 0, val minute: Int = 0)

private data class ChatLine(
    val fromUser: Boolean,
    val text: String
)

private enum class JasminState {
    IDLE, LISTENING, THINKING, SPEAKING, ERROR
}

private class JasminPlaybackController {
    @Volatile var player: android.media.MediaPlayer? = null
    @Volatile var interruptPlayback: (() -> Unit)? = null
    @Volatile var streamStop: (() -> Unit)? = null

    fun stop() {
        streamStop?.invoke()
        interruptPlayback?.invoke()
    }
}

private data class VoiceStreamResult(val text: String, val error: String? = null)

private suspend fun streamVoiceReply(
    message: String,
    history: List<ChatLine>,
    savedMemory: String,
    geminiApiKey: String,
    playbackController: JasminPlaybackController,
    onText: (String) -> Unit,
    onAudioStarted: () -> Unit
): VoiceStreamResult = suspendCancellableCoroutine { continuation ->
    val baseUrl = BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')
        .replaceFirst("https://", "wss://")
        .replaceFirst("http://", "ws://")
    val client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    val minBuffer = android.media.AudioTrack.getMinBufferSize(
        24000, android.media.AudioFormat.CHANNEL_OUT_MONO,
        android.media.AudioFormat.ENCODING_PCM_16BIT
    )
    if (minBuffer <= 0) {
        continuation.resume(VoiceStreamResult("", "Audio output initialization failed."))
        client.dispatcher.executorService.shutdown()
        return@suspendCancellableCoroutine
    }
    val track = try {
        android.media.AudioTrack(
            android.media.AudioManager.STREAM_MUSIC, 24000,
            android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, 8192), android.media.AudioTrack.MODE_STREAM
        )
    } catch (e: Exception) {
        continuation.resume(VoiceStreamResult("", "Audio output error: " + (e.message ?: "unknown")))
        client.dispatcher.executorService.shutdown()
        return@suspendCancellableCoroutine
    }
    if (track.state != android.media.AudioTrack.STATE_INITIALIZED) {
        track.release()
        continuation.resume(VoiceStreamResult("", "Audio output could not start."))
        client.dispatcher.executorService.shutdown()
        return@suspendCancellableCoroutine
    }

    val completed = AtomicBoolean(false)
    val interrupted = AtomicBoolean(false)
    val textBuffer = StringBuilder()
    val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
    val audioStarted = AtomicBoolean(false)
    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    var finalText = ""
    var streamError: String? = null
    var socket: okhttp3.WebSocket? = null

    fun finish(result: VoiceStreamResult, waitForPlayback: Boolean) {
        if (!completed.compareAndSet(false, true)) return
        playbackController.streamStop = null
        playbackController.interruptPlayback = null
        if (waitForPlayback && !interrupted.get()) {
            val targetFrames = totalBytes.get() / 2L
            val deadline = SystemClock.elapsedRealtime() + 4000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val played = track.playbackHeadPosition.toLong() and 0xffffffffL
                if (played >= targetFrames) break
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
            }
        }
        try { track.stop() } catch (_: Exception) {}
        try { track.release() } catch (_: Exception) {}
        if (continuation.isActive) continuation.resume(result)
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    val stopStream = {
        if (interrupted.compareAndSet(false, true)) {
            try { socket?.send(org.json.JSONObject().put("event", "cancel").toString()) } catch (_: Exception) {}
            try { socket?.close(1000, "user interrupted") } catch (_: Exception) {}
            finish(VoiceStreamResult(textBuffer.toString(), "__INTERRUPTED__"), false)
        }
    }
    playbackController.streamStop = stopStream
    playbackController.interruptPlayback = stopStream

    val jasminPrompt = message
    val historyJson = org.json.JSONArray()
    history.forEach { line ->
        historyJson.put(
            org.json.JSONObject()
                .put("role", if (line.fromUser) "user" else "model")
                .put("text", line.text)
        )
    }
    val payload = org.json.JSONObject()
        .put("event", "start")
        .put("message", jasminPrompt)
        .put("languageCode", when {
            Regex("[\\u0980-\\u09FF]").containsMatchIn(message) -> "bn-IN"
            Regex("[\\u0900-\\u097F]").containsMatchIn(message) -> "hi-IN"
            else -> "en-IN"
        })
        .put("history", historyJson)
        .put("memory", savedMemory)
        .toString()

    val request = okhttp3.Request.Builder()
        .url(baseUrl + "/api/voice-stream")
        .header("X-Gemini-API-Key", geminiApiKey)
        .build()
    socket = client.newWebSocket(request, object : okhttp3.WebSocketListener() {
        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
            try {
                track.play()
                webSocket.send(payload)
            } catch (e: Exception) {
                streamError = "Voice stream start failed: " + (e.message ?: "unknown")
                webSocket.close(1011, "audio start failed")
            }
        }

        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
            try {
                val event = org.json.JSONObject(text)
                when (event.optString("event")) {
                    "text" -> {
                        val part = event.optString("text")
                        if (part.isNotEmpty()) {
                            val current = synchronized(textBuffer) {
                                textBuffer.append(part)
                                textBuffer.toString()
                            }
                            finalText = current
                            mainHandler.post { onText(current) }
                        }
                    }
                    "done" -> finalText = event.optString("text", textBuffer.toString())
                    "error" -> {
                        streamError = event.optString("message", "Voice stream failed.")
                        webSocket.close(1011, "voice stream error")
                    }
                }
            } catch (e: Exception) {
                streamError = "Invalid voice stream response: " + (e.message ?: "unknown")
                webSocket.close(1011, "invalid response")
            }
        }

        override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
            if (completed.get() || interrupted.get()) return
            val pcm = bytes.toByteArray()
            if (pcm.isNotEmpty()) {
                if (audioStarted.compareAndSet(false, true)) {
                    mainHandler.post { onAudioStarted() }
                }
                var offset = 0
                var writeFailed = false
                while (offset < pcm.size && !completed.get() && !interrupted.get()) {
                    val written = try {
                        track.write(pcm, offset, pcm.size - offset, android.media.AudioTrack.WRITE_BLOCKING)
                    } catch (e: Exception) {
                        Log.e("JASMIN_STREAM_TTS", "AudioTrack write failed", e)
                        -1
                    }
                    if (written <= 0) {
                        streamError = "Streaming audio playback failed: " + written
                        writeFailed = true
                        break
                    }
                    offset += written
                    totalBytes.addAndGet(written.toLong())
                }
                if (writeFailed) webSocket.close(1011, "audio playback failed")
            }
        }

        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
            if (!completed.get()) {
                val detail = t.message ?: "Cannot reach voice streaming backend"
                finish(VoiceStreamResult(finalText.ifBlank { textBuffer.toString() }, streamError ?: detail), false)
            }
        }

        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
            if (!completed.get()) {
                val resultText = finalText.ifBlank { textBuffer.toString() }
                val hasAudio = audioStarted.get() && totalBytes.get() > 0L
                val error = streamError ?: when {
                    code != 1000 -> "Voice stream closed (" + code + "): " + reason
                    !hasAudio -> "Voice stream completed without audio; switching to fallback voice."
                    else -> null
                }
                finish(VoiceStreamResult(resultText, error), code == 1000 && hasAudio)
            }
        }
    })

    continuation.invokeOnCancellation {
        try { socket?.send(org.json.JSONObject().put("event", "cancel").toString()) } catch (_: Exception) {}
        try { socket?.close(1000, "request cancelled") } catch (_: Exception) {}
        if (!completed.get()) finish(VoiceStreamResult(textBuffer.toString(), "__INTERRUPTED__"), false)
    }
}

private fun jasminRecognitionIntent(): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-IN")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-IN")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Jasmin")
    }

private val Cyan = Color(0xFF42E8FF)
private val Blue = Color(0xFF168DFF)
private val Dark = Color(0xFF020817)
private val Panel = Color(0xFF0A1B30)
private val Muted = Color(0xFF89A9C5)

private fun isScreenQuestion(message: String): Boolean {
    val text = message.lowercase(Locale.ROOT)
    val phrases = listOf(
        "স্ক্রিনে কি আছে",
        "স্ক্রিনে কী আছে",
        "স্ক্রিনে কি লেখা",
        "স্ক্রিনে কী লেখা",
        "এখানে কি লেখা",
        "এখানে কী লেখা",
        "এখানে কি আছে",
        "এখানে কী আছে",
        "এটা পড়ে শোনাও",
        "এটা পড়ে শোনাও",
        "পড়ে শোনাও",
        "পড়ে শোনাও",
        "স্ক্রিনটা পড়ো",
        "স্ক্রিনটা পড়ো",
        "কি দেখছ",
        "কী দেখছ",
        "what is on my screen",
        "what's on my screen",
        "what does this say",
        "what is written here",
        "read this screen",
        "read my screen",
        "what am i looking at"
    )
    return phrases.any { text.contains(it) }
}

private fun stopLiveMicService(context: Context) {
    try { context.stopService(Intent(context, JasminLiveMicService::class.java)) }
    catch (e: Exception) { Log.w("JASMIN_LIVE_ASR", "Could not stop microphone service", e) }
}
private fun setLiveMicMuted(context: Context, muted: Boolean) {
    try { context.startService(Intent(context, JasminLiveMicService::class.java).setAction(JasminLiveMicService.ACTION_SET_MUTED).putExtra(JasminLiveMicService.EXTRA_MUTED, muted)) }
    catch (e: Exception) { Log.w("JASMIN_LIVE_ASR", "Could not update microphone mute state", e) }
}

class MainActivity : ComponentActivity() {

    private var startVoiceRequest by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val voiceDiag = getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
        val previousVoiceStage = voiceDiag.getString("last_stage", null)
        if (previousVoiceStage != null && previousVoiceStage != "LISTENING_STARTED") {
            android.widget.Toast.makeText(
                this,
                "Voice engine stopped at: $previousVoiceStage",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
        voiceDiag.edit().remove("last_stage").commit()

        startVoiceRequest =
            intent?.getBooleanExtra(
                JasminWakeService.EXTRA_START_VOICE,
                false
            ) == true

        setContent {
            JasminAuthGate {
                JasminScreen(
                    startVoiceRequest = startVoiceRequest,
                    onVoiceRequestHandled = {
                        startVoiceRequest = false
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        if (
            intent.getBooleanExtra(
                JasminWakeService.EXTRA_START_VOICE,
                false
            )
        ) {
            startVoiceRequest = true
        }
    }
}

@Composable
private fun JasminScreen(
    startVoiceRequest: Boolean = false,
    onVoiceRequestHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var permissionRefresh by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permissionRefresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val lines = remember {
        mutableStateListOf(
            ChatLine(false, "Hello! I'm Jasmin. How can I help you today?")
        )
    }
    // Keep a separate hidden conversation context for voice-only mode too.
    val conversationHistory = remember { mutableStateListOf<ChatLine>() }

    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var voiceEnabled by remember { mutableStateOf(true) }
    var speaking by remember { mutableStateOf(false) }
    var listening by remember { mutableStateOf(false) }
    var continuousVoiceMode by remember { mutableStateOf(false) }
    var voiceOnlyMode by remember { mutableStateOf(false) }
    var wakeListening by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("SYSTEM READY") }
    var voiceError by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf("Home") }
    var savedMemory by remember { mutableStateOf("") }
    var geminiApiKey by remember { mutableStateOf("") }
    var partialSpeech by remember { mutableStateOf("") }
    var liveInputTranscript by remember { mutableStateOf("") }
    var liveOutputTranscript by remember { mutableStateOf("") }
    var offlineOnlyMode by remember { mutableStateOf(false) }
    var speechRecognizerError by remember { mutableStateOf("") }
    var jasminState by remember { mutableStateOf(JasminState.IDLE) }
    val playbackController = remember { JasminPlaybackController() }
    var bargeInDetected by remember { mutableStateOf(false) }
    var pendingBargeInText by remember { mutableStateOf("") }
    var currentAssistantSpeech by remember { mutableStateOf("") }
    var lastAssistantSpeech by remember { mutableStateOf("") }
    var assistantSpeechFinishedAt by remember { mutableLongStateOf(0L) }
    var pendingDeviceAction by remember { mutableStateOf<PendingDeviceAction?>(null) }

    LaunchedEffect(Unit) {
        val diagnostics = context.getSharedPreferences("jasmin_voice_diag", Context.MODE_PRIVATE)
        val previousStage = diagnostics.getString("last_stage", null)
        if (previousStage != null && previousStage != "LISTENING_STARTED") {
            speechRecognizerError = "আগেরবার Voice Engine বন্ধ হয়েছে: " + previousStage
            status = "VOICE ENGINE STOPPED"
        }
        diagnostics.edit().remove("last_stage").apply()
        val signedInUser = FirebaseAuth.getInstance().currentUser
        if (signedInUser != null) {
            try {
                geminiApiKey = JasminKeyVault.readFromDevice(context, signedInUser.uid)
            } catch (e: Exception) {
                Log.w("JASMIN_API_KEY", "Could not unlock saved Gemini API key", e)
                geminiApiKey = ""
            }
            try {
                val profile = FirebaseFirestore.getInstance()
                    .collection("users")
                    .document(signedInUser.uid)
                    .get()
                    .awaitTask()
                savedMemory = profile.getString("memoryText").orEmpty()
            } catch (e: Exception) {
                Log.w("JASMIN_MEMORY", "Could not load account memory", e)
            }
        }
    }

    val recognizer = remember {
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            SpeechRecognizer.createSpeechRecognizer(context)
        } else null
    }
    var liveMicActive by remember { mutableStateOf(false) }
    var microphoneMuted by remember { mutableStateOf(false) }
    var callAssistantEnabled by remember {
        mutableStateOf(
            context.getSharedPreferences("jasmin_controls", Context.MODE_PRIVATE)
                .getBoolean("call_assistant_enabled", true)
        )
    }

    fun startWakeService() {
        if (geminiApiKey.isBlank()) {
            selectedTab = "Profile"
            speechRecognizerError = "আগে Profile-এর API Key ঘরে Google Gemini API Key বসিয়ে Save করো।"
            status = "GOOGLE API KEY REQUIRED"
            return
        }
        try {
            val serviceIntent = Intent(
                context,
                JasminWakeService::class.java
            )
            ContextCompat.startForegroundService(context, serviceIntent)
            wakeListening = true
            status = "WAKE WORD LISTENING"
        } catch (e: Exception) {
            wakeListening = false
            status = "WAKE SERVICE ERROR: ${e.message}"
        }
    }

    fun stopWakeService() {
        try {
            val serviceIntent = Intent(
                context,
                JasminWakeService::class.java
            ).apply {
                action = JasminWakeService.ACTION_STOP
            }
            context.startService(serviceIntent)
            wakeListening = false
            status = "WAKE LISTENING OFF"
        } catch (e: Exception) {
            status = "COULD NOT STOP WAKE SERVICE"
        }
    }

    val wakePermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { _ ->
            val audioGranted =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

            if (audioGranted) {
                startWakeService()
            } else {
                status = "MICROPHONE PERMISSION DENIED"
            }
        }

    fun toggleWakeListening() {
        if (wakeListening) {
            stopWakeService()
            return
        }

        val missingPermissions = mutableListOf<String>()

        if (
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.RECORD_AUDIO)
        }

        if (
            android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missingPermissions.isEmpty()) {
            startWakeService()
        } else {
            wakePermissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }

    fun sendMessage(rawMessage: String, fromVoice: Boolean = false) {
        val message = rawMessage.trim()
        if (message.isEmpty() || (busy && !bargeInDetected)) return
        if (geminiApiKey.isBlank()) {
            selectedTab = "Profile"
            speechRecognizerError = "আগে Profile-এর API Key ঘরে Google Gemini API Key বসিয়ে Save করো।"
            status = "GOOGLE API KEY REQUIRED"
            return
        }
        val requestStartedAt = SystemClock.elapsedRealtime()
        Log.i("JASMIN_TIMING", "sendMessage started: fromVoice=" + fromVoice + ", chars=" + message.length)

        if (!fromVoice && !voiceOnlyMode) lines.add(ChatLine(true, message))
        conversationHistory.add(ChatLine(true, message))
        while (conversationHistory.size > 20) conversationHistory.removeAt(0)
        input = ""
        busy = true
        speaking = false
        jasminState = JasminState.THINKING
        status = "JASMIN IS THINKING"
        voiceError = ""
        speechRecognizerError = ""
        // Voice conversations must stay on the Rox-style Home screen while Jasmin answers.
        if (!fromVoice && !voiceOnlyMode && !continuousVoiceMode) selectedTab = "Chat"

        scope.launch {
            val lower = message.lowercase(Locale.ROOT)
            val service = JasminAccessibilityService.instance

            val tapMatch = Regex(
                """(?:tap|ট্যাপ)\s+(\d{1,4})\s*[, ]\s*(\d{1,4})""",
                RegexOption.IGNORE_CASE
            ).find(message)


            val appLaunchMatch = Regex(
                """^(?:(?:please\\s+)?(?:open|launch|start|খুলে দাও|খুলে ফেলো|চালু করো|ওপেন করো|খোলো|খুলুন|khol do|khule dao|chalu koro|kholo|khol|खोल दो|चालू करो|खोलो)\\s+(?:the\\s+)?(.+?)|(.+?)\\s+(?:please\\s+)?(?:open|launch|start|খোলো|খুলে দাও|খুলে ফেলো|চালু করো|ওপেন করো|open koro|khol|khol do|kholo|khule dao|chalu koro|खोलो|खोल दो|चालू करो))$""",
                RegexOption.IGNORE_CASE
            ).find(message.trim())
            val clickTextMatch = Regex("""(?:tap|click|open|চাপো|খোলো)\s+(?:the\s+)?(?:button\s+)?(.+)""", RegexOption.IGNORE_CASE).find(message)
            val typeTextMatch = Regex("""(?:type|লিখো|টাইপ করো)\s+(.+)""", RegexOption.IGNORE_CASE).find(message)
            val longPressMatch = Regex("""(?:long press|দীর্ঘক্ষণ চাপো)\s+(\d{1,4})\s*[, ]\s*(\d{1,4})""", RegexOption.IGNORE_CASE).find(message)
            val callMatch = Regex("""(?:call|phone|কল করো|ফোন করো|ফোন লাগাও)\s+(.+)""", RegexOption.IGNORE_CASE).find(message)
            val normalizedDigits = message.map { ch -> when (ch) { '০' -> '0'; '১' -> '1'; '২' -> '2'; '৩' -> '3'; '৪' -> '4'; '৫' -> '5'; '৬' -> '6'; '৭' -> '7'; '৮' -> '8'; '৯' -> '9'; else -> ch } }.joinToString("")
            val alarmMatch = Regex("""(?:set an alarm|set alarm|alarm|অ্যালার্ম|এলার্ম)\s*(?:for|at|দাও|দিয়ে দাও)?\s*(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE).find(normalizedDigits)

            val answer = when {
                callMatch != null && !callAssistantEnabled -> "Call Assistant বন্ধ আছে। Three dots থেকে এটি চালু করো।"

                callMatch != null -> {
                    val target = callMatch.groupValues[1].trim().trimEnd('.', '!', '?')
                    val digits = target.filter { it.isDigit() || it == '+' }
                    val phoneNumber = if (digits.length >= 7) digits else {
                        try {
                            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(target))
                            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.NUMBER), null, null, null)?.use { cursor ->
                                if (cursor.moveToFirst()) cursor.getString(0) else null
                            }
                        } catch (_: Exception) { null }
                    }
                    if (phoneNumber.isNullOrBlank()) {
                        "এই নাম বা নম্বরটি Contacts-এ পেলাম না। নম্বরসহ আবার বলো, অথবা Contacts permission চালু করো।"
                    } else {
                        pendingDeviceAction = PendingDeviceAction("call", phoneNumber)
                        "তুমি কি $target-কে ফোন করতে চাও? নিশ্চিত করলে Phone app খুলবে। শেষবার Call চাপলে কল শুরু হবে।"
                    }
                }

                lower.contains("open notifications") || message.contains("নোটিফিকেশন খোলো") -> {
                    if (service?.openNotifications() == true) "Notification panel খুলেছি।"
                    else "Notification panel খোলা যায়নি। Accessibility চালু আছে কি দেখো।"
                }

                lower.contains("open quick settings") || message.contains("কুইক সেটিংস খোলো") -> {
                    if (service?.openQuickSettings() == true) "Quick Settings খুলেছি।"
                    else "Quick Settings খোলা যায়নি। Accessibility চালু আছে কি দেখো।"
                }

                alarmMatch != null -> {
                    var hour = alarmMatch.groupValues[1].toIntOrNull() ?: -1
                    val minute = alarmMatch.groupValues[2].toIntOrNull() ?: 0
                    val ampm = alarmMatch.groupValues[3].lowercase(Locale.ROOT)
                    if (ampm == "pm" && hour in 1..11) hour += 12
                    if (ampm == "am" && hour == 12) hour = 0
                    if (hour !in 0..23 || minute !in 0..59) {
                        "অ্যালার্মের সময় বুঝতে পারিনি। যেমন বলো: set alarm for 7:30 AM।"
                    } else {
                        pendingDeviceAction = PendingDeviceAction("alarm", "", hour, minute)
                        "তুমি কি %02d:%02d সময়ে অ্যালার্ম সেট করতে চাও? নিশ্চিত করলে Clock app খুলবে।".format(hour, minute)
                    }
                }


                lower == "go back" || lower == "back" || message == "পেছনে যাও" || message == "ব্যাক" -> {
                    if (service?.pressBack() == true) "ঠিক আছে। Back করা হয়েছে।" else "Back action করা যায়নি।"
                }

                lower == "go home" || lower == "home screen" || message == "হোমে যাও" || message == "হোম স্ক্রিনে যাও" -> {
                    if (service?.pressHome() == true) "ঠিক আছে। Home screen খুলেছি।" else "Home action করা যায়নি।"
                }

                lower.contains("open notifications") || message.contains("নোটিফিকেশন খোলো") -> {
                    if (service?.openNotifications() == true) "Notification panel খুলেছি।" else "Notification panel খোলা যায়নি।"
                }

                lower.contains("open quick settings") || message.contains("কুইক সেটিংস খোলো") -> {
                    if (service?.openQuickSettings() == true) "Quick Settings খুলেছি।" else "Quick Settings খোলা যায়নি।"
                }

                longPressMatch != null -> {
                    val x = longPressMatch.groupValues[1].toFloat()
                    val y = longPressMatch.groupValues[2].toFloat()
                    if (service?.longPressScreen(x, y) == true) "দীর্ঘক্ষণ চাপার gesture পাঠিয়েছি।" else "Long press করা যায়নি। Accessibility চালু আছে কি দেখো।"
                }

                typeTextMatch != null -> {
                    val value = typeTextMatch.groupValues[1].trim()
                    if (service?.setTextOnFocusedField(value) == true) "লেখাটি বর্তমান Text field-এ বসিয়েছি।" else "কোনো Text field Focus করা নেই। আগে যে ঘরে লিখতে চাও সেখানে Tap করো।"
                }

                appLaunchMatch != null -> {
                    val requestedApp = (appLaunchMatch.groupValues[1].takeIf { it.isNotBlank() }
                        ?: appLaunchMatch.groupValues[2]).trim()
                        .replace(Regex("""\s+app$""", RegexOption.IGNORE_CASE), "")
                        .trim().trimEnd('.', '!', '?')
                    val normalizedApp = requestedApp.lowercase(Locale.ROOT)
                    val knownPackage = when (normalizedApp) {
                        "youtube", "ইউটিউব", "यूट्यूब", "yt" -> "com.google.android.youtube"
                        "youtube music", "yt music" -> "com.google.android.apps.youtube.music"
                        "whatsapp", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ" -> "com.whatsapp"
                        "chrome", "google chrome" -> "com.android.chrome"
                        "maps", "google maps", "ম্যাপ" -> "com.google.android.apps.maps"
                        "settings", "সেটিংস" -> "com.android.settings"
                        "gmail", "জিমেইল" -> "com.google.android.gm"
                        "instagram", "ইনস্টাগ্রাম" -> "com.instagram.android"
                        "facebook", "ফেসবুক" -> "com.facebook.katana"
                        else -> null
                    }
                    try {
                        val packageManager = context.packageManager
                        val directLaunch = knownPackage?.let {
                            packageManager.getLaunchIntentForPackage(it)
                        }
                        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        val installedApps = if (directLaunch == null) {
                            packageManager.queryIntentActivities(launcherIntent, 0)
                        } else emptyList()
                        val aliases = when (normalizedApp) {
                            "youtube", "ইউটিউব", "यूट्यूब", "yt" -> listOf("youtube", "ইউটিউব")
                            "youtube music", "yt music" -> listOf("youtube music")
                            "whatsapp", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ" -> listOf("whatsapp", "হোয়াটসঅ্যাপ")
                            "chrome", "google chrome" -> listOf("chrome")
                            "settings", "সেটিংস" -> listOf("settings", "সেটিংস")
                            "camera", "ক্যামেরা" -> listOf("camera", "ক্যামেরা")
                            "maps", "google maps", "ম্যাপ" -> listOf("maps")
                            "gmail", "জিমেইল" -> listOf("gmail")
                            "instagram", "ইনস্টাগ্রাম" -> listOf("instagram")
                            "facebook", "ফেসবুক" -> listOf("facebook")
                            else -> listOf(requestedApp)
                        }
                        val match = installedApps.firstOrNull { info ->
                            val label = info.loadLabel(packageManager)?.toString()?.lowercase(Locale.ROOT).orEmpty()
                            info.activityInfo.packageName != context.packageName &&
                                aliases.any { alias -> label.contains(alias.lowercase(Locale.ROOT)) }
                        }
                        val launch = directLaunch ?: match?.let {
                            packageManager.getLaunchIntentForPackage(it.activityInfo.packageName)
                        }
                        if (launch == null) {
                            "তোমার ফোনে '$requestedApp' অ্যাপটি খুঁজে পাইনি। অ্যাপটি ইনস্টল আছে কি দেখো।"
                        } else {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(launch)
                            "'$requestedApp' খুলে দিয়েছি।"
                        }
                    } catch (e: Exception) {
                        "'$requestedApp' খুলতে পারিনি: ${e.message ?: "Android blocked it"}"
                    }
                }

                clickTextMatch != null && !clickTextMatch.groupValues[1].trim().matches(Regex("""\d{1,4}\s*[, ]\s*\d{1,4}""")) -> {
                    val target = clickTextMatch.groupValues[1].trim().trimEnd('.', '!', '?')
                    if (service?.clickText(target) == true) "স্ক্রিনে '$target' লেখা বোতাম বা আইটেমে Tap করেছি।" else "স্ক্রিনে '$target' নামে ক্লিকযোগ্য আইটেম পাইনি।"
                }

                tapMatch != null -> {
                    if (service == null) {
                        "স্ক্রিনে Tap করতে হলে আগে Settings থেকে Jasmin Accessibility Service চালু করো।"
                    } else {
                        val x = tapMatch.groupValues[1].toFloat()
                        val y = tapMatch.groupValues[2].toFloat()

                        if (service.tapScreen(x, y)) {
                            "ঠিক আছে। স্ক্রিনের ($x, $y) অবস্থানে Tap gesture পাঠানো হয়েছে।"
                        } else {
                            "Tap gesture পাঠানো যায়নি। Accessibility Service পরীক্ষা করো।"
                        }
                    }
                }

                lower.contains("scroll down") ||
                    lower.contains("নিচে স্ক্রল") ||
                    lower.contains("স্ক্রল নিচে") ||
                    lower.contains("নিচে নামাও") -> {
                    if (service == null) {
                        "স্ক্রল করতে হলে আগে Jasmin Accessibility Service চালু করো।"
                    } else if (service.scrollDown()) {
                        "ঠিক আছে। নিচের দিকে Scroll gesture পাঠানো হয়েছে।"
                    } else {
                        "Scroll gesture পাঠানো যায়নি। Accessibility Service পরীক্ষা করো।"
                    }
                }

                lower.contains("scroll up") ||
                    lower.contains("উপরে স্ক্রল") ||
                    lower.contains("স্ক্রল উপরে") ||
                    lower.contains("উপরে ওঠাও") -> {
                    if (service == null) {
                        "স্ক্রল করতে হলে আগে Jasmin Accessibility Service চালু করো।"
                    } else if (service.scrollUp()) {
                        "ঠিক আছে। উপরের দিকে Scroll gesture পাঠানো হয়েছে।"
                    } else {
                        "Scroll gesture পাঠানো যায়নি। Accessibility Service পরীক্ষা করো।"
                    }
                }

                isScreenQuestion(message) -> {
                    if (service == null) {
                        "তোমার স্ক্রিন পড়তে পারছি না। Settings থেকে Jasmin Accessibility Service চালু করো।"
                    } else {
                        val screenText = service.readScreen()

                        if (
                            screenText.isBlank() ||
                            screenText == "স্ক্রিনের কোনো তথ্য পাওয়া যায়নি।"
                        ) {
                            "স্ক্রিনের লেখা পাওয়া যায়নি। যে অ্যাপটি পড়তে চাও সেটি খুলে আবার চেষ্টা করো।"
                        } else {
                            chatRequest(
                                """
                                The user asked: $message

                                Text captured from the user's current screen:
                                $screenText

                                Answer the user's question using this screen text. If the text does not contain the answer, say so clearly. Do not invent screen content.
                                """.trimIndent(),
                                conversationHistory.dropLast(1),
                                savedMemory,
                                geminiApiKey
                            )
                        }
                    }
                }

                lower.contains("read my notifications") ||
                    lower.contains("read notifications") ||
                    lower.contains("what notifications") ||
                    message.contains("নোটিফিকেশন পড়ো") ||
                    message.contains("নোটিফিকেশন পড়ে শোনাও") -> {
                    if (!JasminNotificationListenerService.connected) {
                        "Notification access এখনো চালু নেই। Three dots থেকে Notification access চালু করো।"
                    } else {
                        val snapshot = JasminNotificationListenerService.snapshot()
                        if (snapshot.isBlank()) {
                            "এখনো কোনো সাম্প্রতিক Notification পাওয়া যায়নি।"
                        } else {
                            chatRequest(
                                "The user asked for their recent notifications. Summarize only these captured notification details. Do not invent or expose unrelated data:\\n$snapshot",
                                conversationHistory.dropLast(1),
                                savedMemory,
                                geminiApiKey
                            )
                        }
                    }
                }

                lower.contains("pause music") || lower.contains("pause song") -> {
                    if (JasminMediaActions.perform(context, "pause")) "Music paused." else "No active media session was available."
                }

                lower.contains("play music") || lower.contains("resume music") -> {
                    if (JasminNotificationListenerService.performMediaAction(context, "play")) "Music playback started." else "No active media session was available."
                }

                lower.contains("next song") || lower.contains("next track") -> {
                    if (JasminNotificationListenerService.performMediaAction(context, "next")) "Skipped to the next track." else "No active media session was available."
                }

                lower.contains("previous song") || lower.contains("previous track") -> {
                    if (JasminNotificationListenerService.performMediaAction(context, "previous")) "Went to the previous track." else "No active media session was available."
                }

                else -> {
                    if (voiceEnabled) {
                        status = "JASMIN IS THINKING"
                        jasminState = JasminState.THINKING
                        speaking = false
                    }
                    if (offlineOnlyMode) {
                        "Gemini Free Tier limit শেষ হয়েছে। এখন আমি ফোনের local command চালাতে পারি, কিন্তু নতুন AI প্রশ্নের উত্তর দিতে ইন্টারনেটের Gemini quota দরকার।"
                    } else {
                        chatRequest(message, conversationHistory.dropLast(1), savedMemory, geminiApiKey)
                    }
                }
            }

            conversationHistory.add(ChatLine(false, answer))
            while (conversationHistory.size > 20) conversationHistory.removeAt(0)

            Log.i("JASMIN_TIMING", "answer ready after ${SystemClock.elapsedRealtime() - requestStartedAt}ms")
            if (!fromVoice && !voiceOnlyMode) lines.add(ChatLine(false, answer))

            if (answer.startsWith("Connection error")) {
                status = "BACKEND CONNECTION ERROR"
                jasminState = JasminState.ERROR
            } else if (voiceEnabled) {
                status = "JASMIN IS SPEAKING"
                jasminState = JasminState.SPEAKING
                speaking = true

                val ttsStartedAt = SystemClock.elapsedRealtime()
                Log.i("JASMIN_TIMING", "TTS request started")

                // Continuous AudioRecord stays active during TTS; hardware AEC filters speaker echo.

                currentAssistantSpeech = answer
                lastAssistantSpeech = answer
                assistantSpeechFinishedAt = 0L
                // All spoken replies use Fish Audio Sarah MP3 playback. No Android TTS fallback.
                val error = if (offlineOnlyMode) {
                    speakAndroidTts(context, answer)
                } else {
                    speakRequest(context, answer, playbackController)
                }
                Log.i("JASMIN_TIMING", "TTS playback finished after ${SystemClock.elapsedRealtime() - ttsStartedAt}ms")

                speaking = false
                currentAssistantSpeech = ""
                assistantSpeechFinishedAt = SystemClock.elapsedRealtime()
                if (error == null || error == "__INTERRUPTED__") {
                    status = if (error == "__INTERRUPTED__") "VOICE INTERRUPTED" else "VOICE COMPLETED"
                    jasminState = if (listening) JasminState.LISTENING else JasminState.IDLE
                    voiceError = ""
                } else {
                    status = "VOICE ERROR"
                    jasminState = JasminState.ERROR
                    voiceError = error
                }
            } else {
                status = "RESPONSE RECEIVED"
                jasminState = JasminState.IDLE
            }

            busy = false

            // Half-duplex mode: keep the microphone muted through thinking and Sarah playback.
            // Re-open capture only after the assistant has completely finished its response.
            if (continuousVoiceMode && liveMicActive) {
                setLiveMicMuted(context, false)
            }

            val interruptedText = pendingBargeInText.trim()
            if (interruptedText.isNotEmpty()) {
                pendingBargeInText = ""
                bargeInDetected = false
                scope.launch {
                    // The user already spoke; send the captured utterance directly.
                    sendMessage(interruptedText, fromVoice = true)
                }
            }

            if (continuousVoiceMode && !liveMicActive && recognizer != null && !listening && pendingBargeInText.isEmpty()) {
                delay(700)
                if (continuousVoiceMode && !busy) {
                    val listenIntent = Intent(
                        RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                    ).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-IN")
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-IN")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Jasmin")
                    }

                    try {
                        recognizer.startListening(listenIntent)
                        listening = true
                        jasminState = JasminState.LISTENING
                        status = "LISTENING..."
                        speechRecognizerError = ""
                    } catch (e: Exception) {
                        listening = false
                        jasminState = JasminState.ERROR
                        speechRecognizerError = "Microphone error: ${e.message}"
                    }
                }
            }
        }
    }

    val latestSend = rememberUpdatedState<(String) -> Unit> { message ->
        sendMessage(message)
    }

    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != JasminLiveMicService.ACTION_EVENT) return
                when (intent.getStringExtra(JasminLiveMicService.EXTRA_TYPE)) {
                    JasminLiveMicService.EVENT_STATUS -> {
                        val message = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty()
                        val microphoneListening = message.equals("LISTENING...", true) ||
                            message.startsWith("HEARING YOUR VOICE")
                        val microphoneError = message.startsWith("MIC ERROR") ||
                            message.startsWith("VOICE ERROR")

                        if (message == "MICROPHONE MUTED") microphoneMuted = true
                        else if (microphoneListening) microphoneMuted = false

                        if (microphoneListening) {
                            // The mic service may restart recognition while Gemini is still
                            // generating or Sarah is speaking. Keep mic flags updated, but do
                            // not let its LISTENING callback overwrite the assistant state.
                            listening = true
                            liveMicActive = true
                            if (!busy) {
                                status = message
                                jasminState = JasminState.LISTENING
                            }
                        } else {
                            if (!busy || microphoneError) status = message

                            if (microphoneError) {
                                listening = false
                                speechRecognizerError = message
                                if (!busy) jasminState = JasminState.ERROR
                            } else if (message.startsWith("PROCESSING SPEECH") && !busy) {
                                jasminState = JasminState.THINKING
                            }
                        }
                    }
                    JasminLiveMicService.EVENT_SPEECH_STARTED -> {
                        // Raw microphone energy and partial transcripts are not reliable barge-in
                        // signals on loudspeaker: they can be Jasmin's own voice. Final ASR text is
                        // classified against the current/recent assistant speech before interruption.
                        Log.d("JASMIN_LIVE_ASR", "Speech activity detected; waiting for transcript echo check")
                    }
                    JasminLiveMicService.EVENT_PARTIAL -> {
                        val partial = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty().trim()
                        if (partial.isNotBlank()) partialSpeech = partial
                    }
                    JasminLiveMicService.EVENT_INPUT_TRANSCRIPT -> {
                        val chunk = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty()
                        if (chunk.isNotBlank()) {
                            liveInputTranscript += chunk
                            busy = true
                            if (!speaking) {
                                jasminState = JasminState.THINKING
                                status = "JASMIN IS THINKING"
                            }
                        }
                    }
                    JasminLiveMicService.EVENT_OUTPUT_TRANSCRIPT -> {
                        val chunk = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty()
                        if (chunk.isNotBlank()) {
                            liveOutputTranscript += chunk
                            currentAssistantSpeech = liveOutputTranscript
                            busy = true
                            status = "JASMIN IS SPEAKING"
                        }
                    }
                    JasminLiveMicService.EVENT_AUDIO_STARTED -> {
                        speaking = true
                        busy = true
                        jasminState = JasminState.SPEAKING
                        status = "JASMIN IS SPEAKING"
                    }
                    JasminLiveMicService.EVENT_INTERRUPTED -> {
                        if (liveOutputTranscript.isNotBlank()) {
                            val partialAnswer = liveOutputTranscript.trim()
                            lines.add(ChatLine(false, partialAnswer))
                            conversationHistory.add(ChatLine(false, partialAnswer))
                            while (conversationHistory.size > 20) conversationHistory.removeAt(0)
                            liveOutputTranscript = ""
                            currentAssistantSpeech = ""
                        }
                        speaking = false
                        status = "JASMIN INTERRUPTED — LISTENING"
                        jasminState = JasminState.LISTENING
                    }
                    JasminLiveMicService.EVENT_TURN_COMPLETE -> {
                        if (liveInputTranscript.isNotBlank()) {
                            val userText = liveInputTranscript.trim()
                            lines.add(ChatLine(true, userText))
                            conversationHistory.add(ChatLine(true, userText))
                            while (conversationHistory.size > 20) conversationHistory.removeAt(0)
                            liveInputTranscript = ""
                        }
                        if (liveOutputTranscript.isNotBlank()) {
                            val assistantText = liveOutputTranscript.trim()
                            lines.add(ChatLine(false, assistantText))
                            conversationHistory.add(ChatLine(false, assistantText))
                            while (conversationHistory.size > 20) conversationHistory.removeAt(0)
                            lastAssistantSpeech = assistantText
                            liveOutputTranscript = ""
                            currentAssistantSpeech = ""
                        }
                        busy = false
                        speaking = false
                        listening = true
                        microphoneMuted = false
                        jasminState = JasminState.LISTENING
                        status = "LISTENING..."
                        partialSpeech = ""
                    }
                    JasminLiveMicService.EVENT_QUOTA -> {
                        liveMicActive = true
                        offlineOnlyMode = true
                        listening = false
                        speaking = false
                        busy = false
                        currentAssistantSpeech = ""
                        lastAssistantSpeech = ""
                        assistantSpeechFinishedAt = 0L
                        jasminState = JasminState.THINKING
                        speechRecognizerError = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty()
                        status = "GEMINI LIMIT — LOCAL COMMANDS ONLY"
                    }
                    JasminLiveMicService.EVENT_FINAL -> {
                        val spoken = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty().trim()
                        if (spoken.isBlank()) return
                        // The user's utterance is complete. Mute capture before sending it to the AI,
                        // so the mic cannot pick up thinking/playback audio or restart on Sarah's voice.
                        setLiveMicMuted(context, true)
                        microphoneMuted = true
                        listening = false
                        Log.i("JASMIN_TIMING", "final transcript reached MainActivity: chars=" + spoken.length)
                        val normalized = spoken.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it.isWhitespace() }.replace(Regex("\\s+"), " ").trim()
                        val recentAssistantText = currentAssistantSpeech.ifBlank {
                            if (SystemClock.elapsedRealtime() - assistantSpeechFinishedAt <= 4500L) lastAssistantSpeech else ""
                        }
                        val assistant = recentAssistantText.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it.isWhitespace() }.replace(Regex("\\s+"), " ").trim()
                        val assistantWords = assistant.split(" ").filter { it.length >= 2 }.toSet()
                        val spokenWords = normalized.split(" ").filter { it.length >= 2 }.toSet()
                        val sharedWords = spokenWords.intersect(assistantWords).size
                        val wordOverlap = if (spokenWords.isEmpty()) 0f else sharedWords.toFloat() / spokenWords.size
                        val echo = assistant.isNotBlank() && normalized.isNotBlank() && (
                            assistant.contains(normalized) || normalized.contains(assistant) ||
                            (normalized.length >= 18 && assistant.contains(normalized.take(18))) ||
                            (assistant.length >= 24 && normalized.contains(assistant.take(24))) ||
                            (spokenWords.size >= 3 && wordOverlap >= 0.72f)
                        )
                        val stop = normalized == "stop" || normalized.startsWith("stop ") ||
                            normalized in setOf("বন্ধ", "থামো", "থাম", "কথা বলব না", "কথা বলবো না")
                        when {
                            echo -> Log.d("JASMIN_LIVE_ASR", "Ignored probable speaker echo")
                            stop -> {
                                continuousVoiceMode = false; voiceOnlyMode = false
                                stopLiveMicService(context); liveMicActive = false
                                listening = false; speaking = false; jasminState = JasminState.IDLE
                                status = "VOICE MODE STOPPED"
                            }
                            bargeInDetected && busy -> pendingBargeInText = spoken
                            speaking && busy -> {
                                bargeInDetected = true; pendingBargeInText = spoken
                                playbackController.stop(); status = "JASMIN STOPPED — LISTENING TO YOU"
                            }
                            !busy -> { bargeInDetected = false; latestSend.value(spoken) }
                        }
                    }
                    JasminLiveMicService.EVENT_ERROR -> {
                        val message = intent.getStringExtra(JasminLiveMicService.EXTRA_TEXT).orEmpty()
                        liveMicActive = false; listening = false; jasminState = JasminState.ERROR
                        speechRecognizerError = message; status = "LIVE MICROPHONE ERROR"
                    }
                    JasminLiveMicService.EVENT_STOPPED -> { liveMicActive = false; listening = false }
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, android.content.IntentFilter(JasminLiveMicService.ACTION_EVENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { try { context.unregisterReceiver(receiver) } catch (_: Exception) {} }
    }

    fun startBengaliLiveListening() {
        if (geminiApiKey.isBlank()) {
            selectedTab = "Profile"
            speechRecognizerError = "Google Gemini API Key প্রয়োজন। Profile-এ গিয়ে Key বসিয়ে Save করো।"
            status = "GOOGLE API KEY REQUIRED"
            return
        }
        if (liveMicActive) return
        voiceOnlyMode = false
        continuousVoiceMode = true
        offlineOnlyMode = false
        selectedTab = "Home"
        status = "CONNECTING..."
        jasminState = JasminState.THINKING
        speechRecognizerError = ""
        try { recognizer?.cancel() } catch (_: Exception) {}
        listening = false
        microphoneMuted = false
        if (wakeListening) stopWakeService()
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, JasminLiveMicService::class.java).apply {
                    action = JasminLiveMicService.ACTION_START
                    putExtra(JasminLiveMicService.EXTRA_API_KEY, geminiApiKey)
                    putExtra(JasminLiveMicService.EXTRA_MEMORY, savedMemory)
                    val historyJson = org.json.JSONArray()
                    conversationHistory.takeLast(12).forEach { item ->
                        historyJson.put(
                            org.json.JSONObject()
                                .put("role", if (item.fromUser) "user" else "model")
                                .put("text", item.text)
                        )
                    }
                    putExtra(JasminLiveMicService.EXTRA_HISTORY, historyJson.toString())
                }
            )
            liveMicActive = true
        } catch (e: Exception) {
            liveMicActive = false
            listening = false
            jasminState = JasminState.ERROR
            speechRecognizerError = "VOICE START FAILED: ${e.message ?: e.javaClass.simpleName}"
            status = "VOICE ENGINE ERROR"
            Log.e("JASMIN_LIVE_ASR", "Could not start microphone foreground service", e)
        }
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { results ->
            val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (audioGranted) {
                startBengaliLiveListening()
            } else {
                listening = false
                jasminState = JasminState.ERROR
                speechRecognizerError = "Microphone permission is required to talk to Jasmin."
            }
        }

    fun restartContinuousListening() {
        if (!continuousVoiceMode || liveMicActive || (busy && !speaking) || recognizer == null) return

        scope.launch {
            delay(700)
            if (continuousVoiceMode && !liveMicActive && (!busy || speaking) && !listening) {
                val intent = Intent(
                    RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                ).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-IN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Jasmin")
                }

                try {
                    recognizer?.cancel()
                    delay(250)
                    if (continuousVoiceMode && !liveMicActive && (!busy || speaking) && !listening) {
                        recognizer?.startListening(intent)
                        listening = true
                        jasminState = JasminState.LISTENING
                        status = "LISTENING..."
                        speechRecognizerError = ""
                    }
                } catch (e: Exception) {
                    listening = false
                    jasminState = JasminState.ERROR
                    speechRecognizerError = "Microphone error: ${e.message}"
                }
            }
        }
    }

    val speechEndAtMs = remember { longArrayOf(0L) }


    DisposableEffect(recognizer) {
        if (recognizer != null) {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (liveMicActive) return
                    listening = true
                    status = "LISTENING..."
                }

                override fun onBeginningOfSpeech() {
                    if (liveMicActive) return
                    // Speech onset alone is not enough: Android may hear Jasmin through the speaker.
                    status = if (speaking && busy) "LISTENING FOR YOUR VOICE" else "HEARING YOUR VOICE"
                }

                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (liveMicActive) return
                    speechEndAtMs[0] = SystemClock.elapsedRealtime()
                    listening = false
                    status = "PROCESSING YOUR VOICE"
                }

                override fun onError(error: Int) {
                    if (liveMicActive) return
                    listening = false
                    Log.w("JASMIN_VOICE", "SpeechRecognizer error code=$error")

                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            // These are recoverable interruptions, not fatal microphone errors.
                            speechRecognizerError = ""
                            if (continuousVoiceMode) {
                                status = "LISTENING..."
                                jasminState = JasminState.LISTENING
                                restartContinuousListening()
                            } else {
                                status = "READY TO ASSIST"
                                jasminState = JasminState.IDLE
                            }
                        }

                        SpeechRecognizer.ERROR_CLIENT -> {
                            // cancel()/stopListening() can produce this callback intentionally.
                            // Do not restart here; the caller owns the next listening session.
                            speechRecognizerError = ""
                            if (continuousVoiceMode && !busy) {
                                status = "LISTENING..."
                                jasminState = JasminState.LISTENING
                            } else {
                                status = "READY TO ASSIST"
                                jasminState = JasminState.IDLE
                            }
                        }

                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            speechRecognizerError = "Microphone permission is missing."
                            status = "MICROPHONE PERMISSION REQUIRED"
                            jasminState = JasminState.ERROR
                        }

                        else -> {
                            speechRecognizerError = when (error) {
                                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                                SpeechRecognizer.ERROR_NETWORK -> "Network error. Check your internet."
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout. Retrying..."
                                else -> "Speech recognition failed (code $error). Retrying..."
                            }
                            status = "RECONNECTING MICROPHONE..."
                            jasminState = JasminState.LISTENING
                            if (continuousVoiceMode) restartContinuousListening()
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (liveMicActive) return
                    val recognitionDelay = if (speechEndAtMs[0] > 0L) SystemClock.elapsedRealtime() - speechEndAtMs[0] else -1L
                    Log.i("JASMIN_TIMING", "speech recognition result delay ${recognitionDelay}ms")
                    listening = false
                    partialSpeech = ""

                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()

                    if (!spoken.isNullOrBlank()) {
                        val normalizedSpoken = spoken.lowercase(Locale.ROOT)
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .replace(Regex("\\s+"), " ").trim()
                        val normalizedAssistant = currentAssistantSpeech.lowercase(Locale.ROOT)
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .replace(Regex("\\s+"), " ").trim()
                        val matchesJasminEcho = speaking && busy &&
                            normalizedSpoken.isNotBlank() &&
                            normalizedAssistant.contains(normalizedSpoken)

                        if (speaking && busy && !bargeInDetected && !matchesJasminEcho) {
                            bargeInDetected = true
                            playbackController.stop()
                            status = "JASMIN STOPPED — LISTENING TO YOU"
                        }

                        val stopCommand = spoken
                            .lowercase()
                            .trim()
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .replace(Regex("\\s+"), " ")

                        val shouldStopVoice =
                            stopCommand == "stop" ||
                            stopCommand.startsWith("stop ") ||
                            stopCommand in setOf(
                                "বন্ধ",
                                "থামো",
                                "থাম",
                                "কথা বলব না",
                                "কথা বলবো না",
                                "কথা বলবোনা",
                                "আর কথা বলব না",
                                "আর কথা বলবো না"
                            )

                        if (shouldStopVoice) {
                            continuousVoiceMode = false
                            voiceOnlyMode = false
                            try {
                                recognizer?.cancel()
                            } catch (_: Exception) {
                            }
                            listening = false
                            partialSpeech = ""
                            jasminState = JasminState.IDLE
                            status = "VOICE MODE STOPPED"
                            speechRecognizerError = ""
                        } else if (bargeInDetected) {
                            if (busy) {
                                pendingBargeInText = spoken
                            } else {
                                bargeInDetected = false
                                latestSend.value(spoken)
                            }
                        } else if (speaking && busy) {
                            // Ignore the assistant's own voice and reopen recognition.
                            partialSpeech = ""
                            restartContinuousListening()
                        } else {
                            jasminState = JasminState.THINKING
                            status = "VOICE RECEIVED"
                            latestSend.value(spoken)
                        }
                    } else {
                        jasminState = JasminState.IDLE
                        status = "READY TO ASSIST"
                        restartContinuousListening()
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (liveMicActive) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    partialSpeech = partial

                    if (speaking && busy && !bargeInDetected && partial.length >= 2) {
                        val heard = partial.lowercase(Locale.ROOT)
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .replace(Regex("\\s+"), " ").trim()
                        val assistantText = currentAssistantSpeech.lowercase(Locale.ROOT)
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .replace(Regex("\\s+"), " ").trim()
                        if (heard.isNotBlank() && !assistantText.contains(heard)) {
                            bargeInDetected = true
                            playbackController.stop()
                            status = "JASMIN STOPPED — LISTENING TO YOU"
                            Log.i("JASMIN_VOICE", "Barge-in confirmed from non-echo partial speech")
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        onDispose {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    fun startListening() {
        if (geminiApiKey.isBlank()) {
            selectedTab = "Profile"
            speechRecognizerError = "Google Gemini API Key প্রয়োজন। Profile-এ গিয়ে Key বসিয়ে Save করো।"
            status = "GOOGLE API KEY REQUIRED"
            return
        }
        if (busy || listening || liveMicActive) return
        // Mic tap starts listening in-place; never navigate to VoiceOnlyScreen.
        voiceOnlyMode = false
        selectedTab = "Home"
        continuousVoiceMode = true
        listening = false
        jasminState = JasminState.THINKING
        status = "CONNECTING..."
        speechRecognizerError = ""
        val requested = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requested.add(Manifest.permission.POST_NOTIFICATIONS)
        permissionLauncher.launch(requested.toTypedArray())
    }

    LaunchedEffect(startVoiceRequest) {
        if (startVoiceRequest) {
            selectedTab = "Home"
            voiceOnlyMode = false
            status = "WAKE WORD DETECTED"

            try {
                val stopIntent = Intent(
                    context,
                    JasminWakeService::class.java
                ).apply {
                    action = JasminWakeService.ACTION_STOP
                }
                context.startService(stopIntent)
            } catch (_: Exception) {
            }

            wakeListening = false
            delay(1000)
            startListening()
            onVoiceRequestHandled()
        }
    }

    val accessibilityAllowed = remember(permissionRefresh) {
        try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true) &&
                enabled.contains("JasminAccessibilityService", ignoreCase = true)
        } catch (_: Exception) { false }
    }

    val notificationAccessAllowed = remember(permissionRefresh) {
        try {
            Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty().contains(context.packageName, ignoreCase = true)
        } catch (_: Exception) { false }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Cyan,
            background = Dark,
            surface = Panel
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF071B36),
                            Color(0xFF030C1A),
                            Color(0xFF01050D)
                        )
                    )
                )
                .statusBarsPadding()
        ) {
            if (voiceOnlyMode || (selectedTab != "Home" && selectedTab != "Profile" && selectedTab != "Camera")) {
                Header(
                    onProfile = { selectedTab = "Home" },
                    onSettings = { selectedTab = "Permissions" }
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (voiceOnlyMode) {
                    VoiceOnlyScreen(
                        state = jasminState,
                        status = status,
                        error = speechRecognizerError,
                        listening = listening,
                        onStart = { startListening() },
                        onStop = {
                            continuousVoiceMode = false
                            voiceOnlyMode = false
                            stopLiveMicService(context)
                            liveMicActive = false
                            try { recognizer?.cancel() } catch (_: Exception) {}
                            listening = false
                            speaking = false
                            jasminState = JasminState.IDLE
                            status = "READY TO ASSIST"
                        }
                    )
                } else when (selectedTab) {
                    "Home" -> HomeScreen(
                        status = status,
                        state = jasminState,
                        wakeListening = wakeListening,
                        microphoneMuted = microphoneMuted,
                        callAssistantEnabled = callAssistantEnabled,
                        accessibilityAllowed = accessibilityAllowed,
                        notificationAccessAllowed = notificationAccessAllowed,
                        onMic = { startListening() },
                        onStopVoice = {
                            continuousVoiceMode = false
                            voiceOnlyMode = false
                            stopLiveMicService(context)
                            liveMicActive = false
                            try { recognizer?.cancel() } catch (_: Exception) {}
                            playbackController.stop()
                            listening = false
                            speaking = false
                            microphoneMuted = false
                            jasminState = JasminState.IDLE
                            status = "READY TO ASSIST"
                        },
                        onMuteToggle = {
                            microphoneMuted = !microphoneMuted
                            setLiveMicMuted(context, microphoneMuted)
                            status = if (microphoneMuted) "Muted" else "Listening..."
                        },
                        onWakeToggle = { toggleWakeListening() },
                        onCallAssistantToggle = {
                            callAssistantEnabled = !callAssistantEnabled
                            context.getSharedPreferences("jasmin_controls", Context.MODE_PRIVATE)
                                .edit().putBoolean("call_assistant_enabled", callAssistantEnabled).apply()
                        },
                        onAccessibilitySettings = {
                            try { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                            catch (_: Exception) { status = "ACCESSIBILITY SETTINGS UNAVAILABLE" }
                        },
                        onNotificationAccessSettings = {
                            try { context.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
                            catch (_: Exception) { status = "NOTIFICATION SETTINGS UNAVAILABLE" }
                        },
                        onProfile = { selectedTab = "Profile" },
                        onCamera = { selectedTab = "Camera" },
                        onMenuAction = { action ->
                            when (action) {
                                "Chat" -> selectedTab = "Chat"
                                "Explore" -> selectedTab = "Explore"
                                "Permissions" -> selectedTab = "Permissions"
                            }
                        }
                    )

                    "Camera" -> JasminCameraScreen(
                        onClose = { selectedTab = "Home" },
                        onAnalyze = { imageBytes ->
                            val question = "এই ছবিতে কী দেখা যাচ্ছে?"
                            selectedTab = "Chat"
                            lines.add(ChatLine(true, question))
                            conversationHistory.add(ChatLine(true, question))
                            while (conversationHistory.size > 20) conversationHistory.removeAt(0)
                            busy = true
                            status = "JASMIN IS THINKING"
                            jasminState = JasminState.THINKING
                            scope.launch {
                                val answer = visionRequest(imageBytes, question, geminiApiKey)
                                conversationHistory.add(ChatLine(false, answer))
                                while (conversationHistory.size > 20) conversationHistory.removeAt(0)
                                lines.add(ChatLine(false, answer))
                                busy = false
                                if (answer.startsWith("Connection error")) {
                                    status = "VISION ERROR"
                                    jasminState = JasminState.ERROR
                                } else if (voiceEnabled) {
                                    status = "JASMIN IS SPEAKING"
                                    jasminState = JasminState.SPEAKING
                                    speaking = true
                                    currentAssistantSpeech = answer
                                    lastAssistantSpeech = answer
                                    assistantSpeechFinishedAt = 0L
                                    val speechError = speakRequest(context, answer, playbackController)
                                    speaking = false
                                    currentAssistantSpeech = ""
                                    assistantSpeechFinishedAt = SystemClock.elapsedRealtime()
                                    if (speechError == null || speechError == "__INTERRUPTED__") {
                                        status = if (speechError == "__INTERRUPTED__") "VOICE INTERRUPTED" else "VOICE COMPLETED"
                                        jasminState = JasminState.IDLE
                                    } else {
                                        status = "VOICE ERROR"
                                        jasminState = JasminState.ERROR
                                        voiceError = speechError
                                    }
                                } else {
                                    status = "RESPONSE RECEIVED"
                                    jasminState = JasminState.IDLE
                                }
                            }
                        }
                    )

                    "Chat" -> ChatScreen(
                        lines = lines,
                        input = input,
                        onInputChange = { input = it },
                        busy = busy,
                        listening = listening,
                        speaking = speaking,
                        partialSpeech = partialSpeech,
                        error = speechRecognizerError,
                        onSend = { sendMessage(input) },
                        onMic = { startListening() },
                        onStopMic = {
                            continuousVoiceMode = false
                            stopLiveMicService(context)
                            liveMicActive = false
                            recognizer?.stopListening()
                            listening = false
                            status = "READY TO ASSIST"
                            jasminState = JasminState.IDLE
                        },
                        onNewChat = {
                            lines.clear()
                            lines.add(
                                ChatLine(
                                    false,
                                    "Hello! I'm Jasmin. How can I help you today?"
                                )
                            )
                            input = ""
                            status = "NEW CONVERSATION"
                            jasminState = JasminState.IDLE
                        },
                        onStopSpeaking = {
                            speaking = false
                            status = "VOICE STOPPED"
                            jasminState = JasminState.IDLE
                        }
                    )

                    "Explore" -> ExploreScreen(
                        onChoose = {
                            input = it
                            selectedTab = "Chat"
                        }
                    )

                    "Profile" -> ProfileScreen(
                        voiceEnabled = voiceEnabled,
                        onVoiceToggle = { voiceEnabled = !voiceEnabled },
                        status = status,
                        onMemorySaved = { savedMemory = it },
                        onApiKeySaved = { key ->
                            geminiApiKey = key
                            if (key.isBlank()) {
                                continuousVoiceMode = false
                                voiceOnlyMode = false
                                stopLiveMicService(context)
                                liveMicActive = false
                                playbackController.stop()
                                speaking = false
                                listening = false
                                status = "GOOGLE API KEY REMOVED"
                            } else {
                                speechRecognizerError = ""
                                status = "GOOGLE API KEY VERIFIED"
                            }
                        },
                        onClose = { selectedTab = "Home" }
                    )

                    "Permissions" -> PermissionDashboard()
                }
            }


            if (!voiceOnlyMode && selectedTab != "Home" && selectedTab != "Profile" && selectedTab != "Camera") {
                BottomNavigation(
                    selected = selectedTab,
                    onSelect = { selectedTab = it }
                )
            }

            val deviceAction = pendingDeviceAction
            if (deviceAction != null) {
                AlertDialog(
                    onDismissRequest = { pendingDeviceAction = null },
                    title = { Text(if (deviceAction.kind == "call") "Confirm phone call" else "Confirm alarm") },
                    text = {
                        Text(
                            if (deviceAction.kind == "call")
                                "Open the Phone app for ${deviceAction.target}? Review the number before pressing Call."
                            else
                                "Set an alarm for %02d:%02d in your Clock app?".format(deviceAction.hour, deviceAction.minute)
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            try {
                                val actionIntent = if (deviceAction.kind == "call") {
                                    Intent(Intent.ACTION_DIAL, Uri.parse("tel:${deviceAction.target}"))
                                } else {
                                    Intent(AlarmClock.ACTION_SET_ALARM).apply {
                                        putExtra(AlarmClock.EXTRA_HOUR, deviceAction.hour)
                                        putExtra(AlarmClock.EXTRA_MINUTES, deviceAction.minute)
                                        putExtra(AlarmClock.EXTRA_MESSAGE, "Jasmin reminder")
                                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                                    }
                                }
                                context.startActivity(actionIntent)
                                status = if (deviceAction.kind == "call") "PHONE APP OPENED" else "CLOCK APP OPENED"
                            } catch (e: Exception) {
                                status = "ACTION FAILED: ${e.message ?: "unknown error"}"
                            }
                            pendingDeviceAction = null
                        }) { Text("Continue") }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDeviceAction = null }) { Text("Cancel") }
                    }
                )
            }
        }
    }
}

@Composable
private fun Header(
    onProfile: () -> Unit,
    onSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 22.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(Color(0xFF111820))
                .border(1.dp, Color(0xFF5B6670), CircleShape)
                .clickable(onClick = onProfile),
            contentAlignment = Alignment.Center
        ) {
            Text("⌂", color = Color(0xFFE5E9ED), fontSize = 22.sp)
        }

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF171C22))
                .border(1.dp, Color(0xFF303941), RoundedCornerShape(22.dp))
                .padding(horizontal = 22.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "JASMIN",
                color = Color(0xFFE7EBEF),
                fontSize = 11.sp,
                letterSpacing = 2.2.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(Color(0xFF111820))
                .border(1.dp, Color(0xFF5B6670), CircleShape)
                .clickable(onClick = onSettings),
            contentAlignment = Alignment.Center
        ) {
            Text("⚙", color = Color(0xFFE5E9ED), fontSize = 20.sp)
        }
    }
}

@Composable
private fun HudIcon(symbol: String) {
    Box(
        modifier = Modifier
            .size(37.dp)
            .clip(CircleShape)
            .background(Color(0xFF0A2038))
            .border(1.dp, Color(0xFF205078), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, color = Cyan, fontSize = 16.sp)
    }
}

@Composable
private fun VoiceOnlyScreen(
    state: JasminState,
    status: String,
    error: String,
    listening: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF071B36), Color(0xFF030C1A), Color(0xFF01050D))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            AiCore(state = state, coreSize = 270.dp)
            Spacer(Modifier.height(24.dp))
            Text(
                status,
                color = if (state == JasminState.ERROR) Color(0xFFFF7777) else Cyan,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
            if (error.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    error,
                    color = Color(0xFFFF9999),
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
            }
            Spacer(Modifier.height(24.dp))
            if (!listening || state == JasminState.ERROR) {
                Button(
                    onClick = onStart,
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF087EBA))
                ) {
                    Text("🎙  START / RETRY MICROPHONE", color = Color.White)
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onStop,
                modifier = Modifier.size(62.dp),
                shape = CircleShape,
                contentPadding = PaddingValues(0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF9D3345)
                )
            ) {
                Text("■", color = Color.White, fontSize = 23.sp)
            }
        }
    }
}

@Composable
private fun HomeScreen(
    status: String,
    state: JasminState,
    wakeListening: Boolean,
    microphoneMuted: Boolean,
    callAssistantEnabled: Boolean,
    accessibilityAllowed: Boolean,
    notificationAccessAllowed: Boolean,
    onMic: () -> Unit,
    onStopVoice: () -> Unit,
    onMuteToggle: () -> Unit,
    onWakeToggle: () -> Unit,
    onCallAssistantToggle: () -> Unit,
    onAccessibilitySettings: () -> Unit,
    onNotificationAccessSettings: () -> Unit,
    onProfile: () -> Unit,
    onCamera: () -> Unit,
    onMenuAction: (String) -> Unit
) {
    val context = LocalContext.current
    var menuExpanded by remember { mutableStateOf(false) }
    var showColourPicker by remember { mutableStateOf(false) }
    var selectedTheme by remember(context) {
        mutableStateOf(
            context.getSharedPreferences("jasmin_controls", Context.MODE_PRIVATE)
                .getString("home_theme", "Graphite") ?: "Graphite"
        )
    }
    val active = state == JasminState.LISTENING ||
        state == JasminState.SPEAKING ||
        state == JasminState.THINKING

    val themeColors = when (selectedTheme) {
        "Ocean" -> listOf(Color(0xFF24313D), Color(0xFF111E2B), Color(0xFF050A10))
        "Violet" -> listOf(Color(0xFF302B3B), Color(0xFF17131F), Color(0xFF050407))
        "Rose" -> listOf(Color(0xFF382C30), Color(0xFF1C1418), Color(0xFF060405))
        "Emerald" -> listOf(Color(0xFF25352F), Color(0xFF111C18), Color(0xFF030806))
        "Amber" -> listOf(Color(0xFF373129), Color(0xFF1C1811), Color(0xFF070503))
        else -> listOf(Color(0xFF30343B), Color(0xFF1B1F25), Color(0xFF0B0E12), Color(0xFF030405))
    }

    Box(
        Modifier.fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = themeColors,
                    center = androidx.compose.ui.geometry.Offset(520f, 760f),
                    radius = 1500f
                )
            )
            .navigationBarsPadding()
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(26.dp))

            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(42.dp).clip(CircleShape)
                            .background(Brush.radialGradient(listOf(Color(0xFF545A62), Color(0xFF171A1F))))
                            .border(1.dp, Color(0xFF77808A), CircleShape)
                            .clickable(onClick = onProfile),
                        contentAlignment = Alignment.Center
                    ) {
                        RoxPersonGlyph()
                    }

                    Box {
                        Box(
                            Modifier.size(42.dp).clip(CircleShape)
                                .background(Brush.radialGradient(listOf(Color(0xFF545A62), Color(0xFF171A1F))))
                                .border(1.dp, Color(0xFF77808A), CircleShape)
                                .clickable { menuExpanded = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("⋮", color = Color(0xFFE8EDF2), fontSize = 25.sp)
                        }

                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            modifier = Modifier
                                .width(286.dp)
                                .background(Color(0xED292C31), RoundedCornerShape(19.dp))
                                .border(1.dp, Color(0xFF555B63), RoundedCornerShape(19.dp))
                        ) {
                            Row(
                                Modifier.fillMaxWidth().clickable { showColourPicker = true }
                                    .padding(horizontal = 16.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("◉", color = Color(0xFFE0E5EA), fontSize = 19.sp)
                                Spacer(Modifier.width(12.dp))
                                Text("Colour", color = Color(0xFFE7EBF0), fontSize = 14.sp, modifier = Modifier.weight(1f))
                                Box(Modifier.size(15.dp).clip(CircleShape).background(themeColors.first()).border(1.dp, Color.White, CircleShape))
                                Spacer(Modifier.width(10.dp))
                                Text("›", color = Color(0xFFB8C0C9), fontSize = 22.sp)
                            }
                            HorizontalDivider(color = Color(0xFF50565E).copy(alpha = 0.6f))

                            RoxSettingToggle(
                                title = "Screen reading",
                                subtitle = "Jasmin can see what's on your screen",
                                checked = accessibilityAllowed,
                                onCheckedChange = { onAccessibilitySettings() }
                            )
                            RoxSettingToggle(
                                title = "Screen control",
                                subtitle = "Jasmin can tap, type and scroll for you",
                                checked = accessibilityAllowed,
                                onCheckedChange = { onAccessibilitySettings() }
                            )
                            RoxSettingToggle(
                                title = "Hey Jasmin",
                                subtitle = "Say 'Hey Jasmin' to open Jasmin from anywhere",
                                checked = wakeListening,
                                onCheckedChange = { onWakeToggle() }
                            )
                            RoxSettingToggle(
                                title = "Call assistant",
                                subtitle = "Allow Jasmin's call commands",
                                checked = callAssistantEnabled,
                                onCheckedChange = { onCallAssistantToggle() }
                            )
                            RoxSettingToggle(
                                title = "Notification access",
                                subtitle = "Read notifications and control media when asked",
                                checked = notificationAccessAllowed,
                                onCheckedChange = { onNotificationAccessSettings() }
                            )
                            Text(
                                "Payment apps such as Google Pay and PhonePe may block screen automation. Turn screen reading and screen control off before making payments.",
                                color = Color(0xFF9EA5AD),
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                            )
                        }
                    }
                }

                Box(
                    Modifier.clip(RoundedCornerShape(24.dp))
                        .background(Brush.verticalGradient(listOf(Color(0xFF3B4149), Color(0xFF171B20))))
                        .border(1.dp, Color(0xFF68717B), RoundedCornerShape(24.dp))
                        .padding(horizontal = 24.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("JASMIN", color = Color(0xFFE8EDF2), fontSize = 13.sp, letterSpacing = 2.2.sp)
                }
            }

            Box(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                AiCore(state = state, coreSize = if (active) 220.dp else 260.dp)
            }

            if (active) {
                Column(
                    Modifier.fillMaxWidth().height(154.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        when (state) {
                            JasminState.LISTENING -> if (microphoneMuted) "Muted" else "Listening..."
                            JasminState.SPEAKING -> "Jasmin is speaking..."
                            JasminState.THINKING -> if (status.contains("CONNECT", ignoreCase = true)) "Connecting..." else "Thinking..."
                            else -> status
                        },
                        color = Color(0xFFF0F2F5),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .background(Color(0xE620252B), RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                    Box(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        RoxSoundTrace(active = true)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RoxRoundControl(
                            icon = if (microphoneMuted) "mic_off" else "mic",
                            label = "",
                            onClick = onMuteToggle,
                            active = microphoneMuted
                        )
                        Spacer(Modifier.width(12.dp))
                        RoxActiveVoiceButton(
                            muted = microphoneMuted,
                            onClick = onStopVoice
                        )
                        Spacer(Modifier.width(14.dp))
                        RoxRoundControl("camera", "", onCamera)
                    }
                }
            } else {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().height(32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Box(Modifier.weight(1f).height(1.dp).background(Color(0xFF8A939D).copy(alpha = 0.5f)))
                    Text(
                        if (state == JasminState.ERROR) "Tap the mic to retry" else "Tap the mic to start",
                        color = Color(0xFFE0E4E9),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    Box(Modifier.weight(1f).height(1.dp).background(Color(0xFF8A939D).copy(alpha = 0.5f)))
                }
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier.size(72.dp).clip(CircleShape)
                        .background(Brush.radialGradient(listOf(Color(0xFF454B53), Color(0xFF171B20))))
                        .border(1.dp, Color(0xFF6D7680), CircleShape)
                        .clickable(onClick = onMic),
                    contentAlignment = Alignment.Center
                ) {
                    RoxMicGlyph(muted = true)
                }
                Spacer(Modifier.height(52.dp))
            }
        }

        if (showColourPicker) {
            AlertDialog(
                onDismissRequest = { showColourPicker = false },
                title = { Text("Colour") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        listOf("Graphite", "Ocean", "Violet", "Rose", "Emerald", "Amber").forEach { name ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        selectedTheme = name
                                        context.getSharedPreferences("jasmin_controls", Context.MODE_PRIVATE)
                                            .edit().putString("home_theme", name).apply()
                                        showColourPicker = false
                                    }.padding(9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier.size(22.dp).clip(CircleShape).background(
                                        when (name) {
                                            "Ocean" -> Color(0xFF39566F)
                                            "Violet" -> Color(0xFF665071)
                                            "Rose" -> Color(0xFF885C68)
                                            "Emerald" -> Color(0xFF4C7560)
                                            "Amber" -> Color(0xFF9B7950)
                                            else -> Color(0xFF68717B)
                                        }
                                    )
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(name)
                                Spacer(Modifier.weight(1f))
                                if (selectedTheme == name) Text("✓", color = Color(0xFF76D9B8))
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showColourPicker = false }) { Text("Close") }
                }
            )
        }
    }
}

@Composable
private fun RoxSettingToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onCheckedChange)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color(0xFFF0F2F5), fontSize = 14.sp)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = Color(0xFF9EA5AD), fontSize = 10.sp, lineHeight = 13.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = { onCheckedChange() }
        )
    }
}

@Composable
private fun RoxPersonGlyph() {
    Canvas(Modifier.size(23.dp)) {
        val color = Color(0xFFE8EDF2)
        val stroke = 1.8.dp.toPx()
        drawCircle(
            color = color,
            radius = size.minDimension * 0.13f,
            center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height * 0.27f),
            style = Stroke(width = stroke)
        )
        val shoulders = Path().apply {
            moveTo(size.width * 0.20f, size.height * 0.88f)
            cubicTo(
                size.width * 0.20f, size.height * 0.68f,
                size.width * 0.34f, size.height * 0.58f,
                size.width * 0.50f, size.height * 0.58f
            )
            cubicTo(
                size.width * 0.66f, size.height * 0.58f,
                size.width * 0.80f, size.height * 0.68f,
                size.width * 0.80f, size.height * 0.88f
            )
        }
        drawPath(
            shoulders,
            color,
            style = Stroke(
                width = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round
            )
        )
    }
}

@Composable
private fun RoxMicGlyph(muted: Boolean) {
    Canvas(Modifier.size(30.dp)) {
        val stroke = 2.dp.toPx()
        val micW = size.width * 0.27f
        val micH = size.height * 0.48f
        val left = (size.width - micW) / 2f
        val top = size.height * 0.08f
        drawRoundRect(
            Color(0xFFDDE3E9),
            topLeft = androidx.compose.ui.geometry.Offset(left, top),
            size = androidx.compose.ui.geometry.Size(micW, micH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(micW / 2f),
            style = Stroke(stroke)
        )
        drawArc(
            Color(0xFFDDE3E9),
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = androidx.compose.ui.geometry.Offset(size.width * 0.25f, size.height * 0.28f),
            size = androidx.compose.ui.geometry.Size(size.width * 0.5f, size.height * 0.52f),
            style = Stroke(stroke)
        )
        drawLine(
            Color(0xFFDDE3E9),
            androidx.compose.ui.geometry.Offset(size.width / 2f, size.height * 0.80f),
            androidx.compose.ui.geometry.Offset(size.width / 2f, size.height * 0.93f),
            stroke
        )
        drawLine(
            Color(0xFFDDE3E9),
            androidx.compose.ui.geometry.Offset(size.width * 0.32f, size.height * 0.94f),
            androidx.compose.ui.geometry.Offset(size.width * 0.68f, size.height * 0.94f),
            stroke
        )
        if (muted) {
            drawLine(
                Color(0xFFDDE3E9),
                androidx.compose.ui.geometry.Offset(size.width * 0.12f, size.height * 0.10f),
                androidx.compose.ui.geometry.Offset(size.width * 0.88f, size.height * 0.90f),
                stroke * 1.15f
            )
        }
    }
}

@Composable
private fun RoxCameraGlyph() {
    Canvas(Modifier.size(28.dp)) {
        val color = Color(0xFFE1E6EB)
        val stroke = 2.dp.toPx()
        val body = androidx.compose.ui.geometry.Rect(
            size.width * 0.12f,
            size.height * 0.29f,
            size.width * 0.88f,
            size.height * 0.82f
        )
        drawRoundRect(
            color = color,
            topLeft = androidx.compose.ui.geometry.Offset(body.left, body.top),
            size = androidx.compose.ui.geometry.Size(body.width, body.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()),
            style = Stroke(stroke)
        )
        val lensCenter = androidx.compose.ui.geometry.Offset(size.width * 0.5f, size.height * 0.555f)
        drawCircle(color, size.minDimension * 0.13f, lensCenter, style = Stroke(stroke))
        val bump = Path().apply {
            moveTo(size.width * 0.28f, size.height * 0.28f)
            lineTo(size.width * 0.38f, size.height * 0.12f)
            lineTo(size.width * 0.63f, size.height * 0.12f)
            lineTo(size.width * 0.73f, size.height * 0.28f)
        }
        drawPath(bump, color, style = Stroke(stroke))
    }
}

@Composable
private fun RoxRoundControl(
    icon: String,
    label: String,
    onClick: () -> Unit,
    active: Boolean = false
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            Modifier.size(52.dp).clip(CircleShape)
                .background(
                    if (active) Brush.radialGradient(listOf(Color(0xFF795B22), Color(0xFF30220A)))
                    else Brush.radialGradient(listOf(Color(0xFF454B53), Color(0xFF171A1F)))
                )
                .border(1.dp, if (active) Color(0xFFF2C35A) else Color(0xFF727B85), CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (icon == "mic" || icon == "mic_off") {
                RoxMicGlyph(muted = icon == "mic_off")
            } else {
                RoxCameraGlyph()
            }
        }
        if (label.isNotEmpty()) Text(label, color = Color(0xFF9DA6B0), fontSize = 8.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun RoxActiveVoiceButton(
    muted: Boolean,
    onClick: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "rox_active_voice_button")
    val outerScale by transition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(
            tween(1250, easing = FastOutSlowInEasing),
            RepeatMode.Reverse
        ),
        label = "active_button_breath"
    )
    val innerGlow by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.62f,
        animationSpec = infiniteRepeatable(
            tween(900, easing = FastOutSlowInEasing),
            RepeatMode.Reverse
        ),
        label = "active_button_glow"
    )

    Box(
        Modifier.size(208.dp)
            .graphicsLayer {
                scaleX = outerScale
                scaleY = outerScale
            }
            .clip(CircleShape)
            .background(Color(0x3AABB4BE))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.fillMaxSize(0.77f).clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        listOf(
                            Color(0xFFDDE4EC).copy(alpha = innerGlow),
                            Color(0xFF8E98A3).copy(alpha = 0.42f),
                            Color(0xFF4C545D).copy(alpha = 0.30f),
                            Color.Transparent
                        )
                    )
                )
                .border(1.dp, Color(0xFFB9C3CE).copy(alpha = 0.66f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier.size(78.dp).clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                Color(0xFFF0F3F7).copy(alpha = 0.82f),
                                Color(0xFF9DA7B2).copy(alpha = 0.85f),
                                Color(0xFF424B55)
                            )
                        )
                    )
                    .border(2.dp, Color(0xFFD9E0E8).copy(alpha = 0.72f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (muted) "⌁̸" else "⌁",
                    color = Color(0xFFF0F4F8),
                    fontSize = 38.sp
                )
            }
        }
    }
}

@Composable
private fun RoxRoundControl(icon: String, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            Modifier.size(54.dp).clip(CircleShape)
                .background(Brush.radialGradient(listOf(Color(0xFF454B53), Color(0xFF171A1F))))
                .border(1.dp, Color(0xFF727B85), CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Text(if (icon == "mic") "♩" else "▣", color = Color(0xFFE1E6EB), fontSize = 23.sp)
        }
        Text(label, color = Color(0xFF9DA6B0), fontSize = 8.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun RoxSoundTrace(active: Boolean) {
    val transition = rememberInfiniteTransition(label = "rox_sound_trace")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2).toFloat(),
        animationSpec = infiniteRepeatable(
            tween(1450, easing = LinearEasing),
            RepeatMode.Restart
        ),
        label = "trace_phase"
    )
    Canvas(Modifier.fillMaxWidth().height(48.dp)) {
        val mid = size.height / 2f
        val steps = 120
        val centerGapStart = 0.38f
        val centerGapEnd = 0.62f
        val lineColors = listOf(
            Color(0xFFDDE4EC).copy(alpha = if (active) 0.70f else 0.26f),
            Color(0xFFAEB8C3).copy(alpha = if (active) 0.48f else 0.16f),
            Color(0xFF7F8994).copy(alpha = if (active) 0.32f else 0.10f)
        )
        val amplitudes = listOf(12f, 8f, 5f)
        val phaseOffsets = listOf(0f, 1.05f, 2.1f)

        for (layer in 0..2) {
            val path = Path()
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                val x = size.width * t
                val sideEnvelope = when {
                    t < centerGapStart -> kotlin.math.sin((t / centerGapStart) * Math.PI).toFloat()
                    t > centerGapEnd -> kotlin.math.sin(((1f - t) / (1f - centerGapEnd)) * Math.PI).toFloat()
                    else -> 0.025f
                }
                val carrier = kotlin.math.sin((t * 8.5f * Math.PI).toFloat() + phase + phaseOffsets[layer])
                val secondary = kotlin.math.sin((t * 13.0f * Math.PI).toFloat() - phase * 0.72f + phaseOffsets[layer])
                val motion = if (active) {
                    (carrier * 0.72f + secondary * 0.28f) * amplitudes[layer] * sideEnvelope
                } else {
                    carrier * 1.2f * sideEnvelope
                }
                val y = mid + motion
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path,
                lineColors[layer],
                style = Stroke(
                    width = if (layer == 0) 1.55.dp.toPx() else 1.dp.toPx(),
                    cap = androidx.compose.ui.graphics.StrokeCap.Round
                )
            )
        }
        if (!active) {
            drawLine(
                Color(0xFF929CA7).copy(alpha = 0.28f),
                androidx.compose.ui.geometry.Offset(0f, mid),
                androidx.compose.ui.geometry.Offset(size.width, mid),
                1.dp.toPx()
            )
        }
    }
}

@Composable
private fun OrbControlButton(
    icon: String,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(Brush.radialGradient(listOf(Color(0xFF353D46), Color(0xFF10151A))))
                .border(1.dp, if (active) Color(0xFFB5DAD6) else Color(0xFF5A646E), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(icon, color = Color(0xFFE2E8ED), fontSize = 19.sp)
        }
        Text(label, color = Color(0xFF929CA6), fontSize = 7.sp, letterSpacing = 1.sp)
    }
}

@Composable
private fun JasminWaveform(active: Boolean, speaking: Boolean) {
    val transition = rememberInfiniteTransition(label = "jasmin_waveform")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2).toFloat(),
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "wave_phase"
    )
    Canvas(Modifier.fillMaxWidth().height(34.dp)) {
        val count = 37
        val gap = size.width / (count * 1.7f)
        val barWidth = gap * 0.58f
        val centerY = size.height / 2f
        for (i in 0 until count) {
            val wave = kotlin.math.abs(kotlin.math.sin(phase + i * 0.42f))
            val envelope = kotlin.math.max(0.12f, 1f - kotlin.math.abs(i - count / 2f) / (count / 2f))
            val heightFactor = if (active) (0.16f + wave * 0.82f) * envelope else 0.10f + envelope * 0.10f
            val barHeight = size.height * heightFactor
            val x = gap * (i + 0.55f)
            drawLine(
                color = if (active) {
                    if (speaking) Color(0xFFD7DEE5).copy(alpha = 0.9f) else Color(0xFF9CCBC8).copy(alpha = 0.9f)
                } else Color(0xFF75808A).copy(alpha = 0.55f),
                start = androidx.compose.ui.geometry.Offset(x, centerY - barHeight / 2f),
                end = androidx.compose.ui.geometry.Offset(x, centerY + barHeight / 2f),
                strokeWidth = barWidth,
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
        }
    }
}

@Composable
private fun AiCore(state: JasminState, coreSize: Dp) {
    val transition = rememberInfiniteTransition(label = "rox_silver_orb")
    val pulse by transition.animateFloat(
        initialValue = 0.985f,
        targetValue = when (state) {
            JasminState.LISTENING, JasminState.SPEAKING -> 1.035f
            JasminState.THINKING -> 1.018f
            else -> 1.006f
        },
        animationSpec = infiniteRepeatable(
            tween(
                durationMillis = when (state) {
                    JasminState.THINKING -> 750
                    JasminState.SPEAKING -> 1250
                    JasminState.LISTENING -> 1750
                    else -> 2600
                },
                easing = FastOutSlowInEasing
            ),
            RepeatMode.Reverse
        ),
        label = "sphere_breath"
    )
    val voiceActive = state == JasminState.LISTENING ||
        state == JasminState.THINKING || state == JasminState.SPEAKING
    val ringPulse by transition.animateFloat(
        initialValue = if (voiceActive) 0.36f else 0.10f,
        targetValue = if (voiceActive) 0.88f else 0.22f,
        animationSpec = infiniteRepeatable(
            tween(if (state == JasminState.SPEAKING) 820 else 1450, easing = FastOutSlowInEasing),
            RepeatMode.Reverse
        ),
        label = "outer_ring_breath"
    )
    val ringExpansion by transition.animateFloat(
        initialValue = 0f,
        targetValue = if (voiceActive) 0.022f else 0.006f,
        animationSpec = infiniteRepeatable(
            tween(1750, easing = FastOutSlowInEasing),
            RepeatMode.Reverse
        ),
        label = "ring_expansion"
    )

    Box(Modifier.size(coreSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val c = center
            val outer = size.minDimension * 0.485f
            val ringColor = if (state == JasminState.ERROR) Color(0xFFB66C75) else Color(0xFFB7C1CC)

            if (voiceActive) {
                // Rox's active state: three visible silver rings that breathe around the orb.
                drawCircle(
                    color = ringColor.copy(alpha = ringPulse * 0.20f),
                    radius = outer * (0.985f + ringExpansion),
                    style = Stroke(width = 1.0.dp.toPx())
                )
                drawCircle(
                    color = ringColor.copy(alpha = ringPulse * 0.62f),
                    radius = outer * (0.925f + ringExpansion * 0.55f),
                    style = Stroke(width = 1.05.dp.toPx())
                )
                drawCircle(
                    color = Color(0xFFDDE4EC).copy(alpha = ringPulse * 0.52f),
                    radius = outer * (0.865f + ringExpansion * 0.22f),
                    style = Stroke(width = 1.dp.toPx())
                )
            } else {
                // Idle state keeps only the faint, quiet outer halo.
                drawCircle(
                    color = ringColor.copy(alpha = ringPulse * 0.46f),
                    radius = outer * 0.93f,
                    style = Stroke(width = 1.dp.toPx())
                )
            }
        }

        Canvas(
            Modifier.size(coreSize * 0.74f)
                .graphicsLayer {
                    scaleX = pulse
                    scaleY = pulse
                }
        ) {
            val d = size.minDimension
            val r = d * 0.5f
            val sphereCenter = androidx.compose.ui.geometry.Offset(d * 0.5f, d * 0.5f)

            // Deep lower-right shading gives the sphere its rounded metallic volume.
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to Color(0xFFF8FAFC),
                        0.22f to Color(0xFFE2E7ED),
                        0.48f to Color(0xFFB8C1CB),
                        0.72f to Color(0xFF7F8995),
                        0.91f to Color(0xFF3D4651),
                        1.0f to Color(0xFF171D25)
                    ),
                    center = androidx.compose.ui.geometry.Offset(d * 0.36f, d * 0.31f),
                    radius = d * 0.82f
                ),
                radius = r * 0.98f,
                center = sphereCenter
            )

            // Gentle vertical silver reflection across the face of the orb.
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.42f),
                        Color(0xFFDDE3EA).copy(alpha = 0.10f),
                        Color(0xFF121923).copy(alpha = 0.28f)
                    ),
                    start = androidx.compose.ui.geometry.Offset(d * 0.16f, d * 0.05f),
                    end = androidx.compose.ui.geometry.Offset(d * 0.84f, d * 0.95f)
                ),
                radius = r * 0.96f,
                center = sphereCenter
            )

            // Broad soft highlight near the upper-left quadrant.
            drawOval(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.48f),
                        Color(0xFFF3F6F9).copy(alpha = 0.20f),
                        Color.Transparent
                    ),
                    center = androidx.compose.ui.geometry.Offset(d * 0.37f, d * 0.28f),
                    radius = d * 0.39f
                ),
                topLeft = androidx.compose.ui.geometry.Offset(d * 0.08f, d * 0.05f),
                size = androidx.compose.ui.geometry.Size(d * 0.62f, d * 0.48f)
            )

            // Small crisp specular reflection, like the bright spot in Rox's orb.
            drawOval(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.98f),
                        Color.White.copy(alpha = 0.76f),
                        Color.White.copy(alpha = 0.0f)
                    ),
                    center = androidx.compose.ui.geometry.Offset(d * 0.28f, d * 0.18f),
                    radius = d * 0.065f
                ),
                topLeft = androidx.compose.ui.geometry.Offset(d * 0.22f, d * 0.145f),
                size = androidx.compose.ui.geometry.Size(d * 0.14f, d * 0.09f)
            )

            drawCircle(
                color = Color(0xFFE8EDF2).copy(alpha = 0.72f),
                radius = r * 0.98f,
                center = sphereCenter,
                style = Stroke(width = 1.1.dp.toPx())
            )
        }
    }
}

@Composable
private fun HudPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        Color(0xCC102A48),
                        Color(0xCC07172B)
                    )
                )
            )
            .border(
                1.dp,
                Color(0xFF1C5A83).copy(alpha = 0.8f),
                RoundedCornerShape(20.dp)
            ),
        content = content
    )
}

@Composable
private fun ActionCard(
    modifier: Modifier,
    icon: String,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    HudPanel(
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(15.dp)
        ) {
            Text(icon, color = Cyan, fontSize = 27.sp)
            Spacer(Modifier.height(9.dp))
            Text(
                title,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Text(subtitle, color = Muted, fontSize = 10.sp)
        }
    }
}

@Composable
private fun ChatScreen(
    lines: List<ChatLine>,
    input: String,
    onInputChange: (String) -> Unit,
    busy: Boolean,
    listening: Boolean,
    speaking: Boolean,
    partialSpeech: String,
    error: String,
    onSend: () -> Unit,
    onMic: () -> Unit,
    onStopMic: () -> Unit,
    onNewChat: () -> Unit,
    onStopSpeaking: () -> Unit
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 15.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "JASMIN CHAT",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    fontSize = 15.sp
                )
                Text(
                    "Your private AI conversation",
                    color = Muted,
                    fontSize = 10.sp
                )
            }

            TextButton(onClick = onNewChat) {
                Text("+ NEW CHAT", color = Cyan, fontSize = 10.sp)
            }
        }

        if (listening) {
            HudPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("● LISTENING TO YOU", color = Cyan, fontSize = 11.sp)
                    Text(
                        partialSpeech.ifBlank { "Speak now..." },
                        color = Color.White,
                        fontSize = 13.sp
                    )
                    TextButton(onClick = onStopMic) {
                        Text("STOP LISTENING", color = Color(0xFFFF8B8B))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (speaking) {
            HudPanel(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("♫", color = Cyan, fontSize = 22.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Jasmin is speaking...",
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp
                    )
                    TextButton(onClick = onStopSpeaking) {
                        Text("STOP", color = Color(0xFFFF8B8B))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (error.isNotBlank()) {
            Text(
                error,
                color = Color(0xFFFF8585),
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            items(lines) { line ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = if (line.fromUser) {
                        Arrangement.End
                    } else {
                        Arrangement.Start
                    }
                ) {
                    Column(
                        Modifier
                            .widthIn(max = 300.dp)
                            .clip(
                                RoundedCornerShape(
                                    topStart = 17.dp,
                                    topEnd = 17.dp,
                                    bottomStart = if (line.fromUser) 17.dp else 4.dp,
                                    bottomEnd = if (line.fromUser) 4.dp else 17.dp
                                )
                            )
                            .background(
                                if (line.fromUser) {
                                    Color(0xFF104C80)
                                } else {
                                    Color(0xFF0B2036)
                                }
                            )
                            .border(
                                1.dp,
                                if (line.fromUser) {
                                    Color(0xFF258BCB)
                                } else {
                                    Color(0xFF17496B)
                                },
                                RoundedCornerShape(17.dp)
                            )
                            .padding(13.dp)
                    ) {
                        Text(
                            if (line.fromUser) "YOU" else "JASMIN",
                            color = Cyan,
                            fontSize = 8.sp,
                            letterSpacing = 1.5.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            line.text,
                            color = Color(0xFFE5F5FF),
                            fontSize = 13.sp
                        )
                    }
                }
            }

            if (busy) {
                item {
                    Text(
                        "Jasmin is thinking...",
                        color = Cyan,
                        fontSize = 12.sp
                    )
                }
            }
        }

        HudPanel(Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = onInputChange,
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "Message Jasmin...",
                            color = Muted,
                            fontSize = 12.sp
                        )
                    },
                    enabled = !busy && !listening,
                    shape = RoundedCornerShape(15.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Cyan,
                        unfocusedBorderColor = Color.Transparent,
                        cursorColor = Cyan
                    ),
                    singleLine = true
                )

                Spacer(Modifier.width(4.dp))

                Button(
                    onClick = if (listening) onStopMic else onMic,
                    enabled = !busy,
                    shape = CircleShape,
                    modifier = Modifier.size(45.dp),
                    contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (listening) {
                            Color(0xFF9D3345)
                        } else {
                            Color(0xFF0C4772)
                        }
                    )
                ) {
                    Text(
                        if (listening) "■" else "🎙",
                        fontSize = 18.sp
                    )
                }

                Spacer(Modifier.width(4.dp))

                Button(
                    onClick = onSend,
                    enabled = !busy && input.isNotBlank(),
                    shape = CircleShape,
                    modifier = Modifier.size(45.dp),
                    contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF087EBA)
                    )
                ) {
                    Text("➤", color = Color.White, fontSize = 20.sp)
                }
            }
        }

        Spacer(Modifier.height(9.dp))
    }
}

@Composable
private fun ExploreScreen(onChoose: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp)
    ) {
        Text(
            "EXPLORE",
            color = Cyan,
            fontSize = 11.sp,
            letterSpacing = 3.sp
        )

        Text(
            "What shall we create?",
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(Modifier.height(16.dp))

        ActionCard(
            Modifier.fillMaxWidth(),
            "✎",
            "WRITING STUDIO",
            "Captions, stories, messages and more",
            onClick = {
                onChoose("Help me write a professional message.")
            }
        )

        Spacer(Modifier.height(10.dp))

        ActionCard(
            Modifier.fillMaxWidth(),
            "文",
            "TRANSLATOR",
            "Translate between languages",
            onClick = {
                onChoose("Help me translate a text.")
            }
        )

        Spacer(Modifier.height(10.dp))

        ActionCard(
            Modifier.fillMaxWidth(),
            "✧",
            "IDEA GENERATOR",
            "Find creative ideas",
            onClick = {
                onChoose("Give me five creative ideas.")
            }
        )

        Spacer(Modifier.height(10.dp))

        ActionCard(
            Modifier.fillMaxWidth(),
            "⌘",
            "LEARNING ASSISTANT",
            "Learn something new",
            onClick = {
                onChoose("Teach me something useful in a simple way.")
            }
        )
    }
}

@Composable
private fun ProfileScreen(
    voiceEnabled: Boolean,
    onVoiceToggle: () -> Unit,
    status: String,
    onMemorySaved: (String) -> Unit,
    onApiKeySaved: (String) -> Unit,
    onClose: () -> Unit
) {
    ProfileMemoryScreen(
        voiceEnabled = voiceEnabled,
        onVoiceToggle = onVoiceToggle,
        status = status,
        onMemorySaved = onMemorySaved,
        onApiKeySaved = onApiKeySaved,
        onClose = onClose
    )
}


@Composable
private fun PermissionDashboard() {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }
    val requestPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshKey++ }
    fun openSettings(action: String, packageSpecific: Boolean = false) {
        try {
            val intent = if (packageSpecific) Intent(action, Uri.parse("package:${context.packageName}")) else Intent(action)
            context.startActivity(intent)
        } catch (_: Exception) {
            try { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) } catch (_: Exception) { }
        }
    }
    val overlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)
    val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val notifications = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val power = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    val accessibility = try { val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty(); enabled.contains(context.packageName, true) && enabled.contains("JasminAccessibilityService") } catch (_: Exception) { false }
    val notificationAccess = try { Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty().contains(context.packageName, true) } catch (_: Exception) { false }
    val phone = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    val contacts = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    val alarms = Build.VERSION.SDK_INT < 31 || (context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).canScheduleExactAlarms()
    val items = listOf(
        Triple("Display over other apps", "Needed for the floating Jasmin bubble.", overlay),
        Triple("Microphone", "Needed to hear your voice and wake word.", mic),
        Triple("Notifications", "Needed for assistant alerts and reminders.", notifications),
        Triple("Battery unrestricted", "Helps background listening run more reliably.", power),
        Triple("Accessibility", "Allows screen reading and approved taps or scrolling.", accessibility),
        Triple("Notification access", "Allows reading notifications and media information.", notificationAccess),
        Triple("Phone & calls", "Allows basic phone-state awareness.", phone),
        Triple("Contacts", "Allows looking up saved contact names.", contacts),
        Triple("Alarms & reminders", "Allows exact-time reminders on supported Android versions.", alarms)
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Text("Permissions", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
        Text("Allow only the features you want to use.", color = Muted, fontSize = 13.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (refreshKey == 0) "PERMISSION CHECKUP" else "PERMISSION CHECKUP · UPDATED", color = Cyan, fontSize = 11.sp, letterSpacing = 1.5.sp)
            Text("${items.count { it.third }}/9 allowed", color = Muted, fontSize = 12.sp)
        }
        items.forEachIndexed { index, item ->
            val (title, description, granted) = item
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color(0xFF142235)).border(1.dp, Color(0xFF29445D), RoundedCornerShape(18.dp)).clickable {
                when (index) {
                    0 -> openSettings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)
                    1 -> requestPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    2 -> if (Build.VERSION.SDK_INT >= 33) requestPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) else openSettings(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    3 -> openSettings(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, true)
                    4 -> openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    5 -> openSettings("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    6 -> requestPermissions.launch(arrayOf(Manifest.permission.READ_PHONE_STATE))
                    7 -> requestPermissions.launch(arrayOf(Manifest.permission.READ_CONTACTS))
                    8 -> if (Build.VERSION.SDK_INT >= 31) openSettings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, true) else refreshKey++
                }
            }.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(42.dp).clip(CircleShape).background(Color(0xFF26394A)), contentAlignment = Alignment.Center) {
                    Text(if (granted) "✓" else "!", color = if (granted) Color(0xFF19D49A) else Color(0xFFFFC36A), fontSize = 21.sp)
                }
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(description, color = Muted, fontSize = 11.sp)
                }
                Text(if (granted) "ALLOWED" else "ENABLE", color = if (granted) Color(0xFF19D49A) else Cyan, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            }
        }
        OutlinedButton(onClick = { refreshKey++ }, modifier = Modifier.fillMaxWidth()) { Text("REFRESH PERMISSIONS", color = Cyan) }
        Text("Some permissions open Android Settings. Turn them on there, then return and refresh. Only enable permissions for features you trust.", color = Muted, fontSize = 11.sp)
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun BottomNavigation(
    selected: String,
    onSelect: (String) -> Unit
) {
    val tabs = listOf(
        "Home" to "⌂",
        "Chat" to "◌",
        "Explore" to "✧",
        "Profile" to "●",
        "Permissions" to "⚙"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF050F1E))
            .border(
                width = 1.dp,
                color = Color(0xFF173C5B)
            )
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceAround
    ) {
        tabs.forEach { tab ->
            val active = selected == tab.first

            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(13.dp))
                    .clickable {
                        onSelect(tab.first)
                    }
                    .background(
                        if (active) {
                            Color(0xFF10385A)
                        } else {
                            Color.Transparent
                        }
                    )
                    .padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    tab.second,
                    color = if (active) Cyan else Muted,
                    fontSize = 21.sp
                )

                Text(
                    tab.first,
                    color = if (active) Cyan else Muted,
                    fontSize = 9.sp
                )
            }
        }
    }
}

// GEMINI CHAT REQUEST

private suspend fun chatRequest(
    message: String,
    history: List<ChatLine> = emptyList(),
    savedMemory: String = "",
    geminiApiKey: String
): String =
    withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null

        try {
            val url = URL(
                "${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/chat"
            )

            val conn = url.openConnection() as HttpURLConnection
            connection = conn

            conn.requestMethod = "POST"
            conn.connectTimeout = 20000
            conn.readTimeout = 90000
            conn.doOutput = true
            conn.setRequestProperty(
                "Content-Type",
                "application/json"
            )
            conn.setRequestProperty("X-Gemini-API-Key", geminiApiKey)

            val jasminMessage = message

            val historyJson = org.json.JSONArray()
            history.forEach { line ->
                historyJson.put(
                    org.json.JSONObject()
                        .put("role", if (line.fromUser) "user" else "model")
                        .put("text", line.text)
                )
            }

            val payload = org.json.JSONObject()
                .put("message", jasminMessage)
                .put("history", historyJson)
                .put("memory", savedMemory)
                .toString()
                .toByteArray(Charsets.UTF_8)

            conn.outputStream.use { it.write(payload) }

            val responseCode = conn.responseCode

            val stream = if (responseCode in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream ?: throw Exception("HTTP $responseCode")
            }

            val body = stream.bufferedReader().use {
                it.readText()
            }

            if (responseCode !in 200..299) {
                return@withContext "Connection error: HTTP $responseCode - $body"
            }

            Regex("\"reply\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .find(body)
                ?.groupValues
                ?.get(1)
                ?.replace("\\n", "\n")
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")
                ?: "Connection error: Invalid server response: $body"

        } catch (e: Exception) {
            "Connection error: ${e.message ?: "Cannot reach backend"}"
        } finally {
            connection?.disconnect()
        }
    }


// Gemini image understanding for a camera or gallery frame.
private suspend fun visionRequest(imageBytes: ByteArray, question: String, geminiApiKey: String): String =
    withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL("${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/vision")
            val conn = url.openConnection() as HttpURLConnection
            connection = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = 20000
            conn.readTimeout = 90000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Gemini-API-Key", geminiApiKey)

            val encodedImage = Base64.encodeToString(imageBytes, Base64.NO_WRAP)
            val payload = org.json.JSONObject()
                .put("imageBase64", encodedImage)
                .put("question", question)
                .toString()
                .toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }

            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream
                else conn.errorStream ?: throw Exception("HTTP $responseCode")
            val body = stream.bufferedReader().use { it.readText() }
            if (responseCode !in 200..299) {
                val message = try { org.json.JSONObject(body).optString("error") } catch (_: Exception) { body }
                "Connection error: HTTP $responseCode - $message"
            } else {
                org.json.JSONObject(body).optString("reply")
                    .ifBlank { "ছবিটি বুঝতে পারিনি। আরেকটি পরিষ্কার ছবি দাও।" }
            }
        } catch (e: Exception) {
            "Connection error: ${e.message ?: "Cannot reach vision backend"}"
        } finally {
            connection?.disconnect()
        }
    }

// Device speech fallback used when Gemini or Fish Audio is unavailable.
private suspend fun speakAndroidTts(context: Context, text: String): String? =
    withContext(Dispatchers.Main) {
        val completed = CompletableDeferred<String?>()
        val utteranceId = UUID.randomUUID().toString()
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            val speaker = engine
            if (speaker == null) return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                if (!completed.isCompleted) completed.complete("Android device speech engine could not start.")
                return@TextToSpeech
            }
            val bengali = speaker.setLanguage(Locale("bn", "IN"))
            if (bengali < TextToSpeech.LANG_AVAILABLE) {
                val hindi = speaker.setLanguage(Locale("hi", "IN"))
                if (hindi < TextToSpeech.LANG_AVAILABLE) speaker.setLanguage(Locale.US)
            }
            speaker.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (!completed.isCompleted) completed.complete(null)
                }
                override fun onError(id: String?) {
                    if (!completed.isCompleted) completed.complete("Android device speech playback failed.")
                }
            })
            val result = speaker.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result == TextToSpeech.ERROR && !completed.isCompleted) {
                completed.complete("Android device speech playback failed.")
            }
        }
        try {
            withTimeout(45_000L) { completed.await() }
        } catch (e: Exception) {
            "Android device speech timeout: ${e.message ?: "unknown"}"
        } finally {
            try { engine?.stop(); engine?.shutdown() } catch (_: Exception) {}
        }
    }

// FISH AUDIO SARAH TEXT TO SPEECH

private suspend fun speakRequest(
    context: Context,
    text: String,
    playbackController: JasminPlaybackController? = null
): String? {
    val audioFile = try {
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(
                    "${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/tts"
                )
                val conn = url.openConnection() as HttpURLConnection
                connection = conn
                conn.requestMethod = "POST"
                conn.connectTimeout = 20000
                conn.readTimeout = 60000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")

                val payload = org.json.JSONObject()
                    .put("text", text)
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                conn.outputStream.use { it.write(payload) }

                val statusCode = conn.responseCode
                if (statusCode !in 200..299) {
                    val detail = conn.errorStream
                        ?.bufferedReader()
                        ?.use { it.readText() }
                        .orEmpty()
                    throw IllegalStateException(
                        "Fish Audio Sarah request failed ($statusCode): $detail"
                    )
                }

                val audioBytes = conn.inputStream.use { it.readBytes() }
                Log.i("JASMIN_TIMING", "TTS audio downloaded: ${audioBytes.size} bytes")
                if (audioBytes.isEmpty()) {
                    throw IllegalStateException("Fish Audio returned empty audio.")
                }

                java.io.File(
                    context.cacheDir,
                    "jasmin-sarvam-${UUID.randomUUID()}.mp3"
                ).apply {
                    writeBytes(audioBytes)
                }
            } finally {
                connection?.disconnect()
            }
        }
    } catch (e: Exception) {
        Log.w("JASMIN_TTS", "Fish Audio unavailable; using Android device TTS", e)
        return speakAndroidTts(context, text)
    }

    return withContext(Dispatchers.Main) {
        val player = android.media.MediaPlayer()
        val playbackResult = CompletableDeferred<String?>()
        val finished = AtomicBoolean(false)

        fun finish(result: String?) {
            if (!finished.compareAndSet(false, true)) return
            if (playbackController?.player === player) playbackController.player = null
            playbackController?.interruptPlayback = null
            try {
                player.release()
            } catch (_: Exception) {
            }
            audioFile.delete()
            if (!playbackResult.isCompleted) playbackResult.complete(result)
        }

        try {
            playbackController?.player = player
            playbackController?.interruptPlayback = {
                Log.i("JASMIN_VOICE", "Playback interrupted by user speech")
                finish("__INTERRUPTED__")
            }

            player.setDataSource(audioFile.absolutePath)
            player.setOnPreparedListener { mediaPlayer ->
                Log.i("JASMIN_TIMING", "MediaPlayer prepared; audio playback starts")
                mediaPlayer.start()
            }
            player.setOnCompletionListener {
                finish(null)
            }
            player.setOnErrorListener { _, what, extra ->
                finish("Fish Audio audio playback failed ($what/$extra).")
                true
            }
            player.prepareAsync()

            withTimeout(120000) {
                playbackResult.await()
            }
        } catch (e: Exception) {
            finish("Fish Audio playback error: ${e.message ?: "Could not play audio"}")
            playbackResult.await()
        }
    }
}

@Composable
private fun JasminAuthGate(
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentUser by remember {
        mutableStateOf(FirebaseAuth.getInstance().currentUser)
    }

    var loading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }

    val legacyGoogleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        if (activityResult.resultCode == android.app.Activity.RESULT_OK) {
            scope.launch {
                loading = true
                errorMessage = ""
                try {
                    val account = GoogleSignIn.getSignedInAccountFromIntent(
                        activityResult.data
                    ).awaitTask()
                    val idToken = account.idToken
                        ?: error("Google did not return an ID token.")
                    val credential = GoogleAuthProvider.getCredential(idToken, null)
                    val authResult = FirebaseAuth.getInstance()
                        .signInWithCredential(credential)
                        .awaitTask()
                    val signedInUser = authResult.user
                        ?: error("Account login failed.")
                    FirebaseFirestore.getInstance()
                        .collection("users")
                        .document(signedInUser.uid)
                        .set(
                            mapOf(
                                "uid" to signedInUser.uid,
                                "displayName" to (signedInUser.displayName ?: ""),
                                "email" to (signedInUser.email ?: ""),
                                "photoUrl" to (signedInUser.photoUrl?.toString() ?: ""),
                                "updatedAt" to FieldValue.serverTimestamp()
                            ),
                            SetOptions.merge()
                        )
                        .awaitTask()
                    currentUser = signedInUser
                } catch (e: Exception) {
                    errorMessage = e.message ?: "Google login failed."
                } finally {
                    loading = false
                }
            }
        } else {
            loading = false
            val googleError = try {
                GoogleSignIn.getSignedInAccountFromIntent(activityResult.data)
                    .exception
            } catch (e: Exception) {
                e
            }
            errorMessage = when {
                googleError != null ->
                    "Google Sign-In error: ${googleError.message ?: googleError.javaClass.simpleName}"
                activityResult.resultCode == android.app.Activity.RESULT_CANCELED ->
                    "Google Sign-In cancelled (RESULT_CANCELED). Check Google account selection and OAuth configuration."
                else ->
                    "Google Sign-In failed. Result code: ${activityResult.resultCode}"
            }
        }
    }

    if (currentUser != null) {
        content()
    } else {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = Cyan,
                background = Dark,
                surface = Panel
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Dark)
                    .padding(25.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    "✿",
                    color = Cyan,
                    fontSize = 75.sp
                )

                Spacer(Modifier.height(15.dp))

                Text(
                    "JASMIN AI",
                    color = Color.White,
                    fontSize = 27.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "YOUR PERSONAL AI ASSISTANT",
                    color = Muted,
                    fontSize = 10.sp,
                    letterSpacing = 2.sp
                )

                Spacer(Modifier.height(35.dp))

                Text(
                    "Welcome to Jasmin",
                    color = Color.White,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    "Sign in to save your profile and memory.",
                    color = Muted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(Modifier.height(25.dp))

                Button(
                    onClick = {
                        if (loading) return@Button

                        scope.launch {
                            loading = true
                            errorMessage = ""

                            try {
                                val credentialManager =
                                    CredentialManager.create(context)

                                val googleOption =
                                    GetGoogleIdOption.Builder()
                                        .setFilterByAuthorizedAccounts(false)
                                        .setServerClientId(
                                            context.getString(
                                                R.string.default_web_client_id
                                            )
                                        )
                                        .setAutoSelectEnabled(false)
                                        .build()

                                val request =
                                    GetCredentialRequest.Builder()
                                        .addCredentialOption(googleOption)
                                        .build()

                                val result = try {
                                    credentialManager.getCredential(
                                        context = context,
                                        request = request
                                    )
                                } catch (credentialError: Exception) {
                                    val signInOptions = GoogleSignInOptions.Builder(
                                        GoogleSignInOptions.DEFAULT_SIGN_IN
                                    )
                                        .requestIdToken(
                                            context.getString(R.string.default_web_client_id)
                                        )
                                        .requestEmail()
                                        .build()
                                    val signInClient = GoogleSignIn.getClient(
                                        context,
                                        signInOptions
                                    )
                                    legacyGoogleLauncher.launch(signInClient.signInIntent)
                                    return@launch
                                }

                                val credential = result.credential

                                if (
                                    credential !is CustomCredential ||
                                    credential.type !=
                                    GoogleIdTokenCredential
                                        .TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                                ) {
                                    error("Google account credential not received.")
                                }

                                val googleCredential =
                                    GoogleIdTokenCredential.createFrom(
                                        credential.data
                                    )

                                val firebaseCredential =
                                    GoogleAuthProvider.getCredential(
                                        googleCredential.idToken,
                                        null
                                    )

                                val authResult =
                                    FirebaseAuth.getInstance()
                                        .signInWithCredential(
                                            firebaseCredential
                                        )
                                        .awaitTask()

                                val signedInUser =
                                    authResult.user
                                        ?: error("Account login failed.")

                                FirebaseFirestore.getInstance()
                                    .collection("users")
                                    .document(signedInUser.uid)
                                    .set(
                                        mapOf(
                                            "uid" to signedInUser.uid,
                                            "displayName" to
                                                (signedInUser.displayName ?: ""),
                                            "email" to
                                                (signedInUser.email ?: ""),
                                            "photoUrl" to
                                                (signedInUser.photoUrl?.toString() ?: ""),
                                            "updatedAt" to
                                                FieldValue.serverTimestamp()
                                        ),
                                        SetOptions.merge()
                                    )
                                    .awaitTask()

                                currentUser = signedInUser

                            } catch (e: Exception) {
                                errorMessage =
                                    e.message ?: "Google login failed."
                            } finally {
                                loading = false
                            }
                        }
                    },
                    enabled = !loading,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(55.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF167DB5)
                    ),
                    shape = RoundedCornerShape(15.dp)
                ) {
                    if (loading) {
                        CircularProgressIndicator(
                            color = Color.White,
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text(
                            "Continue with Google",
                            color = Color.White,
                            fontSize = 15.sp
                        )
                    }
                }

                if (errorMessage.isNotBlank()) {
                    Spacer(Modifier.height(15.dp))

                    Text(
                        errorMessage,
                        color = Color(0xFFFF7777),
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (task.isSuccessful) {
                continuation.resume(task.result)
            } else {
                continuation.resumeWithException(
                    task.exception
                        ?: IllegalStateException("Firebase operation failed.")
                )
            }
        }
    }

