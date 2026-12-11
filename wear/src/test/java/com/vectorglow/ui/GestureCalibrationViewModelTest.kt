package com.vectorglow.ui

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.DirectWifiNetworkBinder
import com.vectorglow.data.storage.MigrationFlagStore
import com.vectorglow.data.storage.ProfileRepository
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.hardware.LightController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GestureCalibrationViewModelTest {

    private lateinit var repository: ProfileRepository
    private lateinit var controller: FakeLightController
    private lateinit var orientationFlow: MutableSharedFlow<VectorMath.OrientationSample>
    private lateinit var sensorAvailableFlow: MutableStateFlow<Boolean>

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val dataStore = InMemoryPreferencesDataStore()
        repository = ProfileRepository(
            dataStore = dataStore,
            migrationFlags = object : MigrationFlagStore {
                private var applied = true
                override fun isCleanMoodResetV1Applied(): Boolean = applied
                override fun markCleanMoodResetV1Applied() {
                    applied = true
                }
            },
        )
        controller = FakeLightController()
        orientationFlow = MutableSharedFlow(extraBufferCapacity = 16)
        sensorAvailableFlow = MutableStateFlow(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(calibrationStepMs: Long = 2L): VectorGlowViewModel {
        return VectorGlowViewModel(
            application = Application(),
            repository = repository,
            controller = controller,
            orientationFlowProvider = { orientationFlow },
            sensorAvailableFlow = sensorAvailableFlow,
            bondedDeviceProvider = { emptyList() },
            hasBleConnectPermissionProvider = { false },
            networkBinder = DirectWifiNetworkBinder(),
            registerReceiverOnInit = false,
            calibrationStepMs = calibrationStepMs,
        )
    }

    @Test
    fun idleToConfirmToTwoSecondCaptureSavesVectorToProfileRepository() = runBlocking {
        val vm = createViewModel(calibrationStepMs = 2L)
        withTimeout(2_000L) {
            vm.uiState.first { it.hasLoadedPersistedSettings }
        }
        vm.onPageChanged(VectorGlowViewModel.PAGE_CALIBRATION)
        vm.selectCalibrationZone(RoomZone.LEFT)

        assertEquals(CalibrationStage.IDLE, vm.uiState.value.calibrationStage)

        // Idle -> Confirm
        vm.requestCalibrationConfirmation()
        assertEquals(CalibrationStage.CONFIRMING, vm.uiState.value.calibrationStage)
        assertFalse(vm.uiState.value.isCalibrating)

        // Confirm -> 2s Capturing -> Complete
        val targetVec = Vec3(0f, 1f, 0f)
        vm.handleLiveVector(targetVec, nowMs = System.currentTimeMillis())
        vm.confirmAndStartCalibration()

        // Wait for capture completion and return to IDLE picker
        withTimeout(2_000L) {
            vm.uiState.first {
                it.calibrationStage == CalibrationStage.IDLE &&
                    !it.isCalibrating &&
                    it.calibrationFeedbackMessage == "Left Calibrated"
            }
        }

        val state = vm.uiState.value
        assertEquals(1f, state.calibrationProgress, 0.001f)
        assertEquals(0f, state.calibrationRemainingSeconds, 0.001f)
        assertEquals("Left Calibrated", state.calibrationFeedbackMessage)

        val savedInState = state.activeProfile.zoneVectors[RoomZone.LEFT]
        assertTrue("Expected non-zero calibrated vector in UI state", savedInState != null && savedInState != Vec3.ZERO)

        val persisted = withTimeout(2_000L) {
            repository.settingsFlow.first {
                it.profiles[AnchorId.COUCH]?.zoneVectors?.get(RoomZone.LEFT) != null
            }
        }
        val savedInRepo = persisted.profiles[AnchorId.COUCH]?.zoneVectors?.get(RoomZone.LEFT)
        assertEquals(savedInState, savedInRepo)
    }

    @Test
    fun cancelOnConfirmPreservesExistingCalibration() = runBlocking {
        val existingVector = Vec3(0.6f, 0.8f, 0f).normalized()
        repository.saveCalibratedZoneVector(RoomZone.LEFT, existingVector)

        val vm = createViewModel(calibrationStepMs = 2L)
        withTimeout(2_000L) {
            vm.uiState.first {
                it.hasLoadedPersistedSettings &&
                    it.activeProfile.zoneVectors[RoomZone.LEFT] == existingVector
            }
        }

        vm.selectCalibrationZone(RoomZone.LEFT)
        vm.requestCalibrationConfirmation()
        assertEquals(CalibrationStage.CONFIRMING, vm.uiState.value.calibrationStage)

        vm.cancelCalibration()

        val state = vm.uiState.value
        assertEquals(CalibrationStage.IDLE, state.calibrationStage)
        assertFalse(state.isCalibrating)
        assertNull(state.calibrationFeedbackMessage)
        assertEquals(existingVector, state.activeProfile.zoneVectors[RoomZone.LEFT])

        val persisted = repository.settingsFlow.first()
        assertEquals(existingVector, persisted.profiles[AnchorId.COUCH]?.zoneVectors?.get(RoomZone.LEFT))
    }

    @Test
    fun cancelMidCountdownPreservesExistingCalibration() = runBlocking {
        val existingVector = Vec3(-0.6f, 0.8f, 0f).normalized()
        repository.saveCalibratedZoneVector(RoomZone.LEFT, existingVector)

        val vm = createViewModel(calibrationStepMs = 20L)
        withTimeout(2_000L) {
            vm.uiState.first {
                it.hasLoadedPersistedSettings &&
                    it.activeProfile.zoneVectors[RoomZone.LEFT] == existingVector
            }
        }

        vm.selectCalibrationZone(RoomZone.LEFT)
        vm.requestCalibrationConfirmation()
        vm.handleLiveVector(Vec3(0f, 0f, 1f), nowMs = System.currentTimeMillis())
        vm.confirmAndStartCalibration()

        // Wait until at least one capture step has progressed
        withTimeout(2_000L) {
            vm.uiState.first {
                it.calibrationStage == CalibrationStage.CAPTURING &&
                    it.isCalibrating &&
                    it.calibrationProgress > 0f
            }
        }

        vm.cancelCalibration()

        val state = vm.uiState.value
        assertEquals(CalibrationStage.IDLE, state.calibrationStage)
        assertFalse(state.isCalibrating)
        assertEquals(0f, state.calibrationProgress, 0.001f)
        assertEquals(2.0f, state.calibrationRemainingSeconds, 0.001f)
        assertEquals(existingVector, state.activeProfile.zoneVectors[RoomZone.LEFT])

        val persisted = repository.settingsFlow.first()
        assertEquals(existingVector, persisted.profiles[AnchorId.COUCH]?.zoneVectors?.get(RoomZone.LEFT))
    }

    @Test
    fun tappingEmptyZoneShowsNoLightsInZoneHintWithoutChangingSelection() = runBlocking {
        val vm = createViewModel()
        withTimeout(2_000L) {
            vm.uiState.first { it.hasLoadedPersistedSettings }
        }
        // Map all targets to LEFT so RIGHT has 0 bulbs
        val profile = vm.uiState.value.activeProfile
        val allLeftCoords = profile.targets.associate { it.id to BulbCoordinate(0.15f, 0.5f) }
        vm.saveMappedLayout(allLeftCoords)

        vm.selectCalibrationZone(RoomZone.LEFT)
        assertEquals(RoomZone.LEFT, vm.uiState.value.selectedCalibrationZone)

        vm.selectCalibrationZone(RoomZone.RIGHT)
        assertEquals(RoomZone.LEFT, vm.uiState.value.selectedCalibrationZone)
        assertEquals("No lights in zone", vm.uiState.value.calibrationFeedbackMessage)
    }

    private class FakeLightController : LightController {
        override val states = MutableStateFlow<Map<String, LightState>>(emptyMap())
        override val connectionStates = MutableStateFlow<Map<String, ConnectionStatus>>(emptyMap())
        val pulsedTargetIds = mutableListOf<String>()

        override suspend fun setState(targetId: String, state: LightState) {}
        override suspend fun setPower(targetId: String, on: Boolean) {}
        override suspend fun setBrightness(targetId: String, brightness: Float) {}
        override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) {}
        override suspend fun setColorTemp(targetId: String, mirek: Int) {}
        override suspend fun applyScene(scene: MoodScene) {}
        override suspend fun pulseIdentify(targetId: String) {
            pulsedTargetIds.add(targetId)
        }
        override suspend fun disconnectAll() {}
    }

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val preferences = MutableStateFlow(emptyPreferences())

        override val data: Flow<Preferences> = preferences

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                transform(preferences.value).also { preferences.value = it }
            }
    }
}
