package com.vectorglow.domain.animation

import com.vectorglow.data.model.AnimationMode
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.domain.math.SpatialFieldProjector
import com.vectorglow.domain.math.VectorMath

/**
 * Evaluates spatial wrap-around animations across the 2D tangent-projected light field `(u_x, w_y)`
 * and polar angle `theta` using cyclic palette sampling `P(...)`.
 */
object SpatialAnimationEngine {

    /**
     * Computes palette sample parameter `t in [0, 1)` for a light at [point] under [mode] and
     * animation [phase].
     */
    fun sampleParameter(
        point: ProjectedLightPoint,
        mode: AnimationMode,
        phase: Float,
    ): Float {
        val u = point.coordinate.uX
        val w = point.coordinate.wY
        val theta = point.theta
        val phi = VectorMath.wrapUnit(phase)
        return when (mode) {
            AnimationMode.LEFT_TO_RIGHT -> VectorMath.wrapUnit(u - phi)
            AnimationMode.RIGHT_TO_LEFT -> VectorMath.wrapUnit(u + phi)
            AnimationMode.DOWN_TO_UP -> VectorMath.wrapUnit(w - phi)
            AnimationMode.UP_TO_DOWN -> VectorMath.wrapUnit(w + phi)
            AnimationMode.CIRCULAR_CW -> VectorMath.wrapUnit(theta + phi)
            AnimationMode.CIRCULAR_CCW -> VectorMath.wrapUnit(theta - phi)
        }
    }

    fun evaluateFrame(
        targets: List<LightTarget>,
        palette: CyclicPalette,
        mode: AnimationMode,
        phase: Float,
        brightness: Float = 0.65f,
    ): Map<String, LightState> {
        if (targets.isEmpty()) return emptyMap()
        val points = SpatialFieldProjector.project(targets)
        val clampedBrightness = brightness.coerceIn(0.01f, 1f)
        val out = LinkedHashMap<String, LightState>(points.size)
        for (point in points) {
            val t = sampleParameter(point, mode, phase)
            val xy = palette.sampleCieXy(t)
            out[point.id] = LightState(
                isOn = true,
                brightness = clampedBrightness,
                cieX = xy.x,
                cieY = xy.y,
            )
        }
        return out
    }

    fun advancePhase(
        currentPhase: Float,
        deltaMs: Long,
        cyclesPerSecond: Float,
    ): Float {
        if (deltaMs <= 0L || cyclesPerSecond == 0f) return VectorMath.wrapUnit(currentPhase)
        val deltaCycles = (deltaMs / 1000f) * cyclesPerSecond
        return VectorMath.wrapUnit(currentPhase + deltaCycles)
    }
}
