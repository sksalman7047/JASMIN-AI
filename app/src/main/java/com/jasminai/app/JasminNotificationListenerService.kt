package com.jasminai.app

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.app.Notification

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

        @Synchronized
        fun snapshot(): String = recentNotifications.toList().joinToString("\n")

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
    }

    override fun onListenerDisconnected() {
        connected = false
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
