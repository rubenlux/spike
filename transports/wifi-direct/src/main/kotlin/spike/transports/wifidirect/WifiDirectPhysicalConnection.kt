package spike.transports.wifidirect

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportAdapterEvent
import spike.hybrid.transport.contracts.TransportAdapterEventType
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType

/**
 * Concrete PhysicalTransportConnection implementation for Wi-Fi Direct (SPEC-006 §74, §76).
 * Backed by a high-throughput bidirectional byte stream with length-delimited framing (4-byte length prefix).
 * Enforces serialized reads and writes, frame bounds checking (up to 65535 bytes), and clean resource teardown.
 */
class WifiDirectPhysicalConnection(
    override val connectionId: String,
    override val physicalLinkId: PhysicalLinkId,
    val localRole: TransportRole,
    private val socket: Socket? = null,
    private val customInput: InputStream? = null,
    private val customOutput: OutputStream? = null,
    override val transportReference: String = socket?.let { "wifidirect://${it.inetAddress?.hostAddress ?: "127.0.0.1"}:${it.port}" } ?: "wifidirect://custom",
    private val eventDispatcher: (TransportAdapterEvent) -> Unit = {}
) : PhysicalTransportConnection {

    companion object {
        const val MAX_WIFI_DIRECT_FRAME_SIZE: Int = 65535
    }

    override val transportType: TransportType = TransportType.WIFI_DIRECT

    private val closed = AtomicBoolean(false)
    override val isOpen: Boolean
        get() = !closed.get() && (socket == null || (socket.isConnected && !socket.isClosed && !socket.isInputShutdown && !socket.isOutputShutdown))

    private val inputStream = socket?.getInputStream() ?: customInput
        ?: throw IllegalArgumentException("Either socket or customInput must be provided")
    private val outputStream = socket?.getOutputStream() ?: customOutput
        ?: throw IllegalArgumentException("Either socket or customOutput must be provided")

    private val dataIn = DataInputStream(inputStream)
    private val dataOut = DataOutputStream(outputStream)

    // Concurrency control: separate Mutex for read and write prevents interleaved streams
    private val readMutex = Mutex()
    private val writeMutex = Mutex()

    // Isolated coroutine scope for connection-specific background work, cancelled on close
    val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Telemetry
    private val bytesSent = AtomicLong(0L)
    private val bytesReceived = AtomicLong(0L)
    private val packetsSent = AtomicLong(0L)
    private val packetsReceived = AtomicLong(0L)
    private val connectedAt = System.currentTimeMillis()
    private var lastActivityAt = connectedAt

    override suspend fun send(data: ByteArray): Unit = withContext(Dispatchers.IO) {
        if (!isOpen) {
            throw IllegalStateException("WifiDirectPhysicalConnection $connectionId is closed")
        }
        if (data.size > MAX_WIFI_DIRECT_FRAME_SIZE) {
            throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                "Payload size ${data.size} exceeds maximum Wi-Fi Direct frame limit ($MAX_WIFI_DIRECT_FRAME_SIZE bytes)"
            )
        }

        writeMutex.withLock {
            if (!isOpen) {
                throw IllegalStateException("WifiDirectPhysicalConnection $connectionId was closed before write")
            }
            try {
                dataOut.writeInt(data.size)
                dataOut.write(data)
                dataOut.flush()

                bytesSent.addAndGet(data.size.toLong())
                packetsSent.incrementAndGet()
                lastActivityAt = System.currentTimeMillis()
            } catch (e: Exception) {
                closeInternal("Write failed: ${e.message}")
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "Wi-Fi Direct send failed on connection $connectionId: ${e.message}"
                )
            }
        }
    }

    override suspend fun receive(): ByteArray = withContext(Dispatchers.IO) {
        if (!isOpen) {
            throw IllegalStateException("WifiDirectPhysicalConnection $connectionId is closed")
        }

        readMutex.withLock {
            if (!isOpen) {
                throw IllegalStateException("WifiDirectPhysicalConnection $connectionId was closed before read")
            }
            try {
                val length = dataIn.readInt()
                if (length < 0 || length > MAX_WIFI_DIRECT_FRAME_SIZE) {
                    throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                        "Invalid Wi-Fi Direct frame length received: $length (max: $MAX_WIFI_DIRECT_FRAME_SIZE)"
                    )
                }
                val buffer = ByteArray(length)
                dataIn.readFully(buffer)

                bytesReceived.addAndGet(length.toLong())
                packetsReceived.incrementAndGet()
                lastActivityAt = System.currentTimeMillis()
                buffer
            } catch (e: EOFException) {
                closeInternal("Remote peer disconnected")
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "Wi-Fi Direct connection $connectionId closed by remote peer (EOF)"
                )
            } catch (e: Exception) {
                if (e is HybridTransportError) throw e
                closeInternal("Read failed: ${e.message}")
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "Wi-Fi Direct receive failed on connection $connectionId: ${e.message}"
                )
            }
        }
    }

    override fun getHealth(): TransportHealthSnapshot {
        val now = System.currentTimeMillis()
        val durationSec = maxOf(1L, (now - connectedAt) / 1000)
        val throughput = (bytesSent.get() + bytesReceived.get()) / durationSec

        return TransportHealthSnapshot(
            transportType = TransportType.WIFI_DIRECT,
            physicalLinkId = physicalLinkId,
            observedAt = now,
            state = spike.hybrid.transport.domain.HealthState.HEALTHY,
            latencyEstimateMs = 12L,
            throughputEstimateBytesPerSec = throughput,
            errorRateEstimate = 0.0,
            recentFailures = 0,
            lastSuccessfulActivityAt = lastActivityAt,
            energyCostClass = spike.hybrid.transport.domain.EnergyCostClass.HIGH,
            adapterSignals = mapOf("linkSpeedMbps" to "150")
        )
    }

    override fun close() {
        closeInternal("Explicit close requested")
    }

    private fun closeInternal(reason: String) {
        if (closed.compareAndSet(false, true)) {
            try {
                socket?.close()
                inputStream.close()
                outputStream.close()
            } catch (_: Exception) {}
            connectionScope.cancel()
            eventDispatcher(
                TransportAdapterEvent(
                    eventType = TransportAdapterEventType.CONNECTION_LOST,
                    transportType = TransportType.WIFI_DIRECT,
                    transportReference = transportReference,
                    assignedRole = localRole,
                    errorMessage = reason
                )
            )
        }
    }
}
