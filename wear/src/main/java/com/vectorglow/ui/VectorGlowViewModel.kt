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
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.remote.AndroidWifiNetworkBinder
import com.vectorglow.data.remote.LanMoodClient
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodGenerator
import com.vectorglow.data.remote.MoodGeneratorRepository
import com.vectorglow.data.remote.MoodSearchMatch
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.data.remote.WifiNetworkBinder
import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.ProfileRepository
import com.vectorglow.data.storage.SceneSyncReconciler
import com.vectorglow.domain.BrightnessRampMath
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.animation.RgbColor
import com.vectorglow.domain.gesture.GestureConfig
import com.vectorglow.domain.gesture.GestureMode
import com.vectorglow.domain.gesture.GestureSnapshot
import com.vectorglow.domain.gesture.GestureStateMachine
import com.vectorglow.domain.gesture.HapticCue
import com.vectorglow.domain.gesture.ZoneTargeting
import com.vectorglow.domain.math.SpatialFieldProjector
import com.vectorglow.domain.math.VectorMath
import com.vectorglow.hardware.BleLightController
import com.vectorglow.hardware.BondRequestResult
import com.vectorglow.hardware.LightController
import com.vectorglow.sensor.OrientationTracker
import kotlin.math.floor
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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

data class AimedZoneUiState(
    val zone: RoomZone,
    val displayLabel: String,
    val colorArgb: Int,
    val brightness: Float,
    val isOn: Boolean,
)

internal object ZoneAimUiMath {
    private val fallbackWarmRgb = RgbColor(1f, 0xBE / 255f, 0x6B / 255f)

    fun computeAimedZoneState(
        profile: AnchorProfile,
        gesture: GestureSnapshot,
        lightStates: Map<String, LightState>,
        intendedLightStates: Map<String, LightState>,
    ): AimedZoneUiState? {
        val zone = gesture.lockedZone ?: return null
        val zoneBulbs = ZoneTargeting.bulbsInZone(profile, zone)
        if (zoneBulbs.isEmpty()) return null

        var sumBrightness = 0f
        var anyOn = false

        val avgColor = averageZoneRgb(zoneBulbs, lightStates, intendedLightStates)
        for (bulb in zoneBulbs) {
            val st = intendedLightStates[bulb.id] ?: lightStates[bulb.id]
            val bulbOn = st?.isOn ?: true
            val bulbBrightness = if (bulbOn) (st?.brightness ?: 0.5f).coerceIn(0f, 1f) else 0f
            if (bulbOn && bulbBrightness > 0.004f) {
                anyOn = true
            }
            sumBrightness += bulbBrightness
        }

        val count = zoneBulbs.size.toFloat()
        val avgBrightness = (sumBrightness / count).coerceIn(0f, 1f)
        val liveBrightness = if (gesture.mode == GestureMode.DIMMING && gesture.targetBrightness != null) {
            gesture.targetBrightness.coerceIn(0f, 1f)
        } else {
            avgBrightness
        }
        val isOn = if (gesture.mode == GestureMode.DIMMING && gesture.targetBrightness != null) {
            liveBrightness >= BrightnessRampMath.POWER_ON_THRESHOLD
        } else {
            anyOn && liveBrightness > 0.004f
        }

        return AimedZoneUiState(
            zone = zone,
            displayLabel = zone.displayLabel,
            colorArgb = avgColor.toArgbInt(),
            brightness = liveBrightness,
            isOn = isOn,
        )
    }

    fun computeZoneColorArgb(
        profile: AnchorProfile,
        zone: RoomZone,
        lightStates: Map<String, LightState>,
        intendedLightStates: Map<String, LightState>,
    ): Int {
        val zoneBulbs = ZoneTargeting.bulbsInZone(profile, zone)
        return averageZoneRgb(zoneBulbs, lightStates, intendedLightStates).toArgbInt()
    }

    private fun averageZoneRgb(
        zoneBulbs: List<com.vectorglow.data.model.LightTarget>,
        lightStates: Map<String, LightState>,
        intendedLightStates: Map<String, LightState>,
    ): RgbColor {
        if (zoneBulbs.isEmpty()) return fallbackWarmRgb
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        for (bulb in zoneBulbs) {
            val st = intendedLightStates[bulb.id] ?: lightStates[bulb.id]
            val rgb = if (st?.cieX != null && st.cieY != null) {
                ColorSpace.cieXyToRgb(st.cieX, st.cieY, 1f)
            } else {
                fallbackWarmRgb
            }
            sumR += rgb.r
            sumG += rgb.g
            sumB += rgb.b
        }
        val count = zoneBulbs.size.toFloat()
        return RgbColor(sumR / count, sumG / count, sumB / count)
    }

    fun resolveCalibrationZoneSelection(
        profile: AnchorProfile,
        preferred: RoomZone,
    ): RoomZone {
        val nonEmpty = ZoneTargeting.nonEmptyZones(profile)
        if (nonEmpty.isEmpty()) return preferred
        if (preferred in nonEmpty) return preferred
        return nonEmpty.firstOrNull { profile.zoneVectors[it] == null || profile.zoneVectors[it] == Vec3.ZERO }
            ?: nonEmpty.first()
    }

    fun nextUncalibratedNonEmptyZone(
        profile: AnchorProfile,
        justCalibrated: RoomZone,
    ): RoomZone {
        val nonEmpty = ZoneTargeting.nonEmptyZones(profile)
        if (nonEmpty.isEmpty()) return justCalibrated
        val startIdx = RoomZone.entries.indexOf(justCalibrated)
        for (offset in 1..RoomZone.entries.size) {
            val candidate = RoomZone.entries[(startIdx + offset) % RoomZone.entries.size]
            if (candidate in nonEmpty) {
                val vec = profile.zoneVectors[candidate]
                if (vec == null || vec == Vec3.ZERO) {
                    return candidate
                }
            }
        }
        return if (justCalibrated in nonEmpty) justCalibrated else nonEmpty.first()
    }
}

enum class PalettePinMode {
    SINGLE_LIGHT_LOCK,
    HARMONY_ROTATION,
}

enum class CalibrationStage {
    IDLE,
    CONFIRMING,
    CAPTURING,
}

data class DiscoveredHueDevice(
    val name: String,
    val macAddress: String,
    val bonded: Boolean,
    val bonding: Boolean = false,
    val rssi: Int? = null,
) {
    val address: String get() = macAddress
}

data class VectorGlowUiState(
    val settings: PersistedSettings = PersistedSettings(),
    val hasLoadedPersistedSettings: Boolean = false,
    val activePage: Int = 0,
    val keepScreenOn: Boolean = true,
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
    val aimedZone: AimedZoneUiState? = null,
    val zoneCooldownUntilMs: Map<RoomZone, Long> = emptyMap(),
    val stillnessLockedZone: RoomZone? = null,
    val stillnessLockFeedbackSequence: Int = 0,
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
    // Calibration & BLE scan state
    val selectedCalibrationZone: RoomZone = RoomZone.LEFT,
    val selectedCalibrationTargetId: String = DefaultProfiles.defaultLightIds.first(),
    val calibrationStage: CalibrationStage = CalibrationStage.IDLE,
    val isCalibrating: Boolean = false,
    val calibrationProgress: Float = 0f,
    val calibrationRemainingSeconds: Float = 2.0f,
    val calibrationSampleCount: Int = 0,
    val calibrationFeedbackMessage: String? = null,
    val discoveredDevices: List<DiscoveredHueDevice> = emptyList(),
    val isScanningBle: Boolean = false,
    val startupRedirectToScan: Boolean = false,
    val statusMessage: String? = null,
) {
    val activeProfile: AnchorProfile
        get() = settings.profiles[AnchorId.COUCH]
            ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
}

class VectorGlowViewModel internal constructor(
    application: Application,
    private val repository: ProfileRepository,
    private val controller: LightController,
    private val orientationFlowProvider: (() -> ForearmAxis) -> Flow<VectorMath.OrientationSample>,
    private val sensorAvailableFlow: StateFlow<Boolean>,
    private val bondedDeviceProvider: () -> List<Pair<String, String>>,
    private val hasBleConnectPermissionProvider: () -> Boolean,
    networkBinder: WifiNetworkBinder,
    private val registerReceiverOnInit: Boolean,
    private val calibrationStepMs: Long = 40L,
    private val startupAutoConnectGraceMs: Long = 7_000L,
    private val bleScanStarter: (
        onDiscovered: (name: String, macAddress: String, bonded: Boolean, rssi: Int) -> Unit,
    ) -> (() -> Unit)? = { onDiscovered ->
        BleLightController.startHueScanForBonding(application, onDiscovered)
    },
) : AndroidViewModel(application) {

    private constructor(
        application: Application,
        orientationTracker: OrientationTracker,
    ) : this(
        application = application,
        repository = ProfileRepository(application),
        controller = BleLightController(application),
        orientationFlowProvider = { axisProvider -> orientationTracker.observeOrientations(axisProvider) },
        sensorAvailableFlow = orientationTracker.isAvailable,
        bondedDeviceProvider = { BleLightController.getBondedHueDevices(application) },
        hasBleConnectPermissionProvider = { BleLightController.hasConnectPermission(application) },
        networkBinder = AndroidWifiNetworkBinder(application),
        registerReceiverOnInit = true,
    )

    constructor(application: Application) : this(
        application = application,
        orientationTracker = OrientationTracker(application),
    )

    private val moodGenerator: MoodGenerator = MoodGeneratorRepository()
    private val haptics = HapticController(application)
    private val gestureMachine = GestureStateMachine(GestureConfig(idleTimeoutMs = 20_000L))
    private val lanMoodClient = LanMoodClient(
        networkBinder = networkBinder,
        baseUrlProvider = {
            _uiState.value.settings.backendBaseUrlOverride?.takeIf { it.isNotBlank() }
                ?: BuildConfig.BACKEND_BASE_URL
        },
        apiKeyProvider = { BuildConfig.BACKEND_API_KEY },
    )

    private var controllerStatesJob: Job? = null
    private var controllerConnectionsJob: Job? = null
    private var sensorJob: Job? = null
    private var idleWatchdogJob: Job? = null
    private var calibrationJob: Job? = null
    private var calibrationFeedbackJob: Job? = null
    private var blackoutPulseJob: Job? = null
    private var startupAutoConnectJob: Job? = null
    private var stopScanHandle: (() -> Unit)? = null

    private val intendedStates = mutableMapOf<String, LightState>()
    private var activePulseZone: RoomZone? = null
    private var activePulseTargetIds: List<String> = emptyList()
    @Volatile
    private var isInBlackoutWindow: Boolean = false
    private var activeDimmingZone: RoomZone? = null
    private var activeDimmingBrightness: Float? = null
    private val zoneCooldownUntilMs = mutableMapOf<RoomZone, Long>()
    private var lastZoneDimWriteMs: Long = 0L
    private var hasInitializedCalibrationZone: Boolean = false

    private val calibrationSamples = mutableListOf<Vec3>()
    private var lastIdleExitCallback: (() -> Unit)? = null
    private var lastPaletteStopIndex: Int = 0
    private var pendingBondMac: String? = null
    private var hasSyncedSavedMoodOnStartup: Boolean = false
    private var initialStartupPage: Int = PAGE_PALETTE
    private var hasUserSwipedAwayFromStartupPalette: Boolean = false
    private var startupRoutingResolved: Boolean = false

    private val moodCoordinator = MoodBrowserCoordinator(
        scope = viewModelScope,
        store = repository,
        backendClient = lanMoodClient,
        moodGenerator = moodGenerator,
        profileProvider = { _uiState.value.activeProfile },
        controllerProvider = { controller },
        onBeforeAnimationStart = {},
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
        if (registerReceiverOnInit) {
            registerBondReceiver()
        }
        initialStartupPage = determineStartupPage()
        _uiState.update { it.copy(activePage = initialStartupPage) }
        refreshBondedDevices(monitorStartupRouting = true)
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
                    val selectedCalZone = if (!hasInitializedCalibrationZone) {
                        hasInitializedCalibrationZone = true
                        val nonEmpty = ZoneTargeting.nonEmptyZones(profile)
                        nonEmpty.firstOrNull { profile.zoneVectors[it] == null || profile.zoneVectors[it] == Vec3.ZERO }
                            ?: nonEmpty.firstOrNull()
                            ?: state.selectedCalibrationZone
                    } else {
                        ZoneAimUiMath.resolveCalibrationZoneSelection(profile, state.selectedCalibrationZone)
                    }
                    val nextWithSettings = state.copy(
                        settings = couchSettings,
                        hasLoadedPersistedSettings = true,
                        activePalette = nextPalette,
                        paletteOffset = nextOffset,
                        activeMoodId = nextActiveMoodId,
                        moodGenerationPhase = if (shouldResetEmptyState) MoodGenerationPhase.IDLE else state.moodGenerationPhase,
                        moodGenerationMessage = if (shouldResetEmptyState) null else state.moodGenerationMessage,
                        selectedPaletteTargetId = validPaletteTarget,
                        selectedCalibrationTargetId = validCalTarget,
                        selectedCalibrationZone = selectedCalZone,
                    )
                    nextWithSettings.copy(
                        aimedZone = ZoneAimUiMath.computeAimedZoneState(
                            profile = profile,
                            gesture = nextWithSettings.gesture,
                            lightStates = nextWithSettings.lightStates,
                            intendedLightStates = nextWithSettings.intendedLightStates,
                        ),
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
            sensorAvailableFlow.collectLatest { available ->
                _uiState.update { it.copy(sensorAvailable = available) }
            }
        }
    }

    private fun bindController(target: LightController) {
        controllerStatesJob?.cancel()
        controllerConnectionsJob?.cancel()
        controllerStatesJob = viewModelScope.launch {
            target.states.collectLatest { states ->
                val pulsingIds = activePulseTargetIds.toSet()
                for ((id, st) in states) {
                    if (id !in pulsingIds || id !in intendedStates) {
                        intendedStates[id] = st
                    }
                }
                _uiState.update { state ->
                    val intendedSnapshot = intendedStates.toMap()
                    state.copy(
                        lightStates = states,
                        intendedLightStates = intendedSnapshot,
                        aimedZone = ZoneAimUiMath.computeAimedZoneState(
                            profile = state.activeProfile,
                            gesture = state.gesture,
                            lightStates = states,
                            intendedLightStates = intendedSnapshot,
                        ),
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
        _uiState.update { cur ->
            val intendedSnapshot = intendedStates.toMap()
            cur.copy(
                intendedLightStates = intendedSnapshot,
                aimedZone = ZoneAimUiMath.computeAimedZoneState(
                    profile = cur.activeProfile,
                    gesture = cur.gesture,
                    lightStates = cur.lightStates,
                    intendedLightStates = intendedSnapshot,
                ),
            )
        }
    }

    private fun effectiveLightStates(): Map<String, LightState> =
        _uiState.value.lightStates + intendedStates

    fun hasBondedBulbs(): Boolean = bondedDeviceProvider().isNotEmpty()

    fun determineStartupPage(): Int =
        if (hasBleConnectPermissionProvider() && hasBondedBulbs()) PAGE_PALETTE else PAGE_BLE_SCAN

    fun consumeStartupRedirectToScan() {
        _uiState.update { it.copy(startupRedirectToScan = false) }
    }

    fun onPageChanged(page: Int) {
        brightnessRampController.cancelIfActive()
        val now = System.currentTimeMillis()
        val prevPage = _uiState.value.activePage
        if (!startupRoutingResolved && page != PAGE_PALETTE &&
            (prevPage == PAGE_PALETTE || page != initialStartupPage)
        ) {
            hasUserSwipedAwayFromStartupPalette = true
        }
        if (prevPage == PAGE_MOOD_BROWSER && page != PAGE_MOOD_BROWSER) {
            moodCoordinator.onLeftBrowserPage()
        }
        if (prevPage == PAGE_CALIBRATION && page != PAGE_CALIBRATION &&
            _uiState.value.calibrationStage != CalibrationStage.IDLE
        ) {
            cancelCalibration()
        }
        val isAimPage = (page == PAGE_AIMING)
        if (!isAimPage) {
            commitPendingZoneDimIfAny(nowMs = now)
        }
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
                aimedZone = ZoneAimUiMath.computeAimedZoneState(
                    profile = state.activeProfile,
                    gesture = snap,
                    lightStates = state.lightStates,
                    intendedLightStates = state.intendedLightStates,
                ),
                reticleCoordinate = if (isAimPage) state.reticleCoordinate else BulbCoordinate(0.5f, 0.5f),
            )
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, now))
        }
        syncBlackoutPulse(
            lockedZone = snap.lockedZone,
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
            state.activePage == PAGE_BLE_SCAN ||
            state.isScanningBle ||
            state.isCalibrating ||
            state.calibrationStage != CalibrationStage.IDLE ||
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
        state.activePage != PAGE_AIMING ||
            state.isScanningBle ||
            state.isCalibrating ||
            state.calibrationStage != CalibrationStage.IDLE ||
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
        refreshBondedDevices()
        // Always check DataStore outbox directly so cold-start flush runs even before settingsFlow emits.
        moodCoordinator.launchFlushPending()
        if (sensorJob?.isActive != true) {
            sensorJob = viewModelScope.launch {
                _uiState.update { it.copy(sensorActive = true) }
                orientationFlowProvider { _uiState.value.settings.forearmAxis }.collect { sample ->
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
                        canResumeAiming = (_uiState.value.activePage == PAGE_AIMING),
                    )
                    val autoLockedZone = recordStillnessAutoLock(snap, tickNow)
                    val cooldownSnapshot = snapshotActiveZoneCooldowns(tickNow)
                    emitHapticCues(snap.hapticCues)
                    _uiState.update { state ->
                        val next = state.copy(
                            gesture = snap,
                            zoneCooldownUntilMs = cooldownSnapshot,
                            stillnessLockedZone = autoLockedZone ?: state.stillnessLockedZone,
                            stillnessLockFeedbackSequence = state.stillnessLockFeedbackSequence +
                                if (autoLockedZone != null) 1 else 0,
                            aimedZone = ZoneAimUiMath.computeAimedZoneState(
                                profile = state.activeProfile,
                                gesture = snap,
                                lightStates = state.lightStates,
                                intendedLightStates = state.intendedLightStates,
                            ),
                        )
                        next.copy(keepScreenOn = computeKeepScreenOn(next, tickNow))
                    }
                    syncBlackoutPulse(
                        lockedZone = snap.lockedZone,
                        activePage = _uiState.value.activePage,
                        sensorActive = _uiState.value.sensorActive,
                    )
                    if (autoLockedZone != null) {
                        commitPendingZoneDimIfAny(nowMs = tickNow)
                    }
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
        commitPendingZoneDimIfAny(nowMs = System.currentTimeMillis())
        val prevPulseIds = activePulseTargetIds
        blackoutPulseJob?.cancel()
        blackoutPulseJob = null
        activePulseZone = null
        activePulseTargetIds = emptyList()
        isInBlackoutWindow = false
        stopBleScan()
        _uiState.update { it.copy(sensorActive = false, isBlackoutDipActive = false) }
        viewModelScope.launch {
            for (prevId in prevPulseIds) {
                restoreIntendedState(prevId)
            }
            controller.disconnectAll()
        }
    }

    private fun snapshotActiveZoneCooldowns(nowMs: Long): Map<RoomZone, Long> {
        zoneCooldownUntilMs.entries.removeAll { nowMs >= it.value }
        return zoneCooldownUntilMs.toMap()
    }

    private fun zoneAimTargetsAvailable(profile: AnchorProfile, nowMs: Long) =
        ZoneTargeting.buildZoneAimTargets(profile).filter { target ->
            val zone = RoomZone.fromAreaTag(target.id)
            zone == null || nowMs >= (zoneCooldownUntilMs[zone] ?: Long.MIN_VALUE)
        }

    private fun recordStillnessAutoLock(snapshot: GestureSnapshot, nowMs: Long): RoomZone? {
        val lockCue = snapshot.hapticCues.filterIsInstance<HapticCue.DimStillnessLocked>().firstOrNull()
            ?: return null
        val zone = RoomZone.fromAreaTag(lockCue.targetId) ?: activeDimmingZone ?: return null
        zoneCooldownUntilMs[zone] = nowMs + ZONE_DETACH_COOLDOWN_MS
        activeDimmingZone = zone
        activeDimmingBrightness = lockCue.brightness
        stageZonePitchDimUpdate(zone, lockCue.brightness)
        return zone
    }

    internal fun handleLiveVector(vec: Vec3, nowMs: Long, watchFaceUpZ: Float = 1.0f) {
        val state = _uiState.value
        val isAimPage = (state.activePage == PAGE_AIMING)
        if (state.isCalibrating) {
            calibrationSamples.add(vec.normalized())
        }
        if (!state.hasLoadedPersistedSettings) {
            _uiState.update { it.copy(liveVector = vec) }
            return
        }
        val profile = state.activeProfile
        val zoneTargets = if (isAimPage) {
            zoneAimTargetsAvailable(profile, nowMs)
        } else {
            ZoneTargeting.buildZoneAimTargets(profile)
        }
        val zoneStates = ZoneTargeting.aggregateZoneLightStates(profile, effectiveLightStates())
        val snapshot = gestureMachine.onSensorSample(
            liveVectorRaw = vec,
            targets = zoneTargets,
            lightStates = zoneStates,
            activeAnchor = AnchorId.COUCH,
            nowMs = nowMs,
            isAnimationActive = shouldSuppressIdleExit(state),
            watchFaceUpZ = watchFaceUpZ,
            canResumeAiming = isAimPage,
            gestureControlEnabled = isAimPage,
        )
        val autoLockedZone = recordStillnessAutoLock(snapshot, nowMs)
        val cooldownSnapshot = snapshotActiveZoneCooldowns(nowMs)
        emitHapticCues(snapshot.hapticCues)

        val reticle = if (isAimPage) {
            SpatialFieldProjector.projectLiveReticle(vec, profile.targets)
        } else {
            BulbCoordinate(0.5f, 0.5f)
        }
        val lockedZone = snapshot.lockedZone
        val firstZoneBulbId = lockedZone?.let { z ->
            ZoneTargeting.bulbsInZone(profile, z).firstOrNull()?.id
        }
        _uiState.update { cur ->
            val updated = cur.copy(
                liveVector = vec,
                reticleCoordinate = reticle,
                gesture = snapshot,
                zoneCooldownUntilMs = cooldownSnapshot,
                stillnessLockedZone = autoLockedZone ?: cur.stillnessLockedZone,
                stillnessLockFeedbackSequence = cur.stillnessLockFeedbackSequence +
                    if (autoLockedZone != null) 1 else 0,
                aimedZone = ZoneAimUiMath.computeAimedZoneState(
                    profile = cur.activeProfile,
                    gesture = snapshot,
                    lightStates = cur.lightStates,
                    intendedLightStates = cur.intendedLightStates,
                ),
                selectedPaletteTargetId = firstZoneBulbId ?: cur.selectedPaletteTargetId,
            )
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, nowMs))
        }

        val leftDimmingSession = HapticCue.DimConfirmed in snapshot.hapticCues ||
            HapticCue.DimReleased in snapshot.hapticCues ||
            (activeDimmingZone != null && snapshot.mode != GestureMode.DIMMING)

        if (leftDimmingSession) {
            syncBlackoutPulse(
                lockedZone = null,
                activePage = state.activePage,
                sensorActive = state.sensorActive,
            )
            commitPendingZoneDimIfAny(nowMs = nowMs)
        }

        syncBlackoutPulse(
            lockedZone = lockedZone,
            activePage = state.activePage,
            sensorActive = state.sensorActive,
        )

        if (isAimPage && snapshot.mode == GestureMode.DIMMING && lockedZone != null) {
            val targetBrightness = snapshot.targetBrightness ?: return
            activeDimmingZone = lockedZone
            activeDimmingBrightness = targetBrightness
            pushZonePitchDimUpdate(
                zone = lockedZone,
                brightness = targetBrightness,
                nowMs = nowMs,
                forceCommit = false,
            )
        }
    }

    private fun syncBlackoutPulse(
        lockedZone: RoomZone?,
        activePage: Int,
        sensorActive: Boolean,
    ) {
        val desiredZone = if (activePage == PAGE_AIMING && sensorActive) lockedZone else null
        val desiredIds = desiredZone?.let { z ->
            ZoneTargeting.bulbsInZone(_uiState.value.activeProfile, z).map { it.id }
        }.orEmpty()
        if (desiredZone == activePulseZone && desiredIds == activePulseTargetIds) return

        val previousIds = activePulseTargetIds
        blackoutPulseJob?.cancel()
        blackoutPulseJob = null
        activePulseZone = desiredZone
        activePulseTargetIds = desiredIds
        isInBlackoutWindow = false
        _uiState.update { it.copy(isBlackoutDipActive = false) }

        if (previousIds.isNotEmpty()) {
            viewModelScope.launch {
                for (prevId in previousIds) {
                    restoreIntendedState(prevId)
                }
            }
        }

        if (desiredZone != null && desiredIds.isNotEmpty()) {
            var updatedIntended = false
            for (id in desiredIds) {
                if (id !in intendedStates) {
                    intendedStates[id] = _uiState.value.lightStates[id]
                        ?: LightState(isOn = true, brightness = 0.5f)
                    updatedIntended = true
                }
            }
            if (updatedIntended) {
                _uiState.update { cur ->
                    val snapIntended = intendedStates.toMap()
                    cur.copy(
                        intendedLightStates = snapIntended,
                        aimedZone = ZoneAimUiMath.computeAimedZoneState(
                            profile = cur.activeProfile,
                            gesture = cur.gesture,
                            lightStates = cur.lightStates,
                            intendedLightStates = snapIntended,
                        ),
                    )
                }
            }
            blackoutPulseJob = viewModelScope.launch {
                runBlackoutPulseLoop(desiredZone, desiredIds)
            }
        }
    }

    private suspend fun runBlackoutPulseLoop(
        zone: RoomZone,
        targetIds: List<String>,
    ) {
        while (currentCoroutineContext().isActive && activePulseZone == zone && targetIds.isNotEmpty()) {
            val anyLit = targetIds.any { id ->
                val intended = intendedStates[id] ?: LightState(isOn = true, brightness = 0.5f)
                intended.isOn && intended.brightness > 0.005f
            }
            if (anyLit) {
                isInBlackoutWindow = true
                _uiState.update { it.copy(isBlackoutDipActive = true) }
                for (id in targetIds) {
                    val intended = intendedStates[id] ?: LightState(isOn = true, brightness = 0.5f)
                    if (intended.isOn && intended.brightness > 0.005f) {
                        controller.setPower(id, false)
                    }
                }
            } else {
                isInBlackoutWindow = false
                _uiState.update { it.copy(isBlackoutDipActive = false) }
            }
            delay(BLACKOUT_PULSE_OFF_MS)
            if (activePulseZone != zone) break

            isInBlackoutWindow = false
            _uiState.update { it.copy(isBlackoutDipActive = false) }
            for (id in targetIds) {
                val latest = intendedStates[id] ?: continue
                if (latest.isOn && latest.brightness > 0.005f) {
                    controller.setState(id, latest)
                }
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

    private fun commitPendingZoneDimIfAny(nowMs: Long) {
        val zone = activeDimmingZone ?: return
        val brightness = activeDimmingBrightness ?: return
        activeDimmingZone = null
        activeDimmingBrightness = null
        isInBlackoutWindow = false
        pushZonePitchDimUpdate(
            zone = zone,
            brightness = brightness,
            nowMs = nowMs,
            forceCommit = true,
        )
    }

    private fun pushZonePitchDimUpdate(
        zone: RoomZone,
        brightness: Float,
        nowMs: Long,
        forceCommit: Boolean,
    ) {
        val updates = stageZonePitchDimUpdate(zone, brightness)
        if (updates.isEmpty()) return

        if (isInBlackoutWindow && !forceCommit) return
        val elapsedSinceWrite = nowMs - lastZoneDimWriteMs
        if (!forceCommit && elapsedSinceWrite < BrightnessRampMath.BLE_THROTTLE_INTERVAL_MS) {
            return
        }
        lastZoneDimWriteMs = nowMs
        viewModelScope.launch {
            for ((targetId, nextState) in updates) {
                controller.setState(targetId, nextState)
            }
        }
    }

    private fun stageZonePitchDimUpdate(
        zone: RoomZone,
        brightness: Float,
    ): List<Pair<String, LightState>> {
        val zoneBulbs = ZoneTargeting.bulbsInZone(_uiState.value.activeProfile, zone)
        if (zoneBulbs.isEmpty()) return emptyList()

        val updates = ArrayList<Pair<String, LightState>>(zoneBulbs.size)
        for (bulb in zoneBulbs) {
            val prev = intendedStates[bulb.id]
                ?: _uiState.value.lightStates[bulb.id]
                ?: LightState(isOn = true, brightness = brightness)
            val nextState = BrightnessRampMath.resolveTargetLightState(prev, brightness)
            intendedStates[bulb.id] = nextState
            updates += bulb.id to nextState
        }

        _uiState.update { cur ->
            val intendedSnapshot = intendedStates.toMap()
            cur.copy(
                intendedLightStates = intendedSnapshot,
                aimedZone = ZoneAimUiMath.computeAimedZoneState(
                    profile = cur.activeProfile,
                    gesture = cur.gesture,
                    lightStates = cur.lightStates,
                    intendedLightStates = intendedSnapshot,
                ),
            )
        }
        return updates
    }

    fun onAimingScreenTap() {
        onAimingScreenTapAt(System.currentTimeMillis())
    }

    internal fun onAimingScreenTapAt(nowMs: Long) {
        val state = _uiState.value
        if (state.activePage != PAGE_AIMING) return
        val zoneStates = ZoneTargeting.aggregateZoneLightStates(state.activeProfile, effectiveLightStates())
        val snap = gestureMachine.onTap(
            lightStates = zoneStates,
            activeAnchor = AnchorId.COUCH,
            nowMs = nowMs,
        )
        if (snap.mode == GestureMode.DIMMING && snap.lockedZone != null) {
            activeDimmingZone = snap.lockedZone
            activeDimmingBrightness = snap.targetBrightness
        }
        emitHapticCues(snap.hapticCues)
        if (HapticCue.DimReleased in snap.hapticCues) {
            syncBlackoutPulse(
                lockedZone = null,
                activePage = state.activePage,
                sensorActive = state.sensorActive,
            )
            commitPendingZoneDimIfAny(nowMs = nowMs)
        }
        _uiState.update { cur ->
            val updated = cur.copy(
                gesture = snap,
                aimedZone = ZoneAimUiMath.computeAimedZoneState(
                    profile = cur.activeProfile,
                    gesture = snap,
                    lightStates = cur.lightStates,
                    intendedLightStates = cur.intendedLightStates,
                ),
            )
            updated.copy(keepScreenOn = computeKeepScreenOn(updated, nowMs))
        }
        syncBlackoutPulse(
            lockedZone = snap.lockedZone,
            activePage = state.activePage,
            sensorActive = state.sensorActive,
        )
    }

    fun toggleLightPower(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        val prev = intendedStates[targetId] ?: _uiState.value.lightStates[targetId]
        val nextOn = !(prev?.isOn ?: false)
        val nextState = (prev ?: LightState(isOn = nextOn, brightness = if (nextOn) 0.5f else 0f))
            .copy(isOn = nextOn)
        recordIntendedState(targetId, nextState)
        if (!isInBlackoutWindow || targetId !in activePulseTargetIds) {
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

    // --- Calibration & BLE Scan / Bonding ---

    fun selectCalibrationZone(zone: RoomZone) {
        gestureMachine.touch(System.currentTimeMillis())
        if (_uiState.value.calibrationStage != CalibrationStage.IDLE) return
        if (ZoneTargeting.bulbsInZone(_uiState.value.activeProfile, zone).isEmpty()) {
            showCalibrationFeedback("No lights in zone")
            return
        }
        calibrationFeedbackJob?.cancel()
        _uiState.update {
            it.copy(
                selectedCalibrationZone = zone,
                calibrationFeedbackMessage = null,
            )
        }
    }

    fun requestCalibrationConfirmation() {
        val state = _uiState.value
        if (state.calibrationStage != CalibrationStage.IDLE) return
        val zone = state.selectedCalibrationZone
        if (ZoneTargeting.bulbsInZone(state.activeProfile, zone).isEmpty()) {
            showCalibrationFeedback("No lights in zone")
            return
        }
        gestureMachine.touch(System.currentTimeMillis())
        calibrationFeedbackJob?.cancel()
        _uiState.update {
            it.copy(
                calibrationStage = CalibrationStage.CONFIRMING,
                calibrationFeedbackMessage = null,
            )
        }
    }

    fun confirmAndStartCalibration() {
        startTwoSecondCalibration()
    }

    fun cancelCalibration() {
        gestureMachine.touch(System.currentTimeMillis())
        calibrationJob?.cancel()
        calibrationJob = null
        calibrationSamples.clear()
        val now = System.currentTimeMillis()
        _uiState.update { cur ->
            val next = cur.copy(
                calibrationStage = CalibrationStage.IDLE,
                isCalibrating = false,
                calibrationProgress = 0f,
                calibrationRemainingSeconds = 2.0f,
                calibrationSampleCount = 0,
                calibrationFeedbackMessage = null,
            )
            next.copy(keepScreenOn = computeKeepScreenOn(next, now))
        }
    }

    private fun showCalibrationFeedback(message: String, durationMs: Long = 1800L) {
        calibrationFeedbackJob?.cancel()
        _uiState.update { it.copy(calibrationFeedbackMessage = message) }
        calibrationFeedbackJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { cur ->
                if (cur.calibrationFeedbackMessage == message) {
                    cur.copy(calibrationFeedbackMessage = null)
                } else {
                    cur
                }
            }
        }
    }

    fun selectCalibrationTarget(targetId: String) {
        gestureMachine.touch(System.currentTimeMillis())
        _uiState.update { it.copy(selectedCalibrationTargetId = targetId) }
    }

    fun onBlePermissionsGranted() {
        val bonded = bondedDeviceProvider()
        if (bonded.isEmpty()) {
            startupRoutingResolved = true
            startBleScan()
        } else {
            refreshBondedDevices(monitorStartupRouting = !startupRoutingResolved)
        }
    }

    fun refreshBondedDevices(monitorStartupRouting: Boolean = false) {
        val bonded = bondedDeviceProvider()
        if (bonded.isEmpty()) {
            if (monitorStartupRouting) {
                startupRoutingResolved = true
            }
            return
        }
        val bondedMacs = bonded.map { it.first.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        _uiState.update { state ->
            val byMac = state.discoveredDevices.associateBy { it.macAddress.uppercase() }.toMutableMap()
            for ((macRaw, name) in bonded) {
                val mac = macRaw.trim().uppercase()
                val existing = byMac[mac]
                byMac[mac] = DiscoveredHueDevice(
                    name = existing?.name ?: name,
                    macAddress = mac,
                    bonded = true,
                    bonding = false,
                    rssi = existing?.rssi,
                )
            }
            state.copy(discoveredDevices = byMac.values.sortedBy { it.macAddress })
        }
        viewModelScope.launch {
            repository.ensureTargetsPopulated(bondedMacs)
            if (hasBleConnectPermissionProvider()) {
                controller.connectTargets(bondedMacs)
                if (monitorStartupRouting && !startupRoutingResolved) {
                    monitorStartupAutoConnect(bondedMacs)
                }
            } else if (monitorStartupRouting) {
                startupRoutingResolved = true
            }
        }
    }

    private fun monitorStartupAutoConnect(targetMacs: List<String>) {
        if (targetMacs.isEmpty()) {
            startupRoutingResolved = true
            return
        }
        val currentConn = controller.connectionStates.value
        if (targetMacs.any { currentConn[it] == ConnectionStatus.CONNECTED }) {
            startupRoutingResolved = true
            startupAutoConnectJob?.cancel()
            _uiState.update { it.copy(startupRedirectToScan = false) }
            return
        }
        startupAutoConnectJob?.cancel()
        startupAutoConnectJob = viewModelScope.launch {
            var sawInProgressAttempt = targetMacs.any { mac ->
                val st = controller.connectionStates.value[mac]
                st == ConnectionStatus.CONNECTING || st == ConnectionStatus.RECONNECTING
            }
            val connected = withTimeoutOrNull(startupAutoConnectGraceMs) {
                var established = false
                controller.connectionStates.first { conn ->
                    val anyConnected = targetMacs.any { conn[it] == ConnectionStatus.CONNECTED }
                    if (anyConnected) {
                        established = true
                        return@first true
                    }
                    val anyConnecting = targetMacs.any {
                        conn[it] == ConnectionStatus.CONNECTING || conn[it] == ConnectionStatus.RECONNECTING
                    }
                    if (anyConnecting) {
                        sawInProgressAttempt = true
                    }
                    sawInProgressAttempt && !anyConnecting
                }
                established
            } ?: false

            startupRoutingResolved = true
            if (!connected && !hasUserSwipedAwayFromStartupPalette) {
                _uiState.update { it.copy(startupRedirectToScan = true) }
            }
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
        val normalized = targetId.trim().uppercase()
        val idx = _uiState.value.activeProfile.targets.indexOfFirst {
            it.id.trim().uppercase() == normalized
        }.takeIf { it >= 0 } ?: _uiState.value.discoveredDevices.indexOfFirst {
            it.macAddress.trim().uppercase() == normalized
        }
        viewModelScope.launch {
            controller.pulseIdentify(targetId)
        }
        val label = if (idx >= 0) "Light ${idx + 1}" else "Light"
        _uiState.update { it.copy(statusMessage = "Pulsed $label") }
    }

    fun pulseSelectedCalibrationZone() {
        val state = _uiState.value
        val zone = state.selectedCalibrationZone
        val zoneBulbs = ZoneTargeting.bulbsInZone(state.activeProfile, zone)
        if (zoneBulbs.isEmpty()) return
        gestureMachine.touch(System.currentTimeMillis())
        viewModelScope.launch {
            coroutineScope {
                zoneBulbs.map { bulb ->
                    async { controller.pulseIdentify(bulb.id) }
                }.awaitAll()
            }
        }
        _uiState.update { it.copy(statusMessage = "Pulsed ${zone.displayLabel}") }
    }

    fun startTwoSecondCalibration() {
        if (_uiState.value.isCalibrating) return
        val state = _uiState.value
        val zone = state.selectedCalibrationZone
        if (ZoneTargeting.bulbsInZone(state.activeProfile, zone).isEmpty()) return
        gestureMachine.touch(System.currentTimeMillis())
        calibrationFeedbackJob?.cancel()
        calibrationSamples.clear()

        calibrationJob = viewModelScope.launch {
            val startNow = System.currentTimeMillis()
            _uiState.update {
                val next = it.copy(
                    calibrationStage = CalibrationStage.CAPTURING,
                    isCalibrating = true,
                    calibrationProgress = 0f,
                    calibrationRemainingSeconds = 2.0f,
                    calibrationSampleCount = 0,
                    calibrationFeedbackMessage = null,
                )
                next.copy(keepScreenOn = computeKeepScreenOn(next, startNow))
            }
            val totalSteps = 50
            val stepMs = calibrationStepMs
            for (i in 1..totalSteps) {
                delay(stepMs)
                if (!_uiState.value.sensorAvailable || calibrationSamples.size < i) {
                    calibrationSamples.add(_uiState.value.liveVector.normalized())
                }
                val progress = i / totalSteps.toFloat()
                val remainingSeconds = (2.0f * (1f - progress)).coerceAtLeast(0f)
                _uiState.update {
                    it.copy(
                        calibrationProgress = progress,
                        calibrationRemainingSeconds = remainingSeconds,
                        calibrationSampleCount = calibrationSamples.size,
                    )
                }
            }
            val averaged = VectorMath.averageNormalizedVectors(calibrationSamples)
            if (averaged != Vec3.ZERO) {
                repository.saveCalibratedZoneVector(zone, averaged)
            }
            val doneMessage = "${zone.displayLabel} Calibrated"
            _uiState.update { cur ->
                val curProfile = cur.activeProfile
                val updatedProfile = if (averaged != Vec3.ZERO) {
                    curProfile.copy(zoneVectors = curProfile.zoneVectors + (zone to averaged))
                } else {
                    curProfile
                }
                val updatedProfiles = if (averaged != Vec3.ZERO) {
                    cur.settings.profiles + (AnchorId.COUCH to updatedProfile)
                } else {
                    cur.settings.profiles
                }
                val next = cur.copy(
                    settings = cur.settings.copy(profiles = updatedProfiles),
                    calibrationStage = CalibrationStage.IDLE,
                    isCalibrating = false,
                    calibrationProgress = 1f,
                    calibrationRemainingSeconds = 0f,
                    selectedCalibrationZone = if (averaged != Vec3.ZERO) {
                        ZoneAimUiMath.nextUncalibratedNonEmptyZone(updatedProfile, zone)
                    } else {
                        zone
                    },
                    statusMessage = doneMessage,
                )
                next.copy(keepScreenOn = computeKeepScreenOn(next, System.currentTimeMillis()))
            }
            showCalibrationFeedback(doneMessage)
            recomputeFieldProjection()
            haptics.doubleTapLock()
        }
    }

    fun startBleScan() {
        gestureMachine.touch(System.currentTimeMillis())
        if (_uiState.value.isScanningBle) return
        stopScanHandle = bleScanStarter { name, mac, bonded, rssi ->
            _uiState.update { state ->
                val normalizedMac = mac.trim().uppercase()
                val existing = state.discoveredDevices.find {
                    it.macAddress.equals(normalizedMac, ignoreCase = true)
                }
                val entry = DiscoveredHueDevice(
                    name = name,
                    macAddress = normalizedMac,
                    bonded = bonded,
                    bonding = existing?.bonding ?: false,
                    rssi = rssi,
                )
                val updated = (
                    state.discoveredDevices.filterNot {
                        it.macAddress.equals(normalizedMac, ignoreCase = true)
                    } + entry
                ).sortedBy { it.macAddress }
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

    fun connectBleDevice(macAddress: String) {
        val normalizedMac = macAddress.trim().uppercase()
        gestureMachine.touch(System.currentTimeMillis())
        stopBleScan()
        viewModelScope.launch {
            repository.ensureTargetsPopulated(listOf(normalizedMac))
            if (hasBleConnectPermissionProvider()) {
                controller.connectTargets(listOf(normalizedMac))
            }
        }
        _uiState.update { it.copy(statusMessage = "Connecting...") }
    }

    fun bondBleDevice(macAddress: String) {
        val normalizedMac = macAddress.trim().uppercase()
        gestureMachine.touch(System.currentTimeMillis())
        stopBleScan()
        pendingBondMac = normalizedMac
        when (BleLightController.requestBond(getApplication(), normalizedMac)) {
            BondRequestResult.ALREADY_BONDED -> {
                pendingBondMac = null
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                                it.copy(bonded = true, bonding = false)
                            } else {
                                it
                            }
                        },
                        statusMessage = "BONDED",
                    )
                }
                viewModelScope.launch {
                    repository.ensureTargetsPopulated(listOf(normalizedMac))
                    if (hasBleConnectPermissionProvider()) {
                        controller.connectTargets(listOf(normalizedMac))
                    }
                }
            }
            BondRequestResult.BONDING_STARTED -> {
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                                it.copy(bonded = false, bonding = true)
                            } else {
                                it
                            }
                        },
                        statusMessage = "Bonding light...",
                    )
                }
            }
            BondRequestResult.FAILED -> {
                pendingBondMac = null
                _uiState.update { state ->
                    state.copy(
                        discoveredDevices = state.discoveredDevices.map {
                            if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                                it.copy(bonded = false, bonding = false)
                            } else {
                                it
                            }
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
        val normalizedMac = macAddress.trim().uppercase()
        when (bondState) {
            BluetoothDevice.BOND_BONDED -> {
                if (pendingBondMac == normalizedMac) {
                    pendingBondMac = null
                }
                _uiState.update { state ->
                    val existing = state.discoveredDevices.find {
                        it.macAddress.equals(normalizedMac, ignoreCase = true)
                    }
                    val updated = if (existing != null) {
                        state.discoveredDevices.map {
                            if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                                it.copy(bonded = true, bonding = false)
                            } else {
                                it
                            }
                        }
                    } else {
                        (state.discoveredDevices + DiscoveredHueDevice(
                            name = deviceName,
                            macAddress = normalizedMac,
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
                    repository.ensureTargetsPopulated(listOf(normalizedMac))
                    if (hasBleConnectPermissionProvider()) {
                        controller.connectTargets(listOf(normalizedMac))
                    }
                }
            }
            BluetoothDevice.BOND_BONDING -> {
                _uiState.update { state ->
                    val updated = state.discoveredDevices.map {
                        if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                            it.copy(bonded = false, bonding = true)
                        } else {
                            it
                        }
                    }
                    state.copy(
                        discoveredDevices = updated,
                        statusMessage = "Bonding light...",
                    )
                }
            }
            BluetoothDevice.BOND_NONE -> {
                val failedAttempt = prevBondState == BluetoothDevice.BOND_BONDING ||
                    pendingBondMac == normalizedMac
                if (pendingBondMac == normalizedMac) {
                    pendingBondMac = null
                }
                _uiState.update { state ->
                    val updated = state.discoveredDevices.map {
                        if (it.macAddress.equals(normalizedMac, ignoreCase = true)) {
                            it.copy(bonded = false, bonding = false)
                        } else {
                            it
                        }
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
                is HapticCue.DimStillnessLocked -> haptics.doubleTapLock()
                HapticCue.AimResumed -> haptics.bezelDetent()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { getApplication<Application>().unregisterReceiver(bondStateReceiver) }
        startupAutoConnectJob?.cancel()
        calibrationJob?.cancel()
        calibrationFeedbackJob?.cancel()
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
        const val PAGE_BLE_SCAN = 5
        const val PAGE_COUNT = 6

        private const val BLACKOUT_PULSE_OFF_MS = 280L
        private const val BLACKOUT_PULSE_LIT_MS = 650L
        private const val ZONE_DETACH_COOLDOWN_MS = 4_000L
        private const val KEEP_SCREEN_ON_STILLNESS_MS = 16_000L
    }
}
