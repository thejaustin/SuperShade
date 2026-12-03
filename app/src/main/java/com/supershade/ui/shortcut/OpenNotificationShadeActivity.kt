package com.supershade.ui.shortcut

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.supershade.service.ShadeService
import com.supershade.service.SuperShadeAccessibilityService

/**
 * Transparent, zero-latency trampoline activity that immediately presents SuperShade's
 * Notification Panel.
 *
 * Configured as an app shortcut and main activity target for Samsung Good Lock One Hand
 * Operation+, Bixby Routines, Nova Launcher, Tasker, and edge panels.
 */
class OpenNotificationShadeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val a11y = SuperShadeAccessibilityService.instance
        if (a11y != null) {
            a11y.openSuperShadeFromReceiver(expandQs = false)
        } else {
            val intent = Intent(this, ShadeService::class.java).apply {
                action = ShadeService.ACTION_OPEN_SHADE
                putExtra(ShadeService.EXTRA_EXPAND_QS, false)
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            } catch (_: Exception) {}
        }
        finish()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
