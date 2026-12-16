package spike.hybrid.transport.application

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

class TransportBindingServiceTest {

    private val crypto = FakeSessionCryptoProvider()
    private val exporter = FakeSecureSessionExporter()
    private val service = TransportBindingService(exporter, crypto)

    private val nodeA = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    private val nodeB = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
    private val linkId = LogicalLinkId("ll-binding-1")
    private val phyId = PhysicalLinkId("phy-binding-1")
    private val attemptId = UpgradeAttemptId("up-binding-1")
    private val sessionId = SecureSessionId("sess-binding-1")
    private val epoch = TransportEpoch.initial()

    @Test
    fun `canonical binding context is identical regardless of caller role`() {
        val ctxFromA = service.buildBindingContext(
            localNodeId = nodeA,
            remoteNodeId = nodeB,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = epoch
        )

        val ctxFromB = service.buildBindingContext(
            localNodeId = nodeB,
            remoteNodeId = nodeA,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = epoch
        )

        assertArrayEquals(ctxFromA, ctxFromB, "Context must be canonically ordered and identical on both sides")
    }

    @Test
    fun `exportBindingSecret produces 32-byte secret matching across peers`() = runBlocking {
        val secretA = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val secretB = service.exportBindingSecret(sessionId, nodeB, nodeA, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)

        assertEquals(32, secretA.size)
        assertArrayEquals(secretA, secretB)
    }

    @Test
    fun `valid handshake proof verifies successfully`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val (_, nonce) = service.createHello(linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB)

        val proof = service.createProof(
            transportBindingSecret = secret,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = epoch,
            localNodeId = nodeA,
            remoteNodeId = nodeB,
            bindingNonce = nonce
        )

        val confirm = service.verifyProof(
            proof = proof,
            transportBindingSecret = secret,
            expectedLogicalLinkId = linkId,
            expectedUpgradeAttemptId = attemptId,
            expectedPhysicalLinkId = phyId,
            expectedTransportType = TransportType.WIFI_DIRECT,
            expectedTransportEpoch = epoch,
            localNodeId = nodeB,
            remoteNodeId = nodeA
        )

        assertTrue(confirm.confirmed)
        assertEquals(nodeB, confirm.senderNodeId)
    }

    @Test
    fun `replay of same binding nonce throws BindingReplayDetected`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val nonce = byteArrayOf(1, 2, 3, 4, 5)

        val proof = service.createProof(
            transportBindingSecret = secret,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = epoch,
            localNodeId = nodeA,
            remoteNodeId = nodeB,
            bindingNonce = nonce
        )

        // First verification passes
        service.verifyProof(proof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)

        // Second verification with identical nonce must be rejected
        assertThrows<HybridTransportError.BindingError.BindingReplayDetected> {
            service.verifyProof(proof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)
        }
        Unit
    }

    @Test
    fun `SEC-06 - invalid HMAC proof does not consume nonce and cannot cause unauthenticated DoS`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val nonce = byteArrayOf(42, 43, 44, 45)

        // 1. Attacker sends forged proof with wrong HMAC token
        val forgedProof = service.createProof(secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB, nonce)
        forgedProof.bindingToken[0] = (forgedProof.bindingToken[0].toInt() xor 0xAA).toByte()

        assertThrows<HybridTransportError.BindingError.InvalidBindingToken> {
            service.verifyProof(forgedProof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)
        }

        // 2. Legitimate peer sends authentic proof with the SAME nonce: MUST succeed!
        val authenticProof = service.createProof(secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB, nonce)
        val confirm = service.verifyProof(authenticProof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)
        assertTrue(confirm.confirmed)
    }

    @Test
    fun `SEC-06 - concurrent verification of identical nonce permits exactly one success`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val nonce = byteArrayOf(99, 88, 77, 66)
        val proof = service.createProof(secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB, nonce)

        val successCount = AtomicInteger(0)
        val replayCount = AtomicInteger(0)

        val jobs = (1..10).map {
            async {
                try {
                    service.verifyProof(proof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)
                    successCount.incrementAndGet()
                } catch (e: HybridTransportError.BindingError.BindingReplayDetected) {
                    replayCount.incrementAndGet()
                }
            }
        }
        jobs.awaitAll()

        assertEquals(1, successCount.get(), "Exactly one concurrent verification must succeed")
        assertEquals(9, replayCount.get(), "All other concurrent attempts must be rejected as replay")
    }

    @Test
    fun `tampered token throws InvalidBindingToken`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val nonce = byteArrayOf(9, 8, 7)

        val proof = service.createProof(secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB, nonce)
        proof.bindingToken[0] = (proof.bindingToken[0].toInt() xor 0xFF).toByte()

        assertThrows<HybridTransportError.BindingError.InvalidBindingToken> {
            service.verifyProof(proof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeB, nodeA)
        }
        Unit
    }

    @Test
    fun `epoch mismatch throws BindingEpochMismatch`() = runBlocking {
        val secret = service.exportBindingSecret(sessionId, nodeA, nodeB, linkId, attemptId, TransportType.WIFI_DIRECT, epoch)
        val nonce = byteArrayOf(1, 2)
        val proof = service.createProof(secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch, nodeA, nodeB, nonce)

        assertThrows<HybridTransportError.BindingError.BindingEpochMismatch> {
            service.verifyProof(proof, secret, linkId, attemptId, phyId, TransportType.WIFI_DIRECT, epoch.next(), nodeB, nodeA)
        }
        Unit
    }
}
