package com.vectorglow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.AnchorId
import com.vectorglow.domain.gesture.GestureMode
import com.vectorglow.ui.components.SpatialDotMap
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.roundToInt

@Composable
fun AimingScreen(
    uiState: VectorGlowUiState,
    onToggleAnchor: (AnchorId) -> Unit,
    onCenterTap: () -> Unit,
    onSelectDemoBulb: (String) -> Unit,
    onAdjustBrightness: (Float) -> Unit,
    onTogglePower: (String) -> Unit,
    onOpenCalibration: () -> Unit,
) {
    val profile = uiState.activeProfile
    val lockedTarget = profile.targets.find { it.id == uiState.gesture.lockedTargetId }
    val lockedIntendedState = lockedTarget?.let {
        uiState.intendedLightStates[it.id] ?: uiState.lightStates[it.id]
    }
    val dimProgress = when {
        uiState.gesture.mode == GestureMode.DIMMING -> uiState.gesture.targetBrightness
        lockedTarget != null -> lockedIntendedState?.brightness
        else -> null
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
            // Top bar: BED / COUCH anchor selector + transport badge
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AnchorId.entries.forEach { anchor ->
                    val selected = anchor == uiState.settings.activeAnchor
                    Text(
                        text = anchor.name,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) NightPalette.Black else NightPalette.DimText,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) NightPalette.SoftAmber else NightPalette.SurfaceDark)
                            .clickable { onToggleAnchor(anchor) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = if (uiState.useBleHardware) "BLE" else "SIM",
                    fontSize = 9.sp,
                    color = if (uiState.useBleHardware) NightPalette.EmberRed else NightPalette.MutedText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(NightPalette.SurfaceDark)
                        .clickable { onOpenCalibration() }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }

            // Center dot-map & tap clutch
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .clickable { onCenterTap() },
                contentAlignment = Alignment.Center,
            ) {
                SpatialDotMap(
                    targets = profile.targets,
                    projectedPoints = uiState.projectedPoints,
                    lightStates = uiState.intendedLightStates.ifEmpty { uiState.lightStates },
                    lockedTargetId = uiState.gesture.lockedTargetId,
                    isBlackoutDipActive = uiState.isBlackoutDipActive,
                    reticleCoordinate = uiState.reticleCoordinate,
                    dimGaugeProgress = dimProgress,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Locked target & mode status + brightness controls ONLY when a lamp is selected
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val pulseTag = if (uiState.isBlackoutDipActive) " • BLINK" else ""
                val modeLabel = when (uiState.gesture.mode) {
                    GestureMode.AIMING -> if (lockedTarget != null) {
                        val pct = ((lockedIntendedState?.brightness ?: 0f) * 100f).roundToInt()
                        "LOCK ${lockedTarget.name} $pct%$pulseTag"
                    } else {
                        "AIM AT A LAMP (${uiState.gesture.inactivityRemainingMs / 1000}s)"
                    }
                    GestureMode.DIMMING -> {
                        val pct = ((uiState.gesture.targetBrightness ?: 0f) * 100f).roundToInt()
                        val nightTag = if (uiState.gesture.bedNightSafeActivated) " 1%BED" else ""
                        "DIM ${lockedTarget?.name.orEmpty()} $pct%$nightTag$pulseTag"
                    }
                    GestureMode.PAUSED -> if (uiState.gesture.resumeProgress > 0f) {
                        "RESUMING ${(uiState.gesture.resumeProgress * 100f).roundToInt()}%"
                    } else {
                        "SET • TURN UP 1.5s"
                    }
                    GestureMode.IDLE -> "IDLE (TAP TO WAKE)"
                }
                Text(
                    text = modeLabel,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = when {
                        uiState.isBlackoutDipActive -> NightPalette.EmberRed
                        uiState.gesture.mode == GestureMode.DIMMING -> NightPalette.SoftAmber
                        else -> NightPalette.DimText
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )

                Spacer(modifier = Modifier.height(4.dp))

                // Quick target chips (helpful both on wrist and in simulator without IMU)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    profile.targets.forEach { target ->
                        val isTargetLocked = target.id == uiState.gesture.lockedTargetId
                        Text(
                            text = target.name.take(5),
                            fontSize = 9.sp,
                            color = if (isTargetLocked) NightPalette.Black else NightPalette.DimText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (isTargetLocked) NightPalette.EmberRed else NightPalette.SurfaceDark,
                                )
                                .clickable { onSelectDemoBulb(target.id) }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                    if (lockedTarget != null) {
                        val isOn = lockedIntendedState?.isOn == true
                        Text(
                            text = if (isOn) "ON" else "OFF",
                            fontSize = 9.sp,
                            color = if (isOn) NightPalette.SoftAmber else NightPalette.MutedText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(NightPalette.SurfaceDim)
                                .clickable { onTogglePower(lockedTarget.id) }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(3.dp))

                if (lockedTarget != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "-15%",
                            fontSize = 9.sp,
                            color = NightPalette.MutedText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(NightPalette.SurfaceDark)
                                .clickable { onAdjustBrightness(-0.15f) }
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                        Text(
                            text = "+15%",
                            fontSize = 9.sp,
                            color = NightPalette.SoftAmber,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(NightPalette.SurfaceDark)
                                .clickable { onAdjustBrightness(0.15f) }
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                } else {
                    Text(
                        text = "Select lamp to adjust brightness",
                        fontSize = 9.sp,
                        color = NightPalette.MutedText,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}
