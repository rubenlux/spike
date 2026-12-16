package spike.transports.ble

import java.io.IOException
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener

/**
 * Adapts a [BleChannel] (L2CAP CoC or GATT framed channel) to a [SecureSessionTransport]
 * suitable for SPEC-005 secure session bootstrapping over Bluetooth Low Energy.
 */
fun BleChannel.asSecureSessionTransport(): SecureSessionTransport = object : SecureSessionTransport {
    override suspend fun sendOpaqueFrame(frame: ByteArray) {
        if (!isOpen) {
            throw IOException("BleChannel $channelId is closed; cannot send frame")
        }
        write(frame)
    }

    override suspend fun receiveOpaqueFrame(): ByteArray {
        if (!isOpen) {
            throw IOException("BleChannel $channelId is closed; cannot receive frame")
        }
        val data = read()
        if (data.isEmpty() && !isOpen) {
            throw IOException("BleChannel $channelId closed while receiving frame")
        }
        return data
    }

    override fun close() {
        this@asSecureSessionTransport.close()
    }

    override fun getState(): String = if (isOpen) "OPEN" else "CLOSED"

    override fun subscribeEvents(listener: TransportEventListener) {
        // No-op or adapter event forwarding
    }
}
