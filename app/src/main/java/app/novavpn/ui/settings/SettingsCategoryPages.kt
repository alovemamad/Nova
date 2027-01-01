// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.DevicePlatform
import app.novavpn.core.net.GitHubUpdater
import app.novavpn.core.net.LanShareHelper
import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.ui.about.WhatsNew
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.TopBarFrostOverlay
import app.novavpn.ui.glass.layerBackdrop
import app.novavpn.ui.glass.rememberLayerBackdrop
import app.novavpn.ui.glass.rememberTopBarFrostProgress
import app.novavpn.ui.glass.tvReadOnlyFocusable
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import com.example.BuildConfig
import com.example.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsNetworkPage(
    settings: AppSettings,
    runtimeStatus: VpnRuntimeStatus,
    activeMtu: Int?,
    networkProfile: NetworkProfile?,
    geoResources: List<GeoResourceItem>,
    unresolvedGeoTags: List<String>,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onOpenUnifiedDiagnostics: () -> Unit,
    onOpenSplitPicker: () -> Unit,
    onOpenGeoResources: () -> Unit,
    onOpenExtensions: () -> Unit,
    onReconfigureFixedRelay: () -> Unit,
    onTestLanReachability: ((String) -> Unit) -> Unit,
    onPostMessage: (String) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }

    LaunchedEffect(scrollToRowId) {
        val target = scrollToRowId ?: return@LaunchedEffect
        val idx = when (target) {
            SettingsRowIds.NET_OPERATOR,
            SettingsRowIds.NET_OPERATOR_KEY,
            SettingsRowIds.NET_EXIT_INFO,
            SettingsRowIds.NET_ACTIVE_MTU,
            SettingsRowIds.NET_PROFILE_SUMMARY -> 1
            SettingsRowIds.NET_DIAGNOSE,
            SettingsRowIds.NET_SPLIT_TUNNEL,
            SettingsRowIds.NET_GEO_RESOURCES,
            SettingsRowIds.NET_EXTENSIONS -> 2
            SettingsRowIds.NET_LAN_SHARE -> 3
            else -> 4
        }
        listState.animateScrollToItem(idx)
        onScrollHandled()
    }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    val netBackdrop = rememberLayerBackdrop()
    val netFrost = rememberTopBarFrostProgress(listState = listState)
    val palette = NovaPalette.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(netBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "topbar") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(92.dp)
                )
            }

        // Status info (read-only with tap-to-copy)
        item(key = "group_status") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_network_status),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsInfoRow(
                    title = stringResource(R.string.settings_net_detected_operator),
                    value = runtimeStatus.activeOperatorName.ifBlank { "—" },
                    icon = GlassIcons.Antenna,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.NET_OPERATOR
                )
                GlassDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.settings_net_operator_key),
                    value = networkProfile?.operatorKey?.ifBlank { "—" } ?: "—",
                    icon = GlassIcons.Globe,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.NET_OPERATOR_KEY
                )
                GlassDivider()
                val exitInfo = buildString {
                    val ip = runtimeStatus.exitIp?.takeIf { it.isNotBlank() } ?: "—"
                    append(ip)
                    val cc = runtimeStatus.exitCountryCode?.takeIf { it.isNotBlank() }
                    if (cc != null) append(" ($cc)")
                }
                SettingsInfoRow(
                    title = stringResource(R.string.settings_net_exit_info),
                    value = exitInfo,
                    icon = GlassIcons.Globe,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.NET_EXIT_INFO
                )
                GlassDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.settings_net_active_mtu),
                    value = activeMtu?.toString() ?: "—",
                    icon = GlassIcons.Layers,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.NET_ACTIVE_MTU
                )
                if (networkProfile != null) {
                    GlassDivider()
                    val profSummary = "QUIC=${if (networkProfile.quicReachable) "OK" else "NO"}, DoH=${if (networkProfile.dohReachable) "OK" else "NO"}, UDP=${networkProfile.udpScore}, IPv6=${if (networkProfile.ipv6Working) "OK" else "NO"}"
                    SettingsInfoRow(
                        title = stringResource(R.string.settings_net_profile_summary),
                        value = profSummary,
                        icon = GlassIcons.Shield,
                        onCopied = onPostMessage,
                        highlighted = highlightedRowId == SettingsRowIds.NET_PROFILE_SUMMARY
                    )
                }
            }
        }

        // Diagnostics & Routing (single canonical Diagnostics entry; AntiFilter moved to Connection > Advanced per H5/H6;
        // Firefox shortcut removed per H6 since Firefox VPN has its own top-level category row per H1)
        item(key = "group_routing") {
            val geoEmpty = geoResources.isEmpty()
            val hasGeoErrors = geoEmpty || geoResources.any { it.status == GeoResourceStatus.ERROR } || unresolvedGeoTags.isNotEmpty()
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_diagnostics_routing),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsLinkRow(
                    title = stringResource(R.string.settings_net_run_diagnose),
                    desc = stringResource(R.string.stats_diag_auto_network_operator, networkProfile?.operatorKey ?: "—"),
                    icon = GlassIcons.Shield,
                    iconTint = look.accent,
                    onClick = onOpenUnifiedDiagnostics,
                    highlighted = highlightedRowId == SettingsRowIds.NET_DIAGNOSE,
                    modifier = Modifier.testTag("settings_net_diagnose_row")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_split_tunnel),
                    desc = fmtDigits(stringResource(R.string.settings_apps_count, settings.splitTunnelMode.name, settings.splitTunnelPackages.size)),
                    icon = GlassIcons.Apps,
                    onClick = onOpenSplitPicker,
                    highlighted = highlightedRowId == SettingsRowIds.NET_SPLIT_TUNNEL,
                    modifier = Modifier.testTag("settings_split_tunnel_row")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_geo_resources),
                    desc = if (geoEmpty) {
                        stringResource(R.string.geo_not_imported_notice)
                    } else {
                        stringResource(R.string.settings_geo_resources_desc)
                    },
                    icon = GlassIcons.Globe,
                    iconTint = if (hasGeoErrors) look.warning else look.secondaryAccent,
                    badgeText = if (geoEmpty) {
                        stringResource(R.string.geo_not_imported_action)
                    } else {
                        fmtDigits(stringResource(R.string.settings_geo_count, geoResources.size))
                    },
                    badgeColor = if (hasGeoErrors) look.warning else look.accent,
                    showChevron = false,
                    onClick = onOpenGeoResources,
                    highlighted = highlightedRowId == SettingsRowIds.NET_GEO_RESOURCES,
                    modifier = Modifier.testTag("settings_geo_resources_row")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_extensions),
                    desc = stringResource(R.string.settings_extensions_desc),
                    icon = GlassIcons.Layers,
                    iconTint = look.accent,
                    badgeText = fmtDigits(stringResource(R.string.settings_extensions_badge, ExtensionCatalog.plugins.size)),
                    badgeColor = look.secondaryAccent,
                    showChevron = false,
                    onClick = onOpenExtensions,
                    highlighted = highlightedRowId == SettingsRowIds.NET_EXTENSIONS,
                    modifier = Modifier.testTag("settings_extensions_row")
                )
            }
        }

        // Sharing (LAN)
        item(key = "group_sharing") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_sharing),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_lan_share),
                    desc = stringResource(R.string.settings_lan_share_desc),
                    icon = GlassIcons.Antenna,
                    checked = settings.shareProxyOnLan,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(shareProxyOnLan = checked) }
                        onReconfigureFixedRelay()
                    },
                    highlighted = highlightedRowId == SettingsRowIds.NET_LAN_SHARE
                )
                if (settings.shareProxyOnLan) {
                    val ctx = LocalContext.current
                    var lanTestStatus by remember { mutableStateOf<String?>(null) }
                    var lanAddrs by remember { mutableStateOf<List<LanShareHelper.Addr>>(emptyList()) }
                    val activePort = runtimeStatus.fixedRelayPort.takeIf { it in 1..65535 }
                        ?: settings.localSocksPort.coerceIn(1024, 65535)
                    val copiedText = stringResource(R.string.home_proxy_endpoints_copied)
                    LaunchedEffect(settings.shareProxyOnLan, runtimeStatus.state, activePort) {
                        lanAddrs = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            LanShareHelper.addresses()
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_lan_share_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.warning,
                            modifier = Modifier.testTag("settings_lan_share_warning")
                        )
                        if (lanAddrs.isNotEmpty()) {
                            lanAddrs.forEach { addr ->
                                val ifaceLabel = when {
                                    LanShareHelper.isHotspotOrWifi(addr.iface) -> stringResource(R.string.home_lan_wifi_hotspot)
                                    LanShareHelper.isUsbOrEthernet(addr.iface) -> stringResource(R.string.home_lan_usb_eth)
                                    else -> addr.iface
                                }
                                val dualText = "$ifaceLabel · " + fmtDigits(
                                    stringResource(R.string.home_lan_dual_endpoint, addr.ip, activePort)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .minimumInteractiveComponentSize()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Nova LAN Proxy", "${addr.ip}:$activePort"))
                                            onPostMessage(copiedText)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                        .testTag("settings_lan_endpoint_${addr.iface}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = dualText,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = app.novavpn.ui.theme.JetBrainsMonoFamily),
                                        color = look.textPrimary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = GlassIcons.Copy,
                                        contentDescription = stringResource(R.string.home_proxy_endpoints_copy),
                                        tint = look.textPrimary.copy(alpha = 0.72f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else {
                            val hints = LanShareHelper.fallbackHints
                                .distinctBy { it.ip }
                                .joinToString(" · ") { "${it.ip}:$activePort" }
                            Text(
                                text = fmtDigits("${stringResource(R.string.home_lan_share_hint)} $hints"),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textMuted
                            )
                        }
                        GlassCapsuleButton(
                            text = stringResource(R.string.settings_lan_test_btn),
                            icon = GlassIcons.Speed,
                            onClick = {
                                onTestLanReachability { resultMsg ->
                                    lanTestStatus = resultMsg
                                    onPostMessage(resultMsg)
                                }
                            },
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_lan_test_btn")
                        )
                        lanTestStatus?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
            }
        }

        // Advanced network toggles (H3 opener)
        item(key = "group_net_advanced") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_advanced),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_advanced_mode),
                    desc = stringResource(R.string.settings_advanced_mode_desc),
                    icon = GlassIcons.Code,
                    checked = settings.advancedMode,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(advancedMode = checked) } },
                    highlighted = highlightedRowId == SettingsRowIds.NET_ADVANCED_MODE,
                    modifier = Modifier.testTag("settings_advanced_mode_switch")
                )
                AnimatedVisibility(visible = settings.advancedMode) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingsRowHighlight(highlightedRowId == SettingsRowIds.NET_H3_OPENER)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_h3_opener_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = look.textPrimary
                        )
                        Text(
                            text = stringResource(R.string.settings_h3_opener_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                        val openerOptions = listOf(
                            "" to stringResource(R.string.profile_opener_auto),
                            "stun" to "STUN",
                            "quic-v2" to "QUIC v2",
                            "off" to stringResource(R.string.profile_opener_off)
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            openerOptions.forEach { (value, label) ->
                                SettingsChoicePill(
                                    label = label,
                                    selected = settings.h3Opener == value,
                                    modifier = Modifier.testTag("settings_h3_opener_${value.ifEmpty { "auto" }}"),
                                    onClick = { onUpdateSettings { it.copy(h3Opener = value) } }
                                )
                            }
                        }
                    }
                }
            }
        }
        }

        TopBarFrostOverlay(
            progress = netFrost,
            surfaceColor = palette.background,
            backdrop = netBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_network_sharing),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(if (isTv) Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}

@Composable
fun SettingsPrivacyPage(
    settings: AppSettings,
    logEntryCount: Int,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onOpenSystemKillSwitch: () -> Unit,
    onOpenBackupRestore: () -> Unit,
    onSetDebugConnections: (Boolean) -> Unit,
    onOpenLogs: () -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }

    LaunchedEffect(scrollToRowId) {
        val target = scrollToRowId ?: return@LaunchedEffect
        val idx = when (target) {
            SettingsRowIds.PRIV_KEEP_TUN, SettingsRowIds.PRIV_ALWAYS_ON -> 1
            else -> 2
        }
        listState.animateScrollToItem(idx)
        onScrollHandled()
    }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    val privBackdrop = rememberLayerBackdrop()
    val privFrost = rememberTopBarFrostProgress(listState = listState)
    val palette = NovaPalette.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(privBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "topbar") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(92.dp)
                )
            }

        item(key = "group_tunnel") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_tunnel_protection),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_keep_tun_reconnect),
                    desc = stringResource(R.string.settings_keep_tun_reconnect_desc),
                    icon = GlassIcons.LockShield,
                    checked = settings.keepTunOnReconnect,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(keepTunOnReconnect = checked) } },
                    highlighted = highlightedRowId == SettingsRowIds.PRIV_KEEP_TUN,
                    modifier = Modifier.testTag("settings_keep_tun_switch")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_always_on),
                    desc = stringResource(R.string.settings_always_on_desc),
                    icon = GlassIcons.Lock,
                    onClick = onOpenSystemKillSwitch,
                    highlighted = highlightedRowId == SettingsRowIds.PRIV_ALWAYS_ON,
                    modifier = Modifier.testTag("settings_system_killswitch_row")
                )
            }
        }

        item(key = "group_data") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_data_logs),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsLinkRow(
                    title = stringResource(R.string.settings_backup_restore),
                    desc = stringResource(R.string.settings_backup_desc),
                    icon = GlassIcons.Archive,
                    onClick = onOpenBackupRestore,
                    highlighted = highlightedRowId == SettingsRowIds.PRIV_BACKUP_RESTORE
                )
                GlassDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_debug_connections),
                    desc = stringResource(R.string.settings_debug_connections_desc),
                    icon = GlassIcons.Code,
                    checked = settings.debugConnections,
                    onCheckedChange = onSetDebugConnections,
                    highlighted = highlightedRowId == SettingsRowIds.PRIV_DEBUG_CONNECTIONS,
                    modifier = Modifier.testTag("settings_debug_connections_switch")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_view_logs),
                    desc = fmtDigits(stringResource(R.string.settings_logs_count, logEntryCount)),
                    icon = GlassIcons.Logs,
                    onClick = onOpenLogs,
                    highlighted = highlightedRowId == SettingsRowIds.PRIV_VIEW_LOGS,
                    modifier = Modifier.testTag("settings_logs_row")
                )
            }
        }
        }

        TopBarFrostOverlay(
            progress = privFrost,
            surfaceColor = palette.background,
            backdrop = privBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_privacy),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(if (isTv) Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsUpdatesPage(
    settings: AppSettings,
    updateInfo: UpdateInfo,
    onDismissTvBuildHint: () -> Unit,
    onCheckUpdates: (String) -> Unit,
    onDownloadUpdate: () -> Unit,
    onRetryInstallUpdate: () -> Unit,
    onPostMessage: (String) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    val updBackdrop = rememberLayerBackdrop()
    val updFrost = rememberTopBarFrostProgress(listState = listState)
    val palette = NovaPalette.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(updBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "topbar") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(92.dp)
                )
            }

        item(key = "group_updates") {
            SettingsGroupCard(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (BuildConfig.IS_TV && !DevicePlatform.isTv(context) && !settings.tvBuildHintDismissed) {
                        val hintShape = RoundedCornerShape(16.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(hintShape)
                                .background(look.warning.copy(alpha = 0.14f), hintShape)
                                .border(1.dp, look.warning.copy(alpha = 0.4f), hintShape)
                                .padding(12.dp)
                                .testTag("tv_build_hint_banner"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = GlassIcons.Info,
                                    contentDescription = null,
                                    tint = look.warning,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.tv_build_hint_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = look.warning
                                )
                            }
                            Text(
                                text = stringResource(R.string.tv_build_hint_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.common_dismiss),
                                    onClick = onDismissTvBuildHint,
                                    modifier = Modifier.testTag("tv_build_hint_dismiss_button")
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = GlassIcons.Cloud,
                                contentDescription = null,
                                tint = look.accent,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.updates_repo_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = look.textPrimary
                                )
                                Text(
                                    text = "${stringResource(R.string.updates_installed_version, fmtDigits(BuildConfig.VERSION_NAME))} · ${stringResource(R.string.updates_repo_sub)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                        }
                        if (updateInfo.checking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.5.dp,
                                color = look.accent
                            )
                        } else {
                            GlassCapsuleButton(
                                text = stringResource(R.string.updates_check_now),
                                prominent = !updateInfo.updateAvailable,
                                onClick = { onCheckUpdates(BuildConfig.VERSION_NAME) },
                                modifier = Modifier.testTag("settings_check_updates_button")
                            )
                        }
                    }

                    AnimatedVisibility(visible = updateInfo.checking || updateInfo.latestTag != null || updateInfo.error != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassDivider()
                            when {
                                updateInfo.checking -> {
                                    Text(
                                        text = stringResource(R.string.updates_checking),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.textSecondary
                                    )
                                }
                                updateInfo.error != null -> {
                                    Text(
                                        text = updateInfo.error,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.danger
                                    )
                                }
                                updateInfo.updateAvailable && updateInfo.latestTag != null -> {
                                    val cleanInstalled = (updateInfo.installedVersion.ifBlank { BuildConfig.VERSION_NAME })
                                        .trim().removePrefix("v").removePrefix("V")
                                    val cleanLatest = updateInfo.latestTag.trim().removePrefix("v").removePrefix("V")
                                    Text(
                                        text = fmtDigits(stringResource(R.string.update_version_transition, cleanInstalled, cleanLatest)),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = look.accent
                                    )
                                    val notesText = updateInfo.releaseNotes?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.update_empty_notes)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 220.dp)
                                            .verticalScroll(rememberScrollState())
                                            .tvReadOnlyFocusable(RoundedCornerShape(12.dp))
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                text = notesText,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = look.textSecondary
                                            )
                                        }
                                    }
                                    if (updateInfo.downloading) {
                                        val pct = (updateInfo.downloadProgress * 100f).toInt().coerceIn(0, 100)
                                        Text(
                                            text = fmtDigits(stringResource(R.string.updates_downloading, pct)),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = look.accent
                                        )
                                        LinearProgressIndicator(
                                            progress = { updateInfo.downloadProgress.coerceIn(0f, 1f) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                            color = look.accent,
                                            trackColor = look.fill2
                                        )
                                    } else {
                                        if (updateInfo.downloadError != null) {
                                            Text(
                                                text = updateInfo.downloadError,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = look.danger
                                            )
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            when {
                                                updateInfo.needsInstallPermission && updateInfo.downloadedApkPath != null -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_grant_install_perm),
                                                        icon = GlassIcons.Shield,
                                                        prominent = true,
                                                        tint = look.warning,
                                                        onClick = onRetryInstallUpdate
                                                    )
                                                }
                                                updateInfo.downloadedApkPath != null -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_install_now),
                                                        icon = GlassIcons.Box,
                                                        prominent = true,
                                                        onClick = onRetryInstallUpdate
                                                    )
                                                }
                                                !updateInfo.apkDownloadUrl.isNullOrBlank() -> {
                                                    val sizeLabel = updateInfo.apkSizeBytes
                                                        ?.takeIf { it > 0L }
                                                        ?.let { fmtDigits(formatBytes(it)) }
                                                        ?: "APK"
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_download_install, sizeLabel),
                                                        icon = GlassIcons.Download,
                                                        prominent = true,
                                                        onClick = onDownloadUpdate,
                                                        modifier = Modifier.testTag("settings_download_update_button")
                                                    )
                                                }
                                                !updateInfo.releaseUrl.isNullOrBlank() -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_open_github),
                                                        icon = GlassIcons.Link,
                                                        prominent = true,
                                                        onClick = {
                                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(updateInfo.releaseUrl))
                                                            if (!DevicePlatform.safeStartActivity(context, intent)) {
                                                                onPostMessage(context.getString(R.string.msg_no_app_available))
                                                            }
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                        if (!updateInfo.apkAssetName.isNullOrBlank()) {
                                            val sizeLabel = updateInfo.apkSizeBytes
                                                ?.takeIf { it > 0L }
                                                ?.let { fmtDigits(formatBytes(it)) }
                                            Text(
                                                text = if (sizeLabel != null) {
                                                    fmtDigits(stringResource(R.string.update_asset_compact, updateInfo.apkAssetName, sizeLabel))
                                                } else {
                                                    updateInfo.apkAssetName
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = look.textMuted
                                            )
                                        }
                                    }
                                }
                                else -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = GlassIcons.CheckCircle,
                                            contentDescription = null,
                                            tint = look.success,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.updates_up_to_date),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = look.success
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        TopBarFrostOverlay(
            progress = updFrost,
            surfaceColor = palette.background,
            backdrop = updBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_updates),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(if (isTv) Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}

@Composable
fun SettingsAboutPage(
    highlightedRowId: String?,
    onPostMessage: (String) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    val buildVariantLabel = stringResource(
        if (BuildConfig.IS_TV) R.string.about_variant_tv else R.string.about_variant_phone
    )
    val runningAbi = remember { Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown" }
    val whatsNewIds = remember { WhatsNew.notesForVersion(BuildConfig.VERSION_NAME) }

    val aboutBackdrop = rememberLayerBackdrop()
    val aboutFrost = rememberTopBarFrostProgress(listState = listState)
    val palette = NovaPalette.current

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(aboutBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "topbar") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(92.dp)
                )
            }

        item(key = "group_info") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_app_info),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsInfoRow(
                    title = stringResource(R.string.about_version),
                    value = fmtDigits("v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) - $buildVariantLabel"),
                    icon = GlassIcons.Info,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.ABOUT_VERSION
                )
                GlassDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.about_abi),
                    value = runningAbi,
                    icon = GlassIcons.Server,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.ABOUT_ABI
                )
                GlassDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.about_engines),
                    value = stringResource(R.string.about_engines_list),
                    icon = GlassIcons.Code,
                    onCopied = onPostMessage,
                    highlighted = highlightedRowId == SettingsRowIds.ABOUT_ENGINES
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.about_github),
                    desc = stringResource(R.string.about_github_url),
                    icon = GlassIcons.Link,
                    highlighted = highlightedRowId == SettingsRowIds.ABOUT_GITHUB,
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.REPO_HTML_URL))
                        if (!DevicePlatform.safeStartActivity(context, intent)) {
                            onPostMessage(context.getString(R.string.msg_no_app_available))
                        }
                    }
                )
            }
        }

        if (whatsNewIds.isNotEmpty()) {
            item(key = "group_whats_new") {
                SettingsGroupCard(
                    title = fmtDigits(stringResource(R.string.whats_new_title, BuildConfig.VERSION_NAME)),
                    modifier = Modifier.widthIn(max = contentMaxWidth)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        whatsNewIds.forEach { resId ->
                            Text(
                                text = "• ${stringResource(resId)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
            }
        }

        item(key = "group_footer") {
            SettingsGroupCard(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val heartCd = stringResource(R.string.about_made_with_heart_cd)
                    var heartPressed by remember { mutableStateOf(false) }
                    val heartScale by animateFloatAsState(
                        targetValue = if (heartPressed) 1.24f else 1f,
                        animationSpec = tween(durationMillis = 160),
                        finishedListener = { if (heartPressed) heartPressed = false },
                        label = "about_heart_scale"
                    )
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) {
                                    heartPressed = true
                                    try {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/alovemamad/Nova"))
                                        if (!DevicePlatform.safeStartActivity(context, intent)) {
                                            onPostMessage(context.getString(R.string.msg_no_app_available))
                                        }
                                    } catch (_: Throwable) {
                                        onPostMessage(context.getString(R.string.msg_no_app_available))
                                    }
                                }
                                .semantics { contentDescription = heartCd }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                                .testTag("about_made_with_heart")
                        ) {
                            Text(
                                text = stringResource(R.string.about_made_with_prefix),
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textDirection = TextDirection.Content
                                ),
                                color = look.textPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Image(
                                painter = painterResource(R.drawable.ic_made_with_heart),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .size(44.dp)
                                    .graphicsLayer {
                                        scaleX = heartScale
                                        scaleY = heartScale
                                    }
                            )
                        }
                    }
                    val telegramUrl = stringResource(R.string.about_telegram_url)
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(telegramUrl))
                                if (!DevicePlatform.safeStartActivity(context, intent)) {
                                    onPostMessage(context.getString(R.string.msg_no_app_available))
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("about_telegram_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.about_telegram_support),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = look.accent,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        }

        TopBarFrostOverlay(
            progress = aboutFrost,
            surfaceColor = palette.background,
            backdrop = aboutBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_about),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(if (isTv) Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}
