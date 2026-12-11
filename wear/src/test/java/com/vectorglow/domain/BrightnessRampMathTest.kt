package com.vectorglow.domain

import com.vectorglow.data.model.LightState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrightnessRampMathTest {

    @Test
    fun `constants match hold delay, ramp rate, and BLE throttle spec`() {
        assertEquals(450L, BrightnessRampMath.HOLD_ACTIVATION_DELAY_MS)
        assertEquals(0.32f, BrightnessRampMath.RAMP_RATE_PER_SECOND, 1e-6f)
        assertEquals(100L, BrightnessRampMath.BLE_THROTTLE_INTERVAL_MS)
    }

    @Test
    fun `starting at 0_50 ramps linearly to 1_00 reverses to 0_00 and reverses back to 1_00`() {
        val rate = 0.50f // 0.50/s -> 1.0s to peak, +2.0s to 0.00, +2.0s back to 1.00

        assertEquals(0.50f, BrightnessRampMath.computeBrightness(0.50f, 0.0f, rate), 1e-5f)
        assertTrue(BrightnessRampMath.isAscending(0.50f, 0.0f, rate))

        assertEquals(0.75f, BrightnessRampMath.computeBrightness(0.50f, 0.5f, rate), 1e-5f)
        assertTrue(BrightnessRampMath.isAscending(0.50f, 0.5f, rate))

        // Peak at 1.00f (elapsed = 1.0s)
        assertEquals(1.00f, BrightnessRampMath.computeBrightness(0.50f, 1.0f, rate), 1e-5f)
        assertFalse(BrightnessRampMath.isAscending(0.50f, 1.0f, rate))

        // Reverses down toward 0.00f
        assertEquals(0.50f, BrightnessRampMath.computeBrightness(0.50f, 2.0f, rate), 1e-5f)
        assertFalse(BrightnessRampMath.isAscending(0.50f, 2.0f, rate))

        // Trough at 0.00f (elapsed = 3.0s)
        assertEquals(0.00f, BrightnessRampMath.computeBrightness(0.50f, 3.0f, rate), 1e-5f)
        assertTrue(BrightnessRampMath.isAscending(0.50f, 3.0f, rate))

        // Reverses back up to 1.00f (elapsed = 5.0s)
        assertEquals(1.00f, BrightnessRampMath.computeBrightness(0.50f, 5.0f, rate), 1e-5f)
        assertFalse(BrightnessRampMath.isAscending(0.50f, 5.0f, rate))
    }

    @Test
    fun `starting at 1_00 immediately ramps down linearly toward 0_00`() {
        val rate = BrightnessRampMath.RAMP_RATE_PER_SECOND
        assertEquals(1.00f, BrightnessRampMath.computeBrightness(1.00f, 0.0f, rate), 1e-5f)
        assertFalse(BrightnessRampMath.isAscending(1.00f, 0.0f, rate))
        assertFalse(BrightnessRampMath.isAscending(0.999f, 0.0f, rate))

        // Halfway down: 1 / (2 * 0.32) = 1.5625s -> 0.50f
        assertEquals(0.50f, BrightnessRampMath.computeBrightness(1.00f, 1.5625f, rate), 1e-4f)
        assertFalse(BrightnessRampMath.isAscending(1.00f, 1.5625f, rate))

        // Bottom: 1 / 0.32 = 3.125s -> 0.00f
        assertEquals(0.00f, BrightnessRampMath.computeBrightness(1.00f, 3.125f, rate), 1e-4f)
        assertTrue(BrightnessRampMath.isAscending(1.00f, 3.125f, rate))
    }

    @Test
    fun `starting at 0_00 immediately ramps up linearly toward 1_00`() {
        val rate = BrightnessRampMath.RAMP_RATE_PER_SECOND
        assertEquals(0.00f, BrightnessRampMath.computeBrightness(0.00f, 0.0f, rate), 1e-5f)
        assertTrue(BrightnessRampMath.isAscending(0.00f, 0.0f, rate))

        assertEquals(0.50f, BrightnessRampMath.computeBrightness(0.00f, 1.5625f, rate), 1e-4f)
        assertTrue(BrightnessRampMath.isAscending(0.00f, 1.5625f, rate))

        assertEquals(1.00f, BrightnessRampMath.computeBrightness(0.00f, 3.125f, rate), 1e-4f)
        assertFalse(BrightnessRampMath.isAscending(0.00f, 3.125f, rate))
    }

    @Test
    fun `multiple cycles remain continuous and strictly bounded in 0 to 1`() {
        val starts = listOf(0.0f, 0.25f, 0.50f, 0.78f, 1.0f)
        val stepSec = 0.05f
        for (start in starts) {
            var prev = BrightnessRampMath.computeBrightness(start, 0f)
            assertTrue(prev in 0f..1f)
            for (step in 1..400) { // 20 seconds = >3 full cycles
                val t = step * stepSec
                val cur = BrightnessRampMath.computeBrightness(start, t)
                assertTrue("Out of bounds for start=$start t=$t: $cur", cur in 0f..1f)
                val maxStepDelta = BrightnessRampMath.RAMP_RATE_PER_SECOND * stepSec + 1e-4f
                assertTrue(
                    "Discontinuity for start=$start t=$t: prev=$prev cur=$cur",
                    kotlin.math.abs(cur - prev) <= maxStepDelta,
                )
                prev = cur
            }
        }
    }

    @Test
    fun `resolveTargetLightState powers off below 0_01 and powers back on above 0_01 preserving color`() {
        val base = LightState(isOn = true, brightness = 0.6f, cieX = 0.42f, cieY = 0.39f)

        val off = BrightnessRampMath.resolveTargetLightState(base, 0.0f)
        assertFalse(off.isOn)
        assertEquals(0.0f, off.brightness, 1e-5f)
        assertEquals(0.42f, off.cieX!!, 1e-5f)
        assertEquals(0.39f, off.cieY!!, 1e-5f)

        val stillOff = BrightnessRampMath.resolveTargetLightState(off, 0.005f)
        assertFalse(stillOff.isOn)
        assertEquals(0.0f, stillOff.brightness, 1e-5f)

        val backOn = BrightnessRampMath.resolveTargetLightState(stillOff, 0.02f)
        assertTrue(backOn.isOn)
        assertEquals(0.02f, backOn.brightness, 1e-5f)
        assertEquals(0.42f, backOn.cieX!!, 1e-5f)
        assertEquals(0.39f, backOn.cieY!!, 1e-5f)
    }
}
