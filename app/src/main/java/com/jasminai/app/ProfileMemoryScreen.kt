package com.jasminai.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private suspend fun validateGeminiApiKey(apiKey: String): String? = withContext(Dispatchers.IO) {
    var connection: HttpURLConnection? = null
    try {
        val conn = URL("https://jasmin-ai-backend.onrender.com/api/validate-gemini-key").openConnection() as HttpURLConnection
        connection = conn
        conn.requestMethod = "POST"
        conn.connectTimeout = 12000
        conn.readTimeout = 25000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val payload = org.json.JSONObject().put("apiKey", apiKey).toString().toByteArray(Charsets.UTF_8)
        conn.outputStream.use { it.write(payload) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code in 200..299 && org.json.JSONObject(body).optBoolean("valid", false)) null
        else {
            val detail = try { org.json.JSONObject(body).optString("error") } catch (_: Exception) { "" }
            detail.ifBlank { "Google API Key যাচাই করা যায়নি। Key-টি আবার পরীক্ষা করো।" }
        }
    } catch (e: Exception) {
        "API Key যাচাই করতে পারিনি: ${e.message ?: "Backend connection failed"}"
    } finally { connection?.disconnect() }
}
private val ProfileCyan = Color(0xFFE2E6EB)
private val ProfileMuted = Color(0xFFA2A9B1)
private val ProfilePanel = Color(0xFF24282E)
@Composable
private fun RoxProfileGlyph(iconSize: Dp) {
    Canvas(Modifier.size(iconSize)) {
        val color = Color(0xFFE5E9ED)
        val stroke = (iconSize.value / 22f * 1.8f).dp.toPx()
        drawCircle(
            color = color,
            radius = size.minDimension * 0.13f,
            center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height * 0.27f),
            style = Stroke(width = stroke)
        )
        val shoulders = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.20f, size.height * 0.88f)
            cubicTo(size.width * 0.20f, size.height * 0.68f, size.width * 0.34f, size.height * 0.58f, size.width * 0.50f, size.height * 0.58f)
            cubicTo(size.width * 0.66f, size.height * 0.58f, size.width * 0.80f, size.height * 0.68f, size.width * 0.80f, size.height * 0.88f)
        }
        drawPath(
            shoulders,
            color,
            style = Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        )
    }
}


internal object JasminKeyVault {
    private const val PREFS = "jasmin_secure_vault"
    private const val ITERATIONS = 310000

    private fun getOrCreateDeviceKey(alias: String): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun saveOnDevice(context: Context, uid: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateDeviceKey("jasmin_api_key_$uid"))
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("api_key_$uid", packed).apply()
    }

    fun deleteOnDevice(context: Context, uid: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("api_key_$uid").apply()
        try { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("jasmin_api_key_$uid") } catch (_: Exception) { }
    }

    fun readFromDevice(context: Context, uid: String): String {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("api_key_$uid", null) ?: return ""
        val parts = packed.split(":", limit = 2)
        require(parts.size == 2) { "Stored API key data is invalid." }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateDeviceKey("jasmin_api_key_$uid"),
            GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun deriveBackupKey(password: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        return javax.crypto.spec.SecretKeySpec(bytes, "AES")
    }

    fun encryptForCloud(apiKey: String, password: String): Map<String, String> {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveBackupKey(password, salt))
        val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
        return mapOf(
            "ciphertext" to Base64.encodeToString(encrypted, Base64.NO_WRAP),
            "iv" to Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            "salt" to Base64.encodeToString(salt, Base64.NO_WRAP),
            "kdf" to "PBKDF2-HMAC-SHA256",
            "iterations" to ITERATIONS.toString(),
            "cipher" to "AES-256-GCM"
        )
    }

    fun decryptFromCloud(data: Map<String, Any>, password: String): String {
        val salt = Base64.decode(data["salt"] as? String ?: error("Backup salt is missing."), Base64.NO_WRAP)
        val iv = Base64.decode(data["iv"] as? String ?: error("Backup IV is missing."), Base64.NO_WRAP)
        val encrypted = Base64.decode(data["ciphertext"] as? String ?: error("Backup data is missing."), Base64.NO_WRAP)
        val iterations = (data["iterations"] as? String)?.toIntOrNull() ?: ITERATIONS
        require(iterations in 100000..1000000) { "Backup encryption settings are invalid." }
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        spec.clearPassword()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }
}

@Composable
internal fun ProfileMemoryScreen(
    voiceEnabled: Boolean,
    onVoiceToggle: () -> Unit,
    status: String,
    onMemorySaved: (String) -> Unit,
    onApiKeySaved: (String) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val user = FirebaseAuth.getInstance().currentUser
    val uid = user?.uid.orEmpty()
    val db = remember { FirebaseFirestore.getInstance() }
    val scope = rememberCoroutineScope()
    val userDoc = remember(uid) { if (uid.isNotBlank()) db.collection("users").document(uid) else null }

    var firstName by remember { mutableStateOf(user?.displayName?.substringBefore(" ") ?: "Salman") }
    var lastName by remember { mutableStateOf(user?.displayName?.substringAfter(" ", "") ?: "") }
    var gender by remember { mutableStateOf("Male") }
    var voice by remember { mutableStateOf("Female") }
    var voiceStyle by remember { mutableStateOf("Sweet") }
    var apiKey by remember { mutableStateOf("") }
    var showApiKey by remember { mutableStateOf(false) }
    var backupPassword by remember { mutableStateOf("") }
    var confirmBackupPassword by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var memoryText by remember { mutableStateOf("") }
    var memorySaving by remember { mutableStateOf(false) }
    var memoryMessage by remember { mutableStateOf("") }
    var profilePhoto by remember { mutableStateOf(user?.photoUrl?.toString().orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var validatingKey by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Saved to your account") }
    var hasCloudBackup by remember { mutableStateOf(false) }
    var backupEnabled by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            profilePhoto = uri.toString()
            message = "Photo selected on this device. Cloud photo upload is not configured yet."
        }
    }

    LaunchedEffect(uid) {
        if (uid.isNotBlank()) {
            try {
                apiKey = JasminKeyVault.readFromDevice(context, uid)
            } catch (_: Exception) {
                message = "Could not unlock the API key stored on this phone."
            }
            userDoc?.get()
                ?.addOnSuccessListener { snapshot ->
                    firstName = snapshot.getString("firstName") ?: firstName
                    lastName = snapshot.getString("lastName") ?: lastName
                    gender = snapshot.getString("gender") ?: gender
                    voice = snapshot.getString("voice") ?: voice
                    voiceStyle = snapshot.getString("voiceStyle") ?: voiceStyle
                    memoryText = snapshot.getString("memoryText") ?: ""
                    profilePhoto = snapshot.getString("profilePhoto") ?: profilePhoto
                }
            userDoc?.collection("secure")?.document("apiKeyBackup")?.get()
                ?.addOnSuccessListener { snapshot -> hasCloudBackup = snapshot.exists() }
        }
    }

    fun saveAllValidated() {
        if (uid.isBlank() || busy) {
            message = "Sign in with Google before saving."
            return
        }
        if (apiKey.isNotBlank() && backupEnabled && backupPassword.length < 8) {
            message = "Backup Password must be at least 8 characters."
            return
        }
        if (apiKey.isNotBlank() && backupEnabled && backupPassword != confirmBackupPassword) {
            message = "Backup Passwords do not match."
            return
        }
        val doc = userDoc ?: run { message = "Google account is not available."; return }
        busy = true
        message = "Saving securely..."
        try {
            if (apiKey.isNotBlank()) {
                JasminKeyVault.saveOnDevice(context, uid, apiKey.trim())
                onApiKeySaved(apiKey.trim())
            } else {
                JasminKeyVault.deleteOnDevice(context, uid)
                onApiKeySaved("")
            }
        } catch (e: Exception) {
            busy = false
            message = "Phone encryption failed: ${e.message ?: "unknown error"}"
            return
        }

        val profile = mapOf(
            "firstName" to firstName.trim(),
            "lastName" to lastName.trim(),
            "gender" to gender,
            "voice" to voice,
            "voiceStyle" to voiceStyle,
            "memoryText" to memoryText,
            "profilePhoto" to profilePhoto,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        doc.set(profile, SetOptions.merge())
            .addOnSuccessListener {
                onMemorySaved(memoryText)
                if (apiKey.isBlank() || !backupEnabled) {
                    busy = false
                    message = if (apiKey.isBlank()) "Profile and memory saved. Google API Key removed from this phone." else "Google API Key verified and saved securely on this phone."
                } else {
                    try {
                        val encryptedBackup = JasminKeyVault.encryptForCloud(apiKey.trim(), backupPassword)
                        doc.collection("secure").document("apiKeyBackup")
                            .set(encryptedBackup + mapOf("updatedAt" to FieldValue.serverTimestamp()))
                            .addOnSuccessListener {
                                busy = false
                                hasCloudBackup = true
                                backupPassword = ""
                                confirmBackupPassword = ""
                                message = "Profile saved. API Key encrypted on this phone and backed up to your account."
                            }
                            .addOnFailureListener { error ->
                                busy = false
                                message = "Profile saved locally, but cloud key backup failed: ${error.message}"
                            }
                    } catch (e: Exception) {
                        busy = false
                        message = "Cloud encryption failed: ${e.message}"
                    }
                }
            }
            .addOnFailureListener { error ->
                busy = false
                message = "Account save failed: ${error.message}"
            }
    }

    fun saveAll() {
        if (uid.isBlank() || busy || validatingKey) {
            message = "Sign in with Google before saving."
            return
        }
        if (apiKey.isBlank()) { saveAllValidated(); return }
        if (backupEnabled && backupPassword.length < 8) { message = "Backup Password must be at least 8 characters."; return }
        if (backupEnabled && backupPassword != confirmBackupPassword) { message = "Backup Passwords do not match."; return }
        validatingKey = true
        message = "Checking Google API Key..."
        scope.launch {
            val validationError = validateGeminiApiKey(apiKey.trim())
            validatingKey = false
            if (validationError != null) message = validationError
            else { message = "Google API Key verified."; saveAllValidated() }
        }
    }

    fun saveMemoryOnly() {
        if (uid.isBlank()) {
            memoryMessage = "Sign in with Google before saving memory."
            return
        }
        if (memorySaving) return
        val doc = userDoc ?: run {
            memoryMessage = "Google account is not available."
            return
        }
        memorySaving = true
        memoryMessage = "Saving memory..."
        doc.set(
            mapOf(
                "memoryText" to memoryText.trim(),
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
            .addOnSuccessListener {
                memorySaving = false
                memoryText = memoryText.trim()
                onMemorySaved(memoryText)
                memoryMessage = "Memory saved to your Google account."
            }
            .addOnFailureListener { error ->
                memorySaving = false
                memoryMessage = "Memory save failed: ${error.message ?: "Unknown error"}"
            }
    }

    fun restoreKey() {
        if (uid.isBlank() || backupPassword.length < 8 || busy) {
            message = "Enter the Backup Password used when saving the key."
            return
        }
        val doc = userDoc ?: run { message = "Google account is not available."; return }
        busy = true
        message = "Restoring encrypted backup..."
        doc.collection("secure").document("apiKeyBackup").get()
            .addOnSuccessListener { snapshot ->
                if (!snapshot.exists()) {
                    busy = false
                    message = "No API Key backup found in this account."
                    return@addOnSuccessListener
                }
                try {
                    val restored = JasminKeyVault.decryptFromCloud(snapshot.data ?: emptyMap(), backupPassword)
                    scope.launch {
                        val validationError = validateGeminiApiKey(restored)
                        if (validationError != null) { busy = false; message = validationError }
                        else {
                            JasminKeyVault.saveOnDevice(context, uid, restored)
                            apiKey = restored
                            onApiKeySaved(restored)
                            backupPassword = ""
                            busy = false
                            message = "API Key verified, restored and encrypted on this phone."
                        }
                    }
                } catch (_: Exception) {
                    busy = false
                    message = "Restore failed. Check the Backup Password."
                }
            }
            .addOnFailureListener { error ->
                busy = false
                message = "Could not read cloud backup: ${error.message}"
            }
    }

    fun previewVoiceSample(style: String) {
        if (apiKey.isBlank()) { message = "Save your Google API Key before testing the voice."; return }
        try {
            lateinit var engine: TextToSpeech
            engine = TextToSpeech(context) { result ->
                if (result == TextToSpeech.SUCCESS) {
                    engine.language = Locale.US
                    val genderPitch = if (voice == "Female") 1.06f else 0.88f
                    val stylePitch = when (style) {
                        "Sweet" -> 1.12f
                        "Playful" -> 1.18f
                        else -> 1.0f
                    }
                    engine.setPitch(genderPitch * stylePitch)
                    engine.setSpeechRate(
                        when (style) {
                            "Sweet" -> 0.90f
                            "Playful" -> 1.08f
                            else -> 0.98f
                        }
                    )
                    engine.speak(
                        "Hello, I am Jasmin. How can I help you?",
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "JASMIN_PROFILE_VOICE_PREVIEW"
                    )
                }
            }
        } catch (e: Exception) {
            message = "Voice preview is not available: ${e.message ?: "TTS error"}"
        }
    }

    Column(
        Modifier.fillMaxSize().background(
            androidx.compose.ui.graphics.Brush.verticalGradient(
                listOf(Color(0xFF24282D), Color(0xFF171A1E), Color(0xFF080A0C))
            )
        )
    ) {
        Row(
            Modifier.fillMaxWidth()
                .border(1.dp, Color(0xFF3C4249))
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(40.dp).background(Color(0xFF41464D), CircleShape)
                    .border(1.dp, Color(0xFF767E88), CircleShape),
                contentAlignment = Alignment.Center
            ) { RoxProfileGlyph(21.dp) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Profile & Memory", color = Color(0xFFF0F2F4), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("Saved to your account", color = ProfileMuted, fontSize = 11.sp)
            }
            Box(
                Modifier.size(38.dp).background(Color(0xFF343940), CircleShape)
                    .border(1.dp, Color(0xFF68717A), CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) { Text("×", color = Color(0xFFE9EDF1), fontSize = 24.sp) }
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp)
        ) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(82.dp)
                        .background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(Color(0xFF686E76), Color(0xFF3A3F46))
                            ),
                            CircleShape
                        )
                        .border(1.dp, Color(0xFF959DA6), CircleShape),
                    contentAlignment = Alignment.Center
                ) { RoxProfileGlyph(42.dp) }
                TextButton(onClick = { photoPicker.launch("image/*") }) {
                    Text("Tap to choose profile photo", color = ProfileMuted)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("First Name", color = Color(0xFFE3E6EA), fontSize = 12.sp)
                    Spacer(Modifier.height(5.dp))
                    OutlinedTextField(
                        value = firstName,
                        onValueChange = { firstName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("First name") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF929BA5),
                            unfocusedBorderColor = Color(0xFF525A63),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text("Last Name", color = Color(0xFFE3E6EA), fontSize = 12.sp)
                    Spacer(Modifier.height(5.dp))
                    OutlinedTextField(
                        value = lastName,
                        onValueChange = { lastName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("e.g. Carter") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF929BA5),
                            unfocusedBorderColor = Color(0xFF525A63),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("♩  Voice: $voice", color = Color(0xFFE3E6EA), fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("Leda", color = ProfileMuted, fontSize = 11.sp)
                }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp))
                        .background(Color(0xFF343940)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf("Male", "Female").forEach { option ->
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                                .background(if (voice == option) Color(0xFF777E87) else Color.Transparent)
                                .clickable { voice = option }.padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(option, color = if (voice == option) Color.White else Color(0xFFB8BEC6), fontSize = 13.sp)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    listOf("Classic", "Sweet", "Playful").forEach { option ->
                        val selected = voiceStyle == option
                        Row(
                            Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                                .background(if (selected) Color(0xFF214A40) else Color(0xFF343940))
                                .border(1.dp, if (selected) Color(0xFF44C49C) else Color(0xFF555D66), RoundedCornerShape(11.dp))
                                .clickable {
                                    voiceStyle = option
                                    previewVoiceSample(option)
                                }
                                .padding(horizontal = 8.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(option, color = if (selected) Color(0xFF8BE0C3) else Color(0xFFD0D5DA), fontSize = 11.sp)
                            Text("▶", color = if (selected) Color(0xFF8BE0C3) else Color(0xFFB2BAC3), fontSize = 10.sp)
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("⚿  API Key", color = Color(0xFFE3E6EA), fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("Required", color = ProfileMuted, fontSize = 11.sp)
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Enter your API key") },
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showApiKey = !showApiKey }) {
                            Text(if (showApiKey) "Hide" else "Show", color = ProfileMuted)
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF929BA5),
                        unfocusedBorderColor = Color(0xFF525A63),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    )
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                        } catch (_: Exception) { message = "Could not open API key page." }
                    }) { Text("Get a free key", color = ProfileMuted, fontSize = 10.sp) }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        apiKey = ""
                        message = "API key cleared from the form. Press Save to remove it from this device."
                    }) { Text("Clear key", color = ProfileMuted, fontSize = 10.sp) }
                }

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Back up key to my account", color = Color(0xFFE3E6EA), fontSize = 12.sp)
                        Text("Encrypted backup. Password required to restore.", color = ProfileMuted, fontSize = 10.sp)
                    }
                    Switch(checked = backupEnabled, onCheckedChange = { backupEnabled = it })
                }
                if (backupEnabled) {
                    OutlinedTextField(
                        value = backupPassword,
                        onValueChange = { backupPassword = it },
                        label = { Text("Backup password (8+ characters)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(if (showPassword) "Hide" else "Show")
                            }
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF929BA5),
                            unfocusedBorderColor = Color(0xFF525A63),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )
                    OutlinedTextField(
                        value = confirmBackupPassword,
                        onValueChange = { confirmBackupPassword = it },
                        label = { Text("Confirm backup password") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF929BA5),
                            unfocusedBorderColor = Color(0xFF525A63),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        )
                    )
                }
                Text(
                    if (hasCloudBackup) "Backed up to your account" else "No cloud backup yet",
                    color = ProfileMuted,
                    fontSize = 10.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { saveAll() },
                        enabled = !busy && !validatingKey,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD5DBE2), contentColor = Color(0xFF171B20))
                    ) { Text(if (validatingKey) "Checking..." else if (busy) "Saving..." else "Save") }
                    OutlinedButton(onClick = { restoreKey() }, enabled = !busy && hasCloudBackup, modifier = Modifier.weight(1f)) {
                        Text("Restore", color = Color(0xFFDDE2E7))
                    }
                }
                Text(message, color = if (message.contains("failed", true) || message.contains("error", true)) Color(0xFFFF8585) else ProfileCyan, fontSize = 11.sp)
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("♧  Memory", color = Color(0xFFE3E6EA), fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("Always remembered", color = ProfileMuted, fontSize = 10.sp)
                }
                OutlinedTextField(
                    value = memoryText,
                    onValueChange = { memoryText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 5,
                    placeholder = { Text("Add information you want Jasmin to remember...") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF929BA5),
                        unfocusedBorderColor = Color(0xFF525A63),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    )
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Private memory for this account", color = ProfileMuted, fontSize = 10.sp, modifier = Modifier.weight(1f))
                    Button(
                        onClick = { saveMemoryOnly() },
                        enabled = !memorySaving,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD5DBE2), contentColor = Color(0xFF171B20))
                    ) { Text(if (memorySaving) "Saving..." else "Save") }
                }
                if (memoryMessage.isNotBlank()) {
                    Text(memoryMessage, color = if (memoryMessage.contains("failed", true)) Color(0xFFFF8585) else ProfileCyan, fontSize = 11.sp)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Created by Salman · JASMIN AI Developer", color = ProfileMuted, fontSize = 11.sp)
                Text("SYSTEM STATUS", color = ProfileMuted, fontSize = 9.sp, letterSpacing = 1.2.sp)
                Text(status, color = Color(0xFFE1E5EA), fontSize = 11.sp)
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Permissions", color = Color(0xFFDDE2E7)) }
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("App settings", color = Color(0xFFDDE2E7)) }
                TextButton(onClick = { message = "Report: contact the JASMIN AI developer with the issue details." }) {
                    Text("Report a problem", color = ProfileMuted)
                }
            }
        }
    }
}
