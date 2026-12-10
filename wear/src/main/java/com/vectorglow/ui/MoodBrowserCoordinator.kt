package com.vectorglow.ui

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.LanResult
import com.vectorglow.data.remote.MappedGeneratedMood
import com.vectorglow.data.remote.MoodBackendClient
import com.vectorglow.data.remote.MoodGenerationException
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodGenerationValidator
import com.vectorglow.data.remote.MoodGenerator
import com.vectorglow.data.remote.MoodGeneratorRepository
import com.vectorglow.data.remote.MoodSearchMatch
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.data.storage.MoodSceneStore
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.hardware.LightController
import java.util.UUID
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface MoodBrowserSearchState {
    data object Idle : MoodBrowserSearchState

    data class Searching(
        val transcript: String? = null,
    ) : MoodBrowserSearchState

    data class ShowingMatches(
        val transcript: String,
        val matches: List<MoodSearchMatch>,
    ) : MoodBrowserSearchState

    data class NoStrongMatch(
        val transcript: String,
        val isOffline: Boolean,
    ) : MoodBrowserSearchState

    val isSpeechButtonVisible: Boolean
        get() = this is Idle || this is Searching
}

data class MoodCoordinatorSnapshot(
    val searchState: MoodBrowserSearchState = MoodBrowserSearchState.Idle,
    val generationPhase: MoodGenerationPhase = MoodGenerationPhase.IDLE,
    val generationMessage: String? = null,
    val activeMoodId: String? = null,
    val isSyncing: Boolean = false,
    val serverOfflineBanner: String? = null,
)

/**
 * Pure OLED center-fade scrim alpha calculator for [MoodBrowserScreen] mood rows.
 *
 * Keeps outer left/right flanks at `0.0f` alpha (vivid color bars) while darkening the center
 * text region to `>= 0.85f` (`0.88f..0.94f`) with a smooth cubic Hermite feather.
 */
object MoodScrimMath {
    const val CENTER_CORE_ALPHA = 0.94f
    const val SHOULDER_ALPHA = 0.88f

    fun computeScrimAlpha(
        xFraction: Float,
        centerFraction: Float = 0.5f,
        textHalfWidthFraction: Float = 0.20f,
        featherFraction: Float = 0.14f,
    ): Float {
        val x = xFraction.coerceIn(0f, 1f)
        val safeCenter = centerFraction.coerceIn(0.35f, 0.65f)
        val minEdgeDist = min(safeCenter, 1f - safeCenter)
        val maxReach = (minEdgeDist - 0.06f).coerceAtLeast(0.14f)
        val safeCoreHalf = textHalfWidthFraction.coerceIn(0.08f, (maxReach - 0.06f).coerceAtLeast(0.08f))
        val safeFeather = featherFraction.coerceIn(0.06f, (maxReach - safeCoreHalf).coerceAtLeast(0.06f))

        val dist = abs(x - safeCenter)
        if (dist <= safeCoreHalf) {
            val t = dist / safeCoreHalf
            return CENTER_CORE_ALPHA - (CENTER_CORE_ALPHA - SHOULDER_ALPHA) * (t * t)
        }
        if (dist >= safeCoreHalf + safeFeather) {
            return 0.0f
        }
        val u = ((dist - safeCoreHalf) / safeFeather).coerceIn(0f, 1f)
        val smooth = 1f - (3f * u * u - 2f * u * u * u)
        return (SHOULDER_ALPHA * smooth).coerceIn(0f, 1f)
    }

    fun buildHorizontalScrimStops(
        centerFraction: Float = 0.5f,
        textHalfWidthFraction: Float = 0.20f,
        featherFraction: Float = 0.14f,
    ): List<Pair<Float, Float>> {
        val safeCenter = centerFraction.coerceIn(0.35f, 0.65f)
        val minEdgeDist = min(safeCenter, 1f - safeCenter)
        val maxReach = (minEdgeDist - 0.06f).coerceAtLeast(0.14f)
        val safeCoreHalf = textHalfWidthFraction.coerceIn(0.08f, (maxReach - 0.06f).coerceAtLeast(0.08f))
        val safeFeather = featherFraction.coerceIn(0.06f, (maxReach - safeCoreHalf).coerceAtLeast(0.06f))
        val totalHalf = safeCoreHalf + safeFeather

        val positions = listOf(
            0f,
            (safeCenter - totalHalf).coerceIn(0f, 1f),
            (safeCenter - safeCoreHalf - safeFeather * 0.5f).coerceIn(0f, 1f),
            (safeCenter - safeCoreHalf).coerceIn(0f, 1f),
            safeCenter,
            (safeCenter + safeCoreHalf).coerceIn(0f, 1f),
            (safeCenter + safeCoreHalf + safeFeather * 0.5f).coerceIn(0f, 1f),
            (safeCenter + totalHalf).coerceIn(0f, 1f),
            1f,
        ).distinct().sorted()

        return positions.map { pos ->
            pos to computeScrimAlpha(
                xFraction = pos,
                centerFraction = safeCenter,
                textHalfWidthFraction = safeCoreHalf,
                featherFraction = safeFeather,
            )
        }
    }
}

/**
 * Resolves the horizontal gradient hex stops for a mood row per SPEC_MOOD_SELECTOR_UI.md:
 * uses all 3-6 `palette_hex` stops in order, or `[Left, Center, Right]` in spatial order when
 * the mood has 3 stops and 3 zone assignments.
 */
object MoodColorBarHelper {
    private val DEFAULT_COLORS = listOf("#FF8C42", "#FFB563", "#3D2B56")

    fun resolveBarHexes(scene: MoodScene): List<String> {
        val wireHexes = scene.effectiveWirePaletteHex()
            .mapNotNull { MoodGenerationValidator.normalizeHexOrNull(it) }
            .take(6)

        if (wireHexes.size > 3) {
            return wireHexes
        }

        if (scene.zoneAssignments.size == 3) {
            val byZone = scene.zoneAssignments.associate {
                it.area.trim().lowercase() to MoodGenerationValidator.normalizeHexOrNull(it.hex)
            }
            val left = byZone["left"]
            val center = byZone["center"]
            val right = byZone["right"]
            if (left != null && center != null && right != null) {
                return listOf(left, center, right)
            }
        }

        if (scene.assignments.size == 3) {
            val byZone = scene.assignments.associate {
                (it.areaTag?.trim()?.lowercase() ?: "") to MoodGenerationValidator.normalizeHexOrNull(it.hex)
            }
            val left = byZone["left"]
            val center = byZone["center"]
            val right = byZone["right"]
            if (left != null && center != null && right != null) {
                return listOf(left, center, right)
            }
        }

        return when {
            wireHexes.size >= 2 -> wireHexes
            wireHexes.size == 1 -> listOf(wireHexes.first(), wireHexes.first())
            else -> DEFAULT_COLORS
        }
    }
}

class MoodBrowserCoordinator(
    private val scope: CoroutineScope,
    private val store: MoodSceneStore,
    private val backendClient: MoodBackendClient,
    private val moodGenerator: MoodGenerator = MoodGeneratorRepository(),
    private val profileProvider: () -> AnchorProfile,
    private val controllerProvider: () -> LightController,
    private val onBeforeAnimationStart: () -> Unit = {},
    private val onTouchGesture: (Long) -> Unit = {},
    private val onApplyMappedScene: (
        mapped: MappedGeneratedMood,
        palette: CyclicPalette,
        sceneId: String,
        statusLabel: String,
        isFromGeneration: Boolean,
    ) -> Unit = { _, _, _, _, _ -> },
    private val onErrorHaptic: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _snapshot = MutableStateFlow(MoodCoordinatorSnapshot())
    val snapshot: StateFlow<MoodCoordinatorSnapshot> = _snapshot.asStateFlow()

    private val syncMutex = Mutex()
    private var searchJob: Job? = null
    private var syncJob: Job? = null
    private var generationJob: Job? = null
    private var flushJob: Job? = null

    fun onListeningStarted() {
        onTouchGesture(clockMs())
        _snapshot.update {
            it.copy(
                searchState = MoodBrowserSearchState.Searching(transcript = null),
                generationPhase = if (it.generationPhase == MoodGenerationPhase.ERROR) MoodGenerationPhase.IDLE else it.generationPhase,
                generationMessage = if (it.generationPhase == MoodGenerationPhase.ERROR) null else it.generationMessage,
                serverOfflineBanner = null,
            )
        }
    }

    fun onListeningCancelledOrUnavailable(errorMessage: String? = null) {
        onTouchGesture(clockMs())
        _snapshot.update {
            it.copy(
                searchState = MoodBrowserSearchState.Idle,
                generationPhase = if (errorMessage != null) MoodGenerationPhase.ERROR else it.generationPhase,
                generationMessage = errorMessage ?: it.generationMessage,
            )
        }
    }

    fun resetEmptyStartupState() {
        _snapshot.update {
            it.copy(
                activeMoodId = null,
                generationPhase = MoodGenerationPhase.IDLE,
                generationMessage = null,
            )
        }
    }

    fun setRestoredActiveMoodId(id: String?) {
        _snapshot.update { it.copy(activeMoodId = id) }
    }

    fun clearTransientErrorIfIdle() {
        _snapshot.update {
            if (it.generationPhase == MoodGenerationPhase.ERROR) {
                it.copy(generationPhase = MoodGenerationPhase.IDLE, generationMessage = null)
            } else {
                it
            }
        }
    }

    fun searchByTranscript(transcript: String): Job {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            _snapshot.update { it.copy(searchState = MoodBrowserSearchState.Idle) }
            return Job().apply { complete() }
        }

        onTouchGesture(clockMs())
        searchJob?.cancel()
        _snapshot.update {
            it.copy(
                searchState = MoodBrowserSearchState.Searching(transcript = clean),
                generationPhase = if (it.generationPhase == MoodGenerationPhase.ERROR) MoodGenerationPhase.IDLE else it.generationPhase,
                generationMessage = if (it.generationPhase == MoodGenerationPhase.ERROR) null else it.generationMessage,
                serverOfflineBanner = null,
            )
        }

        val job = scope.launch {
            val profile = profileProvider()
            when (val res = backendClient.searchMoods(transcript = clean, profile = profile, topK = 5, threshold = null)) {
                is LanResult.Success -> {
                    val strong = res.value.strongMatches
                    if (strong.isNotEmpty()) {
                        _snapshot.update {
                            it.copy(
                                searchState = MoodBrowserSearchState.ShowingMatches(
                                    transcript = clean,
                                    matches = strong,
                                ),
                                serverOfflineBanner = null,
                            )
                        }
                    } else {
                        _snapshot.update {
                            it.copy(
                                searchState = MoodBrowserSearchState.NoStrongMatch(
                                    transcript = clean,
                                    isOffline = false,
                                ),
                                serverOfflineBanner = null,
                            )
                        }
                    }
                }
                is LanResult.HttpFailure,
                is LanResult.Offline,
                -> {
                    _snapshot.update {
                        it.copy(
                            searchState = MoodBrowserSearchState.NoStrongMatch(
                                transcript = clean,
                                isOffline = true,
                            ),
                            serverOfflineBanner = "Server offline",
                        )
                    }
                }
            }
        }
        searchJob = job
        return job
    }

    fun confirmSearchMatch(match: MoodSearchMatch): Job =
        applySavedMood(scene = match.scene, fireUseTelemetry = true)

    fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
        onTouchGesture(clockMs())
        _snapshot.update {
            it.copy(
                searchState = MoodBrowserSearchState.Idle,
                serverOfflineBanner = null,
            )
        }
    }

    fun onLeftBrowserPage() {
        searchJob?.cancel()
        searchJob = null
        syncJob?.cancel()
        syncJob = null
        _snapshot.update { state ->
            if (state.searchState !is MoodBrowserSearchState.Idle || state.serverOfflineBanner != null) {
                state.copy(
                    searchState = MoodBrowserSearchState.Idle,
                    isSyncing = false,
                    serverOfflineBanner = null,
                )
            } else {
                state.copy(isSyncing = false)
            }
        }
    }

    fun onActivityStopped() {
        syncJob?.cancel()
        syncJob = null
        // Do not cancel Searching(transcript = null) during Wear OS STT Activity launch;
        // release any active LAN Wi-Fi network callback so Wi-Fi never stays pinned.
        backendClient.releaseNetworkResources()
        _snapshot.update { it.copy(isSyncing = false) }
    }

    fun applySavedMood(
        scene: MoodScene,
        fireUseTelemetry: Boolean = true,
    ): Job {
        onTouchGesture(clockMs())
        onBeforeAnimationStart()
        val profile = profileProvider()
        val mapped = MoodSpatialMapper.resolveMoodSceneForProfile(scene, profile)
        val palette = CyclicPalette.fromMoodScene(
            scene = mapped.scene,
            id = "mood_${mapped.scene.id}_${mapped.scene.paletteHex.joinToString(",")}",
        )

        _snapshot.update {
            it.copy(
                searchState = MoodBrowserSearchState.Idle,
                generationPhase = MoodGenerationPhase.IDLE,
                generationMessage = null,
                activeMoodId = mapped.scene.id,
                serverOfflineBanner = null,
            )
        }

        onApplyMappedScene(
            mapped,
            palette,
            mapped.scene.id,
            mapped.scene.title,
            false,
        )

        return scope.launch {
            coroutineScope {
                launch {
                    try {
                        controllerProvider().applyScene(mapped.scene)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                    }
                }
                if (fireUseTelemetry) {
                    launch {
                        val shouldMarkUsed = if (mapped.scene.pendingSync) {
                            flushPendingNow()
                            store.getSavedScenes().none { it.id == mapped.scene.id && it.pendingSync }
                        } else {
                            true
                        }
                        if (shouldMarkUsed) {
                            val res = backendClient.markMoodUsed(mapped.scene.id, profileProvider())
                            if (res is LanResult.Success) {
                                store.updateSceneUsage(res.value)
                            }
                        }
                    }
                }
            }
        }
    }

    fun generateMoodFromTranscript(
        transcript: String,
        fromBrowserSearch: Boolean = false,
    ): Job {
        val cleanTranscript = transcript.trim()
        if (cleanTranscript.isEmpty()) {
            if (fromBrowserSearch) {
                _snapshot.update { it.copy(searchState = MoodBrowserSearchState.Idle) }
            }
            return Job().apply { complete() }
        }

        val activePhase = _snapshot.value.generationPhase
        if (activePhase == MoodGenerationPhase.PAINTING || activePhase == MoodGenerationPhase.MIXING) {
            return generationJob ?: Job().apply { complete() }
        }

        onBeforeAnimationStart()
        val startedAt = clockMs()
        onTouchGesture(startedAt)

        generationJob?.cancel()
        val job = scope.launch {
            val startingProfile = profileProvider()
            val lampCount = startingProfile.targets.size.coerceIn(1, 3)

            _snapshot.update { state ->
                state.copy(
                    searchState = if (fromBrowserSearch) {
                        MoodBrowserSearchState.Searching(transcript = cleanTranscript)
                    } else {
                        state.searchState
                    },
                    generationPhase = MoodGenerationPhase.PAINTING,
                    generationMessage = "Painting...",
                    serverOfflineBanner = null,
                )
            }

            val result = moodGenerator.generateMood(
                transcript = cleanTranscript,
                profile = AnchorId.COUCH,
                lampCount = lampCount,
            ) { stage ->
                val label = when (stage) {
                    MoodGenerationPhase.PAINTING -> "Painting..."
                    MoodGenerationPhase.MIXING -> "Mixing..."
                    else -> null
                }
                onTouchGesture(clockMs())
                _snapshot.update {
                    it.copy(
                        generationPhase = stage,
                        generationMessage = label,
                    )
                }
            }

            result.onSuccess { generated ->
                val finishNow = clockMs()
                onTouchGesture(finishNow)
                val latestProfile = profileProvider()
                val mapped = MoodSpatialMapper.mapToRoom(
                    generated = generated,
                    activeProfile = latestProfile,
                    transcript = cleanTranscript,
                )
                val pendingScene = mapped.scene.copy(
                    id = UUID.randomUUID().toString(),
                    anchorProfile = AnchorId.COUCH,
                    pendingSync = true,
                )
                val resolvedMapped = mapped.copy(scene = pendingScene)
                val uniquePaletteId = "gen_${finishNow}_${pendingScene.id.take(8)}"
                val newPalette = CyclicPalette.fromMoodScene(pendingScene, id = uniquePaletteId)

                _snapshot.update {
                    it.copy(
                        searchState = MoodBrowserSearchState.Idle,
                        generationPhase = MoodGenerationPhase.APPLIED,
                        generationMessage = pendingScene.title,
                        activeMoodId = pendingScene.id,
                        serverOfflineBanner = null,
                    )
                }

                onApplyMappedScene(
                    resolvedMapped,
                    newPalette,
                    pendingScene.id,
                    pendingScene.title,
                    true,
                )

                // Persist locally immediately with pendingSync = true and apply to BLE bulbs concurrently.
                coroutineScope {
                    launch {
                        try {
                            controllerProvider().applyScene(pendingScene)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Throwable) {
                        }
                    }
                    launch {
                        store.saveGeneratedMoodScene(pendingScene)
                        // Flush asynchronously via idempotent POST /api/v1/moods without blocking UX.
                        launchFlushPending()
                    }
                }
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                onTouchGesture(clockMs())
                val label = (throwable as? MoodGenerationException)?.uiLabel ?: "Try again"
                onErrorHaptic()
                _snapshot.update {
                    it.copy(
                        searchState = MoodBrowserSearchState.Idle,
                        generationPhase = MoodGenerationPhase.ERROR,
                        generationMessage = label,
                    )
                }
            }
        }
        generationJob = job
        return job
    }

    fun syncWithBackend(): Job {
        syncJob?.cancel()
        val job = scope.launch {
            syncMutex.withLock {
                _snapshot.update { it.copy(isSyncing = true) }
                try {
                    val profile = profileProvider()
                    val pending = store.getSavedScenes().filter { it.pendingSync }
                    val batch = backendClient.syncPendingAndFetch(
                        pendingScenes = pending,
                        profile = profile,
                    )
                    for ((clientId, serverScene) in batch.syncedByClientId) {
                        store.markSceneSynced(clientId = clientId, serverScene = serverScene)
                    }
                    when (val listRes = batch.serverScenesResult) {
                        is LanResult.Success -> {
                            store.reconcileServerMoods(listRes.value)
                            _snapshot.update { it.copy(serverOfflineBanner = null) }
                        }
                        is LanResult.HttpFailure,
                        is LanResult.Offline,
                        -> {
                            // Silently fall back to locally cached savedScenes while browsing.
                        }
                    }
                } finally {
                    _snapshot.update { it.copy(isSyncing = false) }
                }
            }
        }
        syncJob = job
        return job
    }

    fun launchFlushPending(): Job {
        val job = scope.launch {
            flushPendingNow()
        }
        flushJob = job
        return job
    }

    suspend fun awaitPendingFlush() {
        flushJob?.join()
    }

    suspend fun flushPendingNow() {
        syncMutex.withLock {
            val pending = store.getSavedScenes().filter { it.pendingSync }
            if (pending.isEmpty()) return
            val profile = profileProvider()
            for (scene in pending) {
                when (val res = backendClient.createMood(scene, profile)) {
                    is LanResult.Success -> store.markSceneSynced(scene.id, res.value)
                    is LanResult.HttpFailure -> {
                        if (res.statusCode == 401 || res.statusCode == 403 || res.statusCode >= 500) {
                            return
                        }
                    }
                    is LanResult.Offline -> return
                }
            }
        }
    }

    fun dispose() {
        searchJob?.cancel()
        syncJob?.cancel()
        generationJob?.cancel()
        flushJob?.cancel()
        backendClient.releaseNetworkResources()
    }
}
