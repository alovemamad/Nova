package app.novavpn.service

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class NetworkTransportKind {
    WIFI,
    CELLULAR,
    ETHERNET,
    OTHER,
    NONE
}

/**
 * Snapshot of the active non-VPN physical network identity used to prevent spurious
 * network-callback registration / capability-refresh / brief-flap events from killing
 * a paused core session.
 */
data class PhysicalNetworkSnapshot(
    val networkHandle: Long?,
    val transport: NetworkTransportKind,
    val interfaceName: String?
) {
    val isPresent: Boolean
        get() = transport != NetworkTransportKind.NONE &&
            (networkHandle != null || !interfaceName.isNullOrBlank())

    fun hasSameIdentity(other: PhysicalNetworkSnapshot): Boolean {
        if (!isPresent || !other.isPresent) {
            return !isPresent && !other.isPresent
        }
        if (networkHandle != null && other.networkHandle != null && networkHandle != other.networkHandle) {
            return false
        }
        if (transport != other.transport) return false
        if (!interfaceName.isNullOrBlank() &&
            !other.interfaceName.isNullOrBlank() &&
            interfaceName != other.interfaceName
        ) {
            return false
        }
        return true
    }

    companion object {
        val NONE = PhysicalNetworkSnapshot(
            networkHandle = null,
            transport = NetworkTransportKind.NONE,
            interfaceName = null
        )
    }
}

enum class PausedNetworkAction {
    KEEP,
    SCHEDULE_STOP_DEBOUNCE
}

object PausedNetworkPolicy {
    const val NETWORK_CHANGE_DEBOUNCE_MS = 2_000L

    fun evaluate(
        baseline: PhysicalNetworkSnapshot?,
        currentDefault: PhysicalNetworkSnapshot,
        isInitialOnAvailable: Boolean = false
    ): PausedNetworkAction {
        if (isInitialOnAvailable) return PausedNetworkAction.KEEP
        if (baseline == null) {
            return if (currentDefault.isPresent) {
                PausedNetworkAction.KEEP
            } else {
                PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE
            }
        }
        return if (baseline.hasSameIdentity(currentDefault)) {
            PausedNetworkAction.KEEP
        } else {
            PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE
        }
    }

    fun capturePhysicalNetworkSnapshot(cm: ConnectivityManager?): PhysicalNetworkSnapshot {
        if (cm == null) return PhysicalNetworkSnapshot.NONE

        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val chosenNetwork = if (active != null &&
            activeCaps != null &&
            !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            active
        } else {
            @Suppress("DEPRECATION")
            cm.allNetworks
                .asSequence()
                .mapNotNull { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
                    net to caps
                }
                .sortedByDescending { (_, caps) ->
                    when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                        else -> 0
                    }
                }
                .firstOrNull()
                ?.first
        } ?: return PhysicalNetworkSnapshot.NONE

        val caps = cm.getNetworkCapabilities(chosenNetwork) ?: return PhysicalNetworkSnapshot.NONE
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransportKind.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportKind.CELLULAR
            else -> NetworkTransportKind.OTHER
        }
        val ifName = runCatching { cm.getLinkProperties(chosenNetwork)?.interfaceName }.getOrNull()
        val handle = runCatching { chosenNetwork.networkHandle }.getOrNull()
        return PhysicalNetworkSnapshot(
            networkHandle = handle,
            transport = transport,
            interfaceName = ifName
        )
    }
}

/**
 * Coordinates pause-time network-change debouncing:
 * - Captures a baseline snapshot at callback registration and when pause starts.
 * - Ignores the initial `onAvailable` delivered immediately upon callback registration.
 * - Cancels any pending stop if the default physical network flaps back within [debounceMs].
 * - Triggers [onConfirmedNetworkChange] only when the default network's identity genuinely
 *   differs from [baselineSnapshot] and stays different for at least [debounceMs].
 */
class PausedNetworkMonitorController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = PausedNetworkPolicy.NETWORK_CHANGE_DEBOUNCE_MS,
    private val snapshotProvider: () -> PhysicalNetworkSnapshot,
    private val onConfirmedNetworkChange: (reason: String) -> Unit
) {
    private val lock = Any()

    @Volatile
    private var baselineSnapshot: PhysicalNetworkSnapshot? = null

    @Volatile
    private var awaitingInitialOnAvailable: Boolean = false

    private var debounceJob: Job? = null

    fun onCallbackRegistered(initialSnapshot: PhysicalNetworkSnapshot = snapshotProvider()) {
        synchronized(lock) {
            awaitingInitialOnAvailable = true
            if (baselineSnapshot == null) {
                baselineSnapshot = initialSnapshot
            }
        }
    }

    fun onPauseStarted(pauseBaseline: PhysicalNetworkSnapshot = snapshotProvider()) {
        synchronized(lock) {
            baselineSnapshot = pauseBaseline
            debounceJob?.cancel()
            debounceJob = null
        }
    }

    fun onResumedOrStopped() {
        synchronized(lock) {
            baselineSnapshot = null
            debounceJob?.cancel()
            debounceJob = null
        }
    }

    fun onNetworkEvent(
        eventLabel: String,
        isOnAvailable: Boolean,
        isPaused: Boolean
    ): PausedNetworkAction {
        val currentSnapshot = snapshotProvider()
        var shouldLaunchDebounce = false
        val decision: PausedNetworkAction

        synchronized(lock) {
            val isInitial = if (isOnAvailable && awaitingInitialOnAvailable) {
                awaitingInitialOnAvailable = false
                true
            } else {
                false
            }

            if (!isPaused) {
                debounceJob?.cancel()
                debounceJob = null
                return PausedNetworkAction.KEEP
            }

            decision = PausedNetworkPolicy.evaluate(
                baseline = baselineSnapshot,
                currentDefault = currentSnapshot,
                isInitialOnAvailable = isInitial
            )

            if (decision == PausedNetworkAction.KEEP) {
                debounceJob?.cancel()
                debounceJob = null
            } else if (debounceJob?.isActive != true) {
                shouldLaunchDebounce = true
            }

            if (shouldLaunchDebounce) {
                val expectedBaseline = baselineSnapshot
                debounceJob = scope.launch {
                    delay(debounceMs)
                    val latestSnapshot = snapshotProvider()
                    val stillChanged = PausedNetworkPolicy.evaluate(
                        baseline = expectedBaseline,
                        currentDefault = latestSnapshot,
                        isInitialOnAvailable = false
                    ) == PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE
                    if (stillChanged) {
                        onConfirmedNetworkChange(eventLabel)
                    }
                }
            }
        }

        return decision
    }
}
