package com.vectorglow.ui

import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.domain.BrightnessRampMath
import com.vectorglow.hardware.LightController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BrightnessRampUiState(
    val brightness: Float,
    val ascending: Boolean,
    val heldSceneId: String? = null,
)

/**
 * Coordinates live press-and-hold brightness ramping across [MoodBrowserScreen] and
 * [PaletteScreen], throttling BLE writes to [BrightnessRampMath.BLE_THROTTLE_INTERVAL_MS]
 * during the hold and always dispatching one final unthrottled commit write on release.
 */
class BrightnessRampController(
    private val scope: CoroutineScope,
    private val controllerProvider: () -> LightController,
    private val targetsProvider: () -> List<LightTarget>,
    private val currentStatesProvider: () -> Map<String, LightState>,
    private val fallbackColorProvider: (targetId: String) -> LightState,
    private val activeMoodIdProvider: () -> String?,
    private val onApplyNonActiveScene: (MoodScene) -> Map<String, LightState>,
    private val onUpdateIntendedStates: (Map<String, LightState>) -> Unit,
    private val onTouchGesture: (Long) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _activeRamp = MutableStateFlow<BrightnessRampUiState?>(null)
    val activeRamp: StateFlow<BrightnessRampUiState?> = _activeRamp.asStateFlow()

    private var heldBaseStates: Map<String, LightState> = emptyMap()
    private var lastBleWriteMs: Long = Long.MIN_VALUE
    private var lastBrightness: Float = 0f
    private var writeJob: Job? = null

    fun onBrightnessHoldStart(scene: MoodScene? = null): Float {
        val now = clockMs()
        onTouchGesture(now)
        writeJob?.cancel()

        val activeMoodId = activeMoodIdProvider()
        val baseStates = if (scene != null && scene.id != activeMoodId) {
            onApplyNonActiveScene(scene)
        } else {
            val live = currentStatesProvider()
            targetsProvider().associate { target ->
                val existing = live[target.id]
                val resolved = if (existing != null && (existing.cieX != null || existing.mirek != null)) {
                    existing
                } else {
                    val fallback = fallbackColorProvider(target.id)
                    if (existing != null) {
                        fallback.copy(isOn = existing.isOn, brightness = existing.brightness)
                    } else {
                        fallback
                    }
                }
                target.id to resolved
            }
        }

        val startBrightness = if (baseStates.isEmpty()) {
            0.5f
        } else {
            baseStates.values.map { st ->
                if (st.isOn) st.brightness.coerceIn(0f, 1f) else 0f
            }.average().toFloat().coerceIn(0f, 1f)
        }

        heldBaseStates = baseStates
        lastBleWriteMs = Long.MIN_VALUE
        lastBrightness = startBrightness
        _activeRamp.value = BrightnessRampUiState(
            brightness = startBrightness,
            ascending = BrightnessRampMath.isAscending(startBrightness, 0f),
            heldSceneId = scene?.id,
        )
        return startBrightness
    }

    fun onBrightnessHoldUpdate(
        brightness: Float,
        ascending: Boolean? = null,
    ) {
        if (_activeRamp.value == null && heldBaseStates.isEmpty()) return
        val clamped = brightness.coerceIn(0f, 1f)
        val isAsc = ascending ?: (clamped >= lastBrightness)
        lastBrightness = clamped

        val nextStates = heldBaseStates.mapValues { (_, base) ->
            BrightnessRampMath.resolveTargetLightState(base, clamped)
        }
        onUpdateIntendedStates(nextStates)
        _activeRamp.update { cur ->
            cur?.copy(brightness = clamped, ascending = isAsc)
        }

        val now = clockMs()
        if (lastBleWriteMs == Long.MIN_VALUE ||
            (now - lastBleWriteMs) >= BrightnessRampMath.BLE_THROTTLE_INTERVAL_MS
        ) {
            lastBleWriteMs = now
            dispatchStates(nextStates)
        }
    }

    fun onBrightnessHoldEnd(finalBrightness: Float): Job? {
        val baseMap = heldBaseStates
        if (_activeRamp.value == null && baseMap.isEmpty()) return null

        val now = clockMs()
        onTouchGesture(now)

        val clamped = finalBrightness.coerceIn(0f, 1f)
        val finalStates = baseMap.mapValues { (_, base) ->
            BrightnessRampMath.resolveTargetLightState(base, clamped)
        }
        onUpdateIntendedStates(finalStates)
        heldBaseStates = emptyMap()
        lastBleWriteMs = Long.MIN_VALUE
        _activeRamp.value = null

        return dispatchStates(finalStates)
    }

    fun cancelIfActive(): Job? {
        if (_activeRamp.value == null && heldBaseStates.isEmpty()) return null
        return onBrightnessHoldEnd(lastBrightness)
    }

    private fun dispatchStates(states: Map<String, LightState>): Job {
        writeJob?.cancel()
        val job = scope.launch {
            val ctrl = controllerProvider()
            for ((targetId, lightState) in states) {
                ctrl.setState(targetId, lightState)
            }
        }
        writeJob = job
        return job
    }
}
