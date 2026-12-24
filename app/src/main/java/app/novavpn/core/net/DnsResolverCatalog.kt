package app.novavpn.core.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

data class DnsResolverProbeResult(
    val ip: String,
    val label: String,
    val latencyMs: Long?,
    val reachable: Boolean
)

/**
 * Curated public DNS resolver catalog and fast UDP/TCP scanner (NOVA-ROUND6 R6-c, R8-3).
 * Excludes private/special/loopback IP ranges and ranks reachable resolvers by latency.
 */
object DnsResolverCatalog {

    val PUBLIC_RESOLVERS: List<Pair<String, String>> = listOf(
        "1.1.1.1" to "Cloudflare",
        "1.0.0.1" to "Cloudflare Alt",
        "8.8.8.8" to "Google",
        "8.8.4.4" to "Google Alt",
        "9.9.9.9" to "Quad9",
        "149.112.112.112" to "Quad9 Alt",
        "208.67.222.222" to "OpenDNS",
        "208.67.220.220" to "OpenDNS Alt",
        "94.140.14.14" to "AdGuard",
        "94.140.15.15" to "AdGuard Alt",
        "76.76.2.0" to "Control D",
        "76.76.10.0" to "Control D Alt",
        "4.2.2.4" to "Level3",
        "185.228.168.9" to "CleanBrowsing",
        "77.88.8.8" to "Yandex",
        "64.6.64.6" to "Verisign",
        "199.85.126.10" to "Norton",
        "84.200.69.80" to "DNS.WATCH",
        "195.46.39.39" to "SafeDNS",
        "9.9.9.11" to "Quad9 ECS"
    )

    fun isSpecialIp(ip: String): Boolean {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return true
        val o = parts.map { it.toIntOrNull() ?: return true }
        if (o.any { it !in 0..255 }) return true
        return when {
            o[0] == 0 -> true
            o[0] == 10 -> true
            o[0] == 127 -> true
            o[0] == 100 && o[1] in 64..127 -> true
            o[0] == 169 && o[1] == 254 -> true
            o[0] == 172 && o[1] in 16..31 -> true
            o[0] == 192 && o[1] == 168 -> true
            o[0] >= 224 -> true
            else -> false
        }
    }

    /**
     * Ranks results with reachable resolvers first, sorted ascending by latency.
     */
    fun rankResults(results: List<DnsResolverProbeResult>, limit: Int = 20): List<DnsResolverProbeResult> =
        results
            .filterNot { isSpecialIp(it.ip) }
            .sortedWith(
                compareByDescending<DnsResolverProbeResult> { it.reachable }
                    .thenBy { it.latencyMs ?: Long.MAX_VALUE }
            )
            .take(limit.coerceAtLeast(1))

    /**
     * Minimal RFC 1035 DNS A-query packet builder for [domain].
     */
    fun buildDnsQuery(domain: String, txId: Int = 0x4E56): ByteArray {
        val labels = domain.trim().trimEnd('.').split(".").filter { it.isNotEmpty() }
        val buf = mutableListOf<Byte>()
        fun addShort(v: Int) {
            buf += ((v shr 8) and 0xFF).toByte()
            buf += (v and 0xFF).toByte()
        }
        addShort(txId)
        addShort(0x0100) // recursion desired
        addShort(1) // QDCOUNT
        addShort(0) // ANCOUNT
        addShort(0) // NSCOUNT
        addShort(0) // ARCOUNT
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            buf += bytes.size.toByte()
            bytes.forEach { buf += it }
        }
        buf += 0.toByte()
        addShort(1) // QTYPE = A
        addShort(1) // QCLASS = IN
        return buf.toByteArray()
    }

    fun probeUdp(
        ip: String,
        label: String,
        domain: String = "example.com",
        port: Int = 53,
        timeoutMs: Int = 1_500
    ): DnsResolverProbeResult {
        if (isSpecialIp(ip)) return DnsResolverProbeResult(ip, label, null, false)
        val start = System.nanoTime()
        return runCatching {
            val query = buildDnsQuery(domain)
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val addr = InetAddress.getByName(ip)
                socket.send(DatagramPacket(query, query.size, addr, port))
                val respBuf = ByteArray(512)
                val resp = DatagramPacket(respBuf, respBuf.size)
                socket.receive(resp)
                val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                DnsResolverProbeResult(ip, label, ms, resp.length >= 12)
            }
        }.getOrElse {
            DnsResolverProbeResult(ip, label, null, false)
        }
    }

    fun probeTcp(
        ip: String,
        label: String,
        port: Int = 53,
        timeoutMs: Int = 1_500
    ): DnsResolverProbeResult {
        if (isSpecialIp(ip)) return DnsResolverProbeResult(ip, label, null, false)
        val start = System.nanoTime()
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                DnsResolverProbeResult(ip, label, ms, true)
            }
        }.getOrElse {
            DnsResolverProbeResult(ip, label, null, false)
        }
    }
}
