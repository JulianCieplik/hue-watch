package com.vectorglow.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.RoomZone
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.gesture.GestureMode
import com.vectorglow.domain.gesture.HapticCue
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

internal object AimVisualMath {
    const val ARC_TOP_ANGLE_DEG = -42f
    const val ARC_BOTTOM_ANGLE_DEG = 42f
    const val ARC_TOTAL_SPAN_DEG = 84f
    const val SUN_ICON_ANGLE_DEG = -54f
    const val MOON_ICON_ANGLE_DEG = 54f
    const val LUMINANCE_DARK_INK_THRESHOLD = 0.36f

    val WarmFallbackColor = Color(0xFFFFBE6B)
    val IdleGlassFill = Color(0xFF161A20)
    val DarkInk = Color(0xFF121418)
    val CyanAccent = Color(0xFF4DD0E1)
    val ArcGoldBottom = Color(0xFFE09132)
    val ArcMintTop = Color(0xFFB8F5DC)

    fun bulbNumberForTarget(targets: List<LightTarget>, targetId: String?): Int? {
        if (targetId == null) return null
        val index = targets.indexOfFirst { it.id == targetId }
        return if (index >= 0) index + 1 else null
    }

    fun zoneDisplayLabel(zone: RoomZone?): String? = zone?.displayLabel

    fun relativeLuminance(color: Color): Float {
        val r = ColorSpace.srgbToLinear(color.red)
        val g = ColorSpace.srgbToLinear(color.green)
        val b = ColorSpace.srgbToLinear(color.blue)
        return (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
    }

    fun shouldUseDarkInk(globeColor: Color, isLit: Boolean): Boolean =
        isLit && relativeLuminance(globeColor) >= LUMINANCE_DARK_INK_THRESHOLD

    fun brightnessPercent(brightness: Float): Int =
        (brightness.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)

    /** Bottom (+42°, 0%) upward toward top (-42°, 100%). */
    fun arcThumbAngleDeg(brightness: Float): Float =
        ARC_BOTTOM_ANGLE_DEG - ARC_TOTAL_SPAN_DEG * brightness.coerceIn(0f, 1f)

    /** Negative sweep from +42° upward along the right perimeter. */
    fun arcSweepDeg(brightness: Float): Float =
        -ARC_TOTAL_SPAN_DEG * brightness.coerceIn(0f, 1f)

    fun scaledGlowFactor(brightness: Float, isOn: Boolean, dipActive: Boolean): Float {
        val base = if (isOn) brightness.coerceIn(0.15f, 1f) else 0.15f
        return if (dipActive) (base * 0.32f).coerceAtLeast(0.10f) else base
    }

    fun scaledGlowRadiusPx(
        lampRadiusPx: Float,
        brightness: Float,
        isOn: Boolean,
        dipActive: Boolean,
    ): Float {
        val factor = scaledGlowFactor(brightness, isOn, dipActive)
        return lampRadiusPx * (1.35f + 0.80f * factor)
    }

    fun scaledGlowAlpha(brightness: Float, isOn: Boolean, dipActive: Boolean): Float {
        val factor = scaledGlowFactor(brightness, isOn, dipActive)
        return (0.15f + 0.45f * factor).coerceIn(0.12f, 0.62f)
    }
}

@Composable
fun AimingScreen(
    uiState: VectorGlowUiState,
    onCenterTap: () -> Unit,
) {
    val aimedZone = uiState.aimedZone ?: ZoneAimUiMath.computeAimedZoneState(
        profile = uiState.activeProfile,
        gesture = uiState.gesture,
        lightStates = uiState.lightStates,
        intendedLightStates = uiState.intendedLightStates,
    )
    val dimProgress = when {
        uiState.gesture.mode == GestureMode.DIMMING -> uiState.gesture.targetBrightness
        aimedZone != null -> aimedZone.brightness
        else -> null
    }

    val isZoneOn = aimedZone != null &&
        aimedZone.isOn &&
        ((dimProgress ?: aimedZone.brightness) > 0.005f)
    val liveBrightness = (dimProgress ?: aimedZone?.brightness ?: 0.5f).coerceIn(0f, 1f)
    val zoneColor = if (aimedZone != null) {
        Color(aimedZone.colorArgb)
    } else {
        AimVisualMath.WarmFallbackColor
    }

    // Track pitch brightness direction to brighten Sun (up) or Moon (down)
    var pitchTrend by remember { mutableIntStateOf(0) }
    var lastObservedBrightness by remember { mutableFloatStateOf(liveBrightness) }
    var trendStamp by remember { mutableIntStateOf(0) }

    LaunchedEffect(aimedZone?.zone, dimProgress) {
        if (aimedZone == null || dimProgress == null) {
            pitchTrend = 0
        } else {
            val delta = dimProgress - lastObservedBrightness
            if (delta > 0.008f) {
                pitchTrend = 1
                trendStamp++
            } else if (delta < -0.008f) {
                pitchTrend = -1
                trendStamp++
            }
            lastObservedBrightness = dimProgress
        }
    }

    LaunchedEffect(trendStamp) {
        if (trendStamp > 0) {
            delay(450L)
            pitchTrend = 0
        }
    }

    val sunAlpha by animateFloatAsState(
        targetValue = when {
            aimedZone == null -> 0.28f
            pitchTrend > 0 -> 0.98f
            else -> 0.52f
        },
        animationSpec = tween(durationMillis = 180),
        label = "sunAlpha",
    )
    val moonAlpha by animateFloatAsState(
        targetValue = when {
            aimedZone == null -> 0.28f
            pitchTrend < 0 -> 0.98f
            else -> 0.52f
        },
        animationSpec = tween(durationMillis = 180),
        label = "moonAlpha",
    )

    // Roll-down confirmation pulse around the hanging lamp
    var prevMode by remember { mutableStateOf(uiState.gesture.mode) }
    val confirmPulse = remember { Animatable(1f) }
    var stillnessLockFeedbackZone by remember { mutableStateOf<RoomZone?>(null) }
    LaunchedEffect(uiState.gesture.mode, uiState.gesture.hapticCues) {
        val confirmed = HapticCue.DimConfirmed in uiState.gesture.hapticCues ||
            (prevMode != GestureMode.PAUSED && uiState.gesture.mode == GestureMode.PAUSED)
        prevMode = uiState.gesture.mode
        if (confirmed) {
            confirmPulse.snapTo(0f)
            confirmPulse.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
            )
        }
    }

    LaunchedEffect(uiState.stillnessLockFeedbackSequence) {
        val zone = uiState.stillnessLockedZone ?: return@LaunchedEffect
        stillnessLockFeedbackZone = zone
        delay(1_200L)
        stillnessLockFeedbackZone = null
    }

    ScreenScaffold(
        timeText = {},
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black),
        ) {
            val density = LocalDensity.current
            val widthPx = with(density) { maxWidth.toPx() }
            val heightPx = with(density) { maxHeight.toPx() }
            val minDimPx = minOf(widthPx, heightPx)
            val watchCenter = Offset(widthPx / 2f, heightPx / 2f)
            val watchRadius = minDimPx / 2f

            // Hanging lamp geometry: slightly left of horizontal center, vertically centered
            val globeDiameterPx = (minDimPx * 0.45f).coerceIn(
                with(density) { 86.dp.toPx() },
                with(density) { 96.dp.toPx() },
            )
            val lampRadius = globeDiameterPx / 2f
            val lampCx = widthPx * 0.44f
            val lampCy = heightPx * 0.50f
            val lampCenter = Offset(lampCx, lampCy)
            val cordTopY = with(density) { 21.dp.toPx() }

            // Right-edge arc geometry (-42° to +42° around 3 o'clock, cleanly inset from bezel)
            val arcRadius = (watchRadius - with(density) { 13.dp.toPx() }).coerceAtLeast(lampRadius)
            val arcCenterOffset = Offset(watchCenter.x - arcRadius, watchCenter.y - arcRadius)
            val arcSize = Size(arcRadius * 2f, arcRadius * 2f)

            val pulseProgress = confirmPulse.value
            val isPulseActive = pulseProgress in 0.001f..0.999f

            // Compute globe shading fill center color for contrast ink selection
            val litBaseColor = if (aimedZone != null) {
                val baseFill = lerp(
                    AimVisualMath.IdleGlassFill,
                    zoneColor,
                    if (isZoneOn) (0.35f + 0.65f * liveBrightness).coerceIn(0.28f, 1f) else 0.14f,
                )
                if (uiState.isBlackoutDipActive) {
                    lerp(AimVisualMath.IdleGlassFill, baseFill, 0.35f)
                } else {
                    baseFill
                }
            } else {
                AimVisualMath.IdleGlassFill
            }
            val useDarkInk = AimVisualMath.shouldUseDarkInk(
                globeColor = litBaseColor,
                isLit = isZoneOn && !uiState.isBlackoutDipActive,
            )

            // Main Watch Canvas: Pendant Lamp + Aim Cue + Right-Edge Brightness Arc + Sun/Moon Icons
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeArcWidth = 4.5.dp.toPx()

                // 1. Optional subtle cyan aim cone cue rising from lower-left when targeting/locked
                if (aimedZone != null) {
                    val conePath = Path().apply {
                        val baseLeft = Offset(lampCx - lampRadius * 1.02f, lampCy + lampRadius * 1.38f)
                        val baseRight = Offset(lampCx - lampRadius * 0.56f, lampCy + lampRadius * 1.54f)
                        val topRight = Offset(lampCx + lampRadius * 0.18f, lampCy + lampRadius * 0.52f)
                        val topLeft = Offset(lampCx - lampRadius * 0.42f, lampCy + lampRadius * 0.36f)
                        moveTo(baseLeft.x, baseLeft.y)
                        lineTo(baseRight.x, baseRight.y)
                        lineTo(topRight.x, topRight.y)
                        lineTo(topLeft.x, topLeft.y)
                        close()
                    }
                    drawPath(
                        path = conePath,
                        brush = Brush.linearGradient(
                            colors = listOf(
                                AimVisualMath.CyanAccent.copy(alpha = 0.15f),
                                AimVisualMath.CyanAccent.copy(alpha = 0.02f),
                            ),
                            start = Offset(lampCx - lampRadius * 0.90f, lampCy + lampRadius * 1.45f),
                            end = Offset(lampCx - lampRadius * 0.10f, lampCy + lampRadius * 0.45f),
                        ),
                    )
                }

                // 2. Soft radial ambient glow behind the globe scaled smoothly with live brightness
                if (aimedZone != null && (isZoneOn || liveBrightness > 0.005f)) {
                    val glowRadius = AimVisualMath.scaledGlowRadiusPx(
                        lampRadiusPx = lampRadius,
                        brightness = liveBrightness,
                        isOn = isZoneOn,
                        dipActive = uiState.isBlackoutDipActive,
                    )
                    val coreAlpha = AimVisualMath.scaledGlowAlpha(
                        brightness = liveBrightness,
                        isOn = isZoneOn,
                        dipActive = uiState.isBlackoutDipActive,
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0.0f to zoneColor.copy(alpha = coreAlpha),
                                0.48f to zoneColor.copy(alpha = coreAlpha * 0.45f),
                                0.80f to zoneColor.copy(alpha = coreAlpha * 0.12f),
                                1.0f to Color.Transparent,
                            ),
                            center = lampCenter,
                            radius = glowRadius,
                        ),
                        radius = glowRadius,
                        center = lampCenter,
                    )
                }

                // 3. Vertical pendant cord descending from below the clock to the lamp cap
                val capHeight = 3.5.dp.toPx()
                val capWidth = 10.dp.toPx()
                val capTopY = lampCy - lampRadius - capHeight * 0.7f
                if (capTopY > cordTopY) {
                    drawLine(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.14f),
                                Color.White.copy(alpha = 0.45f),
                            ),
                            startY = cordTopY,
                            endY = capTopY,
                        ),
                        start = Offset(lampCx, cordTopY),
                        end = Offset(lampCx, capTopY),
                        strokeWidth = 1.5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
                drawRoundRect(
                    color = Color(0xFF282E38),
                    topLeft = Offset(lampCx - capWidth / 2f, capTopY),
                    size = Size(capWidth, capHeight),
                    cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
                )

                // 4. Circular hanging lantern/globe
                val globePath = Path().apply {
                    addOval(
                        Rect(
                            left = lampCx - lampRadius,
                            top = lampCy - lampRadius,
                            right = lampCx + lampRadius,
                            bottom = lampCy + lampRadius,
                        ),
                    )
                }

                if (aimedZone != null) {
                    val glowFactor = AimVisualMath.scaledGlowFactor(
                        brightness = liveBrightness,
                        isOn = isZoneOn,
                        dipActive = uiState.isBlackoutDipActive,
                    )
                    val centerHighlight = if (isZoneOn) {
                        lerp(litBaseColor, Color.White, 0.28f * glowFactor)
                    } else {
                        lerp(litBaseColor, Color.White, 0.06f)
                    }
                    val deepEdge = lerp(litBaseColor, Color(0xFF0A0D12), 0.42f)
                    val shadePivot = Offset(
                        x = lampCx - lampRadius * 0.15f,
                        y = lampCy - lampRadius * 0.18f,
                    )

                    clipPath(globePath) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colorStops = arrayOf(
                                    0.0f to centerHighlight,
                                    0.58f to litBaseColor,
                                    1.0f to deepEdge,
                                ),
                                center = shadePivot,
                                radius = lampRadius * 1.18f,
                            ),
                            radius = lampRadius,
                            center = lampCenter,
                        )

                        // Faint delicate horizontal lantern ribs (~0.10f alpha)
                        val ribOffsets = floatArrayOf(-0.42f, 0.0f, 0.42f)
                        val ribColor = Color.Black.copy(alpha = 0.10f)
                        val ribHighlight = Color.White.copy(alpha = 0.07f)
                        ribOffsets.forEach { normY ->
                            val ry = lampCy + normY * lampRadius
                            val ribRect = Rect(
                                left = lampCx - lampRadius * 1.05f,
                                top = ry - lampRadius * 0.14f,
                                right = lampCx + lampRadius * 1.05f,
                                bottom = ry + lampRadius * 0.14f,
                            )
                            drawArc(
                                color = ribColor,
                                startAngle = 0f,
                                sweepAngle = 180f,
                                useCenter = false,
                                topLeft = ribRect.topLeft,
                                size = ribRect.size,
                                style = Stroke(width = 0.9.dp.toPx()),
                            )
                            drawArc(
                                color = ribHighlight,
                                startAngle = 10f,
                                sweepAngle = 160f,
                                useCenter = false,
                                topLeft = Offset(ribRect.left, ribRect.top + 0.8.dp.toPx()),
                                size = ribRect.size,
                                style = Stroke(width = 0.6.dp.toPx()),
                            )
                        }
                    }

                    // Crisp globe rim
                    val rimAlpha = if (isZoneOn && !uiState.isBlackoutDipActive) 0.62f else 0.25f
                    drawCircle(
                        color = lerp(zoneColor, Color.White, 0.25f).copy(alpha = rimAlpha),
                        radius = lampRadius,
                        center = lampCenter,
                        style = Stroke(width = 1.3.dp.toPx()),
                    )
                } else {
                    // Dim translucent dark-glass idle state
                    clipPath(globePath) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFF1C2129),
                                    AimVisualMath.IdleGlassFill,
                                    Color(0xFF101318),
                                ),
                                center = Offset(lampCx - lampRadius * 0.15f, lampCy - lampRadius * 0.18f),
                                radius = lampRadius * 1.15f,
                            ),
                            radius = lampRadius,
                            center = lampCenter,
                        )
                    }
                    drawCircle(
                        color = Color.White.copy(alpha = 0.18f),
                        radius = lampRadius,
                        center = lampCenter,
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                }

                // 5. Roll-down confirmation pulse (soft ring expansion + brief subtle cyan rim highlight)
                if (isPulseActive) {
                    val expandRadius = lampRadius + 18.dp.toPx() * pulseProgress
                    val ringAlpha = (1f - pulseProgress) * 0.72f
                    drawCircle(
                        color = AimVisualMath.CyanAccent.copy(alpha = ringAlpha),
                        radius = expandRadius,
                        center = lampCenter,
                        style = Stroke(width = (2.4f - 1.4f * pulseProgress).dp.toPx()),
                    )
                    drawCircle(
                        color = AimVisualMath.CyanAccent.copy(alpha = (1f - pulseProgress) * 0.55f),
                        radius = lampRadius,
                        center = lampCenter,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }

                val stillnessProgress = uiState.gesture.stillnessProgress
                if (stillnessProgress >= 0.175f) {
                    val stillnessRingRadius = lampRadius + 5.dp.toPx()
                    drawArc(
                        color = AimVisualMath.CyanAccent.copy(alpha = 0.35f + 0.35f * stillnessProgress),
                        startAngle = -90f,
                        sweepAngle = 360f * stillnessProgress,
                        useCenter = false,
                        topLeft = Offset(
                            lampCx - stillnessRingRadius,
                            lampCy - stillnessRingRadius,
                        ),
                        size = Size(stillnessRingRadius * 2f, stillnessRingRadius * 2f),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 6. Right-Edge Brightness / Dim Status Arc (-42° to +42° around 3 o'clock)
                drawArc(
                    color = Color.White.copy(alpha = 0.14f),
                    startAngle = AimVisualMath.ARC_TOP_ANGLE_DEG,
                    sweepAngle = AimVisualMath.ARC_TOTAL_SPAN_DEG,
                    useCenter = false,
                    topLeft = arcCenterOffset,
                    size = arcSize,
                    style = Stroke(width = strokeArcWidth, cap = StrokeCap.Round),
                )

                if (dimProgress != null) {
                    val level = dimProgress.coerceIn(0f, 1f)
                    val sweep = AimVisualMath.arcSweepDeg(level)
                    val topY = watchCenter.y + arcRadius * sin(degToRad(AimVisualMath.ARC_TOP_ANGLE_DEG))
                    val botY = watchCenter.y + arcRadius * sin(degToRad(AimVisualMath.ARC_BOTTOM_ANGLE_DEG))
                    val activeTopColor = lerp(AimVisualMath.ArcMintTop, zoneColor, 0.30f)
                    val activeMidColor = Color(0xFFFFD07B)
                    val activeBotColor = AimVisualMath.ArcGoldBottom

                    if (level > 0.005f) {
                        drawArc(
                            brush = Brush.verticalGradient(
                                colors = listOf(activeTopColor, activeMidColor, activeBotColor),
                                startY = topY,
                                endY = botY,
                            ),
                            startAngle = AimVisualMath.ARC_BOTTOM_ANGLE_DEG,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = arcCenterOffset,
                            size = arcSize,
                            style = Stroke(width = strokeArcWidth, cap = StrokeCap.Round),
                        )
                    }

                    // Glowing thumb dot at current level
                    val thumbAngleRad = degToRad(AimVisualMath.arcThumbAngleDeg(level))
                    val thumbCenter = Offset(
                        x = watchCenter.x + arcRadius * cos(thumbAngleRad),
                        y = watchCenter.y + arcRadius * sin(thumbAngleRad),
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color.White.copy(alpha = 0.45f), Color.Transparent),
                            center = thumbCenter,
                            radius = 7.dp.toPx(),
                        ),
                        radius = 7.dp.toPx(),
                        center = thumbCenter,
                    )
                    drawCircle(
                        color = Color.White,
                        radius = 3.2.dp.toPx(),
                        center = thumbCenter,
                    )
                }

                // 7. Sun icon above top end of arc (100%) & Crescent Moon icon below bottom end (0%)
                val sunRad = degToRad(AimVisualMath.SUN_ICON_ANGLE_DEG)
                val sunCenter = Offset(
                    x = watchCenter.x + arcRadius * cos(sunRad),
                    y = watchCenter.y + arcRadius * sin(sunRad),
                )
                val sunTint = if (pitchTrend > 0) {
                    Color(0xFFFFD166).copy(alpha = sunAlpha)
                } else {
                    Color.White.copy(alpha = sunAlpha)
                }
                drawSunIcon(center = sunCenter, sizePx = 13.dp.toPx(), color = sunTint)

                val moonRad = degToRad(AimVisualMath.MOON_ICON_ANGLE_DEG)
                val moonCenter = Offset(
                    x = watchCenter.x + arcRadius * cos(moonRad),
                    y = watchCenter.y + arcRadius * sin(moonRad),
                )
                val moonTint = if (pitchTrend < 0) {
                    Color(0xFFA5E8FF).copy(alpha = moonAlpha)
                } else {
                    Color.White.copy(alpha = moonAlpha)
                }
                drawCrescentMoonIcon(center = moonCenter, sizePx = 13.dp.toPx(), color = moonTint)
            }

            stillnessLockFeedbackZone?.let { zone ->
                Text(
                    text = "${zone.displayLabel} Locked",
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .offset(y = (-16).dp),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }

            // Tap clutch target directly over the hanging lamp globe
            val globeDiameterDp = with(density) { globeDiameterPx.toDp() }
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            x = (lampCx - lampRadius).roundToInt(),
                            y = (lampCy - lampRadius).roundToInt(),
                        )
                    }
                    .size(globeDiameterDp)
                    .clip(CircleShape)
                    .clickable { onCenterTap() },
                contentAlignment = Alignment.Center,
            ) {
                if (aimedZone != null) {
                    Text(
                        text = aimedZone.displayLabel,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (useDarkInk) AimVisualMath.DarkInk else Color.White,
                        style = if (useDarkInk) {
                            TextStyle.Default
                        } else {
                            TextStyle(
                                shadow = Shadow(
                                    color = Color.Black.copy(alpha = 0.72f),
                                    offset = Offset(0f, 1.5f),
                                    blurRadius = 6f,
                                ),
                            )
                        },
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                } else {
                    val idleCenterLabel = when (uiState.gesture.mode) {
                        GestureMode.AIMING -> "Aim"
                        GestureMode.PAUSED, GestureMode.IDLE -> "—"
                        GestureMode.DIMMING -> "—"
                    }
                    Text(
                        text = idleCenterLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.46f),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // Compact live brightness percentage beside the midpoint of the right-edge arc
            if (dimProgress != null && (aimedZone != null || uiState.gesture.mode == GestureMode.DIMMING)) {
                val pct = AimVisualMath.brightnessPercent(dimProgress)
                val pctWidthDp = 34.dp
                val pctX = watchCenter.x + arcRadius - with(density) { (pctWidthDp + 6.dp).toPx() }
                val pctY = watchCenter.y - with(density) { 8.dp.toPx() }
                Box(
                    contentAlignment = Alignment.CenterEnd,
                    modifier = Modifier
                        .offset { IntOffset(x = pctX.roundToInt(), y = pctY.roundToInt()) }
                        .width(pctWidthDp),
                ) {
                    Text(
                        text = "$pct%",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (uiState.gesture.mode == GestureMode.DIMMING) {
                            NightPalette.SoftAmber
                        } else {
                            Color.White.copy(alpha = 0.90f)
                        },
                        textAlign = TextAlign.End,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun degToRad(deg: Float): Float = (deg * PI / 180.0).toFloat()

private fun DrawScope.drawSunIcon(
    center: Offset,
    sizePx: Float,
    color: Color,
) {
    val coreRadius = sizePx * 0.21f
    val innerRay = sizePx * 0.32f
    val outerRay = sizePx * 0.48f
    drawCircle(color = color, radius = coreRadius, center = center)
    val rayStroke = (sizePx * 0.10f).coerceAtLeast(1.dp.toPx())
    for (i in 0 until 8) {
        val angle = (i * 45.0 * PI / 180.0).toFloat()
        val cosA = cos(angle)
        val sinA = sin(angle)
        drawLine(
            color = color,
            start = Offset(center.x + innerRay * cosA, center.y + innerRay * sinA),
            end = Offset(center.x + outerRay * cosA, center.y + outerRay * sinA),
            strokeWidth = rayStroke,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawCrescentMoonIcon(
    center: Offset,
    sizePx: Float,
    color: Color,
) {
    val r = sizePx * 0.42f
    val fullMoon = Path().apply {
        addOval(
            Rect(
                left = center.x - r,
                top = center.y - r,
                right = center.x + r,
                bottom = center.y + r,
            ),
        )
    }
    val cutout = Path().apply {
        val cutOffset = Offset(r * 0.46f, -r * 0.22f)
        val cutR = r * 0.86f
        addOval(
            Rect(
                left = center.x + cutOffset.x - cutR,
                top = center.y + cutOffset.y - cutR,
                right = center.x + cutOffset.x + cutR,
                bottom = center.y + cutOffset.y + cutR,
            ),
        )
    }
    val crescent = Path().apply {
        op(fullMoon, cutout, PathOperation.Difference)
    }
    drawPath(path = crescent, color = color)
}
