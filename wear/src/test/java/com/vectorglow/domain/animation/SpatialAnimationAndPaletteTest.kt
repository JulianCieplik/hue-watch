package com.vectorglow.domain.animation

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.AnimationMode
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.SettingsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `L C R couch targets use 8 12 and 4 oclock 120 degree spacing on outer ring`() {
        val couchProfile = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
        val couchTargets = couchProfile.targets
        val zoned = MoodSpatialMapper.assignZonesViewerRelative(couchProfile)
        val centerOffset = CyclicPalette.resolveCenterOffset(zoned, stopCount = couchTargets.size)
        assertEquals(1f / 3f, centerOffset, 1e-5f)

        val pins = CyclicPalette.computePinAngles(
            zonedTargets = zoned,
            centerOffset = centerOffset,
            stopCount = couchTargets.size,
        )
        assertEquals(3, pins.size)
        assertEquals(-210f, pins[0].screenAngleDeg, 1e-3f)
        assertEquals(-90f, pins[1].screenAngleDeg, 1e-3f)
        assertEquals(30f, pins[2].screenAngleDeg, 1e-3f)

        val ringOffset = 2f / 7f
        val colors = CyclicPalette.DEFAULT_WHEEL.sampleHarmonyColors(
            ringOffset = ringOffset,
            targets = couchTargets,
        )
        val left = colors.getValue(couchTargets[0].id)
        val center = colors.getValue(couchTargets[1].id)
        val right = colors.getValue(couchTargets[2].id)

        val ring8OClock = CyclicPalette.DEFAULT_WHEEL.sampleRingColorAtScreenAngle(-210f, 1f / 3f, ringOffset)
        val ring12OClock = CyclicPalette.DEFAULT_WHEEL.sampleRingColorAtScreenAngle(-90f, 1f / 3f, ringOffset)
        val ring4OClock = CyclicPalette.DEFAULT_WHEEL.sampleRingColorAtScreenAngle(30f, 1f / 3f, ringOffset)

        assertEquals(ring8OClock.r, left.r, 1e-5f)
        assertEquals(ring8OClock.g, left.g, 1e-5f)
        assertEquals(ring8OClock.b, left.b, 1e-5f)
        assertEquals(ring12OClock.r, center.r, 1e-5f)
        assertEquals(ring12OClock.g, center.g, 1e-5f)
        assertEquals(ring12OClock.b, center.b, 1e-5f)
        assertEquals(ring4OClock.r, right.r, 1e-5f)
        assertEquals(ring4OClock.g, right.g, 1e-5f)
        assertEquals(ring4OClock.b, right.b, 1e-5f)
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

    @Test
    fun `ring rotation across +30 +90 and +180 keeps markers fixed at 12 4 8 and matches bulb colors`() {
        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget("mac_L", "Left", areaTag = "left", directionVector = Vec3(-0.7f, 0.7f, 0f).normalized(), pinnedPaletteOffset = 0f),
                LightTarget("mac_C", "Center", areaTag = "center", directionVector = Vec3(0f, 0.7f, 0.7f).normalized(), pinnedPaletteOffset = 1f / 3f),
                LightTarget("mac_R", "Right", areaTag = "right", directionVector = Vec3(0.7f, 0.7f, 0f).normalized(), pinnedPaletteOffset = 2f / 3f),
            ),
        )
        val palettes = listOf(
            CyclicPalette.DEFAULT_WHEEL,
            CyclicPalette("Three Distinct Colors", listOf("#FF0000", "#FFFF00", "#0000FF")),
            CyclicPalette(
                title = "Poland vs Ireland Match",
                paletteHex = listOf("#DC143C", "#FFFFFF", "#169B62", "#FFFFFF", "#FF8800"),
                stopPositions = CyclicPalette.buildAnchorAlignedStopPositions(5),
            ),
        )
        // Rotate by 0 deg, +30 deg, +90 deg, +180 deg, +120 deg
        val rotations = listOf(0f, 30f / 360f, 90f / 360f, 180f / 360f, 1f / 3f)

        for (palette in palettes) {
            val zoned = MoodSpatialMapper.assignZonesViewerRelative(profile)
            val centerOffset = CyclicPalette.resolveCenterOffset(zoned)
            assertEquals(1f / 3f, centerOffset, 1e-5f)

            val pins = CyclicPalette.computePinAngles(zoned, centerOffset).associateBy { it.zone }
            // Markers remain strictly fixed at 12:00 (-90), 4:00 (+30), 8:00 (-210) — never 12/3/6 or 12/3/9
            assertEquals(-210f, pins.getValue("left").screenAngleDeg, 1e-3f)
            assertEquals(-90f, pins.getValue("center").screenAngleDeg, 1e-3f)
            assertEquals(30f, pins.getValue("right").screenAngleDeg, 1e-3f)

            for (rot in rotations) {
                val expectedBulbColors = palette.sampleHarmonyColors(rot, profile.targets)
                // Target pinnedPaletteOffset values are untouched during ring rotation
                assertEquals(
                    listOf(0f, 1f / 3f, 2f / 3f),
                    profile.targets.map { it.pinnedPaletteOffset },
                )
                for (zone in listOf("left", "center", "right")) {
                    val pin = pins.getValue(zone)
                    val colorUnderMarker = palette.sampleRingColorAtScreenAngle(
                        screenAngleDeg = pin.screenAngleDeg,
                        centerOffset = centerOffset,
                        ringRotation = rot,
                    )
                    val bulbColor = expectedBulbColors.getValue(pin.targetId)
                    assertEquals(bulbColor.r, colorUnderMarker.r, 1e-4f)
                    assertEquals(bulbColor.g, colorUnderMarker.g, 1e-4f)
                    assertEquals(bulbColor.b, colorUnderMarker.b, 1e-4f)
                }
            }
        }
    }

    @Test
    fun `sector color stops hold solid colors across 60 percent of each sector and close loop cleanly`() {
        val triad = CyclicPalette("Three Distinct Colors", listOf("#FF0000", "#FFFF00", "#0000FF"))
        val stops = triad.buildSectorColorStops()

        assertEquals(0f, stops.first().first, 1e-5f)
        assertEquals(1f, stops.last().first, 1e-5f)
        assertEquals(stops.first().second.toHex(), stops.last().second.toHex())
        for (i in 0 until stops.lastIndex) {
            assertTrue(stops[i + 1].first >= stops[i].first)
        }

        // Solid holds inside +-10% around 0 (Red), 1/3 (Yellow), and 2/3 (Blue)
        assertEquals("#FF0000", triad.sampleSectorRingRgb(0.08f).toHex())
        assertEquals("#FF0000", triad.sampleSectorRingRgb(0.92f).toHex())
        assertEquals("#FFFF00", triad.sampleSectorRingRgb(1f / 3f - 0.08f).toHex())
        assertEquals("#FFFF00", triad.sampleSectorRingRgb(1f / 3f + 0.08f).toHex())
        assertEquals("#0000FF", triad.sampleSectorRingRgb(2f / 3f - 0.08f).toHex())
        assertEquals("#0000FF", triad.sampleSectorRingRgb(2f / 3f + 0.08f).toHex())
    }

    @Test
    fun `fresh install zero starter moods and legacy BED or quarter-turn migration keep COUCH 12 4 8 spacing`() {
        val expectedOffsets = listOf(0f, 1f / 3f, 2f / 3f)
        val expectedPinAngles = listOf(-210f, -90f, 30f) // 8:00, 12:00, 4:00 (120 degrees apart)

        // 1. Fresh install defaults (COUCH-only, zero saved moods)
        val fresh = PersistedSettings()
        assertEquals(AnchorId.COUCH, fresh.activeAnchor)
        assertEquals(setOf(AnchorId.COUCH), fresh.profiles.keys)
        assertTrue(fresh.savedScenes.isEmpty())
        assertFalse(SettingsCodec.needsMacMigration(fresh))
        val couchProfile = fresh.profiles.getValue(AnchorId.COUCH)
        val zonedFresh = MoodSpatialMapper.assignZonesViewerRelative(couchProfile)
        val pinsFresh = CyclicPalette.computePinAngles(zonedFresh)
        assertEquals(expectedOffsets, couchProfile.targets.map { it.pinnedPaletteOffset })
        expectedPinAngles.forEachIndexed { idx, expectedDeg ->
            assertEquals(expectedDeg, pinsFresh[idx].screenAngleDeg, 1e-3f)
        }

        // 2. Legacy persisted JSON with BED profile, quarter-turn 9/12/3 offsets, and legacy scenes
        val legacyOffsetsByZone = mapOf("left" to 0.75f, "center" to 0.00f, "right" to 0.25f)
        val legacyCouch = couchProfile.copy(
            targets = couchProfile.targets.map { target ->
                target.copy(pinnedPaletteOffset = legacyOffsetsByZone.getValue(target.areaTag))
            },
        )
        val legacyBed = AnchorProfile(
            id = AnchorId.BED,
            targets = legacyCouch.targets,
        )
        val legacyVoiceScene = SettingsCodec.decodeScene(
            """
            {
              "title": "Four Stop Mood",
              "palette_hex": ["#FF0000", "#00FF00", "#0000FF", "#FFFF00"],
              "assignments": [
                {"hue_light_id": "F4:EB:70:B8:6D:02", "area_tag": "left", "hex": "#FFFF00", "brightness": 0.75, "on": true},
                {"hue_light_id": "CE:E7:F6:CA:D4:6A", "area_tag": "center", "hex": "#FF0000", "brightness": 0.75, "on": true},
                {"hue_light_id": "CA:85:47:17:BF:EB", "area_tag": "right", "hex": "#00FF00", "brightness": 0.75, "on": true}
              ],
              "anchor_profile": "COUCH",
              "transcript": "Four stop voice scene"
            }
            """.trimIndent(),
        )
        val legacyEncoded = SettingsCodec.encodeSettings(
            PersistedSettings(
                activeAnchor = AnchorId.BED,
                profiles = mapOf(AnchorId.BED to legacyBed, AnchorId.COUCH to legacyCouch),
                savedScenes = listOf(legacyVoiceScene),
            ),
        )
        val decodedLegacy = SettingsCodec.decodeSettings(legacyEncoded)
        assertTrue(SettingsCodec.needsMacMigration(decodedLegacy))

        val migrated = SettingsCodec.migrateIfNeeded(decodedLegacy, applyCleanMoodResetV1 = true)
        assertFalse(SettingsCodec.needsMacMigration(migrated))
        assertEquals(AnchorId.COUCH, migrated.activeAnchor)
        assertEquals(setOf(AnchorId.COUCH), migrated.profiles.keys)
        assertTrue(migrated.savedScenes.isEmpty())

        val migratedCouch = migrated.profiles.getValue(AnchorId.COUCH)
        val pinsMigrated = CyclicPalette.computePinAngles(
            MoodSpatialMapper.assignZonesViewerRelative(migratedCouch),
        )
        assertEquals(expectedOffsets, migratedCouch.targets.map { it.pinnedPaletteOffset })
        expectedPinAngles.forEachIndexed { idx, expectedDeg ->
            assertEquals(expectedDeg, pinsMigrated[idx].screenAngleDeg, 1e-3f)
        }
    }
}
