package app.novavpn.core.tun

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import app.novavpn.core.NovaTrace
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class TunPathVoteInput(
    val osVpnUnvalidatedBroken: Boolean,
    val libboxFlowsBroken: Boolean,
    val directProbeFailed: Boolean?,
    val socksHealthy: Boolean
)

data class TunPathVerdict(
    val isDeadTunnel: Boolean,
    val badVotes: Int,
    val totalVotesEvaluated: Int,
    val osVoteBad: Boolean,
    val flowVoteBad: Boolean,
    val directProbeVoteBad: Boolean?,
    val socksHealthy: Boolean,
    val reason: String
)

/**
 * Pure Kotlin state & voting evaluator for dead-tunnel detection (Part B1) so all
 * signal rules and 2-of-3 voting can be verified deterministically in JVM unit tests.
 */
class TunPathSignalTracker(
    private val osUnvalidatedThresholdMs: Long = DEFAULT_OS_UNVALIDATED_THRESHOLD_MS,
    private val flowStallThresholdMs: Long = DEFAULT_FLOW_STALL_THRESHOLD_MS,
    private val minStuckTcpFlows: Int = DEFAULT_MIN_STUCK_TCP_FLOWS,
    private val flatDownloadUploadRateBps: Long = DEFAULT_FLAT_DOWNLOAD_UPLOAD_BPS
) {
    private var vpnUnvalidatedSinceElapsedMs: Long = -1L
    private var flatDownloadAnchorBytes: Long = -1L
    private var flatDownloadAnchorUploadBytes: Long = 0L
    private var flatDownloadSinceElapsedMs: Long = -1L
    private val connFirstSeenElapsedMs = LinkedHashMap<String, Long>()

    fun reset() {
        vpnUnvalidatedSinceElapsedMs = -1L
        flatDownloadAnchorBytes = -1L
        flatDownloadAnchorUploadBytes = 0L
        flatDownloadSinceElapsedMs = -1L
        connFirstSeenElapsedMs.clear()
    }

    /**
     * Feeds monotonic total bytes from an in-memory streaming source (e.g. `SingBoxTrafficReader`)
     * so 20s flat-download tracking advances continuously without polling `/connections`.
     */
    fun observeTrafficCounters(
        nowElapsedMs: Long,
        totalDownloadBytes: Long,
        totalUploadBytes: Long
    ) {
        if (flatDownloadAnchorBytes < 0L || totalDownloadBytes > flatDownloadAnchorBytes) {
            flatDownloadAnchorBytes = totalDownloadBytes
            flatDownloadAnchorUploadBytes = totalUploadBytes
            flatDownloadSinceElapsedMs = nowElapsedMs
        }
    }

    /**
     * Signal A (OS): Tracks how long the VPN network (`TRANSPORT_VPN`) has been missing
     * `NET_CAPABILITY_VALIDATED` while the underlying physical network IS validated.
     * Returns `true` when unvalidated > 12s.
     */
    fun evaluateOsSignal(
        nowElapsedMs: Long,
        vpnNetworkPresent: Boolean,
        vpnValidated: Boolean,
        physicalValidated: Boolean
    ): Boolean {
        if (!vpnNetworkPresent || !physicalValidated || vpnValidated) {
            vpnUnvalidatedSinceElapsedMs = -1L
            return false
        }
        if (vpnUnvalidatedSinceElapsedMs < 0L) {
            vpnUnvalidatedSinceElapsedMs = nowElapsedMs
            return false
        }
        return (nowElapsedMs - vpnUnvalidatedSinceElapsedMs) >= osUnvalidatedThresholdMs
    }

    /**
     * Signal B (libbox flows):
     * - >= 3 active TCP proxy connections with `upload > 0`, `download == 0`, age > 20s; OR
     * - total download stays flat for 20s while upload grows at > 2 KB/s (`2048 B/s`).
     */
    fun evaluateLibboxFlowSignal(
        nowElapsedMs: Long,
        nowWallMs: Long,
        snapshot: ClashConnectionsSnapshot?
    ): Boolean {
        if (snapshot == null) return false

        val activeIds = HashSet<String>(snapshot.flows.size)
        var stuckTcpCount = 0
        for (flow in snapshot.flows) {
            if (!flow.isProxy) continue
            activeIds.add(flow.id)
            val trackedFirstSeen = connFirstSeenElapsedMs.getOrPut(flow.id) { nowElapsedMs }
            if (flow.network != "tcp") continue
            if (flow.uploadBytes <= 0L || flow.downloadBytes > 0L) continue

            val wallAgeMs = flow.startWallMs?.let { (nowWallMs - it).coerceAtLeast(0L) } ?: 0L
            val trackedAgeMs = (nowElapsedMs - trackedFirstSeen).coerceAtLeast(0L)
            val ageMs = maxOf(wallAgeMs, trackedAgeMs)
            if (ageMs >= flowStallThresholdMs) {
                stuckTcpCount++
            }
        }
        connFirstSeenElapsedMs.keys.retainAll(activeIds)

        if (stuckTcpCount >= minStuckTcpFlows) {
            return true
        }

        val totalDown = snapshot.downloadTotalBytes
        val totalUp = snapshot.uploadTotalBytes
        if (flatDownloadAnchorBytes < 0L || totalDown > flatDownloadAnchorBytes) {
            flatDownloadAnchorBytes = totalDown
            flatDownloadAnchorUploadBytes = totalUp
            flatDownloadSinceElapsedMs = nowElapsedMs
            return false
        }

        val elapsedFlatMs = (nowElapsedMs - flatDownloadSinceElapsedMs).coerceAtLeast(0L)
        if (elapsedFlatMs < flowStallThresholdMs || elapsedFlatMs <= 0L) {
            return false
        }
        val upDeltaBytes = (totalUp - flatDownloadAnchorUploadBytes).coerceAtLeast(0L)
        val upBps = (upDeltaBytes * 1000L) / elapsedFlatMs
        return upBps > flatDownloadUploadRateBps
    }

    companion object {
        const val DEFAULT_OS_UNVALIDATED_THRESHOLD_MS = 12_000L
        const val DEFAULT_FLOW_STALL_THRESHOLD_MS = 20_000L
        const val DEFAULT_MIN_STUCK_TCP_FLOWS = 3
        const val DEFAULT_FLAT_DOWNLOAD_UPLOAD_BPS = 2_048L

        /**
         * Combines up to 3 independent signals (`osVpnUnvalidatedBroken`, `libboxFlowsBroken`,
         * and `directProbeFailed` when app is not excluded from TUN).
         * Declares `"dead tunnel path"` iff >= 2 votes are bad AND [socksHealthy] is true.
         */
        fun evaluateVotes(input: TunPathVoteInput): TunPathVerdict {
            val totalEvaluated = if (input.directProbeFailed != null) 3 else 2
            val badVotes =
                (if (input.osVpnUnvalidatedBroken) 1 else 0) +
                    (if (input.libboxFlowsBroken) 1 else 0) +
                    (if (input.directProbeFailed == true) 1 else 0)
            val isDead = badVotes >= 2 && input.socksHealthy
            val reason = buildString {
                if (isDead) {
                    append("dead tunnel path")
                } else {
                    append("ok")
                }
                append(" (votes=").append(badVotes).append('/').append(totalEvaluated)
                append(" os=").append(input.osVpnUnvalidatedBroken)
                append(" flows=").append(input.libboxFlowsBroken)
                append(" direct=").append(input.directProbeFailed ?: "skipped_self_excluded")
                append(" socksHealthy=").append(input.socksHealthy)
                append(')')
            }
            return TunPathVerdict(
                isDeadTunnel = isDead,
                badVotes = badVotes,
                totalVotesEvaluated = totalEvaluated,
                osVoteBad = input.osVpnUnvalidatedBroken,
                flowVoteBad = input.libboxFlowsBroken,
                directProbeVoteBad = input.directProbeFailed,
                socksHealthy = input.socksHealthy,
                reason = reason
            )
        }
    }
}

/**
 * Runtime coordinator for [TunPathSignalTracker]:
 * - Watches OS `TRANSPORT_VPN` validation state via `ConnectivityManager`
 * - Queries Clash `/connections` via [TunnelHealthSampler]
 * - Runs direct `Proxy.NO_PROXY` HTTPS probe (2 URLs, 6s timeout) only when self is NOT excluded
 * - Verifies SOCKS health via [DiagnosticsEngine]
 */
class TunPathProbe(
    private val context: Context,
    private val healthSampler: TunnelHealthSampler,
    private val diagnosticsEngine: DiagnosticsEngine,
    private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val nowWallMs: () -> Long = { System.currentTimeMillis() }
) {
    private val tracker = TunPathSignalTracker()
    private val vpnStateLock = Any()

    @Volatile
    private var vpnCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastLoggedDebugVerdict: String? = null
    private val activeVpnValidatedByHandle = LinkedHashMap<Long, Boolean>()
    private val vpnValidatedFlow = MutableStateFlow(false)

    private val directNoProxyClient by lazy {
        SharedHttpClient.base.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(DIRECT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(DIRECT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(DIRECT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    fun startMonitoring() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        stopMonitoring()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                updateVpnNetworkState(network, present = true, validated = validated)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                updateVpnNetworkState(network, present = true, validated = validated)
            }

            override fun onLost(network: Network) {
                updateVpnNetworkState(network, present = false, validated = false)
            }
        }
        vpnCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
    }

    fun stopMonitoring() {
        val cb = vpnCallback
        vpnCallback = null
        if (cb != null) {
            runCatching {
                context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            }
        }
        synchronized(vpnStateLock) {
            activeVpnValidatedByHandle.clear()
            tracker.reset()
        }
        vpnValidatedFlow.value = false
    }

    fun resetSession() {
        synchronized(vpnStateLock) {
            tracker.reset()
        }
    }

    fun observeTrafficCounters(totalDownloadBytes: Long, totalUploadBytes: Long) {
        val elapsed = nowElapsedMs()
        synchronized(vpnStateLock) {
            tracker.observeTrafficCounters(elapsed, totalDownloadBytes, totalUploadBytes)
        }
    }

    fun isVpnNetworkValidatedNow(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            val vpnNets = cm.allNetworks.mapNotNull { net ->
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    runCatching { net.networkHandle }.getOrNull()?.let { handle ->
                        handle to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    }
                } else null
            }
            if (vpnNets.isNotEmpty()) {
                synchronized(vpnStateLock) {
                    activeVpnValidatedByHandle.clear()
                    vpnNets.forEach { (h, v) -> activeVpnValidatedByHandle[h] = v }
                    val anyValidated = activeVpnValidatedByHandle.values.any { it }
                    vpnValidatedFlow.value = anyValidated
                    return anyValidated
                }
            }
        }
        return synchronized(vpnStateLock) {
            activeVpnValidatedByHandle.values.any { it }
        }
    }

    suspend fun awaitVpnNetworkValidated(timeoutMs: Long = POST_RESTART_VALIDATED_TIMEOUT_MS): Boolean {
        if (isVpnNetworkValidatedNow()) {
            LogRepository.i("TunPath", "Post-restart check: VPN network already has NET_CAPABILITY_VALIDATED")
            return true
        }
        val startedAt = nowElapsedMs()
        val validated = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (isVpnNetworkValidatedNow() || vpnValidatedFlow.value) {
                    return@withTimeoutOrNull true
                }
                withTimeoutOrNull(400L) {
                    vpnValidatedFlow.first { it }
                }
                if (isVpnNetworkValidatedNow() || vpnValidatedFlow.value) {
                    return@withTimeoutOrNull true
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true
        val elapsed = (nowElapsedMs() - startedAt).coerceAtLeast(0L)
        if (validated) {
            LogRepository.i("TunPath", "Post-restart check: VPN gained NET_CAPABILITY_VALIDATED in ${elapsed}ms")
        } else {
            LogRepository.w("TunPath", "Post-restart check: VPN failed to gain NET_CAPABILITY_VALIDATED within ${timeoutMs}ms")
        }
        return validated
    }

    private fun updateVpnNetworkState(network: Network, present: Boolean, validated: Boolean) {
        val handle = runCatching { network.networkHandle }.getOrNull() ?: return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val physValidated = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
        val now = nowElapsedMs()
        synchronized(vpnStateLock) {
            if (present) {
                activeVpnValidatedByHandle[handle] = validated
            } else {
                activeVpnValidatedByHandle.remove(handle)
            }
            val anyVpnPresent = activeVpnValidatedByHandle.isNotEmpty()
            val anyVpnValidated = activeVpnValidatedByHandle.values.any { it }
            vpnValidatedFlow.value = anyVpnValidated
            tracker.evaluateOsSignal(
                nowElapsedMs = now,
                vpnNetworkPresent = anyVpnPresent,
                vpnValidated = anyVpnValidated,
                physicalValidated = physValidated
            )
        }
    }

    suspend fun probe(
        settings: AppSettings,
        clashPort: Int?,
        clashSecret: String?,
        socksPort: Int,
        auth: SessionProxyAuth?,
        socksHealthyHint: Boolean? = null
    ): TunPathVerdict = withContext(Dispatchers.IO) {
        NovaTrace.section("Nova:TunPathProbe") {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val physValidated = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)

            // Fallback read from ConnectivityManager in case callback missed an existing VPN network
            if (cm != null) {
                val vpnNets = cm.allNetworks.mapNotNull { net ->
                    val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        runCatching { net.networkHandle }.getOrNull()?.let { handle ->
                            handle to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        }
                    } else null
                }
                synchronized(vpnStateLock) {
                    if (vpnNets.isNotEmpty()) {
                        activeVpnValidatedByHandle.clear()
                        vpnNets.forEach { (h, v) -> activeVpnValidatedByHandle[h] = v }
                    }
                }
            }

            val flowSnap = healthSampler.sampleFlowSnapshot(clashPort, clashSecret)
            val elapsed = nowElapsedMs()
            val wall = nowWallMs()
            val (osBad, flowBad) = synchronized(vpnStateLock) {
                val anyVpnPresent = activeVpnValidatedByHandle.isNotEmpty()
                val anyVpnValidated = activeVpnValidatedByHandle.values.any { it }
                val os = tracker.evaluateOsSignal(
                    nowElapsedMs = elapsed,
                    vpnNetworkPresent = anyVpnPresent,
                    vpnValidated = anyVpnValidated,
                    physicalValidated = physValidated
                )
                val flow = tracker.evaluateLibboxFlowSignal(
                    nowElapsedMs = elapsed,
                    nowWallMs = wall,
                    snapshot = flowSnap
                )
                os to flow
            }

            val selfExcluded = SplitTunnelPlanner.isSelfExcluded(context.packageName, settings)
            val directFailed: Boolean? = if (!selfExcluded) {
                !runDirectTunProbe()
            } else {
                null
            }

            // Only run SOCKS probe if we don't already have a fresh healthy hint AND bad votes >= 2 (or direct check might need it)
            val preliminaryBadVotes =
                (if (osBad) 1 else 0) +
                    (if (flowBad) 1 else 0) +
                    (if (directFailed == true) 1 else 0)

            val socksHealthy = when {
                socksHealthyHint != null -> socksHealthyHint
                preliminaryBadVotes >= 2 -> {
                    diagnosticsEngine.verifyRealHttpsConnectivity(
                        socksPort = socksPort,
                        auth = auth,
                        timeoutMs = 5_000L
                    ).isSuccess
                }
                else -> true
            }

            val verdict = TunPathSignalTracker.evaluateVotes(
                TunPathVoteInput(
                    osVpnUnvalidatedBroken = osBad,
                    libboxFlowsBroken = flowBad,
                    directProbeFailed = directFailed,
                    socksHealthy = socksHealthy
                )
            )
            if (verdict.isDeadTunnel) {
                lastLoggedDebugVerdict = verdict.reason
                LogRepository.w("TunPath", "Probe result: ${verdict.reason}")
            } else if (verdict.reason != lastLoggedDebugVerdict) {
                lastLoggedDebugVerdict = verdict.reason
                LogRepository.d("TunPath", "Probe result: ${verdict.reason}")
            }
            verdict
        }
    }

    private fun runDirectTunProbe(): Boolean {
        val urls = DiagnosticsEngine.DEFAULT_HTTPS_PROBE_URLS.take(2)
        for (url in urls) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Connection", "close")
                    .build()
                directNoProxyClient.newCall(req).execute().use { resp ->
                    resp.code in 200..399
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    companion object {
        private const val DIRECT_PROBE_TIMEOUT_MS = 6_000L
        const val POST_RESTART_VALIDATED_TIMEOUT_MS = 15_000L
    }
}
