package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

data class NetworkTransportState(
    val hasValidatedWifi: Boolean = false,
    val hasValidatedCellular: Boolean = false,
    val hasValidatedAnyNonVpn: Boolean = false
)

/**
 * Resolves underlying physical network keys while explicitly ignoring any active VPN transport
 * (`NetworkCapabilities.TRANSPORT_VPN`), preventing TUN open/close events from triggering
 * false network-switch reconnect loops.
 */
object ConnectivityHelper {

    fun isNotSuspended(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        } else {
            true
        }
    }

    private fun isValidatedNonVpn(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            isNotSuspended(caps)
    }

    fun resolveTransportState(
        cm: ConnectivityManager?,
        capsOverride: NetworkCapabilities? = null
    ): NetworkTransportState {
        var wifi = false
        var cellular = false
        var anyNonVpn = false

        fun record(caps: NetworkCapabilities?) {
            if (!isValidatedNonVpn(caps)) return
            anyNonVpn = true
            if (caps!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
        }

        record(capsOverride)
        if (cm != null) {
            record(underlyingNetworkCapabilities(cm))
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { net ->
                record(cm.getNetworkCapabilities(net))
            }
        }
        return NetworkTransportState(
            hasValidatedWifi = wifi,
            hasValidatedCellular = cellular,
            hasValidatedAnyNonVpn = anyNonVpn
        )
    }

    fun isPhysicalValidatedAndNotSuspended(cm: ConnectivityManager?): Boolean {
        val caps = underlyingNetworkCapabilities(cm) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            isNotSuspended(caps)
    }

    fun hasValidatedNonVpnNetwork(
        cm: ConnectivityManager?,
        capsOverride: NetworkCapabilities? = null
    ): Boolean = resolveTransportState(cm, capsOverride).hasValidatedAnyNonVpn

    fun isVpnNetwork(cm: ConnectivityManager?, network: Network?): Boolean {
        if (cm == null || network == null) return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    fun underlyingNetwork(cm: ConnectivityManager?): Network? {
        if (cm == null) return null
        val active = cm.activeNetwork
        if (active != null) {
            val activeCaps = cm.getNetworkCapabilities(active)
            if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        val all = cm.allNetworks
        return all.asSequence()
            .mapNotNull { net -> cm.getNetworkCapabilities(net)?.let { net to it } }
            .filter { (_, caps) ->
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            .sortedByDescending { (_, caps) ->
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
            }
            .firstOrNull()
            ?.first
    }

    fun underlyingNetworkCapabilities(cm: ConnectivityManager?): NetworkCapabilities? {
        if (cm == null) return null
        val active = cm.activeNetwork
        if (active != null) {
            val activeCaps = cm.getNetworkCapabilities(active)
            if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return activeCaps
            }
        }
        val net = underlyingNetwork(cm) ?: return null
        return cm.getNetworkCapabilities(net)
    }

    /**
     * Collects real IPv4 DNS servers of non-VPN networks (active network prioritized)
     * so Go-based cores like Psiphon don't fall back to 127.0.0.1:53 on Android.
     */
    fun nonVpnIpv4DnsServers(context: Context): List<String> = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val active = cm.activeNetwork
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks.sortedByDescending { it == active }
        nets.asSequence()
            .filter { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            .flatMap { net ->
                cm.getLinkProperties(net)?.dnsServers.orEmpty()
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .asSequence()
            }
            .filter { it != "0.0.0.0" && !it.startsWith("127.") }
            .distinct()
            .toList()
    }.getOrDefault(emptyList())

    fun currentNetworkKey(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = underlyingNetworkCapabilities(cm) ?: return "offline"
        return keyForCapabilities(context, caps)
    }

    @Suppress("UNUSED_PARAMETER")
    fun keyForCapabilities(context: Context, caps: NetworkCapabilities): String {
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    @Volatile
    private var lastMismatchLogToken: String = ""

    fun currentNetworkOperatorKey(
        context: Context,
        manualOverride: app.novavpn.domain.model.OperatorId = app.novavpn.domain.model.OperatorId.AUTO
    ): String {
        val netKey = currentNetworkKey(context)
        // D2: Wi-Fi network key must be independent of mobile SIM operator (no raw SSID stored).
        if (netKey == "wifi" && manualOverride == app.novavpn.domain.model.OperatorId.AUTO) {
            return "wifi"
        }
        val detected = OperatorDetector.detect(context, manualOverride)
        val token = detected.cacheKeyToken()
        if (token.startsWith("sim=") && token != lastMismatchLogToken) {
            lastMismatchLogToken = token
            app.novavpn.data.log.LogRepository.i(
                "OperatorKey",
                "Active data network differs from SIM: key=$netKey|$token simMccmnc=${detected.simMccmnc ?: "none"} netMccmnc=${detected.networkMccmnc ?: "none"}"
            )
        }
        return if (token.isNotBlank() && token != "other") "$netKey|$token" else netKey
    }

    fun hasGlobalIpv6Address(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = underlyingNetwork(cm) ?: return false
        val lp = cm.getLinkProperties(net) ?: return false
        lp.linkAddresses.any { linkAddr -> isGlobalIpv6Address(linkAddr.address) }
    }.getOrDefault(false)

    fun isGlobalIpv6Address(addr: InetAddress?): Boolean {
        if (addr !is Inet6Address) return false
        if (addr.isLinkLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isMulticastAddress ||
            addr.isSiteLocalAddress ||
            addr.isAnyLocalAddress
        ) {
            return false
        }
        val bytes = addr.address
        if (bytes.size != 16) return false
        // Exclude ULA fc00::/7 (RFC 4193)
        val firstByte = bytes[0].toInt() and 0xFF
        if ((firstByte and 0xFE) == 0xFC) return false
        return true
    }
}

/**
 * Discovers active local IPv4 addresses (Wi-Fi, Hotspot, USB tethering, Ethernet)
 * so LAN clients know the exact address to point at when Share Proxy to LAN is enabled.
 */
object LanShareHelper {
    data class Addr(val iface: String, val ip: String)

    fun addresses(): List<Addr> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .filterNot {
                it.name.startsWith("tun") ||
                    it.name.startsWith("dummy") ||
                    it.name.startsWith("rmnet") ||
                    it.name.startsWith("ccmni") ||
                    it.name.startsWith("v4-") ||
                    it.name.startsWith("clat")
            }
            .flatMap { nif ->
                nif.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .mapNotNull { addr -> addr.hostAddress?.takeIf { it.isNotBlank() }?.let { Addr(nif.name, it) } }
            }
            .distinctBy { it.ip }
    }.getOrDefault(emptyList())

    val fallbackHints: List<Addr> = listOf(
        Addr("wlan", "192.168.43.1"),
        Addr("wlan1", "192.168.43.1"),
        Addr("ap0", "192.168.43.1"),
        Addr("swlan0", "192.168.43.1"),
        Addr("rndis", "192.168.42.129")
    )

    fun isHotspotOrWifi(iface: String): Boolean =
        iface.startsWith("wlan") || iface.startsWith("swlan") || iface.startsWith("ap")

    fun isUsbOrEthernet(iface: String): Boolean =
        iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("eth")

    /**
     * S2: Allows only RFC1918 + link-local IPv4 ranges (10/8, 172.16/12, 192.168/16, 169.254/16).
     */
    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    /**
     * S2: Self-tests TCP reachability on each discovered LAN address for [port].
     */
    fun testReachability(
        port: Int,
        targets: List<Addr> = addresses(),
        timeoutMs: Int = 1_500
    ): List<Pair<Addr, Boolean>> {
        if (port !in 1..65535) return targets.map { it to false }
        return targets.map { addr ->
            val ok = runCatching {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(addr.ip, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
            addr to ok
        }
    }
}
