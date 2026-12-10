package com.vectorglow.data.remote

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightAssignment
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.ZoneAssignmentWire
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanMoodClientTest {

    private val couchProfile = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)

    @Test
    fun `lan client timeout budgets match spec and release wifi network callback on success error and timeout`(): Unit = runBlocking {
        assertEquals(4_000L, LanMoodClient.WIFI_ACQUIRE_TIMEOUT_MS)
        assertEquals(3_000L, LanMoodClient.CONNECT_TIMEOUT_MS)
        assertEquals(5_000L, LanMoodClient.READ_TIMEOUT_MS)
        assertEquals(8_000L, LanMoodClient.VOICE_SEARCH_CEILING_MS)

        val server = MockWebServer()
        server.start()
        try {
            val acquired = AtomicInteger(0)
            val released = AtomicInteger(0)
            val binder = object : WifiNetworkBinder {
                override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle {
                    acquired.incrementAndGet()
                    return WifiNetworkHandle(
                        socketFactory = SocketFactory.getDefault(),
                        dns = Dns.SYSTEM,
                        release = { released.incrementAndGet() },
                    )
                }
            }

            val client = LanMoodClient(
                networkBinder = binder,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "lan-key-123" },
                readTimeoutMs = 180L,
                voiceSearchCeilingMs = 450L,
            )

            // 1. Success response releases Wi-Fi handle cleanly
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"items":[]}"""),
            )
            val listRes = client.listMoods(couchProfile)
            assertTrue(listRes is LanResult.Success)
            assertEquals(1, acquired.get())
            assertEquals(1, released.get())
            assertEquals("lan-key-123", server.takeRequest().getHeader("X-API-Key"))

            // 2. HTTP 503 EMBEDDING_UNAVAILABLE maps to HttpFailure and still releases handle
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"code":"EMBEDDING_UNAVAILABLE","detail":"Gemini timeout"}"""),
            )
            val errRes = client.searchMoods("cozy reading", couchProfile)
            assertTrue(errRes is LanResult.HttpFailure)
            errRes as LanResult.HttpFailure
            assertEquals(503, errRes.statusCode)
            assertEquals("EMBEDDING_UNAVAILABLE", errRes.code)
            assertEquals(2, acquired.get())
            assertEquals(2, released.get())
            server.takeRequest()

            // 3. Slow search exceeding voiceSearchCeilingMs aborts into Offline(isTimeout=true) and releases handle
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"query":"slow","threshold":0.68,"matches":[]}""")
                    .setBodyDelay(2_000L, TimeUnit.MILLISECONDS),
            )
            val slowRes = client.searchMoods("slow search", couchProfile)
            assertTrue(slowRes is LanResult.Offline)
            assertTrue((slowRes as LanResult.Offline).isTimeout)
            assertEquals(3, acquired.get())
            assertEquals(3, released.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `wifi acquire timeout returns Offline and coroutine cancellation still invokes release`(): Unit = runBlocking {
        val unavailableBinder = object : WifiNetworkBinder {
            override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle? {
                assertEquals(LanMoodClient.WIFI_ACQUIRE_TIMEOUT_MS, timeoutMs)
                return null
            }
        }
        val offlineClient = LanMoodClient(
            networkBinder = unavailableBinder,
            baseUrlProvider = { "http://192.168.1.100:8000" },
            apiKeyProvider = { "" },
        )
        val noWifi = offlineClient.searchMoods("sunset", couchProfile)
        assertTrue(noWifi is LanResult.Offline)
        assertTrue((noWifi as LanResult.Offline).isTimeout)

        // Coroutine cancellation while HTTP request is in flight must still release Wi-Fi handle.
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"items":[]}""")
                    .setBodyDelay(3_000L, TimeUnit.MILLISECONDS),
            )
            val releasedOnCancel = AtomicInteger(0)
            val cancelBinder = object : WifiNetworkBinder {
                override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle =
                    WifiNetworkHandle(
                        socketFactory = SocketFactory.getDefault(),
                        dns = Dns.SYSTEM,
                        release = { releasedOnCancel.incrementAndGet() },
                    )
            }
            val client = LanMoodClient(
                networkBinder = cancelBinder,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "" },
            )
            val job = async {
                client.listMoods(couchProfile)
            }
            delay(80L)
            job.cancel(CancellationException("User left screen"))
            runCatching { job.await() }
            assertEquals(1, releasedOnCancel.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `createMood sends exact Stage 2 snake_case wire payload and handles 201 and 200 idempotently`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val clientId = UUID.randomUUID().toString()
            val scene = MoodScene(
                id = clientId,
                title = "Midsummer in Sweden",
                paletteHex = listOf("#2E8B57", "#FFD700", "#87CEEB", "#FF69B4"),
                assignments = listOf(
                    LightAssignment(couchProfile.targets[0].id, "left", "#2E8B57", 0.88f, true),
                    LightAssignment(couchProfile.targets[1].id, "center", "#FFD700", 0.95f, true),
                    LightAssignment(couchProfile.targets[2].id, "right", "#87CEEB", 0.84f, true),
                ),
                anchorProfile = AnchorId.COUCH,
                transcript = "midsummer in Sweden",
                sceneDescription = "Nordic summer sky over sunlit meadow.",
                wirePaletteHex = listOf("#2E8B57", "#FFD700", "#FF69B4", "#87CEEB"),
                zoneAssignments = listOf(
                    ZoneAssignmentWire("Left", "#2E8B57", paletteIndex = 0, brightness = 88),
                    ZoneAssignmentWire("Center", "#FFD700", paletteIndex = 1, brightness = 95),
                    ZoneAssignmentWire("Right", "#87CEEB", paletteIndex = 3, brightness = 84),
                ),
                pendingSync = true,
            )

            val responseJson = """
                {
                  "id": "$clientId",
                  "title": "Midsummer in Sweden",
                  "transcript": "midsummer in Sweden",
                  "scene_description": "Nordic summer sky over sunlit meadow.",
                  "palette_hex": ["#2E8B57", "#FFD700", "#FF69B4", "#87CEEB"],
                  "assignments": [
                    {"area": "Left", "hex": "#2E8B57", "palette_index": 0, "brightness": 88},
                    {"area": "Center", "hex": "#FFD700", "palette_index": 1, "brightness": 95},
                    {"area": "Right", "hex": "#87CEEB", "palette_index": 3, "brightness": 84}
                  ],
                  "embedding_model": "gemini-embedding-001",
                  "use_count": 1,
                  "created_at": "2026-12-10T10:00:00Z",
                  "last_used_at": "2026-12-10T10:00:00Z"
                }
            """.trimIndent()

            server.enqueue(MockResponse().setResponseCode(201).setBody(responseJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(responseJson))

            val client = LanMoodClient(
                networkBinder = DirectWifiNetworkBinder(),
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "" },
            )

            val first = client.createMood(scene, couchProfile)
            assertTrue(first is LanResult.Success)
            assertEquals(201, (first as LanResult.Success).statusCode)
            assertFalse(first.value.pendingSync)
            assertEquals(clientId, first.value.id)

            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/api/v1/moods", req.path)
            assertEquals(null, req.getHeader("X-API-Key"))

            val reqBody = JSONObject(req.body.readUtf8())
            assertEquals(clientId, reqBody.getString("id"))
            assertEquals("Midsummer in Sweden", reqBody.getString("title"))
            assertEquals("midsummer in Sweden", reqBody.getString("transcript"))
            assertEquals("Nordic summer sky over sunlit meadow.", reqBody.getString("scene_description"))
            val wirePalette = reqBody.getJSONArray("palette_hex")
            assertEquals(4, wirePalette.length())
            assertEquals("#FF69B4", wirePalette.getString(2))
            assertEquals("#87CEEB", wirePalette.getString(3))

            val wireAssignments = reqBody.getJSONArray("assignments")
            assertEquals(3, wireAssignments.length())
            val rightObj = wireAssignments.getJSONObject(2)
            assertEquals("Right", rightObj.getString("area"))
            assertEquals("#87CEEB", rightObj.getString("hex"))
            assertEquals(3, rightObj.getInt("palette_index"))
            assertEquals(84, rightObj.getInt("brightness"))
            assertFalse(rightObj.has("paletteIndex"))
            assertFalse(rightObj.has("hue_light_id"))

            // Idempotent duplicate returning 200 OK also succeeds
            val second = client.createMood(scene, couchProfile)
            assertTrue(second is LanResult.Success)
            assertEquals(200, (second as LanResult.Success).statusCode)
            server.takeRequest()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `syncPendingAndFetch acquires wifi once for outbox upload and list fetch and strictly releases`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val acquired = AtomicInteger(0)
            val released = AtomicInteger(0)
            val binder = object : WifiNetworkBinder {
                override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle {
                    acquired.incrementAndGet()
                    return WifiNetworkHandle(
                        socketFactory = SocketFactory.getDefault(),
                        dns = Dns.SYSTEM,
                        release = { released.incrementAndGet() },
                    )
                }
            }

            val pendingId = UUID.randomUUID().toString()
            val pendingScene = MoodScene(
                id = pendingId,
                title = "Offline Neon",
                paletteHex = listOf("#FF007F", "#00F5FF", "#7B2CBF"),
                assignments = emptyList(),
                anchorProfile = AnchorId.COUCH,
                transcript = "neon party",
                sceneDescription = "Electric magenta and cyan glow.",
                wirePaletteHex = listOf("#FF007F", "#00F5FF", "#7B2CBF"),
                zoneAssignments = listOf(
                    ZoneAssignmentWire("Left", "#FF007F", 0, 85),
                    ZoneAssignmentWire("Center", "#00F5FF", 1, 90),
                    ZoneAssignmentWire("Right", "#7B2CBF", 2, 80),
                ),
                pendingSync = true,
            )

            val createdJson = """
                {
                  "id": "$pendingId",
                  "title": "Offline Neon",
                  "transcript": "neon party",
                  "scene_description": "Electric magenta and cyan glow.",
                  "palette_hex": ["#FF007F", "#00F5FF", "#7B2CBF"],
                  "assignments": [
                    {"area": "Left", "hex": "#FF007F", "palette_index": 0, "brightness": 85},
                    {"area": "Center", "hex": "#00F5FF", "palette_index": 1, "brightness": 90},
                    {"area": "Right", "hex": "#7B2CBF", "palette_index": 2, "brightness": 80}
                  ],
                  "use_count": 1
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(201).setBody(createdJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[$createdJson]}"""))

            val client = LanMoodClient(
                networkBinder = binder,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "" },
            )
            val batch = client.syncPendingAndFetch(listOf(pendingScene), couchProfile)
            assertEquals(1, acquired.get())
            assertEquals(1, released.get())
            assertTrue(pendingId in batch.syncedByClientId)
            assertTrue(batch.serverScenesResult is LanResult.Success)
            assertEquals(listOf(pendingId), (batch.serverScenesResult as LanResult.Success).value.map { it.id })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `toCreatePayload normalizes legacy 2-stop scene without zoneAssignments into valid 3-stop backend schema`() {
        val legacy = MoodScene(
            title = "  Legacy Warmth  ",
            paletteHex = listOf("#ff8c42", "#ffb563"),
            assignments = listOf(
                LightAssignment("MAC_L", "left", "#ff8c42", 0.75f, true),
                LightAssignment("MAC_R", "right", "#ffb563", 0.60f, true),
            ),
            transcript = null,
            sceneDescription = null,
        )

        val wire = MoodWireMapper.toCreatePayload(legacy)
        assertEquals("Legacy Warmth", wire.title)
        assertEquals("Legacy Warmth", wire.transcript)
        assertEquals("Legacy Warmth", wire.sceneDescription)
        assertEquals(listOf("#FF8C42", "#FFB563", "#FFB563"), wire.paletteHex)
        assertEquals(2, wire.assignments.size)
        assertEquals("Left", wire.assignments[0].area)
        assertEquals(75, wire.assignments[0].brightness)
        assertEquals(0, wire.assignments[0].paletteIndex)
        assertEquals("Right", wire.assignments[1].area)
        assertEquals(60, wire.assignments[1].brightness)
        assertEquals(1, wire.assignments[1].paletteIndex)
    }

    @Test
    fun `markMoodUsed rejects invalid UUID without acquiring wifi and syncPendingAndFetch aborts on 401 while releasing`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val acquired = AtomicInteger(0)
            val released = AtomicInteger(0)
            val binder = object : WifiNetworkBinder {
                override suspend fun acquireWifiNetwork(timeoutMs: Long): WifiNetworkHandle {
                    acquired.incrementAndGet()
                    return WifiNetworkHandle(
                        socketFactory = SocketFactory.getDefault(),
                        dns = Dns.SYSTEM,
                        release = { released.incrementAndGet() },
                    )
                }
            }
            val client = LanMoodClient(
                networkBinder = binder,
                baseUrlProvider = { server.url("/").toString().trimEnd('/') },
                apiKeyProvider = { "bad-key" },
            )

            // Invalid UUID short-circuits before acquireWifiNetwork
            val badUuidRes = client.markMoodUsed("not-a-uuid/../../etc", couchProfile)
            assertTrue(badUuidRes is LanResult.HttpFailure)
            assertEquals(422, (badUuidRes as LanResult.HttpFailure).statusCode)
            assertEquals(0, acquired.get())

            // 401 Unauthorized on first pending scene aborts outbox immediately without hitting GET /api/v1/moods
            val scene1 = MoodScene(
                id = UUID.randomUUID().toString(),
                title = "Scene 1",
                paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
                pendingSync = true,
            )
            val scene2 = MoodScene(
                id = UUID.randomUUID().toString(),
                title = "Scene 2",
                paletteHex = listOf("#38BDF8", "#06D6A0", "#84CC16"),
                pendingSync = true,
            )
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid API key"}"""))

            val batch = client.syncPendingAndFetch(listOf(scene1, scene2), couchProfile)
            assertEquals(1, acquired.get())
            assertEquals(1, released.get())
            assertEquals(1, server.requestCount)
            assertTrue(batch.syncedByClientId.isEmpty())
            assertTrue(batch.serverScenesResult is LanResult.HttpFailure)
            assertEquals(401, (batch.serverScenesResult as LanResult.HttpFailure).statusCode)
        } finally {
            server.shutdown()
        }
    }
}
