package com.vectorglow.hardware

import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import com.vectorglow.domain.BrightnessRampMath
import com.vectorglow.domain.animation.ColorSpace
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Test-only in-memory [LightController] fake for JVM unit tests under `wear/src/test`.
 */
class FakeLightController(
    initialIds: List<String> = DefaultProfiles.defaultLightIds,
) : LightController {

    private val _states = MutableStateFlow(
        initialIds.associateWith {
            LightState(
                isOn = true,
                brightness = 0.35f,
                cieX = 0.50f,
                cieY = 0.41f,
                mirek = 366,
            )
        },
    )
    override val states: StateFlow<Map<String, LightState>> = _states.asStateFlow()

    private val _connectionStates = MutableStateFlow(
        initialIds.associateWith { ConnectionStatus.DISCONNECTED },
    )
    override val connectionStates: StateFlow<Map<String, ConnectionStatus>> =
        _connectionStates.asStateFlow()

    val connectedTargetRequests = mutableListOf<List<String>>()

    override fun connectTargets(targetIds: List<String>) {
        val normalized = targetIds.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        connectedTargetRequests += normalized
        _connectionStates.update { cur ->
            val next = cur.toMutableMap()
            normalized.forEach { mac -> next[mac] = ConnectionStatus.CONNECTED }
            next
        }
    }

    override suspend fun setState(targetId: String, state: LightState) {
        val clean = state.clamped()
        _states.update { it + (targetId to clean) }
        _connectionStates.update { it + (targetId to ConnectionStatus.CONNECTED) }
    }

    override suspend fun setPower(targetId: String, on: Boolean) {
        val prev = _states.value[targetId] ?: LightState(isOn = on, brightness = 0.5f)
        setState(targetId, prev.copy(isOn = on))
    }

    override suspend fun setBrightness(targetId: String, brightness: Float) {
        val clamped = brightness.coerceIn(0f, 1f)
        val shouldTurnOn = clamped >= BrightnessRampMath.POWER_ON_THRESHOLD
        val prev = _states.value[targetId] ?: LightState(
            isOn = shouldTurnOn,
            brightness = if (shouldTurnOn) clamped else 0f,
        )
        setState(
            targetId,
            prev.copy(
                isOn = shouldTurnOn,
                brightness = if (shouldTurnOn) clamped else 0f,
            ),
        )
    }

    override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) {
        val prev = _states.value[targetId] ?: LightState(isOn = true, brightness = 0.6f)
        setState(
            targetId,
            prev.copy(
                isOn = true,
                cieX = cieX.coerceIn(0f, 1f),
                cieY = cieY.coerceIn(0f, 1f),
                mirek = null,
            ),
        )
    }

    override suspend fun setColorTemp(targetId: String, mirek: Int) {
        val prev = _states.value[targetId] ?: LightState(isOn = true, brightness = 0.6f)
        setState(
            targetId,
            prev.copy(
                isOn = true,
                cieX = null,
                cieY = null,
                mirek = mirek.coerceIn(153, 500),
            ),
        )
    }

    override suspend fun applyScene(scene: MoodScene) {
        for (assignment in scene.assignments) {
            val xy = ColorSpace.hexToCieXy(assignment.hex)
            setState(
                assignment.hueLightId,
                LightState(
                    isOn = assignment.isOn && assignment.brightness > 0.004f,
                    brightness = assignment.brightness.coerceIn(0f, 1f),
                    cieX = xy.x,
                    cieY = xy.y,
                ),
            )
        }
    }

    override suspend fun pulseIdentify(targetId: String) {
        val previous = _states.value[targetId] ?: LightState(isOn = false, brightness = 0.5f)
        setState(targetId, previous.copy(isOn = true, brightness = 1.0f))
        delay(220L)
        setState(targetId, previous.copy(isOn = true, brightness = 0.15f))
        delay(220L)
        setState(targetId, previous)
    }

    override suspend fun disconnectAll() {
        _connectionStates.update { cur -> cur.mapValues { ConnectionStatus.DISCONNECTED } }
    }
}
