package spike.transports.ble

import java.util.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

class GattFrameCodecTest {

    @Test
    fun `single packet message fits entirely into START packet`() {
        val payload = "Small GATT control message".encodeToByteArray()
        val maxPacketSize = 100 // larger than payload + 5 bytes header

        val packets = GattFrameCodec.fragment(payload, maxPacketSize)
        assertEquals(1, packets.size)
        assertEquals(GattFrameCodec.TYPE_START, packets[0][0])

        val reassembler = GattFrameReassembler()
        val reassembled = reassembler.feed(packets[0])

        assertNotNull(reassembled)
        assertArrayEquals(payload, reassembled)
        assertFalse(reassembler.isReassembling)
    }

    @Test
    fun `large frame fragments across multiple continuation packets and reassembles perfectly`() {
        val payload = ByteArray(1000).also { Random(42).nextBytes(it) }
        val mtu = 100
        val maxPacketSize = mtu - 3 // 97 bytes

        val packets = GattFrameCodec.fragment(payload, maxPacketSize)
        assertTrue(packets.size > 1, "Expected multiple packets for 1000 bytes with 97 byte packets")

        val reassembler = GattFrameReassembler()
        for (i in 0 until packets.size - 1) {
            val intermediate = reassembler.feed(packets[i])
            assertNull(intermediate, "Intermediate packet $i should not yield complete frame")
            assertTrue(reassembler.isReassembling)
        }

        val finalFrame = reassembler.feed(packets.last())
        assertNotNull(finalFrame)
        assertArrayEquals(payload, finalFrame)
        assertFalse(reassembler.isReassembling)
    }

    @Test
    fun `maximum allowed BLE frame of 4096 bytes is fragmented and reassembled losslessly`() {
        val maxFrame = ByteArray(BlePhysicalConnection.MAX_BLE_FRAME_SIZE).also { Random(123).nextBytes(it) }
        val maxPacketSize = 182 // Typical Android ATT MTU = 185 -> maxPacketSize = 182

        val packets = GattFrameCodec.fragment(maxFrame, maxPacketSize)
        assertTrue(packets.size >= 20)

        val reassembler = GattFrameReassembler()
        for (i in 0 until packets.size - 1) {
            assertNull(reassembler.feed(packets[i]))
        }
        val result = reassembler.feed(packets.last())
        assertNotNull(result)
        assertArrayEquals(maxFrame, result)
    }

    @Test
    fun `rejects frame exceeding 4096 bytes limit`() {
        val oversized = ByteArray(BlePhysicalConnection.MAX_BLE_FRAME_SIZE + 1)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge> {
            GattFrameCodec.fragment(oversized, 182)
        }
    }

    @Test
    fun `detects out of order chunk index and aborts reassembly`() {
        val payload = ByteArray(300).also { Random(99).nextBytes(it) }
        val packets = GattFrameCodec.fragment(payload, 50)
        assertTrue(packets.size >= 3)

        val reassembler = GattFrameReassembler()
        reassembler.feed(packets[0]) // START

        // Skip packet[1] and feed packet[2] directly
        assertThrows<IllegalStateException> {
            reassembler.feed(packets[2])
        }
        assertFalse(reassembler.isReassembling, "Reassembler should reset after error")
    }

    @Test
    fun `rejects continuation packet received without a prior start packet`() {
        val payload = ByteArray(100).also { Random(1).nextBytes(it) }
        val packets = GattFrameCodec.fragment(payload, 30)

        val reassembler = GattFrameReassembler()
        // Feed CONT packet directly
        assertThrows<IllegalStateException> {
            reassembler.feed(packets[1])
        }
    }

    @Test
    fun `default MTU 23 with maxPayload 20 fragments and reassembles correctly`() {
        val payload = ByteArray(250).also { Random(77).nextBytes(it) }
        val mtu = 23
        val maxPayload = maxOf(20, mtu - 3) // 20 bytes

        val packets = GattFrameCodec.fragment(payload, maxPayload)
        // With 20 bytes max payload:
        // START has 5 bytes header + 15 bytes data
        // CONT has 3 bytes header + 17 bytes data
        // 15 + 13 * 17 = 236 < 250 -> 15 packets total
        assertTrue(packets.size > 10)
        packets.forEach { assertTrue(it.size <= 20) }

        val reassembler = GattFrameReassembler()
        for (i in 0 until packets.size - 1) {
            assertNull(reassembler.feed(packets[i]))
        }
        val result = reassembler.feed(packets.last())
        assertNotNull(result)
        assertArrayEquals(payload, result)
    }

    @Test
    fun `negotiated MTU 517 with maxPayload 514 fragments large message efficiently and reassembles`() {
        val payload = ByteArray(3500).also { Random(88).nextBytes(it) }
        val mtu = 517
        val maxPayload = maxOf(20, mtu - 3) // 514 bytes

        val packets = GattFrameCodec.fragment(payload, maxPayload)
        // START has 5 bytes header + 509 bytes data
        // CONT has 3 bytes header + 511 bytes data
        // 3500 bytes should easily fit in ~7 packets
        assertTrue(packets.size <= 8)
        packets.forEach { assertTrue(it.size <= 514) }

        val reassembler = GattFrameReassembler()
        for (i in 0 until packets.size - 1) {
            assertNull(reassembler.feed(packets[i]))
        }
        val result = reassembler.feed(packets.last())
        assertNotNull(result)
        assertArrayEquals(payload, result)
    }
}

