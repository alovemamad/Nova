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
 * Pure state machine detecting stuck or failing Firefox VPN sessions with infinite step-up backoff:
 * - Permanent errors (x509 / certificate / sign-in) stop immediately with STOP_PERMANENT.
 * - Transient stuck events use stair-step recovery: RESTART_CHAIN_ONCE -> RESTART_CHAIN_FRESH -> RESTART_CHAIN_ROTATE -> exponential backoff up to 5 min.
 * - Healthy reset: if healthy/rx-growing for >= 3 minutes (180_000ms), autoRestartCount and backoff reset to initial.
 * - Cooldown of 20s between recovery actions.
 */
class FirefoxStuckDetector(
    private val healthyResetMs: Long = 180_000L,
    private val cooldownMs: Long = 20_000L,
    private val maxConsecutiveProbeFailures: Int = 4,
    private val probeIntervalMinMs: Long = 10_000L,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private var readyAtMs: Long = 0L
    private var lastHealthyAtMs: Long = 0L
    private var lastRecoveryAtMs: Long = 0L
    private var consecutiveProbeFailures: Int = 0
    private var lastProbeAtMs: Long = 0L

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
    }

    fun resetAll() {
        readyAtMs = 0L
        lastHealthyAtMs = 0L
        lastRecoveryAtMs = 0L
        consecutiveProbeFailures = 0
        autoRestartCount = 0
        lastProbeAtMs = 0L
    }

    fun evaluatePoll(
        exitCountry: String,
        isNetworkValidated: Boolean,
        rxGrew: Boolean,
        coreErrorReason: String? = null
    ): FirefoxStuckAction {
        val now = nowMs()
        if (readyAtMs <= 0L) readyAtMs = now

        if (!coreErrorReason.isNullOrBlank()) {
            if (isPermanentError(coreErrorReason)) {
                LogRepository.w("FirefoxStuck", "Permanent error detected: $coreErrorReason")
                return FirefoxStuckAction.STOP_PERMANENT(coreErrorReason)
            }
        }

        if (exitCountry.isNotBlank() || rxGrew) {
            val startHealthy = if (lastHealthyAtMs > 0L) lastHealthyAtMs else readyAtMs.also { lastHealthyAtMs = it }
            if ((now - startHealthy) >= healthyResetMs) {
                if (autoRestartCount > 0) {
                    LogRepository.i("FirefoxStuck", "Healthy streak >= 3m achieved; resetting autoRestartCount=0")
                    autoRestartCount = 0
                    consecutiveProbeFailures = 0
                }
            }
            return FirefoxStuckAction.OK
        } else {
            lastHealthyAtMs = 0L
        }

        if (!isNetworkValidated) {
            return FirefoxStuckAction.OK
        }

        if (lastRecoveryAtMs > 0L && (now - lastRecoveryAtMs) < cooldownMs) {
            LogRepository.i("FirefoxStuck", "Cooldown active (${(cooldownMs - (now - lastRecoveryAtMs)) / 1000}s remaining); skipping stuck action")
            return FirefoxStuckAction.BACKOFF_WAIT
        }

        lastRecoveryAtMs = now
        autoRestartCount++
        LogRepository.w("FirefoxStuck", "Triggering recovery action #$autoRestartCount (blank_exit_or_stall)")

        return when (autoRestartCount) {
            1 -> FirefoxStuckAction.RESTART_CHAIN_ONCE
            2 -> FirefoxStuckAction.RESTART_CHAIN_FRESH
            3 -> FirefoxStuckAction.RESTART_CHAIN_ROTATE
            else -> {
                if (autoRestartCount >= 10) {
                    FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
                } else {
                    FirefoxStuckAction.BACKOFF_WAIT
                }
            }
        }
    }

    fun onMultiProbeResult(
        allProbesFailed: Boolean,
        rxGrew: Boolean,
        isNetworkValidated: Boolean,
        coreErrorReason: String? = null
    ): FirefoxStuckAction {
        val now = nowMs()
        if (!coreErrorReason.isNullOrBlank() && isPermanentError(coreErrorReason)) {
            return FirefoxStuckAction.STOP_PERMANENT(coreErrorReason)
        }

        if (!isNetworkValidated) {
            return FirefoxStuckAction.OK
        }

        if (rxGrew || !allProbesFailed) {
            consecutiveProbeFailures = 0
            lastHealthyAtMs = now
            return FirefoxStuckAction.OK
        }

        if (lastProbeAtMs > 0L && (now - lastProbeAtMs) < probeIntervalMinMs) {
            return FirefoxStuckAction.OK
        }
        lastProbeAtMs = now
        consecutiveProbeFailures++

        if (consecutiveProbeFailures >= maxConsecutiveProbeFailures) {
            if (lastRecoveryAtMs > 0L && (now - lastRecoveryAtMs) < cooldownMs) {
                return FirefoxStuckAction.BACKOFF_WAIT
            }
            lastRecoveryAtMs = now
            autoRestartCount++
            consecutiveProbeFailures = 0
            LogRepository.w("FirefoxStuck", "$maxConsecutiveProbeFailures consecutive multi-probe failures; attempt #$autoRestartCount")
            return when (autoRestartCount) {
                1 -> FirefoxStuckAction.RESTART_CHAIN_ONCE
                2 -> FirefoxStuckAction.RESTART_CHAIN_FRESH
                3 -> FirefoxStuckAction.RESTART_CHAIN_ROTATE
                else -> {
                    if (autoRestartCount >= 10) {
                        FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE
                    } else {
                        FirefoxStuckAction.BACKOFF_WAIT
                    }
                }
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
 * Registers a physical network change monitor with NetworkLinkTracker and a 2s debounce
 * for standalone Firefox proxy sessions.
 */
class FirefoxPhysicalNetworkObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 2_000L,
    private val onPhysicalNetworkChanged: suspend () -> Unit
) {
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var debounceJob: Job? = null
    private val linkTracker = NetworkLinkTracker()

    fun start() {
        stop()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                val caps = cm.getNetworkCapabilities(network) ?: return
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val notSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED).not()
                } else true
                val ev = linkTracker.onCapabilities(network.networkHandle, validated, notSuspended)
                if (ev is NetworkLinkTracker.Event.LinkRecovered) {
                    LogRepository.i("NetEvent", "FirefoxPhysicalNetworkObserver: LinkRecovered (${ev.reason}); triggering reconnect")
                    scheduleCheck()
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val notSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED).not()
                } else true
                val ev = linkTracker.onCapabilities(network.networkHandle, validated, notSuspended)
                if (ev is NetworkLinkTracker.Event.LinkRecovered) {
                    LogRepository.i("NetEvent", "FirefoxPhysicalNetworkObserver: LinkRecovered capabilities (${ev.reason}); triggering reconnect")
                    scheduleCheck()
                }
            }

            override fun onLost(network: Network) {
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                linkTracker.onLost(network.networkHandle)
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

    private fun scheduleCheck() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(debounceMs)
            onPhysicalNetworkChanged()
        }
    }

    fun stop() {
        debounceJob?.cancel()
        debounceJob = null
        val cb = callback ?: return
        callback = null
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
    }
}
