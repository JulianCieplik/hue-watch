package com.vectorglow.data.model

import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Stationary user anchor positions in the room, aligned with Phase 2 PostgreSQL/RAG schema
 * (`BED` / `COUCH`). Legacy `"SOFA"` strings parse to [COUCH].
 */
@Serializable
enum class AnchorId {
    BED,
    COUCH,
    ;

    companion object {
        fun fromName(raw: String): AnchorId = when (raw.trim().uppercase()) {
            "BED" -> BED
            "COUCH", "SOFA" -> COUCH
            else -> throw IllegalArgumentException("Unknown AnchorId: $raw")
        }
    }
}

/**
 * Immutable 3D vector in world East-North-Up (ENU) coordinates or watch-local coordinates.
 */
@Serializable
data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float,
) {
    fun normSquared(): Float = x * x + y * y + z * z

    fun norm(): Float = sqrt(normSquared())

    fun normalized(): Vec3 {
        val len = norm()
        return if (len < 1e-6f) ZERO else Vec3(x / len, y / len, z / len)
    }

    infix fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    infix fun cross(other: Vec3): Vec3 = Vec3(
        x = y * other.z - z * other.y,
        y = z * other.x - x * other.z,
        z = x * other.y - y * other.x,
    )

    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    operator fun times(scalar: Float): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)

    fun toFloatArray(): FloatArray = floatArrayOf(x, y, z)

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val WORLD_UP_ENU = Vec3(0f, 0f, 1f)

        fun fromFloatArray(values: FloatArray): Vec3 {
            require(values.size >= 3) { "Expected at least 3 components, got ${values.size}" }
            return Vec3(values[0], values[1], values[2])
        }
    }
}

/**
 * Normalized 2D tangent-plane coordinates `(u_x, w_y)` in `[0.0, 1.0]` used by spatial
 * animations, watch dot-map UI, and Phase 2 room context prompts.
 */
@Serializable
data class BulbCoordinate(
    @SerialName("u_x") val uX: Float,
    @SerialName("w_y") val wY: Float,
)

/**
 * Projected 2D + polar coordinates of a light inside the active [AnchorProfile] field.
 */
@Serializable
data class ProjectedLightPoint(
    val id: String,
    val coordinate: BulbCoordinate,
    val theta: Float,
)

/**
 * Hardware color capability of a bulb, aligned with Phase 2 RAG context metadata.
 */
@Serializable
enum class CapabilityType {
    COLOR_GAMUT,
    WHITE_AMBIANCE,
    DIMMING_ONLY,
}

/**
 * Calibrated physical or virtual lamp target within an [AnchorProfile].
 */
@Serializable
data class LightTarget(
    val id: String,
    val name: String,
    @SerialName("area_tag") val areaTag: String = name.lowercase(),
    val directionVector: Vec3,
    val coneThresholdCos: Float = 0.90f,
    val unlockThresholdCos: Float = 0.85f,
    val pinnedPaletteOffset: Float? = null,
    @SerialName("coordinate") val coordinate: BulbCoordinate? = null,
    @SerialName("capability_type") val capabilityType: CapabilityType = CapabilityType.COLOR_GAMUT,
    @SerialName("min_dim_level") val minDimLevel: Float = 0.01f,
)

@Serializable
data class AnchorProfile(
    @SerialName("anchor_profile") val id: AnchorId,
    val targets: List<LightTarget>,
    @SerialName("forward_heading") val forwardHeading: Vec3? = null,
)

@Serializable
data class LightState(
    val isOn: Boolean,
    val brightness: Float,
    val cieX: Float? = null,
    val cieY: Float? = null,
    val mirek: Int? = null,
) {
    fun clamped(): LightState = copy(
        brightness = brightness.coerceIn(0f, 1f),
        cieX = cieX?.coerceIn(0f, 1f),
        cieY = cieY?.coerceIn(0f, 1f),
        mirek = mirek?.coerceIn(153, 500),
    )
}

@Serializable
enum class AnimationMode {
    LEFT_TO_RIGHT,
    RIGHT_TO_LEFT,
    DOWN_TO_UP,
    UP_TO_DOWN,
    CIRCULAR_CW,
    CIRCULAR_CCW,
}

/**
 * Configurable watch local forearm axis depending on left/right wrist and crown orientation.
 */
@Serializable
enum class ForearmAxis(
    val label: String,
    val localVector: Vec3,
) {
    PLUS_X("+X", Vec3(1f, 0f, 0f)),
    MINUS_X("-X", Vec3(-1f, 0f, 0f)),
}

/**
 * Per-bulb target output in a scene, aligned with `{ title, palette_hex, assignments }`.
 */
@Serializable
data class LightAssignment(
    @SerialName("hue_light_id") val hueLightId: String,
    @SerialName("area_tag") val areaTag: String? = null,
    val hex: String,
    val brightness: Float,
    @SerialName("on") val isOn: Boolean = true,
)

/**
 * Structured lighting scene aligned with Phase 2 Gemini/Postgres `{ title, palette_hex, assignments }`.
 */
@Serializable
data class MoodScene(
    val title: String,
    @SerialName("palette_hex") val paletteHex: List<String>,
    val assignments: List<LightAssignment>,
    @SerialName("anchor_profile") val anchorProfile: AnchorId? = null,
    val transcript: String? = null,
)

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    SIMULATED,
    ERROR,
}
