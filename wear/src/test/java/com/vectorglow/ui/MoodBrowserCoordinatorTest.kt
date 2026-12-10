package com.vectorglow.ui

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.model.ZoneAssignmentWire
import com.vectorglow.data.remote.DirectWifiNetworkBinder
import com.vectorglow.data.remote.GeneratedAreaAssignment
import com.vectorglow.data.remote.GeneratedMood
import com.vectorglow.data.remote.LanMoodClient
import com.vectorglow.data.remote.MappedGeneratedMood
import com.vectorglow.data.remote.MoodGenerationException
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodGenerator
import com.vectorglow.data.remote.MoodSpatialMapper
import com.vectorglow.data.storage.MoodSceneStore
import com.vectorglow.data.storage.SceneSyncReconciler
import com.vectorglow.data.remote.WifiNetworkBinder
import com.vectorglow.data.remote.WifiNetworkHandle
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.hardware.LightController
import com.vectorglow.hardware.SimulatedLightController
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoodBrowserCoordinatorTest {

    private class FakeMoodSceneStore(
        initial: List<MoodScene> = emptyList(),
    ) : MoodSceneStore {
        var scenes: List<MoodScene> = initial
            private set

        override suspend fun getSavedScenes(): List<MoodScene> = scenes

        override suspend fun saveGeneratedMoodScene(scene: MoodScene) {
            scenes = SceneSyncReconciler.upsertLocalPendingScene(scenes, scene)
        }

        override suspend fun markSceneSynced(clientId: String, serverScene: MoodScene?) {
            scenes = SceneSyncReconciler.markSceneSynced(scenes, clientId, serverScene)
        }

        override suspend fun reconcileServerMoods(serverScenes: List<MoodScene>) {
            scenes = SceneSyncReconciler.reconcileWithServer(scenes, serverScenes)
        }

        override suspend fun updateSceneUsage(updatedScene: MoodScene) {
            scenes = SceneSyncReconciler.updateSceneUsage(scenes, updatedScene)
        }
    }

    private class ScriptedMoodGenerator(
        private val resultProvider: (String) -> Result<GeneratedMood>,
    ) : MoodGenerator {
        val invokedTranscripts = mutableListOf<String>()

        override suspend fun generateMood(
            transcript: String,
            profile: AnchorId,
            lampCount: Int,
            onPhaseChanged: (MoodGenerationPhase) -> Unit,
        ): Result<GeneratedMood> {
            invokedTranscripts += transcript
            onPhaseChanged(MoodGenerationPhase.PAINTING)
            onPhaseChanged(MoodGenerationPhase.MIXING)
            return resultProvider(transcript)
        }
    }

    private class TestHarness(
        scope: CoroutineScope,
        initialScenes: List<MoodScene> = emptyList(),
        baseUrlProvider: () -> String,
        generator: MoodGenerator = ScriptedMoodGenerator {
            Result.failure(MoodGenerationException.MissingApiKey)
        },
        readTimeoutMs: Long = 300L,
        voiceSearchCeilingMs: Long = 700L,
    ) {
        val leftId = "AA:11:22:33:44:01"
        val centerId = "AA:11:22:33:44:02"
        val rightId = "AA:11:22:33:44:03"

        // Deliberately unsorted target list order to prove MoodSpatialMapper uses calibrated vectors
        // and preserves COUCH MACs & 12 / 4 / 8 markers.
        var profile: AnchorProfile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(
                    id = rightId,
                    name = "Right",
                    areaTag = "right",
                    directionVector = Vec3(0.70f, 0.70f, 0f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.PIN_OFFSET_RIGHT,
                    coordinate = BulbCoordinate(0.84f, 0.45f),
                ),
                LightTarget(
                    id = leftId,
                    name = "Left",
                    areaTag = "left",
                    directionVector = Vec3(-0.70f, 0.70f, 0f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.PIN_OFFSET_LEFT,
                    coordinate = BulbCoordinate(0.16f, 0.45f),
                ),
                LightTarget(
                    id = centerId,
                    name = "Center",
                    areaTag = "center",
                    directionVector = Vec3(0f, 0.65f, 0.76f).normalized(),
                    pinnedPaletteOffset = CyclicPalette.PIN_OFFSET_CENTER,
                    coordinate = BulbCoordinate(0.50f, 0.80f),
                ),
            ),
        )

        val controller = SimulatedLightController(
            initialIds = listOf(leftId, centerId, rightId),
        )
        val store = FakeMoodSceneStore(initialScenes)
        val client = LanMoodClient(
            networkBinder = DirectWifiNetworkBinder(),
            baseUrlProvider = baseUrlProvider,
            apiKeyProvider = { "" },
            readTimeoutMs = readTimeoutMs,
            voiceSearchCeilingMs = voiceSearchCeilingMs,
        )

        var activePalette: CyclicPalette = CyclicPalette.DEFAULT_WHEEL
        var ringRotation: Float = 0.42f // Deliberately non-zero before selection!
        var lastMapped: MappedGeneratedMood? = null

        val coordinator = MoodBrowserCoordinator(
            scope = scope,
            store = store,
            backendClient = client,
            moodGenerator = generator,
            profileProvider = { profile },
            controllerProvider = { controller },
            onApplyMappedScene = { mapped, palette, _, _, _ ->
                lastMapped = mapped
                activePalette = palette
                ringRotation = 0f
                val assignedById = mapped.scene.assignments.associateBy { it.hueLightId }
                profile = profile.copy(
                    targets = profile.targets.map { t ->
                        val pin = mapped.pinnedOffsetsByTargetId[t.id]
                        val zone = assignedById[t.id]?.areaTag
                        t.copy(
                            pinnedPaletteOffset = pin ?: t.pinnedPaletteOffset,
                            areaTag = zone ?: t.areaTag,
                        )
                    },
                )
            },
        )
    }

    @Test
    fun `strong voice search shows picker hides speech button never auto-applies and confirm resets ringRotation to 0f with 12 4 8 intact`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val match1Id = "11111111-1111-4111-8111-111111111111"
            val match2Id = "22222222-2222-4222-8222-222222222222"
            val weakId = "33333333-3333-4333-8333-333333333333"

            val searchJson = """
                {
                  "query": "warm evening sunset",
                  "threshold": 0.68,
                  "matches": [
                    {
                      "id": "$match1Id",
                      "title": "Sunset Reading",
                      "transcript": "warm cozy sunset reading",
                      "scene_description": "Soft amber and coral tones.",
                      "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
                        {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
                        {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55}
                      ],
                      "use_count": 2,
                      "similarity": 0.91,
                      "is_strong_match": true
                    },
                    {
                      "id": "$match2Id",
                      "title": "Golden Hour Coast",
                      "transcript": "golden hour beach sunset",
                      "scene_description": "Tangerine peach and twilight magenta.",
                      "palette_hex": ["#FF9A3C", "#FF6B6B", "#C06C84", "#6C5B7B"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF9A3C", "palette_index": 0, "brightness": 82},
                        {"area": "Center", "hex": "#FF6B6B", "palette_index": 1, "brightness": 86},
                        {"area": "Right", "hex": "#6C5B7B", "palette_index": 3, "brightness": 72}
                      ],
                      "use_count": 1,
                      "similarity": 0.84,
                      "is_strong_match": true
                    },
                    {
                      "id": "$weakId",
                      "title": "Cyberpunk Neon",
                      "transcript": "cyberpunk neon party",
                      "scene_description": "Magenta and cyan",
                      "palette_hex": ["#FF007F", "#00F5FF", "#7B2CBF"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF007F", "palette_index": 0, "brightness": 85},
                        {"area": "Center", "hex": "#00F5FF", "palette_index": 1, "brightness": 90},
                        {"area": "Right", "hex": "#7B2CBF", "palette_index": 2, "brightness": 80}
                      ],
                      "use_count": 0,
                      "similarity": 0.41,
                      "is_strong_match": false
                    }
                  ]
                }
            """.trimIndent()
            val useJson = """
                {
                  "id": "$match2Id",
                  "title": "Golden Hour Coast",
                  "transcript": "golden hour beach sunset",
                  "scene_description": "Tangerine peach and twilight magenta.",
                  "palette_hex": ["#FF9A3C", "#FF6B6B", "#C06C84", "#6C5B7B"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF9A3C", "palette_index": 0, "brightness": 82},
                    {"area": "Center", "hex": "#FF6B6B", "palette_index": 1, "brightness": 86},
                    {"area": "Right", "hex": "#6C5B7B", "palette_index": 3, "brightness": 72}
                  ],
                  "use_count": 2,
                  "last_used_at": "2026-12-10T10:50:00Z"
                }
            """.trimIndent()

            server.enqueue(MockResponse().setResponseCode(200).setBody(searchJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(useJson))

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )
            val initialStates = harness.controller.states.value

            // 1. Initial Idle state -> speech button visible
            val s0 = harness.coordinator.snapshot.value
            assertTrue(s0.searchState is MoodBrowserSearchState.Idle)
            assertTrue(s0.searchState.isSpeechButtonVisible)

            // 2. Listening started -> Searching (speech button shows spinner)
            harness.coordinator.onListeningStarted()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.Searching)
            assertTrue(harness.coordinator.snapshot.value.searchState.isSpeechButtonVisible)

            // 3. Search completes -> ShowingMatches with ONLY 2 strong matches; speech button hidden; NO BLE writes!
            harness.coordinator.searchByTranscript("warm evening sunset").join()

            val showing = harness.coordinator.snapshot.value.searchState
            assertTrue(showing is MoodBrowserSearchState.ShowingMatches)
            showing as MoodBrowserSearchState.ShowingMatches
            assertFalse(showing.isSpeechButtonVisible)
            assertEquals(listOf(match1Id, match2Id), showing.matches.map { it.scene.id })
            assertEquals(initialStates, harness.controller.states.value)
            assertEquals(0.42f, harness.ringRotation, 1e-5f)
            assertEquals(CyclicPalette.DEFAULT_WHEEL, harness.activePalette)

            val searchReq = server.takeRequest()
            assertEquals("POST", searchReq.method)
            assertEquals("/api/v1/moods/search", searchReq.path)

            // 4. Tap match #2 to confirm -> BLE applies, ringRotation resets to 0f, 12/4/8 markers stay invariant,
            // /use fires async, and search collapses back to Idle (speech button restored).
            harness.coordinator.confirmSearchMatch(showing.matches[1]).join()

            val afterConfirm = harness.coordinator.snapshot.value
            assertTrue(afterConfirm.searchState is MoodBrowserSearchState.Idle)
            assertTrue(afterConfirm.searchState.isSpeechButtonVisible)
            assertEquals(match2Id, afterConfirm.activeMoodId)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertEquals("Golden Hour Coast", harness.activePalette.title)

            // Verify BLE bulbs got exact mapped Left / Center / Right colors and brightness
            val lightStates = harness.controller.states.value
            val leftXy = ColorSpace.hexToCieXy("#FF9A3C")
            val centerXy = ColorSpace.hexToCieXy("#FF6B6B")
            val rightXy = ColorSpace.hexToCieXy("#6C5B7B")
            assertEquals(0.82f, lightStates.getValue(harness.leftId).brightness, 1e-3f)
            assertEquals(leftXy.x, lightStates.getValue(harness.leftId).cieX!!, 1e-3f)
            assertEquals(0.86f, lightStates.getValue(harness.centerId).brightness, 1e-3f)
            assertEquals(centerXy.x, lightStates.getValue(harness.centerId).cieX!!, 1e-3f)
            assertEquals(0.72f, lightStates.getValue(harness.rightId).brightness, 1e-3f)
            assertEquals(rightXy.x, lightStates.getValue(harness.rightId).cieX!!, 1e-3f)

            // Verify 12 / 4 / 8 ring markers and COUCH MACs remain strictly invariant
            val byId = harness.profile.targets.associateBy { it.id }
            assertEquals(0.0f, byId.getValue(harness.leftId).pinnedPaletteOffset!!, 1e-5f)
            assertEquals(1f / 3f, byId.getValue(harness.centerId).pinnedPaletteOffset!!, 1e-5f)
            assertEquals(2f / 3f, byId.getValue(harness.rightId).pinnedPaletteOffset!!, 1e-5f)
            val pins = CyclicPalette.computePinAngles(
                MoodSpatialMapper.assignZonesViewerRelative(harness.profile),
            ).associateBy { it.zone }
            assertEquals(-210f, pins.getValue("left").screenAngleDeg, 1e-3f)
            assertEquals(-90f, pins.getValue("center").screenAngleDeg, 1e-3f)
            assertEquals(30f, pins.getValue("right").screenAngleDeg, 1e-3f)

            // Verify /use fired asynchronously
            val useReq = server.takeRequest()
            assertEquals("POST", useReq.method)
            assertEquals("/api/v1/moods/$match2Id/use", useReq.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `cancel from ShowingMatches leaves lights and ringRotation unchanged and restores speech button`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "query": "focus",
                      "threshold": 0.68,
                      "matches": [{
                        "id": "11111111-1111-4111-8111-111111111111",
                        "title": "Morning Daylight Focus",
                        "transcript": "bright focus",
                        "scene_description": "Cool daylight",
                        "palette_hex": ["#E6F4FF", "#FFFFFF", "#FFF8E7"],
                        "assignments": [
                          {"area": "Left", "hex": "#E6F4FF", "palette_index": 0, "brightness": 95},
                          {"area": "Center", "hex": "#FFFFFF", "palette_index": 1, "brightness": 100},
                          {"area": "Right", "hex": "#FFF8E7", "palette_index": 2, "brightness": 95}
                        ],
                        "similarity": 0.89,
                        "is_strong_match": true
                      }]
                    }
                    """.trimIndent(),
                ),
            )

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )
            val beforeStates = harness.controller.states.value

            harness.coordinator.searchByTranscript("focus").join()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.ShowingMatches)
            assertFalse(harness.coordinator.snapshot.value.searchState.isSpeechButtonVisible)

            harness.coordinator.cancelSearch()
            val afterCancel = harness.coordinator.snapshot.value
            assertTrue(afterCancel.searchState is MoodBrowserSearchState.Idle)
            assertTrue(afterCancel.searchState.isSpeechButtonVisible)
            assertEquals(beforeStates, harness.controller.states.value)
            assertEquals(0.42f, harness.ringRotation, 1e-5f)
            assertEquals(CyclicPalette.DEFAULT_WHEEL, harness.activePalette)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `zero strong matches transitions to NoStrongMatch without auto-generating and supports Cancel and Generate`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val weakOnly = """
                {
                  "query": "aurora polaris",
                  "threshold": 0.68,
                  "matches": [{
                    "id": "11111111-1111-4111-8111-111111111111",
                    "title": "Ocean Spa",
                    "transcript": "ocean spa",
                    "scene_description": "Aqua",
                    "palette_hex": ["#48CAE4", "#90E0EF", "#FFE5B4"],
                    "assignments": [
                      {"area": "Left", "hex": "#48CAE4", "palette_index": 0, "brightness": 60},
                      {"area": "Center", "hex": "#90E0EF", "palette_index": 1, "brightness": 65},
                      {"area": "Right", "hex": "#FFE5B4", "palette_index": 2, "brightness": 55}
                    ],
                    "similarity": 0.51,
                    "is_strong_match": false
                  }]
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(weakOnly))
            server.enqueue(MockResponse().setResponseCode(200).setBody(weakOnly))
            server.enqueue(
                MockResponse().setResponseCode(201).setBody(
                    """
                    {
                      "id": "${UUID.randomUUID()}",
                      "title": "Aurora Polaris",
                      "transcript": "aurora polaris",
                      "scene_description": "Emerald and violet aurora ribbons.",
                      "palette_hex": ["#00E676", "#00BFA5", "#651FFF"],
                      "assignments": [
                        {"area": "Left", "hex": "#00E676", "palette_index": 0, "brightness": 80},
                        {"area": "Center", "hex": "#00BFA5", "palette_index": 1, "brightness": 85},
                        {"area": "Right", "hex": "#651FFF", "palette_index": 2, "brightness": 75}
                      ],
                      "use_count": 1
                    }
                    """.trimIndent(),
                ),
            )

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Aurora Polaris",
                        sceneDescription = "Emerald and violet aurora ribbons.",
                        paletteHex = listOf("#00E676", "#00BFA5", "#651FFF"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#00E676", 80),
                            GeneratedAreaAssignment("Center", 1, "#00BFA5", 85),
                            GeneratedAreaAssignment("Right", 2, "#651FFF", 75),
                        ),
                    ),
                )
            }

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                generator = generator,
            )

            // 1. Search -> 0 strong matches -> NoStrongMatch(isOffline = false), generator NOT called
            harness.coordinator.searchByTranscript("aurora polaris").join()
            val noMatch = harness.coordinator.snapshot.value.searchState
            assertTrue(noMatch is MoodBrowserSearchState.NoStrongMatch)
            noMatch as MoodBrowserSearchState.NoStrongMatch
            assertEquals("aurora polaris", noMatch.transcript)
            assertFalse(noMatch.isOffline)
            assertFalse(noMatch.isSpeechButtonVisible)
            assertTrue(generator.invokedTranscripts.isEmpty())

            // 2. Cancel -> Idle without burning Gemini tokens
            harness.coordinator.cancelSearch()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertTrue(harness.coordinator.snapshot.value.searchState.isSpeechButtonVisible)
            assertTrue(generator.invokedTranscripts.isEmpty())

            // 3. Search again -> NoStrongMatch -> Confirm "+ Generate"
            harness.coordinator.searchByTranscript("aurora polaris").join()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.NoStrongMatch)

            harness.coordinator.generateMoodFromTranscript("aurora polaris", fromBrowserSearch = true).join()
            harness.coordinator.awaitPendingFlush()

            assertEquals(listOf("aurora polaris"), generator.invokedTranscripts)
            val snap = harness.coordinator.snapshot.value
            assertTrue(snap.searchState is MoodBrowserSearchState.Idle)
            assertTrue(snap.searchState.isSpeechButtonVisible)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertEquals("Aurora Polaris", harness.activePalette.title)

            // Saved locally & flushed to server (pendingSync cleared on 201)
            val stored = harness.store.scenes.firstOrNull()
            assertNotNull(stored)
            assertEquals("Aurora Polaris", stored!!.title)
            assertFalse(stored.pendingSync)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `503 offline search transitions to NoStrongMatch offline and offline mood survives refresh and flushes once LAN returns`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val baseUrl = server.url("/").toString().trimEnd('/')
        try {
            // 1. Search hits 503 EMBEDDING_UNAVAILABLE -> NoStrongMatch(isOffline = true) + Server offline banner
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"code":"EMBEDDING_UNAVAILABLE","detail":"offline"}"""),
            )

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Midnight Jazz",
                        sceneDescription = "Deep indigo and warm amber club glow.",
                        paletteHex = listOf("#1E1B4B", "#F59E0B", "#7C3AED"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#1E1B4B", 55),
                            GeneratedAreaAssignment("Center", 1, "#F59E0B", 72),
                            GeneratedAreaAssignment("Right", 2, "#7C3AED", 60),
                        ),
                    ),
                )
            }

            val existingServerMoodId = "99999999-9999-4999-8999-999999999999"
            val staleDeletedMoodId = "88888888-8888-4888-8888-888888888888"
            val initialCached = listOf(
                MoodScene(
                    id = existingServerMoodId,
                    title = "Sunset Reading",
                    paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
                    pendingSync = false,
                ),
                MoodScene(
                    id = staleDeletedMoodId,
                    title = "Deleted On Server",
                    paletteHex = listOf("#111111", "#222222", "#333333"),
                    pendingSync = false,
                ),
            )

            val harness = TestHarness(
                scope = this,
                initialScenes = initialCached,
                baseUrlProvider = { baseUrl },
                generator = generator,
            )

            harness.coordinator.searchByTranscript("midnight jazz").join()

            val offlineNoMatch = harness.coordinator.snapshot.value.searchState
            assertTrue(offlineNoMatch is MoodBrowserSearchState.NoStrongMatch)
            assertTrue((offlineNoMatch as MoodBrowserSearchState.NoStrongMatch).isOffline)
            assertEquals("Server offline", harness.coordinator.snapshot.value.serverOfflineBanner)

            // 2. Confirm generation while backend is returning 503 (POST /api/v1/moods fails)
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"code":"DB_UNAVAILABLE"}"""))
            harness.coordinator.generateMoodFromTranscript("midnight jazz", fromBrowserSearch = true).join()
            harness.coordinator.awaitPendingFlush()

            // Applied to BLE bulbs, saved locally with pendingSync = true
            val offlineGenerated = harness.store.scenes.first { it.title == "Midnight Jazz" }
            assertTrue(offlineGenerated.pendingSync)
            assertEquals("Midnight Jazz", harness.activePalette.title)
            assertEquals(0f, harness.ringRotation, 1e-5f)

            // Drain search + failed POST from server request queue
            server.takeRequest()
            server.takeRequest()

            // 3. Refresh while POST still gets 503, GET /api/v1/moods returns [existingServerMoodId]:
            // pendingSync == true mood MUST survive refresh!
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"code":"DB_UNAVAILABLE"}"""))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "items": [{
                        "id": "$existingServerMoodId",
                        "title": "Sunset Reading",
                        "transcript": "warm cozy sunset reading",
                        "scene_description": "Amber glow",
                        "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                        "assignments": [
                          {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
                          {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
                          {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55}
                        ],
                        "use_count": 1
                      }]
                    }
                    """.trimIndent(),
                ),
            )
            harness.coordinator.syncWithBackend().join()
            assertTrue(harness.store.scenes.any { it.id == offlineGenerated.id && it.pendingSync })
            server.takeRequest() // failed POST (503)
            server.takeRequest() // GET /api/v1/moods (200)

            // 4. LAN recovers! Sync uploads pending mood via idempotent POST (201) + pulls GET /api/v1/moods
            // (which omits staleDeletedMoodId) -> pendingSync clears to false, zero duplicates, deleted mood removed!
            val uploadedJson = """
                {
                  "id": "${offlineGenerated.id}",
                  "title": "Midnight Jazz",
                  "transcript": "midnight jazz",
                  "scene_description": "Deep indigo and warm amber club glow.",
                  "palette_hex": ["#1E1B4B", "#F59E0B", "#7C3AED"],
                  "assignments": [
                    {"area": "Left", "hex": "#1E1B4B", "palette_index": 0, "brightness": 55},
                    {"area": "Center", "hex": "#F59E0B", "palette_index": 1, "brightness": 72},
                    {"area": "Right", "hex": "#7C3AED", "palette_index": 2, "brightness": 60}
                  ],
                  "use_count": 1
                }
            """.trimIndent()
            val keptServerJson = """
                {
                  "id": "$existingServerMoodId",
                  "title": "Sunset Reading",
                  "transcript": "warm cozy sunset reading",
                  "scene_description": "Amber glow",
                  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
                    {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
                    {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55}
                  ],
                  "use_count": 1
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(201).setBody(uploadedJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[$uploadedJson,$keptServerJson]}"""))

            harness.coordinator.syncWithBackend().join()

            val postReq = server.takeRequest()
            assertEquals("POST", postReq.method)
            assertEquals("/api/v1/moods", postReq.path)
            assertTrue(postReq.body.readUtf8().contains(offlineGenerated.id))

            val getReq = server.takeRequest()
            assertEquals("GET", getReq.method)
            assertTrue(getReq.path!!.startsWith("/api/v1/moods"))

            val finalScenes = harness.store.scenes
            assertEquals(2, finalScenes.size)
            assertEquals(listOf(offlineGenerated.id, existingServerMoodId), finalScenes.map { it.id })
            assertFalse(finalScenes.any { it.pendingSync })
            assertFalse(finalScenes.any { it.id == staleDeletedMoodId })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `tapping mood directly in Idle browse list applies to BLE resets ringRotation to 0f and keeps 12 4 8 markers`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val moodId = "44444444-4444-4444-8444-444444444444"
            val scene = MoodScene(
                id = moodId,
                title = "Cyberpunk Neon",
                paletteHex = listOf("#FF007F", "#00F5FF", "#7B2CBF", "#FF2A85"),
                wirePaletteHex = listOf("#FF007F", "#00F5FF", "#7B2CBF", "#FF2A85"),
                zoneAssignments = listOf(
                    ZoneAssignmentWire("Left", "#FF007F", 0, 85),
                    ZoneAssignmentWire("Center", "#00F5FF", 1, 90),
                    ZoneAssignmentWire("Right", "#7B2CBF", 2, 80),
                ),
                pendingSync = false,
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "id": "$moodId",
                      "title": "Cyberpunk Neon",
                      "transcript": "cyberpunk neon",
                      "scene_description": "Neon night",
                      "palette_hex": ["#FF007F", "#00F5FF", "#7B2CBF", "#FF2A85"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF007F", "palette_index": 0, "brightness": 85},
                        {"area": "Center", "hex": "#00F5FF", "palette_index": 1, "brightness": 90},
                        {"area": "Right", "hex": "#7B2CBF", "palette_index": 2, "brightness": 80}
                      ],
                      "use_count": 3
                    }
                    """.trimIndent(),
                ),
            )

            val harness = TestHarness(
                scope = this,
                initialScenes = listOf(scene),
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )

            harness.coordinator.applySavedMood(scene, fireUseTelemetry = true).join()

            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertEquals("Cyberpunk Neon", harness.activePalette.title)
            assertEquals(moodId, harness.coordinator.snapshot.value.activeMoodId)
            assertNull(harness.coordinator.snapshot.value.serverOfflineBanner)

            // 12 / 4 / 8 markers remain locked
            val byId = harness.profile.targets.associateBy { it.id }
            assertEquals(0.0f, byId.getValue(harness.leftId).pinnedPaletteOffset!!, 1e-5f)
            assertEquals(1f / 3f, byId.getValue(harness.centerId).pinnedPaletteOffset!!, 1e-5f)
            assertEquals(2f / 3f, byId.getValue(harness.rightId).pinnedPaletteOffset!!, 1e-5f)

            // /use updated useCount locally
            assertEquals(3, harness.store.scenes.first().useCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `ShowingMatches Generate new runs on-watch Gemini applies BLE resets ringRotation and collapses to Idle`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val matchId = "55555555-5555-4555-8555-555555555555"
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "query": "fresh forest",
                      "threshold": 0.68,
                      "matches": [{
                        "id": "$matchId",
                        "title": "Rainy Evening Chill",
                        "transcript": "rainy chill",
                        "scene_description": "Slate teal",
                        "palette_hex": ["#2B6CB0", "#4FD1C5", "#7F9CF5"],
                        "assignments": [
                          {"area": "Left", "hex": "#2B6CB0", "palette_index": 0, "brightness": 50},
                          {"area": "Center", "hex": "#4FD1C5", "palette_index": 1, "brightness": 58},
                          {"area": "Right", "hex": "#7F9CF5", "palette_index": 2, "brightness": 48}
                        ],
                        "similarity": 0.72,
                        "is_strong_match": true
                      }]
                    }
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(201).setBody(
                    """
                    {
                      "id": "${UUID.randomUUID()}",
                      "title": "Fresh Pine Forest",
                      "transcript": "fresh forest",
                      "scene_description": "Crisp evergreen canopy and sunlit moss.",
                      "palette_hex": ["#1B4332", "#52B788", "#D8F3DC"],
                      "assignments": [
                        {"area": "Left", "hex": "#1B4332", "palette_index": 0, "brightness": 78},
                        {"area": "Center", "hex": "#52B788", "palette_index": 1, "brightness": 88},
                        {"area": "Right", "hex": "#D8F3DC", "palette_index": 2, "brightness": 80}
                      ],
                      "use_count": 1
                    }
                    """.trimIndent(),
                ),
            )

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Fresh Pine Forest",
                        sceneDescription = "Crisp evergreen canopy and sunlit moss.",
                        paletteHex = listOf("#1B4332", "#52B788", "#D8F3DC"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#1B4332", 78),
                            GeneratedAreaAssignment("Center", 1, "#52B788", 88),
                            GeneratedAreaAssignment("Right", 2, "#D8F3DC", 80),
                        ),
                    ),
                )
            }

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                generator = generator,
            )

            harness.coordinator.searchByTranscript("fresh forest").join()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.ShowingMatches)

            // User taps "+ Generate new" from ShowingMatches
            harness.coordinator.generateMoodFromTranscript("fresh forest", fromBrowserSearch = true).join()
            harness.coordinator.awaitPendingFlush()

            assertEquals(listOf("fresh forest"), generator.invokedTranscripts)
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertTrue(harness.coordinator.snapshot.value.searchState.isSpeechButtonVisible)
            assertEquals("Fresh Pine Forest", harness.activePalette.title)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertFalse(harness.store.scenes.first().pendingSync)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `search timeout exceeds ceiling transitions cleanly to NoStrongMatch offline without crashing`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"query":"slow","threshold":0.68,"matches":[]}""")
                    .setBodyDelay(2_000L, TimeUnit.MILLISECONDS),
            )
            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                readTimeoutMs = 150L,
                voiceSearchCeilingMs = 300L,
            )
            harness.coordinator.searchByTranscript("slow ocean").join()

            val state = harness.coordinator.snapshot.value.searchState
            assertTrue(state is MoodBrowserSearchState.NoStrongMatch)
            assertTrue((state as MoodBrowserSearchState.NoStrongMatch).isOffline)
            assertEquals("Server offline", harness.coordinator.snapshot.value.serverOfflineBanner)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `PaletteScreen generation while offline persists pendingSync true and idempotent retry produces zero duplicates`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            // 1. Offline during initial PaletteScreen generation (503 on POST)
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"code":"DB_UNAVAILABLE"}"""))

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Warm Amber Evening",
                        sceneDescription = "Warm amber and soft gold.",
                        paletteHex = listOf("#FF8C42", "#FFB563", "#D9480F"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#FF8C42", 70),
                            GeneratedAreaAssignment("Center", 1, "#FFB563", 82),
                            GeneratedAreaAssignment("Right", 2, "#D9480F", 68),
                        ),
                    ),
                )
            }

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                generator = generator,
            )

            // Generate from PaletteScreen (fromBrowserSearch = false)
            harness.coordinator.generateMoodFromTranscript("warm amber evening", fromBrowserSearch = false).join()
            harness.coordinator.awaitPendingFlush()
            server.takeRequest() // failed 503 POST

            val saved = harness.store.scenes.single()
            assertTrue(saved.pendingSync)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertEquals(listOf(harness.rightId, harness.leftId, harness.centerId), harness.profile.targets.map { it.id })

            // 2. Retry flush returns 200 OK (simulating server already committed an earlier attempt whose ACK dropped)
            val ackJson = """
                {
                  "id": "${saved.id}",
                  "title": "Warm Amber Evening",
                  "transcript": "warm amber evening",
                  "scene_description": "Warm amber and soft gold.",
                  "palette_hex": ["#FF8C42", "#FFB563", "#D9480F"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 70},
                    {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 82},
                    {"area": "Right", "hex": "#D9480F", "palette_index": 2, "brightness": 68}
                  ],
                  "use_count": 1
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(ackJson))

            harness.coordinator.flushPendingNow()
            server.takeRequest()

            assertEquals(1, harness.store.scenes.size)
            assertFalse(harness.store.scenes.single().pendingSync)
            assertEquals(saved.id, harness.store.scenes.single().id)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `tapping offline pending mood while still offline skips redundant markMoodUsed call after flush fails`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val pendingId = "77777777-7777-4777-8777-777777777777"
            val pendingScene = MoodScene(
                id = pendingId,
                title = "Pending Offline Mood",
                paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
                wirePaletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
                zoneAssignments = listOf(
                    ZoneAssignmentWire("Left", "#FF8C42", 0, 75),
                    ZoneAssignmentWire("Center", "#FFB563", 1, 85),
                    ZoneAssignmentWire("Right", "#3D2B56", 2, 55),
                ),
                pendingSync = true,
            )
            // Only ONE 503 response enqueued; if markMoodUsed were also called, requestCount would be 2 or hang on MockWebServer.
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"code":"DB_UNAVAILABLE"}"""))

            val harness = TestHarness(
                scope = this,
                initialScenes = listOf(pendingScene),
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )
            harness.coordinator.applySavedMood(pendingScene, fireUseTelemetry = true).join()

            assertEquals(1, server.requestCount)
            val onlyReq = server.takeRequest()
            assertEquals("/api/v1/moods", onlyReq.path)
            assertTrue(harness.store.scenes.single().pendingSync)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertEquals(pendingId, harness.coordinator.snapshot.value.activeMoodId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `BLE controller failure during generation does not block local save or backend outbox flush`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(201).setBody(
                    """
                    {
                      "id": "${UUID.randomUUID()}",
                      "title": "Forest Canopy",
                      "transcript": "forest canopy",
                      "scene_description": "Deep moss green and dappled sunlight.",
                      "palette_hex": ["#1B4332", "#52B788", "#D8F3DC"],
                      "assignments": [
                        {"area": "Left", "hex": "#1B4332", "palette_index": 0, "brightness": 75},
                        {"area": "Center", "hex": "#52B788", "palette_index": 1, "brightness": 85},
                        {"area": "Right", "hex": "#D8F3DC", "palette_index": 2, "brightness": 70}
                      ],
                      "use_count": 1
                    }
                    """.trimIndent(),
                ),
            )

            val failingController = object : LightController {
                override val states: StateFlow<Map<String, LightState>> = MutableStateFlow(emptyMap())
                override val connectionStates: StateFlow<Map<String, com.vectorglow.data.model.ConnectionStatus>> =
                    MutableStateFlow(emptyMap())
                override suspend fun setState(targetId: String, state: LightState) {}
                override suspend fun setPower(targetId: String, on: Boolean) {}
                override suspend fun setBrightness(targetId: String, brightness: Float) {}
                override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) {}
                override suspend fun setColorTemp(targetId: String, mirek: Int) {}
                override suspend fun applyScene(scene: MoodScene) {
                    error("Simulated GATT disconnect")
                }
                override suspend fun pulseIdentify(targetId: String) {}
                override suspend fun disconnectAll() {}
            }

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Forest Canopy",
                        sceneDescription = "Deep moss green and dappled sunlight.",
                        paletteHex = listOf("#1B4332", "#52B788", "#D8F3DC"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#1B4332", 75),
                            GeneratedAreaAssignment("Center", 1, "#52B788", 85),
                            GeneratedAreaAssignment("Right", 2, "#D8F3DC", 70),
                        ),
                    ),
                )
            }

            val store = FakeMoodSceneStore()
            val profile = AnchorProfile(
                id = AnchorId.COUCH,
                targets = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH).targets,
            )
            val client = LanMoodClient(
                networkBinder = DirectWifiNetworkBinder(),
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "" },
            )
            val coordinator = MoodBrowserCoordinator(
                scope = this,
                store = store,
                backendClient = client,
                moodGenerator = generator,
                profileProvider = { profile },
                controllerProvider = { failingController },
            )

            coordinator.generateMoodFromTranscript("forest canopy", fromBrowserSearch = true).join()
            coordinator.awaitPendingFlush()

            assertEquals(MoodGenerationPhase.APPLIED, coordinator.snapshot.value.generationPhase)
            assertTrue(coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertEquals("Forest Canopy", store.scenes.single().title)
            assertFalse(store.scenes.single().pendingSync)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `onLeftBrowserPage cancels search and sync handles without aborting active background outbox flush`() = runBlocking(Dispatchers.Default) {
        val pendingId = "aaaaaaaa-1111-4111-8111-111111111111"
        val pendingScene = MoodScene(
            id = pendingId,
            title = "Evening Mist",
            paletteHex = listOf("#1E293B", "#38BDF8", "#818CF8"),
            wirePaletteHex = listOf("#1E293B", "#38BDF8", "#818CF8"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#1E293B", 0, 70),
                ZoneAssignmentWire("Center", "#38BDF8", 1, 80),
                ZoneAssignmentWire("Right", "#818CF8", 2, 65),
            ),
            pendingSync = true,
        )

        val flushStarted = CountDownLatch(1)
        val allowFlushToFinish = CountDownLatch(1)
        val searchStarted = CountDownLatch(1)
        val syncStarted = CountDownLatch(1)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/moods" -> {
                        if (request.method == "POST") {
                            flushStarted.countDown()
                            allowFlushToFinish.await(5, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(201).setBody(
                                """
                                {
                                  "id": "$pendingId",
                                  "title": "Evening Mist",
                                  "transcript": "evening mist",
                                  "scene_description": "Cool twilight slate and sky blue.",
                                  "palette_hex": ["#1E293B", "#38BDF8", "#818CF8"],
                                  "assignments": [
                                    {"area": "Left", "hex": "#1E293B", "palette_index": 0, "brightness": 70},
                                    {"area": "Center", "hex": "#38BDF8", "palette_index": 1, "brightness": 80},
                                    {"area": "Right", "hex": "#818CF8", "palette_index": 2, "brightness": 65}
                                  ],
                                  "use_count": 1
                                }
                                """.trimIndent(),
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"items":[]}""")
                        }
                    }
                    "/api/v1/moods/search" -> {
                        searchStarted.countDown()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"query":"mist","threshold":0.68,"matches":[]}""")
                            .setBodyDelay(5, TimeUnit.SECONDS)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val nextHandleId = AtomicInteger(0)
            val releasedIds = ConcurrentHashMap.newKeySet<Int>()
            val releaseAllCalled = AtomicBoolean(false)
            val binder = object : WifiNetworkBinder {
                override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle {
                    val id = nextHandleId.incrementAndGet()
                    if (id == 3) {
                        syncStarted.countDown()
                        try {
                            delay(5_000L)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            releasedIds.add(id)
                            throw e
                        }
                    }
                    return WifiNetworkHandle(
                        socketFactory = SocketFactory.getDefault(),
                        dns = Dns.SYSTEM,
                        release = { releasedIds.add(id) },
                    )
                }

                override fun releaseAll() {
                    releaseAllCalled.set(true)
                    // Simulate tearing down all active handles if releaseAll() were erroneously called
                    for (id in 1..nextHandleId.get()) {
                        releasedIds.add(id)
                    }
                }
            }

            val profile = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val store = FakeMoodSceneStore(listOf(pendingScene))
            val client = LanMoodClient(
                networkBinder = binder,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "" },
                ioDispatcher = Dispatchers.IO,
                readTimeoutMs = 5_000L,
                voiceSearchCeilingMs = 5_000L,
            )
            val coordinator = MoodBrowserCoordinator(
                scope = this,
                store = store,
                backendClient = client,
                profileProvider = { profile },
                controllerProvider = { SimulatedLightController() },
            )

            // 1. Start background outbox flush holding handle #1 mid-POST
            val flushJob = coordinator.launchFlushPending()
            assertTrue("Flush POST did not start in time", flushStarted.await(3, TimeUnit.SECONDS))

            // 2. Start in-flight browser voice search holding handle #2
            val searchJob = coordinator.searchByTranscript("mist")
            assertTrue("Search POST did not start in time", searchStarted.await(3, TimeUnit.SECONDS))

            // 3. Swipe off MoodBrowserScreen -> cancels searchJob (releases handle #2),
            // MUST NOT invoke releaseAll() or release handle #1!
            coordinator.onLeftBrowserPage()
            searchJob.join()

            assertFalse("onLeftBrowserPage must not call releaseAll()", releaseAllCalled.get())
            assertTrue("Cancelled search handle #2 must be released", 2 in releasedIds)
            assertFalse("Active flush handle #1 must remain bound while uploading", 1 in releasedIds)
            assertTrue(coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertNull(coordinator.snapshot.value.serverOfflineBanner)

            // 4. Let background flush complete -> marks pendingSync = false and releases handle #1 cleanly
            allowFlushToFinish.countDown()
            flushJob.join()
            assertFalse(store.scenes.single().pendingSync)
            assertTrue("Completed flush handle #1 must be released in finally", 1 in releasedIds)

            // 5. Verify syncJob cancellation on leaving browser page also releases sync handle (#3) via invokeOnCancellation
            val syncJob = coordinator.syncWithBackend()
            assertTrue("Sync did not enter acquireWifiNetwork in time", syncStarted.await(3, TimeUnit.SECONDS))
            coordinator.onLeftBrowserPage()
            syncJob.join()
            assertTrue("Cancelled sync handle #3 must be released", 3 in releasedIds)
            assertFalse(coordinator.snapshot.value.isSyncing)
        } finally {
            allowFlushToFinish.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `rotary guard blocks PaletteScreen ring rotation and BLE updates on MoodBrowserScreen and rotates cleanly on PaletteScreen`() {
        // Off PaletteScreen (e.g. MoodBrowserScreen active): UI rotary helper returns null (consumed=false)
        assertNull(
            PaletteRotaryPolicy.rotaryDeltaOrNull(
                isPageActive = false,
                verticalScrollPixels = 225f,
                horizontalScrollPixels = 90f,
            ),
        )

        // ViewModel rotary guard rejects all non-Palette pages so ringRotation & BLE writes never fire
        val nonPalettePages = listOf(
            VectorGlowViewModel.PAGE_AIMING,
            VectorGlowViewModel.PAGE_MOOD_BROWSER,
            VectorGlowViewModel.PAGE_BULB_MAPPER,
            VectorGlowViewModel.PAGE_CALIBRATION,
            VectorGlowViewModel.PAGE_ANIMATION,
        )
        for (page in nonPalettePages) {
            assertNull(
                "Expected rotary rotation blocked on page $page",
                PaletteRotaryPolicy.computeNextRotation(
                    activePage = page,
                    currentOffset = 0.25f,
                    deltaFraction = 0.15f,
                    stopCount = 3,
                    lastStopIndex = 0,
                ),
            )
        }

        // On PaletteScreen: vertical scroll takes precedence, falls back to horizontal scroll
        assertEquals(
            0.25f,
            PaletteRotaryPolicy.rotaryDeltaOrNull(
                isPageActive = true,
                verticalScrollPixels = 225f,
                horizontalScrollPixels = 90f,
            )!!,
            1e-5f,
        )
        assertEquals(
            0.10f,
            PaletteRotaryPolicy.rotaryDeltaOrNull(
                isPageActive = true,
                verticalScrollPixels = 0f,
                horizontalScrollPixels = 90f,
            )!!,
            1e-5f,
        )

        // ViewModel rotation step wraps [0, 1) and detects stop detent crossings
        val step1 = PaletteRotaryPolicy.computeNextRotation(
            activePage = VectorGlowViewModel.PAGE_PALETTE,
            currentOffset = 0.25f,
            deltaFraction = 0.15f,
            stopCount = 3,
            lastStopIndex = 0,
        )
        assertNotNull(step1)
        assertEquals(0.40f, step1!!.nextOffset, 1e-5f)
        assertEquals(1, step1.nextStopIndex)
        assertTrue(step1.triggerDetent)

        // Wrapping across 1.0 -> 0.05
        val wrapped = PaletteRotaryPolicy.computeNextRotation(
            activePage = VectorGlowViewModel.PAGE_PALETTE,
            currentOffset = 0.90f,
            deltaFraction = 0.15f,
            stopCount = 3,
            lastStopIndex = 2,
        )!!
        assertEquals(0.05f, wrapped.nextOffset, 1e-5f)
        assertEquals(0, wrapped.nextStopIndex)
        assertTrue(wrapped.triggerDetent)
    }

    @Test
    fun `two-tier search with strong match keeps secondary 0_61 to 0_67 matches up to 5 descending and excludes 0_60 and below`() = runBlocking {
        assertEquals(0.61, MoodBrowserCoordinator.MIN_DISPLAY_SIMILARITY, 1e-6)
        val server = MockWebServer()
        server.start()
        try {
            fun matchJson(id: String, title: String, similarity: Double, isStrong: Boolean) = """
                {
                  "id": "$id",
                  "title": "$title",
                  "transcript": "$title",
                  "scene_description": "$title desc",
                  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
                    {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
                    {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55}
                  ],
                  "use_count": 1,
                  "similarity": $similarity,
                  "is_strong_match": $isStrong
                }
            """.trimIndent()

            // Intentionally unsorted + 7 candidates: 2 strong (>=0.68), 4 secondary (>=0.61), 1 below (0.59 <= 0.60).
            val body = """
                {
                  "query": "warm evening",
                  "threshold": 0.68,
                  "matches": [
                    ${matchJson("id-sec-low", "Secondary 0.61", 0.61, false)},
                    ${matchJson("id-sec-high", "Secondary 0.66", 0.66, false)},
                    ${matchJson("id-below", "Below 0.59", 0.59, false)},
                    ${matchJson("id-strong-1", "Strong 0.89", 0.89, true)},
                    ${matchJson("id-sec-mid", "Secondary 0.64", 0.64, false)},
                    ${matchJson("id-strong-2", "Strong 0.72", 0.72, true)},
                    ${matchJson("id-sec-sixth", "Secondary 0.62", 0.62, false)}
                  ]
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )
            harness.coordinator.searchByTranscript("warm evening").join()

            val state = harness.coordinator.snapshot.value.searchState
            assertTrue(state is MoodBrowserSearchState.ShowingMatches)
            state as MoodBrowserSearchState.ShowingMatches
            assertEquals(
                listOf("id-strong-1", "id-strong-2", "id-sec-high", "id-sec-mid", "id-sec-sixth"),
                state.matches.map { it.scene.id },
            )
            assertFalse(state.matches.any { it.scene.id == "id-below" })
            assertFalse(state.matches.any { it.scene.id == "id-sec-low" }) // trimmed by top 5 limit
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `two-tier search with zero strong matches keeps 0_61 plus fallback matches in NoStrongMatch and supports Create mood and cancel`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val responseBody = """
                {
                  "query": "amber twilight",
                  "threshold": 0.68,
                  "matches": [
                    {
                      "id": "fb-below",
                      "title": "Weak 0.59",
                      "transcript": "weak",
                      "scene_description": "Weak",
                      "palette_hex": ["#112233", "#445566", "#778899"],
                      "assignments": [
                        {"area": "Left", "hex": "#112233", "palette_index": 0, "brightness": 50},
                        {"area": "Center", "hex": "#445566", "palette_index": 1, "brightness": 55},
                        {"area": "Right", "hex": "#778899", "palette_index": 2, "brightness": 60}
                      ],
                      "similarity": 0.59,
                      "is_strong_match": false
                    },
                    {
                      "id": "fb-62",
                      "title": "Fallback 0.62",
                      "transcript": "fallback 62",
                      "scene_description": "Warm dusk",
                      "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 70},
                        {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 75},
                        {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 60}
                      ],
                      "similarity": 0.62,
                      "is_strong_match": false
                    },
                    {
                      "id": "fb-66",
                      "title": "Fallback 0.66",
                      "transcript": "fallback 66",
                      "scene_description": "Twilight amber",
                      "palette_hex": ["#E07A5F", "#F2CC8F", "#3D405B"],
                      "assignments": [
                        {"area": "Left", "hex": "#E07A5F", "palette_index": 0, "brightness": 75},
                        {"area": "Center", "hex": "#F2CC8F", "palette_index": 1, "brightness": 80},
                        {"area": "Right", "hex": "#3D405B", "palette_index": 2, "brightness": 65}
                      ],
                      "similarity": 0.66,
                      "is_strong_match": false
                    }
                  ]
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))
            server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))
            server.enqueue(
                MockResponse().setResponseCode(201).setBody(
                    """
                    {
                      "id": "${UUID.randomUUID()}",
                      "title": "Amber Twilight",
                      "transcript": "amber twilight",
                      "scene_description": "Created twilight mood",
                      "palette_hex": ["#FF9F1C", "#FFBF69", "#2EC4B6"],
                      "assignments": [
                        {"area": "Left", "hex": "#FF9F1C", "palette_index": 0, "brightness": 80},
                        {"area": "Center", "hex": "#FFBF69", "palette_index": 1, "brightness": 85},
                        {"area": "Right", "hex": "#2EC4B6", "palette_index": 2, "brightness": 70}
                      ],
                      "use_count": 1
                    }
                    """.trimIndent(),
                ),
            )

            val generator = ScriptedMoodGenerator {
                Result.success(
                    GeneratedMood(
                        title = "Amber Twilight",
                        sceneDescription = "Created twilight mood",
                        paletteHex = listOf("#FF9F1C", "#FFBF69", "#2EC4B6"),
                        assignments = listOf(
                            GeneratedAreaAssignment("Left", 0, "#FF9F1C", 80),
                            GeneratedAreaAssignment("Center", 1, "#FFBF69", 85),
                            GeneratedAreaAssignment("Right", 2, "#2EC4B6", 70),
                        ),
                    ),
                )
            }

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                generator = generator,
            )
            val initialLights = harness.controller.states.value

            // 1. Search -> NoStrongMatch carrying >= 0.61 fallback matches descending, excluding <= 0.60
            harness.coordinator.searchByTranscript("amber twilight").join()
            val state = harness.coordinator.snapshot.value.searchState
            assertTrue(state is MoodBrowserSearchState.NoStrongMatch)
            state as MoodBrowserSearchState.NoStrongMatch
            assertFalse(state.isOffline)
            assertEquals(listOf("fb-66", "fb-62"), state.fallbackMatches.map { it.scene.id })
            assertEquals(initialLights, harness.controller.states.value)

            // 2. Cancel via Back / onCancelSearch -> exits to Idle without touching lights or generator
            harness.coordinator.cancelSearch()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertEquals(initialLights, harness.controller.states.value)
            assertTrue(generator.invokedTranscripts.isEmpty())

            // 3. Search again -> tap "Create mood" -> generates & applies mood and exits to Idle
            harness.coordinator.searchByTranscript("amber twilight").join()
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.NoStrongMatch)
            harness.coordinator.generateMoodFromTranscript("amber twilight", fromBrowserSearch = true).join()
            harness.coordinator.awaitPendingFlush()

            assertEquals(listOf("amber twilight"), generator.invokedTranscripts)
            assertTrue(harness.coordinator.snapshot.value.searchState is MoodBrowserSearchState.Idle)
            assertEquals("Amber Twilight", harness.activePalette.title)
            assertEquals(0f, harness.ringRotation, 1e-5f)
            assertFalse(harness.store.scenes.first().pendingSync)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `tapping older mood updates usage metadata and syncs without moving it to index 0`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            fun serverMoodJson(
                id: String,
                title: String,
                createdAt: String,
                lastUsedAt: String,
                useCount: Int,
            ) = """
                {
                  "id": "$id",
                  "title": "$title",
                  "transcript": "$title",
                  "scene_description": "$title desc",
                  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
                    {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
                    {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55}
                  ],
                  "use_count": $useCount,
                  "created_at": "$createdAt",
                  "last_used_at": "$lastUsedAt"
                }
            """.trimIndent()

            val mNewId = "11111111-1111-4111-8111-111111111111"
            val mTieAId = "22222222-2222-4222-8222-222222222222"
            val mTieBId = "33333333-3333-4333-8333-333333333333"
            val mOldId = "44444444-4444-4444-8444-444444444444"

            val mNewest = serverMoodJson(mNewId, "Zeta Newest", "2026-12-10T14:00:00Z", "2026-12-10T14:00:00Z", 1)
            val mTieAlpha = serverMoodJson(mTieAId, "Alpha Tie", "2026-12-10T12:00:00Z", "2026-12-10T12:00:00Z", 1)
            val mTieBeta = serverMoodJson(mTieBId, "Beta Tie", "2026-12-10T12:00:00Z", "2026-12-10T12:00:00Z", 1)
            val mOldest = serverMoodJson(mOldId, "Older Mood", "2026-12-10T09:00:00Z", "2026-12-10T09:00:00Z", 1)
            val mOldestUsed = serverMoodJson(mOldId, "Older Mood", "2026-12-10T09:00:00Z", "2026-12-10T19:30:00Z", 2)

            // 1. Initial GET /api/v1/moods
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"items":[$mNewest,$mTieBeta,$mTieAlpha,$mOldest]}"""),
            )
            // 2. POST /api/v1/moods/<mOldId>/use
            server.enqueue(MockResponse().setResponseCode(200).setBody(mOldestUsed))
            // 3. Re-entry GET /api/v1/moods where backend puts mOldId FIRST due to last_used_at DESC
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"items":[$mOldestUsed,$mNewest,$mTieBeta,$mTieAlpha]}"""),
            )

            val harness = TestHarness(
                scope = this,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
            )

            harness.coordinator.syncWithBackend().join()
            server.takeRequest() // initial GET /api/v1/moods
            val expectedOrder = listOf(mNewId, mTieAId, mTieBId, mOldId)
            assertEquals(expectedOrder, harness.store.scenes.map { it.id })
            assertTrue(harness.store.scenes.first().effectiveCreatedAtMs() > harness.store.scenes.last().effectiveCreatedAtMs())

            // Tap older mood at index 3 (not index 0)
            val olderScene = harness.store.scenes[3]
            harness.coordinator.applySavedMood(olderScene, fireUseTelemetry = true).join()
            val useReq = server.takeRequest()
            assertEquals("POST", useReq.method)
            assertEquals("/api/v1/moods/$mOldId/use", useReq.path)

            assertEquals(mOldId, harness.coordinator.snapshot.value.activeMoodId)
            assertEquals(expectedOrder, harness.store.scenes.map { it.id })
            assertEquals(3, harness.store.scenes.indexOfFirst { it.id == mOldId })
            assertEquals(2, harness.store.scenes[3].useCount)

            // Subsequent sync returning mOldId first from backend must STILL keep mOldId at index 3
            harness.coordinator.syncWithBackend().join()
            assertEquals(expectedOrder, harness.store.scenes.map { it.id })
            assertEquals(3, harness.store.scenes.indexOfFirst { it.id == mOldId })
        } finally {
            server.shutdown()
        }
    }
}
