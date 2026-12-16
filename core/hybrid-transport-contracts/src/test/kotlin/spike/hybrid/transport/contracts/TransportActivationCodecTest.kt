package spike.hybrid.transport.contracts

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

class TransportActivationCodecTest {

    private val logicalLinkId = LogicalLinkId("ll-test-activation-01")
    private val upgradeAttemptId = UpgradeAttemptId("up-test-activation-01")
    private val physicalLinkId = PhysicalLinkId("phy-test-activation-01")
    private val transportEpoch = TransportEpoch(3L)
    private val senderNodeId = NodeId("node:v1:sha256:" + "a".repeat(64))
    private val nonce = ByteArray(32) { (it + 5).toByte() }

    @Test
    fun `encode and decode TransportActivateFrame losslessly`() {
        val original = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce
        )

        val encoded = TransportActivationCodec.encodeActivate(original)
        assertTrue(encoded.isNotEmpty())
        assertEquals(TransportActivationCodec.FRAME_TYPE_ACTIVATE, encoded[0])

        val decoded = TransportActivationCodec.decodeActivate(encoded)
        assertEquals(original.protocolVersion, decoded.protocolVersion)
        assertEquals(original.logicalLinkId, decoded.logicalLinkId)
        assertEquals(original.upgradeAttemptId, decoded.upgradeAttemptId)
        assertEquals(original.physicalLinkId, decoded.physicalLinkId)
        assertEquals(original.transportEpoch, decoded.transportEpoch)
        assertEquals(original.senderNodeId, decoded.senderNodeId)
        assertArrayEquals(original.activationNonce, decoded.activationNonce)
        assertEquals(original, decoded)
    }

    @Test
    fun `encode and decode TransportActivateAckFrame losslessly when acknowledged is true`() {
        val original = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce,
            acknowledged = true,
            failureReason = null
        )

        val encoded = TransportActivationCodec.encodeActivateAck(original)
        assertTrue(encoded.isNotEmpty())
        assertEquals(TransportActivationCodec.FRAME_TYPE_ACTIVATE_ACK, encoded[0])

        val decoded = TransportActivationCodec.decodeActivateAck(encoded)
        assertEquals(original, decoded)
        assertTrue(decoded.acknowledged)
        assertNull(decoded.failureReason)
    }

    @Test
    fun `encode and decode TransportActivateAckFrame losslessly when acknowledged is false with reason`() {
        val original = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce,
            acknowledged = false,
            failureReason = "Physical link binding expired"
        )

        val encoded = TransportActivationCodec.encodeActivateAck(original)
        val decoded = TransportActivationCodec.decodeActivateAck(encoded)
        assertEquals(original, decoded)
        assertFalse(decoded.acknowledged)
        assertEquals("Physical link binding expired", decoded.failureReason)
    }

    @Test
    fun `decodeActivate rejects wrong frame type`() {
        val original = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce
        )
        val encoded = TransportActivationCodec.encodeActivate(original)
        encoded[0] = 0x99.toByte()

        assertThrows<HybridTransportError.ActivationError.ActivationProtocolMismatch> {
            TransportActivationCodec.decodeActivate(encoded)
        }
    }

    @Test
    fun `decodeActivate rejects unsupported protocol version`() {
        val original = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce
        )
        val encoded = TransportActivationCodec.encodeActivate(original)
        encoded[1] = 2 // version 2

        assertThrows<HybridTransportError.CapabilityError.UnsupportedTransportVersion> {
            TransportActivationCodec.decodeActivate(encoded)
        }
    }

    @Test
    fun `decodeActivate rejects truncated bytes`() {
        val original = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce
        )
        val encoded = TransportActivationCodec.encodeActivate(original)
        val truncated = encoded.copyOf(encoded.size - 10)

        assertThrows<IllegalArgumentException> {
            TransportActivationCodec.decodeActivate(truncated)
        }
    }

    @Test
    fun `decodeActivate rejects extraneous bytes`() {
        val original = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = senderNodeId,
            activationNonce = nonce
        )
        val encoded = TransportActivationCodec.encodeActivate(original)
        val appended = encoded + byteArrayOf(0x01, 0x02)

        assertThrows<IllegalArgumentException> {
            TransportActivationCodec.decodeActivate(appended)
        }
    }
}
