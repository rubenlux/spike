package spike.transports.ble

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.contracts.EstablishmentRequest
import spike.hybrid.transport.contracts.TransportAdapterEvent
import spike.hybrid.transport.contracts.TransportAdapterEventListener
import spike.hybrid.transport.contracts.TransportAdapterEventType
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

class BleTransportAdapterTest {

    @Test
    fun `BLE adapter establishes connection, sends, receives, and closes cleanly`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val adapter = BleTransportAdapter(driver)

        val serverChannel = driver.startServer("0000fee0-0000-1000-8000-00805f9b34fb")
        val recordedEvents = CopyOnWriteArrayList<TransportAdapterEvent>()
        adapter.subscribeEvents(object : TransportAdapterEventListener {
            override fun onAdapterEvent(event: TransportAdapterEvent) {
                recordedEvents.add(event)
            }
        })

        val request = EstablishmentRequest(
            upgradeAttemptId = UpgradeAttemptId("up-ble-1"),
            logicalLinkId = LogicalLinkId("ll-ble-1"),
            targetNodeId = NodeId("node:v1:sha256:" + "b".repeat(64)),
            transportType = TransportType.BLE,
            assignedRole = TransportRole.INITIATOR,
            parameters = mapOf("targetAddress" to "AA:BB:CC:DD:EE:01")
        )

        val clientConnJob = async { adapter.establish(request) }
        val serverRawChannel = serverChannel.accept(5000L)
        val clientConn = clientConnJob.await()

        assertTrue(clientConn.isOpen)
        assertEquals(TransportType.BLE, clientConn.transportType)

        // Send data from client to server
        val payload = "Hello BLE peer".encodeToByteArray()
        clientConn.send(payload)

        val receivedByServer = serverRawChannel.read()
        assertArrayEquals(payload, receivedByServer)

        // Echo back from server to client
        serverRawChannel.write("Echo response".encodeToByteArray())
        val receivedByClient = clientConn.receive()
        assertEquals("Echo response", receivedByClient.decodeToString())

        // Verify health snapshot
        // Verify health snapshot
        val health = clientConn.getHealth()
        assertNotNull(health)
        assertEquals(TransportType.BLE, health?.transportType)
        assertEquals(spike.hybrid.transport.domain.HealthState.HEALTHY, health!!.state)

        // Close connection
        clientConn.close()
        assertFalse(clientConn.isOpen)

        // Subsequent send fails
        assertThrows<IllegalStateException> {
            runBlocking { clientConn.send(byteArrayOf(0x01)) }
        }

        // Verify event lifecycle
        val eventTypes = recordedEvents.map { it.eventType }
        assertTrue(eventTypes.contains(TransportAdapterEventType.ESTABLISHMENT_STARTED))
        assertTrue(eventTypes.contains(TransportAdapterEventType.ROLE_ASSIGNED))
        assertTrue(eventTypes.contains(TransportAdapterEventType.PHYSICAL_CONNECTED))
        assertTrue(eventTypes.contains(TransportAdapterEventType.CONNECTION_LOST))
    }

    @Test
    fun `BLE adapter rejects payloads exceeding maximum frame limit`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, _) = driver.createPairedChannels()
        val conn = BlePhysicalConnection(
            connectionId = "test-conn",
            physicalLinkId = spike.hybrid.transport.domain.PhysicalLinkId("phy-1"),
            channel = chA,
            eventDispatcher = {}
        )

        val oversizedPayload = ByteArray(BlePhysicalConnection.MAX_BLE_FRAME_SIZE + 1)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge> {
            runBlocking { conn.send(oversizedPayload) }
        }
        conn.close()
    }

    @Test
    fun `BLE establishment times out when target is unreachable`() = runBlocking {
        val driver = SimulatedBlePlatformDriver(simulatedDelayMs = 2000L)
        val adapter = BleTransportAdapter(driver)

        val request = EstablishmentRequest(
            upgradeAttemptId = UpgradeAttemptId("up-timeout"),
            logicalLinkId = LogicalLinkId("ll-timeout"),
            targetNodeId = NodeId("node:v1:sha256:" + "f".repeat(64)),
            transportType = TransportType.BLE,
            assignedRole = TransportRole.INITIATOR,
            parameters = mapOf("timeoutMs" to "200")
        )

        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionTimeout> {
            adapter.establish(request)
        }
    }

    @Test
    fun `BLE detects remote disconnection and degrades on low RSSI`() = runBlocking {
        val driver = SimulatedBlePlatformDriver(simulatedRssi = -90) // Below degraded threshold of -85 dBm
        val (chA, chB) = driver.createPairedChannels()

        val conn = BlePhysicalConnection(
            connectionId = "test-degraded",
            physicalLinkId = spike.hybrid.transport.domain.PhysicalLinkId("phy-deg"),
            channel = chA,
            eventDispatcher = {}
        )

        val health = conn.getHealth()
        assertEquals(spike.hybrid.transport.domain.HealthState.DEGRADED, health.state)
        assertEquals("-90", health.adapterSignals["rssiDbm"])

        // Close remote channel
        chB.close()

        // Reading from closed peer throws PhysicalConnectionFailure
        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            runBlocking { conn.receive() }
        }
        assertFalse(conn.isOpen)
    }

    @Test
    fun `BLE handles concurrent send and receive without corruption or deadlocks`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()

        val connA = BlePhysicalConnection("conn-a", spike.hybrid.transport.domain.PhysicalLinkId("phy-a"), chA) {}
        val connB = BlePhysicalConnection("conn-b", spike.hybrid.transport.domain.PhysicalLinkId("phy-b"), chB) {}

        val count = 50
        val senderJob = launch {
            for (i in 1..count) {
                connA.send("msg-$i".encodeToByteArray())
            }
        }

        val receiverJob = launch {
            for (i in 1..count) {
                val received = connB.receive()
                assertEquals("msg-$i", received.decodeToString())
            }
        }

        senderJob.join()
        receiverJob.join()

        connA.close()
        connB.close()
    }
}
