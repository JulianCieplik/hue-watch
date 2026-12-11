package com.vectorglow.domain

import com.vectorglow.data.model.LightState

/**
 * Pure-Kotlin brightness ramp math for press-and-hold dimming (`current -> 100% -> 0% -> 100%`).
 */
object BrightnessRampMath {
    const val HOLD_ACTIVATION_DELAY_MS = 450L
    const val RAMP_RATE_PER_SECOND = 0.32f
    const val BLE_THROTTLE_INTERVAL_MS = 100L
    const val POWER_ON_THRESHOLD = 0.01f

    fun computeBrightness(
        startBrightness: Float,
        elapsedSeconds: Float,
        ratePerSecond: Float = RAMP_RATE_PER_SECOND,
    ): Float {
        val start = startBrightness.coerceIn(0f, 1f)
        val initialPhase = if (start >= 0.999f) 1f else start
        val safeRate = ratePerSecond.coerceAtLeast(0f)
        val phase = (initialPhase + elapsedSeconds.coerceAtLeast(0f) * safeRate).mod(2f)
        return (if (phase <= 1f) phase else 2f - phase).coerceIn(0f, 1f)
    }

    fun isAscending(
        startBrightness: Float,
        elapsedSeconds: Float,
        ratePerSecond: Float = RAMP_RATE_PER_SECOND,
    ): Boolean {
        val start = startBrightness.coerceIn(0f, 1f)
        val initialPhase = if (start >= 0.999f) 1f else start
        val safeRate = ratePerSecond.coerceAtLeast(0f)
        val phase = (initialPhase + elapsedSeconds.coerceAtLeast(0f) * safeRate).mod(2f)
        return phase < 1f
    }

    fun resolveTargetLightState(
        base: LightState,
        brightness: Float,
    ): LightState {
        val clamped = brightness.coerceIn(0f, 1f)
        val shouldBeOn = clamped >= POWER_ON_THRESHOLD
        return if (shouldBeOn) {
            base.copy(isOn = true, brightness = clamped)
        } else {
            base.copy(isOn = false, brightness = 0f)
        }
    }
}
