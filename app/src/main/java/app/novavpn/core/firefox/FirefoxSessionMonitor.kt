package app.novavpn.core.firefox

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.reconnect.NetworkLinkTracker
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

sealed class FirefoxStuckAction {
    data object OK : FirefoxStuckAction()
    data object RESTART_CHAIN_ONCE : FirefoxStuckAction()
    data object RESTART_CHAIN_FRESH : FirefoxStuckAction()
    data object RESTART_CHAIN_ROTATE : FirefoxStuckAction()
    data object BACKOFF_WAIT : FirefoxStuckAction()
    data object SOFT_ERROR_AFTER_LONG_FAILURE : FirefoxStuckAction()
    data class STOP_PERMANENT(val reason: String) : FirefoxStuckAction()
}

/**
 * Pure state machine detecting stuck or failing Firefox VPN sessions:
 * - Permanent errors (x509 / certificate / sign-in) stop immediately with STOP_PERMANENT.
 * - While offline (`!isNetworkValidated` / `NET 0`), pauses failure timing & probe counters.
 * - Escalating soft recovery: `/retry` (`RESTART_CHAIN_ONCE`) -> `/proxy/restart` (`RESTART_CHAIN_FRESH`)
 *   -> rotate/chain (`RESTART_CHAIN_ROTATE`) using backoff `10s -> 30s -> 60s` (capped at 60s).
 * - Resets counters after >= 3 minutes (`180_000ms`) of sustained health / RX traffic.
 * - After >= 10 minutes (`600_000ms`) of continuous validated-network failure, emits
 *   `SOFT_ERROR_AFTER_LONG_FAILURE` so UI notifies the user softly WITHOUT dropping the VPN.
 */
class FirefoxStuckDetector(
    private val healthyResetMs: Long = 180_000L,
    private val cooldownMs: Long = 10_000L,
    private val maxConsecutiveProbeFailures: Int = 4,
    private val probeIntervalMinMs: Long = 10_000L,
    private val longFailureDurationMs: Long = 600_000L,
    private val backoffScheduleMs: List<Long> = DEFAULT_BACKOFF_SCHEDULE_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private var readyAtMs: Long = 0L
    private var lastHealthyAtMs: Long = 0L
    private var lastRecoveryAtMs: Long = 0L
    private var consecutiveProbeFailures: Int = 0
    private var lastProbeAtMs: Long = 0L
    private var lastValidatedFailAtMs: Long = 0L
    private var accumulatedFailMs: Long = 0L
    private var softErrorEmittedAtMs: Long = 0L

    var autoRestartCount: Int = 0
        private set

    fun onSessionReady() {
        val now = nowMs()
        readyAtMs = now
        lastHealthyAtMs = now
        lastRecoveryAtMs = 0L
        consecutiveProbeFailures = 0
        autoRestartCount = 0
        lastProbeAtMs = 0L
        lastValidatedFailAtMs = 0L
        accumulatedFailMs = 0L
        softErrorEmittedAtMs = 0L
    }

    fun resetAll() {
        readyAtMs = 0L
        lastHealthyAtMs = 0L
        lastRecoveryAtMs = 0L
        consecutiveProbeFailures = 0
        autoRestartCount = 0
        lastProbeAtMs = 0L
        lastValidatedFailAtMs = 0L
        accumulatedFailMs = 0L
        softErrorEmittedAtMs = 0L
    }

    private fun requiredCooldownAfterAttempt(attemptCountBeforeWait: Int): Long {
        if (attemptCountBeforeWait <= 0) return 0L
        val idx = (attemptCountBeforeWait - 1).coerceIn(0, backoffScheduleMs.lastIndex)
        val sched = backoffScheduleMs.getOrElse(idx) { 60_000L }
        return if (idx == 0) minOf(cooldownMs, sched).takeIf { cooldownMs != 10_000L } ?: sched else maxOf(cooldownMs, sched)
    }

    private fun pauseFailureWindow(@Suppress("UNUSED_PARAMETER") now: Long) {
        lastValidatedFailAtMs = 0L
    }

    private fun currentContinuousFailMs(now: Long): Long {
        if (lastValidatedFailAtMs > 0L) {
            accumulatedFailMs += (now - lastValidatedFailAtMs).coerceAtLeast(0L)
        }
        lastValidatedFailAtMs = now
        return accumulatedFailMs
    }

    private fun resetFailureTracking() {
        lastValidatedFailAtMs = 0L
        accumulatedFailMs = 0L
        softErrorEmittedAtMs = 0L
    }

    fun evaluatePoll(
        exitCountry: String,
        isNetworkValidated: Boolean,
        rxGrew: Boolean,
        coreErrorReason: String? = null,
        activeRoute: app.novavpn.domain.model.RouteChain = app.novavpn.domain.model.RouteChain.FIREFOX,
        hasFxcoreUpstream: Boolean = true
    ): FirefoxStuckAction {
        if (!shouldMonitor(activeRoute, hasFxcoreUpstream)) {
            return FirefoxStuckAction.OK
        }
        val now = nowMs()
        if (readyAtMs <= 0L) readyAtMs = now

        if (!coreErrorReason.isNullOrBlank() && isPermanentError(coreErrorReason)) {
            LogRepository.w("FirefoxStuck", "Permanent error detected: $coreErrorReason")
            return FirefoxStuckAction.STOP_PERMANENT(coreErrorReason)
        }

        if (!isNetworkValidated) {
            pauseFailureWindow(now)
            return FirefoxStuckAction.OK
        }

        if (exitCountry.isNotBlank() || rxGrew) {
            val startHealthy = if (lastHealthyAtMs > 0L) lastHealthyAtMs else readyAtMs.also { lastHealthyAtMs = it }
            resetFailureTracking()
            if ((now - startHealthy) >= healthyResetMs) {
                if (autoRestartCount > 0 || consecutiveProbeFailures > 0) {
                    LogRepository.i("FirefoxStuck", "Healthy streak >= 3m achieved; resetting autoRestartCount=0")
                    autoRestartCount = 0
                    consecutiveProbeFailures = 0
                }
            }
            return FirefoxStuckAction.OK
        } else {
            lastHealthyAtMs = 0L
        }

        val continuousFailMs = currentContinuousFailMs(now)
        val requiredCooldown = requiredCooldownAfterAttempt(autoRestartCount)
        if (lastRecoveryAtMs > 0L && (now - lastRecoveryAtMs) < requiredCooldown) {
            if (continuousFailMs >= longFailureDurationMs &&
                (softErrorEmittedAtMs == 0L || (now - softErrorEmittedAtMs) >= longFailureDurationMs)
            ) {
                softErrorEmittedAtMs = now
                LogRepository.w("FirefoxStuck", "Validated failure persisted >= 10m; emitting soft notice without stopping")
                return FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
            }
            return FirefoxStuckAction.BACKOFF_WAIT
        }

        if (continuousFailMs >= longFailureDurationMs &&
            (softErrorEmittedAtMs == 0L || (now - softErrorEmittedAtMs) >= longFailureDurationMs)
        ) {
            softErrorEmittedAtMs = now
            lastRecoveryAtMs = now
            LogRepository.w("FirefoxStuck", "Validated failure persisted >= 10m; emitting soft notice without stopping")
            return FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
        }

        lastRecoveryAtMs = now
        autoRestartCount++
        LogRepository.w("FirefoxStuck", "Triggering recovery action #$autoRestartCount (blank_exit_or_stall)")

        return when (autoRestartCount) {
            1 -> FirefoxStuckAction.RESTART_CHAIN_ONCE
            2 -> FirefoxStuckAction.RESTART_CHAIN_FRESH
            else -> FirefoxStuckAction.RESTART_CHAIN_ROTATE
        }
    }

    fun onMultiProbeResult(
        allProbesFailed: Boolean,
        rxGrew: Boolean,
        isNetworkValidated: Boolean,
        coreErrorReason: String? = null,
        activeRoute: app.novavpn.domain.model.RouteChain = app.novavpn.domain.model.RouteChain.FIREFOX,
        hasFxcoreUpstream: Boolean = true
    ): FirefoxStuckAction {
        if (!shouldMonitor(activeRoute, hasFxcoreUpstream)) {
            return FirefoxStuckAction.OK
        }
        val now = nowMs()
        if (!coreErrorReason.isNullOrBlank() && isPermanentError(coreErrorReason)) {
            return FirefoxStuckAction.STOP_PERMANENT(coreErrorReason)
        }

        if (!isNetworkValidated) {
            pauseFailureWindow(now)
            return FirefoxStuckAction.OK
        }

        if (rxGrew || !allProbesFailed) {
            consecutiveProbeFailures = 0
            resetFailureTracking()
            val startHealthy = if (lastHealthyAtMs > 0L) lastHealthyAtMs else now.also { lastHealthyAtMs = it }
            if ((now - startHealthy) >= healthyResetMs && autoRestartCount > 0) {
                LogRepository.i("FirefoxStuck", "Healthy multi-probe streak >= 3m achieved; resetting autoRestartCount=0")
                autoRestartCount = 0
            }
            return FirefoxStuckAction.OK
        }

        lastHealthyAtMs = 0L
        val continuousFailMs = currentContinuousFailMs(now)

        if (lastProbeAtMs > 0L && (now - lastProbeAtMs) < probeIntervalMinMs) {
            return FirefoxStuckAction.OK
        }
        lastProbeAtMs = now
        consecutiveProbeFailures++

        if (consecutiveProbeFailures >= maxConsecutiveProbeFailures) {
            val requiredCooldown = requiredCooldownAfterAttempt(autoRestartCount)
            if (lastRecoveryAtMs > 0L && (now - lastRecoveryAtMs) < requiredCooldown) {
                if (continuousFailMs >= longFailureDurationMs &&
                    (softErrorEmittedAtMs == 0L || (now - softErrorEmittedAtMs) >= longFailureDurationMs)
                ) {
                    softErrorEmittedAtMs = now
                    LogRepository.w("FirefoxStuck", "Multi-probe validated failure persisted >= 10m; emitting soft notice")
                    return FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
                }
                return FirefoxStuckAction.BACKOFF_WAIT
            }
            if (continuousFailMs >= longFailureDurationMs &&
                (softErrorEmittedAtMs == 0L || (now - softErrorEmittedAtMs) >= longFailureDurationMs)
            ) {
                softErrorEmittedAtMs = now
                lastRecoveryAtMs = now
                consecutiveProbeFailures = 0
                LogRepository.w("FirefoxStuck", "Multi-probe validated failure persisted >= 10m; emitting soft notice")
                return FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
            }
            lastRecoveryAtMs = now
            autoRestartCount++
            consecutiveProbeFailures = 0
            LogRepository.w("FirefoxStuck", "$maxConsecutiveProbeFailures consecutive multi-probe failures; attempt #$autoRestartCount")
            return when (autoRestartCount) {
                1 -> FirefoxStuckAction.RESTART_CHAIN_ONCE
                2 -> FirefoxStuckAction.RESTART_CHAIN_FRESH
                else -> FirefoxStuckAction.RESTART_CHAIN_ROTATE
            }
        }

        return FirefoxStuckAction.OK
    }

    private fun isPermanentError(reason: String): Boolean {
        val low = reason.lowercase()
        return low.contains("x509") ||
            low.contains("certificate") ||
            low.contains("auth") ||
            low.contains("sign-in-required") ||
            low.contains("quota") ||
            low.contains("account-disabled")
    }

    companion object {
        val DEFAULT_BACKOFF_SCHEDULE_MS = listOf(10_000L, 30_000L, 60_000L)

        /**
         * Strictly limits Firefox stuck-watchdog recovery to active FIREFOX / AETHER_FIREFOX
         * tunnel sessions backed by fxcore upstream.
         */
        fun shouldMonitor(
            activeRoute: app.novavpn.domain.model.RouteChain,
            hasFxcoreUpstream: Boolean
        ): Boolean =
            app.novavpn.domain.model.RouteChain.isFirefoxRoute(activeRoute) && hasFxcoreUpstream

        val PROBE_URLS = listOf(
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204",
            "https://connectivitycheck.gstatic.com/generate_204"
        )

        suspend fun probeMultiSource(
            diagnostics: DiagnosticsEngine,
            socksPort: Int,
            timeoutMs: Long = 6_000L
        ): Boolean {
            for (url in PROBE_URLS) {
                val res = diagnostics.verifyRealHttpsConnectivity(
                    socksPort = socksPort,
                    auth = null,
                    timeoutMs = timeoutMs,
                    probeUrls = listOf(url)
                )
                if (res.isSuccess && (res.getOrDefault(-1) in 200..299)) {
                    return true
                }
            }
            return false
        }
    }
}

/**
 * Monitors the active non-VPN physical link for Firefox sessions:
 * - Emits `NET 0` to `fxcore` stdin when the physical link drops or is suspended/unvalidated.
 * - Emits `NET 1` to `fxcore` stdin when the link recovers or switches, then invokes
 *   [onPhysicalNetworkChanged] after [debounceMs] (at least 1 second).
 */
class FirefoxPhysicalNetworkObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 2_000L,
    private val onLinkDown: ((String) -> Unit)? = null,
    private val onLinkRecovered: (suspend (Long, String) -> Unit)? = null,
    private val onPhysicalNetworkChanged: suspend () -> Unit
) {
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var debounceJob: Job? = null
    private var linkDownDebounceJob: Job? = null
    private val linkTracker = NetworkLinkTracker(nowMs = { SystemClock.elapsedRealtime() })
    private val knownVpnHandles = ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var lastHealthyHandle: Long? = null

    fun start() {
        stop()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        ConnectivityHelper.underlyingNetwork(cm)?.let { net ->
            lastHealthyHandle = runCatching { net.networkHandle }.getOrNull()
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    if (handle != null) knownVpnHandles.add(handle)
                    return
                }
                if (ConnectivityHelper.isVpnNetwork(cm, network) || caps == null) return
                handleCaps(cm, network, caps)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    if (handle != null) knownVpnHandles.add(handle)
                    return
                }
                if (handle != null) knownVpnHandles.remove(handle)
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                handleCaps(cm, network, caps)
            }

            override fun onLost(network: Network) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                if (handle != null && knownVpnHandles.remove(handle)) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                linkDownDebounceJob?.cancel()
                linkDownDebounceJob = null
                val ev = linkTracker.onLost(handle)
                if (ev is NetworkLinkTracker.Event.LinkDown) {
                    notifyLinkDown(ev.reason)
                }
            }
        }
        callback = cb
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerBestMatchingNetworkCallback(req, cb, android.os.Handler(android.os.Looper.getMainLooper()))
            } else {
                cm.registerDefaultNetworkCallback(cb)
            }
        }.onFailure {
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
    }

    private fun handleCaps(cm: ConnectivityManager, network: Network, caps: NetworkCapabilities) {
        val handle = runCatching { network.networkHandle }.getOrNull()
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val notSuspended = ConnectivityHelper.isNotSuspended(caps)
        val ev = linkTracker.onCapabilities(handle, validated, notSuspended)
        if (!validated || !notSuspended) {
            if (!linkTracker.isCurrentlyDown && linkDownDebounceJob?.isActive != true) {
                linkDownDebounceJob = scope.launch {
                    delay(1_600L)
                    val latestCaps = cm.getNetworkCapabilities(network) ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
                    if (latestCaps == null) {
                        val lostEv = linkTracker.onLost(handle)
                        if (lostEv is NetworkLinkTracker.Event.LinkDown) {
                            notifyLinkDown(lostEv.reason)
                        }
                    } else if (!latestCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        val latestEv = linkTracker.onCapabilities(
                            handle,
                            latestCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                            ConnectivityHelper.isNotSuspended(latestCaps)
                        )
                        if (latestEv is NetworkLinkTracker.Event.LinkDown) {
                            notifyLinkDown(latestEv.reason)
                        }
                    }
                }
            }
        } else {
            linkDownDebounceJob?.cancel()
            linkDownDebounceJob = null
        }

        when (ev) {
            is NetworkLinkTracker.Event.LinkDown -> notifyLinkDown(ev.reason)
            is NetworkLinkTracker.Event.LinkRecovered -> {
                lastHealthyHandle = handle ?: lastHealthyHandle
                LogRepository.i("NetEvent", "FirefoxPhysicalNetworkObserver: LinkRecovered(downForMs=${ev.downForMs}, reason=${ev.reason})")
                Fx.session?.sendControl("NET 1")
                scope.launch { onLinkRecovered?.invoke(ev.downForMs, ev.reason) }
                scheduleCheck()
            }
            is NetworkLinkTracker.Event.None -> {
                val prev = lastHealthyHandle
                if (validated && notSuspended && handle != null) {
                    lastHealthyHandle = handle
                    if (prev != null && prev != handle) {
                        LogRepository.i("NetEvent", "FirefoxPhysicalNetworkObserver: handle switched $prev -> $handle")
                        Fx.session?.sendControl("NET 1")
                        scheduleCheck()
                    }
                }
            }
        }
    }

    private fun notifyLinkDown(reason: String) {
        LogRepository.w("NetEvent", "FirefoxPhysicalNetworkObserver: LinkDown($reason)")
        Fx.session?.sendControl("NET 0")
        onLinkDown?.invoke(reason)
    }

    private fun scheduleCheck() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(maxOf(1_000L, debounceMs))
            onPhysicalNetworkChanged()
        }
    }

    fun stop() {
        debounceJob?.cancel()
        debounceJob = null
        linkDownDebounceJob?.cancel()
        linkDownDebounceJob = null
        knownVpnHandles.clear()
        lastHealthyHandle = null
        linkTracker.reset()
        val cb = callback ?: return
        callback = null
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
    }
}
