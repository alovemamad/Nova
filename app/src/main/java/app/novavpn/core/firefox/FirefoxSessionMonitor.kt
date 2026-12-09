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
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class FirefoxStuckAction {
    OK,
    RESTART_CHAIN_ONCE,
    STOP_WITH_ERROR
}

/**
 * Pure state machine detecting a stuck Firefox VPN session after readiness:
 * - Triggers if `/status` reports a blank `exitCountry` for >= 60 s after ready, OR
 * - Triggers if 3 consecutive `https://cp.cloudflare.com/generate_204` probes through Firefox SOCKS5 fail.
 * Allows at most 1 automatic chain restart; a second stuck event stops cleanly with a Persian error.
 */
class FirefoxStuckDetector(
    private val blankExitCountryLimitMs: Long = BLANK_EXIT_COUNTRY_LIMIT_MS,
    private val maxConsecutiveProbeFailures: Int = MAX_CONSECUTIVE_PROBE_FAILURES,
    private val maxAutoRestarts: Int = 1,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private var readyAtMs: Long = 0L
    private var blankExitSinceMs: Long? = null
    private var consecutiveProbeFailures: Int = 0
    var autoRestartCount: Int = 0
        private set

    fun onSessionReady() {
        val now = nowMs()
        readyAtMs = now
        blankExitSinceMs = null
        consecutiveProbeFailures = 0
    }

    fun resetAll() {
        readyAtMs = 0L
        blankExitSinceMs = null
        consecutiveProbeFailures = 0
        autoRestartCount = 0
    }

    fun onStatusPoll(exitCountry: String): FirefoxStuckAction {
        val now = nowMs()
        if (readyAtMs <= 0L) readyAtMs = now
        if (exitCountry.isNotBlank()) {
            blankExitSinceMs = null
            return FirefoxStuckAction.OK
        }
        val firstBlank = blankExitSinceMs ?: now.also { blankExitSinceMs = it }
        if ((now - firstBlank) >= blankExitCountryLimitMs) {
            LogRepository.w(
                "FirefoxStuck",
                "exitCountry stayed blank for ${(now - firstBlank) / 1000}s after ready"
            )
            return triggerRecoveryOrFail()
        }
        return FirefoxStuckAction.OK
    }

    fun onProbeResult(success: Boolean): FirefoxStuckAction {
        if (success) {
            consecutiveProbeFailures = 0
            return FirefoxStuckAction.OK
        }
        consecutiveProbeFailures++
        if (consecutiveProbeFailures >= maxConsecutiveProbeFailures) {
            LogRepository.w(
                "FirefoxStuck",
                "$consecutiveProbeFailures consecutive generate_204 probes failed over Firefox SOCKS5"
            )
            return triggerRecoveryOrFail()
        }
        return FirefoxStuckAction.OK
    }

    private fun triggerRecoveryOrFail(): FirefoxStuckAction {
        return if (autoRestartCount < maxAutoRestarts) {
            autoRestartCount++
            blankExitSinceMs = null
            consecutiveProbeFailures = 0
            FirefoxStuckAction.RESTART_CHAIN_ONCE
        } else {
            FirefoxStuckAction.STOP_WITH_ERROR
        }
    }

    companion object {
        const val BLANK_EXIT_COUNTRY_LIMIT_MS = 60_000L
        const val MAX_CONSECUTIVE_PROBE_FAILURES = 3
        const val CLOUDFLARE_204_URL = "https://cp.cloudflare.com/generate_204"

        suspend fun probeCloudflare204(
            diagnostics: DiagnosticsEngine,
            socksPort: Int,
            timeoutMs: Long = 6_000L
        ): Result<Int> = diagnostics.verifyRealHttpsConnectivity(
            socksPort = socksPort,
            auth = null,
            timeoutMs = timeoutMs,
            probeUrls = listOf(CLOUDFLARE_204_URL)
        )
    }
}

/**
 * Registers a physical (non-VPN) network change monitor with a 2 s debounce for standalone Firefox
 * proxy sessions (where [NovaVpnService] isn't running). Uses `registerBestMatchingNetworkCallback`
 * on API 31+ with fallback to `registerDefaultNetworkCallback` on API 26–30.
 */
class FirefoxPhysicalNetworkObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 2_000L,
    private val onPhysicalNetworkChanged: suspend () -> Unit
) {
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var debounceJob: Job? = null
    @Volatile
    private var lastNetworkKey: String? = null

    fun start() {
        stop()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        lastNetworkKey = ConnectivityHelper.currentNetworkKey(context)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                scheduleCheck()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                scheduleCheck()
            }

            override fun onLost(network: Network) {
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                scheduleCheck()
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
            val currentKey = ConnectivityHelper.currentNetworkKey(context)
            val hasNet = context.getSystemService(ConnectivityManager::class.java)
                ?.let { ConnectivityHelper.underlyingNetworkCapabilities(it) != null } ?: false
            if (hasNet && lastNetworkKey != null && currentKey != lastNetworkKey) {
                LogRepository.i("FirefoxNet", "Physical network changed ($lastNetworkKey -> $currentKey); triggering Firefox reconnect")
                lastNetworkKey = currentKey
                onPhysicalNetworkChanged()
            } else if (hasNet) {
                lastNetworkKey = currentKey
            }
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
