package spike.hybrid.transport.contracts

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

/**
 * Binary wire codec for cryptographic transport activation control messages (SPEC-006 §44).
 *
 * Messages are framed with deterministic binary encoding before authenticated AEAD encryption
 * over the SPEC-005 secure session BLE control plane.
 */
object TransportActivationCodec {

    const val FRAME_TYPE_ACTIVATE: Byte = 0x20
    const val FRAME_TYPE_ACTIVATE_ACK: Byte = 0x21

    fun encodeActivate(frame: TransportActivateFrame): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(FRAME_TYPE_ACTIVATE.toInt())
        dos.writeByte(frame.protocolVersion)
        writeString(dos, frame.logicalLinkId.value)
        writeString(dos, frame.upgradeAttemptId.value)
        writeString(dos, frame.physicalLinkId.value)
        dos.writeLong(frame.transportEpoch.value)
        writeString(dos, frame.senderNodeId.value)
        require(frame.activationNonce.size == 32) { "Activation nonce must be 32 bytes" }
        dos.write(frame.activationNonce)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeActivate(bytes: ByteArray): TransportActivateFrame {
        require(bytes.size >= 1 + 1 + 2 + 1 + 2 + 1 + 2 + 1 + 8 + 2 + 1 + 32) {
            "Activation frame too short (${bytes.size} bytes)"
        }
        try {
            val dis = DataInputStream(ByteArrayInputStream(bytes))
            val frameType = dis.readByte()
            if (frameType != FRAME_TYPE_ACTIVATE) {
                throw HybridTransportError.ActivationError.ActivationProtocolMismatch(
                    "Expected FRAME_TYPE_ACTIVATE ($FRAME_TYPE_ACTIVATE), got $frameType"
                )
            }
            val version = dis.readByte().toInt()
            if (version != 1) {
                throw HybridTransportError.CapabilityError.UnsupportedTransportVersion(
                    "Unsupported activation protocol version $version"
                )
            }
            val linkId = readString(dis)
            val attemptId = readString(dis)
            val phyId = readString(dis)
            val epoch = dis.readLong()
            val senderNode = readString(dis)
            val nonce = ByteArray(32)
            dis.readFully(nonce)

            if (dis.available() > 0) {
                throw IllegalArgumentException("Extraneous bytes in activate frame")
            }

            return TransportActivateFrame(
                protocolVersion = version,
                logicalLinkId = LogicalLinkId(linkId),
                upgradeAttemptId = UpgradeAttemptId(attemptId),
                physicalLinkId = PhysicalLinkId(phyId),
                transportEpoch = TransportEpoch(epoch),
                senderNodeId = NodeId(senderNode),
                activationNonce = nonce
            )
        } catch (e: java.io.EOFException) {
            throw IllegalArgumentException("Truncated activation frame", e)
        }
    }

    fun encodeActivateAck(ack: TransportActivateAckFrame): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(FRAME_TYPE_ACTIVATE_ACK.toInt())
        dos.writeByte(ack.protocolVersion)
        writeString(dos, ack.logicalLinkId.value)
        writeString(dos, ack.upgradeAttemptId.value)
        writeString(dos, ack.physicalLinkId.value)
        dos.writeLong(ack.transportEpoch.value)
        writeString(dos, ack.senderNodeId.value)
        require(ack.activationNonce.size == 32) { "Activation nonce must be 32 bytes" }
        dos.write(ack.activationNonce)
        dos.writeBoolean(ack.acknowledged)
        writeNullableString(dos, ack.failureReason)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeActivateAck(bytes: ByteArray): TransportActivateAckFrame {
        require(bytes.size >= 1 + 1 + 2 + 1 + 2 + 1 + 2 + 1 + 8 + 2 + 1 + 32 + 1 + 1) {
            "Activation ACK frame too short (${bytes.size} bytes)"
        }
        try {
            val dis = DataInputStream(ByteArrayInputStream(bytes))
            val frameType = dis.readByte()
            if (frameType != FRAME_TYPE_ACTIVATE_ACK) {
                throw HybridTransportError.ActivationError.ActivationProtocolMismatch(
                    "Expected FRAME_TYPE_ACTIVATE_ACK ($FRAME_TYPE_ACTIVATE_ACK), got $frameType"
                )
            }
            val version = dis.readByte().toInt()
            if (version != 1) {
                throw HybridTransportError.CapabilityError.UnsupportedTransportVersion(
                    "Unsupported activation ack protocol version $version"
                )
            }
            val linkId = readString(dis)
            val attemptId = readString(dis)
            val phyId = readString(dis)
            val epoch = dis.readLong()
            val senderNode = readString(dis)
            val nonce = ByteArray(32)
            dis.readFully(nonce)
            val acknowledged = dis.readBoolean()
            val failureReason = readNullableString(dis)

            if (dis.available() > 0) {
                throw IllegalArgumentException("Extraneous bytes in activate ack frame")
            }

            return TransportActivateAckFrame(
                protocolVersion = version,
                logicalLinkId = LogicalLinkId(linkId),
                upgradeAttemptId = UpgradeAttemptId(attemptId),
                physicalLinkId = PhysicalLinkId(phyId),
                transportEpoch = TransportEpoch(epoch),
                senderNodeId = NodeId(senderNode),
                activationNonce = nonce,
                acknowledged = acknowledged,
                failureReason = failureReason
            )
        } catch (e: java.io.EOFException) {
            throw IllegalArgumentException("Truncated activation ack frame", e)
        }
    }

    private fun writeString(dos: DataOutputStream, str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 65535) { "String too long (${bytes.size} bytes)" }
        dos.writeShort(bytes.size)
        dos.write(bytes)
    }

    private fun readString(dis: DataInputStream): String {
        val len = dis.readUnsignedShort()
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeNullableString(dos: DataOutputStream, str: String?) {
        if (str == null) {
            dos.writeBoolean(false)
        } else {
            dos.writeBoolean(true)
            writeString(dos, str)
        }
    }

    private fun readNullableString(dis: DataInputStream): String? {
        val hasStr = dis.readBoolean()
        return if (hasStr) readString(dis) else null
    }
}
