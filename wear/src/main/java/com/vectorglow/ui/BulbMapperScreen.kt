package com.vectorglow.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Screen 2: **2D Bulb Drag-Mapper**
 *
 * Pre-populates the bonded Hue bulbs in the `L` / `C` / `R` columns. Users drag each bulb node
 * across the `L`, `C`, and `R` areas to map its room position for the Front Mood View, tap a bulb
 * to pulse-identify it physically, and tap `Save Layout` to persist `(u_x, w_y)` coordinates.
 */
@Composable
fun BulbMapperScreen(
    uiState: VectorGlowUiState,
    onToggleAnchor: (AnchorId) -> Unit,
    onPulseBulb: (String) -> Unit,
    onZoneCrossedHaptic: () -> Unit,
    onSaveLayout: (AnchorId, Map<String, BulbCoordinate>) -> Unit,
) {
    val profile = uiState.activeProfile
    val targets = profile.targets.take(3)
    val nextAnchor = if (profile.id == AnchorId.COUCH) AnchorId.BED else AnchorId.COUCH

    val draftCoords = remember { mutableStateMapOf<String, BulbCoordinate>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var activeZone by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profile.id, targets) {
        draftCoords.clear()
        targets.forEachIndexed { index, target ->
            draftCoords[target.id] = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(index)
        }
    }

    ScreenScaffold(
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black)
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top header: Map Lights • COUCH / BED
            Text(
                text = "Map Lights • ${profile.id.name}",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White.copy(alpha = 0.90f),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleAnchor(nextAnchor) }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )

            // 2D L / C / R Drag-Mapper circular area
            val fieldSize = 122.dp
            val density = LocalDensity.current
            val fieldPx = with(density) { fieldSize.toPx() }

            Box(
                modifier = Modifier
                    .size(fieldSize)
                    .pointerInput(targets, fieldPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val hitRadius = 24.dp.toPx()
                            val hitTarget = targets.minByOrNull { t ->
                                val c = draftCoords[t.id] ?: BulbCoordinate(0.5f, 0.5f)
                                val bx = c.uX * fieldPx
                                val by = (1f - c.wY) * fieldPx
                                hypot(down.position.x - bx, down.position.y - by)
                            }
                            if (hitTarget == null) {
                                return@awaitEachGesture
                            }
                            val c0 = draftCoords[hitTarget.id] ?: BulbCoordinate(0.5f, 0.5f)
                            val dist0 = hypot(
                                down.position.x - c0.uX * fieldPx,
                                down.position.y - (1f - c0.wY) * fieldPx,
                            )
                            if (dist0 > hitRadius) {
                                // Swipe did not start on a bulb node -> let HorizontalPager handle it!
                                return@awaitEachGesture
                            }

                            draggingId = hitTarget.id
                            activeZone = DefaultProfiles.areaTagForUx(c0.uX)
                            val touchSlop = viewConfiguration.touchSlop
                            var dragging = false

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (!dragging) {
                                        onPulseBulb(hitTarget.id)
                                        change.consume()
                                    }
                                    draggingId = null
                                    activeZone = null
                                    break
                                }
                                if (!dragging) {
                                    val moved = hypot(
                                        change.position.x - down.position.x,
                                        change.position.y - down.position.y,
                                    )
                                    if (moved >= touchSlop) {
                                        dragging = true
                                        change.consume()
                                    }
                                } else {
                                    val nextUx = (change.position.x / fieldPx).coerceIn(0.10f, 0.90f)
                                    val nextWy = (1f - (change.position.y / fieldPx)).coerceIn(0.14f, 0.88f)
                                    draftCoords[hitTarget.id] = BulbCoordinate(nextUx, nextWy)
                                    val nextZone = DefaultProfiles.areaTagForUx(nextUx)
                                    if (nextZone != activeZone) {
                                        activeZone = nextZone
                                        onZoneCrossedHaptic()
                                    }
                                    change.consume()
                                }
                            }
                        }
                    },
            ) {
                Canvas(modifier = Modifier.fillMaxSize().clip(CircleShape)) {
                    val w = size.width
                    val h = size.height
                    val radius = size.minDimension / 2f
                    val center = Offset(w / 2f, h / 2f)

                    // Circular radar backdrop
                    drawCircle(
                        color = Color(0xFF0A0D10),
                        radius = radius,
                        center = center,
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.20f),
                        radius = radius,
                        center = center,
                        style = Stroke(width = 1.dp.toPx()),
                    )

                    // Highlight active L / C / R zone while dragging
                    val zoneToGlow = activeZone
                    if (zoneToGlow != null) {
                        val zoneTint = Color(0xFF28899C).copy(alpha = 0.22f)
                        when (zoneToGlow) {
                            "left" -> drawRect(
                                color = zoneTint,
                                topLeft = Offset(0f, 0f),
                                size = Size(w / 3f, h),
                            )
                            "center" -> drawRect(
                                color = zoneTint,
                                topLeft = Offset(w / 3f, 0f),
                                size = Size(w / 3f, h),
                            )
                            "right" -> drawRect(
                                color = zoneTint,
                                topLeft = Offset(w * 2f / 3f, 0f),
                                size = Size(w / 3f, h),
                            )
                        }
                    }

                    // Dashed vertical dividers separating L | C | R
                    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                    val divColor = Color.White.copy(alpha = 0.18f)
                    val rectTop = Offset(w / 3f, h * 0.08f)
                    drawLine(
                        color = divColor,
                        start = rectTop,
                        end = Offset(w / 3f, h * 0.92f),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dash,
                    )
                    drawLine(
                        color = divColor,
                        start = Offset(w * 2f / 3f, h * 0.08f),
                        end = Offset(w * 2f / 3f, h * 0.92f),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dash,
                    )

                    // Subtle bulb glows
                    targets.forEachIndexed { idx, target ->
                        val coord = draftCoords[target.id] ?: DefaultProfiles.presetZoneCoordinate(idx)
                        val bx = coord.uX * w
                        val by = (1f - coord.wY) * h
                        val bCenter = Offset(bx, by)
                        val isDragging = target.id == draggingId

                        val st = uiState.lightStates[target.id]
                        val bulbColor = if (st != null && st.cieX != null && st.cieY != null) {
                            Color(ColorSpace.cieXyToRgb(st.cieX, st.cieY, 1f).toArgbInt())
                        } else if (isDragging) {
                            Color(0xFF56CFE1)
                        } else {
                            NightPalette.SoftAmber
                        }

                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(bulbColor.copy(alpha = 0.45f), Color.Transparent),
                                center = bCenter,
                                radius = 19.dp.toPx(),
                            ),
                            radius = 19.dp.toPx(),
                            center = bCenter,
                        )
                        drawCircle(
                            color = Color(0xFF14181D),
                            radius = 12.dp.toPx(),
                            center = bCenter,
                        )
                        drawCircle(
                            color = if (isDragging) Color(0xFF64DFDF) else bulbColor,
                            radius = 12.dp.toPx(),
                            center = bCenter,
                            style = Stroke(width = if (isDragging) 2.dp.toPx() else 1.2.dp.toPx()),
                        )

                        // Simple crisp lightbulb glyph inside circle
                        drawCircle(
                            color = bulbColor.copy(alpha = 0.90f),
                            radius = 4.2.dp.toPx(),
                            center = Offset(bx, by - 1.2.dp.toPx()),
                        )
                        drawLine(
                            color = bulbColor.copy(alpha = 0.90f),
                            start = Offset(bx - 2.2.dp.toPx(), by + 4.dp.toPx()),
                            end = Offset(bx + 2.2.dp.toPx(), by + 4.dp.toPx()),
                            strokeWidth = 1.4.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }

                // L / C / R labels
                ZoneHeaderLabel("L", Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 8.dp))
                ZoneHeaderLabel("C", Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
                ZoneHeaderLabel("R", Modifier.align(Alignment.TopEnd).padding(end = 18.dp, top = 8.dp))

                // Short MAC / Zone labels directly beneath each draggable bulb node
                targets.forEachIndexed { idx, target ->
                    val coord = draftCoords[target.id] ?: DefaultProfiles.presetZoneCoordinate(idx)
                    val zoneLetter = when (DefaultProfiles.areaTagForUx(coord.uX)) {
                        "left" -> "L"
                        "right" -> "R"
                        else -> "C"
                    }
                    val shortMac = target.id.replace(":", "").takeLast(4)
                    val xPx = (coord.uX * fieldPx).roundToInt()
                    val yPx = ((1f - coord.wY) * fieldPx).roundToInt()

                    Text(
                        text = "$zoneLetter·$shortMac",
                        fontSize = 8.sp,
                        color = NightPalette.DimText,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.offset {
                            IntOffset(
                                x = (xPx - 18.dp.roundToPx()).coerceIn(0, (fieldPx - 36.dp.toPx()).roundToInt()),
                                y = (yPx + 13.dp.roundToPx()).coerceIn(0, (fieldPx - 12.dp.toPx()).roundToInt()),
                            )
                        },
                    )
                }
            }

            // Bottom Save Layout button
            Text(
                text = "Save Layout",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF143C45))
                    .border(1.dp, Color(0xFF48A9B8), RoundedCornerShape(14.dp))
                    .clickable { onSaveLayout(profile.id, draftCoords.toMap()) }
                    .padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun ZoneHeaderLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        fontSize = 9.sp,
        fontWeight = FontWeight.Medium,
        color = Color.White.copy(alpha = 0.45f),
        modifier = modifier,
    )
}
