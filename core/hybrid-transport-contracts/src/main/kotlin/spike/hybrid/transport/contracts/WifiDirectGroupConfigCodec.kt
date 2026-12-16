package spike.hybrid.transport.contracts

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.UpgradeAttemptId

/**
 * Binary wire codec for Wi-Fi Direct group configuration exchange over secure control channel (SPEC-006 §§33–34).
 *
 * Wire specification:
 * - [1 byte: FRAME_TYPE = 0x10]
 * - [1 byte: PROTOCOL_VERSION = 1]
 * - [2 bytes: UPGRADE_ATTEMPT_ID_LENGTH][UTF-8 bytes: UPGRADE_ATTEMPT_ID]
 * - [2 bytes: NETWORK_NAME_LENGTH][UTF-8 bytes: NETWORK_NAME]
 * - [1 byte: HAS_PASSPHRASE flag (0x01 = present, 0x00 = null)]
 * - If HAS_PASSPHRASE == 0x01: [2 bytes: PASSPHRASE_LENGTH][UTF-8 bytes: PASSPHRASE]
 * - [2 bytes: GO_ADDRESS_LENGTH][UTF-8 bytes: GO_ADDRESS]
 * - [4 bytes: GO_PORT (big-endian Int)]
 */
object WifiDirectGroupConfigCodec {

    const val FRAME_TYPE_WFD_GROUP_CONFIG: Byte = 0x10
    const val CURRENT_PROTOCOL_VERSION: Int = 1
    private const val MIN_FRAME_SIZE = 1 + 1 + 2 + 1 + 2 + 1 + 1 + 2 + 1 + 4 // 16 bytes

    fun encode(frame: WifiDirectGroupConfigFrame): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)

        dos.writeByte(FRAME_TYPE_WFD_GROUP_CONFIG.toInt())
        dos.writeByte(frame.protocolVersion)

        writeString(dos, frame.upgradeAttemptId.value, maxLength = 128)
        writeString(dos, frame.networkName, maxLength = 64)

        if (frame.passphrase != null) {
            dos.writeBoolean(true)
            writeString(dos, frame.passphrase, maxLength = 63)
        } else {
            dos.writeBoolean(false)
        }

        writeString(dos, frame.groupOwnerAddress, maxLength = 64)
        dos.writeInt(frame.groupOwnerPort)

        dos.flush()
        return baos.toByteArray()
    }

    fun decode(bytes: ByteArray): WifiDirectGroupConfigFrame {
        require(bytes.size >= MIN_FRAME_SIZE) {
            "Wi-Fi Direct group config frame too short (${bytes.size} bytes, min $MIN_FRAME_SIZE)"
        }

        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val frameType = dis.readByte()
        if (frameType != FRAME_TYPE_WFD_GROUP_CONFIG) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Expected FRAME_TYPE_WFD_GROUP_CONFIG ($FRAME_TYPE_WFD_GROUP_CONFIG), got $frameType"
            )
        }

        val version = dis.readByte().toInt()
        if (version != CURRENT_PROTOCOL_VERSION) {
            throw HybridTransportError.CapabilityError.UnsupportedTransportVersion(
                "Unsupported Wi-Fi Direct group config protocol version: $version"
            )
        }

        val upgradeAttemptId = UpgradeAttemptId(readString(dis, maxLength = 128))
        val networkName = readString(dis, maxLength = 64)

        val hasPassphrase = dis.readBoolean()
        val passphrase = if (hasPassphrase) {
            readString(dis, maxLength = 63)
        } else {
            null
        }

        val groupOwnerAddress = readString(dis, maxLength = 64)
        val groupOwnerPort = dis.readInt()

        if (dis.available() > 0) {
            throw IllegalArgumentException("Extraneous bytes in Wi-Fi Direct group config frame (${dis.available()} bytes left)")
        }

        return WifiDirectGroupConfigFrame(
            protocolVersion = version,
            upgradeAttemptId = upgradeAttemptId,
            networkName = networkName,
            passphrase = passphrase,
            groupOwnerAddress = groupOwnerAddress,
            groupOwnerPort = groupOwnerPort
        )
    }

    private fun writeString(dos: DataOutputStream, s: String, maxLength: Int) {
        val bytes = s.encodeToByteArray()
        require(bytes.size in 0..maxLength) { "String bytes out of bounds: ${bytes.size} (max $maxLength)" }
        dos.writeShort(bytes.size)
        dos.write(bytes)
    }

    private fun readString(dis: DataInputStream, maxLength: Int): String {
        val len = dis.readShort().toInt() and 0xFFFF
        require(len in 0..maxLength) { "String length out of bounds: $len (max $maxLength)" }
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return bytes.decodeToString()
    }
}
