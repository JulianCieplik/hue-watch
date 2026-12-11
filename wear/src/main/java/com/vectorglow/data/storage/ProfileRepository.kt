package com.vectorglow.data.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.animation.CyclicPalette
import com.vectorglow.domain.gesture.ZoneTargeting
import com.vectorglow.domain.math.SpatialFieldProjector
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

private val Context.vectorGlowDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vectorglow_prefs",
)

@Serializable
data class PersistedSettings(
    val activeAnchor: AnchorId = AnchorId.COUCH,
    val forearmAxis: ForearmAxis = ForearmAxis.PLUS_X,
    val profiles: Map<AnchorId, AnchorProfile> = DefaultProfiles.createDefaultProfiles(),
    val savedScenes: List<MoodScene> = emptyList(),
    val backendBaseUrlOverride: String? = null,
)

/**
 * Pure outbox & server reconciliation rules for `PersistedSettings.savedScenes`.
 */
object SceneSyncReconciler {
    private val BROWSE_ORDER_COMPARATOR = compareByDescending<MoodScene> { it.effectiveCreatedAtMs() }
        .thenBy { it.title.lowercase() }
        .thenBy { it.id }

    fun sortBrowseOrder(scenes: List<MoodScene>): List<MoodScene> =
        scenes.sortedWith(BROWSE_ORDER_COMPARATOR)

    fun upsertLocalPendingScene(
        existingScenes: List<MoodScene>,
        newScene: MoodScene,
    ): List<MoodScene> {
        val pendingScene = newScene.copy(
            anchorProfile = AnchorId.COUCH,
            pendingSync = true,
            createdAtMs = newScene.effectiveCreatedAtMs(),
        )
        val filtered = existingScenes.filterNot { it.id == pendingScene.id }
        return sortBrowseOrder(listOf(pendingScene) + filtered)
    }

    fun markSceneSynced(
        existingScenes: List<MoodScene>,
        clientId: String,
        serverScene: MoodScene? = null,
    ): List<MoodScene> = sortBrowseOrder(
        existingScenes.map { existing ->
            if (existing.id != clientId) {
                existing
            } else if (serverScene != null) {
                val resolvedCreatedAt = serverScene.createdAt ?: existing.createdAt
                val resolvedCreatedAtMs = serverScene.effectiveCreatedAtMs().takeIf { it > 0L }
                    ?: existing.effectiveCreatedAtMs()
                existing.copy(
                    anchorProfile = AnchorId.COUCH,
                    pendingSync = false,
                    useCount = serverScene.useCount,
                    createdAt = resolvedCreatedAt,
                    createdAtMs = resolvedCreatedAtMs,
                    lastUsedAt = serverScene.lastUsedAt ?: existing.lastUsedAt,
                )
            } else {
                existing.copy(
                    anchorProfile = AnchorId.COUCH,
                    pendingSync = false,
                    createdAtMs = existing.effectiveCreatedAtMs(),
                )
            }
        },
    )

    /**
     * Replaces local `pendingSync == false` entries with [serverScenes] (propagating server-side
     * deletions) while preserving any local `pendingSync == true` entries not yet returned by server,
     * and orders the browse list stably by `createdAt DESC, title ASC, id ASC` so usage updates
     * never jump selected moods to index 0.
     */
    fun reconcileWithServer(
        localScenes: List<MoodScene>,
        serverScenes: List<MoodScene>,
    ): List<MoodScene> {
        val localById = localScenes.associateBy { it.id }
        val normalizedServer = serverScenes
            .distinctBy { it.id }
            .map { server ->
                val local = localById[server.id]
                val resolvedCreatedAt = server.createdAt ?: local?.createdAt
                val resolvedCreatedAtMs = server.effectiveCreatedAtMs().takeIf { it > 0L }
                    ?: local?.effectiveCreatedAtMs()
                    ?: 0L
                server.copy(
                    anchorProfile = AnchorId.COUCH,
                    pendingSync = false,
                    createdAt = resolvedCreatedAt,
                    createdAtMs = resolvedCreatedAtMs,
                )
            }
        val serverIds = normalizedServer.map { it.id }.toSet()
        val survivingPending = localScenes
            .filter { it.pendingSync && it.id !in serverIds }
            .distinctBy { it.id }
            .map { it.copy(createdAtMs = it.effectiveCreatedAtMs()) }
        return sortBrowseOrder(survivingPending + normalizedServer)
    }

    fun updateSceneUsage(
        existingScenes: List<MoodScene>,
        updatedScene: MoodScene,
    ): List<MoodScene> = sortBrowseOrder(
        existingScenes.map { existing ->
            if (existing.id == updatedScene.id) {
                existing.copy(
                    useCount = updatedScene.useCount,
                    lastUsedAt = updatedScene.lastUsedAt ?: existing.lastUsedAt,
                    createdAt = existing.createdAt ?: updatedScene.createdAt,
                    createdAtMs = existing.effectiveCreatedAtMs().takeIf { it > 0L }
                        ?: updatedScene.effectiveCreatedAtMs(),
                    pendingSync = false,
                )
            } else {
                existing
            }
        },
    )
}

interface MoodSceneStore {
    suspend fun getSavedScenes(): List<MoodScene>
    suspend fun saveGeneratedMoodScene(scene: MoodScene)
    suspend fun markSceneSynced(clientId: String, serverScene: MoodScene? = null)
    suspend fun reconcileServerMoods(serverScenes: List<MoodScene>)
    suspend fun updateSceneUsage(updatedScene: MoodScene)
}

/**
 * Tracks one-time startup migration flags in `SharedPreferences` so saved moods generated after
 * clean-slate reset persist normally across restarts.
 */
interface MigrationFlagStore {
    fun isCleanMoodResetV1Applied(): Boolean
    fun markCleanMoodResetV1Applied()
}

class SharedPreferencesMigrationFlagStore(
    context: Context,
    prefsName: String = PREFS_NAME,
) : MigrationFlagStore {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun isCleanMoodResetV1Applied(): Boolean =
        prefs.getBoolean(KEY_CLEAN_MOOD_RESET_V1_APPLIED, false)

    override fun markCleanMoodResetV1Applied() {
        prefs.edit().putBoolean(KEY_CLEAN_MOOD_RESET_V1_APPLIED, true).apply()
    }

    companion object {
        const val PREFS_NAME = "vectorglow_migration_prefs"
        const val KEY_CLEAN_MOOD_RESET_V1_APPLIED = "cleanMoodResetV1Applied"
    }
}

/**
 * Pure JSON codec + migration logic + Android DataStore wrapper for calibrated COUCH profile
 * and scenes.
 */
object SettingsCodec {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
        coerceInputValues = true
    }

    fun encodeSettings(settings: PersistedSettings): String = json.encodeToString(settings)

    fun decodeSettings(raw: String): PersistedSettings = json.decodeFromString(raw)

    fun encodeScene(scene: MoodScene): String = json.encodeToString(scene)

    fun decodeScene(raw: String): MoodScene = json.decodeFromString(raw)

    internal fun isSceneIdMissing(id: String): Boolean =
        id.isBlank() || id.trim().equals("null", ignoreCase = true)

    fun needsSceneIdBackfill(settings: PersistedSettings): Boolean =
        settings.savedScenes.any { isSceneIdMissing(it.id) }

    /**
     * Detects legacy Phase 1 persisted `savedScenes` JSON entries that predate client UUIDv4 `id`
     * (including missing keys, JSON `null`, or blank IDs) so DataStore can persist stable
     * backfilled IDs once without touching `COUCH` calibration.
     */
    fun hasLegacyMissingZoneVectors(rawJson: String?): Boolean {
        if (rawJson.isNullOrBlank()) return false
        return runCatching {
            val root = JSONObject(rawJson)
            val profiles = root.optJSONObject("profiles") ?: return false
            val couch = profiles.optJSONObject("COUCH") ?: return false
            !couch.has("zone_vectors")
        }.getOrDefault(false)
    }

    fun hasLegacyScenesMissingIds(rawJson: String?): Boolean {
        if (rawJson.isNullOrBlank()) return false
        return runCatching {
            val arr = JSONObject(rawJson).optJSONArray("savedScenes") ?: return false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.has("id") || obj.isNull("id")) return true
                if (isSceneIdMissing(obj.optString("id", ""))) return true
            }
            false
        }.getOrDefault(false)
    }

    private fun close(a: Float, b: Float): Boolean = kotlin.math.abs(a - b) < 1e-3f

    private fun hasNonFixedRingOffsets(profile: AnchorProfile): Boolean {
        if (profile.targets.isEmpty()) return false
        return profile.targets.anyIndexedZoneMismatch()
    }

    private fun List<LightTarget>.anyIndexedZoneMismatch(): Boolean = mapIndexed { idx, target ->
        val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(idx)
        val zone = DefaultProfiles.areaTagForUx(coord.uX)
        val expected = CyclicPalette.defaultPinOffsetForZone(zone)
        val pin = target.pinnedPaletteOffset
        pin == null || !close(pin, expected)
    }.any { it }

    fun hasLegacyQuarterTurnOffsets(profile: AnchorProfile): Boolean {
        if (profile.targets.size != 3) return false
        val offsets = profile.targets.mapNotNull { it.pinnedPaletteOffset }
        if (offsets.size != 3) return false

        val byZone = profile.targets.associate { target ->
            val zone = (target.coordinate?.let { DefaultProfiles.areaTagForUx(it.uX) } ?: target.areaTag).lowercase()
            zone to target.pinnedPaletteOffset!!
        }
        val legacyZoned = byZone.size == 3 &&
            close(byZone["left"] ?: -1f, 0.75f) &&
            close(byZone["center"] ?: -1f, 0.00f) &&
            close(byZone["right"] ?: -1f, 0.25f)

        val sortedOffsets = offsets.sorted()
        val legacyNinetySeq =
            close(sortedOffsets[0], 0.00f) &&
                close(sortedOffsets[1], 0.25f) &&
                close(sortedOffsets[2], 0.75f)

        return legacyZoned || legacyNinetySeq
    }

    private fun containsLegacyDummyMac(targets: List<LightTarget>): Boolean =
        targets.any { it.id.uppercase() in DefaultProfiles.legacyDummyLightIdSet }

    private fun containsLegacyDummyMacScene(scene: MoodScene): Boolean =
        scene.assignments.any { it.hueLightId.uppercase() in DefaultProfiles.legacyDummyLightIdSet }

    fun needsMacMigration(settings: PersistedSettings): Boolean {
        if (settings.activeAnchor != AnchorId.COUCH) return true
        if (AnchorId.BED in settings.profiles) return true

        val couch = settings.profiles[AnchorId.COUCH] ?: return true
        val staleCouch = couch.targets.isEmpty() ||
            containsLegacyDummyMac(couch.targets) ||
            couch.targets.any { it.coordinate == null } ||
            hasNonFixedRingOffsets(couch)

        val staleScenes = settings.savedScenes.any { scene ->
            containsLegacyDummyMacScene(scene) || scene.anchorProfile == AnchorId.BED
        }
        return staleCouch || staleScenes
    }

    /**
     * One-time clean-slate reset migration:
     * - Drops legacy `BED` profile data and locks `activeAnchor = COUCH`.
     * - Clears all previously persisted saved moods (`savedScenes = emptyList()`).
     * - Strictly preserves `COUCH` calibration (MACs, calibrated 3D vectors, L/C/R coordinates)
     *   while normalizing `pinnedPaletteOffset` to the clean 12 / 4 / 8 (`120°`) layout.
     */
    fun migrateForCleanMoodResetV1(settings: PersistedSettings): PersistedSettings {
        val rawCouch = settings.profiles[AnchorId.COUCH]
        val alignedCouch = normalizeCouchProfile(rawCouch).let { couch ->
            if (rawCouch != null && !containsLegacyDummyMac(rawCouch.targets)) {
                ZoneTargeting.backfillMissingZoneVectors(couch)
            } else {
                couch
            }
        }
        return settings.copy(
            activeAnchor = AnchorId.COUCH,
            profiles = mapOf(AnchorId.COUCH to alignedCouch),
            savedScenes = emptyList(),
        )
    }

    /**
     * Enforces COUCH-only profiles (ignoring legacy `BED` data without altering `COUCH`),
     * replaces legacy Phase 1 dummy MACs, backfills missing coordinates, and enforces fixed
     * 12 / 4 / 8 (`0.0`, `1/3`, `2/3`) ring offsets across all states.
     */
    fun migrateIfNeeded(
        settings: PersistedSettings,
        applyCleanMoodResetV1: Boolean = false,
        backfillZoneVectorsFromTargets: Boolean = false,
    ): PersistedSettings {
        if (applyCleanMoodResetV1) {
            return migrateForCleanMoodResetV1(settings)
        }
        val needsMac = needsMacMigration(settings)
        val needsIds = needsSceneIdBackfill(settings)
        if (!needsMac && !needsIds && !backfillZoneVectorsFromTargets) return settings

        val alignedCouch = if (needsMac) {
            normalizeCouchProfile(settings.profiles[AnchorId.COUCH])
        } else {
            settings.profiles[AnchorId.COUCH] ?: normalizeCouchProfile(null)
        }.let { couch ->
            if (backfillZoneVectorsFromTargets || needsMac) {
                ZoneTargeting.backfillMissingZoneVectors(couch)
            } else {
                couch
            }
        }
        val cleanedScenes = settings.savedScenes
            .let { scenes ->
                if (needsMac) {
                    scenes.filterNot { scene ->
                        containsLegacyDummyMacScene(scene) || scene.anchorProfile == AnchorId.BED
                    }
                } else {
                    scenes
                }
            }
            .map { scene ->
                if (isSceneIdMissing(scene.id)) {
                    scene.copy(id = UUID.randomUUID().toString())
                } else {
                    scene
                }
            }

        return settings.copy(
            activeAnchor = AnchorId.COUCH,
            profiles = mapOf(AnchorId.COUCH to alignedCouch),
            savedScenes = SceneSyncReconciler.sortBrowseOrder(cleanedScenes),
        )
    }

    private fun normalizeCouchProfile(rawCouch: AnchorProfile?): AnchorProfile {
        val defaultCouch = DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
        if (rawCouch == null || rawCouch.targets.isEmpty() || containsLegacyDummyMac(rawCouch.targets)) {
            return defaultCouch
        }
        return rawCouch.copy(
            id = AnchorId.COUCH,
            targets = rawCouch.targets.mapIndexed { idx, target ->
                val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(idx)
                val resolvedZone = DefaultProfiles.areaTagForUx(coord.uX)
                target.copy(
                    coordinate = coord,
                    areaTag = resolvedZone,
                    name = DefaultProfiles.displayNameForUx(coord.uX),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(resolvedZone),
                )
            },
        )
    }
}

class ProfileRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val migrationFlags: MigrationFlagStore,
) : MoodSceneStore {

    constructor(
        context: Context,
        migrationFlags: MigrationFlagStore = SharedPreferencesMigrationFlagStore(context),
    ) : this(context.vectorGlowDataStore, migrationFlags)

    private val settingsKey = stringPreferencesKey("persisted_settings_v1")
    private val migrationMutex = Mutex()

    val settingsFlow: Flow<PersistedSettings> = dataStore.data
        .transform { prefs ->
            emit(migrateAndResolve(prefs))
        }
        .distinctUntilChanged()

    private suspend fun migrateAndResolve(prefs: Preferences): PersistedSettings =
        migrationMutex.withLock {
            migrateAndResolveLocked(prefs)
        }

    private suspend fun migrateAndResolveLocked(prefs: Preferences): PersistedSettings {
        val raw = prefs[settingsKey]
        val decoded = if (raw.isNullOrBlank()) {
            PersistedSettings()
        } else {
            runCatching { SettingsCodec.decodeSettings(raw) }
                .getOrElse { PersistedSettings() }
        }
        val needsCleanReset = !migrationFlags.isCleanMoodResetV1Applied()
        val needsIdBackfill = !needsCleanReset &&
            (SettingsCodec.hasLegacyScenesMissingIds(raw) || SettingsCodec.needsSceneIdBackfill(decoded))
        val needsZoneBackfill = !needsCleanReset && SettingsCodec.hasLegacyMissingZoneVectors(raw)
        val needsMigration = needsCleanReset || needsIdBackfill || needsZoneBackfill || SettingsCodec.needsMacMigration(decoded)
        if (!needsMigration) {
            val sorted = SceneSyncReconciler.sortBrowseOrder(decoded.savedScenes)
            return if (sorted == decoded.savedScenes) decoded else decoded.copy(savedScenes = sorted)
        }
        var resolvedSettings = SettingsCodec.migrateIfNeeded(
            decoded,
            applyCleanMoodResetV1 = needsCleanReset,
            backfillZoneVectorsFromTargets = needsZoneBackfill,
        )
        dataStore.edit { mutablePrefs ->
            val latestRaw = mutablePrefs[settingsKey]
            val source = if (latestRaw == raw) {
                resolvedSettings
            } else {
                val latestDecoded = if (latestRaw.isNullOrBlank()) {
                    PersistedSettings()
                } else {
                    runCatching { SettingsCodec.decodeSettings(latestRaw) }
                        .getOrElse { PersistedSettings() }
                }
                SettingsCodec.migrateIfNeeded(
                    latestDecoded,
                    applyCleanMoodResetV1 = needsCleanReset,
                    backfillZoneVectorsFromTargets = needsZoneBackfill,
                )
            }
            resolvedSettings = source.copy(
                savedScenes = SceneSyncReconciler.sortBrowseOrder(source.savedScenes),
            )
            mutablePrefs[settingsKey] = SettingsCodec.encodeSettings(resolvedSettings)
        }
        if (needsCleanReset) {
            migrationFlags.markCleanMoodResetV1Applied()
        }
        return resolvedSettings
    }

    suspend fun setForearmAxis(axis: ForearmAxis) {
        updateSettings { it.copy(forearmAxis = axis) }
    }

    suspend fun setBackendBaseUrlOverride(url: String?) {
        val cleaned = url?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        updateSettings { it.copy(backendBaseUrlOverride = cleaned) }
    }

    suspend fun saveCalibratedZoneVector(
        zone: RoomZone,
        calibratedVector: Vec3,
    ) {
        val normalizedVec = calibratedVector.normalized()
        if (normalizedVec == Vec3.ZERO) return

        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val updatedZoneVectors = profile.zoneVectors + (zone to normalizedVec)
            val updatedTargets = profile.targets.map { target ->
                if (RoomZone.forTarget(target) == zone) {
                    target.copy(directionVector = normalizedVec)
                } else {
                    target
                }
            }
            val updatedProfile = profile.copy(
                id = AnchorId.COUCH,
                targets = updatedTargets,
                zoneVectors = updatedZoneVectors,
            )
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to updatedProfile),
            )
        }
    }

    suspend fun saveCalibratedVector(
        targetId: String,
        calibratedVector: Vec3,
    ) {
        val normalizedId = targetId.trim().uppercase()
        if (normalizedId.isEmpty()) return
        val normalizedVec = calibratedVector.normalized()
        if (normalizedVec == Vec3.ZERO) return

        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            var matched = false
            val updatedTargets = profile.targets.map { target ->
                if (target.id.trim().uppercase() == normalizedId) {
                    matched = true
                    target.copy(
                        id = normalizedId,
                        directionVector = normalizedVec,
                    )
                } else {
                    target
                }
            }.let { list ->
                if (matched) {
                    list
                } else {
                    val coord = DefaultProfiles.presetZoneCoordinate(list.size)
                    val area = DefaultProfiles.areaTagForUx(coord.uX)
                    list + LightTarget(
                        id = normalizedId,
                        name = DefaultProfiles.displayNameForUx(coord.uX),
                        areaTag = area,
                        directionVector = normalizedVec,
                        pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(area),
                        coordinate = coord,
                    )
                }
            }

            // Preserve any existing mapped (u_x, w_y) room coordinates; only project targets missing coordinates.
            val finalTargets = if (updatedTargets.all { it.coordinate != null }) {
                updatedTargets
            } else {
                val projected = SpatialFieldProjector.project(updatedTargets)
                    .associateBy { it.id.trim().uppercase() }
                updatedTargets.mapIndexed { idx, target ->
                    if (target.coordinate != null) {
                        target
                    } else {
                        val coord = projected[target.id.trim().uppercase()]?.coordinate
                            ?: DefaultProfiles.presetZoneCoordinate(idx)
                        val area = DefaultProfiles.areaTagForUx(coord.uX)
                        target.copy(
                            coordinate = coord,
                            areaTag = area,
                            name = DefaultProfiles.displayNameForUx(coord.uX),
                            pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(area),
                        )
                    }
                }
            }
            val updatedProfile = profile.copy(
                id = AnchorId.COUCH,
                targets = finalTargets,
            )
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to updatedProfile),
            )
        }
    }

    suspend fun saveMappedLayout(mappedTargets: List<LightTarget>) {
        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val normalizedTargets = mappedTargets.mapIndexed { idx, target ->
                val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(idx)
                val clampedCoord = BulbCoordinate(
                    uX = coord.uX.coerceIn(0.05f, 0.95f),
                    wY = coord.wY.coerceIn(0.10f, 0.90f),
                )
                val area = DefaultProfiles.areaTagForUx(clampedCoord.uX)
                target.copy(
                    coordinate = clampedCoord,
                    areaTag = area,
                    name = DefaultProfiles.displayNameForUx(clampedCoord.uX),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(area),
                )
            }
            val updatedProfile = profile.copy(id = AnchorId.COUCH, targets = normalizedTargets)
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to updatedProfile),
            )
        }
    }

    suspend fun ensureTargetsPopulated(targetsByMac: List<String>) {
        val normalizedIncoming = targetsByMac
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (normalizedIncoming.isEmpty()) return

        val incomingSet = normalizedIncoming.toSet()
        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val hasRealBondedMacs = incomingSet.any { it !in DefaultProfiles.defaultLightIdSet } ||
                profile.targets.any { it.id.trim().uppercase() !in DefaultProfiles.defaultLightIdSet }

            // Drop unbonded default placeholder MACs once real bonded Hue MACs exist, while strictly
            // preserving all saved/calibrated vectors and room coordinates for existing bulbs.
            val survivingTargets = profile.targets.mapNotNull { target ->
                val normalizedId = target.id.trim().uppercase()
                val isUnbondedDefault = hasRealBondedMacs &&
                    normalizedId in DefaultProfiles.defaultLightIdSet &&
                    normalizedId !in incomingSet
                if (isUnbondedDefault) {
                    null
                } else {
                    if (target.id == normalizedId) target else target.copy(id = normalizedId)
                }
            }

            val existingById = survivingTargets.associateBy { it.id }
            val missing = normalizedIncoming.filter { it !in existingById }
            val combined = survivingTargets.toMutableList()
            missing.forEach { mac ->
                val slotIdx = combined.size
                val coord = DefaultProfiles.presetZoneCoordinate(slotIdx)
                val area = DefaultProfiles.areaTagForUx(coord.uX)
                combined += LightTarget(
                    id = mac,
                    name = DefaultProfiles.displayNameForUx(coord.uX),
                    areaTag = area,
                    directionVector = Vec3(
                        (coord.uX - 0.5f) * 1.3f,
                        0.72f,
                        (coord.wY - 0.5f) * 1.1f,
                    ).normalized(),
                    pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(area),
                    coordinate = coord,
                )
            }

            val updatedProfile = profile.copy(id = AnchorId.COUCH, targets = combined)
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to updatedProfile),
            )
        }
    }

    override suspend fun getSavedScenes(): List<MoodScene> = migrationMutex.withLock {
        val prefs = dataStore.data.firstOrNull() ?: return@withLock emptyList()
        SceneSyncReconciler.sortBrowseOrder(migrateAndResolveLocked(prefs).savedScenes)
    }

    suspend fun saveScene(scene: MoodScene) {
        val couchScene = scene.copy(
            anchorProfile = AnchorId.COUCH,
            createdAtMs = scene.effectiveCreatedAtMs(),
        )
        updateSettings { current ->
            val filtered = current.savedScenes.filterNot { it.id == couchScene.id }
            current.copy(savedScenes = SceneSyncReconciler.sortBrowseOrder(listOf(couchScene) + filtered))
        }
    }

    override suspend fun saveGeneratedMoodScene(scene: MoodScene) {
        val couchScene = scene.copy(anchorProfile = AnchorId.COUCH, pendingSync = true)
        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val updatedTargets = profile.targets.mapIndexed { idx, target ->
                val zone = target.coordinate?.let { DefaultProfiles.areaTagForUx(it.uX) }
                    ?: target.areaTag.takeIf { it.isNotBlank() }
                    ?: when (idx % 3) {
                        0 -> "left"
                        1 -> "center"
                        else -> "right"
                    }
                target.copy(pinnedPaletteOffset = CyclicPalette.defaultPinOffsetForZone(zone))
            }
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to profile.copy(targets = updatedTargets)),
                savedScenes = SceneSyncReconciler.upsertLocalPendingScene(current.savedScenes, couchScene),
            )
        }
    }

    override suspend fun markSceneSynced(clientId: String, serverScene: MoodScene?) {
        updateSettings { current ->
            current.copy(
                savedScenes = SceneSyncReconciler.markSceneSynced(
                    existingScenes = current.savedScenes,
                    clientId = clientId,
                    serverScene = serverScene,
                ),
            )
        }
    }

    override suspend fun reconcileServerMoods(serverScenes: List<MoodScene>) {
        updateSettings { current ->
            current.copy(
                savedScenes = SceneSyncReconciler.reconcileWithServer(
                    localScenes = current.savedScenes,
                    serverScenes = serverScenes,
                ),
            )
        }
    }

    override suspend fun updateSceneUsage(updatedScene: MoodScene) {
        updateSettings { current ->
            current.copy(
                savedScenes = SceneSyncReconciler.updateSceneUsage(
                    existingScenes = current.savedScenes,
                    updatedScene = updatedScene,
                ),
            )
        }
    }

    suspend fun resetDefaults() {
        updateSettings { PersistedSettings() }
    }

    private suspend fun updateSettings(transform: (PersistedSettings) -> PersistedSettings) {
        migrationMutex.withLock {
            val needsCleanReset = !migrationFlags.isCleanMoodResetV1Applied()
            dataStore.edit { prefs ->
                val raw = prefs[settingsKey]
                val current = if (raw.isNullOrBlank()) {
                    PersistedSettings()
                } else {
                    runCatching { SettingsCodec.decodeSettings(raw) }
                        .getOrElse { PersistedSettings() }
                }
                val migrated = SettingsCodec.migrateIfNeeded(
                    current,
                    applyCleanMoodResetV1 = needsCleanReset,
                )
                prefs[settingsKey] = SettingsCodec.encodeSettings(transform(migrated))
            }
            if (needsCleanReset) {
                migrationFlags.markCleanMoodResetV1Applied()
            }
        }
    }
}
