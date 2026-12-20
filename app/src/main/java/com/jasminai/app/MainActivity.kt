package com.jasminai.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

private data class ChatLine(val fromUser: Boolean, val text: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { JasminScreen() }
    }
}

@Composable
private fun JasminScreen() {
    val lines = remember { mutableStateListOf(ChatLine(false, "Hello! I'm Jasmin. How can I help you?")) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("ONLINE UI • BACKEND NOT VERIFIED") }
    val scope = rememberCoroutineScope()
    val bg = Brush.verticalGradient(listOf(Color(0xFF06152B), Color(0xFF020711)))

    MaterialTheme {
        Column(Modifier.fillMaxSize().background(bg).padding(18.dp)) {
            Text("JASMIN AI", color = Color(0xFF70DFFF), fontSize = 25.sp)
            Text("YOUR PERSONAL AI COMPANION", color = Color(0xFF8AAFC7), fontSize = 10.sp)
            Spacer(Modifier.height(24.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("✧", color = Color(0xFF42DFFF), fontSize = 76.sp)
            }
            Text(status, color = Color(0xFF7C9DB8), fontSize = 10.sp)
            Spacer(Modifier.height(12.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(lines) { line ->
                    Surface(
                        color = if (line.fromUser) Color(0xFF123B5B) else Color(0xFF0B2036),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(line.text, color = Color(0xFFE4F7FF), modifier = Modifier.padding(13.dp))
                    }
                }
            }
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Message Jasmin…") },
                enabled = !busy,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFF38CFFF), unfocusedBorderColor = Color(0xFF31536D)
                )
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val message = input.trim()
                    if (message.isNotEmpty()) {
                        lines.add(ChatLine(true, message)); input = ""; busy = true
                        scope.launch {
                            val answer = chatRequest(message)
                            lines.add(ChatLine(false, answer))
                            status = if (answer.startsWith("Connection error")) "BACKEND CONNECTION ERROR" else "RESPONSE RECEIVED"
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF087EBA))
            ) { Text(if (busy) "THINKING…" else "SEND") }
        }
    }
}

private suspend fun chatRequest(message: String): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    try {
        val url = URL("${BuildConfig.JASMIN_API_BASE_URL.trimEnd('/')}/api/chat")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15000; readTimeout = 60000
            doOutput = true; setRequestProperty("Content-Type", "application/json")
        }
        val escaped = message.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        connection.outputStream.use { it.write("{\"message\":\"$escaped\"}".toByteArray()) }
        val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
        val body = stream.bufferedReader().use { it.readText() }
        connection.disconnect()
        Regex("\"reply\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(body)?.groupValues?.get(1)
            ?.replace("\\n", "\n")?.replace("\\\"", "\"")?.replace("\\\\", "\\")
            ?: "Connection error: $body"
    } catch (e: Exception) {
        "Connection error: ${e.message ?: "Cannot reach backend"}"
    }
}
