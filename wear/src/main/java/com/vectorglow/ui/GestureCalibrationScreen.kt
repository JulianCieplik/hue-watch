package com.vectorglow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.gesture.ZoneTargeting
import com.vectorglow.ui.theme.NightPalette

/**
 * Placeholder tile for the dedicated Gesture Calibration pager slot.
 * Full point-to-zone calibration UI will be implemented in the next pass.
 */
@Composable
fun GestureCalibrationScreen(
    uiState: VectorGlowUiState,
) {
    val profile = uiState.activeProfile
    val activeZones = ZoneTargeting.nonEmptyZones(profile)
    val calibratedCount = activeZones.count { zone ->
        profile.zoneVectors[zone]?.let { it != Vec3.ZERO } == true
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
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Text(
                text = "CALIBRATE",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = NightPalette.SoftAmber,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "Gesture calibration",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = NightPalette.DimText,
                textAlign = TextAlign.Center,
            )
            val zoneText = if (activeZones.isEmpty()) {
                "Map lights to L / C / R first"
            } else {
                "$calibratedCount/${activeZones.size} zones calibrated (${uiState.settings.forearmAxis.label})"
            }
            Text(
                text = zoneText,
                fontSize = 11.sp,
                color = NightPalette.MutedText,
                textAlign = TextAlign.Center,
            )
        }
    }
}
