package com.vectorglow.ui

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.WifiNetworkBinder
import com.vectorglow.data.remote.WifiNetworkHandle
import com.vectorglow.data.storage.MigrationFlagStore
import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.ProfileRepository
import com.vectorglow.data.storage.SettingsCodec
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.gesture.HapticCue
import com.vectorglow.domain.gesture.GestureMode
import com.vectorglow.domain.gesture.GestureSnapshot
import com.vectorglow.domain.gesture.ZoneTargeting
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.hardware.LightController
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ZoneAimingAndGroupedControlTest {

    private class InMemoryMigrationFlagStore(
        initialCleanResetApplied: Boolean = true,
    ) : MigrationFlagStore {
        private var applied = initialCleanResetApplied
        override fun isCleanMoodResetV1Applied(): Boolean = applied
        override fun markCleanMoodResetV1Applied() {
            applied = true
        }
    }

    private class InMemoryPreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val updateMutex = Mutex()
        private val state = MutableStateFlow(initial)
        override val data: kotlinx.coroutines.flow.Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            updateMutex.withLock {
                val next = transform(state.value)
                state.value = next
                next
            }
    }

    private class RecordingLightController(
        initialStates: Map<String, LightState>,
    ) : LightController {
        private val _states = MutableStateFlow(initialStates)
        override val states: StateFlow<Map<String, LightState>> = _states.asStateFlow()

        private val _connectionStates = MutableStateFlow(
            initialStates.keys.associateWith { ConnectionStatus.CONNECTED },
        )
        override val connectionStates: StateFlow<Map<String, ConnectionStatus>> =
            _connectionStates.asStateFlow()

        val pulsedIds = mutableListOf<String>()
        val writtenStates = mutableListOf<Pair<String, LightState>>()

        override suspend fun setState(targetId: String, state: LightState) {
            val clean = state.clamped()
            writtenStates += targetId to clean
            _states.update { it + (targetId to clean) }
        }

        override suspend fun setPower(targetId: String, on: Boolean) {
            val prev = _states.value[targetId] ?: LightState(isOn = on, brightness = 0.5f)
            _states.update { it + (targetId to prev.copy(isOn = on)) }
        }

        override suspend fun setBrightness(targetId: String, brightness: Float) {
            val prev = _states.value[targetId] ?: LightState(isOn = true, brightness = brightness)
            setState(targetId, prev.copy(isOn = brightness >= 0.01f, brightness = brightness))
        }

        override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) = Unit
        override suspend fun setColorTemp(targetId: String, mirek: Int) = Unit
        override suspend fun applyScene(scene: MoodScene) = Unit

        override suspend fun pulseIdentify(targetId: String) {
            pulsedIds += targetId
        }

        override suspend fun disconnectAll() = Unit
    }

    private object NoopWifiNetworkBinder : WifiNetworkBinder {
        override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle? = null
    }

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(
        repository: ProfileRepository,
        controller: LightController,
        bondedMacs: List<String>,
    ): VectorGlowViewModel = VectorGlowViewModel(
        application = Application(),
        repository = repository,
        controller = controller,
        orientationFlowProvider = { MutableSharedFlow() },
        sensorAvailableFlow = MutableStateFlow(true),
        bondedDeviceProvider = { bondedMacs.mapIndexed { i, mac -> mac to "Hue ${i + 1}" } },
        hasBleConnectPermissionProvider = { true },
        networkBinder = NoopWifiNetworkBinder,
        registerReceiverOnInit = false,
        calibrationStepMs = 1L,
    )

    private fun vectorWithPitchDeg(baseHorizontal: Vec3, pitchDeg: Float): Vec3 {
        val horiz = Vec3(baseHorizontal.x, baseHorizontal.y, 0f).normalized()
        val rad = (pitchDeg * PI / 180.0).toFloat()
        return Vec3(horiz.x * cos(rad), horiz.y * cos(rad), sin(rad)).normalized()
    }

    private data class StillnessFixture(
        val viewModel: VectorGlowViewModel,
        val controller: RecordingLightController,
        val leftBulbIds: List<String>,
        val leftDirection: Vec3,
        val rightDirection: Vec3,
    )

    private suspend fun createStillnessFixture(): StillnessFixture {
        val leftBulbIds = listOf("11:22:33:44:55:11", "11:22:33:44:55:12")
        val rightBulbId = "11:22:33:44:55:13"
        val leftDirection = Vec3(-1f, 0f, 0f)
        val rightDirection = Vec3(1f, 0f, 0f)
        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(leftBulbIds[0], "Left A", "left", leftDirection, coordinate = BulbCoordinate(0.15f, 0.45f)),
                LightTarget(leftBulbIds[1], "Left B", "left", leftDirection, coordinate = BulbCoordinate(0.25f, 0.60f)),
                LightTarget(rightBulbId, "Right", "right", rightDirection, coordinate = BulbCoordinate(0.85f, 0.45f)),
            ),
            zoneVectors = mapOf(
                RoomZone.LEFT to leftDirection,
                RoomZone.RIGHT to rightDirection,
            ),
        )
        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(AnchorId.COUCH to profile),
                ),
            )
        }
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = RecordingLightController(
            mapOf(
                leftBulbIds[0] to LightState(isOn = true, brightness = 0.50f),
                leftBulbIds[1] to LightState(isOn = true, brightness = 0.50f),
                rightBulbId to LightState(isOn = true, brightness = 0.70f),
            ),
        )
        val viewModel = createViewModel(repository, controller, leftBulbIds + rightBulbId)
        viewModel.uiState.first { it.hasLoadedPersistedSettings }
        viewModel.onPageChanged(VectorGlowViewModel.PAGE_AIMING)
        return StillnessFixture(viewModel, controller, leftBulbIds, leftDirection, rightDirection)
    }

    private fun beginLeftDimming(fixture: StillnessFixture) {
        fixture.viewModel.handleLiveVector(fixture.leftDirection, nowMs = 1_000L)
        assertEquals(RoomZone.LEFT, fixture.viewModel.uiState.value.gesture.lockedZone)
        fixture.viewModel.onAimingScreenTapAt(nowMs = 1_100L)
        assertEquals(GestureMode.DIMMING, fixture.viewModel.uiState.value.gesture.mode)
    }

    private fun holdSteadyUntilAutoLock(
        fixture: StillnessFixture,
        pitchDeg: Float = 12f,
    ): Pair<Long, GestureSnapshot> {
        val viewModel = fixture.viewModel
        var nowMs = 1_200L
        viewModel.handleLiveVector(vectorWithPitchDeg(fixture.leftDirection, pitchDeg), nowMs)

        var stillSinceMs: Long? = null
        var candidateSinceMs: Long? = null
        var stableSamples = 0
        var samples = 0
        while (stableSamples < 10 && samples < 160) {
            nowMs += 50L
            viewModel.handleLiveVector(vectorWithPitchDeg(fixture.leftDirection, pitchDeg), nowMs)
            val progress = viewModel.uiState.value.gesture.stillnessProgress
            if (progress <= 0f) {
                candidateSinceMs = null
                stableSamples = 0
            } else {
                val observedSinceMs = nowMs - (progress * 2_000f).roundToLong()
                if (observedSinceMs == candidateSinceMs) {
                    stableSamples++
                } else {
                    candidateSinceMs = observedSinceMs
                    stableSamples = 1
                }
            }
            samples++
        }
        stillSinceMs = candidateSinceMs
        assertTrue("Expected the steady pitch to start a stillness hold", stillSinceMs != null)

        val lockAtMs = stillSinceMs!! + 2_000L
        var jitterSample = 0
        while (nowMs < lockAtMs) {
            nowMs = (nowMs + 100L).coerceAtMost(lockAtMs)
            val pitch = pitchDeg + if (jitterSample++ % 2 == 0) 0.1f else -0.1f
            viewModel.handleLiveVector(vectorWithPitchDeg(fixture.leftDirection, pitch), nowMs)
            if (nowMs < lockAtMs) {
                assertEquals(GestureMode.DIMMING, viewModel.uiState.value.gesture.mode)
            }
        }
        return lockAtMs to viewModel.uiState.value.gesture
    }

    @Test
    fun `aiming targets LEFT CENTER RIGHT and skips empty zones with 0 bulbs`() = runTest(testDispatcher) {
        val mac1 = "11:22:33:44:55:01"
        val mac2 = "11:22:33:44:55:02"
        val mac3 = "11:22:33:44:55:03"

        val leftDir = Vec3(-1f, 0f, 0f)
        val centerDir = Vec3(0f, 1f, 0f)
        val rightDir = Vec3(1f, 0f, 0f)

        // Put mac1 & mac2 in LEFT, mac3 in RIGHT -> CENTER has 0 bulbs!
        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(mac1, "Left", "left", leftDir, coordinate = BulbCoordinate(0.15f, 0.45f)),
                LightTarget(mac2, "Left", "left", leftDir, coordinate = BulbCoordinate(0.24f, 0.62f)),
                LightTarget(mac3, "Right", "right", rightDir, coordinate = BulbCoordinate(0.84f, 0.45f)),
            ),
            zoneVectors = mapOf(
                RoomZone.LEFT to leftDir,
                RoomZone.CENTER to centerDir,
                RoomZone.RIGHT to rightDir,
            ),
        )

        val zoneTargets = ZoneTargeting.buildZoneAimTargets(profile)
        assertEquals(listOf("LEFT", "RIGHT"), zoneTargets.map { it.id })

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(AnchorId.COUCH to profile),
                ),
            )
        }
        val repo = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = RecordingLightController(
            mapOf(
                mac1 to LightState(isOn = true, brightness = 0.60f),
                mac2 to LightState(isOn = true, brightness = 0.40f),
                mac3 to LightState(isOn = true, brightness = 0.70f),
            ),
        )
        val vm = createViewModel(repo, controller, listOf(mac1, mac2, mac3))

        vm.onPageChanged(VectorGlowViewModel.PAGE_AIMING)

        // Pointing directly at CENTER (empty zone) must NOT lock onto CENTER
        vm.handleLiveVector(centerDir, nowMs = 1_000L)
        assertNull(vm.uiState.value.gesture.lockedZone)
        assertNull(vm.uiState.value.aimedZone)

        // Pointing at LEFT locks onto LEFT zone
        vm.handleLiveVector(leftDir, nowMs = 1_100L)
        assertEquals(RoomZone.LEFT, vm.uiState.value.gesture.lockedZone)
        assertEquals("Left", vm.uiState.value.aimedZone?.displayLabel)
    }

    @Test
    fun `pitch dimming and roll confirm write brightness to all bulbs in targeted zone including 0 pct off`() = runTest(testDispatcher) {
        val mac1 = "11:22:33:44:55:01"
        val mac2 = "11:22:33:44:55:02"
        val mac3 = "11:22:33:44:55:03"

        val leftDir = Vec3(-1f, 0f, 0f)
        val rightDir = Vec3(1f, 0f, 0f)

        // 2 bulbs in LEFT, 1 bulb in RIGHT
        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(mac1, "Left", "left", leftDir, coordinate = BulbCoordinate(0.14f, 0.45f)),
                LightTarget(mac2, "Left", "left", leftDir, coordinate = BulbCoordinate(0.24f, 0.65f)),
                LightTarget(mac3, "Right", "right", rightDir, coordinate = BulbCoordinate(0.84f, 0.45f)),
            ),
            zoneVectors = mapOf(
                RoomZone.LEFT to leftDir,
                RoomZone.RIGHT to rightDir,
            ),
        )
        val redXy = ColorSpace.hexToCieXy("#FF0000")
        val blueXy = ColorSpace.hexToCieXy("#0000FF")

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(AnchorId.COUCH to profile),
                ),
            )
        }
        val repo = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = RecordingLightController(
            mapOf(
                mac1 to LightState(isOn = true, brightness = 0.60f, cieX = redXy.x, cieY = redXy.y),
                mac2 to LightState(isOn = true, brightness = 0.40f, cieX = blueXy.x, cieY = blueXy.y),
                mac3 to LightState(isOn = true, brightness = 0.70f),
            ),
        )
        val vm = createViewModel(repo, controller, listOf(mac1, mac2, mac3))

        vm.onPageChanged(VectorGlowViewModel.PAGE_AIMING)
        vm.handleLiveVector(leftDir, nowMs = 1_000L)
        assertEquals(RoomZone.LEFT, vm.uiState.value.gesture.lockedZone)
        // Idle zone brightness is averaged across mac1 (0.60) and mac2 (0.40) -> 0.50
        assertEquals(0.50f, vm.uiState.value.aimedZone!!.brightness, 1e-3f)
        // Averaged RGB color of red + blue is purple-ish (non-zero R and B, low G)
        val zoneColor = vm.uiState.value.aimedZone!!.colorArgb
        assertTrue(((zoneColor ushr 16) and 0xFF) > 100)
        assertTrue((zoneColor and 0xFF) > 100)

        // Tap clutch to enter DIMMING on LEFT
        vm.onAimingScreenTap()
        assertEquals(GestureMode.DIMMING, vm.uiState.value.gesture.mode)

        // Pitch upward to raise brightness
        controller.writtenStates.clear()
        vm.handleLiveVector(vectorWithPitchDeg(leftDir, 12f), nowMs = 1_500L)
        advanceUntilIdle()

        val dimB = vm.uiState.value.gesture.targetBrightness!!
        assertTrue("Expected brightness > 0.50, got $dimB", dimB > 0.50f)
        assertEquals(dimB, vm.uiState.value.aimedZone!!.brightness, 1e-4f)
        // Both LEFT bulbs (mac1 & mac2) received the new brightness; RIGHT bulb (mac3) untouched
        assertEquals(dimB, controller.states.value.getValue(mac1).brightness, 1e-3f)
        assertEquals(dimB, controller.states.value.getValue(mac2).brightness, 1e-3f)
        assertEquals(0.70f, controller.states.value.getValue(mac3).brightness, 1e-3f)

        // Pitch all the way down to 0% and roll down to confirm -> powers OFF both LEFT bulbs cleanly
        for (step in 1..20) {
            vm.handleLiveVector(vectorWithPitchDeg(leftDir, -18f), nowMs = 1_600L + step * 120L)
        }
        assertEquals(0f, vm.uiState.value.gesture.targetBrightness!!, 1e-4f)
        vm.handleLiveVector(
            vec = vectorWithPitchDeg(leftDir, -18f),
            nowMs = 4_200L,
            watchFaceUpZ = -0.50f,
        )
        advanceUntilIdle()

        assertEquals(GestureMode.PAUSED, vm.uiState.value.gesture.mode)
        assertFalse(controller.states.value.getValue(mac1).isOn)
        assertFalse(controller.states.value.getValue(mac2).isOn)
        assertEquals(0f, controller.states.value.getValue(mac1).brightness, 1e-4f)
        assertEquals(0f, controller.states.value.getValue(mac2).brightness, 1e-4f)
        assertTrue(controller.states.value.getValue(mac3).isOn)
    }

    @Test
    fun `two seconds of stillness auto-locks zone brightness and blocks that zone during cooldown`() = runTest(testDispatcher) {
        val fixture = createStillnessFixture()
        beginLeftDimming(fixture)

        val (lockAtMs, lockedSnapshot) = holdSteadyUntilAutoLock(fixture)
        val lockCue = lockedSnapshot.hapticCues.filterIsInstance<HapticCue.DimStillnessLocked>().single()

        assertEquals("LEFT", lockCue.targetId)
        assertTrue(lockCue.brightness > 0.50f)
        assertEquals(GestureMode.AIMING, lockedSnapshot.mode)
        assertNull(lockedSnapshot.lockedZone)
        assertEquals(lockAtMs + 4_000L, fixture.viewModel.uiState.value.zoneCooldownUntilMs[RoomZone.LEFT])

        advanceUntilIdle()
        fixture.leftBulbIds.forEach { id ->
            assertEquals(lockCue.brightness, fixture.controller.states.value.getValue(id).brightness, 1e-3f)
        }

        fixture.viewModel.handleLiveVector(fixture.leftDirection, nowMs = lockAtMs + 100L)
        assertNull(fixture.viewModel.uiState.value.gesture.lockedZone)
    }

    @Test
    fun `stillness auto-lock commits zero brightness as off for every bulb in the zone`() = runTest(testDispatcher) {
        val fixture = createStillnessFixture()
        beginLeftDimming(fixture)

        val (_, lockedSnapshot) = holdSteadyUntilAutoLock(fixture, pitchDeg = -18f)
        val lockCue = lockedSnapshot.hapticCues.filterIsInstance<HapticCue.DimStillnessLocked>().single()
        assertEquals(0f, lockCue.brightness, 1e-4f)

        advanceUntilIdle()
        fixture.leftBulbIds.forEach { id ->
            val state = fixture.controller.states.value.getValue(id)
            assertFalse(state.isOn)
            assertEquals(0f, state.brightness, 1e-4f)
        }
    }

    @Test
    fun `brightness movement beyond deadband resets stillness and keeps aim attached`() = runTest(testDispatcher) {
        val fixture = createStillnessFixture()
        beginLeftDimming(fixture)
        fixture.viewModel.handleLiveVector(vectorWithPitchDeg(fixture.leftDirection, 12f), nowMs = 1_200L)

        for (step in 1..30) {
            fixture.viewModel.handleLiveVector(
                vectorWithPitchDeg(fixture.leftDirection, 12f),
                nowMs = 1_200L + step * 50L,
            )
        }
        val brightnessBeforeAdjustment = fixture.viewModel.uiState.value.gesture.targetBrightness!!
        assertTrue(fixture.viewModel.uiState.value.gesture.stillnessProgress > 0f)

        fixture.viewModel.handleLiveVector(vectorWithPitchDeg(fixture.leftDirection, 35f), nowMs = 2_800L)
        val afterAdjustment = fixture.viewModel.uiState.value.gesture
        assertTrue(kotlin.math.abs(afterAdjustment.targetBrightness!! - brightnessBeforeAdjustment) >= 0.02f)
        assertEquals(0f, afterAdjustment.stillnessProgress, 1e-4f)
        assertEquals(GestureMode.DIMMING, afterAdjustment.mode)
        assertEquals(RoomZone.LEFT, afterAdjustment.lockedZone)
    }

    @Test
    fun `zone cooldown blocks only that zone and expires after four seconds`() = runTest(testDispatcher) {
        val fixture = createStillnessFixture()
        beginLeftDimming(fixture)
        val (lockAtMs, _) = holdSteadyUntilAutoLock(fixture)
        val cooldownUntilMs = lockAtMs + 4_000L

        fixture.viewModel.handleLiveVector(fixture.leftDirection, nowMs = lockAtMs + 100L)
        assertNull(fixture.viewModel.uiState.value.gesture.lockedZone)

        fixture.viewModel.handleLiveVector(fixture.rightDirection, nowMs = lockAtMs + 200L)
        assertEquals(RoomZone.RIGHT, fixture.viewModel.uiState.value.gesture.lockedZone)

        fixture.viewModel.handleLiveVector(fixture.leftDirection, nowMs = cooldownUntilMs - 1L)
        assertNull(fixture.viewModel.uiState.value.gesture.lockedZone)

        fixture.viewModel.handleLiveVector(fixture.leftDirection, nowMs = cooldownUntilMs)
        assertEquals(RoomZone.LEFT, fixture.viewModel.uiState.value.gesture.lockedZone)
        assertFalse(RoomZone.LEFT in fixture.viewModel.uiState.value.zoneCooldownUntilMs)
    }

    @Test
    fun `reassigning bulbs in Map Lights immediately changes which bulbs respond to aimed zone`() = runTest(testDispatcher) {
        val mac1 = "11:22:33:44:55:01"
        val mac2 = "11:22:33:44:55:02"
        val mac3 = "11:22:33:44:55:03"

        val leftDir = Vec3(-1f, 0f, 0f)
        val centerDir = Vec3(0f, 1f, 0f)
        val rightDir = Vec3(1f, 0f, 0f)

        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(mac1, "Left", "left", leftDir, coordinate = BulbCoordinate(0.15f, 0.45f)),
                LightTarget(mac2, "Center", "center", centerDir, coordinate = BulbCoordinate(0.50f, 0.80f)),
                LightTarget(mac3, "Right", "right", rightDir, coordinate = BulbCoordinate(0.85f, 0.45f)),
            ),
            zoneVectors = mapOf(
                RoomZone.LEFT to leftDir,
                RoomZone.CENTER to centerDir,
                RoomZone.RIGHT to rightDir,
            ),
        )

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(AnchorId.COUCH to profile),
                ),
            )
        }
        val repo = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = RecordingLightController(
            mapOf(
                mac1 to LightState(isOn = true, brightness = 0.50f),
                mac2 to LightState(isOn = true, brightness = 0.50f),
                mac3 to LightState(isOn = true, brightness = 0.50f),
            ),
        )
        val vm = createViewModel(repo, controller, listOf(mac1, mac2, mac3))

        // Move bulb #2 (mac2) from CENTER into RIGHT via Map Lights saveMappedLayout
        vm.saveMappedLayout(
            mapOf(
                mac1 to BulbCoordinate(0.15f, 0.45f),
                mac2 to BulbCoordinate(0.78f, 0.55f), // now in RIGHT
                mac3 to BulbCoordinate(0.86f, 0.45f), // in RIGHT
            ),
        )
        advanceUntilIdle()

        // Aim at RIGHT and dim -> both mac2 and mac3 update together while mac1 stays at 0.50
        vm.onPageChanged(VectorGlowViewModel.PAGE_AIMING)
        vm.handleLiveVector(rightDir, nowMs = 2_000L)
        assertEquals(RoomZone.RIGHT, vm.uiState.value.gesture.lockedZone)
        vm.onAimingScreenTap()
        for (step in 1..4) {
            vm.handleLiveVector(vectorWithPitchDeg(rightDir, 12f), nowMs = 2_100L + step * 120L)
        }
        advanceUntilIdle()

        val dimmedB = vm.uiState.value.gesture.targetBrightness!!
        assertTrue(dimmedB > 0.55f)
        assertEquals(0.50f, controller.states.value.getValue(mac1).brightness, 1e-3f)
        assertEquals(dimmedB, controller.states.value.getValue(mac2).brightness, 1e-3f)
        assertEquals(dimmedB, controller.states.value.getValue(mac3).brightness, 1e-3f)
    }

    @Test
    fun `legacy per-bulb vectors migrate cleanly to zone vectors and zone calibration auto-advances and pulses group`() = runTest(testDispatcher) {
        val mac1 = "11:22:33:44:55:01"
        val mac2 = "11:22:33:44:55:02"
        val mac3 = "11:22:33:44:55:03"

        val v1 = Vec3(-0.90f, 0.40f, 0.15f).normalized()
        val v2 = Vec3(-0.80f, 0.55f, 0.22f).normalized()
        val v3 = Vec3(0.86f, 0.48f, 0.14f).normalized()
        val expectedLeftSum = VectorMath.averageNormalizedVectors(listOf(v1, v2))

        // Legacy JSON on disk WITHOUT "zone_vectors" key (2 bulbs in LEFT, 1 in RIGHT, 0 in CENTER)
        val legacyJson = """
            {
              "activeAnchor": "COUCH",
              "forearmAxis": "PLUS_X",
              "profiles": {
                "COUCH": {
                  "anchor_profile": "COUCH",
                  "targets": [
                    {
                      "id": "$mac1",
                      "name": "Left",
                      "area_tag": "left",
                      "directionVector": {"x": ${v1.x}, "y": ${v1.y}, "z": ${v1.z}},
                      "pinnedPaletteOffset": 0.0,
                      "coordinate": {"u_x": 0.14, "w_y": 0.45}
                    },
                    {
                      "id": "$mac2",
                      "name": "Left",
                      "area_tag": "left",
                      "directionVector": {"x": ${v2.x}, "y": ${v2.y}, "z": ${v2.z}},
                      "pinnedPaletteOffset": 0.0,
                      "coordinate": {"u_x": 0.25, "w_y": 0.60}
                    },
                    {
                      "id": "$mac3",
                      "name": "Right",
                      "area_tag": "right",
                      "directionVector": {"x": ${v3.x}, "y": ${v3.y}, "z": ${v3.z}},
                      "pinnedPaletteOffset": ${2f / 3f},
                      "coordinate": {"u_x": 0.85, "w_y": 0.45}
                    }
                  ]
                }
              },
              "savedScenes": []
            }
        """.trimIndent()

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs -> prefs[settingsKey] = legacyJson }
        val repo = ProfileRepository(dataStore, InMemoryMigrationFlagStore())

        val migrated = repo.settingsFlow.first().profiles.getValue(AnchorId.COUCH)
        assertEquals(setOf(RoomZone.LEFT, RoomZone.RIGHT), migrated.zoneVectors.keys)
        val migratedLeft = migrated.zoneVectors.getValue(RoomZone.LEFT)
        assertEquals(expectedLeftSum.x, migratedLeft.x, 1e-4f)
        assertEquals(expectedLeftSum.y, migratedLeft.y, 1e-4f)
        assertEquals(expectedLeftSum.z, migratedLeft.z, 1e-4f)
        assertEquals(v3.x, migrated.zoneVectors.getValue(RoomZone.RIGHT).x, 1e-4f)

        // Pulse selected zone LEFT flashes BOTH mac1 and mac2 together
        val controller = RecordingLightController(
            mapOf(
                mac1 to LightState(isOn = true, brightness = 0.5f),
                mac2 to LightState(isOn = true, brightness = 0.5f),
                mac3 to LightState(isOn = true, brightness = 0.5f),
            ),
        )
        val freshDataStore = InMemoryPreferencesDataStore()
        freshDataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(
                        AnchorId.COUCH to AnchorProfile(
                            id = AnchorId.COUCH,
                            targets = migrated.targets,
                            zoneVectors = emptyMap(),
                        ),
                    ),
                ),
            )
        }
        val vm = createViewModel(
            ProfileRepository(freshDataStore, InMemoryMigrationFlagStore()),
            controller,
            listOf(mac1, mac2, mac3),
        )

        // Starts on LEFT; empty CENTER is skipped; pulsing LEFT flashes both mac1 and mac2
        assertEquals(RoomZone.LEFT, vm.uiState.value.selectedCalibrationZone)
        vm.selectCalibrationZone(RoomZone.CENTER) // 0 bulbs -> ignored
        assertEquals(RoomZone.LEFT, vm.uiState.value.selectedCalibrationZone)

        vm.pulseSelectedCalibrationZone()
        advanceUntilIdle()
        assertEquals(setOf(mac1, mac2), controller.pulsedIds.toSet())

        // Calibrating LEFT auto-advances directly to RIGHT (skipping empty CENTER)
        vm.handleLiveVector(v1, nowMs = 1_000L)
        vm.startTwoSecondCalibration()
        advanceUntilIdle()
        assertEquals(RoomZone.RIGHT, vm.uiState.value.selectedCalibrationZone)
    }
}
