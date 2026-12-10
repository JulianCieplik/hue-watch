package com.vectorglow.ui

import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.model.ZoneAssignmentWire
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.hardware.LightController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrightnessRampControllerTest {

    private class RecordingLightController(
        initialStates: Map<String, LightState>,
    ) : LightController {
        private val _states = MutableStateFlow(initialStates)
        override val states: StateFlow<Map<String, LightState>> = _states.asStateFlow()
        override val connectionStates: StateFlow<Map<String, ConnectionStatus>> =
            MutableStateFlow(emptyMap())

        val setStateCalls = mutableListOf<Pair<String, LightState>>()

        override suspend fun setState(targetId: String, state: LightState) {
            setStateCalls += targetId to state
            _states.value = _states.value + (targetId to state)
        }

        override suspend fun setPower(targetId: String, on: Boolean) {}
        override suspend fun setBrightness(targetId: String, brightness: Float) {}
        override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) {}
        override suspend fun setColorTemp(targetId: String, mirek: Int) {}
        override suspend fun applyScene(scene: MoodScene) {}
        override suspend fun pulseIdentify(targetId: String) {}
        override suspend fun disconnectAll() {}
    }

    private fun createTargets(): List<LightTarget> = listOf(
        LightTarget("MAC_L", "Left", "left", Vec3(-0.7f, 0.7f, 0f).normalized()),
        LightTarget("MAC_C", "Center", "center", Vec3(0f, 0.7f, 0.7f).normalized()),
        LightTarget("MAC_R", "Right", "right", Vec3(0.7f, 0.7f, 0f).normalized()),
    )

    @Test
    fun `hold ramp throttles BLE writes to 100ms and always emits final unthrottled commit on release`() = runTest(UnconfinedTestDispatcher()) {
        val targets = createTargets()
        val initial = targets.associate {
            it.id to LightState(isOn = true, brightness = 0.40f, cieX = 0.45f, cieY = 0.40f)
        }
        val controller = RecordingLightController(initial)
        var fakeNow = 1_000L
        val intended = initial.toMutableMap()

        val rampController = BrightnessRampController(
            scope = this,
            controllerProvider = { controller },
            targetsProvider = { targets },
            currentStatesProvider = { intended },
            fallbackColorProvider = { LightState(isOn = true, brightness = 0.5f) },
            activeMoodIdProvider = { "mood-1" },
            onApplyNonActiveScene = { emptyMap() },
            onUpdateIntendedStates = { updates -> intended.putAll(updates) },
            clockMs = { fakeNow },
        )

        val startB = rampController.onBrightnessHoldStart(scene = null)
        assertEquals(0.40f, startB, 1e-5f)
        assertNotNull(rampController.activeRamp.value)
        assertEquals(0, controller.setStateCalls.size)

        // Simulate 16ms frame updates from t=1000..1240 (16 frames).
        // Throttled BLE batches should fire only at t=1000, 1100, 1200 (3 batches * 3 bulbs = 9 calls).
        val frameCount = 16
        for (i in 0 until frameCount) {
            val b = 0.40f + i * 0.02f
            rampController.onBrightnessHoldUpdate(b, ascending = true)
            assertEquals(b, rampController.activeRamp.value!!.brightness, 1e-5f)
            assertEquals(b, intended.getValue("MAC_L").brightness, 1e-5f)
            fakeNow += 16L
        }

        // 16 frames across 240ms must throttle down to 3 batches (9 calls across 3 bulbs)
        assertEquals(9, controller.setStateCalls.size)

        // Release at t=1256 (only 56ms since last throttled write at 1200ms) -> MUST commit final brightness!
        rampController.onBrightnessHoldEnd(0.73f)?.join()

        assertNull(rampController.activeRamp.value)
        // 3 throttled batches + 1 final unthrottled commit batch = 4 batches * 3 bulbs = 12 calls
        assertEquals(12, controller.setStateCalls.size)
        for (target in targets) {
            val landed = controller.states.value.getValue(target.id)
            assertTrue(landed.isOn)
            assertEquals(0.73f, landed.brightness, 1e-5f)
            assertEquals(0.45f, landed.cieX!!, 1e-5f)
        }
    }

    @Test
    fun `ramping down to 0f powers bulbs off and ramping back above 0_01 powers them back on with color intact`() = runTest(UnconfinedTestDispatcher()) {
        val targets = createTargets()
        val initial = targets.associate {
            it.id to LightState(isOn = true, brightness = 0.20f, cieX = 0.30f, cieY = 0.60f)
        }
        val controller = RecordingLightController(initial)
        var fakeNow = 2_000L
        val intended = initial.toMutableMap()

        val rampController = BrightnessRampController(
            scope = this,
            controllerProvider = { controller },
            targetsProvider = { targets },
            currentStatesProvider = { intended },
            fallbackColorProvider = { LightState(isOn = true, brightness = 0.5f) },
            activeMoodIdProvider = { null },
            onApplyNonActiveScene = { emptyMap() },
            onUpdateIntendedStates = { updates -> intended.putAll(updates) },
            clockMs = { fakeNow },
        )

        rampController.onBrightnessHoldStart()

        // Ramp to 0% -> turns bulbs off cleanly
        rampController.onBrightnessHoldUpdate(0.0f, ascending = false)
        for (target in targets) {
            val st = controller.states.value.getValue(target.id)
            assertFalse(st.isOn)
            assertEquals(0.0f, st.brightness, 1e-5f)
            assertEquals(0.30f, st.cieX!!, 1e-5f)
        }

        // Advance past throttle and ramp up above 0.01f -> powers bulbs back on
        fakeNow += 120L
        rampController.onBrightnessHoldUpdate(0.08f, ascending = true)
        for (target in targets) {
            val st = controller.states.value.getValue(target.id)
            assertTrue(st.isOn)
            assertEquals(0.08f, st.brightness, 1e-5f)
            assertEquals(0.30f, st.cieX!!, 1e-5f)
            assertEquals(0.60f, st.cieY!!, 1e-5f)
        }

        rampController.onBrightnessHoldEnd(0.08f)?.join()
    }

    @Test
    fun `holding a non-active mood applies its palette first and starts from its initial brightness`() = runTest(UnconfinedTestDispatcher()) {
        val profile = DefaultProfiles.createDefaultProfiles().getValue(com.vectorglow.data.model.AnchorId.COUCH)
        val targets = profile.targets
        val initial = targets.associate {
            it.id to LightState(isOn = true, brightness = 0.20f, cieX = 0.2f, cieY = 0.2f)
        }
        val controller = RecordingLightController(initial)
        val intended = initial.toMutableMap()
        var appliedSceneId: String? = null

        val otherScene = MoodScene(
            id = "scene-other",
            title = "Bright Sunset",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            wirePaletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#FF8C42", 0, 80),
                ZoneAssignmentWire("Center", "#FFB563", 1, 90),
                ZoneAssignmentWire("Right", "#3D2B56", 2, 70),
            ),
        )

        val rampController = BrightnessRampController(
            scope = this,
            controllerProvider = { controller },
            targetsProvider = { targets },
            currentStatesProvider = { intended },
            fallbackColorProvider = { LightState(isOn = true, brightness = 0.5f) },
            activeMoodIdProvider = { "scene-current" },
            onApplyNonActiveScene = { scene ->
                appliedSceneId = scene.id
                val mapped = MoodSpatialMapper.resolveMoodSceneForProfile(scene, profile)
                intended.putAll(mapped.targetStatesById)
                mapped.targetStatesById
            },
            onUpdateIntendedStates = { updates -> intended.putAll(updates) },
        )

        val startBrightness = rampController.onBrightnessHoldStart(otherScene)
        assertEquals("scene-other", appliedSceneId)
        assertEquals(0.80f, startBrightness, 1e-4f) // average of 0.80, 0.90, 0.70
        assertEquals("scene-other", rampController.activeRamp.value?.heldSceneId)

        rampController.onBrightnessHoldEnd(0.95f)?.join()
        assertNull(rampController.activeRamp.value)
        assertEquals(0.95f, controller.states.value.getValue(targets.first().id).brightness, 1e-4f)
    }
}
