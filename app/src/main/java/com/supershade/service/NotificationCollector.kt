package com.supershade.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.supershade.domain.notification.NotificationRepository
import org.koin.android.ext.android.inject

/**
 * Listens for posted/removed notifications from the system and forwards them
 * to [NotificationRepository], which owns the authoritative in-memory list.
 *
 * The service must be enabled by the user via Settings → Notification Access.
 * Once connected, [onListenerConnected] replays all currently active notifications
 * so the shade starts fully populated.
 */
class NotificationCollector : NotificationListenerService() {

    companion object {
        private const val TAG = "SuperShade/NLS"
        @Volatile var instance: NotificationCollector? = null
            private set
    }

    private val repository: NotificationRepository by inject()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        repository.onNotificationPosted(sbn)
    }

    /**
     * The 3-argument form carries why the notification went away (user dismiss, app cancel,
     * snooze, and so on). The Vault needs that to tell "the app withdrew this" apart from
     * "the user cleared it". Overriding this one means the shorter overloads aren't called.
     */
    override fun onNotificationRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        repository.onNotificationRemoved(sbn.key, reason)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        repository.canceller = { key ->
            try {
                cancelNotification(key)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "cancelNotification failed for $key", e)
            }
        }
        repository.snoozer = { key, durationMs ->
            try {
                snoozeNotification(key, durationMs)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "snoozeNotification failed for $key", e)
            }
        }
        repository.clearAller = {
            try {
                cancelAllNotifications()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "cancelAllNotifications failed", e)
            }
        }
        refreshNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
        repository.canceller = null
        repository.snoozer = null
        repository.clearAller = null
    }

    fun refreshNotifications() {
        try {
            val current = activeNotifications ?: return
            current.forEach { repository.onNotificationPosted(it) }
            repository.onListenerReplayed(current.map { it.key }.toSet())
        } catch (_: Exception) {}
    }
}
