package com.supershade.domain.notification.model

import android.app.Notification
import android.app.RemoteInput
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification

data class ShadeNotification(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val subText: String?,
    val category: ShadeCategory,
    val smallIcon: Icon?,
    val largeIcon: Icon? = null,
    val isGroupSummary: Boolean,
    val groupKey: String?,
    val postTime: Long,
    val actions: List<NotificationAction>,
    val isClearable: Boolean,
    val contentIntent: android.app.PendingIntent? = null,
    val isConversation: Boolean = false,
    val conversationTitle: String? = null,
    val progress: Int = 0,
    val progressMax: Int = 0,
    val isProgressIndeterminate: Boolean = false,
    val picture: android.graphics.Bitmap? = null,
    val channelId: String? = null,
    val isOngoing: Boolean = false,
    val otpCode: String? = null,
    val isVipAlert: Boolean = false,
    /** A saved copy from the Vault: the system notification is gone (restart, or withdrawn while pinned). */
    val isRestored: Boolean = false,
)

data class NotificationAction(
    val label: String,
    val pendingIntent: android.app.PendingIntent?,
    val replyInput: android.app.RemoteInput? = null,
)

fun StatusBarNotification.toShadeNotification(category: ShadeCategory): ShadeNotification {
    val extras = notification.extras
    val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
        ?: notification.tickerText?.toString()
        ?: ""

    val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        ?: extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        ?: ""

    val rawSubText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()

    val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
    val progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
    val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
    val isProgressIndeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)

    // BigPictureStyle image — scale down to cap memory at ~512px wide
    val rawPicture = extras.bitmapOrNull(Notification.EXTRA_PICTURE)
        ?: extras.bitmapOrNull(Notification.EXTRA_PICTURE_ICON)
    val picture = rawPicture?.let { bmp ->
        val maxW = 512
        if (bmp.width > maxW) {
            val scale = maxW.toFloat() / bmp.width
            android.graphics.Bitmap.createScaledBitmap(
                bmp, maxW, (bmp.height * scale).toInt(), true
            )
        } else bmp
    }

    val isMessaging = notification.category == Notification.CATEGORY_MESSAGE ||
        extras.containsKey(Notification.EXTRA_MESSAGING_PERSON) ||
        extras.containsKey(Notification.EXTRA_MESSAGES) ||
        !conversationTitle.isNullOrBlank()

    return ShadeNotification(
        key = key,
        packageName = packageName,
        title = rawTitle.trim(),
        text = rawText.trim(),
        subText = rawSubText?.trim(),
        category = category,
        smallIcon = notification.smallIcon,
        largeIcon = notification.getLargeIcon(),
        isGroupSummary = notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
        groupKey = notification.group,
        postTime = postTime,
        actions = notification.actions?.mapNotNull { action ->
            val title = action.title?.toString()?.trim()
            if (!title.isNullOrBlank()) NotificationAction(
                label = title,
                pendingIntent = action.actionIntent,
                replyInput = action.remoteInputs?.firstOrNull(),
            ) else null
        } ?: emptyList(),
        isClearable = isClearable,
        contentIntent = notification.contentIntent,
        isConversation = isMessaging,
        conversationTitle = conversationTitle?.trim(),
        progress = progress,
        progressMax = progressMax,
        isProgressIndeterminate = isProgressIndeterminate,
        picture = picture,
        channelId = notification.channelId,
        isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) || !isClearable,
        otpCode = com.supershade.domain.notification.OtpDetector.extractOtp(rawTitle, rawText, rawSubText),
        isVipAlert = com.supershade.domain.notification.OtpDetector.isVipAlert(rawTitle, rawText, rawSubText),
    )
}

/** Typed bitmap read; the untyped Bundle.get is deprecated. EXTRA_PICTURE_ICON may hold an Icon, which is skipped. */
private fun android.os.Bundle.bitmapOrNull(key: String): android.graphics.Bitmap? =
    try {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getParcelable(key, android.graphics.Bitmap::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelable(key) as? android.graphics.Bitmap
        }
    } catch (_: Exception) { null }
