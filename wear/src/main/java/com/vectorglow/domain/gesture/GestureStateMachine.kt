package com.vectorglow.domain.gesture

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.AnchorProfile
import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.RoomZone
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.math.VectorMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor

enum class GestureMode {
    AIMING,
    DIMMING,
    PAUSED,
    IDLE,
}

sealed interface HapticCue {
    data class TargetLocked(val targetId: String) : HapticCue
    data object DimEntered : HapticCue
    data class DimStep(val percentStep: Int) : HapticCue
    data object DimReleased : HapticCue
    data object DimConfirmed : HapticCue
    data class DimStillnessLocked(val targetId: String, val brightness: Float) : HapticCue
    data object AimResumed : HapticCue
}

data class GestureConfig(
    val defaultLockCos: Float = 0.90f,
    val defaultUnlockCos: Float = 0.85f,
    val dimUnlockFloorCos: Float = 0.75f,
    val steadyCosThreshold: Float = 0.996f,
    val steadyHoldMs: Long = 400L,
    val idleTimeoutMs: Long = 10_000L,
    val deadZoneDeg: Float = 1.5f,
    val maxPitchSpanDeg: Float = 17.5f,
    val lowPassAlpha: Float = 0.25f,
    val motionWakeCosThreshold: Float = 0.9990f,
    val dimStepHysteresis: Float = 0.015f,
    val dimStepCooldownMs: Long = 60L,
    val stillnessAutoLockMs: Long = 2_000L,
    val stillnessBrightnessDeadband: Float = 0.02f,
    val stillnessPitchDeadbandDeg: Float = 2.5f,
    val confirmFaceDownMaxZ: Float = -0.35f,
    val resumeFaceUpMinZ: Float = 0.45f,
    val resumeHoldMs: Long = 1_500L,
)

data class GestureSnapshot(
    val mode: GestureMode,
    val lockedTargetId: String?,
    val bestCandidateId: String?,
    val bestScore: Float,
    val scoresById: Map<String, Float>,
    val targetBrightness: Float?,
    val bedNightSafeActivated: Boolean,
    val inactivityRemainingMs: Long,
    val hapticCues: List<HapticCue>,
    val resumeProgress: Float = 0f,
    val stillnessProgress: Float = 0f,
) {
    val lockedZone: RoomZone?
        get() = RoomZone.fromAreaTag(lockedTargetId)

    val bestCandidateZone: RoomZone?
        get() = RoomZone.fromAreaTag(bestCandidateId)
}

/**
 * Resolves `LEFT`, `CENTER`, `RIGHT` zone aim targets from an [AnchorProfile]'s saved `Map Lights`
 * layout and persisted zone calibration vectors.
 */
object ZoneTargeting {

    fun bulbsByZone(targets: List<LightTarget>): Map<RoomZone, List<LightTarget>> =
        targets.groupBy { RoomZone.forTarget(it) }

    fun bulbsInZone(profile: AnchorProfile, zone: RoomZone): List<LightTarget> =
        profile.targets.filter { RoomZone.forTarget(it) == zone }

    fun nonEmptyZones(profile: AnchorProfile): List<RoomZone> {
        val grouped = bulbsByZone(profile.targets)
        return RoomZone.entries.filter { !grouped[it].isNullOrEmpty() }
    }

    /**
     * Returns the saved calibrated vector for [zone], or derives it from the normalized vector
     * sum of bulbs currently mapped to [zone] when no explicit zone vector has been saved yet.
     */
    fun resolveZoneVector(profile: AnchorProfile, zone: RoomZone): Vec3? {
        val explicit = profile.zoneVectors[zone]?.normalized()?.takeIf { it != Vec3.ZERO }
        if (explicit != null) return explicit
        val zoneBulbs = bulbsInZone(profile, zone)
        if (zoneBulbs.isEmpty()) return null
        return VectorMath.averageNormalizedVectors(zoneBulbs.map { it.directionVector })
            .takeIf { it != Vec3.ZERO }
    }

    /**
     * Backfills missing [AnchorProfile.zoneVectors] for all non-empty zones from the normalized
     * vector sum of bulbs currently mapped to each zone.
     */
    fun backfillMissingZoneVectors(profile: AnchorProfile): AnchorProfile {
        val updated = profile.zoneVectors.toMutableMap()
        var changed = false
        for (zone in nonEmptyZones(profile)) {
            val existing = updated[zone]?.normalized()?.takeIf { it != Vec3.ZERO }
            if (existing == null) {
                val derived = resolveZoneVector(profile, zone)
                if (derived != null) {
                    updated[zone] = derived
                    changed = true
                }
            }
        }
        return if (changed) profile.copy(zoneVectors = updated) else profile
    }

    /**
     * Builds active [LightTarget] entries for [GestureStateMachine] — one per non-empty zone
     * (`LEFT`, `CENTER`, `RIGHT`), skipping zones with 0 bulbs assigned in `Map Lights`.
     */
    fun buildZoneAimTargets(profile: AnchorProfile): List<LightTarget> {
        val grouped = bulbsByZone(profile.targets)
        return RoomZone.entries.mapNotNull { zone ->
            val bulbs = grouped[zone].orEmpty()
            if (bulbs.isEmpty()) return@mapNotNull null
            val vector = resolveZoneVector(profile, zone) ?: return@mapNotNull null
            val coordX = when (zone) {
                RoomZone.LEFT -> 0.17f
                RoomZone.CENTER -> 0.50f
                RoomZone.RIGHT -> 0.83f
            }
            val coordY = when (zone) {
                RoomZone.CENTER -> 0.80f
                RoomZone.LEFT, RoomZone.RIGHT -> 0.45f
            }
            LightTarget(
                id = zone.name,
                name = zone.displayLabel,
                areaTag = zone.areaTag,
                directionVector = vector,
                coneThresholdCos = bulbs.map { it.coneThresholdCos }.average().toFloat(),
                unlockThresholdCos = bulbs.map { it.unlockThresholdCos }.average().toFloat(),
                coordinate = BulbCoordinate(coordX, coordY),
            )
        }
    }

    /**
     * Aggregates per-bulb [LightState]s into per-zone states (`"LEFT"`, `"CENTER"`, `"RIGHT"`)
     * so [GestureStateMachine] initializes dimming from the zone's live average brightness.
     */
    fun aggregateZoneLightStates(
        profile: AnchorProfile,
        lightStates: Map<String, LightState>,
    ): Map<String, LightState> {
        val grouped = bulbsByZone(profile.targets)
        val out = LinkedHashMap<String, LightState>(grouped.size)
        for ((zone, bulbs) in grouped) {
            if (bulbs.isEmpty()) continue
            val states = bulbs.mapNotNull { lightStates[it.id] }
            if (states.isEmpty()) continue
            val anyOn = states.any { it.isOn && it.brightness > 0.004f }
            val avgBrightness = if (anyOn) {
                states.map { if (it.isOn) it.brightness.coerceIn(0f, 1f) else 0f }.average().toFloat()
            } else {
                0f
            }
            out[zone.name] = LightState(
                isOn = anyOn,
                brightness = avgBrightness.coerceIn(0f, 1f),
            )
        }
        return out
    }
}

/**
 * Pure deterministic Aiming -> Dimming -> Idle state machine with cone hysteresis, steady-hold
 * clutch, pitch-to-dim elevation mapping, Bed-mode 1% night-safe ramp, and 10s inactivity guard.
 */
class GestureStateMachine(
    private val config: GestureConfig = GestureConfig(),
) {
    private var mode: GestureMode = GestureMode.AIMING
    private var lockedTargetId: String? = null
    private var lastLiveVector: Vec3? = null
    private var steadyReferenceVector: Vec3? = null
    private var steadySinceMs: Long = 0L
    private var lastActivityMs: Long = 0L
    private var initializedActivityClock = false

    // Dimming session state
    private var lockElevationDeg: Float = 0f
    private var filteredElevationDeg: Float = 0f
    private var baseBrightness: Float = 0.5f
    private var currentBrightness: Float = 0.5f
    private var lastHapticStepBucket: Int = -1
    private var lastHapticStepTimeMs: Long = 0L
    private var stillnessSinceMs: Long? = null
    private var stillnessBrightnessAnchor: Float = 0f
    private var stillnessPitchAnchorDeg: Float = 0f
    private var bedNightSafeActivated: Boolean = false
    private var lockedTargetWasOff: Boolean = false
    private var resumeUpSinceMs: Long? = null
    private var lastWatchFaceUpZ: Float = 1.0f

    fun currentMode(): GestureMode = mode

    fun lastActivityMs(): Long = lastActivityMs

    fun wake(nowMs: Long) {
        if (mode == GestureMode.IDLE) {
            mode = GestureMode.AIMING
            lockedTargetId = null
            steadyReferenceVector = null
            resumeUpSinceMs = null
        }
        touch(nowMs)
    }

    fun touch(nowMs: Long) {
        lastActivityMs = nowMs
        initializedActivityClock = true
    }

    fun onTick(
        nowMs: Long,
        isAnimationActive: Boolean,
        canResumeAiming: Boolean = true,
    ): GestureSnapshot {
        if (!initializedActivityClock) {
            touch(nowMs)
        }
        val cues = mutableListOf<HapticCue>()
        val elapsed = (nowMs - lastActivityMs).coerceAtLeast(0L)
        if (!isAnimationActive && mode != GestureMode.IDLE && elapsed >= config.idleTimeoutMs) {
            mode = GestureMode.IDLE
            lockedTargetId = null
            steadyReferenceVector = null
            resumeUpSinceMs = null
            clearStillnessTimer()
        }
        if (mode == GestureMode.PAUSED) {
            if (canResumeAiming && lastWatchFaceUpZ >= config.resumeFaceUpMinZ) {
                val startedAt = resumeUpSinceMs
                if (startedAt != null) {
                    touch(nowMs)
                    if (nowMs - startedAt >= config.resumeHoldMs) {
                        mode = GestureMode.AIMING
                        resumeUpSinceMs = null
                        cues += HapticCue.AimResumed
                    }
                }
            } else if (!canResumeAiming) {
                resumeUpSinceMs = null
            }
        }
        autoLockAfterStillness(nowMs, cues)

        val remaining = if (isAnimationActive) {
            config.idleTimeoutMs
        } else {
            (config.idleTimeoutMs - (nowMs - lastActivityMs).coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        return GestureSnapshot(
            mode = mode,
            lockedTargetId = lockedTargetId,
            bestCandidateId = lockedTargetId,
            bestScore = 0f,
            scoresById = emptyMap(),
            targetBrightness = if (mode == GestureMode.DIMMING) currentBrightness else null,
            bedNightSafeActivated = bedNightSafeActivated,
            inactivityRemainingMs = remaining,
            hapticCues = cues,
            resumeProgress = pauseResumeProgress(nowMs),
            stillnessProgress = stillnessProgressAt(nowMs),
        )
    }

    fun onSensorSample(
        liveVectorRaw: Vec3,
        targets: List<LightTarget>,
        lightStates: Map<String, LightState>,
        activeAnchor: AnchorId,
        nowMs: Long,
        isAnimationActive: Boolean = false,
        watchFaceUpZ: Float = 1.0f,
        canResumeAiming: Boolean = true,
        gestureControlEnabled: Boolean = true,
    ): GestureSnapshot {
        val liveVector = liveVectorRaw.normalized()
        if (!initializedActivityClock) {
            touch(nowMs)
        }
        lastWatchFaceUpZ = watchFaceUpZ

        val cues = mutableListOf<HapticCue>()

        if (!gestureControlEnabled) {
            val prev = lastLiveVector
            if (prev == null || VectorMath.cosineSimilarity(prev, liveVector) < config.motionWakeCosThreshold) {
                lastActivityMs = nowMs
            }
            lastLiveVector = liveVector
            releaseControlState(cues)
            val remaining = if (isAnimationActive) {
                config.idleTimeoutMs
            } else {
                (config.idleTimeoutMs - (nowMs - lastActivityMs).coerceAtLeast(0L)).coerceAtLeast(0L)
            }
            return GestureSnapshot(
                mode = mode,
                lockedTargetId = null,
                bestCandidateId = null,
                bestScore = 0f,
                scoresById = emptyMap(),
                targetBrightness = null,
                bedNightSafeActivated = false,
                inactivityRemainingMs = remaining,
                hapticCues = cues,
                resumeProgress = 0f,
            )
        }

        // Check meaningful wrist motion to reset inactivity timer; while PAUSED face-down, do not keep clock alive.
        val prev = lastLiveVector
        val hasMotion = prev == null || VectorMath.cosineSimilarity(prev, liveVector) < config.motionWakeCosThreshold
        if (hasMotion) {
            if (mode == GestureMode.IDLE && watchFaceUpZ > config.confirmFaceDownMaxZ) {
                mode = GestureMode.AIMING
                lastActivityMs = nowMs
            } else if (mode != GestureMode.PAUSED || watchFaceUpZ >= config.resumeFaceUpMinZ) {
                lastActivityMs = nowMs
            }
        }
        lastLiveVector = liveVector

        val scores = LinkedHashMap<String, Float>(targets.size)
        for (target in targets) {
            scores[target.id] = VectorMath.cosineSimilarity(liveVector, target.directionVector)
        }

        val bestEntry = scores.maxByOrNull { it.value }
        val bestId = bestEntry?.key
        val bestScore = bestEntry?.value ?: 0f

        // Rotating the watch downwards confirms the current brightness and disengages aiming/selection.
        if ((mode == GestureMode.AIMING || mode == GestureMode.DIMMING) &&
            watchFaceUpZ <= config.confirmFaceDownMaxZ
        ) {
            mode = GestureMode.PAUSED
            lockedTargetId = null
            steadyReferenceVector = null
            bedNightSafeActivated = false
            resumeUpSinceMs = null
            clearStillnessTimer()
            touch(nowMs)
            cues += HapticCue.DimConfirmed
        }

        if (!isAnimationActive && (nowMs - lastActivityMs) >= config.idleTimeoutMs) {
            mode = GestureMode.IDLE
            lockedTargetId = null
            steadyReferenceVector = null
            resumeUpSinceMs = null
            clearStillnessTimer()
        }

        when (mode) {
            GestureMode.IDLE -> Unit

            GestureMode.PAUSED -> {
                lockedTargetId = null
                steadyReferenceVector = null
                bedNightSafeActivated = false
                if (canResumeAiming && watchFaceUpZ >= config.resumeFaceUpMinZ) {
                    touch(nowMs)
                    val startedAt = resumeUpSinceMs
                    if (startedAt == null) {
                        resumeUpSinceMs = nowMs
                    } else if (nowMs - startedAt >= config.resumeHoldMs) {
                        mode = GestureMode.AIMING
                        resumeUpSinceMs = null
                        cues += HapticCue.AimResumed
                    }
                } else {
                    resumeUpSinceMs = null
                }
            }

            GestureMode.AIMING -> {
                val currentLocked = lockedTargetId?.let { id -> targets.find { it.id == id } }
                if (currentLocked != null) {
                    val lockedScore = scores[currentLocked.id] ?: -1f
                    val unlockFloor = currentLocked.unlockThresholdCos
                    if (lockedScore < unlockFloor) {
                        lockedTargetId = null
                        steadyReferenceVector = null
                    }
                } else {
                    lockedTargetId = null
                }

                // Attempt new lock if currently unlocked.
                if (lockedTargetId == null && bestId != null) {
                    val bestTarget = targets.first { it.id == bestId }
                    if (bestScore > bestTarget.coneThresholdCos) {
                        lockedTargetId = bestTarget.id
                        steadyReferenceVector = liveVector
                        steadySinceMs = nowMs
                        cues += HapticCue.TargetLocked(bestTarget.id)
                    }
                }

                // Check 400 ms steady hold while locked to auto-enter DIMMING.
                val heldTargetId = lockedTargetId
                if (heldTargetId != null) {
                    val ref = steadyReferenceVector
                    if (ref == null || VectorMath.cosineSimilarity(ref, liveVector) < config.steadyCosThreshold) {
                        steadyReferenceVector = liveVector
                        steadySinceMs = nowMs
                    } else if (nowMs - steadySinceMs >= config.steadyHoldMs) {
                        enterDimmingInternal(
                            targetId = heldTargetId,
                            liveVector = liveVector,
                            lightStates = lightStates,
                            activeAnchor = activeAnchor,
                            nowMs = nowMs,
                            cues = cues,
                        )
                    }
                }
            }

            GestureMode.DIMMING -> {
                val currentLocked = lockedTargetId?.let { id -> targets.find { it.id == id } }
                val lockedScore = currentLocked?.let { scores[it.id] ?: -1f } ?: -1f
                if (currentLocked == null || lockedScore < config.dimUnlockFloorCos) {
                    // User swung arm far away horizontally -> unlock & resume aiming seamlessly.
                    mode = GestureMode.AIMING
                    lockedTargetId = null
                    steadyReferenceVector = null
                    bedNightSafeActivated = false
                    clearStillnessTimer()
                    cues += HapticCue.DimReleased

                    if (bestId != null) {
                        val bestTarget = targets.first { it.id == bestId }
                        if (bestScore > bestTarget.coneThresholdCos) {
                            lockedTargetId = bestTarget.id
                            steadyReferenceVector = liveVector
                            steadySinceMs = nowMs
                            cues += HapticCue.TargetLocked(bestTarget.id)
                        }
                    }
                } else {
                    val rawElevDeg = VectorMath.elevationAngleDeg(liveVector)
                    filteredElevationDeg += config.lowPassAlpha * (rawElevDeg - filteredElevationDeg)
                    val deltaDeg = filteredElevationDeg - lockElevationDeg
                    val effectiveDeg = when {
                        abs(deltaDeg) <= config.deadZoneDeg -> 0f
                        deltaDeg > 0f -> deltaDeg - config.deadZoneDeg
                        else -> deltaDeg + config.deadZoneDeg
                    }
                    val maxEffective = (config.maxPitchSpanDeg - config.deadZoneDeg).coerceAtLeast(1f)
                    val clampedEff = effectiveDeg.coerceIn(-maxEffective, maxEffective)

                    // Upward/downward pitch dims continuously relative to locked baseline.

                    val mapped = if (clampedEff >= 0f) {
                        baseBrightness + (clampedEff / maxEffective) * (1f - baseBrightness)
                    } else {
                        baseBrightness + (clampedEff / maxEffective) * baseBrightness
                    }.coerceIn(0f, 1f)

                    currentBrightness = mapped
                    updateStillnessTimerIfAdjusted(nowMs, currentBrightness, filteredElevationDeg)
                    val candidateBucket = floor((mapped * 20f) + 1e-4f).toInt().coerceIn(0, 20)
                    val prevBucket = lastHapticStepBucket
                    if (prevBucket >= 0 && candidateBucket != prevBucket) {
                        val passedHysteresis = when {
                            candidateBucket > prevBucket ->
                                mapped >= ((prevBucket + 1) * 0.05f + config.dimStepHysteresis).coerceAtMost(0.999f)
                            else ->
                                mapped <= (prevBucket * 0.05f - config.dimStepHysteresis).coerceAtLeast(0.001f)
                        }
                        if (passedHysteresis && (nowMs - lastHapticStepTimeMs) >= config.dimStepCooldownMs) {
                            lastHapticStepBucket = candidateBucket
                            lastHapticStepTimeMs = nowMs
                            cues += HapticCue.DimStep(candidateBucket * 5)
                        }
                    } else if (prevBucket < 0) {
                        lastHapticStepBucket = candidateBucket
                    }
                }
            }
        }

        autoLockAfterStillness(nowMs, cues)

        val remaining = if (isAnimationActive) {
            config.idleTimeoutMs
        } else {
            (config.idleTimeoutMs - (nowMs - lastActivityMs)).coerceAtLeast(0L)
        }

        return GestureSnapshot(
            mode = mode,
            lockedTargetId = lockedTargetId,
            bestCandidateId = bestId,
            bestScore = bestScore,
            scoresById = scores,
            targetBrightness = if (mode == GestureMode.DIMMING) currentBrightness else null,
            bedNightSafeActivated = bedNightSafeActivated,
            inactivityRemainingMs = remaining,
            hapticCues = cues,
            resumeProgress = pauseResumeProgress(nowMs),
            stillnessProgress = stillnessProgressAt(nowMs),
        )
    }

    /**
     * Screen tap acts as clutch:
     * - In AIMING while locked -> enters DIMMING immediately.
     * - In DIMMING -> releases lock and returns to AIMING.
     */
    fun onTap(
        lightStates: Map<String, LightState>,
        activeAnchor: AnchorId,
        nowMs: Long,
    ): GestureSnapshot {
        wake(nowMs)
        val cues = mutableListOf<HapticCue>()
        when (mode) {
            GestureMode.AIMING -> {
                val targetId = lockedTargetId
                val vec = lastLiveVector ?: Vec3(0f, 1f, 0f)
                if (targetId != null) {
                    enterDimmingInternal(
                        targetId = targetId,
                        liveVector = vec,
                        lightStates = lightStates,
                        activeAnchor = activeAnchor,
                        nowMs = nowMs,
                        cues = cues,
                    )
                }
            }
            GestureMode.DIMMING -> {
                releaseControlState(cues = null)
                cues += HapticCue.DimReleased
            }
            GestureMode.PAUSED, GestureMode.IDLE -> {
                mode = GestureMode.AIMING
                resumeUpSinceMs = null
                cues += HapticCue.AimResumed
            }
        }
        return GestureSnapshot(
            mode = mode,
            lockedTargetId = lockedTargetId,
            bestCandidateId = lockedTargetId,
            bestScore = 0f,
            scoresById = emptyMap(),
            targetBrightness = if (mode == GestureMode.DIMMING) currentBrightness else null,
            bedNightSafeActivated = bedNightSafeActivated,
            inactivityRemainingMs = config.idleTimeoutMs,
            hapticCues = cues,
            resumeProgress = 0f,
        )
    }

    /** Disengages active lamp lock, dimming, and pause state (e.g. when swiping away from Aim). */
    fun disengageGestureControl(nowMs: Long): GestureSnapshot {
        val cues = mutableListOf<HapticCue>()
        releaseControlState(cues)
        touch(nowMs)
        return GestureSnapshot(
            mode = mode,
            lockedTargetId = null,
            bestCandidateId = null,
            bestScore = 0f,
            scoresById = emptyMap(),
            targetBrightness = null,
            bedNightSafeActivated = false,
            inactivityRemainingMs = config.idleTimeoutMs,
            hapticCues = cues,
            resumeProgress = 0f,
        )
    }

    fun releaseLock(nowMs: Long) {
        touch(nowMs)
        releaseControlState(cues = null)
    }

    private fun releaseControlState(cues: MutableList<HapticCue>?) {
        if (mode == GestureMode.DIMMING && cues != null) {
            cues += HapticCue.DimReleased
        }
        mode = GestureMode.AIMING
        lockedTargetId = null
        steadyReferenceVector = null
        bedNightSafeActivated = false
        resumeUpSinceMs = null
        clearStillnessTimer()
    }

    private fun updateStillnessTimerIfAdjusted(
        nowMs: Long,
        brightness: Float,
        pitchDeg: Float,
    ) {
        if (stillnessSinceMs == null) {
            stillnessSinceMs = nowMs
            stillnessBrightnessAnchor = brightness
            stillnessPitchAnchorDeg = pitchDeg
            return
        }

        val brightnessChanged = abs(brightness - stillnessBrightnessAnchor) >= config.stillnessBrightnessDeadband
        val pitchChanged = abs(pitchDeg - stillnessPitchAnchorDeg) >= config.stillnessPitchDeadbandDeg
        if (brightnessChanged || pitchChanged) {
            stillnessSinceMs = nowMs
            stillnessBrightnessAnchor = brightness
            stillnessPitchAnchorDeg = pitchDeg
        }
    }

    private fun stillnessProgressAt(nowMs: Long): Float {
        if (mode != GestureMode.DIMMING) return 0f
        val sinceMs = stillnessSinceMs ?: return 0f
        val durationMs = config.stillnessAutoLockMs.coerceAtLeast(1L)
        return ((nowMs - sinceMs).coerceAtLeast(0L).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    private fun autoLockAfterStillness(nowMs: Long, cues: MutableList<HapticCue>) {
        if (mode != GestureMode.DIMMING || stillnessProgressAt(nowMs) < 1f) return
        val targetId = lockedTargetId ?: return
        cues += HapticCue.DimStillnessLocked(targetId, currentBrightness)
        mode = GestureMode.AIMING
        lockedTargetId = null
        steadyReferenceVector = null
        bedNightSafeActivated = false
        resumeUpSinceMs = null
        clearStillnessTimer()
    }

    private fun clearStillnessTimer() {
        stillnessSinceMs = null
        stillnessBrightnessAnchor = 0f
        stillnessPitchAnchorDeg = 0f
    }

    private fun pauseResumeProgress(nowMs: Long): Float {
        if (mode != GestureMode.PAUSED) return 0f
        val startedAt = resumeUpSinceMs ?: return 0f
        return ((nowMs - startedAt).toFloat() / config.resumeHoldMs.toFloat().coerceAtLeast(1f))
            .coerceIn(0f, 1f)
    }

    private fun enterDimmingInternal(
        targetId: String,
        liveVector: Vec3,
        lightStates: Map<String, LightState>,
        activeAnchor: AnchorId,
        nowMs: Long,
        cues: MutableList<HapticCue>,
    ) {
        mode = GestureMode.DIMMING
        lockedTargetId = targetId
        val elevDeg = VectorMath.elevationAngleDeg(liveVector)
        lockElevationDeg = elevDeg
        filteredElevationDeg = elevDeg

        val existing = lightStates[targetId]
        lockedTargetWasOff = existing == null || !existing.isOn || existing.brightness <= 0f
        bedNightSafeActivated = false
        baseBrightness = if (lockedTargetWasOff) {
            0.0f
        } else {
            existing?.brightness?.coerceIn(0f, 1f) ?: 0.5f
        }
        currentBrightness = baseBrightness
        stillnessSinceMs = nowMs
        stillnessBrightnessAnchor = currentBrightness
        stillnessPitchAnchorDeg = elevDeg
        lastHapticStepBucket = floor((currentBrightness * 20f) + 1e-4f).toInt().coerceIn(0, 20)
        lastHapticStepTimeMs = nowMs - config.dimStepCooldownMs
        lastActivityMs = nowMs
        cues += HapticCue.DimEntered
    }

    companion object {
        fun radToDeg(rad: Float): Float = (rad * 180.0 / PI).toFloat()
    }
}
