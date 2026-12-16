package spike.transports.wifidirect

import java.net.ServerSocket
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
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

class WifiDirectTransportAdapterTest {

    private val clientNodeId = NodeId("node:v1:sha256:" + "c".repeat(64))
    private val ownerNodeId = NodeId("node:v1:sha256:" + "0".repeat(64))
    private val unreachableNodeId = NodeId("node:v1:sha256:" + "f".repeat(64))

    private fun findAvailablePort(): Int {
        val ss = ServerSocket(0)
        val port = ss.localPort
        ss.close()
        return port
    }

    @Test
    fun `Wi-Fi Direct adapter establishes real TCP socket connection, frames data, and closes cleanly`() = runBlocking {
        val port = findAvailablePort()
        val goDriver = SocketWifiDirectPlatformDriver("127.0.0.1")
        val gcDriver = SocketWifiDirectPlatformDriver("127.0.0.1")

        val goAdapter = WifiDirectTransportAdapter(goDriver)
        val gcAdapter = WifiDirectTransportAdapter(gcDriver)

        val recordedEvents = CopyOnWriteArrayList<TransportAdapterEvent>()
        goAdapter.subscribeEvents(object : TransportAdapterEventListener {
            override fun onAdapterEvent(event: TransportAdapterEvent) {
                recordedEvents.add(event)
            }
        })

        val goRequest = EstablishmentRequest(
            upgradeAttemptId = UpgradeAttemptId("up-wfd-1"),
            logicalLinkId = LogicalLinkId("ll-wfd-1"),
            targetNodeId = clientNodeId,
            transportType = TransportType.WIFI_DIRECT,
            assignedRole = TransportRole.GROUP_OWNER,
            parameters = mapOf("port" to port.toString(), "timeoutMs" to "5000")
        )

        val gcRequest = EstablishmentRequest(
            upgradeAttemptId = UpgradeAttemptId("up-wfd-1"),
            logicalLinkId = LogicalLinkId("ll-wfd-1"),
            targetNodeId = ownerNodeId,
            transportType = TransportType.WIFI_DIRECT,
            assignedRole = TransportRole.GROUP_CLIENT,
            parameters = mapOf("targetHost" to "127.0.0.1", "targetPort" to port.toString(), "timeoutMs" to "5000")
        )

        // GO listens, GC connects
        val goJob = async { goAdapter.establish(goRequest) }
        delay(50) // allow server socket to bind
        val gcJob = async { gcAdapter.establish(gcRequest) }

        val goConn = goJob.await()
        val gcConn = gcJob.await()

        assertTrue(goConn.isOpen)
        assertTrue(gcConn.isOpen)
        assertEquals(TransportType.WIFI_DIRECT, goConn.transportType)
        assertEquals(TransportType.WIFI_DIRECT, gcConn.transportType)

        // Send data GC -> GO
        val clientData = "High throughput payload from Client to GO".encodeToByteArray()
        gcConn.send(clientData)
        val receivedByGo = goConn.receive()
        assertArrayEquals(clientData, receivedByGo)

        // Send data GO -> GC
        val serverData = "High throughput response from GO to Client".encodeToByteArray()
        goConn.send(serverData)
        val receivedByGc = gcConn.receive()
        assertArrayEquals(serverData, receivedByGc)

        // Check health
        val health = goConn.getHealth()
        assertNotNull(health)
        assertEquals(spike.hybrid.transport.domain.HealthState.HEALTHY, health!!.state)

        // Close connections
        gcConn.close()
        goConn.close()

        assertFalse(gcConn.isOpen)
        assertFalse(goConn.isOpen)

        val eventTypes = recordedEvents.map { it.eventType }
        assertTrue(eventTypes.contains(TransportAdapterEventType.ESTABLISHMENT_STARTED))
        assertTrue(eventTypes.contains(TransportAdapterEventType.ROLE_ASSIGNED))
        assertTrue(eventTypes.contains(TransportAdapterEventType.PHYSICAL_CONNECTED))
    }

    @Test
    fun `Wi-Fi Direct adapter rejects oversized frames`() = runBlocking {
        val port = findAvailablePort()
        val goDriver = SocketWifiDirectPlatformDriver("127.0.0.1")
        val gcDriver = SocketWifiDirectPlatformDriver("127.0.0.1")

        val goAdapter = WifiDirectTransportAdapter(goDriver)
        val gcAdapter = WifiDirectTransportAdapter(gcDriver)

        val goJob = async {
            goAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-ovs"),
                    logicalLinkId = LogicalLinkId("ll-ovs"),
                    targetNodeId = clientNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_OWNER,
                    parameters = mapOf("port" to port.toString())
                )
            )
        }
        delay(50)
        val gcJob = async {
            gcAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-ovs"),
                    logicalLinkId = LogicalLinkId("ll-ovs"),
                    targetNodeId = ownerNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_CLIENT,
                    parameters = mapOf("targetHost" to "127.0.0.1", "targetPort" to port.toString())
                )
            )
        }

        val goConn = goJob.await()
        val gcConn = gcJob.await()

        val oversized = ByteArray(WifiDirectPhysicalConnection.MAX_WIFI_DIRECT_FRAME_SIZE + 1)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge> {
            runBlocking { gcConn.send(oversized) }
        }

        goConn.close()
        gcConn.close()
    }

    @Test
    fun `Wi-Fi Direct detects remote socket disconnect as EOF and notifies listeners`() = runBlocking {
        val port = findAvailablePort()
        val goDriver = SocketWifiDirectPlatformDriver("127.0.0.1")
        val gcDriver = SocketWifiDirectPlatformDriver("127.0.0.1")

        val goAdapter = WifiDirectTransportAdapter(goDriver)
        val gcAdapter = WifiDirectTransportAdapter(gcDriver)

        val gcEvents = CopyOnWriteArrayList<TransportAdapterEvent>()
        gcAdapter.subscribeEvents(object : TransportAdapterEventListener {
            override fun onAdapterEvent(event: TransportAdapterEvent) {
                gcEvents.add(event)
            }
        })

        val goJob = async {
            goAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-eof"),
                    logicalLinkId = LogicalLinkId("ll-eof"),
                    targetNodeId = clientNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_OWNER,
                    parameters = mapOf("port" to port.toString())
                )
            )
        }
        delay(50)
        val gcJob = async {
            gcAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-eof"),
                    logicalLinkId = LogicalLinkId("ll-eof"),
                    targetNodeId = ownerNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_CLIENT,
                    parameters = mapOf("targetHost" to "127.0.0.1", "targetPort" to port.toString())
                )
            )
        }

        val goConn = goJob.await()
        val gcConn = gcJob.await()

        // Close server side
        goConn.close()

        // Client read detects EOF
        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            runBlocking { gcConn.receive() }
        }
        assertFalse(gcConn.isOpen)

        val hasLostEvent = gcEvents.any { it.eventType == TransportAdapterEventType.CONNECTION_LOST }
        assertTrue(hasLostEvent, "Expected CONNECTION_LOST event on client adapter")

        gcConn.close()
    }

    @Test
    fun `Wi-Fi Direct establishment times out on unreachable host`() = runBlocking {
        val adapter = WifiDirectTransportAdapter()

        val request = EstablishmentRequest(
            upgradeAttemptId = UpgradeAttemptId("up-tout"),
            logicalLinkId = LogicalLinkId("ll-tout"),
            targetNodeId = unreachableNodeId,
            transportType = TransportType.WIFI_DIRECT,
            assignedRole = TransportRole.GROUP_CLIENT,
            parameters = mapOf("targetHost" to "192.0.2.1", "targetPort" to "12345", "timeoutMs" to "200") // 192.0.2.0/24 TEST-NET-1 unroutable
        )

        assertThrows<Exception> {
            adapter.establish(request)
        }
    }

    @Test
    fun `Wi-Fi Direct serializes concurrent sends and receives without interleaving`() = runBlocking {
        val port = findAvailablePort()
        val goDriver = SocketWifiDirectPlatformDriver("127.0.0.1")
        val gcDriver = SocketWifiDirectPlatformDriver("127.0.0.1")

        val goAdapter = WifiDirectTransportAdapter(goDriver)
        val gcAdapter = WifiDirectTransportAdapter(gcDriver)

        val goJob = async {
            goAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-cnc"),
                    logicalLinkId = LogicalLinkId("ll-cnc"),
                    targetNodeId = clientNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_OWNER,
                    parameters = mapOf("port" to port.toString())
                )
            )
        }
        delay(50)
        val gcJob = async {
            gcAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-cnc"),
                    logicalLinkId = LogicalLinkId("ll-cnc"),
                    targetNodeId = ownerNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_CLIENT,
                    parameters = mapOf("targetHost" to "127.0.0.1", "targetPort" to port.toString())
                )
            )
        }

        val goConn = goJob.await()
        val gcConn = gcJob.await()

        val count = 100
        val senderJob = launch {
            for (i in 1..count) {
                gcConn.send("message-$i".encodeToByteArray())
            }
        }

        val receiverJob = launch {
            for (i in 1..count) {
                val bytes = goConn.receive()
                assertEquals("message-$i", bytes.decodeToString())
            }
        }

        senderJob.join()
        receiverJob.join()

        goConn.close()
        gcConn.close()
    }

    @Test
    fun `Wi-Fi Direct Group Owner listening on wildcard 0_0_0_0 accepts connection directed to host IP`() = runBlocking {
        val port = findAvailablePort()
        // Driver binds to wildcard 0.0.0.0 (WFD-02)
        val goDriver = SocketWifiDirectPlatformDriver(bindAddress = "0.0.0.0")
        val gcDriver = SocketWifiDirectPlatformDriver(bindAddress = "127.0.0.1")

        val goAdapter = WifiDirectTransportAdapter(goDriver)
        val gcAdapter = WifiDirectTransportAdapter(gcDriver)

        val goJob = async {
            goAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-wfd-0000"),
                    logicalLinkId = LogicalLinkId("ll-wfd-0000"),
                    targetNodeId = clientNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_OWNER,
                    parameters = mapOf("port" to port.toString())
                )
            )
        }
        delay(50)
        val gcJob = async {
            gcAdapter.establish(
                EstablishmentRequest(
                    upgradeAttemptId = UpgradeAttemptId("up-wfd-0000"),
                    logicalLinkId = LogicalLinkId("ll-wfd-0000"),
                    targetNodeId = ownerNodeId,
                    transportType = TransportType.WIFI_DIRECT,
                    assignedRole = TransportRole.GROUP_CLIENT,
                    parameters = mapOf("targetHost" to "127.0.0.1", "targetPort" to port.toString())
                )
            )
        }

        val goConn = goJob.await()
        val gcConn = gcJob.await()

        val testPayload = "Verified wildcard 0.0.0.0 binding".encodeToByteArray()
        gcConn.send(testPayload)
        val received = goConn.receive()
        assertArrayEquals(testPayload, received)

        goConn.close()
        gcConn.close()
    }
}

