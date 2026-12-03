package com.vectorglow.data.model

import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.SettingsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Phase 2 JSON contract alignment with `self_evaluation_hue_watch.md`:
 * - `BED` / `COUCH` anchor profiles (with `SOFA` alias compatibility)
 * - `(u_x, w_y)` coordinate serialization keys
 * - `{ title, palette_hex, assignments }` structured scene format
 */
class SceneSchemaAlignmentTest {

    @Test
    fun `anchor ids support BED COUCH and legacy SOFA alias`() {
        assertEquals(AnchorId.BED, AnchorId.fromName("bed"))
        assertEquals(AnchorId.COUCH, AnchorId.fromName("COUCH"))
        assertEquals(AnchorId.COUCH, AnchorId.fromName("SOFA"))
    }

    @Test
    fun `bulb coordinate serializes exact u_x and w_y field names`() {
        val defaults = DefaultProfiles.createDefaultProfiles()
        val bed = defaults.getValue(AnchorId.BED)
        assertEquals(3, bed.targets.size)
        assertTrue(bed.targets.all { it.coordinate != null })

        val encoded = SettingsCodec.encodeSettings(PersistedSettings(profiles = defaults))
        assertTrue(encoded.contains("\"u_x\":"))
        assertTrue(encoded.contains("\"w_y\":"))
        assertTrue(encoded.contains("\"anchor_profile\":\"BED\""))
        assertTrue(encoded.contains("\"anchor_profile\":\"COUCH\""))
    }

    @Test
    fun `default profiles use updated Hue MACs and migrate stale persisted MACs`() {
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
        assertEquals(AnchorId.BED, migrated.activeAnchor)
        assertEquals(ForearmAxis.MINUS_X, migrated.forearmAxis)
        assertEquals(
            DefaultProfiles.defaultLightIdSet,
            migrated.profiles.getValue(AnchorId.BED).targets.map { it.id }.toSet(),
        )
        assertEquals(
            listOf("left", "center", "right"),
            migrated.profiles.getValue(AnchorId.COUCH).targets.map { it.areaTag },
        )
        assertEquals(
            listOf(0.75f, 0.00f, 0.25f),
            migrated.profiles.getValue(AnchorId.COUCH).targets.map { it.pinnedPaletteOffset },
        )
        assertTrue(!SettingsCodec.needsMacMigration(migrated))
    }

    @Test
    fun `ringOffsetForUx maps L C R zones to 9 12 and 3 oclock ring positions`() {
        assertEquals(0.75f, DefaultProfiles.ringOffsetForUx(0.17f), 1e-5f)
        assertEquals(0.00f, DefaultProfiles.ringOffsetForUx(0.50f), 1e-5f)
        assertEquals(0.25f, DefaultProfiles.ringOffsetForUx(0.83f), 1e-5f)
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
