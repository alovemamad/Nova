package app.novavpn.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import app.novavpn.NovaVpnApplication
import app.novavpn.ServiceLocator
import app.novavpn.core.BatteryOptimizationPlanner
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.VpnMode
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appCtx = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { NovaVpnApplication.createNotificationChannels(appCtx) }
                ServiceLocator.init(appCtx)
                if (ServiceLocator.initError != null) return@launch

                val settings = ServiceLocator.settingsRepository.getSettings()
                AutoConnectCoordinator.sync(appCtx, settings.autoConnect)
                if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    LogRepository.i("AutoConnect", "Synced auto-connect coordinator on package replaced")
                    return@launch
                }
                if (action != Intent.ACTION_BOOT_COMPLETED) return@launch

                if (!settings.autoConnect.startOnBoot) {
                    LogRepository.i(
                        "AutoConnect",
                        "trigger=BOOT matchedRule=none skipReason=RULE_DISABLED detail=startOnBoot=false | [BOOT] Skip: startOnBoot is disabled"
                    )
                    AutoConnectCoordinator.recordEvaluation(
                        appCtx,
                        AutoConnectDecision(
                            shouldConnect = false,
                            matchedRule = null,
                            skipReason = AutoConnectSkipReason.RULE_DISABLED,
                            reasonDetail = "startOnBoot=false",
                            logMessage = "[BOOT] Skip: startOnBoot is disabled"
                        )
                    )
                    AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_DISABLED, "rule_off")
                    return@launch
                }

                val hasVpnPermission = settings.vpnMode == VpnMode.PROXY_ONLY ||
                    runCatching { VpnService.prepare(appCtx) == null }.getOrDefault(false)
                if (!hasVpnPermission) {
                    LogRepository.w(
                        "AutoConnect",
                        "trigger=BOOT matchedRule=none skipReason=MISSING_VPN_PERMISSION detail=vpn_prepare_needed | [BOOT] Skip: VPN permission not granted"
                    )
                    AutoConnectCoordinator.recordEvaluation(
                        appCtx,
                        AutoConnectDecision(
                            shouldConnect = false,
                            matchedRule = null,
                            skipReason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                            reasonDetail = "vpn_prepare_needed",
                            logMessage = "[BOOT] Skip: VPN permission not granted"
                        )
                    )
                    AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_MISSING_VPN_PERMISSION, "vpn_prepare_needed")
                    runCatching {
                        postBootNotification(
                            context = appCtx,
                            title = appCtx.getString(R.string.boot_missing_vpn_perm_title),
                            body = appCtx.getString(R.string.boot_missing_vpn_perm_body),
                            openBatteryGuide = false
                        )
                    }
                    return@launch
                }

                LogRepository.i(
                    "AutoConnect",
                    "trigger=BOOT matchedRule=boot skipReason=NONE detail=startOnBoot | [BOOT] Connect: Auto-starting Nova VPN on boot"
                )
                AutoConnectCoordinator.recordEvaluation(
                    appCtx,
                    AutoConnectDecision(
                        shouldConnect = true,
                        matchedRule = "boot",
                        skipReason = AutoConnectSkipReason.NONE,
                        reasonDetail = "startOnBoot",
                        logMessage = "[BOOT] Connect: startOnBoot rule matched"
                    )
                )
                try {
                    ServiceLocator.vpnController.connectSyncOrThrow()
                    AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_CONNECTED, "started")
                    AutoConnectCoordinator.recordAutoConnect(appCtx, "boot", "device_boot")
                } catch (e: Exception) {
                    val isFgsBlocked = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) ||
                        e is IllegalStateException
                    val isXiaomi = BatteryOptimizationPlanner.isXiaomiOrHyperOs()
                    when {
                        isFgsBlocked && isXiaomi -> {
                            LogRepository.w("AutoConnect", "[BOOT] Xiaomi/HyperOS or Android 12+ blocked background start: ${e.message}")
                            AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_XIAOMI_AUTOSTART, e.message.orEmpty())
                            runCatching {
                                postBootNotification(
                                    context = appCtx,
                                    title = appCtx.getString(R.string.boot_xiaomi_autostart_title),
                                    body = appCtx.getString(R.string.boot_xiaomi_autostart_body),
                                    openBatteryGuide = true
                                )
                            }
                        }
                        isFgsBlocked -> {
                            LogRepository.w("AutoConnect", "[BOOT] Android 12+ blocked background FGS start on boot: ${e.message}")
                            AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_FGS_BLOCKED, e.message.orEmpty())
                            runCatching {
                                postBootNotification(
                                    context = appCtx,
                                    title = appCtx.getString(R.string.boot_fgs_blocked_title),
                                    body = appCtx.getString(R.string.boot_fgs_blocked_body),
                                    openBatteryGuide = false
                                )
                            }
                        }
                        else -> {
                            LogRepository.e("AutoConnect", "[BOOT] Boot auto-start error: ${e.message}")
                            AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_ERROR, e.message.orEmpty())
                            runCatching {
                                postBootNotification(
                                    context = appCtx,
                                    title = appCtx.getString(R.string.boot_error_title),
                                    body = appCtx.getString(R.string.boot_error_body),
                                    openBatteryGuide = isXiaomi
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                runCatching {
                    LogRepository.w("AutoConnect", "[BOOT] Boot check failed safely: ${t.message}")
                    AutoConnectCoordinator.recordBootOutcome(appCtx, OUTCOME_ERROR, t.message.orEmpty())
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun postBootNotification(
        context: Context,
        title: String,
        body: String,
        openBatteryGuide: Boolean
    ) {
        val openIntent = PendingIntent.getActivity(
            context,
            if (openBatteryGuide) 902 else 901,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (openBatteryGuide) {
                    putExtra(AutoConnectCoordinator.EXTRA_OPEN_BATTERY_GUIDE, true)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, NovaVpnApplication.CHANNEL_VPN_ALERTS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(9001, notif)
    }

    companion object {
        const val OUTCOME_CONNECTED = "connected"
        const val OUTCOME_DISABLED = "disabled"
        const val OUTCOME_MISSING_VPN_PERMISSION = "missing_vpn_perm"
        const val OUTCOME_FGS_BLOCKED = "fgs_blocked"
        const val OUTCOME_XIAOMI_AUTOSTART = "xiaomi_autostart"
        const val OUTCOME_ERROR = "error"
    }
}
