

package com.jasminai.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.openwakeword.OpenWakeWord
import java.util.Locale

class JasminWakeService : Service() {

    companion object {
        const val CHANNEL_ID = "jasmin_wake_channel"
        const val NOTIFICATION_ID = 1001
        const val WAKE_NOTIFICATION_ID = 1002

        const val ACTION_STOP = "com.jasminai.app.STOP_WAKE_SERVICE"
        const val EXTRA_START_VOICE = "com.jasminai.app.START_VOICE"

        private const val TAG = "JasminWakeService"
        private const val WAKE_THRESHOLD = 0.3f
    }

    private var detector: OpenWakeWord? = null
    private var wakeDetected = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_STOP) {
            detector?.stop()
            detector?.release()
            detector = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            showStatus("ERROR: Microphone permission missing")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification("Starting wake word model...")
            )

            startWakeDetection()

        } catch (e: Exception) {
            Log.e(TAG, "Service error", e)
            showStatus("SERVICE ERROR: ${e.message}")
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startWakeDetection() {
        if (detector != null) return

        try {
            detector = OpenWakeWord.Builder(this)
                .setModel(OpenWakeWord.BuiltInModel.HEY_JARVIS)
                .setThreshold(WAKE_THRESHOLD)
                .build()

            showStatus("Model created. Starting microphone...")

            detector?.start(
                { score ->
                    Log.d(TAG, "Wake detected: $score")

                    if (!wakeDetected) {
                        wakeDetected = true
                        val launched =
                            JasminAccessibilityService.instance
                                ?.launchJasminVoice() == true
                        if (!launched) {
                            showWakeNotification(score)
                        }
                    }
                },
                { score ->
                    updateScoreNotification(score)
                }
            )

            Log.d(TAG, "Detector start requested")

        } catch (e: Exception) {
            Log.e(TAG, "Wake detection failed", e)
            showStatus("MODEL ERROR: ${e.message}")
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Jasmin Voice Listening",
                NotificationManager.IMPORTANCE_LOW
            )

            channel.description = "Jasmin wake word live score"
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                Notification.Builder(this)
            }

        return builder
            .setContentTitle("JASMIN AI Wake Detection")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun showStatus(message: String) {
        Log.d(TAG, message)

        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun updateScoreNotification(score: Float) {
        val scoreText = String.format(
            Locale.US,
            "Live score: %.4f | Threshold: %.2f",
            score,
            WAKE_THRESHOLD
        )

        Log.d(TAG, scoreText)

        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(scoreText))
    }

    private fun showWakeNotification(score: Float) {

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP

            putExtra(EXTRA_START_VOICE, true)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            2001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Jasmin detected Hey Jarvis!")
            .setContentText("Detection score: $score")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        getSystemService(NotificationManager::class.java)
            .notify(WAKE_NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        detector?.stop()
        detector?.release()
        detector = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
