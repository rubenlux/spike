package spike.secure.session.testing

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SessionRole
import spike.secure.session.domain.SessionState

class SecureSessionTransportBootstrapTest {

    private fun createInMemoryTransportPair(): Pair<TestMemoryTransport, TestMemoryTransport> {
        val aToB = Channel<ByteArray>(Channel.UNLIMITED)
        val bToA = Channel<ByteArray>(Channel.UNLIMITED)

        val transA = TestMemoryTransport("TransportA", incoming = bToA, outgoing = aToB)
        val transB = TestMemoryTransport("TransportB", incoming = aToB, outgoing = bToA)

        return transA to transB
    }

    @Test
    fun `testHandshakeSuccess_NodeAAsInitiator`() = runBlocking {
        // Node A has lower NodeId (aaa... < bbb...) -> Node A is INITIATOR, Node B is RESPONDER
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, transB) = createInMemoryTransportPair()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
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
    fun `testHandshakeSuccess_NodeBAsInitiator`() = runBlocking {
        // Reverse NodeIds: Node B has lower NodeId ("000..." < "111...") -> B is INITIATOR, A is RESPONDER
        val cryptoA = FakeSessionCryptoProvider()
        val cryptoB = FakeSessionCryptoProvider()
        val identityA = FakeIdentityCore("1".repeat(64))
        val identityB = FakeIdentityCore("0".repeat(64))
        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (transA, transB) = createInMemoryTransportPair()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "encounter-rev",
                remoteNodeId = identityB.getLocalNodeId().value,
                isCallerInitiatingEncounter = false,
                timeoutMs = 5_000L
            )
        }

        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "encounter-rev",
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
    fun `testBidirectionalDataExchangeAfterHandshake`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, transB) = createInMemoryTransportPair()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }

        val sidA = jobA.await()
        val sidB = jobB.await()

        // A sends CONTROL record to B
        val msgA = "Payload from A to B".encodeToByteArray()
        val encA = coreA.encrypt(sidA, SecureRecordType.CONTROL, msgA)
        val decB = coreB.decrypt(sidB, encA)
        assertArrayEquals(msgA, decB)

        // B sends CONTROL record to A
        val msgB = "Payload from B to A".encodeToByteArray()
        val encB = coreB.encrypt(sidB, SecureRecordType.CONTROL, msgB)
        val decA = coreA.decrypt(sidA, encB)
        assertArrayEquals(msgB, decA)
    }

    @Test
    fun `testHandshakeTimeout_CleansUpSessionAndTransport`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, _) = createInMemoryTransportPair()

        // transB will never send frames -> transA should timeout after 300ms
        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 300L
            )
        }

        assertTrue(
            ex is kotlinx.coroutines.TimeoutCancellationException || ex.message?.contains("timed out") == true,
            "Expected timeout exception, got: ${ex::class.simpleName}"
        )
        // Transport should be closed
        assertEquals("CLOSED", transA.getState())
    }

    @Test
    fun `testMalformedHandshakeFrameRejection`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, transB) = createInMemoryTransportPair()

        // Inject corrupted bytes as response to SESSION_HELLO
        val responderJob = async(Dispatchers.IO) {
            val hello = transB.receiveOpaqueFrame()
            assertTrue(hello.isNotEmpty())
            // Send garbage frame
            transB.sendOpaqueFrame(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01, 0x02))
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        responderJob.await()
        assertNotNull(ex)
        assertEquals("CLOSED", transA.getState())
    }

    @Test
    fun `testPrematureTransportClosure_AbortsHandshake`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, transB) = createInMemoryTransportPair()

        // Close peer transport after reading hello
        val responderJob = async(Dispatchers.IO) {
            val hello = transB.receiveOpaqueFrame()
            assertTrue(hello.isNotEmpty())
            transB.close()
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        responderJob.await()
        assertTrue(ex is IOException || ex.cause is IOException || ex.message?.contains("closed") == true)
        assertEquals("CLOSED", transA.getState())
    }

    @Test
    fun `testHandshakeCancellation_CleansUpResources`() = runBlocking {
        val (coreA, _) = SecureSessionTestFixtures.createSessionCorePair()
        val (transA, _) = createInMemoryTransportPair()

        val job = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = SecureSessionTestFixtures.ENCOUNTER_ID,
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true,
                timeoutMs = 30_000L
            )
        }

        delay(100)
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals("CLOSED", transA.getState())
    }

    @Test
    fun `testExchangeNodeIdsHelper`() = runBlocking {
        val (transClient, transServer) = createInMemoryTransportPair()
        val clientId = "node:v1:sha256:client123"
        val serverId = "node:v1:sha256:server456"

        val clientJob = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeNodeIds(
                transport = transClient,
                localNodeId = clientId,
                isClient = true
            )
        }

        val serverJob = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeNodeIds(
                transport = transServer,
                localNodeId = serverId,
                isClient = false
            )
        }

        val discoveredServerId = clientJob.await()
        val discoveredClientId = serverJob.await()

        assertEquals(serverId, discoveredServerId)
        assertEquals(clientId, discoveredClientId)
    }

    class TestMemoryTransport(
        val name: String,
        private val incoming: Channel<ByteArray>,
        private val outgoing: Channel<ByteArray>
    ) : SecureSessionTransport {
        private val closed = AtomicBoolean(false)

        override suspend fun sendOpaqueFrame(frame: ByteArray) {
            if (closed.get()) throw IOException("$name is closed; cannot send")
            outgoing.send(frame.copyOf())
        }

        override suspend fun receiveOpaqueFrame(): ByteArray {
            if (closed.get()) throw IOException("$name is closed; cannot receive")
            val received = incoming.receiveCatching().getOrNull()
            if (received == null) {
                closed.set(true)
                throw IOException("$name incoming channel closed by peer")
            }
            return received
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                outgoing.close()
                incoming.close()
            }
        }

        override fun getState(): String = if (closed.get()) "CLOSED" else "OPEN"

        override fun subscribeEvents(listener: TransportEventListener) {}
    }
}
