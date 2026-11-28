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

    /**
     * Plus: when each notification takes its place in the list. An app re-posting a notification
     * (a step counter, a download, music) refreshes its post time every time, which used to throw
     * it to the top and re-animate the whole list. It now keeps its place; only a new notification,
     * or a non-ongoing one with new words, moves up.
     */
    private val sortTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun sortNotifications(list: List<ShadeNotification>): List<ShadeNotification> {
        val pinned = _pinnedKeys.value
        return list.sortedWith(
            compareByDescending<ShadeNotification> { it.key in pinned }
                .thenByDescending { sortTimes[it.key] ?: it.postTime }
        )
    }

    /** Whether [other] would look the same in the shade: nothing there to redraw. */
    private fun ShadeNotification.looksSameAs(other: ShadeNotification): Boolean =
        title == other.title &&
            text == other.text &&
            subText == other.subText &&
            category == other.category &&
            isGroupSummary == other.isGroupSummary &&
            groupKey == other.groupKey &&
            isClearable == other.isClearable &&
            isOngoing == other.isOngoing &&
            isConversation == other.isConversation &&
            conversationTitle == other.conversationTitle &&
            progress == other.progress &&
            progressMax == other.progressMax &&
            isProgressIndeterminate == other.isProgressIndeterminate &&
            channelId == other.channelId &&
            otpCode == other.otpCode &&
            isVipAlert == other.isVipAlert &&
            (largeIcon == null) == (other.largeIcon == null) &&
            (picture == null) == (other.picture == null) &&
            actions.map { it.label } == other.actions.map { it.label }

    fun togglePin(key: String) {
        val willPin = key !in _pinnedKeys.value
        _pinnedKeys.update { current ->
            if (key in current) current - key else current + key
        }
        _notifications.update { sortNotifications(it) }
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
        val existing = _notifications.value.firstOrNull { it.key == shade.key }
        val isNew = existing == null

        // Plus: a notification already in the list is updated where it stands. It moves to the top
        // only when it is new, or (not being an ongoing one, or a progress bar) says something new.
        val moveUp = existing == null ||
            (!shade.isOngoing && shade.progressMax == 0 && (existing.title != shade.title || existing.text != shade.text))
        if (moveUp) sortTimes[shade.key] = shade.postTime
        else if (!sortTimes.containsKey(shade.key)) sortTimes[shade.key] = existing?.postTime ?: shade.postTime

        // Nothing to redraw (an app re-posting the same words): leave the list as it is.
        if (!moveUp && existing != null && existing.looksSameAs(shade)) return

        _notifications.update { current ->
            if (!moveUp && current.any { it.key == shade.key }) {
                return@update current.map { if (it.key == shade.key) shade else it }
            }
            val without = current.filter { it.key != shade.key }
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

    fun onNotificationRemoved(key: String) {
        activeSbns.remove(key)
        sortTimes.remove(key)
        if (_voiceRecorderNotification.value?.key == key) {
            _voiceRecorderNotification.value = null
        }
        val removed = _notifications.value.find { it.key == key }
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
            )
            _dismissedHistory.update { current ->
                (listOf(record) + current.filter { it.key != key }).take(60)
            }
        }
        _notifications.update { current -> current.filter { it.key != key } }
    }

    /** Plus: a notification marked to go away once opened goes, as the system shade does it. */
    fun autoCancelAfterLaunch(key: String) {
        val sbn = activeSbns[key] ?: return
        if (sbn.notification.flags and android.app.Notification.FLAG_AUTO_CANCEL != 0 && sbn.isClearable) {
            canceller?.invoke(key)
        }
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
        canceller?.invoke(key)
        onNotificationRemoved(key)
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
