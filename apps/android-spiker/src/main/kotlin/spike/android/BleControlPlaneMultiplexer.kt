package spike.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportType
import spike.transports.ble.BleChannel
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Control plane frame multiplexer over a single physical [BleChannel] (DEF-SEC-03).
 *
 * Guarantees:
 * - Exactly one coroutine calls [BleChannel.read] for the shared channel.
 * - Streams are strictly partitioned via a 1-byte physical header ([STREAM_WIFI_CONFIG], [STREAM_ACTIVATION], [STREAM_SAS]).
 * - Consumers receive the exact original [SecureRecord] bytes without alterations or stream headers.
 * - Thread-safe serialized writes preventing frame corruption.
 * - Bounded buffering with backpressure and graceful teardown/cancellation.
 * - Terminal state (DEF-SEC-03): when the single reader terminates for ANY reason (read failure, remote closure,
 *   scope cancellation, explicit [close]) the multiplexer becomes permanently non-operational: [isOpen] is false,
 *   every pending/future [receive] fails with the termination cause and every later [send] fails. Logical
 *   termination is independent from the physical link: it never closes the underlying [BleChannel] by itself;
 *   releasing the physical channel remains an explicit [close] decision of the owner.
 */
class BleControlPlaneMultiplexer(
    val channel: BleChannel,
    private val scope: CoroutineScope,
    private val onLog: ((String) -> Unit)? = null
) {
    companion object {
        const val STREAM_WIFI_CONFIG: Byte = 0x01
        const val STREAM_ACTIVATION: Byte = 0x02
        const val STREAM_SAS: Byte = 0x03

        const val DEFAULT_STREAM_BUFFER_CAPACITY: Int = 16
    }

    val channelId: String get() = channel.channelId
    val remoteAddress: String get() = channel.remoteAddress
    val isOpen: Boolean get() = channel.isOpen && !isClosed.get()

    /** Logical terminal state of the multiplexer (set once; never reverted). */
    private val isClosed = AtomicBoolean(false)
    /** Ensures the physical [channel] is closed at most once, independently from the logical terminal state. */
    private val channelCloseRequested = AtomicBoolean(false)
    private val writeMutex = Mutex()

    private val streamChannels = mapOf(
        STREAM_WIFI_CONFIG to Channel<ByteArray>(capacity = DEFAULT_STREAM_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.SUSPEND),
        STREAM_ACTIVATION to Channel<ByteArray>(capacity = DEFAULT_STREAM_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.SUSPEND),
        STREAM_SAS to Channel<ByteArray>(capacity = DEFAULT_STREAM_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.SUSPEND)
    )

    private val readerJob: Job = scope.launch(Dispatchers.IO) {
        readerLoop()
    }

    init {
        // Guarantees the terminal state even when the reader coroutine never starts (e.g. scope already cancelled).
        readerJob.invokeOnCompletion {
            terminate(IOException("BleControlPlaneMultiplexer reader terminated"))
        }
    }

    private suspend fun readerLoop() {
        var terminationCause: Throwable = IOException("BleControlPlaneMultiplexer reader terminated")
        try {
            while (channel.isOpen && !isClosed.get() && scope.isActive) {
                val frame = try {
                    channel.read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isClosed.get()) break
                    onLog?.invoke("[BleMultiplexer] BleChannel read failed: ${e.message}")
                    terminationCause = IOException("BleControlPlaneMultiplexer reader terminated: BleChannel read failed: ${e.message}", e)
                    break
                }

                if (frame.isEmpty()) {
                    if (!channel.isOpen) break
                    continue
                }

                if (frame.size < 2) {
                    onLog?.invoke("[BleMultiplexer] Dropping malformed frame: size ${frame.size} < 2 bytes")
                    continue
                }

                val streamId = frame[0]
                val payload = frame.copyOfRange(1, frame.size)

                val targetChannel = streamChannels[streamId]
                if (targetChannel == null) {
                    onLog?.invoke("[BleMultiplexer] [SECURITY WARNING] Unknown streamId: 0x%02x. Dropping packet.".format(streamId))
                    continue
                }

                try {
                    targetChannel.send(payload)
                } catch (e: Exception) {
                    if (isClosed.get()) break
                    onLog?.invoke("[BleMultiplexer] Stream channel 0x%02x closed: ${e.message}".format(streamId))
                    terminationCause = IOException("BleControlPlaneMultiplexer reader terminated: stream 0x%02x closed: ${e.message}".format(streamId), e)
                    break
                }
            }
        } catch (e: CancellationException) {
            terminationCause = IOException("BleControlPlaneMultiplexer reader cancelled", e)
            throw e
        } finally {
            terminate(terminationCause)
        }
    }

    /**
     * Moves the multiplexer to its terminal state and notifies every receiver with [cause].
     * Idempotent. Does NOT close the physical [channel] (see [close]).
     */
    private fun terminate(cause: Throwable) {
        isClosed.set(true)
        closeStreams(cause)
    }

    /**
     * Serializes and transmits a payload tagged with [streamId].
     */
    suspend fun send(streamId: Byte, payload: ByteArray) {
        if (!isOpen) {
            throw IOException("BleControlPlaneMultiplexer is closed; cannot send on stream 0x%02x".format(streamId))
        }
        val taggedFrame = ByteArray(1 + payload.size)
        taggedFrame[0] = streamId
        System.arraycopy(payload, 0, taggedFrame, 1, payload.size)

        writeMutex.withLock {
            if (!isOpen) {
                throw IOException("BleControlPlaneMultiplexer was closed before write on stream 0x%02x".format(streamId))
            }
            channel.write(taggedFrame)
        }
    }

    /**
     * Receives the next payload from the specified [streamId].
     * The payload is stripped of the stream identifier and delivered intact.
     */
    suspend fun receive(streamId: Byte, timeoutMs: Long? = null): ByteArray {
        val targetChannel = streamChannels[streamId]
            ?: throw IllegalArgumentException("Unknown stream ID: 0x%02x".format(streamId))

        return if (timeoutMs != null) {
            withTimeout(timeoutMs) {
                targetChannel.receive()
            }
        } else {
            targetChannel.receive()
        }
    }

    /**
     * Creates a [PhysicalTransportConnection] view for the [STREAM_ACTIVATION] stream,
     * suitable for registration with HybridTransportOrchestrator (SPEC-006 §44).
     */
    fun createPhysicalTransportConnection(physicalLinkId: PhysicalLinkId): PhysicalTransportConnection {
        return object : PhysicalTransportConnection {
            override val physicalLinkId: PhysicalLinkId = physicalLinkId
            override val connectionId: String = channel.channelId
            override val transportType: TransportType = TransportType.BLE
            override val transportReference: String? = channel.remoteAddress
            override val isOpen: Boolean get() = this@BleControlPlaneMultiplexer.isOpen

            override suspend fun send(data: ByteArray) {
                this@BleControlPlaneMultiplexer.send(STREAM_ACTIVATION, data)
            }

            override suspend fun receive(): ByteArray {
                return this@BleControlPlaneMultiplexer.receive(STREAM_ACTIVATION)
            }

            override fun getHealth(): TransportHealthSnapshot? {
                val rssi = channel.getRssi() ?: return null
                return TransportHealthSnapshot(
                    transportType = TransportType.BLE,
                    physicalLinkId = physicalLinkId,
                    adapterSignals = mapOf("rssi" to rssi.toString())
                )
            }

            override fun close() {
                // Closing this logical view does not close the shared physical BLE channel
            }
        }
    }

    /**
     * Closes the multiplexer, cancels the background reader, and closes all stream channels.
     *
     * The logical close (terminal state) and the physical close are independent: when
     * [closeUnderlyingChannel] is true the physical [BleChannel] is closed exactly once, even if the
     * multiplexer already reached its terminal state earlier (reader failure or a previous logical-only close).
     */
    fun close(closeUnderlyingChannel: Boolean = true) {
        if (isClosed.compareAndSet(false, true)) {
            readerJob.cancel()
            closeStreams(IOException("BleControlPlaneMultiplexer closed explicitly"))
        }
        if (closeUnderlyingChannel && channelCloseRequested.compareAndSet(false, true)) {
            try {
                channel.close()
            } catch (e: Exception) {
                onLog?.invoke("[BleMultiplexer] Failed to close underlying BleChannel: ${e.message}")
            }
        }
    }

    private fun closeStreams(cause: Throwable) {
        for (ch in streamChannels.values) {
            try {
                ch.close(cause)
            } catch (_: Exception) {}
        }
    }
}
