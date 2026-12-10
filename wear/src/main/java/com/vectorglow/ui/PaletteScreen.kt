package com.vectorglow.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.yield

/**
 * Screen 1: **Voice Mood & Color Ring**
 *
 * Displays the active COUCH mood title / status, front room view with 3 bulbs mapped to Left /
 * Above-Center / Right, a Speak Bubble button launching native `RecognizerIntent.ACTION_RECOGNIZE_SPEECH`
 * into Gemini two-stage generation, and the rotating outer color ring with stationary 12 / 4 / 8
 * sampling markers controlled by Watch 7 bezel (`onRotaryScrollEvent`), outer-ring tap, or drag.
 */
@Composable
fun PaletteScreen(
    uiState: VectorGlowUiState,
    isPageActive: Boolean,
    onRotateDelta: (Float) -> Unit,
    onTogglePinMode: () -> Unit,
    onSelectTarget: (String) -> Unit,
    onCycleScenePreset: (MoodScene) -> Unit,
    onBeforeVoiceLaunch: () -> Unit,
    onVoiceTranscript: (String) -> Unit,
    onVoiceUnavailable: () -> Unit,
    onBrightnessHoldStart: () -> Float = { 0.5f },
    onBrightnessHoldUpdate: (Float, Boolean) -> Unit = { _, _ -> },
    onBrightnessHoldEnd: (Float) -> Unit = {},
) {
    val focusRequester = remember { FocusRequester() }
    val palette = uiState.activePalette
    val activeProfile = uiState.activeProfile
    val generationPhase = uiState.moodGenerationPhase
    val isGenerating = generationPhase == MoodGenerationPhase.PAINTING ||
        generationPhase == MoodGenerationPhase.MIXING
    val activeRamp = uiState.activeBrightnessRamp?.takeIf { it.heldSceneId == null }

    val coroutineScope = rememberCoroutineScope()
    val hapticFeedback = LocalHapticFeedback.current
    val currentIsGenerating by rememberUpdatedState(isGenerating)
    val currentOnHoldStart by rememberUpdatedState(onBrightnessHoldStart)
    val currentOnHoldUpdate by rememberUpdatedState(onBrightnessHoldUpdate)
    val currentOnHoldEnd by rememberUpdatedState(onBrightnessHoldEnd)

    val speechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val transcript = matches?.firstOrNull()?.trim()
            if (!transcript.isNullOrBlank()) {
                onVoiceTranscript(transcript)
            }
        }
    }

    val spinTransition = rememberInfiniteTransition(label = "moodGenSpin")
    val spinnerAngle by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "moodGenAngle",
    )

    LaunchedEffect(isPageActive) {
        if (isPageActive) {
            yield()
            runCatching { focusRequester.requestFocus() }
        }
    }

    val ringStops = remember(palette.id, palette.colors, palette.stopPositions) {
        palette.buildSectorColorStops().map { (pos, rgb) -> pos to Color(rgb.toArgbInt()) }
    }
    val ringBrush = remember(palette.id, palette.colors, palette.stopPositions) {
        Brush.sweepGradient(*ringStops.toTypedArray())
    }
    val zonedTargets = remember(activeProfile) {
        MoodSpatialMapper.assignZonesViewerRelative(activeProfile).take(3)
    }
    val centerOffset = CyclicPalette.PIN_OFFSET_CENTER
    val pinAngles = remember(zonedTargets) {
        CyclicPalette.computePinAngles(zonedTargets)
    }

    val scenes = uiState.settings.savedScenes
    val nextScene = remember(scenes, uiState.activeMoodId, palette.id, palette.title) {
        if (scenes.isEmpty()) {
            null
        } else {
            val idx = uiState.activeMoodId?.let { activeId ->
                scenes.indexOfFirst { it.id == activeId }
            }?.takeIf { it >= 0 } ?: scenes.indexOfFirst { it.title == palette.title }
            scenes.getOrNull((idx + 1).mod(scenes.size))
        }
    }

    ScreenScaffold(
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black)
            .hierarchicalFocusGroup(active = isPageActive),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black)
                .requestFocusOnHierarchyActive()
                .onRotaryScrollEvent { event ->
                    val delta = PaletteRotaryPolicy.rotaryDeltaOrNull(
                        isPageActive = isPageActive,
                        verticalScrollPixels = event.verticalScrollPixels,
                        horizontalScrollPixels = event.horizontalScrollPixels,
                    ) ?: return@onRotaryScrollEvent false
                    onRotateDelta(delta)
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
                .pointerInput(Unit) {
                    detectBrightnessHoldGesture(
                        hapticFeedback = hapticFeedback,
                        coroutineScope = coroutineScope,
                        pass = PointerEventPass.Initial,
                        shouldStartHold = { downPos, containerSize ->
                            if (currentIsGenerating || containerSize.width <= 0 || containerSize.height <= 0) {
                                false
                            } else {
                                val cx = containerSize.width / 2f
                                val cy = containerSize.height / 2f
                                val maxRadius = minOf(containerSize.width, containerSize.height) / 2f
                                val ringInnerRadius = (maxRadius - 30.dp.toPx()).coerceAtLeast(maxRadius * 0.66f)
                                val insideRing = hypot(downPos.x - cx, downPos.y - cy) < ringInnerRadius
                                val inMiddleBand = downPos.y in (containerSize.height * 0.19f)..(containerSize.height * 0.71f)
                                insideRing && inMiddleBand
                            }
                        },
                        onTap = null,
                        onHoldStart = { currentOnHoldStart() },
                        onHoldUpdate = { brightness, ascending ->
                            currentOnHoldUpdate(brightness, ascending)
                        },
                        onHoldEnd = { finalBrightness ->
                            currentOnHoldEnd(finalBrightness)
                        },
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val maxRadius = minOf(size.width, size.height) / 2f
                        // Restrict touch rotation/tap strictly to the outer color ring band so
                        // horizontal swipes across the center pass through to HorizontalPager.
                        val ringInnerRadius = (maxRadius - 30.dp.toPx()).coerceAtLeast(maxRadius * 0.66f)
                        val dx0 = down.position.x - cx
                        val dy0 = down.position.y - cy
                        if (hypot(dx0, dy0) < ringInnerRadius) {
                            return@awaitEachGesture
                        }

                        var lastAngle = atan2(dy0, dx0)
                        val touchSlop = viewConfiguration.touchSlop
                        var dragging = false
                        var lastPos = down.position
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            lastPos = change.position
                            if (!change.pressed) {
                                if (!dragging) {
                                    // Direct tap on outer color ring jumps straight to that color stop.
                                    val tapAngle = atan2(lastPos.y - cy, lastPos.x - cx)
                                    val tapFrac = VectorMath.wrapUnit(
                                        (tapAngle + (PI / 2.0).toFloat()) / (2.0 * PI).toFloat(),
                                    )
                                    onRotateDelta(tapFrac)
                                    change.consume()
                                }
                                break
                            }
                            if (!dragging) {
                                val moved = hypot(
                                    change.position.x - down.position.x,
                                    change.position.y - down.position.y,
                                )
                                if (moved >= touchSlop) {
                                    dragging = true
                                    lastAngle = atan2(change.position.y - cy, change.position.x - cx)
                                    change.consume()
                                }
                            } else {
                                val angle = atan2(change.position.y - cy, change.position.x - cx)
                                var diff = angle - lastAngle
                                if (diff > PI) diff -= (2.0 * PI).toFloat()
                                if (diff < -PI) diff += (2.0 * PI).toFloat()
                                onRotateDelta(-diff / (2.0 * PI).toFloat())
                                lastAngle = angle
                                change.consume()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Outer glowing rotating color ring + 12 o'clock selector dot
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp),
            ) {
                val radius = size.minDimension / 2f - 8.dp.toPx()
                val center = Offset(size.width / 2f, size.height / 2f)
                val ringCanvasAngleDeg = CyclicPalette.computeCanvasRotationDeg(
                    centerOffset = centerOffset,
                    ringRotation = uiState.paletteOffset,
                )

                rotate(degrees = ringCanvasAngleDeg, pivot = center) {
                    drawCircle(
                        brush = ringBrush,
                        radius = radius,
                        center = center,
                        alpha = 0.28f,
                        style = Stroke(width = 16.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawCircle(
                        brush = ringBrush,
                        radius = radius,
                        center = center,
                        style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 3 stationary 12 / 4 / 8 sampling tick marks + live matched color dots
                for (pin in pinAngles) {
                    val rad = pin.screenAngleDeg * (PI / 180.0)
                    val cosA = cos(rad).toFloat()
                    val sinA = sin(rad).toFloat()
                    val isCenter = pin.zone == "center"
                    val innerR = radius - (if (isCenter) 6f else 4.5f).dp.toPx()
                    val outerR = radius + (if (isCenter) 6f else 4.5f).dp.toPx()
                    drawLine(
                        color = Color.White.copy(alpha = if (isCenter) 0.92f else 0.78f),
                        start = Offset(center.x + innerR * cosA, center.y + innerR * sinA),
                        end = Offset(center.x + outerR * cosA, center.y + outerR * sinA),
                        strokeWidth = (if (isCenter) 1.8f else 1.4f).dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    val sampleColor = Color(
                        palette.sampleRingColorAtScreenAngle(
                            screenAngleDeg = pin.screenAngleDeg,
                            centerOffset = centerOffset,
                            ringRotation = uiState.paletteOffset,
                        ).toArgbInt(),
                    )
                    val dotCenter = Offset(center.x + radius * cosA, center.y + radius * sinA)
                    drawCircle(
                        color = Color.White,
                        radius = (if (isCenter) 4.2f else 3.2f).dp.toPx(),
                        center = dotCenter,
                    )
                    drawCircle(
                        color = sampleColor,
                        radius = (if (isCenter) 2.4f else 1.8f).dp.toPx(),
                        center = dotCenter,
                    )
                }

                // Subtle inner arc glow mirroring live hold-ramp brightness
                if (activeRamp != null) {
                    val arcRadius = (radius - 11.dp.toPx()).coerceAtLeast(16.dp.toPx())
                    val arcInset = center - Offset(arcRadius, arcRadius)
                    val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
                    drawArc(
                        color = Color.White.copy(alpha = 0.16f),
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = arcInset,
                        size = arcSize,
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = Color.White.copy(alpha = 0.80f),
                        startAngle = -90f,
                        sweepAngle = 360f * activeRamp.brightness.coerceIn(0f, 1f),
                        useCenter = false,
                        topLeft = arcInset,
                        size = arcSize,
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // Center Voice Mood & Front Room View
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp, vertical = 22.dp),
            ) {
                // Top: Mode pill (ALL / 1-BULB) + Mood title / empty-state prompt
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (uiState.palettePinMode == PalettePinMode.HARMONY_ROTATION) {
                            "ALL"
                        } else {
                            "1-BULB"
                        },
                        fontSize = 8.sp,
                        color = NightPalette.SoftAmber,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(NightPalette.SurfaceDark)
                            .clickable { onTogglePinMode() }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )

                    Spacer(modifier = Modifier.height(3.dp))

                    val headerText = when (generationPhase) {
                        MoodGenerationPhase.PAINTING -> "Painting..."
                        MoodGenerationPhase.MIXING -> "Mixing..."
                        MoodGenerationPhase.ERROR -> uiState.moodGenerationMessage ?: "Try again"
                        MoodGenerationPhase.APPLIED -> palette.title
                        MoodGenerationPhase.IDLE -> if (scenes.isEmpty()) "Tap mic to paint" else palette.title
                    }
                    val headerColor = when (generationPhase) {
                        MoodGenerationPhase.PAINTING -> NightPalette.SoftAmber
                        MoodGenerationPhase.MIXING -> Color(0xFF38BDF8)
                        MoodGenerationPhase.ERROR -> NightPalette.EmberRed
                        MoodGenerationPhase.APPLIED -> Color.White
                        MoodGenerationPhase.IDLE -> if (scenes.isEmpty()) NightPalette.DimText else Color.White
                    }

                    Text(
                        text = headerText,
                        fontSize = 12.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = headerColor,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable(enabled = !isGenerating && nextScene != null) {
                            if (nextScene != null) onCycleScenePreset(nextScene)
                        },
                    )
                }

                // Middle: Front Mood View — COUCH room outline and 3 mapped bulbs (L, C-above, R)
                FrontMoodRoomView(
                    zonedTargets = zonedTargets,
                    uiState = uiState,
                    onSelectTarget = onSelectTarget,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp),
                )

                // Bottom: Speak Bubble triggering native Wear OS Speech Recognizer -> Gemini pipeline
                val bubbleRingColor = when (generationPhase) {
                    MoodGenerationPhase.PAINTING -> NightPalette.SoftAmber
                    MoodGenerationPhase.MIXING -> Color(0xFF38BDF8)
                    MoodGenerationPhase.ERROR -> NightPalette.EmberRed
                    MoodGenerationPhase.APPLIED -> Color(0xFF4ADE80)
                    MoodGenerationPhase.IDLE -> Color.White.copy(alpha = 0.78f)
                }
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF141418))
                        .border(
                            width = if (isGenerating) 1.dp else 1.5.dp,
                            color = if (isGenerating) bubbleRingColor.copy(alpha = 0.25f) else bubbleRingColor,
                            shape = CircleShape,
                        )
                        .clickable(enabled = !isGenerating) {
                            onBeforeVoiceLaunch()
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                putExtra(
                                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                )
                                putExtra(RecognizerIntent.EXTRA_PROMPT, "Describe lighting mood")
                            }
                            runCatching { speechLauncher.launch(intent) }
                                .onFailure { onVoiceUnavailable() }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isGenerating) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawArc(
                                color = bubbleRingColor,
                                startAngle = spinnerAngle - 90f,
                                sweepAngle = 220f,
                                useCenter = false,
                                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }
                    Canvas(modifier = Modifier.size(16.dp)) {
                        val w = size.width
                        val h = size.height
                        val stroke = 1.6.dp.toPx()
                        val micColor = if (isGenerating) Color.White.copy(alpha = 0.55f) else Color.White
                        // Mic capsule
                        drawRoundRect(
                            color = micColor,
                            topLeft = Offset(w * 0.34f, h * 0.12f),
                            size = Size(w * 0.32f, h * 0.46f),
                            cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
                        )
                        // Mic cradle arc
                        drawArc(
                            color = micColor,
                            startAngle = 0f,
                            sweepAngle = 180f,
                            useCenter = false,
                            topLeft = Offset(w * 0.22f, h * 0.28f),
                            size = Size(w * 0.56f, h * 0.44f),
                            style = Stroke(width = stroke, cap = StrokeCap.Round),
                        )
                        // Stem & base
                        drawLine(
                            color = micColor,
                            start = Offset(w * 0.5f, h * 0.72f),
                            end = Offset(w * 0.5f, h * 0.88f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = micColor,
                            start = Offset(w * 0.34f, h * 0.88f),
                            end = Offset(w * 0.66f, h * 0.88f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }

            if (activeRamp != null) {
                val pct = (activeRamp.brightness * 100f).roundToInt().coerceIn(0, 100)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xD90A0A0A))
                        .border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "$pct%",
                        fontSize = 18.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .width(44.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color.White.copy(alpha = 0.18f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction = activeRamp.brightness.coerceIn(0f, 1f))
                                .background(Color.White.copy(alpha = 0.92f)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FrontMoodRoomView(
    zonedTargets: List<com.vectorglow.data.remote.ZonedLightTarget>,
    uiState: VectorGlowUiState,
    onSelectTarget: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Render the 3 middle dots from the exact same viewer-relative [Left, Center, Right] order
    // and intended/applied color mapping sent to BleLightController.
    val positionedSlots = remember(zonedTargets) {
        val counts = mutableMapOf<String, Int>()
        val seen = mutableMapOf<String, Int>()
        zonedTargets.forEach { zoned -> counts[zoned.zone] = (counts[zoned.zone] ?: 0) + 1 }

        zonedTargets.map { zoned ->
            val idxInZone = seen[zoned.zone] ?: 0
            seen[zoned.zone] = idxInZone + 1
            val totalInZone = counts[zoned.zone] ?: 1
            val stagger = if (totalInZone <= 1) 0f else (idxInZone - (totalInZone - 1) / 2f) * 0.14f

            val slotCoord = when (zoned.zone) {
                "left" -> BulbCoordinate(0.14f, (0.54f + stagger).coerceIn(0.24f, 0.82f))
                "right" -> BulbCoordinate(0.86f, (0.54f + stagger).coerceIn(0.24f, 0.82f))
                else -> BulbCoordinate((0.50f + stagger).coerceIn(0.28f, 0.72f), 0.22f)
            }
            zoned.target to slotCoord
        }
    }

    Box(modifier = modifier) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val wallColor = Color.White.copy(alpha = 0.22f)
            val furnitureColor = Color.White.copy(alpha = 0.34f)
            val wallStroke = 1.dp.toPx()

            // Subtle front room outline frame
            val roomPath = Path().apply {
                moveTo(w * 0.04f, h * 0.94f)
                lineTo(w * 0.04f, h * 0.14f)
                lineTo(w * 0.30f, h * 0.06f)
                lineTo(w * 0.70f, h * 0.06f)
                lineTo(w * 0.96f, h * 0.14f)
                lineTo(w * 0.96f, h * 0.94f)
                close()
            }
            drawPath(roomPath, color = wallColor, style = Stroke(width = wallStroke))

            // Minimalist COUCH silhouette at bottom center
            drawRoundRect(
                color = furnitureColor,
                topLeft = Offset(w * 0.32f, h * 0.54f),
                size = Size(w * 0.36f, h * 0.22f),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(width = wallStroke),
            )
            drawRoundRect(
                color = furnitureColor,
                topLeft = Offset(w * 0.28f, h * 0.66f),
                size = Size(w * 0.44f, h * 0.20f),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(width = wallStroke),
            )

            // Draw the 3 bulbs (Left, Above-Center, Right)
            positionedSlots.forEachIndexed { idx, (target, slotCoord) ->
                val bx = w * slotCoord.uX
                val by = h * slotCoord.wY
                val center = Offset(bx, by)

                val st = uiState.intendedLightStates[target.id] ?: uiState.lightStates[target.id]
                val bulbRgb = if (st != null && st.cieX != null && st.cieY != null) {
                    ColorSpace.cieXyToRgb(st.cieX, st.cieY, brightness = 1.0f)
                } else {
                    val zone = zonedTargets.getOrNull(idx)?.zone ?: target.areaTag
                    uiState.activePalette.sampleRingColorAtScreenAngle(
                        screenAngleDeg = CyclicPalette.fixedScreenAngleDegForZone(zone),
                        centerOffset = CyclicPalette.PIN_OFFSET_CENTER,
                        ringRotation = uiState.paletteOffset,
                    )
                }
                val glowColor = Color(bulbRgb.toArgbInt())
                val isSelected = uiState.palettePinMode == PalettePinMode.SINGLE_LIGHT_LOCK &&
                    target.id == uiState.selectedPaletteTargetId

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowColor.copy(alpha = 0.72f), Color.Transparent),
                        center = center,
                        radius = 14.dp.toPx(),
                    ),
                    radius = 14.dp.toPx(),
                    center = center,
                )
                drawCircle(
                    color = glowColor,
                    radius = 5.dp.toPx(),
                    center = center,
                )
                if (isSelected) {
                    drawCircle(
                        color = Color.White,
                        radius = 7.dp.toPx(),
                        center = center,
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                }
            }
        }

        // Invisible tap targets over the 3 bulbs for quick single-light selection
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(positionedSlots) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        val hit = positionedSlots.minByOrNull { (_, coord) ->
                            hypot(down.position.x - w * coord.uX, down.position.y - h * coord.wY)
                        }
                        if (hit != null) {
                            val dist = hypot(
                                down.position.x - w * hit.second.uX,
                                down.position.y - h * hit.second.wY,
                            )
                            if (dist <= 20.dp.toPx()) {
                                var moved = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) {
                                        if (!moved && !ch.isConsumed) {
                                            onSelectTarget(hit.first.id)
                                            ch.consume()
                                        }
                                        break
                                    }
                                    if (hypot(ch.position.x - down.position.x, ch.position.y - down.position.y) >
                                        viewConfiguration.touchSlop
                                    ) {
                                        moved = true
                                    }
                                }
                            }
                        }
                    }
                },
        )
    }
}
