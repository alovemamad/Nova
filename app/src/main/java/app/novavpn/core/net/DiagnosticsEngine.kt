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
import app.novavpn.core.runCatchingCancellable
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.displayLabel
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.EndpointLatencyResult
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SpeedTestResult
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.validation.InputValidators
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.math.abs
import kotlin.system.measureTimeMillis

data class ExitGeoInfo(
    val ip: String,
    val countryCode: String?,
    val city: String?
)

/**
 * Custom SocketFactory performing RFC 1928 / RFC 1929 SOCKS5 greeting + username/password
 * authentication directly per socket, avoiding unsafe global java.net.Authenticator state.
 */
private class Socks5AuthSocketFactory(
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
        override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw IOException("Unsupported address")
            super.connect(InetSocketAddress(proxyHost, proxyPort), if (timeout > 0) timeout else 5000)
            val out = getOutputStream()
            val inp = getInputStream()

            if (auth != null) {
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                out.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            out.flush()

            val ver = inp.read()
            val method = inp.read()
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
                val authVer = inp.read()
                val authStatus = inp.read()
                if (authVer != 0x01 || authStatus != 0x00) throw IOException("SOCKS5 auth failed")
            }

            // CONNECT command with domain name (0x03)
            val hostStr = target.hostString
            val port = target.port
            val hostBytes = hostStr.toByteArray(Charsets.UTF_8)
            val req = ByteArray(7 + hostBytes.size)
            req[0] = 0x05
            req[1] = 0x01
            req[2] = 0x00
            req[3] = 0x03
            req[4] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
            req[5 + hostBytes.size] = ((port ushr 8) and 0xFF).toByte()
            req[6 + hostBytes.size] = (port and 0xFF).toByte()
            out.write(req)
            out.flush()

            val rVer = inp.read()
            val rep = inp.read()
            inp.read() // rsv
            val atyp = inp.read()
            if (rVer != 0x05 || rep != 0x00) throw IOException("SOCKS5 connect failed (rep=$rep)")
            val skipBytes = when (atyp) {
                0x01 -> 4 + 2
                0x04 -> 16 + 2
                0x03 -> (inp.read().coerceAtLeast(0)) + 2
                else -> 6
            }
            repeat(skipBytes) { inp.read() }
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

class DiagnosticsEngine {
    private val json = Json { ignoreUnknownKeys = true }
    private val activeDiagnosticCalls = Collections.synchronizedSet(mutableSetOf<Call>())
    private val activeSpeedCalls = Collections.synchronizedSet(mutableSetOf<Call>())

    private fun createClient(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        timeoutMs: Long = 9_000L,
        followRedirects: Boolean = true
    ): OkHttpClient {
        val clamped = timeoutMs.coerceIn(3_000L, 45_000L)
        return if (socksPort != null) {
            val proxied = SharedHttpClient.forProxy(
                dns = Socks5RemoteDns,
                socketFactory = Socks5AuthSocketFactory("127.0.0.1", socksPort, auth),
                timeoutMs = clamped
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
                connectMs = clamped,
                readMs = clamped,
                writeMs = clamped,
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
        val client = createClient(socksPort, auth, timeoutMs)
        val firstSuccess = CompletableDeferred<Result<Int>>()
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
                            val ms = measureTimeMillis {
                                call.execute().use { resp ->
                                    code = resp.code
                                }
                            }
                            if (code !in 200..299) {
                                error("HTTPS probe ($url) returned HTTP $code")
                            }
                            ms.toInt().coerceAtLeast(1)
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
            val result = try {
                firstSuccess.await()
            } finally {
                activeCalls.toList().forEach { runCatching { it.cancel() } }
                coroutineContext.cancelChildren()
            }
            result
        }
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
        val effectiveProxyPort = if (vpnConnected) socksPort else null
        val effectiveAuth = if (vpnConnected) auth else null

        val checkOrder = listOf(
            DiagnosticCheckId.ENVIRONMENT,
            DiagnosticCheckId.CORE_HEALTH,
            DiagnosticCheckId.ROUTING_GEO,
            DiagnosticCheckId.EXIT_IP,
            DiagnosticCheckId.DNS_LEAK,
            DiagnosticCheckId.CAPTIVE_PORTAL,
            DiagnosticCheckId.TIME_SYNC,
            DiagnosticCheckId.IPV6_LEAK,
            DiagnosticCheckId.LATENCY,
            DiagnosticCheckId.MTU_PROBE
        )
        val checksToRun = if (failedOnlyIds.isNullOrEmpty()) {
            checkOrder.toSet()
        } else {
            failedOnlyIds.filter { it in checkOrder }.toSet().ifEmpty { checkOrder.toSet() }
        }

        val stateMutex = Mutex()
        val rowMap = linkedMapOf<DiagnosticCheckId, DiagnosticCheckRow>()
        val prevRowsById = previousReport?.checks.orEmpty().associateBy { it.id }

        for (id in checkOrder) {
            val prev = prevRowsById[id]
            if (id !in checksToRun && prev != null) {
                rowMap[id] = prev
            } else {
                rowMap[id] = DiagnosticCheckRow(
                    id = id,
                    title = checkTitle(id, isFa),
                    status = DiagnosticCheckStatus.RUNNING,
                    summary = if (isFa) "در حال بررسی…" else "Checking…"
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
        val latenciesRef = AtomicReference(previousReport?.latencies.orEmpty())
        val recMtuRef = AtomicReference(previousReport?.recommendedMtu)
        val mtuSummaryRef = AtomicReference(previousReport?.mtuSummary.orEmpty())
        val probedHttpDateRef = AtomicReference<String?>(null)

        fun snapshotReport(running: Boolean, cancelled: Boolean = false): DiagnosticReport {
            val orderedRows = checkOrder.mapNotNull { rowMap[it] }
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
                latencies = latenciesRef.get(),
                recommendedMtu = recMtuRef.get(),
                mtuSummary = mtuSummaryRef.get(),
                timestampMs = if (running && previousReport != null) previousReport.timestampMs else System.currentTimeMillis(),
                safeFixAppliedNote = previousReport?.safeFixAppliedNote,
                checks = orderedRows,
                speedTestResult = previousReport?.speedTestResult,
                speedTestRunning = previousReport?.speedTestRunning ?: false,
                speedTestProgress = previousReport?.speedTestProgress ?: 0f,
                speedTestError = previousReport?.speedTestError,
                hasFailedChecks = hasFailed,
                cancelled = cancelled
            )
        }

        onProgress(snapshotReport(running = true))

        val semaphore = Semaphore(MAX_CONCURRENT_CHECKS)

        suspend fun runCheck(id: DiagnosticCheckId, block: suspend () -> DiagnosticCheckRow) {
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
                        durationMs = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                    )
                }
                stateMutex.withLock {
                    rowMap[id] = row
                    onProgress(snapshotReport(running = true))
                }
            }
        }

        try {
            coroutineScope {
                val tasks = listOf(
                    async {
                        runCheck(DiagnosticCheckId.ENVIRONMENT) {
                            runEnvironmentCheck(context, appSettings, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.CORE_HEALTH) {
                            runCoreHealthCheck(context, profile, appSettings, runtimeStatus, vpnConnected, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.ROUTING_GEO) {
                            runRoutingGeoCheck(profile, geoRepo, effectiveProxyPort, effectiveAuth, vpnConnected, isFa)
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.EXIT_IP) {
                            val t0 = System.currentTimeMillis()
                            val info = fetchExitIpInfo(effectiveProxyPort, effectiveAuth)
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            exitInfoRef.set(info)
                            if (info != null) {
                                val loc = listOfNotNull(info.countryCode, info.city).joinToString(", ")
                                DiagnosticCheckRow(
                                    id = DiagnosticCheckId.EXIT_IP,
                                    title = checkTitle(DiagnosticCheckId.EXIT_IP, isFa),
                                    status = DiagnosticCheckStatus.OK,
                                    summary = "${info.ip}${if (loc.isNotBlank()) " ($loc)" else ""}",
                                    explanation = if (isFa) "آی‌پی خروجی عمومی با موفقیت دریافت شد." else "Public exit IP resolved.",
                                    durationMs = ms
                                )
                            } else {
                                DiagnosticCheckRow(
                                    id = DiagnosticCheckId.EXIT_IP,
                                    title = checkTitle(DiagnosticCheckId.EXIT_IP, isFa),
                                    status = DiagnosticCheckStatus.FAIL,
                                    summary = if (isFa) "در دسترس نیست" else "Unreachable",
                                    explanation = if (isFa) "دسترسی به سرویس استعلام آی‌پی برقرار نشد." else "Could not reach public IP probe.",
                                    suggestedFix = if (isFa) "اتصال اینترنت یا مسیر VPN را بررسی کنید." else "Check network connectivity or try Fresh Scan.",
                                    durationMs = ms
                                )
                            }
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.DNS_LEAK) {
                            val t0 = System.currentTimeMillis()
                            val (safe, summary, details) = checkDnsAndResolution(profile, effectiveProxyPort, effectiveAuth, vpnConnected, isFa)
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            dnsSafeRef.set(safe)
                            dnsSummaryRef.set(summary)
                            DiagnosticCheckRow(
                                id = DiagnosticCheckId.DNS_LEAK,
                                title = checkTitle(DiagnosticCheckId.DNS_LEAK, isFa),
                                status = if (safe) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.WARNING,
                                summary = summary,
                                explanation = if (safe) {
                                    if (isFa) "DNS رمزنگاری‌شده بدون نشت فعال است." else "Encrypted DNS is active cleanly."
                                } else {
                                    if (isFa) "خطر نشت یا اختلال در DNS محلی." else "DNS leak risk or resolution failure."
                                },
                                suggestedFix = if (!safe) {
                                    if (isFa) "از دکمه اصلاح خودکار برای فعال‌سازی DoH استفاده کنید." else "Apply Safe Fix to enforce Cloudflare DoH."
                                } else null,
                                durationMs = ms,
                                details = details
                            )
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.CAPTIVE_PORTAL) {
                            runCaptivePortalAndDateCheck(effectiveProxyPort, effectiveAuth, isFa) { dateHeader ->
                                if (!dateHeader.isNullOrBlank()) {
                                    probedHttpDateRef.compareAndSet(null, dateHeader)
                                }
                            }
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.IPV6_LEAK) {
                            val t0 = System.currentTimeMillis()
                            val (safe, summary) = checkIpv6Leak(profile, effectiveProxyPort, effectiveAuth, vpnConnected)
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            ipv6SafeRef.set(safe)
                            ipv6SummaryRef.set(summary)
                            DiagnosticCheckRow(
                                id = DiagnosticCheckId.IPV6_LEAK,
                                title = checkTitle(DiagnosticCheckId.IPV6_LEAK, isFa),
                                status = if (safe) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.FAIL,
                                summary = summary,
                                explanation = if (safe) {
                                    if (isFa) "ترافیک IPv6 نشت نمی‌کند." else "No unintended IPv6 bypass detected."
                                } else {
                                    if (isFa) "ترافیک IPv6 از کنار تونل عبور می‌کند." else "IPv6 traffic is bypassing the tunnel."
                                },
                                suggestedFix = if (!safe) {
                                    if (isFa) "IPv6 را در پروفایل ببندید و Always-on VPN را روشن کنید." else "Disable IPv6 or enable System Always-on VPN."
                                } else null,
                                durationMs = ms
                            )
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.LATENCY) {
                            val t0 = System.currentTimeMillis()
                            val endpoints = listOf(
                                "Cloudflare" to "1.1.1.1",
                                "Google DNS" to "8.8.8.8",
                                "Quad9" to "9.9.9.9"
                            )
                            val results = endpoints.map { (label, host) ->
                                measureTcpLatency(label, host, 443, effectiveProxyPort, effectiveAuth)
                            }
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            latenciesRef.set(results)
                            val reachableCount = results.count { it.reachable }
                            val avgMs = results.mapNotNull { it.latencyMs }.takeIf { it.isNotEmpty() }?.average()?.toInt()
                            val summary = results.joinToString(" · ") { ep ->
                                "${ep.label}: ${ep.latencyMs?.let { "${it}ms" } ?: "timeout"}"
                            }
                            DiagnosticCheckRow(
                                id = DiagnosticCheckId.LATENCY,
                                title = checkTitle(DiagnosticCheckId.LATENCY, isFa),
                                status = when {
                                    reachableCount == results.size -> DiagnosticCheckStatus.OK
                                    reachableCount > 0 -> DiagnosticCheckStatus.WARNING
                                    else -> DiagnosticCheckStatus.FAIL
                                },
                                summary = summary,
                                explanation = if (avgMs != null) {
                                    if (isFa) "میانگین تاخیر TCP به سرورهای مرجع: $avgMs میلی‌ثانیه." else "Average TCP handshake latency: ${avgMs}ms."
                                } else {
                                    if (isFa) "هیچ‌یک از سرورهای مرجع پاسخ ندادند." else "None of the reference endpoints responded."
                                },
                                suggestedFix = if (reachableCount == 0) {
                                    if (isFa) "دوباره متصل شوید یا مسیر Smart Auto را امتحان کنید." else "Reconnect or switch to Smart Auto routing."
                                } else null,
                                durationMs = ms
                            )
                        }
                    },
                    async {
                        runCheck(DiagnosticCheckId.MTU_PROBE) {
                            val t0 = System.currentTimeMillis()
                            val (recMtu, mtuSummary) = probeMtu(effectiveProxyPort, effectiveAuth, profile.mtu)
                            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            recMtuRef.set(recMtu)
                            mtuSummaryRef.set(mtuSummary)
                            val optimal = profile.mtu <= recMtu
                            DiagnosticCheckRow(
                                id = DiagnosticCheckId.MTU_PROBE,
                                title = checkTitle(DiagnosticCheckId.MTU_PROBE, isFa),
                                status = if (optimal) DiagnosticCheckStatus.OK else DiagnosticCheckStatus.WARNING,
                                summary = mtuSummary,
                                explanation = if (optimal) {
                                    if (isFa) "اندازه بسته (MTU) با شبکه سازگار است." else "MTU fits path without fragmentation."
                                } else {
                                    if (isFa) "مقدار MTU فعلی ممکن است باعث قطع‌شدن بسته‌ها شود." else "Current MTU may cause packet fragmentation."
                                },
                                suggestedFix = if (!optimal) {
                                    if (isFa) "مقدار MTU را روی $recMtu تنظیم کنید." else "Lower profile MTU to $recMtu (or tap Fix Connection)."
                                } else null,
                                durationMs = ms
                            )
                        }
                    }
                )
                tasks.awaitAll()

                // Time sync runs right after HTTP probes so it can reuse captured Date header or fetch fresh one
                runCheck(DiagnosticCheckId.TIME_SYNC) {
                    runTimeSkewCheck(probedHttpDateRef.get(), effectiveProxyPort, effectiveAuth, isFa)
                }
            }
            val finalReport = snapshotReport(running = false, cancelled = false)
            onProgress(finalReport)
            finalReport
        } catch (ce: CancellationException) {
            cancelActiveDiagnostics()
            val cancelledReport = stateMutex.withLock {
                for (id in checkOrder) {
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

    private fun runEnvironmentCheck(
        context: Context?,
        appSettings: AppSettings,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val androidVer = "${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})"
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val variantLabel = if (BuildConfig.IS_TV) "TV" else "Phone"
        val appVer = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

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

        val vpnGranted = if (context != null) {
            runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
        } else false

        val alwaysOnState = if (context != null) {
            runCatching {
                val pkg = Settings.Secure.getString(context.contentResolver, "always_on_vpn_app")
                val lockdown = Settings.Secure.getInt(context.contentResolver, "always_on_vpn_lockdown", 0) == 1
                when {
                    pkg == context.packageName && lockdown -> if (isFa) "روشن + قفل" else "On + Block without VPN"
                    pkg == context.packageName -> if (isFa) "روشن" else "Enabled"
                    !pkg.isNullOrBlank() -> if (isFa) "برنامه دیگر" else "Other app"
                    else -> if (isFa) "خاموش" else "Off"
                }
            }.getOrElse {
                if (isFa) "محدودشده توسط سیستم" else "Restricted by OS"
            }
        } else "Unknown"

        val batteryExempt = if (context != null) {
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            }.getOrDefault(false)
        } else false

        val notifAllowed = if (context != null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
            }.getOrDefault(false)
        } else false

        val issues = mutableListOf<String>()
        if (tvOnPhoneMismatch) {
            issues += if (isFa) "نسخه تلویزیون روی گوشی نصب شده است" else "TV build running on Phone"
        }
        if (appSettings.vpnMode == VpnMode.VPN && !vpnGranted) {
            issues += if (isFa) "مجوز VPN تایید نشده" else "VPN permission missing"
        }
        if (!batteryExempt) {
            issues += if (isFa) "بهینه‌سازی باتری محدود است" else "Battery optimization not exempted"
        }
        if (!notifAllowed) {
            issues += if (isFa) "مجوز اعلان غیرفعال است" else "Notifications denied"
        }

        val summary = buildString {
            append("Android $androidVer · $abi · $variantLabel ($appVer) · $networkType\n")
            append(
                if (isFa) {
                    "مجوز VPN: ${yesNo(vpnGranted, true)} · Always-on: $alwaysOnState · باتری معاف: ${yesNo(batteryExempt, true)} · اعلان: ${yesNo(notifAllowed, true)}"
                } else {
                    "VPN perm: ${yesNo(vpnGranted, false)} · Always-on: $alwaysOnState · Battery exempt: ${yesNo(batteryExempt, false)} · Notif: ${yesNo(notifAllowed, false)}"
                }
            )
            if (tvOnPhoneMismatch) {
                append("\n")
                append(
                    if (isFa) {
                        "هشدار: این نسخه مخصوص تلویزیون است؛ هنگام آپدیت نسخه گوشی نصب می‌شود."
                    } else {
                        "Warning: This is the TV build. Updating will install the phone build automatically."
                    }
                )
            }
        }

        val status = when {
            appSettings.vpnMode == VpnMode.VPN && !vpnGranted -> DiagnosticCheckStatus.FAIL
            issues.isNotEmpty() -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.OK
        }
        val explanation = if (issues.isEmpty()) {
            if (isFa) "محیط دستگاه و مجوزهای ضروری آماده هستند." else "Device environment and permissions look healthy."
        } else {
            issues.joinToString(" · ")
        }
        val fix = when {
            tvOnPhoneMismatch -> if (isFa) "از بخش بروزرسانی نسخه گوشی را نصب کنید." else "Update from Settings to switch automatically to Phone build."
            !batteryExempt -> if (isFa) "در تنظیمات باتری، برنامه را بدون محدودیت (Unrestricted) کنید." else "Exempt Nova VPN from battery optimization in Settings."
            !vpnGranted -> if (isFa) "روی دکمه اتصال بزنید و مجوز VPN را تایید کنید." else "Tap Connect and accept the Android VPN prompt."
            !notifAllowed -> if (isFa) "مجوز اعلان را در تنظیمات اندروید فعال کنید." else "Allow notification permission for background reliability."
            else -> null
        }

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.ENVIRONMENT,
            title = checkTitle(DiagnosticCheckId.ENVIRONMENT, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fix,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
    }

    private fun runCoreHealthCheck(
        context: Context?,
        profile: VpnProfile,
        appSettings: AppSettings,
        runtimeStatus: VpnRuntimeStatus,
        vpnConnected: Boolean,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val nativeDir = context?.applicationInfo?.nativeLibraryDir?.let(::File)
        val bins = listOf("libaether.so", "libpsiphon.so", "libtor.so", "liblyrebird.so")
        val presentBins = bins.filter { name ->
            nativeDir != null && File(nativeDir, name).exists()
        }
        val missingBins = bins - presentBins.toSet()

        val activeTun = if (runtimeStatus.activeTunEngine != TunEngineType.NONE) {
            runtimeStatus.activeTunEngine.displayLabel()
        } else {
            val singBox = SingBoxTunEngine.isAvailable()
            TunEngineManager.resolveEngineTypes(appSettings.tunEnginePreference, singBox).first().displayLabel()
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

        val requiredForProfile = when (profile.routeChain) {
            RouteChain.AETHER -> listOf("libaether.so")
            RouteChain.PSIPHON_ONLY -> listOf("libpsiphon.so")
            RouteChain.TOR_ONLY -> listOf("libtor.so", "liblyrebird.so")
            RouteChain.AETHER_PSIPHON -> listOf("libaether.so", "libpsiphon.so")
            RouteChain.AETHER_TOR -> listOf("libaether.so", "libtor.so", "liblyrebird.so")
            RouteChain.SMART_AUTO -> listOf("libaether.so")
        }
        val missingRequired = requiredForProfile.filter { it !in presentBins }

        val binSummary = if (presentBins.isEmpty()) {
            if (isFa) "هیچ باینری یافت نشد" else "No core binaries present"
        } else {
            presentBins.joinToString(", ") { it.removePrefix("lib").removeSuffix(".so") }
        }

        val summary = buildString {
            append(
                if (isFa) {
                    "باینری‌ها: $binSummary · مسیر: $activeRoute · موتور TUN: $activeTun"
                } else {
                    "Binaries: $binSummary · Route: $activeRoute · TUN: $activeTun"
                }
            )
            append("\n")
            append(
                if (isFa) {
                    "دروازه ذخیره‌شده: $savedAgeStr · آخرین Core ready: $readyTiming"
                } else {
                    "Saved gateway age: $savedAgeStr · Last Core ready: $readyTiming"
                }
            )
            if (lastFail != null) {
                append("\n")
                append(if (isFa) "آخرین خطا: $lastFail" else "Last failure: $lastFail")
            }
        }

        val status = when {
            missingRequired.isNotEmpty() -> DiagnosticCheckStatus.FAIL
            appSettings.lastConnectFailed && !vpnConnected -> DiagnosticCheckStatus.WARNING
            missingBins.isNotEmpty() || lastFail != null -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.OK
        }
        val explanation = when {
            missingRequired.isNotEmpty() -> {
                if (isFa) "باینری ضروری موجود نیست: ${missingRequired.joinToString()}"
                else "Missing required binary for ${profile.routeChain.name}: ${missingRequired.joinToString()}"
            }
            appSettings.lastConnectFailed && !vpnConnected -> {
                if (isFa) "آخرین تلاش اتصال ناموفق بود." else "Previous connection attempt failed."
            }
            else -> {
                if (isFa) "باینری‌های هسته و موتور TUN آماده هستند." else "Core binaries and TUN engine are ready."
            }
        }
        val fix = when {
            missingRequired.isNotEmpty() -> {
                if (isFa) "فایل APK کامل با باینری‌های بومی نصب کنید." else "Install full release APK containing native core binaries."
            }
            appSettings.lastConnectFailed -> {
                if (isFa) "اسکن تازه دروازه (Fresh Scan) را امتحان کنید." else "Try Fresh Gateway Scan or switch route."
            }
            else -> null
        }

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.CORE_HEALTH,
            title = checkTitle(DiagnosticCheckId.CORE_HEALTH, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fix,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
    }

    private fun yesNo(value: Boolean, isFa: Boolean): String =
        if (isFa) (if (value) "بله" else "خیر") else (if (value) "Yes" else "No")

    private suspend fun runRoutingGeoCheck(
        profile: VpnProfile,
        geoRepo: GeoResourceRepository?,
        effectiveProxyPort: Int?,
        effectiveAuth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        val compiled = runCatching { geoRepo?.compileRulesForProfile(profile) }.getOrNull()
        val directCount = compiled?.directRules?.size ?: 0
        val blockCount = compiled?.blockRules?.size ?: 0
        val zeroTokens = compiled?.tokenEntryCounts.orEmpty()
            .filterValues { it == 0 }
            .keys
            .sorted()

        // Live direct test: neutral Iranian host bypassing tunnel (socksPort = null)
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

        // Foreign host via tunnel (when VPN connected) or direct (when disconnected)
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
            "$irLabel [$irHostUsed]: ${irMs}ms (HTTP $irCode, path=direct)"
        } else {
            "$irLabel [$irHostUsed]: ${if (isFa) "ناموفق" else "failed"} (path=direct)"
        }
        val foreignPath = if (vpnConnected) "tunnel" else "direct (VPN off)"
        val foreignLabel = if (isFa) "سایت خارجی ($foreignPath)" else "Foreign site ($foreignPath)"
        val foreignStatusStr = if (foreignOk && foreignMs != null) {
            "$foreignLabel: ${foreignMs}ms"
        } else {
            "$foreignLabel: ${if (isFa) "ناموفق" else "failed"}"
        }

        val zeroWarning = if (zeroTokens.isNotEmpty()) {
            if (isFa) "\nبرچسب‌های بدون مدخل (۰): ${zeroTokens.joinToString(", ")}"
            else "\n0-entry tokens: ${zeroTokens.joinToString(", ")}"
        } else ""

        val summary = buildString {
            append(
                if (isFa) "قوانین کامپایل‌شده: direct=$directCount، block=$blockCount"
                else "Compiled geo rules: direct=$directCount, block=$blockCount"
            )
            append(zeroWarning)
            append("\n$irStatusStr")
            append("\n$foreignStatusStr")
        }

        val status = when {
            vpnConnected && !foreignOk -> DiagnosticCheckStatus.FAIL
            zeroTokens.isNotEmpty() || irMs == null -> DiagnosticCheckStatus.WARNING
            else -> DiagnosticCheckStatus.OK
        }
        val explanation = when {
            vpnConnected && !foreignOk -> {
                if (isFa) "درخواست سایت خارجی از طریق تونل پاسخ نداد." else "Foreign host check failed through active tunnel."
            }
            zeroTokens.isNotEmpty() -> {
                if (isFa) "برخی قوانین Geo با ۰ مدخل نادیده گرفته شدند." else "Some geo tokens matched 0 rules in .dat files."
            }
            irMs == null -> {
                if (isFa) "تست مستقیم سایت ایرانی با خطا مواجه شد." else "Direct Iranian host probe did not respond."
            }
            else -> {
                if (isFa) "مسیریابی مستقیم و تونل به‌درستی کار می‌کنند." else "Direct bypass and tunnel paths responded properly."
            }
        }
        val fix = when {
            zeroTokens.isNotEmpty() -> {
                if (isFa) "فایل .dat مناسب را در مدیریت Geo وارد یا بروزرسانی کنید." else "Import matching .dat file or update Geo-Resources in Settings."
            }
            vpnConnected && !foreignOk -> {
                if (isFa) "مسیر یا MTU را بررسی کنید و یا Fix Connection را بزنید." else "Try Fresh Scan or Fix Connection."
            }
            else -> null
        }

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.ROUTING_GEO,
            title = checkTitle(DiagnosticCheckId.ROUTING_GEO, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fix,
            durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        )
    }

    private fun checkDnsAndResolution(
        profile: VpnProfile,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        isFa: Boolean
    ): Triple<Boolean, String, String?> {
        return try {
            val tunnelClient = createClient(socksPort, auth, timeoutMs = 6_000L)
            var tunnelCode = 0
            val dohViaTunnelMs = measureTimeMillis {
                val req = Request.Builder()
                    .url("https://cloudflare-dns.com/dns-query?name=example.com&type=A")
                    .header("Accept", "application/dns-json")
                    .build()
                executeTracked(activeDiagnosticCalls, tunnelClient, req) { resp ->
                    tunnelCode = resp.code
                }
            }.coerceAtLeast(1L)

            if (tunnelCode !in 200..299) {
                return Triple(
                    false,
                    if (isFa) "بررسی DoH ناموفق بود (HTTP $tunnelCode)" else "DoH check failed (HTTP $tunnelCode)",
                    null
                )
            }

            // Compare DoH direct vs tunnel lookup timing
            val directClient = createClient(socksPort = null, auth = null, timeoutMs = 5_000L)
            val directDohMs = runCatching {
                measureTimeMillis {
                    val req = Request.Builder()
                        .url("https://cloudflare-dns.com/dns-query?name=example.com&type=A")
                        .header("Accept", "application/dns-json")
                        .build()
                    executeTracked(activeDiagnosticCalls, directClient, req) { }
                }.coerceAtLeast(1L)
            }.getOrNull()

            val timingDetail = if (directDohMs != null) {
                if (isFa) "زمان پاسخ ${if (vpnConnected) "تونل" else "مستقیم"}: ${dohViaTunnelMs}ms · DoH مستقیم: ${directDohMs}ms"
                else "${if (vpnConnected) "Tunnel" else "Direct"} query: ${dohViaTunnelMs}ms · Direct DoH: ${directDohMs}ms"
            } else {
                "${if (vpnConnected) "Tunnel" else "Direct"} query: ${dohViaTunnelMs}ms"
            }

            when {
                !vpnConnected -> Triple(
                    true,
                    if (isFa) "متصل نیست؛ DoH مستقیم در دسترس است (${dohViaTunnelMs}ms)"
                    else "Not connected; DoH reachable directly (${dohViaTunnelMs}ms)",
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

    private fun runCaptivePortalAndDateCheck(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        isFa: Boolean,
        onDateHeader: (String?) -> Unit
    ): DiagnosticCheckRow {
        val t0 = System.currentTimeMillis()
        // Use non-redirecting client so captive portal 302 redirects are detected cleanly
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

        // Also capture Date from tunneled endpoint if direct returned null
        if (code == null && socksPort != null) {
            val tunClient = createClient(socksPort, auth, timeoutMs = 5_000L, followRedirects = false)
            runCatching {
                val req = Request.Builder().url("https://cp.cloudflare.com/generate_204").build()
                executeTracked(activeDiagnosticCalls, tunClient, req) { resp ->
                    onDateHeader(resp.header("Date"))
                    code = resp.code
                }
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
            DiagnosticCheckStatus.OK -> if (isFa) "شبکه بدون صفحه لاگین اینترنت آزاد دارد." else "Network has open internet without login interception."
            DiagnosticCheckStatus.WARNING -> if (isFa) "وای‌فای یا شبکه نیازمند ورود در مرورگر است." else "Network is redirecting HTTP traffic to a login page."
            else -> if (isFa) "درخواست ۲٠۴ پاسخی دریافت نکرد." else "Connectivity 204 probe did not return a response."
        }
        val fix = if (status == DiagnosticCheckStatus.WARNING) {
            if (isFa) "ابتدا VPN را قطع کرده و در مرورگر صفحه ورود وای‌فای را تایید کنید." else "Pause/disconnect VPN and complete the Wi-Fi portal sign-in first."
        } else null

        return DiagnosticCheckRow(
            id = DiagnosticCheckId.CAPTIVE_PORTAL,
            title = checkTitle(DiagnosticCheckId.CAPTIVE_PORTAL, isFa),
            status = status,
            summary = summary,
            explanation = explanation,
            suggestedFix = fix,
            durationMs = ms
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
                status = DiagnosticCheckStatus.WARNING,
                summary = if (isFa) "ساعت سرور دریافت نشد" else "Server HTTP Date header unavailable",
                explanation = if (isFa) "امکان مقایسه ساعت دستگاه نبود." else "Could not verify clock against server Date header.",
                durationMs = ms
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
            } else {
                if (isFa) "ساعت دستگاه دقیق است." else "Device clock is synchronized."
            },
            suggestedFix = if (tooSkewed) {
                if (isFa) "تنظیم خودکار تاریخ و ساعت اندروید را روشن کنید." else "Enable Automatic date & time in Android system settings."
            } else null,
            durationMs = ms
        )
    }

    suspend fun runSpeedAndBufferbloatTest(
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean,
        baselineLatencyMs: Int?,
        onProgress: (Float) -> Unit
    ): Result<SpeedTestResult> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val effectivePort = if (vpnConnected) socksPort else null
            val effectiveAuth = if (vpnConnected) auth else null
            val client = createClient(effectivePort, effectiveAuth, timeoutMs = 20_000L)

            val resolvedBaseline = baselineLatencyMs ?: runCatching {
                var code = 0
                val ms = measureTimeMillis {
                    val req = Request.Builder().url("https://cp.cloudflare.com/generate_204").build()
                    executeTracked(activeSpeedCalls, client, req) { resp -> code = resp.code }
                }
                if (code in 200..299) ms.toInt().coerceAtLeast(1) else null
            }.getOrNull()

            coroutineScope {
                val loadedLatencyDeferred = async {
                    delay(450L)
                    runCatching {
                        var ok = false
                        val ms = measureTimeMillis {
                            val req = Request.Builder().url("https://cp.cloudflare.com/generate_204").build()
                            executeTracked(activeSpeedCalls, client, req) { resp -> ok = resp.isSuccessful }
                        }
                        if (ok) ms.toInt().coerceAtLeast(1) else null
                    }.getOrNull()
                }

                val targetBytes = 4_000_000L
                val dlReq = Request.Builder()
                    .url("https://speed.cloudflare.com/__down?bytes=$targetBytes")
                    .header("User-Agent", "NovaVPN/1.0")
                    .build()

                var totalBytes = 0L
                val elapsedMs = measureTimeMillis {
                    executeTracked(activeSpeedCalls, client, dlReq) { resp ->
                        if (!resp.isSuccessful) error("Speed test failed (HTTP ${resp.code})")
                        val body = resp.body ?: error("Empty speed test response")
                        val contentLen = body.contentLength().takeIf { it > 0L } ?: targetBytes
                        val buf = ByteArray(16 * 1024)
                        var lastPct = -1f
                        body.byteStream().use { inp ->
                            while (true) {
                                val read = inp.read(buf)
                                if (read <= 0) break
                                totalBytes += read
                                val pct = (totalBytes.toFloat() / contentLen.toFloat()).coerceIn(0f, 0.99f)
                                if (pct - lastPct >= 0.03f) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }.coerceAtLeast(1L)
                onProgress(1f)

                val loadedLatencyMs = loadedLatencyDeferred.await()
                val mbps = calculateMbps(totalBytes, elapsedMs)
                val delta = computeBufferbloatDeltaMs(resolvedBaseline, loadedLatencyMs)
                SpeedTestResult(
                    downloadMbps = mbps,
                    bytesDownloaded = totalBytes,
                    durationMs = elapsedMs,
                    baselineLatencyMs = resolvedBaseline,
                    loadedLatencyMs = loadedLatencyMs,
                    bufferbloatDeltaMs = delta
                )
            }
        }
    }

    private fun checkIpv6Leak(
        profile: VpnProfile,
        socksPort: Int?,
        auth: SessionProxyAuth?,
        vpnConnected: Boolean
    ): Pair<Boolean, String> {
        if (!vpnConnected) {
            val hasLocalV6 = runCatching {
                InetAddress.getAllByName("ipv6.google.com").any { it is Inet6Address }
            }.getOrDefault(false)
            return true to if (hasLocalV6) "Device has IPv6; connect VPN with IPv6 blocked or tunneled" else "No active IPv6 route detected"
        }
        return if (!profile.ipv6Enabled) {
            val client = createClient(socksPort, auth)
            val reachableV6 = runCatching {
                val req = Request.Builder().url("https://v6.ident.me/").build()
                executeTracked(activeDiagnosticCalls, client, req) { it.isSuccessful }
            }.getOrDefault(false)
            if (reachableV6) {
                false to "IPv6 reachable despite IPv6 disabled — enable System Always-on VPN"
            } else {
                true to "No IPv6 leak detected (IPv6 suppressed)"
            }
        } else {
            true to "IPv6 enabled and routed through tunnel"
        }
    }

    private fun measureTcpLatency(
        label: String,
        host: String,
        port: Int,
        socksPort: Int?,
        auth: SessionProxyAuth?
    ): EndpointLatencyResult {
        return try {
            val ms = measureTimeMillis {
                val socket = if (socksPort != null) {
                    Socks5AuthSocketFactory("127.0.0.1", socksPort, auth).createSocket()
                } else {
                    Socket()
                }
                socket.use {
                    it.connect(InetSocketAddress.createUnresolved(host, port), 3500)
                }
            }
            EndpointLatencyResult(label, host, ms.toInt().coerceAtLeast(1), true)
        } catch (_: Exception) {
            EndpointLatencyResult(label, host, null, false)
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
                return candidate to if (currentMtu > candidate) {
                    "Recommended MTU: $candidate (current $currentMtu may fragment)"
                } else {
                    "Current MTU $currentMtu is optimal (max probed $candidate)"
                }
            }
        }
        return 1280 to "Fallback safe MTU: 1280"
    }

    fun applySafeFix(profile: VpnProfile): Pair<VpnProfile, String> {
        val fixed = profile.copy(
            mtu = 1280,
            ipv6Enabled = false,
            dnsMode = DnsMode.DOH,
            customDnsPrimary = "https://cloudflare-dns.com/dns-query",
            customDnsSecondary = "1.1.1.1",
            obfuscation = ObfuscationProfile.AUTO,
            pingIntervalSec = 15,
            pingFailureLimit = 3
        )
        return fixed to "Applied safe fixes: MTU=1280, IPv6 off, DoH=Cloudflare, Obfuscation=Auto"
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

        val DEFAULT_HTTPS_PROBE_URLS = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204"
        )

        internal fun checkTitle(id: DiagnosticCheckId, isFa: Boolean): String = when (id) {
            DiagnosticCheckId.ENVIRONMENT -> if (isFa) "محیط و مجوزها" else "Environment & Permissions"
            DiagnosticCheckId.CORE_HEALTH -> if (isFa) "سلامت هسته‌ها و TUN" else "Core Health & TUN"
            DiagnosticCheckId.ROUTING_GEO -> if (isFa) "مسیریابی و فایل Geo" else "Routing & Geo Rules"
            DiagnosticCheckId.EXIT_IP -> if (isFa) "آی‌پی و کشور خروجی" else "Exit IP & Location"
            DiagnosticCheckId.DNS_LEAK -> if (isFa) "بررسی نشت و سرعت DNS" else "DNS Leak & Timing"
            DiagnosticCheckId.CAPTIVE_PORTAL -> if (isFa) "تشخیص Captive Portal" else "Captive Portal Check"
            DiagnosticCheckId.TIME_SYNC -> if (isFa) "همگام‌سازی ساعت دستگاه" else "Device Clock Sync"
            DiagnosticCheckId.IPV6_LEAK -> if (isFa) "بررسی نشت IPv6" else "IPv6 Leak Check"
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

        internal fun calculateMbps(bytesDownloaded: Long, durationMs: Long): Double {
            if (bytesDownloaded <= 0L || durationMs <= 0L) return 0.0
            return (bytesDownloaded.toDouble() * 8.0) / (durationMs.toDouble() * 1_000.0)
        }

        internal fun computeBufferbloatDeltaMs(baselineLatencyMs: Int?, loadedLatencyMs: Int?): Int? {
            if (baselineLatencyMs == null || loadedLatencyMs == null) return null
            return loadedLatencyMs - baselineLatencyMs
        }

        private val PEM_KEY_REGEX = Regex(
            """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val SECRET_KV_REGEX = Regex(
            """(?i)\b(PrivateKey|PublicKey|Password|Pass|Secret|Api[_-]?Key|Auth[_-]?Token|Token|Authorization|Bearer|WireGuardKey|PresharedKey)\s*([:=])\s*([^\s,;]+)""",
        )
        private val IPV6_REGEX = Regex(
            """(?i)\b(?:[0-9a-f]{1,4}:){2,7}[0-9a-f]{0,4}\b|(?:[0-9a-f]{1,4}:)*::(?:[0-9a-f]{1,4}:?){0,6}[0-9a-f]{0,4}"""
        )

        internal fun maskSensitiveReportText(raw: String): String {
            var masked = InputValidators.redactSensitiveForLog(raw)
            masked = PEM_KEY_REGEX.replace(masked, "[REDACTED_PRIVATE_KEY]")
            masked = SECRET_KV_REGEX.replace(masked) { m ->
                "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]"
            }
            // Mask Authorization: Bearer <token> or Basic <token>
            masked = masked.replace(Regex("""(?i)(Authorization\s*:\s*\S+\s+)\S+"""), "$1[REDACTED]")
            // Mask non-loopback IPv6 addresses
            masked = IPV6_REGEX.replace(masked) { m ->
                val v6 = m.value
                if (v6 == "::1" || v6 == "::" || !v6.contains(':')) {
                    v6
                } else {
                    val parts = v6.split(':')
                    if (parts.size >= 2 && parts[0].isNotBlank()) {
                        "${parts[0]}:${parts[1]}:x:x::x"
                    } else {
                        "[MASKED_IPV6]"
                    }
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
                if (report.recommendedMtu != null) {
                    appendLine("Recommended MTU: ${report.recommendedMtu}")
                }
                appendLine()
                appendLine("--- Checks ---")
                report.checks.forEach { row ->
                    val dur = row.durationMs?.let { " [${it}ms]" } ?: ""
                    appendLine("[${row.status.name}] ${row.title}$dur")
                    row.summary.lines().forEach { line ->
                        appendLine("  $line")
                    }
                    if (row.explanation.isNotBlank()) {
                        appendLine("  Info: ${row.explanation}")
                    }
                    if (!row.suggestedFix.isNullOrBlank()) {
                        appendLine("  Fix: ${row.suggestedFix}")
                    }
                }
                report.speedTestResult?.let { sp ->
                    appendLine()
                    appendLine("--- Speed & Bufferbloat ---")
                    appendLine(String.format(Locale.US, "Download: %.2f Mbps (%d bytes in %d ms)", sp.downloadMbps, sp.bytesDownloaded, sp.durationMs))
                    if (sp.bufferbloatDeltaMs != null) {
                        appendLine("Latency under load: ${sp.loadedLatencyMs}ms (idle ${sp.baselineLatencyMs}ms, delta ${sp.bufferbloatDeltaMs}ms)")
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
    }
}
