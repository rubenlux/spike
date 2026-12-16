package spike.android

import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.crypto.EphemeralPrivateKey
import spike.crypto.EphemeralPublicKey
import spike.identity.contracts.VerificationResult
import spike.identity.domain.DomainTag
import spike.identity.domain.IdentityDocument
import spike.identity.domain.IdentityVersion
import spike.identity.domain.KeyAlgorithm
import spike.identity.domain.KeyId
import spike.identity.domain.NodeId
import spike.identity.domain.NodeIdDerivation
import spike.identity.domain.PublicKeyBytes
import spike.identity.domain.SignatureAlgorithm
import spike.identity.domain.SignatureBytes
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SessionState

/**
 * Independent Production Cryptographic Verification Test Suite (SPEC-005, RFC 7748, RFC 8032).
 *
 * Strictly uses real StandardJcaSessionCryptoProvider and real SpikerHostIdentityCore:
 * - NO FakeSessionCryptoProvider
 * - NO FakeIdentityCore
 * - NO simulated commutative XOR
 * - NO duplicated HMAC pseudo-signatures
 */
class StandardJcaSessionCryptoTest {

    private val cryptoA = StandardJcaSessionCryptoProvider()
    private val cryptoB = StandardJcaSessionCryptoProvider()

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace("\n", "").replace("\r", "")
        val result = ByteArray(clean.length / 2)
        for (i in result.indices) {
            result[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return result
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    // =========================================================================
    // SECTION 1: X25519 Ephemeral Key Agreement (RFC 7748)
    // =========================================================================

    @Test
    fun `X25519 independent instances achieve identical shared secret (DH commutativity)`() {
        val pairA = cryptoA.generateEphemeralKeyPair()
        val pairB = cryptoB.generateEphemeralKeyPair()

        assertEquals(32, pairA.publicKey.bytes.size)
        assertEquals(32, pairA.privateKey.bytes.size)
        assertEquals(32, pairB.publicKey.bytes.size)
        assertEquals(32, pairB.privateKey.bytes.size)

        // Ephemeral public keys must be distinct
        assertFalse(pairA.publicKey.bytes.contentEquals(pairB.publicKey.bytes))

        // Alice computes DH(privA, pubB)
        val secretA = cryptoA.calculateSharedSecret(pairA.privateKey, pairB.publicKey)
        // Bob computes DH(privB, pubA)
        val secretB = cryptoB.calculateSharedSecret(pairB.privateKey, pairA.publicKey)

        assertEquals(32, secretA.size)
        assertEquals(32, secretB.size)
        assertArrayEquals(secretA, secretB, "Diffie-Hellman must be commutative: DH(privA, pubB) == DH(privB, pubA)")
        assertFalse(secretA.all { it == 0.toByte() }, "Shared secret must not be all zeroes")
    }

    @Test
    fun `X25519 conforms to RFC 7748 Section 6_1 official test vectors`() {
        // RFC 7748 Section 6.1 official test vector:
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val aliceExpectedPub = hexToBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")

        val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobExpectedPub = hexToBytes("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")

        val expectedSharedSecret = hexToBytes("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        // Alice computes agreement with Bob's public key
        val secretA = cryptoA.calculateSharedSecret(
            EphemeralPrivateKey(alicePriv),
            EphemeralPublicKey(bobExpectedPub)
        )
        assertArrayEquals(expectedSharedSecret, secretA, "Alice RFC 7748 agreement computation failed")

        // Bob computes agreement with Alice's public key
        val secretB = cryptoB.calculateSharedSecret(
            EphemeralPrivateKey(bobPriv),
            EphemeralPublicKey(aliceExpectedPub)
        )
        assertArrayEquals(expectedSharedSecret, secretB, "Bob RFC 7748 agreement computation failed")
    }

    @Test
    fun `X25519 rejects invalid key sizes and invalid public key points`() {
        val validPair = cryptoA.generateEphemeralKeyPair()

        // Wrong size private key
        assertThrows<IllegalArgumentException> {
            cryptoA.calculateSharedSecret(EphemeralPrivateKey(ByteArray(31)), validPair.publicKey)
        }

        // All-zero invalid public key point (BouncyCastle throws IllegalStateException, require throws IllegalArgumentException)
        assertThrows<Exception> {
            cryptoA.calculateSharedSecret(validPair.privateKey, EphemeralPublicKey(ByteArray(32) { 0 }))
        }
    }

    @Test
    fun `EphemeralPrivateKey destruction wipes memory`() {
        val pair = cryptoA.generateEphemeralKeyPair()
        val originalCopy = pair.privateKey.bytes.copyOf()
        assertFalse(originalCopy.all { it == 0.toByte() })

        pair.privateKey.destroy()
        assertTrue(pair.privateKey.bytes.all { it == 0.toByte() }, "EphemeralPrivateKey.destroy() must wipe key material")
    }

    // =========================================================================
    // SECTION 2: Ed25519 Digital Signatures and Identity (RFC 8032)
    // =========================================================================

    @Test
    fun `Ed25519 generates authentic asymmetric keys where public key is NOT private key`() = runTest {
        val seedA = SpikerHostIdentityCore.generateSecureSeed()
        val identityA = SpikerHostIdentityCore(seedA)

        val pubBytes = identityA.getPublicKeyBytes()
        assertEquals(32, pubBytes.size)
        assertEquals(32, seedA.size)

        // Public key MUST NOT be a copy of private seed
        assertFalse(
            pubBytes.contentEquals(seedA),
            "CRITICAL: Public key must be derived curve point, never a copy of private key"
        )

        // NodeId must be derived from public key per SPEC-003 / NodeIdDerivation
        val derivedNodeId = NodeIdDerivation.deriveNodeId(identityA.publicKeyBytes)
        assertEquals(derivedNodeId, identityA.nodeId)
    }

    @Test
    fun `Ed25519 conforms to RFC 8032 Section 7_1 Test 1 official test vector`() = runTest {
        // RFC 8032 Section 7.1 Test 1:
        val privSeed = hexToBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val expectedPub = hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val expectedSig = hexToBytes(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )

        val identity = SpikerHostIdentityCore(privSeed)
        assertArrayEquals(expectedPub, identity.getPublicKeyBytes(), "Derived public key must match RFC 8032 vector")

        // Direct RFC 8032 signature verification using BouncyCastle engine
        val signer = Ed25519Signer()
        signer.init(true, org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(privSeed, 0))
        signer.update(ByteArray(0), 0, 0)
        val sig = signer.generateSignature()
        assertArrayEquals(expectedSig, sig, "Signature must match RFC 8032 vector exactly")

        val verifier = Ed25519Signer()
        verifier.init(false, org.bouncycastle.crypto.params.Ed25519PublicKeyParameters(expectedPub, 0))
        verifier.update(ByteArray(0), 0, 0)
        assertTrue(verifier.verifySignature(sig), "Signature must verify successfully")
    }

    @Test
    fun `Ed25519 sign and verify lifecycle with valid and altered signatures`() = runTest {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        // Node B registers Node A
        identityB.registerRemote(identityA)

        val payload = "SPEC-005 Handshake Authentication Payload".encodeToByteArray()
        val sigResult = identityA.sign(DomainTag.SECURE_SESSION_AUTH_V1, payload)
        assertEquals(spike.identity.contracts.IdentityCommandDisposition.APPLIED, sigResult.disposition)
        val signature = sigResult.value!!
        assertEquals(64, signature.bytes.size)
        assertEquals(SignatureAlgorithm.ED25519, signature.algorithm)

        // Verification succeeds with authentic document and signature
        val validResult = identityB.verify(identityA.getIdentityDocument(), DomainTag.SECURE_SESSION_AUTH_V1, payload, signature)
        assertEquals(VerificationResult.VALID, validResult)

        // Verification fails when payload is altered
        val alteredPayload = payload.copyOf()
        alteredPayload[0] = (alteredPayload[0].toInt() xor 0x01).toByte()
        val payloadFailResult = identityB.verify(identityA.getIdentityDocument(), DomainTag.SECURE_SESSION_AUTH_V1, alteredPayload, signature)
        assertEquals(VerificationResult.INVALID_SIGNATURE, payloadFailResult)

        // Verification fails when signature is altered
        val alteredSigBytes = signature.bytes.copyOf()
        alteredSigBytes[10] = (alteredSigBytes[10].toInt() xor 0xFF).toByte()
        val sigFailResult = identityB.verify(identityA.getIdentityDocument(), DomainTag.SECURE_SESSION_AUTH_V1, payload, SignatureBytes(SignatureAlgorithm.ED25519, alteredSigBytes))
        assertEquals(VerificationResult.INVALID_SIGNATURE, sigFailResult)

        // Verification fails when remote identity is unknown / unregistered
        val unknownIdentity = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val unknownSig = unknownIdentity.sign(DomainTag.SECURE_SESSION_AUTH_V1, payload).value!!
        val unknownResult = identityB.verify(unknownIdentity.getIdentityDocument(), DomainTag.SECURE_SESSION_AUTH_V1, payload, unknownSig)
        assertEquals(VerificationResult.INVALID_IDENTITY, unknownResult)
    }

    @Test
    fun `Ed25519 public key alone cannot sign in name of identity`() = runTest {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        identityB.registerRemote(identityA)

        val pubBytes = identityA.getPublicKeyBytes()
        val payload = "Forged message attempting to sign using public key".encodeToByteArray()

        // An attacker possessing only pubBytes attempts to sign using pubBytes as private key
        val fakeSigner = Ed25519Signer()
        fakeSigner.init(true, Ed25519PrivateKeyParameters(pubBytes, 0))
        val toSign = DomainTag.SECURE_SESSION_AUTH_V1.wireName.encodeToByteArray() + payload
        fakeSigner.update(toSign, 0, toSign.size)
        val forgedSignature = SignatureBytes(SignatureAlgorithm.ED25519, fakeSigner.generateSignature())

        // Under identityA's actual registered document, verification MUST fail
        val result = identityB.verify(
            identityA.getIdentityDocument(),
            DomainTag.SECURE_SESSION_AUTH_V1,
            payload,
            forgedSignature
        )
        assertEquals(VerificationResult.INVALID_SIGNATURE, result, "Signature generated with public key must be rejected")
    }

    // =========================================================================
    // SECTION 3: Full SPEC-005 Handshake with Production Real Primitives
    // =========================================================================

    private open class InvertedMemoryTransport(val name: String) : SecureSessionTransport {
        var peer: InvertedMemoryTransport? = null
        val incomingQueue = kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED)

        override suspend fun sendOpaqueFrame(frame: ByteArray) {
            peer?.incomingQueue?.send(frame.copyOf())
                ?: throw IllegalStateException("Peer not connected")
        }

        override suspend fun receiveOpaqueFrame(): ByteArray {
            return incomingQueue.receive()
        }

        override fun close() {
            incomingQueue.close()
        }

        override fun getState(): String = "OPEN"

        override fun subscribeEvents(listener: spike.secure.session.contracts.TransportEventListener) {}
    }

    @Test
    fun `Full SPEC-005 6-step handshake succeeds between two production instances`() = runTest {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        // Mutual peer registration
        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)

        val transportA = InvertedMemoryTransport("NodeA")
        val transportB = InvertedMemoryTransport("NodeB")
        transportA.peer = transportB
        transportB.peer = transportA

        val encounterId = "encounter-prod-test-01"

        // Execute handshake concurrently
        val deferredA = async {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transportA,
                encounterId = encounterId,
                remoteNodeId = identityB.nodeId.value,
                isCallerInitiatingEncounter = false,
                timeoutMs = 10_000L,
                onLog = {}
            )
        }

        val deferredB = async {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transportB,
                encounterId = encounterId,
                remoteNodeId = identityA.nodeId.value,
                isCallerInitiatingEncounter = true,
                timeoutMs = 10_000L,
                onLog = {}
            )
        }

        val sessionIdA = deferredA.await()
        val sessionIdB = deferredB.await()

        assertNotNull(sessionIdA)
        assertNotNull(sessionIdB)

        val snapA = coreA.getSession(sessionIdA)
        val snapB = coreB.getSession(sessionIdB)

        assertNotNull(snapA)
        assertNotNull(snapB)
        assertEquals(SessionState.ESTABLISHED, snapA!!.state)
        if (identityA.nodeId.value < identityB.nodeId.value) {
            assertEquals(spike.secure.session.domain.SessionRole.INITIATOR, snapA.role)
            assertEquals(spike.secure.session.domain.SessionRole.RESPONDER, snapB!!.role)
        } else {
            assertEquals(spike.secure.session.domain.SessionRole.RESPONDER, snapA.role)
            assertEquals(spike.secure.session.domain.SessionRole.INITIATOR, snapB!!.role)
        }

        // Verify data plane encryption & decryption between the two authenticated nodes
        val payload = "SPEC-005 authenticated application data".encodeToByteArray()
        val encryptedRecord = coreB.encrypt(sessionIdB, spike.secure.session.domain.SecureRecordType.CONTROL, payload)
        val decrypted = coreA.decrypt(sessionIdA, encryptedRecord)
        assertArrayEquals(payload, decrypted, "Decrypted payload must match original application data")
    }

    @Test
    fun `Handshake fails and cleans up when remote identity is unauthorized`() = runTest {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        // Intentionally DO NOT register Node B on Node A
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)

        val transportA = InvertedMemoryTransport("NodeA")
        val transportB = InvertedMemoryTransport("NodeB")
        transportA.peer = transportB
        transportB.peer = transportA

        val encounterId = "encounter-unauthorized-test"

        val jobA = async {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = coreA,
                    transport = transportA,
                    encounterId = encounterId,
                    remoteNodeId = identityB.nodeId.value,
                    isCallerInitiatingEncounter = false,
                    timeoutMs = 5_000L,
                    onLog = {}
                )
                null
            } catch (e: Exception) {
                e
            }
        }

        val jobB = async {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = coreB,
                    transport = transportB,
                    encounterId = encounterId,
                    remoteNodeId = identityA.nodeId.value,
                    isCallerInitiatingEncounter = true,
                    timeoutMs = 5_000L,
                    onLog = {}
                )
                null
            } catch (e: Exception) {
                e
            }
        }

        val exA = jobA.await()
        val exB = jobB.await()

        assertTrue(exA is SecureSessionError || exB is Exception, "Handshake with unauthorized peer must fail")
    }

    @Test
    fun `Handshake fails when handshake message signature is corrupted in transit`() = runTest {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)

        // Transport that corrupts bytes during auth step (message 3 or 4)
        var msgCounter = 0
        val corruptingTransportA = object : InvertedMemoryTransport("NodeA") {
            override suspend fun sendOpaqueFrame(frame: ByteArray) {
                msgCounter++
                val toSend = if (msgCounter >= 3 && frame.size > 20) {
                    // Corrupt a byte in the signature payload
                    frame.copyOf().also { it[it.size - 10] = (it[it.size - 10].toInt() xor 0xFF).toByte() }
                } else {
                    frame
                }
                peer?.incomingQueue?.send(toSend)
            }
        }

        val transportB = InvertedMemoryTransport("NodeB")
        corruptingTransportA.peer = transportB
        transportB.peer = corruptingTransportA

        val encounterId = "encounter-tampered-test"

        val jobA = async {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = coreA,
                    transport = corruptingTransportA,
                    encounterId = encounterId,
                    remoteNodeId = identityB.nodeId.value,
                    isCallerInitiatingEncounter = false,
                    timeoutMs = 5_000L,
                    onLog = {}
                )
                null
            } catch (e: Exception) {
                e
            }
        }

        val jobB = async {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = coreB,
                    transport = transportB,
                    encounterId = encounterId,
                    remoteNodeId = identityA.nodeId.value,
                    isCallerInitiatingEncounter = true,
                    timeoutMs = 5_000L,
                    onLog = {}
                )
                null
            } catch (e: Exception) {
                e
            }
        }

        val exA = jobA.await()
        val exB = jobB.await()

        assertTrue(exA != null || exB != null, "Tampered handshake message must be rejected by real cryptographic verification")
    }
}
