package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.NetworkScanRecord
import app.novavpn.domain.model.NetworkTransportKind
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class NetworkFingerprint(
    val key: String,
    val label: String,
    val labelFa: String,
    val transport: NetworkTransportKind,
    val mccmnc: String? = null,
    val operatorName: String? = null,
    val ssidHash: String? = null,
    val isp: String? = null,
    val asn: String? = null,
    val underlyingNetwork: Network? = null
)

/**
 * Resolves underlying physical network keys while explicitly ignoring any active VPN transport
 * (`NetworkCapabilities.TRANSPORT_VPN`), preventing TUN open/close events from triggering
 * false network-switch reconnect loops.
 */
object ConnectivityHelper {

    private val cachedIspByScope = ConcurrentHashMap<String, Pair<String?, String?>>()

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
                val wm = context.applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val ssid = wm?.connectionInfo?.ssid?.trim('"')
                if (!ssid.isNullOrBlank() && ssid != "<unknown ssid>") "wifi:$ssid" else "wifi"
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    fun isUntrustedWifi(context: Context, settings: AppSettings): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = underlyingNetworkCapabilities(cm) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val ssid = wm?.connectionInfo?.ssid?.trim('"') ?: return true
        if (ssid == "<unknown ssid>" || ssid.isBlank()) return true
        return settings.autoConnect.trustedWifiSsids.none { it.equals(ssid, ignoreCase = true) }
    }

    fun cacheResolvedIsp(network: Network?, ssid: String?, isp: String?, asn: String?) {
        if (isp.isNullOrBlank() && asn.isNullOrBlank()) return
        val netScope = network?.networkHandle?.toString()
        if (!netScope.isNullOrBlank()) {
            cachedIspByScope["net:$netScope"] = isp to asn
        }
        val ssidHash = hashReadableSsid(ssid)
        if (ssidHash != "none") {
            cachedIspByScope["ssid:$ssidHash"] = isp to asn
        }
    }

    /**
     * Computes a stable fingerprint for the current physical (non-VPN) network without requesting
     * any new or runtime-protected permissions.
     */
    fun fingerprint(
        context: Context,
        publicIsp: String? = null,
        publicAsn: String? = null,
        storedRecords: Map<String, NetworkScanRecord> = emptyMap()
    ): NetworkFingerprint {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val underlyingNet = underlyingNetwork(cm)
        val caps = underlyingNet?.let { cm?.getNetworkCapabilities(it) } ?: underlyingNetworkCapabilities(cm)
        if (caps == null) {
            return NetworkFingerprint(
                key = "offline",
                label = "Offline",
                labelFa = "آفلاین",
                transport = NetworkTransportKind.OFFLINE,
                underlyingNetwork = null
            )
        }

        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportKind.MOBILE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransportKind.ETHERNET
            else -> NetworkTransportKind.OTHER
        }

        if (transport == NetworkTransportKind.MOBILE) {
            val (mccMnc, systemOpName) = readDefaultDataSimOperator(context)
            val cached = underlyingNet?.networkHandle?.let { cachedIspByScope["net:$it"] }
            val effectiveIsp = publicIsp?.takeIf { it.isNotBlank() } ?: cached?.first
            val effectiveAsn = publicAsn?.takeIf { it.isNotBlank() } ?: cached?.second
            return buildNetworkFingerprint(
                transport = NetworkTransportKind.MOBILE,
                mccmnc = mccMnc,
                systemOperatorName = systemOpName,
                rawSsid = null,
                publicIsp = effectiveIsp,
                publicAsn = effectiveAsn,
                underlyingNetwork = underlyingNet
            )
        }

        val rawSsid = if (transport == NetworkTransportKind.WIFI) readWifiSsidSafely(context) else null
        val ssidHash = if (transport == NetworkTransportKind.WIFI) hashReadableSsid(rawSsid) else null
        val cached = (ssidHash?.takeIf { it != "none" }?.let { cachedIspByScope["ssid:$it"] })
            ?: underlyingNet?.networkHandle?.let { cachedIspByScope["net:$it"] }

        var effectiveIsp = publicIsp?.takeIf { it.isNotBlank() } ?: cached?.first
        var effectiveAsn = publicAsn?.takeIf { it.isNotBlank() } ?: cached?.second

        // If public ISP/ASN is not yet resolved for Wi-Fi, match a known stored Wi-Fi scan by SSID hash
        if (transport == NetworkTransportKind.WIFI &&
            effectiveIsp.isNullOrBlank() &&
            effectiveAsn.isNullOrBlank() &&
            !ssidHash.isNullOrBlank() &&
            ssidHash != "none" &&
            storedRecords.isNotEmpty()
        ) {
            val matched = storedRecords.values
                .filter { it.transport == NetworkTransportKind.WIFI && it.fingerprintKey.endsWith("|$ssidHash") }
                .maxByOrNull { it.scannedAtEpochMs }
            if (matched != null) {
                effectiveIsp = matched.isp
                effectiveAsn = matched.asn
                return NetworkFingerprint(
                    key = matched.fingerprintKey,
                    label = matched.label,
                    labelFa = matched.labelFa,
                    transport = NetworkTransportKind.WIFI,
                    ssidHash = ssidHash,
                    isp = effectiveIsp,
                    asn = effectiveAsn,
                    underlyingNetwork = underlyingNet
                )
            }
        }

        return buildNetworkFingerprint(
            transport = transport,
            mccmnc = null,
            systemOperatorName = null,
            rawSsid = rawSsid,
            publicIsp = effectiveIsp,
            publicAsn = effectiveAsn,
            underlyingNetwork = underlyingNet
        )
    }

    private fun readDefaultDataSimOperator(context: Context): Pair<String?, String?> = runCatching {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return null to null
        val dataSubId = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
            .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val dataTm = if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            runCatching { tm.createForSubscriptionId(dataSubId) }.getOrNull() ?: tm
        } else {
            tm
        }
        val mccmnc = dataTm.networkOperator?.trim()?.takeIf { it.length >= 5 && it.all(Char::isDigit) }
            ?: tm.networkOperator?.trim()?.takeIf { it.length >= 5 && it.all(Char::isDigit) }
        val opName = dataTm.networkOperatorName?.trim()?.takeIf { it.isNotBlank() }
            ?: tm.networkOperatorName?.trim()?.takeIf { it.isNotBlank() }
        mccmnc to opName
    }.getOrDefault(null to null)

    @Suppress("DEPRECATION")
    private fun readWifiSsidSafely(context: Context): String? = runCatching {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        val raw = wm.connectionInfo?.ssid?.trim('"')?.trim() ?: return null
        if (raw.isBlank() || raw.equals("<unknown ssid>", ignoreCase = true)) null else raw
    }.getOrNull()

    fun sha256First8Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    fun buildNetworkProfileId(fingerprintKey: String): String =
        "netprofile-${sha256First8Hex(fingerprintKey)}"

    fun hashReadableSsid(rawSsid: String?): String {
        val clean = rawSsid?.trim()?.trim('"')
        if (clean.isNullOrBlank() || clean.equals("<unknown ssid>", ignoreCase = true)) return "none"
        return sha256First8Hex(clean)
    }

    /**
     * Pure MCC-MNC operator naming helper (EN, FA) per B1.
     */
    fun operatorNamesForMccMnc(mccmnc: String?, systemOperatorName: String?): Pair<String, String> {
        val cleanCode = mccmnc?.trim()?.replace("-", "")
        return when (cleanCode) {
            "43211" -> "Hamrah-e Aval (MCI)" to "همراه اول (MCI)"
            "43235" -> "Irancell" to "ایرانسل"
            "43220" -> "Rightel" to "رایتل"
            else -> {
                val cleanSystem = systemOperatorName?.trim()?.takeIf { it.isNotBlank() }
                if (cleanSystem != null) {
                    cleanSystem to cleanSystem
                } else if (!cleanCode.isNullOrBlank()) {
                    "Mobile ($cleanCode)" to "موبایل ($cleanCode)"
                } else {
                    "Mobile Network" to "شبکه موبایل"
                }
            }
        }
    }

    fun slugifyToken(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isBlank()) return "unknown"
        val replaced = clean.replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return replaced.ifBlank { "unknown" }.take(36)
    }

    fun buildNetworkFingerprint(
        transport: NetworkTransportKind,
        mccmnc: String? = null,
        systemOperatorName: String? = null,
        rawSsid: String? = null,
        publicIsp: String? = null,
        publicAsn: String? = null,
        underlyingNetwork: Network? = null
    ): NetworkFingerprint {
        val cleanIsp = publicIsp?.trim()?.takeIf { it.isNotBlank() }
        val cleanAsn = publicAsn?.trim()?.takeIf { it.isNotBlank() }
        val normalizedMccMnc = mccmnc?.trim()?.replace("-", "")?.takeIf { it.length >= 5 && it.all(Char::isDigit) }

        return when (transport) {
            NetworkTransportKind.OFFLINE -> NetworkFingerprint(
                key = "offline",
                label = "Offline",
                labelFa = "آفلاین",
                transport = NetworkTransportKind.OFFLINE,
                underlyingNetwork = null
            )
            NetworkTransportKind.MOBILE -> {
                if (normalizedMccMnc != null) {
                    val (labelEn, labelFa) = operatorNamesForMccMnc(normalizedMccMnc, systemOperatorName)
                    NetworkFingerprint(
                        key = "cell:$normalizedMccMnc",
                        label = labelEn,
                        labelFa = labelFa,
                        transport = NetworkTransportKind.MOBILE,
                        mccmnc = normalizedMccMnc,
                        operatorName = systemOperatorName,
                        isp = cleanIsp,
                        asn = cleanAsn,
                        underlyingNetwork = underlyingNetwork
                    )
                } else {
                    val fallbackToken = slugifyToken(cleanAsn ?: cleanIsp ?: systemOperatorName)
                    val fallbackLabel = cleanIsp ?: systemOperatorName?.takeIf { it.isNotBlank() } ?: "Mobile Network"
                    val fallbackLabelFa = cleanIsp ?: systemOperatorName?.takeIf { it.isNotBlank() } ?: "شبکه موبایل"
                    NetworkFingerprint(
                        key = "cell:$fallbackToken",
                        label = fallbackLabel,
                        labelFa = fallbackLabelFa,
                        transport = NetworkTransportKind.MOBILE,
                        mccmnc = null,
                        operatorName = systemOperatorName,
                        isp = cleanIsp,
                        asn = cleanAsn,
                        underlyingNetwork = underlyingNetwork
                    )
                }
            }
            NetworkTransportKind.WIFI -> {
                val ssidHash = hashReadableSsid(rawSsid)
                val asnOrIsp = slugifyToken(cleanAsn ?: cleanIsp)
                val ispDisplay = cleanIsp ?: cleanAsn
                val labelEn = if (ispDisplay != null) "Wi-Fi: $ispDisplay" else "Wi-Fi"
                val labelFa = if (ispDisplay != null) "وای‌فای: $ispDisplay" else "وای‌فای"
                NetworkFingerprint(
                    key = "wifi:$asnOrIsp|$ssidHash",
                    label = labelEn,
                    labelFa = labelFa,
                    transport = NetworkTransportKind.WIFI,
                    ssidHash = ssidHash,
                    isp = cleanIsp,
                    asn = cleanAsn,
                    underlyingNetwork = underlyingNetwork
                )
            }
            NetworkTransportKind.ETHERNET,
            NetworkTransportKind.OTHER -> {
                val asnToken = slugifyToken(cleanAsn ?: cleanIsp)
                val ispDisplay = cleanIsp ?: cleanAsn
                val baseEn = if (transport == NetworkTransportKind.ETHERNET) "Ethernet" else "Network"
                val baseFa = if (transport == NetworkTransportKind.ETHERNET) "اترنت" else "شبکه"
                NetworkFingerprint(
                    key = "other:$asnToken",
                    label = if (ispDisplay != null) "$baseEn: $ispDisplay" else baseEn,
                    labelFa = if (ispDisplay != null) "$baseFa: $ispDisplay" else baseFa,
                    transport = transport,
                    isp = cleanIsp,
                    asn = cleanAsn,
                    underlyingNetwork = underlyingNetwork
                )
            }
        }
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
