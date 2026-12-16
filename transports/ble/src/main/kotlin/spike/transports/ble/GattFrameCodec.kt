package spike.transports.ble

import java.nio.ByteBuffer
import spike.hybrid.transport.domain.HybridTransportError

/**
 * Message framing and packet fragmentation codec for BLE GATT characteristics (SPEC-006 §75).
 *
 * GATT characteristics have an effective transmission limit determined by the negotiated ATT MTU:
 *   maxPayloadPerPacket = (ATT_MTU - 3 bytes ATT header).
 *
 * Spiker control frames can be up to 4096 bytes (BlePhysicalConnection.MAX_BLE_FRAME_SIZE).
 * This codec breaks large control frames into MTU-safe packets and reassembles them reliably.
 *
 * Packet Framing Specification:
 * - START Packet (Type 0x01):
 *   [1 byte: TYPE = 0x01][4 bytes: TOTAL_FRAME_LENGTH (big-endian)][Payload chunk...]
 * - CONTINUATION Packet (Type 0x02):
 *   [1 byte: TYPE = 0x02][2 bytes: CHUNK_INDEX (big-endian, 1-indexed)][Payload chunk...]
 */
object GattFrameCodec {

    const val TYPE_START: Byte = 0x01
    const val TYPE_CONT: Byte = 0x02

    const val START_HEADER_SIZE = 5 // 1 byte type + 4 bytes total length
    const val CONT_HEADER_SIZE = 3  // 1 byte type + 2 bytes chunk index

    /**
     * Fragments a complete application frame into a sequence of MTU-sized GATT packets.
     */
    fun fragment(frame: ByteArray, maxPacketSize: Int): List<ByteArray> {
        require(maxPacketSize > START_HEADER_SIZE) {
            "Max packet size ($maxPacketSize) must be greater than START header size ($START_HEADER_SIZE)"
        }
        if (frame.size > BlePhysicalConnection.MAX_BLE_FRAME_SIZE) {
            throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                "BLE frame size ${frame.size} exceeds maximum limit of ${BlePhysicalConnection.MAX_BLE_FRAME_SIZE} bytes"
            )
        }

        val firstChunkCapacity = maxPacketSize - START_HEADER_SIZE
        val packets = mutableListOf<ByteArray>()

        // 1. START Packet
        val firstChunkSize = minOf(frame.size, firstChunkCapacity)
        val startBuffer = ByteBuffer.allocate(START_HEADER_SIZE + firstChunkSize)
        startBuffer.put(TYPE_START)
        startBuffer.putInt(frame.size)
        startBuffer.put(frame, 0, firstChunkSize)
        packets.add(startBuffer.array())

        // 2. CONTINUATION Packets
        var offset = firstChunkSize
        var chunkIndex = 1
        val contChunkCapacity = maxPacketSize - CONT_HEADER_SIZE

        while (offset < frame.size) {
            val remaining = frame.size - offset
            val chunkSize = minOf(remaining, contChunkCapacity)
            val contBuffer = ByteBuffer.allocate(CONT_HEADER_SIZE + chunkSize)
            contBuffer.put(TYPE_CONT)
            contBuffer.putShort(chunkIndex.toShort())
            contBuffer.put(frame, offset, chunkSize)
            packets.add(contBuffer.array())

            offset += chunkSize
            chunkIndex++
        }

        return packets
    }
}

/**
 * Stateful reassembler for incoming BLE GATT packets.
 */
class GattFrameReassembler {

    private var expectedTotalLength: Int = -1
    private var accumulated = ByteArray(0)
    private var nextExpectedChunkIndex: Short = 1

    val isReassembling: Boolean
        get() = expectedTotalLength > 0

    /**
     * Feeds an incoming GATT packet into the reassembler.
     * Returns the fully reassembled ByteArray if this packet completes the frame, or null if more chunks are needed.
     */
    fun feed(packet: ByteArray): ByteArray? {
        if (packet.isEmpty()) {
            throw IllegalArgumentException("Received empty GATT packet")
        }

        val type = packet[0]
        val buffer = ByteBuffer.wrap(packet)
        buffer.get() // skip type byte

        return when (type) {
            GattFrameCodec.TYPE_START -> {
                if (packet.size < GattFrameCodec.START_HEADER_SIZE) {
                    throw IllegalArgumentException("Truncated GATT START header: ${packet.size} bytes")
                }
                val totalLength = buffer.int
                if (totalLength < 0 || totalLength > BlePhysicalConnection.MAX_BLE_FRAME_SIZE) {
                    reset()
                    throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                        "Advertised GATT frame size $totalLength exceeds limit ${BlePhysicalConnection.MAX_BLE_FRAME_SIZE}"
                    )
                }

                val payloadChunk = ByteArray(buffer.remaining())
                buffer.get(payloadChunk)

                if (payloadChunk.size >= totalLength) {
                    // Frame completed in a single START packet
                    reset()
                    payloadChunk.copyOf(totalLength)
                } else {
                    expectedTotalLength = totalLength
                    accumulated = payloadChunk
                    nextExpectedChunkIndex = 1
                    null
                }
            }
            GattFrameCodec.TYPE_CONT -> {
                if (expectedTotalLength <= 0) {
                    throw IllegalStateException("Received GATT CONTINUATION packet without prior START packet")
                }
                if (packet.size < GattFrameCodec.CONT_HEADER_SIZE) {
                    reset()
                    throw IllegalArgumentException("Truncated GATT CONTINUATION header: ${packet.size} bytes")
                }
                val chunkIndex = buffer.short
                if (chunkIndex != nextExpectedChunkIndex) {
                    val expected = nextExpectedChunkIndex
                    reset()
                    throw IllegalStateException("GATT chunk index mismatch: expected $expected, got $chunkIndex")
                }

                val payloadChunk = ByteArray(buffer.remaining())
                buffer.get(payloadChunk)

                accumulated += payloadChunk
                nextExpectedChunkIndex++

                if (accumulated.size >= expectedTotalLength) {
                    val completeFrame = accumulated.copyOf(expectedTotalLength)
                    reset()
                    completeFrame
                } else {
                    null
                }
            }
            else -> {
                reset()
                throw IllegalArgumentException("Unknown GATT packet type: $type")
            }
        }
    }

    /**
     * Resets the reassembly buffer.
     */
    fun reset() {
        expectedTotalLength = -1
        accumulated = ByteArray(0)
        nextExpectedChunkIndex = 1
    }
}
