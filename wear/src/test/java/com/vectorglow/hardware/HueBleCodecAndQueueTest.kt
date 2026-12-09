package com.vectorglow.hardware

import com.vectorglow.data.model.LightState
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HueBleCodecAndQueueTest {

    @Test
    fun `LCA004 GATT UUIDs match verified SPEC values`() {
        assertEquals("932c32bd-0000-47a2-835a-a8d455b859dd", HueBleCodec.SERVICE_UUID.toString())
        assertEquals("932c32bd-0002-47a2-835a-a8d455b859dd", HueBleCodec.CHAR_POWER_UUID.toString())
        assertEquals("932c32bd-0003-47a2-835a-a8d455b859dd", HueBleCodec.CHAR_BRIGHTNESS_UUID.toString())
        assertEquals("932c32bd-0004-47a2-835a-a8d455b859dd", HueBleCodec.CHAR_COLOR_TEMP_UUID.toString())
        assertEquals("932c32bd-0005-47a2-835a-a8d455b859dd", HueBleCodec.CHAR_COLOR_XY_UUID.toString())
        assertEquals("932c32bd-0007-47a2-835a-a8d455b859dd", HueBleCodec.CHAR_COMBINED_TLV_UUID.toString())
    }

    @Test
    fun `power brightness colorTemp and colorXy encode expected little endian bytes`() {
        assertArrayEquals(byteArrayOf(0x00), HueBleCodec.encodePower(false))
        assertArrayEquals(byteArrayOf(0x01), HueBleCodec.encodePower(true))

        assertArrayEquals(byteArrayOf(0x01), HueBleCodec.encodeBrightness(0.0f))
        assertArrayEquals(byteArrayOf(0xFE.toByte()), HueBleCodec.encodeBrightness(1.0f))
        assertArrayEquals(byteArrayOf(0x01), HueBleCodec.encodeBrightness(-0.5f))
        assertArrayEquals(byteArrayOf(0xFE.toByte()), HueBleCodec.encodeBrightness(2.0f))

        // 153 = 0x0099 -> LE [0x99, 0x00]; 500 = 0x01F4 -> LE [0xF4, 0x01]
        assertArrayEquals(byteArrayOf(0x99.toByte(), 0x00), HueBleCodec.encodeColorTemp(153))
        assertArrayEquals(byteArrayOf(0xF4.toByte(), 0x01), HueBleCodec.encodeColorTemp(500))
        // Clamping out of bounds
        assertArrayEquals(byteArrayOf(0x99.toByte(), 0x00), HueBleCodec.encodeColorTemp(50))
        assertArrayEquals(byteArrayOf(0xF4.toByte(), 0x01), HueBleCodec.encodeColorTemp(999))

        // CIE xy (1.0, 0.0) -> [0xFF, 0xFF, 0x00, 0x00]
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00),
            HueBleCodec.encodeColorXy(1.0f, 0.0f),
        )
        // CIE xy (0.5, 0.25) -> 0.5*65535=32768 (0x8000), 0.25*65535=16384 (0x4000)
        val xyMid = HueBleCodec.encodeColorXy(0.5f, 0.25f)
        assertEquals(32768, HueBleCodec.decodeUint16Le(xyMid, 0))
        assertEquals(16384, HueBleCodec.decodeUint16Le(xyMid, 2))
    }

    @Test
    fun `combined TLV encodes OFF packet and ON with brightness colorXy mirek and transition`() {
        val offPacket = HueBleCodec.encodeCombinedTlv(LightState(isOn = false, brightness = 0.7f))
        assertArrayEquals(byteArrayOf(0x01, 0x01, 0x00), offPacket)

        val xyState = LightState(isOn = true, brightness = 1.0f, cieX = 1.0f, cieY = 0.0f)
        val xyPacket = HueBleCodec.encodeCombinedTlv(xyState, transitionMs = 300)
        assertArrayEquals(
            byteArrayOf(
                0x01, 0x01, 0x01, // Power ON
                0x02, 0x01, 0xFE.toByte(), // Brightness max (254)
                0x04, 0x04, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, // CIE XY
                0x05, 0x02, 0x03, 0x00, // Transition = 3 deciseconds (300 ms)
            ),
            xyPacket,
        )

        val tempState = LightState(isOn = true, brightness = 0.0f, mirek = 500)
        val tempPacket = HueBleCodec.encodeCombinedTlv(tempState)
        assertArrayEquals(
            byteArrayOf(
                0x01, 0x01, 0x01, // Power ON
                0x02, 0x01, 0x01, // Brightness min (1)
                0x03, 0x02, 0xF4.toByte(), 0x01, // Mirek 500 LE
            ),
            tempPacket,
        )
    }

    @Test
    fun `per-MAC queue strictly serializes same-MAC writes while allowing cross-MAC parallelism`() = runTest {
        val inFlightByMac = ConcurrentHashMap<String, AtomicInteger>()
        val maxConcurrentByMac = ConcurrentHashMap<String, Int>()
        val activeTotal = AtomicInteger(0)
        var maxTotalConcurrent = 0
        val orderByMac = ConcurrentHashMap<String, MutableList<Byte>>()

        val fakeSender = object : GattPacketSender {
            override suspend fun writeCharacteristic(
                macAddress: String,
                characteristicUuid: UUID,
                payload: ByteArray,
            ): Boolean {
                val perMac = inFlightByMac.computeIfAbsent(macAddress) { AtomicInteger(0) }
                val cMac = perMac.incrementAndGet()
                maxConcurrentByMac.merge(macAddress, cMac, ::maxOf)

                val cTot = activeTotal.incrementAndGet()
                maxTotalConcurrent = maxOf(maxTotalConcurrent, cTot)

                orderByMac.computeIfAbsent(macAddress) { mutableListOf() }.add(payload[0])
                delay(25L)

                activeTotal.decrementAndGet()
                perMac.decrementAndGet()
                return true
            }
        }

        val queue = PerMacGattWriteQueue(sender = fakeSender, minIntervalMs = 0L, scope = this)

        val macA = "F6:4A:14:8A:C5:56"
        val macB = "D4:1B:81:4C:92:10"

        val jobs = (0 until 5).flatMap { idx ->
            listOf(
                async { queue.enqueueImmediate(macA, HueBleCodec.CHAR_POWER_UUID, byteArrayOf(idx.toByte())) },
                async { queue.enqueueImmediate(macB, HueBleCodec.CHAR_POWER_UUID, byteArrayOf(idx.toByte())) },
            )
        }
        jobs.forEach { assertTrue(it.await()) }

        assertEquals(1, maxConcurrentByMac[macA])
        assertEquals(1, maxConcurrentByMac[macB])
        assertEquals(2, maxTotalConcurrent)
        assertEquals(listOf<Byte>(0, 1, 2, 3, 4), orderByMac[macA])
        assertEquals(listOf<Byte>(0, 1, 2, 3, 4), orderByMac[macB])
    }

    @Test
    fun `coalesced write queue collapses rapid bursts to the latest state respecting cooldown`() = runTest {
        val sentPayloads = mutableListOf<Byte>()
        var fakeNow = 1_000L

        val fakeSender = object : GattPacketSender {
            override suspend fun writeCharacteristic(
                macAddress: String,
                characteristicUuid: UUID,
                payload: ByteArray,
            ): Boolean {
                sentPayloads += payload[0]
                fakeNow += 10L
                return true
            }
        }

        val queue = PerMacGattWriteQueue(
            sender = fakeSender,
            minIntervalMs = 120L,
            nowMs = { fakeNow },
            scope = this,
        )

        val mac = "F6:4A:14:8A:C5:56"
        // Burst of 20 updates inside 1ms
        for (i in 1..20) {
            queue.enqueueCoalesced(mac, HueBleCodec.CHAR_BRIGHTNESS_UUID, byteArrayOf(i.toByte()))
        }

        // Advance time past cooldown so both first and coalesced final packet flush
        delay(200L)
        fakeNow += 150L
        delay(200L)

        // Burst must have coalesced down significantly (< 20) and end on latest value 20!
        assertTrue("Expected coalesced count <= 3, got ${sentPayloads.size}", sentPayloads.size <= 3)
        assertEquals(20.toByte(), sentPayloads.last())
    }

    @Test
    fun `immediate blackout power write supersedes stale pending coalesced dim state`() = runTest {
        val sentCommands = mutableListOf<Pair<UUID, Byte>>()
        var fakeNow = 1_000L

        val fakeSender = object : GattPacketSender {
            override suspend fun writeCharacteristic(
                macAddress: String,
                characteristicUuid: UUID,
                payload: ByteArray,
            ): Boolean {
                sentCommands += characteristicUuid to payload[0]
                delay(15L)
                fakeNow += 15L
                return true
            }
        }

        val queue = PerMacGattWriteQueue(
            sender = fakeSender,
            minIntervalMs = 120L,
            nowMs = { fakeNow },
            scope = this,
        )
        val mac = "F4:EB:70:B8:6D:02"

        // Send initial coalesced write (starts cooldown), then queue another coalesced write
        queue.enqueueCoalesced(mac, HueBleCodec.CHAR_COMBINED_TLV_UUID, byteArrayOf(0x01))
        delay(20L)
        queue.enqueueCoalesced(mac, HueBleCodec.CHAR_COMBINED_TLV_UUID, byteArrayOf(0x02))
        // Immediately fire blackout power OFF (0x00) before cooldown expires
        assertTrue(queue.enqueueImmediate(mac, HueBleCodec.CHAR_POWER_UUID, byteArrayOf(0x00)))
        delay(160L)

        // Last command must be the immediate power OFF (stale 0x02 coalesced packet was superseded)
        assertEquals(HueBleCodec.CHAR_POWER_UUID to 0x00.toByte(), sentCommands.last())
    }
}
