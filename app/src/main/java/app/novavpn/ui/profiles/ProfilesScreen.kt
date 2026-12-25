package app.novavpn.ui.profiles

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.RouteConfig
import app.novavpn.domain.model.RouteOptionKey
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.glassPress
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilesScreen(
    profiles: List<VpnProfile>,
    activeProfileId: String,
    runtimeStatus: VpnRuntimeStatus = VpnRuntimeStatus(),
    onSelectProfile: (String) -> Unit,
    onSaveProfile: (VpnProfile, Boolean) -> Unit,
    onDuplicateProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onImportText: (String) -> Unit,
    onImportFile: (Uri) -> Unit = {},
    onImportQrImage: (Uri) -> Unit,
    onGenerateQr: suspend (VpnProfile) -> Pair<String, android.graphics.Bitmap?>,
    onNotify: (String) -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit = {},
    advancedMode: Boolean = false,
    networkProfile: app.novavpn.core.net.NetworkProfile? = null,
    operatorLabel: String = "",
    profileBuilderState: app.novavpn.core.profilebuilder.ProfileBuilderState = app.novavpn.core.profilebuilder.ProfileBuilderState(),
    onBuildBestProfile: () -> Unit = {},
    onCancelBuildBestProfile: () -> Unit = {},
    batchTestState: app.novavpn.ui.diagnostics.ProfileBatchTestState = app.novavpn.ui.diagnostics.ProfileBatchTestState(),
    isVpnConnected: Boolean = false,
    onTestAllProfiles: (Boolean) -> Unit = {},
    onCancelTestAllProfiles: () -> Unit = {},
    onConnectBestProfile: () -> Unit = {}
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)

    val addFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            runCatching { addFocus.requestFocus() }
        }
    }

    var editingProfile by remember { mutableStateOf<VpnProfile?>(null) }
    var routeOptionsProfile by remember { mutableStateOf<VpnProfile?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showImportTextDialog by remember { mutableStateOf(false) }
    var showTestAllDisconnectDialog by remember { mutableStateOf(false) }
    var novaDefaultsExpanded by remember { mutableStateOf(false) }
    var importInputText by remember { mutableStateOf("") }
    var qrPreview by remember { mutableStateOf<Triple<String, String, android.graphics.Bitmap?>?>(null) }

    // Zero-permission Photo Picker for decoding profile QR from gallery
    val qrImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onImportQrImage(uri)
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onImportFile(uri)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.profiles_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.profiles_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassCircleButton(
                        icon = GlassIcons.Bolt,
                        contentDescription = stringResource(R.string.profiles_test_all_btn),
                        onClick = {
                            if (batchTestState.running) {
                                onCancelTestAllProfiles()
                            } else if (isVpnConnected) {
                                showTestAllDisconnectDialog = true
                            } else {
                                onTestAllProfiles(false)
                            }
                        },
                        tint = if (batchTestState.running) look.warning else look.accent,
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("test_all_profiles_button")
                    )
                    if (!isTv) {
                        GlassCircleButton(
                            icon = GlassIcons.Qr,
                            contentDescription = stringResource(R.string.profiles_import),
                            onClick = {
                                qrImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                            backdrop = LocalGlassChrome.current?.wall,
                            modifier = Modifier.testTag("import_qr_gallery_button")
                        )
                    }
                    GlassCircleButton(
                        icon = GlassIcons.Clipboard,
                        contentDescription = stringResource(R.string.profiles_import_title),
                        onClick = { showImportTextDialog = true },
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("import_text_button")
                    )
                    GlassCircleButton(
                        icon = GlassIcons.Plus,
                        contentDescription = stringResource(R.string.profiles_new),
                        onClick = { showCreateDialog = true },
                        tint = look.accent,
                        backdrop = LocalGlassChrome.current?.wall,
                        focusRequester = addFocus,
                        modifier = Modifier.testTag("add_profile_button")
                    )
                }
            }
        }

        item {
            val hintOp = operatorLabel.ifBlank { runtimeStatus.activeOperatorName }.ifBlank { "این شبکه" }
            Row(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.profiles_operator_hint, hintOp),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.accent,
                    modifier = Modifier.testTag("profiles_operator_hint")
                )
            }
        }

        item(key = "profile_builder_row") {
            Column(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (profileBuilderState.running) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.profile_builder_cancel_btn),
                            icon = GlassIcons.Stop,
                            tint = look.danger,
                            onClick = onCancelBuildBestProfile,
                            modifier = Modifier.testTag("cancel_profile_builder_button")
                        )
                        Text(
                            text = fmtDigits(
                                stringResource(
                                    R.string.profile_builder_progress,
                                    profileBuilderState.completed,
                                    profileBuilderState.total,
                                    profileBuilderState.currentLabelFa
                                )
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.accent,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        GlassCapsuleButton(
                            text = stringResource(R.string.profile_builder_btn),
                            icon = GlassIcons.Wand,
                            onClick = onBuildBestProfile,
                            modifier = Modifier.testTag("build_best_profile_button")
                        )
                    }
                }
                profileBuilderState.summaryFa?.takeIf { it.isNotBlank() && !profileBuilderState.running }?.let { msg ->
                    Text(
                        text = fmtDigits(msg),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (profileBuilderState.createdProfileName != null) look.success else look.textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
                if (batchTestState.running) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.profiles_test_all_cancel),
                            icon = GlassIcons.Stop,
                            tint = look.danger,
                            onClick = onCancelTestAllProfiles,
                            modifier = Modifier.testTag("cancel_test_all_profiles_button")
                        )
                        Text(
                            text = fmtDigits(
                                stringResource(
                                    R.string.profiles_test_all_progress,
                                    batchTestState.completed,
                                    batchTestState.total,
                                    batchTestState.currentProfileName
                                )
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                } else if (batchTestState.bestProfileId != null && batchTestState.bestPingMs != null) {
                    val bestName = batchTestState.bestProfileName
                        ?: profiles.firstOrNull { it.id == batchTestState.bestProfileId }?.name.orEmpty()
                    val bestLabel = if (batchTestState.bestConnectMs != null) {
                        val connSec = String.format(java.util.Locale.US, "%.1f", batchTestState.bestConnectMs / 1000.0)
                        val exitPart = batchTestState.bestExitCountry.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        fmtDigits(
                            stringResource(
                                R.string.profiles_connect_best_real_btn,
                                bestName,
                                connSec,
                                batchTestState.bestPingMs.toInt(),
                                exitPart
                            )
                        )
                    } else {
                        fmtDigits(
                            stringResource(
                                R.string.profiles_connect_best_btn,
                                bestName,
                                batchTestState.bestPingMs.toInt()
                            )
                        )
                    }
                    GlassCapsuleButton(
                        text = bestLabel,
                        icon = GlassIcons.Bolt,
                        prominent = true,
                        onClick = onConnectBestProfile,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("connect_best_profile_button")
                    )
                }
                batchTestState.summaryMessage?.takeIf { it.isNotBlank() && !batchTestState.running }?.let { msg ->
                    Text(
                        text = fmtDigits(msg),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (batchTestState.bestProfileId != null) look.success else look.textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }

        val visibleProfiles = profiles.filter { prof ->
            if (advancedMode) true
            else {
                val isTor = prof.routeChain == RouteChain.AETHER_TOR ||
                    prof.routeChain == RouteChain.TOR_ONLY ||
                    prof.routeChain == RouteChain.TOR_REVERSE
                val isAdvancedProto = prof.aetherProtocol == AetherProtocol.WARP_IN_WARP ||
                    prof.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                (!isTor && !isAdvancedProto) || prof.id == activeProfileId
            }
        }

        val currentNetKey = networkProfile?.operatorKey.orEmpty()
        val nowMsForStale = System.currentTimeMillis()
        val activeRequestedCc = profiles.firstOrNull { it.id == activeProfileId }
            ?.effectiveExitCountry?.trim()?.uppercase()?.takeIf { it.matches(Regex("^[A-Z]{2}$")) }.orEmpty()

        fun isNovaDefaultProfile(p: VpnProfile): Boolean =
            p.id.startsWith("preset-") ||
                p.id == app.novavpn.domain.model.AppSettings.DEFAULT_PROFILE_ID ||
                app.novavpn.domain.model.ProfileNaming.isGenericLabel(p.name)

        fun sortKey(p: VpnProfile): Pair<Int, Long> {
            val matchesReq = activeRequestedCc.isNotEmpty() && p.lastExitCountry.equals(activeRequestedCc, true)
            val totalMs = if (p.lastPingMs != null && p.lastPingMs > 0L) {
                (p.lastConnectMs ?: 0L) + p.lastPingMs
            } else Long.MAX_VALUE
            val tier = when {
                matchesReq && totalMs < Long.MAX_VALUE -> 0
                totalMs < Long.MAX_VALUE -> 1
                else -> 2
            }
            return tier to totalMs
        }

        val userProfiles = visibleProfiles.filterNot(::isNovaDefaultProfile)
            .sortedWith(compareBy({ sortKey(it).first }, { sortKey(it).second }))
        val novaDefaultProfiles = visibleProfiles.filter(::isNovaDefaultProfile)
            .sortedWith(compareBy({ sortKey(it).first }, { sortKey(it).second }))

        val deduplicatedTitles = app.novavpn.domain.model.ProfileNaming.deduplicateTitles(userProfiles + novaDefaultProfiles)
        val shownProfiles = if (novaDefaultsExpanded || userProfiles.isEmpty()) {
            userProfiles + novaDefaultProfiles
        } else {
            userProfiles + novaDefaultProfiles.filter { it.id == activeProfileId }
        }
        val hiddenDefaultCount = novaDefaultProfiles.count { it.id != activeProfileId }

        items(shownProfiles.filterNot(::isNovaDefaultProfile), key = { it.id }) { profile ->
            val isActive = profile.id == activeProfileId
            val isH3Route = profile.routeChain == RouteChain.AETHER &&
                (profile.aetherProtocol == AetherProtocol.MASQUE || profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE) &&
                !profile.masqueOverH2
            val h3Unavailable = isH3Route && networkProfile?.quicReachable == false
            var detailsExpanded by remember(profile.id) { mutableStateOf(false) }

            val routeTint = when {
                h3Unavailable -> look.textMuted
                profile.routeChain == RouteChain.SMART_AUTO -> look.accent
                profile.routeChain == RouteChain.AETHER -> look.secondaryAccent
                profile.routeChain == RouteChain.AETHER_PSIPHON || profile.routeChain == RouteChain.PSIPHON_ONLY || profile.routeChain == RouteChain.PSIPHON_REVERSE -> Color(0xFF0A84FF)
                profile.routeChain == RouteChain.AETHER_TOR || profile.routeChain == RouteChain.TOR_ONLY || profile.routeChain == RouteChain.TOR_REVERSE -> Color(0xFFBF5AF2)
                else -> look.accent
            }
            val displayTitle = deduplicatedTitles[profile.id]
                ?: app.novavpn.domain.model.ProfileNaming.displayTitle(profile)
            val summaryLine = remember(profile) {
                app.novavpn.domain.model.ProfileNaming.summaryLine(profile)
            }
            val plainDesc = when {
                h3Unavailable -> stringResource(R.string.profiles_h3_unavailable_reason)
                profile.routeChain == RouteChain.SMART_AUTO -> stringResource(R.string.route_plain_auto_desc)
                isH3Route -> stringResource(R.string.route_plain_h3_desc)
                profile.routeChain == RouteChain.AETHER && profile.masqueOverH2 -> stringResource(R.string.route_plain_h2_desc)
                profile.routeChain == RouteChain.AETHER_PSIPHON -> stringResource(R.string.route_plain_hard_net_desc)
                profile.routeChain == RouteChain.FIREFOX -> stringResource(R.string.route_plain_firefox_desc)
                profile.routeChain == RouteChain.AETHER_FIREFOX -> stringResource(R.string.route_plain_aether_firefox_desc)
                profile.routeChain == RouteChain.TOR_ONLY || profile.routeChain == RouteChain.AETHER_TOR || profile.routeChain == RouteChain.TOR_REVERSE ->
                    stringResource(R.string.route_plain_tor_desc)
                else -> ""
            }
            val iconShape = RoundedCornerShape(13.dp)
            val iconBrush = remember(routeTint) {
                Brush.verticalGradient(
                    0f to lerp(routeTint, Color.White, 0.24f),
                    0.65f to routeTint,
                    1f to lerp(routeTint, Color.Black, 0.14f)
                )
            }

            val cardSource = remember(profile.id) { androidx.compose.foundation.interaction.MutableInteractionSource() }
            GlassCard(
                modifier = Modifier
                    .animateItem()
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth()
                    .glassPress(cardSource, scale = 1.03f)
                    .clickable(
                        interactionSource = cardSource,
                        indication = null,
                        onClick = { routeOptionsProfile = profile }
                    )
                    .testTag("profile_card_${profile.id}"),
                elevated = isActive,
                tintOverride = if (isActive) look.accent.copy(alpha = 0.16f) else null
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(iconShape)
                                .background(iconBrush)
                                .glassHighlight(iconShape, Color.White.copy(alpha = 0.45f), 0.6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (profile.routeChain == RouteChain.SMART_AUTO) GlassIcons.Shield else GlassIcons.Routing,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (h3Unavailable) look.textMuted else look.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                val batchErr = batchTestState.errorsById[profile.id]
                                val isBatchUnsuitable = profile.id in batchTestState.unsuitableIds
                                val isSkippedSlow = profile.id in batchTestState.skippedSlowIds
                                val isIncomplete = profile.id in batchTestState.incompleteIds || profile.lastTestError == "incomplete"
                                when {
                                    isSkippedSlow -> {
                                        Text(
                                            text = stringResource(R.string.profiles_test_all_skipped_slow),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = look.textMuted,
                                            maxLines = 1,
                                            modifier = Modifier.testTag("profile_ping_${profile.id}")
                                        )
                                    }
                                    isIncomplete -> {
                                        Text(
                                            text = stringResource(R.string.profiles_test_all_incomplete),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = look.warning,
                                            maxLines = 1,
                                            modifier = Modifier.testTag("profile_ping_${profile.id}")
                                        )
                                    }
                                    isBatchUnsuitable -> {
                                        Text(
                                            text = stringResource(R.string.profiles_test_all_unsuitable),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = look.textMuted,
                                            maxLines = 1,
                                            modifier = Modifier.testTag("profile_ping_${profile.id}")
                                        )
                                    }
                                    !batchErr.isNullOrBlank() -> {
                                        Text(
                                            text = "✗ $batchErr",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = look.danger,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.testTag("profile_ping_${profile.id}")
                                        )
                                    }
                                    else -> {
                                        profile.lastPingMs?.let { pingMs ->
                                            val pingColor = when {
                                                pingMs <= 0L -> look.danger
                                                pingMs < 250L -> look.success
                                                pingMs < 600L -> look.warning
                                                else -> look.danger
                                            }
                                            val pingLabel = if (pingMs > 0L) fmtDigits("$pingMs ms") else "✗"
                                            Text(
                                                text = pingLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = pingColor,
                                                maxLines = 1,
                                                modifier = Modifier.testTag("profile_ping_${profile.id}")
                                            )
                                        }
                                    }
                                }
                                if (isActive) {
                                    Icon(
                                        imageVector = GlassIcons.CheckCircle,
                                        contentDescription = stringResource(R.string.profiles_active),
                                        tint = look.accent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = summaryLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = look.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val hasRealTest = profile.lastPingMs != null && profile.lastPingMs > 0L
                            val isTestStale = profile.lastTestAtEpochMs > 0L && (
                                (nowMsForStale - profile.lastTestAtEpochMs) > 600_000L ||
                                    (currentNetKey.isNotBlank() && profile.lastTestNetworkKey.isNotBlank() && profile.lastTestNetworkKey != currentNetKey)
                                )
                            if (hasRealTest) {
                                Spacer(modifier = Modifier.height(4.dp))
                                val connSec = profile.lastConnectMs?.let { String.format(java.util.Locale.US, "%.1f", it / 1000.0) } ?: "—"
                                val exitPart = profile.lastExitCountry.takeIf { it.isNotBlank() }?.let { "$it ✓" } ?: "—"
                                val ageMin = ((nowMsForStale - profile.lastTestAtEpochMs) / 60_000L).coerceAtLeast(0L)
                                val realLine = fmtDigits(
                                    stringResource(
                                        R.string.profiles_real_test_result,
                                        connSec,
                                        profile.lastPingMs!!.toInt(),
                                        exitPart
                                    )
                                )
                                val badgeText = if (isTestStale) {
                                    stringResource(R.string.profiles_real_test_stale)
                                } else {
                                    fmtDigits(stringResource(R.string.profiles_real_test_label, ageMin.toInt()))
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.testTag("profile_real_test_${profile.id}")
                                ) {
                                    Text(
                                        text = realLine,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (isTestStale) look.textMuted else look.success
                                    )
                                    Text(
                                        text = badgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isTestStale) look.warning else look.textMuted
                                    )
                                }
                            }
                            if (plainDesc.isNotBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = plainDesc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (h3Unavailable) look.warning else look.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val smartCarrier = if (isActive && profile.routeChain == RouteChain.SMART_AUTO) {
                                    when (runtimeStatus.activeMasqueOverH2) {
                                        true -> "H2"
                                        false -> "H3"
                                        null -> if (profile.masqueOverH2) "H2" else "H3"
                                    }
                                } else null
                                if (smartCarrier != null) {
                                    ProfileMetaChip(
                                        text = "${stringResource(R.string.route_smart_auto_short)} · $smartCarrier",
                                        tint = routeTint
                                    )
                                }
                                if (profile.routeChain == RouteChain.SMART_AUTO) {
                                    ProfileMetaChip(
                                        text = stringResource(R.string.profiles_nova_recommended_badge),
                                        tint = look.accent
                                    )
                                }
                                if (isActive && profile.routeChain == RouteChain.SMART_AUTO && runtimeStatus.autoSwitchedCarrier) {
                                    ProfileMetaChip(
                                        text = stringResource(R.string.auto_switched_carrier_badge),
                                        tint = look.secondaryAccent
                                    )
                                }
                                if (
                                    profile.routeChain == RouteChain.AETHER_PSIPHON ||
                                    profile.routeChain == RouteChain.PSIPHON_ONLY ||
                                    profile.routeChain == RouteChain.PSIPHON_REVERSE
                                ) {
                                    ProfileMetaChip(
                                        text = "${countryCodeToFlag(profile.psiphonRegion)} ${profile.psiphonRegion}",
                                        tint = look.secondaryAccent
                                    )
                                }
                                ProfileMetaChip(
                                    text = stringResource(R.string.profiles_details_toggle),
                                    tint = look.textMuted,
                                    modifier = Modifier
                                        .testTag("profile_details_toggle_${profile.id}"),
                                    onClick = { detailsExpanded = !detailsExpanded }
                                )
                            }
                            if (detailsExpanded || advancedMode) {
                                Spacer(modifier = Modifier.height(6.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ProfileMetaChip(
                                        text = profile.routeChain.name.replace("_", " "),
                                        tint = routeTint
                                    )
                                    ProfileMetaChip(
                                        text = profile.aetherProtocol.name.replace("_", "-"),
                                        tint = look.textSecondary
                                    )
                                    ProfileMetaChip(
                                        text = fmtDigits("MTU ${profile.mtu}"),
                                        tint = look.textMuted
                                    )
                                    if (profile.masqueSni.isNotBlank()) {
                                        ProfileMetaChip(
                                            text = "SNI ${profile.masqueSni}",
                                            tint = look.textMuted
                                        )
                                    }
                                }
                            }
                        }
                    }

                    GlassDivider()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!isActive) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.profiles_select),
                                prominent = true,
                                onClick = { onSelectProfile(profile.id) }
                            )
                        } else {
                            GlassBadge(
                                text = stringResource(R.string.profiles_active),
                                color = look.accent
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassCircleButton(
                                icon = GlassIcons.QrFill,
                                contentDescription = stringResource(R.string.profiles_copy_link),
                                size = 40.dp,
                                tint = look.textSecondary,
                                onClick = {
                                    scope.launch {
                                        val (uri, bmp) = onGenerateQr(profile)
                                        qrPreview = Triple(profile.name, uri, bmp)
                                    }
                                }
                            )
                            GlassCircleButton(
                                icon = GlassIcons.Copy,
                                contentDescription = stringResource(R.string.common_copy),
                                size = 40.dp,
                                tint = look.textSecondary,
                                onClick = { onDuplicateProfile(profile.id) }
                            )
                            GlassCircleButton(
                                icon = GlassIcons.Gear,
                                contentDescription = stringResource(R.string.route_options_title),
                                size = 40.dp,
                                tint = look.secondaryAccent,
                                onClick = { routeOptionsProfile = profile },
                                modifier = Modifier.testTag("profile_route_options_${profile.id}")
                            )
                            GlassCircleButton(
                                icon = GlassIcons.Pencil,
                                contentDescription = stringResource(R.string.profiles_edit),
                                size = 40.dp,
                                tint = look.accent,
                                onClick = { editingProfile = profile }
                            )
                            if (profiles.size > 1) {
                                GlassCircleButton(
                                    icon = GlassIcons.Trash,
                                    contentDescription = stringResource(R.string.common_clear),
                                    size = 40.dp,
                                    tint = look.danger,
                                    onClick = { onDeleteProfile(profile.id) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // U3: Collapsible "پیش‌فرض‌های Nova" section
        if (novaDefaultProfiles.isNotEmpty()) {
            item(key = "nova_defaults_header") {
                Row(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(look.fill2)
                        .clickable { novaDefaultsExpanded = !novaDefaultsExpanded }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("profiles_nova_defaults_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = fmtDigits(
                            stringResource(
                                R.string.profiles_nova_defaults_section,
                                novaDefaultProfiles.size
                            )
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textSecondary
                    )
                    Text(
                        text = if (novaDefaultsExpanded) "▲" else "▼" + if (hiddenDefaultCount > 0) " ($hiddenDefaultCount)" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = look.accent
                    )
                }
            }
            val defaultsToShow = if (novaDefaultsExpanded) novaDefaultProfiles else novaDefaultProfiles.filter { it.id == activeProfileId }
            items(defaultsToShow, key = { "def_${it.id}" }) { profile ->
                val isActive = profile.id == activeProfileId
                val displayTitle = deduplicatedTitles[profile.id]
                    ?: app.novavpn.domain.model.ProfileNaming.displayTitle(profile)
                val summaryLine = remember(profile) {
                    app.novavpn.domain.model.ProfileNaming.summaryLine(profile)
                }
                val isH3Route = profile.routeChain == RouteChain.AETHER &&
                    (profile.aetherProtocol == AetherProtocol.MASQUE || profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE) &&
                    !profile.masqueOverH2
                val h3Unavailable = isH3Route && networkProfile?.quicReachable == false
                val hasRealTest = profile.lastPingMs != null && profile.lastPingMs > 0L
                val isTestStale = profile.lastTestAtEpochMs > 0L && (
                    (nowMsForStale - profile.lastTestAtEpochMs) > 600_000L ||
                        (currentNetKey.isNotBlank() && profile.lastTestNetworkKey.isNotBlank() && profile.lastTestNetworkKey != currentNetKey)
                    )
                GlassCard(
                    modifier = Modifier
                        .animateItem()
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .clickable { routeOptionsProfile = profile }
                        .testTag("profile_card_${profile.id}"),
                    elevated = isActive,
                    tintOverride = if (isActive) look.accent.copy(alpha = 0.16f) else null
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (h3Unavailable) look.textMuted else look.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = summaryLine,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (hasRealTest) {
                                    val connSec = profile.lastConnectMs?.let { String.format(java.util.Locale.US, "%.1f", it / 1000.0) } ?: "—"
                                    val exitPart = profile.lastExitCountry.takeIf { it.isNotBlank() }?.let { "$it ✓" } ?: "—"
                                    val realLine = fmtDigits(
                                        stringResource(
                                            R.string.profiles_real_test_result,
                                            connSec,
                                            profile.lastPingMs!!.toInt(),
                                            exitPart
                                        )
                                    )
                                    val ageMin = ((nowMsForStale - profile.lastTestAtEpochMs) / 60_000L).coerceAtLeast(0L)
                                    val badge = if (isTestStale) stringResource(R.string.profiles_real_test_stale)
                                    else fmtDigits(stringResource(R.string.profiles_real_test_label, ageMin.toInt()))
                                    Text(
                                        text = "$realLine · $badge",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isTestStale) look.warning else look.success,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else if (profile.id in batchTestState.skippedSlowIds) {
                                    Text(
                                        text = stringResource(R.string.profiles_test_all_skipped_slow),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.textMuted
                                    )
                                } else if (profile.id in batchTestState.incompleteIds || profile.lastTestError == "incomplete") {
                                    Text(
                                        text = stringResource(R.string.profiles_test_all_incomplete),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.warning
                                    )
                                } else if (profile.id in batchTestState.unsuitableIds || h3Unavailable) {
                                    Text(
                                        text = stringResource(R.string.profiles_test_all_unsuitable),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.textMuted
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            if (!isActive) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.profiles_select),
                                    prominent = true,
                                    onClick = { onSelectProfile(profile.id) }
                                )
                            } else {
                                GlassBadge(
                                    text = stringResource(R.string.profiles_active),
                                    color = look.accent
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTestAllDisconnectDialog) {
        GlassModalDialog(
            onDismissRequest = { showTestAllDisconnectDialog = false },
            title = stringResource(R.string.profiles_test_all_disconnect_title),
            icon = GlassIcons.Bolt
        ) {
            Text(
                text = stringResource(R.string.profiles_test_all_disconnect_body),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textSecondary
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.profiles_test_all_cancel),
                    onClick = { showTestAllDisconnectDialog = false }
                )
                GlassCapsuleButton(
                    text = stringResource(R.string.profiles_test_all_disconnect_confirm),
                    prominent = true,
                    onClick = {
                        showTestAllDisconnectDialog = false
                        onTestAllProfiles(true)
                    },
                    modifier = Modifier.testTag("confirm_disconnect_test_all_button")
                )
            }
        }
    }

    if (showCreateDialog || editingProfile != null) {
        ProfileEditorDialog(
            initial = editingProfile,
            onSave = { saved ->
                onSaveProfile(saved, editingProfile == null || saved.id == activeProfileId)
                editingProfile = null
                showCreateDialog = false
            },
            onDismiss = {
                editingProfile = null
                showCreateDialog = false
            }
        )
    }

    if (showImportTextDialog) {
        val inputFocus = remember { FocusRequester() }
        GlassModalDialog(
            onDismissRequest = { showImportTextDialog = false },
            title = stringResource(R.string.profiles_import_title),
            icon = GlassIcons.Clipboard,
            initialFocusRequester = inputFocus
        ) {
            OutlinedTextField(
                value = importInputText,
                onValueChange = { importInputText = it },
                label = { Text(stringResource(R.string.profiles_import_input_hint)) },
                minLines = 3,
                maxLines = 6,
                shape = RoundedCornerShape(16.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(
                        shape = RoundedCornerShape(16.dp),
                        scaleOnFocus = 1.01f,
                        focusRequester = inputFocus
                    )
            )
            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.profiles_import_clipboard_now),
                    icon = GlassIcons.Clipboard,
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        if (clip.isNotBlank()) {
                            onImportText(clip)
                            importInputText = ""
                            showImportTextDialog = false
                        } else {
                            onNotify(context.getString(R.string.profiles_clipboard_empty))
                        }
                    }
                )
                GlassCapsuleButton(
                    text = stringResource(R.string.profiles_import_file),
                    icon = GlassIcons.Archive,
                    onClick = {
                        runCatching {
                            filePicker.launch(arrayOf("text/*", "application/json", "*/*"))
                        }.onSuccess {
                            showImportTextDialog = false
                        }.onFailure {
                            onNotify(context.getString(R.string.msg_file_picker_unavailable))
                        }
                    }
                )
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        if (clip.isNotBlank()) {
                            importInputText = clip
                        } else {
                            onNotify(context.getString(R.string.profiles_clipboard_empty))
                        }
                    },
                    modifier = Modifier.tvFocusVisual(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.04f)
                ) {
                    Text(stringResource(R.string.profiles_paste_clipboard))
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = { showImportTextDialog = false }
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.profiles_import),
                    prominent = true,
                    onClick = {
                        onImportText(importInputText)
                        importInputText = ""
                        showImportTextDialog = false
                    }
                )
            }
        }
    }

    qrPreview?.let { (name, uri, bmp) ->
        ProfileQrDialog(
            profileName = name,
            shareUri = uri,
            qrBitmap = bmp,
            onCopyUri = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Nova VPN Profile", uri))
                onNotify("Copied share URI to clipboard")
                qrPreview = null
            },
            onDismiss = { qrPreview = null }
        )
    }

    routeOptionsProfile?.let { target ->
        RouteOptionsSheet(
            profile = target,
            advancedMode = advancedMode,
            onSave = { updated ->
                onSaveProfile(updated, updated.id == activeProfileId)
                routeOptionsProfile = null
            },
            onDismiss = { routeOptionsProfile = null }
        )
    }
}

@Composable
private fun RouteOptionsSheet(
    profile: VpnProfile,
    advancedMode: Boolean,
    onSave: (VpnProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val rows = remember(profile.routeChain, advancedMode) {
        RouteConfig(profile.routeChain, advancedMode = advancedMode)
    }
    var proto by remember(profile.id) { mutableStateOf(profile.aetherProtocol) }
    var useH2 by remember(profile.id) { mutableStateOf(profile.masqueOverH2) }
    var sni by remember(profile.id) { mutableStateOf(profile.masqueSni) }
    var scanLevel by remember(profile.id) { mutableStateOf(profile.scanLevel) }
    var exitCountry by remember(profile.id) { mutableStateOf(profile.effectiveExitCountry) }
    var firefoxChained by remember(profile.id) { mutableStateOf(profile.routeChain == RouteChain.AETHER_FIREFOX) }
    var firefoxFastReject by remember(profile.id) { mutableStateOf(profile.firefoxFastRejectPorts) }
    var torUseBridges by remember(profile.id) { mutableStateOf(profile.torUseBridges) }
    var mtuText by remember(profile.id) { mutableStateOf(profile.mtu.toString()) }
    var dnsMode by remember(profile.id) { mutableStateOf(profile.dnsMode) }
    var obfuscation by remember(profile.id) { mutableStateOf(profile.obfuscation) }

    GlassSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.route_options_title),
        icon = GlassIcons.Gear
    ) {
        Text(
            text = stringResource(R.string.route_options_supported_only),
            style = MaterialTheme.typography.bodySmall,
            color = look.textSecondary
        )
        Spacer(modifier = Modifier.height(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { row ->
                when (row.key) {
                    RouteOptionKey.PROTOCOL -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.route_opt_protocol), style = MaterialTheme.typography.labelLarge, color = look.textPrimary)
                            GlassSegmented(
                                options = listOf(
                                    true to "MASQUE H2",
                                    false to "MASQUE H3"
                                ),
                                selected = useH2,
                                onSelect = {
                                    proto = AetherProtocol.MASQUE
                                    useH2 = it
                                }
                            )
                        }
                    }
                    RouteOptionKey.SNI -> {
                        OutlinedTextField(
                            value = sni,
                            onValueChange = { sni = it },
                            label = { Text(stringResource(R.string.route_opt_sni)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.fillMaxWidth().testTag("route_opt_sni_input")
                        )
                    }
                    RouteOptionKey.SCAN_LEVEL -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.route_opt_scan_level), style = MaterialTheme.typography.labelLarge, color = look.textPrimary)
                            GlassSegmented(
                                options = listOf(1 to "1", 2 to "2", 3 to "3"),
                                selected = scanLevel.coerceIn(1, 3),
                                onSelect = { scanLevel = it }
                            )
                        }
                    }
                    RouteOptionKey.EXIT_COUNTRY -> {
                        OutlinedTextField(
                            value = exitCountry,
                            onValueChange = { exitCountry = it.uppercase().take(2) },
                            label = { Text(stringResource(R.string.route_opt_exit_country)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.fillMaxWidth().testTag("route_opt_country_input")
                        )
                    }
                    RouteOptionKey.FIREFOX_MODE -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.route_opt_firefox_mode), style = MaterialTheme.typography.labelLarge, color = look.textPrimary)
                            GlassSegmented(
                                options = listOf(
                                    false to stringResource(R.string.route_opt_firefox_direct),
                                    true to stringResource(R.string.route_opt_firefox_chained)
                                ),
                                selected = firefoxChained,
                                onSelect = { firefoxChained = it }
                            )
                        }
                    }
                    RouteOptionKey.FIREFOX_FAST_REJECT_PORTS -> {
                        GlassSwitchRow(
                            title = stringResource(R.string.route_opt_firefox_fast_fail),
                            checked = firefoxFastReject,
                            onCheckedChange = { firefoxFastReject = it }
                        )
                    }
                    RouteOptionKey.TOR_BRIDGES -> {
                        GlassSwitchRow(
                            title = stringResource(R.string.route_opt_tor_bridges),
                            checked = torUseBridges,
                            onCheckedChange = { torUseBridges = it }
                        )
                    }
                    RouteOptionKey.MTU -> {
                        OutlinedTextField(
                            value = mtuText,
                            onValueChange = { v -> mtuText = v.filter { it.isDigit() }.take(4) },
                            label = { Text(stringResource(R.string.route_opt_mtu)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    RouteOptionKey.DNS -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.route_opt_dns), style = MaterialTheme.typography.labelLarge, color = look.textPrimary)
                            GlassSegmented(
                                options = listOf(DnsMode.DOH to "DoH", DnsMode.DOT to "DoT", DnsMode.PLAIN to "DNS"),
                                selected = dnsMode,
                                onSelect = { dnsMode = it }
                            )
                        }
                    }
                    RouteOptionKey.OBFUSCATION -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.route_opt_obfuscation), style = MaterialTheme.typography.labelLarge, color = look.textPrimary)
                            GlassSegmented(
                                options = listOf(
                                    ObfuscationProfile.AUTO to "Auto",
                                    ObfuscationProfile.NONE to "Off",
                                    ObfuscationProfile.AGGRESSIVE_DPI to "DPI"
                                ),
                                selected = if (obfuscation in listOf(ObfuscationProfile.AUTO, ObfuscationProfile.NONE, ObfuscationProfile.AGGRESSIVE_DPI)) obfuscation else ObfuscationProfile.AUTO,
                                onSelect = { obfuscation = it }
                            )
                        }
                    }
                    RouteOptionKey.AUTO_CONNECT -> {
                        Text(
                            text = stringResource(R.string.route_opt_auto_connect_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textMuted
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            GlassCapsuleButton(
                text = stringResource(R.string.common_cancel),
                onClick = onDismiss
            )
            Spacer(modifier = Modifier.width(10.dp))
            GlassCapsuleButton(
                text = stringResource(R.string.common_save),
                prominent = true,
                onClick = {
                    val cleanCc = exitCountry.trim().uppercase().take(2)
                    val updatedRoute = when {
                        profile.routeChain == RouteChain.FIREFOX && firefoxChained -> RouteChain.AETHER_FIREFOX
                        profile.routeChain == RouteChain.AETHER_FIREFOX && !firefoxChained -> RouteChain.FIREFOX
                        else -> profile.routeChain
                    }
                    val parsedMtu = mtuText.toIntOrNull()?.coerceIn(1200, 1500) ?: profile.mtu
                    onSave(
                        profile.copy(
                            routeChain = updatedRoute,
                            aetherProtocol = proto,
                            masqueOverH2 = useH2,
                            masqueSni = sni.trim().ifBlank { profile.masqueSni },
                            scanLevel = scanLevel.coerceIn(1, 3),
                            exitCountry = cleanCc,
                            psiphonRegion = if (cleanCc.length == 2) cleanCc else "AUTO",
                            firefoxFastRejectPorts = firefoxFastReject,
                            torUseBridges = torUseBridges,
                            mtu = parsedMtu,
                            dnsMode = dnsMode,
                            obfuscation = obfuscation,
                            updatedAtEpochMs = System.currentTimeMillis()
                        )
                    )
                },
                modifier = Modifier.testTag("route_opt_save_button")
            )
        }
    }
}

@Composable
private fun ProfileMetaChip(
    text: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .then(
                if (onClick != null) {
                    Modifier
                        .minimumInteractiveComponentSize()
                        .clip(shape)
                        .clickable(onClick = onClick)
                } else {
                    Modifier.clip(shape)
                }
            )
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1
        )
    }
}
