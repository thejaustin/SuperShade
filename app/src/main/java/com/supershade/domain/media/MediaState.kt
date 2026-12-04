package com.supershade.domain.media

import android.graphics.Bitmap

data class MediaState(
    val title: String,
    val artist: String,
    val album: String = "",
    val albumArt: Bitmap?,
    val isPlaying: Boolean,
    val packageName: String,
    val duration: Long = 0L,
    val position: Long = 0L,
    val isRecording: Boolean = false,
    val customPlayPauseAction: (() -> Unit)? = null,
    val customStopAction: (() -> Unit)? = null,
    /** The player's own "open me" intent (MediaSession sessionActivity), as the system shade uses. */
    val sessionActivity: android.app.PendingIntent? = null,
)
