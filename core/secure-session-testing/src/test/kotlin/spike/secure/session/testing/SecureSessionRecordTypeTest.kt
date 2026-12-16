package spike.secure.session.testing

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SecureSessionEventType

/**
 * DEF-SEC-03 — contextual record-type validation in `SecureSessionCore.decrypt(expectedRecordType)`.
 *
 * Scope: SIMULATED unit/integration tests on the JVM with two in-memory [spike.secure.session.application.SecureSessionCoreImpl]
 * instances. They do NOT validate behaviour between two physical devices.
 *
 * Wire layout used by the tamper helpers (SECURE-SESSION-WIRE-FORMAT.md §2):
 * magic(4) | version(1) | keyEpoch(4) | sequenceNumber(8) | recordType(1) | ...  → recordType byte offset = 17.
 */
class SecureSessionRecordTypeTest {

    private companion object {
        const val RECORD_TYPE_OFFSET = 17
    }

    private fun withRecordTypeByte(record: ByteArray, ordinal: Int): ByteArray =
        record.copyOf().also { it[RECORD_TYPE_OFFSET] = ordinal.toByte() }

    @Test
    fun `IDENTITY_VERIFICATION is appended with wire ordinal 7 and existing ordinals are unchanged`() {
        assertEquals(0, SecureRecordType.CONTROL.ordinal)
        assertEquals(1, SecureRecordType.TRANSFER_CONTROL.ordinal)
        assertEquals(2, SecureRecordType.TRANSPORT_UPGRADE.ordinal)
        assertEquals(3, SecureRecordType.HEARTBEAT.ordinal)
        assertEquals(4, SecureRecordType.KEY_UPDATE.ordinal)
        assertEquals(5, SecureRecordType.CLOSE.ordinal)
        assertEquals(6, SecureRecordType.ERROR.ordinal)
        assertEquals(7, SecureRecordType.IDENTITY_VERIFICATION.ordinal)
        assertEquals(8, SecureRecordType.values().size)
    }

    @Test
    fun `scenario 1 - TRANSPORT_UPGRADE record received where CONTROL is expected is rejected without consuming the sequence`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)
        val captor = EventCaptor().also { coreB.subscribeEvents(it) }

        val upgradePayload = "activation".encodeToByteArray()
        val controlPayload = "wifi-config".encodeToByteArray()
        val upgradeRecord = coreA.encrypt(sidA, SecureRecordType.TRANSPORT_UPGRADE, upgradePayload) // seq 0
        val controlRecord = coreA.encrypt(sidA, SecureRecordType.CONTROL, controlPayload)           // seq 1
        assertEquals(SecureRecordType.TRANSPORT_UPGRADE.ordinal, upgradeRecord[RECORD_TYPE_OFFSET].toInt())

        val before = coreB.getSessionSnapshot(sidB)!!

        // Wrong consumer (expects CONTROL) must reject WITHOUT touching receive state
        val ex = assertThrows<SecureSessionError.SecureRecordError.RecordTypeMismatch> {
            runBlocking { coreB.decrypt(sidB, upgradeRecord, SecureRecordType.CONTROL) }
        }
        assertTrue(ex.message!!.contains("TRANSPORT_UPGRADE") && ex.message!!.contains("CONTROL"), ex.message)

        val afterReject = coreB.getSessionSnapshot(sidB)!!
        assertEquals(before.recordsReceived, afterReject.recordsReceived, "recordsReceived must not change")
        assertEquals(before.bytesReceived, afterReject.bytesReceived, "bytesReceived must not change")
        assertEquals(SecureSessionEventType.SECURE_RECORD_REJECTED, captor.all().last().eventType)
        assertFalse(captor.hasEventType(SecureSessionEventType.SECURE_RECORD_DECRYPTED))

        // The legitimate consumer can still accept the very same record (sequence 0 was NOT consumed)...
        assertArrayEquals(upgradePayload, coreB.decrypt(sidB, upgradeRecord, SecureRecordType.TRANSPORT_UPGRADE))
        // ...and the next in-order record decrypts with its own type.
        assertArrayEquals(controlPayload, coreB.decrypt(sidB, controlRecord, SecureRecordType.CONTROL))
        assertEquals(2L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
    }

    @Test
    fun `a mismatching type never reaches AEAD decryption nor advances the sequence for every other normative type`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val sasRecord = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, "sas".encodeToByteArray())

        for (wrongExpected in listOf(SecureRecordType.CONTROL, SecureRecordType.TRANSPORT_UPGRADE)) {
            assertThrows<SecureSessionError.SecureRecordError.RecordTypeMismatch> {
                runBlocking { coreB.decrypt(sidB, sasRecord, wrongExpected) }
            }
        }
        assertEquals(0L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
        assertArrayEquals(
            "sas".encodeToByteArray(),
            coreB.decrypt(sidB, sasRecord, SecureRecordType.IDENTITY_VERIFICATION)
        )
    }

    @Test
    fun `scenario 2 - tampering the recordType byte fails AEAD authentication and leaves receive state untouched`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)
        val captor = EventCaptor().also { coreB.subscribeEvents(it) }

        val payload = "wifi-config".encodeToByteArray()
        val record = coreA.encrypt(sidA, SecureRecordType.CONTROL, payload) // seq 0
        assertEquals(SecureRecordType.CONTROL.ordinal, record[RECORD_TYPE_OFFSET].toInt())

        val before = coreB.getSessionSnapshot(sidB)!!

        // Attacker re-labels the record as TRANSPORT_UPGRADE and the consumer expects TRANSPORT_UPGRADE:
        // the contextual check passes, so ONLY the AAD binding can detect the manipulation.
        val relabelled = withRecordTypeByte(record, SecureRecordType.TRANSPORT_UPGRADE.ordinal)
        assertThrows<SecureSessionError.SecureRecordError.AeadAuthenticationFailure> {
            runBlocking { coreB.decrypt(sidB, relabelled, SecureRecordType.TRANSPORT_UPGRADE) }
        }

        // Same relabelling against the consumer that expects the original type is stopped even earlier.
        assertThrows<SecureSessionError.SecureRecordError.RecordTypeMismatch> {
            runBlocking { coreB.decrypt(sidB, relabelled, SecureRecordType.CONTROL) }
        }

        val after = coreB.getSessionSnapshot(sidB)!!
        assertEquals(before.recordsReceived, after.recordsReceived)
        assertEquals(before.bytesReceived, after.bytesReceived)
        assertEquals(2, captor.ofType(SecureSessionEventType.SECURE_RECORD_REJECTED).size)
        assertFalse(captor.hasEventType(SecureSessionEventType.SECURE_RECORD_DECRYPTED))

        // scenario 3 - the legitimate record with the expected sequence still decrypts afterwards
        assertArrayEquals(payload, coreB.decrypt(sidB, record, SecureRecordType.CONTROL))
        assertEquals(1L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
    }

    @Test
    fun `scenario 3 - plain AEAD failure does not advance the sequence and a legitimate record then decrypts`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val record = coreA.encrypt(sidA, SecureRecordType.TRANSPORT_UPGRADE, "activate".encodeToByteArray())
        val corrupted = record.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }

        assertThrows<SecureSessionError.SecureRecordError.AeadAuthenticationFailure> {
            runBlocking { coreB.decrypt(sidB, corrupted, SecureRecordType.TRANSPORT_UPGRADE) }
        }
        assertEquals(0L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
        assertArrayEquals(
            "activate".encodeToByteArray(),
            coreB.decrypt(sidB, record, SecureRecordType.TRANSPORT_UPGRADE)
        )
    }

    @Test
    fun `scenario 4 - Wi-Fi config activation and SAS use their normative types in strict global order`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val wifi = coreA.encrypt(sidA, SecureRecordType.CONTROL, "wifi".encodeToByteArray())                       // seq 0
        val activation = coreA.encrypt(sidA, SecureRecordType.TRANSPORT_UPGRADE, "activation".encodeToByteArray()) // seq 1
        val sas = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, "sas".encodeToByteArray())           // seq 2

        assertEquals(SecureRecordType.CONTROL.ordinal, wifi[RECORD_TYPE_OFFSET].toInt())
        assertEquals(SecureRecordType.TRANSPORT_UPGRADE.ordinal, activation[RECORD_TYPE_OFFSET].toInt())
        assertEquals(7, sas[RECORD_TYPE_OFFSET].toInt())

        assertArrayEquals("wifi".encodeToByteArray(), coreB.decrypt(sidB, wifi, SecureRecordType.CONTROL))
        assertArrayEquals("activation".encodeToByteArray(), coreB.decrypt(sidB, activation, SecureRecordType.TRANSPORT_UPGRADE))
        assertArrayEquals("sas".encodeToByteArray(), coreB.decrypt(sidB, sas, SecureRecordType.IDENTITY_VERIFICATION))
        assertEquals(3L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
    }

    @Test
    fun `wire decoder accepts ordinal 7 and still rejects unknown ordinals as malformed`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val record = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, "sas".encodeToByteArray())
        val unknownOrdinal = withRecordTypeByte(record, 8)

        assertThrows<SecureSessionError.SecureRecordError.MalformedSecureRecord> {
            runBlocking { coreB.decrypt(sidB, unknownOrdinal, SecureRecordType.IDENTITY_VERIFICATION) }
        }
        assertEquals(0L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
        assertArrayEquals(
            "sas".encodeToByteArray(),
            coreB.decrypt(sidB, record, SecureRecordType.IDENTITY_VERIFICATION)
        )
    }

    @Test
    fun `scenario 5 - replay and out-of-order keep SPEC-005 semantics for typed records`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val r0 = coreA.encrypt(sidA, SecureRecordType.CONTROL, "r0".encodeToByteArray())
        val r1 = coreA.encrypt(sidA, SecureRecordType.TRANSPORT_UPGRADE, "r1".encodeToByteArray())
        val r2 = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, "r2".encodeToByteArray())

        // Out of order (seq 1 before seq 0): rejected, nothing consumed
        assertThrows<SecureSessionError.SecureRecordError.OutOfOrderRecord> {
            runBlocking { coreB.decrypt(sidB, r1, SecureRecordType.TRANSPORT_UPGRADE) }
        }
        assertEquals(0L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)

        assertArrayEquals("r0".encodeToByteArray(), coreB.decrypt(sidB, r0, SecureRecordType.CONTROL))

        // Replay of an already consumed record: rejected, nothing consumed
        assertThrows<SecureSessionError.SecureRecordError.ReplayDetected> {
            runBlocking { coreB.decrypt(sidB, r0, SecureRecordType.CONTROL) }
        }
        assertEquals(1L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)

        // Sequence semantics are evaluated before the contextual type check: a stale record is a replay
        // regardless of the type the caller expects.
        assertThrows<SecureSessionError.SecureRecordError.ReplayDetected> {
            runBlocking { coreB.decrypt(sidB, r0, SecureRecordType.IDENTITY_VERIFICATION) }
        }

        assertArrayEquals("r1".encodeToByteArray(), coreB.decrypt(sidB, r1, SecureRecordType.TRANSPORT_UPGRADE))
        assertArrayEquals("r2".encodeToByteArray(), coreB.decrypt(sidB, r2, SecureRecordType.IDENTITY_VERIFICATION))
        assertEquals(3L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
    }

    @Test
    fun `two-argument decrypt keeps validating - it defaults to CONTROL and never skips the type check`() = runBlocking {
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()
        val (sidA, sidB) = TwoNodeHarness(coreA, coreB)

        val sasRecord = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, "sas".encodeToByteArray())
        assertThrows<SecureSessionError.SecureRecordError.RecordTypeMismatch> {
            runBlocking { coreB.decrypt(sidB, sasRecord) }
        }
        assertEquals(0L, coreB.getSessionSnapshot(sidB)!!.recordsReceived)
    }
}
