package com.vectorglow.domain.math

import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * Pure Kotlin 3D vector & quaternion rotation math for gimbal-lock-free spatial pointing in
 * East-North-Up (ENU) world coordinates.
 */
object VectorMath {

    private const val EPSILON = 1e-6f
    private const val RAD_TO_DEG = (180.0 / PI).toFloat()

    /**
     * Converts an Android `TYPE_ROTATION_VECTOR` float array `[qx, qy, qz]` or `[qx, qy, qz, qw, ...]`
     * into a row-major 3x3 rotation matrix transforming device-local vectors into world ENU.
     *
     * Matches AOSP `SensorManager.getRotationMatrixFromVector`.
     */
    fun rotationMatrixFromRotationVector(rotationVector: FloatArray): FloatArray {
        require(rotationVector.size >= 3) {
            "Rotation vector must contain at least 3 elements, got ${rotationVector.size}"
        }
        var q1 = rotationVector[0]
        var q2 = rotationVector[1]
        var q3 = rotationVector[2]
        var q0 = if (rotationVector.size >= 4) {
            rotationVector[3]
        } else {
            val sqNorm = q1 * q1 + q2 * q2 + q3 * q3
            val rem = 1f - sqNorm
            if (rem > 0f) sqrt(rem) else 0f
        }

        // Normalize quaternion to guard against numerical drift.
        val qLen = sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3)
        if (qLen > EPSILON) {
            q0 /= qLen
            q1 /= qLen
            q2 /= qLen
            q3 /= qLen
        } else {
            q0 = 1f
            q1 = 0f
            q2 = 0f
            q3 = 0f
        }

        val sqQ1 = 2f * q1 * q1
        val sqQ2 = 2f * q2 * q2
        val sqQ3 = 2f * q3 * q3
        val q1Q2 = 2f * q1 * q2
        val q3Q0 = 2f * q3 * q0
        val q1Q3 = 2f * q1 * q3
        val q2Q0 = 2f * q2 * q0
        val q2Q3 = 2f * q2 * q3
        val q1Q0 = 2f * q1 * q0

        return floatArrayOf(
            1f - sqQ2 - sqQ3, q1Q2 - q3Q0, q1Q3 + q2Q0,
            q1Q2 + q3Q0, 1f - sqQ1 - sqQ3, q2Q3 - q1Q0,
            q1Q3 - q2Q0, q2Q3 + q1Q0, 1f - sqQ1 - sqQ2,
        )
    }

    /**
     * Computes `v_world = normalize(R * localAxis)`.
     */
    fun transformLocalVectorToWorldEnu(rotationMatrix: FloatArray, localAxis: Vec3): Vec3 {
        require(rotationMatrix.size == 9) {
            "Expected 3x3 rotation matrix (9 elements), got ${rotationMatrix.size}"
        }
        val vx = rotationMatrix[0] * localAxis.x + rotationMatrix[1] * localAxis.y + rotationMatrix[2] * localAxis.z
        val vy = rotationMatrix[3] * localAxis.x + rotationMatrix[4] * localAxis.y + rotationMatrix[5] * localAxis.z
        val vz = rotationMatrix[6] * localAxis.x + rotationMatrix[7] * localAxis.y + rotationMatrix[8] * localAxis.z
        return Vec3(vx, vy, vz).normalized()
    }

    /** Combined world ENU pointing vector and watch-face upward Z component in [-1, 1]. */
    data class OrientationSample(
        val forearmVector: Vec3,
        val watchFaceUpZ: Float,
    )

    private val watchFaceLocalNormal = Vec3(0f, 0f, 1f)

    /** Projects both the forearm pointing axis and watch-face normal (+Z) into world ENU space. */
    fun projectOrientation(rotationVector: FloatArray, forearmAxis: ForearmAxis): OrientationSample {
        val matrix = rotationMatrixFromRotationVector(rotationVector)
        val forearmVector = transformLocalVectorToWorldEnu(matrix, forearmAxis.localVector)
        val watchFaceWorld = transformLocalVectorToWorldEnu(matrix, watchFaceLocalNormal)
        return OrientationSample(
            forearmVector = forearmVector,
            watchFaceUpZ = watchFaceWorld.z.coerceIn(-1f, 1f),
        )
    }

    fun projectForearmVector(rotationVector: FloatArray, forearmAxis: ForearmAxis): Vec3 =
        projectOrientation(rotationVector, forearmAxis).forearmVector

    fun cosineSimilarity(a: Vec3, b: Vec3): Float {
        val na = a.normalized()
        val nb = b.normalized()
        if (na == Vec3.ZERO || nb == Vec3.ZERO) return 0f
        return (na dot nb).coerceIn(-1f, 1f)
    }

    /**
     * World elevation angle `alpha = arcsin(v_z)` in radians, in `[-pi/2, +pi/2]`.
     */
    fun elevationAngleRad(worldVector: Vec3): Float {
        val unit = worldVector.normalized()
        return asin(unit.z.coerceIn(-1f, 1f))
    }

    fun elevationAngleDeg(worldVector: Vec3): Float = elevationAngleRad(worldVector) * RAD_TO_DEG

    /**
     * Averages a stream of normalized forearm samples (e.g. ~50 samples over 2 seconds) and
     * re-normalizes to produce a calibrated ENU target vector.
     */
    fun averageNormalizedVectors(samples: List<Vec3>): Vec3 {
        if (samples.isEmpty()) return Vec3.ZERO
        var sx = 0f
        var sy = 0f
        var sz = 0f
        var count = 0
        for (sample in samples) {
            val unit = sample.normalized()
            if (unit != Vec3.ZERO) {
                sx += unit.x
                sy += unit.y
                sz += unit.z
                count++
            }
        }
        if (count == 0) return Vec3.ZERO
        val mean = Vec3(sx / count, sy / count, sz / count)
        val norm = mean.norm()
        return if (norm < EPSILON) Vec3.ZERO else Vec3(mean.x / norm, mean.y / norm, mean.z / norm)
    }

    /**
     * Positive Euclidean modulo wrapping into `[0.0, 1.0)`.
     */
    fun wrapUnit(value: Float): Float {
        if (value.isNaN() || value.isInfinite()) return 0f
        val mod = ((value % 1f) + 1f) % 1f
        return if (abs(mod - 1f) < 1e-6f || abs(mod) < 1e-7f) 0f else mod
    }
}
