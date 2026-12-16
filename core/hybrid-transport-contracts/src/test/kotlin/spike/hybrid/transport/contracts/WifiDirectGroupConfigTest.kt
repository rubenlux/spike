package spike.hybrid.transport.contracts

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.UpgradeAttemptId

class WifiDirectGroupConfigTest {

    private val attemptId = UpgradeAttemptId("upgrade-attempt-42")
    private val validSsid = "DIRECT-Spike-Group-01"
    private val validPassphrase = "SecretPassphrase123"
    private val validIp = "192.168.49.1"
    private val validPort = 8988

    @Test
    fun `valid frame creation with full parameters`() {
        val frame = WifiDirectGroupConfigFrame(
            protocolVersion = 1,
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )

        assertEquals(1, frame.protocolVersion)
        assertEquals(attemptId, frame.upgradeAttemptId)
        assertEquals(validSsid, frame.networkName)
        assertEquals(validPassphrase, frame.passphrase)
        assertEquals(validIp, frame.groupOwnerAddress)
        assertEquals(validPort, frame.groupOwnerPort)
    }

    @Test
    fun `valid frame creation with nullable passphrase for open group`() {
        val frame = WifiDirectGroupConfigFrame(
            protocolVersion = 1,
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = null,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )

        assertNull(frame.passphrase)
    }

    @Test
    fun `valid frame creation with IPv6 address`() {
        val frame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = "fe80::1",
            groupOwnerPort = validPort
        )

        assertEquals("fe80::1", frame.groupOwnerAddress)
    }

    @Test
    fun `boundary values for SSID, passphrase, and port succeed`() {
        // Min SSID (1 byte)
        val minSsidFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = "X",
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )
        assertEquals("X", minSsidFrame.networkName)

        // Max SSID (64 bytes)
        val maxSsid = "A".repeat(64)
        val maxSsidFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = maxSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )
        assertEquals(maxSsid, maxSsidFrame.networkName)

        // Min passphrase (8 chars)
        val minPassphrase = "12345678"
        val minPassFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = minPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )
        assertEquals(minPassphrase, minPassFrame.passphrase)

        // Max passphrase (63 chars)
        val maxPassphrase = "P".repeat(63)
        val maxPassFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = maxPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )
        assertEquals(maxPassphrase, maxPassFrame.passphrase)

        // Min port (1) and Max port (65535)
        val minPortFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = 1
        )
        assertEquals(1, minPortFrame.groupOwnerPort)

        val maxPortFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = 65535
        )
        assertEquals(65535, maxPortFrame.groupOwnerPort)
    }

    @Test
    fun `toString masks passphrase strictly to prevent log leakage`() {
        val frame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = "UltraConfidentialPassphrase99",
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )

        val str = frame.toString()
        assertTrue(str.contains("[PROTECTED]"), "toString must contain [PROTECTED] mask")
        assertFalse(str.contains("UltraConfidentialPassphrase99"), "toString must NEVER contain the plaintext passphrase")
    }

    @Test
    fun `deterministic serialization and deserialization roundtrip with passphrase`() {
        val original = WifiDirectGroupConfigFrame(
            protocolVersion = 1,
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )

        val bytes1 = original.encode()
        val bytes2 = WifiDirectGroupConfigCodec.encode(original)

        assertArrayEquals(bytes1, bytes2, "Encoding must be deterministic")

        val decoded = WifiDirectGroupConfigCodec.decode(bytes1)
        assertEquals(original, decoded)
        assertEquals(original.hashCode(), decoded.hashCode())

        // Convenience methods
        val decodedViaCompanion = WifiDirectGroupConfigFrame.decode(bytes1)
        assertEquals(original, decodedViaCompanion)
    }

    @Test
    fun `deterministic serialization and deserialization roundtrip without passphrase`() {
        val original = WifiDirectGroupConfigFrame(
            protocolVersion = 1,
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = null,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )

        val bytes = original.encode()
        val decoded = WifiDirectGroupConfigCodec.decode(bytes)

        assertEquals(original, decoded)
        assertNull(decoded.passphrase)
    }

    @Test
    fun `negative tests - validation rejects invalid inputs`() {
        // Blank SSID
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = "   ",
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }

        // SSID too long (> 64 bytes)
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = "A".repeat(65),
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }

        // Passphrase too short (< 8 chars)
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = "short",
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }

        // Passphrase too long (> 63 chars)
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = "P".repeat(64),
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }

        // Passphrase with unprintable ASCII
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = "pass\u0000word12",
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }

        // Invalid IP addresses
        val invalidIps = listOf(
            "not-an-ip",
            "256.1.1.1",
            "192.168.1",
            "192.168.1.1.1",
            "192.168.01.1", // leading zero
            "192.168.1.-1",
            "",
            "   "
        )
        for (ip in invalidIps) {
            assertThrows<IllegalArgumentException>("IP '$ip' should be rejected") {
                WifiDirectGroupConfigFrame(
                    upgradeAttemptId = attemptId,
                    networkName = validSsid,
                    passphrase = validPassphrase,
                    groupOwnerAddress = ip,
                    groupOwnerPort = validPort
                )
            }
        }

        // Invalid Ports
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = 0
            )
        }
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = -10
            )
        }
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = attemptId,
                networkName = validSsid,
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = 65536
            )
        }

        // UpgradeAttemptId too long
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigFrame(
                upgradeAttemptId = UpgradeAttemptId("A".repeat(129)),
                networkName = validSsid,
                passphrase = validPassphrase,
                groupOwnerAddress = validIp,
                groupOwnerPort = validPort
            )
        }
    }

    @Test
    fun `negative tests - codec rejects corrupt or malformed byte streams`() {
        val validFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = validSsid,
            passphrase = validPassphrase,
            groupOwnerAddress = validIp,
            groupOwnerPort = validPort
        )
        val validBytes = validFrame.encode()

        // Truncated bytes (< MIN_FRAME_SIZE)
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigCodec.decode(ByteArray(10))
        }

        // Wrong frame type byte
        val wrongTypeBytes = validBytes.clone()
        wrongTypeBytes[0] = 0x01 // FRAME_TYPE_HELLO instead of 0x10
        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            WifiDirectGroupConfigCodec.decode(wrongTypeBytes)
        }

        // Unsupported version
        val wrongVersionBytes = validBytes.clone()
        wrongVersionBytes[1] = 0x02 // Version 2
        assertThrows<HybridTransportError.CapabilityError.UnsupportedTransportVersion> {
            WifiDirectGroupConfigCodec.decode(wrongVersionBytes)
        }

        // Extraneous trailing bytes
        val extraneousBytes = validBytes + byteArrayOf(0x99.toByte(), 0x88.toByte())
        assertThrows<IllegalArgumentException> {
            WifiDirectGroupConfigCodec.decode(extraneousBytes)
        }
    }
}
