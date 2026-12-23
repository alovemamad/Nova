// Adapted from mirarr-app/network-checker (GPL-3.0), DNS provider benchmarking and poisoning detection
package app.novavpn.core.net.diag

import app.novavpn.core.net.NetworkProfiler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class DnsProviderKind {
    SYSTEM,
    PLAIN_TCP,
    DOH,
    DOT
}

data class DnsProviderSpec(
    val id: String,
    val label: String,
    val kind: DnsProviderKind,
    val server: String,
    val port: Int
)

data class DnsProviderProbeResult(
    val spec: DnsProviderSpec,
    val success: Boolean,
    val latencyMs: Long?,
    val poisoned: Boolean = false,
    val resolvedIps: List<String> = emptyList(),
    val error: String? = null
)

data class DnsAnalysisReport(
    val results: List<DnsProviderProbeResult>,
    val recommended: DnsProviderProbeResult?,
    val systemPoisoned: Boolean
)

fun interface DnsProviderBackend {
    suspend fun query(spec: DnsProviderSpec, domain: String, timeoutMs: Int): DnsProviderProbeResult
}

/**
 * X2.2 DNS provider analyzer comparing system, 1.1.1.1, 8.8.8.8, 9.9.9.9, Quad9 DoH, and DoT.
 * Detects poisoned/private filter-page answers (e.g. 10.10.34.x) and recommends best working resolver.
 */
object DnsProviderAnalyzer {

    val DEFAULT_PROVIDERS: List<DnsProviderSpec> = listOf(
        DnsProviderSpec("system", "System DNS", DnsProviderKind.SYSTEM, "system", 53),
        DnsProviderSpec("cf_1111", "Cloudflare 1.1.1.1", DnsProviderKind.PLAIN_TCP, "1.1.1.1", 53),
        DnsProviderSpec("google_8888", "Google 8.8.8.8", DnsProviderKind.PLAIN_TCP, "8.8.8.8", 53),
        DnsProviderSpec("quad9_9999", "Quad9 9.9.9.9", DnsProviderKind.PLAIN_TCP, "9.9.9.9", 53),
        DnsProviderSpec("opendns_208", "OpenDNS 208.67.222.222", DnsProviderKind.PLAIN_TCP, "208.67.222.222", 53),
        DnsProviderSpec("quad9_doh", "Quad9 DoH", DnsProviderKind.DOH, "dns.quad9.net", 443),
        DnsProviderSpec("cf_dot", "Cloudflare DoT", DnsProviderKind.DOT, "1.1.1.1", 853)
    )

    suspend fun analyze(
        providers: List<DnsProviderSpec> = DEFAULT_PROVIDERS,
        testDomain: String = "example.com",
        timeoutMs: Int = 2_000,
        backend: DnsProviderBackend = DefaultDnsProviderBackend
    ): DnsAnalysisReport = coroutineScope {
        val results = providers.map { spec ->
            async {
                try {
                    backend.query(spec, testDomain, timeoutMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    DnsProviderProbeResult(
                        spec = spec,
                        success = false,
                        latencyMs = null,
                        error = t.message
                    )
                }
            }
        }.awaitAll()

        val systemPoisoned = results.firstOrNull { it.spec.kind == DnsProviderKind.SYSTEM }?.poisoned == true
        val recommended = results
            .filter { it.success && !it.poisoned }
            .sortedWith(
                compareBy<DnsProviderProbeResult> {
                    when (it.spec.kind) {
                        DnsProviderKind.DOH -> 0
                        DnsProviderKind.DOT -> 1
                        DnsProviderKind.PLAIN_TCP -> 2
                        DnsProviderKind.SYSTEM -> 3
                    }
                }.thenBy { it.latencyMs ?: Long.MAX_VALUE }
            )
            .firstOrNull()

        DnsAnalysisReport(
            results = results,
            recommended = recommended,
            systemPoisoned = systemPoisoned
        )
    }

    fun hasPoisonedAnswer(ips: List<String>): Boolean =
        ips.any { NetworkProfiler.isPoisonedAnswer(it) }
}

object DefaultDnsProviderBackend : DnsProviderBackend {
    override suspend fun query(
        spec: DnsProviderSpec,
        domain: String,
        timeoutMs: Int
    ): DnsProviderProbeResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        when (spec.kind) {
            DnsProviderKind.SYSTEM -> querySystem(spec, domain, t0)
            DnsProviderKind.PLAIN_TCP -> queryTcpDns(spec, domain, timeoutMs, t0)
            DnsProviderKind.DOH -> queryDoh(spec, domain, timeoutMs, t0)
            DnsProviderKind.DOT -> queryDot(spec, timeoutMs, t0)
        }
    }

    private fun querySystem(spec: DnsProviderSpec, domain: String, t0: Long): DnsProviderProbeResult =
        try {
            val ips = InetAddress.getAllByName(domain).mapNotNull { it.hostAddress }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            DnsProviderProbeResult(
                spec = spec,
                success = ips.isNotEmpty(),
                latencyMs = ms,
                poisoned = DnsProviderAnalyzer.hasPoisonedAnswer(ips),
                resolvedIps = ips
            )
        } catch (t: Throwable) {
            DnsProviderProbeResult(spec, false, null, error = t.message)
        }

    private fun queryTcpDns(
        spec: DnsProviderSpec,
        domain: String,
        timeoutMs: Int,
        t0: Long
    ): DnsProviderProbeResult {
        var sock: Socket? = null
        return try {
            val txId = 0x51A2
            val framed = NetworkProfiler.buildTcpDnsQueryFrame(domain, txId)
            sock = Socket()
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(spec.server, spec.port), timeoutMs)
            sock.getOutputStream().apply { write(framed); flush() }
            val dis = DataInputStream(sock.getInputStream())
            val len = dis.readUnsignedShort()
            if (len !in 12..4096) return DnsProviderProbeResult(spec, false, null, error = "invalid_len")
            val reply = ByteArray(len)
            dis.readFully(reply)
            val valid = NetworkProfiler.isValidDnsReply(reply, len, txId)
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            DnsProviderProbeResult(spec = spec, success = valid, latencyMs = ms)
        } catch (t: Throwable) {
            DnsProviderProbeResult(spec, false, null, error = t.message)
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun queryDoh(
        spec: DnsProviderSpec,
        domain: String,
        timeoutMs: Int,
        t0: Long
    ): DnsProviderProbeResult {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = Socket().apply { soTimeout = timeoutMs }
            raw.connect(InetSocketAddress(spec.server, spec.port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            ssl = (factory.createSocket(raw, spec.server, spec.port, true) as SSLSocket).apply {
                soTimeout = timeoutMs
                val p = sslParameters
                p.serverNames = listOf(SNIHostName(spec.server))
                sslParameters = p
                startHandshake()
            }
            val req = "GET /dns-query?name=$domain&type=A HTTP/1.1\r\nHost: ${spec.server}\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n"
            ssl.outputStream.apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val buf = ByteArray(512)
            val read = ssl.inputStream.read(buf)
            val body = if (read > 0) String(buf, 0, read, Charsets.US_ASCII) else ""
            val ok = body.contains("200") || body.contains("Answer")
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            DnsProviderProbeResult(spec, ok, ms)
        } catch (t: Throwable) {
            DnsProviderProbeResult(spec, false, null, error = t.message)
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    private fun queryDot(spec: DnsProviderSpec, timeoutMs: Int, t0: Long): DnsProviderProbeResult {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = Socket().apply { soTimeout = timeoutMs }
            raw.connect(InetSocketAddress(spec.server, spec.port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            ssl = (factory.createSocket(raw, spec.server, spec.port, true) as SSLSocket).apply {
                soTimeout = timeoutMs
                startHandshake()
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            DnsProviderProbeResult(spec, true, ms)
        } catch (t: Throwable) {
            DnsProviderProbeResult(spec, false, null, error = t.message)
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }
}
