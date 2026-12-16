package spike.transports.ble

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.application.WifiDirectGroupConfigExchangeService
import spike.hybrid.transport.contracts.WifiDirectGroupConfigFrame
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SessionRole
import spike.secure.session.domain.SessionState
import spike.secure.session.testing.FakeIdentityCore
import spike.secure.session.testing.FakeSessionCryptoProvider
import spike.secure.session.testing.SecureSessionTestFixtures

class BleSecureSessionIntegrationTest {

    @Test
    fun `testHandshakeOverSimulatedBleChannels_NodeAInitiator`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val driver = SimulatedBlePlatformDriver()
        val (bleChannelA, bleChannelB) = driver.createPairedChannels()

        val transA = bleChannelA.asSecureSessionTransport()
        val transB = bleChannelB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "encounter-ble-01",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "encounter-ble-01",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false,
                timeoutMs = 5_000L
            )
        }

        val sidA = jobA.await()
        val sidB = jobB.await()

        assertNotNull(sidA)
        assertNotNull(sidB)

        val snapA = coreA.getSessionSnapshot(sidA)!!
        val snapB = coreB.getSessionSnapshot(sidB)!!

        assertEquals(SessionState.ESTABLISHED, snapA.state)
        assertEquals(SessionState.ESTABLISHED, snapB.state)
        assertEquals(SessionRole.INITIATOR, snapA.role)
        assertEquals(SessionRole.RESPONDER, snapB.role)
    }

    @Test
    fun `testHandshakeOverSimulatedBleChannels_NodeBInitiator`() = runBlocking {
        // Node B has lower NodeId ("000..." < "111...") -> Node B is INITIATOR, Node A is RESPONDER
        val cryptoA = FakeSessionCryptoProvider()
        val cryptoB = FakeSessionCryptoProvider()
        val identityA = FakeIdentityCore("1".repeat(64))
        val identityB = FakeIdentityCore("0".repeat(64))
        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)

        val driver = SimulatedBlePlatformDriver()
        val (bleChannelA, bleChannelB) = driver.createPairedChannels()

        val transA = bleChannelA.asSecureSessionTransport()
        val transB = bleChannelB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "encounter-ble-02",
                remoteNodeId = identityB.getLocalNodeId().value,
                isCallerInitiatingEncounter = false,
                timeoutMs = 5_000L
            )
        }

        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "encounter-ble-02",
                remoteNodeId = identityA.getLocalNodeId().value,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        val sidA = jobA.await()
        val sidB = jobB.await()

        val snapA = coreA.getSessionSnapshot(sidA)!!
        val snapB = coreB.getSessionSnapshot(sidB)!!

        assertEquals(SessionState.ESTABLISHED, snapA.state)
        assertEquals(SessionState.ESTABLISHED, snapB.state)
        assertEquals(SessionRole.RESPONDER, snapA.role)
        assertEquals(SessionRole.INITIATOR, snapB.role)
    }

    @Test
    fun `testWifiDirectConfigExchangeOverAuthenticatedBleChannel`() = runBlocking {
        // 1. Establish SecureSession over BLE Channel
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val driver = SimulatedBlePlatformDriver()
        val (bleChannelA, bleChannelB) = driver.createPairedChannels()

        val transA = bleChannelA.asSecureSessionTransport()
        val transB = bleChannelB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "encounter-wfd-ble",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "encounter-wfd-ble",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }

        val sidA = jobA.await()
        val sidB = jobB.await()

        // 2. Node A (Group Owner) encrypts WifiDirectGroupConfigFrame
        val exchangeA = WifiDirectGroupConfigExchangeService(coreA)
        val exchangeB = WifiDirectGroupConfigExchangeService(coreB)

        val upgradeAttemptId = UpgradeAttemptId("up-$sidA")
        val configFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = upgradeAttemptId,
            networkName = "DIRECT-Spiker-Mesh-01",
            passphrase = "SecretP2PPassphrase!123",
            groupOwnerAddress = "192.168.49.1",
            groupOwnerPort = 8988
        )

        val encryptedBytes = exchangeA.encryptConfigFrame(sidA, configFrame)

        // 3. Transmit encrypted record over BleChannel
        bleChannelA.write(encryptedBytes)

        // 4. Node B (Client) receives and decrypts over BleChannel
        val receivedEncryptedBytes = bleChannelB.read()
        val decryptedFrame = exchangeB.decryptAndValidateConfigFrame(
            sessionId = sidB,
            encryptedRecord = receivedEncryptedBytes,
            expectedUpgradeAttemptId = upgradeAttemptId,
            allowOpenGroup = false
        )

        assertEquals("DIRECT-Spiker-Mesh-01", decryptedFrame.networkName)
        assertEquals("SecretP2PPassphrase!123", decryptedFrame.passphrase)
        assertEquals("192.168.49.1", decryptedFrame.groupOwnerAddress)
        assertEquals(8988, decryptedFrame.groupOwnerPort)
        assertEquals(upgradeAttemptId, decryptedFrame.upgradeAttemptId)
    }

    @Test
    fun `testCannotTransmitConfigFrameBeforeSecureSessionEstablished`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val exchangeA = WifiDirectGroupConfigExchangeService(coreA)

        val unestablishedSid = "session-unestablished-99"
        val configFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = UpgradeAttemptId("up-test"),
            networkName = "DIRECT-Test",
            passphrase = "test-passphrase",
            groupOwnerAddress = "192.168.49.1",
            groupOwnerPort = 8988
        )

        // Attempting to encrypt before session establishment must be strictly rejected
        assertThrows<Exception> {
            exchangeA.encryptConfigFrame(unestablishedSid, configFrame)
        }
    }

    @Test
    fun `testBleChannelClosureMidHandshake_AbortsGracefully`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val driver = SimulatedBlePlatformDriver()
        val (bleChannelA, bleChannelB) = driver.createPairedChannels()

        val transA = bleChannelA.asSecureSessionTransport()

        // Close channel B after reading hello
        val peerJob = async(Dispatchers.IO) {
            val hello = bleChannelB.read()
            assertTrue(hello.isNotEmpty())
            bleChannelB.close()
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "encounter-abort",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        peerJob.await()
        assertTrue(ex is IOException || ex.cause is IOException || ex.message?.contains("closed") == true)
        assertEquals("CLOSED", transA.getState())
    }
}
