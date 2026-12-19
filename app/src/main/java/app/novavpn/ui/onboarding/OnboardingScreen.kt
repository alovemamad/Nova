package app.novavpn.ui.onboarding

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.fmtDigits
import com.example.R

private const val ONBOARDING_PAGE_COUNT = 4

@Composable
fun OnboardingScreen(
    prepareVpnIntent: () -> android.content.Intent?,
    batteryOptimizationIgnored: Boolean = false,
    xiaomiBatteryConfirmed: Boolean = false,
    onOpenBatterySettings: () -> Unit,
    onOpenVpnSettings: () -> Unit,
    onPostMessage: (String) -> Unit = {},
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val continueFocus = remember { FocusRequester() }
    var page by remember { mutableIntStateOf(0) }
    var vpnGranted by remember { mutableStateOf(prepareVpnIntent() == null) }
    var notifGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )
    }

    BackHandler(enabled = page > 0) {
        page--
    }

    LaunchedEffect(isTv) {
        if (isTv) {
            runCatching { continueFocus.requestFocus() }
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        vpnGranted = res.resultCode == Activity.RESULT_OK || prepareVpnIntent() == null
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifGranted = granted
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding().navigationBarsPadding())
            .padding(if (isTv) 48.dp else 20.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = if (isTv) 760.dp else 540.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassBadge(
                    text = fmtDigits("${page + 1} / $ONBOARDING_PAGE_COUNT"),
                    color = look.accent
                )
                TextButton(
                    onClick = onFinish,
                    modifier = Modifier
                        .tvFocusVisual(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.05f)
                        .testTag("onboarding_skip")
                ) {
                    Text(stringResource(R.string.onb_skip), color = look.textSecondary)
                }
            }

            GlassCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                elevated = true
            ) {
                AnimatedContent(
                    targetState = page,
                    transitionSpec = {
                        val forward = targetState >= initialState
                        (slideInHorizontally(tween(280)) { w -> if (forward) w / 3 else -w / 3 } + fadeIn(tween(240))) togetherWith
                            (slideOutHorizontally(tween(220)) { w -> if (forward) -w / 3 else w / 3 } + fadeOut(tween(180)))
                    },
                    label = "onboarding_page_anim"
                ) { activePage ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        when (activePage) {
                            0 -> WalkthroughHeroConnectPage()
                            1 -> WalkthroughCoresFailoverPage()
                            2 -> WalkthroughExtensionsStatsPage()
                            else -> WalkthroughPermissionsPage(
                                vpnGranted = vpnGranted,
                                notifGranted = notifGranted,
                                batteryOptimizationIgnored = batteryOptimizationIgnored,
                                xiaomiBatteryConfirmed = xiaomiBatteryConfirmed,
                                onRequestVpn = {
                                    val intent = prepareVpnIntent()
                                    if (intent != null) {
                                        runCatching { vpnLauncher.launch(intent) }.onFailure {
                                            onPostMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                                        }
                                    } else {
                                        vpnGranted = true
                                    }
                                },
                                onRequestNotif = {
                                    runCatching {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }.onFailure {
                                        onPostMessage(context.getString(R.string.msg_no_app_available))
                                    }
                                },
                                onOpenBatterySettings = onOpenBatterySettings,
                                onOpenVpnSettings = onOpenVpnSettings
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(ONBOARDING_PAGE_COUNT) { idx ->
                        val dotWidth by animateDpAsState(
                            targetValue = if (idx == page) 24.dp else 8.dp,
                            animationSpec = spring(),
                            label = "onb_dot_$idx"
                        )
                        Box(
                            modifier = Modifier
                                .size(width = dotWidth, height = 8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (idx == page) look.accent else look.cardBorder)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (page > 0) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.onb_back),
                            onClick = { page-- },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                        )
                    }
                    GlassCapsuleButton(
                        text = stringResource(
                            if (page < ONBOARDING_PAGE_COUNT - 1) R.string.onb_continue else R.string.onb_finish
                        ),
                        prominent = true,
                        focusRequester = continueFocus,
                        onClick = {
                            if (page < ONBOARDING_PAGE_COUNT - 1) page++ else onFinish()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                            .testTag("onboarding_next")
                    )
                }
            }
        }
    }
}

@Composable
private fun WalkthroughHeroConnectPage() {
    val look = LocalGlassLook.current

    WalkthroughPreviewStage(accent = look.accent) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_brand_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary
                )
                GlassBadge(
                    text = stringResource(R.string.status_connected),
                    color = look.success
                )
            }

            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                look.success.copy(alpha = 0.34f),
                                look.accent.copy(alpha = 0.14f)
                            )
                        )
                    )
                    .border(2.dp, look.success.copy(alpha = 0.75f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.Power,
                    contentDescription = null,
                    tint = look.textPrimary,
                    modifier = Modifier.size(34.dp)
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniPreviewChip(
                    icon = GlassIcons.Pause,
                    label = stringResource(R.string.notif_action_pause),
                    tint = look.warning
                )
                MiniPreviewChip(
                    icon = GlassIcons.Speed,
                    label = fmtDigits("↓ 48 Mbps"),
                    tint = look.accent
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(18.dp))
    Text(
        text = stringResource(R.string.onb_welcome_title),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = look.textPrimary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.onb_welcome_body),
        style = MaterialTheme.typography.bodyMedium,
        color = look.textSecondary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(12.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlassBadge(text = stringResource(R.string.onb_badge_hero_power), color = look.success)
        GlassBadge(text = stringResource(R.string.onb_badge_quick_pause), color = look.warning)
    }
}

@Composable
private fun WalkthroughCoresFailoverPage() {
    val look = LocalGlassLook.current

    WalkthroughPreviewStage(accent = look.secondaryAccent) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CoreDiagramBox(
                    title = "sing-box",
                    subtitle = "SNI · .srs · QUIC",
                    icon = GlassIcons.Chip,
                    tint = look.accent,
                    modifier = Modifier.weight(1f)
                )
                CoreDiagramBox(
                    title = "hev-socks5",
                    subtitle = "Light · Fast TUN",
                    icon = GlassIcons.Bolt,
                    tint = look.success,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniPreviewChip(
                    icon = GlassIcons.Routing,
                    label = "Aether ⇄ Psiphon ⇄ Tor",
                    tint = look.secondaryAccent
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(18.dp))
    Text(
        text = stringResource(R.string.onb_routing_title),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = look.textPrimary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.onb_routing_body),
        style = MaterialTheme.typography.bodyMedium,
        color = look.textSecondary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(12.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlassBadge(text = stringResource(R.string.onb_badge_auto_failover), color = look.accent)
        GlassBadge(text = stringResource(R.string.onb_badge_auto_reconnect), color = look.secondaryAccent)
    }
}

@Composable
private fun WalkthroughExtensionsStatsPage() {
    val look = LocalGlassLook.current

    WalkthroughPreviewStage(accent = look.accent) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniPreviewChip(
                    icon = GlassIcons.Download,
                    label = stringResource(R.string.ext_title),
                    tint = look.accent
                )
                GlassBadge(
                    text = ".srs · .dat · .yaml",
                    color = look.secondaryAccent
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(look.fill2)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = GlassIcons.Layers,
                        contentDescription = null,
                        tint = look.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "geosite-ir.srs",
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.textPrimary
                    )
                }
                GlassBadge(
                    text = stringResource(R.string.ext_recommended_badge),
                    color = look.success
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(look.fill2)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = GlassIcons.Logs,
                        contentDescription = null,
                        tint = look.secondaryAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Aether · sing-box",
                        style = MaterialTheme.typography.labelMedium,
                        color = look.textPrimary
                    )
                }
                Text(
                    text = fmtDigits("124 MB"),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = look.textSecondary
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(18.dp))
    Text(
        text = stringResource(R.string.onb_extensions_title),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = look.textPrimary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = stringResource(R.string.onb_extensions_body),
        style = MaterialTheme.typography.bodyMedium,
        color = look.textSecondary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(12.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlassBadge(text = stringResource(R.string.onb_badge_geo_extensions), color = look.accent)
        GlassBadge(text = stringResource(R.string.onb_badge_history_all_cores), color = look.success)
    }
}

@Composable
internal fun OnboardingPermissionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    granted: Boolean,
    grantActionLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color? = null
) {
    val look = LocalGlassLook.current
    GlassRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        iconTint = iconTint ?: if (granted) look.success else look.accent,
        onClick = onClick,
        modifier = modifier
    ) {
        if (granted) {
            Icon(GlassIcons.CheckCircle, contentDescription = null, tint = look.success)
        } else {
            Text(grantActionLabel, color = look.accent, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun WalkthroughPermissionsPage(
    vpnGranted: Boolean,
    notifGranted: Boolean,
    batteryOptimizationIgnored: Boolean,
    xiaomiBatteryConfirmed: Boolean = false,
    onRequestVpn: () -> Unit,
    onRequestNotif: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenVpnSettings: () -> Unit
) {
    val look = LocalGlassLook.current

    Box(
        modifier = Modifier
            .size(68.dp)
            .clip(CircleShape)
            .background(look.accent.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = GlassIcons.Shield,
            contentDescription = null,
            tint = look.accent,
            modifier = Modifier.size(34.dp)
        )
    }
    Spacer(modifier = Modifier.height(14.dp))
    Text(
        text = stringResource(R.string.onb_perms_title),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = look.textPrimary,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(12.dp))
    OnboardingPermissionRow(
        title = stringResource(R.string.onb_vpn_perm),
        subtitle = stringResource(if (vpnGranted) R.string.onb_vpn_granted else R.string.onb_vpn_required),
        icon = GlassIcons.Lock,
        granted = vpnGranted,
        grantActionLabel = stringResource(R.string.onb_grant),
        onClick = onRequestVpn
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        GlassDivider()
        OnboardingPermissionRow(
            title = stringResource(R.string.onb_notif_perm),
            subtitle = stringResource(if (notifGranted) R.string.onb_notif_allowed else R.string.onb_notif_desc),
            icon = GlassIcons.Bell,
            granted = notifGranted,
            grantActionLabel = stringResource(R.string.onb_allow),
            onClick = onRequestNotif
        )
    }
    GlassDivider()
    val isXiaomiDevice = remember { app.novavpn.core.BatteryOptimizationPlanner.isXiaomiOrHyperOs() }
    val batteryOk = batteryOptimizationIgnored || (isXiaomiDevice && xiaomiBatteryConfirmed)
    val batterySubtitle = when {
        batteryOptimizationIgnored -> stringResource(R.string.onb_battery_granted)
        isXiaomiDevice && xiaomiBatteryConfirmed -> stringResource(R.string.settings_battery_xiaomi_confirmed_label)
        isXiaomiDevice -> stringResource(R.string.onb_battery_xiaomi_unknown)
        else -> stringResource(R.string.onb_battery_required)
    }
    OnboardingPermissionRow(
        title = stringResource(R.string.onb_battery_perm),
        subtitle = batterySubtitle,
        icon = GlassIcons.Shield,
        iconTint = if (batteryOk) look.success else look.warning,
        granted = batteryOk,
        grantActionLabel = stringResource(R.string.onb_allow),
        onClick = onOpenBatterySettings,
        modifier = Modifier.testTag("onboarding_battery_row")
    )
    Spacer(modifier = Modifier.height(12.dp))
    GlassCapsuleButton(
        text = stringResource(R.string.onb_always_on),
        onClick = onOpenVpnSettings,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("onboarding_always_on_button")
    )
}

@Composable
private fun WalkthroughPreviewStage(
    accent: Color,
    content: @Composable () -> Unit
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        accent.copy(alpha = 0.14f),
                        look.cardSurface.copy(alpha = 0.72f)
                    )
                )
            )
            .border(1.dp, accent.copy(alpha = 0.30f), shape)
            .padding(14.dp)
    ) {
        content()
    }
}

@Composable
private fun CoreDiagramBox(
    title: String,
    subtitle: String,
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(look.fill2)
            .border(1.dp, tint.copy(alpha = 0.42f), shape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = look.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = look.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MiniPreviewChip(
    icon: ImageVector,
    label: String,
    tint: Color
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.16f))
            .border(1.dp, tint.copy(alpha = 0.40f), shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = look.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
