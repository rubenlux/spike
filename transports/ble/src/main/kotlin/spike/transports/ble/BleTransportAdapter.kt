package spike.transports.ble

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.TimeoutCancellationException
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
 * Concrete TransportAdapter for Bluetooth Low Energy (SPEC-006 §74, §75).
 * Responsible for control transport establishment, byte transport, health signals, and event emission.
 * Does NOT implement binding cryptography, key derivation, or fallback logic (handled by HybridTransportCore).
 */
class BleTransportAdapter(
    val driver: BlePlatformDriver
) : TransportAdapter {

    override val transportType: TransportType = TransportType.BLE

    override val capabilities: TransportCapability = TransportCapability(
        transportType = TransportType.BLE,
        protocolVersion = 1,
        roleCapabilities = setOf(TransportRole.INITIATOR, TransportRole.ACCEPTOR),
        maxFrameSize = BlePhysicalConnection.MAX_BLE_FRAME_SIZE,
        estimatedThroughputClass = spike.hybrid.transport.domain.ThroughputClass.LOW,
        energyCostClass = spike.hybrid.transport.domain.EnergyCostClass.LOW,
        setupLatencyClass = spike.hybrid.transport.domain.SetupLatencyClass.LOW,
        supportsControlPlane = true,
        supportsDataPlane = false,
        supportsBidirectionalTraffic = true,
        supportsPersistentConnection = true,
        adapterCapabilities = mapOf("l2capSupported" to "true", "maxMtu" to "512")
    )

    private val activeConnections = ConcurrentHashMap<String, BlePhysicalConnection>()
    private val listeners = CopyOnWriteArrayList<TransportAdapterEventListener>()

    override suspend fun establish(request: EstablishmentRequest): PhysicalTransportConnection {
        if (request.transportType != TransportType.BLE) {
            throw HybridTransportError.CapabilityError.NoCompatibleTransport(
                "BleTransportAdapter cannot establish transport of type ${request.transportType}"
            )
        }

        val targetAddress = request.parameters["targetAddress"]
            ?: request.parameters["bleAddress"]
            ?: request.targetNodeId.value

        val timeoutMs = request.parameters["timeoutMs"]?.toLongOrNull() ?: 15_000L

        emitEvent(
            TransportAdapterEventType.ESTABLISHMENT_STARTED,
            transportReference = targetAddress,
            metadata = mapOf("targetNodeId" to request.targetNodeId.value)
        )

        val channel = try {
            withTimeout(timeoutMs) {
                driver.connectChannel(targetAddress, timeoutMs)
            }
        } catch (e: TimeoutCancellationException) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                transportReference = targetAddress,
                errorMessage = "BLE establishment timed out after ${timeoutMs}ms"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                "BLE connection to $targetAddress timed out after ${timeoutMs}ms"
            )
        } catch (e: Exception) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                transportReference = targetAddress,
                errorMessage = "BLE establishment failed: ${e.message}"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to connect BLE channel to $targetAddress: ${e.message}"
            )
        }

        val connectionId = "ble-conn-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val physicalLinkId = PhysicalLinkId("phy-ble-${request.logicalLinkId.value}")

        emitEvent(
            TransportAdapterEventType.ROLE_ASSIGNED,
            transportReference = channel.remoteAddress,
            assignedRole = request.assignedRole
        )

        val connection = BlePhysicalConnection(
            connectionId = connectionId,
            physicalLinkId = physicalLinkId,
            channel = channel,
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

    override suspend fun accept(request: EstablishmentRequest): PhysicalTransportConnection {
        val serviceUuid = request.parameters["serviceUuid"] ?: "0000fee0-0000-1000-8000-00805f9b34fb"
        val timeoutMs = request.parameters["timeoutMs"]?.toLongOrNull() ?: 15_000L

        emitEvent(
            TransportAdapterEventType.ESTABLISHMENT_STARTED,
            transportReference = serviceUuid
        )

        val server = try {
            driver.startServer(serviceUuid)
        } catch (e: Exception) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                errorMessage = "Failed to start BLE server: ${e.message}"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to start BLE server for $serviceUuid: ${e.message}"
            )
        }

        val channel = try {
            withTimeout(timeoutMs) {
                server.accept(timeoutMs)
            }
        } catch (e: TimeoutCancellationException) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                errorMessage = "BLE accept timed out"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                "BLE accept timed out after ${timeoutMs}ms"
            )
        } catch (e: Exception) {
            emitEvent(
                TransportAdapterEventType.CONNECTION_FAILED,
                errorMessage = "BLE accept failed: ${e.message}"
            )
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "BLE accept failed: ${e.message}"
            )
        }

        val connectionId = "ble-srv-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val physicalLinkId = PhysicalLinkId("phy-ble-srv-${request.logicalLinkId.value}")

        val connection = BlePhysicalConnection(
            connectionId = connectionId,
            physicalLinkId = physicalLinkId,
            channel = channel,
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

    override suspend fun openChannel(reference: String): PhysicalTransportConnection {
        val cleanRef = reference.removePrefix("ble://")
        val parts = cleanRef.split("/")
        val targetAddress = parts.firstOrNull()
            ?: throw IllegalArgumentException("Invalid BLE reference: $reference")

        return establish(
            EstablishmentRequest(
                upgradeAttemptId = spike.hybrid.transport.domain.UpgradeAttemptId("up-direct"),
                logicalLinkId = spike.hybrid.transport.domain.LogicalLinkId("ll-direct"),
                targetNodeId = spike.identity.domain.NodeId("node-$targetAddress"),
                transportType = TransportType.BLE,
                assignedRole = TransportRole.INITIATOR,
                parameters = mapOf("targetAddress" to targetAddress)
            )
        )
    }

    override suspend fun send(connection: PhysicalTransportConnection, data: ByteArray) {
        val bleConn = validateConnection(connection)
        bleConn.send(data)
    }

    override suspend fun receive(connection: PhysicalTransportConnection): ByteArray {
        val bleConn = validateConnection(connection)
        return bleConn.receive()
    }

    override fun getHealth(connection: PhysicalTransportConnection): TransportHealthSnapshot? {
        val bleConn = validateConnection(connection)
        return bleConn.getHealth()
    }

    override fun close(connection: PhysicalTransportConnection) {
        val bleConn = validateConnection(connection)
        activeConnections.remove(bleConn.connectionId)
        bleConn.close()
    }

    override fun subscribeEvents(listener: TransportAdapterEventListener) {
        listeners.add(listener)
    }

    private fun validateConnection(conn: PhysicalTransportConnection): BlePhysicalConnection {
        if (conn !is BlePhysicalConnection) {
            throw IllegalArgumentException("Expected BlePhysicalConnection, got ${conn::class.simpleName}")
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
            transportType = TransportType.BLE,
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
