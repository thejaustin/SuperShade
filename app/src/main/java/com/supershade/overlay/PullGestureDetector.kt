package com.supershade.overlay

import android.content.Context
import android.os.Build
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import com.supershade.haptics.SuperHaptics
import com.supershade.settings.SplitGestureMode
import kotlin.math.abs

/**
 * Turns touches on the status-bar strip into a live pull.
 *
 * Shared by the accessibility overlay (which sits above the system status bar) and the
 * plain app overlay fallback, so both behave the same.
 *
 * - The pull starts as soon as the finger passes the system touch slop going down, so the
 *   shade appears under the finger right away instead of after a fixed threshold.
 * - While the finger moves, [onPull] receives the distance so the shade can follow it.
 * - On lift, [onRelease] receives distance and velocity; the shade decides whether to
 *   settle open or fall back closed.
 * - A mostly sideways drag becomes the brightness scrub instead.
 */
class PullGestureDetector(
    private val context: Context,
    private val splitGestureMode: () -> SplitGestureMode,
    private val onOpen: (expandQs: Boolean) -> Unit,
    private val onPull: (distancePx: Float) -> Unit,
    private val onRelease: (distancePx: Float, velocityPxPerSec: Float) -> Unit,
    private val onBrightness: ((Int) -> Unit)? = null,
) {
    private val haptics = SuperHaptics(context)
    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val edgeExclusionPx = 10f * density

    private var startX = 0f
    private var startY = 0f
    private var pullOriginY = 0f
    private var lastDistance = 0f
    private var pulling = false
    private var scrubbing = false
    private var lastBrightnessStep = -1
    private var tracker: VelocityTracker? = null

    fun onTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                reset()
                val width = context.resources.displayMetrics.widthPixels
                if (event.rawX < edgeExclusionPx || event.rawX > width - edgeExclusionPx) return false
                startX = event.rawX
                startY = event.rawY
                tracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                val dx = abs(event.rawX - startX)
                val dy = event.rawY - startY

                if (!pulling && onBrightness != null &&
                    (scrubbing || (dx > 2 * touchSlop && dx > abs(dy) * 1.75f))
                ) {
                    scrubbing = true
                    val width = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                    val level = ((event.rawX / width).coerceIn(0.04f, 1f) * 255).toInt()
                    val step = level / 20
                    if (step != lastBrightnessStep) {
                        lastBrightnessStep = step
                        haptics.segmentTick()
                    }
                    onBrightness.invoke(level)
                    return true
                }

                if (!pulling && !scrubbing && dy > touchSlop && dy > dx) {
                    pulling = true
                    pullOriginY = event.rawY
                    haptics.gestureStart()
                    // Publish the drag before opening so the shade knows to follow the finger.
                    onPull(0f)
                    onOpen(expandQsFor(view))
                }
                if (pulling) {
                    lastDistance = (event.rawY - pullOriginY).coerceAtLeast(0f)
                    onPull(lastDistance)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pulling) {
                    val vt = tracker
                    vt?.addMovement(event)
                    vt?.computeCurrentVelocity(1000)
                    val velocity = if (event.actionMasked == MotionEvent.ACTION_CANCEL) 0f else vt?.yVelocity ?: 0f
                    onRelease((event.rawY - pullOriginY).coerceAtLeast(0f), velocity)
                }
                reset()
                return true
            }
        }
        return false
    }

    /**
     * The window delivering this gesture is going away, so its finger-up will never arrive.
     * Settle a pull in progress where the finger last was. Holding still is not a reason:
     * only a lift, a cancel or this ends a pull.
     */
    fun abandon() {
        if (pulling) onRelease(lastDistance, 0f)
        reset()
    }

    private fun reset() {
        pulling = false
        lastDistance = 0f
        scrubbing = false
        lastBrightnessStep = -1
        tracker?.recycle()
        tracker = null
    }

    private fun expandQsFor(view: View): Boolean {
        val width = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val ratio = startX / width
        val inCutout = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && run {
            val rect = view.rootWindowInsets?.displayCutout?.boundingRectTop
            rect != null && !rect.isEmpty &&
                startX >= rect.left - 12 * density && startX <= rect.right + 12 * density
        }
        val mode = splitGestureMode()
        return when {
            mode == SplitGestureMode.ALWAYS_NOTIFICATIONS -> false
            mode == SplitGestureMode.ALWAYS_QUICK_SETTINGS -> true
            mode.isTogether -> false
            inCutout -> false
            mode == SplitGestureMode.SEPARATE_30_70 -> ratio < 0.30f
            mode == SplitGestureMode.SEPARATE_50_50 -> ratio > 0.50f
            mode == SplitGestureMode.SEPARATE_70_30 -> ratio > 0.70f
            else -> false
        }
    }
}
