package com.vectorglow.data.remote

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.storage.PersistedSettings
import com.vectorglow.data.storage.SettingsCodec
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.math.VectorMath
import java.net.SocketTimeoutException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test

class MoodGenerationPipelineTest {

    @Test
    fun `validateStage2 filters invalid hex clamps brightness and resolves fallback from palette_index`() {
        val stage1 = Stage1SceneBrief(
            title = "Midsummer in Sweden",
            sceneDescription = "Golden hour Nordic summer sky over meadow grass and wildflowers.",
        )

        val mood = MoodGenerationValidator.validateStage2(
            rawTitle = "  Midsummer in Sweden  ",
            rawPaletteHex = listOf("#2e8b57", "not-a-hex", "#ffd700", "#FF69B4", "#87CEEB"),
            rawAssignments = listOf(
                RawAreaAssignment(area = "Left", paletteIndex = 0, hex = "#2e8b57", brightness = 0),
                RawAreaAssignment(area = "Center", paletteIndex = 99, hex = "BAD_HEX", brightness = 150),
                RawAreaAssignment(area = "Right", paletteIndex = -3, hex = "#87ceeb", brightness = 84),
            ),
            stage1 = stage1,
        )

        assertEquals(listOf("#2E8B57", "#FFD700", "#FF69B4", "#87CEEB"), mood.paletteHex)
        assertEquals("Midsummer in Sweden", mood.title)

        val left = mood.assignments[0]
        val center = mood.assignments[1]
        val right = mood.assignments[2]

        assertEquals("#2E8B57", left.hex)
        assertEquals(1, left.brightness) // clamped from 0 -> 1

        assertEquals(3, center.paletteIndex) // coerced from 99 -> lastIndex (3)
        assertEquals("#87CEEB", center.hex) // fell back to palette_hex[3] on invalid hex
        assertEquals(100, center.brightness) // clamped from 150 -> 100

        assertEquals(0, right.paletteIndex) // coerced from -3 -> 0
        assertEquals("#87CEEB", right.hex)
        assertEquals(84, right.brightness)
    }

    @Test(expected = MoodGenerationException.InvalidResponse::class)
    fun `validateStage2 rejects empty valid palette`() {
        MoodGenerationValidator.validateStage2(
            rawTitle = "Broken",
            rawPaletteHex = listOf("red", "#12345", "#ZZZZZZ"),
            rawAssignments = emptyList(),
            stage1 = Stage1SceneBrief("Broken", "Invalid colors"),
        )
    }

    @Test
    fun `mapToRoom sorts bulbs by ascending u_x and preserves duplicate white stops via palette_index`() {
        // Scramble target order deliberately: Right (0.85), Left (0.12), Center (0.52)
        val profile = AnchorProfile(
            id = AnchorId.COUCH,
            targets = listOf(
                LightTarget(
                    id = "CA:85:47:17:BF:EB",
                    name = "Right",
                    areaTag = "right",
                    directionVector = Vec3(0.7f, 0.7f, 0f).normalized(),
                    pinnedPaletteOffset = 0.25f,
                    coordinate = BulbCoordinate(0.85f, 0.45f),
                ),
                LightTarget(
                    id = "F4:EB:70:B8:6D:02",
                    name = "Left",
                    areaTag = "left",
                    directionVector = Vec3(-0.7f, 0.7f, 0f).normalized(),
                    pinnedPaletteOffset = 0.75f,
                    coordinate = BulbCoordinate(0.12f, 0.45f),
                ),
                LightTarget(
                    id = "CE:E7:F6:CA:D4:6A",
                    name = "Center",
                    areaTag = "center",
                    directionVector = Vec3(0f, 0.7f, 0.7f).normalized(),
                    pinnedPaletteOffset = 0.00f,
                    coordinate = BulbCoordinate(0.52f, 0.80f),
                ),
            ),
        )

        val generated = GeneratedMood(
            title = "Poland vs. Ireland Match",
            sceneDescription = "Red-white Polish flag and green-white-orange Irish flag.",
            paletteHex = listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"),
            assignments = listOf(
                GeneratedAreaAssignment("Left", paletteIndex = 0, hex = "#DC143C", brightness = 90),
                GeneratedAreaAssignment("Center", paletteIndex = 1, hex = "#FFFFFF", brightness = 95),
                GeneratedAreaAssignment("Right", paletteIndex = 2, hex = "#009A44", brightness = 90),
            ),
        )

        val mapped = MoodSpatialMapper.mapToRoom(generated, profile, "Football match between Poland and Ireland")

        assertEquals(3, mapped.scene.assignments.size)
        assertEquals("F4:EB:70:B8:6D:02", mapped.scene.assignments[0].hueLightId) // Left u_x=0.12
        assertEquals("CE:E7:F6:CA:D4:6A", mapped.scene.assignments[1].hueLightId) // Center u_x=0.52
        assertEquals("CA:85:47:17:BF:EB", mapped.scene.assignments[2].hueLightId) // Right u_x=0.85

        assertEquals(0.0f, mapped.pinnedOffsetsByTargetId.getValue("F4:EB:70:B8:6D:02"), 1e-4f)
        assertEquals(0.2f, mapped.pinnedOffsetsByTargetId.getValue("CE:E7:F6:CA:D4:6A"), 1e-4f)
        assertEquals(0.4f, mapped.pinnedOffsetsByTargetId.getValue("CA:85:47:17:BF:EB"), 1e-4f)

        val centerXy = ColorSpace.hexToCieXy("#FFFFFF")
        val centerState = mapped.targetStatesById.getValue("CE:E7:F6:CA:D4:6A")
        assertTrue(centerState.isOn)
        assertEquals(0.95f, centerState.brightness, 1e-4f)
        assertEquals(centerXy.x, centerState.cieX!!, 1e-4f)
        assertEquals(centerXy.y, centerState.cieY!!, 1e-4f)

        // Rotating palette wheel by +0.4 shifts Right bulb (0.4 + 0.4 = 0.8 = stop 4) cleanly onto Orange #FF8200.
        val pinnedTargets = profile.targets.map { t ->
            t.copy(pinnedPaletteOffset = mapped.pinnedOffsetsByTargetId.getValue(t.id))
        }
        val rotated = CyclicPalette.fromMoodScene(mapped.scene).sampleHarmonyColors(0.4f, pinnedTargets)
        assertEquals("#FF8200", rotated.getValue("CA:85:47:17:BF:EB").toHex())

        // Ensure DataStore migration preserves the custom mood offsets rather than overwriting them.
        val persisted = PersistedSettings(
            profiles = DefaultProfiles.createDefaultProfiles() + (AnchorId.COUCH to profile.copy(targets = pinnedTargets)),
        )
        assertFalse(SettingsCodec.needsMacMigration(persisted))
    }

    @Test
    fun `two-stage repository skips thought parts sets LOW thinking and omits forbidden parameters`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capturedBodies = mutableListOf<String>()
        val capturedHeaders = mutableListOf<String>()
        val observedPhases = mutableListOf<MoodGenerationPhase>()

        val fakeTransport = object : MoodGeneratorRepository.GeminiHttpTransport {
            override fun postJson(url: String, apiKey: String, jsonBody: String): MoodGeneratorRepository.HttpResult {
                capturedHeaders += "$url|$apiKey"
                capturedBodies += jsonBody
                return if (capturedBodies.size == 1) {
                    MoodGeneratorRepository.HttpResult(
                        statusCode = 200,
                        latencyMs = 120L,
                        body = """
                            {
                              "candidates": [{
                                "content": {
                                  "parts": [
                                    {"thought": true, "text": "Internal reasoning trace..."},
                                    {"thought": false, "text": "{\"title\":\"Midsummer in Sweden\",\"scene_description\":\"Golden hour Nordic meadow and wildflowers.\"}"}
                                  ]
                                }
                              }],
                              "usageMetadata": {"thoughtsTokenCount": 161}
                            }
                        """.trimIndent(),
                    )
                } else {
                    MoodGeneratorRepository.HttpResult(
                        statusCode = 200,
                        latencyMs = 180L,
                        body = """
                            {
                              "candidates": [{
                                "content": {
                                  "parts": [
                                    {"thought": true, "text": "Picking harmonious colors..."},
                                    {"text": "{\"title\":\"Midsummer in Sweden\",\"palette_hex\":[\"#2E8B57\",\"#FFD700\",\"#FF69B4\",\"#87CEEB\"],\"assignments\":[{\"area\":\"Left\",\"palette_index\":0,\"hex\":\"#2E8B57\",\"brightness\":88},{\"area\":\"Center\",\"palette_index\":1,\"hex\":\"#FFD700\",\"brightness\":95},{\"area\":\"Right\",\"palette_index\":3,\"hex\":\"#87CEEB\",\"brightness\":84}]}"}
                                  ]
                                }
                              }],
                              "usageMetadata": {"thoughtsTokenCount": 154}
                            }
                        """.trimIndent(),
                    )
                }
            }
        }

        val repo = MoodGeneratorRepository(
            apiKeyProvider = { "secret-test-key" },
            ioDispatcher = dispatcher,
            clockMs = { 50_000L },
            transport = fakeTransport,
        )

        val result = repo.generateMood(
            transcript = "Midsummer in Sweden",
            profile = AnchorId.COUCH,
            lampCount = 3,
        ) { phase -> observedPhases += phase }

        val generated = result.getOrThrow()
        assertEquals("Midsummer in Sweden", generated.title)
        assertEquals(listOf("#2E8B57", "#FFD700", "#FF69B4", "#87CEEB"), generated.paletteHex)
        assertEquals(listOf(MoodGenerationPhase.PAINTING, MoodGenerationPhase.MIXING), observedPhases)
        assertEquals(2, capturedBodies.size)
        assertEquals(
            listOf(
                "${MoodGeneratorRepository.ENDPOINT_FLASH_LITE}|secret-test-key",
                "${MoodGeneratorRepository.ENDPOINT_HYDROGEN}|secret-test-key",
            ),
            capturedHeaders,
        )

        val expectedMaxTokens = listOf(1536, 2048)
        capturedBodies.forEachIndexed { idx, body ->
            val root = JSONObject(body)
            val genCfg = root.getJSONObject("generationConfig")
            assertEquals(expectedMaxTokens[idx], genCfg.getInt("maxOutputTokens"))
            assertEquals("application/json", genCfg.getString("responseMimeType"))
            assertEquals("LOW", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            assertTrue(genCfg.has("responseSchema"))
            assertFalse(genCfg.has("thinkingBudget"))
            assertFalse(genCfg.has("temperature"))
            assertFalse(genCfg.has("topP"))
            assertFalse(genCfg.has("topK"))
            assertFalse(body.contains("MINIMAL"))
        }
    }

    @Test
    fun `repository keeps zero retries on 429 or 4xx and caps fallback chains cleanly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var fakeTimeMs = 10_000L
        val recordedUrls = mutableListOf<String>()
        var nextStatus = 429
        var throwTimeout = false

        val fakeTransport = object : MoodGeneratorRepository.GeminiHttpTransport {
            override fun postJson(url: String, apiKey: String, jsonBody: String): MoodGeneratorRepository.HttpResult {
                recordedUrls += url
                if (throwTimeout) {
                    throw SocketTimeoutException("read timed out")
                }
                return MoodGeneratorRepository.HttpResult(
                    statusCode = nextStatus,
                    body = """{"error":{"message":"error $nextStatus"}}""",
                    latencyMs = 42L,
                )
            }
        }

        // 1. Missing API key does not touch transport or consume cooldown
        val missingKeyRepo = MoodGeneratorRepository(
            apiKeyProvider = { "   " },
            ioDispatcher = dispatcher,
            clockMs = { fakeTimeMs },
            transport = fakeTransport,
        )
        val missingResult = missingKeyRepo.generateMood("cozy forest", AnchorId.COUCH)
        assertTrue(missingResult.exceptionOrNull() is MoodGenerationException.MissingApiKey)
        assertEquals(0, recordedUrls.size)

        // 2. HTTP 429 returns RateLimited immediately with zero retries
        val repo = MoodGeneratorRepository(
            apiKeyProvider = { "test-key" },
            ioDispatcher = dispatcher,
            clockMs = { fakeTimeMs },
            transport = fakeTransport,
        )
        val rateLimited = repo.generateMood("midsummer in sweden", AnchorId.COUCH)
        assertTrue(rateLimited.exceptionOrNull() is MoodGenerationException.RateLimited)
        assertEquals(listOf(MoodGeneratorRepository.ENDPOINT_FLASH_LITE), recordedUrls)

        // 3. Call within 5s cooldown fails locally before transport is invoked
        fakeTimeMs += 2_500L
        val throttled = repo.generateMood("another mood", AnchorId.COUCH)
        assertTrue(throttled.exceptionOrNull() is MoodGenerationException.CooldownActive)
        assertEquals(1, recordedUrls.size)

        // 4. After 5s cooldown, HTTP 400 fails immediately with zero retries
        fakeTimeMs += 2_600L
        nextStatus = 400
        val badReq = repo.generateMood("bad payload test", AnchorId.COUCH)
        assertTrue(badReq.exceptionOrNull() is MoodGenerationException.InvalidResponse)
        assertEquals(2, recordedUrls.size)

        // 5. Stage 1 HTTP 503 chain stops cleanly after 1 fallback (flash-lite -> hydrogen)
        fakeTimeMs += 5_100L
        nextStatus = 503
        val s1Exhausted = repo.generateMood("northern lights", AnchorId.BED)
        assertTrue(s1Exhausted.exceptionOrNull() is MoodGenerationException.ServerError)
        assertEquals(
            listOf(
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
                MoodGeneratorRepository.ENDPOINT_HYDROGEN,
            ),
            recordedUrls,
        )

        // 6. Stage 1 double SocketTimeoutException also stops after 1 fallback
        fakeTimeMs += 5_100L
        throwTimeout = true
        val timedOut = repo.generateMood("sunset glow", AnchorId.COUCH)
        assertTrue(timedOut.exceptionOrNull() is MoodGenerationException.NetworkError)
        assertEquals(6, recordedUrls.size)
        assertEquals(MoodGeneratorRepository.ENDPOINT_FLASH_LITE, recordedUrls[4])
        assertEquals(MoodGeneratorRepository.ENDPOINT_HYDROGEN, recordedUrls[5])
    }

    @Test
    fun `stage 1 timeout falls back to hydrogen and stage 2 503 chains through flash 3_8 and flash lite`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = mutableListOf<Pair<String, String>>()

        val fakeTransport = object : MoodGeneratorRepository.GeminiHttpTransport {
            override fun postJson(url: String, apiKey: String, jsonBody: String): MoodGeneratorRepository.HttpResult {
                calls += url to jsonBody
                return when (calls.size) {
                    1 -> throw SocketTimeoutException("connect or read timeout")
                    2 -> stage1OkResult(
                        "Poland vs. Ireland Match",
                        "Red-white Polish flag and green-white-orange Irish flag.",
                    )
                    3 -> httpErrorResult(503)
                    4 -> httpErrorResult(503)
                    else -> stage2OkResult(
                        title = "Poland vs. Ireland Match",
                        paletteHex = listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"),
                    )
                }
            }
        }

        val repo = MoodGeneratorRepository(
            apiKeyProvider = { "secret-test-key" },
            ioDispatcher = dispatcher,
            clockMs = { 90_000L },
            transport = fakeTransport,
        )

        val generated = repo.generateMood("Football match between Poland and Ireland", AnchorId.COUCH).getOrThrow()
        assertEquals("Poland vs. Ireland Match", generated.title)
        assertEquals(listOf("#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"), generated.paletteHex)

        assertEquals(
            listOf(
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
                MoodGeneratorRepository.ENDPOINT_HYDROGEN,
                MoodGeneratorRepository.ENDPOINT_HYDROGEN,
                MoodGeneratorRepository.ENDPOINT_FLASH_3_8,
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
            ),
            calls.map { it.first },
        )
        assertEquals(calls[0].second, calls[1].second)
        assertEquals(calls[2].second, calls[3].second)
        assertEquals(calls[3].second, calls[4].second)
    }

    @Test
    fun `stage 2 stops after exhausting hydrogen then 3_8 flash then 3_5 flash lite on 503`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val urls = mutableListOf<String>()

        val fakeTransport = object : MoodGeneratorRepository.GeminiHttpTransport {
            override fun postJson(url: String, apiKey: String, jsonBody: String): MoodGeneratorRepository.HttpResult {
                urls += url
                return when (urls.size) {
                    1 -> stage1OkResult("Ocean Breeze", "Calm turquoise waves and pale seafoam mist.")
                    else -> httpErrorResult(503)
                }
            }
        }

        val repo = MoodGeneratorRepository(
            apiKeyProvider = { "secret-test-key" },
            ioDispatcher = dispatcher,
            clockMs = { 120_000L },
            transport = fakeTransport,
        )

        val res = repo.generateMood("ocean breeze", AnchorId.BED)
        assertTrue(res.exceptionOrNull() is MoodGenerationException.ServerError)
        assertEquals(
            listOf(
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
                MoodGeneratorRepository.ENDPOINT_HYDROGEN,
                MoodGeneratorRepository.ENDPOINT_FLASH_3_8,
                MoodGeneratorRepository.ENDPOINT_FLASH_LITE,
            ),
            urls,
        )
    }

    private fun stage1OkResult(title: String, description: String): MoodGeneratorRepository.HttpResult {
        val inner = """{"title":"$title","scene_description":"$description"}"""
        val escaped = JSONObject.quote(inner)
        return MoodGeneratorRepository.HttpResult(
            statusCode = 200,
            latencyMs = 95L,
            body = """{"candidates":[{"content":{"parts":[{"thought":false,"text":$escaped}]}}]}""",
        )
    }

    private fun stage2OkResult(title: String, paletteHex: List<String>): MoodGeneratorRepository.HttpResult {
        val hexList = paletteHex.joinToString(",") { "\"$it\"" }
        val inner = """{"title":"$title","palette_hex":[$hexList],"assignments":[{"area":"Left","palette_index":0,"hex":"${paletteHex[0]}","brightness":90},{"area":"Center","palette_index":1,"hex":"${paletteHex[1]}","brightness":95},{"area":"Right","palette_index":2,"hex":"${paletteHex[2]}","brightness":90}]}"""
        val escaped = JSONObject.quote(inner)
        return MoodGeneratorRepository.HttpResult(
            statusCode = 200,
            latencyMs = 140L,
            body = """{"candidates":[{"content":{"parts":[{"thought":false,"text":$escaped}]}}]}""",
        )
    }

    private fun httpErrorResult(statusCode: Int): MoodGeneratorRepository.HttpResult =
        MoodGeneratorRepository.HttpResult(
            statusCode = statusCode,
            latencyMs = 110L,
            body = """{"error":{"code":$statusCode,"status":"UNAVAILABLE"}}""",
        )

    @Test
    fun `logLong splits payloads over 3500 chars into numbered chunks and respects BuildConfig DEBUG gate`() {
        val emitted = mutableListOf<Pair<String, String>>()
        val longPayload = "A".repeat(7_500)

        // When isDebug = false, nothing is logged
        MoodGeneratorRepository.logLong(
            tag = "MoodGen",
            label = "Hidden",
            text = longPayload,
            isDebug = false,
        ) { tag, msg -> emitted += tag to msg }
        assertTrue(emitted.isEmpty())

        // When isDebug = true, splits 7500 chars into [1/3], [2/3], [3/3]
        MoodGeneratorRepository.logLong(
            tag = "MoodGen",
            label = "BigJson",
            text = longPayload,
            isDebug = true,
        ) { tag, msg -> emitted += tag to msg }

        assertEquals(3, emitted.size)
        assertTrue(emitted.all { it.first == "MoodGen" })
        assertTrue(emitted[0].second.startsWith("BigJson [1/3]:\n"))
        assertTrue(emitted[1].second.startsWith("BigJson [2/3]:\n"))
        assertTrue(emitted[2].second.startsWith("BigJson [3/3]:\n"))
    }

    @Test
    fun `debug logging captures prompts raw responses all thought parts parsed result and full error bodies without secrets`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val debugLogs = mutableListOf<String>()
        val warnLogs = mutableListOf<String>()
        val apiSecret = "AIzaSySecretDoNotLog12345"

        var mode = "SUCCESS"
        var stageCall = 0
        val longThoughtTrace = "REASONING_TRACE_" + "x".repeat(4_000)

        val fakeTransport = object : MoodGeneratorRepository.GeminiHttpTransport {
            override fun postJson(url: String, apiKey: String, jsonBody: String): MoodGeneratorRepository.HttpResult {
                stageCall++
                if (mode == "ERROR") {
                    val longErrDetail = "DETAIL_" + "e".repeat(3_700)
                    return MoodGeneratorRepository.HttpResult(
                        statusCode = 400,
                        latencyMs = 55L,
                        body = """{"error":{"code":400,"message":"$longErrDetail","status":"INVALID_ARGUMENT"}}""",
                    )
                }
                return if (stageCall == 1) {
                    val escapedTrace = JSONObject.quote(longThoughtTrace)
                    val s1Json = JSONObject.quote("""{"title":"Nordic Night","scene_description":"Deep twilight sapphire and pale aurora ribbons."}""")
                    MoodGeneratorRepository.HttpResult(
                        statusCode = 200,
                        latencyMs = 110L,
                        body = """{"candidates":[{"content":{"parts":[{"thought":true,"text":$escapedTrace},{"thought":false,"text":$s1Json}]}}],"usageMetadata":{"thoughtsTokenCount":190}}""",
                    )
                } else {
                    val s2Json = JSONObject.quote("""{"title":"Nordic Night","palette_hex":["#1E3A8A","#06D6A0","#7B2CBF"],"assignments":[{"area":"Left","palette_index":0,"hex":"#1E3A8A","brightness":60},{"area":"Center","palette_index":1,"hex":"#06D6A0","brightness":75},{"area":"Right","palette_index":2,"hex":"#7B2CBF","brightness":55}]}""")
                    MoodGeneratorRepository.HttpResult(
                        statusCode = 200,
                        latencyMs = 150L,
                        body = """{"candidates":[{"content":{"parts":[{"thought":true,"text":"Choosing aurora palette"},{"thought":false,"text":$s2Json}]}}],"usageMetadata":{"thoughtsTokenCount":210}}""",
                    )
                }
            }
        }

        val repo = MoodGeneratorRepository(
            apiKeyProvider = { apiSecret },
            ioDispatcher = dispatcher,
            clockMs = { 10_000L },
            cooldownMs = 0L,
            transport = fakeTransport,
            isDebugBuild = true,
            debugLogger = { tag, msg -> debugLogs += "$tag:$msg" },
            warnLogger = { tag, msg -> warnLogs += "$tag:$msg" },
        )

        val ok = repo.generateMood("nordic night aurora", AnchorId.COUCH, lampCount = 3).getOrThrow()
        assertEquals("Nordic Night", ok.title)

        val joinedDebug = debugLogs.joinToString("\n")
        assertTrue(joinedDebug.contains("Generate Start:"))
        assertTrue(joinedDebug.contains("Stage 1 Prompt:"))
        assertTrue(joinedDebug.contains("Stage 1 [gemini-3.5-flash-lite] Raw Response"))
        assertTrue(joinedDebug.contains("Stage 1 part[0] thought=true [1/2]:"))
        assertTrue(joinedDebug.contains("Stage 1 part[0] thought=true [2/2]:"))
        assertTrue(joinedDebug.contains("Stage 1 part[1] thought=false:"))
        assertTrue(joinedDebug.contains("Stage 1 Parsed:"))
        assertTrue(joinedDebug.contains("Stage 2 Prompt:"))
        assertTrue(joinedDebug.contains("Layout: Left, Center, Right"))
        assertTrue(joinedDebug.contains("Stage 2 [gemini-4-hydrogen] Raw Response:"))
        assertTrue(joinedDebug.contains("Stage 2 part[0] thought=true:"))
        assertTrue(joinedDebug.contains("Stage 2 part[1] thought=false:"))
        assertTrue(joinedDebug.contains("Stage 2 Parsed MoodResult:"))
        assertTrue(joinedDebug.contains("area=Center, hex=#06D6A0, palette_index=1, brightness=75"))
        // API key and auth header must NEVER appear anywhere in logs
        assertFalse(joinedDebug.contains(apiSecret))
        assertFalse(joinedDebug.contains("x-goog-api-key"))

        // Error case: logs complete HTTP 400 error body in chunks without truncating
        debugLogs.clear()
        mode = "ERROR"
        val err = repo.generateMood("broken", AnchorId.COUCH, lampCount = 3)
        assertTrue(err.isFailure)
        val joinedErrDebug = debugLogs.joinToString("\n")
        assertTrue(warnLogs.any { it.contains("HTTP 400") })
        assertTrue(joinedErrDebug.contains("Error HTTP 400 Body [1/2]:"))
        assertTrue(joinedErrDebug.contains("Error HTTP 400 Body [2/2]:"))
        assertFalse(joinedErrDebug.contains(apiSecret))
    }

    @Test
    fun `stripCodeFences unwraps markdown json fences cleanly`() {
        val wrapped = "```json\n{\"title\":\"Aurora\",\"scene_description\":\"Green sky\"}\n```"
        assertEquals("{\"title\":\"Aurora\",\"scene_description\":\"Green sky\"}", MoodGenerationValidator.stripCodeFences(wrapped))
        assertEquals(0f, VectorMath.wrapUnit(0.0f), 1e-6f)
    }
}
