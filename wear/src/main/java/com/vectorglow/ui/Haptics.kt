package com.vectorglow.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Haptic feedback engine for eyes-closed / nighttime operation:
 * - Double-tap buzz upon target lock
 * - Subtle 5% step ticks during pitch-to-dim (throttled >= 60 ms to avoid CANCELLED_SUPERSEDED)
 * - Subtle bezel detent clicks on color stops
 */
class HapticController(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    @Volatile
    private var lastTickAtMs: Long = 0L

    @SuppressLint("MissingPermission")
    fun doubleTapLock() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        lastTickAtMs = SystemClock.elapsedRealtime()
        val effect = VibrationEffect.createWaveform(
            longArrayOf(0L, 35L, 55L, 45L),
            intArrayOf(0, 180, 0, 220),
            -1,
        )
        runCatching { vib.vibrate(effect) }
    }

    @SuppressLint("MissingPermission")
    fun dimEntered() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        lastTickAtMs = SystemClock.elapsedRealtime()
        runCatching { vib.vibrate(VibrationEffect.createOneShot(30L, 140)) }
    }

    @SuppressLint("MissingPermission")
    fun dimStepTick() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTickAtMs < STEP_TICK_COOLDOWN_MS) return
        lastTickAtMs = now
        runCatching { vib.vibrate(VibrationEffect.createOneShot(18L, 85)) }
    }

    @SuppressLint("MissingPermission")
    fun bezelDetent() {
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTickAtMs < STEP_TICK_COOLDOWN_MS) return
        lastTickAtMs = now
        runCatching { vib.vibrate(VibrationEffect.createOneShot(14L, 70)) }
    }

    companion object {
        private const val STEP_TICK_COOLDOWN_MS = 60L
    }
}
