package app.novavpn.core.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import app.novavpn.domain.model.AppSettings
import app.novavpn.service.AutoConnectDecider
import app.novavpn.service.WifiSsidStatus
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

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

    fun isPhysicalValidatedAndNotSuspended(cm: ConnectivityManager?): Boolean {
        val caps = underlyingNetworkCapabilities(cm) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            isNotSuspended(caps)
    }

    fun hasValidatedNonVpnNetwork(
        cm: ConnectivityManager?,
        capsOverride: NetworkCapabilities? = null
    ): Boolean {
        if (capsOverride != null) {
            return !capsOverride.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                capsOverride.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                capsOverride.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capsOverride.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                isNotSuspended(capsOverride)
        }
        if (cm == null) return false
        if (isPhysicalValidatedAndNotSuspended(cm)) return true
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@any false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                isNotSuspended(caps)
        }
    }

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

    fun keyForCapabilities(context: Context, caps: NetworkCapabilities): String {
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val ssid = (resolveWifiSsid(context, caps) as? WifiSsidStatus.Known)?.ssid
                if (!ssid.isNullOrBlank()) "wifi:$ssid" else "wifi"
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    fun hasLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching { LocationManagerCompat.isLocationEnabled(lm) }.getOrDefault(false)
    }

    fun normalizeSsid(raw: String?): String? {
        val cleaned = raw?.trim()?.trim('"')?.trim() ?: return null
        if (cleaned.isBlank()) return null
        if (cleaned.equals("<unknown ssid>", ignoreCase = true)) return null
        if (cleaned.equals("0x", ignoreCase = true)) return null
        return cleaned
    }

    fun resolveWifiSsid(context: Context, capsOverride: NetworkCapabilities? = null): WifiSsidStatus {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return WifiSsidStatus.NotOnWifi
        val caps = if (capsOverride != null) {
            if (capsOverride.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return WifiSsidStatus.NotOnWifi
            capsOverride
        } else {
            underlyingNetworkCapabilities(cm)
        } ?: return WifiSsidStatus.NotOnWifi
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return WifiSsidStatus.NotOnWifi
        }
        val transportSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps.transportInfo as? WifiInfo)?.ssid?.let { normalizeSsid(it) }
        } else {
            null
        }
        val ssid = transportSsid ?: run {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            normalizeSsid(wm?.connectionInfo?.ssid)
        }
        if (ssid != null) {
            return WifiSsidStatus.Known(ssid)
        }
        val reason = when {
            !hasLocationPermission(context) -> "missing_location_permission"
            !isLocationEnabled(context) -> "location_disabled"
            else -> "unknown_ssid"
        }
        return WifiSsidStatus.Unknown(reason)
    }

    fun currentNetworkOperatorKey(
        context: Context,
        manualOverride: app.novavpn.domain.model.OperatorId = app.novavpn.domain.model.OperatorId.AUTO
    ): String {
        val netKey = currentNetworkKey(context)
        val detected = OperatorDetector.detect(context, manualOverride)
        val token = detected.cacheKeyToken()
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

    fun isUntrustedWifi(context: Context, settings: AppSettings): Boolean {
        val status = resolveWifiSsid(context)
        return AutoConnectDecider.isSsidUntrusted(status, settings.autoConnect.trustedWifiSsids).first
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
        Addr("rndis", "192.168.42.129")
    )

    fun isHotspotOrWifi(iface: String): Boolean =
        iface.startsWith("wlan") || iface.startsWith("swlan") || iface.startsWith("ap")

    fun isUsbOrEthernet(iface: String): Boolean =
        iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("eth")
}
