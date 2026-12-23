package com.jasminai.app

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaSessionManager

object JasminMediaActions {
    fun perform(context: Context, action: String): Boolean {
        val service = JasminNotificationListenerService.activeInstance ?: return false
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
}
