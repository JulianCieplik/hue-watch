package com.vectorglow.hardware

import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import kotlinx.coroutines.flow.StateFlow

/**
 * Backend-agnostic smart light transport contract.
 *
 * Production runs exclusively on [BleLightController] (direct BLE GATT to `LCA004` bulbs).
 */
interface LightController {
    val states: StateFlow<Map<String, LightState>>
    val connectionStates: StateFlow<Map<String, ConnectionStatus>>

    fun connectTargets(targetIds: List<String>) {}
    suspend fun setState(targetId: String, state: LightState)
    suspend fun setPower(targetId: String, on: Boolean)
    suspend fun setBrightness(targetId: String, brightness: Float)
    suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float)
    suspend fun setColorTemp(targetId: String, mirek: Int)
    suspend fun applyScene(scene: MoodScene)
    suspend fun pulseIdentify(targetId: String)
    suspend fun disconnectAll()
}
