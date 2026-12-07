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
    val savedScenes: List<MoodScene> = DefaultProfiles.builtInScenes,
)

/**
 * Pure JSON codec + migration logic + Android DataStore wrapper for calibrated anchor profiles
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

    fun needsMacMigration(settings: PersistedSettings): Boolean {
        val allowed = DefaultProfiles.defaultLightIdSet
        val staleProfiles = settings.profiles.isEmpty() || settings.profiles.values.any { profile ->
            profile.targets.isEmpty() || profile.targets.any { target ->
                target.id.uppercase() !in allowed ||
                    target.coordinate == null ||
                    target.pinnedPaletteOffset == null
            }
        }
        val staleScenes = settings.savedScenes.any { scene ->
            scene.assignments.any { assignment -> assignment.hueLightId.uppercase() !in allowed }
        }
        return staleProfiles || staleScenes
    }

    /**
     * Replaces persisted profiles or scenes containing stale MAC addresses outside
     * [DefaultProfiles.defaultLightIdSet] with the current default 3-bulb configuration, and
     * backfills any missing `coordinate` / `pinnedPaletteOffset` while preserving customized
     * coordinates, mood-pinned palette offsets, `activeAnchor`, and `forearmAxis`.
     */
    fun migrateIfNeeded(settings: PersistedSettings): PersistedSettings {
        if (!needsMacMigration(settings)) return settings
        val allowed = DefaultProfiles.defaultLightIdSet
        val defaults = DefaultProfiles.createDefaultProfiles()

        val hasStaleProfiles = settings.profiles.isEmpty() || settings.profiles.values.any { profile ->
            profile.targets.isEmpty() || profile.targets.any { it.id.uppercase() !in allowed }
        }
        val hasStaleScenes = settings.savedScenes.any { scene ->
            scene.assignments.any { it.hueLightId.uppercase() !in allowed }
        }

        val baseProfiles = if (hasStaleProfiles) defaults else settings.profiles
        val alignedProfiles = baseProfiles.mapValues { (_, profile) ->
            profile.copy(
                targets = profile.targets.mapIndexed { idx, target ->
                    val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(idx)
                    target.copy(
                        coordinate = coord,
                        areaTag = DefaultProfiles.areaTagForUx(coord.uX),
                        name = DefaultProfiles.displayNameForUx(coord.uX),
                        pinnedPaletteOffset = if (hasStaleProfiles || target.pinnedPaletteOffset == null) {
                            DefaultProfiles.ringOffsetForUx(coord.uX)
                        } else {
                            target.pinnedPaletteOffset
                        },
                    )
                },
            )
        }

        return settings.copy(
            profiles = alignedProfiles,
            savedScenes = if (hasStaleScenes) DefaultProfiles.builtInScenes else settings.savedScenes,
        )
    }
}

class ProfileRepository(private val context: Context) {

    private val settingsKey = stringPreferencesKey("persisted_settings_v1")

    val settingsFlow: Flow<PersistedSettings> = context.vectorGlowDataStore.data
        .map { prefs ->
            val raw = prefs[settingsKey]
            if (raw.isNullOrBlank()) {
                PersistedSettings()
            } else {
                runCatching { SettingsCodec.decodeSettings(raw) }
                    .getOrElse { PersistedSettings() }
            }
        }
        .onEach { decoded ->
            if (SettingsCodec.needsMacMigration(decoded)) {
                updateSettings { current -> SettingsCodec.migrateIfNeeded(current) }
            }
        }
        .map { SettingsCodec.migrateIfNeeded(it) }

    suspend fun setActiveAnchor(anchorId: AnchorId) {
        updateSettings { it.copy(activeAnchor = anchorId) }
    }

    suspend fun setForearmAxis(axis: ForearmAxis) {
        updateSettings { it.copy(forearmAxis = axis) }
    }

    suspend fun saveCalibratedVector(
        anchorId: AnchorId,
        targetId: String,
        calibratedVector: Vec3,
    ) {
        updateSettings { current ->
            val profile = current.profiles[anchorId]
                ?: DefaultProfiles.createDefaultProfiles().getValue(anchorId)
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
            current.copy(profiles = current.profiles + (anchorId to projected))
        }
    }

    suspend fun saveMappedLayout(
        anchorId: AnchorId,
        mappedTargets: List<LightTarget>,
    ) {
        updateSettings { current ->
            val profile = current.profiles[anchorId]
                ?: DefaultProfiles.createDefaultProfiles().getValue(anchorId)
            val normalizedTargets = mappedTargets.mapIndexed { idx, target ->
                val coord = target.coordinate ?: DefaultProfiles.presetZoneCoordinate(idx)
                val clampedCoord = BulbCoordinate(
                    uX = coord.uX.coerceIn(0.05f, 0.95f),
                    wY = coord.wY.coerceIn(0.10f, 0.90f),
                )
                target.copy(
                    coordinate = clampedCoord,
                    areaTag = DefaultProfiles.areaTagForUx(clampedCoord.uX),
                    name = DefaultProfiles.displayNameForUx(clampedCoord.uX),
                    pinnedPaletteOffset = DefaultProfiles.ringOffsetForUx(clampedCoord.uX),
                )
            }
            val updatedProfile = profile.copy(targets = normalizedTargets)
            current.copy(profiles = current.profiles + (anchorId to updatedProfile))
        }
    }

    suspend fun ensureTargetsPopulated(targetsByMac: List<String>) {
        if (targetsByMac.isEmpty()) return
        updateSettings { current ->
            val updatedProfiles = current.profiles.mapValues { (anchorId, profile) ->
                val existingById = profile.targets.associateBy { it.id.uppercase() }
                val missing = targetsByMac
                    .map { it.uppercase() }
                    .filter { it !in existingById }
                if (missing.isEmpty()) {
                    profile
                } else {
                    val combined = profile.targets.toMutableList()
                    missing.forEach { mac ->
                        val slotIdx = combined.size
                        val coord = DefaultProfiles.presetZoneCoordinate(slotIdx)
                        combined += LightTarget(
                            id = mac,
                            name = DefaultProfiles.displayNameForUx(coord.uX),
                            areaTag = DefaultProfiles.areaTagForUx(coord.uX),
                            directionVector = Vec3(
                                (coord.uX - 0.5f) * 1.3f,
                                0.72f,
                                (coord.wY - 0.5f) * 1.1f,
                            ).normalized(),
                            pinnedPaletteOffset = DefaultProfiles.ringOffsetForUx(coord.uX),
                            coordinate = coord,
                        )
                    }
                    profile.copy(targets = combined)
                }
            }
            current.copy(profiles = updatedProfiles)
        }
    }

    suspend fun saveScene(scene: MoodScene) {
        updateSettings { current ->
            val filtered = current.savedScenes.filterNot { it.title == scene.title }
            current.copy(savedScenes = listOf(scene) + filtered)
        }
    }

    suspend fun saveGeneratedMoodScene(
        anchorId: AnchorId,
        scene: MoodScene,
        pinnedOffsetsByTargetId: Map<String, Float>,
    ) {
        updateSettings { current ->
            val profile = current.profiles[anchorId]
                ?: DefaultProfiles.createDefaultProfiles().getValue(anchorId)
            val updatedTargets = profile.targets.map { target ->
                val pin = pinnedOffsetsByTargetId[target.id]
                    ?: pinnedOffsetsByTargetId.entries.firstOrNull {
                        it.key.equals(target.id, ignoreCase = true)
                    }?.value
                if (pin != null) target.copy(pinnedPaletteOffset = pin) else target
            }
            val filteredScenes = current.savedScenes.filterNot { it.title == scene.title }
            current.copy(
                profiles = current.profiles + (anchorId to profile.copy(targets = updatedTargets)),
                savedScenes = listOf(scene) + filteredScenes,
            )
        }
    }

    suspend fun resetDefaults() {
        updateSettings { PersistedSettings() }
    }

    private suspend fun updateSettings(transform: (PersistedSettings) -> PersistedSettings) {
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
