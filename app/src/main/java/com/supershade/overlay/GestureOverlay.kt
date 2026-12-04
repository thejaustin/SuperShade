package com.supershade.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

import com.supershade.settings.SplitGestureMode

/**
 * An invisible touch-capture strip positioned just below the status bar.
 *
 * Removing FLAG_LAYOUT_IN_SCREEN places this window in stable-bounds coordinates
 * (y=0 = bottom of the system status bar). This avoids competing with the
 * TYPE_STATUS_BAR window for touch events — the system shade handles swipes that
 * start inside the status bar itself, while SuperShade handles swipes that start
 * in the content area just below it. Without Shizuku this coexistence is the
 * correct behaviour: both shades are reachable from slightly different drag origins.
 */
class GestureOverlay(
    private val context: Context,
    private val isShadeOpen: () -> Boolean = { false },
    private val splitGestureMode: () -> SplitGestureMode = { SplitGestureMode.SEPARATE_70_30 },
    private val onSwipeDown: (expandQs: Boolean) -> Unit,
    private val onPull: (distancePx: Float) -> Unit = {},
    private val onRelease: (distancePx: Float, velocityPxPerSec: Float) -> Unit = { _, _ -> },
    private val onBrightnessSwipe: ((Int) -> Unit)? = null,
) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var overlayView: View? = null

    private val captureHeight = run {
        val extra = (20 * context.resources.displayMetrics.density).toInt()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val insets = windowManager?.currentWindowMetrics?.windowInsets?.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.statusBars()
                )
                val top = insets?.top ?: 0
                if (top > 0) return@run top + extra
            } catch (_: Throwable) {}
        }
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val h = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        h.coerceAtLeast((28 * context.resources.displayMetrics.density).toInt()) + extra
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        captureHeight,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val display = context.display
                val maxRate = display.supportedModes?.maxOfOrNull { it.refreshRate } ?: 120f
                preferredRefreshRate = maxRate.coerceAtLeast(60f)
            } catch (_: Throwable) {
                preferredRefreshRate = 120f
            }
        }
    }

    private val detector = PullGestureDetector(
        context = context,
        splitGestureMode = splitGestureMode,
        onOpen = onSwipeDown,
        onPull = onPull,
        onRelease = onRelease,
        onBrightness = onBrightnessSwipe,
    )

    fun attach() {
        if (overlayView != null) return
        val view = View(context).apply {
            setOnTouchListener { v, event ->
                // Let a gesture that began before the shade opened finish; ignore new ones.
                if (event.actionMasked == MotionEvent.ACTION_DOWN && isShadeOpen()) return@setOnTouchListener false
                detector.onTouch(v, event)
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) = detector.abandon()
            })
        }
        overlayView = view
        try {
            windowManager.addView(view, params)
        } catch (_: Exception) {}
    }

    /** While the shade is open the strip must not swallow touches meant for the shade's top edge. */
    fun setTouchable(touchable: Boolean) {
        val view = overlayView ?: return
        val newFlags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (newFlags == params.flags) return
        params.flags = newFlags
        try { windowManager?.updateViewLayout(view, params) } catch (_: Exception) {}
    }

    fun detach() {
        overlayView?.let { view ->
            try {
                if (view.isAttachedToWindow) {
                    windowManager?.removeViewImmediate(view)
                }
            } catch (_: Throwable) {}
        }
        overlayView = null
    }
}
