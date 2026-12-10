package com.vectorglow.ui

import com.vectorglow.data.model.LightAssignment
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ZoneAssignmentWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MoodScrimAndColorBarTest {

    @Test
    fun `scrim alpha returns zero at outer edges and at least 0_85 across center text span`() {
        // Default center parameters
        assertEquals(0.0f, MoodScrimMath.computeScrimAlpha(0.0f), 1e-5f)
        assertEquals(0.0f, MoodScrimMath.computeScrimAlpha(1.0f), 1e-5f)
        assertEquals(0.0f, MoodScrimMath.computeScrimAlpha(0.05f), 1e-5f)
        assertEquals(0.0f, MoodScrimMath.computeScrimAlpha(0.95f), 1e-5f)

        assertEquals(MoodScrimMath.CENTER_CORE_ALPHA, MoodScrimMath.computeScrimAlpha(0.5f), 1e-5f)
        assertTrue(MoodScrimMath.computeScrimAlpha(0.5f) >= 0.85f)

        // Entire default text span [0.30, 0.70] remains >= 0.85f
        for (i in 30..70) {
            val x = i / 100f
            val alpha = MoodScrimMath.computeScrimAlpha(x)
            assertTrue("Expected alpha >= 0.85f at x=$x, got $alpha", alpha >= 0.85f)
        }

        // Feather decays monotonically on both flanks
        val leftShoulder = MoodScrimMath.computeScrimAlpha(0.30f)
        val leftMid = MoodScrimMath.computeScrimAlpha(0.23f)
        val leftOuter = MoodScrimMath.computeScrimAlpha(0.16f)
        assertTrue(leftShoulder >= leftMid && leftMid > leftOuter && leftOuter == 0.0f)

        val rightShoulder = MoodScrimMath.computeScrimAlpha(0.70f)
        val rightMid = MoodScrimMath.computeScrimAlpha(0.77f)
        val rightOuter = MoodScrimMath.computeScrimAlpha(0.84f)
        assertTrue(rightShoulder >= rightMid && rightMid > rightOuter && rightOuter == 0.0f)
    }

    @Test
    fun `scrim alpha clamps extreme text widths and asymmetric browse padding while keeping outer edges vivid`() {
        val cases = listOf(
            Triple(0.44f, 0.25f, 0.14f), // asymmetric start=24dp, end=44dp with long title
            Triple(0.50f, 0.90f, 0.40f), // extreme oversized inputs clamped safely
            Triple(0.35f, 0.02f, 0.02f), // narrow minimum inputs
        )

        for ((center, halfW, feather) in cases) {
            assertEquals(
                "Left edge 0f must stay transparent for ($center, $halfW, $feather)",
                0.0f,
                MoodScrimMath.computeScrimAlpha(0.0f, center, halfW, feather),
                1e-5f,
            )
            assertEquals(
                "Right edge 1f must stay transparent for ($center, $halfW, $feather)",
                0.0f,
                MoodScrimMath.computeScrimAlpha(1.0f, center, halfW, feather),
                1e-5f,
            )
            val centerAlpha = MoodScrimMath.computeScrimAlpha(center, center, halfW, feather)
            assertTrue("Center alpha must be >= 0.85f, got $centerAlpha", centerAlpha >= 0.85f)

            val stops = MoodScrimMath.buildHorizontalScrimStops(center, halfW, feather)
            assertEquals(0.0f, stops.first().first, 1e-5f)
            assertEquals(0.0f, stops.first().second, 1e-5f)
            assertEquals(1.0f, stops.last().first, 1e-5f)
            assertEquals(0.0f, stops.last().second, 1e-5f)
            for (idx in 0 until stops.lastIndex) {
                assertTrue(stops[idx + 1].first > stops[idx].first)
            }
        }
    }

    @Test
    fun `color bar helper preserves 4-to-6 stops in order and sorts 3-stop moods Left Center Right`() {
        // 5-stop mood preserves exact palette_hex stop sequence left-to-right
        val polandIreland = MoodScene(
            title = "Poland vs. Ireland Match",
            paletteHex = listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"),
            wirePaletteHex = listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#DC143C", 0, 90),
                ZoneAssignmentWire("Center", "#FFFFFF", 1, 95),
                ZoneAssignmentWire("Right", "#009A44", 2, 90),
            ),
        )
        assertEquals(
            listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"),
            MoodColorBarHelper.resolveBarHexes(polandIreland),
        )

        // 3-stop mood (Brazil) where palette_hex had [Yellow, Green, Blue] but assignments put Left=Green, Center=Yellow, Right=Blue
        val brazil = MoodScene(
            title = "Brazil Football Night",
            paletteHex = listOf("#FFDF00", "#009C3B", "#002776"),
            wirePaletteHex = listOf("#FFDF00", "#009C3B", "#002776"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#009C3B", 1, 88),
                ZoneAssignmentWire("Center", "#FFDF00", 0, 95),
                ZoneAssignmentWire("Right", "#002776", 2, 85),
            ),
            assignments = listOf(
                LightAssignment("MAC_L", "left", "#009C3B", 0.88f),
                LightAssignment("MAC_C", "center", "#FFDF00", 0.95f),
                LightAssignment("MAC_R", "right", "#002776", 0.85f),
            ),
        )
        assertEquals(
            listOf("#009C3B", "#FFDF00", "#002776"),
            MoodColorBarHelper.resolveBarHexes(brazil),
        )
    }
}
