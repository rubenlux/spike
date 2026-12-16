package spike.hybrid.transport.application

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.contracts.TransportBindHello
import spike.hybrid.transport.contracts.TransportBindProof
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

/**
 * Binary wire codec for cryptographic transport binding messages (SPEC-006 §§39–41).
 */
object TransportBindingCodec {

    const val FRAME_TYPE_HELLO: Byte = 0x01
    const val FRAME_TYPE_PROOF: Byte = 0x02
    const val FRAME_TYPE_CONFIRM: Byte = 0x03

    fun encodeHello(hello: TransportBindHello): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(FRAME_TYPE_HELLO.toInt())
        dos.writeByte(hello.bindingProtocolVersion)
        writeString(dos, hello.logicalLinkId.value)
        writeString(dos, hello.upgradeAttemptId.value)
        writeString(dos, hello.physicalLinkId.value)
        writeString(dos, hello.transportType.name)
        dos.writeLong(hello.transportEpoch.value)
        writeString(dos, hello.senderNodeId.value)
        writeString(dos, hello.receiverNodeId.value)
        require(hello.bindingNonce.size == 32) { "Binding nonce must be 32 bytes" }
        dos.write(hello.bindingNonce)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeHello(bytes: ByteArray): TransportBindHello {
        require(bytes.size >= 1 + 1 + 2 + 1 + 2 + 1 + 2 + 1 + 2 + 1 + 8 + 2 + 1 + 2 + 1 + 32) {
            "Binding hello frame too short (${bytes.size} bytes)"
        }
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val frameType = dis.readByte()
        if (frameType != FRAME_TYPE_HELLO) {
            throw HybridTransportError.BindingError.BindingProtocolMismatch("Expected FRAME_TYPE_HELLO ($FRAME_TYPE_HELLO), got $frameType")
        }
        val version = dis.readByte().toInt()
        if (version != 1) {
            throw HybridTransportError.CapabilityError.UnsupportedTransportVersion("Unsupported binding protocol version $version")
        }
        val linkId = readString(dis)
        val attemptId = readString(dis)
        val phyId = readString(dis)
        val transportTypeName = readString(dis)
        val transportType = try {
            TransportType.valueOf(transportTypeName)
        } catch (e: Exception) {
            throw HybridTransportError.BindingError.BindingTransportMismatch("Unknown transport type $transportTypeName")
        }
        val epoch = dis.readLong()
        val senderNode = readString(dis)
        val receiverNode = readString(dis)
        val nonce = ByteArray(32)
        dis.readFully(nonce)

        if (dis.available() > 0) {
            throw IllegalArgumentException("Extraneous bytes in hello frame")
        }

        return TransportBindHello(
            bindingProtocolVersion = version,
            logicalLinkId = LogicalLinkId(linkId),
            upgradeAttemptId = UpgradeAttemptId(attemptId),
            physicalLinkId = PhysicalLinkId(phyId),
            transportType = transportType,
            transportEpoch = TransportEpoch(epoch),
            senderNodeId = NodeId(senderNode),
            receiverNodeId = NodeId(receiverNode),
            bindingNonce = nonce
        )
    }

    fun encodeProof(proof: TransportBindProof): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(FRAME_TYPE_PROOF.toInt())
        writeString(dos, proof.logicalLinkId.value)
        writeString(dos, proof.upgradeAttemptId.value)
        writeString(dos, proof.physicalLinkId.value)
        dos.writeLong(proof.transportEpoch.value)
        writeString(dos, proof.senderNodeId.value)
        require(proof.bindingNonce.size == 32) { "Binding nonce must be 32 bytes" }
        dos.write(proof.bindingNonce)
        require(proof.bindingToken.size == 32) { "Binding token must be 32 bytes" }
        dos.write(proof.bindingToken)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeProof(bytes: ByteArray): TransportBindProof {
        require(bytes.size >= 1 + 2 + 1 + 2 + 1 + 2 + 1 + 8 + 2 + 1 + 32 + 32) {
            "Binding proof frame too short (${bytes.size} bytes)"
        }
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val frameType = dis.readByte()
        if (frameType != FRAME_TYPE_PROOF) {
            throw HybridTransportError.BindingError.BindingProtocolMismatch("Expected FRAME_TYPE_PROOF ($FRAME_TYPE_PROOF), got $frameType")
        }
        val linkId = readString(dis)
        val attemptId = readString(dis)
        val phyId = readString(dis)
        val epoch = dis.readLong()
        val senderNode = readString(dis)
        val nonce = ByteArray(32)
        dis.readFully(nonce)
        val token = ByteArray(32)
        dis.readFully(token)

        if (dis.available() > 0) {
            throw IllegalArgumentException("Extraneous bytes in proof frame")
        }

        return TransportBindProof(
            logicalLinkId = LogicalLinkId(linkId),
            upgradeAttemptId = UpgradeAttemptId(attemptId),
            physicalLinkId = PhysicalLinkId(phyId),
            transportEpoch = TransportEpoch(epoch),
            senderNodeId = NodeId(senderNode),
            bindingNonce = nonce,
            bindingToken = token
        )
    }

    fun encodeConfirm(confirm: TransportBindConfirm): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(FRAME_TYPE_CONFIRM.toInt())
        writeString(dos, confirm.logicalLinkId.value)
        writeString(dos, confirm.upgradeAttemptId.value)
        writeString(dos, confirm.physicalLinkId.value)
        dos.writeLong(confirm.transportEpoch.value)
        writeString(dos, confirm.senderNodeId.value)
        dos.writeBoolean(confirm.confirmed)
        val reason = confirm.failureReason ?: ""
        writeString(dos, reason)
        dos.flush()
        return baos.toByteArray()
    }

    fun decodeConfirm(bytes: ByteArray): TransportBindConfirm {
        require(bytes.size >= 1 + 2 + 1 + 2 + 1 + 2 + 1 + 8 + 2 + 1 + 1 + 2) {
            "Binding confirm frame too short (${bytes.size} bytes)"
        }
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val frameType = dis.readByte()
        if (frameType != FRAME_TYPE_CONFIRM) {
            throw HybridTransportError.BindingError.BindingProtocolMismatch("Expected FRAME_TYPE_CONFIRM ($FRAME_TYPE_CONFIRM), got $frameType")
        }
        val linkId = readString(dis)
        val attemptId = readString(dis)
        val phyId = readString(dis)
        val epoch = dis.readLong()
        val senderNode = readString(dis)
        val confirmed = dis.readBoolean()
        val reason = readString(dis).ifBlank { null }

        if (dis.available() > 0) {
            throw IllegalArgumentException("Extraneous bytes in confirm frame")
        }

        return TransportBindConfirm(
            logicalLinkId = LogicalLinkId(linkId),
            upgradeAttemptId = UpgradeAttemptId(attemptId),
            physicalLinkId = PhysicalLinkId(phyId),
            transportEpoch = TransportEpoch(epoch),
            senderNodeId = NodeId(senderNode),
            confirmed = confirmed,
            failureReason = reason
        )
    }

    private fun writeString(dos: DataOutputStream, s: String) {
        val bytes = s.encodeToByteArray()
        require(bytes.size in 0..1024) { "String too long (${bytes.size} bytes)" }
        dos.writeShort(bytes.size)
        dos.write(bytes)
    }

    private fun readString(dis: DataInputStream): String {
        val len = dis.readShort().toInt() and 0xFFFF
        require(len in 0..1024) { "String length out of bounds: $len" }
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return bytes.decodeToString()
    }
}
