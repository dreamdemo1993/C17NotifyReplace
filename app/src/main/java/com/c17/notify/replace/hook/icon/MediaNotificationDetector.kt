package com.c17.notify.replace.hook.icon

import android.app.Notification
import android.content.Context
import android.media.session.MediaSessionManager
import java.lang.reflect.Method

/**
 * Detects media notifications with the host's own definition rather than only the extras key.
 *
 * ColorOS 16+ media notifications do not always carry `EXTRA_MEDIA_SESSION` and often arrive as
 * plain `CATEGORY_TRANSPORT` rows without it; the AOSP `Notification.isMediaNotification()` helper
 * and the active `MediaSessionManager` list are what the stock code itself consults, so using the
 * same three checks avoids misclassifying a media player as an ordinary notification (and vice
 * versa, which used to leave media rows with the raw app icon while other rows were themed).
 */
internal object MediaNotificationDetector {

    @Volatile
    private var aospMethodResolved = false

    @Volatile
    private var aospMethod: Method? = null

    fun isMediaNotificationAosp(notification: Notification?): Boolean {
        if (notification == null) return false
        val method = resolveAospMethod(notification)
        if (method == null) return false
        return try {
            method.invoke(notification) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveAospMethod(notification: Notification): Method? {
        if (!aospMethodResolved) {
            synchronized(this) {
                if (!aospMethodResolved) {
                    aospMethod = runCatching {
                        notification.javaClass.getMethod("isMediaNotification")
                    }.getOrNull() ?: runCatching {
                        Notification::class.java.getMethod("isMediaNotification")
                    }.getOrNull()
                    aospMethodResolved = true
                }
            }
        }
        return aospMethod
    }

    /**
     * True when [packageName] owns an active media session and [notification] carries a content
     * view — the same heuristic AOSP uses to recognise the media player notification.
     */
    fun hasActiveMediaSession(
        context: Context,
        packageName: String?,
        notification: Notification,
    ): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (notification.contentView == null) return false
        val manager = try {
            context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        } catch (_: Throwable) {
            null
        } ?: return false
        val sessions = try {
            manager.getActiveSessions(null)
        } catch (_: Throwable) {
            null
        } ?: return false
        return sessions.any { controller ->
            controller?.packageName == packageName
        }
    }
}
