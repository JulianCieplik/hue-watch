package com.vectorglow.ui

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.unit.IntSize
import com.vectorglow.domain.BrightnessRampMath
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Shared 450 ms press-and-hold brightness ramp gesture detector used by [MoodBrowserScreen]
 * and [PaletteScreen].
 *
 * - Normal quick taps (< 450 ms, <= touchSlop) invoke [onTap] if provided without triggering a ramp.
 * - Pointer drags exceeding `viewConfiguration.touchSlop` before activation cancel the hold timer
 *   immediately so vertical scrolling and horizontal pager swipes remain responsive.
 * - Once held for [BrightnessRampMath.HOLD_ACTIVATION_DELAY_MS] inside [shouldStartHold], fires a
 *   subtle `LongPress` haptic tick, consumes pointer events until finger up/cancel, and runs a
 *   `withFrameNanos` loop updating brightness until release.
 */
internal suspend fun PointerInputScope.detectBrightnessHoldGesture(
    hapticFeedback: HapticFeedback,
    coroutineScope: CoroutineScope,
    pass: PointerEventPass = PointerEventPass.Main,
    shouldStartHold: (downPosition: Offset, containerSize: IntSize) -> Boolean,
    onTap: (() -> Unit)? = null,
    onHoldStart: () -> Float,
    onHoldUpdate: (brightness: Float, ascending: Boolean) -> Unit,
    onHoldEnd: (finalBrightness: Float) -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
        val touchSlop = viewConfiguration.touchSlop
        val allowHold = shouldStartHold(down.position, size)

        if (!allowHold) {
            if (onTap == null) return@awaitEachGesture
            var movedPastSlop = false
            while (true) {
                val event = awaitPointerEvent(pass = pass)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.isConsumed) break
                val moved = hypot(
                    change.position.x - down.position.x,
                    change.position.y - down.position.y,
                )
                if (moved > touchSlop) {
                    movedPastSlop = true
                }
                if (!change.pressed) {
                    if (!movedPastSlop) {
                        onTap()
                        change.consume()
                    }
                    break
                }
            }
            return@awaitEachGesture
        }

        val deadlineMs = SystemClock.uptimeMillis() + BrightnessRampMath.HOLD_ACTIVATION_DELAY_MS
        var holdActivated = false
        var cancelledBeforeHold = false

        while (true) {
            val remainingMs = deadlineMs - SystemClock.uptimeMillis()
            if (remainingMs <= 0L) {
                holdActivated = true
                break
            }
            val event = withTimeoutOrNull(remainingMs) {
                awaitPointerEvent(pass = pass)
            }
            if (event == null) {
                holdActivated = true
                break
            }
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null || change.isConsumed) {
                cancelledBeforeHold = true
                break
            }
            val moved = hypot(
                change.position.x - down.position.x,
                change.position.y - down.position.y,
            )
            if (!change.pressed) {
                if (moved <= touchSlop && onTap != null) {
                    onTap()
                    change.consume()
                }
                cancelledBeforeHold = true
                break
            }
            if (moved > touchSlop) {
                cancelledBeforeHold = true
                break
            }
        }

        if (!holdActivated || cancelledBeforeHold) {
            return@awaitEachGesture
        }

        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
        val startBrightness = onHoldStart()
        var latestBrightness = startBrightness

        val rampJob = coroutineScope.launch {
            val startNanos = withFrameNanos { it }
            while (isActive) {
                withFrameNanos { frameNanos ->
                    val elapsedSec = ((frameNanos - startNanos).coerceAtLeast(0L)) / 1_000_000_000f
                    val nextBrightness = BrightnessRampMath.computeBrightness(startBrightness, elapsedSec)
                    val ascending = BrightnessRampMath.isAscending(startBrightness, elapsedSec)
                    latestBrightness = nextBrightness
                    onHoldUpdate(nextBrightness, ascending)
                }
            }
        }

        try {
            while (true) {
                val event = awaitPointerEvent(pass = pass)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) {
                    break
                }
            }
        } finally {
            rampJob.cancel()
            onHoldEnd(latestBrightness)
        }
    }
}
