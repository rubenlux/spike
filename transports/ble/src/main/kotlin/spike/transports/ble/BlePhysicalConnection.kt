package spike.transports.ble

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportAdapterEvent
import spike.hybrid.transport.contracts.TransportAdapterEventType
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportType

/**
 * Concrete PhysicalTransportConnection implementation for Bluetooth Low Energy (SPEC-006 §74, §75).
 * Enforces serialized reads and writes, frame limits, health tracking, and leak-free resource teardown.
 */
class BlePhysicalConnection(
    override val connectionId: String,
    override val physicalLinkId: PhysicalLinkId,
    private val channel: BleChannel,
    private val eventDispatcher: (TransportAdapterEvent) -> Unit
) : PhysicalTransportConnection {

    companion object {
        const val MAX_BLE_FRAME_SIZE: Int = 4096
        const val DEGRADED_RSSI_THRESHOLD: Int = -85
    }

    override val transportType: TransportType = TransportType.BLE
    override val transportReference: String = "ble://${channel.remoteAddress}/${channel.channelId}"

    private val closed = AtomicBoolean(false)
    override val isOpen: Boolean
        get() = !closed.get() && channel.isOpen

    // Concurrency control: separate Mutex for read and write guarantees no interleaving
    private val readMutex = Mutex()
    private val writeMutex = Mutex()

    // Isolated coroutine scope for connection-specific background work, cancelled on close
    val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Health and throughput telemetry
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val packetsSent = AtomicLong(0L)
    private val packetsReceived = AtomicLong(0L)
    private val connectedAt = System.currentTimeMillis()
    private var lastActivityAt = connectedAt

    override suspend fun send(data: ByteArray) {
        if (!isOpen) {
            throw IllegalStateException("BlePhysicalConnection $connectionId is closed")
        }
        if (data.size > MAX_BLE_FRAME_SIZE) {
            throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                "Payload size ${data.size} exceeds maximum BLE frame limit ($MAX_BLE_FRAME_SIZE bytes)"
            )
        }

        writeMutex.withLock {
            if (!isOpen) {
                throw IllegalStateException("BlePhysicalConnection $connectionId was closed before write")
            }
            try {
                channel.write(data)
                bytesSent.addAndGet(data.size.toLong())
                packetsSent.incrementAndGet()
                lastActivityAt = System.currentTimeMillis()
            } catch (e: Exception) {
                closeInternal("Write failed: ${e.message}")
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "BLE send failed on connection $connectionId: ${e.message}"
                )
            }
        }
    }

    override suspend fun receive(): ByteArray {
        if (!isOpen) {
            throw IllegalStateException("BlePhysicalConnection $connectionId is closed")
        }

        return readMutex.withLock {
            if (!isOpen) {
                throw IllegalStateException("BlePhysicalConnection $connectionId was closed before read")
            }
            try {
                val data = channel.read()
                if (data.isEmpty() && !channel.isOpen) {
                    closeInternal("Remote peer disconnected")
                    throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                        "BLE connection $connectionId closed by remote peer"
                    )
                }
                bytesReceived.addAndGet(data.size.toLong())
                packetsReceived.incrementAndGet()
                lastActivityAt = System.currentTimeMillis()
                data
            } catch (e: Exception) {
                if (e is HybridTransportError) throw e
                closeInternal("Read failed: ${e.message}")
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "BLE receive failed on connection $connectionId: ${e.message}"
                )
            }
        }
    }

    override fun getHealth(): TransportHealthSnapshot {
        val rssi = channel.getRssi() ?: -60
        val now = System.currentTimeMillis()
        val durationSec = maxOf(1L, (now - connectedAt) / 1000)
        val throughput = ((bytesSent.get() + bytesReceived.get())) / durationSec
        val isDegraded = rssi <= DEGRADED_RSSI_THRESHOLD

        return TransportHealthSnapshot(
            transportType = TransportType.BLE,
            physicalLinkId = physicalLinkId,
            observedAt = now,
            state = if (isDegraded) spike.hybrid.transport.domain.HealthState.DEGRADED else spike.hybrid.transport.domain.HealthState.HEALTHY,
            latencyEstimateMs = 45L,
            throughputEstimateBytesPerSec = throughput,
            errorRateEstimate = 0.0,
            recentFailures = 0,
            lastSuccessfulActivityAt = lastActivityAt,
            energyCostClass = spike.hybrid.transport.domain.EnergyCostClass.LOW,
            adapterSignals = mapOf("rssiDbm" to rssi.toString())
        )
    }

    override fun close() {
        closeInternal("Explicit close requested")
    }

    private fun closeInternal(reason: String) {
        if (closed.compareAndSet(false, true)) {
            try {
                channel.close()
            } catch (_: Exception) {}
            connectionScope.cancel()
            eventDispatcher(
                TransportAdapterEvent(
                    eventType = TransportAdapterEventType.CONNECTION_LOST,
                    transportType = TransportType.BLE,
                    transportReference = transportReference,
                    errorMessage = reason
                )
            )
        }
    }
}
