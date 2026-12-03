package com.vectorglow.domain.animation

import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.domain.math.VectorMath
import kotlin.math.floor

/**
 * Seamless cyclic color ring `P(t)` defined for `t in [0, 1)` where `P(0) == P(1)` without seam.
 */
data class CyclicPalette(
    val title: String,
    val paletteHex: List<String>,
) {
    private val stops: List<RgbColor> = if (paletteHex.isEmpty()) {
        listOf(RgbColor.fromHex("#FF5A36"), RgbColor.fromHex("#FFB347"))
    } else {
        paletteHex.map { RgbColor.fromHex(it) }
    }

    fun sampleRgb(t: Float): RgbColor {
        if (stops.size == 1) return stops.first()
        val wrapped = VectorMath.wrapUnit(t)
        val scaled = wrapped * stops.size
        val indexA = floor(scaled).toInt().coerceIn(0, stops.lastIndex)
        val indexB = (indexA + 1) % stops.size
        val frac = scaled - indexA
        return ColorSpace.lerpRgb(stops[indexA], stops[indexB], frac)
    }

    fun sampleCieXy(t: Float): CieXy = ColorSpace.rgbToCieXy(sampleRgb(t))

    /**
     * Evaluates multi-light harmony rotation: shifts all pinned lights simultaneously by
     * [ringOffset] while preserving each bulb's relative `pinnedPaletteOffset`.
     */
    fun sampleHarmonyColors(
        ringOffset: Float,
        targets: List<LightTarget>,
    ): Map<String, RgbColor> {
        val count = targets.size.coerceAtLeast(1)
        return targets.mapIndexed { index, target ->
            val pin = target.pinnedPaletteOffset ?: (index.toFloat() / count.toFloat())
            val t = VectorMath.wrapUnit(pin + ringOffset)
            target.id to sampleRgb(t)
        }.toMap()
    }

    companion object {
        val DEFAULT_WHEEL = CyclicPalette(
            title = "Midsummer in Sweden",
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

        fun fromMoodScene(scene: MoodScene): CyclicPalette = CyclicPalette(
            title = scene.title,
            paletteHex = scene.paletteHex,
        )
    }
}
