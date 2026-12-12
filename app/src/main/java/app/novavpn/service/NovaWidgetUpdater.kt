package app.novavpn.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.LayoutRes
import app.novavpn.ServiceLocator
import app.novavpn.core.DevicePlatform
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxUsage
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import com.example.MainActivity
import com.example.R
import java.util.Locale

object WidgetPendingIntents {
    const val REQ_NOVA_TOGGLE = 20
    const val REQ_NOVA_OPEN = 21
    const val REQ_FIREFOX_TOGGLE = 22
    const val REQ_FIREFOX_OPEN = 23
    const val EXTRA_OPEN_FIREFOX = "app.novavpn.extra.OPEN_FIREFOX"
}

enum class WidgetKind {
    NOVA,
    FIREFOX
}

enum class WidgetVisualState {
    CONNECTED,
    CONNECTING,
    PAUSED,
    ERROR,
    DISCONNECTED
}

enum class WidgetClickAction {
    CONNECT,
    DISCONNECT,
    RESUME,
    OPEN_FIREFOX
}

enum class WidgetPingTone {
    GOOD,
    WARN,
    BAD,
    NEUTRAL
}

data class WidgetStrings(
    val labelNova: String,
    val labelFirefox: String,
    val statusConnected: String,
    val statusConnecting: String,
    val statusReconnecting: String,
    val statusRecovering: String,
    val statusPaused: String,
    val statusError: String,
    val statusDisconnected: String,
    val otherSessionFirefoxActive: String,
    val otherSessionNovaActive: String,
    val openFirefoxSignIn: String,
    val waitingForNetwork: String,
    val btnConnectNova: String,
    val btnConnectFirefox: String,
    val btnDisconnect: String,
    val btnResume: String,
    val btnOpenFirefox: String
)

data class WidgetUiModel(
    val kind: WidgetKind,
    val title: String,
    val visualState: WidgetVisualState,
    val statusText: String,
    val subtext: String?,
    val clickAction: WidgetClickAction,
    val buttonContentDescription: String,
    val isOtherSessionActive: Boolean,
    val showProgress: Boolean,
    val showTelemetry: Boolean,
    val showChronometer: Boolean,
    val uptimeSeconds: Long,
    val flagEmoji: String,
    val locationLabel: String?,
    val pingMs: Long?,
    val pingText: String?,
    val pingTone: WidgetPingTone,
    val downSpeedText: String?,
    val upSpeedText: String?,
    val fxTodayUsageText: String?
) {
    companion object {
        fun fromStatus(
            status: VpnRuntimeStatus,
            kind: WidgetKind,
            strings: WidgetStrings,
            hasFirefoxAccount: Boolean = true,
            fxTodayUsageText: String? = null,
            usePersianDigits: Boolean = false
        ): WidgetUiModel {
            val title = when (kind) {
                WidgetKind.NOVA -> strings.labelNova
                WidgetKind.FIREFOX -> strings.labelFirefox
            }
            val isSameKindSession = when (kind) {
                WidgetKind.NOVA -> !status.isFirefoxSession
                WidgetKind.FIREFOX -> status.isFirefoxSession
            }
            val sessionActive = status.state != VpnState.DISCONNECTED && status.state != VpnState.ERROR
            val isOtherSessionActive = !isSameKindSession && sessionActive

            if (isOtherSessionActive) {
                val otherText = when (kind) {
                    WidgetKind.NOVA -> strings.otherSessionFirefoxActive
                    WidgetKind.FIREFOX -> strings.otherSessionNovaActive
                }
                return WidgetUiModel(
                    kind = kind,
                    title = title,
                    visualState = WidgetVisualState.DISCONNECTED,
                    statusText = otherText,
                    subtext = null,
                    clickAction = WidgetClickAction.DISCONNECT,
                    buttonContentDescription = strings.btnDisconnect,
                    isOtherSessionActive = true,
                    showProgress = false,
                    showTelemetry = false,
                    showChronometer = false,
                    uptimeSeconds = 0L,
                    flagEmoji = "🌐",
                    locationLabel = null,
                    pingMs = null,
                    pingText = null,
                    pingTone = WidgetPingTone.NEUTRAL,
                    downSpeedText = null,
                    upSpeedText = null,
                    fxTodayUsageText = if (kind == WidgetKind.FIREFOX) fxTodayUsageText else null
                )
            }

            val effectiveState = if (isSameKindSession) status.state else VpnState.DISCONNECTED
            val visualState = when (effectiveState) {
                VpnState.CONNECTED -> WidgetVisualState.CONNECTED
                VpnState.CONNECTING,
                VpnState.RECONNECTING,
                VpnState.RECOVERING -> WidgetVisualState.CONNECTING
                VpnState.PAUSED -> WidgetVisualState.PAUSED
                VpnState.ERROR -> WidgetVisualState.ERROR
                VpnState.DISCONNECTED -> WidgetVisualState.DISCONNECTED
            }

            val clickAction = when {
                effectiveState == VpnState.PAUSED -> WidgetClickAction.RESUME
                effectiveState == VpnState.CONNECTED ||
                    effectiveState == VpnState.CONNECTING ||
                    effectiveState == VpnState.RECONNECTING ||
                    effectiveState == VpnState.RECOVERING -> WidgetClickAction.DISCONNECT
                kind == WidgetKind.FIREFOX && !hasFirefoxAccount -> WidgetClickAction.OPEN_FIREFOX
                else -> WidgetClickAction.CONNECT
            }

            val buttonContentDescription = when (clickAction) {
                WidgetClickAction.DISCONNECT -> strings.btnDisconnect
                WidgetClickAction.RESUME -> strings.btnResume
                WidgetClickAction.OPEN_FIREFOX -> strings.btnOpenFirefox
                WidgetClickAction.CONNECT -> when (kind) {
                    WidgetKind.NOVA -> strings.btnConnectNova
                    WidgetKind.FIREFOX -> strings.btnConnectFirefox
                }
            }

            val statusText = when (effectiveState) {
                VpnState.CONNECTED -> strings.statusConnected
                VpnState.CONNECTING -> strings.statusConnecting
                VpnState.RECONNECTING -> strings.statusReconnecting
                VpnState.RECOVERING -> strings.statusRecovering
                VpnState.PAUSED -> strings.statusPaused
                VpnState.ERROR -> strings.statusError
                VpnState.DISCONNECTED -> strings.statusDisconnected
            }

            val subtext = when {
                effectiveState == VpnState.ERROR ->
                    status.errorMessage?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                visualState == WidgetVisualState.CONNECTING && status.waitingForNetwork ->
                    strings.waitingForNetwork
                visualState == WidgetVisualState.DISCONNECTED &&
                    kind == WidgetKind.FIREFOX &&
                    !hasFirefoxAccount ->
                    strings.openFirefoxSignIn
                else -> null
            }

            val isConnected = effectiveState == VpnState.CONNECTED
            val flagEmoji = if (isConnected) widgetCountryCodeToFlag(status.exitCountryCode) else "🌐"
            val upperCountry = status.exitCountryCode
                ?.trim()
                ?.uppercase(Locale.US)
                ?.takeIf { it.length == 2 && it[0] in 'A'..'Z' && it[1] in 'A'..'Z' }
            val city = status.exitCity?.trim()?.takeIf { it.isNotEmpty() }
            val locationLabel = if (isConnected) {
                when {
                    city != null && upperCountry != null -> "$flagEmoji $city ($upperCountry)"
                    city != null -> "$flagEmoji $city"
                    upperCountry != null -> "$flagEmoji $upperCountry"
                    kind == WidgetKind.NOVA && status.activeRoute.name.isNotBlank() ->
                        "$flagEmoji ${status.activeRoute.name}"
                    else -> flagEmoji
                }
            } else {
                null
            }

            val validPing = if (isConnected) status.pingMs?.toLong()?.takeIf { it > 0L } else null
            val pingTone = classifyWidgetPingTone(validPing)
            val pingText = validPing?.let { formatWidgetDigits("$it ms", usePersianDigits) }

            val downSpeedText = if (isConnected) {
                formatWidgetDigits(formatWidgetSpeedRate(status.downSpeedBps), usePersianDigits)
            } else {
                null
            }
            val upSpeedText = if (isConnected) {
                formatWidgetDigits(formatWidgetSpeedRate(status.upSpeedBps), usePersianDigits)
            } else {
                null
            }

            return WidgetUiModel(
                kind = kind,
                title = title,
                visualState = visualState,
                statusText = statusText,
                subtext = subtext,
                clickAction = clickAction,
                buttonContentDescription = buttonContentDescription,
                isOtherSessionActive = false,
                showProgress = visualState == WidgetVisualState.CONNECTING,
                showTelemetry = isConnected,
                showChronometer = isConnected,
                uptimeSeconds = if (isConnected) status.uptimeSeconds.coerceAtLeast(0L) else 0L,
                flagEmoji = flagEmoji,
                locationLabel = locationLabel,
                pingMs = validPing,
                pingText = pingText,
                pingTone = pingTone,
                downSpeedText = downSpeedText,
                upSpeedText = upSpeedText,
                fxTodayUsageText = if (kind == WidgetKind.FIREFOX) fxTodayUsageText else null
            )
        }
    }
}

fun widgetCountryCodeToFlag(code: String?): String {
    val raw = code?.trim()?.uppercase(Locale.US) ?: return "🌐"
    if (raw.length != 2) return "🌐"
    val c0 = raw[0]
    val c1 = raw[1]
    if (c0 !in 'A'..'Z' || c1 !in 'A'..'Z') return "🌐"
    val first = 0x1F1E6 + (c0 - 'A')
    val second = 0x1F1E6 + (c1 - 'A')
    return String(Character.toChars(first)) + String(Character.toChars(second))
}

fun classifyWidgetPingTone(pingMs: Long?): WidgetPingTone = when {
    pingMs == null || pingMs <= 0L -> WidgetPingTone.NEUTRAL
    pingMs < 150L -> WidgetPingTone.GOOD
    pingMs < 400L -> WidgetPingTone.WARN
    else -> WidgetPingTone.BAD
}

fun formatWidgetSpeedRate(bps: Long): String {
    val b = bps.coerceAtLeast(0L)
    return when {
        b < 1024L -> "$b B/s"
        b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", b / 1024.0)
        else -> String.format(Locale.US, "%.2f MB/s", b / (1024.0 * 1024.0))
    }
}

fun formatWidgetDigits(raw: String, usePersian: Boolean): String {
    if (!usePersian) return raw
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        sb.append(
            when (ch) {
                '0' -> '۰'
                '1' -> '۱'
                '2' -> '۲'
                '3' -> '۳'
                '4' -> '۴'
                '5' -> '۵'
                '6' -> '۶'
                '7' -> '۷'
                '8' -> '۸'
                '9' -> '۹'
                else -> ch
            }
        )
    }
    return sb.toString()
}

object NovaWidgetUpdater {
    private const val TELEMETRY_THROTTLE_MS = 2_000L
    private const val WIDE_THRESHOLD_DP = 220

    private data class StateFingerprint(
        val state: VpnState,
        val isFirefoxSession: Boolean,
        val waitingForNetwork: Boolean,
        val exitCountryCode: String?,
        val hasError: Boolean
    )

    private val lock = Any()
    @Volatile
    private var lastUpdateElapsedMs = 0L
    @Volatile
    private var lastStateFingerprint: StateFingerprint? = null

    fun updateAll(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx)) return

        val mgr = runCatching { AppWidgetManager.getInstance(appCtx) }.getOrNull() ?: return
        val novaIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appCtx, NovaVpnWidgetProvider::class.java))
        }.getOrElse { IntArray(0) }
        val fxIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appCtx, NovaFirefoxWidgetProvider::class.java))
        }.getOrElse { IntArray(0) }

        if (novaIds.isEmpty() && fxIds.isEmpty()) return

        ServiceLocator.init(appCtx)
        val status = ServiceLocator.vpnController.status.value
        val fingerprint = StateFingerprint(
            state = status.state,
            isFirefoxSession = status.isFirefoxSession,
            waitingForNetwork = status.waitingForNetwork,
            exitCountryCode = status.exitCountryCode,
            hasError = !status.errorMessage.isNullOrBlank()
        )

        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            val stateChanged = lastStateFingerprint != fingerprint
            if (!force && !stateChanged && now - lastUpdateElapsedMs < TELEMETRY_THROTTLE_MS) {
                return
            }
            lastStateFingerprint = fingerprint
            lastUpdateElapsedMs = now
        }

        val strings = loadStrings(appCtx)
        val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)

        if (novaIds.isNotEmpty()) {
            val novaModel = WidgetUiModel.fromStatus(
                status = status,
                kind = WidgetKind.NOVA,
                strings = strings,
                hasFirefoxAccount = true,
                usePersianDigits = usePersianDigits
            )
            updateNovaWidgets(appCtx, mgr, novaIds, novaModel)
        }

        if (fxIds.isNotEmpty()) {
            val hasAccount = runCatching { Fx.accountCount(appCtx) > 0 }.getOrDefault(false)
            val fxTodayText = readCachedFxTodayUsageText(appCtx, usePersianDigits)
            val fxModel = WidgetUiModel.fromStatus(
                status = status,
                kind = WidgetKind.FIREFOX,
                strings = strings,
                hasFirefoxAccount = hasAccount,
                fxTodayUsageText = fxTodayText,
                usePersianDigits = usePersianDigits
            )
            updateFirefoxWidgets(appCtx, mgr, fxIds, fxModel)
        }
    }

    fun updateNovaWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        precomputedModel: WidgetUiModel? = null
    ) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx) || appWidgetIds.isEmpty()) return
        ServiceLocator.init(appCtx)
        val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)
        val model = precomputedModel ?: WidgetUiModel.fromStatus(
            status = ServiceLocator.vpnController.status.value,
            kind = WidgetKind.NOVA,
            strings = loadStrings(appCtx),
            hasFirefoxAccount = true,
            usePersianDigits = usePersianDigits
        )

        val togglePi = buildTogglePendingIntent(
            appCtx,
            NovaWidgetActionReceiver.ACTION_WIDGET_TOGGLE,
            WidgetPendingIntents.REQ_NOVA_TOGGLE
        )
        val openPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = false,
            requestCode = WidgetPendingIntents.REQ_NOVA_OPEN
        )

        for (id in appWidgetIds) {
            val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val compact = buildBoundRemoteViews(appCtx, R.layout.widget_nova_compact, model, isCompact = true, togglePi = togglePi, openPi = openPi)
                val bar = buildBoundRemoteViews(appCtx, R.layout.widget_nova_vpn, model, isCompact = false, togglePi = togglePi, openPi = openPi)
                val wide = buildBoundRemoteViews(appCtx, R.layout.widget_nova_wide, model, isCompact = false, togglePi = togglePi, openPi = openPi)
                RemoteViews(
                    mapOf(
                        SizeF(110f, 110f) to compact,
                        SizeF(180f, 60f) to bar,
                        SizeF(250f, 110f) to wide
                    )
                )
            } else {
                val opts = appWidgetManager.getAppWidgetOptions(id)
                val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
                val layoutRes = when {
                    minW >= WIDE_THRESHOLD_DP && minH >= 96 -> R.layout.widget_nova_wide
                    minW >= 170 && minH < 96 -> R.layout.widget_nova_vpn
                    else -> R.layout.widget_nova_compact
                }
                buildBoundRemoteViews(
                    appCtx,
                    layoutRes,
                    model,
                    isCompact = layoutRes == R.layout.widget_nova_compact,
                    togglePi = togglePi,
                    openPi = openPi
                )
            }
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    fun updateFirefoxWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        precomputedModel: WidgetUiModel? = null
    ) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx) || appWidgetIds.isEmpty()) return
        ServiceLocator.init(appCtx)
        val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)
        val model = precomputedModel ?: WidgetUiModel.fromStatus(
            status = ServiceLocator.vpnController.status.value,
            kind = WidgetKind.FIREFOX,
            strings = loadStrings(appCtx),
            hasFirefoxAccount = runCatching { Fx.accountCount(appCtx) > 0 }.getOrDefault(false),
            fxTodayUsageText = readCachedFxTodayUsageText(appCtx, usePersianDigits),
            usePersianDigits = usePersianDigits
        )

        val togglePi = buildTogglePendingIntent(
            appCtx,
            NovaWidgetActionReceiver.ACTION_WIDGET_TOGGLE_FIREFOX,
            WidgetPendingIntents.REQ_FIREFOX_TOGGLE
        )
        val openPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = true,
            requestCode = WidgetPendingIntents.REQ_FIREFOX_OPEN
        )

        for (id in appWidgetIds) {
            val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val compact = buildBoundRemoteViews(appCtx, R.layout.widget_firefox_compact, model, isCompact = true, togglePi = togglePi, openPi = openPi)
                val wide = buildBoundRemoteViews(appCtx, R.layout.widget_firefox_wide, model, isCompact = false, togglePi = togglePi, openPi = openPi)
                RemoteViews(
                    mapOf(
                        SizeF(110f, 110f) to compact,
                        SizeF(250f, 110f) to wide
                    )
                )
            } else {
                val opts = appWidgetManager.getAppWidgetOptions(id)
                val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                val layoutRes = if (minW >= WIDE_THRESHOLD_DP) {
                    R.layout.widget_firefox_wide
                } else {
                    R.layout.widget_firefox_compact
                }
                buildBoundRemoteViews(
                    appCtx,
                    layoutRes,
                    model,
                    isCompact = layoutRes == R.layout.widget_firefox_compact,
                    togglePi = togglePi,
                    openPi = openPi
                )
            }
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    private fun buildBoundRemoteViews(
        context: Context,
        @LayoutRes layoutRes: Int,
        model: WidgetUiModel,
        isCompact: Boolean,
        togglePi: PendingIntent,
        openPi: PendingIntent
    ): RemoteViews {
        val views = RemoteViews(context.packageName, layoutRes)

        views.setInt(R.id.widget_root, "setBackgroundResource", backgroundDrawableFor(model.kind, model.visualState))
        views.setInt(R.id.widget_toggle_btn, "setBackgroundResource", buttonDrawableFor(model.kind, model.visualState))
        views.setImageViewResource(R.id.widget_status_dot, dotDrawableFor(model.kind, model.visualState))

        views.setImageViewResource(R.id.widget_toggle_icon, toggleIconFor(model.visualState))
        views.setInt(R.id.widget_toggle_icon, "setColorFilter", toggleIconTintFor(model.visualState))
        views.setContentDescription(R.id.widget_toggle_btn, model.buttonContentDescription)

        views.setTextViewText(R.id.widget_title, model.title)
        views.setTextViewText(R.id.widget_status, model.statusText)

        if (!model.subtext.isNullOrBlank()) {
            views.setTextViewText(R.id.widget_error_text, model.subtext)
            views.setViewVisibility(R.id.widget_error_text, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_error_text, View.GONE)
        }

        views.setViewVisibility(R.id.widget_progress, if (model.showProgress) View.VISIBLE else View.GONE)

        if (model.showTelemetry) {
            val locationText = if (isCompact) model.flagEmoji else (model.locationLabel ?: model.flagEmoji)
            views.setTextViewText(R.id.widget_flag_location, locationText)
            if (!model.pingText.isNullOrBlank()) {
                views.setTextViewText(R.id.widget_ping_chip, model.pingText)
                views.setInt(R.id.widget_ping_chip, "setBackgroundResource", pingDrawableFor(model.pingTone))
                views.setViewVisibility(R.id.widget_ping_chip, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_ping_chip, View.GONE)
            }
            views.setViewVisibility(R.id.widget_meta_row, View.VISIBLE)

            views.setTextViewText(R.id.widget_speed_down, model.downSpeedText.orEmpty())
            views.setTextViewText(R.id.widget_speed_up, model.upSpeedText.orEmpty())
            views.setViewVisibility(R.id.widget_telemetry_row, View.VISIBLE)

            val base = SystemClock.elapsedRealtime() - (model.uptimeSeconds * 1000L)
            views.setChronometer(R.id.widget_chronometer, base, null, model.showChronometer)
            views.setViewVisibility(R.id.widget_chronometer, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_meta_row, View.GONE)
            views.setViewVisibility(R.id.widget_telemetry_row, View.GONE)
            views.setChronometer(R.id.widget_chronometer, SystemClock.elapsedRealtime(), null, false)
            views.setViewVisibility(R.id.widget_chronometer, View.GONE)
        }

        if (model.kind == WidgetKind.FIREFOX && !model.fxTodayUsageText.isNullOrBlank()) {
            views.setTextViewText(R.id.widget_usage_chip, model.fxTodayUsageText)
            views.setViewVisibility(R.id.widget_usage_chip, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_usage_chip, View.GONE)
        }

        views.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePi)
        views.setOnClickPendingIntent(R.id.widget_root, openPi)
        return views
    }

    private fun readCachedFxTodayUsageText(context: Context, usePersianDigits: Boolean): String? {
        val bytes = runCatching {
            FxUsage.daily(context, id = null, days = 1).lastOrNull()?.bytes ?: 0L
        }.getOrDefault(0L)
        if (bytes <= 0L) return null
        val sizeText = formatWidgetDigits(FxUsage.size(bytes), usePersianDigits)
        return context.getString(R.string.widget_fx_today_usage, sizeText)
    }

    private fun buildTogglePendingIntent(
        context: Context,
        action: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, NovaWidgetActionReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOpenPendingIntent(
        context: Context,
        openFirefox: Boolean,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            if (openFirefox) {
                putExtra(WidgetPendingIntents.EXTRA_OPEN_FIREFOX, true)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @DrawableRes
    private fun backgroundDrawableFor(kind: WidgetKind, state: WidgetVisualState): Int = when (kind) {
        WidgetKind.NOVA -> when (state) {
            WidgetVisualState.CONNECTED -> R.drawable.widget_nova_bg_connected
            WidgetVisualState.CONNECTING -> R.drawable.widget_nova_bg_connecting
            WidgetVisualState.PAUSED -> R.drawable.widget_nova_bg_paused
            WidgetVisualState.ERROR -> R.drawable.widget_nova_bg_error
            WidgetVisualState.DISCONNECTED -> R.drawable.widget_nova_bg_disconnected
        }
        WidgetKind.FIREFOX -> when (state) {
            WidgetVisualState.CONNECTED -> R.drawable.widget_fx_bg_connected
            WidgetVisualState.CONNECTING -> R.drawable.widget_fx_bg_connecting
            WidgetVisualState.PAUSED -> R.drawable.widget_fx_bg_paused
            WidgetVisualState.ERROR -> R.drawable.widget_fx_bg_error
            WidgetVisualState.DISCONNECTED -> R.drawable.widget_fx_bg_disconnected
        }
    }

    @DrawableRes
    private fun buttonDrawableFor(kind: WidgetKind, state: WidgetVisualState): Int = when (kind) {
        WidgetKind.NOVA -> when (state) {
            WidgetVisualState.CONNECTED -> R.drawable.widget_nova_btn_connected
            WidgetVisualState.CONNECTING -> R.drawable.widget_nova_btn_connecting
            WidgetVisualState.PAUSED -> R.drawable.widget_nova_btn_paused
            WidgetVisualState.ERROR -> R.drawable.widget_nova_btn_error
            WidgetVisualState.DISCONNECTED -> R.drawable.widget_nova_btn_disconnected
        }
        WidgetKind.FIREFOX -> when (state) {
            WidgetVisualState.CONNECTED -> R.drawable.widget_fx_btn_connected
            WidgetVisualState.CONNECTING -> R.drawable.widget_fx_btn_connecting
            WidgetVisualState.PAUSED -> R.drawable.widget_fx_btn_paused
            WidgetVisualState.ERROR -> R.drawable.widget_fx_btn_error
            WidgetVisualState.DISCONNECTED -> R.drawable.widget_fx_btn_disconnected
        }
    }

    @DrawableRes
    private fun dotDrawableFor(kind: WidgetKind, state: WidgetVisualState): Int = when (state) {
        WidgetVisualState.CONNECTED -> when (kind) {
            WidgetKind.NOVA -> R.drawable.widget_dot_connected_nova
            WidgetKind.FIREFOX -> R.drawable.widget_dot_connected_fx
        }
        WidgetVisualState.CONNECTING -> R.drawable.widget_dot_connecting
        WidgetVisualState.PAUSED -> R.drawable.widget_dot_paused
        WidgetVisualState.ERROR -> R.drawable.widget_dot_error
        WidgetVisualState.DISCONNECTED -> R.drawable.widget_dot_disconnected
    }

    @DrawableRes
    private fun pingDrawableFor(tone: WidgetPingTone): Int = when (tone) {
        WidgetPingTone.GOOD -> R.drawable.widget_ping_good
        WidgetPingTone.WARN -> R.drawable.widget_ping_warn
        WidgetPingTone.BAD -> R.drawable.widget_ping_bad
        WidgetPingTone.NEUTRAL -> R.drawable.widget_ping_neutral
    }

    @DrawableRes
    private fun toggleIconFor(state: WidgetVisualState): Int = when (state) {
        WidgetVisualState.PAUSED -> R.drawable.ic_widget_play
        else -> R.drawable.ic_widget_power
    }

    @ColorInt
    private fun toggleIconTintFor(state: WidgetVisualState): Int = when (state) {
        WidgetVisualState.CONNECTED,
        WidgetVisualState.CONNECTING,
        WidgetVisualState.PAUSED -> 0xFF06141A.toInt()
        WidgetVisualState.ERROR,
        WidgetVisualState.DISCONNECTED -> 0xFFFFFFFF.toInt()
    }

    private fun loadStrings(context: Context): WidgetStrings = WidgetStrings(
        labelNova = context.getString(R.string.widget_label_nova),
        labelFirefox = context.getString(R.string.widget_label_firefox),
        statusConnected = context.getString(R.string.status_connected),
        statusConnecting = context.getString(R.string.status_connecting),
        statusReconnecting = context.getString(R.string.status_reconnecting),
        statusRecovering = context.getString(R.string.status_recovering),
        statusPaused = context.getString(R.string.status_paused),
        statusError = context.getString(R.string.status_error),
        statusDisconnected = context.getString(R.string.status_disconnected),
        otherSessionFirefoxActive = context.getString(R.string.widget_status_other_session_firefox),
        otherSessionNovaActive = context.getString(R.string.widget_status_other_session_nova),
        openFirefoxSignIn = context.getString(R.string.widget_open_firefox_signin),
        waitingForNetwork = context.getString(R.string.status_waiting_network),
        btnConnectNova = context.getString(R.string.widget_btn_connect_nova),
        btnConnectFirefox = context.getString(R.string.widget_btn_connect_firefox),
        btnDisconnect = context.getString(R.string.widget_btn_disconnect),
        btnResume = context.getString(R.string.widget_btn_resume),
        btnOpenFirefox = context.getString(R.string.widget_btn_open_firefox)
    )
}
