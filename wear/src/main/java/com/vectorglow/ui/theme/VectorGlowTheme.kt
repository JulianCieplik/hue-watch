package com.vectorglow.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme

/**
 * Pure black `#000000` OLED nighttime palette with dim crimson/amber accents so the watch can
 * be operated at 03:00 without blinding light emission.
 */
object NightPalette {
    val Black = Color(0xFF000000)
    val SurfaceDark = Color(0xFF100C0B)
    val SurfaceDim = Color(0xFF1B1311)
    val EmberRed = Color(0xFFD94A2B)
    val SoftAmber = Color(0xFFE09132)
    val DimText = Color(0xFFD6C2B4)
    val MutedText = Color(0xFF8C776B)
    val BorderHairline = Color(0xFF2D1E19)
}

private val VectorGlowColorScheme = ColorScheme(
    primary = NightPalette.EmberRed,
    onPrimary = NightPalette.Black,
    primaryContainer = Color(0xFF3A120A),
    onPrimaryContainer = NightPalette.SoftAmber,
    secondary = NightPalette.SoftAmber,
    onSecondary = NightPalette.Black,
    secondaryContainer = NightPalette.SurfaceDim,
    onSecondaryContainer = NightPalette.DimText,
    background = NightPalette.Black,
    onBackground = NightPalette.DimText,
    surfaceContainerLow = NightPalette.SurfaceDark,
    surfaceContainer = NightPalette.SurfaceDim,
    surfaceContainerHigh = Color(0xFF261B18),
    onSurface = NightPalette.DimText,
    onSurfaceVariant = NightPalette.MutedText,
    outline = NightPalette.BorderHairline,
    outlineVariant = Color(0xFF221613),
    error = Color(0xFFB83227),
    onError = NightPalette.Black,
)

@Composable
fun VectorGlowTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = VectorGlowColorScheme,
        content = content,
    )
}
