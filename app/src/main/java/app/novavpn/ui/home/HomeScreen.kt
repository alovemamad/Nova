package app.novavpn.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.NovaTrace
import app.novavpn.core.net.LanShareHelper
import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.core.tun.displayLabel
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.ExitCountryCatalog
import app.novavpn.domain.model.HomeExitMode
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.PsiphonRegionInfo
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassOptionPill
import app.novavpn.ui.glass.GlassRow
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.MornyePalette
import app.novavpn.ui.glass.mornyeGlassRim
import app.novavpn.ui.glass.mornyeSquircle
import app.novavpn.ui.glass.NovaConnectControl
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.SpeedSparkline
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.glassPress
import app.novavpn.ui.glass.liquidGlass
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import app.novavpn.ui.theme.formatDurationHms
import app.novavpn.ui.theme.formatSpeedRate
import app.novavpn.ui.theme.isPersianUi
import com.example.R
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    status: VpnRuntimeStatus,
    speedHistory: List<Pair<Long, Long>>,
    settings: AppSettings,
    activeProfile: VpnProfile?,
    lanAddresses: List<LanShareHelper.Addr> = emptyList(),
    testingTelemetry: Boolean = false,
    telemetryUpdatedAtMs: Long = 0L,
    showNotificationDeniedHint: Boolean = false,
    onRequestNotifications: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {},
    onDismissNotificationHint: () -> Unit = {},
    showProcessKillNotice: Boolean = false,
    onOpenBatteryGuide: () -> Unit = {},
    onDismissProcessKillNotice: () -> Unit = {},
    onToggleConnect: () -> Unit,
    onFreshScanReconnect: () -> Unit,
    onRefreshTelemetry: () -> Unit = {},
    onRefreshLanAddresses: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onSwitchVpnMode: (VpnMode) -> Unit = {},
    onPauseResume: () -> Unit,
    onDisconnectCompletely: () -> Unit = onToggleConnect,
    onSelectProfileClick: () -> Unit,
    onSelectCountryAndConnect: (String) -> Unit,
    onSelectExitModeAndConnect: (HomeExitMode, String) -> Unit = { _, cc -> onSelectCountryAndConnect(cc) },
    networkProfile: app.novavpn.core.net.NetworkProfile? = null,
    h3BlockedOnNetwork: Boolean = false,
    onSelectOperatorOverride: (OperatorId) -> Unit = {},
    onSuggestedFixClick: (SuggestedFixAction) -> Unit,
    onDismissError: () -> Unit,
    onRetryUnstableRoute: () -> Unit = {},
    onPostMessage: (String) -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) = NovaTrace.section("Nova:HomeRender") {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val faUi = isPersianUi()
    var showCountrySheet by remember { mutableStateOf(false) }
    var technicalDetailsExpanded by remember { mutableStateOf(false) }

    val connectFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            delay(60)
            runCatching { connectFocusRequester.requestFocus() }
        }
    }

    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)

    LaunchedEffect(status.state, status.lanShareActive, status.socksPort) {
        if (status.lanShareActive && (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.RECONNECTING)) {
            onRefreshLanAddresses()
        }
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val homeLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(telemetryUpdatedAtMs, homeLifecycleOwner) {
        if (telemetryUpdatedAtMs > 0L) {
            homeLifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (true) {
                    nowMs = System.currentTimeMillis()
                    delay(5_000L)
                }
            }
        }
    }

    val stateColor = when (status.state) {
        VpnState.CONNECTED -> look.accent
        VpnState.CONNECTING, VpnState.VALIDATING, VpnState.RECONNECTING, VpnState.RECOVERING, VpnState.DISCONNECTING -> look.secondaryAccent
        VpnState.DEGRADED, VpnState.PAUSED -> look.warning
        VpnState.ERROR -> look.danger
        VpnState.DISCONNECTED -> look.textSecondary
    }

    val stateLabel = when (status.state) {
        VpnState.CONNECTED -> stringResource(R.string.status_connected)
        VpnState.CONNECTING -> stringResource(R.string.status_connecting)
        VpnState.VALIDATING -> stringResource(R.string.status_validating)
        VpnState.DEGRADED -> stringResource(R.string.status_degraded)
        VpnState.DISCONNECTING -> stringResource(R.string.status_disconnecting)
        VpnState.RECONNECTING -> stringResource(R.string.status_reconnecting_attempt, status.reconnectAttempt)
        VpnState.RECOVERING -> stringResource(R.string.status_recovering)
        VpnState.PAUSED -> stringResource(R.string.status_paused_tap_to_resume)
        VpnState.ERROR -> stringResource(R.string.status_error)
        VpnState.DISCONNECTED -> stringResource(R.string.status_disconnected)
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (!isTv) Modifier.statusBarsPadding() else Modifier),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Zone 1: Mornye Editorial Header (Emblem + App name + Mode pill + Logs & Refresh circular controls)
        item {
            Row(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val emblemShape = mornyeSquircle(14.dp, smoothing = 0.65f)
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(emblemShape)
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(
                                        MornyePalette.DeepTeal,
                                        look.accent
                                    )
                                )
                            )
                            .border(
                                width = 1.dp,
                                brush = Brush.verticalGradient(
                                    listOf(
                                        Color.White.copy(alpha = 0.65f),
                                        MornyePalette.Mist.copy(alpha = 0.35f)
                                    )
                                ),
                                shape = emblemShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = GlassIcons.Shield,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.home_brand_title),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (settings.vpnMode == VpnMode.VPN) {
                                stringResource(R.string.home_full_device_tunnel)
                            } else {
                                fmtDigits(stringResource(R.string.home_local_proxy_only, status.socksPort))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    HeaderModeTogglePill(
                        mode = settings.vpnMode,
                        onSelect = onSwitchVpnMode
                    )
                    GlassCircleButton(
                        icon = GlassIcons.Logs,
                        contentDescription = stringResource(R.string.home_logs),
                        onClick = onOpenLogs,
                        size = 44.dp,
                        tint = look.textPrimary,
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("home_logs_button")
                    )
                    GlassCircleButton(
                        icon = GlassIcons.Refresh,
                        contentDescription = stringResource(R.string.home_refresh_telemetry),
                        onClick = onRefreshTelemetry,
                        size = 44.dp,
                        tint = if (testingTelemetry) look.accent else look.textPrimary,
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("home_refresh_telemetry_button")
                    )
                }
            }
        }

        // Zone 2: Mornye Hero Showcase Stage Card (Silky flowing backdrop + Sculpted Medallion + Status + Timer + Quick Actions)
        item {
            val heroShape = mornyeSquircle(30.dp, smoothing = 0.65f)
            val heroBaseStart = when (status.state) {
                VpnState.CONNECTED -> if (look.isDark) Color(0xFF0E3E3F) else Color(0xFFD2F0F1)
                VpnState.CONNECTING, VpnState.VALIDATING, VpnState.RECONNECTING, VpnState.RECOVERING, VpnState.DISCONNECTING ->
                    if (look.isDark) Color(0xFF142847) else Color(0xFFD9E6FA)
                VpnState.DEGRADED, VpnState.PAUSED ->
                    if (look.isDark) Color(0xFF33230C) else Color(0xFFFBEBD0)
                VpnState.ERROR ->
                    if (look.isDark) Color(0xFF36121A) else Color(0xFFF8D6DD)
                VpnState.DISCONNECTED ->
                    if (look.isDark) Color(0xFF11292C) else Color(0xFFE4F2F3)
            }
            val heroBaseEnd = when (status.state) {
                VpnState.CONNECTED -> if (look.isDark) Color(0xFF081F22) else Color(0xFFEDF8F8)
                VpnState.CONNECTING, VpnState.VALIDATING, VpnState.RECONNECTING, VpnState.RECOVERING, VpnState.DISCONNECTING ->
                    if (look.isDark) Color(0xFF0B1428) else Color(0xFFEEF3FB)
                VpnState.DEGRADED, VpnState.PAUSED ->
                    if (look.isDark) Color(0xFF1A1208) else Color(0xFFFDF5E8)
                VpnState.ERROR ->
                    if (look.isDark) Color(0xFF1A090E) else Color(0xFFFCF0F3)
                VpnState.DISCONNECTED ->
                    if (look.isDark) Color(0xFF091618) else Color(0xFFF4F9F9)
            }

            Box(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .clip(heroShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                heroBaseStart.copy(alpha = if (look.isDark) 0.78f else 0.88f),
                                heroBaseEnd.copy(alpha = if (look.isDark) 0.74f else 0.86f)
                            )
                        )
                    )
                    .mornyeGlassRim(shape = heroShape, isDark = look.isDark, strokeWidth = 1.1.dp)
            ) {
                // Internal flowing Mornye silk ribbon inside the Hero Stage Card
                Canvas(modifier = Modifier.matchParentSize()) {
                    val w = size.width
                    val h = size.height
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                stateColor.copy(alpha = if (status.state == VpnState.CONNECTED) 0.34f else 0.18f),
                                Color.Transparent
                            ),
                            center = Offset(w * 0.50f, h * 0.38f),
                            radius = w * 0.62f
                        )
                    )
                    val wave = Path().apply {
                        moveTo(-w * 0.08f, h * 0.62f)
                        cubicTo(w * 0.28f, h * 0.42f, w * 0.66f, h * 0.82f, w * 1.08f, h * 0.54f)
                        lineTo(w * 1.08f, h * 1.04f)
                        lineTo(-w * 0.08f, h * 1.04f)
                        close()
                    }
                    drawPath(
                        path = wave,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                stateColor.copy(alpha = if (look.isDark) 0.16f else 0.14f),
                                Color.Transparent
                            ),
                            startY = h * 0.42f,
                            endY = h
                        )
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    NovaConnectControl(
                        controlType = settings.glass.connectControl,
                        vpnState = status.state,
                        onToggle = onToggleConnect,
                        focusRequester = connectFocusRequester
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AnimatedContent(
                            targetState = stateLabel to stateColor,
                            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
                            label = "home_status_badge_anim"
                        ) { (label, color) ->
                            GlassBadge(
                                text = label,
                                color = color,
                                showDot = true,
                                modifier = Modifier.testTag("home_status_badge")
                            )
                        }

                    if (!status.smartProbeStatus.isNullOrBlank()) {
                        GlassBadge(
                            text = status.smartProbeStatus,
                            color = look.secondaryAccent
                        )
                    }
                    if (status.waitingForNetwork) {
                        GlassBadge(
                            text = stringResource(R.string.status_waiting_network_badge),
                            color = look.warning,
                            modifier = Modifier.testTag("home_waiting_network_badge")
                        )
                    }
                    if (status.optimizingConnection) {
                        GlassBadge(
                            text = stringResource(R.string.status_optimizing_connection),
                            color = look.secondaryAccent,
                            modifier = Modifier.testTag("home_optimizing_badge")
                        )
                    }
                    if (status.applyingChanges) {
                        GlassBadge(
                            text = stringResource(R.string.status_applying_changes),
                            color = look.accent,
                            modifier = Modifier.testTag("home_applying_changes_badge")
                        )
                    }
                    if (status.psiphonSlow) {
                        GlassBadge(
                            text = stringResource(R.string.psiphon_slow_notice),
                            color = look.warning,
                            modifier = Modifier.testTag("home_psiphon_slow_badge")
                        )
                    }
                }

                val fallbackReqCc = status.exitCountryRequested?.trim()?.uppercase().orEmpty()
                if (!status.exitCountryNotice.isNullOrBlank() && fallbackReqCc.isNotEmpty() && status.state == VpnState.CONNECTED) {
                    val countryLabel = app.novavpn.core.tun.CountryFallbackPolicy.displayCountryName(fallbackReqCc, isPersian = faUi)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .padding(top = 6.dp, start = 16.dp, end = 16.dp)
                            .testTag("home_country_fallback_notice")
                    ) {
                        Text(
                            text = stringResource(R.string.country_fallback_iran_notice, countryLabel),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.warning
                        )
                        androidx.compose.material3.TextButton(
                            onClick = { onSelectCountryAndConnect(fallbackReqCc) },
                            modifier = Modifier.testTag("home_country_fallback_retry_button")
                        ) {
                            Text(
                                text = stringResource(R.string.country_fallback_retry_btn, countryLabel),
                                style = MaterialTheme.typography.labelMedium,
                                color = look.accent
                            )
                        }
                    }
                }

                if (showProcessKillNotice) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .padding(top = 6.dp, start = 16.dp, end = 16.dp)
                            .testTag("home_process_kill_notice")
                    ) {
                        Text(
                            text = stringResource(R.string.process_kill_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.warning,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        androidx.compose.material3.TextButton(
                            onClick = {
                                onDismissProcessKillNotice()
                                onOpenBatteryGuide()
                            },
                            modifier = Modifier.testTag("home_process_kill_battery_btn")
                        ) {
                            Text(
                                text = stringResource(R.string.process_kill_notice_action),
                                style = MaterialTheme.typography.labelMedium,
                                color = look.accent
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = status.state == VpnState.CONNECTED || status.state == VpnState.VALIDATING || status.state == VpnState.DEGRADED,
                    enter = fadeIn(tween(240)) + expandVertically(),
                    exit = fadeOut(tween(180)) + shrinkVertically()
                ) {
                    val taglineRes = when {
                        status.state == VpnState.VALIDATING -> R.string.home_validating_tagline
                        status.state == VpnState.DEGRADED && status.deadTunnelRepairing -> R.string.status_dead_tunnel_repairing
                        status.state == VpnState.DEGRADED -> R.string.home_degraded_tagline
                        else -> R.string.home_connected_tagline
                    }
                    val taglineColor = when (status.state) {
                        VpnState.DEGRADED -> look.warning
                        VpnState.VALIDATING -> look.secondaryAccent
                        else -> look.accent
                    }
                    Text(
                        text = stringResource(taglineRes),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = taglineColor,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                            .testTag("home_connected_tagline")
                    )
                }

                AnimatedVisibility(
                    visible = settings.glass.homeTimer && (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.PAUSED),
                    enter = fadeIn(tween(240)) + expandVertically(),
                    exit = fadeOut(tween(180)) + shrinkVertically()
                ) {
                    HomeUptimeTimer(uptimeSeconds = status.uptimeSeconds)
                }

                AnimatedVisibility(
                    visible = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.PAUSED,
                    enter = fadeIn(tween(240)) + expandVertically(),
                    exit = fadeOut(tween(180)) + shrinkVertically()
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (settings.vpnMode == VpnMode.VPN) {
                                GlassCapsuleButton(
                                    text = stringResource(
                                        if (status.state == VpnState.PAUSED) R.string.notif_action_resume
                                        else R.string.notif_action_pause
                                    ),
                                    icon = if (status.state == VpnState.PAUSED) GlassIcons.Play else GlassIcons.Pause,
                                    prominent = status.state == VpnState.PAUSED,
                                    onClick = onPauseResume,
                                    backdrop = LocalGlassChrome.current?.wall,
                                    modifier = Modifier.testTag("pause_resume_button")
                                )
                            }
                            if (status.state == VpnState.PAUSED) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.action_disconnect_completely),
                                    icon = GlassIcons.Power,
                                    prominent = false,
                                    onClick = onDisconnectCompletely,
                                    backdrop = LocalGlassChrome.current?.wall,
                                    modifier = Modifier.testTag("disconnect_completely_button")
                                )
                            }
                            GlassCircleButton(
                                icon = GlassIcons.Bolt,
                                contentDescription = stringResource(R.string.home_fresh_scan),
                                onClick = onFreshScanReconnect,
                                tint = look.accent,
                                backdrop = LocalGlassChrome.current?.wall,
                                modifier = Modifier.testTag("fresh_scan_button")
                            )
                        }
                    }
                }
                }
            }
        }

        // Pause bypass warning banner
        if (status.state == VpnState.PAUSED) {
            item {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .testTag("pause_warning_banner"),
                    tintOverride = look.warning.copy(alpha = 0.16f)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(GlassIcons.Warning, contentDescription = null, tint = look.warning, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.home_paused_banner_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = look.warning
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.home_paused_banner_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textPrimary
                                )
                            }
                        }
                    }
                }
            }
        }

        // Ephemeral Session Proxy Credentials / Fixed SOCKS5 Relay / Active Endpoints banner
        val relayActive = status.fixedRelayActive && status.fixedRelayPort in 1..65535
        val displaySocksPort = if (relayActive) status.fixedRelayPort else status.socksPort
        val user = if (relayActive) status.fixedRelayUser else status.sessionProxyUser
        val pass = if (relayActive) status.fixedRelayPass else status.sessionProxyPass
        val hasCreds = !user.isNullOrBlank() && !pass.isNullOrBlank()
        if ((settings.vpnMode == VpnMode.PROXY_ONLY || status.lanShareActive || relayActive) &&
            (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.RECONNECTING)
        ) {
            item {
                val bindHost = if (status.lanShareActive) "0.0.0.0" else "127.0.0.1"
                val httpPart = status.httpPort?.let { " · HTTP :$it" } ?: ""
                val primaryLanIp = lanAddresses.firstOrNull()?.ip ?: bindHost
                val cardTitle = when {
                    relayActive -> stringResource(R.string.home_proxy_fixed_port_title)
                    hasCreds -> stringResource(R.string.home_proxy_creds_title)
                    else -> stringResource(R.string.home_proxy_endpoints_title)
                }
                val cardSummary = when {
                    relayActive && hasCreds -> stringResource(
                        R.string.home_proxy_fixed_port_auth_body,
                        displaySocksPort,
                        user.orEmpty(),
                        pass.orEmpty()
                    )
                    relayActive -> fmtDigits(
                        stringResource(
                            R.string.home_proxy_fixed_port_body,
                            displaySocksPort
                        )
                    )
                    hasCreds -> stringResource(
                        R.string.home_proxy_creds_body,
                        displaySocksPort,
                        httpPart,
                        user.orEmpty(),
                        pass.orEmpty()
                    )
                    else -> fmtDigits(
                        stringResource(
                            R.string.home_proxy_endpoints_body,
                            bindHost,
                            displaySocksPort,
                            httpPart
                        )
                    )
                }
                val copyLabel = if (hasCreds) {
                    stringResource(R.string.home_proxy_creds_copy)
                } else {
                    stringResource(R.string.home_proxy_endpoints_copy)
                }
                val copiedMsg = if (hasCreds) {
                    stringResource(R.string.home_proxy_creds_copied)
                } else {
                    stringResource(R.string.home_proxy_endpoints_copied)
                }
                val clipValue = if (hasCreds) {
                    "127.0.0.1:$displaySocksPort ($user:$pass)"
                } else {
                    "$primaryLanIp:$displaySocksPort" + (status.httpPort?.let { " / $primaryLanIp:$it" } ?: "")
                }

                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .testTag("proxy_credentials_card")
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(GlassIcons.Lock, contentDescription = null, tint = look.accent, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = cardTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = look.textPrimary
                                )
                            }
                            TextButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Nova Proxy", clipValue))
                                    onPostMessage(copiedMsg)
                                },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .tvFocusVisual(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.04f)
                            ) {
                                Icon(GlassIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(copyLabel)
                            }
                        }
                        Text(
                            text = cardSummary,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = look.textSecondary
                        )
                        if (relayActive && status.fixedRelayPortFallbackUsed) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = fmtDigits(
                                    stringResource(
                                        R.string.settings_fixed_socks_port_fallback,
                                        status.fixedRelayRequestedPort,
                                        displaySocksPort
                                    )
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.warning,
                                modifier = Modifier.testTag("home_fixed_socks_fallback_notice")
                            )
                        }
                        if (relayActive) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val tgUri = android.net.Uri.Builder()
                                .scheme("tg")
                                .authority("socks")
                                .appendQueryParameter("server", "127.0.0.1")
                                .appendQueryParameter("port", displaySocksPort.toString())
                                .apply {
                                    if (hasCreds) {
                                        appendQueryParameter("user", user.orEmpty())
                                        appendQueryParameter("pass", pass.orEmpty())
                                    }
                                }
                                .build()
                            GlassCapsuleButton(
                                text = stringResource(R.string.home_proxy_open_telegram),
                                icon = GlassIcons.Link,
                                onClick = {
                                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, tgUri)
                                    if (!app.novavpn.core.DevicePlatform.safeStartActivity(context, intent)) {
                                        onPostMessage(context.getString(R.string.msg_no_app_available))
                                    }
                                },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("home_open_telegram_socks_btn")
                            )
                        }
                        if (status.lanShareActive) {
                            Spacer(modifier = Modifier.height(8.dp))
                            if (lanAddresses.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.home_lan_share_reachable),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = look.accent
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                lanAddresses.forEach { addr ->
                                    val label = when {
                                        LanShareHelper.isHotspotOrWifi(addr.iface) -> stringResource(R.string.home_lan_wifi_hotspot)
                                        LanShareHelper.isUsbOrEthernet(addr.iface) -> stringResource(R.string.home_lan_usb_eth)
                                        else -> addr.iface
                                    }
                                    val httpSuffix = status.httpPort?.let { " / :$it" } ?: ""
                                    val endpointLine = "$label: ${addr.ip}:$displaySocksPort$httpSuffix"
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .tvFocusable(
                                                shape = RoundedCornerShape(10.dp),
                                                scaleOnFocus = 1.02f,
                                                onClick = {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                    cm?.setPrimaryClip(ClipData.newPlainText("Nova LAN Proxy", "${addr.ip}:$displaySocksPort"))
                                                    onPostMessage(copiedMsg)
                                                }
                                            )
                                            .padding(horizontal = 6.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = fmtDigits(endpointLine),
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = look.textPrimary
                                        )
                                        Icon(
                                            imageVector = GlassIcons.Copy,
                                            contentDescription = copyLabel,
                                            tint = look.textMuted,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            } else {
                                val hints = LanShareHelper.fallbackHints
                                    .distinctBy { it.ip }
                                    .joinToString(" · ") { "${it.ip}:$displaySocksPort" }
                                Text(
                                    text = fmtDigits("${stringResource(R.string.home_lan_share_hint)} $hints"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textMuted
                                )
                            }
                        }
                    }
                }
            }
        }

        // Small Home hint if notifications denied (at most once per app start)
        if (showNotificationDeniedHint) {
            item(key = "home_notification_hint") {
                val deniedTwice = settings.notificationDenialCount >= 2
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .testTag("home_notification_denied_hint"),
                    tintOverride = look.warning.copy(alpha = 0.12f)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = GlassIcons.Bell,
                                contentDescription = null,
                                tint = look.warning,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.home_notif_denied_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.home_dismiss),
                                onClick = onDismissNotificationHint,
                                modifier = Modifier.testTag("home_notif_hint_dismiss")
                            )
                            GlassCapsuleButton(
                                text = stringResource(
                                    if (deniedTwice) R.string.home_notif_open_settings
                                    else R.string.fix_allow_alerts
                                ),
                                icon = GlassIcons.Bell,
                                prominent = true,
                                onClick = {
                                    if (deniedTwice) onOpenNotificationSettings()
                                    else onRequestNotifications()
                                },
                                modifier = Modifier.testTag("home_notif_hint_action")
                            )
                        }
                    }
                }
            }
        }

        // Error & actionable suggestion banner
        if (!status.errorMessage.isNullOrBlank()) {
            item {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth(),
                    tintOverride = look.danger.copy(alpha = 0.14f)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(GlassIcons.Warning, contentDescription = null, tint = look.danger, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.home_connection_failure),
                                style = MaterialTheme.typography.titleMedium,
                                color = look.danger
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = status.errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textPrimary
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.home_dismiss),
                                onClick = onDismissError
                            )
                            if (status.suggestedFix == SuggestedFixAction.TRY_SMART_AUTO) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fix_retry_again),
                                    icon = GlassIcons.Refresh,
                                    onClick = onToggleConnect,
                                    modifier = Modifier.testTag("home_retry_manual_button")
                                )
                            }
                            if (status.suggestedFix != SuggestedFixAction.NONE) {
                                GlassCapsuleButton(
                                    text = suggestedFixLabel(status.suggestedFix),
                                    icon = GlassIcons.Wand,
                                    prominent = true,
                                    onClick = { onSuggestedFixClick(status.suggestedFix) },
                                    modifier = Modifier.testTag("home_suggested_fix_button")
                                )
                            }
                        }
                    }
                }
            }
        }

        // Unstable line demotion / fallback notice banner with one-tap Retry
        val unstableNotice = status.unstableRouteNotice
        if (!unstableNotice.isNullOrBlank()) {
            item(key = "unstable_route_banner") {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .testTag("unstable_route_banner"),
                    tintOverride = look.warning.copy(alpha = 0.14f)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(GlassIcons.Warning, contentDescription = null, tint = look.warning, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = unstableNotice,
                                style = MaterialTheme.typography.bodyMedium,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (status.canRetryPreferredRoute) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.action_retry_preferred),
                                    icon = GlassIcons.Refresh,
                                    prominent = true,
                                    onClick = onRetryUnstableRoute,
                                    modifier = Modifier.testTag("retry_preferred_route_button")
                                )
                            }
                        }
                    }
                }
            }
        }

        // Zone 3A: Unified Live Telemetry & Active Route Card
        if (settings.glass.homeSpeed || settings.glass.homeCard) {
            item {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                ) {
                    Column {
                        if (settings.glass.homeCard) {
                            val isSmartAuto = activeProfile?.routeChain == RouteChain.SMART_AUTO || status.activeRoute == RouteChain.SMART_AUTO
                            val activeCarrierText = when {
                                status.activeMasqueOverH2 == true -> "H2"
                                status.activeMasqueOverH2 == false -> "H3"
                                activeProfile?.masqueOverH2 == true -> "H2"
                                activeProfile?.masqueOverH2 == false -> "H3"
                                else -> status.activeProtocol.name.replace("_", "-")
                            }
                            val profileSubtitle = if (isSmartAuto) {
                                "${stringResource(R.string.route_smart_auto_short)} · $activeCarrierText"
                            } else {
                                "${status.activeRoute.name.replace("_", " ")} · ${status.activeProtocol.name.replace("_", "-")}"
                            }
                            GlassRow(
                                title = activeProfile?.name ?: status.activeProfileName,
                                subtitle = profileSubtitle,
                                icon = GlassIcons.Routing,
                                iconTint = look.accent,
                                onClick = onSelectProfileClick,
                                modifier = Modifier.testTag("home_profile_row")
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (isSmartAuto && status.autoSwitchedCarrier) {
                                        GlassBadge(
                                            text = stringResource(R.string.auto_switched_carrier_badge),
                                            color = look.secondaryAccent,
                                            modifier = Modifier.testTag("home_auto_switched_badge")
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.home_switch),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = look.accent
                                    )
                                    Icon(
                                        imageVector = GlassIcons.ChevronRight,
                                        contentDescription = null,
                                        tint = look.textMuted,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        if (settings.glass.homeCard && settings.glass.homeSpeed) {
                            GlassDivider()
                        }

                        if (settings.glass.homeSpeed) {
                            val statsLive = status.trafficStatsAvailable ||
                                (status.state != VpnState.CONNECTED && status.state != VpnState.DEGRADED)
                            val operatorDisplay = remember(status.activeOperatorName, settings.manualOperatorOverride, faUi) {
                                status.activeOperatorName.ifBlank {
                                    OperatorConfigCatalog.presetFor(settings.manualOperatorOverride).let {
                                        if (faUi) it.displayNameFa else it.displayNameEn
                                    }
                                }
                            }
                            HomeLiveTelemetryBlock(
                                statsLive = statsLive,
                                downSpeedBps = status.downSpeedBps,
                                upSpeedBps = status.upSpeedBps,
                                sessionDownBytes = status.sessionDownBytes,
                                sessionUpBytes = status.sessionUpBytes,
                                pingMs = status.pingMs,
                                operatorLabel = operatorDisplay,
                                speedHistory = speedHistory
                            )
                        }

                        if (settings.glass.homeCard) {
                            GlassDivider()
                            val exitTitle = when {
                                !status.exitIp.isNullOrBlank() && status.exitCountryVerified ->
                                    "${countryCodeToFlag(status.exitCountryCode)} ${status.exitIp}"
                                !status.exitIp.isNullOrBlank() ->
                                    "${status.exitIp} · ${stringResource(R.string.home_exit_country_unverified)}"
                                (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED) ->
                                    stringResource(R.string.home_exit_country_unverified)
                                else -> stringResource(R.string.home_exit_ip_unknown)
                            }
                            val lastDropPrefix = if (status.lastDropReason != DropReason.NONE && status.lastDropReason != DropReason.USER_DISCONNECTED) {
                                stringResource(R.string.home_last_drop, status.lastDropReason.name)
                            } else null
                            val exitSub = buildString {
                                status.exitCity?.takeIf { status.exitCountryVerified }?.let { append("$it · ") }
                                if (lastDropPrefix != null) {
                                    append(lastDropPrefix)
                                } else {
                                    append(
                                        if (status.lanShareActive) "LAN Proxy: 0.0.0.0:${status.socksPort}"
                                        else "SOCKS5 127.0.0.1:${status.socksPort}"
                                    )
                                }
                            }
                            val agoText = if (telemetryUpdatedAtMs > 0L) {
                                val diffSec = ((nowMs - telemetryUpdatedAtMs) / 1000L).coerceAtLeast(0L)
                                when {
                                    diffSec < 10L -> stringResource(R.string.home_updated_just_now)
                                    diffSec < 60L -> fmtDigits(stringResource(R.string.home_updated_ago_sec, diffSec.toInt()))
                                    else -> fmtDigits(stringResource(R.string.home_updated_ago_min, (diffSec / 60L).toInt()))
                                }
                            } else null

                            val requestedExitCc = (status.connectionExit?.requestedCountry?.takeIf { it.isNotBlank() }
                                ?: activeProfile?.effectiveExitCountry)
                                ?.trim()
                                ?.takeIf { it.matches(Regex("^[A-Za-z]{2}$")) }
                                ?.uppercase()
                            val actualExitCc = (status.connectionExit?.actualCountry?.takeIf { it.isNotBlank() }
                                ?: status.exitCountryCode?.takeIf { status.exitCountryVerified && it.isNotBlank() })
                                ?.trim()
                                ?.uppercase()
                            val showExitMismatch = requestedExitCc != null &&
                                actualExitCc != null &&
                                requestedExitCc != actualExitCc
                            val exitChipText = when {
                                status.state != VpnState.CONNECTED && status.state != VpnState.DEGRADED -> null
                                actualExitCc != null && requestedExitCc != null && actualExitCc == requestedExitCc ->
                                    stringResource(R.string.home_exit_chip_verified, actualExitCc)
                                actualExitCc != null && requestedExitCc != null && actualExitCc != requestedExitCc ->
                                    stringResource(R.string.home_exit_chip_mismatch, actualExitCc)
                                actualExitCc != null ->
                                    stringResource(R.string.home_exit_chip_auto_fast, actualExitCc)
                                requestedExitCc == null ->
                                    stringResource(R.string.home_exit_chip_auto_fast, "IR")
                                else -> null
                            }

                            GlassRow(
                                title = exitTitle,
                                subtitle = exitSub,
                                icon = GlassIcons.Globe,
                                iconTint = if (showExitMismatch) look.warning else look.secondaryAccent,
                                onClick = onRefreshTelemetry
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (exitChipText != null) {
                                        GlassBadge(
                                            text = exitChipText,
                                            color = when {
                                                showExitMismatch -> look.warning
                                                requestedExitCc != null && actualExitCc == requestedExitCc -> look.success
                                                else -> look.accent
                                            },
                                            modifier = Modifier.testTag("home_exit_verified_chip")
                                        )
                                    }
                                    when {
                                        testingTelemetry -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = look.accent
                                            )
                                        }
                                        agoText != null -> {
                                            Text(
                                                text = agoText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = look.textMuted
                                            )
                                        }
                                    }
                                }
                            }

                            GlassDivider()
                            GlassRow(
                                title = stringResource(R.string.home_technical_details),
                                subtitle = status.activeTunEngine.displayLabel(),
                                icon = GlassIcons.Sliders,
                                iconTint = look.textSecondary,
                                onClick = { technicalDetailsExpanded = !technicalDetailsExpanded },
                                modifier = Modifier.testTag("home_technical_details_toggle")
                            ) {
                                Icon(
                                    imageVector = GlassIcons.ChevronRight,
                                    contentDescription = stringResource(R.string.home_technical_details),
                                    tint = look.textMuted,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .rotate(if (technicalDetailsExpanded) 90f else 0f)
                                )
                            }
                            AnimatedVisibility(visible = technicalDetailsExpanded) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "${status.activeRoute.name} · ${status.activeProtocol.name} · ${status.activeTunEngine.displayLabel()}",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                        color = look.textSecondary
                                    )
                                    if (!status.activeSni.isNullOrBlank()) {
                                        Text(
                                            text = "SNI: ${status.activeSni}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = look.textMuted
                                        )
                                    }
                                    if (status.trafficStatsSource.isNotBlank()) {
                                        Text(
                                            text = "Stats: ${status.trafficStatsSource}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = look.textMuted
                                        )
                                    }
                                    if (!status.tunnelValidationNote.isNullOrBlank()) {
                                        Text(
                                            text = status.tunnelValidationNote,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.warning
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Zone 3A-bis: Mobile Operator Selector (strictly separate from Exit Country)
        item {
            GlassCard(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .testTag("home_operator_picker")
            ) {
                Column(modifier = Modifier.padding(vertical = 12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.home_operator_label),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = look.textPrimary
                            )
                            Text(
                                text = stringResource(R.string.home_operator_exit_country_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val operatorOptions = listOf(
                            OperatorId.AUTO to R.string.home_operator_auto,
                            OperatorId.MCI to R.string.home_operator_mci,
                            OperatorId.IRANCELL to R.string.home_operator_irancell,
                            OperatorId.RIGHTEL to R.string.home_operator_rightel,
                            OperatorId.OTHER to R.string.home_operator_other
                        )
                        items(operatorOptions, key = { it.first.name }) { (opId, labelRes) ->
                            GlassOptionPill(
                                label = stringResource(labelRes),
                                selected = settings.manualOperatorOverride == opId,
                                onClick = { onSelectOperatorOverride(opId) },
                                modifier = Modifier.testTag("home_operator_pill_${opId.name.lowercase()}")
                            )
                        }
                    }
                    val showMciHint = settings.manualOperatorOverride == OperatorId.MCI ||
                        (settings.manualOperatorOverride == OperatorId.AUTO && status.activeOperator == OperatorId.MCI)
                    if (showMciHint) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.home_operator_mci_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary,
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .testTag("home_operator_mci_hint")
                        )
                    }
                }
            }
        }

        // Zone 3B: Single Exit Country Capsule (U3)
        item {
            val activeExitCc = activeProfile?.effectiveExitCountry
                ?.trim()
                ?.takeIf { it.matches(Regex("^[A-Za-z]{2}$")) }
                ?.uppercase()
                .orEmpty()
            val effectiveMode = when {
                activeExitCc.isEmpty() -> HomeExitMode.IR_FAST
                settings.homeExitMode == HomeExitMode.COUNTRY_H3 -> HomeExitMode.COUNTRY_H3
                settings.homeExitMode == HomeExitMode.COUNTRY_PSIPHON -> HomeExitMode.COUNTRY_PSIPHON
                activeProfile?.routeChain == RouteChain.AETHER_PSIPHON || activeProfile?.masqueOverH2 == true ->
                    HomeExitMode.COUNTRY_PSIPHON
                else -> HomeExitMode.COUNTRY_H3
            }
            val currentRegion = if (activeExitCc.isNotEmpty()) PsiphonRegions.find(activeExitCc) else null
            val countryName = currentRegion?.let { if (faUi) it.nameFa else it.nameEn } ?: activeExitCc
            val capsuleLabel = when (effectiveMode) {
                HomeExitMode.IR_FAST -> stringResource(R.string.home_exit_capsule_ir_fast)
                HomeExitMode.COUNTRY_H3 ->
                    "${countryCodeToFlag(activeExitCc)} $countryName · ${stringResource(R.string.home_exit_mode_tag_fast)}"
                HomeExitMode.COUNTRY_PSIPHON ->
                    "${countryCodeToFlag(activeExitCc)} $countryName · ${stringResource(R.string.home_exit_mode_tag_compat)}"
            }
            val capsuleSub = when (effectiveMode) {
                HomeExitMode.IR_FAST -> stringResource(R.string.home_exit_ir_fast_notice)
                HomeExitMode.COUNTRY_H3 -> stringResource(R.string.home_exit_opt_h3_sub)
                HomeExitMode.COUNTRY_PSIPHON -> stringResource(R.string.home_exit_opt_psiphon_sub)
            }
            val reqCcChip = (status.connectionExit?.requestedCountry?.takeIf { it.isNotBlank() }
                ?: activeExitCc.takeIf { it.isNotEmpty() })
            val actCcChip = (status.connectionExit?.actualCountry?.takeIf { it.isNotBlank() }
                ?: status.exitCountryCode?.takeIf { status.exitCountryVerified && it.isNotBlank() })
                ?.trim()?.uppercase()
            val chipMismatch = !reqCcChip.isNullOrBlank() && !actCcChip.isNullOrBlank() && !reqCcChip.equals(actCcChip, true)
            val inlineExitChip = when {
                status.state != VpnState.CONNECTED && status.state != VpnState.DEGRADED -> null
                !actCcChip.isNullOrBlank() && !reqCcChip.isNullOrBlank() && actCcChip.equals(reqCcChip, true) ->
                    stringResource(R.string.home_exit_chip_verified, actCcChip)
                chipMismatch ->
                    stringResource(R.string.home_exit_chip_mismatch, actCcChip!!)
                !actCcChip.isNullOrBlank() ->
                    stringResource(R.string.home_exit_chip_auto_fast, actCcChip)
                effectiveMode == HomeExitMode.IR_FAST ->
                    stringResource(R.string.home_exit_chip_auto_fast, "IR")
                else -> null
            }

            GlassCard(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .testTag("home_country_picker_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(look.fill2)
                            .border(1.dp, look.separator, RoundedCornerShape(50))
                            .tvFocusable(
                                shape = RoundedCornerShape(50),
                                scaleOnFocus = 1.02f,
                                role = Role.Button,
                                onClick = { showCountrySheet = true }
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("home_exit_capsule_button"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            look.accent.copy(alpha = 0.30f),
                                            look.secondaryAccent.copy(alpha = 0.22f)
                                        )
                                    )
                                )
                                .border(0.9.dp, look.accent.copy(alpha = 0.55f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = GlassIcons.Globe,
                                contentDescription = null,
                                tint = if (look.isDark) MornyePalette.Mist else MornyePalette.DeepTeal,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = capsuleLabel,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = look.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = capsuleSub,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = GlassIcons.ChevronRight,
                            contentDescription = stringResource(R.string.home_country_picker_title),
                            tint = look.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    if (inlineExitChip != null) {
                        GlassBadge(
                            text = inlineExitChip,
                            color = when {
                                chipMismatch -> look.warning
                                !reqCcChip.isNullOrBlank() && actCcChip.equals(reqCcChip, true) -> look.success
                                else -> look.accent
                            },
                            modifier = Modifier.testTag("home_exit_capsule_status_chip")
                        )
                    }
                }
            }
        }
    }

    if (showCountrySheet) {
        val activeExitCc = activeProfile?.effectiveExitCountry
            ?.trim()
            ?.takeIf { it.matches(Regex("^[A-Za-z]{2}$")) }
            ?.uppercase()
            .orEmpty()
        val effectiveMode = if (activeExitCc.isEmpty()) HomeExitMode.IR_FAST else settings.homeExitMode
        val quicDeadOrBlocked = (networkProfile != null && !networkProfile.quicReachable) || h3BlockedOnNetwork
        ExitModePickerSheet(
            selectedMode = effectiveMode,
            selectedCountryCode = activeExitCc,
            quicDeadOrBlocked = quicDeadOrBlocked,
            faUi = faUi,
            onSelectModeAndCountry = { mode, code ->
                showCountrySheet = false
                onSelectExitModeAndConnect(mode, code)
            },
            onOpenAdvancedProfiles = {
                showCountrySheet = false
                onSelectProfileClick()
            },
            onDismiss = { showCountrySheet = false }
        )
    }
}

@Composable
private fun HeaderModeTogglePill(
    mode: VpnMode,
    onSelect: (VpnMode) -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val haptic = LocalHapticFeedback.current
    val capsule = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .liquidGlass(shape = capsule, elevated = true, backdrop = LocalGlassChrome.current?.wall)
            .then(if (isTv) Modifier.focusGroup() else Modifier)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        listOf(
            VpnMode.VPN to R.string.home_mode_vpn_short,
            VpnMode.PROXY_ONLY to R.string.home_mode_proxy_short
        ).forEach { (itemMode, resId) ->
            val selected = mode == itemMode
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 36.dp)
                    .clip(capsule)
                    .background(
                        if (selected) {
                            Brush.horizontalGradient(
                                listOf(
                                    look.accent.copy(alpha = if (look.isDark) 0.42f else 0.28f),
                                    look.secondaryAccent.copy(alpha = if (look.isDark) 0.30f else 0.18f)
                                )
                            )
                        } else {
                            Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        }
                    )
                    .then(
                        if (selected) Modifier.border(
                            width = 0.85.dp,
                            color = look.accent.copy(alpha = 0.65f),
                            shape = capsule
                        ) else Modifier
                    )
                    .tvFocusable(
                        shape = capsule,
                        scaleOnFocus = 1.05f,
                        role = Role.Tab,
                        onClick = {
                            if (!selected) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(itemMode)
                            }
                        }
                    )
                    .padding(horizontal = 11.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(resId),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) look.textPrimary else look.textSecondary,
                    maxLines = 1
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExitModePickerSheet(
    selectedMode: HomeExitMode,
    selectedCountryCode: String,
    quicDeadOrBlocked: Boolean,
    faUi: Boolean,
    onSelectModeAndCountry: (HomeExitMode, String) -> Unit,
    onOpenAdvancedProfiles: () -> Unit,
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val context = LocalContext.current
    val firstFocus = remember { FocusRequester() }

    val supportedCodes = remember(context) {
        ExitCountryCatalog.supportedCountries(context).sorted()
    }
    var pendingGridMode by remember(selectedMode, quicDeadOrBlocked) {
        mutableStateOf(
            when (selectedMode) {
                HomeExitMode.COUNTRY_H3 -> if (quicDeadOrBlocked) null else HomeExitMode.COUNTRY_H3
                HomeExitMode.COUNTRY_PSIPHON -> HomeExitMode.COUNTRY_PSIPHON
                HomeExitMode.IR_FAST -> null
            }
        )
    }

    GlassSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.home_exit_sheet_title),
        icon = GlassIcons.Globe,
        initialFocusRequester = firstFocus
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = if (isTv) 320.dp else 540.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Option 1: Custom country — fast (H3)
            ExitModeOptionCard(
                title = stringResource(R.string.home_exit_opt_h3_title),
                subtitle = if (quicDeadOrBlocked) {
                    stringResource(R.string.home_exit_quic_blocked_reason)
                } else {
                    stringResource(R.string.home_exit_opt_h3_sub)
                },
                badgeText = if (!quicDeadOrBlocked) stringResource(R.string.home_exit_recommended_badge) else null,
                selected = pendingGridMode == HomeExitMode.COUNTRY_H3,
                enabled = !quicDeadOrBlocked,
                onClick = { pendingGridMode = HomeExitMode.COUNTRY_H3 },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_exit_opt_h3")
                    .then(
                        if (!quicDeadOrBlocked) Modifier.tvFocusVisual(
                            shape = RoundedCornerShape(18.dp),
                            scaleOnFocus = 1.02f,
                            focusRequester = firstFocus
                        ) else Modifier
                    )
            )

            // Option 2: Custom country — compatible (Psiphon)
            ExitModeOptionCard(
                title = stringResource(R.string.home_exit_opt_psiphon_title),
                subtitle = stringResource(R.string.home_exit_opt_psiphon_sub),
                badgeText = if (quicDeadOrBlocked) stringResource(R.string.home_exit_recommended_badge) else null,
                selected = pendingGridMode == HomeExitMode.COUNTRY_PSIPHON,
                enabled = true,
                onClick = { pendingGridMode = HomeExitMode.COUNTRY_PSIPHON },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_exit_opt_psiphon")
                    .then(
                        if (quicDeadOrBlocked) Modifier.tvFocusVisual(
                            shape = RoundedCornerShape(18.dp),
                            scaleOnFocus = 1.02f,
                            focusRequester = firstFocus
                        ) else Modifier
                    )
            )

            // Option 3: Iran IP — fastest (WG / H2)
            ExitModeOptionCard(
                title = stringResource(R.string.home_exit_opt_ir_fast_title),
                subtitle = stringResource(R.string.home_exit_opt_ir_fast_sub),
                badgeText = null,
                selected = pendingGridMode == null && selectedMode == HomeExitMode.IR_FAST,
                enabled = true,
                onClick = { onSelectModeAndCountry(HomeExitMode.IR_FAST, "") },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("home_exit_opt_ir_fast")
            )

            // Country flag grid for H3 / Psiphon modes
            val gridMode = pendingGridMode
            AnimatedVisibility(visible = gridMode != null) {
                if (gridMode != null) {
                    val gridRows = remember(supportedCodes) { supportedCodes.chunked(3) }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = if (isTv) 150.dp else 250.dp)
                            .testTag("home_exit_country_grid"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(gridRows) { rowCodes ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowCodes.forEach { code ->
                                    val info = remember(code) {
                                        PsiphonRegions.ALL.firstOrNull { it.code.equals(code, ignoreCase = true) }
                                    }
                                    val isSelected = selectedMode == gridMode &&
                                        selectedCountryCode.equals(code, ignoreCase = true)
                                    val shape = RoundedCornerShape(14.dp)
                                    val source = remember { MutableInteractionSource() }
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 52.dp)
                                            .glassPress(source, scale = 0.96f)
                                            .clip(shape)
                                            .background(if (isSelected) look.accent.copy(alpha = 0.22f) else look.fill2)
                                            .border(
                                                width = 1.dp,
                                                color = if (isSelected) look.accent.copy(alpha = 0.72f) else look.separator,
                                                shape = shape
                                            )
                                            .tvFocusable(
                                                shape = shape,
                                                scaleOnFocus = 1.03f,
                                                interactionSource = source,
                                                indication = ripple(color = look.accent),
                                                role = Role.Button,
                                                onClick = { onSelectModeAndCountry(gridMode, code) }
                                            )
                                            .padding(horizontal = 8.dp, vertical = 8.dp)
                                            .testTag("home_exit_country_${code.lowercase()}"),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = "${countryCodeToFlag(code)} $code",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                            color = look.textPrimary,
                                            maxLines = 1
                                        )
                                        if (info != null) {
                                            Text(
                                                text = if (faUi) info.nameFa else info.nameEn,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = look.textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                repeat(3 - rowCodes.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

            // Bottom link to Profiles
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .tvFocusable(
                        shape = RoundedCornerShape(14.dp),
                        scaleOnFocus = 1.02f,
                        role = Role.Button,
                        onClick = onOpenAdvancedProfiles
                    )
                    .padding(horizontal = 8.dp, vertical = 8.dp)
                    .testTag("home_exit_advanced_profiles_link"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.home_exit_advanced_profiles_link),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = look.accent
                )
            }
        }
    }
}

@Composable
private fun ExitModeOptionCard(
    title: String,
    subtitle: String,
    badgeText: String?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(18.dp)
    val bg = when {
        !enabled -> look.fill2.copy(alpha = 0.4f)
        selected -> look.accent.copy(alpha = 0.2f)
        else -> look.fill2
    }
    val borderColor = when {
        !enabled -> look.separator.copy(alpha = 0.4f)
        selected -> look.accent.copy(alpha = 0.72f)
        else -> look.separator
    }

    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 64.dp)
            .alpha(if (enabled) 1f else 0.52f)
            .then(if (enabled) Modifier.glassPress(source, scale = 0.98f) else Modifier)
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .then(
                if (enabled) {
                    Modifier.tvFocusable(
                        shape = shape,
                        scaleOnFocus = 1.02f,
                        interactionSource = source,
                        indication = ripple(color = look.accent),
                        role = Role.Button,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onClick()
                        }
                    )
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!badgeText.isNullOrBlank()) {
                    GlassBadge(
                        text = badgeText,
                        color = look.success
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (!enabled) look.warning else look.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected && enabled) {
            Icon(
                imageVector = GlassIcons.CheckCircle,
                contentDescription = null,
                tint = look.accent,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun suggestedFixLabel(action: SuggestedFixAction): String = when (action) {
    SuggestedFixAction.GRANT_VPN_PERMISSION -> stringResource(R.string.fix_grant_vpn)
    SuggestedFixAction.GRANT_NOTIFICATION_PERMISSION -> stringResource(R.string.fix_allow_alerts)
    SuggestedFixAction.OPEN_BATTERY_SETTINGS -> stringResource(R.string.fix_battery)
    SuggestedFixAction.OPEN_VPN_SETTINGS -> stringResource(R.string.fix_vpn_settings)
    SuggestedFixAction.RUN_DIAGNOSTICS -> stringResource(R.string.fix_diagnostics)
    SuggestedFixAction.APPLY_SAFE_FIX -> stringResource(R.string.fix_apply_safe)
    SuggestedFixAction.SWITCH_TO_HEV_TUN -> stringResource(R.string.fix_hev_tun)
    SuggestedFixAction.RESET_PORTS -> stringResource(R.string.fix_reset_ports)
    SuggestedFixAction.FRESH_SCAN -> stringResource(R.string.fix_fresh_scan)
    SuggestedFixAction.TRY_SMART_AUTO -> stringResource(R.string.fix_try_smart_auto)
    SuggestedFixAction.NONE -> ""
}

@Composable
private fun HomeUptimeTimer(uptimeSeconds: Long) {
    val look = LocalGlassLook.current
    Row(
        modifier = Modifier
            .padding(top = 10.dp)
            .clip(CircleShape)
            .background(if (look.isDark) Color.Black.copy(alpha = 0.30f) else Color.White.copy(alpha = 0.70f))
            .border(0.9.dp, look.cardBorder, CircleShape)
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag("home_uptime_timer"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = GlassIcons.Timer,
            contentDescription = null,
            tint = look.accent,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = fmtDigits(formatDurationHms(uptimeSeconds)),
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = JetBrainsMonoFamily,
                fontWeight = FontWeight.SemiBold
            ),
            color = look.textPrimary
        )
    }
}

@Composable
private fun HomeLiveTelemetryBlock(
    statsLive: Boolean,
    downSpeedBps: Long,
    upSpeedBps: Long,
    sessionDownBytes: Long,
    sessionUpBytes: Long,
    pingMs: Int?,
    operatorLabel: String,
    speedHistory: List<Pair<Long, Long>>
) {
    val look = LocalGlassLook.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp)
            .testTag("home_live_telemetry_block")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            TelemetryStatColumn(
                modifier = Modifier.weight(1f),
                icon = GlassIcons.Down,
                iconTint = look.accent,
                label = stringResource(R.string.home_download_tunnel),
                primaryValue = if (statsLive) fmtDigits(formatSpeedRate(downSpeedBps)) else "—",
                secondaryValue = if (statsLive) fmtDigits(formatBytes(sessionDownBytes)) else ""
            )
            TelemetryStatColumn(
                modifier = Modifier.weight(1f),
                icon = GlassIcons.Gauge,
                iconTint = look.pingColor(pingMs),
                label = stringResource(R.string.home_ping),
                primaryValue = pingMs?.let { fmtDigits("$it ms") } ?: "—",
                secondaryValue = ""
            )
            TelemetryStatColumn(
                modifier = Modifier.weight(1f),
                icon = GlassIcons.Up,
                iconTint = look.secondaryAccent,
                label = stringResource(R.string.home_upload_tunnel),
                primaryValue = if (statsLive) fmtDigits(formatSpeedRate(upSpeedBps)) else "—",
                secondaryValue = if (statsLive) fmtDigits(formatBytes(sessionUpBytes)) else ""
            )
        }
        if (!statsLive) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.home_traffic_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        } else if (speedHistory.size >= 2) {
            Spacer(modifier = Modifier.height(10.dp))
            val sparkShape = mornyeSquircle(16.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(sparkShape)
                    .background(if (look.isDark) Color.Black.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.54f))
                    .border(0.75.dp, look.separator, sparkShape)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                SpeedSparkline(samples = speedHistory)
            }
        }
    }
}

@Composable
private fun TelemetryStatColumn(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    label: String,
    primaryValue: String,
    secondaryValue: String
) {
    val look = LocalGlassLook.current
    val tileShape = mornyeSquircle(16.dp)
    Column(
        modifier = modifier
            .clip(tileShape)
            .background(
                if (look.isDark) Color.Black.copy(alpha = 0.24f)
                else Color.White.copy(alpha = 0.58f)
            )
            .border(
                width = 0.75.dp,
                color = if (look.isDark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.80f),
                shape = tileShape
            )
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(iconTint.copy(alpha = if (look.isDark) 0.22f else 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(15.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = look.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = primaryValue,
            style = MaterialTheme.typography.titleSmall.copy(
                fontFamily = JetBrainsMonoFamily,
                fontWeight = FontWeight.Bold
            ),
            color = look.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (secondaryValue.isNotBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = secondaryValue,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                color = look.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

