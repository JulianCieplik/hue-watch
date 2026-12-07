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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.coroutines.yield

/**
 * Screen 1: **Voice Mood & Color Ring**
 *
 * Displays the active anchor (`COUCH` / `BED`), current or generated mood title / status, front
 * mood room view with 3 bulbs mapped to Left / Above-Center / Right, a Speak Bubble button
 * launching native `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` into Gemini two-stage generation,
 * and the rotating outer color ring controlled by Watch 7 bezel (`onRotaryScrollEvent`), outer-ring
 * tap, or outer-ring drag without blocking `HorizontalPager` swipes across the center.
 */
@Composable
fun PaletteScreen(
    uiState: VectorGlowUiState,
    isPageActive: Boolean,
    onRotateDelta: (Float) -> Unit,
    onToggleAnchor: (AnchorId) -> Unit,
    onTogglePinMode: () -> Unit,
    onSelectTarget: (String) -> Unit,
    onCycleScenePreset: (MoodScene) -> Unit,
    onBeforeVoiceLaunch: () -> Unit,
    onVoiceTranscript: (String) -> Unit,
    onVoiceUnavailable: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    val palette = uiState.activePalette
    val targets = uiState.activeProfile.targets.take(3)
    val generationPhase = uiState.moodGenerationPhase
    val isGenerating = generationPhase == MoodGenerationPhase.PAINTING ||
        generationPhase == MoodGenerationPhase.MIXING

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

    val ringColors = remember(palette, uiState.paletteOffset) {
        val sampleSteps = 28
        (0..sampleSteps).map { i ->
            val t = VectorMath.wrapUnit((i.toFloat() / sampleSteps) + uiState.paletteOffset)
            Color(palette.sampleRgb(t).toArgbInt())
        }
    }

    val scenes = uiState.settings.savedScenes
    val nextScene = remember(scenes, palette.title) {
        val idx = scenes.indexOfFirst { it.title == palette.title }
        scenes.getOrNull((idx + 1).mod(scenes.size.coerceAtLeast(1)))
    }

    val nextAnchor = if (uiState.settings.activeAnchor == AnchorId.COUCH) AnchorId.BED else AnchorId.COUCH

    ScreenScaffold(
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black)
                .onRotaryScrollEvent { event ->
                    val pixels = if (event.verticalScrollPixels != 0f) {
                        event.verticalScrollPixels
                    } else {
                        event.horizontalScrollPixels
                    }
                    onRotateDelta(pixels / 900f)
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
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
                                onRotateDelta(diff / (2.0 * PI).toFloat())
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

                rotate(degrees = -90f, pivot = center) {
                    drawCircle(
                        brush = Brush.sweepGradient(colors = ringColors, center = center),
                        radius = radius,
                        center = center,
                        alpha = 0.28f,
                        style = Stroke(width = 16.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawCircle(
                        brush = Brush.sweepGradient(colors = ringColors, center = center),
                        radius = radius,
                        center = center,
                        style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 12 o'clock active color reticle dot
                val activeColor = Color(palette.sampleRgb(uiState.paletteOffset).toArgbInt())
                drawCircle(
                    color = Color.White,
                    radius = 4.5.dp.toPx(),
                    center = Offset(center.x, center.y - radius),
                )
                drawCircle(
                    color = activeColor,
                    radius = 2.5.dp.toPx(),
                    center = Offset(center.x, center.y - radius),
                )
            }

            // Center Voice Mood & Front Room View
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp, vertical = 22.dp),
            ) {
                // Top: Anchor chip (COUCH / BED) + Mood title
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = uiState.settings.activeAnchor.name,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = NightPalette.DimText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(NightPalette.SurfaceDark)
                                .border(1.dp, NightPalette.BorderHairline, RoundedCornerShape(10.dp))
                                .clickable { onToggleAnchor(nextAnchor) }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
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
                    }

                    Spacer(modifier = Modifier.height(3.dp))

                    val headerText = when (generationPhase) {
                        MoodGenerationPhase.PAINTING -> "Painting..."
                        MoodGenerationPhase.MIXING -> "Mixing..."
                        MoodGenerationPhase.ERROR -> uiState.moodGenerationMessage ?: "Try again"
                        MoodGenerationPhase.APPLIED, MoodGenerationPhase.IDLE -> palette.title
                    }
                    val headerColor = when (generationPhase) {
                        MoodGenerationPhase.PAINTING -> NightPalette.SoftAmber
                        MoodGenerationPhase.MIXING -> Color(0xFF38BDF8)
                        MoodGenerationPhase.ERROR -> NightPalette.EmberRed
                        MoodGenerationPhase.APPLIED, MoodGenerationPhase.IDLE -> Color.White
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
                        modifier = Modifier.clickable(enabled = !isGenerating) {
                            if (nextScene != null) onCycleScenePreset(nextScene)
                        },
                    )
                }

                // Middle: Front Mood View — room outline with couch/bed and 3 mapped bulbs (L, C-above, R)
                FrontMoodRoomView(
                    anchorId = uiState.settings.activeAnchor,
                    targets = targets,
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
        }
    }
}

@Composable
private fun FrontMoodRoomView(
    anchorId: AnchorId,
    targets: List<com.vectorglow.data.model.LightTarget>,
    uiState: VectorGlowUiState,
    onSelectTarget: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Map each bulb directly into its mapped L / C / R zone from the 2D Drag-Mapper so dragging
    // a bulb between L, C, and R moves it to Left, Above-Couch/Bed, or Right in the Front Mood View.
    val positionedSlots = remember(targets) {
        val grouped = targets.mapIndexed { index, target ->
            val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(index)
            target to DefaultProfiles.areaTagForUx(coord.uX)
        }
        val counts = mutableMapOf<String, Int>()
        val seen = mutableMapOf<String, Int>()
        grouped.forEach { (_, zone) -> counts[zone] = (counts[zone] ?: 0) + 1 }

        grouped.map { (target, zone) ->
            val idxInZone = seen[zone] ?: 0
            seen[zone] = idxInZone + 1
            val totalInZone = counts[zone] ?: 1
            val stagger = if (totalInZone <= 1) 0f else (idxInZone - (totalInZone - 1) / 2f) * 0.14f

            val slotCoord = when (zone) {
                "left" -> BulbCoordinate(0.14f, (0.54f + stagger).coerceIn(0.24f, 0.82f))
                "right" -> BulbCoordinate(0.86f, (0.54f + stagger).coerceIn(0.24f, 0.82f))
                else -> BulbCoordinate((0.50f + stagger).coerceIn(0.28f, 0.72f), 0.22f)
            }
            target to slotCoord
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

            // Minimalist couch / bed silhouette at bottom center
            if (anchorId == AnchorId.COUCH) {
                // Sofa backrest + seat + armrests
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
            } else {
                // Bed headboard + mattress
                drawRoundRect(
                    color = furnitureColor,
                    topLeft = Offset(w * 0.33f, h * 0.52f),
                    size = Size(w * 0.34f, h * 0.16f),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    style = Stroke(width = wallStroke),
                )
                drawRoundRect(
                    color = furnitureColor,
                    topLeft = Offset(w * 0.29f, h * 0.66f),
                    size = Size(w * 0.42f, h * 0.22f),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    style = Stroke(width = wallStroke),
                )
            }

            // Draw the 3 bulbs (Left, Above-Center, Right)
            positionedSlots.forEachIndexed { idx, (target, slotCoord) ->
                val bx = w * slotCoord.uX
                val by = h * slotCoord.wY
                val center = Offset(bx, by)

                val st = uiState.lightStates[target.id]
                val bulbRgb = if (st != null && st.cieX != null && st.cieY != null) {
                    ColorSpace.cieXyToRgb(st.cieX, st.cieY, brightness = 1.0f)
                } else {
                    val pin = target.pinnedPaletteOffset ?: DefaultProfiles.ringOffsetForUx(slotCoord.uX)
                    uiState.activePalette.sampleRgb(VectorMath.wrapUnit(pin + uiState.paletteOffset))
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
                                        if (!moved) {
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
