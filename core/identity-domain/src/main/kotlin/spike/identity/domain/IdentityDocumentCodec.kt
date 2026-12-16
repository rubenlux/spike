package spike.identity.domain

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Strict binary wire codec for [IdentityDocument] exchange over BLE control channels (SPEC-003 §12 and SPEC-004 §14).
 *
 * Implements deterministic canonical unsigned payload extraction for domain-separated self-signing (SPEC-003 §15)
 * and strict framing with maximum size bounding (4096 bytes per BleControlLimits).
 */
object IdentityDocumentCodec {

    const val MAGIC: Int = 0x53504944 // "SPID" (Spiker Identity Document)
    const val MAX_FRAME_SIZE: Int = 4096
    const val SUPPORTED_VERSION: Int = 1

    /**
     * Serializes a complete, signed [IdentityDocument] to a framed byte array.
     */
    fun encode(document: IdentityDocument): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)

        dos.writeInt(MAGIC)
        dos.writeShort(document.identityVersion.value)
        dos.writeUTF(document.nodeId.value)
        dos.writeUTF(document.keyId.value)
        dos.writeUTF(document.keyAlgorithm.name)
        dos.writeUTF(document.signatureAlgorithm.name)

        require(document.publicKey.bytes.size == 32) {
            "Ed25519 public key must be exactly 32 bytes (got ${document.publicKey.bytes.size})"
        }
        dos.writeShort(document.publicKey.bytes.size)
        dos.write(document.publicKey.bytes)

        dos.writeLong(document.createdAtEpochMillis)

        // Deterministic lexicographically sorted capabilities
        val sortedKeys = document.capabilities.keys.sorted()
        dos.writeShort(sortedKeys.size)
        for (k in sortedKeys) {
            dos.writeUTF(k)
            dos.writeUTF(document.capabilities[k] ?: "")
        }

        val sig = document.documentSignature
        if (sig != null) {
            dos.writeBoolean(true)
            dos.writeUTF(sig.algorithm.name)
            dos.writeShort(sig.bytes.size)
            dos.write(sig.bytes)
        } else {
            dos.writeBoolean(false)
        }

        dos.flush()
        val bytes = baos.toByteArray()
        if (bytes.size > MAX_FRAME_SIZE) {
            throw IllegalArgumentException("Encoded IdentityDocument exceeds MAX_FRAME_SIZE ($MAX_FRAME_SIZE bytes)")
        }
        return bytes
    }

    /**
     * Deserializes and validates a framed byte array into an [IdentityDocument].
     */
    fun decode(bytes: ByteArray): IdentityDocument {
        if (bytes.size > MAX_FRAME_SIZE) {
            throw IllegalArgumentException("Frame size ${bytes.size} exceeds maximum limit of $MAX_FRAME_SIZE bytes")
        }
        if (bytes.size < 4 + 2 + 2) {
            throw IllegalArgumentException("Frame too short for IdentityDocument header (${bytes.size} bytes)")
        }

        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val magic = dis.readInt()
        if (magic != MAGIC) {
            throw IllegalArgumentException("Invalid IdentityDocument magic: 0x${magic.toUInt().toString(16)}")
        }

        val version = dis.readUnsignedShort()
        if (version != SUPPORTED_VERSION) {
            throw IllegalArgumentException("Unsupported IdentityDocument version $version (expected $SUPPORTED_VERSION)")
        }

        val nodeIdStr = dis.readUTF()
        val keyIdStr = dis.readUTF()
        val keyAlgoStr = dis.readUTF()
        val sigAlgoStr = dis.readUTF()

        val keyAlgo = try {
            KeyAlgorithm.valueOf(keyAlgoStr)
        } catch (_: Exception) {
            throw IllegalArgumentException("Unsupported key algorithm: $keyAlgoStr")
        }

        val sigAlgo = try {
            SignatureAlgorithm.valueOf(sigAlgoStr)
        } catch (_: Exception) {
            throw IllegalArgumentException("Unsupported signature algorithm: $sigAlgoStr")
        }

        val pubKeyLen = dis.readUnsignedShort()
        if (pubKeyLen != 32) {
            throw IllegalArgumentException("Invalid Ed25519 public key length $pubKeyLen (expected 32)")
        }
        val pubKeyBytes = ByteArray(pubKeyLen)
        dis.readFully(pubKeyBytes)

        val createdAt = dis.readLong()
        if (createdAt <= 0) {
            throw IllegalArgumentException("Invalid createdAtEpochMillis: $createdAt")
        }

        val capsCount = dis.readUnsignedShort()
        val caps = mutableMapOf<String, String>()
        for (i in 0 until capsCount) {
            val k = dis.readUTF()
            val v = dis.readUTF()
            caps[k] = v
        }

        val hasSig = dis.readBoolean()
        val signature = if (hasSig) {
            val docSigAlgoStr = dis.readUTF()
            val docSigAlgo = try {
                SignatureAlgorithm.valueOf(docSigAlgoStr)
            } catch (_: Exception) {
                throw IllegalArgumentException("Unsupported signature algorithm: $docSigAlgoStr")
            }
            val sigLen = dis.readUnsignedShort()
            if (sigLen != 64) {
                throw IllegalArgumentException("Invalid Ed25519 signature length $sigLen (expected 64)")
            }
            val sigBytes = ByteArray(sigLen)
            dis.readFully(sigBytes)
            SignatureBytes(docSigAlgo, sigBytes)
        } else {
            null
        }

        val doc = IdentityDocument(
            identityVersion = IdentityVersion(version),
            nodeId = NodeId(nodeIdStr),
            keyId = KeyId(keyIdStr),
            keyAlgorithm = keyAlgo,
            signatureAlgorithm = sigAlgo,
            publicKey = PublicKeyBytes(keyAlgo, pubKeyBytes),
            createdAtEpochMillis = createdAt,
            capabilities = caps,
            documentSignature = signature
        )

        // Strict self-certification binding check (SPEC-003 §11)
        NodeIdDerivation.validateBinding(doc.nodeId, doc.keyId, doc.publicKey)

        return doc
    }

    /**
     * Computes the canonical deterministic byte sequence representing the unsigned fields
     * of an [IdentityDocument] for domain-separated self-signing (SPEC-003 §12 and §15).
     */
    fun computeUnsignedPayload(document: IdentityDocument): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)

        dos.writeShort(document.identityVersion.value)
        dos.writeUTF(document.nodeId.value)
        dos.writeUTF(document.keyId.value)
        dos.writeUTF(document.keyAlgorithm.name)
        dos.writeUTF(document.signatureAlgorithm.name)

        dos.writeShort(document.publicKey.bytes.size)
        dos.write(document.publicKey.bytes)

        dos.writeLong(document.createdAtEpochMillis)

        val sortedKeys = document.capabilities.keys.sorted()
        dos.writeShort(sortedKeys.size)
        for (k in sortedKeys) {
            dos.writeUTF(k)
            dos.writeUTF(document.capabilities[k] ?: "")
        }

        dos.flush()
        return baos.toByteArray()
    }
}
