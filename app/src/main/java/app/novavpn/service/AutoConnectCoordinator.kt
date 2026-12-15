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
    val lastAutoConnectDetail: String = ""
)

object AutoConnectCoordinator {
    const val ACTION_WIFI_NETWORK_CALLBACK = "app.novavpn.internal.ACTION_WIFI_NETWORK_CALLBACK"
    const val EXTRA_OPEN_BATTERY_GUIDE = "app.novavpn.extra.OPEN_BATTERY_GUIDE"

    private const val PREFS_NAME = "nova_auto_connect_status"
    private const val KEY_BOOT_AT = "boot_at_ms"
    private const val KEY_BOOT_CODE = "boot_outcome_code"
    private const val KEY_BOOT_DETAIL = "boot_outcome_detail"
    private const val KEY_CONNECT_AT = "auto_connect_at_ms"
    private const val KEY_CONNECT_RULE = "auto_connect_rule"
    private const val KEY_CONNECT_DETAIL = "auto_connect_detail"
    private const val REQ_WIFI_CALLBACK = 4211

    private val wifiCallbackRegistered = AtomicBoolean(false)
    private val prefsLoaded = AtomicBoolean(false)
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
                lastAutoConnectDetail = prefs.getString(KEY_CONNECT_DETAIL, "").orEmpty()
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
        syncWifiCallback(appCtx, settings.onUntrustedWifi)
        syncAppLaunchWatcher(appCtx, settings)
    }

    private fun syncWifiCallback(appCtx: Context, enabled: Boolean) {
        val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: return
        val pi = wifiPendingIntent(appCtx)
        if (enabled) {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { cm.unregisterNetworkCallback(pi) }
            runCatching {
                cm.registerNetworkCallback(req, pi)
            }.onSuccess {
                wifiCallbackRegistered.set(true)
                LogRepository.i("AutoConnect", "Registered event-driven Wi-Fi NetworkCallback")
            }.onFailure { err ->
                wifiCallbackRegistered.set(false)
                LogRepository.w("AutoConnect", "Failed to register Wi-Fi NetworkCallback: ${err.message}")
            }
        } else {
            if (wifiCallbackRegistered.getAndSet(false)) {
                LogRepository.i("AutoConnect", "Unregistered Wi-Fi NetworkCallback")
            }
            runCatching { cm.unregisterNetworkCallback(pi) }
        }
    }

    private fun syncAppLaunchWatcher(appCtx: Context, settings: AutoConnectSettings) {
        val shouldRun = settings.onAppLaunchEnabled &&
            settings.triggerPackages.isNotEmpty() &&
            hasUsageAccess(appCtx)
        if (shouldRun) {
            AutoConnectWatcherService.start(appCtx)
        } else {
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
}
