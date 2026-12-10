package com.vectorglow.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.gesture.ZoneTargeting
import com.vectorglow.ui.theme.NightPalette
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private val CalibrationCyan = Color(0xFF4DD0E1)
private val CalibrationWarmFallback = Color(0xFFFFBE6B)
private val CalibrationDarkInk = Color(0xFF081014)
private val CalibrationMutedPill = Color(0xFF1A2029)
private val CalibrationMutedText = Color(0xFFB5C0CE)

/**
 * Aim Calibration tile for a 40mm round OLED watch:
 * - Idle: hanging pendant lantern tinted to the selected zone's live color with cyan reticle,
 *   translucent diagonal aim cone, L/C/R zone picker chips, and Calibrate/Recalibrate pill.
 * - Confirming: full-screen confirmation prompt with Calibrate and Cancel pills.
 * - Capturing: 2.0s -> 0.0s countdown with animated cyan circular progress arc and Cancel button.
 */
@Composable
fun GestureCalibrationScreen(
    uiState: VectorGlowUiState,
    onSelectZone: (RoomZone) -> Unit = {},
    onPulseZone: () -> Unit = {},
    onRequestCalibration: () -> Unit = {},
    onConfirmCalibration: () -> Unit = {},
    onCancelCalibration: () -> Unit = {},
) {
    val profile = uiState.activeProfile
    val selectedZone = uiState.selectedCalibrationZone
    val zoneColor = remember(
        profile,
        selectedZone,
        uiState.lightStates,
        uiState.intendedLightStates,
    ) {
        val argb = ZoneAimUiMath.computeZoneColorArgb(
            profile = profile,
            zone = selectedZone,
            lightStates = uiState.lightStates,
            intendedLightStates = uiState.intendedLightStates,
        )
        Color(argb)
    }
    val selectedHasBulbs = ZoneTargeting.bulbsInZone(profile, selectedZone).isNotEmpty()
    val selectedIsSaved = profile.zoneVectors[selectedZone]?.let { it != Vec3.ZERO } == true

    ScreenScaffold(
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) {
        AnimatedContent(
            targetState = uiState.calibrationStage,
            transitionSpec = {
                fadeIn(tween(180)) togetherWith fadeOut(tween(150))
            },
            label = "calibration_stage",
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black),
        ) { stage ->
            when (stage) {
                CalibrationStage.IDLE -> {
                    CalibrationPickerContent(
                        uiState = uiState,
                        zoneColor = zoneColor,
                        selectedZone = selectedZone,
                        selectedHasBulbs = selectedHasBulbs,
                        selectedIsSaved = selectedIsSaved,
                        onSelectZone = onSelectZone,
                        onPulseZone = onPulseZone,
                        onRequestCalibration = onRequestCalibration,
                    )
                }

                CalibrationStage.CONFIRMING -> {
                    CalibrationConfirmContent(
                        zone = selectedZone,
                        isRecalibrate = selectedIsSaved,
                        onConfirm = onConfirmCalibration,
                        onCancel = onCancelCalibration,
                    )
                }

                CalibrationStage.CAPTURING -> {
                    CalibrationCapturingContent(
                        zone = selectedZone,
                        zoneColor = zoneColor,
                        progress = uiState.calibrationProgress,
                        remainingSeconds = uiState.calibrationRemainingSeconds,
                        onCancel = onCancelCalibration,
                    )
                }
            }
        }
    }
}

@Composable
private fun CalibrationPickerContent(
    uiState: VectorGlowUiState,
    zoneColor: Color,
    selectedZone: RoomZone,
    selectedHasBulbs: Boolean,
    selectedIsSaved: Boolean,
    onSelectZone: (RoomZone) -> Unit,
    onPulseZone: () -> Unit,
    onRequestCalibration: () -> Unit,
) {
    val profile = uiState.activeProfile
    var pulseTrigger by remember { mutableIntStateOf(0) }
    val pulseAnim = remember { Animatable(0f) }

    LaunchedEffect(pulseTrigger) {
        if (pulseTrigger > 0) {
            pulseAnim.snapTo(0f)
            pulseAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
            )
            pulseAnim.snapTo(0f)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 18.dp, end = 18.dp, top = 22.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Upper-center Canvas: diagonal aim cone + hanging pendant lantern + cyan reticle
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = selectedHasBulbs,
                    onClick = {
                        pulseTrigger++
                        onPulseZone()
                    },
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val lanternTint = if (selectedHasBulbs) zoneColor else CalibrationWarmFallback.copy(alpha = 0.45f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val lampRadius = (minOf(size.width, size.height) * 0.25f).coerceIn(16.dp.toPx(), 24.dp.toPx())
                val lampCenter = Offset(x = size.width * 0.54f, y = size.height * 0.48f)
                val coneApex = Offset(x = size.width * 0.16f, y = size.height * 0.92f)

                drawDiagonalAimCone(
                    apex = coneApex,
                    targetCenter = lampCenter,
                    targetRadius = lampRadius,
                )
                drawPendantLantern(
                    center = lampCenter,
                    radius = lampRadius,
                    cordTopY = 0f,
                    tint = lanternTint,
                    isLit = selectedHasBulbs,
                )
                drawCyanReticle(
                    center = lampCenter,
                    radius = lampRadius,
                )
                if (pulseAnim.value > 0f && pulseAnim.value < 1f) {
                    val p = pulseAnim.value
                    drawCircle(
                        color = CalibrationCyan.copy(alpha = (1f - p) * 0.72f),
                        radius = lampRadius + 14.dp.toPx() * p,
                        center = lampCenter,
                        style = Stroke(width = (2.2f - 1.2f * p).dp.toPx()),
                    )
                }
            }

            // Brief hint / completion banner
            uiState.calibrationFeedbackMessage?.let { msg ->
                Box(
                    modifier = Modifier
                        .padding(bottom = 2.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xE610161F))
                        .border(1.dp, CalibrationCyan.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = msg,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = CalibrationCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // L / C / R Zone picker chips
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoomZone.entries.forEach { zone ->
                val hasBulbs = ZoneTargeting.bulbsInZone(profile, zone).isNotEmpty()
                val isSaved = profile.zoneVectors[zone]?.let { it != Vec3.ZERO } == true
                val isSelected = zone == selectedZone && hasBulbs
                ZoneChip(
                    label = zone.shortLabel,
                    isSelected = isSelected,
                    isSaved = isSaved,
                    isEnabled = hasBulbs,
                    onClick = { onSelectZone(zone) },
                )
            }
        }

        Spacer(modifier = Modifier.height(7.dp))

        // Primary action pill: Calibrate <Zone> / Recalibrate <Zone>
        val pillLabel = if (selectedIsSaved) {
            "Recalibrate ${selectedZone.displayLabel}"
        } else {
            "Calibrate ${selectedZone.displayLabel}"
        }
        val pillBg = if (selectedHasBulbs) CalibrationCyan else CalibrationMutedPill
        val pillTextColor = if (selectedHasBulbs) CalibrationDarkInk else CalibrationMutedText.copy(alpha = 0.5f)
        Box(
            modifier = Modifier
                .height(34.dp)
                .clip(RoundedCornerShape(17.dp))
                .background(pillBg)
                .clickable(onClick = onRequestCalibration)
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = pillLabel,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = pillTextColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ZoneChip(
    label: String,
    isSelected: Boolean,
    isSaved: Boolean,
    isEnabled: Boolean,
    onClick: () -> Unit,
) {
    val bgColor = when {
        !isEnabled -> Color(0xFF0E1117)
        isSelected -> CalibrationCyan.copy(alpha = 0.20f)
        else -> Color(0xFF161B24)
    }
    val borderColor = when {
        !isEnabled -> Color.White.copy(alpha = 0.06f)
        isSelected -> CalibrationCyan
        else -> Color.White.copy(alpha = 0.16f)
    }
    val textColor = when {
        !isEnabled -> NightPalette.MutedText.copy(alpha = 0.40f)
        isSelected -> Color.White
        else -> NightPalette.DimText
    }

    Row(
        modifier = Modifier
            .height(28.dp)
            .width(42.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .border(BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            color = textColor,
        )
        if (isSaved && isEnabled) {
            Spacer(modifier = Modifier.width(3.dp))
            Canvas(modifier = Modifier.size(6.dp)) {
                drawCircle(
                    color = CalibrationCyan,
                    radius = size.minDimension / 2f,
                )
            }
        }
    }
}

@Composable
private fun CalibrationConfirmContent(
    zone: RoomZone,
    isRecalibrate: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val verb = if (isRecalibrate) "recalibrate" else "calibrate"
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 22.dp, end = 22.dp, top = 28.dp, bottom = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text(
            text = "Do you want to $verb the gesture trigger zone for aim control of the ${zone.displayLabel} zone?",
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            color = Color(0xFFE6ECF5),
            textAlign = TextAlign.Center,
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(CalibrationMutedPill)
                    .clickable(onClick = onCancel)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Cancel",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = CalibrationMutedText,
                )
            }

            Box(
                modifier = Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(CalibrationCyan)
                    .clickable(onClick = onConfirm)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Calibrate",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = CalibrationDarkInk,
                )
            }
        }
    }
}

@Composable
private fun CalibrationCapturingContent(
    zone: RoomZone,
    zoneColor: Color,
    progress: Float,
    remainingSeconds: Float,
    onCancel: () -> Unit,
) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 60, easing = LinearEasing),
        label = "capture_arc_progress",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier.size(68.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val arcRadius = size.minDimension / 2f - 3.dp.toPx()
                val lampRadius = arcRadius * 0.56f

                drawPendantLantern(
                    center = center,
                    radius = lampRadius,
                    cordTopY = 0f,
                    tint = zoneColor,
                    isLit = true,
                )
                drawCyanReticle(
                    center = center,
                    radius = lampRadius,
                )

                // Circular progress track + active cyan arc around reticle perimeter
                val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
                val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
                drawArc(
                    color = CalibrationCyan.copy(alpha = 0.16f),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                )
                if (animatedProgress > 0.005f) {
                    drawArc(
                        color = CalibrationCyan,
                        startAngle = -90f,
                        sweepAngle = 360f * animatedProgress,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }
        }

        Text(
            text = String.format(Locale.US, "%.1fs", remainingSeconds.coerceIn(0f, 2.0f)),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = CalibrationCyan,
        )

        Text(
            text = "Hold your hand in the area you want the selection of zone ${zone.displayLabel} to trigger for 2 seconds.",
            fontSize = 10.sp,
            lineHeight = 13.sp,
            color = Color(0xFFD5DCE6),
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )

        Box(
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(CalibrationMutedPill)
                .clickable(onClick = onCancel)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Cancel",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = CalibrationMutedText,
            )
        }
    }
}

private fun DrawScope.drawDiagonalAimCone(
    apex: Offset,
    targetCenter: Offset,
    targetRadius: Float,
) {
    val dx = targetCenter.x - apex.x
    val dy = targetCenter.y - apex.y
    val dist = hypot(dx, dy)
    if (dist < 1f) return

    val ux = dx / dist
    val uy = dy / dist
    // Perpendicular unit vector
    val px = -uy
    val py = ux

    val edgeOffset = targetRadius * 0.96f
    val topEdge = Offset(targetCenter.x + px * edgeOffset, targetCenter.y + py * edgeOffset)
    val botEdge = Offset(targetCenter.x - px * edgeOffset, targetCenter.y - py * edgeOffset)

    val conePath = Path().apply {
        moveTo(apex.x, apex.y)
        lineTo(topEdge.x, topEdge.y)
        lineTo(botEdge.x, botEdge.y)
        close()
    }

    drawPath(
        path = conePath,
        brush = Brush.linearGradient(
            colors = listOf(
                CalibrationCyan.copy(alpha = 0.04f),
                CalibrationCyan.copy(alpha = 0.16f),
            ),
            start = apex,
            end = targetCenter,
        ),
    )

    // Cone outer rays
    val rayStroke = 1.dp.toPx()
    drawLine(
        color = CalibrationCyan.copy(alpha = 0.28f),
        start = apex,
        end = topEdge,
        strokeWidth = rayStroke,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = CalibrationCyan.copy(alpha = 0.28f),
        start = apex,
        end = botEdge,
        strokeWidth = rayStroke,
        cap = StrokeCap.Round,
    )

    // Dashed center aim axis
    drawLine(
        color = CalibrationCyan.copy(alpha = 0.25f),
        start = apex,
        end = targetCenter,
        strokeWidth = 0.9.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f), 0f),
    )

    // Faint elliptical perspective rings along the cone
    val angleDeg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
    val ringFractions = floatArrayOf(0.32f, 0.54f, 0.76f)
    ringFractions.forEachIndexed { idx, t ->
        val ringCenter = Offset(apex.x + dx * t, apex.y + dy * t)
        val halfMinor = edgeOffset * t * 0.42f
        val halfMajor = edgeOffset * t
        val ringAlpha = 0.16f + idx * 0.04f
        withTransform({
            rotate(degrees = angleDeg, pivot = ringCenter)
        }) {
            drawOval(
                color = CalibrationCyan.copy(alpha = ringAlpha),
                topLeft = Offset(ringCenter.x - halfMinor, ringCenter.y - halfMajor),
                size = Size(halfMinor * 2f, halfMajor * 2f),
                style = Stroke(width = 1.dp.toPx()),
            )
        }
    }
}

private fun DrawScope.drawPendantLantern(
    center: Offset,
    radius: Float,
    cordTopY: Float,
    tint: Color,
    isLit: Boolean,
) {
    // Soft outer halo
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                tint.copy(alpha = if (isLit) 0.42f else 0.14f),
                tint.copy(alpha = if (isLit) 0.14f else 0.04f),
                Color.Transparent,
            ),
            center = center,
            radius = radius * 1.9f,
        ),
        radius = radius * 1.9f,
        center = center,
    )

    // Top cord + dark cap
    val capWidth = radius * 0.40f
    val capHeight = 3.dp.toPx()
    val capTopY = center.y - radius - capHeight * 0.6f
    if (capTopY > cordTopY) {
        drawLine(
            color = Color(0xFF495260),
            start = Offset(center.x, cordTopY),
            end = Offset(center.x, capTopY),
            strokeWidth = 1.3.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
    drawRoundRect(
        color = Color(0xFF282E38),
        topLeft = Offset(center.x - capWidth / 2f, capTopY),
        size = Size(capWidth, capHeight),
        cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx()),
    )

    // Lantern globe
    val globePath = Path().apply {
        addOval(
            Rect(
                left = center.x - radius,
                top = center.y - radius,
                right = center.x + radius,
                bottom = center.y + radius,
            ),
        )
    }
    val centerHighlight = lerp(tint, Color.White, if (isLit) 0.28f else 0.08f)
    val deepEdge = lerp(tint, Color(0xFF0A0D12), 0.40f)
    val shadePivot = Offset(center.x - radius * 0.16f, center.y - radius * 0.18f)

    clipPath(globePath) {
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to centerHighlight,
                    0.58f to tint,
                    1.0f to deepEdge,
                ),
                center = shadePivot,
                radius = radius * 1.18f,
            ),
            radius = radius,
            center = center,
        )

        val ribOffsets = floatArrayOf(-0.42f, 0f, 0.42f)
        ribOffsets.forEach { normY ->
            val ry = center.y + normY * radius
            val ribRect = Rect(
                left = center.x - radius * 1.05f,
                top = ry - radius * 0.14f,
                right = center.x + radius * 1.05f,
                bottom = ry + radius * 0.14f,
            )
            drawArc(
                color = Color.Black.copy(alpha = 0.10f),
                startAngle = 0f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = ribRect.topLeft,
                size = ribRect.size,
                style = Stroke(width = 0.8.dp.toPx()),
            )
        }
    }

    drawCircle(
        color = lerp(tint, Color.White, 0.24f).copy(alpha = if (isLit) 0.58f else 0.25f),
        radius = radius,
        center = center,
        style = Stroke(width = 1.1.dp.toPx()),
    )
}

private fun DrawScope.drawCyanReticle(
    center: Offset,
    radius: Float,
) {
    val strokeThin = 1.0.dp.toPx()
    val strokeBracket = 1.4.dp.toPx()

    // Outer dashed ring
    drawCircle(
        color = CalibrationCyan.copy(alpha = 0.72f),
        radius = radius * 0.90f,
        center = center,
        style = Stroke(
            width = strokeThin,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f),
        ),
    )

    // Inner solid ring
    drawCircle(
        color = CalibrationCyan.copy(alpha = 0.85f),
        radius = radius * 0.50f,
        center = center,
        style = Stroke(width = strokeThin),
    )

    // Center crosshair +
    val crossHalf = radius * 0.16f
    drawLine(
        color = CalibrationCyan,
        start = Offset(center.x - crossHalf, center.y),
        end = Offset(center.x + crossHalf, center.y),
        strokeWidth = strokeThin,
    )
    drawLine(
        color = CalibrationCyan,
        start = Offset(center.x, center.y - crossHalf),
        end = Offset(center.x, center.y + crossHalf),
        strokeWidth = strokeThin,
    )

    // Cardinal ticks (N, E, S, W)
    val tickInner = radius * 0.76f
    val tickOuter = radius * 1.12f
    val cardinals = floatArrayOf(0f, 90f, 180f, 270f)
    cardinals.forEach { deg ->
        val rad = deg * (PI / 180.0).toFloat()
        val cosA = cos(rad)
        val sinA = sin(rad)
        drawLine(
            color = CalibrationCyan.copy(alpha = 0.85f),
            start = Offset(center.x + tickInner * cosA, center.y + tickInner * sinA),
            end = Offset(center.x + tickOuter * cosA, center.y + tickOuter * sinA),
            strokeWidth = strokeThin,
            cap = StrokeCap.Round,
        )
    }

    // Diagonal ticks (45°, 135°, 225°, 315°)
    val diagInner = radius * 0.72f
    val diagOuter = radius * 0.94f
    val diagonals = floatArrayOf(45f, 135f, 225f, 315f)
    diagonals.forEach { deg ->
        val rad = deg * (PI / 180.0).toFloat()
        val cosA = cos(rad)
        val sinA = sin(rad)
        drawLine(
            color = CalibrationCyan.copy(alpha = 0.65f),
            start = Offset(center.x + diagInner * cosA, center.y + diagInner * sinA),
            end = Offset(center.x + diagOuter * cosA, center.y + diagOuter * sinA),
            strokeWidth = strokeThin,
            cap = StrokeCap.Round,
        )
    }

    // 4 rounded corner brackets around lantern bounding box
    val boxHalf = radius * 1.24f
    val arm = radius * 0.34f
    val cornerR = 3.dp.toPx()
    val corners = listOf(
        Offset(-1f, -1f),
        Offset(1f, -1f),
        Offset(1f, 1f),
        Offset(-1f, 1f),
    )
    corners.forEach { (sx, sy) ->
        val cx = center.x + sx * boxHalf
        val cy = center.y + sy * boxHalf
        val bracketPath = Path().apply {
            moveTo(cx - sx * arm, cy)
            lineTo(cx - sx * cornerR, cy)
            quadraticTo(cx, cy, cx, cy - sy * cornerR)
            lineTo(cx, cy - sy * arm)
        }
        drawPath(
            path = bracketPath,
            color = CalibrationCyan.copy(alpha = 0.88f),
            style = Stroke(width = strokeBracket, cap = StrokeCap.Round),
        )
    }
}
