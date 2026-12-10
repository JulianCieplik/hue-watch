package com.vectorglow.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.vectorglow.data.model.AnimationMode
import com.vectorglow.ui.components.SpatialDotMap
import com.vectorglow.ui.theme.NightPalette

@Composable
fun AnimationScreen(
    uiState: VectorGlowUiState,
    isPageActive: Boolean,
    onSelectMode: (AnimationMode) -> Unit,
    onTogglePlay: () -> Unit,
    onCycleTimer: (Int) -> Unit,
    onRotaryScrub: (Float) -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(isPageActive) {
        if (isPageActive) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    val timerOptions = listOf(15, 30, 60)
    val nextTimer = timerOptions[(timerOptions.indexOf(uiState.autoStopMinutes) + 1) % timerOptions.size]

    ScreenScaffold(
        timeText = { TimeText() },
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black)
            .hierarchicalFocusGroup(active = isPageActive),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black)
                .requestFocusOnHierarchyActive()
                .onRotaryScrollEvent { event ->
                    if (!isPageActive) return@onRotaryScrollEvent false
                    onRotaryScrub(event.verticalScrollPixels / 1100f)
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Direction selector row 1 (L/R/U/D) + row 2 (CW/CCW)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        AnimationMode.LEFT_TO_RIGHT to "L→R",
                        AnimationMode.RIGHT_TO_LEFT to "R→L",
                        AnimationMode.DOWN_TO_UP to "D↑U",
                        AnimationMode.UP_TO_DOWN to "U↓D",
                    ).forEach { (mode, label) ->
                        ModeChip(label, uiState.animationMode == mode) { onSelectMode(mode) }
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        AnimationMode.CIRCULAR_CW to "CW ↻",
                        AnimationMode.CIRCULAR_CCW to "CCW ↺",
                    ).forEach { (mode, label) ->
                        ModeChip(label, uiState.animationMode == mode) { onSelectMode(mode) }
                    }
                }
            }

            // Live (u_x, w_y) dot map showing motion & colors
            SpatialDotMap(
                targets = uiState.activeProfile.targets,
                projectedPoints = uiState.projectedPoints,
                lightStates = uiState.lightStates,
                lockedTargetId = null,
                animationMode = uiState.animationMode,
                dimGaugeProgress = uiState.animationPhase,
                modifier = Modifier.size(84.dp),
            )

            // Play/Stop + Auto-stop timer (15 / 30 / 60 min)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (uiState.isAnimating) "STOP" else "PLAY",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = NightPalette.Black,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (uiState.isAnimating) NightPalette.EmberRed else NightPalette.SoftAmber)
                        .clickable { onTogglePlay() }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                )
                val minsLeft = (uiState.remainingAnimationSeconds + 59) / 60
                Text(
                    text = if (uiState.isAnimating) "${minsLeft}m left" else "${uiState.autoStopMinutes}m timer",
                    fontSize = 10.sp,
                    color = NightPalette.DimText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(NightPalette.SurfaceDark)
                        .clickable { onCycleTimer(nextTimer) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ModeChip(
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
            .background(if (selected) NightPalette.SoftAmber else NightPalette.SurfaceDark)
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}
