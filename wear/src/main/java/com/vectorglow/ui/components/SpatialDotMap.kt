package com.vectorglow.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.vectorglow.data.model.AnimationMode
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.ui.theme.NightPalette

/**
 * Minimal spatial `(u_x, w_y)` dot map rendered on a pure black OLED canvas.
 */
@Composable
fun SpatialDotMap(
    targets: List<LightTarget>,
    projectedPoints: List<ProjectedLightPoint>,
    lightStates: Map<String, LightState>,
    lockedTargetId: String?,
    isBlackoutDipActive: Boolean = false,
    selectedTargetId: String? = null,
    reticleCoordinate: BulbCoordinate? = null,
    animationMode: AnimationMode? = null,
    dimGaugeProgress: Float? = null,
    modifier: Modifier = Modifier,
) {
    val pointById = projectedPoints.associateBy { it.id }

    Canvas(modifier = modifier) {
        val diameter = size.minDimension
        val pad = diameter * 0.22f
        val span = (diameter - pad * 2f).coerceAtLeast(1f)

        // Subtle dark circular field boundary
        drawCircle(
            color = NightPalette.BorderHairline,
            radius = diameter * 0.45f,
            style = Stroke(width = 1.dp.toPx()),
        )

        // Optional pitch-to-dim outer arc gauge
        if (dimGaugeProgress != null) {
            drawArc(
                color = NightPalette.SoftAmber,
                startAngle = -90f,
                sweepAngle = 360f * dimGaugeProgress.coerceIn(0f, 1f),
                useCenter = false,
                style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // Optional subtle direction hint lines for Spatial Animation view
        if (animationMode != null) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val arrowColor = NightPalette.MutedText.copy(alpha = 0.35f)
            when (animationMode) {
                AnimationMode.LEFT_TO_RIGHT, AnimationMode.RIGHT_TO_LEFT -> {
                    drawLine(
                        color = arrowColor,
                        start = Offset(pad * 0.8f, center.y),
                        end = Offset(size.width - pad * 0.8f, center.y),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }
                AnimationMode.DOWN_TO_UP, AnimationMode.UP_TO_DOWN -> {
                    drawLine(
                        color = arrowColor,
                        start = Offset(center.x, size.height - pad * 0.8f),
                        end = Offset(center.x, pad * 0.8f),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }
                AnimationMode.CIRCULAR_CW, AnimationMode.CIRCULAR_CCW -> {
                    drawCircle(
                        color = arrowColor,
                        radius = span * 0.36f,
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                }
            }
        }

        // Bulb dots positioned at (u_x, w_y)
        for (target in targets) {
            val coord = pointById[target.id]?.coordinate ?: target.coordinate ?: BulbCoordinate(0.5f, 0.5f)
            val cx = pad + coord.uX.coerceIn(0f, 1f) * span
            val cy = pad + (1f - coord.wY.coerceIn(0f, 1f)) * span
            val center = Offset(cx, cy)

            val isLocked = target.id == lockedTargetId
            val isSelected = target.id == selectedTargetId
            val st = lightStates[target.id]
            val isBlackedOut = isLocked && isBlackoutDipActive
            val isOn = !isBlackedOut && st?.isOn == true && st.brightness > 0.004f
            val dotColor = if (isOn) {
                val rgb = if (st.cieX != null && st.cieY != null) {
                    ColorSpace.cieXyToRgb(st.cieX, st.cieY, brightness = (0.35f + 0.65f * st.brightness))
                } else {
                    ColorSpace.cieXyToRgb(0.50f, 0.41f, brightness = (0.35f + 0.65f * st.brightness))
                }
                Color(rgb.toArgbInt())
            } else {
                NightPalette.Black
            }

            if (isLocked || isSelected) {
                drawCircle(
                    color = if (isLocked) NightPalette.SoftAmber else NightPalette.EmberRed,
                    radius = 11.dp.toPx(),
                    center = center,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }

            drawCircle(
                color = dotColor,
                radius = 7.dp.toPx(),
                center = center,
            )
            if (!isOn) {
                drawCircle(
                    color = NightPalette.MutedText,
                    radius = 7.dp.toPx(),
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
        }

        // Live aiming reticle crosshair
        if (reticleCoordinate != null) {
            val rx = (pad + reticleCoordinate.uX * span).coerceIn(8f, size.width - 8f)
            val ry = (pad + (1f - reticleCoordinate.wY) * span).coerceIn(8f, size.height - 8f)
            val reticleCenter = Offset(rx, ry)
            val cross = 5.dp.toPx()
            drawCircle(
                color = NightPalette.EmberRed.copy(alpha = 0.8f),
                radius = 4.dp.toPx(),
                center = reticleCenter,
                style = Stroke(width = 1.5.dp.toPx()),
            )
            drawLine(
                color = NightPalette.EmberRed.copy(alpha = 0.7f),
                start = Offset(rx - cross, ry),
                end = Offset(rx + cross, ry),
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                color = NightPalette.EmberRed.copy(alpha = 0.7f),
                start = Offset(rx, ry - cross),
                end = Offset(rx, ry + cross),
                strokeWidth = 1.dp.toPx(),
            )
        }
    }
}
