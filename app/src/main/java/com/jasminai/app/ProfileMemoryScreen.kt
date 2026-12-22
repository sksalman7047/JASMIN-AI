package com.jasminai.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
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

private val ProfileCyan = Color(0xFF42E8FF)
private val ProfileMuted = Color(0xFF89A9C5)
private val ProfilePanel = Color(0xFF0A1B30)

private object JasminKeyVault {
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
    onMemorySaved: (String) -> Unit
) {
    val context = LocalContext.current
    val user = FirebaseAuth.getInstance().currentUser
    val uid = user?.uid.orEmpty()
    val db = remember { FirebaseFirestore.getInstance() }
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
    var message by remember { mutableStateOf("Saved to your account") }
    var hasCloudBackup by remember { mutableStateOf(false) }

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

    fun saveAll() {
        if (uid.isBlank() || busy) {
            message = "Sign in with Google before saving."
            return
        }
        if (apiKey.isNotBlank() && backupPassword.isNotBlank() && backupPassword.length < 8) {
            message = "Backup Password must be at least 8 characters."
            return
        }
        if (apiKey.isNotBlank() && backupPassword.isNotBlank() && backupPassword != confirmBackupPassword) {
            message = "Backup Passwords do not match."
            return
        }
        val doc = userDoc ?: run { message = "Google account is not available."; return }
        busy = true
        message = "Saving securely..."
        try {
            if (apiKey.isNotBlank()) JasminKeyVault.saveOnDevice(context, uid, apiKey.trim())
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
                if (apiKey.isBlank() || backupPassword.isBlank()) {
                    busy = false
                    message = "Profile and memory saved to your account."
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
                    JasminKeyVault.saveOnDevice(context, uid, restored)
                    apiKey = restored
                    backupPassword = ""
                    busy = false
                    message = "API Key restored and encrypted on this phone."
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

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("PROFILE & MEMORY", color = ProfileCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Text("Saved to your account", color = ProfileMuted, fontSize = 11.sp)

        Surface(color = ProfilePanel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(76.dp).background(Color(0xFF103B61), CircleShape).border(2.dp, ProfileCyan, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("✿", color = ProfileCyan, fontSize = 40.sp)
                }
                TextButton(onClick = { photoPicker.launch("image/*") }) {
                    Text("Tap to choose profile photo", color = ProfileCyan)
                }
                OutlinedTextField(value = firstName, onValueChange = { firstName = it }, label = { Text("First Name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = lastName, onValueChange = { lastName = it }, label = { Text("Last Name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                Text("Gender", color = Color.White, modifier = Modifier.align(Alignment.Start))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf("Male", "Female").forEach { option ->
                        FilterChip(selected = gender == option, onClick = { gender = option }, label = { Text(option) })
                    }
                }
            }
        }

        Surface(color = ProfilePanel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("VOICE", color = ProfileCyan, fontWeight = FontWeight.Bold)
                Text("Voice replies", color = Color.White)
                Switch(checked = voiceEnabled, onCheckedChange = { onVoiceToggle() })
                Text("Voice", color = ProfileMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Female", "Male").forEach { option ->
                        FilterChip(selected = voice == option, onClick = { voice = option }, label = { Text(option) })
                    }
                }
                Text("Voice style", color = ProfileMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("Classic", "Sweet", "Playful", "Leda").forEach { option ->
                        FilterChip(selected = voiceStyle == option, onClick = { voiceStyle = option }, label = { Text(option, fontSize = 10.sp) })
                    }
                }
            }
        }

        Surface(color = ProfilePanel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("GOOGLE AI STUDIO API KEY", color = ProfileCyan, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Required") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { showApiKey = !showApiKey }) { Text(if (showApiKey) "Hide" else "Show") } }
                )
                OutlinedTextField(
                    value = backupPassword,
                    onValueChange = { backupPassword = it },
                    label = { Text("Backup Password (minimum 8 characters)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } }
                )
                OutlinedTextField(
                    value = confirmBackupPassword,
                    onValueChange = { confirmBackupPassword = it },
                    label = { Text("Confirm Backup Password") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                Text("The password is never saved. You need it to restore the encrypted backup. This saved key is not yet connected to replace the backend AI key.", color = ProfileMuted, fontSize = 11.sp)
                Text(
                    if (hasCloudBackup) "Backed up to your account" else "No cloud backup yet",
                    color = if (hasCloudBackup) ProfileCyan else ProfileMuted,
                    fontSize = 11.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            message = "Save button tapped. Checking account..."
                            saveAll()
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (busy) "Please wait..." else "Save")
                    }
                    OutlinedButton(onClick = { restoreKey() }, enabled = !busy && hasCloudBackup, modifier = Modifier.weight(1f)) {
                        Text("Restore")
                    }
                }
                Text(
                    message,
                    color = if (message.contains("failed", ignoreCase = true) ||
                        message.contains("error", ignoreCase = true)) Color(0xFFFF8585) else ProfileCyan,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Surface(color = ProfilePanel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ALWAYS REMEMBERED", color = ProfileCyan, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = memoryText,
                    onValueChange = { memoryText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                    placeholder = { Text("Add facts you want Jasmin to remember...") }
                )
                Text("Save this memory separately. API backup password is not required.", color = ProfileMuted, fontSize = 11.sp)
                Button(
                    onClick = { saveMemoryOnly() },
                    enabled = !memorySaving,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (memorySaving) "Saving..." else "Save Memory")
                }
                if (memoryMessage.isNotBlank()) {
                    Text(
                        memoryMessage,
                        color = if (memoryMessage.contains("failed", ignoreCase = true)) Color(0xFFFF8585) else ProfileCyan,
                        fontSize = 12.sp
                    )
                }
            }
        }

        Surface(color = ProfilePanel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("CREATED BY SALMAN", color = ProfileCyan, fontWeight = FontWeight.Bold)
                Text("JASMIN AI Developer", color = Color.White, fontSize = 12.sp)
                Text("SYSTEM STATUS", color = ProfileMuted, fontSize = 10.sp)
                Text(status, color = Color.White, fontSize = 12.sp)
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Permissions") }
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Settings") }
                TextButton(onClick = { message = "Report: contact the JASMIN AI developer with the issue details." }) {
                    Text("Report", color = ProfileMuted)
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}
