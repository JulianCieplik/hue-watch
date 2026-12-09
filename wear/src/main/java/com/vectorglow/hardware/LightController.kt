package com.vectorglow.hardware

import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import kotlinx.coroutines.flow.StateFlow

/**
 * Backend-agnostic smart light transport contract.
 *
 * Phase 1 uses [BleLightController] (direct BLE GATT to `LCA004` bulbs) and
 * [SimulatedLightController] (local demo state). Future phases can swap in
 * `HueBridgeClipV2Controller` or `VirtualRoomController` without touching spatial math or UI.
 */
interface LightController {
    val states: StateFlow<Map<String, LightState>>
    val connectionStates: StateFlow<Map<String, ConnectionStatus>>

    suspend fun setState(targetId: String, state: LightState)
    suspend fun setPower(targetId: String, on: Boolean)
    suspend fun setBrightness(targetId: String, brightness: Float)
    suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float)
    suspend fun setColorTemp(targetId: String, mirek: Int)
    suspend fun applyScene(scene: MoodScene)
    suspend fun pulseIdentify(targetId: String)
    suspend fun disconnectAll()
}
