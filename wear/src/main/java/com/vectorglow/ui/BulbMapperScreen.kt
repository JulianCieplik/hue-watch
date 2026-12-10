package com.vectorglow.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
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
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightTarget
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object BulbMapperVisualMath {
    val FallbackWarmAmber = Color(0xFFFFBE6B)
    val FaintYellowHighlight = Color(0xFFFFE082)
    val SavePillFill = Color(0xFF143A47)
    const val ZONE_WASH_ALPHA = 0.14f
    const val ZONE_EDGE_ALPHA = 0.45f

    const val COORD_MIN_UX = 0.10f
    const val COORD_MAX_UX = 0.90f
    const val COORD_MIN_WY = 0.10f
    const val COORD_MAX_WY = 0.90f

    fun zoneLetterForUx(uX: Float): String = when (DefaultProfiles.areaTagForUx(uX)) {
        "left" -> "L"
        "right" -> "R"
        else -> "C"
    }

    fun formatZoneBulbLabel(uX: Float, index: Int): String =
        "${zoneLetterForUx(uX)}·${index + 1}"

    fun bulbGlowRadiusPx(bulbRadiusPx: Float, isHighlighted: Boolean): Float =
        bulbRadiusPx * if (isHighlighted) 2.15f else 1.95f

    /**
     * Symmetric room layout matching `PaletteScreen`'s Front Mood View:
     * `L` and `R` aligned at the same vertical height (`wY = 0.45f`), `C` centered higher above (`0.80f`).
     */
    fun symmetricZoneCoordinate(zoneOrTag: String?, index: Int): BulbCoordinate =
        when (zoneOrTag?.trim()?.lowercase()) {
            "left" -> DefaultProfiles.presetZoneCoordinate(0)
            "center" -> DefaultProfiles.presetZoneCoordinate(1)
            "right" -> DefaultProfiles.presetZoneCoordinate(2)
            else -> DefaultProfiles.presetZoneCoordinate(index)
        }

    fun resolveInitialCoordinate(target: LightTarget, index: Int): BulbCoordinate =
        target.coordinate ?: symmetricZoneCoordinate(target.areaTag, index)

    /**
     * Maps normalized room `(u_x, w_y)` into usable screen coordinates inside the circular watch
     * face, keeping bulbs clear of the top clock/`Map Lights` header, bottom `Save Layout` pill,
     * and circular display bezel.
     */
    fun coordToScreenOffset(
        coord: BulbCoordinate,
        widthPx: Float,
        heightPx: Float,
        yMinPx: Float,
        yMaxPx: Float,
        bezelInsetPx: Float,
    ): Offset {
        val spanY = (yMaxPx - yMinPx).coerceAtLeast(1f)
        val normY = ((coord.wY - COORD_MIN_WY) / (COORD_MAX_WY - COORD_MIN_WY)).coerceIn(0f, 1f)
        val py = (yMaxPx - normY * spanY).coerceIn(yMinPx, yMaxPx)
        val rawPx = coord.uX.coerceIn(COORD_MIN_UX, COORD_MAX_UX) * widthPx
        val cx = widthPx / 2f
        val cy = heightPx / 2f
        val maxR = (minOf(widthPx, heightPx) / 2f - bezelInsetPx).coerceAtLeast(16f)
        val dy = py - cy
        val halfChord = sqrt((maxR * maxR - dy * dy).coerceAtLeast(0f))
        val minX = (cx - halfChord).coerceAtLeast(widthPx * COORD_MIN_UX)
        val maxX = (cx + halfChord).coerceAtMost(widthPx * COORD_MAX_UX)
        val px = if (minX <= maxX) rawPx.coerceIn(minX, maxX) else cx
        return Offset(px, py)
    }

    /** Inverse of [coordToScreenOffset] for clamping pointer drag positions inside the usable circle. */
    fun screenOffsetToCoord(
        pos: Offset,
        widthPx: Float,
        heightPx: Float,
        yMinPx: Float,
        yMaxPx: Float,
        bezelInsetPx: Float,
    ): BulbCoordinate {
        val py = pos.y.coerceIn(yMinPx, yMaxPx)
        val cx = widthPx / 2f
        val cy = heightPx / 2f
        val maxR = (minOf(widthPx, heightPx) / 2f - bezelInsetPx).coerceAtLeast(16f)
        val dy = py - cy
        val halfChord = sqrt((maxR * maxR - dy * dy).coerceAtLeast(0f))
        val minX = (cx - halfChord).coerceAtLeast(widthPx * COORD_MIN_UX)
        val maxX = (cx + halfChord).coerceAtMost(widthPx * COORD_MAX_UX)
        val px = if (minX <= maxX) pos.x.coerceIn(minX, maxX) else cx
        val uX = (px / widthPx.coerceAtLeast(1f)).coerceIn(COORD_MIN_UX, COORD_MAX_UX)
        val spanY = (yMaxPx - yMinPx).coerceAtLeast(1f)
        val normY = ((yMaxPx - py) / spanY).coerceIn(0f, 1f)
        val wY = (COORD_MIN_WY + normY * (COORD_MAX_WY - COORD_MIN_WY)).coerceIn(COORD_MIN_WY, COORD_MAX_WY)
        return BulbCoordinate(uX, wY)
    }

    /**
     * Circular perimeter arc segments (startAngleDeg, sweepAngleDeg) bounding each vertical
     * third (`L`, `C`, `R`) inside the round room field (`acos(±1/3)` ≈ `70.53°` / `109.47°`).
     */
    fun zoneArcRanges(zone: String): List<Pair<Float, Float>> = when (zone) {
        "left" -> listOf(109.47f to 141.06f)
        "right" -> listOf(-70.53f to 141.06f)
        "center" -> listOf(-109.47f to 38.94f, 70.53f to 38.94f)
        else -> emptyList()
    }
}

/**
 * Screen 2: **2D Bulb Drag-Mapper**
 *
 * Full-screen circular room map pre-populated with bonded Hue bulbs aligned symmetrically to the
 * Mood / Couch view (`L` and `R` at equal vertical height, `C` centered higher above). Users drag
 * each bulb node across `L`, `C`, and `R` zones, tap a bulb to pulse-identify it, and tap
 * `Save Layout` to persist `(u_x, w_y)` coordinates.
 */
@Composable
fun BulbMapperScreen(
    uiState: VectorGlowUiState,
    onPulseBulb: (String) -> Unit,
    onZoneCrossedHaptic: () -> Unit,
    onSaveLayout: (Map<String, BulbCoordinate>) -> Unit,
) {
    val profile = uiState.activeProfile
    val targets = profile.targets.take(3)

    val draftCoords = remember { mutableStateMapOf<String, BulbCoordinate>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var activeZone by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profile.id, targets) {
        draftCoords.clear()
        targets.forEachIndexed { index, target ->
            draftCoords[target.id] = BulbMapperVisualMath.resolveInitialCoordinate(target, index)
        }
        if (selectedId != null && targets.none { it.id == selectedId }) {
            selectedId = null
        }
    }

    val displayedZone = activeZone ?: selectedId?.let { id ->
        draftCoords[id]?.let { DefaultProfiles.areaTagForUx(it.uX) }
    }

    ScreenScaffold(
        timeText = { TimeText() },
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
            val yMinPx = (heightPx * 0.25f).coerceAtLeast(with(density) { 48.dp.toPx() })
            val yMaxPx = (heightPx * 0.72f).coerceAtMost(heightPx - with(density) { 54.dp.toPx() })
            val bezelInsetPx = with(density) { 18.dp.toPx() }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(targets, widthPx, heightPx, yMinPx, yMaxPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val hitRadius = 26.dp.toPx()
                            val hitTarget = targets.minByOrNull { t ->
                                val c = draftCoords[t.id] ?: BulbCoordinate(0.5f, 0.5f)
                                val pos = BulbMapperVisualMath.coordToScreenOffset(
                                    coord = c,
                                    widthPx = widthPx,
                                    heightPx = heightPx,
                                    yMinPx = yMinPx,
                                    yMaxPx = yMaxPx,
                                    bezelInsetPx = bezelInsetPx,
                                )
                                hypot(down.position.x - pos.x, down.position.y - pos.y)
                            } ?: return@awaitEachGesture

                            val c0 = draftCoords[hitTarget.id] ?: BulbCoordinate(0.5f, 0.5f)
                            val pos0 = BulbMapperVisualMath.coordToScreenOffset(
                                coord = c0,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                yMinPx = yMinPx,
                                yMaxPx = yMaxPx,
                                bezelInsetPx = bezelInsetPx,
                            )
                            val dist0 = hypot(down.position.x - pos0.x, down.position.y - pos0.y)
                            if (dist0 > hitRadius) {
                                // Swipe did not start on a bulb node -> let HorizontalPager handle it!
                                return@awaitEachGesture
                            }

                            draggingId = hitTarget.id
                            selectedId = hitTarget.id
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
                                    val nextCoord = BulbMapperVisualMath.screenOffsetToCoord(
                                        pos = change.position,
                                        widthPx = widthPx,
                                        heightPx = heightPx,
                                        yMinPx = yMinPx,
                                        yMaxPx = yMaxPx,
                                        bezelInsetPx = bezelInsetPx,
                                    )
                                    draftCoords[hitTarget.id] = nextCoord
                                    val nextZone = DefaultProfiles.areaTagForUx(nextCoord.uX)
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
                // Full-screen circular room map canvas
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape),
                ) {
                    val w = size.width
                    val h = size.height
                    val radius = size.minDimension / 2f
                    val center = Offset(w / 2f, h / 2f)
                    val yellowHighlight = BulbMapperVisualMath.FaintYellowHighlight

                    // Full-screen circular room backdrop
                    drawCircle(
                        color = Color(0xFF080A0E),
                        radius = radius,
                        center = center,
                    )

                    // Faint warm yellow active L / C / R zone wash clipped to full circle
                    if (displayedZone != null) {
                        val washAlpha = BulbMapperVisualMath.ZONE_WASH_ALPHA
                        when (displayedZone) {
                            "left" -> drawRect(
                                brush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0.0f to yellowHighlight.copy(alpha = washAlpha),
                                        0.68f to yellowHighlight.copy(alpha = washAlpha * 0.35f),
                                        1.0f to Color.Transparent,
                                    ),
                                    startX = 0f,
                                    endX = w / 3f,
                                ),
                                topLeft = Offset(0f, 0f),
                                size = Size(w / 3f, h),
                            )
                            "center" -> drawRect(
                                brush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0.0f to Color.Transparent,
                                        0.5f to yellowHighlight.copy(alpha = washAlpha),
                                        1.0f to Color.Transparent,
                                    ),
                                    startX = w / 3f,
                                    endX = w * 2f / 3f,
                                ),
                                topLeft = Offset(w / 3f, 0f),
                                size = Size(w / 3f, h),
                            )
                            "right" -> drawRect(
                                brush = Brush.horizontalGradient(
                                    colorStops = arrayOf(
                                        0.0f to Color.Transparent,
                                        0.32f to yellowHighlight.copy(alpha = washAlpha * 0.35f),
                                        1.0f to yellowHighlight.copy(alpha = washAlpha),
                                    ),
                                    startX = w * 2f / 3f,
                                    endX = w,
                                ),
                                topLeft = Offset(w * 2f / 3f, 0f),
                                size = Size(w / 3f, h),
                            )
                        }
                    }

                    // Subtle full-circle perimeter hairline
                    drawCircle(
                        color = Color.White.copy(alpha = 0.16f),
                        radius = radius - 0.5.dp.toPx(),
                        center = center,
                        style = Stroke(width = 1.dp.toPx()),
                    )

                    // Subtle faint yellow perimeter arc along active zone
                    if (displayedZone != null) {
                        val arcInset = Offset(1.dp.toPx(), 1.dp.toPx())
                        val arcSize = Size(w - 2.dp.toPx(), h - 2.dp.toPx())
                        BulbMapperVisualMath.zoneArcRanges(displayedZone).forEach { (startDeg, sweepDeg) ->
                            drawArc(
                                color = yellowHighlight.copy(alpha = 0.14f),
                                startAngle = startDeg,
                                sweepAngle = sweepDeg,
                                useCenter = false,
                                topLeft = arcInset,
                                size = arcSize,
                                style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
                            )
                            drawArc(
                                color = yellowHighlight.copy(alpha = BulbMapperVisualMath.ZONE_EDGE_ALPHA),
                                startAngle = startDeg,
                                sweepAngle = sweepDeg,
                                useCenter = false,
                                topLeft = arcInset,
                                size = arcSize,
                                style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }

                    // Dashed vertical dividers spanning across the full room circle (L | C | R)
                    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                    val leftDivActive = displayedZone == "left" || displayedZone == "center"
                    val rightDivActive = displayedZone == "right" || displayedZone == "center"
                    val baseDivColor = Color.White.copy(alpha = 0.16f)
                    val activeDivColor = yellowHighlight.copy(alpha = BulbMapperVisualMath.ZONE_EDGE_ALPHA)

                    drawLine(
                        color = if (leftDivActive) activeDivColor else baseDivColor,
                        start = Offset(w / 3f, h * 0.04f),
                        end = Offset(w / 3f, h * 0.96f),
                        strokeWidth = if (leftDivActive) 1.2.dp.toPx() else 1.dp.toPx(),
                        pathEffect = dash,
                    )
                    drawLine(
                        color = if (rightDivActive) activeDivColor else baseDivColor,
                        start = Offset(w * 2f / 3f, h * 0.04f),
                        end = Offset(w * 2f / 3f, h * 0.96f),
                        strokeWidth = if (rightDivActive) 1.2.dp.toPx() else 1.dp.toPx(),
                        pathEffect = dash,
                    )

                    // Very subtle faint COUCH outline centered near bottom of usable room canvas (matching PaletteScreen)
                    val couchStroke = 1.dp.toPx()
                    val couchColor = Color.White.copy(alpha = 0.14f)
                    drawRoundRect(
                        color = couchColor,
                        topLeft = Offset(w * 0.36f, h * 0.59f),
                        size = Size(w * 0.28f, h * 0.08f),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(width = couchStroke),
                    )
                    drawRoundRect(
                        color = couchColor,
                        topLeft = Offset(w * 0.33f, h * 0.635f),
                        size = Size(w * 0.34f, h * 0.075f),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(width = couchStroke),
                    )

                    // Bulb nodes with live radial glow and faint yellow selection ring
                    val bulbRadius = 11.5.dp.toPx()
                    targets.forEachIndexed { idx, target ->
                        val coord = draftCoords[target.id]
                            ?: BulbMapperVisualMath.resolveInitialCoordinate(target, idx)
                        val bCenter = BulbMapperVisualMath.coordToScreenOffset(
                            coord = coord,
                            widthPx = w,
                            heightPx = h,
                            yMinPx = yMinPx,
                            yMaxPx = yMaxPx,
                            bezelInsetPx = bezelInsetPx,
                        )
                        val isHighlighted = target.id == draggingId || target.id == selectedId

                        val st = uiState.intendedLightStates[target.id] ?: uiState.lightStates[target.id]
                        val bulbColor = if (st != null && st.cieX != null && st.cieY != null) {
                            Color(ColorSpace.cieXyToRgb(st.cieX, st.cieY, 1f).toArgbInt())
                        } else {
                            BulbMapperVisualMath.FallbackWarmAmber
                        }

                        // Soft multi-stop radial ambient glow tinted to the bulb's own live color
                        val glowRadius = BulbMapperVisualMath.bulbGlowRadiusPx(bulbRadius, isHighlighted)
                        drawCircle(
                            brush = Brush.radialGradient(
                                colorStops = arrayOf(
                                    0.0f to bulbColor.copy(alpha = if (isHighlighted) 0.56f else 0.46f),
                                    0.45f to bulbColor.copy(alpha = if (isHighlighted) 0.28f else 0.20f),
                                    0.78f to bulbColor.copy(alpha = if (isHighlighted) 0.09f else 0.05f),
                                    1.0f to Color.Transparent,
                                ),
                                center = bCenter,
                                radius = glowRadius,
                            ),
                            radius = glowRadius,
                            center = bCenter,
                        )

                        // Soft faint yellow selection ring around selected / dragged bulb
                        if (isHighlighted) {
                            drawCircle(
                                color = yellowHighlight.copy(alpha = 0.20f),
                                radius = bulbRadius + 3.dp.toPx(),
                                center = bCenter,
                                style = Stroke(width = 3.2.dp.toPx()),
                            )
                            drawCircle(
                                color = yellowHighlight.copy(alpha = 0.72f),
                                radius = bulbRadius + 2.4.dp.toPx(),
                                center = bCenter,
                                style = Stroke(width = 1.4.dp.toPx()),
                            )
                        }

                        // Dark core disc
                        drawCircle(
                            color = Color(0xFF14181D),
                            radius = bulbRadius,
                            center = bCenter,
                        )

                        // Bulb rim
                        drawCircle(
                            color = if (isHighlighted) {
                                lerp(bulbColor, yellowHighlight, 0.45f)
                            } else {
                                bulbColor.copy(alpha = 0.88f)
                            },
                            radius = bulbRadius,
                            center = bCenter,
                            style = Stroke(width = if (isHighlighted) 1.7.dp.toPx() else 1.2.dp.toPx()),
                        )

                        // Crisp lightbulb glyph inside node
                        drawCircle(
                            color = bulbColor.copy(alpha = 0.92f),
                            radius = 4.dp.toPx(),
                            center = Offset(bCenter.x, bCenter.y - 1.2.dp.toPx()),
                        )
                        drawLine(
                            color = bulbColor.copy(alpha = 0.92f),
                            start = Offset(bCenter.x - 2.1.dp.toPx(), bCenter.y + 3.8.dp.toPx()),
                            end = Offset(bCenter.x + 2.1.dp.toPx(), bCenter.y + 3.8.dp.toPx()),
                            strokeWidth = 1.4.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }

                // Floating compact "Map Lights" title cleanly below the top Watch clock
                Text(
                    text = "Map Lights",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White.copy(alpha = 0.88f),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 20.dp),
                )

                // L / C / R zone headers positioned safely inside the circular curve
                ZoneHeaderLabel(
                    text = "L",
                    active = displayedZone == "left",
                    modifier = Modifier.offset {
                        IntOffset(
                            x = (widthPx * 0.22f - 4.dp.toPx()).roundToInt(),
                            y = 37.dp.roundToPx(),
                        )
                    },
                )
                ZoneHeaderLabel(
                    text = "C",
                    active = displayedZone == "center",
                    modifier = Modifier.offset {
                        IntOffset(
                            x = (widthPx * 0.50f - 4.dp.toPx()).roundToInt(),
                            y = 35.dp.roundToPx(),
                        )
                    },
                )
                ZoneHeaderLabel(
                    text = "R",
                    active = displayedZone == "right",
                    modifier = Modifier.offset {
                        IntOffset(
                            x = (widthPx * 0.78f - 4.dp.toPx()).roundToInt(),
                            y = 37.dp.roundToPx(),
                        )
                    },
                )

                // 1-based Zone · Bulb number labels directly beneath each draggable bulb node
                targets.forEachIndexed { idx, target ->
                    val coord = draftCoords[target.id]
                        ?: BulbMapperVisualMath.resolveInitialCoordinate(target, idx)
                    val pos = BulbMapperVisualMath.coordToScreenOffset(
                        coord = coord,
                        widthPx = widthPx,
                        heightPx = heightPx,
                        yMinPx = yMinPx,
                        yMaxPx = yMaxPx,
                        bezelInsetPx = bezelInsetPx,
                    )
                    val isHighlighted = target.id == draggingId || target.id == selectedId

                    Text(
                        text = BulbMapperVisualMath.formatZoneBulbLabel(coord.uX, idx),
                        fontSize = 8.sp,
                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isHighlighted) Color.White.copy(alpha = 0.94f) else NightPalette.DimText,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.offset {
                            IntOffset(
                                x = (pos.x - 10.dp.toPx()).roundToInt(),
                                y = (pos.y + 13.dp.toPx()).roundToInt(),
                            )
                        },
                    )
                }

                // Bottom Save Layout pill overlaid cleanly above the bottom pager dots
                Text(
                    text = "Save Layout",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 18.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(BulbMapperVisualMath.SavePillFill)
                        .border(
                            width = 1.dp,
                            color = Color.White.copy(alpha = 0.24f),
                            shape = RoundedCornerShape(14.dp),
                        )
                        .clickable { onSaveLayout(draftCoords.toMap()) }
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
private fun ZoneHeaderLabel(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        fontSize = 9.sp,
        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
        color = if (active) {
            BulbMapperVisualMath.FaintYellowHighlight.copy(alpha = 0.88f)
        } else {
            Color.White.copy(alpha = 0.42f)
        },
        modifier = modifier,
    )
}
