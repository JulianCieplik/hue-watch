package com.vectorglow.data.model

import com.vectorglow.domain.math.SpatialFieldProjector

/**
 * Default standalone 3-bulb LCA004 calibration profiles and built-in scene presets so Phase 1
 * runs immediately in demo mode or as starting templates before per-room calibration.
 */
object DefaultProfiles {

    const val BED_SAFE_AMBER_HEX = "#FF6A1A"
    const val BED_SAFE_AMBER_CIE_X = 0.60f
    const val BED_SAFE_AMBER_CIE_Y = 0.38f
    const val BED_SAFE_AMBER_MIREK = 500

    val defaultLightIds = listOf(
        "F4:EB:70:B8:6D:02",
        "CE:E7:F6:CA:D4:6A",
        "CA:85:47:17:BF:EB",
    )

    val defaultLightIdSet: Set<String> = defaultLightIds.toSet()

    fun presetZoneCoordinate(index: Int): BulbCoordinate = when (index % 3) {
        0 -> BulbCoordinate(uX = 0.17f, wY = 0.45f) // L
        1 -> BulbCoordinate(uX = 0.50f, wY = 0.80f) // C (above couch/bed)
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
     * Clockwise fraction from 12 o'clock on the outer color ring so each bulb samples the
     * closest part of the ring: Left = 9 o'clock (0.75), Center = 12 o'clock (0.00),
     * Right = 3 o'clock (0.25).
     */
    fun ringOffsetForUx(uX: Float): Float = when {
        uX < 0.333f -> 0.75f
        uX > 0.667f -> 0.25f
        else -> 0.00f
    }

    fun createDefaultProfiles(): Map<AnchorId, AnchorProfile> = mapOf(
        AnchorId.BED to AnchorProfile(
            id = AnchorId.BED,
            targets = listOf(
                LightTarget(
                    id = defaultLightIds[0],
                    name = "Left",
                    areaTag = "left",
                    directionVector = Vec3(-0.65f, 0.75f, -0.05f).normalized(),
                    pinnedPaletteOffset = 0.75f,
                    coordinate = presetZoneCoordinate(0),
                ),
                LightTarget(
                    id = defaultLightIds[1],
                    name = "Center",
                    areaTag = "center",
                    directionVector = Vec3(0.0f, 0.62f, 0.78f).normalized(),
                    pinnedPaletteOffset = 0.00f,
                    coordinate = presetZoneCoordinate(1),
                ),
                LightTarget(
                    id = defaultLightIds[2],
                    name = "Right",
                    areaTag = "right",
                    directionVector = Vec3(0.65f, 0.75f, -0.05f).normalized(),
                    pinnedPaletteOffset = 0.25f,
                    coordinate = presetZoneCoordinate(2),
                ),
            ),
        ),
        AnchorId.COUCH to AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(
                    id = defaultLightIds[0],
                    name = "Left",
                    areaTag = "left",
                    directionVector = Vec3(-0.68f, 0.72f, 0.05f).normalized(),
                    pinnedPaletteOffset = 0.75f,
                    coordinate = presetZoneCoordinate(0),
                ),
                LightTarget(
                    id = defaultLightIds[1],
                    name = "Center",
                    areaTag = "center",
                    directionVector = Vec3(0.02f, 0.64f, 0.77f).normalized(),
                    pinnedPaletteOffset = 0.00f,
                    coordinate = presetZoneCoordinate(1),
                ),
                LightTarget(
                    id = defaultLightIds[2],
                    name = "Right",
                    areaTag = "right",
                    directionVector = Vec3(0.68f, 0.72f, -0.05f).normalized(),
                    pinnedPaletteOffset = 0.25f,
                    coordinate = presetZoneCoordinate(2),
                ),
            ),
        ),
    )

    fun withProjectedCoordinates(profile: AnchorProfile): AnchorProfile {
        val projected = SpatialFieldProjector.project(profile.targets).associateBy { it.id }
        return profile.copy(
            targets = profile.targets.map { target ->
                val coord = projected[target.id]?.coordinate ?: target.coordinate
                target.copy(
                    coordinate = coord,
                    areaTag = coord?.let { areaTagForUx(it.uX) } ?: target.areaTag,
                    pinnedPaletteOffset = coord?.let { ringOffsetForUx(it.uX) } ?: target.pinnedPaletteOffset,
                )
            },
        )
    }

    val builtInScenes: List<MoodScene> = listOf(
        MoodScene(
            title = "Midsummer in Sweden",
            paletteHex = listOf("#FFB347", "#84CC16", "#38BDF8", "#F472B6"),
            assignments = listOf(
                LightAssignment(defaultLightIds[0], "left", "#84CC16", 0.65f, true),
                LightAssignment(defaultLightIds[1], "center", "#FFB347", 0.75f, true),
                LightAssignment(defaultLightIds[2], "right", "#38BDF8", 0.65f, true),
            ),
            anchorProfile = AnchorId.COUCH,
        ),
        MoodScene(
            title = "Bedtime Ember",
            paletteHex = listOf("#FF3B1F", "#FF7B29", "#FFB347", "#B83227"),
            assignments = listOf(
                LightAssignment(defaultLightIds[0], "left", "#FF3B1F", 0.18f, true),
                LightAssignment(defaultLightIds[1], "center", "#B83227", 0.08f, true),
                LightAssignment(defaultLightIds[2], "right", "#FF7B29", 0.22f, true),
            ),
            anchorProfile = AnchorId.BED,
        ),
        MoodScene(
            title = "Nordic Aurora",
            paletteHex = listOf("#06D6A0", "#118AB2", "#7B2CBF", "#4CC9F0"),
            assignments = listOf(
                LightAssignment(defaultLightIds[0], "left", "#06D6A0", 0.50f, true),
                LightAssignment(defaultLightIds[1], "center", "#7B2CBF", 0.45f, true),
                LightAssignment(defaultLightIds[2], "right", "#4CC9F0", 0.55f, true),
            ),
            anchorProfile = AnchorId.COUCH,
        ),
        MoodScene(
            title = "Midnight Crimson",
            paletteHex = listOf("#7A0916", "#B83227", "#D95D39", "#54131B"),
            assignments = listOf(
                LightAssignment(defaultLightIds[0], "left", "#7A0916", 0.08f, true),
                LightAssignment(defaultLightIds[1], "center", "#54131B", 0.04f, true),
                LightAssignment(defaultLightIds[2], "right", "#B83227", 0.12f, true),
            ),
            anchorProfile = AnchorId.BED,
        ),
    )
}
