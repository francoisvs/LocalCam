package za.home.localcam

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import java.net.Inet4Address
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** A camera that answered the network search. */
data class FoundCamera(val mac: String, val ip: String, val name: String)

/**
 * Finds iCSee / Xiongmai cameras on the local network.
 * They answer a broadcast "who's there?" message on UDP port 34569 with their MAC and current IP.
 * Blocking: call from a background thread.
 */
object Discovery {
    private const val PORT = 34569
    private const val SEARCH_REQUEST = 1530
    private const val SEARCH_REPLY = 1531

    /** Short description of the last search, shown when nothing is found. */
    var lastInfo: String = ""
        private set

    @Synchronized
    fun search(context: Context, timeoutMs: Long = 3000): List<FoundCamera> {
        val found = LinkedHashMap<String, FoundCamera>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("localcam-search").apply { setReferenceCounted(false) }
        var socket: DatagramSocket? = null
        try {
            lock.acquire()
            val sock = openSocket()
            socket = sock
            sock.broadcast = true
            sock.soTimeout = 300

            // Make sure the search goes out over Wi-Fi, not mobile data
            val wifiNetwork = findWifiNetwork(context)
            try { wifiNetwork?.bindSocket(sock) } catch (e: Exception) { }

            val request = requestPacket()
            fun send(address: InetAddress) {
                try {
                    sock.send(DatagramPacket(request, request.size, address, PORT))
                } catch (e: Exception) { }
            }

            // 1) broadcast to everyone, 2) the Wi-Fi network's own broadcast address,
            // 3) every address in the network directly (works even if the phone filters broadcasts)
            val subnet = wifiNetwork?.let { subnetOf(context, it) }
            lastInfo = subnet?.let { "searched ${it.first}/${it.second}" } ?: "no Wi-Fi network found"
            repeat(2) { send(InetAddress.getByName("255.255.255.255")) }
            subnet?.let { (ownIp, prefix) ->
                val own = ipToInt(ownIp)
                val size = 1L shl (32 - prefix)
                val base = own.toLong() and (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
                send(intToIp(base + size - 1))
                if (size in 4L..1024L) {
                    for (i in 1 until size - 1) send(intToIp(base + i))
                }
            }

            val buffer = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    sock.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val camera = parse(packet.data, packet.length)
                Log.d("LocalCam", "search reply from ${packet.address}: ${camera ?: "not a camera answer"}")
                camera?.let { found[it.mac] = it }
            }
        } catch (e: Exception) {
            Log.w("LocalCam", "search failed", e)
            lastInfo = "search failed: ${e.message}"
        } finally {
            socket?.close()
            if (lock.isHeld) lock.release()
        }
        return found.values.toList()
    }

    private fun findWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    /** The phone's own Wi-Fi address and network size, e.g. ("192.168.1.50", 24). */
    private fun subnetOf(context: Context, network: Network): Pair<String, Int>? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val link = cm.getLinkProperties(network)?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address } ?: return null
        return link.address.hostAddress!! to link.prefixLength
    }

    private fun ipToInt(ip: String): Int =
        ip.split(".").fold(0) { acc, part -> (acc shl 8) or (part.toInt() and 0xFF) }

    private fun intToIp(value: Long): InetAddress {
        val v = value and 0xFFFFFFFFL
        return InetAddress.getByAddress(
            byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        )
    }

    private fun openSocket(): DatagramSocket =
        try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT)) // cameras often answer to this port by broadcast
            }
        } catch (e: Exception) {
            DatagramSocket() // fallback: still receives direct answers
        }

    /** 20-byte header: FF 00 .. message id 1530 (little-endian) .. length 0. */
    private fun requestPacket(): ByteArray {
        val b = ByteArray(20)
        b[0] = 0xFF.toByte()
        b[14] = (SEARCH_REQUEST and 0xFF).toByte()
        b[15] = ((SEARCH_REQUEST shr 8) and 0xFF).toByte()
        return b
    }

    private fun parse(data: ByteArray, length: Int): FoundCamera? {
        if (length < 20) return null
        val msgId = (data[14].toInt() and 0xFF) or ((data[15].toInt() and 0xFF) shl 8)
        if (msgId != SEARCH_REPLY) return null
        val jsonLen = (data[16].toInt() and 0xFF) or ((data[17].toInt() and 0xFF) shl 8) or
            ((data[18].toInt() and 0xFF) shl 16) or ((data[19].toInt() and 0xFF) shl 24)
        val end = minOf(length, 20 + jsonLen)
        if (end <= 20) return null
        return try {
            val text = String(data, 20, end - 20, Charsets.UTF_8).trim('\u0000', ' ', '\n', '\r')
            val info = JSONObject(text).optJSONObject("NetWork.NetCommon") ?: return null
            val mac = info.optString("MAC").lowercase()
            val ip = hexToIp(info.optString("HostIP")) ?: return null
            if (mac.isEmpty()) return null
            FoundCamera(mac = mac, ip = ip, name = info.optString("HostName").ifEmpty { ip })
        } catch (e: Exception) {
            null
        }
    }

    /** Cameras send the IP as little-endian hex, e.g. "0x0A01A8C0" = 192.168.1.10 */
    private fun hexToIp(hex: String): String? {
        val v = hex.removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: return null
        return "${v and 0xFF}.${(v shr 8) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 24) and 0xFF}"
    }
}
