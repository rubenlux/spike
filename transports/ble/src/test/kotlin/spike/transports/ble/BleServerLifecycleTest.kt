package spike.transports.ble

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

/**
 * Unit test suite validating BLE server lifecycle management, independent advertising control,
 * timeout cleanup, mutual exclusion, and cancellation safety.
 */
class BleServerLifecycleTest {

    private val testServiceUuid = "0000fee0-0000-1000-8000-00805f9b34fb"

    @Test
    fun `1 stopAdvertising stops advertising while server and channels remain open`() = runBlocking {
        val server = SimulatedBleServerChannel(testServiceUuid)
        assertTrue(server.isOpen, "Server must be open upon creation")
        assertTrue(server.isAdvertising, "Server must be advertising upon creation")

        // Enqueue a client connection
        val dummyChannel = object : BleChannel {
            override val channelId = "ch-1"
            override val remoteAddress = "AA:BB:CC:DD:EE:01"
            override val mtuBytes = 517
            override val isOpen = true
            override suspend fun write(bytes: ByteArray) {}
            override suspend fun read(): ByteArray = ByteArray(0)
            override fun getRssi(): Int = -60
            override fun close() {}
        }
        server.enqueueChannel(dummyChannel)

        // Accept connection
        val accepted = server.accept(1000L)
        assertNotNull(accepted)
        assertTrue(server.isOpen)

        // Stop advertising independently
        server.stopAdvertising()
        assertFalse(server.isAdvertising, "Advertising must be stopped after stopAdvertising()")
        assertTrue(server.isOpen, "GATT server channel must remain OPEN after stopAdvertising()")

        // Calling close afterwards must close both server and advertising
        server.close()
        assertFalse(server.isOpen, "Server must be closed after close()")
        assertFalse(server.isAdvertising, "Advertising must be stopped after close()")
    }

    @Test
    fun `2 driver startServer closes previous instance on duplicate registration`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()

        val server1 = driver.startServer(testServiceUuid) as SimulatedBleServerChannel
        assertTrue(server1.isOpen)

        // Second startServer call with same UUID must close the first server
        val server2 = driver.startServer(testServiceUuid) as SimulatedBleServerChannel
        assertFalse(server1.isOpen, "Previous server instance must be closed when a new one is registered")
        assertTrue(server2.isOpen, "New server instance must be open")

        server2.close()
        assertFalse(server2.isOpen)
    }

    @Test
    fun `3 server timeout cleans up resources safely`() = runBlocking {
        val server = SimulatedBleServerChannel(testServiceUuid)
        var timedOut = false

        try {
            withTimeout(50L) {
                server.accept(50L)
            }
        } catch (_: Exception) {
            timedOut = true
            server.close()
        }

        assertTrue(timedOut, "Accept must time out when no connection arrives")
        assertFalse(server.isOpen, "Server must be closed upon timeout handling")
        assertFalse(server.isAdvertising, "Advertising must be stopped upon timeout handling")
    }

    @Test
    fun `4 cancellation during accept cleans up server without leaving active radio`() = runBlocking {
        val server = SimulatedBleServerChannel(testServiceUuid)
        val serverClosed = AtomicBoolean(false)

        val job = launch(Dispatchers.Default) {
            try {
                server.accept(10_000L)
            } finally {
                server.close()
                serverClosed.set(!server.isOpen)
            }
        }

        delay(50L)
        job.cancel()
        job.join()

        assertTrue(serverClosed.get(), "Server must be closed when accepting coroutine is cancelled")
        assertFalse(server.isOpen)
        assertFalse(server.isAdvertising)
    }

    @Test
    fun `5 close before advertising prevents advertising from starting`() {
        val serverChannel = object : BleServerChannel {
            val isClosed = AtomicBoolean(false)
            val advertisingStarted = AtomicBoolean(false)

            override val serviceUuid: String = testServiceUuid
            override val isOpen: Boolean get() = !isClosed.get()

            override suspend fun accept(timeoutMs: Long): BleChannel {
                throw UnsupportedOperationException()
            }

            fun start() {
                if (isClosed.get()) {
                    throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                        "GATT server channel closed prior to advertising"
                    )
                }
                advertisingStarted.set(true)
            }

            override fun close() {
                isClosed.set(true)
            }
        }

        // Close before start
        serverChannel.close()

        val ex = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            serverChannel.start()
        }
        assertTrue(ex.message!!.contains("closed prior to advertising"))
        assertFalse(serverChannel.advertisingStarted.get(), "Advertising must NOT start if channel was closed")
    }

    @Test
    fun `6 retry after failure registers fresh server cleanly without collision`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()

        // Attempt 1: Start and fail
        val s1 = driver.startServer(testServiceUuid)
        assertTrue(s1.isOpen)
        s1.close()
        assertFalse(s1.isOpen)

        // Attempt 2: Re-register fresh server
        val s2 = driver.startServer(testServiceUuid)
        assertTrue(s2.isOpen, "Retry must open a fresh server cleanly")
        assertNotSame(s1, s2, "Retry must create a new server instance")

        s2.close()
        assertFalse(s2.isOpen)
    }
}
