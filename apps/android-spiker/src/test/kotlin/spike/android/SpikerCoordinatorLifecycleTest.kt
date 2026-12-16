package spike.android

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import spike.transports.ble.BleChannel
import spike.transports.ble.BleDiscoveredPeer
import spike.transports.ble.BlePlatformDriver
import spike.transports.ble.BleServerChannel

class SpikerCoordinatorLifecycleTest {

    private lateinit var tempDir: File
    private val logs = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("spiker-coord-test").toFile()
        logs.clear()
    }

    @AfterEach
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private class TestContext : ContextWrapper(null)

    private class LifecycleMockBleServer(
        override val serviceUuid: String,
        val shouldHangOnAccept: Boolean = true,
        val acceptTimeoutThrow: Boolean = false,
        val onClosed: () -> Unit = {}
    ) : BleServerChannel {
        val isClosed = AtomicBoolean(false)
        val advertisingStopped = AtomicBoolean(false)

        override val isOpen: Boolean get() = !isClosed.get()

        override suspend fun accept(timeoutMs: Long): BleChannel {
            if (acceptTimeoutThrow) {
                delay(20)
                throw spike.hybrid.transport.domain.HybridTransportError.EstablishmentError.PhysicalConnectionTimeout("Simulated accept timeout")
            }
            if (shouldHangOnAccept) {
                delay(timeoutMs)
                throw spike.hybrid.transport.domain.HybridTransportError.EstablishmentError.PhysicalConnectionTimeout("Simulated timeout")
            }
            throw IllegalStateException("No client connection")
        }

        override fun stopAdvertising() {
            advertisingStopped.set(true)
        }

        override fun close() {
            if (isClosed.compareAndSet(false, true)) {
                stopAdvertising()
                onClosed()
            }
        }
    }

    private class LifecycleMockBleDriver(
        val serverCreator: (String) -> BleServerChannel
    ) : BlePlatformDriver {
        val serverCount = AtomicInteger(0)
        val stoppedServers = mutableListOf<String>()

        override suspend fun connectChannel(targetAddress: String, timeoutMs: Long): BleChannel {
            throw UnsupportedOperationException()
        }

        override suspend fun startServer(serviceUuid: String): BleServerChannel {
            serverCount.incrementAndGet()
            return serverCreator(serviceUuid)
        }

        override fun stopServer(serviceUuid: String) {
            stoppedServers.add(serviceUuid)
        }

        override suspend fun startScan(
            serviceUuid: String,
            timeoutMs: Long,
            onPeerDiscovered: (BleDiscoveredPeer) -> Unit,
            onError: ((String) -> Unit)?,
            onTimeout: (() -> Unit)?
        ) {}

        override fun stopScan() {}
    }

    @Test
    fun `1 accept timeout cleans up server channel and frees resources`() = runBlocking {
        val serverClosed = AtomicBoolean(false)
        lateinit var createdServer: LifecycleMockBleServer

        val mockDriver = LifecycleMockBleDriver { uuid ->
            val s = LifecycleMockBleServer(uuid, acceptTimeoutThrow = true, onClosed = {
                serverClosed.set(true)
            })
            createdServer = s
            s
        }

        val coordinator = SpikerHostCoordinator(
            context = TestContext(),
            bleDriverProvider = { mockDriver },
            storageBaseDir = tempDir,
            onLog = { logs.add(it) }
        )

        coordinator.startNodeA()

        // Wait for accept to time out and finally block to execute
        var waited = 0
        while (!serverClosed.get() && waited < 2000) {
            delay(50)
            waited += 50
        }

        // Must be closed
        assertTrue(serverClosed.get(), "Server must be closed by finally block on accept timeout")
        assertFalse(createdServer.isOpen, "Server channel isOpen must be false")

        // Dashboard must reflect failure
        val state = coordinator.dashboardState.value
        assertTrue(state.bindingState.startsWith("FAILED"), "Dashboard bindingState must reflect FAILED: ${state.bindingState}")

        coordinator.release()
    }

    @Test
    fun `2 cancellation during initialization closes server channel cleanly`() = runBlocking {
        val serverClosed = AtomicBoolean(false)
        lateinit var createdServer: LifecycleMockBleServer

        val mockDriver = LifecycleMockBleDriver { uuid ->
            val s = LifecycleMockBleServer(uuid, shouldHangOnAccept = true, onClosed = {
                serverClosed.set(true)
            })
            createdServer = s
            s
        }

        val coordinator = SpikerHostCoordinator(
            context = TestContext(),
            bleDriverProvider = { mockDriver },
            storageBaseDir = tempDir,
            onLog = { logs.add(it) }
        )

        coordinator.startNodeA()
        delay(100) // Allow coroutine to start server and suspend in accept

        // Cancel via teardown
        coordinator.teardown()

        var waited = 0
        while (!serverClosed.get() && waited < 2000) {
            delay(50)
            waited += 50
        }

        assertTrue(serverClosed.get(), "Server must be closed upon cancellation/teardown")
        assertFalse(createdServer.isOpen)

        coordinator.release()
    }

    @Test
    fun `3 retry after failure starts new server cleanly without collision`() = runBlocking {
        val closedCount = AtomicInteger(0)
        val createdServers = mutableListOf<LifecycleMockBleServer>()

        val mockDriver = LifecycleMockBleDriver { uuid ->
            val isFirst = createdServers.isEmpty()
            val s = LifecycleMockBleServer(
                serviceUuid = uuid,
                shouldHangOnAccept = !isFirst,
                acceptTimeoutThrow = isFirst,
                onClosed = {
                    closedCount.incrementAndGet()
                }
            )
            createdServers.add(s)
            s
        }

        val coordinator = SpikerHostCoordinator(
            context = TestContext(),
            bleDriverProvider = { mockDriver },
            storageBaseDir = tempDir,
            onLog = { logs.add(it) }
        )

        // Attempt 1: Start and time out
        coordinator.startNodeA()
        var waited = 0
        while (closedCount.get() < 1 && waited < 2000) {
            delay(50)
            waited += 50
        }
        assertEquals(1, closedCount.get(), "First server must be closed after timeout")
        assertFalse(createdServers[0].isOpen)

        // Attempt 2: Start again
        coordinator.startNodeA()
        waited = 0
        while (createdServers.size < 2 && waited < 2000) {
            delay(50)
            waited += 50
        }
        assertEquals(2, createdServers.size, "Second attempt must create a fresh server")
        assertTrue(createdServers[1].isOpen, "Second server must be open during its execution")

        coordinator.teardown()
        waited = 0
        while (closedCount.get() < 2 && waited < 2000) {
            delay(50)
            waited += 50
        }
        assertEquals(2, closedCount.get(), "Both servers must be closed")

        coordinator.release()
    }

    @Test
    fun `4 concurrent calls to startNodeA and teardown do not leave leaked server`() = runBlocking {
        val serverClosed = AtomicBoolean(false)
        var createdServer: LifecycleMockBleServer? = null

        val mockDriver = LifecycleMockBleDriver { uuid ->
            val s = LifecycleMockBleServer(serviceUuid = uuid, shouldHangOnAccept = true, onClosed = {
                serverClosed.set(true)
            })
            createdServer = s
            s
        }

        val coordinator = SpikerHostCoordinator(
            context = TestContext(),
            bleDriverProvider = { mockDriver },
            storageBaseDir = tempDir,
            onLog = { logs.add(it) }
        )

        // Launch startNodeA and immediate teardown simultaneously
        coordinator.startNodeA()
        coordinator.teardown()

        var waited = 0
        while (waited < 2000) {
            val server = createdServer
            if (server != null && serverClosed.get()) break
            if (server == null && coordinator.dashboardState.value.activeRole == "IDLE") break
            delay(50)
            waited += 50
        }

        val server = createdServer
        if (server != null) {
            assertTrue(serverClosed.get(), "Server must be closed even when teardown is called concurrently with start")
            assertFalse(server.isOpen, "Server channel must be closed")
        } else {
            assertEquals(0, mockDriver.serverCount.get(), "No server was created or leaked")
        }

        coordinator.release()
    }
}
