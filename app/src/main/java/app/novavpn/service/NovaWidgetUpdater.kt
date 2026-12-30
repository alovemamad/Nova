package app.novavpn.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.LayoutRes
import app.novavpn.ServiceLocator
import app.novavpn.core.DevicePlatform
import app.novavpn.core.NovaTrace
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxUsage
import app.novavpn.domain.model.FirefoxSettings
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
    const val REQ_NOVA_PAUSE = 24
    const val REQ_NOVA_RESUME = 25
    const val REQ_FIREFOX_CHANGE_COUNTRY = 26
    const val REQ_NOVA_OPEN_APP_BTN = 27
    const val REQ_FIREFOX_OPEN_APP_BTN = 28
    const val EXTRA_OPEN_FIREFOX = "app.novavpn.extra.OPEN_FIREFOX"
}

enum class WidgetKind {
    NOVA,
    FIREFOX
}

enum class WidgetSizeTier {
    TINY,
    SMALL,
    MEDIUM,
    LARGE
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
    val btnPause: String,
    val btnOpenFirefox: String,
    val btnOpenApp: String,
    val btnChangeCountry: String,
    val fxAutoCountry: String,
    val statusValidating: String = "Validating…",
    val statusDegraded: String = "Degraded",
    val statusDisconnecting: String = "Disconnecting…"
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
    val sessionDownText: String?,
    val sessionUpText: String?,
    val routeChipText: String?,
    val maskedExitIp: String?,
    val fxTodayUsageText: String?,
    val showPauseResumeAction: Boolean,
    val pauseActionLabel: String
) {
    companion object {
        fun fromStatus(
            status: VpnRuntimeStatus,
            kind: WidgetKind,
            strings: WidgetStrings,
            hasFirefoxAccount: Boolean = true,
            fxTodayUsageText: String? = null,
            usePersianDigits: Boolean = false,
            fxSettings: FirefoxSettings? = null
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

            val routeChipText = buildRouteChipText(
                kind = kind,
                status = status,
                fxSettings = fxSettings,
                strings = strings,
                isOtherSessionActive = isOtherSessionActive
            )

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
                    sessionDownText = null,
                    sessionUpText = null,
                    routeChipText = routeChipText,
                    maskedExitIp = null,
                    fxTodayUsageText = if (kind == WidgetKind.FIREFOX) fxTodayUsageText else null,
                    showPauseResumeAction = false,
                    pauseActionLabel = strings.btnPause
                )
            }

            val effectiveState = if (isSameKindSession) status.state else VpnState.DISCONNECTED
            val visualState = when (effectiveState) {
                VpnState.CONNECTED,
                VpnState.DEGRADED -> WidgetVisualState.CONNECTED
                VpnState.CONNECTING,
                VpnState.VALIDATING,
                VpnState.RECONNECTING,
                VpnState.RECOVERING,
                VpnState.DISCONNECTING -> WidgetVisualState.CONNECTING
                VpnState.PAUSED -> WidgetVisualState.PAUSED
                VpnState.ERROR -> WidgetVisualState.ERROR
                VpnState.DISCONNECTED -> WidgetVisualState.DISCONNECTED
            }

            val clickAction = when {
                effectiveState == VpnState.PAUSED -> WidgetClickAction.RESUME
                effectiveState == VpnState.CONNECTED ||
                    effectiveState == VpnState.DEGRADED ||
                    effectiveState == VpnState.VALIDATING ||
                    effectiveState == VpnState.CONNECTING ||
                    effectiveState == VpnState.RECONNECTING ||
                    effectiveState == VpnState.RECOVERING ||
                    effectiveState == VpnState.DISCONNECTING -> WidgetClickAction.DISCONNECT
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
                VpnState.VALIDATING -> strings.statusValidating
                VpnState.DEGRADED -> strings.statusDegraded
                VpnState.DISCONNECTING -> strings.statusDisconnecting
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
                effectiveState == VpnState.DEGRADED ->
                    status.tunnelValidationNote?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                visualState == WidgetVisualState.CONNECTING && status.waitingForNetwork ->
                    strings.waitingForNetwork
                visualState == WidgetVisualState.DISCONNECTED &&
                    kind == WidgetKind.FIREFOX &&
                    !hasFirefoxAccount ->
                    strings.openFirefoxSignIn
                else -> null
            }

            val isConnected = effectiveState == VpnState.CONNECTED || effectiveState == VpnState.DEGRADED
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

            val downSpeedText = if (isConnected && status.trafficStatsAvailable) {
                formatWidgetDigits(formatWidgetSpeedRate(status.downSpeedBps), usePersianDigits)
            } else {
                null
            }
            val upSpeedText = if (isConnected && status.trafficStatsAvailable) {
                formatWidgetDigits(formatWidgetSpeedRate(status.upSpeedBps), usePersianDigits)
            } else {
                null
            }

            val sessionDownText = if (isConnected && status.trafficStatsAvailable) {
                formatWidgetDigits("↓ ${formatWidgetBytes(status.sessionDownBytes)}", usePersianDigits)
            } else {
                null
            }
            val sessionUpText = if (isConnected && status.trafficStatsAvailable) {
                formatWidgetDigits("↑ ${formatWidgetBytes(status.sessionUpBytes)}", usePersianDigits)
            } else {
                null
            }

            val maskedExitIp = if (isConnected) {
                maskWidgetIp(status.exitIp).takeIf { it.isNotEmpty() }
            } else {
                null
            }

            val showPauseResumeAction = kind == WidgetKind.NOVA &&
                (effectiveState == VpnState.CONNECTED || effectiveState == VpnState.DEGRADED || effectiveState == VpnState.PAUSED)
            val pauseActionLabel = if (effectiveState == VpnState.PAUSED) {
                strings.btnResume
            } else {
                strings.btnPause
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
                sessionDownText = sessionDownText,
                sessionUpText = sessionUpText,
                routeChipText = routeChipText,
                maskedExitIp = maskedExitIp,
                fxTodayUsageText = if (kind == WidgetKind.FIREFOX) fxTodayUsageText else null,
                showPauseResumeAction = showPauseResumeAction,
                pauseActionLabel = pauseActionLabel
            )
        }

        private fun buildRouteChipText(
            kind: WidgetKind,
            status: VpnRuntimeStatus,
            fxSettings: FirefoxSettings?,
            strings: WidgetStrings,
            isOtherSessionActive: Boolean
        ): String? = when (kind) {
            WidgetKind.NOVA -> {
                if (!isOtherSessionActive && !status.isFirefoxSession &&
                    (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.CONNECTING || status.state == VpnState.VALIDATING || status.state == VpnState.PAUSED)
                ) {
                    "${status.activeRoute.name} · ${status.activeProtocol.name}"
                } else {
                    null
                }
            }
            WidgetKind.FIREFOX -> {
                val fx = fxSettings?.normalized()
                if (fx != null) {
                    val countryPart = if (fx.mode == FirefoxSettings.MODE_PICK && fx.country.isNotBlank()) {
                        "${widgetCountryCodeToFlag(fx.country)} ${fx.country}"
                    } else {
                        strings.fxAutoCountry
                    }
                    val pathPart = if (fx.viaAether) "Aether" else "Direct"
                    val protoPart = fx.transport.uppercase(Locale.US)
                    "$countryPart · $pathPart · $protoPart"
                } else if (!isOtherSessionActive && status.isFirefoxSession &&
                    (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.CONNECTING || status.state == VpnState.VALIDATING)
                ) {
                    status.activeRoute.name
                } else {
                    null
                }
            }
        }
    }
}

fun selectWidgetSizeTier(minWidthDp: Int, minHeightDp: Int): WidgetSizeTier = when {
    minWidthDp < 110 || minHeightDp < 96 -> WidgetSizeTier.TINY
    minWidthDp >= 220 && minHeightDp >= 200 -> WidgetSizeTier.LARGE
    minWidthDp >= 220 -> WidgetSizeTier.MEDIUM
    else -> WidgetSizeTier.SMALL
}

fun maskWidgetIp(rawIp: String?): String {
    val ip = rawIp?.trim().orEmpty()
    if (ip.isEmpty()) return ""

    // IPv4 check
    if (ip.contains('.')) {
        val parts = ip.split('.')
        if (parts.size != 4) return ""
        val nums = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return ""
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return ""
        }
        return "${nums[0]}.${nums[1]}.•.•"
    }

    // IPv6 safe mask (never throws on compressed/zone-id/malformed addresses)
    if (ip.contains(':')) {
        val clean = ip.substringBefore('%')
        val validChars = clean.all {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':'
        }
        if (!validChars || clean.length < 2) return ""
        val segments = clean.split(':').filter { it.isNotEmpty() }
        return when {
            segments.size >= 2 -> "${segments[0]}:${segments[1]}:••••"
            segments.size == 1 -> "${segments[0]}:••••"
            else -> "::••••"
        }
    }

    return ""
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

fun formatWidgetBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b < 1024L -> "$b B"
        b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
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
    private const val TELEMETRY_THROTTLE_MS = 3_000L

    private data class StateFingerprint(
        val state: VpnState,
        val isFirefoxSession: Boolean,
        val waitingForNetwork: Boolean,
        val deadTunnelRepairing: Boolean,
        val exitCountryCode: String?,
        val hasError: Boolean
    )

    private data class ContentFingerprint(
        val state: StateFingerprint,
        val activeRouteName: String,
        val pingMs: Int?,
        val exitIp: String?,
        val downSpeedBps: Long,
        val upSpeedBps: Long,
        val sessionDownBytes: Long,
        val sessionUpBytes: Long,
        val historyHash: Int,
        val isScreenOn: Boolean
    )

    private val lock = Any()
    @Volatile
    private var lastUpdateElapsedMs = 0L
    @Volatile
    private var lastStateFingerprint: StateFingerprint? = null
    @Volatile
    private var lastContentFingerprint: ContentFingerprint? = null
    @Volatile
    private var cachedFxSettings: FirefoxSettings? = null
    @Volatile
    private var cachedNovaSparkline: Bitmap? = null
    @Volatile
    private var cachedFxSparkline: Bitmap? = null

    internal fun updateCachedFirefoxSettings(fxSettings: FirefoxSettings) {
        cachedFxSettings = fxSettings.normalized()
    }

    fun updateAll(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx)) return

        NovaTrace.section("Nova:WidgetUpdate") {
            val mgr = runCatching { AppWidgetManager.getInstance(appCtx) }.getOrNull() ?: return
            val novaIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, NovaVpnWidgetProvider::class.java))
            }.getOrElse { IntArray(0) }
            val novaSmallIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, NovaVpnWidgetSmallProvider::class.java))
            }.getOrElse { IntArray(0) }
            val novaMediumIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, NovaVpnWidgetMediumProvider::class.java))
            }.getOrElse { IntArray(0) }
            val novaLargeIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, NovaVpnWidgetLargeProvider::class.java))
            }.getOrElse { IntArray(0) }
            val fxIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, NovaFirefoxWidgetProvider::class.java))
            }.getOrElse { IntArray(0) }

            val anyNova = novaIds.isNotEmpty() || novaSmallIds.isNotEmpty() ||
                novaMediumIds.isNotEmpty() || novaLargeIds.isNotEmpty()
            if (!anyNova && fxIds.isEmpty()) return

            ServiceLocator.init(appCtx)
            val controller = ServiceLocator.vpnController
            val status = controller.status.value
            val history = controller.speedHistory.value
            val isScreenOn = (appCtx.getSystemService(PowerManager::class.java))?.isInteractive != false
            val fingerprint = StateFingerprint(
                state = status.state,
                isFirefoxSession = status.isFirefoxSession,
                waitingForNetwork = status.waitingForNetwork,
                deadTunnelRepairing = status.deadTunnelRepairing,
                exitCountryCode = status.exitCountryCode,
                hasError = !status.errorMessage.isNullOrBlank()
            )
            val contentKey = ContentFingerprint(
                state = fingerprint,
                activeRouteName = status.activeRoute.name,
                pingMs = status.pingMs,
                exitIp = status.exitIp,
                downSpeedBps = status.downSpeedBps,
                upSpeedBps = status.upSpeedBps,
                sessionDownBytes = status.sessionDownBytes,
                sessionUpBytes = status.sessionUpBytes,
                historyHash = if (isScreenOn) history.hashCode() else 0,
                isScreenOn = isScreenOn
            )

            synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                val stateChanged = lastStateFingerprint != fingerprint
                val contentChanged = lastContentFingerprint != contentKey
                if (!force && !stateChanged) {
                    if (!contentChanged) return
                    if (now - lastUpdateElapsedMs < TELEMETRY_THROTTLE_MS) return
                }
                lastStateFingerprint = fingerprint
                lastContentFingerprint = contentKey
                lastUpdateElapsedMs = now
            }

            val strings = loadStrings(appCtx)
            val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)

            if (anyNova) {
                val novaModel = WidgetUiModel.fromStatus(
                    status = status,
                    kind = WidgetKind.NOVA,
                    strings = strings,
                    hasFirefoxAccount = true,
                    usePersianDigits = usePersianDigits
                )
                if (novaIds.isNotEmpty()) {
                    updateNovaWidgets(appCtx, mgr, novaIds, novaModel, history, fixedTier = null)
                }
                if (novaSmallIds.isNotEmpty()) {
                    updateNovaWidgets(appCtx, mgr, novaSmallIds, novaModel, history, fixedTier = WidgetSizeTier.SMALL)
                }
                if (novaMediumIds.isNotEmpty()) {
                    updateNovaWidgets(appCtx, mgr, novaMediumIds, novaModel, history, fixedTier = WidgetSizeTier.MEDIUM)
                }
                if (novaLargeIds.isNotEmpty()) {
                    updateNovaWidgets(appCtx, mgr, novaLargeIds, novaModel, history, fixedTier = WidgetSizeTier.LARGE)
                }
            }

            if (fxIds.isNotEmpty()) {
                val hasAccount = runCatching { Fx.accountCount(appCtx) > 0 }.getOrDefault(false)
                val fxTodayText = readCachedFxTodayUsageText(appCtx, usePersianDigits)
                val effectiveFx = cachedFxSettings ?: ServiceLocator.firefoxSettingsRepository.latestCachedSettings
                val fxModel = WidgetUiModel.fromStatus(
                    status = status,
                    kind = WidgetKind.FIREFOX,
                    strings = strings,
                    hasFirefoxAccount = hasAccount,
                    fxTodayUsageText = fxTodayText,
                    usePersianDigits = usePersianDigits,
                    fxSettings = effectiveFx
                )
                updateFirefoxWidgets(appCtx, mgr, fxIds, fxModel, history)
            }
        }
    }

    fun updateNovaWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        precomputedModel: WidgetUiModel? = null,
        speedHistory: List<Pair<Long, Long>>? = null,
        fixedTier: WidgetSizeTier? = null
    ) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx) || appWidgetIds.isEmpty()) return
        ServiceLocator.init(appCtx)
        val controller = ServiceLocator.vpnController
        val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)
        val model = precomputedModel ?: WidgetUiModel.fromStatus(
            status = controller.status.value,
            kind = WidgetKind.NOVA,
            strings = loadStrings(appCtx),
            hasFirefoxAccount = true,
            usePersianDigits = usePersianDigits
        )
        val history = speedHistory ?: controller.speedHistory.value

        val togglePi = buildBroadcastPendingIntent(
            appCtx,
            NovaWidgetActionReceiver.ACTION_WIDGET_TOGGLE,
            WidgetPendingIntents.REQ_NOVA_TOGGLE
        )
        val openPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = false,
            requestCode = WidgetPendingIntents.REQ_NOVA_OPEN
        )
        val openAppBtnPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = false,
            requestCode = WidgetPendingIntents.REQ_NOVA_OPEN_APP_BTN
        )
        val pauseResumePi = if (model.visualState == WidgetVisualState.PAUSED) {
            buildBroadcastPendingIntent(
                appCtx,
                NovaWidgetActionReceiver.ACTION_WIDGET_RESUME,
                WidgetPendingIntents.REQ_NOVA_RESUME
            )
        } else {
            buildBroadcastPendingIntent(
                appCtx,
                NovaWidgetActionReceiver.ACTION_WIDGET_PAUSE,
                WidgetPendingIntents.REQ_NOVA_PAUSE
            )
        }

        for (id in appWidgetIds) {
            val views = if (fixedTier != null) {
                val fixedLayout = when (fixedTier) {
                    WidgetSizeTier.LARGE -> R.layout.widget_nova_large
                    WidgetSizeTier.MEDIUM -> R.layout.widget_nova_medium
                    WidgetSizeTier.SMALL -> R.layout.widget_nova_small
                    WidgetSizeTier.TINY -> R.layout.widget_nova_tiny
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    val opts = appWidgetManager.getAppWidgetOptions(id)
                    val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                    val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
                    val maxW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW)
                    val maxH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH)
                    app.novavpn.data.log.LogRepository.i(
                        "NovaWidget",
                        "WidgetOptions id=$id minW=$minW minH=$minH maxW=$maxW maxH=$maxH tier=${fixedTier.name}"
                    )
                }
                buildBoundRemoteViews(
                    appCtx, fixedLayout, fixedTier, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val tiny = buildBoundRemoteViews(
                    appCtx, R.layout.widget_nova_tiny, WidgetSizeTier.TINY, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
                val tinyBar = buildBoundRemoteViews(
                    appCtx, R.layout.widget_nova_tiny_bar, WidgetSizeTier.TINY, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
                val small = buildBoundRemoteViews(
                    appCtx, R.layout.widget_nova_small, WidgetSizeTier.SMALL, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
                val medium = buildBoundRemoteViews(
                    appCtx, R.layout.widget_nova_medium, WidgetSizeTier.MEDIUM, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
                val large = buildBoundRemoteViews(
                    appCtx, R.layout.widget_nova_large, WidgetSizeTier.LARGE, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
                RemoteViews(
                    mapOf(
                        SizeF(48f, 48f) to tiny,
                        SizeF(120f, 52f) to tinyBar,
                        SizeF(110f, 110f) to small,
                        SizeF(220f, 110f) to medium,
                        SizeF(220f, 200f) to large
                    )
                )
            } else {
                val opts = appWidgetManager.getAppWidgetOptions(id)
                val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
                val maxW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW)
                val maxH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH)
                val tier = selectWidgetSizeTier(minW, minH)
                app.novavpn.data.log.LogRepository.i(
                    "NovaWidget",
                    "WidgetOptions id=$id minW=$minW minH=$minH maxW=$maxW maxH=$maxH tier=${tier.name}"
                )
                val layoutRes = when (tier) {
                    WidgetSizeTier.LARGE -> R.layout.widget_nova_large
                    WidgetSizeTier.MEDIUM -> R.layout.widget_nova_medium
                    WidgetSizeTier.SMALL -> R.layout.widget_nova_small
                    WidgetSizeTier.TINY -> if (minW >= 110 && minH < 96) {
                        R.layout.widget_nova_tiny_bar
                    } else {
                        R.layout.widget_nova_tiny
                    }
                }
                buildBoundRemoteViews(
                    appCtx, layoutRes, tier, model,
                    history, togglePi, openPi, pauseResumePi, openAppBtnPi
                )
            }
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    fun updateFirefoxWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        precomputedModel: WidgetUiModel? = null,
        speedHistory: List<Pair<Long, Long>>? = null
    ) {
        val appCtx = context.applicationContext
        if (DevicePlatform.isTv(appCtx) || appWidgetIds.isEmpty()) return
        ServiceLocator.init(appCtx)
        val controller = ServiceLocator.vpnController
        val usePersianDigits = Locale.getDefault().language.equals("fa", ignoreCase = true)
        val model = precomputedModel ?: WidgetUiModel.fromStatus(
            status = controller.status.value,
            kind = WidgetKind.FIREFOX,
            strings = loadStrings(appCtx),
            hasFirefoxAccount = runCatching { Fx.accountCount(appCtx) > 0 }.getOrDefault(false),
            fxTodayUsageText = readCachedFxTodayUsageText(appCtx, usePersianDigits),
            usePersianDigits = usePersianDigits,
            fxSettings = cachedFxSettings ?: ServiceLocator.firefoxSettingsRepository.latestCachedSettings
        )
        val history = speedHistory ?: controller.speedHistory.value

        val togglePi = buildBroadcastPendingIntent(
            appCtx,
            NovaWidgetActionReceiver.ACTION_WIDGET_TOGGLE_FIREFOX,
            WidgetPendingIntents.REQ_FIREFOX_TOGGLE
        )
        val openPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = true,
            requestCode = WidgetPendingIntents.REQ_FIREFOX_OPEN
        )
        val changeCountryPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = true,
            requestCode = WidgetPendingIntents.REQ_FIREFOX_CHANGE_COUNTRY
        )
        val openAppBtnPi = buildOpenPendingIntent(
            appCtx,
            openFirefox = true,
            requestCode = WidgetPendingIntents.REQ_FIREFOX_OPEN_APP_BTN
        )

        for (id in appWidgetIds) {
            val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val tiny = buildBoundRemoteViews(
                    appCtx, R.layout.widget_firefox_tiny, WidgetSizeTier.TINY, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
                val tinyBar = buildBoundRemoteViews(
                    appCtx, R.layout.widget_firefox_tiny_bar, WidgetSizeTier.TINY, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
                val small = buildBoundRemoteViews(
                    appCtx, R.layout.widget_firefox_small, WidgetSizeTier.SMALL, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
                val medium = buildBoundRemoteViews(
                    appCtx, R.layout.widget_firefox_medium, WidgetSizeTier.MEDIUM, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
                val large = buildBoundRemoteViews(
                    appCtx, R.layout.widget_firefox_large, WidgetSizeTier.LARGE, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
                RemoteViews(
                    mapOf(
                        SizeF(48f, 48f) to tiny,
                        SizeF(120f, 52f) to tinyBar,
                        SizeF(110f, 110f) to small,
                        SizeF(220f, 110f) to medium,
                        SizeF(220f, 200f) to large
                    )
                )
            } else {
                val opts = appWidgetManager.getAppWidgetOptions(id)
                val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
                val maxW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW)
                val maxH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH)
                val tier = selectWidgetSizeTier(minW, minH)
                app.novavpn.data.log.LogRepository.i(
                    "NovaWidget",
                    "WidgetOptions id=$id minW=$minW minH=$minH maxW=$maxW maxH=$maxH tier=${tier.name}"
                )
                val layoutRes = when (tier) {
                    WidgetSizeTier.LARGE -> R.layout.widget_firefox_large
                    WidgetSizeTier.MEDIUM -> R.layout.widget_firefox_medium
                    WidgetSizeTier.SMALL -> R.layout.widget_firefox_small
                    WidgetSizeTier.TINY -> if (minW >= 110 && minH < 96) {
                        R.layout.widget_firefox_tiny_bar
                    } else {
                        R.layout.widget_firefox_tiny
                    }
                }
                buildBoundRemoteViews(
                    appCtx, layoutRes, tier, model,
                    history, togglePi, openPi, changeCountryPi, openAppBtnPi
                )
            }
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    private fun buildBoundRemoteViews(
        context: Context,
        @LayoutRes layoutRes: Int,
        sizeTier: WidgetSizeTier,
        model: WidgetUiModel,
        speedHistory: List<Pair<Long, Long>>,
        togglePi: PendingIntent,
        openPi: PendingIntent,
        primaryActionPi: PendingIntent,
        openAppBtnPi: PendingIntent
    ): RemoteViews {
        val views = RemoteViews(context.packageName, layoutRes)

        views.setInt(R.id.widget_root, "setBackgroundResource", backgroundDrawableFor(model.kind, model.visualState))
        views.setInt(R.id.widget_toggle_btn, "setBackgroundResource", buttonDrawableFor(model.kind, model.visualState))
        views.setImageViewResource(R.id.widget_status_dot, dotDrawableFor(model.kind, model.visualState))

        views.setImageViewResource(R.id.widget_toggle_icon, toggleIconFor(model.visualState))
        views.setInt(R.id.widget_toggle_icon, "setColorFilter", toggleIconTintFor(model.visualState))
        views.setViewVisibility(R.id.widget_progress, if (model.showProgress) View.VISIBLE else View.GONE)

        if (sizeTier == WidgetSizeTier.TINY) {
            val isIconOnlyTile = layoutRes == R.layout.widget_nova_tiny || layoutRes == R.layout.widget_firefox_tiny
            val accessibleDesc = "${model.title}: ${model.statusText} — ${model.buttonContentDescription}"
            views.setContentDescription(R.id.widget_toggle_btn, accessibleDesc)
            views.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePi)
            if (isIconOnlyTile) {
                views.setContentDescription(R.id.widget_root, accessibleDesc)
                views.setOnClickPendingIntent(R.id.widget_root, togglePi)
            } else {
                views.setTextViewText(R.id.widget_title, model.title)
                views.setTextViewText(R.id.widget_status, model.subtext?.takeIf { it.isNotBlank() } ?: model.statusText)
                if (model.showTelemetry && !model.pingText.isNullOrBlank()) {
                    views.setTextViewText(R.id.widget_ping_chip, model.pingText)
                    views.setInt(R.id.widget_ping_chip, "setBackgroundResource", pingDrawableFor(model.pingTone))
                    views.setViewVisibility(R.id.widget_ping_chip, View.VISIBLE)
                } else {
                    views.setViewVisibility(R.id.widget_ping_chip, View.GONE)
                }
                views.setOnClickPendingIntent(R.id.widget_root, openPi)
            }
            return views
        }

        views.setContentDescription(R.id.widget_toggle_btn, model.buttonContentDescription)
        views.setTextViewText(R.id.widget_title, model.title)
        views.setTextViewText(R.id.widget_status, model.statusText)

        if (!model.subtext.isNullOrBlank()) {
            views.setTextViewText(R.id.widget_error_text, model.subtext)
            views.setViewVisibility(R.id.widget_error_text, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_error_text, View.GONE)
        }

        if (model.showTelemetry) {
            val locationText = if (sizeTier == WidgetSizeTier.SMALL) {
                model.flagEmoji
            } else {
                model.locationLabel ?: model.flagEmoji
            }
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
            if (sizeTier == WidgetSizeTier.LARGE) {
                views.setTextViewText(R.id.widget_chronometer, "00:00")
                views.setViewVisibility(R.id.widget_chronometer, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_chronometer, View.GONE)
            }
        }

        if (model.kind == WidgetKind.FIREFOX && !model.fxTodayUsageText.isNullOrBlank()) {
            views.setTextViewText(R.id.widget_usage_chip, model.fxTodayUsageText)
            views.setViewVisibility(R.id.widget_usage_chip, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_usage_chip, View.GONE)
        }

        if (sizeTier == WidgetSizeTier.LARGE) {
            bindLargeExtras(
                context = context,
                views = views,
                model = model,
                speedHistory = speedHistory,
                primaryActionPi = primaryActionPi,
                openAppBtnPi = openAppBtnPi
            )
        }

        views.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePi)
        views.setOnClickPendingIntent(R.id.widget_root, openPi)
        return views
    }

    private fun bindLargeExtras(
        context: Context,
        views: RemoteViews,
        model: WidgetUiModel,
        speedHistory: List<Pair<Long, Long>>,
        primaryActionPi: PendingIntent,
        openAppBtnPi: PendingIntent
    ) {
        if (!model.routeChipText.isNullOrBlank()) {
            views.setTextViewText(R.id.widget_route_chip, model.routeChipText)
            views.setViewVisibility(R.id.widget_route_chip, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_route_chip, View.GONE)
        }

        views.setTextViewText(R.id.widget_session_down, model.sessionDownText ?: "—")
        views.setTextViewText(R.id.widget_session_up, model.sessionUpText ?: "—")
        views.setTextViewText(
            R.id.widget_exit_ip,
            model.maskedExitIp ?: model.locationLabel ?: "—"
        )

        val isScreenOn = (context.getSystemService(PowerManager::class.java))?.isInteractive != false
        val effectiveHistory = if (model.showTelemetry) speedHistory else emptyList()
        val sparklineBmp: Bitmap? = if (isScreenOn) {
            WidgetSparkline.renderBitmap(effectiveHistory, model.kind).also { bmp ->
                when (model.kind) {
                    WidgetKind.NOVA -> cachedNovaSparkline = bmp
                    WidgetKind.FIREFOX -> cachedFxSparkline = bmp
                }
            }
        } else {
            when (model.kind) {
                WidgetKind.NOVA -> cachedNovaSparkline
                WidgetKind.FIREFOX -> cachedFxSparkline
            }?.takeIf { !it.isRecycled }
        }
        if (sparklineBmp != null) {
            views.setImageViewBitmap(R.id.widget_sparkline, sparklineBmp)
            views.setViewVisibility(R.id.widget_sparkline, View.VISIBLE)
        }
        if (!model.showTelemetry) {
            views.setTextViewText(R.id.widget_speed_down, "—")
            views.setTextViewText(R.id.widget_speed_up, "—")
        }

        when (model.kind) {
            WidgetKind.NOVA -> {
                if (model.showPauseResumeAction) {
                    views.setTextViewText(R.id.widget_action_primary, model.pauseActionLabel)
                    views.setOnClickPendingIntent(R.id.widget_action_primary, primaryActionPi)
                    views.setViewVisibility(R.id.widget_action_primary, View.VISIBLE)
                } else {
                    views.setViewVisibility(R.id.widget_action_primary, View.GONE)
                }
            }
            WidgetKind.FIREFOX -> {
                views.setTextViewText(
                    R.id.widget_action_primary,
                    context.getString(R.string.widget_btn_change_country)
                )
                views.setOnClickPendingIntent(R.id.widget_action_primary, primaryActionPi)
                views.setViewVisibility(R.id.widget_action_primary, View.VISIBLE)
            }
        }
        views.setOnClickPendingIntent(R.id.widget_action_open_app, openAppBtnPi)
    }

    private fun readCachedFxTodayUsageText(context: Context, usePersianDigits: Boolean): String? {
        val bytes = runCatching {
            FxUsage.daily(context, id = null, days = 1).lastOrNull()?.bytes ?: 0L
        }.getOrDefault(0L)
        if (bytes <= 0L) return null
        val sizeText = formatWidgetDigits(FxUsage.size(bytes), usePersianDigits)
        return context.getString(R.string.widget_fx_today_usage, sizeText)
    }

    private fun buildBroadcastPendingIntent(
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
        btnResume = context.getString(R.string.notif_action_resume),
        btnPause = context.getString(R.string.notif_action_pause),
        btnOpenFirefox = context.getString(R.string.widget_btn_open_firefox),
        btnOpenApp = context.getString(R.string.widget_btn_open_app),
        btnChangeCountry = context.getString(R.string.widget_btn_change_country),
        fxAutoCountry = context.getString(R.string.widget_fx_auto_country),
        statusValidating = context.getString(R.string.status_validating),
        statusDegraded = context.getString(R.string.status_degraded),
        statusDisconnecting = context.getString(R.string.status_disconnecting)
    )
}
