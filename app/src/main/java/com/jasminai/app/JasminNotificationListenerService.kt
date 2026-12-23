package com.jasminai.app

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.session.MediaSessionManager

/**
 * Read-only notification access for user-requested summaries.
 * No notification is replied to, dismissed, or modified.
 */
class JasminNotificationListenerService : NotificationListenerService() {

    companion object {
        @Volatile
        var connected: Boolean = false
            private set

        private val recentNotifications = ArrayDeque<String>()
        @Volatile var activeInstance: JasminNotificationListenerService? = null
            private set

        @Synchronized
        fun snapshot(): String = recentNotifications.toList().joinToString("\n")

        fun performMediaAction(context: Context, action: String): Boolean {
            val service = activeInstance ?: return false
            return try {
                val manager = service.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val sessions = manager.getActiveSessions(
                    ComponentName(service, JasminNotificationListenerService::class.java)
                )
                val controller = sessions.firstOrNull { it.playbackState != null }
                    ?: sessions.firstOrNull()
                    ?: return false
                when (action) {
                    "play" -> controller.transportControls.play()
                    "pause" -> controller.transportControls.pause()
                    "next" -> controller.transportControls.skipToNext()
                    "previous" -> controller.transportControls.skipToPrevious()
                    else -> return false
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @Synchronized
        private fun addNotification(value: String) {
            if (value.isBlank()) return
            recentNotifications.addFirst(value.take(700))
            while (recentNotifications.size > 20) recentNotifications.removeLast()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        activeInstance = this
    }

    override fun onListenerDisconnected() {
        connected = false
        if (activeInstance === this) activeInstance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        addNotification("${sbn.packageName}: ${title.take(160)} — ${text.take(480)}")
    }
}
