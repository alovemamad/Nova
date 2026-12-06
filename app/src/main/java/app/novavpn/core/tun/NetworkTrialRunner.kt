package app.novavpn.core.tun

import android.content.Context
import android.os.SystemClock
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.net.Udp443Status
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.NetworkTrialResultRecord
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class NetworkTrialCandidate(
    val id: String,
    val nameEn: String,
    val nameFa: String,
    val profile: VpnProfile
)

data class NetworkTrialOutcome(
    val candidate: NetworkTrialCandidate,
    val success: Boolean,
    val readyMs: Long = 0L,
    val rttMs: Long? = null,
    val throughputMbps: Float = 0f,
    val run1Mbps: Float? = null,
    val run2Mbps: Float? = null,
    val selectedGateway: String? = null,
    val errorMessage: String? = null
) {
    fun toRecord(): NetworkTrialResultRecord = NetworkTrialResultRecord(
        name = candidate.nameEn,
        nameFa = candidate.nameFa,
        success = success,
        readyMs = readyMs,
        rttMs = rttMs,
        throughputMbps = throughputMbps,
        selectedGateway = selectedGateway,
        errorMessage = errorMessage,
        aetherProtocol = candidate.profile.aetherProtocol,
        obfuscation = candidate.profile.obfuscation,
        masqueOverH2 = candidate.profile.masqueOverH2,
        tlsFragment = candidate.profile.tlsFragment
    )
}

/**
 * Isolated real-core trial runner for Stage B of Network Scan.
 * Launches temporary CoreProcessManager instances on loopback SOCKS5 ports without
 * starting VPN TUN or posting notifications, connects up to 2 in parallel, and
 * serializes RTT/throughput measurements through a Mutex.
 */
class NetworkTrialRunner(
    private val context: Context,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val activeManagers = ConcurrentHashMap.newKeySet<CoreProcessManager>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    fun cancelActiveTrials() {
        activeCalls.toList().forEach { call ->
            runCatching { call.cancel() }
        }
        activeManagers.toList().forEach { mgr ->
            runCatching {
                mgr.markIntentionalStop()
                mgr.forceAbort()
            }
        }
    }

    suspend fun runTrials(
        candidates: List<NetworkTrialCandidate>,
        appSettings: AppSettings,
        savedEndpoint: String? = null,
        totalBudgetMs: Long = DEFAULT_TOTAL_BUDGET_MS,
        onTrialStarted: (NetworkTrialCandidate) -> Unit = {},
        onTrialFinished: (NetworkTrialOutcome, completedCount: Int, totalCount: Int) -> Unit = { _, _, _ -> }
    ): List<NetworkTrialOutcome> = withContext(Dispatchers.IO) {
        val limited = candidates.take(MAX_TRIALS)
        if (limited.isEmpty()) return@withContext emptyList()

        val startedAtMs = nowMs()
        val allocatedPorts = ConcurrentHashMap.newKeySet<Int>()
        val startSemaphore = Semaphore(MAX_PARALLEL_STARTS)
        val measureMutex = Mutex()
        val resultsMap = ConcurrentHashMap<String, NetworkTrialOutcome>()
        val completedAtomic = AtomicInteger(0)

        fun isBudgetExceeded(): Boolean = (nowMs() - startedAtMs) >= totalBudgetMs

        try {
            coroutineScope {
                val jobs = limited.mapIndexed { idx, candidate ->
                    async(Dispatchers.IO) {
                        startSemaphore.withPermit {
                            ensureActive()
                            if (isBudgetExceeded()) {
                                val timedOut = NetworkTrialOutcome(
                                    candidate = candidate,
                                    success = false,
                                    errorMessage = "budget_exceeded"
                                )
                                resultsMap[candidate.id] = timedOut
                                val done = completedAtomic.incrementAndGet()
                                onTrialFinished(timedOut, done, limited.size)
                                return@withPermit
                            }

                            onTrialStarted(candidate)
                            val outcome = try {
                                executeSingleTrial(
                                    scope = this,
                                    candidate = candidate,
                                    attemptIndex = idx,
                                    appSettings = appSettings,
                                    savedEndpoint = savedEndpoint,
                                    allocatedPorts = allocatedPorts,
                                    measureMutex = measureMutex,
                                    isBudgetExceeded = ::isBudgetExceeded
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                NetworkTrialOutcome(
                                    candidate = candidate,
                                    success = false,
                                    errorMessage = t.message ?: "trial_error"
                                )
                            }
                            resultsMap[candidate.id] = outcome
                            val done = completedAtomic.incrementAndGet()
                            onTrialFinished(outcome, done, limited.size)
                        }
                    }
                }
                jobs.awaitAll()
            }
        } finally {
            withContext(NonCancellable) {
                cancelActiveTrials()
                activeManagers.toList().forEach { mgr ->
                    runCatching { mgr.stopAll(killOrphans = false) }
                    activeManagers.remove(mgr)
                }
                activeCalls.clear()
                cleanupTempDirs()
            }
        }

        limited.mapNotNull { resultsMap[it.id] }
    }

    private suspend fun executeSingleTrial(
        scope: CoroutineScope,
        candidate: NetworkTrialCandidate,
        attemptIndex: Int,
        appSettings: AppSettings,
        savedEndpoint: String?,
        allocatedPorts: MutableSet<Int>,
        measureMutex: Mutex,
        isBudgetExceeded: () -> Boolean
    ): NetworkTrialOutcome = withContext(Dispatchers.IO) {
        val startElapsed = nowMs()
        val safeId = candidate.id.replace(Regex("[^a-zA-Z0-9_]"), "_")
        val coreDir = File(context.filesDir, "nettrial_${attemptIndex}_$safeId").apply { mkdirs() }
        val coreManager = CoreProcessManager(
            context = context,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            onFatalTunnelError = { _ -> },
            onFastWatchdogSignal = { _ -> }
        )
        activeManagers.add(coreManager)

        // Ensure proxy-only HTTP listener is disabled in the trial core; we probe over SOCKS5 directly
        val trialSettings = appSettings.copy(vpnMode = VpnMode.VPN)
        val socksPort = TunnelStartOrchestrator.allocateFreeLoopbackPort(
            bindHost = "127.0.0.1",
            exclude = allocatedPorts + setOf(24808, 24809),
            reserveInternalOffset20 = true
        )
        allocatedPorts.add(socksPort)
        allocatedPorts.add(socksPort + 20)

        try {
            currentCoroutineContext().ensureActive()

            val planResult = AetherCommandBuilder.build(
                nativeDir = coreManager.nativeDir(),
                workDir = coreDir,
                profile = candidate.profile,
                settings = trialSettings,
                resolvedRoute = candidate.profile.routeChain,
                useFreshScan = false,
                sessionAuth = null,
                nonVpnDnsServers = coreManager.nonVpnDnsServers(),
                psiphonSlot = (attemptIndex % 8),
                extraCompiledDirectRules = emptyList(),
                extraCompiledBlockRules = emptyList(),
                forceQuickReconnect = false,
                endpointOverride = savedEndpoint,
                scanLevelOverride = 1,
                readinessTimeoutOverrideMs = CORE_READY_TIMEOUT_MS,
                socksPortOverride = socksPort,
                workDirOverride = coreDir,
                validateSecsOverride = 10
            )

            if (planResult.isFailure) {
                return@withContext NetworkTrialOutcome(
                    candidate = candidate,
                    success = false,
                    errorMessage = planResult.exceptionOrNull()?.message ?: "plan_build_failed"
                )
            }

            val plan = planResult.getOrThrow()
            val startRes = withTimeoutOrNull(CORE_READY_TIMEOUT_MS) {
                coreManager.startPlan(
                    plan = plan,
                    bindHost = "127.0.0.1",
                    cleanupOrphans = false,
                    debugConnections = false
                )
            }

            currentCoroutineContext().ensureActive()

            if (startRes == null || startRes !is CoreStartResult.Ready) {
                val failReason = when (startRes) {
                    is CoreStartResult.Failed -> startRes.reason.take(80)
                    null -> "start_timeout"
                    else -> "start_failed"
                }
                return@withContext NetworkTrialOutcome(
                    candidate = candidate,
                    success = false,
                    errorMessage = failReason
                )
            }

            val readyMs = (nowMs() - startElapsed).coerceAtLeast(1L)
            val actualSocks = startRes.socksPort
            val selectedGateway = startRes.detectedEndpoint?.takeIf { it.isNotBlank() } ?: savedEndpoint

            measureMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (isBudgetExceeded()) {
                    return@withLock NetworkTrialOutcome(
                        candidate = candidate,
                        success = false,
                        readyMs = readyMs,
                        selectedGateway = selectedGateway,
                        errorMessage = "budget_exceeded"
                    )
                }

                val client = SharedHttpClient.base.newBuilder()
                    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", actualSocks)))
                    .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                    .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
                    .readTimeout(5_000L, TimeUnit.MILLISECONDS)
                    .callTimeout(7_000L, TimeUnit.MILLISECONDS)
                    .build()

                val blockedHosts = HashSet<String>()
                val rttMs = measureLatencyMedian(client = client, blockedHosts = blockedHosts)

                currentCoroutineContext().ensureActive()

                val runs = mutableListOf<Float?>()
                var preferredUrl: String? = null
                var lastDlError: String? = null

                for (runIdx in 0 until 2) {
                    currentCoroutineContext().ensureActive()
                    if (runIdx > 0 && isBudgetExceeded()) break
                    val runOutcome = measureSingleDownloadRun(
                        client = client,
                        preferredUrl = preferredUrl,
                        blockedHosts = blockedHosts
                    )
                    if (runOutcome.usedUrl != null) preferredUrl = runOutcome.usedUrl
                    if (runOutcome.error != null) lastDlError = runOutcome.error
                    runs.add(runOutcome.mbps)
                }

                val validRuns = runs.filterNotNull()
                if (validRuns.isEmpty()) {
                    return@withLock NetworkTrialOutcome(
                        candidate = candidate,
                        success = false,
                        readyMs = readyMs,
                        rttMs = rttMs,
                        selectedGateway = selectedGateway,
                        errorMessage = lastDlError ?: "throughput_below_100kb"
                    )
                }

                val throughputMbps = validRuns.average().toFloat()
                LogRepository.i(
                    "NetScan",
                    "Trial ${candidate.id} ready=${readyMs}ms rtt=${rttMs ?: -1}ms " +
                        "down=${String.format(Locale.US, "%.1f", throughputMbps)}Mbps gw=${selectedGateway ?: "auto"}"
                )

                NetworkTrialOutcome(
                    candidate = candidate,
                    success = true,
                    readyMs = readyMs,
                    rttMs = rttMs,
                    throughputMbps = throughputMbps,
                    run1Mbps = runs.getOrNull(0),
                    run2Mbps = runs.getOrNull(1),
                    selectedGateway = selectedGateway
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            NetworkTrialOutcome(
                candidate = candidate,
                success = false,
                errorMessage = t.message ?: "trial_error"
            )
        } finally {
            withContext(NonCancellable) {
                allocatedPorts.remove(socksPort)
                allocatedPorts.remove(socksPort + 20)
                activeManagers.remove(coreManager)
                runCatching {
                    coreManager.markIntentionalStop()
                    coreManager.forceAbort()
                    coreManager.stopAll(killOrphans = false)
                }
                runCatching { coreDir.deleteRecursively() }
            }
        }
    }

    private suspend fun measureLatencyMedian(
        client: OkHttpClient,
        blockedHosts: MutableSet<String>
    ): Long? {
        val probeClient = client.newBuilder()
            .connectTimeout(2_500L, TimeUnit.MILLISECONDS)
            .readTimeout(2_500L, TimeUnit.MILLISECONDS)
            .callTimeout(3_000L, TimeUnit.MILLISECONDS)
            .build()

        var workingUrl: String? = null

        suspend fun sendTinyProbe(): Long? {
            val orderedUrls = buildList {
                workingUrl?.let { add(it) }
                LATENCY_PROBE_URLS.forEach { url ->
                    if (url != workingUrl && extractHost(url) !in blockedHosts) add(url)
                }
            }
            for (url in orderedUrls) {
                currentCoroutineContext().ensureActive()
                val host = extractHost(url)
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", TEST_USER_AGENT)
                    .get()
                    .build()
                val t0 = nowMs()
                var httpCode: Int? = null
                val ok = try {
                    executeCancellableRequest(probeClient, req) { resp ->
                        httpCode = resp.code
                        resp.body?.close()
                        resp.isSuccessful
                    } == true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    workingUrl = url
                    return (nowMs() - t0).coerceAtLeast(1L)
                }
                if (httpCode == 403 || httpCode == 429) blockedHosts.add(host)
                if (workingUrl == url) workingUrl = null
            }
            return null
        }

        // 1 warm-up + 4 measured tiny requests
        sendTinyProbe()
        val samples = mutableListOf<Long>()
        repeat(4) {
            currentCoroutineContext().ensureActive()
            sendTinyProbe()?.let { samples.add(it) }
        }
        return medianOfLatencies(samples)
    }

    private data class DownloadRunOutcome(
        val mbps: Float?,
        val usedUrl: String? = null,
        val error: String? = null
    )

    private suspend fun measureSingleDownloadRun(
        client: OkHttpClient,
        preferredUrl: String?,
        blockedHosts: MutableSet<String>
    ): DownloadRunOutcome {
        val candidateUrls = buildList {
            preferredUrl?.let { url ->
                if (extractHost(url) !in blockedHosts) add(url)
            }
            DOWNLOAD_ENDPOINTS.forEach { url ->
                if (url != preferredUrl && extractHost(url) !in blockedHosts) add(url)
            }
        }
        if (candidateUrls.isEmpty()) {
            return DownloadRunOutcome(mbps = null, error = "all_download_hosts_blocked")
        }

        val dlClient = client.newBuilder()
            .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
            .readTimeout(4_500L, TimeUnit.MILLISECONDS)
            .callTimeout(DOWNLOAD_RUN_BUDGET_MS + 1_200L, TimeUnit.MILLISECONDS)
            .build()

        var lastErr = "download_failed"
        for (url in candidateUrls) {
            currentCoroutineContext().ensureActive()
            val host = extractHost(url)
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", TEST_USER_AGENT)
                .get()
            if (!url.contains("bytes=")) {
                reqBuilder.header("Range", "bytes=0-${DOWNLOAD_TARGET_BYTES - 1}")
            }

            var httpCode: Int? = null
            var totalBytes = 0L
            var bytesAtWarmup = 0L
            var warmupActualMs = 0L
            var totalElapsedMs = 0L
            var streamErr: String? = null

            val call = dlClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            val job = currentCoroutineContext()[Job]
            val handle = job?.invokeOnCompletion { err ->
                if (err != null) runCatching { call.cancel() }
            }
            try {
                runInterruptible(Dispatchers.IO) {
                    call.execute().use { resp ->
                        httpCode = resp.code
                        if (!resp.isSuccessful) {
                            streamErr = "HTTP_${resp.code}"
                            return@use
                        }
                        val body = resp.body
                        if (body == null) {
                            streamErr = "empty_body"
                            return@use
                        }
                        val buf = ByteArray(STREAM_CHUNK_BYTES)
                        val streamStartMs = nowMs()
                        var warmupMarked = false
                        var lastDataMs = streamStartMs
                        try {
                            body.byteStream().use { inp ->
                                while (true) {
                                    if (!job.isStillActive()) {
                                        runCatching { call.cancel() }
                                        break
                                    }
                                    val read = inp.read(buf)
                                    if (read <= 0) break
                                    totalBytes += read
                                    val now = nowMs()
                                    lastDataMs = now
                                    val elNow = now - streamStartMs
                                    if (!warmupMarked && elNow >= WARMUP_IGNORE_MS) {
                                        warmupMarked = true
                                        bytesAtWarmup = totalBytes
                                        warmupActualMs = elNow
                                    }
                                    if (elNow >= DOWNLOAD_RUN_BUDGET_MS) break
                                }
                            }
                        } catch (t: Throwable) {
                            if (!job.isStillActive()) throw CancellationException("Trial aborted")
                            if (totalBytes < MIN_VALID_BYTES) {
                                streamErr = t.message ?: "stream_error"
                            }
                        }
                        totalElapsedMs = (lastDataMs - streamStartMs).coerceAtLeast(1L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                if (totalBytes < MIN_VALID_BYTES) {
                    streamErr = t.message ?: "request_failed"
                }
            } finally {
                handle?.dispose()
                activeCalls.remove(call)
            }

            if (httpCode == 403 || httpCode == 429) {
                blockedHosts.add(host)
                lastErr = "HTTP_$httpCode($host)"
                continue
            }

            val mbps = computeSteadyStateMbps(
                totalBytes = totalBytes,
                bytesAtWarmup = bytesAtWarmup,
                totalElapsedMs = totalElapsedMs,
                warmupElapsedMs = warmupActualMs
            )
            if (mbps != null) {
                return DownloadRunOutcome(mbps = mbps, usedUrl = url)
            }
            lastErr = streamErr ?: "under_100kb(${totalBytes}B)"
        }

        return DownloadRunOutcome(mbps = null, error = lastErr)
    }

    private fun Job?.isStillActive(): Boolean = this == null || isActive

    private suspend fun <T> executeCancellableRequest(
        client: OkHttpClient,
        request: Request,
        transform: (okhttp3.Response) -> T
    ): T? {
        val call = client.newCall(request)
        activeCalls.add(call)
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { err ->
            if (err != null) runCatching { call.cancel() }
        }
        return try {
            runInterruptible(Dispatchers.IO) {
                call.execute().use(transform)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            handle?.dispose()
            activeCalls.remove(call)
        }
    }

    private fun extractHost(url: String): String = runCatching {
        URI(url).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: url

    private fun cleanupTempDirs() {
        runCatching {
            context.filesDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("nettrial_") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    companion object {
        const val MAX_TRIALS = 6
        const val MAX_PARALLEL_STARTS = 2
        const val DEFAULT_TOTAL_BUDGET_MS = 120_000L
        const val CORE_READY_TIMEOUT_MS = 15_000L
        const val DOWNLOAD_RUN_BUDGET_MS = 6_000L
        const val WARMUP_IGNORE_MS = 500L
        const val STREAM_CHUNK_BYTES = 16 * 1024
        const val DOWNLOAD_TARGET_BYTES = 4_000_000L
        const val MIN_VALID_BYTES = 100L * 1024L

        const val TEST_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

        val LATENCY_PROBE_URLS: List<String> = listOf(
            "https://speed.cloudflare.com/__down?bytes=0"
        ) + DiagnosticsEngine.SPEED_PROBE_ENDPOINTS

        val DOWNLOAD_ENDPOINTS: List<String> = DiagnosticsEngine.SPEED_DOWNLOAD_ENDPOINTS

        fun medianOfLatencies(samples: List<Long>): Long? {
            val valid = samples.filter { it > 0L }.sorted()
            if (valid.isEmpty()) return null
            val n = valid.size
            return if (n % 2 == 1) valid[n / 2] else (valid[n / 2 - 1] + valid[n / 2]) / 2L
        }

        fun computeSteadyStateMbps(
            totalBytes: Long,
            bytesAtWarmup: Long,
            totalElapsedMs: Long,
            warmupElapsedMs: Long,
            minValidBytes: Long = MIN_VALID_BYTES
        ): Float? {
            if (totalBytes < minValidBytes || totalElapsedMs <= 0L) return null
            val steadyBytes = (totalBytes - bytesAtWarmup).coerceAtLeast(0L)
            val steadyMs = (totalElapsedMs - warmupElapsedMs).coerceAtLeast(0L)
            return if (warmupElapsedMs > 0L && steadyBytes > 0L && steadyMs >= 100L) {
                (steadyBytes * 8f) / (steadyMs.toFloat() / 1000f) / 1_000_000f
            } else {
                (totalBytes * 8f) / (totalElapsedMs.coerceAtLeast(1L).toFloat() / 1000f) / 1_000_000f
            }
        }

        fun pickWinningTrial(outcomes: List<NetworkTrialOutcome>): NetworkTrialOutcome? {
            return outcomes
                .filter { it.success }
                .maxWithOrNull(
                    compareBy<NetworkTrialOutcome> { it.throughputMbps }
                        .thenByDescending { it.readyMs }
                        .thenByDescending { it.rttMs ?: Long.MAX_VALUE }
                )
        }

        /**
         * Builds up to [MAX_TRIALS] Stage B Aether trial candidates per B3, skipping impossible
         * UDP-dependent variants (H3 / WireGuard) when Stage A proved UDP 443 blocked.
         */
        fun buildCandidates(
            baseProfile: VpnProfile,
            udp443Status: Udp443Status,
            tlsResetCount: Int
        ): List<NetworkTrialCandidate> {
            val udpBlocked = udp443Status == Udp443Status.NO
            val baseProtocol = if (udpBlocked &&
                (baseProfile.aetherProtocol == AetherProtocol.WIREGUARD || baseProfile.aetherProtocol == AetherProtocol.WARP_IN_WARP)
            ) {
                AetherProtocol.MASQUE
            } else {
                baseProfile.aetherProtocol
            }
            val baseMasqueOverH2 = if (udpBlocked) true else baseProfile.masqueOverH2
            val coreBase = baseProfile.copy(
                routeChain = RouteChain.AETHER,
                aetherProtocol = baseProtocol,
                masqueOverH2 = baseMasqueOverH2,
                customEndpoint = ""
            )

            val rawList = mutableListOf<NetworkTrialCandidate>()
            rawList += NetworkTrialCandidate(
                id = "baseline",
                nameEn = "Baseline (${obfEn(coreBase.obfuscation)}, ${carrierTag(coreBase)})",
                nameFa = "پایه (${obfFa(coreBase.obfuscation)}، ${carrierTag(coreBase)})",
                profile = coreBase
            )
            rawList += NetworkTrialCandidate(
                id = "firewall",
                nameEn = "Firewall (${carrierTag(coreBase)})",
                nameFa = "فایروال (${carrierTag(coreBase)})",
                profile = coreBase.copy(obfuscation = ObfuscationProfile.FIREWALL)
            )
            rawList += NetworkTrialCandidate(
                id = "gfw",
                nameEn = "GFW (${carrierTag(coreBase)})",
                nameFa = "GFW (${carrierTag(coreBase)})",
                profile = coreBase.copy(obfuscation = ObfuscationProfile.AGGRESSIVE_DPI)
            )
            rawList += NetworkTrialCandidate(
                id = "light",
                nameEn = "Light (${carrierTag(coreBase)})",
                nameFa = "سبک (${carrierTag(coreBase)})",
                profile = coreBase.copy(obfuscation = ObfuscationProfile.QUIC_TLS_CAMO)
            )
            rawList += NetworkTrialCandidate(
                id = "none",
                nameEn = "No obfuscation (${carrierTag(coreBase)})",
                nameFa = "بدون مبهم‌سازی (${carrierTag(coreBase)})",
                profile = coreBase.copy(obfuscation = ObfuscationProfile.NONE)
            )

            val usesMasque = coreBase.aetherProtocol in setOf(
                AetherProtocol.MASQUE,
                AetherProtocol.WARP_IN_MASQUE,
                AetherProtocol.MASQUE_IN_MASQUE
            )
            if (usesMasque) {
                val flippedH2 = !coreBase.masqueOverH2
                if (!(udpBlocked && !flippedH2)) {
                    val flippedProfile = coreBase.copy(masqueOverH2 = flippedH2)
                    rawList += NetworkTrialCandidate(
                        id = if (flippedH2) "h2_flip" else "h3_flip",
                        nameEn = "${obfEn(coreBase.obfuscation)} (${if (flippedH2) "H2" else "H3"})",
                        nameFa = "${obfFa(coreBase.obfuscation)} (${if (flippedH2) "H2" else "H3"})",
                        profile = flippedProfile
                    )
                }
            }

            if (tlsResetCount > 0 && !coreBase.tlsFragment) {
                rawList += NetworkTrialCandidate(
                    id = "tls_fragment",
                    nameEn = "${obfEn(coreBase.obfuscation)} + TLS Fragment",
                    nameFa = "${obfFa(coreBase.obfuscation)} + تکه‌سازی TLS",
                    profile = coreBase.copy(tlsFragment = true)
                )
            }

            val seen = LinkedHashSet<String>()
            return rawList.filter { cand ->
                val p = cand.profile
                val impossibleUdp = udpBlocked && (
                    p.aetherProtocol == AetherProtocol.WIREGUARD ||
                        p.aetherProtocol == AetherProtocol.WARP_IN_WARP ||
                        !p.masqueOverH2
                    )
                if (impossibleUdp) return@filter false
                val sig = "${p.aetherProtocol.name}|${p.masqueOverH2}|${p.obfuscation.name}|${p.tlsFragment}"
                seen.add(sig)
            }.take(MAX_TRIALS)
        }

        private fun carrierTag(p: VpnProfile): String = when (p.aetherProtocol) {
            AetherProtocol.WIREGUARD -> "WireGuard"
            AetherProtocol.WARP_IN_WARP -> "WIW"
            else -> if (p.masqueOverH2) "H2" else "H3"
        }

        private fun obfEn(o: ObfuscationProfile): String = when (o) {
            ObfuscationProfile.AUTO -> "Balanced"
            ObfuscationProfile.NONE -> "Off"
            ObfuscationProfile.QUIC_TLS_CAMO -> "Light"
            ObfuscationProfile.WIREGUARD_NOISE -> "WG Noise"
            ObfuscationProfile.AGGRESSIVE_DPI -> "GFW"
            ObfuscationProfile.FIREWALL -> "Firewall"
            ObfuscationProfile.AGGRESSIVE -> "Aggressive"
        }

        private fun obfFa(o: ObfuscationProfile): String = when (o) {
            ObfuscationProfile.AUTO -> "متعادل"
            ObfuscationProfile.NONE -> "خاموش"
            ObfuscationProfile.QUIC_TLS_CAMO -> "سبک"
            ObfuscationProfile.WIREGUARD_NOISE -> "نویز WG"
            ObfuscationProfile.AGGRESSIVE_DPI -> "GFW"
            ObfuscationProfile.FIREWALL -> "فایروال"
            ObfuscationProfile.AGGRESSIVE -> "تهاجمی"
        }
    }
}
