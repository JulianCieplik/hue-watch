package com.vectorglow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.ScrollInfoProvider
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.RoomZone
import com.vectorglow.ui.theme.NightPalette
import kotlinx.coroutines.yield

internal enum class BulbRowAction {
    BOND,
    BONDING,
    CONNECT,
    IDENTIFY,
}

internal data class BleBulbRowItem(
    val macAddress: String,
    val friendlyLabel: String,
    val statusLabel: String,
    val rssiLabel: String?,
    val zoneBadge: String?,
    val isConnected: Boolean,
    val isBonded: Boolean,
    val isConnecting: Boolean,
    val isBonding: Boolean,
    val primaryAction: BulbRowAction,
)

internal object BleScanUiMath {
    private val ConnectedGreen = Color(0xFF6EE7B7)

    fun formatSummaryStatus(
        isScanning: Boolean,
        connectedCount: Int,
        hasBlePermissions: Boolean,
    ): String = when {
        !hasBlePermissions -> "Permissions needed"
        isScanning -> "Scanning..."
        connectedCount > 0 -> "Connected: $connectedCount"
        else -> "No lights connected"
    }

    fun connectedCount(uiState: VectorGlowUiState): Int =
        uiState.discoveredDevices.count { dev ->
            val status = connectionStatusFor(uiState.connectionStates, dev.macAddress)
            dev.bonded && status == ConnectionStatus.CONNECTED
        }.coerceAtLeast(
            uiState.connectionStates.values.count { it == ConnectionStatus.CONNECTED },
        )

    fun buildBulbItems(uiState: VectorGlowUiState): List<BleBulbRowItem> {
        val targetOrder = uiState.activeProfile.targets.mapIndexed { index, target ->
            target.id.trim().uppercase() to index
        }.toMap()
        val targetByMac = uiState.activeProfile.targets.associateBy {
            it.id.trim().uppercase()
        }

        val orderedDevices = uiState.discoveredDevices.sortedWith(
            compareBy<DiscoveredHueDevice>(
                { targetOrder[it.macAddress.trim().uppercase()] ?: Int.MAX_VALUE },
                { it.macAddress.trim().uppercase() },
            ),
        )

        return orderedDevices.mapIndexed { idx, dev ->
            val normalizedMac = dev.macAddress.trim().uppercase()
            val connStatus = connectionStatusFor(uiState.connectionStates, normalizedMac)
            val target = targetByMac[normalizedMac]
            val zoneBadge = target?.let { RoomZone.forTarget(it).shortLabel }

            val isConnecting = dev.bonded && (
                connStatus == ConnectionStatus.CONNECTING ||
                    connStatus == ConnectionStatus.RECONNECTING
                )
            val isConnected = dev.bonded && connStatus == ConnectionStatus.CONNECTED

            val statusLabel = when {
                dev.bonding -> "Bonding..."
                !dev.bonded -> "Available"
                isConnected -> "Connected"
                isConnecting -> "Connecting..."
                else -> "Bonded"
            }

            val primaryAction = when {
                dev.bonding -> BulbRowAction.BONDING
                !dev.bonded -> BulbRowAction.BOND
                isConnected -> BulbRowAction.IDENTIFY
                else -> BulbRowAction.CONNECT
            }

            BleBulbRowItem(
                macAddress = normalizedMac,
                friendlyLabel = "Light ${idx + 1}",
                statusLabel = statusLabel,
                rssiLabel = dev.rssi?.let { "$it dBm" },
                zoneBadge = zoneBadge,
                isConnected = isConnected,
                isBonded = dev.bonded,
                isConnecting = isConnecting,
                isBonding = dev.bonding,
                primaryAction = primaryAction,
            )
        }
    }

    fun statusColor(item: BleBulbRowItem): Color = when {
        item.isConnected -> ConnectedGreen
        item.isConnecting || item.isBonding -> NightPalette.SoftAmber
        item.isBonded -> NightPalette.DimText
        else -> NightPalette.MutedText
    }

    private fun connectionStatusFor(
        connectionStates: Map<String, ConnectionStatus>,
        macAddress: String,
    ): ConnectionStatus? =
        connectionStates[macAddress]
            ?: connectionStates.entries.firstOrNull { it.key.equals(macAddress, ignoreCase = true) }?.value
}

/**
 * Dedicated BLE Scan & Bulb Connection tile (`PAGE_BLE_SCAN`).
 */
@Composable
fun BleScanScreen(
    uiState: VectorGlowUiState,
    isPageActive: Boolean,
    hasBlePermissions: Boolean,
    onRequestBlePermissions: () -> Unit,
    onToggleBleScan: () -> Unit,
    onBondDevice: (String) -> Unit,
    onConnectDevice: (String) -> Unit,
    onPulseDevice: (String) -> Unit,
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val focusRequester = remember { FocusRequester() }
    val layoutDirection = LocalLayoutDirection.current

    LaunchedEffect(isPageActive) {
        if (isPageActive) {
            yield()
            runCatching { focusRequester.requestFocus() }
        }
    }

    val items = remember(uiState.discoveredDevices, uiState.connectionStates, uiState.activeProfile.targets) {
        BleScanUiMath.buildBulbItems(uiState)
    }
    val connectedCount = remember(uiState.discoveredDevices, uiState.connectionStates) {
        BleScanUiMath.connectedCount(uiState)
    }
    val summaryStatus = remember(uiState.isScanningBle, connectedCount, hasBlePermissions) {
        BleScanUiMath.formatSummaryStatus(
            isScanning = uiState.isScanningBle,
            connectedCount = connectedCount,
            hasBlePermissions = hasBlePermissions,
        )
    }

    ScreenScaffold(
        scrollInfoProvider = ScrollInfoProvider(listState),
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black)
            .hierarchicalFocusGroup(active = isPageActive),
    ) { scaffoldPadding ->
        val startPad = scaffoldPadding.calculateStartPadding(layoutDirection).coerceAtLeast(12.dp)
        val endPad = scaffoldPadding.calculateEndPadding(layoutDirection).coerceAtLeast(12.dp)
        val topPad = scaffoldPadding.calculateTopPadding().coerceAtLeast(24.dp)
        val bottomPad = scaffoldPadding.calculateBottomPadding().coerceAtLeast(26.dp)

        ScalingLazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                start = startPad,
                end = endPad,
                top = topPad,
                bottom = bottomPad,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            autoCentering = AutoCenteringParams(itemIndex = 0),
            rotaryScrollableBehavior = null,
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black)
                .requestFocusOnHierarchyActive()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(
                        scrollableState = listState,
                        hapticFeedbackEnabled = true,
                    ),
                    focusRequester = focusRequester,
                ),
        ) {
            item(key = "scan_header") {
                ScanHeaderCard(
                    hasBlePermissions = hasBlePermissions,
                    isScanning = uiState.isScanningBle,
                    summaryStatus = summaryStatus,
                    connectedCount = connectedCount,
                    onRequestBlePermissions = onRequestBlePermissions,
                    onToggleBleScan = onToggleBleScan,
                )
            }

            if (items.isEmpty()) {
                item(key = "empty_hint") {
                    Text(
                        text = when {
                            !hasBlePermissions -> "Grant Bluetooth permissions to scan"
                            uiState.isScanningBle -> "Looking for Hue bulbs..."
                            else -> "Tap Scan to find Hue bulbs"
                        },
                        fontSize = 11.sp,
                        color = NightPalette.MutedText,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            } else {
                items(
                    items = items,
                    key = { it.macAddress },
                ) { item ->
                    BleBulbRow(
                        item = item,
                        onRowTap = {
                            when (item.primaryAction) {
                                BulbRowAction.BOND -> onBondDevice(item.macAddress)
                                BulbRowAction.CONNECT -> onConnectDevice(item.macAddress)
                                BulbRowAction.IDENTIFY -> onPulseDevice(item.macAddress)
                                BulbRowAction.BONDING -> Unit
                            }
                        },
                        onFlashTap = { onPulseDevice(item.macAddress) },
                    )
                }
            }

            uiState.statusMessage?.let { msg ->
                item(key = "status_footer") {
                    Text(
                        text = msg,
                        fontSize = 10.sp,
                        color = NightPalette.MutedText,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ScanHeaderCard(
    hasBlePermissions: Boolean,
    isScanning: Boolean,
    summaryStatus: String,
    connectedCount: Int,
    onRequestBlePermissions: () -> Unit,
    onToggleBleScan: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val buttonBg = when {
            !hasBlePermissions -> NightPalette.EmberRed
            isScanning -> NightPalette.SurfaceDim
            else -> NightPalette.SoftAmber
        }
        val buttonTextColor = when {
            !hasBlePermissions -> NightPalette.Black
            isScanning -> NightPalette.EmberRed
            else -> NightPalette.Black
        }
        val buttonBorder = if (isScanning && hasBlePermissions) {
            Modifier.border(
                width = 1.dp,
                color = NightPalette.EmberRed.copy(alpha = 0.7f),
                shape = RoundedCornerShape(18.dp),
            )
        } else {
            Modifier
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(buttonBg)
                .then(buttonBorder)
                .clickable {
                    if (!hasBlePermissions) onRequestBlePermissions() else onToggleBleScan()
                }
                .padding(horizontal = 18.dp, vertical = 7.dp),
        ) {
            Text(
                text = when {
                    !hasBlePermissions -> "Grant BLE"
                    isScanning -> "Stop Scan"
                    else -> "Scan"
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = buttonTextColor,
            )
        }

        Text(
            text = summaryStatus,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = when {
                !hasBlePermissions -> NightPalette.EmberRed
                isScanning -> NightPalette.SoftAmber
                connectedCount > 0 -> Color(0xFF6EE7B7)
                else -> NightPalette.MutedText
            },
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BleBulbRow(
    item: BleBulbRowItem,
    onRowTap: () -> Unit,
    onFlashTap: () -> Unit,
) {
    val borderColor = when {
        item.isConnected -> Color(0xFF6EE7B7).copy(alpha = 0.45f)
        item.isConnecting || item.isBonding -> NightPalette.SoftAmber.copy(alpha = 0.50f)
        item.isBonded -> NightPalette.BorderHairline
        else -> NightPalette.BorderHairline.copy(alpha = 0.7f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(NightPalette.SurfaceDark)
            .border(width = 1.dp, color = borderColor, shape = RoundedCornerShape(16.dp))
            .clickable(enabled = !item.isBonding) { onRowTap() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.friendlyLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.zoneBadge != null) {
                    Text(
                        text = item.zoneBadge,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = NightPalette.SoftAmber,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(NightPalette.SurfaceDim)
                            .border(
                                width = 0.8.dp,
                                color = NightPalette.SoftAmber.copy(alpha = 0.4f),
                                shape = RoundedCornerShape(6.dp),
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }

            val detail = buildString {
                append(item.statusLabel)
                if (item.rssiLabel != null) {
                    append(" • ")
                    append(item.rssiLabel)
                }
            }
            Text(
                text = detail,
                fontSize = 10.sp,
                color = BleScanUiMath.statusColor(item),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (item.isBonded) {
            Text(
                text = "Flash",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = NightPalette.SoftAmber,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(NightPalette.SurfaceDim)
                    .clickable { onFlashTap() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        } else if (!item.isBonding) {
            Text(
                text = "Pair",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = NightPalette.Black,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(NightPalette.SoftAmber)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
