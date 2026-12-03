package com.supershade.util

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Sends notification PendingIntents from the shade overlay.
 *
 * Since Android 14 a PendingIntent sender must opt in before its own permission to start
 * activities from the background is lent to the intent; without it the tap silently does
 * nothing (issue #8). Every send here carries that opt-in, and failures are logged instead
 * of swallowed so they can be diagnosed with logcat.
 */
object PendingIntents {

    private const val TAG = "SuperShade/PI"

    /** Options that let the PendingIntent start an activity while SuperShade's overlay is up. */
    fun launchOptions(): Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val mode = if (Build.VERSION.SDK_INT >= 36) {
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
        } else {
            @Suppress("DEPRECATION")
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
        }
        return ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(mode)
            .toBundle()
    }

    /**
     * Sends [pendingIntent], optionally with a [fillIn] intent (inline reply results).
     * Returns false if there was nothing to send or the system refused it.
     */
    fun send(
        pendingIntent: PendingIntent?,
        context: Context? = null,
        fillIn: Intent? = null,
        what: String = "intent",
    ): Boolean {
        if (pendingIntent == null) return false
        return try {
            pendingIntent.send(context, 0, fillIn, null, null, null, launchOptions())
            true
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "$what for ${pendingIntent.creatorPackage} was cancelled", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "$what for ${pendingIntent.creatorPackage} failed", e)
            false
        }
    }

    /**
     * Opens a notification's content intent, falling back to the app's launcher screen when
     * the intent is missing or dead, so a tap never does nothing.
     */
    fun openNotification(context: Context, contentIntent: PendingIntent?, packageName: String): Boolean {
        if (send(contentIntent, what = "contentIntent")) return true
        return openApp(context, packageName)
    }

    fun openApp(context: Context, packageName: String): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: run {
            Log.w(TAG, "No launcher activity for $packageName")
            return false
        }
        return try {
            context.startActivity(
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
                launchOptions(),
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open $packageName", e)
            false
        }
    }
}
