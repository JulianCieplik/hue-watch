package com.vectorglow.ui

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.WifiNetworkBinder
import com.vectorglow.data.remote.WifiNetworkHandle
import com.vectorglow.data.storage.MigrationFlagStore
import com.vectorglow.data.storage.ProfileRepository
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.hardware.FakeLightController
import com.vectorglow.hardware.LightController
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ColdStartBleAndCalibrationPersistenceTest {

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

    private class FailingConnectLightController(
        initialIds: List<String>,
        private val emitConnectingThenFail: Boolean = false,
    ) : LightController {
        private val _states = MutableStateFlow(
            initialIds.associateWith { LightState(isOn = false, brightness = 0f) },
        )
        override val states: StateFlow<Map<String, LightState>> = _states.asStateFlow()

        private val _connectionStates = MutableStateFlow(
            initialIds.associateWith { ConnectionStatus.DISCONNECTED },
        )
        override val connectionStates: StateFlow<Map<String, ConnectionStatus>> =
            _connectionStates.asStateFlow()

        val connectRequests = mutableListOf<List<String>>()

        override fun connectTargets(targetIds: List<String>) {
            val normalized = targetIds.map { it.trim().uppercase() }
            connectRequests += normalized
            if (emitConnectingThenFail) {
                _connectionStates.value = normalized.associateWith { ConnectionStatus.CONNECTING }
                _connectionStates.value = normalized.associateWith { ConnectionStatus.DISCONNECTED }
            }
        }

        override suspend fun setState(targetId: String, state: LightState) = Unit
        override suspend fun setPower(targetId: String, on: Boolean) = Unit
        override suspend fun setBrightness(targetId: String, brightness: Float) = Unit
        override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) = Unit
        override suspend fun setColorTemp(targetId: String, mirek: Int) = Unit
        override suspend fun applyScene(scene: MoodScene) = Unit
        override suspend fun pulseIdentify(targetId: String) = Unit
        override suspend fun disconnectAll() = Unit
    }

    private fun createViewModel(
        repository: ProfileRepository,
        controller: LightController,
        bondedDevices: () -> List<Pair<String, String>>,
        hasBlePermission: () -> Boolean,
        orientationFlow: MutableSharedFlow<VectorMath.OrientationSample> = MutableSharedFlow(extraBufferCapacity = 16),
        sensorAvailable: MutableStateFlow<Boolean> = MutableStateFlow(true),
        startupAutoConnectGraceMs: Long = 100L,
        bleScanStarter: (
            onDiscovered: (name: String, macAddress: String, bonded: Boolean, rssi: Int) -> Unit,
        ) -> (() -> Unit)? = { null },
    ): VectorGlowViewModel = VectorGlowViewModel(
        application = Application(),
        repository = repository,
        controller = controller,
        orientationFlowProvider = { orientationFlow },
        sensorAvailableFlow = sensorAvailable,
        bondedDeviceProvider = bondedDevices,
        hasBleConnectPermissionProvider = hasBlePermission,
        networkBinder = NoopWifiNetworkBinder,
        registerReceiverOnInit = false,
        calibrationStepMs = 1L,
        startupAutoConnectGraceMs = startupAutoConnectGraceMs,
        bleScanStarter = bleScanStarter,
    )

    @Test
    fun `cold start with bonded bulbs lands on PAGE_PALETTE and auto-connects BLE with zero clicks`() = runTest(testDispatcher) {
        val bondedMacs = listOf(
            "11:22:33:44:55:01" to "Hue color lamp 1",
            "11:22:33:44:55:02" to "Hue color lamp 2",
            "11:22:33:44:55:03" to "Hue color lamp 3",
        )
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = FakeLightController(emptyList())

        val vm = createViewModel(
            repository = repository,
            controller = controller,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
        )

        // Startup pager routing lands directly on PAGE_PALETTE (Mood view) when bonded bulbs exist
        assertEquals(VectorGlowViewModel.PAGE_PALETTE, vm.determineStartupPage())
        assertTrue(vm.hasBondedBulbs())
        advanceUntilIdle()
        assertFalse(vm.uiState.value.startupRedirectToScan)

        // Zero-click background BLE connection triggered automatically on startup
        assertEquals(
            listOf(listOf("11:22:33:44:55:01", "11:22:33:44:55:02", "11:22:33:44:55:03")),
            controller.connectedTargetRequests,
        )
        assertEquals(
            ConnectionStatus.CONNECTED,
            vm.uiState.value.connectionStates["11:22:33:44:55:01"],
        )

        // Unbonded DefaultProfiles placeholder MACs are replaced by the 3 real bonded Hue bulbs
        val targetIds = vm.uiState.value.activeProfile.targets.map { it.id }
        assertEquals(
            listOf("11:22:33:44:55:01", "11:22:33:44:55:02", "11:22:33:44:55:03"),
            targetIds,
        )
        assertTrue(targetIds.none { it in DefaultProfiles.defaultLightIdSet })
    }

    @Test
    fun `cold start with no bonded bulbs lands on PAGE_BLE_SCAN and auto-connects upon permission grant`() = runTest(testDispatcher) {
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = FakeLightController(emptyList())
        var permissionGranted = false
        var bondedList = emptyList<Pair<String, String>>()

        val vm = createViewModel(
            repository = repository,
            controller = controller,
            bondedDevices = { bondedList },
            hasBlePermission = { permissionGranted },
        )

        assertEquals(VectorGlowViewModel.PAGE_BLE_SCAN, vm.determineStartupPage())
        assertFalse(vm.hasBondedBulbs())
        assertTrue(controller.connectedTargetRequests.isEmpty())

        // User grants runtime BLE permissions and bonded bulbs are immediately discovered & connected
        permissionGranted = true
        bondedList = listOf(
            "AA:BB:CC:00:00:01" to "Hue Lamp L",
            "AA:BB:CC:00:00:02" to "Hue Lamp C",
            "AA:BB:CC:00:00:03" to "Hue Lamp R",
        )
        vm.onBlePermissionsGranted()

        assertEquals(VectorGlowViewModel.PAGE_PALETTE, vm.determineStartupPage())
        assertEquals(
            listOf(listOf("AA:BB:CC:00:00:01", "AA:BB:CC:00:00:02", "AA:BB:CC:00:00:03")),
            controller.connectedTargetRequests,
        )
    }

    @Test
    fun `pager layout constants keep 6 tiles ending with Calibrate and Scan`() {
        assertEquals(0, VectorGlowViewModel.PAGE_AIMING)
        assertEquals(1, VectorGlowViewModel.PAGE_PALETTE)
        assertEquals(2, VectorGlowViewModel.PAGE_MOOD_BROWSER)
        assertEquals(3, VectorGlowViewModel.PAGE_BULB_MAPPER)
        assertEquals(4, VectorGlowViewModel.PAGE_CALIBRATION)
        assertEquals(5, VectorGlowViewModel.PAGE_BLE_SCAN)
        assertEquals(6, VectorGlowViewModel.PAGE_COUNT)
    }

    @Test
    fun `cold start with zero bonded bulbs auto-starts BLE scan upon permission grant`() = runTest(testDispatcher) {
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = FakeLightController(emptyList())
        var permissionGranted = false
        var scanStartCalls = 0

        val vm = createViewModel(
            repository = repository,
            controller = controller,
            bondedDevices = { emptyList() },
            hasBlePermission = { permissionGranted },
            bleScanStarter = { onDiscovered ->
                scanStartCalls += 1
                onDiscovered("Hue color lamp 1", "11:22:33:44:55:01", false, -64)
                ({})
            },
        )

        assertEquals(VectorGlowViewModel.PAGE_BLE_SCAN, vm.determineStartupPage())
        assertEquals(0, scanStartCalls)

        permissionGranted = true
        vm.onBlePermissionsGranted()

        assertEquals(VectorGlowViewModel.PAGE_BLE_SCAN, vm.determineStartupPage())
        assertEquals(1, scanStartCalls)
        assertTrue(vm.uiState.value.isScanningBle)
        assertEquals(1, vm.uiState.value.discoveredDevices.size)
        assertEquals(-64, vm.uiState.value.discoveredDevices.single().rssi)
    }

    @Test
    fun `cold start with bonded bulbs routes to PAGE_BLE_SCAN when startup auto-connect fails with 0 live connections`() = runTest(testDispatcher) {
        val bondedMacs = listOf(
            "11:22:33:44:55:01" to "Hue color lamp 1",
            "11:22:33:44:55:02" to "Hue color lamp 2",
        )
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val failingController = FailingConnectLightController(
            initialIds = bondedMacs.map { it.first },
            emitConnectingThenFail = false,
        )

        val vm = createViewModel(
            repository = repository,
            controller = failingController,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
            startupAutoConnectGraceMs = 50L,
        )

        assertEquals(VectorGlowViewModel.PAGE_PALETTE, vm.determineStartupPage())
        assertEquals(1, failingController.connectRequests.size)

        advanceUntilIdle()

        assertTrue(vm.uiState.value.startupRedirectToScan)
        vm.consumeStartupRedirectToScan()
        assertFalse(vm.uiState.value.startupRedirectToScan)
    }

    @Test
    fun `cold start auto-connect failure does not redirect when user already swiped away from Mood-Palette`() = runTest(testDispatcher) {
        val bondedMacs = listOf(
            "11:22:33:44:55:01" to "Hue color lamp 1",
        )
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val failingController = FailingConnectLightController(
            initialIds = bondedMacs.map { it.first },
            emitConnectingThenFail = false,
        )

        val vm = createViewModel(
            repository = repository,
            controller = failingController,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
            startupAutoConnectGraceMs = 200L,
        )

        assertEquals(VectorGlowViewModel.PAGE_PALETTE, vm.determineStartupPage())
        // User manually swipes to Aim before startup connect grace timeout expires
        vm.onPageChanged(VectorGlowViewModel.PAGE_AIMING)

        advanceUntilIdle()

        assertFalse(vm.uiState.value.startupRedirectToScan)
    }

    @Test
    fun `BleScanUiMath builds friendly 1-based labels without MAC addresses, live statuses, RSSI, and zone badges`() = runTest(testDispatcher) {
        val bondedMacs = listOf(
            "11:22:33:44:55:01" to "Hue color lamp 1",
            "11:22:33:44:55:02" to "Hue color lamp 2",
        )
        val dataStore = InMemoryPreferencesDataStore()
        val repository = ProfileRepository(dataStore, InMemoryMigrationFlagStore())
        val controller = FailingConnectLightController(initialIds = bondedMacs.map { it.first })

        val vm = createViewModel(
            repository = repository,
            controller = controller,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
            bleScanStarter = { onDiscovered ->
                onDiscovered("Hue color lamp 1", "11:22:33:44:55:01", true, -58)
                onDiscovered("Hue color lamp 3", "11:22:33:44:55:03", false, -74)
                ({})
            },
        )
        vm.startBleScan()

        val rows = BleScanUiMath.buildBulbItems(vm.uiState.value)
        assertEquals(3, rows.size)
        assertEquals("Light 1", rows[0].friendlyLabel)
        assertEquals("Bonded", rows[0].statusLabel)
        assertEquals("-58 dBm", rows[0].rssiLabel)
        assertEquals("L", rows[0].zoneBadge)
        assertEquals(BulbRowAction.CONNECT, rows[0].primaryAction)

        assertEquals("Light 2", rows[1].friendlyLabel)
        assertEquals("Bonded", rows[1].statusLabel)
        assertEquals("C", rows[1].zoneBadge)

        assertEquals("Light 3", rows[2].friendlyLabel)
        assertEquals("Available", rows[2].statusLabel)
        assertEquals("-74 dBm", rows[2].rssiLabel)
        assertEquals(BulbRowAction.BOND, rows[2].primaryAction)

        for (row in rows) {
            assertFalse(row.friendlyLabel.contains(":"))
            assertFalse(row.statusLabel.contains(":"))
        }

        assertEquals(
            "Scanning...",
            BleScanUiMath.formatSummaryStatus(isScanning = true, connectedCount = 0, hasBlePermissions = true),
        )
        assertEquals(
            "Connected: 2",
            BleScanUiMath.formatSummaryStatus(isScanning = false, connectedCount = 2, hasBlePermissions = true),
        )
        assertEquals(
            "No lights connected",
            BleScanUiMath.formatSummaryStatus(isScanning = false, connectedCount = 0, hasBlePermissions = true),
        )
    }

    @Test
    fun `calibration round-trip persists pointing vectors and mapped coordinates across restarts and BLE reconnect`() = runTest(testDispatcher) {
        val bondedMacs = listOf(
            "11:22:33:44:55:01" to "Hue Bulb 1",
            "11:22:33:44:55:02" to "Hue Bulb 2",
            "11:22:33:44:55:03" to "Hue Bulb 3",
        )
        val dataStore = InMemoryPreferencesDataStore()
        val flags = InMemoryMigrationFlagStore()
        val repo1 = ProfileRepository(dataStore, flags)
        val controller1 = FakeLightController(emptyList())

        val vm1 = createViewModel(
            repository = repo1,
            controller = controller1,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
        )
        assertTrue(vm1.uiState.value.hasLoadedPersistedSettings)

        // Custom physical room pointing vectors in world ENU space
        val calVecLeft = Vec3(-0.92f, 0.35f, 0.17f).normalized()
        val calVecCenter = Vec3(0.08f, 0.42f, 0.90f).normalized()
        val calVecRight = Vec3(0.88f, -0.32f, 0.35f).normalized()

        suspend fun calibrateZone(expectedSelected: RoomZone, vec: Vec3) {
            assertEquals(expectedSelected, vm1.uiState.value.selectedCalibrationZone)
            vm1.handleLiveVector(vec, nowMs = 1_000L)
            vm1.startTwoSecondCalibration()
            advanceUntilIdle()
            assertFalse("Calibration did not finish for $expectedSelected", vm1.uiState.value.isCalibrating)
        }

        // Auto-starts on LEFT, then auto-advances to CENTER, then RIGHT
        calibrateZone(RoomZone.LEFT, calVecLeft)
        calibrateZone(RoomZone.CENTER, calVecCenter)
        calibrateZone(RoomZone.RIGHT, calVecRight)

        // Also save custom mapped room coordinates and verify subsequent restart/reconnect preserves them
        val customCoords = mapOf(
            "11:22:33:44:55:01" to BulbCoordinate(0.16f, 0.46f),
            "11:22:33:44:55:02" to BulbCoordinate(0.51f, 0.81f),
            "11:22:33:44:55:03" to BulbCoordinate(0.84f, 0.46f),
        )
        vm1.saveMappedLayout(customCoords)

        // Simulate full app restart: construct brand-new ProfileRepository & ViewModel over same persisted DataStore
        val repo2 = ProfileRepository(dataStore, flags)
        val controller2 = FakeLightController(emptyList())
        val vm2 = createViewModel(
            repository = repo2,
            controller = controller2,
            bondedDevices = { bondedMacs },
            hasBlePermission = { true },
        )

        // Trigger another BLE reconnect/refresh after restart and verify zero overwrites
        vm2.refreshBondedDevices()
        val persistedProfile = repo2.settingsFlow.first().profiles.getValue(AnchorId.COUCH)
        assertEquals(
            listOf("11:22:33:44:55:01", "11:22:33:44:55:02", "11:22:33:44:55:03"),
            persistedProfile.targets.map { it.id },
        )

        assertVecClose(calVecLeft, persistedProfile.zoneVectors.getValue(RoomZone.LEFT))
        assertVecClose(calVecCenter, persistedProfile.zoneVectors.getValue(RoomZone.CENTER))
        assertVecClose(calVecRight, persistedProfile.zoneVectors.getValue(RoomZone.RIGHT))

        val restoredById = vm2.uiState.value.activeProfile.targets.associateBy { it.id }
        assertEquals(0.16f, restoredById.getValue("11:22:33:44:55:01").coordinate!!.uX, 1e-4f)
        assertEquals(0.46f, restoredById.getValue("11:22:33:44:55:01").coordinate!!.wY, 1e-4f)
        assertEquals(0.51f, restoredById.getValue("11:22:33:44:55:02").coordinate!!.uX, 1e-4f)
        assertEquals(0.81f, restoredById.getValue("11:22:33:44:55:02").coordinate!!.wY, 1e-4f)
        assertEquals(0.84f, restoredById.getValue("11:22:33:44:55:03").coordinate!!.uX, 1e-4f)
        assertEquals(0.46f, restoredById.getValue("11:22:33:44:55:03").coordinate!!.wY, 1e-4f)

        // Verify AimingScreen / GestureStateMachine locks onto the persisted calibrated zone vectors on cold start
        vm2.onPageChanged(VectorGlowViewModel.PAGE_AIMING)
        vm2.handleLiveVector(calVecCenter, nowMs = 5_000L)
        assertEquals(RoomZone.CENTER, vm2.uiState.value.gesture.lockedZone)
        assertEquals("Center", vm2.uiState.value.aimedZone?.displayLabel)

        vm2.handleLiveVector(calVecRight, nowMs = 5_200L)
        assertEquals(RoomZone.RIGHT, vm2.uiState.value.gesture.lockedZone)
        assertEquals("Right", vm2.uiState.value.aimedZone?.displayLabel)
    }

    private fun assertVecClose(expected: Vec3, actual: Vec3) {
        assertEquals(expected.x, actual.x, 1e-4f)
        assertEquals(expected.y, actual.y, 1e-4f)
        assertEquals(expected.z, actual.z, 1e-4f)
    }
}
