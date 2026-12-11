package com.vectorglow.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BulbMapperAndAimVisualTest {

    @Test
    fun `bulb mapper uses 1-based zone-bulb labels and faint yellow highlight tokens`() {
        assertEquals("L·1", BulbMapperVisualMath.formatZoneBulbLabel(0.17f, 0))
        assertEquals("C·2", BulbMapperVisualMath.formatZoneBulbLabel(0.50f, 1))
        assertEquals("R·3", BulbMapperVisualMath.formatZoneBulbLabel(0.83f, 2))

        assertEquals(Color(0xFFFFBE6B), BulbMapperVisualMath.FallbackWarmAmber)
        assertEquals(Color(0xFFFFE082), BulbMapperVisualMath.FaintYellowHighlight)
        assertEquals(Color(0xFF143A47), BulbMapperVisualMath.SavePillFill)
        assertEquals(0.14f, BulbMapperVisualMath.ZONE_WASH_ALPHA, 1e-5f)
        assertEquals(0.45f, BulbMapperVisualMath.ZONE_EDGE_ALPHA, 1e-5f)
    }

    @Test
    fun `bulb mapper aligns L and R at equal vertical height with C higher above and clamps inside usable circle`() {
        val left = BulbMapperVisualMath.symmetricZoneCoordinate("left", 0)
        val center = BulbMapperVisualMath.symmetricZoneCoordinate("center", 1)
        val right = BulbMapperVisualMath.symmetricZoneCoordinate("right", 2)

        assertEquals(left.wY, right.wY, 1e-5f)
        assertTrue(center.wY > left.wY)
        assertEquals(0.50f, center.uX, 1e-5f)
        assertTrue(left.uX < 0.333f && right.uX > 0.667f)

        val w = 200f
        val h = 200f
        val yMin = 48f
        val yMax = 140f
        val inset = 18f

        val leftScreen = BulbMapperVisualMath.coordToScreenOffset(left, w, h, yMin, yMax, inset)
        val rightScreen = BulbMapperVisualMath.coordToScreenOffset(right, w, h, yMin, yMax, inset)
        val centerScreen = BulbMapperVisualMath.coordToScreenOffset(center, w, h, yMin, yMax, inset)

        assertEquals(leftScreen.y, rightScreen.y, 1e-4f)
        assertTrue(centerScreen.y < leftScreen.y)

        // Dragging into top clock or bottom Save Layout area clamps strictly inside [yMin, yMax]
        val clampedTop = BulbMapperVisualMath.screenOffsetToCoord(Offset(100f, 5f), w, h, yMin, yMax, inset)
        val clampedBot = BulbMapperVisualMath.screenOffsetToCoord(Offset(100f, 195f), w, h, yMin, yMax, inset)
        assertEquals(BulbMapperVisualMath.COORD_MAX_WY, clampedTop.wY, 1e-4f)
        assertEquals(BulbMapperVisualMath.COORD_MIN_WY, clampedBot.wY, 1e-4f)

        // Round-trip screen -> coord -> screen preserves position inside usable circle
        val probe = Offset(62f, 88f)
        val coord = BulbMapperVisualMath.screenOffsetToCoord(probe, w, h, yMin, yMax, inset)
        val back = BulbMapperVisualMath.coordToScreenOffset(coord, w, h, yMin, yMax, inset)
        assertEquals(probe.x, back.x, 1e-3f)
        assertEquals(probe.y, back.y, 1e-3f)

        // Saved coordinate is preserved instead of staggered
        val custom = BulbCoordinate(0.24f, 0.62f)
        val customTarget = LightTarget("id1", "Left", "left", Vec3(-1f, 0f, 0f), coordinate = custom)
        assertEquals(custom, BulbMapperVisualMath.resolveInitialCoordinate(customTarget, 2))
    }

    @Test
    fun `bulb mapper glow radius stays in 1_8x to 2_2x range and zone arcs cover L C R`() {
        val base = 11.5f
        val normalGlow = BulbMapperVisualMath.bulbGlowRadiusPx(base, isHighlighted = false)
        val activeGlow = BulbMapperVisualMath.bulbGlowRadiusPx(base, isHighlighted = true)
        assertTrue(normalGlow / base in 1.8f..2.2f)
        assertTrue(activeGlow / base in 1.8f..2.2f)
        assertTrue(activeGlow > normalGlow)

        val leftArcs = BulbMapperVisualMath.zoneArcRanges("left")
        assertEquals(1, leftArcs.size)
        assertEquals(109.47f, leftArcs[0].first, 0.05f)
        assertEquals(141.06f, leftArcs[0].second, 0.05f)

        val rightArcs = BulbMapperVisualMath.zoneArcRanges("right")
        assertEquals(1, rightArcs.size)
        assertEquals(-70.53f, rightArcs[0].first, 0.05f)
        assertEquals(141.06f, rightArcs[0].second, 0.05f)

        val centerArcs = BulbMapperVisualMath.zoneArcRanges("center")
        assertEquals(2, centerArcs.size)
    }

    @Test
    fun `aim screen resolves zone display labels without MAC addresses`() {
        assertEquals("Left", AimVisualMath.zoneDisplayLabel(RoomZone.LEFT))
        assertEquals("Center", AimVisualMath.zoneDisplayLabel(RoomZone.CENTER))
        assertEquals("Right", AimVisualMath.zoneDisplayLabel(RoomZone.RIGHT))
        assertNull(AimVisualMath.zoneDisplayLabel(null))
    }

    @Test
    fun `aim screen chooses dark ink on bright yellow or white and white on dark colors`() {
        assertTrue(AimVisualMath.shouldUseDarkInk(Color.Yellow, isLit = true))
        assertTrue(AimVisualMath.shouldUseDarkInk(Color.White, isLit = true))
        assertTrue(AimVisualMath.shouldUseDarkInk(Color(0xFFFFBE6B), isLit = true))

        assertFalse(AimVisualMath.shouldUseDarkInk(Color(0xFF002776), isLit = true))
        assertFalse(AimVisualMath.shouldUseDarkInk(Color(0xFF161A20), isLit = true))
        assertFalse(AimVisualMath.shouldUseDarkInk(Color.Yellow, isLit = false))
    }

    @Test
    fun `right edge brightness arc sweeps from bottom +42 deg up to top -42 deg`() {
        assertEquals(0f, AimVisualMath.arcSweepDeg(0f), 1e-4f)
        assertEquals(-42f, AimVisualMath.arcSweepDeg(0.5f), 1e-4f)
        assertEquals(-84f, AimVisualMath.arcSweepDeg(1f), 1e-4f)

        assertEquals(42f, AimVisualMath.arcThumbAngleDeg(0f), 1e-4f)
        assertEquals(0f, AimVisualMath.arcThumbAngleDeg(0.5f), 1e-4f)
        assertEquals(-42f, AimVisualMath.arcThumbAngleDeg(1f), 1e-4f)

        assertEquals(0, AimVisualMath.brightnessPercent(0f))
        assertEquals(74, AimVisualMath.brightnessPercent(0.74f))
        assertEquals(100, AimVisualMath.brightnessPercent(1f))
    }

    @Test
    fun `hanging lamp glow radius and alpha scale smoothly with live brightness`() {
        val rLow = AimVisualMath.scaledGlowRadiusPx(44f, brightness = 0.15f, isOn = true, dipActive = false)
        val rMid = AimVisualMath.scaledGlowRadiusPx(44f, brightness = 0.55f, isOn = true, dipActive = false)
        val rHigh = AimVisualMath.scaledGlowRadiusPx(44f, brightness = 1.0f, isOn = true, dipActive = false)
        assertTrue(rLow < rMid && rMid < rHigh)

        val aLow = AimVisualMath.scaledGlowAlpha(brightness = 0.15f, isOn = true, dipActive = false)
        val aHigh = AimVisualMath.scaledGlowAlpha(brightness = 1.0f, isOn = true, dipActive = false)
        assertTrue(aLow < aHigh)

        val aDip = AimVisualMath.scaledGlowAlpha(brightness = 1.0f, isOn = true, dipActive = true)
        assertTrue(aDip < aHigh)
    }
}
