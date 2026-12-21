package app.novavpn.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.novavpn.NovaVpnApplication
import app.novavpn.ServiceLocator
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.VpnState
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AutoConnectWatcherService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        LogRepository.w("AutoConnect", "WatcherService coroutine error: ${t.message}")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private var watchJob: Job? = null
    private var isForegroundStarted = false
    private val screenInteractiveFlow = MutableStateFlow(true)
    private var screenReceiverRegistered = false
    private var lastEventScanAtMs: Long = 0L
    private var lastObservedPkg: String? = null
    private var lastSkipLogKey: String? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> screenInteractiveFlow.value = true
                Intent.ACTION_SCREEN_OFF -> screenInteractiveFlow.value = false
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServiceLocator.init(applicationContext)
        NovaVpnApplication.createNotificationChannels(this)
        val pm = getSystemService(PowerManager::class.java)
        screenInteractiveFlow.value = pm?.isInteractive ?: true
        registerScreenReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        startWatcherLoopIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        watchJob?.cancel()
        watchJob = null
        unregisterScreenReceiver()
        isForegroundStarted = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureForeground() {
        val notif = buildNotification()
        if (!isForegroundStarted) {
            isForegroundStarted = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            920,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NovaVpnApplication.CHANNEL_VPN_STATUS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(getString(R.string.auto_connect_watcher_notif_title))
            .setContentText(getString(R.string.auto_connect_watcher_notif_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    private fun startWatcherLoopIfNeeded() {
        if (watchJob?.isActive == true) return
        watchJob = serviceScope.launch {
            val acFlow = ServiceLocator.settingsRepository.settingsFlow
                .map { it.autoConnect }
                .distinctUntilChanged()
            val vpnStateFlow = ServiceLocator.vpnController.status
                .map { it.state }
                .distinctUntilChanged()

            combine(acFlow, vpnStateFlow, screenInteractiveFlow) { ac, state, interactive ->
                Triple(ac, state, interactive)
            }.collectLatest { (ac, vpnState, interactive) ->
                val hasAccess = AutoConnectCoordinator.hasUsageAccess(this@AutoConnectWatcherService)
                if (!ac.onAppLaunchEnabled || ac.triggerPackages.isEmpty() || !hasAccess) {
                    val stopReason = when {
                        !ac.onAppLaunchEnabled -> "rule disabled"
                        ac.triggerPackages.isEmpty() -> "empty app list"
                        else -> "Usage access missing"
                    }
                    LogRepository.i("AutoConnect", "Stopping App-Launch watcher ($stopReason)")
                    stopSelfCompat()
                    return@collectLatest
                }
                if (lastSkipLogKey != "active:${ac.triggerPackages.size}") {
                    lastSkipLogKey = "active:${ac.triggerPackages.size}"
                    LogRepository.i("AutoConnect", "App-Launch watcher active (${ac.triggerPackages.size} apps)")
                }
                if (!interactive) {
                    return@collectLatest
                }
                if (vpnState != VpnState.DISCONNECTED && vpnState != VpnState.ERROR) {
                    return@collectLatest
                }

                lastEventScanAtMs = System.currentTimeMillis() - POLL_LOOKBACK_MS
                lastObservedPkg = null
                lastSkipLogKey = null

                while (isActive) {
                    val pkg = queryRecentForegroundPackage()
                    if (!pkg.isNullOrBlank()) {
                        val decision = ServiceLocator.vpnController.evaluateAndMaybeAutoConnectAppLaunch(
                            foregroundPackage = pkg,
                            suppressDuplicateSkipLog = (lastSkipLogKey == "${pkg}:${ServiceLocator.vpnController.userStoppedAtMs}")
                        )
                        if (decision.shouldConnect) {
                            lastSkipLogKey = null
                            return@collectLatest
                        } else if (decision.skipReason == AutoConnectSkipReason.USER_STOPPED_COOLDOWN ||
                            decision.skipReason == AutoConnectSkipReason.MISSING_VPN_PERMISSION
                        ) {
                            lastSkipLogKey = "${pkg}:${ServiceLocator.vpnController.userStoppedAtMs}"
                        }
                    }
                    delay(POLL_INTERVAL_MS)
                }
            }
        }
    }

    private fun queryRecentForegroundPackage(): String? {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val begin = (lastEventScanAtMs - 500L).coerceAtLeast(now - 30_000L)
        val events = runCatching { usm.queryEvents(begin, now) }.getOrNull() ?: return lastObservedPkg
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestTs = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isForegroundEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (isForegroundEvent && event.timeStamp >= latestTs && !event.packageName.isNullOrBlank()) {
                latestTs = event.timeStamp
                latestPkg = event.packageName
            }
        }
        lastEventScanAtMs = if (latestTs > 0L) latestTs else now
        if (latestPkg != null) {
            lastObservedPkg = latestPkg
        }
        return latestPkg
    }

    private fun stopSelfCompat() {
        isForegroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        screenReceiverRegistered = false
        runCatching { unregisterReceiver(screenReceiver) }
    }

    companion object {
        private const val NOTIFICATION_ID = 4205
        private const val POLL_INTERVAL_MS = 3_000L
        private const val POLL_LOOKBACK_MS = 4_000L

        fun start(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, AutoConnectWatcherService::class.java)
                )
            }.onFailure { err ->
                LogRepository.w("AutoConnect", "Could not start App-Launch watcher FGS: ${err.message}")
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, AutoConnectWatcherService::class.java))
            }
        }
    }
}
