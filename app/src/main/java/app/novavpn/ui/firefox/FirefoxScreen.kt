package app.novavpn.ui.firefox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.firefox.FxLocationCache
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.NovaConnectControl
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatSpeedRate
import app.novavpn.ui.theme.isPersianUi
import com.example.R
import java.util.Locale

@Composable
fun FirefoxScreen(
    status: VpnRuntimeStatus,
    fxSettings: FirefoxSettings,
    connectControl: GlassConnectControl = GlassConnectControl.ZED_GLASS,
    onUpdateFxSettings: ((FirefoxSettings) -> FirefoxSettings) -> Unit,
    onToggleConnect: () -> Unit,
    onApplyAndReconnect: (FirefoxSettings) -> Unit,
    onDismissError: () -> Unit,
    onOpenAccount: () -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val faUi = isPersianUi()
    val contentMaxWidth = if (isTv) 720.dp else 560.dp

    BackHandler { onBack() }
    onTabBarShrinkChanged(false)

    var showLocationsModal by remember { mutableStateOf(false) }
    val cachedLocations = remember(showLocationsModal) { FxLocationCache.load(ctx) }

    val isFirefoxActive = status.isFirefoxSession &&
        status.state != VpnState.DISCONNECTED &&
        status.state != VpnState.ERROR
    val fxVpnState = if (status.isFirefoxSession) status.state else VpnState.DISCONNECTED

    val stateLabel = when {
        status.isFirefoxSession && status.state == VpnState.CONNECTED ->
            stringResource(R.string.status_connected)
        status.isFirefoxSession && status.state == VpnState.VALIDATING ->
            stringResource(R.string.status_validating)
        status.isFirefoxSession && status.state == VpnState.DEGRADED ->
            stringResource(R.string.status_degraded)
        status.isFirefoxSession && status.state == VpnState.DISCONNECTING ->
            stringResource(R.string.status_disconnecting)
        status.isFirefoxSession && (
            status.state == VpnState.CONNECTING ||
                status.state == VpnState.RECONNECTING ||
                status.state == VpnState.RECOVERING
            ) -> status.smartProbeStatus?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.fx_stage_mozilla)
        status.isFirefoxSession && status.state == VpnState.PAUSED ->
            stringResource(R.string.status_paused)
        status.isFirefoxSession && status.state == VpnState.ERROR ->
            stringResource(R.string.status_error)
        else -> stringResource(R.string.status_disconnected)
    }
    val stateColor = when {
        status.isFirefoxSession && status.state == VpnState.CONNECTED -> look.success
        status.isFirefoxSession && (
            status.state == VpnState.VALIDATING ||
                status.state == VpnState.CONNECTING ||
                status.state == VpnState.RECONNECTING ||
                status.state == VpnState.RECOVERING ||
                status.state == VpnState.DISCONNECTING ||
                status.state == VpnState.DEGRADED ||
                status.state == VpnState.PAUSED
            ) -> look.warning
        status.isFirefoxSession && status.state == VpnState.ERROR -> look.danger
        else -> look.textMuted
    }

    val activeCountryCode = if (
        status.isFirefoxSession &&
        status.state == VpnState.CONNECTED &&
        !status.exitCountryCode.isNullOrBlank()
    ) {
        status.exitCountryCode
    } else if (fxSettings.mode == FirefoxSettings.MODE_PICK && fxSettings.country.isNotBlank()) {
        fxSettings.country
    } else {
        null
    }

    val locationSummary = remember(
        activeCountryCode,
        fxSettings.mode,
        status.isFirefoxSession,
        status.state,
        cachedLocations,
        faUi
    ) {
        when {
            activeCountryCode != null -> {
                val cached = cachedLocations.firstOrNull {
                    it.code.equals(activeCountryCode, ignoreCase = true)
                }?.name
                val known = PsiphonRegions.ALL.firstOrNull {
                    it.code.equals(activeCountryCode, ignoreCase = true)
                }?.let { if (faUi) it.nameFa else it.nameEn }
                val fallbackLocale = Locale("", activeCountryCode.uppercase(Locale.US))
                    .getDisplayCountry(if (faUi) Locale("fa") else Locale.ENGLISH)
                    .ifBlank { activeCountryCode.uppercase(Locale.US) }
                cached ?: known ?: fallbackLocale
            }
            fxSettings.mode == FirefoxSettings.MODE_FAST -> null
            else -> null
        }
    }

    val locationText = when {
        locationSummary != null -> locationSummary
        fxSettings.mode == FirefoxSettings.MODE_FAST -> stringResource(R.string.fx_mode_fast)
        else -> stringResource(R.string.fx_mode_recommended)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding())
            .verticalScroll(rememberScrollState())
            .padding(
                if (isTv) {
                    PaddingValues(start = 32.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
                } else {
                    PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
                }
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header bar: small profile/settings button strictly top-right
        Box(
            modifier = Modifier
                .widthIn(max = contentMaxWidth)
                .fillMaxWidth()
                .padding(bottom = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 64.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.fx_vpn_title),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = when {
                        fxSettings.viaAether -> "Aether → Firefox"
                        fxSettings.fxFallback -> stringResource(R.string.fx_subtitle_direct_auto)
                        else -> "Firefox Direct"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary,
                    textAlign = TextAlign.Center
                )
            }

            GlassCircleButton(
                icon = GlassIcons.PersonCircle,
                contentDescription = stringResource(R.string.fx_profile_open_desc),
                onClick = onOpenAccount,
                size = 48.dp,
                tint = look.accent,
                modifier = Modifier
                    .align(AbsoluteAlignment.CenterRight)
                    .testTag("fx_open_account_button")
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Central Connect/Disconnect control + status
        Column(
            modifier = Modifier
                .widthIn(max = contentMaxWidth)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            NovaConnectControl(
                controlType = connectControl,
                vpnState = fxVpnState,
                onToggle = onToggleConnect,
                modifier = Modifier.testTag("fx_connect_control")
            )

            GlassBadge(
                text = stateLabel,
                color = stateColor,
                modifier = Modifier.testTag("fx_connection_state_badge")
            )

            if (status.isFirefoxSession && (status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED)) {
                Text(
                    text = if (status.trafficStatsAvailable) {
                        fmtDigits("↓ ${formatSpeedRate(status.downSpeedBps)}   ↑ ${formatSpeedRate(status.upSpeedBps)}")
                    } else {
                        stringResource(R.string.home_traffic_unavailable)
                    },
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFamily, fontFeatureSettings = "tnum"),
                    color = look.accent,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("fx_live_speed_text")
                )
            }

            if (!status.errorMessage.isNullOrBlank() && (status.isFirefoxSession || status.state == VpnState.ERROR)) {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    tintOverride = look.danger.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = status.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.danger,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissError) {
                            Text(stringResource(R.string.home_dismiss))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Prominent Location button below connect control
            GlassCard(
                modifier = Modifier
                    .widthIn(max = 380.dp)
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .clickable { showLocationsModal = true }
                    .testTag("fx_location_picker_button"),
                elevated = isFirefoxActive
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (activeCountryCode != null) {
                            Text(
                                text = countryCodeToFlag(activeCountryCode),
                                fontSize = 24.sp
                            )
                        } else {
                            Icon(
                                imageVector = GlassIcons.Globe,
                                contentDescription = null,
                                tint = look.accent,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.fx_location),
                                style = MaterialTheme.typography.labelSmall,
                                color = look.textMuted
                            )
                            Text(
                                text = locationText,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = look.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Icon(
                        imageVector = GlassIcons.ChevronRight,
                        contentDescription = stringResource(R.string.fx_pick_location),
                        tint = look.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.fx_web_ports_only_hint),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .testTag("fx_web_ports_hint")
            )
        }
    }

    if (showLocationsModal) {
        GlassModalDialog(
            onDismissRequest = { showLocationsModal = false },
            title = stringResource(R.string.fx_locations_title),
            icon = GlassIcons.Globe
        ) {
            FxLocationsSection(
                fxSettings = fxSettings,
                isFirefoxActive = isFirefoxActive,
                onUpdate = onUpdateFxSettings,
                onApplyAndReconnect = { next ->
                    showLocationsModal = false
                    onApplyAndReconnect(next)
                },
                embeddedInModal = true
            )
        }
    }
}
