package app.novavpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.novavpn.core.ProcessExitTracker
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.NetworkProfiler
import app.novavpn.core.tun.TunnelStartOrchestrator
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.FirefoxSettingsRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.data.store.StatsRepository
import app.novavpn.domain.model.VpnMode
import app.novavpn.service.NovaVpnService
import app.novavpn.service.VpnController
import com.example.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class NovaVpnApplication : Application() {
    private val appExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("NovaVpnApp", "Uncaught background error", throwable)
        runCatching {
            LogRepository.e("NovaVpnApp", "${throwable::class.java.simpleName}: ${throwable.message}")
        }
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appExceptionHandler)

    override fun onCreate() {
        super.onCreate()
        try {
            createNotificationChannels(this)
        } catch (t: Throwable) {
            Log.e("NovaVpnApp", "createNotificationChannels failed", t)
            runCatching { LogRepository.e("NovaVpnApp", "Notification channel setup failed: ${t.message}") }
        }
        try {
            ServiceLocator.init(this)
            appScope.launch {
                try {
                    runCatching { LogRepository.initPersistence(File(filesDir, "logs")) }
                    cleanupLeftoverRaceDirs()
                    ServiceLocator.settingsRepository.runStartupMigrationsIfNeeded()
                    ServiceLocator.settingsRepository.ensurePerInstallRandomPorts()
                    val singBoxAvailable = app.novavpn.core.tun.SingBoxTunEngine.isAvailable()
                    if (singBoxAvailable) {
                        val ver = app.novavpn.core.tun.SingBoxTunEngine.libboxVersion().orEmpty()
                        LogRepository.i(
                            "NovaVpnApp",
                            "sing-box libbox available" + if (ver.isNotBlank()) " (v$ver)" else ""
                        )
                    } else {
                        val reason = app.novavpn.core.tun.SingBoxTunEngine.lastAvailabilityError ?: "unknown reason"
                        LogRepository.w("NovaVpnApp", "sing-box libbox unavailable: $reason")
                    }
                    ServiceLocator.settingsRepository.migrateUnavailableTunEngineIfNeeded(singBoxAvailable)
                    ServiceLocator.geoResourceRepository.loadInitial()
                    val latestSettings = ServiceLocator.settingsRepository.getSettings()
                    val wasActiveBeforeKill = latestSettings.wasVpnActiveBeforeKill || latestSettings.wasFirefoxActiveBeforeKill
                    if (!NovaVpnService.isRunning() && wasActiveBeforeKill) {
                        val eval = runCatching {
                            ProcessExitTracker.inspectAndEvaluateKillRestore(
                                context = this@NovaVpnApplication,
                                wasVpnActiveBeforeKill = latestSettings.wasVpnActiveBeforeKill,
                                wasFirefoxActiveBeforeKill = latestSettings.wasFirefoxActiveBeforeKill
                            )
                        }.getOrDefault(
                            ProcessExitTracker.KillRestoreEvaluation(
                                decision = ProcessExitTracker.KillRestoreDecision.NONE,
                                causeTag = "NONE"
                            )
                        )
                        when (eval.decision) {
                            ProcessExitTracker.KillRestoreDecision.START -> {
                                if (eval.causeTag == "PACKAGE_UPDATED") {
                                    ServiceLocator.vpnController.clearUserStoppedCooldown()
                                    LogRepository.i("ProcessExit", getString(R.string.msg_disconnected_after_update) + " (auto-reconnecting)")
                                    postPackageUpdatedNoticeNotification(this@NovaVpnApplication)
                                }
                                if (!ServiceLocator.vpnController.needsVpnPermission(latestSettings)) {
                                    ProcessExitTracker.markRestoreStarted(
                                        context = this@NovaVpnApplication,
                                        killTimestampMs = eval.killTimestampMs,
                                        causeTag = eval.causeTag,
                                        path = "app_start"
                                    )
                                    if (latestSettings.vpnMode == VpnMode.VPN) {
                                        val serviceIntent = Intent(this@NovaVpnApplication, NovaVpnService::class.java).apply {
                                            action = NovaVpnService.ACTION_RECONNECT_NOW
                                            putExtra(NovaVpnService.EXTRA_RESTORE_CAUSE, eval.causeTag)
                                            putExtra(NovaVpnService.EXTRA_RESTORE_PATH, "app_start")
                                            putExtra(NovaVpnService.EXTRA_RESTORE_KILL_TS, eval.killTimestampMs)
                                        }
                                        val startErr: Throwable? = try {
                                            ContextCompat.startForegroundService(this@NovaVpnApplication, serviceIntent)
                                            null
                                        } catch (t: Throwable) {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                                t is android.app.ForegroundServiceStartNotAllowedException
                                            ) {
                                                LogRepository.w(
                                                    "ProcessExit",
                                                    "ForegroundServiceStartNotAllowedException after kill (${eval.causeTag}): ${t.message}"
                                                )
                                            }
                                            t
                                        }
                                        if (startErr != null) {
                                            LogRepository.w("ProcessExit", "Foreground service start blocked after kill: ${startErr.message}")
                                            ProcessExitTracker.logRestoreAttempt(eval.causeTag, "app_start", "blocked", 0L)
                                            postKillRestoreNotification(
                                                context = this@NovaVpnApplication,
                                                causeTag = eval.causeTag,
                                                killTimestampMs = eval.killTimestampMs
                                            )
                                        }
                                    } else {
                                        runCatching {
                                            if (eval.targetFirefox) {
                                                ServiceLocator.vpnController.connectFirefox(useFreshScan = false)
                                            } else {
                                                ServiceLocator.vpnController.connect(useFreshScan = false)
                                            }
                                        }.onFailure { err ->
                                            LogRepository.w("ProcessExit", "Proxy restore after process kill failed: ${err.message}")
                                            ProcessExitTracker.logRestoreAttempt(eval.causeTag, "app_start", "blocked", 0L)
                                        }
                                    }
                                }
                            }
                            ProcessExitTracker.KillRestoreDecision.BLOCKED_BACKOFF -> {
                                ProcessExitTracker.logRestoreAttempt(eval.causeTag, "app_start", "blocked", 0L)
                                postKillRestoreNotification(
                                    context = this@NovaVpnApplication,
                                    causeTag = eval.causeTag,
                                    killTimestampMs = eval.killTimestampMs
                                )
                            }
                            ProcessExitTracker.KillRestoreDecision.NONE -> Unit
                        }
                    }
                    app.novavpn.service.AutoConnectCoordinator.sync(this@NovaVpnApplication, latestSettings.autoConnect)
                } catch (t: Throwable) {
                    Log.e("NovaVpnApp", "startup async init failed", t)
                    LogRepository.e("NovaVpnApp", "Startup init failed: ${t.message}")
                }
            }
        } catch (t: Throwable) {
            Log.e("NovaVpnApp", "ServiceLocator.init failed", t)
            ServiceLocator.recordInitError(t)
            runCatching {
                LogRepository.e("NovaVpnApp", "Startup init failed: ${Log.getStackTraceString(t)}")
            }
        }
    }

    private fun postKillRestoreNotification(
        context: Context,
        causeTag: String,
        killTimestampMs: Long
    ) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val reconnectIntent = Intent(context, NovaVpnService::class.java).apply {
                action = NovaVpnService.ACTION_RECONNECT_NOW
                putExtra(NovaVpnService.EXTRA_RESTORE_CAUSE, causeTag)
                putExtra(NovaVpnService.EXTRA_RESTORE_PATH, "notification")
                putExtra(NovaVpnService.EXTRA_RESTORE_KILL_TS, killTimestampMs)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, 4203, reconnectIntent, flags)
            } else {
                PendingIntent.getService(context, 4203, reconnectIntent, flags)
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_VPN_ALERTS)
                .setSmallIcon(R.drawable.ic_vpn_key)
                .setContentTitle(context.getString(R.string.notif_kill_restore_title))
                .setContentText(context.getString(R.string.notif_kill_restore_body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .addAction(0, context.getString(R.string.notif_action_reconnect), pendingIntent)
                .build()
            nm.notify(KILL_RESTORE_NOTIFICATION_ID, notif)
        }
    }

    private fun postPackageUpdatedNoticeNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = Intent(context, com.example.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = PendingIntent.getActivity(
                context,
                PACKAGE_UPDATED_NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val msg = context.getString(R.string.msg_disconnected_after_update)
            val notif = NotificationCompat.Builder(context, CHANNEL_VPN_ALERTS)
                .setSmallIcon(R.drawable.ic_vpn_key)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(msg)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(PACKAGE_UPDATED_NOTIFICATION_ID, notif)
        }
    }

    private fun cleanupLeftoverRaceDirs() {
        runCatching {
            val coreDir = File(filesDir, "nova_core")
            if (!coreDir.isDirectory) return
            coreDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("race_") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    companion object {
        const val CHANNEL_VPN_STATUS = "nova_vpn_status"
        const val CHANNEL_VPN_ALERTS = "nova_vpn_alerts"
        const val KILL_RESTORE_NOTIFICATION_ID = 4203
        const val PACKAGE_UPDATED_NOTIFICATION_ID = 4204

        fun createNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val statusChannel = NotificationChannel(
                    CHANNEL_VPN_STATUS,
                    context.getString(R.string.notif_channel_vpn),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notif_channel_vpn_desc)
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                val alertsChannel = NotificationChannel(
                    CHANNEL_VPN_ALERTS,
                    context.getString(R.string.notif_channel_alerts),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_alerts_desc)
                }
                nm.createNotificationChannel(statusChannel)
                nm.createNotificationChannel(alertsChannel)
            }
        }
    }
}

object ServiceLocator {
    @Volatile
    private var initialized = false

    @Volatile
    var initError: Throwable? = null
        private set

    lateinit var firefoxSettingsRepository: FirefoxSettingsRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var statsRepository: StatsRepository
        private set
    lateinit var geoResourceRepository: GeoResourceRepository
        private set
    lateinit var diagnosticsEngine: DiagnosticsEngine
        private set
    lateinit var networkProfiler: NetworkProfiler
        private set
    lateinit var antiFilterStore: app.novavpn.core.antifilter.AntiFilterStore
        private set
    lateinit var antiFilterScanner: app.novavpn.core.antifilter.AntiFilterScanner
        private set
    lateinit var tunnelOrchestrator: TunnelStartOrchestrator
        private set
    lateinit var vpnController: VpnController
        private set

    fun recordInitError(error: Throwable) {
        initError = error
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            firefoxSettingsRepository = FirefoxSettingsRepository(appCtx)
            settingsRepository = SettingsRepository(appCtx, firefoxSettingsRepository)
            statsRepository = StatsRepository(appCtx)
            geoResourceRepository = GeoResourceRepository(appCtx)
            diagnosticsEngine = DiagnosticsEngine()
            networkProfiler = NetworkProfiler(appCtx)
            antiFilterStore = app.novavpn.core.antifilter.AntiFilterStore(
                app.novavpn.core.antifilter.DataStoreAntiFilterStorage(appCtx)
            )
            antiFilterScanner = app.novavpn.core.antifilter.AntiFilterScanner()
            tunnelOrchestrator = TunnelStartOrchestrator(
                settingsRepository,
                diagnosticsEngine,
                geoResourceRepository,
                context = appCtx,
                firefoxSettingsRepo = firefoxSettingsRepository,
                networkProfiler = networkProfiler
            )
            vpnController = VpnController(
                appCtx,
                settingsRepository,
                statsRepository,
                diagnosticsEngine,
                tunnelOrchestrator,
                firefoxSettingsRepository
            )
            initError = null
            initialized = true
        }
    }
}
