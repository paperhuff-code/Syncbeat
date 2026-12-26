package com.syncbeat.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class HostEndpoint(
    val hostIp: String,
    val port: Int,
)

object NetworkUtils {
    private const val DEFAULT_PORT = 48210
    private val IGNORED_IFACE_PREFIXES = listOf("rmnet", "ccmni", "tun", "ppp", "dummy", "lo", "sit", "ip6")
    private val sessionCounter = AtomicInteger(Random.nextInt(1, 0x7000_0000))

    /**
     * Generates a non-zero session ID seeded randomly on process start so stale
     * UDP packets from prior sessions or app restarts cannot collide.
     */
    fun nextSessionId(): Int {
        while (true) {
            val next = sessionCounter.incrementAndGet() and 0x7FFF_FFFF
            if (next != 0) return next
        }
    }

    /**
     * Returns the Host's local RFC 1918 IPv4 address for Wi-Fi or Mobile Hotspot.
     *
     * Intentionally enumerates NetworkInterface BEFORE ConnectivityManager.activeNetwork
     * because when the Host runs Mobile Data + Mobile Hotspot simultaneously,
     * activeNetwork points at cellular (rmnet*) rather than the softAP (swlan* or ap*) interface.
     */
    fun getLocalLanIpv4(context: Context): String? {
        data class Candidate(val priority: Int, val ip: String)
        val candidates = mutableListOf<Candidate>()

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val name = iface.name.orEmpty().lowercase()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                if (IGNORED_IFACE_PREFIXES.any { name.startsWith(it) }) continue

                val priority = when {
                    name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
                    name.startsWith("wlan") -> 1
                    else -> 2
                }

                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && isPrivateLanIpv4(addr)) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            candidates.add(Candidate(priority, ip))
                        }
                    }
                }
            }
        }

        candidates.minByOrNull { it.priority }?.let { return it.ip }

        // Last-resort fallback: inspect only TRANSPORT_WIFI networks (never cellular activeNetwork).
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val wifiNetwork = findWifiNetwork(cm) ?: return null
        val lp = cm.getLinkProperties(wifiNetwork) ?: return null
        return lp.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { isPrivateLanIpv4(it) }
            ?.hostAddress
    }

    /**
     * Finds the active TRANSPORT_WIFI Network even when it has no internet access
     * (e.g., joined to the Host's offline Mobile Hotspot).
     */
    fun findWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return findWifiNetwork(cm)
    }

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(cm: ConnectivityManager): Network? {
        var fallback: Network? = null
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = cm.getLinkProperties(network)
            if (lp != null && lp.linkAddresses.any { it.address is Inet4Address }) {
                return network
            }
            if (fallback == null) {
                fallback = network
            }
        }
        return fallback
    }

    /**
     * Reads the IPv4 default gateway of the TRANSPORT_WIFI network (Host Mobile Hotspot IP
     * when the Client is connected to the Host's softAP).
     */
    fun getWifiGatewayIpv4(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val wifiNetwork = findWifiNetwork(cm) ?: return null
        val lp = cm.getLinkProperties(wifiNetwork) ?: return null

        val defaultGateway = lp.routes.firstOrNull { route ->
            route.isDefaultRoute &&
                route.gateway is Inet4Address &&
                !route.gateway!!.isAnyLocalAddress &&
                !route.gateway!!.isLoopbackAddress
        }?.gateway?.hostAddress
        if (!defaultGateway.isNullOrBlank()) {
            return defaultGateway
        }

        return lp.routes.firstOrNull { route ->
            route.destination.prefixLength == 0 &&
                route.gateway is Inet4Address &&
                !route.gateway!!.isAnyLocalAddress &&
                !route.gateway!!.isLoopbackAddress
        }?.gateway?.hostAddress
    }

    /**
     * Binds a Client TCP Socket to the TRANSPORT_WIFI Network so Android never routes
     * SyncBeat over cellular when the hotspot has no internet connectivity.
     */
    fun bindSocketToWifi(context: Context, socket: Socket): Boolean {
        val wifi = findWifiNetwork(context) ?: return false
        wifi.bindSocket(socket)
        return true
    }

    /**
     * Binds a native C++ Client UDP socket fd to the TRANSPORT_WIFI Network via a dup'd
     * ParcelFileDescriptor (fwmark/sk_mark is stored on the shared kernel socket).
     */
    fun bindUdpFdToWifi(context: Context, nativeFd: Int): Boolean {
        if (nativeFd < 0) return false
        val wifi = findWifiNetwork(context) ?: return false
        ParcelFileDescriptor.fromFd(nativeFd).use { pfd ->
            wifi.bindSocket(pfd.fileDescriptor)
        }
        return true
    }

    fun parseHostEndpoint(rawInput: String, defaultPort: Int = DEFAULT_PORT): HostEndpoint? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        val hostPart: String
        val portPart: Int
        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx >= 0) {
            hostPart = trimmed.substring(0, colonIdx).trim()
            val parsedPort = trimmed.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
            if (parsedPort !in 1..65535) return null
            portPart = parsedPort
        } else {
            hostPart = trimmed
            portPart = defaultPort
        }

        if (!isValidIpv4Literal(hostPart)) return null
        return HostEndpoint(hostIp = hostPart, port = portPart)
    }

    private fun isPrivateLanIpv4(addr: Inet4Address): Boolean =
        !addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr.isSiteLocalAddress

    private fun isValidIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) {
                false
            } else {
                val n = part.toIntOrNull() ?: return false
                n in 0..255
            }
        }
    }
}
