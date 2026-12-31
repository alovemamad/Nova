package app.novavpn.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.novavpn.NovaVpnApplication
import app.novavpn.ServiceLocator
import app.novavpn.domain.model.DropReason
import com.example.MainActivity
import com.example.R

/**
 * Lightweight foreground service used in Local Proxy mode ([app.novavpn.domain.model.VpnMode.PROXY_ONLY])
 * so Android does not freeze or kill `libfxcore.so` / `libaether.so` while the app is backgrounded.
 */
class NovaProxyForegroundService : Service() {

    private var isForegroundStarted: Boolean = false

    private val openPendingIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val reconnectPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            11,
            Intent(this, NovaProxyForegroundService::class.java).setAction(ACTION_RECONNECT_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val disconnectPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            12,
            Intent(this, NovaProxyForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServiceLocator.init(applicationContext)
        NovaVpnApplication.createNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ServiceLocator.vpnController.disconnect(
                    reason = DropReason.USER_DISCONNECTED,
                    source = app.novavpn.domain.model.StopSource.PROXY_SERVICE
                )
                stopForegroundCompat("proxy_action_stop")
            }
            ACTION_RECONNECT_NOW -> {
                val text = getString(R.string.status_reconnecting)
                ensureForeground(text)
                ServiceLocator.vpnController.reconnectNowFromNotification()
            }
            ACTION_UPDATE, ACTION_START, null -> {
                val label = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.status_connected)
                ensureForeground(label)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val wasStarted = isForegroundStarted
        isForegroundStarted = false
        if (wasStarted) {
            app.novavpn.data.log.LogRepository.i(
                "NovaProxyService",
                "Foreground notification removed reason=proxy_on_destroy"
            )
        }
        super.onDestroy()
    }

    private fun ensureForeground(text: String) {
        val notification = buildNotification(text)
        if (!isForegroundStarted) {
            isForegroundStarted = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat(reason: String) {
        isForegroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        app.novavpn.data.log.LogRepository.i(
            "NovaProxyService",
            "Foreground notification removed reason=$reason"
        )
        stopSelf()
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, NovaVpnApplication.CHANNEL_VPN_STATUS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.notif_action_reconnect), reconnectPendingIntent)
            .addAction(0, getString(R.string.notif_action_disconnect), disconnectPendingIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "app.novavpn.proxy.ACTION_START"
        const val ACTION_UPDATE = "app.novavpn.proxy.ACTION_UPDATE"
        const val ACTION_RECONNECT_NOW = "app.novavpn.proxy.ACTION_RECONNECT_NOW"
        const val ACTION_STOP = "app.novavpn.proxy.ACTION_STOP"
        const val EXTRA_STATUS_TEXT = "extra_status_text"
        private const val NOTIFICATION_ID = 4202

        fun startOrUpdate(context: Context, statusText: String) {
            runCatching {
                val intent = Intent(context, NovaProxyForegroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, NovaProxyForegroundService::class.java))
            }
        }
    }
}
