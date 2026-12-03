package com.vectorglow.domain.math

import com.vectorglow.data.model.BulbCoordinate
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.ProjectedLightPoint
import com.vectorglow.data.model.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2

data class TangentBasis(
    val center: Vec3,
    val right: Vec3,
    val up: Vec3,
)

/**
 * Computes the local 2D tangent plane `(u_x, w_y)` and polar coordinates `theta` from calibrated
 * 3D world-space vectors `v_i` without requiring separate room layout setup.
 */
object SpatialFieldProjector {

    private const val EPSILON = 1e-5f
    private const val TWO_PI = (2.0 * PI).toFloat()

    fun computeFieldCenter(vectors: List<Vec3>): Vec3 {
        if (vectors.isEmpty()) return Vec3(0f, 1f, 0f)
        var sx = 0f
        var sy = 0f
        var sz = 0f
        for (v in vectors) {
            val u = v.normalized()
            sx += u.x
            sy += u.y
            sz += u.z
        }
        val sum = Vec3(sx, sy, sz)
        return if (sum.norm() < EPSILON) Vec3(0f, 1f, 0f) else sum.normalized()
    }

    fun computeTangentBasis(
        fieldCenter: Vec3,
        worldUp: Vec3 = Vec3.WORLD_UP_ENU,
    ): TangentBasis {
        val c = if (fieldCenter.norm() < EPSILON) Vec3(0f, 1f, 0f) else fieldCenter.normalized()
        // If pointing straight up/down near zenith, choose North as fallback up reference.
        val upRef = if (abs(c dot worldUp) > 0.999f) Vec3(0f, 1f, 0f) else worldUp
        val r = (c cross upRef).normalized()
        val u = (r cross c).normalized()
        return TangentBasis(center = c, right = r, up = u)
    }

    /**
     * Projects targets onto `(r, u)`, min-max normalizes into `(u_x, w_y) in [0, 1]^2`, and
     * derives polar angle `theta in [0, 1)`.
     */
    fun project(targets: List<LightTarget>): List<ProjectedLightPoint> {
        if (targets.isEmpty()) return emptyList()
        val vectors = targets.map { it.directionVector.normalized() }
        val center = computeFieldCenter(vectors)
        val basis = computeTangentBasis(center)

        val rawX = vectors.map { it dot basis.right }
        val rawY = vectors.map { it dot basis.up }

        val minX = rawX.min()
        val maxX = rawX.max()
        val minY = rawY.min()
        val maxY = rawY.max()

        val spanX = maxX - minX
        val spanY = maxY - minY

        return targets.indices.map { i ->
            val uX = if (spanX < EPSILON) 0.5f else ((rawX[i] - minX) / spanX).coerceIn(0f, 1f)
            val wY = if (spanY < EPSILON) 0.5f else ((rawY[i] - minY) / spanY).coerceIn(0f, 1f)
            val rawAngle = atan2((wY - 0.5f).toDouble(), (uX - 0.5f).toDouble()).toFloat()
            val theta = VectorMath.wrapUnit(rawAngle / TWO_PI)
            ProjectedLightPoint(
                id = targets[i].id,
                coordinate = BulbCoordinate(uX = uX, wY = wY),
                theta = theta,
            )
        }
    }

    /**
     * Projects an arbitrary live pointing vector into the normalized `[0, 1]` bounding box of
     * [targets] for UI reticle rendering.
     */
    fun projectLiveReticle(liveVector: Vec3, targets: List<LightTarget>): BulbCoordinate {
        if (targets.isEmpty()) return BulbCoordinate(0.5f, 0.5f)
        val vectors = targets.map { it.directionVector.normalized() }
        val center = computeFieldCenter(vectors)
        val basis = computeTangentBasis(center)

        val rawX = vectors.map { it dot basis.right }
        val rawY = vectors.map { it dot basis.up }
        val minX = rawX.min()
        val maxX = rawX.max()
        val minY = rawY.min()
        val maxY = rawY.max()
        val spanX = maxX - minX
        val spanY = maxY - minY

        val unit = liveVector.normalized()
        val lx = unit dot basis.right
        val ly = unit dot basis.up

        val uX = if (spanX < EPSILON) 0.5f else ((lx - minX) / spanX).coerceIn(-0.15f, 1.15f)
        val wY = if (spanY < EPSILON) 0.5f else ((ly - minY) / spanY).coerceIn(-0.15f, 1.15f)
        return BulbCoordinate(uX = uX, wY = wY)
    }
}
