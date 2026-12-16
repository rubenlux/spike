package spike.transports.wifidirect

import java.net.ServerSocket
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spike.crypto.EphemeralKeyPair
import spike.crypto.EphemeralPrivateKey
import spike.crypto.EphemeralPublicKey
import spike.crypto.SessionCryptoProvider
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.application.DataPlaneRecordCodec
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.application.TransportBindingCodec
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId

class HybridTransportIntegrationTest {

    private class TestSecureSessionExporter : SecureSessionExporter {
        override suspend fun exportKeyMaterial(
            sessionId: String,
            label: String,
            context: ByteArray,
            length: Int
        ): ByteArray {
            val key = "$sessionId:$label:${context.joinToString("") { "%02x".format(it) }}"
            val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
            return digest.copyOf(length)
        }
    }

    private class TestSessionCryptoProvider : SessionCryptoProvider {
        override fun generateEphemeralKeyPair(): EphemeralKeyPair {
            val priv = ByteArray(32) { 0x01 }
            val pub = ByteArray(32) { 0x02 }
            return EphemeralKeyPair(EphemeralPublicKey(pub), EphemeralPrivateKey(priv))
        }
        override fun calculateSharedSecret(localPrivateKey: EphemeralPrivateKey, remotePublicKey: EphemeralPublicKey): ByteArray = ByteArray(32) { 0x42 }
        override fun hkdfExtract(salt: ByteArray, IKM: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(salt + IKM)
        override fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256").digest(prk + info)
            return digest.copyOf(length)
        }
        override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
        override fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
            return plaintext + ByteArray(16) { 0xAA.toByte() }
        }
        override fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
            return ciphertext.copyOf(ciphertext.size - 16)
        }
        override fun secureRandomBytes(length: Int): ByteArray = ByteArray(length) { 0x07 }
        override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    }

    private fun findAvailablePort(): Int {
        val ss = ServerSocket(0)
        val port = ss.localPort
        ss.close()
        return port
    }

    @Test
    fun `Full hybrid orchestration with real WifiDirectTransportAdapter and socket binding`() = runBlocking(Dispatchers.Default) {
        val port = findAvailablePort()

        val nodeA = NodeId("node:v1:sha256:" + "b".repeat(64))
        val nodeB = NodeId("node:v1:sha256:" + "a".repeat(64))
        val encounterId = EncounterId("enc-1")
        val sessionId = SecureSessionId("sess-1")
        val linkId = LogicalLinkId("ll-hybrid-test")

        val crypto = TestSessionCryptoProvider()
        val exporter = TestSecureSessionExporter()

        // Wi-Fi Direct platform driver configured with available port for GO
        val wfdDriver = SocketWifiDirectPlatformDriver(bindAddress = "127.0.0.1", defaultPort = port)
        val wfdAdapter = WifiDirectTransportAdapter(wfdDriver)

        val orch = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = { nodeB }
        )
        orch.registerAdapter(wfdAdapter)

        // 1. Establish logical link with control plane
        val controlPhyId = PhysicalLinkId("phy-ctrl-ll-hybrid-test")
        val link = orch.createLogicalLinkWithPeers(
            linkId = linkId,
            remoteNodeId = nodeB,
            encounterId = encounterId,
            secureSessionId = sessionId,
            controlPhysicalLinkId = controlPhyId
        )
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)

        // 2. Propose, accept, and resolve upgrade to Wi-Fi Direct
        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        val roleAgreement = orch.resolveTransportRoles(attempt.upgradeAttemptId)
        assertEquals(TransportRole.GROUP_OWNER, roleAgreement.agreedLocalRole)

        // 3. Establish physical Wi-Fi Direct link (Group Owner server on port)
        val establishJob = async { orch.establishTransport(attempt.upgradeAttemptId) }

        // Remote peer client connects to server
        delay(100)
        val clientSocket = java.net.Socket("127.0.0.1", port)
        clientSocket.tcpNoDelay = true
        val clientIn = java.io.DataInputStream(clientSocket.getInputStream())
        val clientOut = java.io.DataOutputStream(clientSocket.getOutputStream())

        val phyLink = establishJob.await()
        val phyId = phyLink.physicalLinkId
        assertEquals(PhysicalLinkState.PHYSICALLY_CONNECTED, phyLink.state)

        // 4. Remote peer acts as responder to complete wire binding
        val responderJob = async(Dispatchers.IO) {
            // Read Hello from Orch
            val len1 = clientIn.readInt()
            val helloBytes = ByteArray(len1).also { clientIn.readFully(it) }
            val orchHello = TransportBindingCodec.decodeHello(helloBytes)
            assertEquals(linkId, orchHello.logicalLinkId)

            // Send Hello back
            val (respHello, respNonce) = orch.bindingService.createHello(
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch,
                localNodeId = nodeB,
                remoteNodeId = nodeA
            )
            val encHello = TransportBindingCodec.encodeHello(respHello)
            clientOut.writeInt(encHello.size)
            clientOut.write(encHello, 0, encHello.size)
            clientOut.flush()

            // Read Proof from Orch
            val len2 = clientIn.readInt()
            val proofBytes = ByteArray(len2).also { clientIn.readFully(it) }
            val orchProof = TransportBindingCodec.decodeProof(proofBytes)
            assertEquals(linkId, orchProof.logicalLinkId)

            // Derive responder secret and send Proof
            val respSecret = orch.bindingService.exportBindingSecret(
                sessionId = sessionId,
                localNodeId = nodeB,
                remoteNodeId = nodeA,
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch
            )
            val respProof = orch.bindingService.createProof(
                transportBindingSecret = respSecret,
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch,
                localNodeId = nodeB,
                remoteNodeId = nodeA,
                bindingNonce = respNonce
            )
            val encProof = TransportBindingCodec.encodeProof(respProof)
            clientOut.writeInt(encProof.size)
            clientOut.write(encProof, 0, encProof.size)
            clientOut.flush()

            // Read Confirm from Orch
            val len3 = clientIn.readInt()
            val confirmBytes = ByteArray(len3).also { clientIn.readFully(it) }
            val orchConfirm = TransportBindingCodec.decodeConfirm(confirmBytes)
            assertTrue(orchConfirm.confirmed)

            // Send Confirm back
            val respConfirm = TransportBindConfirm(
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportEpoch = link.transportEpoch,
                senderNodeId = nodeB,
                confirmed = true
            )
            val encConfirm = TransportBindingCodec.encodeConfirm(respConfirm)
            clientOut.writeInt(encConfirm.size)
            clientOut.write(encConfirm, 0, encConfirm.size)
            clientOut.flush()
        }

        // Orchestrator executes bindPhysicalLink over real socket
        val boundPhy = orch.bindPhysicalLink(phyId)
        responderJob.await()
        assertEquals(PhysicalLinkState.BOUND, boundPhy.state)

        // 5. Activate transport
        val activeLink = orch.activateTransport(phyId)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, activeLink.state)
        assertEquals(phyId, activeLink.dataTransportId)

        // 6. Send application data over high-throughput encrypted data plane
        val handle = orch.getLogicalLinkHandle(linkId)
        assertNotNull(handle)

        val streamId = handle!!.openDataStream()
        val rawData = "High throughput encrypted application payload over Wi-Fi Direct socket".encodeToByteArray()

        val sendJob = async(Dispatchers.IO) {
            handle.sendData(streamId, rawData)
        }

        // Remote peer receives framed DataPlaneRecord on socket and decrypts
        val recordLen = clientIn.readInt()
        val recordBytes = ByteArray(recordLen).also { clientIn.readFully(it) }
        val record = DataPlaneRecordCodec.decode(recordBytes)

        val respSecret = orch.bindingService.exportBindingSecret(
            sessionId = sessionId,
            localNodeId = nodeB,
            remoteNodeId = nodeA,
            logicalLinkId = linkId,
            upgradeAttemptId = attempt.upgradeAttemptId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = link.transportEpoch
        )
        val responderKeys = orch.dataPlaneSecurityService.deriveDataPlaneKeys(respSecret, TransportRole.GROUP_CLIENT)
        val decrypted = orch.dataPlaneSecurityService.decryptPayload(responderKeys, record)

        assertArrayEquals(rawData, decrypted)
        sendJob.await()

        // 7. Test fallback: remote closes socket
        clientSocket.close()

        orch.requestFallback(linkId, "Remote socket closed")
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)

        // 8. Clean link closure
        orch.closeLogicalLink(linkId, "Integration test complete")
        assertEquals(LogicalLinkState.CLOSED, link.state)
    }

    @Test
    fun `Self-Test two-endpoint wire-level flow transmits 1024 bytes with AEAD and matching SHA-256`() = runBlocking(Dispatchers.Default) {
        val port = findAvailablePort()

        val nodeA = NodeId("node:v1:sha256:" + "b".repeat(64))
        val nodeB = NodeId("node:v1:sha256:" + "a".repeat(64))
        val encounterId = EncounterId("enc-self-test-regression")
        val sessionId = SecureSessionId("sess-self-test-regression")
        val linkId = LogicalLinkId("ll-self-test-regression")

        val crypto = TestSessionCryptoProvider()
        val exporter = TestSecureSessionExporter()

        val wfdDriver = SocketWifiDirectPlatformDriver(bindAddress = "127.0.0.1", defaultPort = port)
        val wfdAdapter = WifiDirectTransportAdapter(wfdDriver)

        val orch = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = { nodeB }
        )
        orch.registerAdapter(wfdAdapter)

        // 1. Establish logical link with control plane representation (CREATING -> CONTROL_ONLY)
        val controlPhyId = PhysicalLinkId("phy-ctrl-ll-self-test-regression")
        val link = orch.createLogicalLinkWithPeers(
            linkId = linkId,
            remoteNodeId = nodeB,
            encounterId = encounterId,
            secureSessionId = sessionId,
            controlPhysicalLinkId = controlPhyId
        )
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)

        // 2. Propose, accept, and resolve upgrade to Wi-Fi Direct
        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        val roleAgreement = orch.resolveTransportRoles(attempt.upgradeAttemptId)
        assertEquals(TransportRole.GROUP_OWNER, roleAgreement.agreedLocalRole)

        // 3. Establish physical Wi-Fi Direct link (Group Owner server on port)
        val establishJob = async { orch.establishTransport(attempt.upgradeAttemptId) }

        // Remote peer client connects to server
        delay(100)
        val clientSocket = java.net.Socket("127.0.0.1", port)
        clientSocket.tcpNoDelay = true
        val clientIn = java.io.DataInputStream(clientSocket.getInputStream())
        val clientOut = java.io.DataOutputStream(clientSocket.getOutputStream())

        val phyLink = establishJob.await()
        val phyId = phyLink.physicalLinkId
        assertEquals(PhysicalLinkState.PHYSICALLY_CONNECTED, phyLink.state)

        // 4. Remote peer acts as responder to complete wire binding
        val responderJob = async(Dispatchers.IO) {
            // Read Hello from Orch
            val len1 = clientIn.readInt()
            val helloBytes = ByteArray(len1).also { clientIn.readFully(it) }
            val orchHello = TransportBindingCodec.decodeHello(helloBytes)
            assertEquals(linkId, orchHello.logicalLinkId)

            // Send Hello back
            val (respHello, respNonce) = orch.bindingService.createHello(
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch,
                localNodeId = nodeB,
                remoteNodeId = nodeA
            )
            val encHello = TransportBindingCodec.encodeHello(respHello)
            clientOut.writeInt(encHello.size)
            clientOut.write(encHello, 0, encHello.size)
            clientOut.flush()

            // Read Proof from Orch
            val len2 = clientIn.readInt()
            val proofBytes = ByteArray(len2).also { clientIn.readFully(it) }
            val orchProof = TransportBindingCodec.decodeProof(proofBytes)
            assertEquals(linkId, orchProof.logicalLinkId)

            // Derive responder secret and send Proof
            val respSecret = orch.bindingService.exportBindingSecret(
                sessionId = sessionId,
                localNodeId = nodeB,
                remoteNodeId = nodeA,
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch
            )
            val respProof = orch.bindingService.createProof(
                transportBindingSecret = respSecret,
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch,
                localNodeId = nodeB,
                remoteNodeId = nodeA,
                bindingNonce = respNonce
            )
            val encProof = TransportBindingCodec.encodeProof(respProof)
            clientOut.writeInt(encProof.size)
            clientOut.write(encProof, 0, encProof.size)
            clientOut.flush()

            // Read Confirm from Orch
            val len3 = clientIn.readInt()
            val confirmBytes = ByteArray(len3).also { clientIn.readFully(it) }
            val orchConfirm = TransportBindingCodec.decodeConfirm(confirmBytes)
            assertTrue(orchConfirm.confirmed)

            // Send Confirm back
            val respConfirm = TransportBindConfirm(
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyId,
                transportEpoch = link.transportEpoch,
                senderNodeId = nodeB,
                confirmed = true
            )
            val encConfirm = TransportBindingCodec.encodeConfirm(respConfirm)
            clientOut.writeInt(encConfirm.size)
            clientOut.write(encConfirm, 0, encConfirm.size)
            clientOut.flush()
        }

        val boundPhy = orch.bindPhysicalLink(phyId)
        responderJob.await()
        assertEquals(PhysicalLinkState.BOUND, boundPhy.state)

        // 5. Activate transport
        val activeLink = orch.activateTransport(phyId)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, activeLink.state)

        // 6. Exactly 1024 bytes transmission, AEAD decryption, and SHA-256 match
        val handle = orch.getLogicalLinkHandle(linkId)
        assertNotNull(handle)

        val streamId = handle!!.openDataStream()
        val rawData = ByteArray(1024) { (it % 256).toByte() }
        val senderHash = java.security.MessageDigest.getInstance("SHA-256").digest(rawData).joinToString("") { "%02x".format(it) }

        val sendJob = async(Dispatchers.IO) {
            handle.sendData(streamId, rawData)
        }

        val recordLen = clientIn.readInt()
        val recordBytes = ByteArray(recordLen).also { clientIn.readFully(it) }
        val record = DataPlaneRecordCodec.decode(recordBytes)

        val respSecret = orch.bindingService.exportBindingSecret(
            sessionId = sessionId,
            localNodeId = nodeB,
            remoteNodeId = nodeA,
            logicalLinkId = linkId,
            upgradeAttemptId = attempt.upgradeAttemptId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = link.transportEpoch
        )
        val responderKeys = orch.dataPlaneSecurityService.deriveDataPlaneKeys(respSecret, TransportRole.GROUP_CLIENT)
        val decrypted = orch.dataPlaneSecurityService.decryptPayload(responderKeys, record)
        sendJob.await()

        assertEquals(1024, decrypted.size)
        val receiverHash = java.security.MessageDigest.getInstance("SHA-256").digest(decrypted).joinToString("") { "%02x".format(it) }
        assertEquals(senderHash, receiverHash)
        assertArrayEquals(rawData, decrypted)

        clientSocket.close()
        orch.closeLogicalLink(linkId, "Self-Test regression complete")
    }
}

