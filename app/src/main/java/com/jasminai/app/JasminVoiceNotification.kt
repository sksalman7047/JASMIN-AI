package com.jasminai.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

object JasminVoiceNotification {
    const val ACTION_MUTE = "com.jasminai.app.VOICE_MUTE"
    const val ACTION_END = "com.jasminai.app.VOICE_END"
    private const val CHANNEL = "jasmin_voice_controls"
    const val NOTIFICATION_ID = 2101

    @Volatile var onAction: ((String) -> Unit)? = null

    fun build(context: Context, muted: Boolean): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Jasmin voice controls", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Controls for the active Jasmin voice session" }
            )
        }
        fun actionIntent(action: String, request: Int): PendingIntent {
            val intent = Intent(context, JasminLiveMicService::class.java).setAction(action)
            return PendingIntent.getService(
                context, request, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL)
        } else {
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JASMIN AI · Voice active")
            .setContentText(if (muted) "Microphone muted" else "Jasmin is listening")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_lock_silent_mode,
                if (muted) "Unmute" else "Mute",
                actionIntent(ACTION_MUTE, 2102)
            ).build())
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "End",
                actionIntent(ACTION_END, 2103)
            ).build())
            .build()
        return notification
    }

    fun show(context: Context, muted: Boolean) {
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(context, muted))
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }
}

class JasminVoiceActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == JasminVoiceNotification.ACTION_MUTE ||
            action == JasminVoiceNotification.ACTION_END
        ) JasminVoiceNotification.onAction?.invoke(action)
    }
}
