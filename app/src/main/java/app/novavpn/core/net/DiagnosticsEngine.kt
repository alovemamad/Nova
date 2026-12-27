package app.novavpn.core.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import app.novavpn.core.DevicePlatform
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.runCatchingCancellable
import app.novavpn.core.tun.MasqueFallbackLadder
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.SplitTunnelPlanner
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.TunIpv6Policy
import app.novavpn.core.tun.displayLabel
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.BufferbloatGrade
import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticFixAction
import app.novavpn.domain.model.DiagnosticGroup
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.DomainFetchErrorType
import app.novavpn.domain.model.DomainFetchOutcome
import app.novavpn.domain.model.DomainRuleAction
import app.novavpn.domain.model.DomainRuleMatch
import app.novavpn.domain.model.DomainTestResult
import app.novavpn.domain.model.EndpointLatencyResult
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SpeedTestResult
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.routing.GeoRulePolicy
import app.novavpn.domain.validation.InputValidators
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.system.measureTimeMillis
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class ExitGeoInfo(
    val ip: String,
    val countryCode: String?,
    val city: String?
)

data class Ipv6Evaluation(
    val status: DiagnosticCheckStatus,
    val safe: Boolean?,
    val summary: String,
    val explanation: String,
    val suggestedFix: String? = null,
    val fixAction: DiagnosticFixAction = DiagnosticFixAction.NONE
)

internal data class TunnelTrafficEndpoint(
    val label: String,
    val url: String,
    val expectedStatusCode: Int,
    val hostHeader: String? = null,
    val useCloudflareIp: Boolean = false
)

internal data class TunnelTrafficProbeResponse(
    val statusCode: Int,
    val latencyMs: Int
)

internal fun interface TunnelTrafficEndpointProber {
    suspend fun execute(
        socksPort: Int,
        auth: SessionProxyAuth?,
        endpoint: TunnelTrafficEndpoint,
        timeoutMs: Long
    ): Result<TunnelTrafficProbeResponse>
}

/**
 * Custom SocketFactory performing RFC 1928 / RFC 1929 SOCKS5 greeting + username/password
 * authentication directly per socket, avoiding unsafe global java.net.Authenticator state.
 */
internal class Socks5AuthSocketFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val auth: SessionProxyAuth?
) : SocketFactory() {

    override fun createSocket(): Socket = Socks5Socket(proxyHost, proxyPort, auth)
    override fun createSocket(host: String, port: Int): Socket = createSocket().apply {
        connect(InetSocketAddress.createUnresolved(host, port))
    }
    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().apply {
        connect(InetSocketAddress(host, port))
    }
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket(address, port)

    private class Socks5Socket(
        private val proxyHost: String,
        private val proxyPort: Int,
        private val auth: SessionProxyAuth?
    ) : Socket() {
        private fun readByteChecked(inp: InputStream): Int {
            val b = inp.read()
            if (b < 0) throw EOFException("SOCKS5 proxy closed connection unexpectedly")
            return b
        }

        override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw IOException("Unsupported address")
            val effectiveTimeout = if (timeout > 0) timeout else 10_000
            super.connect(InetSocketAddress(proxyHost, proxyPort), effectiveTimeout)
            soTimeout = effectiveTimeout
            val out = getOutputStream()
            val inp = getInputStream()

            if (auth != null) {
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                out.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            out.flush()

            val ver = readByteChecked(inp)
            val method = readByteChecked(inp)
            if (ver != 0x05 || method == 0xFF) throw IOException("SOCKS5 handshake rejected")

            if (method == 0x02) {
                val creds = auth ?: throw IOException("SOCKS5 requires auth")
                val uBytes = creds.username.toByteArray(Charsets.UTF_8)
                val pBytes = creds.password.toByteArray(Charsets.UTF_8)
                val authPkt = ByteArray(3 + uBytes.size + pBytes.size)
                authPkt[0] = 0x01
                authPkt[1] = uBytes.size.toByte()
                System.arraycopy(uBytes, 0, authPkt, 2, uBytes.size)
                authPkt[2 + uBytes.size] = pBytes.size.toByte()
                System.arraycopy(pBytes, 0, authPkt, 3 + uBytes.size, pBytes.size)
                out.write(authPkt)
                out.flush()
                val authVer = readByteChecked(inp)
                val authStatus = readByteChecked(inp)
                if (authVer != 0x01 || authStatus != 0x00) throw IOException("SOCKS5 auth failed")
            }

            val hostStr = target.hostString.trim()
            val port = target.port
            val resolvedAddr = target.address
            val isIpv4Literal = InputValidators.isValidIpv4(hostStr)
            val isIpv6Literal = hostStr.contains(':') && !hostStr.any { it.isLetter() && it.lowercaseChar() !in 'a'..'f' }
            val req = if (isIpv4Literal && !target.isUnresolved && resolvedAddr is Inet4Address) {
                val ipBytes = resolvedAddr.address
                ByteArray(10).apply {
                    this[0] = 0x05
                    this[1] = 0x01
                    this[2] = 0x00
                    this[3] = 0x01
                    System.arraycopy(ipBytes, 0, this, 4, 4)
                    this[8] = ((port ushr 8) and 0xFF).toByte()
                    this[9] = (port and 0xFF).toByte()
                }
            } else if (isIpv6Literal && !target.isUnresolved && resolvedAddr is Inet6Address) {
                val ipBytes = resolvedAddr.address
                ByteArray(22).apply {
                    this[0] = 0x05
                    this[1] = 0x01
                    this[2] = 0x00
                    this[3] = 0x04
                    System.arraycopy(ipBytes, 0, this, 4, 16)
                    this[20] = ((port ushr 8) and 0xFF).toByte()
                    this[21] = (port and 0xFF).toByte()
                }
            } else {
                // Force ATYP=0x03 (socks5h / remote DNS) so synthetic 127.0.0.1 placeholders never leak.
                val hostBytes = hostStr.toByteArray(Charsets.UTF_8)
                ByteArray(7 + hostBytes.size).apply {
                    this[0] = 0x05
                    this[1] = 0x01
                    this[2] = 0x00
                    this[3] = 0x03
                    this[4] = hostBytes.size.toByte()
                    System.arraycopy(hostBytes, 0, this, 5, hostBytes.size)
                    this[5 + hostBytes.size] = ((port ushr 8) and 0xFF).toByte()
                    this[6 + hostBytes.size] = (port and 0xFF).toByte()
                }
            }
            out.write(req)
            out.flush()

            val rVer = readByteChecked(inp)
            val rep = readByteChecked(inp)
            readByteChecked(inp) // rsv
            val atyp = readByteChecked(inp)
            if (rVer != 0x05 || rep != 0x00) throw IOException("SOCKS5 connect failed for $hostStr:$port (rep=$rep)")
            val skipBytes = when (atyp) {
                0x01 -> 4 + 2
                0x04 -> 16 + 2
                0x03 -> readByteChecked(inp) + 2
                else -> 6
            }
            repeat(skipBytes) { readByteChecked(inp) }
            // Reset soTimeout so OkHttp controls readTimeout cleanly
            soTimeout = 0
        }
    }
}

/**
 * Prevents OkHttp from calling local ISP DNS (which is subject to DNS poisoning such as 10.10.x.x
 * on bypassed app UIDs) before Socks5Socket connects. Returns a synthetic InetAddress carrying the
 * original hostname so Socks5Socket sends ATYP=0x03 directly over the tunnel.
 */
internal object Socks5RemoteDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val isIpLiteral = hostname.all { it.isDigit() || it == '.' } || hostname.contains(':')
        if (isIpLiteral) {
            return Dns.SYSTEM.lookup(hostname)
        }
        return listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
    }
}

internal object Socks5CloudflareIpDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        if (hostname.equals("cloudflare.com", ignoreCase = true)) {
            listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
        } else {
            Socks5RemoteDns.lookup(hostname)
        }
}

internal fun createProxiedHttpClient(
    socksPort: Int,
    auth: SessionProxyAuth?,
    connectTimeoutMs: Long = 15_000L,
    readTimeoutMs: Long = 35_000L,
    callTimeoutMs: Long = 60_000L
): OkHttpClient = SharedHttpClient.forProxy(
    dns = Socks5RemoteDns,
    socketFactory = Socks5AuthSocketFactory("127.0.0.1", socksPort, auth),
    timeoutMs = connectTimeoutMs,
    readTimeoutMs = readTimeoutMs,
    writeTimeoutMs = connectTimeoutMs,
    callTimeoutMs = callTimeoutMs
)

class DiagnosticsEngine {
    private val json = Json { ignoreUnknownKeys = true }
    private val activeDiagnosticCalls = Collections.synchronizedSet(mutableSetOf<Call>())
    private val activeDiagnosticSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val activeSpeedCalls = Collections.synchronizedSet(mutableSetOf<Call>())
    private val blockedSpeedHosts = Collections.synchronizedSet(mutableSetOf<String>())

    internal fun resetBlockedSpeedHosts() {
        blockedSpeedHosts.clear()
    }

    internal fun blockedSpeedHostsSnapshot(): Set<String> = synchronized(blockedSpeedHosts) {
        blockedSpeedHosts.toSet()
    }

    private fun createClient(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        timeoutMs: Long = 9_000L,
        readTimeoutMs: Long = timeoutMs,
        writeTimeoutMs: Long = timeoutMs,
        callTimeoutMs: Long = 0L,
        followRedirects: Boolean = true,
        dns: Dns = Socks5RemoteDns
    ): OkHttpClient {
        val connectClamped = timeoutMs.coerceIn(3_000L, 60_000L)
        return if (socksPort != null) {
            val proxied = SharedHttpClient.forProxy(
                dns = dns,
                socketFactory = Socks5AuthSocketFactory("127.0.0.1", socksPort, auth),
                timeoutMs = connectClamped,
                readTimeoutMs = readTimeoutMs,
                writeTimeoutMs = writeTimeoutMs,
                callTimeoutMs = callTimeoutMs
            )
            if (followRedirects) {
                proxied
            } else {
                proxied.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            }
        } else {
            SharedHttpClient.forTimeout(
                connectMs = connectClamped,
                readMs = readTimeoutMs,
                writeMs = writeTimeoutMs,
                callMs = callTimeoutMs,
                followRedirects = followRedirects
            )
        }
    }

    private fun <T> executeTracked(
        callRegistry: MutableSet<Call>,
        client: OkHttpClient,
        req: Request,
        block: (okhttp3.Response) -> T
    ): T {
        val call = client.newCall(req)
        callRegistry.add(call)
        return try {
            call.execute().use(block)
        } finally {
            callRegistry.remove(call)
        }
    }

    fun cancelActiveDiagnostics() {
        synchronized(activeDiagnosticCalls) {
            activeDiagnosticCalls.toList()
        }.forEach { runCatching { it.cancel() } }
        synchronized(activeDiagnosticSockets) {
            activeDiagnosticSockets.toList()
        }.forEach { runCatching { it.close() } }
    }

    fun cancelSpeedTest() {
        synchronized(activeSpeedCalls) {
            activeSpeedCalls.toList()
        }.forEach { runCatching { it.cancel() } }
    }

    suspend fun verifyRealHttpsConnectivity(
        socksPort: Int?,
        auth: SessionProxyAuth? = null,
        timeoutMs: Long = 9_000L,
        probeUrls: List<String> = DEFAULT_HTTPS_PROBE_URLS
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (probeUrls.isEmpty()) {
            return@withContext Result.failure(IOException("No HTTPS probe URLs configured"))
        }
        val boundedCallTimeoutMs = (timeoutMs + 2_000L).coerceAtLeast(5_000L)
        val client = createClient(
            socksPort = socksPort,
            auth = auth,
            timeoutMs = timeoutMs,
            callTimeoutMs = boundedCallTimeoutMs
        )
        data class WinnerProbe(val url: String, val latencyMs: Int, val canReuseConnection: Boolean)
        val firstSuccess = CompletableDeferred<Result<WinnerProbe>>()
        val remaining = AtomicInteger(probeUrls.size)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val activeCalls = Collections.synchronizedList(mutableListOf<Call>())

        coroutineScope {
            for (url in probeUrls) {
                async {
                    val attempt = runCatchingCancellable {
                        val req = Request.Builder()
                            .url(url)
                            .header("User-Agent", "NovaVPN/1.0")
                            .build()
                        val call = client.newCall(req)
                        activeCalls.add(call)
                        try {
                            var code = 0
                            var canReuse = true
                            val ms = measureTimeMillis {
                                call.execute().use { resp ->
                                    code = resp.code
                                    canReuse = !resp.header("Connection").equals("close", ignoreCase = true)
                                }
                            }
                            if (code !in 200..299) {
                                error("HTTPS probe ($url) returned HTTP $code")
                            }
                            WinnerProbe(url, ms.toInt().coerceAtLeast(1), canReuse)
                        } finally {
                            activeCalls.remove(call)
                        }
                    }
                    if (attempt.isSuccess) {
                        if (firstSuccess.complete(attempt)) {
                            activeCalls.toList().forEach { runCatching { it.cancel() } }
                        }
                    } else {
                        val err = attempt.exceptionOrNull()
                        if (err != null && err !is CancellationException) {
                            errors.add(err)
                        }
                        if (remaining.decrementAndGet() == 0) {
                            firstSuccess.complete(Result.failure(errors.firstOrNull() ?: IOException("HTTPS probe failed")))
                        }
                    }
                }
            }
            val firstResult = try {
                firstSuccess.await()
            } finally {
                activeCalls.toList().forEach { runCatching { it.cancel() } }
                coroutineContext.cancelChildren()
            }
            firstResult.map { winner ->
                if (!winner.canReuseConnection) {
                    winner.latencyMs
                } else {
                    // Measure warm tunnel RTT on the pooled TCP+TLS connection without cold handshake overhead.
                    runCatchingCancellable {
                        val reuseClient = client.newBuilder()
                            .callTimeout(minOf(timeoutMs, 3_000L), java.util.concurrent.TimeUnit.MILLISECONDS)
                            .build()
                        val req = Request.Builder()
                            .url(winner.url)
                            .header("User-Agent", "NovaVPN/1.0")
                            .build()
                        var reuseCode = 0
                        val reuseMs = measureTimeMillis {
                            reuseClient.newCall(req).execute().use { resp ->
                                reuseCode = resp.code
                            }
                        }
                        if (reuseCode in 200..299) reuseMs.toInt().coerceAtLeast(1) else winner.latencyMs
                    }.getOrElse { winner.latencyMs }
                }
            }
        }
    }

    internal suspend fun verifyTunnelTraffic(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        route: String,
        languageCode: String = Locale.getDefault().language,
        endpointProber: TunnelTrafficEndpointProber? = null,
        retryPortProvider: (suspend () -> Int?)? = null,
        maxAttemptsPerEndpoint: Int = TUNNEL_TRAFFIC_MAX_ATTEMPTS,
        fastFailOnFirstTimeout: Boolean = false,
        parallelFirstSuccess: Boolean = route.contains("AETHER", ignoreCase = true) ||
            route.contains("MASQUE", ignoreCase = true)
    ): Result<Int> {
        val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
        if (socksPort == null || socksPort !in 1..65535) {
            val reason = if (isFa) "پورت نهایی تونل در دسترس نیست" else "Final tunnel SOCKS port is unavailable"
            LogRepository.w("TrafficCheck", "failed route=$route reason=no_tunnel_port")
            return Result.failure(IOException(reason))
        }

        val prober = endpointProber ?: TunnelTrafficEndpointProber { port, proxyAuth, endpoint, timeoutMs ->
            probeTunnelTrafficEndpoint(port, proxyAuth, endpoint, timeoutMs)
        }
        val endpoints = listOf(
            TunnelTrafficEndpoint(
                label = "www.gstatic.com/generate_204",
                url = "https://www.gstatic.com/generate_204",
                expectedStatusCode = 204
            ),
            TunnelTrafficEndpoint(
                label = "1.1.1.1/cdn-cgi/trace",
                url = "https://cloudflare.com/cdn-cgi/trace",
                expectedStatusCode = 200,
                hostHeader = "cloudflare.com",
                useCloudflareIp = true
            )
        )
        val errors = mutableListOf<Pair<TunnelTrafficEndpoint, Throwable>>()
        var latencyMs: Int? = null
        var activePort: Int = socksPort
        var didPortRefreshRetry = false

        // C4: On AETHER/MASQUE initial check, probe both endpoints concurrently; first success wins.
        if (parallelFirstSuccess && endpoints.size >= 2) {
            val parallelErrors = java.util.Collections.synchronizedList(mutableListOf<Pair<TunnelTrafficEndpoint, Throwable>>())
            val firstWinLatency = kotlinx.coroutines.coroutineScope {
                val winner = kotlinx.coroutines.CompletableDeferred<Pair<TunnelTrafficEndpoint, Int>?>()
                val remaining = java.util.concurrent.atomic.AtomicInteger(endpoints.size)
                val jobsRef = java.util.concurrent.atomic.AtomicReference<List<kotlinx.coroutines.Job>?>(null)
                val jobs = endpoints.map { endpoint ->
                    launch {
                        try {
                            LogRepository.i(
                                "TrafficCheck",
                                "probe(parallel) route=$route port=$activePort endpoint=${endpoint.label}"
                            )
                            val res = prober.execute(
                                socksPort = activePort,
                                auth = auth,
                                endpoint = endpoint,
                                timeoutMs = TUNNEL_TRAFFIC_TIMEOUT_MS
                            )
                            if (res.isSuccess && res.getOrThrow().statusCode == endpoint.expectedStatusCode) {
                                val response = res.getOrThrow()
                                if (winner.complete(endpoint to response.latencyMs)) {
                                    LogRepository.i(
                                        "TrafficCheck",
                                        "ok(parallel) route=$route port=$activePort endpoint=${endpoint.label} ${response.latencyMs}ms HTTP ${response.statusCode}"
                                    )
                                    val selfJob = coroutineContext[kotlinx.coroutines.Job]
                                    jobsRef.get()?.forEach { job ->
                                        if (job !== selfJob) job.cancel()
                                    }
                                }
                            } else if (!winner.isCompleted) {
                                val err = res.exceptionOrNull()
                                    ?: IOException("HTTP ${res.getOrThrow().statusCode}; expected ${endpoint.expectedStatusCode}")
                                parallelErrors += endpoint to err
                                LogRepository.i(
                                    "TrafficCheck",
                                    "endpoint_failed(parallel) route=$route endpoint=${endpoint.label} reason=${err.message}"
                                )
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            if (!winner.isCompleted) {
                                parallelErrors += endpoint to t
                                LogRepository.i(
                                    "TrafficCheck",
                                    "endpoint_failed(parallel) route=$route endpoint=${endpoint.label} reason=${t.message}"
                                )
                            }
                        } finally {
                            if (remaining.decrementAndGet() == 0) {
                                winner.complete(null)
                            }
                        }
                    }
                }
                jobsRef.set(jobs)
                val won = winner.await()
                jobs.forEach { it.cancel() }
                won
            }
            if (firstWinLatency != null) {
                return Result.success(firstWinLatency.second.coerceAtLeast(1))
            }
            errors.addAll(parallelErrors)
            if (fastFailOnFirstTimeout) {
                val failedTargets = errors.map { it.first.label }.distinct().joinToString()
                val lastError = errors.lastOrNull()?.second
                val reason = if (isFa) {
                    "بررسی ترافیک تونل ناموفق بود ($failedTargets): مهلت اتصال یا دریافت پاسخ به پایان رسید"
                } else {
                    "TrafficCheck failed ($failedTargets): ${lastError?.message ?: "no expected HTTP response"}"
                }
                LogRepository.w("TrafficCheck", "failed route=$route port=$socksPort endpoints=$failedTargets")
                return Result.failure(IOException(reason, lastError))
            }
        }

        var abortFastOnTimeout = false
        val effectiveAttempts = maxAttemptsPerEndpoint.coerceIn(1, TUNNEL_TRAFFIC_MAX_ATTEMPTS)
        for (endpoint in endpoints) {
            if (abortFastOnTimeout) break
            var endpointSucceeded = false
            repeat(effectiveAttempts) { attemptIndex ->
                if (endpointSucceeded || abortFastOnTimeout) return@repeat
                currentCoroutineContext().ensureActive()
                val attempt = attemptIndex + 1
                LogRepository.i(
                    "TrafficCheck",
                    "probe route=$route port=$activePort endpoint=${endpoint.label} attempt=$attempt/$effectiveAttempts"
                )
                val result = prober.execute(
                    socksPort = activePort,
                    auth = auth,
                    endpoint = endpoint,
                    timeoutMs = TUNNEL_TRAFFIC_TIMEOUT_MS
                )
                if (result.isSuccess && result.getOrThrow().statusCode == endpoint.expectedStatusCode) {
                    val response = result.getOrThrow()
                    latencyMs = response.latencyMs
                    endpointSucceeded = true
                    LogRepository.i(
                        "TrafficCheck",
                        "ok route=$route port=$activePort endpoint=${endpoint.label} ${response.latencyMs}ms HTTP ${response.statusCode}"
                    )
                } else {
                    val error = result.exceptionOrNull()
                        ?: IOException("HTTP ${result.getOrThrow().statusCode}; expected ${endpoint.expectedStatusCode}")
                    errors += endpoint to error
                    LogRepository.w(
                        "TrafficCheck",
                        "failed route=$route port=$activePort endpoint=${endpoint.label} attempt=$attempt reason=${error.message}"
                    )
                    if (fastFailOnFirstTimeout && error is java.net.SocketTimeoutException) {
                        abortFastOnTimeout = true
                        return@repeat
                    }
                    if (!didPortRefreshRetry && retryPortProvider != null) {
                        didPortRefreshRetry = true
                        val refreshedPort = runCatching { retryPortProvider() }.getOrNull()
                        if (refreshedPort != null && refreshedPort in 1..65535) {
                            activePort = refreshedPort
                        }
                        if (endpointProber == null) {
                            runCatching {
                                app.novavpn.core.firefox.FirefoxCore.pollSocks5UpstreamReady(
                                    socksHost = "127.0.0.1",
                                    socksPort = activePort,
                                    targetHost = "www.gstatic.com",
                                    targetPort = 443,
                                    maxWaitMs = 5_000L,
                                    intervalMs = 500L
                                )
                            }
                        }
                    }
                }
            }
            if (endpointSucceeded) return Result.success(latencyMs ?: 1)
        }

        val failedTargets = errors.map { it.first.label }.distinct().joinToString()
        val lastError = errors.lastOrNull()?.second
        val reason = if (isFa) {
            val category = when {
                lastError is java.net.SocketTimeoutException -> "مهلت اتصال یا دریافت پاسخ به پایان رسید"
                lastError?.message.orEmpty().contains("resolve", ignoreCase = true) ||
                    lastError?.message.orEmpty().contains("DNS", ignoreCase = true) -> "خطای DNS در مسیر تونل"
                else -> "میزبان مسدود است یا پاسخ HTTP مورد انتظار دریافت نشد"
            }
            "بررسی ترافیک تونل ناموفق بود ($failedTargets): $category"
        } else {
            "TrafficCheck failed ($failedTargets): ${lastError?.message ?: "no expected HTTP response"}"
        }
        LogRepository.w("TrafficCheck", "failed route=$route port=$socksPort endpoints=$failedTargets")
        return Result.failure(IOException(reason, lastError))
    }

    private suspend fun probeTunnelTrafficEndpoint(
        socksPort: Int,
        auth: SessionProxyAuth?,
        endpoint: TunnelTrafficEndpoint,
        timeoutMs: Long
    ): Result<TunnelTrafficProbeResponse> = withContext(Dispatchers.IO) {
        try {
            val dns = if (endpoint.useCloudflareIp) Socks5CloudflareIpDns else Socks5RemoteDns
            val client = SharedHttpClient.forProxy(
                dns = dns,
                socketFactory = Socks5AuthSocketFactory("127.0.0.1", socksPort, auth),
                timeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs,
                writeTimeoutMs = timeoutMs,
                callTimeoutMs = timeoutMs
            ).newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val requestBuilder = Request.Builder()
                .url(endpoint.url)
                .header("User-Agent", "NovaVPN/1.0")
            endpoint.hostHeader?.let { requestBuilder.header("Host", it) }
            val startNs = System.nanoTime()
            val statusCode = executeTrafficRequest(client, requestBuilder.build())
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            Result.success(TunnelTrafficProbeResponse(statusCode, latencyMs))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    private suspend fun executeTrafficRequest(client: OkHttpClient, request: Request): Int =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            activeDiagnosticCalls.add(call)
            continuation.invokeOnCancellation {
                call.cancel()
                activeDiagnosticCalls.remove(call)
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, error: IOException) {
                    activeDiagnosticCalls.remove(call)
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    activeDiagnosticCalls.remove(call)
                    try {
                        response.use { received ->
                            if (continuation.isActive) continuation.resume(received.code)
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }

    /**
     * 8VPN-aligned connection monitor probe: tries `cp.cloudflare.com/generate_204` first,
     * falling back to `www.gstatic.com/generate_204` if the primary fails.
     */
    suspend fun verifyMonitorConnectivity(
        socksPort: Int?,
        auth: SessionProxyAuth? = null,
        timeoutMs: Long = 8_000L
    ): Result<Int> = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        for (url in DEFAULT_HTTPS_PROBE_URLS) {
            val client = createClient(
                socksPort = socksPort,
                auth = auth,
                timeoutMs = timeoutMs,
                callTimeoutMs = (timeoutMs + 1_500L).coerceAtLeast(3_000L)
            )
            val attempt = runCatchingCancellable {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "NovaVPN/1.0")
                    .build()
                var code = 0
                val ms = measureTimeMillis {
                    executeTracked(activeDiagnosticCalls, client, req) { resp ->
                        code = resp.code
                    }
                }
                if (code !in 200..299) {
                    error("Monitor probe ($url) returned HTTP $code")
                }
                ms.toInt().coerceAtLeast(1)
            }
            if (attempt.isSuccess) return@withContext attempt
            lastError = attempt.exceptionOrNull()
        }
        Result.failure(lastError ?: IOException("Monitor probe failed"))
    }

    suspend fun fetchExitIpInfo(socksPort: Int?, auth: SessionProxyAuth? = null): ExitGeoInfo? = withContext(Dispatchers.IO) {
        val client = createClient(socksPort, auth)
        val primary = runCatchingCancellable {
            val req = Request.Builder().url("https://ipwho.is/").build()
            executeTracked(activeDiagnosticCalls, client, req) { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body?.string() ?: error("Empty body")
                val obj = json.parseToJsonElement(body).jsonObject
                val ip = obj["ip"]?.jsonPrimitive?.content ?: error("Missing ip")
                val cc = obj["country_code"]?.jsonPrimitive?.content
                val city = obj["city"]?.jsonPrimitive?.content
                ExitGeoInfo(ip, cc, city)
            }
        }.getOrNull()
        if (primary != null) return@withContext primary

        runCatchingCancellable {
            val req = Request.Builder().url("https://1.1.1.1/cdn-cgi/trace").build()
            executeTracked(activeDiagnosticCalls, client, req) { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val lines = (resp.body?.string() ?: "").lines().associate {
                    it.substringBefore('=') to it.substringAfter('=', "")
                }
                val ip = lines["ip"] ?: error("Missing ip")
                val loc = lines["loc"]
                ExitGeoInfo(ip, loc, null)
            }
        }.getOrNull()
    }

    suspend fun runFullDiagnostics(
        profile: VpnProfile,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean
    ): DiagnosticReport = runFullDiagnostics(
        context = null,
        profile = profile,
        appSettings = AppSettings(),
        runtimeStatus = VpnRuntimeStatus(),
        geoRepo = null,
        socksPort = socksPort,
        auth = auth,
        vpnConnected = vpnConnected,
        languageCode = "en"
    )

    suspend fun runFullDiagnostics(
        context: Context?,
        profile: VpnProfile,
        appSettings: AppSettings,
        runtimeStatus: VpnRuntimeStatus,
        geoRepo: GeoResourceRepository?,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        languageCode: String,
        failedOnlyIds: Set<DiagnosticCheckId>? = null,
        previousReport: DiagnosticReport? = null,
        onProgress: (DiagnosticReport) -> Unit = {}
    ): DiagnosticReport = withContext(Dispatchers.IO) {
        val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
        val effectiveProxyPort = if (vpnConnected && socksPort != null && socksPort > 0) socksPort else null
        val effectiveAuth = if (effectiveProxyPort != null) auth else null

        val smartAutoWhy = runtimeStatus.smartAutoDecisionReason
            ?: appSettings.lastSmartAutoDecisionReason.takeIf { it.isNotBlank() }

        val baseCheckOrder = buildList {
            add(DiagnosticCheckId.CORE_HEALTH)
            add(DiagnosticCheckId.MASQUE_SNI)
            add(DiagnosticCheckId.ROUTING_GEO)
            add(DiagnosticCheckId.DNS_LEAK)
            add(DiagnosticCheckId.IPV6_LEAK)
            add(DiagnosticCheckId.DEVICE_VPN_PERMISSION)
            add(DiagnosticCheckId.DEVICE_NOTIFICATIONS)
            add(DiagnosticCheckId.DEVICE_BATTERY)
            add(DiagnosticCheckId.DEVICE_ALWAYS_ON)
            add(DiagnosticCheckId.TIME_SYNC)
            if (!vpnConnected) {
                add(DiagnosticCheckId.CAPTIVE_PORTAL)
            }
            add(DiagnosticCheckId.MTU_PROBE)
        }

        val checksToRun = if (failedOnlyIds.isNullOrEmpty()) {
            baseCheckOrder.toSet()
        } else {
            failedOnlyIds.filter { it in baseCheckOrder }.toSet().ifEmpty { baseCheckOrder.toSet() }
        }

        val stateMutex = Mutex()
        val rowMap = linkedMapOf<DiagnosticCheckId, DiagnosticCheckRow>()
        val prevRowsById = previousReport?.checks.orEmpty().associateBy { it.id }

        for (id in baseCheckOrder) {
            val prev = prevRowsById[id]
            if (id !in checksToRun && prev != null) {
                rowMap[id] = prev
            } else if (id != DiagnosticCheckId.MTU_PROBE) {
                rowMap[id] = DiagnosticCheckRow(
                    id = id,
                    title = checkTitle(id, isFa),
                    status = DiagnosticCheckStatus.RUNNING,
                    summary = if (isFa) "در حال بررسی…" else "Checking…",
                    group = groupForCheck(id)
                )
            }
        }

        val exitInfoRef = AtomicReference<ExitGeoInfo?>(previousReport?.let {
            it.exitIp?.let { ip -> ExitGeoInfo(ip, it.exitCountry, it.exitCity) }
        })
        val dnsSafeRef = AtomicReference(previousReport?.dnsLeakSafe)
        val dnsSummaryRef = AtomicReference(previousReport?.dnsSummary.orEmpty())
        val ipv6SafeRef = AtomicReference(previousReport?.ipv6LeakSafe)
        val ipv6SummaryRef = AtomicReference(previousReport?.ipv6Summary.orEmpty())
        val recMtuRef = AtomicReference(previousReport?.recommendedMtu)
        val mtuSummaryRef = AtomicReference(previousReport?.mtuSummary.orEmpty())
        val probedHttpDateRef = AtomicReference<String?>(null)

        fun snapshotReport(running: Boolean, cancelled: Boolean = false): DiagnosticReport {
            val orderedRows = baseCheckOrder.mapNotNull { rowMap[it] }
            val hasFailed = orderedRows.any {
                it.status == DiagnosticCheckStatus.FAIL || it.status == DiagnosticCheckStatus.WARNING
            }
            val exitInfo = exitInfoRef.get()
            return DiagnosticReport(
                running = running,
                exitIp = exitInfo?.ip,
                exitCountry = exitInfo?.countryCode,
                exitCity = exitInfo?.city,
                dnsLeakSafe = dnsSafeRef.get(),
                dnsSummary = dnsSummaryRef.get(),
                ipv6LeakSafe = ipv6SafeRef.get(),
                ipv6Summary = ipv6SummaryRef.get(),
                latencies = emptyList(),
                recommendedMtu = recMtuRef.get(),
                mtuSummary = mtuSummaryRef.get(),
                timestampMs = if (running && previousReport != null) previousReport.timestampMs else System.currentTimeMillis(),
                safeFixAppliedNote = previousReport?.safeFixAppliedNote,
                smartAutoWhy = smartAutoWhy,
                checks = orderedRows,
                speedTestResult = previousReport?.speedTestResult,
                speedTestRunning = previousReport?.speedTestRunning ?: false,
                speedTestProgress = previousReport?.speedTestProgress ?: 0f,
                speedTestError = previousReport?.speedTestError,
                hasFailedChecks = hasFailed,
                cancelled = cancelled,
                autoHealDecisions = runtimeStatus.autoHealDecisions,
                lastClassifiedExitReason = runtimeStatus.lastClassifiedExitReason
            )
        }

        onProgress(snapshotReport(running = true))

        val semaphore = Semaphore(MAX_CONCURRENT_CHECKS)

        suspend fun runCheck(id: DiagnosticCheckId, block: suspend () -> DiagnosticCheckRow?) {
            if (id !in checksToRun) return
            semaphore.withPermit {
                val started = System.currentTimeMillis()
                val row = try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    DiagnosticCheckRow(
                        id = id,
                        title = checkTitle(id, isFa),
                        status = DiagnosticCheckStatus.FAIL,
                        summary = t.message ?: if (isFa) "خطای غیرمنتظره" else "Unexpected error",
                        explanation = if (isFa) "اجرای بررسی با خطا متوقف شد." else "Check failed with an exception.",
                        durationMs = (System.currentTimeMillis() - started).coerceAtLeast(1L),
                        group = groupForCheck(id)
                    )
                }
                stateMutex.withLock {
                    if (row != null) {
                        rowMap[id] = row
                    } else {
                        rowMap.remove(id)
                    }
                    onProgress(snapshotReport(running = true))
                }
            }
        }

        try {
            coroutineScope {
                val tasks = listOf(
                    async {
                        runCheck(DiagnosticCheckId.CORE_HEALTH) {
                            runMergedConnectionCheck(
                                context = context,
                                profile = profile,
                                appSettings = appSettings,
                                runtimeStatus = runtimeStatus,
                                effectiveProxyPort = effectiveProxyPort,
                                effectiveAuth = effectiveAuth,
                                vpnConnected = vpnConnected,
                                smartAutoWhy = smartAutoWhy,
                                isFa = isFa,
                                onExitResolved = { exitInfoRef.set(it) }
                            )
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.ROUTING_GEO) {
                            val effectiveRoute = if (vpnConnected) runtimeStatus.activeRoute else profile.routeChain
                            runRoutingGeoCheck(profile, appSettings, effectiveRoute, geoRepo, effectiveProxyPort, effectiveAuth, vpnConnected, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.MASQUE_SNI) {
                            runMasqueSniCheck(profile, runtimeStatus, vpnConnected, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DNS_LEAK) {
                            runDnsCheckRow(profile, effectiveProxyPort, effectiveAuth, vpnConnected, isFa).also { (_, safe, summary) ->
                                dnsSafeRef.set(safe)
                                dnsSummaryRef.set(summary)
                            }.first
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.IPV6_LEAK) {
                            runIpv6LeakRow(
                                context = context,
                                profile = profile,
                                appSettings = appSettings,
                                vpnConnected = vpnConnected,
                                exitIp = exitInfoRef.get()?.ip,
                                isFa = isFa
                            ).also { (row, safe) ->
                                ipv6SafeRef.set(safe)
                                ipv6SummaryRef.set(row.summary)
                            }.first
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DEVICE_VPN_PERMISSION) {
                            runVpnPermissionCheck(context, appSettings, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DEVICE_NOTIFICATIONS) {
                            runNotificationsCheck(context, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DEVICE_BATTERY) {
                            runBatteryOptimizationCheck(context, appSettings, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DEVICE_ALWAYS_ON) {
                            runAlwaysOnCheck(context, isFa)
                        }
                    },
                    async {
                        if (!vpnConnected && DiagnosticCheckId.CAPTIVE_PORTAL in checksToRun) {
                            runCheck(DiagnosticCheckId.CAPTIVE_PORTAL) {
                                runCaptivePortalCheck(isFa) { dateHeader ->
                                    if (!dateHeader.isNullOrBlank()) {
                                        probedHttpDateRef.compareAndSet(null, dateHeader)
                                    }
                                }
                            }
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.MTU_PROBE) {
                            val t0 = System.currentTimeMillis()
                            val (recMtu, mtuSummary) = probeMtu(effectiveProxyPort, effectiveAuth, profile.mtu)
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val usesMasque = profile.aetherProtocol == AetherProtocol.MASQUE ||
                                profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                                profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                            val compatWarn = if (vpnConnected && !profile.masqueOverH2) {
                                AetherCommandBuilder.checkTunMtuCompatibility(
                                    tunMtu = profile.mtu,
                                    aetherMtuOverride = null,
                                    usesMasque = usesMasque
                                )
                            } else {
                                null
                            }
                            val targetMtu = if (compatWarn != null) minOf(recMtu, 1280) else recMtu
                            recMtuRef.set(targetMtu)
                            mtuSummaryRef.set(
                                if (compatWarn != null) "$mtuSummary · $compatWarn" else mtuSummary
                            )
                            // Emit MTU row when probed working MTU < profile.mtu OR TUN/MASQUE MTU mismatch exists
                            if (recMtu < profile.mtu || compatWarn != null) {
                                DiagnosticCheckRow(
                                    id = DiagnosticCheckId.MTU_PROBE,
                                    title = checkTitle(DiagnosticCheckId.MTU_PROBE, isFa),
                                    status = DiagnosticCheckStatus.WARNING,
                                    summary = if (compatWarn != null) "$mtuSummary\n$compatWarn" else mtuSummary,
                                    explanation = when {
                                        compatWarn != null && recMtu < profile.mtu ->
                                            if (isFa) "حداکثر MTU پایدار ($recMtu) کوچک‌تر از پروفایل (${profile.mtu}) است و با سربار MASQUE سازگار نیست."
                                            else "Path MTU ($recMtu) is smaller than profile MTU (${profile.mtu}) and exceeds QUIC/MASQUE ceiling."
                                        compatWarn != null -> compatWarn
                                        isFa -> "حداکثر MTU پایدار شبکه ($recMtu) کوچک‌تر از مقدار فعلی پروفایل (${profile.mtu}) است."
                                        else -> "Path working MTU ($recMtu) is smaller than profile MTU (${profile.mtu})."
                                    },
                                    suggestedFix = if (isFa) {
                                        "مقدار MTU را روی $targetMtu تنظیم کنید."
                                    } else {
                                        "Set profile MTU to $targetMtu."
                                    },
                                    durationMs = ms,
                                    group = DiagnosticGroup.CONNECTION,
                                    fixAction = DiagnosticFixAction.APPLY_PROBED_MTU,
                                    fixValue = targetMtu.toString()
                                )
                            } else {
                                null
                            }
                        }
                    }
                )
                tasks.awaitAll()

                runCheck(DiagnosticCheckId.TIME_SYNC) {
                    runTimeSkewCheck(probedHttpDateRef.get(), effectiveProxyPort, effectiveAuth, isFa)
                }
            }

            // Re-run IPv6 leak comparison once Exit IP is definitely populated if self was not excluded
            if (!vpnConnected || !(context?.let { SplitTunnelPlanner.isSelfExcluded(it.packageName, appSettings) } ?: false)) {
                if (DiagnosticCheckId.IPV6_LEAK in checksToRun && exitInfoRef.get()?.ip != null) {
                    val (updatedV6, safe) = runIpv6LeakRow(
                        context = context,
                        profile = profile,
                        appSettings = appSettings,
                        vpnConnected = vpnConnected,
                        exitIp = exitInfoRef.get()?.ip,
                        isFa = isFa
                    )
                    stateMutex.withLock {
                        rowMap[DiagnosticCheckId.IPV6_LEAK] = updatedV6
                        ipv6SafeRef.set(safe)
                        ipv6SummaryRef.set(updatedV6.summary)
                    }
                }
            }

            val finalReport = snapshotReport(running = false, cancelled = false)
            onProgress(finalReport)
            finalReport
        } catch (ce: CancellationException) {
            cancelActiveDiagnostics()
            val cancelledReport = stateMutex.withLock {
                for (id in baseCheckOrder) {
                    val cur = rowMap[id]
                    if (cur?.status == DiagnosticCheckStatus.RUNNING) {
                        rowMap[id] = cur.copy(
                            status = DiagnosticCheckStatus.WARNING,
                            summary = if (isFa) "لغو شد" else "Cancelled"
                        )
                    }
                }
                snapshotReport(running = false, cancelled = true)
            }
            onProgress(cancelledReport)
            cancelledReport
        }
    }

    /**
     * Re-runs ONLY a single check [checkId] and splices its refreshed row into [currentReport].
     */
    suspend fun runSingleDiagnosticCheck(
        checkId: DiagnosticCheckId,
        context: Context?,
        profile: VpnProfile,
        appSettings: AppSettings,
        runtimeStatus: VpnRuntimeStatus,
        geoRepo: GeoResourceRepository?,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        languageCode: String,
        currentReport: DiagnosticReport,
        markFixedIfOk: Boolean = true,
        beforeSummary: String? = null,
        fixEvidence: String? = null,
        fixTimestampMs: Long? = null,
        fixErrorOverride: String? = null
    ): DiagnosticReport = withContext(Dispatchers.IO) {
        val prevRow = currentReport.checks.firstOrNull { it.id == checkId }
        val resolvedBeforeSummary = beforeSummary ?: prevRow?.summary
        val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
        val effectiveProxyPort = if (vpnConnected && socksPort != null && socksPort > 0) socksPort else null
        val effectiveAuth = if (effectiveProxyPort != null) auth else null
        val smartAutoWhy = runtimeStatus.smartAutoDecisionReason
            ?: appSettings.lastSmartAutoDecisionReason.takeIf { it.isNotBlank() }

        var exitInfo: ExitGeoInfo? = currentReport.exitIp?.let {
            ExitGeoInfo(it, currentReport.exitCountry, currentReport.exitCity)
        }
        var dnsSafe = currentReport.dnsLeakSafe
        var dnsSummary = currentReport.dnsSummary
        var ipv6Safe = currentReport.ipv6LeakSafe
        var ipv6Summary = currentReport.ipv6Summary
        var recMtu = currentReport.recommendedMtu
        var mtuSummary = currentReport.mtuSummary

        val newRow: DiagnosticCheckRow? = when (checkId) {
            DiagnosticCheckId.CORE_HEALTH, DiagnosticCheckId.ENVIRONMENT, DiagnosticCheckId.EXIT_IP -> {
                runMergedConnectionCheck(
                    context = context,
                    profile = profile,
                    appSettings = appSettings,
                    runtimeStatus = runtimeStatus,
                    effectiveProxyPort = effectiveProxyPort,
                    effectiveAuth = effectiveAuth,
                    vpnConnected = vpnConnected,
                    smartAutoWhy = smartAutoWhy,
                    isFa = isFa,
                    onExitResolved = { exitInfo = it }
                )
            }
            DiagnosticCheckId.ROUTING_GEO -> {
                val effectiveRoute = if (vpnConnected) runtimeStatus.activeRoute else profile.routeChain
                runRoutingGeoCheck(profile, appSettings, effectiveRoute, geoRepo, effectiveProxyPort, effectiveAuth, vpnConnected, isFa)
            }
            DiagnosticCheckId.MASQUE_SNI -> runMasqueSniCheck(profile, runtimeStatus, vpnConnected, isFa)
            DiagnosticCheckId.DNS_LEAK -> {
                val (row, safe, summary) = runDnsCheckRow(profile, effectiveProxyPort, effectiveAuth, vpnConnected, isFa)
                dnsSafe = safe
                dnsSummary = summary
                row
            }
            DiagnosticCheckId.IPV6_LEAK -> {
                val (row, safe) = runIpv6LeakRow(
                    context = context,
                    profile = profile,
                    appSettings = appSettings,
                    vpnConnected = vpnConnected,
                    exitIp = exitInfo?.ip,
                    isFa = isFa
                )
                ipv6Safe = safe
                ipv6Summary = row.summary
                row
            }
            DiagnosticCheckId.DEVICE_VPN_PERMISSION -> runVpnPermissionCheck(context, appSettings, isFa)
            DiagnosticCheckId.DEVICE_NOTIFICATIONS -> runNotificationsCheck(context, isFa)
            DiagnosticCheckId.DEVICE_BATTERY -> runBatteryOptimizationCheck(context, appSettings, isFa)
            DiagnosticCheckId.DEVICE_ALWAYS_ON -> runAlwaysOnCheck(context, isFa)
            DiagnosticCheckId.TIME_SYNC -> runTimeSkewCheck(null, effectiveProxyPort, effectiveAuth, isFa)
            DiagnosticCheckId.CAPTIVE_PORTAL -> if (!vpnConnected) runCaptivePortalCheck(isFa) {} else null
            DiagnosticCheckId.MTU_PROBE -> {
                val t0 = System.currentTimeMillis()
                val (mtu, sum) = probeMtu(effectiveProxyPort, effectiveAuth, profile.mtu)
                val usesMasque = profile.aetherProtocol == AetherProtocol.MASQUE ||
                    profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                    profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                val compatWarn = if (vpnConnected && !profile.masqueOverH2) {
                    AetherCommandBuilder.checkTunMtuCompatibility(
                        tunMtu = profile.mtu,
                        aetherMtuOverride = null,
                        usesMasque = usesMasque
                    )
                } else {
                    null
                }
                val targetMtu = if (compatWarn != null) minOf(mtu, 1280) else mtu
                recMtu = targetMtu
                mtuSummary = if (compatWarn != null) "$sum · $compatWarn" else sum
                if (mtu < profile.mtu || compatWarn != null) {
                    DiagnosticCheckRow(
                        id = DiagnosticCheckId.MTU_PROBE,
                        title = checkTitle(DiagnosticCheckId.MTU_PROBE, isFa),
                        status = DiagnosticCheckStatus.WARNING,
                        summary = if (compatWarn != null) "$sum\n$compatWarn" else sum,
                        explanation = compatWarn ?: if (isFa) {
                            "حداکثر MTU پایدار ($mtu) از پروفایل (${profile.mtu}) کمتر است."
                        } else {
                            "Path MTU ($mtu) is smaller than profile MTU (${profile.mtu})."
                        },
                        suggestedFix = if (isFa) "MTU را روی $targetMtu بگذارید." else "Set MTU to $targetMtu.",
                        durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                        group = DiagnosticGroup.CONNECTION,
                        fixAction = DiagnosticFixAction.APPLY_PROBED_MTU,
                        fixValue = targetMtu.toString()
                    )
                } else {
                    DiagnosticCheckRow(
                        id = DiagnosticCheckId.MTU_PROBE,
                        title = checkTitle(DiagnosticCheckId.MTU_PROBE, isFa),
                        status = DiagnosticCheckStatus.OK,
                        summary = if (isFa) "MTU سازگار است (${profile.mtu})" else "MTU verified compatible (${profile.mtu})",
                        durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                        group = DiagnosticGroup.CONNECTION
                    )
                }
            }
            DiagnosticCheckId.LATENCY, DiagnosticCheckId.SPEED_TEST -> null
        }

        val finalRow = newRow?.let { r ->
            if (markFixedIfOk) {
                val nowVerifiedMs = fixTimestampMs ?: System.currentTimeMillis()
                if (r.status == DiagnosticCheckStatus.OK) {
                    r.copy(
                        fixApplied = true,
                        beforeSummary = resolvedBeforeSummary,
                        afterSummary = r.summary,
                        fixTimestampMs = nowVerifiedMs,
                        fixEvidence = fixEvidence ?: r.summary,
                        fixError = null
                    )
                } else {
                    r.copy(
                        fixApplied = false,
                        beforeSummary = resolvedBeforeSummary,
                        afterSummary = r.summary,
                        fixTimestampMs = nowVerifiedMs,
                        fixEvidence = fixEvidence,
                        fixError = fixErrorOverride ?: r.explanation.ifBlank { r.summary }
                    )
                }
            } else {
                r
            }
        }

        val updatedChecks = buildList {
            var replaced = false
            for (existing in currentReport.checks) {
                if (existing.id == checkId) {
                    replaced = true
                    if (finalRow != null) add(finalRow)
                } else {
                    add(existing)
                }
            }
            if (!replaced && finalRow != null) {
                add(finalRow)
            }
        }

        currentReport.copy(
            exitIp = exitInfo?.ip,
            exitCountry = exitInfo?.countryCode,
            exitCity = exitInfo?.city,
            dnsLeakSafe = dnsSafe,
            dnsSummary = dnsSummary,
            ipv6LeakSafe = ipv6Safe,
            ipv6Summary = ipv6Summary,
            recommendedMtu = recMtu,
            mtuSummary = mtuSummary,
            smartAutoWhy = smartAutoWhy,
            checks = updatedChecks,
            hasFailedChecks = updatedChecks.any {
                it.status == DiagnosticCheckStatus.FAIL || it.status == DiagnosticCheckStatus.WARNING
            }
        )
    }

    private suspend fun runMergedConnectionCheck(
        context: Context?,
        profile: VpnProfile,
        appSettings: AppSettings,
        runtimeStatus: VpnRuntimeStatus,
        effectiveProxyPort: Int?,
        effectiveAuth: SessionProxyAuth?,
        vpnConnected: Boolean,
        smartAutoWhy: String?,
        isFa: Boolean,
        onExitResolved: (ExitGeoInfo?) -> Unit
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val androidVer = "${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})"
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val variantLabel = if (BuildConfig.IS_TV) "TV" else "Phone"
        val realIsTv = context?.let { runCatching { DevicePlatform.isTv(it) }.getOrDefault(BuildConfig.IS_TV) } ?: BuildConfig.IS_TV
        val tvOnPhoneMismatch = BuildConfig.IS_TV && !realIsTv

        val networkType = if (context != null) {
            runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val caps = ConnectivityHelper.underlyingNetworkCapabilities(cm)
                when {
                    caps == null -> if (isFa) "آفلاین" else "Offline"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> if (isFa) "اینترنت همراه" else "Mobile"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                    else -> if (isFa) "سایر" else "Other"
                }
            }.getOrDefault("Unknown")
        } else "Unknown"

        val nativeDir = context?.applicationInfo?.nativeLibraryDir?.let(::File)
        val bins = listOf("libaether.so", "libpsiphon.so", "libtor.so", "liblyrebird.so", "libfxcore.so")
        val presentBins = bins.filter { name -> nativeDir != null && File(nativeDir, name).exists() }

        val activeTunBase = if (runtimeStatus.activeTunEngine != TunEngineType.NONE) {
            runtimeStatus.activeTunEngine.displayLabel()
        } else {
            val singBox = SingBoxTunEngine.isAvailable()
            (TunEngineManager.resolveEngineTypes(appSettings.tunEnginePreference, singBox).firstOrNull()
                ?: TunEngineType.HEV_SOCKS5_TUNNEL).displayLabel()
        }
        val libboxVer = SingBoxTunEngine.libboxVersion()
        val availabilityErr = SingBoxTunEngine.lastAvailabilityError?.takeIf { it.isNotBlank() }
        val activeTun = when {
            libboxVer != null -> "$activeTunBase (libbox $libboxVer)"
            availabilityErr != null -> "$activeTunBase (libbox unavailable: $availabilityErr)"
            else -> activeTunBase
        }
        val activeRoute = if (vpnConnected) runtimeStatus.activeRoute.name else profile.routeChain.name

        val savedAgeStr = if (appSettings.lastKnownGoodEndpoint.isNotBlank() && appSettings.lastKnownGoodEndpointSavedAtMs > 0L) {
            val ageMin = ((System.currentTimeMillis() - appSettings.lastKnownGoodEndpointSavedAtMs).coerceAtLeast(0L)) / 60_000L
            if (isFa) "${ageMin} دقیقه پیش" else "${ageMin}m ago"
        } else if (appSettings.lastKnownGoodEndpoint.isNotBlank()) {
            if (isFa) "ثبت‌شده" else "Saved"
        } else {
            if (isFa) "ندارد" else "None"
        }
        val readyTiming = if (appSettings.lastCoreReadyMs > 0L) "${appSettings.lastCoreReadyMs}ms" else (if (isFa) "ثبت نشده" else "N/A")
        val lastFail = appSettings.lastConnectError.takeIf { it.isNotBlank() }
        val lastTunError = TunEngineManager.lastKnownEngineError?.takeIf { it.isNotBlank() } ?: availabilityErr

        val requiredForProfile = when (profile.routeChain) {
            RouteChain.AETHER -> listOf("libaether.so")
            RouteChain.PSIPHON_ONLY -> listOf("libpsiphon.so")
            RouteChain.TOR_ONLY -> listOf("libtor.so", "liblyrebird.so")
            RouteChain.AETHER_PSIPHON, RouteChain.PSIPHON_REVERSE -> listOf("libaether.so", "libpsiphon.so")
            RouteChain.AETHER_TOR, RouteChain.TOR_REVERSE -> listOf("libaether.so", "libtor.so", "liblyrebird.so")
            RouteChain.FIREFOX -> listOf("libfxcore.so")
            RouteChain.AETHER_FIREFOX -> listOf("libaether.so", "libfxcore.so")
            RouteChain.SMART_AUTO -> listOf("libaether.so")
        }
        val missingRequired = requiredForProfile.filter { it !in presentBins }

        val exitT0 = System.currentTimeMillis()
        val exitInfo = if (missingRequired.isEmpty()) {
            fetchExitIpInfo(effectiveProxyPort, effectiveAuth)
        } else {
            null
        }
        val exitValidationMs = (System.currentTimeMillis() - exitT0).coerceAtLeast(1L)
        onExitResolved(exitInfo)

        val binSummary = if (presentBins.isEmpty()) {
            if (isFa) "یافت نشد" else "none"
        } else {
            presentBins.joinToString(", ") { it.removePrefix("lib").removeSuffix(".so") }
        }
        val exitText = if (exitInfo != null) {
            val loc = listOfNotNull(exitInfo.countryCode, exitInfo.city).joinToString(", ")
            "${exitInfo.ip}${if (loc.isNotBlank()) " ($loc)" else ""} · ${exitValidationMs}ms"
        } else {
            if (isFa) "در دسترس نیست" else "Unreachable"
        }

        val summary = buildString {
            append("$variantLabel v${BuildConfig.VERSION_NAME} · Android $androidVer · $abi · $networkType\n")
            append(
                if (isFa) {
                    "مسیر: $activeRoute · موتور TUN: $activeTun · هسته‌ها: $binSummary\n"
                } else {
                    "Route: $activeRoute · TUN: $activeTun · Binaries: $binSummary\n"
                }
            )
            append(
                if (isFa) {
                    "دروازه ذخیره‌شده: $savedAgeStr · Core ready: $readyTiming · اعتبارسنجی: ${exitValidationMs}ms\n"
                } else {
                    "Saved gateway age: $savedAgeStr · Core ready: $readyTiming · Validation: ${exitValidationMs}ms\n"
                }
            )
            append(if (isFa) "خروجی: $exitText" else "Exit: $exitText")
            if (!smartAutoWhy.isNullOrBlank()) {
                append("\n")
                append(smartAutoWhy)
            }
            if (lastTunError != null) {
                append("\n")
                append(formatTunErrorSummaryLine(lastTunError, isFa))
            }
            if (lastFail != null && !vpnConnected) {
                append("\n")
                append(if (isFa) "آخرین خطا: $lastFail" else "Last failure: $lastFail")
            }
            val exitReason = runtimeStatus.lastClassifiedExitReason
            if (!exitReason.isNullOrBlank()) {
                append("\n")
                append(if (isFa) "آخرین علت قطع: $exitReason" else "Last exit classification: $exitReason")
            }
        }

        val status = when {
            missingRequired.isNotEmpty() -> DiagnosticCheckStatus.FAIL
            vpnConnected && exitInfo == null -> DiagnosticCheckStatus.FAIL
            tvOnPhoneMismatch || (appSettings.lastConnectFailed && !vpnConnected) || exitInfo == null -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.OK
        }

        val explanation = when {
            missingRequired.isNotEmpty() -> {
                if (isFa) "باینری ضروری موجود نیست: ${missingRequired.joinToString()}"
                else "Missing required binary for ${profile.routeChain.name}: ${missingRequired.joinToString()}"
            }
            vpnConnected && exitInfo == null -> {
                if (isFa) "درخواست استعلام آی‌پی خروجی از طریق تونل پاسخ نداد." else "Exit IP probe failed through the active tunnel."
            }
            tvOnPhoneMismatch -> {
                if (isFa) "نسخه تلویزیون روی گوشی نصب شده است." else "TV APK build detected on a phone."
            }
            appSettings.lastConnectFailed && !vpnConnected -> {
                if (isFa) "آخرین تلاش اتصال ناموفق بود (احتمال دروازه قدیمی)." else "Previous connection attempt failed (stale gateway cache likely)."
            }
            exitInfo == null -> {
                if (isFa) "استعلام آی‌پی عمومی در دسترس نبود." else "Public exit IP check was unreachable."
            }
            else -> ""
        }

        val (fixAction, fixText) = when {
            missingRequired.isNotEmpty() -> DiagnosticFixAction.EXPLAIN_MISSING_BINARY to (
                if (isFa) "فایل APK کامل حاوی باینری‌های بومی را نصب کنید." else "Install a full release APK containing native core libraries."
            )
            (appSettings.lastConnectFailed && !vpnConnected) || (vpnConnected && exitInfo == null) -> {
                DiagnosticFixAction.CLEAR_STALE_GATEWAY_RECONNECT to (
                    if (isFa) "کش دروازه را پاک کرده و با اسکن تازه متصل شوید." else "Clear saved gateway cache and reconnect with a fresh scan."
                )
            }
            tvOnPhoneMismatch -> DiagnosticFixAction.MANUAL to (
                if (isFa) "از بخش به‌روزرسانی، نسخه گوشی را نصب کنید." else "Install the Phone build from Settings -> Updates."
            )
            exitInfo == null -> DiagnosticFixAction.MANUAL to (
                if (isFa) "اتصال اینترنت دستگاه را بررسی کنید." else "Check device internet connectivity."
            )
            else -> DiagnosticFixAction.NONE to null
        }

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.CORE_HEALTH,
            title = checkTitle(DiagnosticCheckId.CORE_HEALTH, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fixText,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.CONNECTION,
            fixAction = fixAction
        )
    }

    private fun runVpnPermissionCheck(
        context: Context?,
        appSettings: AppSettings,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        if (appSettings.vpnMode == VpnMode.PROXY_ONLY) {
            return DiagnosticCheckRow(
                id = DiagnosticCheckId.DEVICE_VPN_PERMISSION,
                title = checkTitle(DiagnosticCheckId.DEVICE_VPN_PERMISSION, isFa),
                status = DiagnosticCheckStatus.OK,
                summary = if (isFa) "حالت پروکسی محلی فعال است (بدون نیاز به VPN)" else "Proxy-only mode active (VPN consent not required)",
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                group = DiagnosticGroup.DEVICE
            )
        }
        val granted = context?.let { runCatching { VpnService.prepare(it) == null }.getOrDefault(false) } ?: false
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_VPN_PERMISSION,
            title = checkTitle(DiagnosticCheckId.DEVICE_VPN_PERMISSION, isFa),
            status = if (granted) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.FAIL,
            summary = if (granted) {
                if (isFa) "مجوز VPN تایید شده است" else "VPN permission granted"
            } else {
                if (isFa) "مجوز VPN صادر نشده است" else "VPN permission not granted"
            },
            explanation = if (granted) "" else {
                if (isFa) "برای ایجاد رابط تونل اندروید تایید کاربر لازم است." else "Android requires user consent before opening the TUN interface."
            },
            suggestedFix = if (granted) null else {
                if (isFa) "دکمه اتصال را در صفحه اصلی بزنید تا پنجره مجوز باز شود." else "Tap Connect on the Home screen and accept the Android VPN dialog."
            },
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.DEVICE,
            fixAction = if (granted) DiagnosticFixAction.NONE else DiagnosticFixAction.MANUAL
        )
    }

    private suspend fun runMasqueSniCheck(
        profile: VpnProfile,
        runtimeStatus: VpnRuntimeStatus,
        vpnConnected: Boolean,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        if (!MasqueFallbackLadder.usesMasqueLadder(profile.routeChain, profile.aetherProtocol)) {
            return DiagnosticCheckRow(
                id = DiagnosticCheckId.MASQUE_SNI,
                title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                status = DiagnosticCheckStatus.OK,
                summary = if (isFa) "این پروفایل از MASQUE استفاده نمی‌کند" else "Profile does not use MASQUE",
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                group = DiagnosticGroup.CONNECTION
            )
        }
        val activeMasqueRunning = vpnConnected &&
            MasqueFallbackLadder.usesMasqueLadder(runtimeStatus.activeRoute, runtimeStatus.activeProtocol)
        if (activeMasqueRunning) {
            val activeSni = runtimeStatus.activeSni?.takeIf { it.isNotBlank() }
                ?: normalizeProfileSniForCheck(profile.masqueSni)
            return DiagnosticCheckRow(
                id = DiagnosticCheckId.MASQUE_SNI,
                title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                status = DiagnosticCheckStatus.OK,
                summary = if (isFa) "SNI فعال روی اتصال فعلی: $activeSni" else "Active SNI on tunnel: $activeSni",
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                group = DiagnosticGroup.CONNECTION
            )
        }
        if (vpnConnected) {
            return DiagnosticCheckRow(
                id = DiagnosticCheckId.MASQUE_SNI,
                title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                status = DiagnosticCheckStatus.OK,
                summary = if (isFa) "برای بررسی SNI شبکه، تست را هنگام قطع بودن VPN اجرا کنید" else "Disconnect VPN to test ISP SNI blocking directly",
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                group = DiagnosticGroup.CONNECTION
            )
        }
        val eval = evaluateSniCandidates(
            currentSni = profile.masqueSni,
            candidates = VpnProfile.DIAGNOSTIC_SNI_CANDIDATES,
            perCandidateTimeoutMs = SNI_CANDIDATE_TIMEOUT_MS,
            totalBudgetMs = SNI_TOTAL_BUDGET_MS,
            maxConcurrency = SNI_PROBE_CONCURRENCY
        ) { candidate ->
            probeTlsSniCandidate(candidate, SNI_CANDIDATE_TIMEOUT_MS.toInt())
        }
        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        return buildSniDiagnosticRow(eval, elapsed, isFa)
    }

    private suspend fun probeTlsSniCandidate(sni: String, timeoutMs: Int): Boolean = withContext(Dispatchers.IO) {
        val rawSocket = Socket()
        activeDiagnosticSockets.add(rawSocket)
        var sslSocket: SSLSocket? = null
        try {
            rawSocket.soTimeout = timeoutMs
            rawSocket.connect(InetSocketAddress("162.159.193.1", 443), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(rawSocket, sni, 443, true) as SSLSocket
            sslSocket = wrapped
            wrapped.soTimeout = timeoutMs
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            params.applicationProtocols = arrayOf("h2", "http/1.1")
            wrapped.sslParameters = params
            wrapped.startHandshake()
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            activeDiagnosticSockets.remove(rawSocket)
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }

    private fun runNotificationsCheck(context: Context?, isFa: Boolean): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val allowed = if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            true
        } else {
            runCatching {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_NOTIFICATIONS,
            title = checkTitle(DiagnosticCheckId.DEVICE_NOTIFICATIONS, isFa),
            status = if (allowed) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.WARNING,
            summary = if (allowed) {
                if (isFa) "مجوز اعلان فعال است" else "Notifications enabled"
            } else {
                if (isFa) "مجوز اعلان داده نشده است" else "Notifications permission denied"
            },
            explanation = if (allowed) "" else {
                if (isFa) "برای نمایش وضعیت پایدار سرویس VPN در پس‌زمینه اعلان لازم است." else "Notification access helps keep the foreground VPN service visible and reliable."
            },
            suggestedFix = if (allowed) null else {
                if (isFa) "اعلان‌های برنامه را فعال کنید." else "Request POST_NOTIFICATIONS permission."
            },
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.DEVICE,
            fixAction = if (allowed) DiagnosticFixAction.NONE else DiagnosticFixAction.REQUEST_NOTIFICATIONS
        )
    }

    private fun runBatteryOptimizationCheck(
        context: Context?,
        appSettings: AppSettings,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val exempt = if (context != null) {
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            }.getOrDefault(false)
        } else {
            true
        }
        val isXiaomi = app.novavpn.core.BatteryOptimizationPlanner.isXiaomiOrHyperOs()
        val userConfirmed = isXiaomi && appSettings.xiaomiBatteryConfirmed
        val effectivelyOk = exempt || userConfirmed
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_BATTERY,
            title = checkTitle(DiagnosticCheckId.DEVICE_BATTERY, isFa),
            status = if (effectivelyOk) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.WARNING,
            summary = when {
                exempt -> if (isFa) "برنامه از محدودیت باتری معاف است" else "Exempt from battery optimization"
                userConfirmed -> if (isFa) "تنظیمات باتری شیائومی/HyperOS توسط شما تأیید شد" else "Xiaomi/HyperOS battery steps confirmed by user"
                isXiaomi -> if (isFa) "وضعیت در شیائومی/HyperOS نامشخص است؛ راهنمای دستی را بررسی کنید" else "Battery exemption status cannot be auto-verified on Xiaomi/HyperOS"
                else -> if (isFa) "بهینه‌سازی باتری فعال است (خطر قطع در پس‌زمینه)" else "Battery optimization active (may kill VPN in background)"
            },
            explanation = when {
                effectivelyOk -> ""
                isXiaomi -> if (isFa) "شیائومی/HyperOS وضعیت معافیت را به‌درستی گزارش نمی‌کند و نیازمند تنظیم دستی Autostart و باتری است." else "Xiaomi/HyperOS does not reliably report standard Android battery exemption and needs Autostart + Unrestricted battery."
                else -> if (isFa) "سیستم ممکن است هسته VPN را هنگام قفل صفحه متوقف کند." else "Android Doze may suspend background tunnel sockets while the screen is off."
            },
            suggestedFix = when {
                effectivelyOk -> null
                isXiaomi -> if (isFa) "در تنظیمات راهنمای ۴ مرحله‌ای شیائومی را انجام داده و «انجام دادم» را بزنید." else "Complete the Xiaomi/HyperOS step-by-step battery guide in Settings and tap I've done this."
                else -> if (isFa) "درخواست مستقیم معافیت باتری را بزنید." else "Grant direct battery optimization exemption."
            },
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.DEVICE,
            fixAction = if (effectivelyOk) DiagnosticFixAction.NONE else DiagnosticFixAction.REQUEST_BATTERY_EXEMPT
        )
    }

    fun collectDeviceSystemChecks(
        context: Context?,
        appSettings: AppSettings,
        isFa: Boolean
    ): List<DiagnosticCheckRow> = listOf(
        runVpnPermissionCheck(context, appSettings, isFa),
        runNotificationsCheck(context, isFa),
        runBatteryOptimizationCheck(context, appSettings, isFa),
        runAlwaysOnCheck(context, isFa)
    )

    private fun runAlwaysOnCheck(context: Context?, isFa: Boolean): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val (status, summary, suggestion) = if (context == null) {
            Triple(DiagnosticCheckStatus.OK, "Unknown", null)
        } else {
            runCatching {
                val pkg = Settings.Secure.getString(context.contentResolver, "always_on_vpn_app")
                val lockdown = Settings.Secure.getInt(context.contentResolver, "always_on_vpn_lockdown", 0) == 1
                when {
                    pkg == context.packageName && lockdown -> Triple(
                        DiagnosticCheckStatus.OK,
                        if (isFa) "روشن + مسدودکردن بدون VPN" else "On + Block connections without VPN",
                        null
                    )
                    pkg == context.packageName -> Triple(
                        DiagnosticCheckStatus.OK,
                        if (isFa) "VPN همیشگی فعال است" else "Always-on VPN enabled",
                        null
                    )
                    !pkg.isNullOrBlank() -> Triple(
                        DiagnosticCheckStatus.WARNING,
                        if (isFa) "روی برنامه دیگری تنظیم شده ($pkg)" else "Configured for another app ($pkg)",
                        if (isFa) "تنظیمات VPN اندروید را برای تغییر به Nova باز کنید." else "Open Android VPN settings if you want Nova as Always-on VPN."
                    )
                    else -> Triple(
                        DiagnosticCheckStatus.OK,
                        if (isFa) "خاموش (اختیاری)" else "Off (optional)",
                        null
                    )
                }
            }.getOrElse {
                Triple(
                    DiagnosticCheckStatus.OK,
                    if (isFa) "توسط سیستم مدیریت می‌شود" else "Managed by system",
                    null
                )
            }
        }
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_ALWAYS_ON,
            title = checkTitle(DiagnosticCheckId.DEVICE_ALWAYS_ON, isFa),
            status = status,
            summary = summary,
            suggestedFix = suggestion,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.DEVICE,
            fixAction = if (status == DiagnosticCheckStatus.WARNING) DiagnosticFixAction.OPEN_VPN_SETTINGS else DiagnosticFixAction.NONE
        )
    }

    private suspend fun runRoutingGeoCheck(
        profile: VpnProfile,
        appSettings: AppSettings,
        effectiveRoute: RouteChain,
        geoRepo: GeoResourceRepository?,
        effectiveProxyPort: Int?,
        effectiveAuth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val compiled = runCatching {
            geoRepo?.compileRulesForProfile(profile, appSettings, effectiveRoute)
        }.getOrNull()
        val geoDiag = runCatching { geoRepo?.inspectGeoDiagnostics(listOf(profile), profile) }.getOrNull()
        val directCount = compiled?.directRules?.size ?: 0
        val blockCount = compiled?.blockRules?.size ?: 0
        val skippedForChain = compiled?.geoDirectSkippedForChain
            ?: GeoRulePolicy.shouldSkipGeoDirectForChain(effectiveRoute, appSettings)
        val disabledByUser = compiled?.disabledByUser ?: appSettings.disableAllGeoDirectRules
        val zeroTokens = compiled?.tokenEntryCounts.orEmpty()
            .filterValues { it == 0 }
            .keys
            .sorted()

        val directHosts = listOf("https://www.aparat.com", "https://www.digikala.com")
        var irMs: Long? = null
        var irCode: Int? = null
        var irHostUsed = "www.aparat.com"
        val directClient = createClient(socksPort = null, auth = null, timeoutMs = 4_500L, followRedirects = true)
        for (url in directHosts) {
            val probe = runCatching {
                val headReq = Request.Builder().url(url).head().header("User-Agent", "NovaVPN/1.0").build()
                var code = 0
                val elapsed = measureTimeMillis {
                    executeTracked(activeDiagnosticCalls, directClient, headReq) { resp ->
                        code = resp.code
                    }
                }
                if (code == 405 || code == 501) {
                    val getReq = Request.Builder().url(url).get().header("User-Agent", "NovaVPN/1.0").build()
                    measureTimeMillis {
                        executeTracked(activeDiagnosticCalls, directClient, getReq) { resp ->
                            code = resp.code
                        }
                    } to code
                } else {
                    elapsed to code
                }
            }.getOrNull()
            if (probe != null && probe.second in 200..399) {
                irMs = probe.first.coerceAtLeast(1L)
                irCode = probe.second
                irHostUsed = url.removePrefix("https://")
                break
            }
        }

        val foreignClient = createClient(socksPort = effectiveProxyPort, auth = effectiveAuth, timeoutMs = 6_000L)
        var foreignMs: Long? = null
        var foreignOk = false
        runCatching {
            val req = Request.Builder()
                .url("https://cp.cloudflare.com/generate_204")
                .header("User-Agent", "NovaVPN/1.0")
                .build()
            var code = 0
            val elapsed = measureTimeMillis {
                executeTracked(activeDiagnosticCalls, foreignClient, req) { resp ->
                    code = resp.code
                }
            }
            foreignOk = code in 200..299
            foreignMs = elapsed.coerceAtLeast(1L)
        }

        val irLabel = if (isFa) "سایت ایرانی (مستقیم)" else "Iranian site (direct)"
        val irStatusStr = if (irMs != null) {
            "$irLabel [$irHostUsed]: ${irMs}ms (HTTP $irCode)"
        } else {
            "$irLabel [$irHostUsed]: ${if (isFa) "ناموفق" else "failed"}"
        }
        val foreignPath = if (vpnConnected) "tunnel" else "direct (VPN off)"
        val foreignLabel = if (isFa) "سایت خارجی ($foreignPath)" else "Foreign site ($foreignPath)"
        val foreignStatusStr = if (foreignOk && foreignMs != null) {
            "$foreignLabel: ${foreignMs}ms"
        } else {
            "$foreignLabel: ${if (isFa) "ناموفق" else "failed"}"
        }

        val suggestPreset = geoDiag?.suggestIranDatPreset == true
        val optionalAdsOnlyMissing = zeroTokens == listOf("geosite:category-ads-all") &&
            blockCount == 0 &&
            !suggestPreset
        val nonOptionalZeroTokens = zeroTokens.filterNot {
            it.equals("geosite:category-ads-all", ignoreCase = true)
        }

        val geoEmpty = directCount == 0 && blockCount == 0 && !suggestPreset
        val zeroWarning = when {
            geoEmpty -> if (isFa) "\ngeo خالی است — اختیاری" else "\nGeo is empty — optional"
            nonOptionalZeroTokens.isNotEmpty() -> {
                if (isFa) "\nبرچسب‌های بدون مدخل (۰): ${nonOptionalZeroTokens.joinToString(", ")}"
                else "\n0-entry tokens: ${nonOptionalZeroTokens.joinToString(", ")}"
            }
            else -> ""
        }

        val chainNotice = when {
            skippedForChain -> if (isFa) {
                "\nقوانین مستقیم Geo در مسیر ${effectiveRoute.name} نادیده گرفته شدند (فقط *.ir و رنج‌های خصوصی)"
            } else {
                "\nGeo direct rules skipped on ${effectiveRoute.name} chain (built-in *.ir & private CIDRs only)"
            }
            disabledByUser -> if (isFa) {
                "\nقوانین مستقیم Geo توسط کاربر غیرفعال شده‌اند"
            } else {
                "\nGeo direct rules disabled by user"
            }
            else -> ""
        }

        if (blockCount == 0) {
            LogRepository.i(
                "Diagnostics",
                "geo_rules_info: direct=$directCount block=$blockCount optionalAdsOnlyMissing=$optionalAdsOnlyMissing geoEmpty=$geoEmpty"
            )
        }

        val summary = buildString {
            append(
                if (isFa) "بررسی قوانین مسیر انجام شد"
                else "Routing rule check completed"
            )
            append(chainNotice)
            append(zeroWarning)
            append("\n$irStatusStr")
            append("\n$foreignStatusStr")
        }

        val status = when {
            vpnConnected && !foreignOk -> DiagnosticCheckStatus.FAIL
            suggestPreset || (!geoEmpty && nonOptionalZeroTokens.isNotEmpty()) || irMs == null -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.OK
        }
        val explanation = when {
            vpnConnected && !foreignOk -> {
                if (isFa) "درخواست سایت خارجی از طریق تونل پاسخ نداد." else "Foreign host check failed through active tunnel."
            }
            suggestPreset -> {
                if (isFa) {
                    "فایل iran.dat در دسترس است اما قوانین پروفایل هنوز از آن استفاده نمی‌کنند."
                } else {
                    "iran.dat tags (ads, ir, other) are imported, but profile rules aren't using them yet."
                }
            }
            !geoEmpty && nonOptionalZeroTokens.isNotEmpty() -> {
                if (isFa) "برخی قوانین Geo با ۰ مدخل نادیده گرفته شدند." else "Some geo tokens matched 0 rules in .dat files."
            }
            irMs == null -> {
                if (isFa) "تست مستقیم سایت ایرانی با خطا مواجه شد." else "Direct Iranian host probe did not respond."
            }
            geoEmpty -> if (isFa) "geo خالی است — اختیاری." else "Geo is empty — optional."
            else -> ""
        }

        val (fixAction, fixText) = when {
            suggestPreset -> DiagnosticFixAction.APPLY_IRAN_DAT_PRESET to (
                if (isFa) "اعمال الگوی iran.dat (تبلیغات -> ads، مستقیم -> ir, other)."
                else "Apply iran.dat preset (block: ads, direct: ir, other)."
            )
            nonOptionalZeroTokens.isNotEmpty() -> DiagnosticFixAction.MANUAL to (
                if (isFa) "فایل .dat مناسب را در تنظیمات Geo-Resources وارد کنید." else "Import matching .dat file in Settings -> Geo-Resources."
            )
            vpnConnected && !foreignOk -> DiagnosticFixAction.CLEAR_STALE_GATEWAY_RECONNECT to (
                if (isFa) "دروازه ذخیره‌شده را پاک کرده و با اسکن تازه متصل شوید." else "Clear saved gateway and reconnect with a fresh scan."
            )
            blockCount == 0 -> DiagnosticFixAction.MANUAL to (
                if (isFa) "فایل geosite یا iran.dat را از Settings -> Geo-Resources نصب کنید." else "Install geosite or iran.dat in Settings -> Geo-Resources."
            )
            else -> DiagnosticFixAction.NONE to null
        }

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.ROUTING_GEO,
            title = checkTitle(DiagnosticCheckId.ROUTING_GEO, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fixText,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
            group = DiagnosticGroup.ROUTING_GEO,
            fixAction = fixAction
        )
    }

    internal fun runDnsCheckRow(
        profile: VpnProfile,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean,
        systemDnsLookup: (String) -> List<String> = { host ->
            runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }.getOrDefault(emptyList())
        },
        dohProbeOverride: (() -> Pair<Int, Long>)? = null
    ): Triple<DiagnosticCheckRow, Boolean?, String> {
        val t0 = System.currentTimeMillis()
        if (!vpnConnected) {
            val resolvedIps = runCatching { systemDnsLookup("cloudflare-dns.com") }.getOrDefault(emptyList())
            val blockEvaluation = evaluateDisconnectedDnsBlockPage(resolvedIps, isFa)
            if (blockEvaluation != null) {
                val (warnRowSummary, warnExplanation) = blockEvaluation
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                return Triple(
                    DiagnosticCheckRow(
                        id = DiagnosticCheckId.DNS_LEAK,
                        title = checkTitle(DiagnosticCheckId.DNS_LEAK, isFa),
                        status = DiagnosticCheckStatus.WARNING,
                        summary = warnRowSummary,
                        explanation = warnExplanation,
                        suggestedFix = null,
                        durationMs = ms,
                        details = resolvedIps.joinToString(", "),
                        group = DiagnosticGroup.LEAKS_DNS,
                        fixAction = DiagnosticFixAction.NONE
                    ),
                    null,
                    warnRowSummary
                )
            }
        }

        val (safe, summary, details) = checkDnsAndResolution(profile, socksPort, auth, vpnConnected, isFa, dohProbeOverride)
        val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val row = DiagnosticCheckRow(
            id = DiagnosticCheckId.DNS_LEAK,
            title = checkTitle(DiagnosticCheckId.DNS_LEAK, isFa),
            status = if (safe) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.WARNING,
            summary = summary,
            explanation = if (safe) "" else {
                if (isFa) "DNS رمزنگاری‌نشده یا خطا در پرس‌وجوی DoH." else "Unencrypted DNS configured or DoH probe failed."
            },
            suggestedFix = if (!safe) {
                if (isFa) "تغییر حالت DNS به DoH کلودفلر روی تونل." else "Switch DNS mode to Cloudflare DoH over tunnel."
            } else null,
            durationMs = ms,
            details = details,
            group = DiagnosticGroup.LEAKS_DNS,
            fixAction = if (!safe) DiagnosticFixAction.SWITCH_DNS_DOH else DiagnosticFixAction.NONE
        )
        return Triple(row, safe, summary)
    }

    private fun checkDnsAndResolution(
        profile: VpnProfile,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean,
        dohProbeOverride: (() -> Pair<Int, Long>)? = null
    ): Triple<Boolean, String, String?> {
        return try {
            val tunnelCode: Int
            val dohViaTunnelMs: Long
            if (dohProbeOverride != null) {
                val (c, ms) = dohProbeOverride()
                tunnelCode = c
                dohViaTunnelMs = ms.coerceAtLeast(1L)
            } else {
                val tunnelClient = createClient(socksPort, auth, timeoutMs = 6_000L)
                var code = 0
                val elapsed = measureTimeMillis {
                    val req = Request.Builder()
                        .url("https://cloudflare-dns.com/dns-query?name=example.com&type=A")
                        .header("Accept", "application/dns-json")
                        .build()
                    executeTracked(activeDiagnosticCalls, tunnelClient, req) { resp ->
                        code = resp.code
                    }
                }.coerceAtLeast(1L)
                tunnelCode = code
                dohViaTunnelMs = elapsed
            }

            if (tunnelCode !in 200..299) {
                return Triple(
                    false,
                    if (isFa) "بررسی DoH ناموفق بود (HTTP $tunnelCode)" else "DoH check failed (HTTP $tunnelCode)",
                    null
                )
            }

            val timingDetail = if (vpnConnected) {
                if (isFa) "زمان پاسخ DoH از تونل: ${dohViaTunnelMs}ms" else "Tunnel DoH query: ${dohViaTunnelMs}ms"
            } else {
                if (isFa) "زمان پاسخ DoH مستقیم: ${dohViaTunnelMs}ms" else "Direct DoH query: ${dohViaTunnelMs}ms"
            }

            when {
                !vpnConnected -> Triple(
                    true,
                    if (isFa) "متصل نیست؛ DoH در دسترس است (${dohViaTunnelMs}ms)"
                    else "Not connected; DoH reachable (${dohViaTunnelMs}ms)",
                    timingDetail
                )
                profile.dnsMode == DnsMode.DOH || profile.dnsMode == DnsMode.DOT -> Triple(
                    true,
                    if (isFa) "DNS رمزنگاری‌شده (${profile.dnsMode.name}) روی تونل فعال است · $timingDetail"
                    else "Encrypted DNS (${profile.dnsMode.name}) active via tunnel · $timingDetail",
                    timingDetail
                )
                else -> Triple(
                    false,
                    if (isFa) "DNS ساده تنظیم شده است؛ برای جلوگیری از نشت به DoH تغییر دهید"
                    else "Plain DNS configured; switch to DoH for leak protection",
                    timingDetail
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LogRepository.w("Diagnostics", "DNS check failed: ${e.message}")
            Triple(
                false,
                if (isFa) "تست DNS ناموفق: ${e.message ?: "تایم‌اوت"}" else "DNS probe failed: ${e.message ?: "timeout"}",
                null
            )
        }
    }

    suspend fun testDomain(
        rawQuery: String,
        profile: VpnProfile,
        appSettings: AppSettings,
        effectiveRoute: RouteChain,
        geoRepo: GeoResourceRepository?,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean
    ): DomainTestResult = withContext(Dispatchers.IO) {
        val host = GeoRulePolicy.normalizeQueryDomain(rawQuery)
        val compiled = runCatching {
            geoRepo?.compileRulesForProfile(profile, appSettings, effectiveRoute)
        }.getOrNull()
        val ruleMatch = GeoRulePolicy.matchDomainAgainstRules(
            rawQuery = host,
            profile = profile,
            compiledEntries = compiled?.compiledEntries.orEmpty(),
            settings = appSettings,
            effectiveRoute = effectiveRoute
        )
        if (host.isBlank()) {
            return@withContext evaluateDomainTestResult(
                queryDomain = rawQuery.trim(),
                ruleMatch = ruleMatch,
                systemIps = emptyList(),
                tunnelIps = emptyList(),
                tunnelFetch = null,
                directFetch = null,
                vpnConnected = vpnConnected,
                isFa = isFa
            )
        }

        val systemIps = runCatching {
            InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.distinct()
        }.getOrDefault(emptyList())
        val systemIspBlocked = systemIps.any { GeoRulePolicy.isIranIspBlockPageIp(it) }

        val tunnelPort = if (vpnConnected && socksPort != null && socksPort > 0) socksPort else null
        val tunnelAuth = if (tunnelPort != null) auth else null

        val tunnelIps = if (tunnelPort != null) {
            queryDohIpsViaTunnel(host, tunnelPort, tunnelAuth)
        } else {
            emptyList()
        }

        val tunnelFetch = if (tunnelPort != null) {
            probeSingleHttpHost(host, tunnelPort, tunnelAuth, preResolvedIps = tunnelIps)
        } else {
            null
        }

        val directFetch = if (ruleMatch.action == DomainRuleAction.DIRECT || !vpnConnected) {
            if (systemIspBlocked) {
                DomainFetchOutcome(
                    reachable = false,
                    errorType = DomainFetchErrorType.DNS_BLOCK_PAGE,
                    errorDetail = systemIps.joinToString(", ")
                )
            } else {
                probeSingleHttpHost(host, socksPort = null, auth = null, preResolvedIps = systemIps)
            }
        } else {
            null
        }

        evaluateDomainTestResult(
            queryDomain = host,
            ruleMatch = ruleMatch,
            systemIps = systemIps,
            tunnelIps = tunnelIps,
            tunnelFetch = tunnelFetch,
            directFetch = directFetch,
            vpnConnected = vpnConnected,
            isFa = isFa
        )
    }

    private fun queryDohIpsViaTunnel(
        host: String,
        socksPort: Int,
        auth: SessionProxyAuth?
    ): List<String> = runCatching {
        val client = createClient(socksPort, auth, timeoutMs = 6_000L)
        val req = Request.Builder()
            .url("https://cloudflare-dns.com/dns-query?name=$host&type=A")
            .header("Accept", "application/dns-json")
            .build()
        executeTracked(activeDiagnosticCalls, client, req) { resp ->
            if (!resp.isSuccessful) emptyList()
            else parseDohJsonIps(resp.body?.string().orEmpty())
        }
    }.getOrDefault(emptyList())

    private fun probeSingleHttpHost(
        host: String,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        preResolvedIps: List<String>
    ): DomainFetchOutcome {
        if (socksPort == null && preResolvedIps.any { GeoRulePolicy.isIranIspBlockPageIp(it) }) {
            return DomainFetchOutcome(
                reachable = false,
                errorType = DomainFetchErrorType.DNS_BLOCK_PAGE,
                errorDetail = preResolvedIps.joinToString(", ")
            )
        }
        val client = createClient(socksPort = socksPort, auth = auth, timeoutMs = 6_000L, followRedirects = true)
        return try {
            var code = 0
            var elapsed = measureTimeMillis {
                val headReq = Request.Builder()
                    .url("https://$host/")
                    .head()
                    .header("User-Agent", "NovaVPN/1.0")
                    .build()
                executeTracked(activeDiagnosticCalls, client, headReq) { resp ->
                    code = resp.code
                }
            }.coerceAtLeast(1L)
            if (code == 405 || code == 501) {
                elapsed = measureTimeMillis {
                    val getReq = Request.Builder()
                        .url("https://$host/")
                        .get()
                        .header("User-Agent", "NovaVPN/1.0")
                        .build()
                    executeTracked(activeDiagnosticCalls, client, getReq) { resp ->
                        code = resp.code
                    }
                }.coerceAtLeast(1L)
            }
            if (code in 200..399) {
                DomainFetchOutcome(
                    reachable = true,
                    httpCode = code,
                    latencyMs = elapsed
                )
            } else {
                DomainFetchOutcome(
                    reachable = false,
                    httpCode = code,
                    latencyMs = elapsed,
                    errorType = DomainFetchErrorType.HTTP_CODE,
                    errorDetail = "HTTP $code"
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val errType = classifyFetchException(e)
            DomainFetchOutcome(
                reachable = false,
                errorType = errType,
                errorDetail = InputValidators.redactSensitiveForLog(e.message ?: e.javaClass.simpleName)
            )
        }
    }

    private fun runIpv6LeakRow(
        context: Context?,
        profile: VpnProfile,
        appSettings: AppSettings,
        vpnConnected: Boolean,
        exitIp: String?,
        isFa: Boolean
    ): Pair<DiagnosticCheckRow, Boolean?> {
        val t0 = System.currentTimeMillis()
        val selfExcluded = vpnConnected && (context?.let {
            SplitTunnelPlanner.isSelfExcluded(it.packageName, appSettings)
        } ?: false)

        var directV6Reachable = false
        var directV6Ip: String? = null
        if (vpnConnected && !selfExcluded && !profile.ipv6Enabled) {
            // Direct (no-proxy) request from the app process to check real leak outside tunnel
            val directClient = createClient(socksPort = null, auth = null, timeoutMs = 4_000L)
            directV6Ip = runCatching {
                val req = Request.Builder().url("https://v6.ident.me/").build()
                executeTracked(activeDiagnosticCalls, directClient, req) { resp ->
                    if (resp.isSuccessful) resp.body?.string()?.trim()?.takeIf { it.contains(':') } else null
                }
            }.getOrNull()
            directV6Reachable = directV6Ip != null
        }

        val eval = evaluateIpv6LeakResult(
            vpnConnected = vpnConnected,
            ipv6Enabled = profile.ipv6Enabled,
            selfExcludedFromVpn = selfExcluded,
            directIpv6Reachable = directV6Reachable,
            directIpv6Ip = directV6Ip,
            tunnelExitIp = exitIp,
            isFa = isFa
        )
        val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.IPV6_LEAK,
            title = checkTitle(DiagnosticCheckId.IPV6_LEAK, isFa),
            status = eval.status,
            summary = eval.summary,
            explanation = eval.explanation,
            suggestedFix = eval.suggestedFix,
            durationMs = ms,
            group = DiagnosticGroup.LEAKS_DNS,
            fixAction = eval.fixAction
        ) to eval.safe
    }

    private fun runCaptivePortalCheck(
        isFa: Boolean,
        onDateHeader: (String?) -> Unit
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val directClient = createClient(socksPort = null, auth = null, timeoutMs = 5_000L, followRedirects = false)
        var code: Int? = null
        var location: String? = null
        var errMsg: String? = null

        val urls = listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204"
        )
        for (url in urls) {
            val outcome = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "NovaVPN/1.0").build()
                executeTracked(activeDiagnosticCalls, directClient, req) { resp ->
                    onDateHeader(resp.header("Date"))
                    Triple(resp.code, resp.header("Location"), resp.body?.string()?.take(200))
                }
            }
            if (outcome.isSuccess) {
                val (c, loc, _) = outcome.getOrThrow()
                code = c
                location = loc
                break
            } else {
                val ex = outcome.exceptionOrNull()
                if (ex is CancellationException) throw ex
                errMsg = ex?.message
            }
        }

        val status = classifyCaptivePortalHttpCode(code)
        val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val summary = when (status) {
            DiagnosticCheckStatus.OK -> if (isFa) "پورتال احراز هویت یافت نشد (HTTP 204)" else "No captive portal detected (HTTP 204)"
            DiagnosticCheckStatus.WARNING -> {
                val locInfo = location?.let { " → ${InputValidators.redactSensitiveForLog(it)}" } ?: ""
                if (isFa) "پورتال احراز هویت شبکه تشخیص داده شد (HTTP $code$locInfo)" else "Captive portal detected (HTTP $code$locInfo)"
            }
            else -> if (isFa) "بررسی پورتال ناموفق: ${errMsg ?: "تایم‌اوت"}" else "Portal check unreachable: ${errMsg ?: "timeout"}"
        }
        val explanation = when (status) {
            DiagnosticCheckStatus.OK -> ""
            DiagnosticCheckStatus.WARNING -> if (isFa) "وای‌فای یا شبکه نیازمند ورود در مرورگر است." else "Network is redirecting HTTP traffic to a login page."
            else -> if (isFa) "درخواست ۲٠۴ پاسخی دریافت نکرد." else "Connectivity 204 probe did not return a response."
        }
        val fix = if (status == DiagnosticCheckStatus.WARNING) {
            if (isFa) "ابتدا در مرورگر صفحه ورود وای‌فای را تایید کرده سپس VPN را وصل کنید." else "Complete the Wi-Fi portal sign-in in your browser before connecting VPN."
        } else null

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.CAPTIVE_PORTAL,
            title = checkTitle(DiagnosticCheckId.CAPTIVE_PORTAL, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fix,
            durationMs = ms,
            group = DiagnosticGroup.DEVICE,
            fixAction = if (status == DiagnosticCheckStatus.WARNING) DiagnosticFixAction.MANUAL else DiagnosticFixAction.NONE
        )
    }

    private fun runTimeSkewCheck(
        cachedHttpDate: String?,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        var dateHeader = cachedHttpDate
        if (dateHeader.isNullOrBlank()) {
            val client = createClient(socksPort, auth, timeoutMs = 5_000L)
            runCatching {
                val req = Request.Builder().url("https://cp.cloudflare.com/generate_204").build()
                executeTracked(activeDiagnosticCalls, client, req) { resp ->
                    dateHeader = resp.header("Date")
                }
            }
        }
        val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val skewMs = parseClockSkewMs(dateHeader, System.currentTimeMillis())
        if (skewMs == null) {
            return DiagnosticCheckRow(
                id = DiagnosticCheckId.TIME_SYNC,
                title = checkTitle(DiagnosticCheckId.TIME_SYNC, isFa),
                status = DiagnosticCheckStatus.OK,
                summary = if (isFa) "هدر زمان سرور دریافت نشد (بررسی نشده)" else "Server Date header unavailable (skipped)",
                durationMs = ms,
                group = DiagnosticGroup.DEVICE
            )
        }
        val absSec = abs(skewMs) / 1000L
        val tooSkewed = abs(skewMs) > MAX_ALLOWED_CLOCK_SKEW_MS
        return DiagnosticCheckRow(
            id = DiagnosticCheckId.TIME_SYNC,
            title = checkTitle(DiagnosticCheckId.TIME_SYNC, isFa),
            status = if (tooSkewed) DiagnosticCheckStatus.WARNING else DiagnosticCheckStatus.OK,
            summary = if (isFa) "اختلاف ساعت: ${absSec} ثانیه" else "Clock skew: ${absSec}s",
            explanation = if (tooSkewed) {
                if (isFa) "اختلاف بیش از ۲ دقیقه باعث خطای TLS و WireGuard می‌شود."
                else "Clock differs by > 2 minutes; TLS and WireGuard handshakes may fail."
            } else "",
            suggestedFix = if (tooSkewed) {
                if (isFa) "تنظیم خودکار تاریخ و ساعت اندروید را روشن کنید." else "Enable Automatic date & time in Android Settings."
            } else null,
            durationMs = ms,
            group = DiagnosticGroup.DEVICE,
            fixAction = if (tooSkewed) DiagnosticFixAction.OPEN_DATE_SETTINGS else DiagnosticFixAction.NONE
        )
    }

    private data class SpeedEndpointAttemptFailure(
        val host: String,
        val httpCode: Int?,
        val headersSummary: String,
        val errorDetail: String
    )

    suspend fun runSpeedAndBufferbloatTest(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        baselineLatencyMs: Int? = null,
        probeUrl: String = DEFAULT_SPEED_PROBE_URL,
        downloadUrl: String = DEFAULT_SPEED_DOWNLOAD_URL,
        uploadUrl: String = DEFAULT_SPEED_UPLOAD_URL,
        downloadTargetBytes: Long = 4_000_000L,
        uploadTargetBytes: Long = 1_500_000L,
        languageCode: String = "en",
        probeUrls: List<String> = if (probeUrl == DEFAULT_SPEED_PROBE_URL) {
            SPEED_PROBE_ENDPOINTS
        } else {
            listOf(probeUrl) + SPEED_PROBE_ENDPOINTS.filterNot { it == probeUrl }
        },
        downloadUrls: List<String> = if (downloadUrl == DEFAULT_SPEED_DOWNLOAD_URL) {
            SPEED_DOWNLOAD_ENDPOINTS
        } else {
            listOf(downloadUrl)
        },
        uploadUrls: List<String> = if (uploadUrl == DEFAULT_SPEED_UPLOAD_URL) {
            SPEED_UPLOAD_ENDPOINTS
        } else {
            listOf(uploadUrl)
        },
        httpClientOverride: OkHttpClient? = null,
        route: String = "unknown",
        onProgress: (Float) -> Unit
    ): Result<SpeedTestResult> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            if (vpnConnected && httpClientOverride == null && (socksPort == null || socksPort <= 0)) {
                val reason = if (languageCode.trim().lowercase(Locale.US).startsWith("fa")) {
                    "پورت نهایی تونل در دسترس نیست؛ اتصال را دوباره برقرار کنید."
                } else {
                    "VPN is connected but the final tunnel SOCKS port is unavailable; try reconnecting."
                }
                LogRepository.w("SpeedTest", "failed route=$route port=${socksPort ?: 0} reason=no_tunnel_port")
                error(reason)
            }
            val effectivePort = if (vpnConnected) socksPort else null
            val effectiveAuth = if (effectivePort != null) auth else null
            val viaTunnel = vpnConnected && (effectivePort != null || httpClientOverride != null)
            val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
            val client = httpClientOverride ?: createClient(
                socksPort = effectivePort,
                auth = effectiveAuth,
                timeoutMs = 15_000L,
                readTimeoutMs = 45_000L,
                writeTimeoutMs = 45_000L,
                callTimeoutMs = 60_000L,
                dns = Socks5CloudflareIpDns
            )

            // 1. Warm up socket / TLS / HTTP2 / tunnel path with fallback probes
            onProgress(0.03f)
            var activeProbeUrl = probeUrls.firstOrNull() ?: DEFAULT_SPEED_PROBE_URL
            var warmupOk = false
            var lastWarmupErr: Throwable? = null
            for (candidateProbe in probeUrls) {
                LogRepository.i("SpeedTest", "probe route=$route port=${effectivePort ?: 0} endpoint=$candidateProbe")
                val attempt = runCatchingCancellable {
                    val warmReqBuilder = Request.Builder()
                        .url(candidateProbe)
                        .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                        .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                    if (candidateProbe.contains("cloudflare.com/cdn-cgi/trace")) {
                        warmReqBuilder.header("Host", "cloudflare.com")
                    }
                    executeTracked(activeSpeedCalls, client, warmReqBuilder.build()) { resp ->
                        resp.body?.close()
                        if (resp.code !in 200..299) error("Warmup HTTP ${resp.code}")
                    }
                }
                if (attempt.isSuccess) {
                    activeProbeUrl = candidateProbe
                    warmupOk = true
                    LogRepository.i("SpeedTest", "ok route=$route port=${effectivePort ?: 0} endpoint=$candidateProbe")
                    break
                } else {
                    lastWarmupErr = attempt.exceptionOrNull()
                    LogRepository.w(
                        "SpeedTest",
                        "failed route=$route port=${effectivePort ?: 0} endpoint=$candidateProbe exception=${lastWarmupErr?.message}"
                    )
                }
            }
            if (!warmupOk) {
                val pathLabel = testedPathLabel(viaTunnel, isFa)
                val warmupReason = if (!isFa) {
                    lastWarmupErr?.message ?: "connection failed"
                } else {
                    when {
                        lastWarmupErr is java.net.SocketTimeoutException ->
                            "مهلت اتصال یا دریافت پاسخ به پایان رسید"
                        lastWarmupErr?.message.orEmpty().contains("SOCKS5", ignoreCase = true) ->
                            "خطا در ارتباط با پورت محلی تونل"
                        lastWarmupErr?.message.orEmpty().contains("resolve", ignoreCase = true) ||
                            lastWarmupErr?.message.orEmpty().contains("DNS", ignoreCase = true) ->
                            "خطای DNS در مسیر تونل"
                        else -> "میزبان آزمایش مسدود است یا پاسخ معتبری نداد"
                    }
                }
                val errMsg = if (isFa) {
                    "سرور آزمایش در دسترس نیست ($pathLabel): $warmupReason"
                } else {
                    "Test server unreachable ($pathLabel): $warmupReason"
                }
                LogRepository.w(
                    "SpeedTest",
                    "result route=$route port=${effectivePort ?: 0} viaTunnel=$viaTunnel result=failed reason=${lastWarmupErr?.message ?: warmupReason}"
                )
                throw IOException(errMsg, lastWarmupErr)
            }

            // 2. Idle latency baseline: 4 samples on kept-alive client -> median
            val idleSamples = mutableListOf<Int>()
            repeat(4) { idx ->
                val sample = runCatching {
                    var ok = false
                    val ms = measureTimeMillis {
                        val req = Request.Builder()
                            .url(activeProbeUrl)
                            .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                            .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                            .build()
                        executeTracked(activeSpeedCalls, client, req) { resp ->
                            ok = resp.code in 200..299
                            resp.body?.close()
                        }
                    }
                    if (ok) ms.toInt().coerceAtLeast(1) else null
                }.getOrNull()
                if (sample != null) idleSamples += sample
                onProgress(0.04f + (idx + 1) * 0.02f)
                if (idx < 3) delay(40L)
            }
            val idleMedianMs = medianInt(idleSamples) ?: baselineLatencyMs
            LogRepository.i(
                "SpeedTest",
                "baseline route=$route port=${effectivePort ?: 0} endpoint=$activeProbeUrl samples=${idleSamples.size} medianMs=$idleMedianMs"
            )

            // 3. Download test + concurrent latency under download load (~300ms spacing)
            val dlSamples = Collections.synchronizedList(mutableListOf<Int>())
            val dlRunning = AtomicBoolean(true)
            var totalDownloaded = 0L
            var downloadHostUsed: String? = null
            var dlFallbackErrorMsg: String? = null
            val dlElapsedMs = coroutineScope {
                val sampler = launch {
                    var first = true
                    while (isActive && dlRunning.get() && dlSamples.size < 4) {
                        delay(if (first) 15L else 300L)
                        first = false
                        if (!dlRunning.get() && dlSamples.isNotEmpty()) break
                        runCatching {
                            var ok = false
                            val ms = measureTimeMillis {
                                val req = Request.Builder()
                                    .url(activeProbeUrl)
                                    .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                                    .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                                    .build()
                                executeTracked(activeSpeedCalls, client, req) { resp ->
                                    ok = resp.code in 200..299
                                    resp.body?.close()
                                }
                            }
                            if (ok) dlSamples += ms.toInt().coerceAtLeast(1)
                        }
                    }
                }

                val dlFailures = mutableListOf<SpeedEndpointAttemptFailure>()
                var succeededMs: Long? = null
                try {
                    val activeDlUrls = downloadUrls.filter { url -> extractHost(url) !in blockedSpeedHosts }
                    for (candidateUrl in activeDlUrls) {
                        val effectiveCandidateUrl = if (candidateUrl.contains("speed.cloudflare.com/__down") && !candidateUrl.contains("measId=")) {
                            val sep = if (candidateUrl.contains("?")) "&" else "?"
                            "$candidateUrl${sep}measId=${System.currentTimeMillis()}"
                        } else {
                            candidateUrl
                        }
                        val host = extractHost(candidateUrl)
                        for (attemptIdx in 0 until 2) {
                            LogRepository.i("SpeedTest", "download route=$route port=${effectivePort ?: 0} endpoint=$effectiveCandidateUrl attempt=${attemptIdx + 1}/2")
                            totalDownloaded = 0L
                            var lastHttpCode: Int? = null
                            var lastHeadersSummary = ""
                            val attemptRes = runCatchingCancellable {
                                val reqBuilder = Request.Builder()
                                    .url(effectiveCandidateUrl)
                                    .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                                    .header("Accept", "*/*")
                                    .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                                if (downloadTargetBytes > 0L) {
                                    reqBuilder.header("Range", "bytes=0-${downloadTargetBytes - 1}")
                                }
                                measureTimeMillis {
                                    executeTracked(activeSpeedCalls, client, reqBuilder.build()) { resp ->
                                        lastHttpCode = resp.code
                                        lastHeadersSummary = extractDiagnosticHeaders(resp)
                                        if (!resp.isSuccessful) {
                                            resp.body?.close()
                                            error("HTTP ${resp.code}")
                                        }
                                        val body = resp.body ?: error("Empty download response")
                                        val targetCap = if (downloadTargetBytes > 0L) downloadTargetBytes else Long.MAX_VALUE
                                        val expectedLen = (body.contentLength().takeIf { it > 0L } ?: targetCap)
                                            .coerceAtMost(targetCap)
                                            .coerceAtLeast(1L)
                                        val buf = ByteArray(16 * 1024)
                                        var lastPct = 0.12f
                                        body.byteStream().use { inp ->
                                            while (totalDownloaded < targetCap) {
                                                val toRead = minOf(buf.size.toLong(), targetCap - totalDownloaded).toInt()
                                                val read = inp.read(buf, 0, toRead)
                                                if (read <= 0) break
                                                totalDownloaded += read
                                                val ratio = (totalDownloaded.toFloat() / expectedLen.toFloat()).coerceIn(0f, 1f)
                                                val pct = 0.12f + ratio * 0.43f
                                                if (pct - lastPct >= 0.02f) {
                                                    lastPct = pct
                                                    onProgress(pct)
                                                }
                                            }
                                        }
                                        if (totalDownloaded <= 0L) error("Downloaded 0 bytes")
                                    }
                                }.coerceAtLeast(1L)
                            }
                            if (attemptRes.isSuccess) {
                                downloadHostUsed = host
                                succeededMs = attemptRes.getOrThrow()
                                LogRepository.i("SpeedTest", "chosen download endpoint=$effectiveCandidateUrl route=$route port=${effectivePort ?: 0} ${succeededMs}ms")
                                break
                            }
                            val err = attemptRes.exceptionOrNull()
                            if (err is CancellationException) throw err
                            val errMsgLower = err?.message.orEmpty().lowercase(Locale.US)
                            val isEndpointBlocked = lastHttpCode == 403 || lastHttpCode == 404 ||
                                lastHttpCode == 429 || err is EOFException ||
                                errMsgLower.contains("unexpected end of stream")
                            LogRepository.w(
                                "SpeedTest",
                                "download failed route=$route port=${effectivePort ?: 0} endpoint=$effectiveCandidateUrl blocked=$isEndpointBlocked exception=${err?.message}"
                            )
                            dlFailures += SpeedEndpointAttemptFailure(
                                host = host,
                                httpCode = lastHttpCode,
                                headersSummary = lastHeadersSummary,
                                errorDetail = if (isEndpointBlocked) "endpoint blocked (${err?.message ?: "HTTP $lastHttpCode"})" else (err?.message ?: "error")
                            )
                            if (isEndpointBlocked) {
                                if (lastHttpCode == 403 || lastHttpCode == 429) {
                                    blockedSpeedHosts.add(host)
                                }
                                break
                            }
                        }
                        if (succeededMs != null) break
                    }
                    if (succeededMs == null) {
                        val errMsg = formatSpeedFailureMessage(
                            direction = "Download",
                            viaTunnel = viaTunnel,
                            isFa = isFa,
                            failures = dlFailures
                        )
                        LogRepository.w(
                            "SpeedTest",
                            "result route=$route port=${effectivePort ?: 0} viaTunnel=$viaTunnel result=partial_latency_only idleMs=${idleMedianMs ?: -1} reason=download_failed"
                        )
                        if (idleMedianMs != null) {
                            dlFallbackErrorMsg = errMsg
                            onProgress(1f)
                            return@coroutineScope -1L
                        }
                        throw IOException(errMsg)
                    }
                } finally {
                    dlRunning.set(false)
                }
                sampler.join()
                succeededMs!!
            }
            if (dlElapsedMs == -1L && idleMedianMs != null) {
                return@runCatchingCancellable SpeedTestResult(
                    downloadMbps = 0.0,
                    bytesDownloaded = 0L,
                    durationMs = 0L,
                    baselineLatencyMs = idleMedianMs,
                    viaTunnel = viaTunnel,
                    errorMessage = dlFallbackErrorMsg,
                    route = route,
                    timestampMs = System.currentTimeMillis()
                )
            }
            onProgress(0.55f)

            // 4. Upload test (POST) + concurrent latency under upload load (~300ms spacing)
            val ulSamples = Collections.synchronizedList(mutableListOf<Int>())
            val ulRunning = AtomicBoolean(true)
            var bytesUploaded = 0L
            var uploadElapsedMs = 0L
            var uploadErrorMsg: String? = null
            var uploadHostUsed: String? = null

            val uploadAttempt = runCatchingCancellable {
                coroutineScope {
                    val sampler = launch {
                        var first = true
                        while (isActive && ulRunning.get() && ulSamples.size < 4) {
                            delay(if (first) 15L else 300L)
                            first = false
                            if (!ulRunning.get() && ulSamples.isNotEmpty()) break
                            runCatching {
                                var ok = false
                                val ms = measureTimeMillis {
                                    val req = Request.Builder()
                                        .url(activeProbeUrl)
                                        .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                                        .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                                        .build()
                                    executeTracked(activeSpeedCalls, client, req) { resp ->
                                        ok = resp.code in 200..299
                                        resp.body?.close()
                                    }
                                }
                                if (ok) ulSamples += ms.toInt().coerceAtLeast(1)
                            }
                        }
                    }

                    val chunk = ByteArray(16 * 1024) { 0x4E.toByte() }
                    val ulFailures = mutableListOf<SpeedEndpointAttemptFailure>()
                    var ulSucceededMs: Long? = null

                    try {
                        val activeUlUrls = uploadUrls.filter { url -> extractHost(url) !in blockedSpeedHosts }
                        for (candidateUrl in activeUlUrls) {
                            val host = extractHost(candidateUrl)
                            for (attemptIdx in 0 until 2) {
                                LogRepository.i("SpeedTest", "upload route=$route port=${effectivePort ?: 0} endpoint=$candidateUrl attempt=${attemptIdx + 1}/2")
                                var lastHttpCode: Int? = null
                                var lastHeadersSummary = ""
                                val attemptRes = runCatchingCancellable {
                                    val streamingBody = object : RequestBody() {
                                        override fun contentType() = "application/octet-stream".toMediaType()
                                        override fun contentLength(): Long = uploadTargetBytes
                                        override fun writeTo(sink: BufferedSink) {
                                            var remaining = uploadTargetBytes
                                            var sent = 0L
                                            var lastPct = 0.55f
                                            while (remaining > 0L) {
                                                val toWrite = minOf(chunk.size.toLong(), remaining).toInt()
                                                sink.write(chunk, 0, toWrite)
                                                remaining -= toWrite
                                                sent += toWrite
                                                val ratio = (sent.toFloat() / uploadTargetBytes.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                                                val pct = 0.55f + ratio * 0.43f
                                                if (pct - lastPct >= 0.02f) {
                                                    lastPct = pct
                                                    onProgress(pct)
                                                }
                                            }
                                            sink.flush()
                                        }
                                    }

                                    val ulReq = Request.Builder()
                                        .url(candidateUrl)
                                        .post(streamingBody)
                                        .header("User-Agent", SPEED_MOBILE_USER_AGENT)
                                        .header(NOVA_CLIENT_HEADER, NOVA_CLIENT_VALUE)
                                        .build()

                                    measureTimeMillis {
                                        executeTracked(activeSpeedCalls, client, ulReq) { resp ->
                                            lastHttpCode = resp.code
                                            lastHeadersSummary = extractDiagnosticHeaders(resp)
                                            if (!resp.isSuccessful) {
                                                resp.body?.close()
                                                error("HTTP ${resp.code}")
                                            }
                                            resp.body?.close()
                                        }
                                    }.coerceAtLeast(1L)
                                }
                                if (attemptRes.isSuccess) {
                                    uploadHostUsed = host
                                    bytesUploaded = uploadTargetBytes
                                    ulSucceededMs = attemptRes.getOrThrow()
                                    LogRepository.i("SpeedTest", "upload ok route=$route port=${effectivePort ?: 0} endpoint=$candidateUrl ${ulSucceededMs}ms")
                                    break
                                }
                                val err = attemptRes.exceptionOrNull()
                                if (err is CancellationException) throw err
                                LogRepository.w("SpeedTest", "upload failed route=$route port=${effectivePort ?: 0} endpoint=$candidateUrl exception=${err?.message}")
                                ulFailures += SpeedEndpointAttemptFailure(
                                    host = host,
                                    httpCode = lastHttpCode,
                                    headersSummary = lastHeadersSummary,
                                    errorDetail = err?.message ?: "error"
                                )
                                if (lastHttpCode == 403 || lastHttpCode == 429) {
                                    blockedSpeedHosts.add(host)
                                    break
                                }
                            }
                            if (ulSucceededMs != null) break
                        }
                        if (ulSucceededMs == null) {
                            throw IOException(
                                formatSpeedFailureMessage(
                                    direction = "Upload",
                                    viaTunnel = viaTunnel,
                                    isFa = isFa,
                                    failures = ulFailures
                                )
                            )
                        }
                    } finally {
                        ulRunning.set(false)
                    }
                    sampler.join()
                    ulSucceededMs!!
                }
            }

            if (uploadAttempt.isSuccess) {
                uploadElapsedMs = uploadAttempt.getOrThrow()
            } else {
                val ex = uploadAttempt.exceptionOrNull()
                if (ex is CancellationException) throw ex
                uploadErrorMsg = ex?.message ?: "Upload test failed (${testedPathLabel(viaTunnel, isFa)})"
            }

            onProgress(1f)

            val dlList = dlSamples.toList()
            val ulList = ulSamples.toList()
            val dlMbps = calculateMbps(totalDownloaded, dlElapsedMs)
            val ulMbps = if (uploadErrorMsg == null && bytesUploaded > 0L && uploadElapsedMs > 0L) {
                calculateMbps(bytesUploaded, uploadElapsedMs)
            } else {
                0.0
            }

            val dlMedian = medianInt(dlList)
            val dlP90 = percentile90Int(dlList)
            val dlDelta = computeBufferbloatDeltaMs(idleMedianMs, dlMedian)
            val dlGrade = classifyBufferbloatGrade(dlDelta)

            val ulMedian = medianInt(ulList)
            val ulP90 = percentile90Int(ulList)
            val ulDelta = computeBufferbloatDeltaMs(idleMedianMs, ulMedian)
            val ulGrade = classifyBufferbloatGrade(ulDelta)

            LogRepository.i(
                "SpeedTest",
                String.format(
                    Locale.US,
                    "result route=%s port=%d viaTunnel=%s dl=%.2fMbps ul=%.2fMbps idleMs=%s dlErr=%s",
                    route,
                    effectivePort ?: 0,
                    viaTunnel,
                    dlMbps,
                    ulMbps,
                    idleMedianMs?.toString() ?: "none",
                    uploadErrorMsg ?: "none"
                )
            )

            SpeedTestResult(
                downloadMbps = dlMbps,
                bytesDownloaded = totalDownloaded,
                durationMs = dlElapsedMs,
                downloadHost = downloadHostUsed.orEmpty(),
                baselineLatencyMs = idleMedianMs,
                loadedLatencyMs = dlMedian,
                bufferbloatDeltaMs = dlDelta,
                loadedLatencyP90Ms = dlP90,
                bufferbloatGrade = dlGrade,
                uploadMbps = ulMbps,
                bytesUploaded = bytesUploaded,
                uploadDurationMs = uploadElapsedMs,
                uploadHost = uploadHostUsed.orEmpty(),
                uploadLoadedLatencyMs = ulMedian,
                uploadLoadedLatencyP90Ms = ulP90,
                uploadBufferbloatDeltaMs = ulDelta,
                uploadBufferbloatGrade = ulGrade,
                viaTunnel = viaTunnel,
                errorMessage = uploadErrorMsg,
                route = route,
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    private fun extractHost(url: String): String = runCatching {
        java.net.URI(url).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: url

    private fun extractDiagnosticHeaders(resp: okhttp3.Response): String {
        val interesting = listOf("server", "cf-mitigated", "cf-ray")
        return interesting.mapNotNull { name ->
            val v = resp.header(name)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            "$name=$v"
        }.joinToString(", ")
    }

    private fun testedPathLabel(viaTunnel: Boolean, isFa: Boolean): String = when {
        isFa && viaTunnel -> "تست از طریق تونل"
        isFa && !viaTunnel -> "تست مستقیم (بدون تونل)"
        viaTunnel -> "Tested via tunnel"
        else -> "Tested direct"
    }

    private fun formatSpeedFailureMessage(
        direction: String,
        viaTunnel: Boolean,
        isFa: Boolean,
        failures: List<SpeedEndpointAttemptFailure>
    ): String {
        val pathLabel = testedPathLabel(viaTunnel, isFa)
        if (failures.isEmpty()) {
            val allBlockedHint = if (isFa) {
                "سرور تست این آی‌پی خروجی را رد کرد؛ در حال تلاش با سرور دیگر"
            } else {
                "The test server refused this exit IP; trying another server"
            }
            return if (isFa) {
                "همهٔ سرورهای ${if (direction == "Download") "دانلود" else "آپلود"} ناموفق بودند ($pathLabel) — $allBlockedHint"
            } else {
                "$direction endpoints all skipped for this session ($pathLabel) — $allBlockedHint"
            }
        }
        val hadRefusal = failures.any { it.httpCode == 403 || it.httpCode == 429 }
        val hint = if (hadRefusal) {
            if (isFa) {
                "سرور تست این آی‌پی خروجی را رد کرد؛ در حال تلاش با سرور دیگر"
            } else {
                "The test server refused this exit IP; trying another server"
            }
        } else {
            null
        }
        val details = failures.distinctBy { "${it.host}:${it.httpCode}:${it.headersSummary}:${it.errorDetail}" }
            .joinToString("; ") { f ->
                buildString {
                    append(f.host)
                    append(" -> ")
                    if (f.httpCode != null) {
                        append("HTTP ${f.httpCode}")
                    } else {
                        append(f.errorDetail)
                    }
                    if (f.headersSummary.isNotBlank()) {
                        append(" [${f.headersSummary}]")
                    }
                }
            }
        return buildString {
            if (isFa) {
                val dirFa = if (direction == "Download") "تست دانلود" else "تست آپلود"
                append("$dirFa ناموفق بود ($pathLabel)")
            } else {
                append("$direction endpoints failed ($pathLabel)")
            }
            if (hint != null) {
                append(" — ")
                append(hint)
            }
            append(": ")
            append(details)
        }
    }

    private fun probeMtu(socksPort: Int?, auth: SessionProxyAuth?, currentMtu: Int): Pair<Int, String> {
        val candidates = listOf(1400, 1340, 1280)
        val client = createClient(socksPort, auth)
        for (candidate in candidates) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url("https://cp.cloudflare.com/generate_204")
                    .header("X-Nova-Probe", "A".repeat((candidate - 200).coerceAtLeast(128)))
                    .build()
                executeTracked(activeDiagnosticCalls, client, req) { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) {
                return candidate to when {
                    socksPort == null -> "Path MTU probed: $candidate (VPN off — TUN MTU not applicable)"
                    currentMtu > candidate -> "Recommended MTU: $candidate (current $currentMtu may fragment)"
                    else -> "Current MTU $currentMtu is optimal (max probed $candidate)"
                }
            }
        }
        return 1280 to "Fallback safe MTU: 1280"
    }

    suspend fun checkForUpdates(
        currentVersion: String,
        isTv: Boolean,
        languageCode: String = Locale.getDefault().language
    ): UpdateInfo =
        GitHubUpdater.checkLatestRelease(currentVersion, isTv = isTv, languageCode = languageCode)

    companion object {
        const val MAX_CONCURRENT_CHECKS = 4
        const val MAX_ALLOWED_CLOCK_SKEW_MS = 120_000L
        const val TUNNEL_TRAFFIC_TIMEOUT_MS = 6_000L
        const val TUNNEL_TRAFFIC_MAX_ATTEMPTS = 2
        const val DEFAULT_SPEED_PROBE_URL = "https://cp.cloudflare.com/generate_204"
        const val DEFAULT_SPEED_DOWNLOAD_URL = "https://speed.cloudflare.com/__down?bytes=10000000"
        const val DEFAULT_SPEED_UPLOAD_URL = "https://speed.cloudflare.com/__up"
        const val NOVA_CLIENT_HEADER = "X-Nova-Client"
        const val NOVA_CLIENT_VALUE = "NovaVPN/1.0"
        const val SPEED_MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val DEFAULT_HTTPS_PROBE_URLS = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204"
        )

        val SPEED_PROBE_ENDPOINTS = listOf(
            DEFAULT_SPEED_PROBE_URL,
            "https://www.gstatic.com/generate_204",
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://cloudflare.com/cdn-cgi/trace"
        )

        val SPEED_DOWNLOAD_ENDPOINTS = listOf(
            DEFAULT_SPEED_DOWNLOAD_URL,
            "https://cachefly.cachefly.net/10mb.test",
            "https://speed.hetzner.de/10MB.bin"
        )

        val SPEED_UPLOAD_ENDPOINTS = listOf(
            DEFAULT_SPEED_UPLOAD_URL,
            "https://postman-echo.com/post",
            "https://httpbin.org/post"
        )

        const val SNI_CANDIDATE_TIMEOUT_MS = 4_000L
        const val SNI_TOTAL_BUDGET_MS = 25_000L
        const val SNI_PROBE_CONCURRENCY = 3

        internal fun normalizeProfileSniForCheck(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            return when {
                trimmed.isEmpty() || trimmed.equals(VpnProfile.AUTO_MASQUE_SNI, ignoreCase = true) ->
                    VpnProfile.DEFAULT_MASQUE_SNI
                trimmed.equals("base", ignoreCase = true) ->
                    VpnProfile.LEGACY_DEFAULT_SNI
                else -> trimmed
            }
        }

        internal data class SniCandidateProbeOutcome(
            val sni: String,
            val reachable: Boolean,
            val durationMs: Long
        )

        internal data class SniEvaluationResult(
            val currentSni: String,
            val currentReachable: Boolean,
            val workingFallbackSni: String?,
            val testedOutcomes: List<SniCandidateProbeOutcome>
        )

        internal suspend fun evaluateSniCandidates(
            currentSni: String?,
            candidates: List<String> = VpnProfile.DIAGNOSTIC_SNI_CANDIDATES,
            perCandidateTimeoutMs: Long = SNI_CANDIDATE_TIMEOUT_MS,
            totalBudgetMs: Long = SNI_TOTAL_BUDGET_MS,
            maxConcurrency: Int = SNI_PROBE_CONCURRENCY,
            probeCandidate: suspend (String) -> Boolean
        ): SniEvaluationResult {
            val normalizedCurrent = normalizeProfileSniForCheck(currentSni)
            val ordered = buildList {
                add(normalizedCurrent)
                candidates.forEach { candidate ->
                    val trimmed = candidate.trim()
                    if (trimmed.isNotEmpty() && none { it.equals(trimmed, ignoreCase = true) }) {
                        add(trimmed)
                    }
                }
            }
            val outcomes = ConcurrentHashMap<String, SniCandidateProbeOutcome>()
            val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
            withTimeoutOrNull(totalBudgetMs) {
                coroutineScope {
                    ordered.map { sni ->
                        async {
                            semaphore.withPermit {
                                val t0 = System.currentTimeMillis()
                                val ok = withTimeoutOrNull(perCandidateTimeoutMs) {
                                    probeCandidate(sni)
                                } ?: false
                                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                outcomes[sni] = SniCandidateProbeOutcome(sni, ok, ms)
                            }
                        }
                    }.awaitAll()
                }
            }
            val orderedOutcomes = ordered.map { sni ->
                outcomes[sni] ?: SniCandidateProbeOutcome(sni, reachable = false, durationMs = perCandidateTimeoutMs)
            }
            val currentReachable = orderedOutcomes.firstOrNull {
                it.sni.equals(normalizedCurrent, ignoreCase = true)
            }?.reachable == true
            val workingFallback = if (currentReachable) {
                null
            } else {
                orderedOutcomes.firstOrNull {
                    !it.sni.equals(normalizedCurrent, ignoreCase = true) && it.reachable
                }?.sni
            }
            return SniEvaluationResult(
                currentSni = normalizedCurrent,
                currentReachable = currentReachable,
                workingFallbackSni = workingFallback,
                testedOutcomes = orderedOutcomes
            )
        }

        internal fun buildSniDiagnosticRow(
            evaluation: SniEvaluationResult,
            totalDurationMs: Long,
            isFa: Boolean
        ): DiagnosticCheckRow {
            val detailLines = evaluation.testedOutcomes.joinToString("\n") { item ->
                val stateLabel = if (item.reachable) "OK" else "BLOCKED"
                "• ${item.sni}: $stateLabel (${item.durationMs}ms)"
            }
            return when {
                evaluation.currentReachable -> DiagnosticCheckRow(
                    id = DiagnosticCheckId.MASQUE_SNI,
                    title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                    status = DiagnosticCheckStatus.OK,
                    summary = if (isFa) {
                        "SNI فعلی (${evaluation.currentSni}) روی این شبکه باز است"
                    } else {
                        "Current SNI (${evaluation.currentSni}) is reachable"
                    },
                    durationMs = totalDurationMs,
                    details = detailLines,
                    group = DiagnosticGroup.CONNECTION,
                    fixAction = DiagnosticFixAction.NONE
                )
                evaluation.workingFallbackSni != null -> DiagnosticCheckRow(
                    id = DiagnosticCheckId.MASQUE_SNI,
                    title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                    status = DiagnosticCheckStatus.FAIL,
                    summary = if (isFa) "SNI روی این شبکه مسدود است" else "SNI is blocked on this network",
                    explanation = if (isFa) {
                        "بررسی TLS نشان داد «${evaluation.currentSni}» مسدود است، اما «${evaluation.workingFallbackSni}» روی این شبکه بدون خطا برقرار شد."
                    } else {
                        "TLS SNI probe with '${evaluation.currentSni}' failed, while '${evaluation.workingFallbackSni}' works on this network."
                    },
                    suggestedFix = if (isFa) {
                        "SNI پروفایل به ${evaluation.workingFallbackSni} تغییر داده شود."
                    } else {
                        "Replace blocked SNI with ${evaluation.workingFallbackSni}."
                    },
                    durationMs = totalDurationMs,
                    details = detailLines,
                    group = DiagnosticGroup.CONNECTION,
                    fixAction = DiagnosticFixAction.REPLACE_BLOCKED_SNI,
                    fixValue = evaluation.workingFallbackSni
                )
                else -> DiagnosticCheckRow(
                    id = DiagnosticCheckId.MASQUE_SNI,
                    title = checkTitle(DiagnosticCheckId.MASQUE_SNI, isFa),
                    status = DiagnosticCheckStatus.FAIL,
                    summary = if (isFa) "نیاز به اقدام دستی" else "Manual action needed",
                    explanation = if (isFa) {
                        "هیچ‌یک از SNIهای کاندیدا روی این شبکه پاسخ ندادند. مقدار پیش‌فرض (${VpnProfile.DEFAULT_MASQUE_SNI}) حفظ می‌شود."
                    } else {
                        "None of the SNI candidates responded on this network. Keeping default SNI (${VpnProfile.DEFAULT_MASQUE_SNI})."
                    },
                    suggestedFix = if (isFa) {
                        "SNI سفارشی دیگری در پروفایل وارد کنید یا از مسیرهای Psiphon / Tor استفاده کنید."
                    } else {
                        "Enter a different custom SNI or switch to Psiphon / Tor routes."
                    },
                    durationMs = totalDurationMs,
                    details = detailLines,
                    group = DiagnosticGroup.CONNECTION,
                    fixAction = DiagnosticFixAction.MANUAL,
                    fixValue = null
                )
            }
        }

        internal fun groupForCheck(id: DiagnosticCheckId): DiagnosticGroup = when (id) {
            DiagnosticCheckId.ENVIRONMENT,
            DiagnosticCheckId.CORE_HEALTH,
            DiagnosticCheckId.MASQUE_SNI,
            DiagnosticCheckId.EXIT_IP,
            DiagnosticCheckId.MTU_PROBE -> DiagnosticGroup.CONNECTION
            DiagnosticCheckId.ROUTING_GEO -> DiagnosticGroup.ROUTING_GEO
            DiagnosticCheckId.DNS_LEAK,
            DiagnosticCheckId.IPV6_LEAK -> DiagnosticGroup.LEAKS_DNS
            DiagnosticCheckId.DEVICE_VPN_PERMISSION,
            DiagnosticCheckId.DEVICE_NOTIFICATIONS,
            DiagnosticCheckId.DEVICE_BATTERY,
            DiagnosticCheckId.DEVICE_ALWAYS_ON,
            DiagnosticCheckId.CAPTIVE_PORTAL,
            DiagnosticCheckId.TIME_SYNC -> DiagnosticGroup.DEVICE
            DiagnosticCheckId.LATENCY,
            DiagnosticCheckId.SPEED_TEST -> DiagnosticGroup.SPEED
        }

        internal fun shouldExpandDiagnosticGroup(
            checks: List<DiagnosticCheckRow>,
            speedTestError: String? = null,
            speedTestRunning: Boolean = false
        ): Boolean {
            if (speedTestRunning || !speedTestError.isNullOrBlank()) return true
            return checks.any {
                it.status == DiagnosticCheckStatus.FAIL || it.status == DiagnosticCheckStatus.WARNING
            }
        }

        internal fun groupDiagnosticChecks(checks: List<DiagnosticCheckRow>): Map<DiagnosticGroup, List<DiagnosticCheckRow>> {
            return checks.groupBy { it.group }
        }

        internal fun evaluateIpv6LeakResult(
            vpnConnected: Boolean,
            ipv6Enabled: Boolean,
            selfExcludedFromVpn: Boolean,
            directIpv6Reachable: Boolean,
            directIpv6Ip: String?,
            tunnelExitIp: String?,
            isFa: Boolean
        ): Ipv6Evaluation {
            if (!vpnConnected) {
                return Ipv6Evaluation(
                    status = DiagnosticCheckStatus.OK,
                    safe = true,
                    summary = if (isFa) "متصل نیست؛ هنگام اتصال، TUN مسیر ::/0 را ضبط و کنترل می‌کند" else "Not connected; TUN captures ::/0 on connect",
                    explanation = ""
                )
            }

            if (selfExcludedFromVpn) {
                return Ipv6Evaluation(
                    status = DiagnosticCheckStatus.WARNING,
                    safe = null,
                    summary = if (isFa) {
                        "از داخل برنامه قابل آزمایش نیست (پردازش برنامه از VPN مستثنی است)"
                    } else {
                        "Not testable from app process (app is excluded from VPN)"
                    },
                    explanation = if (isFa) {
                        if (ipv6Enabled) {
                            "برای تست دقیق IPv6 از مرورگر دستگاه استفاده کنید."
                        } else {
                            "رابط TUN مسیر ::/0 را دریافت کرده و موتور TUN ترافیک IPv6 سایر برنامه‌ها را مسدود می‌کند؛ برای اطمینان از مرورگر تست کنید."
                        }
                    } else {
                        if (ipv6Enabled) {
                            "Verify IPv6 routing from a separate app such as your browser."
                        } else {
                            "TUN still captures ::/0 and drops IPv6 inside the engine for other apps; test from a browser to verify."
                        }
                    },
                    suggestedFix = if (isFa) {
                        "برای بررسی نشت واقعی، یک سایت تست IPv6 را در مرورگر باز کنید."
                    } else {
                        "Open an IPv6 check page in a browser outside Nova to confirm."
                    },
                    fixAction = DiagnosticFixAction.MANUAL
                )
            }

            if (ipv6Enabled) {
                return Ipv6Evaluation(
                    status = DiagnosticCheckStatus.OK,
                    safe = true,
                    summary = if (isFa) "IPv6 فعال و از طریق تونل مسیریابی شده است" else "IPv6 enabled and routed through tunnel",
                    explanation = ""
                )
            }

            val leaked = directIpv6Reachable && (tunnelExitIp == null || directIpv6Ip != tunnelExitIp)
            return if (leaked) {
                Ipv6Evaluation(
                    status = DiagnosticCheckStatus.FAIL,
                    safe = false,
                    summary = if (isFa) "نشت مستقیم IPv6 تشخیص داده شد ($directIpv6Ip)" else "Direct IPv6 reachable despite IPv6 disabled ($directIpv6Ip)",
                    explanation = if (isFa) "ترافیک مستقیم IPv6 خارج از تونل پاسخ داد." else "Direct IPv6 traffic bypassed the tunnel.",
                    suggestedFix = if (isFa) "مسدودسازی IPv6 در TUN را اجباری کرده و دوباره متصل شوید." else "Enforce TUN IPv6 capture + drop and reconnect.",
                    fixAction = DiagnosticFixAction.ENFORCE_IPV6_DROP
                )
            } else {
                Ipv6Evaluation(
                    status = DiagnosticCheckStatus.OK,
                    safe = true,
                    summary = if (isFa) "نشتی در IPv6 یافت نشد (IPv6 مسدود است)" else "No IPv6 leak detected (IPv6 blocked)",
                    explanation = ""
                )
            }
        }

        internal fun checkTitle(id: DiagnosticCheckId, isFa: Boolean): String = when (id) {
            DiagnosticCheckId.ENVIRONMENT -> if (isFa) "محیط و مجوزها" else "Environment & Permissions"
            DiagnosticCheckId.CORE_HEALTH -> if (isFa) "اتصال و هسته" else "Connection & Core"
            DiagnosticCheckId.MASQUE_SNI -> if (isFa) "بررسی مسدودیت SNI" else "MASQUE SNI Reachability"
            DiagnosticCheckId.ROUTING_GEO -> if (isFa) "مسیریابی و فایل Geo" else "Routing & Geo Rules"
            DiagnosticCheckId.EXIT_IP -> if (isFa) "آی‌پی و کشور خروجی" else "Exit IP & Location"
            DiagnosticCheckId.DNS_LEAK -> if (isFa) "بررسی نشت و سرعت DNS" else "DNS Leak & Timing"
            DiagnosticCheckId.CAPTIVE_PORTAL -> if (isFa) "تشخیص Captive Portal" else "Captive Portal Check"
            DiagnosticCheckId.TIME_SYNC -> if (isFa) "همگام‌سازی ساعت دستگاه" else "Device Clock Sync"
            DiagnosticCheckId.IPV6_LEAK -> if (isFa) "بررسی نشت IPv6" else "IPv6 Leak Check"
            DiagnosticCheckId.DEVICE_VPN_PERMISSION -> if (isFa) "مجوز VPN" else "VPN Permission"
            DiagnosticCheckId.DEVICE_NOTIFICATIONS -> if (isFa) "مجوز اعلان" else "Notifications"
            DiagnosticCheckId.DEVICE_BATTERY -> if (isFa) "بهینه‌سازی باتری" else "Battery Optimization"
            DiagnosticCheckId.DEVICE_ALWAYS_ON -> if (isFa) "VPN همیشگی (Always-on)" else "Always-on VPN"
            DiagnosticCheckId.LATENCY -> if (isFa) "تاخیر ۳ سرور مرجع" else "Endpoint Latency"
            DiagnosticCheckId.MTU_PROBE -> if (isFa) "بررسی MTU مسیر" else "Path MTU Probe"
            DiagnosticCheckId.SPEED_TEST -> if (isFa) "تست سرعت و بافربلوت" else "Speed & Bufferbloat"
        }

        internal fun parseClockSkewMs(httpDateHeader: String?, deviceNowMs: Long): Long? {
            val raw = httpDateHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching {
                val serverInstant = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                serverInstant.toEpochMilli() - deviceNowMs
            }.getOrNull()
        }

        internal fun classifyCaptivePortalHttpCode(httpCode: Int?): DiagnosticCheckStatus = when (httpCode) {
            204 -> DiagnosticCheckStatus.OK
            200, in 300..399, 403, 511 -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.FAIL
        }

        internal fun calculateMbps(bytesTransferred: Long, durationMs: Long): Double {
            if (bytesTransferred <= 0L || durationMs <= 0L) return 0.0
            return (bytesTransferred.toDouble() * 8.0) / (durationMs.toDouble() * 1_000.0)
        }

        internal fun medianInt(values: List<Int>): Int? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                ((sorted[mid - 1] + sorted[mid]) / 2.0).toInt()
            }
        }

        internal fun percentile90Int(values: List<Int>): Int? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val idx = (ceil(sorted.size * 0.9).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }

        internal fun computeBufferbloatDeltaMs(baselineLatencyMs: Int?, loadedLatencyMs: Int?): Int? {
            if (baselineLatencyMs == null || loadedLatencyMs == null) return null
            return (loadedLatencyMs - baselineLatencyMs).coerceAtLeast(0)
        }

        internal fun classifyBufferbloatGrade(deltaMs: Int?): BufferbloatGrade? = when {
            deltaMs == null -> null
            deltaMs < 30 -> BufferbloatGrade.GOOD
            deltaMs <= 100 -> BufferbloatGrade.MODERATE
            else -> BufferbloatGrade.BAD
        }

        private val PEM_KEY_REGEX = Regex(
            """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val SECRET_KV_REGEX = Regex(
            """(?i)\b(PrivateKey|PublicKey|Password|Pass|Secret|Api[_-]?Key|Auth[_-]?Token|Token|Authorization|Bearer|WireGuardKey|PresharedKey)\s*([:=])\s*([^\s,;]+)""",
        )
        private val CANDIDATE_IPV6_TOKEN_REGEX = Regex(
            """(?<![A-Za-z0-9_:])(\[?[0-9A-Fa-f:]{3,45}\]?)(?![A-Za-z0-9_:])"""
        )

        internal fun isStrictIpv6Literal(token: String): Boolean {
            if (!token.contains(':')) return false
            if (token == "::" || token == "::1") return true
            if (token.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' }) {
                return false
            }
            val doubleColonCount = token.windowed(2).count { it == "::" }
            if (doubleColonCount > 1) return false

            return if (doubleColonCount == 1) {
                val halves = token.split("::")
                if (halves.size != 2) return false
                val leftGroups = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
                val rightGroups = if (halves[1].isEmpty()) emptyList() else halves[1].split(':')
                val allGroups = leftGroups + rightGroups
                allGroups.isNotEmpty() &&
                    allGroups.size <= 7 &&
                    allGroups.all { it.length in 1..4 }
            } else {
                val groups = token.split(':')
                // Require 8 standard IPv6 hextets (at least >= 4 groups would still reject 3-group HH:MM:SS timestamps)
                groups.size == 8 && groups.all { it.length in 1..4 }
            }
        }

        internal fun maskSensitiveReportText(raw: String): String {
            var masked = InputValidators.redactSensitiveForLog(raw)
            masked = PEM_KEY_REGEX.replace(masked, "[REDACTED_PRIVATE_KEY]")
            masked = SECRET_KV_REGEX.replace(masked) { m ->
                "${m.groupValues.getOrNull(1).orEmpty()}${m.groupValues.getOrNull(2).orEmpty()}[REDACTED]"
            }
            masked = masked.replace(Regex("""(?i)(Authorization\s*:\s*\S+\s+)\S+"""), "$1[REDACTED]")
            masked = CANDIDATE_IPV6_TOKEN_REGEX.replace(masked) { m ->
                val full = m.groupValues.getOrNull(1) ?: return@replace m.value
                val bracketed = full.startsWith("[") && full.endsWith("]")
                val inner = if (bracketed) full.substring(1, full.length - 1) else full
                if (!isStrictIpv6Literal(inner) || inner == "::1" || inner == "::") {
                    full
                } else {
                    val parts = inner.split(':')
                    val replacement = if (parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                        "${parts[0]}:${parts[1]}:x:x::x"
                    } else {
                        "[MASKED_IPV6]"
                    }
                    if (bracketed) "[$replacement]" else replacement
                }
            }
            return masked
        }

        internal fun formatPlainTextReport(
            report: DiagnosticReport,
            logLines: List<String>,
            languageCode: String
        ): String {
            val isFa = languageCode.trim().lowercase(Locale.US).startsWith("fa")
            val timeStr = if (report.timestampMs > 0L) {
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .withZone(ZoneId.systemDefault())
                    .format(Instant.ofEpochMilli(report.timestampMs))
            } else {
                "N/A"
            }

            val rawText = buildString {
                appendLine("=== Nova VPN Diagnostic Report ===")
                appendLine("Generated: $timeStr")
                if (!report.exitIp.isNullOrBlank()) {
                    appendLine("Exit IP: ${report.exitIp} (${report.exitCountry ?: "?"}${report.exitCity?.let { ", $it" } ?: ""})")
                }
                if (!report.smartAutoWhy.isNullOrBlank()) {
                    appendLine("Smart Auto: ${report.smartAutoWhy}")
                }
                if (!report.lastClassifiedExitReason.isNullOrBlank()) {
                    appendLine("Last exit classification: ${report.lastClassifiedExitReason}")
                }
                if (report.activeMtu != null) {
                    val reasonSuffix = report.activeMtuReason.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                    appendLine("Active MTU: ${report.activeMtu}$reasonSuffix")
                } else if (report.recommendedMtu != null) {
                    appendLine("Recommended MTU: ${report.recommendedMtu}")
                }
                if (report.autoHealDecisions.isNotEmpty()) {
                    appendLine()
                    appendLine("--- Auto-Heal Decisions (last ${report.autoHealDecisions.size}) ---")
                    report.autoHealDecisions.forEach { d ->
                        appendLine("• [${d.outcome}] ${d.reason}: ${d.stepTaken}")
                    }
                }
                appendLine()
                appendLine("--- Checks ---")
                report.checks.forEach { row ->
                    val dur = row.durationMs?.let { " [${it}ms]" } ?: ""
                    appendLine("[${row.status.name}] ${row.title}$dur")
                    row.summary.lines().forEach { line ->
                        appendLine("  $line")
                    }
                    // Omit redundant Info lines for OK checks
                    if (row.status != DiagnosticCheckStatus.OK && row.explanation.isNotBlank()) {
                        appendLine("  Info: ${row.explanation}")
                    }
                    if (!row.suggestedFix.isNullOrBlank()) {
                        appendLine("  Fix: ${row.suggestedFix}")
                    }
                    if (!row.beforeSummary.isNullOrBlank()) {
                        appendLine("  Before: ${row.beforeSummary}")
                    }
                    if (!row.afterSummary.isNullOrBlank()) {
                        appendLine("  After: ${row.afterSummary}")
                    }
                    if (!row.fixEvidence.isNullOrBlank()) {
                        appendLine("  Evidence: ${row.fixEvidence}")
                    }
                    if (!row.fixError.isNullOrBlank()) {
                        appendLine("  FixError: ${row.fixError}")
                    }
                }
                report.speedTestResult?.let { sp ->
                    appendLine()
                    val spRoute = sp.route.takeIf { it.isNotBlank() }?.let { ", route=$it" } ?: ""
                    val spTime = if (sp.timestampMs > 0L) {
                        ", at=${DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(sp.timestampMs))}"
                    } else ""
                    appendLine("--- Speed & Bufferbloat (via=${if (sp.viaTunnel) "tunnel" else "direct"}$spRoute$spTime) ---")
                    val dlHostSuffix = sp.downloadHost.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
                    appendLine(String.format(Locale.US, "Download: %.2f Mbps (%d bytes in %d ms)%s", sp.downloadMbps, sp.bytesDownloaded, sp.durationMs, dlHostSuffix))
                    if (sp.bytesUploaded > 0L) {
                        val ulHostSuffix = sp.uploadHost.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: ""
                        appendLine(String.format(Locale.US, "Upload: %.2f Mbps (%d bytes in %d ms)%s", sp.uploadMbps, sp.bytesUploaded, sp.uploadDurationMs, ulHostSuffix))
                    }
                    if (!sp.errorMessage.isNullOrBlank()) {
                        appendLine("Note: ${sp.errorMessage}")
                    }
                    if (sp.bufferbloatDeltaMs != null) {
                        appendLine(
                            "Download latency under load: ${sp.loadedLatencyMs}ms (p90 ${sp.loadedLatencyP90Ms ?: sp.loadedLatencyMs}ms, idle ${sp.baselineLatencyMs}ms, delta +${sp.bufferbloatDeltaMs}ms, ${sp.bufferbloatGrade?.name ?: "N/A"})"
                        )
                    }
                    if (sp.uploadBufferbloatDeltaMs != null) {
                        appendLine(
                            "Upload latency under load: ${sp.uploadLoadedLatencyMs}ms (p90 ${sp.uploadLoadedLatencyP90Ms ?: sp.uploadLoadedLatencyMs}ms, idle ${sp.baselineLatencyMs}ms, delta +${sp.uploadBufferbloatDeltaMs}ms, ${sp.uploadBufferbloatGrade?.name ?: "N/A"})"
                        )
                    }
                    if (!sp.errorMessage.isNullOrBlank()) {
                        appendLine("Speed error: ${sp.errorMessage}")
                    }
                }
                appendLine()
                appendLine(if (isFa) "--- Logs (آخرین ${logLines.size} خط) ---" else "--- Logs (last ${logLines.size} lines) ---")
                if (logLines.isEmpty()) {
                    appendLine("(no log entries)")
                } else {
                    logLines.forEach { appendLine(it) }
                }
            }
            return maskSensitiveReportText(rawText)
        }

        fun evaluateDisconnectedDnsBlockPage(ips: List<String>, isFa: Boolean): Pair<String, String>? {
            val blocked = ips.filter { GeoRulePolicy.isIranIspBlockPageIp(it) }
            if (blocked.isEmpty()) return null
            val summary = if (isFa) {
                "DNS توسط ارائه‌دهنده اینترنت فیلتر شده است (در ایران طبیعی است)"
            } else {
                "DNS is filtered by your ISP (expected in Iran)"
            }
            val explanation = if (isFa) {
                "DNS سیستم آی‌پی صفحه فیلترینگ (${blocked.joinToString(", ")}) برگرداند. بررسی DoH پس از اتصال VPN انجام می‌شود."
            } else {
                "System DNS returned ISP block-page IP (${blocked.joinToString(", ")}). DoH probe is skipped until VPN is connected."
            }
            return summary to explanation
        }

        fun parseDohJsonIps(body: String): List<String> = runCatching {
            val obj = Json.parseToJsonElement(body).jsonObject
            val answers = obj["Answer"]?.jsonArray ?: return@runCatching emptyList()
            answers.mapNotNull { elem ->
                val item = elem.jsonObject
                val type = item["type"]?.jsonPrimitive?.content?.toIntOrNull()
                if (type == 1 || type == 28) {
                    item["data"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                } else null
            }.distinct()
        }.getOrDefault(emptyList())

        fun classifyFetchException(t: Throwable): DomainFetchErrorType {
            var cur: Throwable? = t
            while (cur != null) {
                val msg = (cur.message ?: "").lowercase(Locale.US)
                when {
                    cur is SocketTimeoutException || msg.contains("timeout") || msg.contains("timed out") ->
                        return DomainFetchErrorType.TIMEOUT
                    msg.contains("reset") || msg.contains("econnreset") || msg.contains("broken pipe") || cur is EOFException ->
                        return DomainFetchErrorType.RESET
                    cur is SSLException || msg.contains("tls") || msg.contains("ssl") || msg.contains("cert") ->
                        return DomainFetchErrorType.TLS_ERROR
                }
                cur = cur.cause
            }
            return DomainFetchErrorType.NETWORK_ERROR
        }

        fun evaluateDomainTestResult(
            queryDomain: String,
            ruleMatch: DomainRuleMatch,
            systemIps: List<String>,
            tunnelIps: List<String>,
            tunnelFetch: DomainFetchOutcome?,
            directFetch: DomainFetchOutcome?,
            vpnConnected: Boolean,
            isFa: Boolean
        ): DomainTestResult {
            val sysBlocked = systemIps.any { GeoRulePolicy.isIranIspBlockPageIp(it) }
            val tunBlocked = tunnelIps.any { GeoRulePolicy.isIranIspBlockPageIp(it) }

            val directFailedHard = directFetch != null && !directFetch.reachable &&
                directFetch.errorType in setOf(
                    DomainFetchErrorType.RESET,
                    DomainFetchErrorType.TIMEOUT,
                    DomainFetchErrorType.TLS_ERROR,
                    DomainFetchErrorType.DNS_BLOCK_PAGE,
                    DomainFetchErrorType.NETWORK_ERROR
                )

            val isDirectResetWarning = ruleMatch.action == DomainRuleAction.DIRECT &&
                (sysBlocked || directFailedHard)

            val verdictMessage = when {
                queryDomain.isBlank() -> if (isFa) "دامنه نامعتبر است" else "Enter a valid domain or URL"
                isDirectResetWarning -> if (isFa) {
                    "اتصال مستقیم توسط شبکه ریست/مختل می‌شود — این دامنه را از قوانین مستقیم حذف کنید"
                } else {
                    "Direct connection is being reset by your network — remove this domain from direct rules"
                }
                ruleMatch.action == DomainRuleAction.BLOCK -> if (isFa) {
                    "مسدودشده توسط قانون (${ruleMatch.matchedRule ?: "block"})"
                } else {
                    "Blocked by routing rule (${ruleMatch.matchedRule ?: "block"})"
                }
                ruleMatch.action == DomainRuleAction.PROXY -> when {
                    !vpnConnected -> if (isFa) {
                        "تطبیق با PROXY (تونل)؛ برای تست از طریق تونل ابتدا VPN را متصل کنید"
                    } else {
                        "Matched PROXY (tunnel); connect VPN to verify through tunnel"
                    }
                    tunnelFetch?.reachable == true -> if (isFa) {
                        "از طریق تونل قابل دسترس است (${tunnelFetch.latencyMs ?: 0}ms)"
                    } else {
                        "Routed via tunnel and reachable (${tunnelFetch.latencyMs ?: 0}ms)"
                    }
                    else -> if (isFa) {
                        "از طریق تونل ناموفق بود (${tunnelFetch?.errorDetail ?: tunnelFetch?.errorType?.name ?: "error"})"
                    } else {
                        "Tunnel fetch failed (${tunnelFetch?.errorDetail ?: tunnelFetch?.errorType?.name ?: "error"})"
                    }
                }
                directFetch?.reachable == true -> if (isFa) {
                    "تطبیق با DIRECT و اتصال مستقیم برقرار است (${directFetch.latencyMs ?: 0}ms)"
                } else {
                    "Matched DIRECT and reachable directly (${directFetch.latencyMs ?: 0}ms)"
                }
                else -> if (isFa) {
                    "نتیجه اتصال مستقیم: ${directFetch?.errorDetail ?: "نامشخص"}"
                } else {
                    "Direct check result: ${directFetch?.errorDetail ?: "unknown"}"
                }
            }

            return DomainTestResult(
                queryDomain = queryDomain,
                ruleMatch = ruleMatch,
                systemResolvedIps = systemIps,
                systemDnsIspBlocked = sysBlocked,
                tunnelResolvedIps = tunnelIps,
                tunnelDnsIspBlocked = tunBlocked,
                tunnelFetch = tunnelFetch,
                directFetch = directFetch,
                verdictWarning = isDirectResetWarning || (ruleMatch.action == DomainRuleAction.PROXY && vpnConnected && tunnelFetch?.reachable == false),
                verdictMessage = verdictMessage,
                canExcludeFromDirect = ruleMatch.action == DomainRuleAction.DIRECT
            )
        }

        internal fun formatTunErrorSummaryLine(tunError: String, isFa: Boolean): String {
            if (tunError.contains("rebuild with -tags", ignoreCase = true)) {
                val missingTag = Regex("""rebuild with -tags\s+([^\s,;]+)""", RegexOption.IGNORE_CASE)
                    .find(tunError)?.groupValues?.getOrNull(1)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "required build tag"
                return if (isFa) {
                    "آخرین خطای موتور TUN: کتابخانه sing-box بدون قابلیت $missingTag ساخته شده است ($tunError)"
                } else {
                    "Last TUN error: sing-box library built without feature $missingTag ($tunError)"
                }
            }
            return if (isFa) "آخرین خطای موتور TUN: $tunError" else "Last TUN error: $tunError"
        }
    }
}
