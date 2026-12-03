package com.vectorglow.domain.gesture

import com.vectorglow.data.model.AnchorId
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.Vec3
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureStateMachineTest {

    private val targets = listOf(
        LightTarget("lamp_n", "North", directionVector = Vec3(0f, 1f, 0f)),
        LightTarget("lamp_e", "East", directionVector = Vec3(1f, 0f, 0f)),
    )

    private fun vectorAtCosFromNorth(cosVal: Float): Vec3 {
        val angle = acos(cosVal.coerceIn(-1f, 1f))
        return Vec3(sin(angle), cosVal, 0f).normalized()
    }

    private fun northWithPitchDeg(deg: Float): Vec3 {
        val rad = (deg * PI / 180.0).toFloat()
        return Vec3(0f, cos(rad), sin(rad)).normalized()
    }

    @Test
    fun `cone hysteresis locks strictly above 0_90 holds above 0_85 and unlocks below 0_85`() {
        val machine = GestureStateMachine()
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.5f))

        // At 0.895 (< 0.90): should NOT lock
        val s1 = machine.onSensorSample(vectorAtCosFromNorth(0.895f), targets, states, AnchorId.COUCH, 100L)
        assertNull(s1.lockedTargetId)
        assertTrue(s1.hapticCues.isEmpty())

        // At 0.91 (> 0.90): should lock and emit TargetLocked haptic cue
        val s2 = machine.onSensorSample(vectorAtCosFromNorth(0.91f), targets, states, AnchorId.COUCH, 200L)
        assertEquals("lamp_n", s2.lockedTargetId)
        assertEquals(listOf(HapticCue.TargetLocked("lamp_n")), s2.hapticCues)

        // Drift back to 0.86 (between 0.85 and 0.90): hysteresis maintains lock!
        val s3 = machine.onSensorSample(vectorAtCosFromNorth(0.86f), targets, states, AnchorId.COUCH, 300L)
        assertEquals("lamp_n", s3.lockedTargetId)
        assertEquals(GestureMode.AIMING, s3.mode)

        // Drift further to 0.84 (< 0.85): unlocks
        val s4 = machine.onSensorSample(vectorAtCosFromNorth(0.84f), targets, states, AnchorId.COUCH, 400L)
        assertNull(s4.lockedTargetId)
    }

    @Test
    fun `holding wrist steady for 400 ms enters DIMMING mode while jitter resets timer`() {
        val machine = GestureStateMachine()
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.5f))

        // Lock onto North
        val aim = Vec3(0f, 1f, 0f)
        machine.onSensorSample(aim, targets, states, AnchorId.COUCH, 1000L)

        // 350ms steady -> still AIMING
        val before400 = machine.onSensorSample(aim, targets, states, AnchorId.COUCH, 1350L)
        assertEquals(GestureMode.AIMING, before400.mode)

        // Move slightly (> 5.1 deg) at 1360ms -> resets steady timer
        val moved = vectorAtCosFromNorth(0.985f)
        val afterMove = machine.onSensorSample(moved, targets, states, AnchorId.COUCH, 1360L)
        assertEquals(GestureMode.AIMING, afterMove.mode)

        // Hold steady at new vector: 1700ms (< 400ms since 1360ms) -> still AIMING
        val almostReady = machine.onSensorSample(moved, targets, states, AnchorId.COUCH, 1700L)
        assertEquals(GestureMode.AIMING, almostReady.mode)

        // At 1765ms (>= 400ms since 1360ms) -> enters DIMMING!
        val entered = machine.onSensorSample(moved, targets, states, AnchorId.COUCH, 1765L)
        assertEquals(GestureMode.DIMMING, entered.mode)
        assertEquals("lamp_n", entered.lockedTargetId)
        assertTrue(entered.hapticCues.contains(HapticCue.DimEntered))
    }

    @Test
    fun `pitch to dim obeys 1_5 deg dead zone, ramps 0 to 100 across -17_5 to +17_5 half range, and emits 5 pct ticks`() {
        val machine = GestureStateMachine(GestureConfig(lowPassAlpha = 1.0f)) // exact filter for boundary verification
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.50f))

        machine.onSensorSample(northWithPitchDeg(0f), targets, states, AnchorId.COUCH, 100L)
        val dimStart = machine.onTap(states, AnchorId.COUCH, 200L)
        assertEquals(GestureMode.DIMMING, dimStart.mode)
        assertEquals(0.50f, dimStart.targetBrightness!!, 1e-4f)

        // Inside +-1.5 deg dead zone: brightness remains unchanged at 0.50
        val inDeadZone = machine.onSensorSample(northWithPitchDeg(1.2f), targets, states, AnchorId.COUCH, 300L)
        assertEquals(0.50f, inDeadZone.targetBrightness!!, 1e-4f)

        // Half-range pitch up to +17.5 deg: reaches 100% and fires DimStep cues
        val fullUp = machine.onSensorSample(northWithPitchDeg(17.5f), targets, states, AnchorId.COUCH, 400L)
        assertEquals(1.0f, fullUp.targetBrightness!!, 1e-4f)
        assertTrue(fullUp.hapticCues.any { it is HapticCue.DimStep })

        // Half-range pitch down to -17.5 deg: reaches 0%
        val fullDown = machine.onSensorSample(northWithPitchDeg(-17.5f), targets, states, AnchorId.COUCH, 500L)
        assertEquals(0.0f, fullDown.targetBrightness!!, 1e-4f)
    }

    @Test
    fun `bed mode initializes OFF bulb at 1 percent night safe before ramping upward`() {
        val machine = GestureStateMachine(GestureConfig(lowPassAlpha = 1.0f))
        val states = mapOf("lamp_n" to LightState(isOn = false, brightness = 0.0f))

        machine.onSensorSample(northWithPitchDeg(0f), targets, states, AnchorId.BED, 100L)
        val dimStart = machine.onTap(states, AnchorId.BED, 200L)

        assertEquals(GestureMode.DIMMING, dimStart.mode)
        assertTrue(dimStart.bedNightSafeActivated)
        assertEquals(0.01f, dimStart.targetBrightness!!, 1e-4f)

        // Small upward tilt out of dead zone ramps gently above 1%, not jumping to 50%
        val slightLift = machine.onSensorSample(northWithPitchDeg(3.5f), targets, states, AnchorId.BED, 300L)
        assertTrue(slightLift.targetBrightness!! > 0.01f && slightLift.targetBrightness!! < 0.20f)
    }

    @Test
    fun `swinging horizontally off locked lamp in DIMMING releases lock and acquires new lamp`() {
        val machine = GestureStateMachine()
        val states = mapOf(
            "lamp_n" to LightState(isOn = true, brightness = 0.6f),
            "lamp_e" to LightState(isOn = true, brightness = 0.4f),
        )

        machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 100L)
        val dimming = machine.onTap(states, AnchorId.COUCH, 200L)
        assertEquals(GestureMode.DIMMING, dimming.mode)
        assertEquals("lamp_n", dimming.lockedTargetId)

        // Swing 90 deg right toward East lamp -> unlocks North, emits DimReleased & TargetLocked(lamp_e)
        val swung = machine.onSensorSample(Vec3(1f, 0f, 0f), targets, states, AnchorId.COUCH, 300L)
        assertEquals(GestureMode.AIMING, swung.mode)
        assertEquals("lamp_e", swung.lockedTargetId)
        assertTrue(swung.hapticCues.contains(HapticCue.DimReleased))
        assertTrue(swung.hapticCues.contains(HapticCue.TargetLocked("lamp_e")))
    }

    @Test
    fun `dimming step haptics obey 1_5 percent boundary hysteresis and 60 ms cooldown`() {
        val machine = GestureStateMachine(
            GestureConfig(
                lowPassAlpha = 1.0f,
                dimStepHysteresis = 0.015f,
                dimStepCooldownMs = 60L,
            ),
        )
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.50f))

        machine.onSensorSample(northWithPitchDeg(0f), targets, states, AnchorId.COUCH, 100L)
        machine.onTap(states, AnchorId.COUCH, 200L) // base = 0.50 (bucket 10)

        // Small jitter crossing 55% boundary without clearing 1.5% hysteresis (55% + 1.5% = 56.5%)
        // Pitch +3.2 deg -> eff = 1.7 deg -> +1.7/16 * 0.50 = +0.053 -> 55.3%
        val jitterUp = machine.onSensorSample(northWithPitchDeg(3.2f), targets, states, AnchorId.COUCH, 300L)
        assertTrue("Expected no DimStep within 1.5% hysteresis", jitterUp.hapticCues.none { it is HapticCue.DimStep })

        // Cross clearly past 56.5% at 360ms -> fires DimStep(55)
        val clearUp = machine.onSensorSample(northWithPitchDeg(4.0f), targets, states, AnchorId.COUCH, 360L)
        assertTrue(clearUp.hapticCues.contains(HapticCue.DimStep(55)))

        // Immediately jump far higher ONLY 20ms later (at 380ms < 60ms cooldown) -> suppressed by 60ms cooldown
        val tooSoon = machine.onSensorSample(northWithPitchDeg(10.0f), targets, states, AnchorId.COUCH, 380L)
        assertTrue("Expected cooldown suppression within 60ms", tooSoon.hapticCues.none { it is HapticCue.DimStep })

        // At 425ms (>= 60ms after 360ms) -> fires DimStep cleanly
        val afterCooldown = machine.onSensorSample(northWithPitchDeg(10.0f), targets, states, AnchorId.COUCH, 425L)
        assertTrue(afterCooldown.hapticCues.any { it is HapticCue.DimStep })
    }

    @Test
    fun `inactivity enters IDLE after 10 seconds unless an active animation is running`() {
        val machine = GestureStateMachine()
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.5f))

        machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 1_000L)

        // While animation is active, even 60s later remains active (not IDLE)
        val duringAnim = machine.onTick(nowMs = 61_000L, isAnimationActive = true)
        assertEquals(GestureMode.AIMING, duringAnim.mode)

        // Touch at 61_000L, check 9_500ms later (not IDLE) vs 10_000ms later (IDLE)
        machine.touch(61_000L)
        val beforeTimeout = machine.onTick(nowMs = 70_500L, isAnimationActive = false)
        assertEquals(GestureMode.AIMING, beforeTimeout.mode)

        val afterTimeout = machine.onTick(nowMs = 71_000L, isAnimationActive = false)
        assertEquals(GestureMode.IDLE, afterTimeout.mode)
        assertFalse(afterTimeout.inactivityRemainingMs > 0L)
    }

    @Test
    fun `rotating watch downwards confirms brightness and disengages aiming until held up`() {
        val machine = GestureStateMachine()
        val states = mapOf(
            "lamp_n" to LightState(isOn = true, brightness = 0.50f),
            "lamp_e" to LightState(isOn = true, brightness = 0.50f),
        )

        // Lock and enter DIMMING, raise pitch slightly, then rotate watch downwards.
        machine.onSensorSample(northWithPitchDeg(0f), targets, states, AnchorId.COUCH, 100L)
        machine.onTap(states, AnchorId.COUCH, 200L)
        val dimmed = machine.onSensorSample(northWithPitchDeg(8f), targets, states, AnchorId.COUCH, 300L)
        assertEquals(GestureMode.DIMMING, dimmed.mode)

        val confirmed = machine.onSensorSample(
            liveVectorRaw = northWithPitchDeg(8f),
            targets = targets,
            lightStates = states,
            activeAnchor = AnchorId.COUCH,
            nowMs = 400L,
            watchFaceUpZ = -0.45f,
        )
        assertEquals(GestureMode.PAUSED, confirmed.mode)
        assertEquals(null, confirmed.lockedTargetId)
        assertEquals(null, confirmed.targetBrightness)
        assertTrue(confirmed.hapticCues.contains(HapticCue.DimConfirmed))

        // While paused and not held up >= 1.5s, aiming directly at another lamp must NOT lock or dim.
        val whilePaused = machine.onSensorSample(
            liveVectorRaw = Vec3(1f, 0f, 0f),
            targets = targets,
            lightStates = states,
            activeAnchor = AnchorId.COUCH,
            nowMs = 1_000L,
            watchFaceUpZ = 0.10f,
        )
        assertEquals(GestureMode.PAUSED, whilePaused.mode)
        assertEquals(null, whilePaused.lockedTargetId)
        assertEquals(null, whilePaused.targetBrightness)
    }

    @Test
    fun `turning watch upwards resumes aiming only after 1_5s hold and only when in aim mode`() {
        val machine = GestureStateMachine()
        val states = mapOf("lamp_n" to LightState(isOn = true, brightness = 0.5f))

        machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 100L)
        machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 200L, watchFaceUpZ = -0.50f)

        // Turn up for 1000ms (< 1500ms) -> still PAUSED with progress > 0.
        machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 1_000L, watchFaceUpZ = 0.80f)
        val halfway = machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 2_000L, watchFaceUpZ = 0.80f)
        assertEquals(GestureMode.PAUSED, halfway.mode)
        assertTrue(halfway.resumeProgress > 0.5f)

        // Brief drop below resumeFaceUpMinZ resets hold timer.
        val dipped = machine.onSensorSample(Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 2_100L, watchFaceUpZ = 0.20f)
        assertEquals(GestureMode.PAUSED, dipped.mode)
        assertEquals(0f, dipped.resumeProgress, 1e-4f)

        // Turning up off the aim tile (canResumeAiming = false) must NOT resume even after 1.5s.
        machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 2_200L,
            watchFaceUpZ = 0.80f, canResumeAiming = false,
        )
        val offAimTile = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 4_000L,
            watchFaceUpZ = 0.80f, canResumeAiming = false,
        )
        assertEquals(GestureMode.PAUSED, offAimTile.mode)

        // Back in aim mode: hold continuously for 1500ms to resume AIMING.
        machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 4_100L,
            watchFaceUpZ = 0.80f, canResumeAiming = true,
        )
        val almostResumed = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 5_599L,
            watchFaceUpZ = 0.80f, canResumeAiming = true,
        )
        assertEquals(GestureMode.PAUSED, almostResumed.mode)

        val resumed = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 5_600L,
            watchFaceUpZ = 0.80f, canResumeAiming = true,
        )
        assertEquals(GestureMode.AIMING, resumed.mode)
        assertTrue(resumed.hapticCues.contains(HapticCue.AimResumed))

        // Next sample can re-acquire targets normally.
        val reAcquired = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 5_620L,
            watchFaceUpZ = 0.80f, canResumeAiming = true,
        )
        assertEquals("lamp_n", reAcquired.lockedTargetId)
    }

    @Test
    fun `leaving aim tile disengages brightness control and ignores gestures until returning`() {
        val machine = GestureStateMachine()
        val states = mapOf(
            "lamp_n" to LightState(isOn = true, brightness = 0.50f),
            "lamp_e" to LightState(isOn = true, brightness = 0.50f),
        )

        // Lock and enter DIMMING on Aim tile, then change pitch brightness.
        machine.onSensorSample(northWithPitchDeg(0f), targets, states, AnchorId.COUCH, 100L)
        machine.onTap(states, AnchorId.COUCH, 200L)
        val dimming = machine.onSensorSample(northWithPitchDeg(8f), targets, states, AnchorId.COUCH, 300L)
        assertEquals(GestureMode.DIMMING, dimming.mode)
        assertEquals("lamp_n", dimming.lockedTargetId)

        // Swiping away from Aim tile disengages lock and brightness control immediately.
        val leftAim = machine.disengageGestureControl(350L)
        assertEquals(GestureMode.AIMING, leftAim.mode)
        assertNull(leftAim.lockedTargetId)
        assertNull(leftAim.targetBrightness)
        assertEquals(listOf(HapticCue.DimReleased), leftAim.hapticCues)

        // While off the Aim tile (gestureControlEnabled = false), pointing, holding steady,
        // or tilting face down must not lock, dim, pause, or emit gesture haptics.
        val offTilePoint = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 400L,
            gestureControlEnabled = false,
        )
        val offTileHold = machine.onSensorSample(
            Vec3(0f, 1f, 0f), targets, states, AnchorId.COUCH, 1_000L,
            gestureControlEnabled = false,
        )
        val offTileFaceDown = machine.onSensorSample(
            Vec3(1f, 0f, 0f), targets, states, AnchorId.COUCH, 1_200L,
            watchFaceUpZ = -0.60f, gestureControlEnabled = false,
        )
        for (snap in listOf(offTilePoint, offTileHold, offTileFaceDown)) {
            assertEquals(GestureMode.AIMING, snap.mode)
            assertNull(snap.lockedTargetId)
            assertNull(snap.targetBrightness)
            assertTrue(snap.hapticCues.isEmpty())
        }

        // Swiping back to the Aim tile re-enables normal lamp acquisition cleanly.
        val returned = machine.onSensorSample(
            Vec3(1f, 0f, 0f), targets, states, AnchorId.COUCH, 1_300L,
            gestureControlEnabled = true,
        )
        assertEquals(GestureMode.AIMING, returned.mode)
        assertEquals("lamp_e", returned.lockedTargetId)
    }
}
