package com.supershade.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.supershade.settings.ShadeSettings
import com.supershade.shizuku.StatusBarGovernor
import com.supershade.viewmodel.ShadeViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * Privileged accessibility service that intercepts the system status bar / notification
 * panel and seamlessly presents SuperShade.
 *
 * It combines:
 * 1. A top [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] touch capture strip.
 *    Because TYPE_ACCESSIBILITY_OVERLAY sits at window layer ~33 (above TYPE_STATUS_BAR
 *    layer ~28), swipes down on the status bar are captured before SystemUI sees them.
 * 2. Window state monitoring to immediately dismiss any system shade expansions that
 *    originate from launcher swipe-down gestures, home-screen widgets, or hardware keys.
 */
class SuperShadeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SuperShadeAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }

    private val governor: StatusBarGovernor by inject()
    private val shadeViewModel: ShadeViewModel by inject()
    private val settings: ShadeSettings by inject()
    private val shadeWindowManager: com.supershade.overlay.ShadeWindowManager by inject()
    private val headsUpOverlay: HeadsUpOverlay by inject()
    private val notificationRepo: com.supershade.domain.notification.NotificationRepository by inject()
    private val brightnessRepo: com.supershade.domain.brightness.BrightnessRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var windowManager: WindowManager? = null
    private var touchCaptureView: View? = null
    @Volatile private var isSuperShadeActive = false
    @Volatile private var currentSplitGestureMode = com.supershade.settings.SplitGestureMode.SEPARATE_70_30
    /** Epoch-ms of the last time SuperShade was opened via TYPE_WINDOWS_CHANGED; used to debounce false triggers. */
    @Volatile private var lastShadeOpenTimeMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        android.util.Log.i("SuperShadeA11y", "onServiceConnected: initializing settings observer")

        // Observe isOpen state from ViewModel so opening shade from gesture or system intercept
        // immediately presents the overlay window.
        shadeViewModel.state
            .map { it.isOpen }
            .distinctUntilChanged()
            .onEach { isOpen ->
                if (isOpen) shadeWindowManager.show() else shadeWindowManager.hide()
            }
            .launchIn(scope)

        // This strip sits above every app window, including the shade. Once a pull has
        // finished and the shade is open, step aside so the shade's top edge is usable.
        combine(shadeViewModel.state.map { it.isOpen }, shadeViewModel.pull) { isOpen, pull ->
            !(isOpen && pull is com.supershade.viewmodel.ShadePull.Idle)
        }
            .distinctUntilChanged()
            .onEach { touchable -> setCaptureTouchable(touchable) }
            .launchIn(scope)

        // Show peek cards for incoming notifications when shade is closed.
        notificationRepo.newNotifications
            .onEach { notification ->
                if (!shadeViewModel.state.value.isOpen) {
                    headsUpOverlay.show(notification)
                }
            }
            .launchIn(scope)

        combine(settings.isActive, settings.blockSystemShade) { active, block ->
            active to block
        }
            .distinctUntilChanged()
            .onEach { (active, block) ->
                isSuperShadeActive = active
                if (active) {
                    attachAccessibilityTouchCapture()
                    if (block) {
                        governor.disableExpansion()
                    } else {
                        governor.enableExpansion()
                    }
                } else {
                    detachAccessibilityTouchCapture()
                    governor.restoreSystemStatusBar()
                }
            }
            .launchIn(scope)

        settings.splitGestureMode
            .distinctUntilChanged()
            .onEach { mode ->
                currentSplitGestureMode = mode
            }
            .launchIn(scope)
    }


    private fun attachAccessibilityTouchCapture() {
        if (touchCaptureView != null) return

        val wm = getSystemService(WindowManager::class.java) ?: return
        windowManager = wm

        val statusBarHeightPx = run {
            val extra = (20 * resources.displayMetrics.density).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val insets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.statusBars()
                    )
                    val top = insets.top
                    if (top > 0) return@run top + extra
                } catch (_: Throwable) {}
            }
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val h = if (resId > 0) resources.getDimensionPixelSize(resId) else 0
            h.coerceAtLeast((28 * resources.displayMetrics.density).toInt()) + extra
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusBarHeightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val display = display
                    val maxRate = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 120f
                    preferredRefreshRate = maxRate.coerceAtLeast(60f)
                } catch (_: Throwable) {
                    preferredRefreshRate = 120f
                }
            }
        }

        val detector = com.supershade.overlay.PullGestureDetector(
            context = this,
            splitGestureMode = { currentSplitGestureMode },
            onOpen = { expandQs -> openSuperShade(expandQs, fromPull = true) },
            onPull = { d -> shadeViewModel.pullDrag(d) },
            onRelease = { d, v -> shadeViewModel.pullRelease(d, v) },
            onBrightness = { level -> scope.launch(Dispatchers.IO) { brightnessRepo.set(level) } },
        )

        val view = View(this).apply {
            setOnTouchListener { v, event ->
                // Let a pull that started before the shade opened finish; ignore new touches.
                if (event.actionMasked == MotionEvent.ACTION_DOWN && shadeViewModel.state.value.isOpen) {
                    return@setOnTouchListener false
                }
                detector.onTouch(v, event)
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) = detector.abandon()
            })
        }

        touchCaptureView = view
        captureParams = params
        try {
            wm.addView(view, params)
            android.util.Log.i("SuperShadeA11y", "TYPE_ACCESSIBILITY_OVERLAY touch window added successfully at height $statusBarHeightPx px")
        } catch (e: Exception) {
            android.util.Log.e("SuperShadeA11y", "Failed to add TYPE_ACCESSIBILITY_OVERLAY window", e)
        }
    }

    private var captureParams: WindowManager.LayoutParams? = null

    private fun setCaptureTouchable(touchable: Boolean) {
        val view = touchCaptureView ?: return
        val p = captureParams ?: return
        val flags = if (touchable) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (flags == p.flags) return
        p.flags = flags
        try { windowManager?.updateViewLayout(view, p) } catch (_: Exception) {}
    }

    private fun detachAccessibilityTouchCapture() {
        touchCaptureView?.let { view ->
            try {
                if (view.isAttachedToWindow) {
                    windowManager?.removeViewImmediate(view)
                }
            } catch (t: Throwable) {
                android.util.Log.w("SuperShadeA11y", "Error removing touch window", t)
            }
        }
        touchCaptureView = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isSuperShadeActive || event == null) return

        when (event.eventType) {
            // Real system shade expansion updates the window list.
            // Guard: require isActive + layer >= 3 to avoid false positives from transient UI.
            // Debounce: skip re-triggers within 2 s of a previous open.
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (shadeViewModel.state.value.isOpen) return
                // Debounce: don't re-trigger if we just opened within 2 s
                val now = System.currentTimeMillis()
                if (now - lastShadeOpenTimeMs < 2000L) return
                try {
                    val windowList = try { windows } catch (t: Throwable) { null } ?: emptyList()
                    val isSystemShadeVisible = windowList.any { w ->
                        try {
                            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                                w.title?.toString() == "NotificationShade" &&
                                w.layer >= 2
                        } catch (t: Throwable) { false }
                    }
                    if (isSystemShadeVisible) {
                        lastShadeOpenTimeMs = now
                        android.util.Log.d("SuperShadeA11y", "Intercepted native NotificationShade window expansion")
                        redirectSystemShade()
                    }
                } catch (t: Throwable) {}
            }

            // Strictly filter TYPE_WINDOW_STATE_CHANGED to genuine shade controllers
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString().orEmpty()
                val cls = event.className?.toString().orEmpty()

                if (pkg != "com.android.systemui") return

                // Explicitly ignore volume panels, heads up, edge panels, keyguard, clipboard, toasts
                if (cls.contains("Volume", ignoreCase = true) ||
                    cls.contains("HeadsUp", ignoreCase = true) ||
                    cls.contains("Keyguard", ignoreCase = true) ||
                    cls.contains("Edge", ignoreCase = true) ||
                    cls.contains("Clipboard", ignoreCase = true) ||
                    cls.contains("NavigationBar", ignoreCase = true) ||
                    cls.contains("Biometric", ignoreCase = true) ||
                    cls.contains("Toast", ignoreCase = true)
                ) {
                    return
                }

                val isExactShadeController = cls == "com.android.systemui.shade.NotificationShadeWindowView" ||
                    cls == "com.android.systemui.shade.SecNotificationShadeWindowView" ||
                    cls == "com.android.systemui.shade.NotificationPanelViewController" ||
                    cls == "com.android.systemui.shade.SecNotificationPanelViewController"

                if (isExactShadeController && !shadeViewModel.state.value.isOpen) {
                    val now = System.currentTimeMillis()
                    if (now - lastShadeOpenTimeMs < 2000L) return
                    lastShadeOpenTimeMs = now
                    android.util.Log.d("SuperShadeA11y", "Intercepted exact shade controller: $cls")
                    redirectSystemShade()
                }
            }

            // Fallback for Good Lock One Hand Operation+ (com.samsung.android.sidegesturepad).
            // OHO+ may dispatch a view-click or gesture-detection event in the sidegesturepad
            // process before the window list changes, giving us an earlier intercept point.
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_GESTURE_DETECTION_START -> {
                val pkg = event.packageName?.toString().orEmpty()
                if (pkg == "com.samsung.android.sidegesturepad" && !shadeViewModel.state.value.isOpen) {
                    android.util.Log.d("SuperShadeA11y", "OHO+ gesture/click event intercepted from $pkg")
                    openSuperShade(expandQs = false)
                }
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (!isSuperShadeActive || event == null) return super.onKeyEvent(event)
        val keyCode = event.keyCode

        // Close SuperShade when Home or App Switch is pressed while shade is open
        if (shadeViewModel.state.value.isOpen) {
            if (keyCode == KeyEvent.KEYCODE_HOME || keyCode == KeyEvent.KEYCODE_APP_SWITCH) {
                if (event.action == KeyEvent.ACTION_UP) {
                    android.util.Log.d("SuperShadeA11y", "Home/Recents button tapped while shade open -> closing SuperShade")
                    shadeViewModel.close()
                }
                return true
            }
        }

        // Samsung Good Lock One Hand Operation+ and Knox inject keycodes:
        // - 1003: Samsung One UI SEM_KEYCODE_EXPAND_NOTI_PANEL
        // - 1004: Samsung One UI SEM_KEYCODE_EXPAND_QUICK_PANEL
        // - 83:   KeyEvent.KEYCODE_NOTIFICATION (Stock AOSP notification panel key)
        // - 217:  KEYCODE_MEDIA_CLOSE — used by some OHO+ variants on One UI 8
        // - 0 w/ scanCode 766: Samsung custom scan code for notification panel (some OHO+ builds)
        if (keyCode == 1003 || keyCode == 83 || keyCode == 217 ||
            (keyCode == 0 && event.scanCode == 766)) {
            if (event.action == KeyEvent.ACTION_UP) {
                android.util.Log.d("SuperShadeA11y", "Intercepted notification panel keyevent (keyCode=$keyCode scanCode=${event.scanCode}) from Good Lock / System")
                openSuperShade(expandQs = false)
            }
            return true
        } else if (keyCode == 1004) {
            if (event.action == KeyEvent.ACTION_UP) {
                android.util.Log.d("SuperShadeA11y", "Intercepted quick panel keyevent ($keyCode) from Good Lock / System")
                openSuperShade(expandQs = true)
            }
            return true
        }

        return super.onKeyEvent(event)
    }

    @Deprecated("Superseded by onGesture(AccessibilityGestureEvent) on API 30+; kept for API 29.")
    @Suppress("DEPRECATION")
    override fun onGesture(gestureId: Int): Boolean {
        if (shadeViewModel.state.value.isOpen) {
            when (gestureId) {
                GESTURE_SWIPE_UP,
                GESTURE_SWIPE_UP_AND_LEFT,
                GESTURE_SWIPE_UP_AND_RIGHT -> {
                    android.util.Log.d("SuperShadeA11y", "Accessibility swipe-up detected while shade open -> closing SuperShade")
                    shadeViewModel.close()
                    return true
                }
            }
        }
        return super.onGesture(gestureId)
    }

    /**
     * The system panel was opened by something other than our strip (One Hand Operation+,
     * Bixby, another app calling StatusBarManager). Close it immediately and open SuperShade.
     * The accessibility dismiss action runs in-process, so it lands much sooner than
     * spawning `cmd statusbar collapse` through Shizuku; the shell collapse stays as backup.
     */
    private fun redirectSystemShade() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) } catch (_: Exception) {}
        }
        openSuperShade(expandQs = false)
    }

    /**
     * @param fromPull true when a finger on the status bar is driving the shade. Every other
     * open (shortcut, OHO+, key, system-shade redirect) clears any leftover pull first: a
     * pull stuck in Dragging would park the shade just above the screen, open but invisible.
     */
    private fun openSuperShade(expandQs: Boolean = false, fromPull: Boolean = false) {
        if (!fromPull) shadeViewModel.pullConsumed()
        // Collapse native system panel via Shizuku without injecting synthetic BACK keycodes
        scope.launch {
            governor.collapse()
        }

        val intent = Intent(this, ShadeService::class.java).apply {
            action = ShadeService.ACTION_OPEN_SHADE
            putExtra(ShadeService.EXTRA_EXPAND_QS, expandQs)
        }
        try {
            startForegroundService(intent)
        } catch (_: Exception) {
            try { startService(intent) } catch (_: Exception) {}
        }
        shadeViewModel.open(expandQs)
        shadeWindowManager.show(expandQs)
    }

    fun dismissSystemShade(): Boolean {
        // Never trigger system dismiss actions if SuperShade is already open or showing,
        // as Android global actions can route KEYCODE_BACK directly into our overlay window.
        if (shadeViewModel.state.value.isOpen || shadeWindowManager.isShowing()) {
            scope.launch { governor.collapse() }
            return true
        }
        val result = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
        scope.launch { governor.collapse() }
        return result
    }

    /**
     * Called by [ShadeOpenReceiver] when an external broadcast (Good Lock,
     * Tasker, Bixby, ADB, etc.) requests SuperShade to open.
     */
    fun openSuperShadeFromReceiver(expandQs: Boolean = false) {
        if (!isSuperShadeActive) return
        // App overlays draw under the lock screen, so opening here would leave an invisible
        // shade that swallows the next open.
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            android.util.Log.d("SuperShadeA11y", "Shortcut open skipped: device is locked")
            return
        }
        val s = shadeViewModel.state.value
        if (s.isOpen && shadeWindowManager.isShowing()) {
            // Already up: a gesture for the other panel switches to it.
            if (s.isQsExpanded != expandQs) shadeViewModel.setQsExpanded(expandQs)
            return
        }
        android.util.Log.d("SuperShadeA11y", "Shortcut open (expandQs=$expandQs, wasOpen=${s.isOpen})")
        openSuperShade(expandQs)
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isSuperShadeActive) {
            detachAccessibilityTouchCapture()
            attachAccessibilityTouchCapture()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        detachAccessibilityTouchCapture()
        shadeWindowManager.hide()
        governor.restoreSystemStatusBarBlocking()
        scope.cancel()
        instance = null
    }
}

