package com.vectorglow.data.model

import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.math.SpatialFieldProjector

/**
 * Default standalone 3-bulb COUCH calibration profile so Phase 1 runs immediately in demo mode or
 * as starting template before per-room calibration. Fresh installs start with zero saved moods.
 */
object DefaultProfiles {

    val defaultLightIds = listOf(
        "F4:EB:70:B8:6D:02",
        "CE:E7:F6:CA:D4:6A",
        "CA:85:47:17:BF:EB",
    )

    val defaultLightIdSet: Set<String> = defaultLightIds.toSet()

    /** Legacy Phase 1 dummy MACs replaced by automatic migration. */
    val legacyDummyLightIdSet: Set<String> = setOf(
        "F6:4A:14:8A:C5:56",
        "D4:1B:81:4C:92:10",
        "A8:9C:22:1F:77:03",
    )

    fun presetZoneCoordinate(index: Int): BulbCoordinate = when (index % 3) {
        0 -> BulbCoordinate(uX = 0.17f, wY = 0.45f) // L
        1 -> BulbCoordinate(uX = 0.50f, wY = 0.80f) // C (above couch)
        else -> BulbCoordinate(uX = 0.83f, wY = 0.45f) // R
    }

    fun areaTagForUx(uX: Float): String = when {
        uX < 0.333f -> "left"
        uX > 0.667f -> "right"
        else -> "center"
    }

    fun displayNameForUx(uX: Float): String = when {
        uX < 0.333f -> "Left"
        uX > 0.667f -> "Right"
        else -> "Center"
    }

    /**
     * Evenly spaced 12 / 4 / 8 (120-degree) ring offset fractions:
     * Left = 8 o'clock (`0f`), Center = 12 o'clock (`1/3f`), Right = 4 o'clock (`2/3f`).
     */
    fun ringOffsetForUx(uX: Float): Float =
        CyclicPalette.defaultPinOffsetForZone(areaTagForUx(uX))

    fun createDefaultProfiles(): Map<AnchorId, AnchorProfile> = mapOf(
        AnchorId.COUCH to AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(
                    id = defaultLightIds[0],
                    name = "Left",
                    areaTag = "left",
                    directionVector = Vec3(-0.68f, 0.72f, 0.05f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone("left"),
                    coordinate = presetZoneCoordinate(0),
                ),
                LightTarget(
                    id = defaultLightIds[1],
                    name = "Center",
                    areaTag = "center",
                    directionVector = Vec3(0.02f, 0.64f, 0.77f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone("center"),
                    coordinate = presetZoneCoordinate(1),
                ),
                LightTarget(
                    id = defaultLightIds[2],
                    name = "Right",
                    areaTag = "right",
                    directionVector = Vec3(0.68f, 0.72f, -0.05f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone("right"),
                    coordinate = presetZoneCoordinate(2),
                ),
            ),
        ),
    )

    fun withProjectedCoordinates(profile: AnchorProfile): AnchorProfile {
        val projected = SpatialFieldProjector.project(profile.targets).associateBy { it.id }
        val zonedById = MoodSpatialMapper.assignZonesViewerRelative(profile).associateBy { it.target.id }
        return profile.copy(
            id = AnchorId.COUCH,
            targets = profile.targets.map { target ->
                val coord = projected[target.id]?.coordinate ?: target.coordinate
                val zone = zonedById[target.id]?.zone
                val resolvedArea = zone ?: coord?.let { areaTagForUx(it.uX) } ?: target.areaTag
                val resolvedName = resolvedArea.replaceFirstChar { it.uppercase() }
                target.copy(
                    coordinate = coord,
                    areaTag = resolvedArea,
                    name = resolvedName,
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(resolvedArea),
                )
            },
        )
    }

    val builtInScenes: List<MoodScene> = emptyList()
}
