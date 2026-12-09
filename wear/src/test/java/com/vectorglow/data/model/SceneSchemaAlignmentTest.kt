package com.vectorglow.data.model

import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.SettingsCodec
import com.vectorglow.domain.animation.CyclicPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Phase 2 JSON contract alignment with `self_evaluation_hue_watch.md`:
 * - COUCH-only active anchor (legacy `BED` / `SOFA` handled without crash)
 * - `(u_x, w_y)` coordinate serialization keys
 * - `{ title, palette_hex, assignments }` structured scene format
 * - Zero starter moods on fresh install & one-time clean-slate reset preserving COUCH calibration
 */
class SceneSchemaAlignmentTest {

    @Test
    fun `anchor ids support BED COUCH and legacy SOFA alias`() {
        assertEquals(AnchorId.BED, AnchorId.fromName("bed"))
        assertEquals(AnchorId.COUCH, AnchorId.fromName("COUCH"))
        assertEquals(AnchorId.COUCH, AnchorId.fromName("SOFA"))
    }

    @Test
    fun `bulb coordinate serializes exact u_x and w_y field names for COUCH-only defaults with zero starter moods`() {
        val defaults = DefaultProfiles.createDefaultProfiles()
        assertEquals(setOf(AnchorId.COUCH), defaults.keys)
        val couch = defaults.getValue(AnchorId.COUCH)
        assertEquals(3, couch.targets.size)
        assertTrue(couch.targets.all { it.coordinate != null })
        assertTrue(DefaultProfiles.builtInScenes.isEmpty())

        val fresh = PersistedSettings()
        assertEquals(AnchorId.COUCH, fresh.activeAnchor)
        assertTrue(fresh.savedScenes.isEmpty())

        val encoded = SettingsCodec.encodeSettings(fresh)
        assertTrue(encoded.contains("\"u_x\":"))
        assertTrue(encoded.contains("\"w_y\":"))
        assertTrue(encoded.contains("\"anchor_profile\":\"COUCH\""))
        assertFalse(encoded.contains("\"anchor_profile\":\"BED\""))
    }

    @Test
    fun `default profiles use updated Hue MACs and migrate stale dummy MACs and legacy BED`() {
        assertEquals(
            listOf("F4:EB:70:B8:6D:02", "CE:E7:F6:CA:D4:6A", "CA:85:47:17:BF:EB"),
            DefaultProfiles.defaultLightIds,
        )

        val staleProfiles = mapOf(
            AnchorId.BED to AnchorProfile(
                id = AnchorId.BED,
                targets = listOf(
                    LightTarget("F6:4A:14:8A:C5:56", "Nightstand", directionVector = Vec3(-1f, 1f, 0f).normalized()),
                    LightTarget("D4:1B:81:4C:92:10", "Ceiling", directionVector = Vec3(0f, 1f, 1f).normalized()),
                    LightTarget("A8:9C:22:1F:77:03", "Floor", directionVector = Vec3(1f, 1f, 0f).normalized()),
                ),
            ),
        )
        val stale = PersistedSettings(
            activeAnchor = AnchorId.BED,
            forearmAxis = ForearmAxis.MINUS_X,
            profiles = staleProfiles,
        )
        assertTrue(SettingsCodec.needsMacMigration(stale))

        val migrated = SettingsCodec.migrateIfNeeded(stale)
        assertEquals(AnchorId.COUCH, migrated.activeAnchor)
        assertEquals(ForearmAxis.MINUS_X, migrated.forearmAxis)
        assertFalse(AnchorId.BED in migrated.profiles)
        assertEquals(
            DefaultProfiles.defaultLightIdSet,
            migrated.profiles.getValue(AnchorId.COUCH).targets.map { it.id }.toSet(),
        )
        assertEquals(
            listOf("left", "center", "right"),
            migrated.profiles.getValue(AnchorId.COUCH).targets.map { it.areaTag },
        )
        assertEquals(
            listOf(0.0f, 1f / 3f, 2f / 3f),
            migrated.profiles.getValue(AnchorId.COUCH).targets.map { it.pinnedPaletteOffset },
        )
        assertFalse(SettingsCodec.needsMacMigration(migrated))
    }

    @Test
    fun `cleanMoodResetV1 clears saved moods and BED while strictly preserving COUCH calibration`() {
        val customLeftVec = Vec3(-0.81f, 0.55f, 0.19f).normalized()
        val customCenterVec = Vec3(0.05f, 0.48f, 0.87f).normalized()
        val customRightVec = Vec3(0.77f, 0.62f, -0.14f).normalized()
        val calibratedCouch = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(
                    id = "AA:BB:CC:DD:EE:01",
                    name = "Left",
                    areaTag = "left",
                    directionVector = customLeftVec,
                    pinnedPaletteOffset = 0.75f,
                    coordinate = BulbCoordinate(0.14f, 0.42f),
                ),
                LightTarget(
                    id = "AA:BB:CC:DD:EE:02",
                    name = "Center",
                    areaTag = "center",
                    directionVector = customCenterVec,
                    pinnedPaletteOffset = 0.00f,
                    coordinate = BulbCoordinate(0.51f, 0.84f),
                ),
                LightTarget(
                    id = "AA:BB:CC:DD:EE:03",
                    name = "Right",
                    areaTag = "right",
                    directionVector = customRightVec,
                    pinnedPaletteOffset = 0.25f,
                    coordinate = BulbCoordinate(0.86f, 0.44f),
                ),
            ),
            forwardHeading = Vec3(0.1f, 0.99f, 0f).normalized(),
        )
        val legacyBed = AnchorProfile(
            id = AnchorId.BED,
            targets = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH).targets,
        )
        val legacySavedMood = MoodScene(
            title = "Legacy Starter Mood",
            paletteHex = listOf("#FF0000", "#00FF00", "#0000FF"),
            assignments = listOf(
                LightAssignment("AA:BB:CC:DD:EE:01", "left", "#FF0000", 0.7f, true),
                LightAssignment("AA:BB:CC:DD:EE:02", "center", "#00FF00", 0.8f, true),
                LightAssignment("AA:BB:CC:DD:EE:03", "right", "#0000FF", 0.7f, true),
            ),
            anchorProfile = AnchorId.COUCH,
            transcript = "old voice mood",
        )

        val beforeReset = SettingsCodec.decodeSettings(
            SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.BED,
                    forearmAxis = ForearmAxis.MINUS_X,
                    profiles = mapOf(AnchorId.BED to legacyBed, AnchorId.COUCH to calibratedCouch),
                    savedScenes = listOf(legacySavedMood),
                ),
            ),
        )

        // First load with cleanMoodResetV1 = true resets scenes & BED, keeps calibrated COUCH MACs/vectors
        val afterReset = SettingsCodec.migrateIfNeeded(beforeReset, applyCleanMoodResetV1 = true)
        assertEquals(AnchorId.COUCH, afterReset.activeAnchor)
        assertEquals(ForearmAxis.MINUS_X, afterReset.forearmAxis)
        assertEquals(setOf(AnchorId.COUCH), afterReset.profiles.keys)
        assertTrue(afterReset.savedScenes.isEmpty())

        val preservedCouch = afterReset.profiles.getValue(AnchorId.COUCH)
        assertEquals(listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"), preservedCouch.targets.map { it.id })
        assertEquals(customLeftVec, preservedCouch.targets[0].directionVector)
        assertEquals(customCenterVec, preservedCouch.targets[1].directionVector)
        assertEquals(customRightVec, preservedCouch.targets[2].directionVector)
        assertEquals(BulbCoordinate(0.14f, 0.42f), preservedCouch.targets[0].coordinate)
        assertEquals(BulbCoordinate(0.51f, 0.84f), preservedCouch.targets[1].coordinate)
        assertEquals(BulbCoordinate(0.86f, 0.44f), preservedCouch.targets[2].coordinate)
        assertEquals(
            listOf(CyclicPalette.PIN_OFFSET_LEFT, CyclicPalette.PIN_OFFSET_CENTER, CyclicPalette.PIN_OFFSET_RIGHT),
            preservedCouch.targets.map { it.pinnedPaletteOffset },
        )

        // Subsequent launch AFTER clean reset flag is already set preserves newly generated moods
        val newMood = MoodScene(
            title = "Poland vs Ireland",
            paletteHex = listOf("#DC143C", "#FFFFFF", "#169B62"),
            assignments = listOf(
                LightAssignment("AA:BB:CC:DD:EE:01", "left", "#DC143C", 0.9f, true),
                LightAssignment("AA:BB:CC:DD:EE:02", "center", "#FFFFFF", 0.95f, true),
                LightAssignment("AA:BB:CC:DD:EE:03", "right", "#169B62", 0.9f, true),
            ),
            anchorProfile = AnchorId.COUCH,
            transcript = "Poland vs Ireland",
        )
        val afterSavingNewMood = SettingsCodec.decodeSettings(
            SettingsCodec.encodeSettings(afterReset.copy(savedScenes = listOf(newMood))),
        )
        val nextAppLaunch = SettingsCodec.migrateIfNeeded(afterSavingNewMood, applyCleanMoodResetV1 = false)
        assertEquals(listOf("Poland vs Ireland"), nextAppLaunch.savedScenes.map { it.title })
        assertEquals(listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"), nextAppLaunch.profiles.getValue(AnchorId.COUCH).targets.map { it.id })
    }

    @Test
    fun `ringOffsetForUx maps L C R zones to 8 12 and 4 oclock ring positions`() {
        assertEquals(0.0f, DefaultProfiles.ringOffsetForUx(0.17f), 1e-5f)
        assertEquals(1f / 3f, DefaultProfiles.ringOffsetForUx(0.50f), 1e-5f)
        assertEquals(2f / 3f, DefaultProfiles.ringOffsetForUx(0.83f), 1e-5f)
    }

    @Test
    fun `mood scene matches title palette_hex assignments JSON structure`() {
        val raw = """
            {
              "title": "Midsummer in Sweden",
              "palette_hex": ["#FFB347", "#84CC16", "#38BDF8"],
              "assignments": [
                {"hue_light_id": "F6:4A:14:8A:C5:56", "area_tag": "nightstand", "hex": "#FFB347", "brightness": 0.72, "on": true},
                {"hue_light_id": "D4:1B:81:4C:92:10", "area_tag": "ceiling", "hex": "#38BDF8", "brightness": 0.80, "on": true}
              ],
              "anchor_profile": "COUCH",
              "transcript": "Midsummer in Sweden"
            }
        """.trimIndent()

        val decoded = SettingsCodec.decodeScene(raw)
        assertEquals("Midsummer in Sweden", decoded.title)
        assertEquals(listOf("#FFB347", "#84CC16", "#38BDF8"), decoded.paletteHex)
        assertEquals(2, decoded.assignments.size)
        assertEquals("nightstand", decoded.assignments[0].areaTag)
        assertEquals(AnchorId.COUCH, decoded.anchorProfile)

        val reencoded = SettingsCodec.encodeScene(decoded)
        assertTrue(reencoded.contains("\"title\":"))
        assertTrue(reencoded.contains("\"palette_hex\":"))
        assertTrue(reencoded.contains("\"assignments\":"))
    }
}
