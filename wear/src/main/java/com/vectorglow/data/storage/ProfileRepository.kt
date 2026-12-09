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
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.animation.CyclicPalette
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.vectorGlowDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vectorglow_prefs",
)

@Serializable
data class PersistedSettings(
    val activeAnchor: AnchorId = AnchorId.COUCH,
    val forearmAxis: ForearmAxis = ForearmAxis.PLUS_X,
    val profiles: Map<AnchorId, AnchorProfile> = DefaultProfiles.createDefaultProfiles(),
    val savedScenes: List<MoodScene> = emptyList(),
)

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
    }

    fun encodeSettings(settings: PersistedSettings): String = json.encodeToString(settings)

    fun decodeSettings(raw: String): PersistedSettings = json.decodeFromString(raw)

    fun encodeScene(scene: MoodScene): String = json.encodeToString(scene)

    fun decodeScene(raw: String): MoodScene = json.decodeFromString(raw)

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
        val alignedCouch = normalizeCouchProfile(settings.profiles[AnchorId.COUCH])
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
    ): PersistedSettings {
        if (applyCleanMoodResetV1) {
            return migrateForCleanMoodResetV1(settings)
        }
        if (!needsMacMigration(settings)) return settings

        val alignedCouch = normalizeCouchProfile(settings.profiles[AnchorId.COUCH])
        val filteredScenes = settings.savedScenes.filterNot { scene ->
            containsLegacyDummyMacScene(scene) || scene.anchorProfile == AnchorId.BED
        }

        return settings.copy(
            activeAnchor = AnchorId.COUCH,
            profiles = mapOf(AnchorId.COUCH to alignedCouch),
            savedScenes = filteredScenes,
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

class ProfileRepository(
    private val context: Context,
    private val migrationFlags: MigrationFlagStore = SharedPreferencesMigrationFlagStore(context),
) {

    private val settingsKey = stringPreferencesKey("persisted_settings_v1")
    private val migrationLock = Any()

    val settingsFlow: Flow<PersistedSettings> = context.vectorGlowDataStore.data
        .map { prefs ->
            val raw = prefs[settingsKey]
            val decoded = if (raw.isNullOrBlank()) {
                PersistedSettings()
            } else {
                runCatching { SettingsCodec.decodeSettings(raw) }
                    .getOrElse { PersistedSettings() }
            }
            decoded to !migrationFlags.isCleanMoodResetV1Applied()
        }
        .onEach { (decoded, needsCleanReset) ->
            if (needsCleanReset || SettingsCodec.needsMacMigration(decoded)) {
                updateSettings { current ->
                    SettingsCodec.migrateIfNeeded(current, applyCleanMoodResetV1 = needsCleanReset)
                }
                if (needsCleanReset) {
                    migrationFlags.markCleanMoodResetV1Applied()
                }
            }
        }
        .map { (decoded, needsCleanReset) ->
            SettingsCodec.migrateIfNeeded(decoded, applyCleanMoodResetV1 = needsCleanReset)
        }

    suspend fun setForearmAxis(axis: ForearmAxis) {
        updateSettings { it.copy(forearmAxis = axis) }
    }

    suspend fun saveCalibratedVector(
        targetId: String,
        calibratedVector: Vec3,
    ) {
        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val updatedTargets = profile.targets.map { target ->
                if (target.id == targetId) {
                    target.copy(directionVector = calibratedVector.normalized())
                } else {
                    target
                }
            }
            val projected = DefaultProfiles.withProjectedCoordinates(
                profile.copy(targets = updatedTargets),
            )
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to projected),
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
        if (targetsByMac.isEmpty()) return
        updateSettings { current ->
            val profile = current.profiles[AnchorId.COUCH]
                ?: DefaultProfiles.createDefaultProfiles().getValue(AnchorId.COUCH)
            val existingById = profile.targets.associateBy { it.id.uppercase() }
            val missing = targetsByMac
                .map { it.uppercase() }
                .filter { it !in existingById }
            val updatedProfile = if (missing.isEmpty()) {
                profile
            } else {
                val combined = profile.targets.toMutableList()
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
                profile.copy(targets = combined)
            }
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to updatedProfile),
            )
        }
    }

    suspend fun saveScene(scene: MoodScene) {
        migrationFlags.markCleanMoodResetV1Applied()
        val couchScene = scene.copy(anchorProfile = AnchorId.COUCH)
        updateSettings { current ->
            val filtered = current.savedScenes.filterNot { it.title == couchScene.title }
            current.copy(savedScenes = listOf(couchScene) + filtered)
        }
    }

    suspend fun saveGeneratedMoodScene(scene: MoodScene) {
        migrationFlags.markCleanMoodResetV1Applied()
        val couchScene = scene.copy(anchorProfile = AnchorId.COUCH)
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
            val filteredScenes = current.savedScenes.filterNot { it.title == couchScene.title }
            current.copy(
                activeAnchor = AnchorId.COUCH,
                profiles = mapOf(AnchorId.COUCH to profile.copy(targets = updatedTargets)),
                savedScenes = listOf(couchScene) + filteredScenes,
            )
        }
    }

    suspend fun resetDefaults() {
        updateSettings { PersistedSettings() }
    }

    private suspend fun updateSettings(transform: (PersistedSettings) -> PersistedSettings) {
        synchronized(migrationLock) {
            // Keep flag checks ordered alongside DataStore commits.
        }
        context.vectorGlowDataStore.edit { prefs ->
            val raw = prefs[settingsKey]
            val current = raw?.let {
                runCatching { SettingsCodec.decodeSettings(it) }.getOrNull()
            } ?: PersistedSettings()
            val migrated = SettingsCodec.migrateIfNeeded(current)
            prefs[settingsKey] = SettingsCodec.encodeSettings(transform(migrated))
        }
    }
}
