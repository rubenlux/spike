package spike.transports.ble

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.crypto.EphemeralKeyPair
import spike.crypto.EphemeralPrivateKey
import spike.crypto.EphemeralPublicKey
import spike.crypto.SessionCryptoProvider
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId

class BleTransportIntegrationTest {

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

    @Test
    fun `BleTransportAdapter boots control plane and transmits control frames via LogicalLinkHandle`() = runBlocking {
        val nodeA = NodeId("node:v1:sha256:" + "a".repeat(64))
        val nodeB = NodeId("node:v1:sha256:" + "b".repeat(64))
        val encounterId = EncounterId("enc-ble-test")
        val sessionId = SecureSessionId("sess-ble-test")
        val linkId = LogicalLinkId("ll-ble-test")

        val crypto = TestSessionCryptoProvider()
        val exporter = TestSecureSessionExporter()

        val bleDriver = SimulatedBlePlatformDriver()
        val (chA, chB) = bleDriver.createPairedChannels()
        val bleAdapter = BleTransportAdapter(bleDriver)

        val orch = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = { nodeB }
        )
        orch.registerAdapter(bleAdapter)

        // Pre-register established BLE control connection
        val controlPhyId = PhysicalLinkId("phy-ble-ll-ble-test")
        val bleConnection = BlePhysicalConnection(
            connectionId = "ble-ctrl-conn",
            physicalLinkId = controlPhyId,
            channel = chA
        ) {}
        orch.registerConnection(controlPhyId, bleConnection)

        // Create logical link with peers
        val link = orch.createLogicalLinkWithPeers(
            linkId = linkId,
            remoteNodeId = nodeB,
            encounterId = encounterId,
            secureSessionId = sessionId,
            controlPhysicalLinkId = controlPhyId
        )
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertEquals(controlPhyId, link.controlTransportId)

        val handle = orch.getLogicalLinkHandle(linkId)
        assertNotNull(handle)

        // Send control frame over BLE
        val controlPayload = "SPIC-ENCOUNTER-HANDSHAKE-FRAME".encodeToByteArray()
        handle!!.sendControl(controlPayload)

        val receivedByRemote = chB.read()
        assertArrayEquals(controlPayload, receivedByRemote)

        // Remote peer sends control response
        val responsePayload = "SPIC-ENCOUNTER-HANDSHAKE-CONFIRM".encodeToByteArray()
        chB.write(responsePayload)

        val receivedByLocal = bleConnection.receive()
        assertArrayEquals(responsePayload, receivedByLocal)

        // While in CONTROL_ONLY, sendData is strictly rejected and transmits zero bytes
        val fallbackData = "Fallback payload over BLE control plane".encodeToByteArray()
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData("stream-1", fallbackData)
        }

        val receivedFallback = withTimeoutOrNull(50) { chB.read() }
        assertNull(receivedFallback)

        // Close link
        handle.close("Test finished")
        assertEquals(LogicalLinkState.CLOSED, link.state)
        assertFalse(bleConnection.isOpen)
    }
}
