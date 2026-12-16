package spike.hybrid.transport.application

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.BitSet
import java.util.concurrent.atomic.AtomicLong
import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.DataPlaneRecord
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole

/**
 * Thread-safe sliding replay window (RFC 6479 / RFC 4303) for anti-replay protection.
 */
class DataPlaneReplayWindow(val windowSize: Int = 64) {
    private var maxSequence: Long = -1L
    private val bitmap = BitSet(windowSize)

    @Synchronized
    fun check(sequenceNumber: Long) {
        if (sequenceNumber <= 0L) {
            throw HybridTransportError.DataPlaneError.DataPlaneSequenceViolation(
                "Invalid sequence number: $sequenceNumber (must be positive)"
            )
        }
        if (maxSequence == -1L) {
            return
        }
        val diff = sequenceNumber - maxSequence
        if (diff <= 0) {
            val offset = (-diff).toInt()
            if (offset >= windowSize) {
                throw HybridTransportError.DataPlaneError.DataPlaneSequenceViolation(
                    "Record sequence $sequenceNumber is outside replay window (maxSequence=$maxSequence, window=$windowSize)"
                )
            }
            if (bitmap.get(offset)) {
                throw HybridTransportError.DataPlaneError.DataPlaneReplayDetected(
                    "Duplicate record sequence $sequenceNumber detected (already received)"
                )
            }
        }
    }

    @Synchronized
    fun mark(sequenceNumber: Long) {
        if (maxSequence == -1L) {
            maxSequence = sequenceNumber
            bitmap.set(0)
            return
        }
        val diff = sequenceNumber - maxSequence
        if (diff > 0) {
            val shift = diff.toInt()
            if (shift >= windowSize) {
                bitmap.clear()
            } else {
                for (i in (windowSize - 1) downTo shift) {
                    bitmap.set(i, bitmap.get(i - shift))
                }
                for (i in 0 until shift) {
                    bitmap.clear(i)
                }
            }
            maxSequence = sequenceNumber
            bitmap.set(0)
        } else {
            val offset = (-diff).toInt()
            if (offset < windowSize) {
                bitmap.set(offset)
            }
        }
    }

    @Synchronized
    fun checkAndMark(sequenceNumber: Long) {
        check(sequenceNumber)
        mark(sequenceNumber)
    }
}

/**
 * Traffic key material for high-throughput Data Plane (SPEC-006 §49, §51).
 */
data class DataPlaneKeyMaterial(
    val sendKey: ByteArray,
    val receiveKey: ByteArray,
    val sendNonceBase: ByteArray,
    val receiveNonceBase: ByteArray,
    val rekeySecret: ByteArray,
    val sendSequence: AtomicLong = AtomicLong(1L),
    val replayWindow: DataPlaneReplayWindow = DataPlaneReplayWindow(64)
) {
    fun nextSendSequence(): Long {
        val seq = sendSequence.getAndIncrement()
        if (seq <= 0L || seq == Long.MAX_VALUE) {
            sendSequence.set(Long.MAX_VALUE)
            throw HybridTransportError.DataPlaneError.DataPlaneSequenceViolation(
                "Data plane send sequence exhausted (overflow protection)"
            )
        }
        return seq
    }

    fun destroy() {
        sendKey.fill(0)
        receiveKey.fill(0)
        sendNonceBase.fill(0)
        receiveNonceBase.fill(0)
        rekeySecret.fill(0)
        sendSequence.set(Long.MAX_VALUE)
    }
}

/**
 * Service for Data Plane key derivation and AEAD record encryption/decryption (SPEC-006 §§49–51).
 */
class DataPlaneSecurityService(
    private val cryptoProvider: SessionCryptoProvider
) {

    companion object {
        const val LABEL_I2R_KEY = "OFFLINE_PROTOCOL_DATA_PLANE_I2R_KEY_V1"
        const val LABEL_R2I_KEY = "OFFLINE_PROTOCOL_DATA_PLANE_R2I_KEY_V1"
        const val LABEL_I2R_NONCE = "OFFLINE_PROTOCOL_DATA_PLANE_I2R_NONCE_V1"
        const val LABEL_R2I_NONCE = "OFFLINE_PROTOCOL_DATA_PLANE_R2I_NONCE_V1"
        const val LABEL_I2R_REKEY = "OFFLINE_PROTOCOL_DATA_PLANE_I2R_REKEY_V1"
        const val LABEL_R2I_REKEY = "OFFLINE_PROTOCOL_DATA_PLANE_R2I_REKEY_V1"
        const val KEY_LENGTH = 32
        const val NONCE_BASE_LENGTH = 12
        const val TAG_LENGTH = 16
        const val MAX_DATA_PLANE_RECORD_SIZE = 65535
    }

    /**
     * Derives separate directional keys and nonce bases from Transport Binding Secret (§49).
     */
    fun deriveDataPlaneKeys(
        transportBindingSecret: ByteArray,
        localRole: TransportRole
    ): DataPlaneKeyMaterial {
        val isInitiator = localRole == TransportRole.INITIATOR || localRole == TransportRole.GROUP_OWNER

        val sendKeyLabel = if (isInitiator) LABEL_I2R_KEY else LABEL_R2I_KEY
        val receiveKeyLabel = if (isInitiator) LABEL_R2I_KEY else LABEL_I2R_KEY
        val sendNonceLabel = if (isInitiator) LABEL_I2R_NONCE else LABEL_R2I_NONCE
        val receiveNonceLabel = if (isInitiator) LABEL_R2I_NONCE else LABEL_I2R_NONCE
        val rekeyLabel = if (isInitiator) LABEL_I2R_REKEY else LABEL_R2I_REKEY

        val sendKey = cryptoProvider.hkdfExpand(transportBindingSecret, sendKeyLabel.encodeToByteArray(), KEY_LENGTH)
        val receiveKey = cryptoProvider.hkdfExpand(transportBindingSecret, receiveKeyLabel.encodeToByteArray(), KEY_LENGTH)
        val sendNonceBase = cryptoProvider.hkdfExpand(transportBindingSecret, sendNonceLabel.encodeToByteArray(), NONCE_BASE_LENGTH)
        val receiveNonceBase = cryptoProvider.hkdfExpand(transportBindingSecret, receiveNonceLabel.encodeToByteArray(), NONCE_BASE_LENGTH)
        val rekeySecret = cryptoProvider.hkdfExpand(transportBindingSecret, rekeyLabel.encodeToByteArray(), KEY_LENGTH)

        return DataPlaneKeyMaterial(
            sendKey = sendKey,
            receiveKey = receiveKey,
            sendNonceBase = sendNonceBase,
            receiveNonceBase = receiveNonceBase,
            rekeySecret = rekeySecret
        )
    }

    /**
     * Constructs a 12-byte AEAD nonce by XORing the sequence number into the nonce base (§51).
     */
    fun constructNonce(nonceBase: ByteArray, sequenceNumber: Long): ByteArray {
        val nonce = nonceBase.copyOf()
        val seqBytes = ByteArray(8)
        for (i in 0..7) {
            seqBytes[i] = (sequenceNumber shr (56 - i * 8)).toByte()
        }
        for (i in 0..7) {
            nonce[4 + i] = (nonce[4 + i].toInt() xor seqBytes[i].toInt()).toByte()
        }
        return nonce
    }

    /**
     * Serializes Associated Authenticated Data (AAD) for the Data Plane Record (§50).
     */
    fun buildRecordAAD(
        recordVersion: Int,
        logicalLinkId: LogicalLinkId,
        physicalLinkId: PhysicalLinkId,
        transportEpoch: TransportEpoch,
        keyEpoch: Int,
        sequenceNumber: Long,
        streamType: Int,
        ciphertextLength: Int
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(recordVersion)
        val linkBytes = logicalLinkId.value.encodeToByteArray()
        dos.writeShort(linkBytes.size)
        dos.write(linkBytes)
        val phyBytes = physicalLinkId.value.encodeToByteArray()
        dos.writeShort(phyBytes.size)
        dos.write(phyBytes)
        dos.writeLong(transportEpoch.value)
        dos.writeInt(keyEpoch)
        dos.writeLong(sequenceNumber)
        dos.writeInt(streamType)
        dos.writeInt(ciphertextLength)
        dos.flush()
        return baos.toByteArray()
    }

    fun encryptPayload(
        keyMaterial: DataPlaneKeyMaterial,
        logicalLinkId: LogicalLinkId,
        physicalLinkId: PhysicalLinkId,
        transportEpoch: TransportEpoch,
        streamType: Int,
        plaintext: ByteArray
    ): DataPlaneRecord = encryptPayload(
        keyMaterial = keyMaterial,
        recordVersion = 1,
        logicalLinkId = logicalLinkId,
        physicalLinkId = physicalLinkId,
        transportEpoch = transportEpoch,
        keyEpoch = 0,
        sequenceNumber = keyMaterial.nextSendSequence(),
        streamType = streamType,
        plaintext = plaintext
    )

    /**
     * Encrypts plaintext into a DataPlaneRecord (§50).
     */
    fun encryptPayload(
        keyMaterial: DataPlaneKeyMaterial,
        recordVersion: Int = 1,
        logicalLinkId: LogicalLinkId,
        physicalLinkId: PhysicalLinkId,
        transportEpoch: TransportEpoch,
        keyEpoch: Int = 0,
        sequenceNumber: Long = keyMaterial.nextSendSequence(),
        streamType: Int = 1,
        plaintext: ByteArray
    ): DataPlaneRecord {
        if (plaintext.size > MAX_DATA_PLANE_RECORD_SIZE) {
            throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                "Plaintext size ${plaintext.size} exceeds maximum data plane record size ($MAX_DATA_PLANE_RECORD_SIZE)"
            )
        }

        val nonce = constructNonce(keyMaterial.sendNonceBase, sequenceNumber)
        val aad = buildRecordAAD(
            recordVersion = recordVersion,
            logicalLinkId = logicalLinkId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            keyEpoch = keyEpoch,
            sequenceNumber = sequenceNumber,
            streamType = streamType,
            ciphertextLength = plaintext.size
        )

        val combined = cryptoProvider.aeadEncrypt(keyMaterial.sendKey, nonce, plaintext, aad)
        val ciphertext = combined.copyOfRange(0, combined.size - TAG_LENGTH)
        val tag = combined.copyOfRange(combined.size - TAG_LENGTH, combined.size)

        return DataPlaneRecord(
            recordVersion = recordVersion,
            logicalLinkId = logicalLinkId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            keyEpoch = keyEpoch,
            sequenceNumber = sequenceNumber,
            streamType = streamType,
            ciphertextLength = ciphertext.size,
            ciphertext = ciphertext,
            authenticationTag = tag
        )
    }

    /**
     * Decrypts and authenticates a DataPlaneRecord (§50).
     */
    fun decryptPayload(
        keyMaterial: DataPlaneKeyMaterial,
        record: DataPlaneRecord,
        expectedEpoch: TransportEpoch? = null,
        expectedLogicalLinkId: LogicalLinkId? = null,
        expectedPhysicalLinkId: PhysicalLinkId? = null
    ): ByteArray {
        if (record.recordVersion != 1) {
            throw HybridTransportError.CapabilityError.UnsupportedTransportVersion(
                "Unsupported DataPlaneRecord version: ${record.recordVersion}"
            )
        }
        if (expectedEpoch != null && record.transportEpoch != expectedEpoch) {
            throw HybridTransportError.DataPlaneError.DataPlaneEpochMismatch(
                "Record transport epoch ${record.transportEpoch.value} does not match expected epoch ${expectedEpoch.value}"
            )
        }
        if (expectedLogicalLinkId != null && record.logicalLinkId != expectedLogicalLinkId) {
            throw HybridTransportError.BindingError.BindingLogicalLinkMismatch(
                "Record logicalLinkId mismatch: ${record.logicalLinkId.value} != ${expectedLogicalLinkId.value}"
            )
        }
        if (expectedPhysicalLinkId != null && record.physicalLinkId != expectedPhysicalLinkId) {
            throw HybridTransportError.BindingError.BindingPhysicalLinkMismatch(
                "Record physicalLinkId mismatch: ${record.physicalLinkId.value} != ${expectedPhysicalLinkId.value}"
            )
        }
        if (record.ciphertextLength > MAX_DATA_PLANE_RECORD_SIZE || record.ciphertext.size > MAX_DATA_PLANE_RECORD_SIZE) {
            throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                "Record ciphertext exceeds maximum record size"
            )
        }
        if (record.authenticationTag.size != TAG_LENGTH) {
            throw HybridTransportError.DataPlaneError.DataPlaneAeadFailure(
                "Invalid authentication tag size: ${record.authenticationTag.size} (expected $TAG_LENGTH)"
            )
        }

        // Anti-replay check before decrypting (does not advance window until verified)
        keyMaterial.replayWindow.check(record.sequenceNumber)

        val nonce = constructNonce(keyMaterial.receiveNonceBase, record.sequenceNumber)
        val aad = buildRecordAAD(
            recordVersion = record.recordVersion,
            logicalLinkId = record.logicalLinkId,
            physicalLinkId = record.physicalLinkId,
            transportEpoch = record.transportEpoch,
            keyEpoch = record.keyEpoch,
            sequenceNumber = record.sequenceNumber,
            streamType = record.streamType,
            ciphertextLength = record.ciphertextLength
        )

        val combinedInput = record.ciphertext + record.authenticationTag
        val plaintext = try {
            cryptoProvider.aeadDecrypt(keyMaterial.receiveKey, nonce, combinedInput, aad)
        } catch (e: Exception) {
            throw HybridTransportError.DataPlaneError.DataPlaneAeadFailure("AEAD verification failed for record seq=${record.sequenceNumber}: ${e.message}")
        }

        // Mark sequence in window now that authentication succeeded
        keyMaterial.replayWindow.mark(record.sequenceNumber)
        return plaintext
    }
}

/**
 * Binary wire codec for DataPlaneRecord frames.
 */
object DataPlaneRecordCodec {

    fun encode(record: DataPlaneRecord): ByteArray {
        val linkBytes = record.logicalLinkId.value.encodeToByteArray()
        val phyBytes = record.physicalLinkId.value.encodeToByteArray()
        require(linkBytes.size in 1..255) { "LogicalLinkId length out of bounds" }
        require(phyBytes.size in 1..255) { "PhysicalLinkId length out of bounds" }
        require(record.ciphertext.size <= DataPlaneSecurityService.MAX_DATA_PLANE_RECORD_SIZE) { "Ciphertext exceeds max record size" }
        require(record.authenticationTag.size == 16) { "Authentication tag must be 16 bytes" }

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeByte(record.recordVersion)
        dos.writeShort(linkBytes.size)
        dos.write(linkBytes)
        dos.writeShort(phyBytes.size)
        dos.write(phyBytes)
        dos.writeLong(record.transportEpoch.value)
        dos.writeInt(record.keyEpoch)
        dos.writeLong(record.sequenceNumber)
        dos.writeInt(record.streamType)
        dos.writeInt(record.ciphertextLength)
        dos.write(record.ciphertext)
        dos.write(record.authenticationTag)
        dos.flush()
        return baos.toByteArray()
    }

    fun decode(bytes: ByteArray): DataPlaneRecord {
        if (bytes.size < 1 + 2 + 1 + 2 + 1 + 8 + 4 + 8 + 4 + 4 + 0 + 16) {
            throw IllegalArgumentException("Truncated DataPlaneRecord frame: byte stream too short (${bytes.size} bytes)")
        }
        val bais = ByteArrayInputStream(bytes)
        val dis = DataInputStream(bais)
        try {
            val version = dis.readByte().toInt()
            if (version != 1) {
                throw HybridTransportError.CapabilityError.UnsupportedTransportVersion(
                    "Unsupported DataPlaneRecord version: $version"
                )
            }
            val linkLen = dis.readShort().toInt() and 0xFFFF
            if (linkLen !in 1..255) {
                throw IllegalArgumentException("Invalid logicalLinkId length: $linkLen")
            }
            val linkBytes = ByteArray(linkLen)
            dis.readFully(linkBytes)

            val phyLen = dis.readShort().toInt() and 0xFFFF
            if (phyLen !in 1..255) {
                throw IllegalArgumentException("Invalid physicalLinkId length: $phyLen")
            }
            val phyBytes = ByteArray(phyLen)
            dis.readFully(phyBytes)

            val epoch = dis.readLong()
            val keyEpoch = dis.readInt()
            val seq = dis.readLong()
            val streamType = dis.readInt()
            val cipherLen = dis.readInt()
            if (cipherLen < 0 || cipherLen > DataPlaneSecurityService.MAX_DATA_PLANE_RECORD_SIZE) {
                throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                    "Invalid ciphertext length in record: $cipherLen"
                )
            }
            val ciphertext = ByteArray(cipherLen)
            dis.readFully(ciphertext)
            val tag = ByteArray(16)
            dis.readFully(tag)

            if (dis.available() > 0) {
                throw IllegalArgumentException("Extraneous unparsed trailing bytes (${dis.available()} bytes)")
            }

            return DataPlaneRecord(
                recordVersion = version,
                logicalLinkId = LogicalLinkId(linkBytes.decodeToString()),
                physicalLinkId = PhysicalLinkId(phyBytes.decodeToString()),
                transportEpoch = TransportEpoch(epoch),
                keyEpoch = keyEpoch,
                sequenceNumber = seq,
                streamType = streamType,
                ciphertextLength = cipherLen,
                ciphertext = ciphertext,
                authenticationTag = tag
            )
        } catch (e: java.io.EOFException) {
            throw IllegalArgumentException("Truncated DataPlaneRecord frame", e)
        }
    }
}
