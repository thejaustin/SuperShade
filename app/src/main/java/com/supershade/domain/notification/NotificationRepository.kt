package com.supershade.domain.notification

import android.service.notification.StatusBarNotification
import com.supershade.domain.notification.model.ShadeCategory
import com.supershade.domain.notification.model.ShadeNotification
import com.supershade.domain.notification.model.toShadeNotification
import com.supershade.settings.ClassificationMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DismissedNotificationRecord(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val dismissedTime: Long = System.currentTimeMillis(),
    val category: ShadeCategory = ShadeCategory.All,
    val isClearable: Boolean = true,
    val channelId: String? = null,
    /** NotificationListenerService.REASON_* code, or 0 when unknown. */
    val removalReason: Int = 0,
)

data class SnoozeRecord(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val untilTimestamp: Long,
    val shadeNotification: ShadeNotification? = null,
)

class NotificationRepository(
    val adaptiveLoop: AdaptivePriorityLoop? = null,
    private val vault: com.supershade.domain.notification.vault.NotificationVault? = null,
) {

    companion object {
        /**
         * Packages for voice recorder and audio recording tools.
         * Their ongoing recording notifications are routed to the Media Card instead of the feed.
         */
        val VOICE_RECORDER_PACKAGES = setOf(
            "com.sec.android.app.voicenote",
            "com.samsung.android.voicenote",
            "com.samsung.android.app.voicerecorder",
            "com.samsung.android.voiceserviceplatform",
            "com.google.android.apps.recorder",
        )

        private val MEDIA_ONLY_PACKAGES = VOICE_RECORDER_PACKAGES

        /**
         * Returns true if [sbn] is an ongoing notification from a known media/recording app.
         */
        private fun isMediaOnlyNotification(sbn: android.service.notification.StatusBarNotification): Boolean {
            if (sbn.packageName !in MEDIA_ONLY_PACKAGES) return false
            val flags = sbn.notification?.flags ?: return false
            return (flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0
        }
    }

    private val categoryEngine = CategoryEngine()
    private var currentClassificationMode: ClassificationMode = ClassificationMode.ONE_UI
    private var currentAppOverrides: Map<String, ShadeCategory> = emptyMap()
    private val activeSbns = java.util.concurrent.ConcurrentHashMap<String, StatusBarNotification>()

    private val _notifications = MutableStateFlow<List<ShadeNotification>>(emptyList())
    val notifications: StateFlow<List<ShadeNotification>> = _notifications.asStateFlow()

    fun updateClassificationConfig(mode: ClassificationMode, overrides: Map<String, ShadeCategory>) {
        currentClassificationMode = mode
        currentAppOverrides = overrides
        _notifications.update { current ->
            val updated = current.map { note ->
                val sbn = activeSbns[note.key]
                val newCategory = if (sbn != null) {
                    categoryEngine.categorize(sbn, mode, overrides, adaptiveLoop)
                } else {
                    overrides[note.packageName] ?: note.category
                }
                note.copy(category = newCategory)
            }
            sortNotifications(updated)
        }
    }

    private val _dismissedHistory = MutableStateFlow<List<DismissedNotificationRecord>>(emptyList())
    val dismissedHistory: StateFlow<List<DismissedNotificationRecord>> = _dismissedHistory.asStateFlow()

    private val _voiceRecorderNotification = MutableStateFlow<ShadeNotification?>(null)
    val voiceRecorderNotification: StateFlow<ShadeNotification?> = _voiceRecorderNotification.asStateFlow()

    private val _newNotifications = MutableSharedFlow<ShadeNotification>(extraBufferCapacity = 16)
    val newNotifications: SharedFlow<ShadeNotification> = _newNotifications.asSharedFlow()

    // Pinned notifications: user-selected alerts anchored at top of feed, immune to Clear all
    private val _pinnedKeys = MutableStateFlow<Set<String>>(emptySet())
    val pinnedKeys: StateFlow<Set<String>> = _pinnedKeys.asStateFlow()

    // Accidental dismiss undo buffer (holds last user-dismissed notification for instant restore)
    private val _lastDismissed = MutableStateFlow<ShadeNotification?>(null)
    val lastDismissed: StateFlow<ShadeNotification?> = _lastDismissed.asStateFlow()

    // Smart Snoozed records
    private val _snoozedRecords = MutableStateFlow<List<SnoozeRecord>>(emptyList())
    val snoozedRecords: StateFlow<List<SnoozeRecord>> = _snoozedRecords.asStateFlow()

    // Set by NotificationCollector when the listener service is connected.
    var canceller: ((String) -> Unit)? = null
    var snoozer: ((String, Long) -> Unit)? = null
    var clearAller: (() -> Unit)? = null

    // key → timestamp when snooze expires; in-memory only, reset on service restart
    private val snoozedUntil = mutableMapOf<String, Long>()

    /** Keys saved as live in the Vault this boot, until the listener replay confirms them. */
    @Volatile private var vaultLiveKeys: Set<String> = emptySet()

    /**
     * Fills the shade from the Vault: pins, history, and (after a restart) the saved copies of
     * notifications Android dropped. Call once at startup, off the main thread.
     */
    fun restoreFromVault() {
        val snap = vault?.load() ?: return
        vaultLiveKeys = snap.liveKeys
        _pinnedKeys.update { it + snap.pinnedKeys }
        if (snap.history.isNotEmpty()) {
            _dismissedHistory.update { current -> (current + snap.history).distinctBy { it.key }.take(60) }
        }
        if (snap.restored.isNotEmpty()) {
            _notifications.update { current ->
                val fresh = snap.restored.filter { r -> current.none { it.key == r.key || it.sameContentAs(r) } }
                sortNotifications(current + fresh)
            }
        }
    }

    /** The listener replayed what is live: forget Vault rows removed while SuperShade wasn't running. */
    fun onListenerReplayed(activeKeys: Set<String>) {
        val saved = vaultLiveKeys
        vaultLiveKeys = emptySet()
        vault?.pruneLive(activeKeys, saved)
    }

    private fun ShadeNotification.sameContentAs(other: ShadeNotification) =
        packageName == other.packageName && title == other.title && text == other.text

    /** Kept through a restart: things the user would still want to see. */
    private fun ShadeNotification.isVaultable() =
        isClearable && !isOngoing && !isGroupSummary && packageName != "com.supershade" &&
            !packageName.startsWith("com.supershade.")

    fun saveHistoryToVault() {
        vault?.saveHistory(_dismissedHistory.value)
    }

    private fun sortNotifications(list: List<ShadeNotification>): List<ShadeNotification> {
        val pinned = _pinnedKeys.value
        return list.sortedWith(
            compareByDescending<ShadeNotification> { it.key in pinned }
                .thenByDescending { it.postTime }
        )
    }

    fun togglePin(key: String) {
        val willPin = key !in _pinnedKeys.value
        _pinnedKeys.update { current ->
            if (key in current) current - key else current + key
        }
        _notifications.update { sortNotifications(it) }
        vault?.setPinned(key, willPin)
        val note = _notifications.value.find { it.key == key }
        if (note != null) {
            adaptiveLoop?.recordInteraction(
                note.packageName,
                note.channelId,
                if (willPin) NotificationInteractionType.PIN else NotificationInteractionType.UNPIN,
            )
        }
    }

    fun isPinned(key: String): Boolean = key in _pinnedKeys.value

    fun snooze(key: String, delayMs: Long) {
        val until = System.currentTimeMillis() + delayMs
        snoozedUntil[key] = until
        val note = _notifications.value.find { it.key == key }
        if (note != null) {
            adaptiveLoop?.recordInteraction(
                note.packageName,
                note.channelId,
                NotificationInteractionType.SNOOZE,
            )
            val record = SnoozeRecord(
                key = key,
                packageName = note.packageName,
                title = note.title,
                text = note.text,
                untilTimestamp = until,
                shadeNotification = note,
            )
            _snoozedRecords.update { current ->
                listOf(record) + current.filter { it.key != key }
            }
        }
        snoozer?.invoke(key, delayMs)
        onNotificationRemoved(key)
    }

    fun unsnooze(key: String) {
        val record = _snoozedRecords.value.find { it.key == key }
        snoozedUntil.remove(key)
        _snoozedRecords.update { it.filter { r -> r.key != key } }
        if (record?.shadeNotification != null) {
            _notifications.update { current ->
                sortNotifications(listOf(record.shadeNotification) + current.filter { it.key != key })
            }
        } else {
            refresh()
        }
    }

    private fun isSnoozed(key: String): Boolean {
        val until = snoozedUntil[key] ?: return false
        return if (System.currentTimeMillis() < until) true
        else {
            snoozedUntil.remove(key)
            _snoozedRecords.update { it.filter { r -> r.key != key } }
            false
        }
    }

    fun undoLastDismiss() {
        val note = _lastDismissed.value ?: return
        _lastDismissed.value = null
        _dismissedHistory.update { current -> current.filter { it.key != note.key } }
        _notifications.update { current ->
            sortNotifications(listOf(note) + current.filter { it.key != note.key })
        }
    }

    fun clearLastDismissed() {
        _lastDismissed.value = null
    }

    fun refresh() {
        com.supershade.service.NotificationCollector.instance?.refreshNotifications()
    }

    fun onNotificationPosted(sbn: StatusBarNotification) {
        activeSbns[sbn.key] = sbn

        // Apps like Samsung Voice Recorder post an ongoing MediaStyle service notification
        // while also registering a MediaSession. Suppress them from the notification feed;
        // they are routed to the media card.
        if (isMediaOnlyNotification(sbn)) {
            val category = categoryEngine.categorize(sbn, currentClassificationMode, currentAppOverrides, adaptiveLoop)
            val shade = sbn.toShadeNotification(category)
            _voiceRecorderNotification.value = shade
            return
        }

        val category = categoryEngine.categorize(sbn, currentClassificationMode, currentAppOverrides, adaptiveLoop)
        val shade = sbn.toShadeNotification(category)

        if (shade.title.isBlank() && shade.text.isBlank()) return
        if (isSnoozed(shade.key)) return

        // Capture whether this key is genuinely new BEFORE updating the list.
        val isNew = _notifications.value.none { it.key == shade.key }

        if (shade.isVaultable()) vault?.save(shade, pinned = shade.key in _pinnedKeys.value)

        _notifications.update { current ->
            // The live notification replaces its restored copy, matched by key or content
            // (some apps repost after a restart under a new id).
            val without = current.filter {
                it.key != shade.key && !(it.isRestored && it.sameContentAs(shade))
            }
            // If this is a group summary and we already have child notifications for
            // this group, omit the summary — children carry all the visible content.
            if (shade.isGroupSummary && without.any {
                    it.packageName == shade.packageName &&
                    it.groupKey == shade.groupKey &&
                    !it.isGroupSummary
                }) {
                without
            } else {
                sortNotifications(listOf(shade) + without)
            }
        }

        // Only show a heads-up peek card for genuinely new, non-summary, non-ongoing notifications.
        // Updates to existing notifications or ongoing services shouldn't spam toasts.
        if (isNew && !shade.isGroupSummary && !shade.isOngoing && shade.packageName != "com.supershade") {
            _newNotifications.tryEmit(shade)
        }
    }

    fun onNotificationRemoved(key: String, reason: Int = 0) {
        activeSbns.remove(key)
        if (_voiceRecorderNotification.value?.key == key) {
            _voiceRecorderNotification.value = null
        }
        val removed = _notifications.value.find { it.key == key }
        // An app withdrawing a pinned notification (read elsewhere, say) doesn't take it away:
        // it stays as a restored copy until the user dismisses it.
        val appWithdrew = reason == android.service.notification.NotificationListenerService.REASON_APP_CANCEL ||
            reason == android.service.notification.NotificationListenerService.REASON_APP_CANCEL_ALL ||
            reason == android.service.notification.NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED
        if (removed != null && !removed.isRestored && appWithdrew && key in _pinnedKeys.value && removed.isVaultable()) {
            vault?.markRestored(key)
            _notifications.update { current ->
                current.map { if (it.key == key) it.copy(isRestored = true, actions = emptyList(), contentIntent = null) else it }
            }
            return
        }
        vault?.delete(key)
        if (removed != null && removed.packageName != "com.supershade") {
            val record = DismissedNotificationRecord(
                key = removed.key,
                packageName = removed.packageName,
                title = removed.title,
                text = removed.text,
                postTime = removed.postTime,
                dismissedTime = System.currentTimeMillis(),
                category = removed.category,
                isClearable = removed.isClearable,
                channelId = removed.channelId,
                removalReason = reason,
            )
            _dismissedHistory.update { current ->
                (listOf(record) + current.filter { it.key != key }).take(60)
            }
        }
        _notifications.update { current -> current.filter { it.key != key } }
    }

    fun cancelAndRemove(key: String) {
        val target = _notifications.value.find { it.key == key }
        if (target != null) {
            if (target.isClearable) {
                _lastDismissed.value = target
            }
            val elapsed = System.currentTimeMillis() - target.postTime
            val isFast = elapsed in 0..4000L
            adaptiveLoop?.recordInteraction(
                target.packageName,
                target.channelId,
                if (isFast) NotificationInteractionType.FAST_DISMISS else NotificationInteractionType.DISMISS,
            )
        }
        val cancel = canceller
        if (cancel == null) {
            android.util.Log.w("SuperShade/Repo", "Dismiss of $key while the notification listener is disconnected")
        }
        cancel?.invoke(key)
        onNotificationRemoved(key, android.service.notification.NotificationListenerService.REASON_CANCEL)
    }

    fun cancelAll() {
        val now = System.currentTimeMillis()
        val pinned = _pinnedKeys.value
        // Pinned and ongoing notifications are immune to Clear all
        val dismissible = _notifications.value.filter { it.isClearable && it.key !in pinned }
        val newRecords = dismissible.map { note ->
            DismissedNotificationRecord(
                key = note.key,
                packageName = note.packageName,
                title = note.title,
                text = note.text,
                postTime = note.postTime,
                dismissedTime = now,
                category = note.category,
                isClearable = note.isClearable,
                channelId = note.channelId,
            )
        }
        _dismissedHistory.update { current ->
            (newRecords + current).distinctBy { it.key }.take(60)
        }
        dismissible.forEach { note ->
            adaptiveLoop?.recordInteraction(note.packageName, note.channelId, NotificationInteractionType.CLEAR_ALL)
        }
        if (clearAller != null) {
            clearAller?.invoke()
        } else {
            dismissible.forEach { note -> canceller?.invoke(note.key) }
        }
        _notifications.update { current -> current.filter { !it.isClearable || it.key in pinned } }
        vault?.deleteAllExcept(pinned)
    }

    fun recordLaunch(note: ShadeNotification) {
        adaptiveLoop?.recordInteraction(
            note.packageName,
            note.channelId,
            NotificationInteractionType.CLICK,
        )
    }

    fun recordReply(note: ShadeNotification) {
        adaptiveLoop?.recordInteraction(
            note.packageName,
            note.channelId,
            NotificationInteractionType.REPLY,
        )
    }

    fun clearAll() {
        val pinned = _pinnedKeys.value
        _notifications.update { current -> current.filter { it.key in pinned } }
    }

    fun clearDismissedHistory() {
        _dismissedHistory.value = emptyList()
    }
}
