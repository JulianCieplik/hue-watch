package com.vectorglow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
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
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.roundToInt

@Composable
fun CalibrationScreen(
    uiState: VectorGlowUiState,
    hasBlePermissions: Boolean,
    onSelectAnchor: (AnchorId) -> Unit,
    onSelectAxis: (ForearmAxis) -> Unit,
    onSelectTarget: (String) -> Unit,
    onPulseIdentify: () -> Unit,
    onPulseDevice: (String) -> Unit,
    onCalibrateTwoSeconds: () -> Unit,
    onToggleBleTransport: (Boolean) -> Unit,
    onRequestBlePermissions: () -> Unit,
    onToggleBleScan: () -> Unit,
    onBondDevice: (String) -> Unit,
) {
    val scrollState = rememberScrollState()
    val targets = uiState.activeProfile.targets

    ScreenScaffold(
        scrollState = scrollState,
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .background(NightPalette.Black)
                .padding(horizontal = 18.dp, vertical = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "CALIBRATION & BLE",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = NightPalette.SoftAmber,
            )

            // Anchor profile + Wrist axis
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AnchorId.entries.forEach { anchor ->
                    val sel = anchor == uiState.settings.activeAnchor
                    CalChip(anchor.name, sel) { onSelectAnchor(anchor) }
                }
                ForearmAxis.entries.forEach { axis ->
                    val sel = axis == uiState.settings.forearmAxis
                    CalChip(axis.label, sel) { onSelectAxis(axis) }
                }
            }

            // Target MAC selector (by MAC suffix, no fixed Nightstand/Ceiling/Floor slot cycling)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                targets.forEach { target ->
                    val sel = target.id == uiState.selectedCalibrationTargetId
                    CalChip(target.id.takeLast(5), sel) { onSelectTarget(target.id) }
                }
            }

            // Pulse ID & 2s Average Calibrate buttons
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "PULSE ID",
                    fontSize = 10.sp,
                    color = NightPalette.DimText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(NightPalette.SurfaceDim)
                        .clickable { onPulseIdentify() }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                )
                val pct = (uiState.calibrationProgress * 100f).roundToInt()
                Text(
                    text = if (uiState.isCalibrating) "AIM $pct%" else "CAL 2s",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = NightPalette.Black,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(NightPalette.SoftAmber)
                        .clickable(enabled = !uiState.isCalibrating) { onCalibrateTwoSeconds() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }

            // Selected bulb vector & (u_x, w_y) summary
            val selectedTarget = targets.find { it.id == uiState.selectedCalibrationTargetId }
            if (selectedTarget != null) {
                val coord = selectedTarget.coordinate
                val coordText = if (coord != null) {
                    "u=${"%.2f".format(coord.uX)}, w=${"%.2f".format(coord.wY)}"
                } else {
                    "unprojected"
                }
                Text(
                    text = "${selectedTarget.id.takeLast(8)} | $coordText",
                    fontSize = 9.sp,
                    color = NightPalette.MutedText,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(modifier = Modifier.height(2.dp))

            // Transport switch: Demo Simulator vs Live BLE GATT
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CalChip("DEMO SIM", !uiState.useBleHardware) { onToggleBleTransport(false) }
                CalChip("LIVE BLE", uiState.useBleHardware) {
                    if (!hasBlePermissions) {
                        onRequestBlePermissions()
                    } else {
                        onToggleBleTransport(true)
                    }
                }
            }

            if (!hasBlePermissions) {
                Text(
                    text = "GRANT BLE PERMS",
                    fontSize = 9.sp,
                    color = NightPalette.EmberRed,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(NightPalette.SurfaceDark)
                        .clickable { onRequestBlePermissions() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            } else {
                Text(
                    text = if (uiState.isScanningBle) "STOP SCAN" else "SCAN HUE BULBS",
                    fontSize = 9.sp,
                    color = NightPalette.DimText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(NightPalette.SurfaceDark)
                        .clickable { onToggleBleScan() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }

            // Bonded bulbs show PULSE ID action (tap to flash physical bulb); unbonded bulbs show TAP TO BOND.
            uiState.discoveredDevices.sortedBy { it.address }.forEach { dev ->
                key(dev.address) {
                    val bondLabel = when {
                        dev.bonded -> "BONDED • PULSE"
                        dev.bonding -> "BONDING..."
                        else -> "TAP TO BOND"
                    }
                    Text(
                        text = "${dev.name} (${dev.macAddress.takeLast(5)}) $bondLabel",
                        fontSize = 9.sp,
                        color = when {
                            dev.bonded -> NightPalette.SoftAmber
                            dev.bonding -> NightPalette.EmberRed
                            else -> NightPalette.DimText
                        },
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(NightPalette.SurfaceDark)
                            .clickable {
                                when {
                                    dev.bonded -> onPulseDevice(dev.macAddress)
                                    !dev.bonding -> onBondDevice(dev.macAddress)
                                }
                            }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            uiState.statusMessage?.let { msg ->
                Text(
                    text = msg,
                    fontSize = 9.sp,
                    color = NightPalette.MutedText,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun CalChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 9.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        color = if (selected) NightPalette.Black else NightPalette.DimText,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) NightPalette.EmberRed else NightPalette.SurfaceDark)
            .clickable { onClick() }
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}
