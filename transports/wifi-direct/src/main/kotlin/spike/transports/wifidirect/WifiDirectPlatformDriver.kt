package spike.transports.wifidirect

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Platform driver interface for Wi-Fi Direct peer group negotiation (SPEC-006 §76).
 * Decouples the transport adapter from Android WifiP2pManager while supporting real TCP socket data transport.
 */
interface WifiDirectPlatformDriver {
    suspend fun createGroup(config: WifiDirectGroupConfig): WifiDirectGroupInfo
    suspend fun connectGroup(config: WifiDirectConnectConfig): WifiDirectGroupInfo
    suspend fun removeGroup()
}

data class WifiDirectGroupConfig(
    val groupOwnerIntent: Int = 15,
    val preferredPort: Int = 8988,
    val networkName: String? = null,
    val passphrase: String? = null
)

data class WifiDirectConnectConfig(
    val groupOwnerAddress: String,
    val groupOwnerPort: Int = 8988,
    val timeoutMs: Long = 15_000L
)

data class WifiDirectGroupInfo(
    val isGroupOwner: Boolean,
    val groupOwnerAddress: String,
    val groupOwnerPort: Int,
    val networkName: String? = null,
    val passphrase: String? = null
)

/**
 * Standard TCP socket implementation of Wi-Fi Direct driver (runs on JVM and Android).
 * Uses real OS network sockets for data plane communication.
 */
class SocketWifiDirectPlatformDriver(
    private val bindAddress: String = "127.0.0.1",
    private val defaultPort: Int = 0
) : WifiDirectPlatformDriver {

    private var activeServerSocket: ServerSocket? = null
    private var activeGroupInfo: WifiDirectGroupInfo? = null

    override suspend fun createGroup(config: WifiDirectGroupConfig): WifiDirectGroupInfo = withContext(Dispatchers.IO) {
        val server = ServerSocket()
        server.reuseAddress = true
        val portToBind = if (config.preferredPort > 0) config.preferredPort else defaultPort
        server.bind(InetSocketAddress(bindAddress, portToBind))
        activeServerSocket = server

        val info = WifiDirectGroupInfo(
            isGroupOwner = true,
            groupOwnerAddress = bindAddress,
            groupOwnerPort = server.localPort,
            networkName = config.networkName ?: "DIRECT-Spike-${server.localPort}",
            passphrase = config.passphrase ?: "spike-p2p-passphrase"
        )
        activeGroupInfo = info
        info
    }

    override suspend fun connectGroup(config: WifiDirectConnectConfig): WifiDirectGroupInfo = withContext(Dispatchers.IO) {
        val info = WifiDirectGroupInfo(
            isGroupOwner = false,
            groupOwnerAddress = config.groupOwnerAddress,
            groupOwnerPort = config.groupOwnerPort
        )
        activeGroupInfo = info
        info
    }

    override suspend fun removeGroup(): Unit = withContext(Dispatchers.IO) {
        activeServerSocket?.close()
        activeServerSocket = null
        activeGroupInfo = null
    }

    fun getServerSocket(): ServerSocket? = activeServerSocket
}
