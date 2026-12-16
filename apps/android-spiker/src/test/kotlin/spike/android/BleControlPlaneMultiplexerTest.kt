package spike.android

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.testing.SecureSessionTestFixtures
import spike.transports.ble.BleChannel
import spike.transports.ble.SimulatedBlePlatformDriver
import spike.transports.ble.asSecureSessionTransport

class BleControlPlaneMultiplexerTest {

    @Test
    fun `test1 Framing and payload byte-by-byte integrity`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            val payloadWifi = "wifi-direct-config-sample-bytes-12345".toByteArray()
            val payloadActivation = "transport-activate-frame-nonce-67890".toByteArray()
            val payloadSas = "sas-confirm-json-payload-abcdef".toByteArray()

            muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, payloadWifi)
            muxA.send(BleControlPlaneMultiplexer.STREAM_ACTIVATION, payloadActivation)
            muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, payloadSas)

            val recWifi = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 2000L)
            val recActivation = muxB.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION, timeoutMs = 2000L)
            val recSas = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)

            assertArrayEquals(payloadWifi, recWifi)
            assertArrayEquals(payloadActivation, recActivation)
            assertArrayEquals(payloadSas, recSas)
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test2 Exclusive routing without crosstalk across interleaved streams`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            // Send interleaved messages across the 3 streams
            for (i in 1..5) {
                muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, "wifi-$i".toByteArray())
                muxA.send(BleControlPlaneMultiplexer.STREAM_ACTIVATION, "act-$i".toByteArray())
                muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, "sas-$i".toByteArray())
            }

            for (i in 1..5) {
                val wifi = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 2000L).decodeToString()
                val act = muxB.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION, timeoutMs = 2000L).decodeToString()
                val sas = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L).decodeToString()

                assertEquals("wifi-$i", wifi)
                assertEquals("act-$i", act)
                assertEquals("sas-$i", sas)
            }
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test3 Reproduction of original defect collision and resolution via multiplexer`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()

        // Part A: Demonstrate original failure without multiplexer
        val (rawA, rawB) = driver.createPairedChannels()
        val wifiPayload = "WIFI_CONFIG_RAW_BYTES".toByteArray()

        // Background SAS listener reads raw channel in a loop
        val sasReceivedCount = AtomicInteger(0)
        val sasListenerJob = launch(Dispatchers.IO) {
            while (rawB.isOpen) {
                val data = rawB.read()
                if (data.isEmpty()) break
                // SAS parser attempts JSON decode, fails on binary Wi-Fi config, drops it
                if (data.decodeToString().startsWith("{")) {
                    sasReceivedCount.incrementAndGet()
                }
                // Discards non-JSON frame!
            }
        }

        // Give listener time to suspend on rawB.read()
        delay(50)

        // Node A sends Wi-Fi config on raw channel
        rawA.write(wifiPayload)

        // Wi-Fi consumer on Node B tries to read with timeout
        val wifiDirectConsumerResult = withTimeoutOrNull(200) {
            rawB.read()
        }

        // Without multiplexer, SAS listener consumed the frame and discarded it,
        // so Wi-Fi consumer times out (reproducing DEF-SEC-03 race condition)!
        assertNull(wifiDirectConsumerResult, "Raw channel without multiplexer suffers frame theft by concurrent reader")
        rawA.close()
        rawB.close()
        sasListenerJob.cancel()

        // Part B: Demonstrate resolution with BleControlPlaneMultiplexer
        val (muxChA, muxChB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(muxChA, scopeA)
        val muxB = BleControlPlaneMultiplexer(muxChB, scopeB)

        try {
            // Background SAS listener listens exclusively on STREAM_SAS
            val sasMuxReceived = AtomicInteger(0)
            val sasMuxJob = scopeB.launch(Dispatchers.IO) {
                while (muxB.isOpen) {
                    try {
                        val data = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS)
                        if (data.decodeToString().startsWith("{")) {
                            sasMuxReceived.incrementAndGet()
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }

            delay(50)

            // Node A transmits Wi-Fi config on STREAM_WIFI_CONFIG
            muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, wifiPayload)

            // Wi-Fi consumer receives on STREAM_WIFI_CONFIG
            val resolvedWifiConfig = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 1000L)

            assertNotNull(resolvedWifiConfig)
            assertArrayEquals(wifiPayload, resolvedWifiConfig)
            assertEquals(0, sasMuxReceived.get(), "SAS listener must not receive or steal Wi-Fi config frame")
            sasMuxJob.cancel()
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test4 Global order of encrypted records and absence of duplicate decryption`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()

        val transA = chA.asSecureSessionTransport()
        val transB = chB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "enc-4",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "enc-4",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }

        val sidA = jobA.await()
        val sidB = jobB.await()
        assertNotNull(sidA)
        assertNotNull(sidB)

        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            // Sequence 0: Node A sends Wi-Fi Config (Stream 1)
            val wifiPlaintext = "DIRECT-GROUP-CONFIG-JSON".toByteArray()
            val encWifi = coreA.encrypt(sidA, SecureRecordType.CONTROL, wifiPlaintext)
            muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, encWifi)

            val recEncWifi = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 2000L)
            val decWifi = coreB.decrypt(sidB, recEncWifi, SecureRecordType.CONTROL)
            assertArrayEquals(wifiPlaintext, decWifi)

            // Sequence 1: Node A sends Transport Activate (Stream 2)
            val actPlaintext = "TRANSPORT_ACTIVATE_FRAME".toByteArray()
            val encAct = coreA.encrypt(sidA, SecureRecordType.TRANSPORT_UPGRADE, actPlaintext)
            muxA.send(BleControlPlaneMultiplexer.STREAM_ACTIVATION, encAct)

            val recEncAct = muxB.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION, timeoutMs = 2000L)
            val decAct = coreB.decrypt(sidB, recEncAct, SecureRecordType.TRANSPORT_UPGRADE)
            assertArrayEquals(actPlaintext, decAct)

            // Sequence 0 (from Node B): Node B sends Transport Activate ACK (Stream 2)
            val ackPlaintext = "TRANSPORT_ACTIVATE_ACK_FRAME".toByteArray()
            val encAck = coreB.encrypt(sidB, SecureRecordType.TRANSPORT_UPGRADE, ackPlaintext)
            muxB.send(BleControlPlaneMultiplexer.STREAM_ACTIVATION, encAck)

            val recEncAck = muxA.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION, timeoutMs = 2000L)
            val decAck = coreA.decrypt(sidA, recEncAck, SecureRecordType.TRANSPORT_UPGRADE)
            assertArrayEquals(ackPlaintext, decAck)

            // Sequence 2 (from Node A): Node A sends SAS Confirm (Stream 3)
            val sasPlaintextA = "{\"type\":\"SAS_CONFIRM\",\"from\":\"A\"}".toByteArray()
            val encSasA = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, sasPlaintextA)
            muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, encSasA)

            val recEncSasA = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
            val decSasA = coreB.decrypt(sidB, recEncSasA, SecureRecordType.IDENTITY_VERIFICATION)
            assertArrayEquals(sasPlaintextA, decSasA)

            // Sequence 1 (from Node B): Node B sends SAS Confirm (Stream 3)
            val sasPlaintextB = "{\"type\":\"SAS_CONFIRM\",\"from\":\"B\"}".toByteArray()
            val encSasB = coreB.encrypt(sidB, SecureRecordType.IDENTITY_VERIFICATION, sasPlaintextB)
            muxB.send(BleControlPlaneMultiplexer.STREAM_SAS, encSasB)

            val recEncSasB = muxA.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
            val decSasB = coreA.decrypt(sidA, recEncSasB, SecureRecordType.IDENTITY_VERIFICATION)
            assertArrayEquals(sasPlaintextB, decSasB)

        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test5 Transition from handshake to multiplexer without frame loss or collision`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()

        val transA = chA.asSecureSessionTransport()
        val transB = chB.asSecureSessionTransport()

        val hA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "enc-5",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val hB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "enc-5",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }

        val sidA = hA.await()
        val sidB = hB.await()
        assertNotNull(sidA)
        assertNotNull(sidB)

        // Immediately transition to multiplexer
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            val immediatePayload = "first-frame-after-handshake".toByteArray()
            muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, immediatePayload)

            val receivedImmediate = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 2000L)
            assertArrayEquals(immediatePayload, receivedImmediate)
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test6 Unknown stream IDs and malformed frames discarded safely`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            // Write unknown stream ID 0x99 directly to raw channel
            chA.write(byteArrayOf(0x99.toByte(), 0x11, 0x22, 0x33))
            // Write malformed 1-byte frame
            chA.write(byteArrayOf(0x01))

            // Now send a legitimate frame on Stream 1
            val validPayload = "valid-payload-after-garbage".toByteArray()
            muxA.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, validPayload)

            val received = muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 2000L)
            assertArrayEquals(validPayload, received)
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test7 PhysicalTransportConnection adapter on STREAM_ACTIVATION`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            val phyConnA = muxA.createPhysicalTransportConnection(PhysicalLinkId("phy-ble-a"))
            val phyConnB = muxB.createPhysicalTransportConnection(PhysicalLinkId("phy-ble-b"))

            assertTrue(phyConnA.isOpen)
            assertTrue(phyConnB.isOpen)

            val testData = "activation-test-record".toByteArray()
            phyConnA.send(testData)

            val rec = phyConnB.receive()
            assertArrayEquals(testData, rec)

            // Closing physical adapter view must NOT close underlying multiplexer
            phyConnA.close()
            assertTrue(muxA.isOpen, "Closing adapter view must not close physical multiplexer")
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    @Test
    fun `test8 Graceful closure and cancellation wakes up all suspended receivers`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        val waitingWifi = async(Dispatchers.IO) {
            try {
                muxB.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG)
                false
            } catch (e: Exception) {
                true // Expected exception on closure
            }
        }

        val waitingActivation = async(Dispatchers.IO) {
            try {
                muxB.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION)
                false
            } catch (e: Exception) {
                true // Expected exception on closure
            }
        }

        delay(50)
        muxB.close()

        val wifiTerminated = withTimeout(1000L) { waitingWifi.await() }
        val actTerminated = withTimeout(1000L) { waitingActivation.await() }

        assertTrue(wifiTerminated, "Suspended Wi-Fi receiver must wake up upon multiplexer close")
        assertTrue(actTerminated, "Suspended Activation receiver must wake up upon multiplexer close")
        assertFalse(muxB.isOpen)
        muxA.close()
    }

    @Test
    fun `test9 Thread-safe concurrent writes across multiple streams`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            val count = 20
            val jobs = (1..count).map { i ->
                async(Dispatchers.IO) {
                    val streamId = when (i % 3) {
                        0 -> BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG
                        1 -> BleControlPlaneMultiplexer.STREAM_ACTIVATION
                        else -> BleControlPlaneMultiplexer.STREAM_SAS
                    }
                    muxA.send(streamId, "payload-$i".toByteArray())
                }
            }
            jobs.forEach { it.await() }

            // Collect all 20 frames from their respective streams
            var received = 0
            for (i in 1..count) {
                val streamId = when (i % 3) {
                    0 -> BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG
                    1 -> BleControlPlaneMultiplexer.STREAM_ACTIVATION
                    else -> BleControlPlaneMultiplexer.STREAM_SAS
                }
                val data = muxB.receive(streamId, timeoutMs = 2000L)
                assertTrue(data.decodeToString().startsWith("payload-"))
                received++
            }
            assertEquals(count, received)
        } finally {
            muxA.close()
            muxB.close()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DEF-SEC-03: terminal state of the multiplexer reader
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * BLE channel whose physical link remains "open" while its reader fails, used to prove that the
     * multiplexer does not stay in a false operational state after its single reader terminates.
     */
    private class FaultyBleChannel : BleChannel {
        override val channelId: String = "ble-faulty"
        override val remoteAddress: String = "AA:BB:CC:DD:EE:99"
        override val mtuBytes: Int = 185
        private val readFailure = CompletableDeferred<Throwable>()
        val writtenFrames = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val closeCalls = AtomicInteger(0)
        @Volatile private var closed = false
        override val isOpen: Boolean get() = !closed

        fun failReader(cause: Throwable) {
            readFailure.complete(cause)
        }

        override suspend fun write(bytes: ByteArray) {
            if (closed) throw IOException("Channel $channelId is closed")
            writtenFrames.add(bytes.copyOf())
        }

        override suspend fun read(): ByteArray {
            throw readFailure.await()
        }

        override fun getRssi(): Int? = null

        override fun close() {
            closeCalls.incrementAndGet()
            closed = true
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 2000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(10)
        }
        return condition()
    }

    @Test
    fun `test10 Reader failure drives multiplexer to terminal state notifies receivers and rejects later sends`() = runBlocking {
        val channel = FaultyBleChannel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mux = BleControlPlaneMultiplexer(channel, scope)

        try {
            val waiters = listOf(
                BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG,
                BleControlPlaneMultiplexer.STREAM_ACTIVATION,
                BleControlPlaneMultiplexer.STREAM_SAS
            ).map { streamId ->
                async(Dispatchers.IO) { runCatching { mux.receive(streamId) } }
            }

            delay(50)
            assertTrue(mux.isOpen, "Multiplexer must be operational while the reader is healthy")

            channel.failReader(IOException("simulated GATT read failure"))

            for (waiter in waiters) {
                val result = withTimeout(2000L) { waiter.await() }
                assertTrue(result.isFailure, "Receivers must be notified when the reader terminates")
                val failure = result.exceptionOrNull()!!
                assertTrue(failure is IOException, "Receivers must observe an IOException, got $failure")
                assertTrue(
                    generateSequence<Throwable>(failure) { it.cause }
                        .any { it.message?.contains("simulated GATT read failure") == true },
                    "Receivers must observe the real reader failure cause"
                )
            }

            assertTrue(
                awaitCondition { !mux.isOpen },
                "isOpen must become false once the reader has terminated, even if the physical channel is still open"
            )
            assertTrue(channel.isOpen, "Reader failure alone must not implicitly close the physical channel")
            assertEquals(0, channel.closeCalls.get(), "Terminal logical state must not close the physical channel")

            val sendFailure = runCatching { mux.send(BleControlPlaneMultiplexer.STREAM_SAS, byteArrayOf(1, 2, 3)) }
            assertTrue(sendFailure.exceptionOrNull() is IOException, "Sends after reader termination must fail")
            assertTrue(channel.writtenFrames.isEmpty(), "No frame may reach the physical channel after reader termination")

            // Explicit close after terminal failure must still release the physical channel (separate concerns)
            mux.close()
            assertEquals(1, channel.closeCalls.get(), "Explicit close() after a reader failure must close the physical channel")
            assertFalse(channel.isOpen)
        } finally {
            mux.close()
            scope.cancel()
        }
    }

    @Test
    fun `test11 Scope cancellation terminates multiplexer and notifies receivers without closing the physical channel`() = runBlocking {
        val channel = FaultyBleChannel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mux = BleControlPlaneMultiplexer(channel, scope)

        try {
            val waiter = async(Dispatchers.IO) { runCatching { mux.receive(BleControlPlaneMultiplexer.STREAM_SAS) } }
            delay(50)
            assertTrue(mux.isOpen)

            scope.cancel()

            val result = withTimeout(2000L) { waiter.await() }
            assertTrue(result.isFailure, "Receivers must be notified when the owning scope is cancelled")
            assertTrue(awaitCondition { !mux.isOpen }, "isOpen must become false after scope cancellation")
            assertEquals(0, channel.closeCalls.get(), "Scope cancellation must not implicitly close the physical channel")

            val sendFailure = runCatching { mux.send(BleControlPlaneMultiplexer.STREAM_SAS, byteArrayOf(9)) }
            assertTrue(sendFailure.exceptionOrNull() is IOException)
            assertTrue(channel.writtenFrames.isEmpty())
        } finally {
            mux.close()
        }
    }

    @Test
    fun `test12 Remote channel closure terminates multiplexer and notifies receivers`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val (chA, chB) = driver.createPairedChannels()
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        try {
            val waiter = async(Dispatchers.IO) { runCatching { muxB.receive(BleControlPlaneMultiplexer.STREAM_ACTIVATION) } }
            delay(50)
            chA.close()

            val result = withTimeout(2000L) { waiter.await() }
            assertTrue(result.isFailure)
            assertTrue(awaitCondition { !muxB.isOpen })
            val sendFailure = runCatching { muxB.send(BleControlPlaneMultiplexer.STREAM_SAS, byteArrayOf(1)) }
            assertTrue(sendFailure.exceptionOrNull() is IOException)
        } finally {
            muxB.close()
            scopeB.cancel()
        }
    }

    @Test
    fun `test13 Logical close without closing the channel does not prevent a later physical close`() = runBlocking {
        val channel = FaultyBleChannel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mux = BleControlPlaneMultiplexer(channel, scope)

        try {
            mux.close(closeUnderlyingChannel = false)
            assertFalse(mux.isOpen)
            assertEquals(0, channel.closeCalls.get(), "Logical-only close must leave the physical channel untouched")
            assertTrue(channel.isOpen)

            mux.close(closeUnderlyingChannel = true)
            assertEquals(1, channel.closeCalls.get(), "A later physical close must still be honoured exactly once")
            assertFalse(channel.isOpen)

            mux.close(closeUnderlyingChannel = true)
            assertEquals(1, channel.closeCalls.get(), "Physical close must be idempotent")
        } finally {
            scope.cancel()
        }
    }
}
