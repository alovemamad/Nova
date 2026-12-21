package app.novavpn.core.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.BatteryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PowerState(
    val screenOn: Boolean = true,
    val isPowerSaveMode: Boolean = false,
    val isDeviceIdleMode: Boolean = false,
    val charging: Boolean = false,
    val batteryLow: Boolean = false
)

/**
 * Single lifecycle-scoped monitor for screen/power/Doze/battery state.
 * Register only while the VPN service is alive and call [stop] in onDestroy.
 */
class PowerStateMonitor(private val context: Context) {

    private val _state = MutableStateFlow(snapshotNow(context))
    val state: StateFlow<PowerState> = _state.asStateFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val prev = _state.value
            val updated = when (action) {
                Intent.ACTION_SCREEN_ON -> prev.copy(screenOn = true)
                Intent.ACTION_SCREEN_OFF -> prev.copy(screenOn = false)
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> prev.copy(isPowerSaveMode = readPowerSave(context))
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> prev.copy(isDeviceIdleMode = readDeviceIdle(context))
                Intent.ACTION_BATTERY_LOW -> prev.copy(batteryLow = true)
                Intent.ACTION_BATTERY_OKAY -> prev.copy(batteryLow = false)
                Intent.ACTION_POWER_CONNECTED -> prev.copy(charging = true)
                Intent.ACTION_POWER_DISCONNECTED -> prev.copy(charging = false)
                else -> return
            }
            if (updated != prev) {
                _state.value = updated
            }
        }
    }

    fun start() {
        if (registered) return
        _state.value = snapshotNow(context)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            registered = true
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    fun refresh(): PowerState {
        val snap = snapshotNow(context)
        _state.value = snap
        return snap
    }

    companion object {
        fun effectiveIntervalMs(
            baseMs: Long,
            powerState: PowerState,
            minScreenOffMs: Long = 30_000L
        ): Long {
            val safeBase = baseMs.coerceAtLeast(1_000L)
            return when {
                !powerState.screenOn -> maxOf(safeBase * 4L, minScreenOffMs)
                powerState.isPowerSaveMode || powerState.batteryLow -> safeBase * 2L
                else -> safeBase
            }
        }

        fun shouldSkipHeavyProbes(powerState: PowerState): Boolean =
            !powerState.screenOn || powerState.isPowerSaveMode || powerState.batteryLow || powerState.isDeviceIdleMode

        fun isLowMemoryDevice(context: Context): Boolean {
            val am = runCatching {
                context.getSystemService(android.app.ActivityManager::class.java)
            }.getOrNull()
            return am?.isLowRamDevice == true
        }

        fun snapshotNow(context: Context): PowerState {
            val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
            val bm = runCatching { context.getSystemService(BatteryManager::class.java) }.getOrNull()
            val screenOn = pm?.isInteractive ?: true
            val powerSave = pm?.isPowerSaveMode ?: false
            val deviceIdle = pm?.isDeviceIdleMode ?: false
            val charging = bm?.isCharging ?: false
            val level = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 }.getOrDefault(-1)
            val batteryLow = !charging && level in 0..15
            return PowerState(
                screenOn = screenOn,
                isPowerSaveMode = powerSave,
                isDeviceIdleMode = deviceIdle,
                charging = charging,
                batteryLow = batteryLow
            )
        }

        private fun readPowerSave(context: Context): Boolean =
            runCatching { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false }.getOrDefault(false)

        private fun readDeviceIdle(context: Context): Boolean =
            runCatching { context.getSystemService(PowerManager::class.java)?.isDeviceIdleMode ?: false }.getOrDefault(false)
    }
}
