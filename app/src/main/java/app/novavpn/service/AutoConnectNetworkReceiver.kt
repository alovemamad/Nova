package app.novavpn.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.IntentCompat
import app.novavpn.ServiceLocator
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class AutoConnectNetworkReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val action = intent?.action ?: return
        val isWifi = action == AutoConnectCoordinator.ACTION_WIFI_NETWORK_CALLBACK
        val isCellular = action == AutoConnectCoordinator.ACTION_CELLULAR_NETWORK_CALLBACK
        if (!isWifi && !isCellular) return

        val pending = goAsync()
        receiverScope.launch {
            try {
                withTimeout(8_000L) {
                    ServiceLocator.init(appCtx)
                    if (ServiceLocator.initError != null) return@withTimeout
                    val caps = intent.getParcelableExtra<NetworkCapabilities>("android.net.extra.NETWORK_CAPABILITIES")
                    LogRepository.i(
                        "AutoConnect",
                        "NetworkCallback received (${if (isCellular) "cellular" else "wifi"})"
                    )
                    ServiceLocator.vpnController.evaluateAndMaybeAutoConnectWifi(caps)
                }
            } catch (t: Throwable) {
                runCatching {
                    LogRepository.w("AutoConnect", "NetworkReceiver error: ${t.message}")
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
