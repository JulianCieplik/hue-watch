package com.vectorglow.data.remote

import android.util.Log
import com.vectorglow.BuildConfig
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightAssignment
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.model.ZoneAssignmentWire
import com.vectorglow.domain.animation.ColorSpace
import com.vectorglow.domain.animation.CyclicPalette
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.math.atan2
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class MoodGenerationPhase {
    IDLE,
    PAINTING,
    MIXING,
    APPLIED,
    ERROR,
}

data class Stage1SceneBrief(
    val title: String,
    val sceneDescription: String,
)

data class GeneratedAreaAssignment(
    val area: String,
    val paletteIndex: Int,
    val hex: String,
    val brightness: Int,
)

data class GeneratedMood(
    val title: String,
    val sceneDescription: String,
    val paletteHex: List<String>,
    val assignments: List<GeneratedAreaAssignment>,
)

data class RawAreaAssignment(
    val area: String,
    val paletteIndex: Int?,
    val hex: String,
    val brightness: Int,
)

data class MappedGeneratedMood(
    val scene: MoodScene,
    val pinnedOffsetsByTargetId: Map<String, Float>,
    val targetStatesById: Map<String, LightState>,
)

sealed class MoodGenerationException(
    val uiLabel: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    data object MissingApiKey : MoodGenerationException(
        uiLabel = "Add GEMINI_API_KEY",
        message = "GEMINI_API_KEY is blank in local.properties",
    )

    data object InvalidInput : MoodGenerationException(
        uiLabel = "Try again",
        message = "Voice transcript is empty",
    )

    class CooldownActive(val remainingSeconds: Int) : MoodGenerationException(
        uiLabel = "Cooldown",
        message = "Cooldown active (${remainingSeconds}s remaining)",
    )

    data object RateLimited : MoodGenerationException(
        uiLabel = "Rate limited",
        message = "Gemini API returned HTTP 429 Too Many Requests",
    )

    class ServerError(val statusCode: Int) : MoodGenerationException(
        uiLabel = "Try again",
        message = "Gemini API returned HTTP $statusCode",
    )

    class InvalidResponse(detail: String, cause: Throwable? = null) : MoodGenerationException(
        uiLabel = "Try again",
        message = detail,
        cause = cause,
    )

    class NetworkError(detail: String, cause: Throwable? = null) : MoodGenerationException(
        uiLabel = "Try again",
        message = detail,
        cause = cause,
    )
}

/**
 * Backend-agnostic voice-to-mood interface so Phase 1 direct Gemini REST calls can be swapped for
 * a FastAPI + Postgres RAG backend in Phase 2/3 without changing ViewModel or BLE code.
 */
interface MoodGenerator {
    suspend fun generateMood(
        transcript: String,
        profile: AnchorId,
        lampCount: Int = 3,
        onPhaseChanged: (MoodGenerationPhase) -> Unit = {},
    ): Result<GeneratedMood>
}

/**
 * Pure Kotlin validation & normalization rules for Stage 1 / Stage 2 structured JSON outputs.
 */
object MoodGenerationValidator {
    val HEX_REGEX: Regex = Regex("^#[0-9A-Fa-f]{6}$")
    val DEFAULT_AREAS: List<String> = listOf("Left", "Center", "Right")

    fun normalizeHexOrNull(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return if (HEX_REGEX.matches(trimmed)) trimmed.uppercase() else null
    }

    fun stripCodeFences(rawText: String): String {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        val body = if (firstNewline >= 0) trimmed.substring(firstNewline + 1) else trimmed.removePrefix("```")
        return body.removeSuffix("```").trim()
    }

    fun validateStage1(
        rawTitle: String,
        rawDescription: String,
        fallbackTranscript: String,
    ): Stage1SceneBrief {
        val title = rawTitle.trim().ifBlank { fallbackTranscript.trim().take(36) }
        val description = rawDescription.trim()
        if (title.isBlank() || description.isBlank()) {
            throw MoodGenerationException.InvalidResponse("Stage 1 returned blank title or scene_description")
        }
        return Stage1SceneBrief(title = title, sceneDescription = description)
    }

    fun validateStage2(
        rawTitle: String,
        rawPaletteHex: List<String>,
        rawAssignments: List<RawAreaAssignment>,
        stage1: Stage1SceneBrief,
        areas: List<String> = DEFAULT_AREAS,
    ): GeneratedMood {
        val validPalette = rawPaletteHex
            .mapNotNull(::normalizeHexOrNull)
            .take(6)
        if (validPalette.isEmpty()) {
            throw MoodGenerationException.InvalidResponse("Stage 2 returned no valid #RRGGBB colors in palette_hex")
        }

        val syncedPalette = validPalette.toMutableList()
        val claimedByIndex = mutableMapOf<Int, String>()

        val resolvedAssignments = areas.mapIndexed { zoneIdx, zone ->
            // Match strictly by normalized area name, never by raw JSON array index.
            val match = rawAssignments.firstOrNull {
                it.area.trim().equals(zone, ignoreCase = true)
            }

            val rawHexNormalized = normalizeHexOrNull(match?.hex)
            val fallbackIdx = (zoneIdx % syncedPalette.size)
            val candidateIndex = when {
                match?.paletteIndex != null -> match.paletteIndex.coerceIn(0, syncedPalette.lastIndex)
                rawHexNormalized != null -> syncedPalette.indexOf(rawHexNormalized).takeIf { it >= 0 } ?: fallbackIdx
                else -> fallbackIdx
            }
            val resolvedHex = rawHexNormalized ?: syncedPalette[candidateIndex]

            val existingClaim = claimedByIndex[candidateIndex]
            val existingSameColorIdx = syncedPalette.indices.firstOrNull { idx ->
                syncedPalette[idx] == resolvedHex &&
                    (claimedByIndex[idx] == null || claimedByIndex[idx] == resolvedHex)
            }
            val firstUnclaimedIdx = syncedPalette.indices.firstOrNull { idx -> idx !in claimedByIndex }

            // Guarantee palette_hex[palette_index] == assignment.hex so every bulb color exists on the ring.
            val resolvedIndex = when {
                existingClaim == null || existingClaim == resolvedHex -> {
                    syncedPalette[candidateIndex] = resolvedHex
                    candidateIndex
                }
                existingSameColorIdx != null -> existingSameColorIdx
                firstUnclaimedIdx != null -> {
                    syncedPalette[firstUnclaimedIdx] = resolvedHex
                    firstUnclaimedIdx
                }
                else -> {
                    syncedPalette.add(resolvedHex)
                    syncedPalette.lastIndex
                }
            }
            claimedByIndex[resolvedIndex] = resolvedHex

            val clampedBrightness = (match?.brightness ?: 70).coerceIn(1, 100)

            GeneratedAreaAssignment(
                area = zone,
                paletteIndex = resolvedIndex,
                hex = resolvedHex,
                brightness = clampedBrightness,
            )
        }

        return GeneratedMood(
            title = rawTitle.trim().ifBlank { stage1.title },
            sceneDescription = stage1.sceneDescription,
            paletteHex = syncedPalette,
            assignments = resolvedAssignments,
        )
    }
}

data class ZonedLightTarget(
    val target: LightTarget,
    val zone: String,
    val yawRad: Float,
)

/**
 * Pure Kotlin mapper from `Left` / `Center` / `Right` mood assignments to the user's calibrated
 * physical Hue MAC targets ordered by viewer-relative horizontal yaw angle around the active
 * anchor's forward heading.
 */
object MoodSpatialMapper {

    fun zonesForTargetCount(count: Int): List<String> = when {
        count <= 1 -> listOf("Center")
        count == 2 -> listOf("Left", "Right")
        else -> listOf("Left", "Center", "Right")
    }

    /**
     * Resolves the horizontal forward unit vector in ENU coordinates for [profile], using
     * `profile.forwardHeading` when provided or inferring the horizontal centroid of non-vertical
     * calibrated targets otherwise (falling back to ENU North `(0, 1, 0)`).
     */
    fun computeForwardHeading(profile: AnchorProfile): Vec3 {
        val explicit = profile.forwardHeading?.let { Vec3(it.x, it.y, 0f) }
        if (explicit != null && explicit.norm() >= 1e-4f) {
            return explicit.normalized()
        }
        var sx = 0f
        var sy = 0f
        var count = 0
        for (target in profile.targets) {
            val horiz = Vec3(target.directionVector.x, target.directionVector.y, 0f)
            if (horiz.norm() >= 0.08f) {
                val unit = horiz.normalized()
                sx += unit.x
                sy += unit.y
                count++
            }
        }
        val avg = Vec3(sx, sy, 0f)
        return if (count > 0 && avg.norm() >= 1e-4f) avg.normalized() else Vec3(0f, 1f, 0f)
    }

    /**
     * Computes signed horizontal yaw in radians (`[-pi, +pi]`) relative to [forwardHorizontal]:
     * negative values lie to the viewer's Left, zero dead ahead, positive to the viewer's Right.
     */
    fun viewerRelativeYawRad(
        directionVector: Vec3,
        forwardHorizontal: Vec3,
        rightHorizontal: Vec3 = (forwardHorizontal cross Vec3.WORLD_UP_ENU).normalized(),
    ): Float {
        val horiz = Vec3(directionVector.x, directionVector.y, 0f)
        if (horiz.norm() < 1e-4f) return 0f
        val dir = horiz.normalized()
        val rightProj = dir dot rightHorizontal
        val forwardProj = dir dot forwardHorizontal
        return atan2(rightProj.toDouble(), forwardProj.toDouble()).toFloat()
    }

    private data class IndexedYaw(
        val originalIndex: Int,
        val target: LightTarget,
        val yawRad: Float,
    )

    /**
     * Single source of truth for ordering calibrated targets `[Left, Center, Right]` from the
     * viewer's perspective regardless of room compass heading or bulb vertical pitch.
     */
    fun assignZonesViewerRelative(profile: AnchorProfile): List<ZonedLightTarget> {
        if (profile.targets.isEmpty()) return emptyList()
        val forward = computeForwardHeading(profile)
        val right = (forward cross Vec3.WORLD_UP_ENU).normalized()
        val sorted = profile.targets.mapIndexed { idx, target ->
            IndexedYaw(
                originalIndex = idx,
                target = target,
                yawRad = viewerRelativeYawRad(target.directionVector, forward, right),
            )
        }.sortedWith(compareBy<IndexedYaw> { it.yawRad }.thenBy { it.originalIndex })

        val zoneOrder = zonesForTargetCount(sorted.size)
        return sorted.mapIndexed { idx, item ->
            ZonedLightTarget(
                target = item.target,
                zone = (zoneOrder.getOrNull(idx) ?: "Center").lowercase(),
                yawRad = item.yawRad,
            )
        }
    }

    fun sortTargetsViewerRelative(profile: AnchorProfile): List<LightTarget> =
        assignZonesViewerRelative(profile).map { it.target }

    /**
     * Applies 2D Map Lights coordinates cleanly while keeping all 3 bulbs anchored to the fixed
     * 12 / 4 / 8 (`0.0`, `1/3`, `2/3` = 120-degree) ring positions.
     */
    @Suppress("UNUSED_PARAMETER")
    fun applyMappedLayout(
        profile: AnchorProfile,
        coordinatesById: Map<String, BulbCoordinate>,
        paletteStopCount: Int = 3,
    ): AnchorProfile {
        val updatedTargets = profile.targets.mapIndexed { idx, target ->
            val raw = coordinatesById[target.id]
                ?: target.coordinate
                ?: DefaultProfiles.presetZoneCoordinate(idx)
            val clampedCoord = BulbCoordinate(
                uX = raw.uX.coerceIn(0.05f, 0.95f),
                wY = raw.wY.coerceIn(0.10f, 0.90f),
            )
            val newZone = DefaultProfiles.areaTagForUx(clampedCoord.uX)
            target.copy(
                coordinate = clampedCoord,
                areaTag = newZone,
                name = DefaultProfiles.displayNameForUx(clampedCoord.uX),
                pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(newZone),
            )
        }
        return profile.copy(targets = updatedTargets)
    }

    fun mapToRoom(
        generated: GeneratedMood,
        activeProfile: AnchorProfile,
        transcript: String,
    ): MappedGeneratedMood {
        val zonedTargets = assignZonesViewerRelative(activeProfile)
        val paletteSize = generated.paletteHex.size.coerceAtLeast(1)
        val assignmentsByArea = generated.assignments.associateBy { it.area.trim().lowercase() }

        val lightAssignments = mutableListOf<LightAssignment>()
        val pinnedOffsets = linkedMapOf<String, Float>()
        val targetStates = linkedMapOf<String, LightState>()
        val assignedHexByZone = linkedMapOf<String, String>()
        val claimedPaletteIndices = mutableSetOf<Int>()

        zonedTargets.forEachIndexed { index, zoned ->
            val target = zoned.target
            val zoneName = zoned.zone
            // Match Gemini assignments strictly by normalized area ("left", "center", "right").
            val areaAssignment = assignmentsByArea[zoneName]
                ?: GeneratedAreaAssignment(
                    area = zoneName.replaceFirstChar { it.uppercase() },
                    paletteIndex = index % paletteSize,
                    hex = generated.paletteHex[index % paletteSize],
                    brightness = 70,
                )

            val coercedIndex = areaAssignment.paletteIndex.coerceIn(0, paletteSize - 1)
            val normalizedHex = MoodGenerationValidator.normalizeHexOrNull(areaAssignment.hex)
                ?: generated.paletteHex[coercedIndex]
            claimedPaletteIndices += coercedIndex
            assignedHexByZone[zoneName] = normalizedHex

            val brightnessFraction = (areaAssignment.brightness.coerceIn(1, 100) / 100f).coerceIn(0.01f, 1f)
            val cieXy = ColorSpace.hexToCieXy(normalizedHex)

            lightAssignments += LightAssignment(
                hueLightId = target.id,
                areaTag = zoneName,
                hex = normalizedHex,
                brightness = brightnessFraction,
                isOn = true,
            )
            pinnedOffsets[target.id] = CyclicPalette.defaultPinOffsetForZone(zoneName)
            targetStates[target.id] = LightState(
                isOn = true,
                brightness = brightnessFraction,
                cieX = cieXy.x,
                cieY = cieXy.y,
            )
        }

        // Order palette stops so Left sits at 8:00 (0), Center at 12:00 (1/3), Right at 4:00 (2/3),
        // followed by any extra stops generated for wheel rotation.
        val primaryZoneHexes = zonedTargets.mapNotNull { assignedHexByZone[it.zone] }
        val extraPaletteHexes = generated.paletteHex.filterIndexed { idx, _ -> idx !in claimedPaletteIndices }
        val alignedPaletteHex = if (primaryZoneHexes.isNotEmpty()) {
            primaryZoneHexes + extraPaletteHexes
        } else {
            generated.paletteHex
        }

        val normalizedWirePalette = generated.paletteHex
            .mapNotNull { MoodGenerationValidator.normalizeHexOrNull(it) }
            .ifEmpty { alignedPaletteHex }
        val normalizedZoneAssignments = generated.assignments.map { a ->
            val hex = MoodGenerationValidator.normalizeHexOrNull(a.hex)
                ?: normalizedWirePalette.getOrElse(a.paletteIndex.coerceIn(0, normalizedWirePalette.lastIndex)) {
                    "#FFFFFF"
                }
            val paletteIdx = if (a.paletteIndex in normalizedWirePalette.indices &&
                normalizedWirePalette[a.paletteIndex] == hex
            ) {
                a.paletteIndex
            } else {
                normalizedWirePalette.indexOf(hex).takeIf { it >= 0 }
                    ?: a.paletteIndex.coerceIn(0, normalizedWirePalette.lastIndex.coerceAtLeast(0))
            }
            ZoneAssignmentWire(
                area = normalizeAreaTitleCase(a.area),
                hex = hex,
                paletteIndex = paletteIdx,
                brightness = a.brightness.coerceIn(1, 100),
            )
        }
        val cleanTranscript = transcript.trim().ifBlank { generated.title }
        val cleanDescription = generated.sceneDescription.trim().ifBlank { cleanTranscript }

        val scene = MoodScene(
            title = generated.title,
            paletteHex = alignedPaletteHex,
            assignments = lightAssignments,
            anchorProfile = AnchorId.COUCH,
            transcript = cleanTranscript,
            sceneDescription = cleanDescription,
            wirePaletteHex = normalizedWirePalette,
            zoneAssignments = normalizedZoneAssignments,
        )
        return MappedGeneratedMood(
            scene = scene,
            pinnedOffsetsByTargetId = pinnedOffsets,
            targetStatesById = targetStates,
        )
    }

    fun normalizeAreaTitleCase(raw: String): String = when (raw.trim().lowercase()) {
        "left" -> "Left"
        "right" -> "Right"
        else -> "Center"
    }

    /**
     * Re-maps any saved or server-fetched [MoodScene] onto the user's current calibrated `COUCH`
     * [activeProfile] while preserving its identity (`id`), sync state, usage stats, and original
     * room-agnostic Stage 2 wire fields.
     */
    fun resolveMoodSceneForProfile(
        scene: MoodScene,
        activeProfile: AnchorProfile,
    ): MappedGeneratedMood {
        val wirePalette = scene.effectiveWirePaletteHex()
            .mapNotNull { MoodGenerationValidator.normalizeHexOrNull(it) }
            .ifEmpty { listOf("#FF8C42", "#FFB563", "#3D2B56") }

        val areaAssignments = if (scene.zoneAssignments.isNotEmpty()) {
            scene.zoneAssignments.map { z ->
                GeneratedAreaAssignment(
                    area = normalizeAreaTitleCase(z.area),
                    paletteIndex = z.paletteIndex.coerceIn(0, wirePalette.lastIndex),
                    hex = MoodGenerationValidator.normalizeHexOrNull(z.hex)
                        ?: wirePalette[z.paletteIndex.coerceIn(0, wirePalette.lastIndex)],
                    brightness = z.brightness.coerceIn(1, 100),
                )
            }
        } else {
            val zonedTargets = assignZonesViewerRelative(activeProfile)
            val fallbackZoneOrder = zonedTargets.map { it.zone }
            val byId = scene.assignments.associateBy { it.hueLightId }
            val orderedSource = if (byId.keys.containsAll(zonedTargets.map { it.target.id })) {
                zonedTargets.mapIndexed { idx, z ->
                    val a = byId.getValue(z.target.id)
                    z.zone to a
                }
            } else {
                scene.assignments.mapIndexed { idx, a ->
                    val zone = a.areaTag?.trim()?.lowercase()?.takeIf { it in setOf("left", "center", "right") }
                        ?: fallbackZoneOrder.getOrElse(idx) { "center" }
                    zone to a
                }
            }
            orderedSource.mapIndexed { idx, (zone, a) ->
                val normHex = MoodGenerationValidator.normalizeHexOrNull(a.hex)
                    ?: wirePalette[idx % wirePalette.size]
                val pIdx = wirePalette.indexOf(normHex).takeIf { it >= 0 } ?: (idx % wirePalette.size)
                GeneratedAreaAssignment(
                    area = normalizeAreaTitleCase(zone),
                    paletteIndex = pIdx,
                    hex = normHex,
                    brightness = (a.brightness * 100f).toInt().coerceIn(1, 100),
                )
            }
        }

        val generated = GeneratedMood(
            title = scene.title,
            sceneDescription = scene.sceneDescription?.takeIf { it.isNotBlank() }
                ?: scene.transcript?.takeIf { it.isNotBlank() }
                ?: scene.title,
            paletteHex = wirePalette,
            assignments = areaAssignments,
        )
        val mapped = mapToRoom(
            generated = generated,
            activeProfile = activeProfile,
            transcript = scene.transcript ?: scene.title,
        )
        return mapped.copy(
            scene = mapped.scene.copy(
                id = scene.id,
                sceneDescription = scene.sceneDescription ?: mapped.scene.sceneDescription,
                wirePaletteHex = scene.wirePaletteHex.ifEmpty { mapped.scene.wirePaletteHex },
                zoneAssignments = scene.zoneAssignments.ifEmpty { mapped.scene.zoneAssignments },
                pendingSync = scene.pendingSync,
                useCount = scene.useCount,
                createdAt = scene.createdAt,
                lastUsedAt = scene.lastUsedAt,
            ),
        )
    }
}

/**
 * Direct standalone Wear OS two-stage REST client for `gemini-4-hydrogen` at `thinkingLevel = "LOW"`.
 *
 * Never sets `thinkingBudget`, `MINIMAL`, `temperature`, `topP`, or `topK`, extracts text from
 * the first non-thought candidate part (`optBoolean("thought", false) == false`), enforces a
 * 5-second cooldown, and never retries HTTP `429` or `5xx` responses.
 */
class MoodGeneratorRepository(
    private val apiKeyProvider: () -> String = { BuildConfig.GEMINI_API_KEY },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val transport: GeminiHttpTransport = HttpUrlConnectionGeminiTransport(),
    private val isDebugBuild: Boolean = BuildConfig.DEBUG,
    private val debugLogger: (tag: String, message: String) -> Unit = { tag, message ->
        runCatching { Log.d(tag, message) }
    },
    private val infoLogger: (tag: String, message: String) -> Unit = { tag, message ->
        runCatching { Log.i(tag, message) }
    },
    private val warnLogger: (tag: String, message: String) -> Unit = { tag, message ->
        runCatching { Log.w(tag, message) }
    },
) : MoodGenerator {

    private val cooldownLock = Any()
    private var lastAttemptStartedAtMs: Long = Long.MIN_VALUE

    private fun logInfo(message: String) {
        runCatching { infoLogger(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { warnLogger(TAG, message) }
    }

    private fun logDebugLong(label: String, text: String) {
        logLong(
            tag = TAG,
            label = label,
            text = text,
            isDebug = isDebugBuild,
            sink = debugLogger,
        )
    }

    interface GeminiHttpTransport {
        fun postJson(url: String, apiKey: String, jsonBody: String): HttpResult
    }

    data class HttpResult(
        val statusCode: Int,
        val body: String,
        val latencyMs: Long,
    )

    override suspend fun generateMood(
        transcript: String,
        profile: AnchorId,
        lampCount: Int,
        onPhaseChanged: (MoodGenerationPhase) -> Unit,
    ): Result<GeneratedMood> {
        val cleanTranscript = transcript.trim()
        if (cleanTranscript.isEmpty()) {
            return Result.failure(MoodGenerationException.InvalidInput)
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            return Result.failure(MoodGenerationException.MissingApiKey)
        }

        synchronized(cooldownLock) {
            val now = clockMs()
            if (lastAttemptStartedAtMs != Long.MIN_VALUE) {
                val elapsed = now - lastAttemptStartedAtMs
                if (elapsed in 0L until cooldownMs) {
                    val remainingSec = ceil((cooldownMs - elapsed) / 1000.0).toInt().coerceAtLeast(1)
                    return Result.failure(MoodGenerationException.CooldownActive(remainingSec))
                }
            }
            lastAttemptStartedAtMs = now
        }

        return withContext(ioDispatcher) {
            runCatching {
                logDebugLong(
                    label = "Generate Start",
                    text = "transcript=\"$cleanTranscript\", profile=${profile.name}, lampCount=$lampCount",
                )
                onPhaseChanged(MoodGenerationPhase.PAINTING)
                val stage1 = runStage1(apiKey = apiKey, transcript = cleanTranscript, profile = profile)

                onPhaseChanged(MoodGenerationPhase.MIXING)
                val areas = MoodSpatialMapper.zonesForTargetCount(lampCount.coerceIn(1, 3))
                runStage2(
                    apiKey = apiKey,
                    stage1 = stage1,
                    profile = profile,
                    areas = areas,
                )
            }
        }
    }

    private data class StageHttpOutcome(
        val model: String,
        val result: HttpResult,
    )

    private data class CandidatePart(
        val index: Int,
        val isThought: Boolean,
        val text: String,
    )

    internal fun runStage1(
        apiKey: String,
        transcript: String,
        profile: AnchorId,
    ): Stage1SceneBrief {
        val userPrompt = buildStage1UserPrompt(transcript = transcript, profile = profile)
        logDebugLong("Stage 1 Prompt", userPrompt)

        val payload = buildStage1RequestJson(transcript = transcript, profile = profile)
        val outcome = executeStageChain(
            stageName = "Stage 1",
            models = STAGE1_MODELS,
            apiKey = apiKey,
            requestJson = payload,
        )
        logDebugLong("Stage 1 [${outcome.model}] Raw Response", prettyPrintJson(outcome.result.body))

        val extractedText = extractNonThoughtPartText(outcome.result.body, stageName = "Stage 1")
        val json = parseJsonObject(extractedText, stageName = "Stage 1")
        val brief = MoodGenerationValidator.validateStage1(
            rawTitle = json.optString("title", ""),
            rawDescription = json.optString("scene_description", ""),
            fallbackTranscript = transcript,
        )
        val thoughts = extractThoughtsTokenCount(outcome.result.body)
        logInfo(
            "Stage 1 [${outcome.model}] HTTP ${outcome.result.statusCode} in ${outcome.result.latencyMs}ms " +
                "(thoughts=$thoughts, title=\"${brief.title}\")",
        )
        logDebugLong(
            "Stage 1 Parsed",
            "title=\"${brief.title}\"\nscene_description=\"${brief.sceneDescription}\"",
        )
        return brief
    }

    internal fun runStage2(
        apiKey: String,
        stage1: Stage1SceneBrief,
        profile: AnchorId,
        areas: List<String> = MoodGenerationValidator.DEFAULT_AREAS,
    ): GeneratedMood {
        val userPrompt = buildStage2UserPrompt(stage1 = stage1, profile = profile, areas = areas)
        logDebugLong("Stage 2 Prompt", userPrompt)

        val payload = buildStage2RequestJson(stage1 = stage1, profile = profile, areas = areas)
        val outcome = executeStageChain(
            stageName = "Stage 2",
            models = STAGE2_MODELS,
            apiKey = apiKey,
            requestJson = payload,
        )
        logDebugLong("Stage 2 [${outcome.model}] Raw Response", prettyPrintJson(outcome.result.body))

        val extractedText = extractNonThoughtPartText(outcome.result.body, stageName = "Stage 2")
        val json = parseJsonObject(extractedText, stageName = "Stage 2")

        val rawPalette = mutableListOf<String>()
        val paletteArray = json.optJSONArray("palette_hex")
        if (paletteArray != null) {
            for (i in 0 until paletteArray.length()) {
                rawPalette += paletteArray.optString(i, "")
            }
        }

        val rawAssignments = mutableListOf<RawAreaAssignment>()
        val assignArray = json.optJSONArray("assignments")
        if (assignArray != null) {
            for (i in 0 until assignArray.length()) {
                val item = assignArray.optJSONObject(i) ?: continue
                val hasPaletteIdx = item.has("palette_index") && !item.isNull("palette_index")
                rawAssignments += RawAreaAssignment(
                    area = item.optString("area", ""),
                    paletteIndex = if (hasPaletteIdx) item.optInt("palette_index") else null,
                    hex = item.optString("hex", ""),
                    brightness = item.optInt("brightness", 70),
                )
            }
        }

        val mood = MoodGenerationValidator.validateStage2(
            rawTitle = json.optString("title", ""),
            rawPaletteHex = rawPalette,
            rawAssignments = rawAssignments,
            stage1 = stage1,
            areas = areas,
        )
        val thoughts = extractThoughtsTokenCount(outcome.result.body)
        logInfo(
            "Stage 2 [${outcome.model}] HTTP ${outcome.result.statusCode} in ${outcome.result.latencyMs}ms " +
                "(thoughts=$thoughts, stops=${mood.paletteHex.size}, title=\"${mood.title}\")",
        )
        val parsedSummary = buildString {
            append("title=\"").append(mood.title).append("\"\n")
            append("palette_hex=").append(mood.paletteHex.joinToString(", ", "[", "]")).append('\n')
            append("assignments:")
            for (a in mood.assignments) {
                append("\n  - area=").append(a.area)
                    .append(", hex=").append(a.hex)
                    .append(", palette_index=").append(a.paletteIndex)
                    .append(", brightness=").append(a.brightness)
            }
        }
        logDebugLong("Stage 2 Parsed MoodResult", parsedSummary)
        return mood
    }

    private fun executeStageChain(
        stageName: String,
        models: List<String>,
        apiKey: String,
        requestJson: String,
    ): StageHttpOutcome {
        for ((index, model) in models.withIndex()) {
            val hasNext = index < models.lastIndex
            val endpoint = endpointForModel(model)
            try {
                val result = transport.postJson(endpoint, apiKey, requestJson)
                if (result.statusCode in 200..299) {
                    if (index > 0) {
                        logInfo(
                            "$stageName fallback [$model] succeeded HTTP ${result.statusCode} in ${result.latencyMs}ms",
                        )
                    }
                    return StageHttpOutcome(model = model, result = result)
                }
                if (result.statusCode == HTTP_UNAVAILABLE_503 && hasNext) {
                    val nextModel = models[index + 1]
                    logWarn(
                        "$stageName HTTP 503 on $model in ${result.latencyMs}ms; falling back to $nextModel",
                    )
                    logDebugLong("$stageName ($model) HTTP 503 Body", prettyPrintJson(result.body))
                    continue
                }
                throw mapHttpFailure(stageName, model, result)
            } catch (timeout: SocketTimeoutException) {
                if (hasNext) {
                    val nextModel = models[index + 1]
                    logWarn(
                        "$stageName timeout on $model (${timeout.message}); falling back to $nextModel",
                    )
                    continue
                }
                logWarn("$stageName ($model) socket timeout (no fallback left): ${timeout.message}")
                throw MoodGenerationException.NetworkError("$stageName timed out: ${timeout.message}", timeout)
            } catch (io: IOException) {
                logWarn("$stageName ($model) network failure: ${io.message}")
                throw MoodGenerationException.NetworkError("$stageName network error: ${io.message}", io)
            }
        }
        throw MoodGenerationException.InvalidResponse("$stageName fallback chain exhausted")
    }

    private fun mapHttpFailure(
        stageName: String,
        modelName: String,
        result: HttpResult,
    ): MoodGenerationException {
        logWarn("$stageName ($modelName) HTTP ${result.statusCode} in ${result.latencyMs}ms")
        logDebugLong("$stageName ($modelName) Error HTTP ${result.statusCode} Body", prettyPrintJson(result.body))
        return when {
            result.statusCode == 429 -> MoodGenerationException.RateLimited
            result.statusCode >= 500 -> MoodGenerationException.ServerError(result.statusCode)
            else -> MoodGenerationException.InvalidResponse(
                "$stageName HTTP ${result.statusCode}: ${result.body.take(120)}",
            )
        }
    }

    private fun extractNonThoughtPartText(rawResponse: String, stageName: String): String {
        val root = try {
            JSONObject(rawResponse)
        } catch (t: Throwable) {
            throw MoodGenerationException.InvalidResponse("$stageName envelope is not valid JSON", t)
        }
        val candidates = root.optJSONArray("candidates")
            ?: throw MoodGenerationException.InvalidResponse("$stageName response missing candidates")
        if (candidates.length() == 0) {
            throw MoodGenerationException.InvalidResponse("$stageName returned empty candidates")
        }
        val content = candidates.optJSONObject(0)?.optJSONObject("content")
            ?: throw MoodGenerationException.InvalidResponse("$stageName candidate missing content")
        val parts = content.optJSONArray("parts")
            ?: throw MoodGenerationException.InvalidResponse("$stageName content missing parts")

        val collectedParts = mutableListOf<CandidatePart>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val isThought = part.optBoolean("thought", false)
            val rawText = part.optString("text", "")
            collectedParts += CandidatePart(index = i, isThought = isThought, text = rawText)
            logDebugLong("$stageName part[$i] thought=$isThought", rawText.ifBlank { "<blank>" })
        }

        val answerPart = collectedParts.firstOrNull { !it.isThought && it.text.isNotBlank() }
            ?: throw MoodGenerationException.InvalidResponse("$stageName had no non-thought text part")
        return MoodGenerationValidator.stripCodeFences(answerPart.text)
    }

    private fun extractThoughtsTokenCount(rawResponse: String): Int =
        runCatching {
            JSONObject(rawResponse)
                .optJSONObject("usageMetadata")
                ?.optInt("thoughtsTokenCount", -1)
                ?: -1
        }.getOrDefault(-1)

    private fun parseJsonObject(text: String, stageName: String): JSONObject =
        try {
            JSONObject(text)
        } catch (t: Throwable) {
            logWarn("$stageName returned malformed JSON")
            logDebugLong("$stageName Malformed JSON Text", text)
            throw MoodGenerationException.InvalidResponse("$stageName returned malformed JSON", t)
        }

    internal fun buildStage1UserPrompt(transcript: String, profile: AnchorId): String =
        "Profile: ${profile.name}\nUser request: $transcript"

    internal fun buildStage1RequestJson(transcript: String, profile: AnchorId): String {
        val schema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("title", JSONObject().put("type", "STRING"))
                    put("scene_description", JSONObject().put("type", "STRING"))
                },
            )
            put("required", JSONArray(listOf("title", "scene_description")))
        }
        return buildGenerateContentBody(
            systemInstruction = STAGE1_SYSTEM_INSTRUCTION,
            userPrompt = buildStage1UserPrompt(transcript, profile),
            responseSchema = schema,
            maxOutputTokens = STAGE1_MAX_OUTPUT_TOKENS,
        )
    }

    internal fun buildStage2UserPrompt(
        stage1: Stage1SceneBrief,
        profile: AnchorId,
        areas: List<String>,
    ): String = buildString {
        append("Profile: ").append(profile.name).append('\n')
        append("LampCount: ").append(areas.size).append('\n')
        append("Layout: ").append(areas.joinToString(", ")).append('\n')
        append("Title: ").append(stage1.title).append('\n')
        append("Description: ").append(stage1.sceneDescription)
    }

    internal fun buildStage2RequestJson(
        stage1: Stage1SceneBrief,
        profile: AnchorId,
        areas: List<String>,
    ): String {
        val assignmentSchema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put(
                        "area",
                        JSONObject()
                            .put("type", "STRING")
                            .put("enum", JSONArray(areas)),
                    )
                    put("palette_index", JSONObject().put("type", "INTEGER"))
                    put("hex", JSONObject().put("type", "STRING"))
                    put("brightness", JSONObject().put("type", "INTEGER"))
                },
            )
            put("required", JSONArray(listOf("area", "palette_index", "hex", "brightness")))
        }

        val schema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().apply {
                    put("title", JSONObject().put("type", "STRING"))
                    put(
                        "palette_hex",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("items", JSONObject().put("type", "STRING")),
                    )
                    put(
                        "assignments",
                        JSONObject()
                            .put("type", "ARRAY")
                            .put("items", assignmentSchema),
                    )
                },
            )
            put("required", JSONArray(listOf("title", "palette_hex", "assignments")))
        }

        return buildGenerateContentBody(
            systemInstruction = STAGE2_SYSTEM_INSTRUCTION,
            userPrompt = buildStage2UserPrompt(stage1, profile, areas),
            responseSchema = schema,
            maxOutputTokens = STAGE2_MAX_OUTPUT_TOKENS,
        )
    }

    private fun buildGenerateContentBody(
        systemInstruction: String,
        userPrompt: String,
        responseSchema: JSONObject,
        maxOutputTokens: Int,
    ): String {
        val generationConfig = JSONObject().apply {
            put("maxOutputTokens", maxOutputTokens)
            put("thinkingConfig", JSONObject().put("thinkingLevel", THINKING_LEVEL_LOW))
            put("responseMimeType", "application/json")
            put("responseSchema", responseSchema)
        }
        val body = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction)),
                ),
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt))),
                ),
            )
            put("generationConfig", generationConfig)
        }
        return body.toString()
    }

    class HttpUrlConnectionGeminiTransport(
        private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    ) : GeminiHttpTransport {
        override fun postJson(url: String, apiKey: String, jsonBody: String): HttpResult {
            val startedMs = System.currentTimeMillis()
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doInput = true
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            return try {
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val latency = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                HttpResult(statusCode = code, body = body, latencyMs = latency)
            } finally {
                connection.disconnect()
            }
        }
    }

    companion object {
        const val TAG = "MoodGen"
        const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
        const val MODEL_HYDROGEN = "gemini-4-hydrogen"
        const val MODEL_FLASH_3_8 = "gemini-3.8-flash"

        fun endpointForModel(model: String): String =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val ENDPOINT_FLASH_LITE = endpointForModel(MODEL_FLASH_LITE)
        val ENDPOINT_HYDROGEN = endpointForModel(MODEL_HYDROGEN)
        val ENDPOINT_FLASH_3_8 = endpointForModel(MODEL_FLASH_3_8)

        val STAGE1_MODELS = listOf(MODEL_FLASH_LITE, MODEL_HYDROGEN)
        val STAGE2_MODELS = listOf(MODEL_HYDROGEN, MODEL_FLASH_3_8, MODEL_FLASH_LITE)

        const val HTTP_UNAVAILABLE_503 = 503
        const val STAGE1_MAX_OUTPUT_TOKENS = 1536
        const val STAGE2_MAX_OUTPUT_TOKENS = 2048
        const val THINKING_LEVEL_LOW = "LOW"
        const val DEFAULT_COOLDOWN_MS = 5_000L
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 15_000
        const val MAX_LOG_CHUNK_CHARS = 3_500

        /**
         * Logs long debug payloads cleanly under [tag] by splitting text over 3500 chars into
         * numbered chunks when running a debug build (`BuildConfig.DEBUG`). Never logs auth keys.
         */
        fun logLong(
            tag: String,
            label: String,
            text: String,
            isDebug: Boolean = BuildConfig.DEBUG,
            sink: (String, String) -> Unit = { logTag, message ->
                runCatching { Log.d(logTag, message) }
            },
        ) {
            if (!isDebug) return
            if (text.length <= MAX_LOG_CHUNK_CHARS) {
                runCatching { sink(tag, "$label:\n$text") }
                return
            }
            val chunks = text.chunked(MAX_LOG_CHUNK_CHARS)
            chunks.forEachIndexed { idx, chunk ->
                runCatching { sink(tag, "$label [${idx + 1}/${chunks.size}]:\n$chunk") }
            }
        }

        internal fun prettyPrintJson(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "<empty>"
            return runCatching {
                when {
                    trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                    trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                    else -> raw
                }
            }.getOrDefault(raw)
        }

        private val STAGE1_SYSTEM_INSTRUCTION = """
            You are a creative visual director and lighting concept designer. Given a user's spoken lighting request for their COUCH living room setup:
            1. Produce a short, clean `title` (2-5 words) that stays close to the user's original words.
            2. Identify the most important visual or symbolic aspect of the request and write a concise `scene_description` (2-3 sentences):
               - For atmospheric, nature, or mood prompts (e.g., seasons, places, emotions), paint the sky/ambient light, natural or architectural elements, and color nuances (e.g., soft pastels, golden hour, deep twilight).
               - For events, sports matches, countries, teams, holidays, or named themes (e.g., a football match between two nations), explicitly call out the iconic colors and stripe/pattern order of the relevant flags, jerseys, or symbols first before adding ambient context.
        """.trimIndent()

        private val STAGE2_SYSTEM_INSTRUCTION = """
            You are a master painter and architectural lighting colorist skilled in color theory, complementary/analogous/split-complementary harmonies, flag/team color fidelity, and Philips Hue RGB LED rendering (Gamut C).

            Given a scene title, visual description, COUCH room anchor, and the user's spatial room zones (`Left`, `Center`, `Right`):
            1. Compose an ordered cyclic `palette_hex` array of 3 to 6 valid `#RRGGBB` colors:
               - For atmospheric moods, order stops smoothly so adjacent hues blend harmoniously around the watch's rotating color wheel.
               - For symbolic/flag motifs, preserve the full recognizable color sequence in order (repeating a separator color such as `#FFFFFF` when part of flag stripes so rotating the wheel cycles cleanly across all team/flag colors).
            2. Avoid muddy browns, dull grays, or near-black hex values (LED bulbs render dark hex codes poorly; express dimness via `brightness` instead).
            3. Preselect one color from `palette_hex` (referencing its exact `palette_index` and `hex`) plus a `brightness` (`1..100`) for each zone in `assignments` (`Left`, `Center`, `Right`):
               - When `palette_hex` has more colors than physical lamps (e.g., 5 palette stops for 3 lamps), choose the 3 most iconic and spatially balanced colors for the initial room view while leaving the remaining colors in `palette_hex` for wheel rotation.
               - Place the focal/bridge hue on `Center` and harmonizing or contrasting accents on `Left` and `Right`.
        """.trimIndent()
    }
}
