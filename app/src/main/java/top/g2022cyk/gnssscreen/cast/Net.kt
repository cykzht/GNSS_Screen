package top.g2022cyk.gnssscreen.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Arrays

/**
 * 找仪表、验链路。
 *
 * 仪表开启投屏后自己是热点/组主，手机连上去拿到的网关就是它（P2P 组主一般是 192.168.49.1，
 * 手机热点式的一般是 192.168.43.1 / 192.168.1.1）。所以"自动检测"不需要扫全网段，
 * 取默认路由的网关就够了；取不到再让用户手动填。
 */
object Net {

    fun wifiGateway(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        cm.allNetworks.forEach { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@forEach
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@forEach
            val link = cm.getLinkProperties(network) ?: return@forEach
            link.routes.forEach { route ->
                if (route.isDefaultRoute) {
                    route.gateway?.let { if (it is Inet4Address) return it.hostAddress }
                }
            }
        }
        // 兜底：老的 DhcpInfo，部分定制 ROM 上 LinkProperties 拿不到网关
        @Suppress("DEPRECATION")
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val gateway = wifi?.dhcpInfo?.gateway ?: 0
        if (gateway != 0) {
            return "${gateway and 0xFF}.${(gateway shr 8) and 0xFF}." +
                "${(gateway shr 16) and 0xFF}.${(gateway shr 24) and 0xFF}"
        }
        return null
    }

    /** 本机在 Wi-Fi 上的地址，用来判断"是不是根本没连上仪表的网络"。 */
    fun localWifiIp(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        cm.allNetworks.forEach { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@forEach
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@forEach
            val link = cm.getLinkProperties(network) ?: return@forEach
            link.linkAddresses.forEach { address ->
                val host = address.address
                if (host is Inet4Address && !host.isLoopbackAddress) return host.hostAddress
            }
        }
        return null
    }

    /**
     * 给目标发一个 RTCP 心跳，等 20 字节 pong。
     * 只用来做"这个地址是不是仪表"的判断，不需要连上编码器。
     */
    fun probe(host: String, timeoutMs: Int = 700): Boolean {
        val socket = try {
            DatagramSocket().apply { soTimeout = timeoutMs }
        } catch (_: Exception) {
            return false
        }
        return try {
            val address = InetAddress.getByName(host)
            val data = ByteArray(20)
            Arrays.fill(data, 0)
            data[0] = 0x85.toByte()
            data[1] = 0xCC.toByte()
            data[3] = 4
            data[19] = 2
            socket.send(DatagramPacket(data, data.size, address, RtpSender.CONTROL_PORT))
            val reply = ByteArray(64)
            val packet = DatagramPacket(reply, reply.size)
            socket.receive(packet)
            packet.length == 20 &&
                reply[0] == 0x85.toByte() &&
                reply[1] == 0xCC.toByte() &&
                reply[3] == 4.toByte()
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: Exception) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }
}
