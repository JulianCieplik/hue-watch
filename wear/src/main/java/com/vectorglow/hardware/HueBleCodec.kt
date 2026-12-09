package com.vectorglow.hardware

import com.vectorglow.data.model.LightState
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Verified Philips Hue BLE GATT UUIDs and binary payload encoders for `LCA004` bulbs
 * (Software `1.116.5`) per SPEC.md Section 4.1.
 */
object HueBleCodec {

    val SERVICE_UUID: UUID = UUID.fromString("932c32bd-0000-47a2-835a-a8d455b859dd")
    val CHAR_POWER_UUID: UUID = UUID.fromString("932c32bd-0002-47a2-835a-a8d455b859dd")
    val CHAR_BRIGHTNESS_UUID: UUID = UUID.fromString("932c32bd-0003-47a2-835a-a8d455b859dd")
    val CHAR_COLOR_TEMP_UUID: UUID = UUID.fromString("932c32bd-0004-47a2-835a-a8d455b859dd")
    val CHAR_COLOR_XY_UUID: UUID = UUID.fromString("932c32bd-0005-47a2-835a-a8d455b859dd")
    val CHAR_COMBINED_TLV_UUID: UUID = UUID.fromString("932c32bd-0007-47a2-835a-a8d455b859dd")

    /**
     * Hue BLE manufacturer/advertising identifier UUID (`0xFE0F`) present during scanning.
     */
    val HUE_DISCOVERY_SERVICE_UUID: UUID = UUID.fromString("0000fe0f-0000-1000-8000-00805f9b34fb")

    const val MIN_MIREK = 153
    const val MAX_MIREK = 500
    const val MIN_BRIGHTNESS_BYTE = 0x01
    const val MAX_BRIGHTNESS_BYTE = 0xFE

    object TlvTag {
        const val ON_OFF: Byte = 0x01
        const val BRIGHTNESS: Byte = 0x02
        const val COLOR_TEMP: Byte = 0x03
        const val COLOR_XY: Byte = 0x04
        const val TRANSITION: Byte = 0x05
    }

    /**
     * Encodes `0002` Power: 1 byte (`0x00` = Off, `0x01` = On).
     */
    fun encodePower(on: Boolean): ByteArray = byteArrayOf(if (on) 0x01 else 0x00)

    /**
     * Encodes `0003` Brightness: 1 byte (`0x01` = Min, `0xFE` = Max).
     */
    fun encodeBrightness(brightness: Float): ByteArray {
        val clamped = brightness.coerceIn(0f, 1f)
        val raw = (MIN_BRIGHTNESS_BYTE + (clamped * (MAX_BRIGHTNESS_BYTE - MIN_BRIGHTNESS_BYTE)).roundToInt())
            .coerceIn(MIN_BRIGHTNESS_BYTE, MAX_BRIGHTNESS_BYTE)
        return byteArrayOf(raw.toByte())
    }

    /**
     * Encodes `0004` Color Temperature: 2 bytes little-endian mirek in `[153, 500]`.
     */
    fun encodeColorTemp(mirek: Int): ByteArray {
        val clamped = mirek.coerceIn(MIN_MIREK, MAX_MIREK)
        return encodeUint16Le(clamped)
    }

    /**
     * Encodes `0005` Color (CIE xy): 4 bytes (`uint16_le(x * 65535)`, `uint16_le(y * 65535)`).
     */
    fun encodeColorXy(cieX: Float, cieY: Float): ByteArray {
        val xInt = (cieX.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)
        val yInt = (cieY.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)
        val xBytes = encodeUint16Le(xInt)
        val yBytes = encodeUint16Le(yInt)
        return byteArrayOf(xBytes[0], xBytes[1], yBytes[0], yBytes[1])
    }

    /**
     * Encodes `0007` Combined State (TLV) packing power, brightness, color (CIE xy or mirek),
     * and optional transition duration (`transitionMs / 100` in deciseconds) into one atomic write.
     */
    fun encodeCombinedTlv(
        state: LightState,
        transitionMs: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream(16)
        // Tag 0x01: Power (len 1)
        out.write(TlvTag.ON_OFF.toInt())
        out.write(0x01)
        out.write(if (state.isOn) 0x01 else 0x00)

        if (state.isOn) {
            // Tag 0x02: Brightness (len 1)
            val bByte = encodeBrightness(state.brightness)[0].toInt() and 0xFF
            out.write(TlvTag.BRIGHTNESS.toInt())
            out.write(0x01)
            out.write(bByte)

            // Tag 0x04: CIE xy (len 4) takes priority over mirek when present.
            if (state.cieX != null && state.cieY != null) {
                val xyBytes = encodeColorXy(state.cieX, state.cieY)
                out.write(TlvTag.COLOR_XY.toInt())
                out.write(xyBytes.size)
                out.write(xyBytes)
            } else if (state.mirek != null) {
                val tempBytes = encodeColorTemp(state.mirek)
                out.write(TlvTag.COLOR_TEMP.toInt())
                out.write(tempBytes.size)
                out.write(tempBytes)
            }
        }

        if (transitionMs != null && transitionMs >= 0) {
            val deciseconds = (transitionMs / 100).coerceIn(0, 65535)
            val trBytes = encodeUint16Le(deciseconds)
            out.write(TlvTag.TRANSITION.toInt())
            out.write(trBytes.size)
            out.write(trBytes)
        }

        return out.toByteArray()
    }

    fun encodeUint16Le(value: Int): ByteArray {
        val clamped = value.coerceIn(0, 65535)
        return byteArrayOf(
            (clamped and 0xFF).toByte(),
            ((clamped ushr 8) and 0xFF).toByte(),
        )
    }

    fun decodeUint16Le(bytes: ByteArray, offset: Int = 0): Int {
        require(offset + 1 < bytes.size) { "Need 2 bytes at offset $offset" }
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt() and 0xFF
        return lo or (hi shl 8)
    }
}
