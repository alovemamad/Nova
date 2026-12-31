package app.novavpn.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.novavpn.ServiceLocator
import app.novavpn.core.DevicePlatform
import app.novavpn.core.firefox.Fx
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.VpnState
import com.example.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Non-exported internal receiver handling widget toggle and quick-action clicks for both Nova
 * and Firefox widgets so third-party apps cannot spoof broadcasts to start/stop/pause the VPN.
 */
class NovaWidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx)) return
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                withTimeout(8_000L) {
                    ServiceLocator.init(appCtx)
                    when (action) {
                        ACTION_WIDGET_TOGGLE_FIREFOX -> handleFirefoxToggle(appCtx)
                        ACTION_WIDGET_PAUSE -> handleNovaPause(appCtx)
                        ACTION_WIDGET_RESUME -> handleNovaResume(appCtx)
                        ACTION_WIDGET_TOGGLE -> handleNovaToggle(appCtx)
                    }
                    NovaWidgetUpdater.updateAll(appCtx, force = true)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleNovaPause(appCtx: Context) {
        val controller = ServiceLocator.vpnController
        val status = controller.status.value
        if (!status.isFirefoxSession && (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED)) {
            controller.pause()
        }
    }

    private suspend fun handleNovaResume(appCtx: Context) {
        val controller = ServiceLocator.vpnController
        val status = controller.status.value
        if (!status.isFirefoxSession && status.state == VpnState.PAUSED) {
            val appSettings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull()
            if (controller.needsVpnPermission(appSettings)) {
                openMainActivity(appCtx, openFirefox = false)
            } else {
                controller.resume()
            }
        }
    }

    private suspend fun handleNovaToggle(appCtx: Context) {
        val controller = ServiceLocator.vpnController
        val status = controller.status.value
        val active = status.state != VpnState.DISCONNECTED && status.state != VpnState.ERROR

        // If Firefox session is active, clicking the Nova widget disconnects it instead of starting Nova.
        if (status.isFirefoxSession && active) {
            controller.disconnect(DropReason.USER_DISCONNECTED, source = app.novavpn.domain.model.StopSource.WIDGET)
            return
        }

        val state = if (!status.isFirefoxSession) status.state else VpnState.DISCONNECTED
        when (state) {
            VpnState.PAUSED -> {
                val appSettings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull()
                if (controller.needsVpnPermission(appSettings)) {
                    openMainActivity(appCtx, openFirefox = false)
                } else {
                    controller.resume()
                }
            }
            VpnState.DISCONNECTED,
            VpnState.ERROR -> {
                val appSettings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull()
                if (controller.needsVpnPermission(appSettings)) {
                    openMainActivity(appCtx, openFirefox = false)
                } else {
                    controller.connect()
                }
            }
            else -> controller.disconnect(DropReason.USER_DISCONNECTED, source = app.novavpn.domain.model.StopSource.WIDGET)
        }
    }

    private suspend fun handleFirefoxToggle(appCtx: Context) {
        val controller = ServiceLocator.vpnController
        val status = controller.status.value
        val active = status.state != VpnState.DISCONNECTED && status.state != VpnState.ERROR

        // If standard Nova session is active, clicking Firefox widget disconnects it.
        if (!status.isFirefoxSession && active) {
            controller.disconnect(DropReason.USER_DISCONNECTED, source = app.novavpn.domain.model.StopSource.WIDGET)
            return
        }

        val fxState = if (status.isFirefoxSession) status.state else VpnState.DISCONNECTED
        when (fxState) {
            VpnState.CONNECTED,
            VpnState.DEGRADED,
            VpnState.CONNECTING,
            VpnState.VALIDATING,
            VpnState.RECONNECTING,
            VpnState.RECOVERING,
            VpnState.DISCONNECTING -> {
                controller.toggleFirefoxConnect(source = app.novavpn.domain.model.StopSource.WIDGET)
            }
            VpnState.PAUSED -> {
                val appSettings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull()
                if (controller.needsVpnPermission(appSettings)) {
                    openMainActivity(appCtx, openFirefox = true)
                } else {
                    controller.resume()
                }
            }
            VpnState.DISCONNECTED,
            VpnState.ERROR -> {
                val appSettings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull()
                if (controller.needsVpnPermission(appSettings)) {
                    openMainActivity(appCtx, openFirefox = true)
                    return
                }
                Fx.refresh(appCtx)
                if (Fx.accountCount(appCtx) <= 0) {
                    openMainActivity(appCtx, openFirefox = true)
                    return
                }
                val fxSettings = runCatching {
                    ServiceLocator.firefoxSettingsRepository.getSettings()
                }.getOrNull()
                if (fxSettings != null) {
                    NovaWidgetUpdater.updateCachedFirefoxSettings(fxSettings)
                }
                controller.toggleFirefoxConnect(fxSettings, source = app.novavpn.domain.model.StopSource.WIDGET)
            }
        }
    }

    private fun openMainActivity(appCtx: Context, openFirefox: Boolean) {
        val launch = Intent(appCtx, MainActivity::class.java).apply {
            if (openFirefox) {
                putExtra(WidgetPendingIntents.EXTRA_OPEN_FIREFOX, true)
            }
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        DevicePlatform.safeStartActivity(appCtx, launch)
    }

    companion object {
        const val ACTION_WIDGET_TOGGLE = "app.novavpn.internal.ACTION_WIDGET_TOGGLE"
        const val ACTION_WIDGET_TOGGLE_FIREFOX = "app.novavpn.internal.ACTION_WIDGET_TOGGLE_FIREFOX"
        const val ACTION_WIDGET_PAUSE = "app.novavpn.internal.ACTION_WIDGET_PAUSE"
        const val ACTION_WIDGET_RESUME = "app.novavpn.internal.ACTION_WIDGET_RESUME"

        private val SUPPORTED_ACTIONS = setOf(
            ACTION_WIDGET_TOGGLE,
            ACTION_WIDGET_TOGGLE_FIREFOX,
            ACTION_WIDGET_PAUSE,
            ACTION_WIDGET_RESUME
        )
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
