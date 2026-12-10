package app.novavpn.core.firefox

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.novavpn.NovaVpnApplication
import com.example.MainActivity
import com.example.R
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** One day of one account's (or all accounts') data use. [key] is yyyyMMdd. */
data class DayUsage(val key: String, val bytes: Long)

/** The active account as last seen. */
data class FxSummary(val email: String, val leftText: String)

/**
 * Daily data use of the Firefox VPN accounts. Mozilla only reports "data left", so the use of a day is
 * the drop of that number between two samples (taken while a Firefox session runs). A rise (the monthly
 * reset) only moves the baseline. Everything lives in one small JSON string, 62 days per account.
 */
object FxUsage {
    private const val KEEP_DAYS = 62
    private lateinit var prefs: SharedPreferences
    private val lock = Any()

    private fun p(ctx: Context): SharedPreferences {
        if (!::prefs.isInitialized) {
            prefs = ctx.applicationContext.getSharedPreferences("fx_usage", Context.MODE_PRIVATE)
        }
        return prefs
    }

    private fun dayKey(cal: Calendar): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(cal.time)

    private fun load(ctx: Context): JSONObject =
        try {
            JSONObject(p(ctx).getString("data", null) ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }

    private fun save(ctx: Context, o: JSONObject) {
        p(ctx).edit().putString("data", o.toString()).apply()
    }

    /** Short "12.3 GB" text. */
    fun gb(bytes: Long): String = String.format(Locale.US, "%.1f GB", bytes.coerceAtLeast(0) / 1_073_741_824.0)

    /** "850 MB" or "1.2 GB" for chart numbers. */
    fun size(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> String.format(Locale.US, "%d MB", bytes / 1_048_576L)
        bytes >= 1024L -> String.format(Locale.US, "%d KB", bytes / 1024L)
        else -> "$bytes B"
    }

    /**
     * Takes one sample of every account: adds the day's use, then raises the low-data alert and the
     * account-changed notice when they are due. Cheap: one JSON read and write.
     * Does NOT erase prior accounts if [list] is empty or omits accounts transiently.
     */
    fun record(ctx: Context, list: List<FxAccountInfo>, alertPercent: Int, notifySwitch: Boolean) {
        if (list.isEmpty()) return
        val alerts = ArrayList<FxAccountInfo>()
        var switchedTo: FxAccountInfo? = null
        synchronized(lock) {
            val root = load(ctx)
            val accs = root.optJSONObject("acc") ?: JSONObject().also { root.put("acc", it) }
            val today = dayKey(Calendar.getInstance())
            val oldest = Calendar.getInstance().also { it.add(Calendar.DAY_OF_YEAR, -KEEP_DAYS) }.let { dayKey(it) }

            for (a in list) {
                val e = accs.optJSONObject(a.id) ?: JSONObject().also { accs.put(a.id, it) }
                e.put("email", a.email)
                if (a.needsSignIn || a.unlimited || a.limitBytes <= 0) {
                    if (alertPercent > 0 && a.enabled && !a.unlimited && a.usedPercent >= alertPercent) {
                        val key = a.resetDate + "#" + alertPercent
                        if (e.optString("alert") != key) {
                            e.put("alert", key)
                            alerts.add(a)
                        }
                    }
                    continue
                }
                val days = e.optJSONObject("days") ?: JSONObject().also { e.put("days", it) }
                val prev = e.optLong("last", -1L)
                val now = a.remainingBytes.coerceAtLeast(0)
                // A gap of more than 15 minutes (the VPN was off) only moves the baseline: whatever
                // dropped in between is not use of this session and must not be put on today's bar.
                val fresh = System.currentTimeMillis() - e.optLong("t", 0L) <= 15 * 60_000L
                if (fresh && prev >= 0 && e.optString("reset") == a.resetDate && now < prev) {
                    days.put(today, days.optLong(today, 0L) + (prev - now))
                }
                e.put("t", System.currentTimeMillis())
                e.put("last", now)
                e.put("limit", a.limitBytes)
                e.put("reset", a.resetDate)
                val old = ArrayList<String>()
                days.keys().forEach { if (it < oldest) old.add(it) }
                old.forEach { days.remove(it) }

                if (alertPercent > 0 && a.enabled) {
                    val used = maxOf(a.usedPercent, (a.limitBytes - now) * 100.0 / a.limitBytes)
                    val key = a.resetDate + "#" + alertPercent
                    if (used >= alertPercent && e.optString("alert") != key) {
                        e.put("alert", key)
                        alerts.add(a)
                    }
                }
            }

            val active = list.firstOrNull { it.active }
            val before = root.optString("active")
            if (active != null) {
                if (notifySwitch && alertPercent > 0 && before.isNotEmpty() && before != active.id) {
                    switchedTo = active
                }
                root.put("active", active.id)
            }
            save(ctx, root)
        }
        for (a in alerts) FxAlerts.lowData(ctx, a)
        switchedTo?.let { FxAlerts.switched(ctx, it) }
    }

    /** Removes a single account's usage record only upon explicit user-confirmed deletion. */
    fun removeAccount(ctx: Context, accountId: String) {
        synchronized(lock) {
            val root = load(ctx)
            val accs = root.optJSONObject("acc") ?: return
            accs.remove(accountId)
            if (root.optString("active") == accountId) {
                root.remove("active")
            }
            save(ctx, root)
        }
    }

    /** Stores per-day byte counters reported directly by `GET /api/usage`. */
    fun syncCoreUsage(ctx: Context, report: FxDailyUsageReport) {
        if (report.days.isEmpty()) return
        synchronized(lock) {
            val root = load(ctx)
            val coreDays = root.optJSONObject("core_days") ?: JSONObject().also { root.put("core_days", it) }
            val oldest = Calendar.getInstance().also { it.add(Calendar.DAY_OF_YEAR, -KEEP_DAYS) }.let { dayKey(it) }
            for (d in report.days) {
                if (d.dayKey.isNotEmpty() && d.vpnTotalBytes >= 0L) {
                    val prev = coreDays.optLong(d.dayKey, 0L)
                    coreDays.put(d.dayKey, maxOf(prev, d.vpnTotalBytes))
                }
            }
            val old = ArrayList<String>()
            coreDays.keys().forEach { if (it < oldest) old.add(it) }
            old.forEach { coreDays.remove(it) }
            save(ctx, root)
        }
    }

    /** Last [days] days, oldest first, zeros included. [id] null = all accounts together. */
    fun daily(ctx: Context, id: String?, days: Int): List<DayUsage> {
        val root = synchronized(lock) { load(ctx) }
        val accs = root.optJSONObject("acc") ?: JSONObject()
        val coreDays = root.optJSONObject("core_days") ?: JSONObject()
        val out = ArrayList<DayUsage>()
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        repeat(days) {
            val k = dayKey(cal)
            val sum = if (id != null) {
                accs.optJSONObject(id)?.optJSONObject("days")?.optLong(k, 0L) ?: 0L
            } else {
                var accSum = 0L
                accs.keys().forEach { accSum += accs.optJSONObject(it)?.optJSONObject("days")?.optLong(k, 0L) ?: 0L }
                maxOf(accSum, coreDays.optLong(k, 0L))
            }
            out.add(DayUsage(k, sum))
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return out
    }

    /** The active account and what is left on it, from the last sample (null before the first one). */
    fun summary(ctx: Context): FxSummary? {
        val root = synchronized(lock) { load(ctx) }
        val id = root.optString("active").ifEmpty { return null }
        val e = root.optJSONObject("acc")?.optJSONObject(id) ?: return null
        if (e.optLong("limit", 0) <= 0) return null
        return FxSummary(e.optString("email"), gb(e.optLong("last", 0)))
    }

    /** True once any use has been recorded. */
    fun hasData(ctx: Context): Boolean {
        val root = synchronized(lock) { load(ctx) }
        val accs = root.optJSONObject("acc")
        accs?.keys()?.forEach { id ->
            val days = accs.optJSONObject(id)?.optJSONObject("days") ?: return@forEach
            days.keys().forEach { k -> if (days.optLong(k, 0L) > 0L) return true }
        }
        val coreDays = root.optJSONObject("core_days")
        coreDays?.keys()?.forEach { k -> if (coreDays.optLong(k, 0L) > 0L) return true }
        return false
    }

    /** "name" of "name@host" for chips. */
    fun shortName(email: String): String = email.substringBefore('@').ifEmpty { email }
}

/** Low-data and account-changed notifications on Nova's alerts channel. */
object FxAlerts {
    private const val SWITCH_ID = 9009

    private fun canNotify(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun nm(ctx: Context): NotificationManager? {
        NovaVpnApplication.createNotificationChannels(ctx)
        return ctx.getSystemService(NotificationManager::class.java)
    }

    private fun builder(ctx: Context, title: String, text: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            ctx,
            2,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(ctx, NovaVpnApplication.CHANNEL_VPN_ALERTS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
    }

    fun lowData(ctx: Context, a: FxAccountInfo) {
        if (!canNotify(ctx)) return
        val used = ((a.limitBytes - a.remainingBytes) * 100.0 / a.limitBytes).toInt().coerceIn(0, 100)
        val n = builder(
            ctx,
            ctx.getString(R.string.fx_alert_low_title, FxUsage.shortName(a.email)),
            ctx.getString(R.string.fx_alert_low_text, used, FxUsage.gb(a.remainingBytes))
        ).build()
        runCatching { nm(ctx)?.notify(("fx_low_" + a.id).hashCode(), n) }
    }

    fun switched(ctx: Context, a: FxAccountInfo) {
        if (!canNotify(ctx)) return
        val left = if (a.unlimited) ctx.getString(R.string.fx_unlimited) else FxUsage.gb(a.remainingBytes)
        val n = builder(
            ctx,
            ctx.getString(R.string.fx_alert_switched_title),
            ctx.getString(R.string.fx_alert_switched_text, FxUsage.shortName(a.email), left)
        ).build()
        runCatching { nm(ctx)?.notify(SWITCH_ID, n) }
    }
}
