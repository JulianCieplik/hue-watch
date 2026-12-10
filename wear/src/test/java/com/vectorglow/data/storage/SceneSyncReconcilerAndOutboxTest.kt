package com.vectorglow.data.storage

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.LightAssignment
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.model.Vec3
import com.vectorglow.data.model.ZoneAssignmentWire
import com.vectorglow.domain.animation.CyclicPalette
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneSyncReconcilerAndOutboxTest {

    private class InMemoryMigrationFlagStore(
        initialCleanResetApplied: Boolean,
    ) : MigrationFlagStore {
        private var applied = initialCleanResetApplied
        override fun isCleanMoodResetV1Applied(): Boolean = applied
        override fun markCleanMoodResetV1Applied() {
            applied = true
        }
    }

    private class InMemoryPreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val updateMutex = Mutex()
        private val state = MutableStateFlow(initial)
        val writeCount = AtomicInteger(0)
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            updateMutex.withLock {
                writeCount.incrementAndGet()
                val next = transform(state.value)
                state.value = next
                next
            }
    }

    @Test
    fun `legacy SharedPreferences JSON without id or pendingSync decodes cleanly and never disturbs COUCH calibration`() {
        val customLeft = Vec3(-0.79f, 0.58f, 0.19f).normalized()
        val customCenter = Vec3(0.03f, 0.49f, 0.87f).normalized()
        val customRight = Vec3(0.75f, 0.64f, -0.15f).normalized()

        val legacyJson = """
            {
              "activeAnchor": "COUCH",
              "forearmAxis": "MINUS_X",
              "profiles": {
                "COUCH": {
                  "anchor_profile": "COUCH",
                  "targets": [
                    {
                      "id": "AA:BB:CC:DD:EE:01",
                      "name": "Left",
                      "area_tag": "left",
                      "directionVector": {"x": ${customLeft.x}, "y": ${customLeft.y}, "z": ${customLeft.z}},
                      "pinnedPaletteOffset": 0.0,
                      "coordinate": {"u_x": 0.14, "w_y": 0.42}
                    },
                    {
                      "id": "AA:BB:CC:DD:EE:02",
                      "name": "Center",
                      "area_tag": "center",
                      "directionVector": {"x": ${customCenter.x}, "y": ${customCenter.y}, "z": ${customCenter.z}},
                      "pinnedPaletteOffset": ${1f / 3f},
                      "coordinate": {"u_x": 0.51, "w_y": 0.84}
                    },
                    {
                      "id": "AA:BB:CC:DD:EE:03",
                      "name": "Right",
                      "area_tag": "right",
                      "directionVector": {"x": ${customRight.x}, "y": ${customRight.y}, "z": ${customRight.z}},
                      "pinnedPaletteOffset": ${2f / 3f},
                      "coordinate": {"u_x": 0.86, "w_y": 0.44}
                    }
                  ]
                }
              },
              "savedScenes": [
                {
                  "title": "Sunset Reading",
                  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                  "assignments": [
                    {"hue_light_id": "AA:BB:CC:DD:EE:01", "area_tag": "left", "hex": "#FF8C42", "brightness": 0.75, "on": true},
                    {"hue_light_id": "AA:BB:CC:DD:EE:02", "area_tag": "center", "hex": "#FFB563", "brightness": 0.85, "on": true},
                    {"hue_light_id": "AA:BB:CC:DD:EE:03", "area_tag": "right", "hex": "#3D2B56", "brightness": 0.55, "on": true}
                  ],
                  "anchor_profile": "COUCH",
                  "transcript": "warm cozy sunset reading"
                }
              ]
            }
        """.trimIndent()

        assertTrue(SettingsCodec.hasLegacyScenesMissingIds(legacyJson))

        val decoded = SettingsCodec.decodeSettings(legacyJson)
        assertFalse(SettingsCodec.needsMacMigration(decoded))

        val migrated = SettingsCodec.migrateIfNeeded(decoded)
        assertEquals(AnchorId.COUCH, migrated.activeAnchor)
        assertEquals(1, migrated.savedScenes.size)

        val scene = migrated.savedScenes.first()
        assertEquals("Sunset Reading", scene.title)
        assertFalse(scene.pendingSync)
        // Auto-assigned UUIDv4 is valid
        UUID.fromString(scene.id)

        val couch: AnchorProfile = migrated.profiles.getValue(AnchorId.COUCH)
        assertEquals(
            listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"),
            couch.targets.map { it.id },
        )
        assertEquals(customLeft.x, couch.targets[0].directionVector.x, 1e-5f)
        assertEquals(customCenter.z, couch.targets[1].directionVector.z, 1e-5f)
        assertEquals(customRight.y, couch.targets[2].directionVector.y, 1e-5f)
        assertEquals(BulbCoordinate(0.14f, 0.42f), couch.targets[0].coordinate)
        assertEquals(
            listOf(CyclicPalette.PIN_OFFSET_LEFT, CyclicPalette.PIN_OFFSET_CENTER, CyclicPalette.PIN_OFFSET_RIGHT),
            couch.targets.map { it.pinnedPaletteOffset },
        )

        // Once re-encoded, hasLegacyScenesMissingIds returns false
        val reencoded = SettingsCodec.encodeSettings(migrated)
        assertFalse(SettingsCodec.hasLegacyScenesMissingIds(reencoded))
    }

    @Test
    fun `reconcileWithServer propagates server deletes preserves pendingSync true and avoids duplicates on retry`() {
        val pendingOffline = MoodScene(
            id = "11111111-1111-4111-8111-111111111111",
            title = "Offline Rain",
            paletteHex = listOf("#2B6CB0", "#4FD1C5", "#7F9CF5"),
            pendingSync = true,
            wirePaletteHex = listOf("#2B6CB0", "#4FD1C5", "#7F9CF5"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#2B6CB0", 0, 50),
                ZoneAssignmentWire("Center", "#4FD1C5", 1, 58),
                ZoneAssignmentWire("Right", "#7F9CF5", 2, 48),
            ),
        )
        val syncedKept = MoodScene(
            id = "22222222-2222-4222-8222-222222222222",
            title = "Kept Mood",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            pendingSync = false,
        )
        val deletedOnServer = MoodScene(
            id = "33333333-3333-4333-8333-333333333333",
            title = "Deleted On Server",
            paletteHex = listOf("#FF0000", "#00FF00", "#0000FF"),
            pendingSync = false,
        )
        val newFromServer = MoodScene(
            id = "44444444-4444-4444-8444-444444444444",
            title = "Seeded Ocean",
            paletteHex = listOf("#48CAE4", "#90E0EF", "#FFE5B4"),
            pendingSync = false,
        )

        val localBefore = listOf(pendingOffline, syncedKept, deletedOnServer)

        // 1. Server returns [syncedKept, newFromServer] (omitting deletedOnServer, and pendingOffline not uploaded yet)
        val afterFirstPull = SceneSyncReconciler.reconcileWithServer(
            localScenes = localBefore,
            serverScenes = listOf(syncedKept, newFromServer),
        )
        assertEquals(
            listOf(syncedKept.id, pendingOffline.id, newFromServer.id),
            afterFirstPull.map { it.id },
        )
        assertTrue(afterFirstPull.first { it.id == pendingOffline.id }.pendingSync)
        assertFalse(afterFirstPull.any { it.id == deletedOnServer.id })

        // 2. Suppose pendingOffline WAS uploaded (or retry returned it in GET /api/v1/moods) ->
        // reconcileWithServer deduplicates cleanly and clears pendingSync.
        val afterUploadAndPull = SceneSyncReconciler.reconcileWithServer(
            localScenes = afterFirstPull,
            serverScenes = listOf(pendingOffline.copy(pendingSync = false), syncedKept, newFromServer),
        )
        assertEquals(3, afterUploadAndPull.size)
        assertEquals(1, afterUploadAndPull.count { it.id == pendingOffline.id })
        assertFalse(afterUploadAndPull.first { it.id == pendingOffline.id }.pendingSync)
    }

    @Test
    fun `upsertLocalPendingScene preserves distinct UUID moods even with identical titles`() {
        val moodA = MoodScene(
            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            title = "Cozy Glow",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            assignments = listOf(LightAssignment("MAC_1", "left", "#FF8C42", 0.7f, true)),
            createdAtMs = 1_000L,
        )
        val moodB = MoodScene(
            id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            title = "Cozy Glow",
            paletteHex = listOf("#FF5A1F", "#FF9E2C", "#D9480F"),
            assignments = listOf(LightAssignment("MAC_1", "left", "#FF5A1F", 0.6f, true)),
            createdAtMs = 2_000L,
        )

        val step1 = SceneSyncReconciler.upsertLocalPendingScene(emptyList(), moodA)
        val step2 = SceneSyncReconciler.upsertLocalPendingScene(step1, moodB)
        assertEquals(2, step2.size)
        assertTrue(step2.all { it.pendingSync })
        assertEquals(listOf(moodB.id, moodA.id), step2.map { it.id })
    }

    @Test
    fun `reconcileWithServer orders moods by createdAt DESC tie-broken by title ASC then id ASC and keeps tapped older mood at fixed index`() {
        val newest = MoodScene(
            id = "id-newest",
            title = "Zebra Dusk",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            createdAt = "2026-12-10T12:00:00Z",
        )
        val tieAlpha = MoodScene(
            id = "id-tie-b",
            title = "Alpha Dawn",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            createdAt = "2026-12-10T10:00:00+00:00",
        )
        val tieBeta = MoodScene(
            id = "id-tie-a",
            title = "beta glow",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            createdAt = "2026-12-10T10:00:00Z",
        )
        val legacyOldest = MoodScene(
            id = "id-legacy",
            title = "Aardvark Legacy",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            createdAt = null,
        )

        // Feed intentionally scrambled server list (e.g., server's last_used_at DESC order)
        val reconciled = SceneSyncReconciler.reconcileWithServer(
            localScenes = emptyList(),
            serverScenes = listOf(legacyOldest, tieBeta, newest, tieAlpha),
        )
        assertEquals(
            listOf("id-newest", "id-tie-b", "id-tie-a", "id-legacy"),
            reconciled.map { it.id },
        )
        assertEquals(0L, reconciled.last().effectiveCreatedAtMs())

        // Tapping/using the older mood (tieBeta at index 2) updates useCount/lastUsedAt WITHOUT moving it to index 0
        val afterUse = SceneSyncReconciler.updateSceneUsage(
            existingScenes = reconciled,
            updatedScene = tieBeta.copy(
                useCount = 9,
                lastUsedAt = "2026-12-10T19:00:00Z",
            ),
        )
        assertEquals(
            listOf("id-newest", "id-tie-b", "id-tie-a", "id-legacy"),
            afterUse.map { it.id },
        )
        assertEquals(2, afterUse.indexOfFirst { it.id == "id-tie-a" })
        assertEquals(9, afterUse[2].useCount)
        assertEquals("2026-12-10T19:00:00Z", afterUse[2].lastUsedAt)
    }

    @Test
    fun `ProfileRepository DataStore backfills legacy scene UUIDv4 consistently across concurrent reads and restarts`(): Unit = runBlocking {
        val customLeft = Vec3(-0.79f, 0.58f, 0.19f).normalized()
        val customCenter = Vec3(0.03f, 0.49f, 0.87f).normalized()
        val customRight = Vec3(0.75f, 0.64f, -0.15f).normalized()
        val legacyJson = """
            {
              "activeAnchor": "COUCH",
              "forearmAxis": "PLUS_X",
              "profiles": {
                "COUCH": {
                  "anchor_profile": "COUCH",
                  "targets": [
                    {"id":"AA:BB:CC:DD:EE:01","name":"Left","area_tag":"left","directionVector":{"x":${customLeft.x},"y":${customLeft.y},"z":${customLeft.z}},"pinnedPaletteOffset":0.0,"coordinate":{"u_x":0.14,"w_y":0.42}},
                    {"id":"AA:BB:CC:DD:EE:02","name":"Center","area_tag":"center","directionVector":{"x":${customCenter.x},"y":${customCenter.y},"z":${customCenter.z}},"pinnedPaletteOffset":${1f / 3f},"coordinate":{"u_x":0.51,"w_y":0.84}},
                    {"id":"AA:BB:CC:DD:EE:03","name":"Right","area_tag":"right","directionVector":{"x":${customRight.x},"y":${customRight.y},"z":${customRight.z}},"pinnedPaletteOffset":${2f / 3f},"coordinate":{"u_x":0.86,"w_y":0.44}}
                  ]
                }
              },
              "savedScenes": [
                {
                  "title": "Sunset Reading",
                  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
                  "assignments": [
                    {"hue_light_id":"AA:BB:CC:DD:EE:01","area_tag":"left","hex":"#FF8C42","brightness":0.75,"on":true},
                    {"hue_light_id":"AA:BB:CC:DD:EE:02","area_tag":"center","hex":"#FFB563","brightness":0.85,"on":true},
                    {"hue_light_id":"AA:BB:CC:DD:EE:03","area_tag":"right","hex":"#3D2B56","brightness":0.55,"on":true}
                  ],
                  "anchor_profile": "COUCH",
                  "transcript": "warm cozy sunset reading"
                }
              ]
            }
        """.trimIndent()

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs -> prefs[settingsKey] = legacyJson }

        val repo = ProfileRepository(
            dataStore = dataStore,
            migrationFlags = InMemoryMigrationFlagStore(initialCleanResetApplied = true),
        )

        // Concurrent initial reads must agree on the exact backfilled UUIDv4 ID and persist it.
        val firstFlowRead = async { repo.settingsFlow.first() }
        val firstStoreRead = async { repo.getSavedScenes() }
        val settingsSnap = firstFlowRead.await()
        val scenesSnap = firstStoreRead.await()

        val backfilledId = settingsSnap.savedScenes.single().id
        UUID.fromString(backfilledId)
        assertEquals(backfilledId, scenesSnap.single().id)
        assertFalse(SettingsCodec.hasLegacyScenesMissingIds(dataStore.data.first()[settingsKey]))

        // Subsequent repo read must preserve the exact same persisted UUIDv4 and COUCH calibration.
        val repoReloaded = ProfileRepository(
            dataStore = dataStore,
            migrationFlags = InMemoryMigrationFlagStore(initialCleanResetApplied = true),
        )
        val reloaded = repoReloaded.settingsFlow.first()
        assertEquals(backfilledId, reloaded.savedScenes.single().id)
        assertEquals(
            listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"),
            reloaded.profiles.getValue(AnchorId.COUCH).targets.map { it.id },
        )
        assertEquals(customLeft.x, reloaded.profiles.getValue(AnchorId.COUCH).targets[0].directionVector.x, 1e-5f)

        // Saving a pending mood and reconciling server deletes preserves pending and removes deleted synced moods.
        val pendingId = UUID.randomUUID().toString()
        val pending = MoodScene(
            id = pendingId,
            title = "Offline Dawn",
            paletteHex = listOf("#FFB347", "#FF8C42", "#7B2CBF"),
            wirePaletteHex = listOf("#FFB347", "#FF8C42", "#7B2CBF"),
            zoneAssignments = listOf(
                ZoneAssignmentWire("Left", "#FFB347", 0, 75),
                ZoneAssignmentWire("Center", "#FF8C42", 1, 80),
                ZoneAssignmentWire("Right", "#7B2CBF", 2, 65),
            ),
            pendingSync = true,
        )
        repoReloaded.saveGeneratedMoodScene(pending)
        repoReloaded.reconcileServerMoods(emptyList())
        val afterServerDelete = repoReloaded.getSavedScenes()
        assertEquals(listOf(pendingId), afterServerDelete.map { it.id })
        assertTrue(afterServerDelete.single().pendingSync)
    }

    @Test
    fun `JSON null and blank scene ids backfill once without repeated DataStore edit cycles or COUCH drift`(): Unit = runBlocking {
        val customLeft = Vec3(-0.79f, 0.58f, 0.19f).normalized()
        val customCenter = Vec3(0.03f, 0.49f, 0.87f).normalized()
        val customRight = Vec3(0.75f, 0.64f, -0.15f).normalized()

        val jsonWithNullAndBlankIds = """
            {
              "activeAnchor": "COUCH",
              "forearmAxis": "MINUS_X",
              "profiles": {
                "COUCH": {
                  "anchor_profile": "COUCH",
                  "targets": [
                    {"id":"AA:BB:CC:DD:EE:01","name":"Left","area_tag":"left","directionVector":{"x":${customLeft.x},"y":${customLeft.y},"z":${customLeft.z}},"pinnedPaletteOffset":0.0,"coordinate":{"u_x":0.14,"w_y":0.42}},
                    {"id":"AA:BB:CC:DD:EE:02","name":"Center","area_tag":"center","directionVector":{"x":${customCenter.x},"y":${customCenter.y},"z":${customCenter.z}},"pinnedPaletteOffset":${1f / 3f},"coordinate":{"u_x":0.51,"w_y":0.84}},
                    {"id":"AA:BB:CC:DD:EE:03","name":"Right","area_tag":"right","directionVector":{"x":${customRight.x},"y":${customRight.y},"z":${customRight.z}},"pinnedPaletteOffset":${2f / 3f},"coordinate":{"u_x":0.86,"w_y":0.44}}
                  ]
                }
              },
              "savedScenes": [
                {"id": null, "title": "Null ID Mood", "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"], "anchor_profile": "COUCH"},
                {"id": "", "title": "Empty ID Mood", "palette_hex": ["#2B6CB0", "#4FD1C5", "#7F9CF5"], "anchor_profile": "COUCH"},
                {"id": "   ", "title": "Whitespace ID Mood", "palette_hex": ["#1B4332", "#52B788", "#D8F3DC"], "anchor_profile": "COUCH"},
                {"id": "null", "title": "Literal Null String Mood", "palette_hex": ["#FF007F", "#00F5FF", "#7B2CBF"], "anchor_profile": "COUCH"}
              ]
            }
        """.trimIndent()

        // Individual edge cases for hasLegacyScenesMissingIds
        assertTrue(SettingsCodec.hasLegacyScenesMissingIds("""{"savedScenes":[{"id":null,"title":"A"}]}"""))
        assertTrue(SettingsCodec.hasLegacyScenesMissingIds("""{"savedScenes":[{"id":"","title":"A"}]}"""))
        assertTrue(SettingsCodec.hasLegacyScenesMissingIds("""{"savedScenes":[{"id":"   ","title":"A"}]}"""))
        assertTrue(SettingsCodec.hasLegacyScenesMissingIds("""{"savedScenes":[{"id":"null","title":"A"}]}"""))
        assertTrue(SettingsCodec.hasLegacyScenesMissingIds(jsonWithNullAndBlankIds))

        // Direct SettingsCodec decode + migrateIfNeeded backfills all 4 IDs while keeping COUCH intact
        val directDecoded = SettingsCodec.decodeSettings(jsonWithNullAndBlankIds)
        assertTrue(SettingsCodec.needsSceneIdBackfill(directDecoded))
        val directMigrated = SettingsCodec.migrateIfNeeded(directDecoded, applyCleanMoodResetV1 = false)
        assertFalse(SettingsCodec.needsSceneIdBackfill(directMigrated))
        assertEquals(4, directMigrated.savedScenes.map { UUID.fromString(it.id).toString() }.distinct().size)
        assertEquals(customLeft.x, directMigrated.profiles.getValue(AnchorId.COUCH).targets[0].directionVector.x, 1e-5f)

        // DataStore-backed ProfileRepository migrates exactly ONCE (no repeated dataStore.edit cycles)
        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs -> prefs[settingsKey] = jsonWithNullAndBlankIds }
        val writesBeforeObserve = dataStore.writeCount.get()

        val repo = ProfileRepository(
            dataStore = dataStore,
            migrationFlags = InMemoryMigrationFlagStore(initialCleanResetApplied = true),
        )
        val firstRead = repo.settingsFlow.first()
        val secondRead = repo.settingsFlow.first()
        val getSaved = repo.getSavedScenes()

        assertEquals(1, dataStore.writeCount.get() - writesBeforeObserve)
        assertEquals(firstRead.savedScenes.map { it.id }, secondRead.savedScenes.map { it.id })
        assertEquals(firstRead.savedScenes.map { it.id }, getSaved.map { it.id })
        assertFalse(SettingsCodec.hasLegacyScenesMissingIds(dataStore.data.first()[settingsKey]))

        // Reloading repository triggers ZERO additional DataStore writes
        val reloadedRepo = ProfileRepository(
            dataStore = dataStore,
            migrationFlags = InMemoryMigrationFlagStore(initialCleanResetApplied = true),
        )
        val reloadedRead = reloadedRepo.settingsFlow.first()
        assertEquals(1, dataStore.writeCount.get() - writesBeforeObserve)
        assertEquals(firstRead.savedScenes.map { it.id }, reloadedRead.savedScenes.map { it.id })
        assertEquals(
            listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"),
            reloadedRead.profiles.getValue(AnchorId.COUCH).targets.map { it.id },
        )
    }

    @Test
    fun `ProfileRepository coordinates updateSettings and startup cleanMoodResetV1 across concurrent calls`(): Unit = runBlocking {
        val customLeft = Vec3(-0.82f, 0.56f, 0.12f).normalized()
        val customCenter = Vec3(0.02f, 0.51f, 0.86f).normalized()
        val customRight = Vec3(0.77f, 0.62f, -0.14f).normalized()

        val legacyPreResetJson = SettingsCodec.encodeSettings(
            PersistedSettings(
                activeAnchor = AnchorId.BED,
                profiles = mapOf(
                    AnchorId.BED to AnchorProfile(
                        id = AnchorId.BED,
                        targets = listOf(
                            LightTarget("AA:BB:CC:DD:EE:01", "Left", "left", customLeft, 0.75f, coordinate = BulbCoordinate(0.14f, 0.42f)),
                        ),
                    ),
                    AnchorId.COUCH to AnchorProfile(
                        id = AnchorId.COUCH,
                        targets = listOf(
                            LightTarget("AA:BB:CC:DD:EE:01", "Left", "left", customLeft, 0.75f, coordinate = BulbCoordinate(0.14f, 0.42f)),
                            LightTarget("AA:BB:CC:DD:EE:02", "Center", "center", customCenter, 0.00f, coordinate = BulbCoordinate(0.51f, 0.84f)),
                            LightTarget("AA:BB:CC:DD:EE:03", "Right", "right", customRight, 0.25f, coordinate = BulbCoordinate(0.86f, 0.44f)),
                        ),
                    ),
                ),
                savedScenes = listOf(
                    MoodScene(
                        id = "00000000-0000-4000-8000-000000000001",
                        title = "Legacy Pre-Reset Mood",
                        paletteHex = listOf("#FF0000", "#00FF00", "#0000FF"),
                        anchorProfile = AnchorId.COUCH,
                    ),
                ),
            ),
        )

        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs -> prefs[settingsKey] = legacyPreResetJson }

        val flags = InMemoryMigrationFlagStore(initialCleanResetApplied = false)
        val repo = ProfileRepository(dataStore = dataStore, migrationFlags = flags)

        val newMoodId = UUID.randomUUID().toString()
        val newMood = MoodScene(
            id = newMoodId,
            title = "Concurrent New Mood",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
            pendingSync = true,
        )

        // Race settingsFlow startup migration against ensureTargetsPopulated and saveGeneratedMoodScene
        awaitAll(
            async { repo.settingsFlow.first() },
            async { repo.ensureTargetsPopulated(listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03", "AA:BB:CC:DD:EE:99")) },
            async { repo.saveGeneratedMoodScene(newMood) },
        )

        assertTrue(flags.isCleanMoodResetV1Applied())
        val finalSettings = repo.settingsFlow.first()
        assertEquals(AnchorId.COUCH, finalSettings.activeAnchor)
        assertEquals(setOf(AnchorId.COUCH), finalSettings.profiles.keys)

        // Legacy pre-reset mood must be cleared while newly saved mood survives!
        assertEquals(listOf(newMoodId), finalSettings.savedScenes.map { it.id })
        assertTrue(finalSettings.savedScenes.single().pendingSync)

        // Calibrated COUCH targets preserved and new bonded MAC added without being lost in race
        val couchTargets = finalSettings.profiles.getValue(AnchorId.COUCH).targets
        assertEquals(
            listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03", "AA:BB:CC:DD:EE:99"),
            couchTargets.map { it.id },
        )
        assertEquals(customLeft.x, couchTargets[0].directionVector.x, 1e-5f)
        assertEquals(customCenter.z, couchTargets[1].directionVector.z, 1e-5f)
        assertEquals(customRight.y, couchTargets[2].directionVector.y, 1e-5f)
    }

    @Test
    fun `saveGeneratedMoodScene before settingsFlow runs clears legacy moods once without wiping new mood`(): Unit = runBlocking {
        val dataStore = InMemoryPreferencesDataStore()
        val settingsKey = stringPreferencesKey("persisted_settings_v1")
        dataStore.edit { prefs ->
            prefs[settingsKey] = SettingsCodec.encodeSettings(
                PersistedSettings(
                    activeAnchor = AnchorId.COUCH,
                    savedScenes = listOf(
                        MoodScene(
                            id = "00000000-0000-4000-8000-000000000099",
                            title = "Old Stale Mood",
                            paletteHex = listOf("#111111", "#222222", "#333333"),
                        ),
                    ),
                ),
            )
        }
        val flags = InMemoryMigrationFlagStore(initialCleanResetApplied = false)
        val repo = ProfileRepository(dataStore = dataStore, migrationFlags = flags)

        val freshMood = MoodScene(
            id = UUID.randomUUID().toString(),
            title = "Fresh Mood",
            paletteHex = listOf("#FF8C42", "#FFB563", "#3D2B56"),
        )
        repo.saveGeneratedMoodScene(freshMood)
        assertTrue(flags.isCleanMoodResetV1Applied())

        val resolved = repo.settingsFlow.first()
        assertEquals(listOf(freshMood.id), resolved.savedScenes.map { it.id })
        assertTrue(resolved.savedScenes.single().pendingSync)
    }
}
