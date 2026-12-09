package com.vectorglow.domain.animation

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

data class RgbColor(
    val r: Float,
    val g: Float,
    val b: Float,
) {
    fun clamped(): RgbColor = RgbColor(
        r = r.coerceIn(0f, 1f),
        g = g.coerceIn(0f, 1f),
        b = b.coerceIn(0f, 1f),
    )

    fun toArgbInt(alpha: Int = 255): Int {
        val c = clamped()
        val a = alpha.coerceIn(0, 255)
        val ri = (c.r * 255f).roundToInt().coerceIn(0, 255)
        val gi = (c.g * 255f).roundToInt().coerceIn(0, 255)
        val bi = (c.b * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (ri shl 16) or (gi shl 8) or bi
    }

    fun toHex(): String {
        val c = clamped()
        val ri = (c.r * 255f).roundToInt().coerceIn(0, 255)
        val gi = (c.g * 255f).roundToInt().coerceIn(0, 255)
        val bi = (c.b * 255f).roundToInt().coerceIn(0, 255)
        return "#%02X%02X%02X".format(ri, gi, bi)
    }

    companion object {
        val BLACK = RgbColor(0f, 0f, 0f)
        val WHITE = RgbColor(1f, 1f, 1f)

        fun fromHex(hex: String): RgbColor {
            val clean = hex.trim().removePrefix("#")
            require(clean.length == 6 || clean.length == 8) {
                "Invalid hex color: '$hex'"
            }
            val rgbHex = if (clean.length == 8) clean.substring(2) else clean
            val value = rgbHex.toInt(16)
            val r = ((value shr 16) and 0xFF) / 255f
            val g = ((value shr 8) and 0xFF) / 255f
            val b = (value and 0xFF) / 255f
            return RgbColor(r, g, b)
        }
    }
}

data class CieXy(
    val x: Float,
    val y: Float,
)

/**
 * Pure Kotlin sRGB <-> CIE 1931 xy conversion using Hue Wide RGB D65 matrices.
 */
object ColorSpace {

    private const val D65_X = 0.3127f
    private const val D65_Y = 0.3290f

    fun srgbToLinear(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.04045f) {
            c / 12.92f
        } else {
            ((c + 0.055f) / 1.055f).pow(2.4f)
        }
    }

    fun linearToSrgb(channel: Float): Float {
        val c = channel.coerceAtLeast(0f)
        return if (c <= 0.0031308f) {
            (c * 12.92f).coerceIn(0f, 1f)
        } else {
            (1.055f * c.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
        }
    }

    fun rgbToCieXy(rgb: RgbColor): CieXy {
        val r = srgbToLinear(rgb.r)
        val g = srgbToLinear(rgb.g)
        val b = srgbToLinear(rgb.b)

        // Standard sRGB D65 -> CIE XYZ (IEC 61966-2-1), compatible with Hue Gamut C bulbs
        val xBig = r * 0.4124564f + g * 0.3575761f + b * 0.1804375f
        val yBig = r * 0.2126729f + g * 0.7151522f + b * 0.0721750f
        val zBig = r * 0.0193339f + g * 0.1191920f + b * 0.9503041f

        val sum = xBig + yBig + zBig
        if (sum < 1e-6f) {
            return CieXy(D65_X, D65_Y)
        }
        return CieXy(
            x = (xBig / sum).coerceIn(0f, 1f),
            y = (yBig / sum).coerceIn(0f, 1f),
        )
    }

    fun hexToCieXy(hex: String): CieXy = rgbToCieXy(RgbColor.fromHex(hex))

    fun cieXyToRgb(x: Float, y: Float, brightness: Float = 1.0f): RgbColor {
        val cx = x.coerceIn(0.0001f, 0.9999f)
        val cy = y.coerceIn(0.0001f, 0.9999f)
        val cz = (1f - cx - cy).coerceAtLeast(0f)

        val yBig = brightness.coerceIn(0f, 1f)
        if (yBig < 1e-5f) return RgbColor.BLACK

        val xBig = (yBig / cy) * cx
        val zBig = (yBig / cy) * cz

        var r = xBig * 3.2404542f - yBig * 1.5371385f - zBig * 0.4985314f
        var g = -xBig * 0.9692660f + yBig * 1.8760108f + zBig * 0.0415560f
        var b = xBig * 0.0556434f - yBig * 0.2040259f + zBig * 1.0572252f

        r = r.coerceAtLeast(0f)
        g = g.coerceAtLeast(0f)
        b = b.coerceAtLeast(0f)

        val maxChannel = max(r, max(g, b))
        if (maxChannel > 1f) {
            r /= maxChannel
            g /= maxChannel
            b /= maxChannel
        }

        return RgbColor(
            r = linearToSrgb(r),
            g = linearToSrgb(g),
            b = linearToSrgb(b),
        )
    }

    fun lerpRgb(a: RgbColor, b: RgbColor, t: Float): RgbColor {
        val f = t.coerceIn(0f, 1f)
        return RgbColor(
            r = a.r + (b.r - a.r) * f,
            g = a.g + (b.g - a.g) * f,
            b = a.b + (b.b - a.b) * f,
        )
    }
}
