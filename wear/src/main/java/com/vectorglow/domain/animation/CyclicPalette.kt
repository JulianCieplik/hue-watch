package com.vectorglow.domain.animation

import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.ZonedLightTarget
import com.vectorglow.domain.math.VectorMath
import kotlin.math.floor

/**
 * Seamless cyclic color ring `P(t)` defined for `t in [0, 1)` where `P(0) == P(1)` without seam.
 */
data class CyclicPalette(
    val title: String,
    val paletteHex: List<String>,
    val id: String = title,
    val stopPositions: List<Float>? = null,
) {
    val colors: List<String> get() = paletteHex

    private val stops: List<RgbColor> = if (paletteHex.isEmpty()) {
        listOf(RgbColor.fromHex("#FF5A36"), RgbColor.fromHex("#FFB347"))
    } else {
        paletteHex.map { RgbColor.fromHex(it) }
    }

    private val resolvedPositions: List<Float> = run {
        val count = stops.size
        val custom = stopPositions
        if (custom != null && custom.size == count && count >= 2) {
            val clamped = custom.map { VectorMath.wrapUnit(it) }
            val strictlyIncreasing = clamped.zipWithNext().all { (a, b) -> b > a + 1e-4f }
            if (strictlyIncreasing && clamped.first() < 1e-4f) {
                clamped
            } else {
                List(count) { it.toFloat() / count.toFloat() }
            }
        } else {
            List(count) { it.toFloat() / count.toFloat() }
        }
    }

    fun sampleRgb(t: Float): RgbColor {
        if (stops.size == 1) return stops.first()
        val wrapped = VectorMath.wrapUnit(t)
        val n = stops.size
        for (i in 0 until n) {
            val startPos = resolvedPositions[i]
            val endPos = if (i == n - 1) resolvedPositions[0] + 1f else resolvedPositions[i + 1]
            val nextIdx = (i + 1) % n
            val u = if (wrapped < resolvedPositions[0]) wrapped + 1f else wrapped
            if (u <= endPos + 1e-6f || i == n - 1) {
                val span = (endPos - startPos).coerceAtLeast(1e-6f)
                val frac = ((u - startPos) / span).coerceIn(0f, 1f)
                return ColorSpace.lerpRgb(stops[i], stops[nextIdx], frac)
            }
        }
        return stops.first()
    }

    fun sampleCieXy(t: Float): CieXy = ColorSpace.rgbToCieXy(sampleRgb(t))

    /**
     * Builds explicit gradient stops holding each color solid across ~[holdFraction] (60%) of its
     * neighboring gaps and blending smoothly across the remaining ~40% to the next color, closing
     * back to `colors.first()` at `1.0f`.
     */
    fun buildSectorColorStops(holdFraction: Float = DEFAULT_SECTOR_HOLD_FRACTION): List<Pair<Float, RgbColor>> {
        if (stops.isEmpty()) return listOf(0f to RgbColor.WHITE, 1f to RgbColor.WHITE)
        if (stops.size == 1) return listOf(0f to stops.first(), 1f to stops.first())

        val n = stops.size
        val h = holdFraction.coerceIn(0f, 0.92f) * 0.5f

        val result = ArrayList<Pair<Float, RgbColor>>(n * 3 + 2)
        val firstGapNext = resolvedPositions[1] - resolvedPositions[0]
        val firstHoldEnd = (resolvedPositions[0] + firstGapNext * h).coerceIn(0f, 1f)
        result += 0f to stops[0]
        if (firstHoldEnd > 1e-4f) {
            result += firstHoldEnd to stops[0]
        }

        for (i in 1 until n) {
            val center = resolvedPositions[i]
            val prevGap = (center - resolvedPositions[i - 1]).coerceAtLeast(0f)
            val nextPos = if (i == n - 1) resolvedPositions[0] + 1f else resolvedPositions[i + 1]
            val nextGap = (nextPos - center).coerceAtLeast(0f)

            val startHold = (center - prevGap * h).coerceIn(0f, 1f)
            val endHold = (center + nextGap * h).coerceIn(0f, 1f)
            if (startHold > result.last().first + 1e-4f) {
                result += startHold to stops[i]
            }
            if (center > result.last().first + 1e-4f) {
                result += center to stops[i]
            }
            if (endHold > result.last().first + 1e-4f) {
                result += endHold to stops[i]
            }
        }

        val wrapGap = (resolvedPositions[0] + 1f - resolvedPositions.last()).coerceAtLeast(0f)
        val wrapHoldStart = (1f - wrapGap * h).coerceIn(0f, 1f)
        if (wrapHoldStart > result.last().first + 1e-4f) {
            result += wrapHoldStart to stops[0]
        }
        result += 1f to stops[0]
        return result
    }

    /** Evaluates the exact rendered ring color at normalized ring parameter [ringParam] in [0, 1]. */
    fun sampleSectorRingRgb(
        ringParam: Float,
        holdFraction: Float = DEFAULT_SECTOR_HOLD_FRACTION,
    ): RgbColor {
        val sectorStops = buildSectorColorStops(holdFraction)
        val u = VectorMath.wrapUnit(ringParam)
        for (i in 0 until sectorStops.lastIndex) {
            val (t0, c0) = sectorStops[i]
            val (t1, c1) = sectorStops[i + 1]
            if (u <= t1 + 1e-5f) {
                val span = (t1 - t0).coerceAtLeast(1e-6f)
                val frac = ((u - t0) / span).coerceIn(0f, 1f)
                return ColorSpace.lerpRgb(c0, c1, frac)
            }
        }
        return sectorStops.last().second
    }

    /**
     * Single shared helper mapping a fixed ring screen angle ([screenAngleDeg]) and scalar ring
     * rotation ([ringRotation]) to the exact rendered ring & bulb [RgbColor].
     */
    fun sampleRingColorAtScreenAngle(
        screenAngleDeg: Float,
        centerOffset: Float = PIN_OFFSET_CENTER,
        ringRotation: Float,
        holdFraction: Float = DEFAULT_SECTOR_HOLD_FRACTION,
    ): RgbColor = sampleSectorRingRgb(
        ringParam = sampleRingParameterAtScreenAngle(
            screenAngleDeg = screenAngleDeg,
            centerOffset = centerOffset,
            ringRotation = ringRotation,
        ),
        holdFraction = holdFraction,
    )

    /**
     * Evaluates multi-light harmony rotation across the fixed 12 / 4 / 8 markers: shifts all bulbs
     * simultaneously by scalar [ringOffset] using each bulb's stationary zone marker angle while
     * leaving `pinnedPaletteOffset` immutable.
     */
    fun sampleHarmonyColors(
        ringOffset: Float,
        targets: List<LightTarget>,
    ): Map<String, RgbColor> = targets.mapIndexed { index, target ->
        val zone = when {
            target.areaTag.equals("left", ignoreCase = true) -> "left"
            target.areaTag.equals("center", ignoreCase = true) -> "center"
            target.areaTag.equals("right", ignoreCase = true) -> "right"
            target.coordinate != null -> DefaultProfiles.areaTagForUx(target.coordinate.uX)
            else -> when (index % 3) {
                0 -> "left"
                1 -> "center"
                else -> "right"
            }
        }
        target.id to sampleRingColorAtScreenAngle(
            screenAngleDeg = fixedScreenAngleDegForZone(zone),
            centerOffset = PIN_OFFSET_CENTER,
            ringRotation = ringOffset,
        )
    }.toMap()

    fun sampleHarmonyColorsForZones(
        ringOffset: Float,
        zonedTargets: List<ZonedLightTarget>,
    ): Map<String, RgbColor> = zonedTargets.associate { zoned ->
        zoned.target.id to sampleRingColorAtScreenAngle(
            screenAngleDeg = fixedScreenAngleDegForZone(zoned.zone),
            centerOffset = PIN_OFFSET_CENTER,
            ringRotation = ringOffset,
        )
    }

    data class RingPinAngle(
        val targetId: String,
        val zone: String,
        val pinOffset: Float,
        val screenAngleDeg: Float,
    )

    companion object {
        const val DEFAULT_SECTOR_HOLD_FRACTION = 0.60f

        const val PIN_OFFSET_LEFT = 0.0f
        const val PIN_OFFSET_CENTER = 1f / 3f
        const val PIN_OFFSET_RIGHT = 2f / 3f

        const val FIXED_SCREEN_ANGLE_LEFT_DEG = -210f   // 8:00 (-120 deg from 12:00)
        const val FIXED_SCREEN_ANGLE_CENTER_DEG = -90f  // 12:00 (0 deg)
        const val FIXED_SCREEN_ANGLE_RIGHT_DEG = 30f    // 4:00 (+120 deg from 12:00)

        val DEFAULT_WHEEL = CyclicPalette(
            title = "Tap mic to paint",
            paletteHex = listOf(
                "#FFB347",
                "#F472B6",
                "#7B2CBF",
                "#38BDF8",
                "#06D6A0",
                "#84CC16",
                "#FF5A36",
            ),
        )

        fun buildAnchorAlignedStopPositions(stopCount: Int): List<Float> {
            val n = stopCount.coerceAtLeast(1)
            if (n <= 3) {
                return List(n) { idx -> idx.toFloat() / n.toFloat() }
            }
            val positions = ArrayList<Float>(n)
            positions += PIN_OFFSET_LEFT
            positions += PIN_OFFSET_CENTER
            positions += PIN_OFFSET_RIGHT
            val extraCount = n - 3
            for (k in 1..extraCount) {
                positions += PIN_OFFSET_RIGHT + (k.toFloat() / (extraCount + 1).toFloat()) * (1f / 3f)
            }
            return positions
        }

        fun fromMoodScene(
            scene: MoodScene,
            id: String = scene.title,
        ): CyclicPalette {
            val positions = if (scene.paletteHex.size >= 4 && scene.assignments.size >= 3) {
                buildAnchorAlignedStopPositions(scene.paletteHex.size)
            } else {
                null
            }
            return CyclicPalette(
                title = scene.title,
                paletteHex = scene.paletteHex,
                id = id,
                stopPositions = positions,
            )
        }

        fun fixedScreenAngleDegForZone(zone: String): Float = when (zone.trim().lowercase()) {
            "left" -> FIXED_SCREEN_ANGLE_LEFT_DEG
            "right" -> FIXED_SCREEN_ANGLE_RIGHT_DEG
            else -> FIXED_SCREEN_ANGLE_CENTER_DEG
        }

        @Suppress("UNUSED_PARAMETER")
        fun defaultPinOffsetForZone(zone: String, stopCount: Int = 3): Float = when (zone.trim().lowercase()) {
            "left" -> PIN_OFFSET_LEFT
            "right" -> PIN_OFFSET_RIGHT
            else -> PIN_OFFSET_CENTER
        }

        @Suppress("UNUSED_PARAMETER")
        fun resolveCenterOffset(zonedTargets: List<ZonedLightTarget>, stopCount: Int = 3): Float =
            PIN_OFFSET_CENTER

        /** Base rotation putting [centerOffset] at 12 o'clock (-90 deg) when ringRotation == 0f. */
        fun computeBaseAngleDeg(centerOffset: Float = PIN_OFFSET_CENTER): Float = -90f - (centerOffset * 360f)

        /**
         * Total rotation matching `sampleRingColorAtScreenAngle`:
         * rotating by `baseAngleDeg - ringRotation * 360f` keeps every stop `t = pin + rot`
         * centered under its fixed 12 / 4 / 8 screen sampling angle.
         */
        fun computeCanvasRotationDeg(
            centerOffset: Float = PIN_OFFSET_CENTER,
            ringRotation: Float,
        ): Float = computeBaseAngleDeg(centerOffset) - (ringRotation * 360f)

        /**
         * Stationary 12 / 4 / 8 (120-degree) sampling tick angles on the color ring:
         * Center = 12:00 (-90 deg), Right = 4:00 (+30 deg), Left = 8:00 (-210 deg).
         */
        @Suppress("UNUSED_PARAMETER")
        fun computePinAngles(
            zonedTargets: List<ZonedLightTarget>,
            centerOffset: Float = PIN_OFFSET_CENTER,
            stopCount: Int = 3,
        ): List<RingPinAngle> = zonedTargets.map { zoned ->
            val pin = defaultPinOffsetForZone(zoned.zone)
            val angleDeg = fixedScreenAngleDegForZone(zoned.zone)
            RingPinAngle(
                targetId = zoned.target.id,
                zone = zoned.zone,
                pinOffset = pin,
                screenAngleDeg = angleDeg,
            )
        }

        /** Inverse mapping: returns the palette parameter `t in [0, 1)` rendered at [screenAngleDeg]. */
        fun sampleRingParameterAtScreenAngle(
            screenAngleDeg: Float,
            centerOffset: Float = PIN_OFFSET_CENTER,
            ringRotation: Float,
        ): Float = VectorMath.wrapUnit(centerOffset + ringRotation + (screenAngleDeg + 90f) / 360f)
    }
}
