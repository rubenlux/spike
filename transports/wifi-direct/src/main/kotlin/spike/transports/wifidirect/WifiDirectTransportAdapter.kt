package spike.transports.wifidirect

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import spike.hybrid.transport.contracts.EstablishmentRequest
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportAdapter
import spike.hybrid.transport.contracts.TransportAdapterEvent
import spike.hybrid.transport.contracts.TransportAdapterEventListener
import spike.hybrid.transport.contracts.TransportAdapterEventType
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType

/**
 * Concrete TransportAdapter for Wi-Fi Direct (SPEC-006 §74, §76).
 * Handles high-throughput physical connection establishment based on assigned roles (GROUP_OWNER vs GROUP_CLIENT),
 * byte transport, health monitoring, and asynchronous lifecycle events.
 * Does NOT implement binding cryptography, key derivation, or fallback logic (handled by HybridTransportCore).
 */
class WifiDirectTransportAdapter(
    val platformDriver: WifiDirectPlatformDriver = SocketWifiDirectPlatformDriver()
) : TransportAdapter {

    override val transportType: TransportType = TransportType.WIFI_DIRECT

    override val capabilities: TransportCapability = TransportCapability(
        transportType = TransportType.WIFI_DIRECT,
        protocolVersion = 1,
        roleCapabilities = setOf(TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT),
        maxFrameSize = WifiDirectPhysicalConnection.MAX_WIFI_DIRECT_FRAME_SIZE,
        estimatedThroughputClass = spike.hybrid.transport.domain.ThroughputClass.HIGH,
        energyCostClass = spike.hybrid.transport.domain.EnergyCostClass.HIGH,
        setupLatencyClass = spike.hybrid.transport.domain.SetupLatencyClass.HIGH,
        supportsControlPlane = false,
        supportsDataPlane = true,
        supportsBidirectionalTraffic = true,
        supportsPersistentConnection = true,
        adapterCapabilities = mapOf("frequencyMhz" to "5000", "channelWidth" to "80")
    )

    private val activeConnections = ConcurrentHashMap<String, WifiDirectPhysicalConnection>()
    private val listeners = CopyOnWriteArrayList<TransportAdapterEventListener>()

    override suspend fun establish(request: EstablishmentRequest): PhysicalTransportConnection {
        if (request.transportType != TransportType.WIFI_DIRECT) {
            throw HybridTransportError.CapabilityError.NoCompatibleTransport(
                "WifiDirectTransportAdapter cannot establish transport of type ${request.transportType}"
            )
        }

        val timeoutMs = request.parameters["timeoutMs"]?.toLongOrNull() ?: 15_000L
        val isGroupOwner = request.assignedRole == TransportRole.GROUP_OWNER ||
            request.assignedRole == TransportRole.INITIATOR

        emitEvent(
            TransportAdapterEventType.ESTABLISHMENT_STARTED,
            assignedRole = request.assignedRole,
            metadata = mapOf("targetNodeId" to request.targetNodeId.value)
        )

        emitEvent(
            TransportAdapterEventType.ROLE_ASSIGNED,
            assignedRole = request.assignedRole
        )

        val socket: Socket = try {
            withTimeout(timeoutMs) {
                if (isGroupOwner) {
                    establishAsGroupOwner(request, timeoutMs)
                } else {
                    establishAsGroupClient(request, timeoutMs)
                }
            }
        } catch (e: TimeoutCancellationException) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                assignedRole = request.assignedRole,
                errorMessage = "Wi-Fi Direct establishment timed out after ${timeoutMs}ms"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                "Wi-Fi Direct connection establishment timed out after ${timeoutMs}ms"
            )
        } catch (e: Exception) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                assignedRole = request.assignedRole,
                errorMessage = "Wi-Fi Direct establishment failed: ${e.message}"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Wi-Fi Direct establishment failed: ${e.message}"
            )
        }

        val connectionId = "wfd-conn-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val physicalLinkId = PhysicalLinkId("phy-${request.transportType.name.lowercase()}-${request.upgradeAttemptId.value}")

        val connection = WifiDirectPhysicalConnection(
            connectionId = connectionId,
            physicalLinkId = physicalLinkId,
            localRole = request.assignedRole,
            socket = socket,
            eventDispatcher = { event ->
                activeConnections.remove(connectionId)
                notifyListeners(event)
            }
        )

        activeConnections[connectionId] = connection

        emitEvent(
            TransportAdapterEventType.PHYSICAL_CONNECTED,
            transportReference = connection.transportReference,
            assignedRole = request.assignedRole
        )

        return connection
    }

    private suspend fun establishAsGroupOwner(request: EstablishmentRequest, timeoutMs: Long): Socket = withContext(Dispatchers.IO) {
        val preferredPort = request.parameters["port"]?.toIntOrNull() ?: 0
        val groupInfo = platformDriver.createGroup(
            WifiDirectGroupConfig(preferredPort = preferredPort)
        )

        val serverSocket = if (platformDriver is SocketWifiDirectPlatformDriver) {
            platformDriver.getServerSocket() ?: throw IllegalStateException("ServerSocket not initialized")
        } else {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress("0.0.0.0", groupInfo.groupOwnerPort))
            server
        }

        serverSocket.soTimeout = timeoutMs.toInt()
        serverSocket.accept()
    }

    private suspend fun establishAsGroupClient(request: EstablishmentRequest, timeoutMs: Long): Socket = withContext(Dispatchers.IO) {
        val targetHost = request.parameters["targetHost"]
            ?: request.parameters["groupOwnerAddress"]
            ?: "127.0.0.1"
        val targetPort = request.parameters["targetPort"]?.toIntOrNull()
            ?: request.parameters["groupOwnerPort"]?.toIntOrNull()
            ?: 8988

        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(targetHost, targetPort), timeoutMs.toInt())
        socket
    }

    override suspend fun accept(request: EstablishmentRequest): PhysicalTransportConnection {
        return establish(request.copy(assignedRole = TransportRole.GROUP_OWNER))
    }

    override suspend fun openChannel(reference: String): PhysicalTransportConnection {
        val clean = reference.removePrefix("wifidirect://")
        val parts = clean.split(":")
        val host = parts.getOrNull(0) ?: "127.0.0.1"
        val port = parts.getOrNull(1)?.toIntOrNull() ?: 8988

        return establish(
            EstablishmentRequest(
                upgradeAttemptId = spike.hybrid.transport.domain.UpgradeAttemptId("up-wfd-direct"),
                logicalLinkId = spike.hybrid.transport.domain.LogicalLinkId("ll-wfd-direct"),
                targetNodeId = spike.identity.domain.NodeId("node-$host"),
                transportType = TransportType.WIFI_DIRECT,
                assignedRole = TransportRole.GROUP_CLIENT,
                parameters = mapOf("targetHost" to host, "targetPort" to port.toString())
            )
        )
    }

    override suspend fun send(connection: PhysicalTransportConnection, data: ByteArray) {
        val wfdConn = validateConnection(connection)
        wfdConn.send(data)
    }

    override suspend fun receive(connection: PhysicalTransportConnection): ByteArray {
        val wfdConn = validateConnection(connection)
        return wfdConn.receive()
    }

    override fun getHealth(connection: PhysicalTransportConnection): TransportHealthSnapshot? {
        val wfdConn = validateConnection(connection)
        return wfdConn.getHealth()
    }

    override fun close(connection: PhysicalTransportConnection) {
        val wfdConn = validateConnection(connection)
        activeConnections.remove(wfdConn.connectionId)
        wfdConn.close()
    }

    override fun subscribeEvents(listener: TransportAdapterEventListener) {
        listeners.add(listener)
    }

    private fun validateConnection(conn: PhysicalTransportConnection): WifiDirectPhysicalConnection {
        if (conn !is WifiDirectPhysicalConnection) {
            throw IllegalArgumentException("Expected WifiDirectPhysicalConnection, got ${conn::class.simpleName}")
        }
        return conn
    }

    private fun emitEvent(
        eventType: TransportAdapterEventType,
        transportReference: String? = null,
        assignedRole: TransportRole? = null,
        errorMessage: String? = null,
        metadata: Map<String, String> = emptyMap()
    ) {
        val event = TransportAdapterEvent(
            eventType = eventType,
            transportType = TransportType.WIFI_DIRECT,
            transportReference = transportReference,
            assignedRole = assignedRole,
            errorMessage = errorMessage,
            metadata = metadata
        )
        notifyListeners(event)
    }

    private fun notifyListeners(event: TransportAdapterEvent) {
        for (listener in listeners) {
            try {
                listener.onAdapterEvent(event)
            } catch (_: Exception) {}
        }
    }
}
