package com.vectorglow.domain.math

import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.LightTarget
import com.vectorglow.data.model.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorMathTest {

    @Test
    fun `identity rotation quaternion maps PLUS_X to East and MINUS_X to West`() {
        val identity = floatArrayOf(0f, 0f, 0f, 1f)
        val plusX = VectorMath.projectForearmVector(identity, ForearmAxis.PLUS_X)
        val minusX = VectorMath.projectForearmVector(identity, ForearmAxis.MINUS_X)

        assertVec3Close(Vec3(1f, 0f, 0f), plusX)
        assertVec3Close(Vec3(-1f, 0f, 0f), minusX)
    }

    @Test
    fun `90 degree yaw around Z rotates PLUS_X from East to North for 3 and 4 element rotation vectors`() {
        val halfAngle = (PI / 4.0).toFloat() // 90 deg / 2
        val qz = sin(halfAngle)
        val qw = cos(halfAngle)

        val vec4 = VectorMath.projectForearmVector(floatArrayOf(0f, 0f, qz, qw), ForearmAxis.PLUS_X)
        val vec3 = VectorMath.projectForearmVector(floatArrayOf(0f, 0f, qz), ForearmAxis.PLUS_X)

        assertVec3Close(Vec3(0f, 1f, 0f), vec4)
        assertVec3Close(vec4, vec3)
    }

    @Test
    fun `wrist roll around forearm X axis keeps world pointing vector invariant (gimbal lock free)`() {
        val rollHalf = (PI / 4.0).toFloat() // 90 deg roll like lying on side in bed
        val qx = sin(rollHalf)
        val qw = cos(rollHalf)

        val rolled = VectorMath.projectForearmVector(floatArrayOf(qx, 0f, 0f, qw), ForearmAxis.PLUS_X)
        assertVec3Close(Vec3(1f, 0f, 0f), rolled)
    }

    @Test
    fun `elevation angle equals arcsin of world Z across negative zero and positive pitch`() {
        val deg30Up = Vec3(cos(PI / 6.0).toFloat(), 0f, sin(PI / 6.0).toFloat())
        val deg30Down = Vec3(0f, cos(PI / 6.0).toFloat(), -sin(PI / 6.0).toFloat())
        val level = Vec3(0f, 1f, 0f)

        assertEquals(30f, VectorMath.elevationAngleDeg(deg30Up), 0.05f)
        assertEquals(-30f, VectorMath.elevationAngleDeg(deg30Down), 0.05f)
        assertEquals(0f, VectorMath.elevationAngleDeg(level), 0.001f)
    }

    @Test
    fun `50 sample calibration averaging suppresses symmetric jitter and normalizes output`() {
        val samples = (0 until 50).map { idx ->
            val dx = if (idx % 2 == 0) 0.08f else -0.08f
            val dz = if (idx % 4 < 2) 0.05f else -0.05f
            Vec3(dx, 1f, dz).normalized()
        }
        val avg = VectorMath.averageNormalizedVectors(samples)
        assertEquals(1f, avg.norm(), 1e-4f)
        assertTrue(VectorMath.cosineSimilarity(avg, Vec3(0f, 1f, 0f)) > 0.999f)
    }

    @Test
    fun `tangent basis and 2D projection produce orthonormal basis and normalized u_x w_y theta`() {
        val targets = listOf(
            LightTarget("left", "Left", directionVector = Vec3(-1f, 1f, 0f).normalized()),
            LightTarget("top", "Top", directionVector = Vec3(0f, 1f, 1f).normalized()),
            LightTarget("right", "Right", directionVector = Vec3(1f, 1f, -0.5f).normalized()),
        )

        val center = SpatialFieldProjector.computeFieldCenter(targets.map { it.directionVector })
        val basis = SpatialFieldProjector.computeTangentBasis(center)

        assertEquals(1f, basis.right.norm(), 1e-4f)
        assertEquals(1f, basis.up.norm(), 1e-4f)
        assertEquals(0f, basis.right dot basis.center, 1e-4f)
        assertEquals(0f, basis.up dot basis.center, 1e-4f)
        assertEquals(0f, basis.right dot basis.up, 1e-4f)

        val projected = SpatialFieldProjector.project(targets).associateBy { it.id }
        val left = projected.getValue("left")
        val top = projected.getValue("top")
        val right = projected.getValue("right")

        assertEquals(0f, left.coordinate.uX, 1e-4f)
        assertEquals(1f, right.coordinate.uX, 1e-4f)
        assertEquals(1f, top.coordinate.wY, 1e-4f)
        assertEquals(0f, right.coordinate.wY, 1e-4f)

        assertTrue(left.theta >= 0f && left.theta < 1f)
        assertTrue(top.theta >= 0f && top.theta < 1f)
        assertTrue(right.theta >= 0f && right.theta < 1f)
        // Top point (u ~ 0.5, w = 1.0) is near +90 deg -> theta ~ 0.25
        assertEquals(0.25f, top.theta, 0.05f)
    }

    @Test
    fun `zenith singularity fallback still produces valid orthonormal tangent basis`() {
        val basis = SpatialFieldProjector.computeTangentBasis(Vec3(0f, 0f, 1f))
        assertEquals(1f, basis.right.norm(), 1e-4f)
        assertEquals(1f, basis.up.norm(), 1e-4f)
        assertEquals(0f, basis.right dot basis.up, 1e-4f)
    }

    @Test
    fun `wrapUnit wraps negative and greater-than-one values cleanly into 0 to 1`() {
        assertEquals(0f, VectorMath.wrapUnit(0f), 1e-6f)
        assertEquals(0f, VectorMath.wrapUnit(-0f), 1e-6f)
        assertEquals(0f, VectorMath.wrapUnit(1f), 1e-6f)
        assertEquals(0.25f, VectorMath.wrapUnit(1.25f), 1e-6f)
        assertEquals(0.75f, VectorMath.wrapUnit(-0.25f), 1e-6f)
        assertEquals(0.75f, VectorMath.wrapUnit(-1.25f), 1e-6f)
    }

    @Test
    fun `projectOrientation reports watchFaceUpZ across face-up sideways and face-down rolls`() {
        val faceUp = VectorMath.projectOrientation(floatArrayOf(0f, 0f, 0f, 1f), ForearmAxis.PLUS_X)
        assertVec3Close(Vec3(1f, 0f, 0f), faceUp.forearmVector)
        assertEquals(1f, faceUp.watchFaceUpZ, 1e-3f)

        val sideways = VectorMath.projectOrientation(
            floatArrayOf(sin(PI / 4.0).toFloat(), 0f, 0f, cos(PI / 4.0).toFloat()),
            ForearmAxis.PLUS_X,
        )
        assertVec3Close(Vec3(1f, 0f, 0f), sideways.forearmVector)
        assertEquals(0f, sideways.watchFaceUpZ, 1e-3f)

        val faceDown = VectorMath.projectOrientation(floatArrayOf(1f, 0f, 0f, 0f), ForearmAxis.PLUS_X)
        assertVec3Close(Vec3(1f, 0f, 0f), faceDown.forearmVector)
        assertEquals(-1f, faceDown.watchFaceUpZ, 1e-3f)
    }

    private fun assertVec3Close(expected: Vec3, actual: Vec3, tol: Float = 1e-4f) {
        assertTrue("Expected $expected, got $actual", abs(expected.x - actual.x) < tol)
        assertTrue("Expected $expected, got $actual", abs(expected.y - actual.y) < tol)
        assertTrue("Expected $expected, got $actual", abs(expected.z - actual.z) < tol)
        assertEquals(1f, sqrt(actual.normSquared()), 1e-3f)
    }
}
