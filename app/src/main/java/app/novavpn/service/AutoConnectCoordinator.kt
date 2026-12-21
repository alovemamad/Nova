package app.novavpn.service

import android.app.AppOpsManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import app.novavpn.core.DevicePlatform
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AutoConnectSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

data class AutoConnectRuntimeStatus(
    val lastBootRunAtMs: Long = 0L,
    val lastBootOutcomeCode: String = "",
    val lastBootOutcomeDetail: String = "",
    val lastAutoConnectAtMs: Long = 0L,
    val lastAutoConnectRule: String = "",
    val lastAutoConnectDetail: String = "",
    val lastEvalAtMs: Long = 0L,
    val lastEvalMatchedRule: String = "",
    val lastEvalSkipReason: String = "",
    val lastEvalDetail: String = "",
    val lastEvalShouldConnect: Boolean = false
)

object AutoConnectCoordinator {
    const val ACTION_WIFI_NETWORK_CALLBACK = "app.novavpn.internal.ACTION_WIFI_NETWORK_CALLBACK"
    const val ACTION_CELLULAR_NETWORK_CALLBACK = "app.novavpn.internal.ACTION_CELLULAR_NETWORK_CALLBACK"
    const val EXTRA_OPEN_BATTERY_GUIDE = "app.novavpn.extra.OPEN_BATTERY_GUIDE"

    private const val PREFS_NAME = "nova_auto_connect_status"
    private const val KEY_BOOT_AT = "boot_at_ms"
    private const val KEY_BOOT_CODE = "boot_outcome_code"
    private const val KEY_BOOT_DETAIL = "boot_outcome_detail"
    private const val KEY_CONNECT_AT = "auto_connect_at_ms"
    private const val KEY_CONNECT_RULE = "auto_connect_rule"
    private const val KEY_CONNECT_DETAIL = "auto_connect_detail"
    private const val KEY_EVAL_AT = "eval_at_ms"
    private const val KEY_EVAL_RULE = "eval_matched_rule"
    private const val KEY_EVAL_SKIP = "eval_skip_reason"
    private const val KEY_EVAL_DETAIL = "eval_detail"
    private const val KEY_EVAL_CONNECT = "eval_should_connect"
    private const val REQ_WIFI_CALLBACK = 4211
    private const val REQ_CELLULAR_CALLBACK = 4212

    private val wifiCallbackRegistered = AtomicBoolean(false)
    private val cellularCallbackRegistered = AtomicBoolean(false)
    private val prefsLoaded = AtomicBoolean(false)
    private val watcherDesiredLock = Any()
    @Volatile private var lastWatcherDesired: Boolean? = null
    @Volatile private var lastWatcherChangeAtMs: Long = 0L
    private const val WATCHER_DEBOUNCE_MS = 1_500L
    private val _runtimeStatus = MutableStateFlow(AutoConnectRuntimeStatus())
    val runtimeStatus: StateFlow<AutoConnectRuntimeStatus> = _runtimeStatus.asStateFlow()

    fun getStatus(context: Context): AutoConnectRuntimeStatus {
        ensureLoaded(context.applicationContext)
        return _runtimeStatus.value
    }

    private fun ensureLoaded(appCtx: Context) {
        if (!prefsLoaded.compareAndSet(false, true)) return
        runCatching {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            _runtimeStatus.value = AutoConnectRuntimeStatus(
                lastBootRunAtMs = prefs.getLong(KEY_BOOT_AT, 0L),
                lastBootOutcomeCode = prefs.getString(KEY_BOOT_CODE, "").orEmpty(),
                lastBootOutcomeDetail = prefs.getString(KEY_BOOT_DETAIL, "").orEmpty(),
                lastAutoConnectAtMs = prefs.getLong(KEY_CONNECT_AT, 0L),
                lastAutoConnectRule = prefs.getString(KEY_CONNECT_RULE, "").orEmpty(),
                lastAutoConnectDetail = prefs.getString(KEY_CONNECT_DETAIL, "").orEmpty(),
                lastEvalAtMs = prefs.getLong(KEY_EVAL_AT, 0L),
                lastEvalMatchedRule = prefs.getString(KEY_EVAL_RULE, "").orEmpty(),
                lastEvalSkipReason = prefs.getString(KEY_EVAL_SKIP, "").orEmpty(),
                lastEvalDetail = prefs.getString(KEY_EVAL_DETAIL, "").orEmpty(),
                lastEvalShouldConnect = prefs.getBoolean(KEY_EVAL_CONNECT, false)
            )
        }
    }

    fun recordBootOutcome(context: Context, code: String, detail: String = "") {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        val now = System.currentTimeMillis()
        runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_BOOT_AT, now)
                .putString(KEY_BOOT_CODE, code)
                .putString(KEY_BOOT_DETAIL, detail.take(120))
                .apply()
        }
        _runtimeStatus.value = _runtimeStatus.value.copy(
            lastBootRunAtMs = now,
            lastBootOutcomeCode = code,
            lastBootOutcomeDetail = detail.take(120)
        )
    }

    fun recordAutoConnect(context: Context, rule: String, detail: String = "") {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        val now = System.currentTimeMillis()
        runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_CONNECT_AT, now)
                .putString(KEY_CONNECT_RULE, rule)
                .putString(KEY_CONNECT_DETAIL, detail.take(120))
                .apply()
        }
        _runtimeStatus.value = _runtimeStatus.value.copy(
            lastAutoConnectAtMs = now,
            lastAutoConnectRule = rule,
            lastAutoConnectDetail = detail.take(120)
        )
    }

    fun recordEvaluation(context: Context, decision: AutoConnectDecision) {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        val now = System.currentTimeMillis()
        val rule = decision.matchedRule.orEmpty()
        val skip = decision.skipReason.name
        val detail = decision.reasonDetail.take(120)
        runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_EVAL_AT, now)
                .putString(KEY_EVAL_RULE, rule)
                .putString(KEY_EVAL_SKIP, skip)
                .putString(KEY_EVAL_DETAIL, detail)
                .putBoolean(KEY_EVAL_CONNECT, decision.shouldConnect)
                .apply()
        }
        _runtimeStatus.value = _runtimeStatus.value.copy(
            lastEvalAtMs = now,
            lastEvalMatchedRule = rule,
            lastEvalSkipReason = skip,
            lastEvalDetail = detail,
            lastEvalShouldConnect = decision.shouldConnect
        )
    }

    fun hasUsageAccess(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun openUsageAccessSettings(context: Context): Boolean {
        val pkgIntent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (DevicePlatform.safeStartActivity(context, pkgIntent)) return true
        return DevicePlatform.safeStartActivity(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    }

    fun sync(context: Context, settings: AutoConnectSettings) {
        val appCtx = context.applicationContext
        ensureLoaded(appCtx)
        syncWifiCallback(appCtx, settings.onWifi || settings.onUntrustedWifi || settings.onAnyNetwork)
        syncCellularCallback(appCtx, settings.onCellular || settings.onAnyNetwork)
        syncAppLaunchWatcher(appCtx, settings)
    }

    private fun syncWifiCallback(appCtx: Context, enabled: Boolean) {
        val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: return
        val pi = wifiPendingIntent(appCtx)
        if (enabled) {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { cm.unregisterNetworkCallback(pi) }
            runCatching {
                cm.registerNetworkCallback(req, pi)
            }.onSuccess {
                wifiCallbackRegistered.set(true)
                LogRepository.i("AutoConnect", "registered wifi callback: success")
            }.onFailure { err ->
                wifiCallbackRegistered.set(false)
                LogRepository.w("AutoConnect", "registered wifi callback: failed: ${err.message}")
            }
        } else {
            if (wifiCallbackRegistered.getAndSet(false)) {
                LogRepository.i("AutoConnect", "registered wifi callback: disabled")
            }
            runCatching { cm.unregisterNetworkCallback(pi) }
        }
    }

    private fun syncCellularCallback(appCtx: Context, enabled: Boolean) {
        val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: return
        val pi = cellularPendingIntent(appCtx)
        if (enabled) {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { cm.unregisterNetworkCallback(pi) }
            runCatching {
                cm.registerNetworkCallback(req, pi)
            }.onSuccess {
                cellularCallbackRegistered.set(true)
                LogRepository.i("AutoConnect", "registered cellular callback: success")
            }.onFailure { err ->
                cellularCallbackRegistered.set(false)
                LogRepository.w("AutoConnect", "registered cellular callback: failed: ${err.message}")
            }
        } else {
            if (cellularCallbackRegistered.getAndSet(false)) {
                LogRepository.i("AutoConnect", "registered cellular callback: disabled")
            }
            runCatching { cm.unregisterNetworkCallback(pi) }
        }
    }

    fun hasVpnPermission(context: Context): Boolean = runCatching {
        android.net.VpnService.prepare(context) == null
    }.getOrDefault(false)

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun syncAppLaunchWatcher(appCtx: Context, settings: AutoConnectSettings) {
        val hasAccess = hasUsageAccess(appCtx)
        if (settings.onAppLaunchEnabled && settings.triggerPackages.isNotEmpty() && !hasAccess) {
            LogRepository.w("AutoConnect", "Usage access missing; App-Launch watcher cannot start")
        }
        val shouldRun = settings.onAppLaunchEnabled &&
            settings.triggerPackages.isNotEmpty() &&
            hasAccess
        val now = android.os.SystemClock.elapsedRealtime()
        val doTransition = synchronized(watcherDesiredLock) {
            val prev = lastWatcherDesired
            if (prev == shouldRun) {
                false
            } else if (prev != null && now - lastWatcherChangeAtMs < WATCHER_DEBOUNCE_MS) {
                false
            } else {
                lastWatcherDesired = shouldRun
                lastWatcherChangeAtMs = now
                true
            }
        }
        if (!doTransition) return
        if (shouldRun) {
            LogRepository.i("AutoConnect", "App-Launch watcher started (${settings.triggerPackages.size} apps)")
            AutoConnectWatcherService.start(appCtx)
        } else {
            if (settings.onAppLaunchEnabled && settings.triggerPackages.isEmpty()) {
                LogRepository.i("AutoConnect", "Stopping App-Launch watcher (triggerPackages empty)")
            }
            AutoConnectWatcherService.stop(appCtx)
        }
    }

    private fun wifiPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, AutoConnectNetworkReceiver::class.java).apply {
            action = ACTION_WIFI_NETWORK_CALLBACK
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, REQ_WIFI_CALLBACK, intent, flags)
    }

    private fun cellularPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, AutoConnectNetworkReceiver::class.java).apply {
            action = ACTION_CELLULAR_NETWORK_CALLBACK
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, REQ_CELLULAR_CALLBACK, intent, flags)
    }
}
