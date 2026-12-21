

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

        const val ACTION_STOP =
            "com.jasminai.app.STOP_WAKE_SERVICE"

        const val EXTRA_START_VOICE =
            "com.jasminai.app.START_VOICE"

        private const val TAG = "JasminWakeService"
        private const val WAKE_THRESHOLD = 0.5f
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
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            )

            startWakeDetection()

        } catch (e: Exception) {
            Log.e(TAG, "Service error", e)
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

            detector?.start { score ->

                Log.d(TAG, "Wake word score: $score")

                if (!wakeDetected) {
                    updateScoreNotification(score)
                }

                if (score >= WAKE_THRESHOLD && !wakeDetected) {
                    wakeDetected = true
                    Log.d(TAG, "HEY JARVIS DETECTED: $score")
                    showWakeNotification(score)
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Wake detection failed", e)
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
            channel.description = "Jasmin voice assistant is listening"

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("JASMIN AI is listening")
            .setContentText("Say Hey Jarvis to activate Jasmin")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateScoreNotification(score: Float) {
        val scoreText = String.format(
            Locale.US,
            "Wake score: %.4f | Need: %.2f",
            score,
            WAKE_THRESHOLD
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("JASMIN AI is listening")
            .setContentText(scoreText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification)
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

        val scoreText = String.format(
            Locale.US,
            "Detection Score: %.4f",
            score
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Jasmin detected a wake word")
            .setContentText(scoreText)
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
