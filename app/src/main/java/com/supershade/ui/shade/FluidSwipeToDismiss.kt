package com.supershade.ui.shade

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.supershade.haptics.LocalSuperHaptics
import com.supershade.haptics.SuperHaptics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * Finger-tracked horizontal swipe with release + fling physics:
 *  - 1:1 tracking while dragging, subtle tilt, rubber-band when a direction is disabled
 *  - fling velocity or distance past the threshold commits the dismissal, carrying the
 *    release velocity into the exit spring
 *  - otherwise springs back with a lively overshoot, again seeded with the release velocity
 *  - haptic tick when crossing the commit threshold in either direction
 */
@Stable
class FluidSwipeState internal constructor(
    internal val scope: CoroutineScope,
) {
    /**
     * The card's horizontal translation. Written synchronously on every drag delta, so the
     * card stays under the finger and no movement is lost between frames.
     */
    internal var offset by mutableFloatStateOf(0f)
    internal var widthPx by mutableFloatStateOf(1f)

    /** The release animation (commit or spring back). A new touch cancels it. */
    internal var settleJob: Job? = null

    /** Current horizontal translation in px (positive = to the right). */
    val offsetPx: Float get() = offset

    /** Distance after which a release commits the dismissal. */
    val thresholdPx: Float get() = widthPx * 0.28f

    /** 0..1 progress towards the commit threshold-ish range, used for background effects. */
    val progress: Float get() = (abs(offset) / (widthPx * 0.5f)).coerceIn(0f, 1f)

    val isAtRest: Boolean get() = abs(offset) < 4f

    internal suspend fun animateOffsetTo(target: Float, spec: AnimationSpec<Float>, velocity: Float = 0f) {
        animate(offset, target, velocity, spec) { value, _ -> offset = value }
    }
}

@Composable
fun rememberFluidSwipeState(key: Any?): FluidSwipeState {
    val scope = rememberCoroutineScope()
    return remember(key) { FluidSwipeState(scope) }
}

@Composable
fun FluidSwipeToDismiss(
    state: FluidSwipeState,
    onDismissed: (towardsEnd: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enableStartToEnd: Boolean = true,
    enableEndToStart: Boolean = true,
    backgroundContent: @Composable BoxScope.() -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val context = LocalContext.current
    val haptics: SuperHaptics = LocalSuperHaptics.current ?: remember(context) { SuperHaptics(context) }
    val density = LocalDensity.current
    val flingVelocityPx = with(density) { 900.dp.toPx() }
    val minExitSpeedPx = with(density) { 2400.dp.toPx() }
    val currentOnDismissed by rememberUpdatedState(onDismissed)
    val allowStart by rememberUpdatedState(enableStartToEnd)
    val allowEnd by rememberUpdatedState(enableEndToStart)

    LaunchedEffect(state) {
        snapshotFlow { abs(state.offset) > state.thresholdPx }
            .distinctUntilChanged()
            .collect { past -> if (past && !state.isAtRest) haptics.notificationDismissTick() }
    }

    fun allowed(dir: Float) = if (dir > 0f) allowStart else allowEnd

    val draggableState = rememberDraggableState { delta ->
        val cur = state.offset
        val next = cur + delta
        // Rubber-band when the direction the card is heading is disabled.
        val dir = if (next != 0f) sign(next) else sign(delta)
        state.offset = if (allowed(dir)) next else cur + delta * 0.18f
    }

    Box(
        // The gesture is detected on this stationary box, not on the moving card, so the
        // card's own translation and tilt never feed back into the drag distance.
        modifier = modifier
            .onSizeChanged { state.widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .draggable(
                orientation = Orientation.Horizontal,
                state = draggableState,
                onDragStarted = {
                    state.settleJob?.cancel()
                    state.settleJob = null
                },
                onDragStopped = { velocity ->
                    val o = state.offset
                    val dir = sign(o)
                    val flung = abs(velocity) > flingVelocityPx && sign(velocity) == dir && abs(o) > 8f
                    val commit = dir != 0f && allowed(dir) && (abs(o) > state.thresholdPx || flung)
                    state.settleJob = state.scope.launch {
                        if (commit) {
                            haptics.notificationDismissCommit()
                            // Glide off at (at least) the finger's speed and dismiss the moment the
                            // card is gone: no settle tail, so the list closes up right away.
                            val target = dir * state.widthPx * 1.05f
                            val remaining = abs(target - state.offset)
                            val speed = maxOf(abs(velocity), minExitSpeedPx)
                            val durationMs = (remaining / speed * 1000f).toInt().coerceIn(70, 180)
                            state.animateOffsetTo(target, tween(durationMs, easing = LinearOutSlowInEasing))
                            currentOnDismissed(dir > 0f)
                            // If the item survives (e.g. dismissal rejected), glide back.
                            state.animateOffsetTo(0f, spring(0.8f, 300f))
                        } else {
                            state.animateOffsetTo(0f, spring(0.62f, 450f), velocity)
                        }
                    }
                },
            ),
    ) {
        Box(modifier = Modifier.matchParentSize()) { backgroundContent() }
        Box(
            modifier = Modifier.graphicsLayer {
                translationX = state.offset
                rotationZ = (state.offset / state.widthPx) * 3.5f
            },
        ) { content() }
    }
}

/**
 * Quiet swipe hint: the label sits in a faint, semi-opaque pill with a hairline border,
 * fading in with the swipe and firming up a little once a release would dismiss.
 */
@Composable
fun BoxScope.SwipeDismissHint(state: FluidSwipeState, label: String) {
    if (state.isAtRest) return
    val past = abs(state.offsetPx) > state.thresholdPx
    val reveal = (state.progress / 0.35f).coerceIn(0f, 1f)
    val strength by animateFloatAsState(if (past) 1f else 0.6f, spring(stiffness = Spring.StiffnessMediumLow), label = "hint")
    val onSurface = MaterialTheme.colorScheme.onSurface
    Surface(
        shape = RoundedCornerShape(50),
        color = onSurface.copy(alpha = 0.07f * strength),
        border = BorderStroke(0.5.dp, onSurface.copy(alpha = 0.16f * strength)),
        modifier = Modifier
            .align(if (state.offsetPx > 0f) Alignment.CenterStart else Alignment.CenterEnd)
            .padding(horizontal = 18.dp)
            .graphicsLayer { alpha = reveal },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = onSurface.copy(alpha = 0.55f + 0.3f * strength),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}
