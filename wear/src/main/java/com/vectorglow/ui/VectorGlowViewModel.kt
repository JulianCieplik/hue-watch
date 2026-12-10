package com.vectorglow.ui

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vectorglow.BuildConfig
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.AnimationMode
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.AndroidWifiNetworkBinder
import com.vectorglow.data.remote.LanMoodClient
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodGenerator
import com.vectorglow.data.remote.MoodGeneratorRepository
import com.vectorglow.data.remote.MoodSearchMatch
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.ProfileRepository
import com.vectorglow.data.storage.SceneSyncReconciler
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.animation.SpatialAnimationEngine
import com.vectorglow.domain.gesture.GestureConfig
import com.vectorglow.domain.gesture.GestureMode
import com.vectorglow.domain.gesture.GestureSnapshot
import com.vectorglow.domain.gesture.GestureStateMachine
import com.vectorglow.domain.gesture.HapticCue
import com.vectorglow.domain.math.SpatialFieldProjector
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.hardware.BleLightController
import com.vectorglow.hardware.BondRequestResult
import com.vectorglow.hardware.LightController
import com.vectorglow.hardware.SimulatedLightController
import com.vectorglow.sensor.OrientationTracker
import kotlin.math.floor
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class PaletteRotationStep(
    val nextOffset: Float,
    val nextStopIndex: Int,
    val triggerDetent: Boolean,
)

internal object PaletteRotaryPolicy {
    fun rotaryDeltaOrNull(
        isPageActive: Boolean,
        verticalScrollPixels: Float,
        horizontalScrollPixels: Float,
    ): Float? {
        if (!isPageActive) return null
        val pixels = if (verticalScrollPixels != 0f) {
            verticalScrollPixels
        } else {
            horizontalScrollPixels
        }
        return pixels / 900f
    }

    fun computeNextRotation(
        activePage: Int,
        currentOffset: Float,
        deltaFraction: Float,
        stopCount: Int,
        lastStopIndex: Int,
    ): PaletteRotationStep? {
        if (activePage != VectorGlowViewModel.PAGE_PALETTE) return null
        val nextOffset = VectorMath.wrapUnit(currentOffset + deltaFraction)
        val safeStopCount = stopCount.coerceAtLeast(1)
        val stopIndex = floor(nextOffset * safeStopCount).toInt().coerceIn(0, safeStopCount - 1)
        return PaletteRotationStep(
            nextOffset = nextOffset,
            nextStopIndex = stopIndex,
            triggerDetent = stopIndex != lastStopIndex,
        )
    }
}

enum class PalettePinMode {
    SINGLE_LIGHT_LOCK,
    HARMONY_ROTATION,
}

data class DiscoveredHueDevice(
    val name: String,
    val macAddress: String,
    val bonded: Boolean,
    val bonding: Boolean = false,
) {
    val address: String get() = macAddress
}

data class VectorGlowUiState(
    val settings: PersistedSettings = PersistedSettings(),
    val activePage: Int = 0,
    val keepScreenOn: Boolean = true,
    val useBleHardware: Boolean = false,
    val sensorAvailable: Boolean = true,
    val sensorActive: Boolean = false,
    val liveVector: Vec3 = Vec3(0f, 1f, 0f),
    val reticleCoordinate: BulbCoordinate = BulbCoordinate(0.5f, 0.5f),
    val projectedPoints: List<ProjectedLightPoint> = emptyList(),
    val gesture: GestureSnapshot = GestureSnapshot(
        mode = GestureMode.AIMING,
        lockedTargetId = null,
        bestCandidateId = null,
        bestScore = 0f,
        scoresById = emptyMap(),
        targetBrightness = null,
        bedNightSafeActivated = false,
        inactivityRemainingMs = 10_000L,
        hapticCues = emptyList(),
    ),
    val lightStates: Map<String, LightState> = emptyMap(),
    val intendedLightStates: Map<String, LightState> = emptyMap(),
    val isBlackoutDipActive: Boolean = false,
    val connectionStates: Map<String, ConnectionStatus> = emptyMap(),
    // Palette state
    val activePalette: CyclicPalette = CyclicPalette.DEFAULT_WHEEL,
    val paletteOffset: Float = 0f,
    val palettePinMode: PalettePinMode = PalettePinMode.HARMONY_ROTATION,
    val selectedPaletteTargetId: String = DefaultProfiles.defaultLightIds.first(),
    // Voice-to-Mood generation & Mood Browser state
    val moodGenerationPhase: MoodGenerationPhase = MoodGenerationPhase.IDLE,
    val moodGenerationMessage: String? = null,
    val activeMoodId: String? = null,
    val moodBrowserSearchState: MoodBrowserSearchState = MoodBrowserSearchState.Idle,
    val isSyncingMoods: Boolean = false,
    val browserServerOfflineBanner: String? = null,
    val activeBrightnessRamp: BrightnessRampUiState? = null,
    // Animation state
    val animationMode: AnimationMode = AnimationMode.LEFT_TO_RIGHT,
    val isAnimating: Boolean = false,
    val animationPhase: Float = 0f,
    val cyclesPerSecond: Float = 0.20f,
    val autoStopMinutes: Int = 30,
    val remainingAnimationSeconds: Int = 30 * 60,
    // Calibration state
    val selectedCalibrationTargetId: String = DefaultProfiles.defaultLightIds.first(),
    val isCalibrating: Boolean = false,
    val calibrationProgress: Float = 0f,
    val calibrationSampleCount: Int = 0,
    val discoveredDevices: List<DiscoveredHueDevice> = emptyList(),
    val isScanningBle: Boolean = false,
    val statusMessage: String? = null,
) {
    val activeProfile: AnchorProfile
        get() = settings.profiles[AnchorId.COUCH]
            ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
}

class VectorGlowViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = ProfileRepository(application)
    private val moodGenerator: MoodGenerator = MoodGeneratorRepository()
    private val orientationTracker = OrientationTracker(application)
    private val haptics = HapticController(application)
    private val gestureMachine = GestureStateMachine(GestureConfig(idleTimeoutMs = 20_000L))
    private val lanMoodClient = LanMoodClient(
        networkBinder = AndroidWifiNetworkBinder(application),
        baseUrlProvider = {
            _uiState.value.settings.backendBaseUrlOverride?.takeIf { it.isNotBlank() }
                ?: BuildConfig.BACKEND_BASE_URL
        },
        apiKeyProvider = { BuildConfig.BACKEND_API_KEY },
    )

    private var controller: LightController = SimulatedLightController()
    private var controllerStatesJob: Job? = null
    private var controllerConnectionsJob: Job? = null
    private var sensorJob: Job? = null
    private var idleWatchdogJob: Job? = null
    private var animationJob: Job? = null
    private var calibrationJob: Job? = null
    private var blackoutPulseJob: Job? = null
    private var stopScanHandle: (() -> Unit)? = null

    private val intendedStates = mutableMapOf<String, LightState>()
    private var activePulseTargetId: String? = null
    @Volatile
    private var isInBlackoutWindow: Boolean = false

    private val calibrationSamples = mutableListOf<Vec3>()
    private var lastIdleExitCallback: (() -> Unit)? = null
    private var lastPaletteStopIndex: Int = 0
    private var pendingBondMac: String? = null
    private var hasSyncedSavedMoodOnStartup: Boolean = false

    private val moodCoordinator = MoodBrowserCoordinator(
        scope = viewModelScope,
        store = repository,
        backendClient = lanMoodClient,
        moodGenerator = moodGenerator,
        profileProvider = { _uiState.value.activeProfile },
        controllerProvider = { controller },
        onBeforeAnimationStart = {
            if (_uiState.value.isAnimating) {
                stopAnimation()
            }
        },
        onTouchGesture = { ts -> gestureMachine.touch(ts) },
        onApplyMappedScene = { mapped, palette, sceneId, statusLabel, isFromGeneration ->
            val now = System.currentTimeMillis()
            mapped.targetStatesById.forEach { (targetId, lightState) ->
                recordIntendedState(targetId, lightState)
            }
            lastPaletteStopIndex = 0
            haptics.dimEntered()

            _uiState.update { state ->
                val profile = state.activeProfile
                val assignedById = mapped.scene.assignments.associateBy { it.hueLightId }
                val updatedTargets = profile.targets.map { target ->
                    val pin = mapped.pinnedOffsetsByTargetId[target.id]
                    val zoneTag = assignedById[target.id]?.areaTag
                    target.copy(
                        pinnedPaletteOffset = pin ?: target.pinnedPaletteOffset,
                        areaTag = zoneTag ?: target.areaTag,
                        name = zoneTag?.replaceFirstChar { it.uppercase() } ?: target.name,
                    )
                }
                val updatedProfiles = state.settings.profiles + (AnchorId.COUCH to profile.copy(targets = updatedTargets))
                val updatedScenes = if (isFromGeneration) {
                    SceneSyncReconciler.upsertLocalPendingScene(state.settings.savedScenes, mapped.scene)
                } else {
                    state.settings.savedScenes
                }
                val next = state.copy(
                    settings = state.settings.copy(
                        activeAnchor = AnchorId.COUCH,
                        profiles = updatedProfiles,
                        savedScenes = updatedScenes,
                    ),
                    activePalette = palette,
                    paletteOffset = 0f,
                    palettePinMode = PalettePinMode.HARMONY_ROTATION,
                    activeMoodId = sceneId,
                    statusMessage = statusLabel,
                )
                next.copy(keepScreenOn = computeKeepScreenOn(next, now))
            }
            recomputeFieldProjection()
        },
        onErrorHaptic = { haptics.bezelDetent() },
    )

    private val brightnessRampController = BrightnessRampController(
        scope = viewModelScope,
        controllerProvider = { controller },
        targetsProvider = { _uiState.value.activeProfile.targets },
        currentStatesProvider = { effectiveLightStates() },
        fallbackColorProvider = { targetId ->
            val state = _uiState.value
            val target = state.activeProfile.targets.find { it.id == targetId }
            val zone = target?.areaTag ?: "center"
            val rgb = state.activePalette.sampleRingColorAtScreenAngle(
                screenAngleDeg = CyclicPalette.fixedScreenAngleDegForZone(zone),
                centerOffset = CyclicPalette.PIN_OFFSET_CENTER,
                ringRotation = state.paletteOffset,
            )
            val xy = ColorSpace.rgbToCieXy(rgb)
            LightState(
                isOn = true,
                brightness = 0.60f,
                cieX = xy.x,
                cieY = xy.y,
            )
        },
        activeMoodIdProvider = { _uiState.value.activeMoodId },
        onApplyNonActiveScene = { scene ->
            moodCoordinator.applySavedMood(scene, fireUseTelemetry = true)
            _uiState.value.activeProfile.targets.associate { target ->
                val st = intendedStates[target.id] ?: _uiState.value.lightStates[target.id]
                    ?: LightState(isOn = true, brightness = 0.60f)
                target.id to st
            }
        },
        onUpdateIntendedStates = { nextStates ->
            intendedStates.putAll(nextStates)
            _uiState.update { it.copy(intendedLightStates = intendedStates.toMap()) }
        },
        onTouchGesture = { ts -> gestureMachine.touch(ts) },
    )

    val activeBrightnessRamp: StateFlow<BrightnessRampUiState?> = brightnessRampController.activeRamp

    private val bondStateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device: BluetoothDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            val mac = device.address ?: return
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val prevBondState = intent.getIntExtra(
                BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                BluetoothDevice.ERROR,
            )
            val deviceName = runCatching {
                if (BleLightController.hasConnectPermission(context)) device.name else null
            }.getOrNull() ?: "Hue Bulb"
            handleBondStateChanged(mac, deviceName, bondState, prevBondState)
        }
    }

    private val _uiState = MutableStateFlow(VectorGlowUiState())
    val uiState: StateFlow<VectorGlowUiState> = _uiState.asStateFlow()

    init {
        observeSettings()
        observeMoodCoordinator()
        observeBrightnessRamp()
        bindController(controller)
        recomputeFieldProjection()
        registerBondReceiver()
        refreshBondedDevices()
    }

    private fun observeBrightnessRamp() {
        viewModelScope.launch {
            brightnessRampController.activeRamp.collectLatest { ramp ->
                val now = System.currentTimeMillis()
                _uiState.update { state ->
                    val next = state.copy(activeBrightnessRamp = ramp)
                    next.copy(keepScreenOn = computeKeepScreenOn(next, now))
                }
            }
        }
    }

    private fun observeMoodCoordinator() {
        viewModelScope.launch {
            moodCoordinator.snapshot.collectLatest { coord ->
                val now = System.currentTimeMillis()
                _uiState.update { state ->
                    val statusMsg = when (coord.generationPhase) {
                        MoodGenerationPhase.PAINTING,
                        MoodGenerationPhase.MIXING,
                        MoodGenerationPhase.ERROR,
                        MoodGenerationPhase.APPLIED,
                        -> coord.generationMessage ?: state.statusMessage
                        MoodGenerationPhase.IDLE -> state.statusMessage
                    }
                    val next = state.copy(
                        moodGenerationPhase = coord.generationPhase,
                        moodGenerationMessage = coord.generationMessage,
                        activeMoodId = coord.activeMoodId,
                        moodBrowserSearchState = coord.searchState,
                        isSyncingMoods = coord.isSyncing,
                        browserServerOfflineBanner = coord.serverOfflineBanner,
                        statusMessage = statusMsg,
                    )
                    next.copy(keepScreenOn = computeKeepScreenOn(next, now))
                }
            }
        }
    }

    private fun registerBondReceiver() {
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        ContextCompat.registerReceiver(
            getApplication(),
            bondStateReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun setIdleExitHandler(onIdleExit: () -> Unit) {
        lastIdleExitCallback = onIdleExit
    }

    private fun observeSettings() {
        viewModelScope.launch {
            repository.settingsFlow.collectLatest { settings ->
                var restoredIdToSync: String? = null
                var resetCoordinatorToEmpty = false
                var clearDeletedActiveId = false
                _uiState.update { state ->
                    restoredIdToSync = null
                    resetCoordinatorToEmpty = false
                    clearDeletedActiveId = false

                    val couchSettings = settings.copy(activeAnchor = AnchorId.COUCH)
                    val profile = couchSettings.profiles[AnchorId.COUCH]
                        ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
                    val firstId = profile.targets.firstOrNull()?.id ?: state.selectedPaletteTargetId
                    val validPaletteTarget = if (profile.targets.any { it.id == state.selectedPaletteTargetId }) {
                        state.selectedPaletteTargetId
                    } else {
                        firstId
                    }
                    val validCalTarget = if (profile.targets.any { it.id == state.selectedCalibrationTargetId }) {
                        state.selectedCalibrationTargetId
                    } else {
                        firstId
                    }
                    val latestSavedScene = couchSettings.savedScenes.firstOrNull()
                    val shouldResetEmptyState = couchSettings.savedScenes.isEmpty() &&
                        state.activePalette.id != CyclicPalette.DEFAULT_WHEEL.id &&
                        state.moodGenerationPhase != MoodGenerationPhase.PAINTING &&
                        state.moodGenerationPhase != MoodGenerationPhase.MIXING &&
                        state.moodGenerationPhase != MoodGenerationPhase.APPLIED
                    val shouldRestoreSavedMood = !hasSyncedSavedMoodOnStartup &&
                        latestSavedScene != null &&
                        state.activePalette.id == CyclicPalette.DEFAULT_WHEEL.id &&
                        state.moodGenerationPhase == MoodGenerationPhase.IDLE
                    val nextActiveMoodId = when {
                        shouldResetEmptyState -> null
                        shouldRestoreSavedMood -> latestSavedScene.id
                        state.activeMoodId != null && couchSettings.savedScenes.none { it.id == state.activeMoodId } -> null
                        else -> state.activeMoodId
                    }
                    if (shouldRestoreSavedMood) {
                        restoredIdToSync = latestSavedScene.id
                    } else if (shouldResetEmptyState) {
                        resetCoordinatorToEmpty = true
                    } else if (state.activeMoodId != null && nextActiveMoodId == null) {
                        clearDeletedActiveId = true
                    }
                    val nextPalette = when {
                        shouldResetEmptyState -> CyclicPalette.DEFAULT_WHEEL
                        shouldRestoreSavedMood -> CyclicPalette.fromMoodScene(
                            scene = latestSavedScene,
                            id = "restored_${latestSavedScene.title}_${latestSavedScene.paletteHex.joinToString(",")}",
                        )
                        else -> state.activePalette
                    }
                    val nextOffset = when {
                        shouldResetEmptyState || shouldRestoreSavedMood -> 0f
                        else -> state.paletteOffset
                    }
                    state.copy(
                        settings = couchSettings,
                        activePalette = nextPalette,
                        paletteOffset = nextOffset,
                        activeMoodId = nextActiveMoodId,
                        moodGenerationPhase = if (shouldResetEmptyState) MoodGenerationPhase.IDLE else state.moodGenerationPhase,
                        moodGenerationMessage = if (shouldResetEmptyState) null else state.moodGenerationMessage,
                        selectedPaletteTargetId = validPaletteTarget,
                        selectedCalibrationTargetId = validCalTarget,
                    )
                }
                if (restoredIdToSync != null || settings.savedScenes.isEmpty()) {
                    hasSyncedSavedMoodOnStartup = true
                }
                when {
                    restoredIdToSync != null -> moodCoordinator.setRestoredActiveMoodId(restoredIdToSync)
                    resetCoordinatorToEmpty -> moodCoordinator.resetEmptyStartupState()
                    clearDeletedActiveId -> moodCoordinator.setRestoredActiveMoodId(null)
                }
                recomputeFieldProjection()
            }
        }
        viewModelScope.launch {
            orientationTracker.isAvailable.collectLatest { available ->
                _uiState.update { it.copy(sensorAvailable = available) }
            }
        }
    }

    private fun bindController(target: LightController) {
        controllerStatesJob?.cancel()
        controllerConnectionsJob?.cancel()
        controllerStatesJob = viewModelScope.launch {
            target.states.collectLatest { states ->
                for ((id, st) in states) {
                    if (id != activePulseTargetId || id !in intendedStates) {
                        intendedStates[id] = st
                    }
                }
                _uiState.update {
                    it.copy(
                        lightStates = states,
                        intendedLightStates = intendedStates.toMap(),
                    )
                }
            }
        }
        controllerConnectionsJob = viewModelScope.launch {
            target.connectionStates.collectLatest { conn ->
                _uiState.update { it.copy(connectionStates = conn) }
            }
        }
    }

    private fun recordIntendedState(targetId: String, state: LightState) {
        intendedStates[targetId] = state
        _uiState.update { it.copy(intendedLightStates = intendedStates.toMap()) }
    }

    private fun effectiveLightStates(): Map<String, LightState> =
        _uiState.value.lightStates + intendedStates

    fun setTransportMode(useBle: Boolean) {
        if (_uiState.value.useBleHardware == useBle) return
        viewModelScope.launch {
            val previous = controller
            if (previous is BleLightController) {
                previous.closeImmediately()
            } else {
                previous.disconnectAll()
            }
            val ids = _uiState.value.activeProfile.targets.map { it.id }
            controller = if (useBle) {
                BleLightController(getApplication(), initialIds = ids)
            } else {
                SimulatedLightController(initialIds = ids)
            }
            bindController(controller)
            _uiState.update {
                it.copy(
                    useBleHardware = useBle,
                    statusMessage = if (useBle) "BLE GATT active" else "Demo simulator active",
                )
            }
        }
    }

    fun onPageChanged(page: Int) {
        brightnessRampController.cancelIfActive()
        val now = System.currentTimeMillis()
        val prevPage = _uiState.value.activePage
        if (prevPage == PAGE_MOOD_BROWSER && page != PAGE_MOOD_BROWSER) {
            moodCoordinator.onLeftBrowserPage()
        }
        val isAimPage = (page == PAGE_AIMING)
        val snap = if (isAimPage) {
            gestureMachine.wake(now)
            val nextState = _uiState.value.copy(activePage = page)
            gestureMachine.onTick(
                nowMs = now,
                isAnimationActive = shouldSuppressIdleExit(nextState),
                canResumeAiming = true,
            )
        } else {
            gestureMachine.disengageGestureControl(now)
        }
        emitHapticCues(snap.hapticCues)
        _uiState.update { state ->
            val updated = state.copy(
                activePage = page,
                gesture = snap,
                reticleCoordinate = if (isAimPage) state.reticleCoordinate else BulbCoordinate(0.5f, 0.5f),
            )
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, now))
        }
        syncBlackoutPulse(
            lockedTargetId = snap.lockedTargetId,
            activePage = page,
            sensorActive = _uiState.value.sensorActive,
        )
        if (page == PAGE_MOOD_BROWSER) {
            moodCoordinator.syncWithBackend()
        }
    }

    private fun computeKeepScreenOn(state: VectorGlowUiState, nowMs: Long): Boolean {
        val recentWristMotion = (nowMs - gestureMachine.lastActivityMs()) < KEEP_SCREEN_ON_STILLNESS_MS
        return state.activePage == PAGE_CALIBRATION ||
            state.activePage == PAGE_ANIMATION ||
            state.isAnimating ||
            state.isScanningBle ||
            state.isCalibrating ||
            pendingBondMac != null ||
            state.discoveredDevices.any { it.bonding } ||
            state.gesture.lockedTargetId != null ||
            state.gesture.mode == GestureMode.DIMMING ||
            state.moodGenerationPhase == MoodGenerationPhase.PAINTING ||
            state.moodGenerationPhase == MoodGenerationPhase.MIXING ||
            state.moodBrowserSearchState is MoodBrowserSearchState.Searching ||
            state.activeBrightnessRamp != null ||
            recentWristMotion
    }

    private fun shouldSuppressIdleExit(state: VectorGlowUiState = _uiState.value): Boolean =
        state.isAnimating ||
            state.activePage != PAGE_AIMING ||
            state.isScanningBle ||
            state.isCalibrating ||
            pendingBondMac != null ||
            state.discoveredDevices.any { it.bonding } ||
            state.gesture.lockedTargetId != null ||
            state.gesture.mode == GestureMode.DIMMING ||
            state.moodGenerationPhase == MoodGenerationPhase.PAINTING ||
            state.moodGenerationPhase == MoodGenerationPhase.MIXING ||
            state.moodBrowserSearchState is MoodBrowserSearchState.Searching ||
            state.activeBrightnessRamp != null

    fun startForegroundSensors() {
        val now = System.currentTimeMillis()
        gestureMachine.wake(now)
        _uiState.update { it.copy(keepScreenOn = computeKeepScreenOn(it, now)) }
        // Always check DataStore outbox directly so cold-start flush runs even before settingsFlow emits.
        moodCoordinator.launchFlushPending()
        if (sensorJob?.isActive != true) {
            sensorJob = viewModelScope.launch {
                _uiState.update { it.copy(sensorActive = true) }
                orientationTracker.observeOrientations(
                    axisProvider = { _uiState.value.settings.forearmAxis },
                ).collect { sample ->
                    handleLiveVector(
                        vec = sample.forearmVector,
                        nowMs = System.currentTimeMillis(),
                        watchFaceUpZ = sample.watchFaceUpZ,
                    )
                }
            }
        }
        if (idleWatchdogJob?.isActive != true) {
            idleWatchdogJob = viewModelScope.launch {
                while (isActive) {
                    delay(250L)
                    val tickNow = System.currentTimeMillis()
                    val suppressIdle = shouldSuppressIdleExit()
                    val snap = gestureMachine.onTick(
                        nowMs = tickNow,
                        isAnimationActive = suppressIdle,
                        canResumeAiming = (_uiState.value.activePage == 0),
                    )
                    emitHapticCues(snap.hapticCues)
                    _uiState.update { state ->
                        val next = state.copy(gesture = snap)
                        next.copy(keepScreenOn = computeKeepScreenOn(next, tickNow))
                    }
                    syncBlackoutPulse(
                        lockedTargetId = snap.lockedTargetId,
                        activePage = _uiState.value.activePage,
                        sensorActive = _uiState.value.sensorActive,
                    )
                    if (snap.mode == GestureMode.IDLE && !shouldSuppressIdleExit()) {
                        stopForegroundSensorsAndDisconnect()
                        lastIdleExitCallback?.invoke()
                        break
                    }
                }
            }
        }
    }

    fun stopForegroundSensorsAndDisconnect() {
        brightnessRampController.cancelIfActive()
        moodCoordinator.onActivityStopped()
        sensorJob?.cancel()
        sensorJob = null
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        val prevPulseId = activePulseTargetId
        blackoutPulseJob?.cancel()
        blackoutPulseJob = null
        activePulseTargetId = null
        isInBlackoutWindow = false
        stopBleScan()
        _uiState.update { it.copy(sensorActive = false, isBlackoutDipActive = false) }
        viewModelScope.launch {
            if (prevPulseId != null) {
                restoreIntendedState(prevPulseId)
            }
            controller.disconnectAll()
        }
    }

    private fun handleLiveVector(vec: Vec3, nowMs: Long, watchFaceUpZ: Float = 1.0f) {
        val state = _uiState.value
        val isAimPage = (state.activePage == 0)
        val targets = state.activeProfile.targets
        if (state.isCalibrating) {
            calibrationSamples.add(vec.normalized())
        }
        val snapshot = gestureMachine.onSensorSample(
            liveVectorRaw = vec,
            targets = targets,
            lightStates = effectiveLightStates(),
            activeAnchor = AnchorId.COUCH,
            nowMs = nowMs,
            isAnimationActive = shouldSuppressIdleExit(state),
            watchFaceUpZ = watchFaceUpZ,
            canResumeAiming = isAimPage,
            gestureControlEnabled = isAimPage,
        )
        emitHapticCues(snapshot.hapticCues)

        val reticle = if (isAimPage) {
            SpatialFieldProjector.projectLiveReticle(vec, targets)
        } else {
            BulbCoordinate(0.5f, 0.5f)
        }
        _uiState.update {
            val updated = it.copy(
                liveVector = vec,
                reticleCoordinate = reticle,
                gesture = snapshot,
                selectedPaletteTargetId = snapshot.lockedTargetId ?: it.selectedPaletteTargetId,
            )
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, nowMs))
        }

        syncBlackoutPulse(
            lockedTargetId = snapshot.lockedTargetId,
            activePage = state.activePage,
            sensorActive = state.sensorActive,
        )

        if (isAimPage && snapshot.mode == GestureMode.DIMMING) {
            val targetId = snapshot.lockedTargetId ?: return
            val targetBrightness = snapshot.targetBrightness ?: return
            pushPitchDimUpdate(targetId, targetBrightness)
        }
    }

    private fun syncBlackoutPulse(
        lockedTargetId: String?,
        activePage: Int,
        sensorActive: Boolean,
    ) {
        val desiredId = if (activePage == 0 && sensorActive) lockedTargetId else null
        if (desiredId == activePulseTargetId) return

        val previousId = activePulseTargetId
        blackoutPulseJob?.cancel()
        blackoutPulseJob = null
        activePulseTargetId = desiredId
        isInBlackoutWindow = false
        _uiState.update { it.copy(isBlackoutDipActive = false) }

        if (previousId != null) {
            viewModelScope.launch {
                restoreIntendedState(previousId)
            }
        }

        if (desiredId != null) {
            if (desiredId !in intendedStates) {
                intendedStates[desiredId] = _uiState.value.lightStates[desiredId]
                    ?: LightState(isOn = true, brightness = 0.5f)
                _uiState.update { it.copy(intendedLightStates = intendedStates.toMap()) }
            }
            blackoutPulseJob = viewModelScope.launch {
                runBlackoutPulseLoop(desiredId)
            }
        }
    }

    private suspend fun runBlackoutPulseLoop(targetId: String) {
        while (currentCoroutineContext().isActive && activePulseTargetId == targetId) {
            val intended = intendedStates[targetId] ?: LightState(isOn = true, brightness = 0.5f)
            if (intended.isOn && intended.brightness > 0.005f) {
                isInBlackoutWindow = true
                _uiState.update { it.copy(isBlackoutDipActive = true) }
                controller.setPower(targetId, false)
            } else {
                isInBlackoutWindow = false
                _uiState.update { it.copy(isBlackoutDipActive = false) }
            }
            delay(BLACKOUT_PULSE_OFF_MS)
            if (activePulseTargetId != targetId) break

            isInBlackoutWindow = false
            _uiState.update { it.copy(isBlackoutDipActive = false) }
            val latest = intendedStates[targetId] ?: intended
            if (latest.isOn && latest.brightness > 0.005f) {
                controller.setState(targetId, latest)
            }
            delay(BLACKOUT_PULSE_LIT_MS)
        }
    }

    private suspend fun restoreIntendedState(targetId: String) {
        val intended = intendedStates[targetId] ?: return
        if (intended.isOn && intended.brightness > 0.005f) {
            controller.setState(targetId, intended)
        } else {
            controller.setPower(targetId, false)
        }
    }

    private fun pushPitchDimUpdate(
        targetId: String,
        brightness: Float,
    ) {
        val prev = intendedStates[targetId] ?: _uiState.value.lightStates[targetId]
        val shouldTurnOff = brightness <= 0.005f
        val nextState = if (shouldTurnOff) {
            (prev ?: LightState(isOn = false, brightness = 0f)).copy(
                isOn = false,
                brightness = 0f,
            )
        } else {
            (prev ?: LightState(isOn = true, brightness = brightness)).copy(
                isOn = true,
                brightness = brightness,
            )
        }
        recordIntendedState(targetId, nextState)
        if (!isInBlackoutWindow) {
            viewModelScope.launch {
                controller.setState(targetId, nextState)
            }
        }
    }

    fun onAimingScreenTap() {
        val state = _uiState.value
        if (state.activePage != 0) return
        val nowMs = System.currentTimeMillis()
        val snap = gestureMachine.onTap(
            lightStates = effectiveLightStates(),
            activeAnchor = AnchorId.COUCH,
            nowMs = nowMs,
        )
        emitHapticCues(snap.hapticCues)
        _uiState.update { cur ->
            val updated = cur.copy(gesture = snap)
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, nowMs))
        }
        syncBlackoutPulse(
            lockedTargetId = snap.lockedTargetId,
            activePage = state.activePage,
            sensorActive = state.sensorActive,
        )
    }

    fun setDemoAimAngle(targetId: String) {
        if (_uiState.value.activePage != 0) return
        val target = _uiState.value.activeProfile.targets.find { it.id == targetId } ?: return
        val nowMs = System.currentTimeMillis()
        if (gestureMachine.currentMode() == GestureMode.PAUSED) {
            gestureMachine.releaseLock(nowMs)
        }
        handleLiveVector(target.directionVector, nowMs)
    }

    fun nudgeDemoPitch(deltaBrightness: Float) {
        // Brightness may only be adjusted while a lamp is actively selected and pulsing blackout.
        val targetId = _uiState.value.gesture.lockedTargetId ?: return
        gestureMachine.touch(System.currentTimeMillis())
        val prev = intendedStates[targetId]
            ?: _uiState.value.lightStates[targetId]
            ?: LightState(isOn = true, brightness = 0.35f)
        val nextB = (prev.brightness + deltaBrightness).coerceIn(0f, 1f)
        pushPitchDimUpdate(targetId, nextB)
    }

    fun toggleLightPower(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        val prev = intendedStates[targetId] ?: _uiState.value.lightStates[targetId]
        val nextOn = !(prev?.isOn ?: false)
        val nextState = (prev ?: LightState(isOn = nextOn, brightness = if (nextOn) 0.5f else 0f))
            .copy(isOn = nextOn)
        recordIntendedState(targetId, nextState)
        if (!isInBlackoutWindow || targetId != activePulseTargetId) {
            viewModelScope.launch {
                if (nextState.isOn) {
                    controller.setState(targetId, nextState)
                } else {
                    controller.setPower(targetId, false)
                }
            }
        }
    }

    fun setForearmAxis(axis: ForearmAxis) {
        gestureMachine.touch(System.currentTimeMillis())
        viewModelScope.launch {
            repository.setForearmAxis(axis)
        }
    }

    // --- Palette & Bezel Controls ---

    fun selectPaletteTarget(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { it.copy(selectedPaletteTargetId = targetId) }
    }

    fun togglePalettePinMode() {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { state ->
            val next = if (state.palettePinMode == PalettePinMode.SINGLE_LIGHT_LOCK) {
                PalettePinMode.HARMONY_ROTATION
            } else {
                PalettePinMode.SINGLE_LIGHT_LOCK
            }
            state.copy(palettePinMode = next)
        }
        applyPalettePreview()
    }

    fun selectScenePreset(scene: MoodScene) {
        moodCoordinator.applySavedMood(scene, fireUseTelemetry = true)
    }

    fun onBrightnessHoldStart(scene: MoodScene? = null): Float =
        brightnessRampController.onBrightnessHoldStart(scene)

    fun onBrightnessHoldUpdate(brightness: Float, ascending: Boolean? = null) {
        brightnessRampController.onBrightnessHoldUpdate(brightness, ascending)
    }

    fun onBrightnessHoldEnd(finalBrightness: Float) {
        brightnessRampController.onBrightnessHoldEnd(finalBrightness)
    }

    fun rotatePaletteByDelta(deltaFraction: Float) {
        val step = PaletteRotaryPolicy.computeNextRotation(
            activePage = _uiState.value.activePage,
            currentOffset = _uiState.value.paletteOffset,
            deltaFraction = deltaFraction,
            stopCount = _uiState.value.activePalette.paletteHex.size,
            lastStopIndex = lastPaletteStopIndex,
        ) ?: return
        gestureMachine.touch(System.currentTimeMillis())
        if (step.triggerDetent) {
            lastPaletteStopIndex = step.nextStopIndex
            haptics.bezelDetent()
        }
        // Only update continuous scalar ring phase; never mutate pinnedPaletteOffset.
        _uiState.update { it.copy(paletteOffset = step.nextOffset) }
        applyPalettePreview()
    }

    fun commitSingleLockedColor() {
        gestureMachine.touch(System.currentTimeMillis())
        haptics.dimEntered()
        applyPalettePreview()
        val targetId = _uiState.value.selectedPaletteTargetId
        val name = _uiState.value.activeProfile.targets.find { it.id == targetId }?.name ?: "Light"
        _uiState.update { it.copy(statusMessage = "Fixed color on $name") }
    }

    private fun applyPalettePreview(state: VectorGlowUiState = _uiState.value) {
        val palette = state.activePalette
        viewModelScope.launch {
            when (state.palettePinMode) {
                PalettePinMode.SINGLE_LIGHT_LOCK -> {
                    val targetId = state.selectedPaletteTargetId
                    val rgb = palette.sampleRingColorAtScreenAngle(
                        screenAngleDeg = CyclicPalette.FIXED_SCREEN_ANGLE_CENTER_DEG,
                        centerOffset = CyclicPalette.PIN_OFFSET_CENTER,
                        ringRotation = state.paletteOffset,
                    )
                    val xy = ColorSpace.rgbToCieXy(rgb)
                    val prev = state.lightStates[targetId]
                    val brightness = (prev?.brightness ?: 0.65f).coerceAtLeast(0.15f)
                    val nextState = LightState(
                        isOn = true,
                        brightness = brightness,
                        cieX = xy.x,
                        cieY = xy.y,
                    )
                    recordIntendedState(targetId, nextState)
                    controller.setState(targetId, nextState)
                }
                PalettePinMode.HARMONY_ROTATION -> {
                    val colors = palette.sampleHarmonyColors(state.paletteOffset, state.activeProfile.targets)
                    for ((id, rgb) in colors) {
                        val xy = ColorSpace.rgbToCieXy(rgb)
                        val prev = state.lightStates[id]
                        val brightness = (prev?.brightness ?: 0.60f).coerceAtLeast(0.15f)
                        val nextState = LightState(
                            isOn = true,
                            brightness = brightness,
                            cieX = xy.x,
                            cieY = xy.y,
                        )
                        recordIntendedState(id, nextState)
                        controller.setState(id, nextState)
                    }
                }
            }
        }
    }

    // --- Spatial Wrap-Around Animation Controls ---

    fun setAnimationMode(mode: AnimationMode) {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { it.copy(animationMode = mode) }
        if (!_uiState.value.isAnimating) {
            pushAnimationFrame(_uiState.value.animationPhase)
        }
    }

    fun setAutoStopMinutes(minutes: Int) {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update {
            it.copy(
                autoStopMinutes = minutes,
                remainingAnimationSeconds = minutes * 60,
            )
        }
    }

    fun adjustAnimationRotary(deltaFraction: Float) {
        val state = _uiState.value
        if (state.activePage != PAGE_ANIMATION) return
        gestureMachine.touch(System.currentTimeMillis())
        if (state.isAnimating) {
            val nextSpeed = (state.cyclesPerSecond + deltaFraction * 0.4f).coerceIn(0.05f, 1.0f)
            _uiState.update { it.copy(cyclesPerSecond = nextSpeed) }
        } else {
            val nextPhase = VectorMath.wrapUnit(state.animationPhase + deltaFraction)
            _uiState.update { it.copy(animationPhase = nextPhase) }
            pushAnimationFrame(nextPhase)
        }
    }

    fun toggleAnimationRunning() {
        gestureMachine.touch(System.currentTimeMillis())
        if (_uiState.value.isAnimating) {
            stopAnimation()
        } else {
            startAnimation()
        }
    }

    fun startAnimation() {
        animationJob?.cancel()
        val totalSeconds = _uiState.value.autoStopMinutes * 60
        _uiState.update {
            it.copy(
                isAnimating = true,
                remainingAnimationSeconds = totalSeconds,
                statusMessage = "Running ${_uiState.value.animationMode.name}",
            )
        }
        animationJob = viewModelScope.launch {
            val frameDelayMs = 130L
            var elapsedMs = 0L
            while (isActive) {
                val state = _uiState.value
                val nextPhase = SpatialAnimationEngine.advancePhase(
                    currentPhase = state.animationPhase,
                    deltaMs = frameDelayMs,
                    cyclesPerSecond = state.cyclesPerSecond,
                )
                elapsedMs += frameDelayMs
                val remainingSec = (totalSeconds - (elapsedMs / 1000L).toInt()).coerceAtLeast(0)
                _uiState.update {
                    it.copy(
                        animationPhase = nextPhase,
                        remainingAnimationSeconds = remainingSec,
                    )
                }
                pushAnimationFrame(nextPhase)
                if (remainingSec <= 0) {
                    stopAnimation()
                    break
                }
                delay(frameDelayMs)
            }
        }
    }

    fun stopAnimation() {
        animationJob?.cancel()
        animationJob = null
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { it.copy(isAnimating = false) }
    }

    private fun pushAnimationFrame(phase: Float) {
        val state = _uiState.value
        val frameStates = SpatialAnimationEngine.evaluateFrame(
            targets = state.activeProfile.targets,
            palette = state.activePalette,
            mode = state.animationMode,
            phase = phase,
            brightness = 0.65f,
        )
        viewModelScope.launch {
            for ((id, lightState) in frameStates) {
                recordIntendedState(id, lightState)
                controller.setState(id, lightState)
            }
        }
    }

    // --- Calibration & BLE Bonding ---

    fun selectCalibrationTarget(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { it.copy(selectedCalibrationTargetId = targetId) }
    }

    fun onBlePermissionsGranted() {
        refreshBondedDevices()
        setTransportMode(true)
    }

    fun refreshBondedDevices() {
        val bonded = BleLightController.getBondedHueDevices(getApplication())
        if (bonded.isEmpty()) return
        _uiState.update { state ->
            val byMac = state.discoveredDevices.associateBy { it.macAddress.uppercase() }.toMutableMap()
            for ((mac, name) in bonded) {
                val existing = byMac[mac]
                byMac[mac] = DiscoveredHueDevice(
                    name = existing?.name ?: name,
                    macAddress = mac,
                    bonded = true,
                    bonding = false,
                )
            }
            state.copy(discoveredDevices = byMac.values.sortedBy { it.macAddress })
        }
        viewModelScope.launch {
            repository.ensureTargetsPopulated(bonded.map { it.first })
        }
    }

    fun notifyVoiceLaunchFeedback() {
        val now = System.currentTimeMillis()
        gestureMachine.touch(now)
        haptics.bezelDetent()
        _uiState.update { it.copy(keepScreenOn = computeKeepScreenOn(it, now)) }
    }

    fun onVoiceRecognitionUnavailable() {
        val now = System.currentTimeMillis()
        gestureMachine.touch(now)
        moodCoordinator.onListeningCancelledOrUnavailable("No voice input")
        _uiState.update {
            it.copy(
                moodGenerationPhase = MoodGenerationPhase.ERROR,
                moodGenerationMessage = "No voice input",
                statusMessage = "Speech input unavailable",
            )
        }
    }

    fun generateMoodFromTranscript(transcript: String) {
        moodCoordinator.generateMoodFromTranscript(transcript, fromBrowserSearch = false)
    }

    // --- Mood Browser Search & LAN Sync Controls ---

    fun onBrowserVoiceLaunch() {
        notifyVoiceLaunchFeedback()
        moodCoordinator.onListeningStarted()
    }

    fun onBrowserVoiceCancelled() {
        moodCoordinator.onListeningCancelledOrUnavailable()
    }

    fun onBrowserVoiceUnavailable() {
        moodCoordinator.onListeningCancelledOrUnavailable("No voice input")
    }

    fun searchBrowserMoods(transcript: String) {
        moodCoordinator.searchByTranscript(transcript)
    }

    fun confirmBrowserSearchMatch(match: MoodSearchMatch) {
        moodCoordinator.confirmSearchMatch(match)
    }

    fun cancelBrowserSearch() {
        moodCoordinator.cancelSearch()
    }

    fun generateFromBrowserSearch(transcript: String) {
        moodCoordinator.generateMoodFromTranscript(transcript, fromBrowserSearch = true)
    }

    fun refreshMoodsFromBackend() {
        moodCoordinator.syncWithBackend()
    }

    fun setBackendBaseUrlOverride(url: String?) {
        gestureMachine.touch(System.currentTimeMillis())
        viewModelScope.launch {
            repository.setBackendBaseUrlOverride(url)
        }
    }

    fun onMapperZoneCrossed() {
        gestureMachine.touch(System.currentTimeMillis())
        haptics.bezelDetent()
    }

    fun saveMappedLayout(coordinatesById: Map<String, BulbCoordinate>) {
        gestureMachine.touch(System.currentTimeMillis())
        val currentState = _uiState.value
        val profile = currentState.activeProfile
        val updatedProfile = MoodSpatialMapper.applyMappedLayout(
            profile = profile,
            coordinatesById = coordinatesById,
        )
        _uiState.update {
            it.copy(
                settings = it.settings.copy(
                    activeAnchor = AnchorId.COUCH,
                    profiles = mapOf(AnchorId.COUCH to updatedProfile),
                ),
                statusMessage = "Saved room layout",
            )
        }
        viewModelScope.launch {
            repository.saveMappedLayout(updatedProfile.targets)
            if (_uiState.value.palettePinMode == PalettePinMode.HARMONY_ROTATION) {
                applyPalettePreview()
            }
        }
        haptics.doubleTapLock()
    }

    fun pulseBulb(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        viewModelScope.launch {
            controller.pulseIdentify(targetId)
        }
        _uiState.update { it.copy(statusMessage = "Pulsed ${targetId.takeLast(5)}") }
    }

    fun pulseSelectedCalibrationBulb() {
        pulseBulb(_uiState.value.selectedCalibrationTargetId)
    }

    fun startTwoSecondCalibration() {
        if (_uiState.value.isCalibrating) return
        gestureMachine.touch(System.currentTimeMillis())
        calibrationSamples.clear()
        val targetId = _uiState.value.selectedCalibrationTargetId

        calibrationJob = viewModelScope.launch {
            _uiState.update {
                it.copy(isCalibrating = true, calibrationProgress = 0f, calibrationSampleCount = 0)
            }
            val totalSteps = 50
            val stepMs = 40L
            for (i in 1..totalSteps) {
                delay(stepMs)
                if (!_uiState.value.sensorAvailable || calibrationSamples.size < i) {
                    calibrationSamples.add(_uiState.value.liveVector.normalized())
                }
                _uiState.update {
                    it.copy(
                        calibrationProgress = i / totalSteps.toFloat(),
                        calibrationSampleCount = calibrationSamples.size,
                    )
                }
            }
            val averaged = VectorMath.averageNormalizedVectors(calibrationSamples)
            if (averaged != Vec3.ZERO) {
                repository.saveCalibratedVector(targetId, averaged)
            }
            _uiState.update {
                it.copy(
                    isCalibrating = false,
                    calibrationProgress = 1f,
                    statusMessage = "Calibrated ${calibrationSamples.size} samples",
                )
            }
            haptics.doubleTapLock()
        }
    }

    fun startBleScan() {
        gestureMachine.touch(System.currentTimeMillis())
        if (_uiState.value.isScanningBle) return
        stopScanHandle = BleLightController.startHueScanForBonding(getApplication()) { name, mac, bonded ->
            _uiState.update { state ->
                val existing = state.discoveredDevices.find { it.macAddress == mac }
                val entry = DiscoveredHueDevice(
                    name = name,
                    macAddress = mac,
                    bonded = bonded,
                    bonding = existing?.bonding ?: false,
                )
                val updated = (state.discoveredDevices.filterNot { it.macAddress == mac } + entry)
                    .sortedBy { it.macAddress }
                state.copy(discoveredDevices = updated)
            }
        }
        val started = stopScanHandle != null
        _uiState.update {
            it.copy(
                isScanningBle = started,
                statusMessage = if (started) "Scanning for Hue bulbs..." else "Grant BLE scan permission first",
            )
        }
    }

    fun stopBleScan() {
        gestureMachine.touch(System.currentTimeMillis())
        stopScanHandle?.invoke()
        stopScanHandle = null
        BleLightController.stopActiveScan()
        _uiState.update { it.copy(isScanningBle = false) }
    }

    fun bondBleDevice(macAddress: String) {
        gestureMachine.touch(System.currentTimeMillis())
        stopBleScan()
        pendingBondMac = macAddress
        when (BleLightController.requestBond(getApplication(), macAddress)) {
            BondRequestResult.ALREADY_BONDED -> {
                pendingBondMac = null
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress == macAddress) it.copy(bonded = true, bonding = false) else it
                        },
                        statusMessage = "BONDED",
                    )
                }
            }
            BondRequestResult.BONDING_STARTED -> {
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress == macAddress) it.copy(bonded = false, bonding = true) else it
                        },
                        statusMessage = "Bonding ${macAddress.takeLast(5)}...",
                    )
                }
            }
            BondRequestResult.FAILED -> {
                pendingBondMac = null
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress == macAddress) it.copy(bonded = false, bonding = false) else it
                        },
                        statusMessage = "BOND FAILED",
                    )
                }
            }
        }
    }

    private fun handleBondStateChanged(
        macAddress: String,
        deviceName: String,
        bondState: Int,
        prevBondState: Int,
    ) {
        when (bondState) {
            BluetoothDevice.BOND_BONDED -> {
                if (pendingBondMac == macAddress) {
                    pendingBondMac = null
                }
                _uiState.update { state ->
                    val existing = state.discoveredDevices.find { it.macAddress == macAddress }
                    val updated = if (existing != null) {
                        state.discoveredDevices.map {
                            if (it.macAddress == macAddress) it.copy(bonded = true, bonding = false) else it
                        }
                    } else {
                        (state.discoveredDevices + DiscoveredHueDevice(
                            name = deviceName,
                            macAddress = macAddress,
                            bonded = true,
                            bonding = false,
                        )).sortedBy { it.macAddress }
                    }
                    state.copy(
                        discoveredDevices = updated,
                        statusMessage = "BONDED",
                    )
                }
                viewModelScope.launch {
                    repository.ensureTargetsPopulated(listOf(macAddress))
                }
            }
            BluetoothDevice.BOND_BONDING -> {
                _uiState.update { state ->
                    val updated = state.discoveredDevices.map {
                        if (it.macAddress == macAddress) it.copy(bonded = false, bonding = true) else it
                    }
                    state.copy(
                        discoveredDevices = updated,
                        statusMessage = "Bonding ${macAddress.takeLast(5)}...",
                    )
                }
            }
            BluetoothDevice.BOND_NONE -> {
                val failedAttempt = prevBondState == BluetoothDevice.BOND_BONDING ||
                    pendingBondMac == macAddress
                if (pendingBondMac == macAddress) {
                    pendingBondMac = null
                }
                _uiState.update { state ->
                    val updated = state.discoveredDevices.map {
                        if (it.macAddress == macAddress) it.copy(bonded = false, bonding = false) else it
                    }
                    state.copy(
                        discoveredDevices = updated,
                        statusMessage = if (failedAttempt) "BOND FAILED" else state.statusMessage,
                    )
                }
            }
        }
    }

    private fun recomputeFieldProjection() {
        val profile = _uiState.value.activeProfile
        val points = SpatialFieldProjector.project(profile.targets)
        _uiState.update { it.copy(projectedPoints = points) }
    }

    private fun emitHapticCues(cues: List<HapticCue>) {
        for (cue in cues) {
            when (cue) {
                is HapticCue.TargetLocked -> haptics.doubleTapLock()
                HapticCue.DimEntered -> haptics.dimEntered()
                is HapticCue.DimStep -> haptics.dimStepTick()
                HapticCue.DimReleased -> haptics.bezelDetent()
                HapticCue.DimConfirmed -> haptics.dimEntered()
                HapticCue.AimResumed -> haptics.bezelDetent()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { getApplication<Application>().unregisterReceiver(bondStateReceiver) }
        animationJob?.cancel()
        calibrationJob?.cancel()
        blackoutPulseJob?.cancel()
        moodCoordinator.dispose()
        stopForegroundSensorsAndDisconnect()
        (controller as? BleLightController)?.closeImmediately()
    }

    companion object {
        const val PAGE_AIMING = 0
        const val PAGE_PALETTE = 1
        const val PAGE_MOOD_BROWSER = 2
        const val PAGE_BULB_MAPPER = 3
        const val PAGE_CALIBRATION = 4
        const val PAGE_ANIMATION = 5

        private const val BLACKOUT_PULSE_OFF_MS = 280L
        private const val BLACKOUT_PULSE_LIT_MS = 650L
        private const val KEEP_SCREEN_ON_STILLNESS_MS = 16_000L
    }
}
