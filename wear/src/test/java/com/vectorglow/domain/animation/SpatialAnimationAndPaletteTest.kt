package com.vectorglow.domain.animation

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnimationMode
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.data.model.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialAnimationAndPaletteTest {

    @Test
    fun `all 6 animation modes satisfy exact wrap-around formulas from SPEC`() {
        val point = ProjectedLightPoint(
            id = "p1",
            coordinate = BulbCoordinate(uX = 0.20f, wY = 0.80f),
            theta = 0.15f,
        )
        val phase = 0.40f

        // LEFT_TO_RIGHT: (0.20 - 0.40) mod 1 = 0.80
        assertEquals(0.80f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.LEFT_TO_RIGHT, phase), 1e-5f)
        // RIGHT_TO_LEFT: (0.20 + 0.40) mod 1 = 0.60
        assertEquals(0.60f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.RIGHT_TO_LEFT, phase), 1e-5f)
        // DOWN_TO_UP: (0.80 - 0.40) mod 1 = 0.40
        assertEquals(0.40f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.DOWN_TO_UP, phase), 1e-5f)
        // UP_TO_DOWN: (0.80 + 0.40) mod 1 = 0.20
        assertEquals(0.20f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.UP_TO_DOWN, phase), 1e-5f)
        // CIRCULAR_CW: (0.15 + 0.40) mod 1 = 0.55
        assertEquals(0.55f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.CIRCULAR_CW, phase), 1e-5f)
        // CIRCULAR_CCW: (0.15 - 0.40) mod 1 = 0.75
        assertEquals(0.75f, SpatialAnimationEngine.sampleParameter(point, AnimationMode.CIRCULAR_CCW, phase), 1e-5f)
    }

    @Test
    fun `cyclic palette is continuous across 0 and 1 seam and interpolates stops cleanly`() {
        val palette = CyclicPalette("TwoStop", listOf("#FF0000", "#0000FF"))

        val at0 = palette.sampleRgb(0.0f)
        val at1 = palette.sampleRgb(1.0f)
        val atNeg1 = palette.sampleRgb(-1.0f)
        assertEquals(at0.r, at1.r, 1e-5f)
        assertEquals(at0.b, at1.b, 1e-5f)
        assertEquals(at0.r, atNeg1.r, 1e-5f)

        // Halfway between stop 0 (red) and stop 1 (blue) is t = 0.25 -> (0.5, 0, 0.5)
        val mid01 = palette.sampleRgb(0.25f)
        assertEquals(0.5f, mid01.r, 1e-3f)
        assertEquals(0.0f, mid01.g, 1e-3f)
        assertEquals(0.5f, mid01.b, 1e-3f)

        // Halfway wrapping from stop 1 (blue) back to stop 0 (red) is t = 0.75 -> (0.5, 0, 0.5)
        val mid10 = palette.sampleRgb(0.75f)
        assertEquals(0.5f, mid10.r, 1e-3f)
        assertEquals(0.5f, mid10.b, 1e-3f)
    }

    @Test
    fun `multi-light harmony rotation preserves pinned offsets while shifting around ring`() {
        val palette = CyclicPalette("Triad", listOf("#FF0000", "#00FF00", "#0000FF"))
        val targets = listOf(
            LightTarget("a", "A", directionVector = Vec3(-1f, 1f, 0f).normalized(), pinnedPaletteOffset = 0.0f),
            LightTarget("b", "B", directionVector = Vec3(0f, 1f, 1f).normalized(), pinnedPaletteOffset = 1f / 3f),
            LightTarget("c", "C", directionVector = Vec3(1f, 1f, 0f).normalized(), pinnedPaletteOffset = 2f / 3f),
        )

        val shifted = palette.sampleHarmonyColors(ringOffset = 1f / 3f, targets = targets)
        // A shifts from 0 -> 1/3 (Green), B shifts from 1/3 -> 2/3 (Blue), C wraps 2/3 + 1/3 -> 0 (Red)
        assertTrue(shifted.getValue("a").g > 0.95f)
        assertTrue(shifted.getValue("b").b > 0.95f)
        assertTrue(shifted.getValue("c").r > 0.95f)
    }

    @Test
    fun `L C R couch targets match closest 9 12 and 3 oclock colors on outer ring`() {
        val couchTargets = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH).targets
        val ringOffset = 2f / 7f // Stop #2 (#7B2CBF Purple) at 12 o'clock
        val colors = CyclicPalette.DEFAULT_WHEEL.sampleHarmonyColors(
            ringOffset = ringOffset,
            targets = couchTargets,
        )
        val left = colors.getValue(couchTargets[0].id)
        val center = colors.getValue(couchTargets[1].id)
        val right = colors.getValue(couchTargets[2].id)

        val ring9OClock = CyclicPalette.DEFAULT_WHEEL.sampleRgb(ringOffset + 0.75f)
        val ring12OClock = CyclicPalette.DEFAULT_WHEEL.sampleRgb(ringOffset + 0.00f)
        val ring3OClock = CyclicPalette.DEFAULT_WHEEL.sampleRgb(ringOffset + 0.25f)

        assertEquals(ring9OClock.r, left.r, 1e-5f)
        assertEquals(ring9OClock.g, left.g, 1e-5f)
        assertEquals(ring9OClock.b, left.b, 1e-5f)
        assertEquals(ring12OClock.r, center.r, 1e-5f)
        assertEquals(ring12OClock.g, center.g, 1e-5f)
        assertEquals(ring12OClock.b, center.b, 1e-5f)
        assertEquals(ring3OClock.r, right.r, 1e-5f)
        assertEquals(ring3OClock.g, right.g, 1e-5f)
        assertEquals(ring3OClock.b, right.b, 1e-5f)

        // Left bulb is warm red/coral (9 o'clock), Center is purple (12 o'clock), Right is blue/cyan (3 o'clock)
        assertTrue("Expected Left warm red/coral, got $left", left.r > left.b && left.r > 0.90f)
        assertTrue("Expected Center purple, got $center", center.r > 0.40f && center.b > 0.65f && center.g < 0.30f)
        assertTrue("Expected Right cyan/blue, got $right", right.b > right.r && right.b > 0.70f)
    }

    @Test
    fun `evaluateFrame produces valid CIE xy states for all bulbs and advances phase modulo 1`() {
        val targets = listOf(
            LightTarget("a", "A", directionVector = Vec3(-1f, 1f, 0f).normalized()),
            LightTarget("b", "B", directionVector = Vec3(0f, 1f, 1f).normalized()),
            LightTarget("c", "C", directionVector = Vec3(1f, 1f, -0.5f).normalized()),
        )
        val frame = SpatialAnimationEngine.evaluateFrame(
            targets = targets,
            palette = CyclicPalette.DEFAULT_WHEEL,
            mode = AnimationMode.LEFT_TO_RIGHT,
            phase = 0.5f,
            brightness = 0.7f,
        )
        assertEquals(3, frame.size)
        for ((_, state) in frame) {
            assertTrue(state.isOn)
            assertEquals(0.7f, state.brightness, 1e-4f)
            assertTrue(state.cieX!! in 0f..1f)
            assertTrue(state.cieY!! in 0f..1f)
        }

        val nextPhase = SpatialAnimationEngine.advancePhase(currentPhase = 0.9f, deltaMs = 500L, cyclesPerSecond = 0.5f)
        assertEquals(0.15f, nextPhase, 1e-5f)
    }

    @Test
    fun `color space rgb to CIE xy distinguishes primaries and converts back near white`() {
        val redXy = ColorSpace.rgbToCieXy(RgbColor(1f, 0f, 0f))
        val greenXy = ColorSpace.rgbToCieXy(RgbColor(0f, 1f, 0f))
        val blueXy = ColorSpace.rgbToCieXy(RgbColor(0f, 0f, 1f))
        val whiteXy = ColorSpace.rgbToCieXy(RgbColor.WHITE)

        assertEquals(0.640f, redXy.x, 0.005f)
        assertEquals(0.330f, redXy.y, 0.005f)
        assertEquals(0.300f, greenXy.x, 0.005f)
        assertEquals(0.600f, greenXy.y, 0.005f)
        assertEquals(0.150f, blueXy.x, 0.005f)
        assertEquals(0.060f, blueXy.y, 0.005f)
        assertEquals(0.313f, whiteXy.x, 0.005f)
        assertEquals(0.329f, whiteXy.y, 0.005f)

        val roundTripWhite = ColorSpace.cieXyToRgb(whiteXy.x, whiteXy.y, 1.0f)
        assertTrue(roundTripWhite.r > 0.95f && roundTripWhite.g > 0.95f && roundTripWhite.b > 0.95f)
        val roundTripRed = ColorSpace.cieXyToRgb(redXy.x, redXy.y, 1.0f)
        assertTrue(roundTripRed.r > 0.95f && roundTripRed.g < 0.05f && roundTripRed.b < 0.05f)
    }
}
