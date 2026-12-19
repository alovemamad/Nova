// Adapted from mirarr-app/network-checker (GPL-3.0), TLS interception and Cloudflare trace diagnostics
package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.MasquePresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class TlsChainObservation(
    val host: String,
    val sni: String,
    val handshakeOk: Boolean,
    val chainLength: Int = 0,
    val issuerSummary: String = "",
    val interceptedSuspected: Boolean = false,
    val interceptReason: String? = null,
    val error: String? = null
)

data class CloudflareTraceHealth(
    val ok: Boolean,
    val colo: String? = null,
    val ip: String? = null,
    val loc: String? = null,
    val warp: String? = null,
    val error: String? = null
)

interface TlsAnalysisBackend {
    suspend fun inspectTls(host: String, sni: String, port: Int, timeoutMs: Int): TlsChainObservation
    suspend fun fetchCloudflareTrace(socksHost: String?, socksPort: Int?, timeoutMs: Int): CloudflareTraceHealth
}

/**
 * X2.3 TLS certificate-chain interception detector and Cloudflare `/cdn-cgi/trace` exit-health check.
 */
object TlsChainAnalyzer {

    private val EXPECTED_ISSUER_HINTS = listOf(
        "digicert", "let's encrypt", "google trust", "cloudflare", "globalsign",
        "sectigo", "amazon", "gts", "isrg", "baltimore", "entrust"
    )

    fun evaluateChain(
        host: String,
        sni: String,
        chainLength: Int,
        issuerDn: String,
        sniDependentFailure: Boolean = false
    ): TlsChainObservation {
        val normIssuer = issuerDn.trim().lowercase()
        val unexpectedIssuer = normIssuer.isNotBlank() &&
            EXPECTED_ISSUER_HINTS.none { normIssuer.contains(it) }
        val shortChain = chainLength in 1..1
        val intercepted = sniDependentFailure || shortChain || unexpectedIssuer
        val reason = when {
            sniDependentFailure -> "sni_dependent_failure"
            shortChain -> "short_chain_len=$chainLength"
            unexpectedIssuer -> "unexpected_issuer"
            else -> null
        }
        return TlsChainObservation(
            host = host,
            sni = sni,
            handshakeOk = !sniDependentFailure,
            chainLength = chainLength,
            issuerSummary = issuerDn.take(80),
            interceptedSuspected = intercepted,
            interceptReason = reason
        )
    }

    suspend fun analyzeTarget(
        host: String,
        sni: String = host,
        port: Int = 443,
        timeoutMs: Int = 2_500,
        backend: TlsAnalysisBackend = DefaultTlsAnalysisBackend
    ): TlsChainObservation = backend.inspectTls(host, sni, port, timeoutMs)

    suspend fun checkCloudflareExit(
        socksHost: String? = null,
        socksPort: Int? = null,
        timeoutMs: Int = 2_500,
        backend: TlsAnalysisBackend = DefaultTlsAnalysisBackend
    ): CloudflareTraceHealth = backend.fetchCloudflareTrace(socksHost, socksPort, timeoutMs)
}

object DefaultTlsAnalysisBackend : TlsAnalysisBackend {

    override suspend fun inspectTls(
        host: String,
        sni: String,
        port: Int,
        timeoutMs: Int
    ): TlsChainObservation = withContext(Dispatchers.IO) {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        try {
            raw = Socket().apply { soTimeout = timeoutMs }
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            ssl = (factory.createSocket(raw, sni, port, true) as SSLSocket).apply {
                soTimeout = timeoutMs
                val p = sslParameters
                p.serverNames = listOf(SNIHostName(sni))
                sslParameters = p
                startHandshake()
            }
            val certs = ssl.session.peerCertificates.filterIsInstance<X509Certificate>()
            val issuer = certs.firstOrNull()?.issuerX500Principal?.name.orEmpty()
            TlsChainAnalyzer.evaluateChain(
                host = host,
                sni = sni,
                chainLength = certs.size,
                issuerDn = issuer,
                sniDependentFailure = false
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            TlsChainObservation(
                host = host,
                sni = sni,
                handshakeOk = false,
                interceptedSuspected = t.message?.contains("handshake", ignoreCase = true) == true,
                interceptReason = if (t.message?.contains("handshake", ignoreCase = true) == true) "handshake_failed" else null,
                error = t.message
            )
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    override suspend fun fetchCloudflareTrace(
        socksHost: String?,
        socksPort: Int?,
        timeoutMs: Int
    ): CloudflareTraceHealth = withContext(Dispatchers.IO) {
        var conn: HttpsURLConnection? = null
        try {
            val url = URL("https://www.cloudflare.com/cdn-cgi/trace")
            val proxy = if (socksPort != null && socksPort in 1..65535) {
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksHost ?: "127.0.0.1", socksPort))
            } else {
                Proxy.NO_PROXY
            }
            conn = (url.openConnection(proxy) as HttpsURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(4096) }
            val map = MasquePresets.parseCloudflareTrace(body)
            CloudflareTraceHealth(
                ok = MasquePresets.isCloudflareTrace(map),
                colo = map["colo"],
                ip = map["ip"],
                loc = map["loc"],
                warp = map["warp"]
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CloudflareTraceHealth(ok = false, error = t.message)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
