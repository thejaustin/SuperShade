package com.supershade.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import android.view.KeyEvent
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.supershade.ui.theme.BackdropTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.supershade.ui.shade.ShadeRoot
import com.supershade.viewmodel.ShadeViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Creates and manages the full-screen [TYPE_APPLICATION_OVERLAY] Compose window
 * that renders [ShadeRoot].
 *
 * Because this object lives inside a [android.app.Service] — not an Activity —
 * it provides its own [LifecycleOwner], [ViewModelStoreOwner], [SavedStateRegistryOwner],
 * and [OnBackPressedDispatcherOwner] to the hosted [ComposeView] so that all Compose
 * APIs (including [BackHandler]) and hardware/gesture back keys work seamlessly.
 *
 * API:
 *   [show]  — present the shade (no-op if already visible)
 *   [hide]  — dismiss the shade (no-op if not visible)
 *   [isShowing] — query current visibility
 */
class ShadeWindowManager(
    private val context: Context,
    private val viewModel: ShadeViewModel,
    private val governor: com.supershade.shizuku.StatusBarGovernor? = null,
    private val haptics: com.supershade.haptics.SuperHaptics? = null,
) {

    private val windowManager: WindowManager = context.getSystemService()!!
    private var overlayView: ComposeView? = null
    private var statusBarBlockerView: View? = null

    // A fresh ShadeLifecycleOwner is created on each show() call because
    // LifecycleRegistry cannot transition out of DESTROYED back to RESUMED.
    private var lifecycleOwner: ShadeLifecycleOwner? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hideJob: Job? = null

    // Plus: the blur behind the shade eases in and out with the panel instead of snapping on
    // the instant the window is added and off the instant it is removed.
    private var blurTarget = 0
    private var blurAnimator: android.animation.ValueAnimator? = null

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // Lock overlay display compositor to maximum supported refresh rate (e.g. 120Hz) for ultra-fluid rendering
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val display = context.display
                val maxRate = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 120f
                preferredRefreshRate = maxRate.coerceAtLeast(60f)
            } catch (_: Throwable) {
                preferredRefreshRate = 120f
            }
        }
        // Android 12+ window compositor blur — rich frosted glass blur behind the overlay.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            val density = context.resources.displayMetrics.density
            blurBehindRadius = (28 * density).toInt().coerceIn(75, 115)
        }
    }

    init {
        // Plus: tell the glass whether the window blur works, so it can go denser when it doesn't.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                com.supershade.plus.BlurSupport.enabled.value = windowManager.isCrossWindowBlurEnabled
                windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor) { enabled ->
                    com.supershade.plus.BlurSupport.enabled.value = enabled
                }
            } catch (_: Throwable) {}
        }
        scope.launch {
            viewModel.state
                .map { it.backdropTheme to it.backdropOpacity }
                .distinctUntilChanged()
                .collect { (backdrop, opacity) ->
                    applyBackdropTheme(backdrop, opacity)
                }
        }
    }

    private fun applyBackdropTheme(backdrop: BackdropTheme, opacity: Float = 0.78f) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val density = context.resources.displayMetrics.density
            blurTarget = if (opacity >= 0.99f || backdrop == BackdropTheme.OPAQUE) {
                0
            } else {
                val stock = when (backdrop) {
                    BackdropTheme.TRANSPARENT -> (16 * density).toInt().coerceIn(35, 60)
                    BackdropTheme.LIQUID_GLASS -> (24 * density).toInt().coerceIn(60, 95)
                    BackdropTheme.FROSTED_GLASS -> (28 * density).toInt().coerceIn(75, 115)
                    BackdropTheme.BLURRY -> (45 * density).toInt().coerceIn(120, 160)
                    else -> ((15f + (opacity * 34f)) * density).toInt().coerceIn(35, 160)
                }
                // Plus: Settings → SuperShade Plus → Background blur scales it (0 = none, 200 = twice).
                (stock * com.supershade.plus.PlusSettings.backdropBlur(context) / 100f).toInt().coerceIn(0, 280)
            }
            // Already showing: settle to the new strength. Otherwise show() eases it in.
            if (overlayView != null && hideJob == null) rampBlur(blurTarget, 200L)
        }
    }

    /** Plus: moves the blur behind the shade to [to] px over [durationMs], a frame at a time. */
    private fun rampBlur(to: Int, durationMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        blurAnimator?.cancel()
        blurAnimator = null
        val from = params.blurBehindRadius
        if (overlayView == null || from == to) {
            applyBlurRadius(to)
            return
        }
        blurAnimator = android.animation.ValueAnimator.ofInt(from, to).apply {
            duration = durationMs
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { applyBlurRadius(it.animatedValue as Int) }
            start()
        }
    }

    /** Plus: sets the blur behind the shade to [radius] px (0 turns it off) and pushes it to the window. */
    private fun applyBlurRadius(radius: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val r = radius.coerceAtLeast(0)
        @Suppress("DEPRECATION")
        val flag = WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        val newFlags = if (r > 0) params.flags or flag else params.flags and flag.inv()
        if (r == params.blurBehindRadius && newFlags == params.flags) return
        params.flags = newFlags
        params.blurBehindRadius = r
        overlayView?.let { view ->
            if (view.isAttachedToWindow) {
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (_: Exception) {}
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------

    private var showTimestampMs = 0L

    /** Adds the shade overlay to the window stack and notifies the ViewModel. */
    fun show(expandQs: Boolean = false) {
        showTimestampMs = System.currentTimeMillis()
        hideJob?.cancel()
        hideJob = null

        if (overlayView != null) {
            // Shown again while it was still closing: the blur comes back with it.
            rampBlur(blurTarget, 220L)
            if (!viewModel.state.value.isOpen) {
                viewModel.open(expandQs = expandQs)
            }
            scope.launch { governor?.collapse() }
            return
        }

        val owner = ShadeLifecycleOwner().also { lifecycleOwner = it }
        owner.start()
        val s = viewModel.state.value
        applyBackdropTheme(s.backdropTheme, s.backdropOpacity)
        // Plus: the window starts with no blur and eases it in once it is added (below).
        blurAnimator?.cancel()
        applyBlurRadius(0)

        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewTreeOnBackPressedDispatcherOwner(owner)
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    // Swallow spurious or residual back key events dispatched during window opening
                    if (System.currentTimeMillis() - showTimestampMs < 350L) {
                        return@setOnKeyListener true
                    }
                    if (owner.onBackPressedDispatcher.hasEnabledCallbacks()) {
                        owner.onBackPressedDispatcher.onBackPressed()
                    } else {
                        hide()
                    }
                    true
                } else {
                    false
                }
            }
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(
                    com.supershade.haptics.LocalSuperHaptics provides (haptics ?: com.supershade.haptics.SuperHaptics(context))
                ) {
                    ShadeRoot(
                        viewModel = viewModel,
                        onDismiss = { hide() },
                    )
                }
            }
        }
        overlayView = view
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            android.util.Log.e("ShadeWindowManager", "Failed to add overlay window", e)
        }
        rampBlur(blurTarget, 280L)
        attachStatusBarBlocker()
        // Dispatch window insets to the ComposeView so statusBarsPadding() and
        // similar modifiers resolve to the correct values in an overlay window.
        view.requestApplyInsets()
        if (!viewModel.state.value.isOpen) {
            viewModel.open(expandQs = expandQs)
        }
        scope.launch { governor?.collapse() }
    }

    /** Removes the shade overlay and cleans up Compose / Lifecycle resources after exit animation. */
    fun hide() {
        if (overlayView == null) return
        if (hideJob?.isActive == true) return
        detachStatusBarBlocker()
        viewModel.close()
        // Plus: the blur eases out with the panel.
        rampBlur(0, 240L)
        val viewToRemove = overlayView
        val ownerToStop = lifecycleOwner
        hideJob = scope.launch {
            delay(260L)
            blurAnimator?.cancel()
            blurAnimator = null
            if (viewToRemove != null) {
                try {
                    windowManager.removeView(viewToRemove)
                } catch (_: Exception) {}
            }
            if (overlayView === viewToRemove) {
                overlayView = null
                lifecycleOwner = null
            }
            ownerToStop?.stop()
            hideJob = null
        }
    }

    /** Returns true when the shade overlay is currently attached to the window. */
    fun isShowing(): Boolean = overlayView != null

    // Adds an invisible full-width view at the top of the screen that consumes all touch events
    // in the status bar height zone, preventing the native status bar from intercepting swipes
    // while our shade is open. Removed on hide().
    private fun attachStatusBarBlocker() {
        if (statusBarBlockerView != null) return
        val calculatedHeight: Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
            if (insets.top > 0) insets.top else null
        } else null

        val statusBarHeight = (calculatedHeight ?: run {
            val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) {
                try {
                    context.resources.getDimensionPixelSize(resId)
                } catch (_: Exception) { 48 }
            } else 48
        }).coerceAtLeast(48)

        val blockerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusBarHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        val blocker = View(context).apply {
            setOnTouchListener { _, event ->
                // Consume down/move/up — do not pass to the system status bar window.
                event.action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)
            }
        }
        try {
            windowManager.addView(blocker, blockerParams)
            statusBarBlockerView = blocker
        } catch (_: Exception) {}
    }

    private fun detachStatusBarBlocker() {
        val v = statusBarBlockerView ?: return
        statusBarBlockerView = null
        try { windowManager.removeView(v) } catch (_: Exception) {}
    }
}

/**
 * A LifecycleOwner / ViewModelStoreOwner / SavedStateRegistryOwner / OnBackPressedDispatcherOwner
 * for use with ComposeView displayed in a WindowManager overlay.
 */
private class ShadeLifecycleOwner :
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner,
    OnBackPressedDispatcherOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val viewModelStoreInstance = ViewModelStore()
    private val onBackPressedDispatcherInstance = OnBackPressedDispatcher()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = viewModelStoreInstance
    override val onBackPressedDispatcher: OnBackPressedDispatcher
        get() = onBackPressedDispatcherInstance

    fun start() {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    fun stop() {
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        viewModelStoreInstance.clear()
    }
}
