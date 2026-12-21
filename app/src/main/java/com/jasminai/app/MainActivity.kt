

package com.jasminai.app

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

private data class ChatLine(
    val fromUser: Boolean,
    val text: String
)

private val Cyan = Color(0xFF38DFFF)
private val Blue = Color(0xFF168DFF)
private val Dark = Color(0xFF030B18)
private val Panel = Color(0xFF0A1B30)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            JasminScreen()
        }
    }
}

@Composable
private fun JasminScreen() {

    val context = LocalContext.current

    val lines = remember {
        mutableStateListOf(
            ChatLine(false, "Hello! I'm Jasmin. How can I help you today?")
        )
    }

    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var voiceEnabled by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("READY TO ASSIST") }
    var voiceErrorMessage by remember { mutableStateOf("") }

    val scope = rememberCoroutineScope()
    val infinite = rememberInfiniteTransition()

    val pulse by infinite.animateFloat(
        initialValue = 0.75f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                1800,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        )
    )

    val rotation by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(12000, easing = LinearEasing)
        )
    )

    val background = Brush.verticalGradient(
        listOf(
            Color(0xFF071B36),
            Color(0xFF030C1A),
            Color(0xFF01050D)
        )
    )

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
                .background(background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
        ) {

            // HEADER

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 15.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {

                Box(
                    modifier = Modifier
                        .size(43.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF103B61)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "✧",
                        color = Cyan,
                        fontSize = 30.sp
                    )
                }

                Spacer(Modifier.width(12.dp))

                Column(Modifier.weight(1f)) {

                    Text(
                        "JASMIN AI",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp
                    )

                    Text(
                        "YOUR PERSONAL AI COMPANION",
                        color = Color(0xFF82B8D8),
                        fontSize = 8.sp,
                        letterSpacing = 1.sp
                    )
                }

                Surface(
                    color = Color(0xFF0D302E),
                    shape = CircleShape
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = 11.dp,
                            vertical = 7.dp
                        ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {

                        Box(
                            Modifier
                                .size(7.dp)
                                .background(
                                    Color(0xFF45F5A0),
                                    CircleShape
                                )
                        )

                        Spacer(Modifier.width(6.dp))

                        Text(
                            "READY",
                            color = Color(0xFF65EFB0),
                            fontSize = 9.sp
                        )
                    }
                }
            }

            HorizontalDivider(
                color = Color(0xFF17334D)
            )

            // GREETING

            Column(
                Modifier.padding(top = 22.dp)
            ) {

                Text(
                    "HELLO, SALMAN",
                    color = Cyan,
                    fontSize = 11.sp,
                    letterSpacing = 3.sp
                )

                Spacer(Modifier.height(6.dp))

                Text(
                    "I'm Jasmin.",
                    color = Color.White,
                    fontSize = 27.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    "How can I help you today?",
                    color = Color(0xFF9DB7CE),
                    fontSize = 14.sp
                )
            }

            // ANIMATED AI CORE

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(225.dp),
                contentAlignment = Alignment.Center
            ) {

                Canvas(
                    modifier = Modifier
                        .size(205.dp)
                        .graphicsLayer {
                            rotationZ = rotation
                        }
                ) {

                    val center = this.center

                    drawCircle(
                        color = Cyan.copy(alpha = 0.16f),
                        radius = size.minDimension * 0.46f,
                        style = Stroke(width = 1.5.dp.toPx())
                    )

                    drawCircle(
                        color = Blue.copy(alpha = 0.55f),
                        radius = size.minDimension * 0.37f,
                        style = Stroke(width = 2.dp.toPx())
                    )

                    drawCircle(
                        color = Cyan.copy(alpha = 0.7f),
                        radius = size.minDimension * 0.29f,
                        style = Stroke(width = 1.dp.toPx())
                    )

                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Cyan.copy(alpha = 0.4f),
                                Blue.copy(alpha = 0.1f),
                                Color.Transparent
                            ),
                            center = center,
                            radius = size.minDimension * 0.5f
                        ),
                        radius = size.minDimension * 0.48f
                    )
                }

                Box(
                    modifier = Modifier
                        .size(122.dp)
                        .graphicsLayer {
                            scaleX = pulse
                            scaleY = pulse
                        }
                        .shadow(
                            35.dp,
                            CircleShape,
                            ambientColor = Blue,
                            spotColor = Cyan
                        )
                        .background(
                            Brush.radialGradient(
                                listOf(
                                    Color(0xFF9CF5FF),
                                    Color(0xFF168DFF),
                                    Color(0xFF062D70)
                                )
                            ),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "✧",
                        color = Color.White,
                        fontSize = 66.sp
                    )
                }

                Text(
                    "J A S M I N",
                    color = Cyan,
                    fontSize = 10.sp,
                    letterSpacing = 5.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                )
            }

            // STATUS AND VOICE SWITCH

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {

                Text(
                    status,
                    color = Color(0xFF76B6D7),
                    fontSize = 9.sp,
                    letterSpacing = 1.sp,
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    onClick = {
                        voiceEnabled = !voiceEnabled
                        voiceErrorMessage = ""
                    }
                ) {

                    Text(
                        if (voiceEnabled) "VOICE ON" else "VOICE OFF",
                        color = if (voiceEnabled) Cyan else Color.Gray,
                        fontSize = 10.sp
                    )
                }
            }

            // SHOW VOICE ERROR

            if (voiceErrorMessage.isNotEmpty()) {

                Text(
                    text = voiceErrorMessage,
                    color = Color(0xFFFF7777),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                )
            }

            Spacer(Modifier.height(10.dp))

            // QUICK ACTIONS

            Text(
                "QUICK ACTIONS",
                color = Color(0xFF7299B8),
                fontSize = 10.sp,
                letterSpacing = 2.sp
            )

            Spacer(Modifier.height(9.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {

                listOf(
                    "✦" to "Ask AI",
                    "⌘" to "Ideas",
                    "文" to "Translate",
                    "✎" to "Write"
                ).forEach { action ->

                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clickable {

                                input = when (action.second) {
                                    "Ask AI" ->
                                        "Help me with something."

                                    "Ideas" ->
                                        "Give me some creative ideas."

                                    "Translate" ->
                                        "Help me translate this:"

                                    else ->
                                        "Help me write something."
                                }
                            },
                        color = Color(0xFF0B2038),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(
                            1.dp,
                            Color(0xFF17466B)
                        )
                    ) {

                        Column(
                            modifier = Modifier.padding(
                                vertical = 11.dp
                            ),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {

                            Text(
                                action.first,
                                color = Cyan,
                                fontSize = 19.sp
                            )

                            Text(
                                action.second,
                                color = Color(0xFFB5D8EB),
                                fontSize = 9.sp
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(15.dp))

            // CHAT AREA

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {

                Text(
                    "CONVERSATION",
                    color = Color(0xFF7299B8),
                    fontSize = 10.sp,
                    letterSpacing = 2.sp
                )

                Spacer(Modifier.weight(1f))

                Text(
                    "● LIVE CHAT",
                    color = Cyan,
                    fontSize = 9.sp
                )
            }

            Spacer(Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {

                items(lines) { line ->

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (line.fromUser)
                            Arrangement.End
                        else
                            Arrangement.Start
                    ) {

                        Surface(
                            color = if (line.fromUser)
                                Color(0xFF123E68)
                            else
                                Color(0xFF0B2036),
                            shape = RoundedCornerShape(15.dp),
                            border = BorderStroke(
                                1.dp,
                                if (line.fromUser)
                                    Color(0xFF287EBB)
                                else
                                    Color(0xFF17405D)
                            ),
                            modifier = Modifier.widthIn(
                                max = 290.dp
                            )
                        ) {

                            Text(
                                line.text,
                                color = Color(0xFFE4F6FF),
                                fontSize = 13.sp,
                                modifier = Modifier.padding(13.dp)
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

            // MESSAGE INPUT

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        top = 10.dp,
                        bottom = 12.dp
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {

                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                    },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "Message Jasmin...",
                            color = Color(0xFF7692AC),
                            fontSize = 13.sp
                        )
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Cyan,
                        unfocusedBorderColor = Color(0xFF24445E),
                        cursorColor = Cyan
                    ),
                    singleLine = true
                )

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = {

                        val message = input.trim()

                        if (message.isNotEmpty()) {

                            lines.add(
                                ChatLine(true, message)
                            )

                            input = ""
                            busy = true
                            status = "JASMIN IS THINKING"
                            voiceErrorMessage = ""

                            scope.launch {

                                val answer = chatRequest(message)

                                lines.add(
                                    ChatLine(false, answer)
                                )

                                if (
                                    voiceEnabled &&
                                    !answer.startsWith("Connection error")
                                ) {

                                    status = "GENERATING VOICE"

                                    val voiceError = speakRequest(
                                        context,
                                        answer
                                    )

                                    if (voiceError == null) {
                                        status = "VOICE COMPLETED"
                                        voiceErrorMessage = ""
                                    } else {
                                        status = "VOICE ERROR"
                                        voiceErrorMessage = voiceError
                                    }

                                } else {

                                    status = if (
                                        answer.startsWith("Connection error")
                                    ) {
                                        "BACKEND NOT CONNECTED"
                                    } else {
                                        "RESPONSE RECEIVED"
                                    }
                                }

                                busy = false
                            }
                        }
                    },
                    enabled = !busy && input.isNotBlank(),
                    modifier = Modifier.height(55.dp),
                    shape = RoundedCornerShape(15.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF087EBA)
                    ),
                    contentPadding = PaddingValues(
                        horizontal = 16.dp
                    )
                ) {

                    Text(
                        "➤",
                        fontSize = 22.sp,
                        color = Color.White
                    )
                }
            }
        }
    }
}

// GEMINI CHAT REQUEST

private suspend fun chatRequest(
    message: String
): String = withContext(Dispatchers.IO) {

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

        val escaped = message
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

        conn.outputStream.use {
            it.write(
                "{\"message\":\"$escaped\"}".toByteArray(Charsets.UTF_8)
            )
        }

        val responseCode = conn.responseCode

        val stream =
            if (responseCode in 200..299)
                conn.inputStream
            else
                conn.errorStream
                ?: throw Exception("HTTP $responseCode")

        val body = stream.bufferedReader().use {
            it.readText()
        }

        if (responseCode !in 200..299) {
            return@withContext "Connection error: HTTP $responseCode - $body"
        }

        Regex("\"reply\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(body)?.groupValues?.get(1)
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

// NATIVE ANDROID GOOGLE TEXT TO SPEECH

private suspend fun speakRequest(
    context: Context,
    text: String
): String? = withContext(Dispatchers.Main) {

    val initResult = CompletableDeferred<Int>()

    val engine = TextToSpeech(context.applicationContext) { result ->

        if (!initResult.isCompleted) {
            initResult.complete(result)
        }
    }

    try {

        val initStatus = withTimeout(15000) {
            initResult.await()
        }

        if (initStatus != TextToSpeech.SUCCESS) {
            return@withContext "Google Text-to-Speech initialization failed."
        }

        val bengaliText = text.any {
            it in '\u0980'..'\u09FF'
        }

        val hindiText = text.any {
            it in '\u0900'..'\u097F'
        }

        val preferredLocales = when {
            bengaliText -> listOf(
                Locale("bn", "IN"),
                Locale("en", "IN"),
                Locale.US
            )

            hindiText -> listOf(
                Locale("hi", "IN"),
                Locale("en", "IN"),
                Locale.US
            )

            else -> listOf(
                Locale("en", "IN"),
                Locale.US,
                Locale("bn", "IN")
            )
        }

        val selectedLocale = preferredLocales.firstOrNull {
            engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE
        }

        if (selectedLocale == null) {
            return@withContext "No supported voice language found. Install Google Speech Services voice data."
        }

        val languageResult = engine.setLanguage(selectedLocale)

        if (
            languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            return@withContext "Selected voice language is not installed."
        }

        engine.setSpeechRate(0.95f)
        engine.setPitch(1.05f)

        val speechResult = CompletableDeferred<String?>()
        val utteranceId = UUID.randomUUID().toString()

        engine.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {

                override fun onStart(utteranceId: String?) {
                }

                override fun onDone(utteranceId: String?) {
                    if (!speechResult.isCompleted) {
                        speechResult.complete(null)
                    }
                }

                override fun onError(utteranceId: String?) {
                    if (!speechResult.isCompleted) {
                        speechResult.complete(
                            "Google Text-to-Speech playback failed."
                        )
                    }
                }
            }
        )

        val speakStatus = engine.speak(
            text,
            TextToSpeech.QUEUE_FLUSH,
            Bundle(),
            utteranceId
        )

        if (speakStatus == TextToSpeech.ERROR) {
            return@withContext "Google Text-to-Speech could not start."
        }

        withTimeout(120000) {
            speechResult.await()
        }

    } catch (e: Exception) {

        "Voice error: ${e.message ?: "Text-to-Speech failed"}"

    } finally {

        engine.stop()
        engine.shutdown()
    }
}
