package com.vectorglow.ui

import com.vectorglow.data.model.LightAssignment
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ZoneAssignmentWire
import com.vectorglow.data.remote.MoodSearchMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoodScrimAndColorBarTest {

    @Test
    fun `bottom-up vertical fade stays transparent above 0_42 and rises smoothly to 0_42 at bottom`() {
        assertEquals(
            listOf(
                0.0f to 0.0f,
                0.42f to 0.0f,
                0.75f to 0.18f,
                1.0f to 0.42f,
            ),
            MoodScrimMath.BOTTOM_FADE_STOPS,
        )

        assertEquals(0.0f, MoodScrimMath.computeBottomFadeAlpha(0.0f), 1e-5f)
        assertEquals(0.0f, MoodScrimMath.computeBottomFadeAlpha(0.42f), 1e-5f)
        assertEquals(0.18f, MoodScrimMath.computeBottomFadeAlpha(0.75f), 1e-5f)
        assertEquals(0.42f, MoodScrimMath.computeBottomFadeAlpha(1.0f), 1e-5f)

        // Monotonic non-decreasing fade across [0.42, 1.0]
        var prev = 0.0f
        for (i in 0..100) {
            val alpha = MoodScrimMath.computeBottomFadeAlpha(i / 100f)
            assertTrue("Expected monotonic alpha at step $i: $alpha >= $prev", alpha >= prev - 1e-6f)
            prev = alpha
        }

        // Selection highlight and outward-feathering text shadow parameters
        assertEquals(0xFFD0D5DC, MoodScrimMath.ACTIVE_BORDER_HEX)
        assertEquals(0.72f, MoodScrimMath.ACTIVE_BORDER_ALPHA, 1e-5f)
        assertEquals(0.50f, MoodScrimMath.TEXT_SHADOW_ALPHA, 1e-5f)
        assertEquals(10f, MoodScrimMath.TEXT_SHADOW_BLUR_RADIUS, 1e-5f)
    }

    private fun testMood(idx: Int) = MoodScene(
        id = "m$idx",
        title = "Mood $idx",
        paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
    )

    @Test
    fun `circular scroll activates at 4 plus moods with scenes_size plus 1 cycle and trailing sentinel dot`() {
        val threeMoods = (0 until 3).map(::testMood)
        assertFalse(MoodBrowserListMath.isCircular(threeMoods.size))
        assertEquals(3, MoodBrowserListMath.cycleLength(threeMoods.size))
        assertEquals(3, MoodBrowserListMath.totalItemCount(threeMoods.size))
        assertEquals(MoodListSlot.Mood(threeMoods[2], 2), MoodBrowserListMath.slotAt(threeMoods, 2))
        assertNull(MoodBrowserListMath.slotAt(threeMoods, 3))

        val fourMoods = (0 until 4).map(::testMood)
        assertTrue(MoodBrowserListMath.isCircular(fourMoods.size))
        assertEquals(5, MoodBrowserListMath.cycleLength(fourMoods.size))

        val midStart = MoodBrowserListMath.middleCycleStart(fourMoods.size)
        assertEquals(MoodListSlot.Mood(fourMoods[0], 0), MoodBrowserListMath.slotAt(fourMoods, midStart))
        assertEquals(MoodListSlot.Mood(fourMoods[3], 3), MoodBrowserListMath.slotAt(fourMoods, midStart + 3))
        assertEquals(MoodListSlot.SentinelDot, MoodBrowserListMath.slotAt(fourMoods, midStart + 4))
        assertEquals(MoodListSlot.Mood(fourMoods[0], 0), MoodBrowserListMath.slotAt(fourMoods, midStart + 5))
        assertEquals(MoodListSlot.SentinelDot, MoodBrowserListMath.slotAt(fourMoods, midStart - 1))

        // Keys across two consecutive cycles must be strictly distinct
        val keys = (midStart until midStart + 10).map { idx ->
            MoodBrowserListMath.itemKey(fourMoods, idx)
        }.toSet()
        assertEquals(10, keys.size)
    }

    @Test
    fun `entry scroll index centers active mood in both finite and circular modes`() {
        assertNull(MoodBrowserListMath.resolveEntryScrollIndex(emptyList(), "m1"))

        val threeMoods = (0 until 3).map(::testMood)
        assertEquals(2, MoodBrowserListMath.resolveEntryScrollIndex(threeMoods, "m2"))
        assertNull(MoodBrowserListMath.resolveEntryScrollIndex(threeMoods, null))
        assertNull(MoodBrowserListMath.resolveEntryScrollIndex(threeMoods, "missing"))

        val fiveMoods = (0 until 5).map(::testMood)
        val midStart = MoodBrowserListMath.middleCycleStart(fiveMoods.size)
        assertEquals(midStart + 3, MoodBrowserListMath.resolveEntryScrollIndex(fiveMoods, "m3"))
        assertEquals(midStart, MoodBrowserListMath.resolveEntryScrollIndex(fiveMoods, null))
        assertEquals(midStart, MoodBrowserListMath.resolveEntryScrollIndex(fiveMoods, "missing"))
    }

    @Test
    fun `search picker loops with sentinel dot when combined entries are 4 plus and stays finite below 4`() {
        fun match(idx: Int, sim: Float, strong: Boolean) = MoodSearchMatch(
            scene = testMood(idx),
            similarity = sim,
            isStrongMatch = strong,
        )

        // ShowingMatches with 1 match + Create mood + Return = 3 combined (< 4) -> non-looping, match #1 at 0
        val oneStrong = MoodBrowserSearchState.ShowingMatches(
            transcript = "sunset",
            matches = listOf(match(0, 0.90f, true)),
        )
        val entries3 = SearchPickerMath.buildEntries(oneStrong)
        assertEquals(3, entries3.size)
        assertFalse(SearchPickerMath.isCircular(entries3.size))
        assertEquals(3, SearchPickerMath.totalItemCount(entries3.size))
        assertEquals(0, SearchPickerMath.initialCenterIndex(entries3))
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.Match(oneStrong.matches[0])),
            SearchPickerMath.slotAt(entries3, 0),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.CreateMood("sunset")),
            SearchPickerMath.slotAt(entries3, 1),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.ReturnToBrowser),
            SearchPickerMath.slotAt(entries3, 2),
        )
        assertNull(SearchPickerMath.slotAt(entries3, 3))

        // ShowingMatches with 2 matches + Create mood + Return = 4 combined (>= 4) -> circular (5-slot cycle), match #1 centered
        val twoStrong = MoodBrowserSearchState.ShowingMatches(
            transcript = "sunset",
            matches = listOf(match(0, 0.90f, true), match(1, 0.64f, false)),
        )
        val entries4 = SearchPickerMath.buildEntries(twoStrong)
        assertEquals(4, entries4.size)
        assertTrue(SearchPickerMath.isCircular(entries4.size))
        assertEquals(5, SearchPickerMath.cycleLength(entries4.size))
        val mid4 = SearchPickerMath.initialCenterIndex(entries4)
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.Match(twoStrong.matches[0])),
            SearchPickerMath.slotAt(entries4, mid4),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.CreateMood("sunset")),
            SearchPickerMath.slotAt(entries4, mid4 + 2),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.ReturnToBrowser),
            SearchPickerMath.slotAt(entries4, mid4 + 3),
        )
        assertEquals(SearchPickerSlot.SentinelDot, SearchPickerMath.slotAt(entries4, mid4 + 4))
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.Match(twoStrong.matches[0])),
            SearchPickerMath.slotAt(entries4, mid4 + 5),
        )

        // NoStrongMatch with 0 fallbacks -> [Create mood, Return] = 2 (< 4), non-looping, "Create mood" at 0
        val noStrongEmpty = MoodBrowserSearchState.NoStrongMatch(
            transcript = "aurora",
            isOffline = true,
            fallbackMatches = emptyList(),
        )
        val noStrongEmptyEntries = SearchPickerMath.buildEntries(noStrongEmpty)
        assertEquals(2, noStrongEmptyEntries.size)
        assertFalse(SearchPickerMath.isCircular(noStrongEmptyEntries.size))
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.CreateMood("aurora")),
            SearchPickerMath.slotAt(noStrongEmptyEntries, 0),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.ReturnToBrowser),
            SearchPickerMath.slotAt(noStrongEmptyEntries, 1),
        )

        // NoStrongMatch with 2 fallback matches + Create mood + Return = 4 combined -> "Create mood" at 0, Return at 1, fallbacks below
        val noStrongWithFallbacks = MoodBrowserSearchState.NoStrongMatch(
            transcript = "dusk",
            isOffline = false,
            fallbackMatches = listOf(match(0, 0.65f, false), match(1, 0.62f, false)),
        )
        val noStrongEntries = SearchPickerMath.buildEntries(noStrongWithFallbacks)
        assertEquals(4, noStrongEntries.size)
        assertTrue(SearchPickerMath.isCircular(noStrongEntries.size))
        val noStrongStart = SearchPickerMath.initialCenterIndex(noStrongEntries)
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.CreateMood("dusk")),
            SearchPickerMath.slotAt(noStrongEntries, noStrongStart),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.ReturnToBrowser),
            SearchPickerMath.slotAt(noStrongEntries, noStrongStart + 1),
        )
        assertEquals(
            SearchPickerSlot.Entry(SearchPickerEntry.Match(noStrongWithFallbacks.fallbackMatches[0])),
            SearchPickerMath.slotAt(noStrongEntries, noStrongStart + 2),
        )
        assertEquals(SearchPickerSlot.SentinelDot, SearchPickerMath.slotAt(noStrongEntries, noStrongStart + 4))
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
