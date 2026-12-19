package app.novavpn.ui.stats

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.novavpn.core.DevicePlatform
import app.novavpn.core.net.CarrierChoice
import app.novavpn.core.net.DiagnosticSeverity
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.Finding
import app.novavpn.core.net.NetworkProfile
import app.novavpn.core.net.NetworkProfiler
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.displayLabel
import app.novavpn.core.tun.shortTag
import app.novavpn.domain.model.AutoHealDecision
import app.novavpn.domain.model.BufferbloatGrade
import app.novavpn.domain.model.DataUsageDay
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticFixAction
import app.novavpn.domain.model.DiagnosticGroup
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.domain.model.DomainFetchErrorType
import app.novavpn.domain.model.DomainFetchOutcome
import app.novavpn.domain.model.DomainRuleAction
import app.novavpn.domain.model.DomainTestResult
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassRow
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.tvReadOnlyFocusable
import app.novavpn.ui.settings.accordionChevronRotation
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import app.novavpn.ui.theme.formatDurationHms
import com.example.R
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class StatsSubTab { USAGE, DIAGNOSTICS }
private enum class UsagePeriod { DAILY, WEEKLY, MONTHLY }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(
    dailyUsage: List<DataUsageDay>,
    sessions: List<SessionRecord>,
    diagnosticReport: DiagnosticReport,
    networkProfile: NetworkProfile? = null,
    networkProfileRunning: Boolean = false,
    networkFindings: List<Finding> = emptyList(),
    hasExitCountrySelected: Boolean = false,
    openDiagnosticsTabNonce: Int = 0,
    domainTestResult: DomainTestResult? = null,
    domainTestRunning: Boolean = false,
    activeTunEngine: TunEngineType = TunEngineType.NONE,
    tunEnginePreference: TunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
    liveAutoHealDecisions: List<AutoHealDecision> = emptyList(),
    compiledRuleCount: Int = 0,
    aetherAppliedRuleCount: Int = 0,
    aetherRuleLimitExceeded: Boolean = false,
    undoAvailable: Boolean = false,
    onRunDiagnostics: () -> Unit,
    onRunAutoNetworkProfile: () -> Unit = {},
    onBuildNetworkProfileReport: (NetworkProfile) -> String = { p -> NetworkProfiler.formatPlainTextReport(p) },
    onRetryH3AfterProfile: () -> Unit = {},
    onApplyFinding: (Finding) -> Unit = {},
    onApplyAllFindings: () -> Unit = {},
    onRerunFailedDiagnostics: () -> Unit = {},
    onCancelDiagnostics: () -> Unit = {},
    onRunDomainTest: (String) -> Unit = {},
    onExcludeGeoRule: (String) -> Unit = {},
    onRunSpeedTest: () -> Unit = {},
    onCancelSpeedTest: () -> Unit = {},
    onApplySafeFix: () -> Unit,
    onApplyDiagnosticFix: (DiagnosticCheckRow) -> Unit = {},
    onApplyAllFixes: () -> Unit = onApplySafeFix,
    onUndoDiagnosticFix: () -> Unit = {},
    onBuildDiagnosticReport: () -> String = { "" },
    onPostMessage: (String) -> Unit = {},
    onClearStats: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val subTabFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            delay(60)
            runCatching { subTabFocus.requestFocus() }
        }
    }

    var subTab by remember { mutableStateOf(if (openDiagnosticsTabNonce > 0) StatsSubTab.DIAGNOSTICS else StatsSubTab.USAGE) }
    LaunchedEffect(openDiagnosticsTabNonce) {
        if (openDiagnosticsTabNonce > 0) {
            subTab = StatsSubTab.DIAGNOSTICS
        }
    }
    var period by remember { mutableStateOf(UsagePeriod.WEEKLY) }
    var domainQuery by remember { mutableStateOf("") }
    var userGroupOverrides by remember { mutableStateOf<Map<DiagnosticGroup, Boolean>>(emptyMap()) }
    LaunchedEffect(diagnosticReport.running) {
        if (diagnosticReport.running) {
            userGroupOverrides = emptyMap()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (isTv) {
                    Modifier.padding(start = 24.dp, end = 48.dp, top = 36.dp)
                } else {
                    Modifier
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp)
                }
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!isTv) Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier
                .widthIn(max = contentMaxWidth)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.stats_title),
                style = MaterialTheme.typography.headlineMedium,
                color = look.textPrimary
            )
            if (subTab == StatsSubTab.USAGE && (dailyUsage.isNotEmpty() || sessions.isNotEmpty())) {
                GlassCircleButton(
                    icon = GlassIcons.Trash,
                    contentDescription = stringResource(R.string.common_clear),
                    onClick = onClearStats,
                    size = 42.dp,
                    tint = look.textSecondary,
                    backdrop = LocalGlassChrome.current?.wall
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        GlassSegmented(
            options = listOf(
                StatsSubTab.USAGE to stringResource(R.string.stats_tab_usage),
                StatsSubTab.DIAGNOSTICS to stringResource(R.string.stats_tab_diag)
            ),
            selected = subTab,
            onSelect = { subTab = it },
            firstOptionFocusRequester = subTabFocus,
            modifier = Modifier
                .widthIn(max = contentMaxWidth)
                .testTag("stats_subtab_selector")
        )
        Spacer(modifier = Modifier.height(12.dp))

        AnimatedContent(
            targetState = subTab,
            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(180)) },
            label = "stats_subtab_anim",
            modifier = Modifier.fillMaxSize()
        ) { activeTab ->
            val listState = rememberLazyListState()
            ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = if (isTv) 48.dp else 112.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (activeTab == StatsSubTab.USAGE) {
                    item {
                        GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                GlassSegmented(
                                    options = listOf(
                                        UsagePeriod.DAILY to stringResource(R.string.stats_daily),
                                        UsagePeriod.WEEKLY to stringResource(R.string.stats_weekly),
                                        UsagePeriod.MONTHLY to stringResource(R.string.stats_monthly)
                                    ),
                                    selected = period,
                                    onSelect = { period = it }
                                )
                                Spacer(modifier = Modifier.height(14.dp))

                                val slice = when (period) {
                                    UsagePeriod.DAILY -> dailyUsage.takeLast(1)
                                    UsagePeriod.WEEKLY -> dailyUsage.takeLast(7)
                                    UsagePeriod.MONTHLY -> dailyUsage.takeLast(30)
                                }
                                val totalDown = slice.sumOf { it.downloadBytes }
                                val totalUp = slice.sumOf { it.uploadBytes }

                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column {
                                        Text(stringResource(R.string.stats_total_down), style = MaterialTheme.typography.labelMedium, color = look.textSecondary)
                                        Text(
                                            text = fmtDigits(formatBytes(totalDown)),
                                            style = MaterialTheme.typography.titleLarge,
                                            color = look.accent
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(stringResource(R.string.stats_total_up), style = MaterialTheme.typography.labelMedium, color = look.textSecondary)
                                        Text(
                                            text = fmtDigits(formatBytes(totalUp)),
                                            style = MaterialTheme.typography.titleLarge,
                                            color = look.secondaryAccent
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(14.dp))
                                UsageBarChart(days = slice)
                            }
                        }
                    }

                    item {
                        Text(
                            text = stringResource(R.string.stats_recent_sessions),
                            style = MaterialTheme.typography.titleMedium,
                            color = look.textPrimary,
                            modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth().padding(top = 4.dp)
                        )
                    }

                    if (sessions.isEmpty()) {
                        item {
                            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                                GlassRow(
                                    title = stringResource(R.string.stats_no_sessions),
                                    subtitle = stringResource(R.string.stats_no_sessions_sub),
                                    icon = GlassIcons.Timer
                                )
                            }
                        }
                    } else {
                        items(sessions, key = { it.id }) { session ->
                            val timeStr = remember(session.startedAtMs) {
                                DateTimeFormatter.ofPattern("MMM d, HH:mm")
                                    .withZone(ZoneId.systemDefault())
                                    .format(Instant.ofEpochMilli(session.startedAtMs))
                            }
                            GlassCard(
                                modifier = Modifier
                                    .widthIn(max = contentMaxWidth)
                                    .fillMaxWidth()
                                    .tvReadOnlyFocusable(RoundedCornerShape(26.dp))
                            ) {
                                GlassRow(
                                    title = "${countryCodeToFlag(session.exitCountryCode)} ${session.profileName}",
                                    subtitle = fmtDigits("$timeStr · ${formatDurationHms(session.durationSec)} · ↓ ${formatBytes(session.downloadBytes)} / ↑ ${formatBytes(session.uploadBytes)}"),
                                    icon = GlassIcons.Timer
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (session.tunEngine != TunEngineType.NONE) {
                                            GlassBadge(
                                                text = session.tunEngine.shortTag(),
                                                color = look.secondaryAccent
                                            )
                                        }
                                        GlassBadge(text = session.routeChain.name, color = look.accent)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // 1. Diagnostics Header & Controls Card
                    item(key = "diag_header") {
                        GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.stats_diag_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = look.textPrimary
                                    )
                                    Text(
                                        text = stringResource(R.string.stats_diag_sub),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.textSecondary
                                    )
                                }

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (diagnosticReport.running) {
                                        val total = diagnosticReport.checks.size.coerceAtLeast(1)
                                        val done = diagnosticReport.checks.count { it.status != DiagnosticCheckStatus.RUNNING }
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.stats_diag_cancel),
                                            icon = GlassIcons.Stop,
                                            tint = look.danger,
                                            onClick = onCancelDiagnostics,
                                            modifier = Modifier.testTag("cancel_diagnostics_button")
                                        )
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(vertical = 6.dp)
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = look.accent
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = fmtDigits(stringResource(R.string.stats_diag_running_progress, done, total)),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = look.accent
                                            )
                                        }
                                    } else {
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.stats_run_test),
                                            icon = GlassIcons.Play,
                                            prominent = true,
                                            onClick = onRunDiagnostics,
                                            modifier = Modifier.testTag("run_diagnostics_button")
                                        )
                                        GlassCapsuleButton(
                                            text = if (networkProfileRunning) {
                                                stringResource(R.string.stats_diag_auto_network_running)
                                            } else {
                                                stringResource(R.string.stats_diag_auto_network_btn)
                                            },
                                            icon = GlassIcons.Bolt,
                                            enabled = !networkProfileRunning,
                                            onClick = onRunAutoNetworkProfile,
                                            modifier = Modifier.testTag("run_auto_network_profile_button")
                                        )
                                        if (diagnosticReport.hasFailedChecks && diagnosticReport.checks.isNotEmpty()) {
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.stats_diag_rerun_failed),
                                                icon = GlassIcons.Refresh,
                                                onClick = onRerunFailedDiagnostics,
                                                modifier = Modifier.testTag("rerun_failed_diagnostics_button")
                                            )
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.diag_fix_all),
                                                icon = GlassIcons.Wand,
                                                prominent = true,
                                                onClick = onApplyAllFixes,
                                                modifier = Modifier.testTag("fix_all_diagnostics_button")
                                            )
                                        }
                                        if (undoAvailable) {
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.diag_undo),
                                                icon = GlassIcons.Refresh,
                                                onClick = onUndoDiagnosticFix,
                                                modifier = Modifier.testTag("undo_diagnostic_fix_button")
                                            )
                                        }
                                    }
                                }

                                diagnosticReport.safeFixAppliedNote?.let { note ->
                                    Text(
                                        text = note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.success,
                                        modifier = Modifier.testTag("diag_fix_summary_note")
                                    )
                                }

                                if (diagnosticReport.cancelled) {
                                    GlassBadge(
                                        text = stringResource(R.string.stats_diag_cancelled),
                                        color = look.warning
                                    )
                                } else if (diagnosticReport.timestampMs > 0L && !diagnosticReport.running) {
                                    val lastRunStr = remember(diagnosticReport.timestampMs) {
                                        DateTimeFormatter.ofPattern("HH:mm:ss")
                                            .withZone(ZoneId.systemDefault())
                                            .format(Instant.ofEpochMilli(diagnosticReport.timestampMs))
                                    }
                                    Text(
                                        text = fmtDigits(stringResource(R.string.stats_diag_last_run, lastRunStr)),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = look.textSecondary
                                    )
                                }

                                val singBoxAvailable = remember { SingBoxTunEngine.isAvailable() }
                                val effectiveEngineBase = if (activeTunEngine != TunEngineType.NONE) {
                                    activeTunEngine.displayLabel()
                                } else {
                                    (TunEngineManager.resolveEngineTypes(tunEnginePreference, singBoxAvailable)
                                        .firstOrNull() ?: TunEngineType.HEV_SOCKS5_TUNNEL)
                                        .displayLabel()
                                }
                                val libboxVer = remember(singBoxAvailable) { SingBoxTunEngine.libboxVersion() }
                                val availabilityErr = remember(singBoxAvailable) { SingBoxTunEngine.lastAvailabilityError }
                                val lastErr = TunEngineManager.lastKnownEngineError ?: availabilityErr
                                val effectiveEngineLabel = buildString {
                                    append(effectiveEngineBase)
                                    if (!libboxVer.isNullOrBlank()) {
                                        append(" (libbox ")
                                        append(libboxVer)
                                        append(")")
                                    }
                                    if (!lastErr.isNullOrBlank()) {
                                        append(" · ")
                                        append(lastErr)
                                    }
                                }
                                GlassDivider()
                                GlassRow(
                                    title = stringResource(R.string.stats_tun_engine),
                                    subtitle = effectiveEngineLabel,
                                    icon = GlassIcons.Server,
                                    modifier = Modifier.testTag("stats_tun_engine_row")
                                )
                            }
                        }
                    }

                    // 1a. Auto Network Profile Card
                    if (networkProfileRunning || networkProfile != null) {
                        item(key = "diag_auto_network_profile") {
                            AutoNetworkProfileCard(
                                profile = networkProfile,
                                running = networkProfileRunning,
                                hasExitCountrySelected = hasExitCountrySelected,
                                onCopyReport = { prof ->
                                    val reportText = onBuildNetworkProfileReport(prof)
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Nova Network Profile", reportText))
                                    onPostMessage(context.getString(R.string.stats_diag_auto_network_report_copied))
                                },
                                onRetryH3 = onRetryH3AfterProfile,
                                modifier = Modifier
                                    .widthIn(max = contentMaxWidth)
                                    .fillMaxWidth()
                            )
                        }
                        if (networkFindings.isNotEmpty() || undoAvailable) {
                            item(key = "diag_auto_network_findings") {
                                DiagnosisFindingsSection(
                                    findings = networkFindings,
                                    undoAvailable = undoAvailable,
                                    onApplyFinding = onApplyFinding,
                                    onApplyAllFindings = onApplyAllFindings,
                                    onUndo = onUndoDiagnosticFix,
                                    modifier = Modifier
                                        .widthIn(max = contentMaxWidth)
                                        .fillMaxWidth()
                                )
                            }
                        }
                    }

                    // 1b. Domain Tester Card
                    item(key = "diag_domain_tester") {
                        DomainTesterCard(
                            query = domainQuery,
                            onQueryChange = { domainQuery = it },
                            running = domainTestRunning,
                            result = domainTestResult,
                            onRunTest = { onRunDomainTest(domainQuery) },
                            onExcludeDomain = { onExcludeGeoRule(it) },
                            modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()
                        )
                    }

                    // 1c. Aether 96 KB CLI Rule Limit Warning Card
                    if (
                        aetherRuleLimitExceeded &&
                        activeTunEngine != TunEngineType.SING_BOX_LIBBOX &&
                        tunEnginePreference != TunEnginePreference.SINGBOX_ONLY
                    ) {
                        item(key = "diag_aether_geo_limit") {
                            GlassCard(
                                modifier = Modifier
                                    .widthIn(max = contentMaxWidth)
                                    .fillMaxWidth()
                                    .testTag("diag_aether_limit_card"),
                                tintOverride = look.warning.copy(alpha = 0.14f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = GlassIcons.Warning,
                                            contentDescription = null,
                                            tint = look.warning,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.diag_geo_aether_limit_title),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = look.warning
                                        )
                                    }
                                    Text(
                                        text = fmtDigits(
                                            stringResource(
                                                R.string.diag_geo_aether_limit_body,
                                                compiledRuleCount,
                                                aetherAppliedRuleCount
                                            )
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.textPrimary
                                    )
                                }
                            }
                        }
                    }

                    // 1d. Recent Auto-Heal Decisions Card
                    item(key = "diag_auto_heal_history") {
                        val decisions = (diagnosticReport.autoHealDecisions.ifEmpty { liveAutoHealDecisions })
                            .takeLast(5)
                            .reversed()
                        GlassCard(
                            modifier = Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxWidth()
                                .testTag("diag_auto_heal_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = GlassIcons.Bolt,
                                        contentDescription = null,
                                        tint = look.accent,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.diag_auto_heal_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = look.textPrimary
                                    )
                                }
                                if (decisions.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.diag_auto_heal_empty),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.textSecondary
                                    )
                                } else {
                                    decisions.forEachIndexed { idx, d ->
                                        if (idx > 0) GlassDivider(insetStart = 0.dp)
                                        val timeLabel = remember(d.timestampMs) {
                                            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
                                                .withZone(ZoneId.systemDefault())
                                                .format(Instant.ofEpochMilli(d.timestampMs))
                                        }
                                        val isPositive = d.outcome.contains("ok", ignoreCase = true) ||
                                            d.outcome.contains("recover", ignoreCase = true) ||
                                            d.outcome.contains("success", ignoreCase = true) ||
                                            d.outcome.contains("failover", ignoreCase = true)
                                        val outcomeColor = if (isPositive) look.success else look.warning
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = fmtDigits(
                                                        buildString {
                                                            append(timeLabel)
                                                            append(" · ")
                                                            append(d.reason)
                                                            d.latencyMs?.let { append(" (${it} ms)") }
                                                        }
                                                    ),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = look.textPrimary,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                GlassBadge(text = d.outcome, color = outcomeColor)
                                            }
                                            Text(
                                                text = d.stepTaken,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = look.textSecondary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2. Collapsible Diagnostic Groups (Connection, Routing & Geo, Leaks & DNS, Device)
                    val groupedChecks = DiagnosticsEngine.groupDiagnosticChecks(diagnosticReport.checks)
                    val nonSpeedGroups = listOf(
                        DiagnosticGroup.CONNECTION,
                        DiagnosticGroup.ROUTING_GEO,
                        DiagnosticGroup.LEAKS_DNS,
                        DiagnosticGroup.DEVICE
                    )
                    if (diagnosticReport.checks.isNotEmpty()) {
                        nonSpeedGroups.forEach { group ->
                            val rows = groupedChecks[group].orEmpty()
                            if (rows.isNotEmpty()) {
                                item(key = "diag_group_${group.name}") {
                                    val autoExpand = DiagnosticsEngine.shouldExpandDiagnosticGroup(rows)
                                    val expanded = userGroupOverrides[group] ?: autoExpand
                                    val groupStatus = when {
                                        rows.any { it.status == DiagnosticCheckStatus.FAIL } -> DiagnosticCheckStatus.FAIL
                                        rows.any { it.status == DiagnosticCheckStatus.WARNING } -> DiagnosticCheckStatus.WARNING
                                        rows.any { it.status == DiagnosticCheckStatus.RUNNING } -> DiagnosticCheckStatus.RUNNING
                                        else -> DiagnosticCheckStatus.OK
                                    }
                                    DiagnosticGroupAccordionCard(
                                        group = group,
                                        status = groupStatus,
                                        expanded = expanded,
                                        onToggle = {
                                            userGroupOverrides = userGroupOverrides.toMutableMap().apply {
                                                put(group, !expanded)
                                            }
                                        },
                                        modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()
                                    ) {
                                        rows.forEachIndexed { idx, check ->
                                            if (idx > 0) GlassDivider()
                                            DiagnosticFindingItem(
                                                check = check,
                                                onApplyFix = { onApplyDiagnosticFix(check) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 3. Group 5: Speed & Bufferbloat (Opt-in, collapsed by default when idle/OK)
                    item(key = "diag_group_SPEED") {
                        val speedResult = diagnosticReport.speedTestResult
                        val speedAutoExpand = DiagnosticsEngine.shouldExpandDiagnosticGroup(
                            checks = emptyList(),
                            speedTestError = diagnosticReport.speedTestError,
                            speedTestRunning = diagnosticReport.speedTestRunning
                        ) || speedResult != null
                        val speedExpanded = userGroupOverrides[DiagnosticGroup.SPEED] ?: speedAutoExpand
                        val speedGroupStatus = when {
                            diagnosticReport.speedTestRunning -> DiagnosticCheckStatus.RUNNING
                            !diagnosticReport.speedTestError.isNullOrBlank() ||
                                speedResult?.errorMessage != null ||
                                speedResult?.bufferbloatGrade == BufferbloatGrade.BAD ||
                                speedResult?.uploadBufferbloatGrade == BufferbloatGrade.BAD -> DiagnosticCheckStatus.WARNING
                            else -> DiagnosticCheckStatus.OK
                        }
                        DiagnosticGroupAccordionCard(
                            group = DiagnosticGroup.SPEED,
                            status = speedGroupStatus,
                            expanded = speedExpanded,
                            onToggle = {
                                userGroupOverrides = userGroupOverrides.toMutableMap().apply {
                                    put(DiagnosticGroup.SPEED, !speedExpanded)
                                }
                            },
                            modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.stats_speed_sub_v2),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )

                                if (diagnosticReport.speedTestRunning) {
                                    val pct = (diagnosticReport.speedTestProgress * 100f).toInt().coerceIn(0, 100)
                                    Text(
                                        text = fmtDigits(stringResource(R.string.stats_speed_running, pct)),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = look.accent
                                    )
                                    LinearProgressIndicator(
                                        progress = { diagnosticReport.speedTestProgress.coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp)),
                                        color = look.accent,
                                        trackColor = look.fill2
                                    )
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.stats_speed_cancel),
                                        icon = GlassIcons.Stop,
                                        tint = look.danger,
                                        onClick = onCancelSpeedTest,
                                        modifier = Modifier.testTag("cancel_speed_test_button")
                                    )
                                } else {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.stats_speed_run),
                                        icon = GlassIcons.Speed,
                                        prominent = true,
                                        onClick = {
                                            userGroupOverrides = userGroupOverrides + (DiagnosticGroup.SPEED to true)
                                            onRunSpeedTest()
                                        },
                                        modifier = Modifier.testTag("run_speed_test_button")
                                    )
                                }

                                val speedErr = diagnosticReport.speedTestError ?: speedResult?.errorMessage
                                speedErr?.let { err ->
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.danger
                                    )
                                }

                                speedResult?.let { speed ->
                                    GlassDivider()
                                    Text(
                                        text = stringResource(
                                            if (speed.viaTunnel) R.string.speed_path_tunnel
                                            else R.string.speed_path_direct
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = look.textSecondary
                                    )
                                    val dlMbps = fmtDigits(String.format(Locale.US, "%.2f", speed.downloadMbps))
                                    val dlBytes = fmtDigits(formatBytes(speed.bytesDownloaded))
                                    val dlDur = fmtDigits(speed.durationMs.toString())
                                    Text(
                                        text = stringResource(R.string.speed_download_label, dlMbps, dlBytes, dlDur) +
                                            (speed.downloadHost.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                                        style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFamily),
                                        color = look.accent
                                    )
                                    if (speed.bytesUploaded > 0L) {
                                        val ulMbps = fmtDigits(String.format(Locale.US, "%.2f", speed.uploadMbps))
                                        val ulBytes = fmtDigits(formatBytes(speed.bytesUploaded))
                                        val ulDur = fmtDigits(speed.uploadDurationMs.toString())
                                        Text(
                                            text = stringResource(R.string.speed_upload_label, ulMbps, ulBytes, ulDur) +
                                                (speed.uploadHost.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                                            style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = look.secondaryAccent
                                        )
                                    }
                                    if (speed.loadedLatencyMs != null && speed.baselineLatencyMs != null && speed.bufferbloatDeltaMs != null) {
                                        val gradeLabel = bufferbloatGradeLabel(speed.bufferbloatGrade)
                                        val gradeColor = bufferbloatGradeColor(speed.bufferbloatGrade)
                                        Text(
                                            text = fmtDigits(
                                                stringResource(
                                                    R.string.speed_bufferbloat_line,
                                                    stringResource(R.string.speed_phase_dl),
                                                    speed.loadedLatencyMs.toString(),
                                                    (speed.loadedLatencyP90Ms ?: speed.loadedLatencyMs).toString(),
                                                    speed.baselineLatencyMs.toString(),
                                                    speed.bufferbloatDeltaMs.toString(),
                                                    gradeLabel
                                                )
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = gradeColor
                                        )
                                    }
                                    if (speed.uploadLoadedLatencyMs != null && speed.baselineLatencyMs != null && speed.uploadBufferbloatDeltaMs != null) {
                                        val gradeLabel = bufferbloatGradeLabel(speed.uploadBufferbloatGrade)
                                        val gradeColor = bufferbloatGradeColor(speed.uploadBufferbloatGrade)
                                        Text(
                                            text = fmtDigits(
                                                stringResource(
                                                    R.string.speed_bufferbloat_line,
                                                    stringResource(R.string.speed_phase_ul),
                                                    speed.uploadLoadedLatencyMs.toString(),
                                                    (speed.uploadLoadedLatencyP90Ms ?: speed.uploadLoadedLatencyMs).toString(),
                                                    speed.baselineLatencyMs.toString(),
                                                    speed.uploadBufferbloatDeltaMs.toString(),
                                                    gradeLabel
                                                )
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = gradeColor
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 4. Copy/Share Masked Report Card
                    if (diagnosticReport.timestampMs > 0L || diagnosticReport.checks.isNotEmpty() || diagnosticReport.speedTestResult != null) {
                        item(key = "diag_share_card") {
                            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val copiedMsg = stringResource(R.string.stats_diag_report_copied)
                                    val shareChooserTitle = stringResource(R.string.stats_diag_share_chooser)
                                    val noAppMsg = stringResource(R.string.msg_no_app_available)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.stats_diag_copy_report),
                                            icon = GlassIcons.Copy,
                                            onClick = {
                                                val reportText = onBuildDiagnosticReport()
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                cm?.setPrimaryClip(ClipData.newPlainText("Nova VPN Diagnostics", reportText))
                                                onPostMessage(copiedMsg)
                                            },
                                            modifier = Modifier.testTag("copy_diagnostic_report_button")
                                        )
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.stats_diag_share_report),
                                            icon = GlassIcons.Share,
                                            onClick = {
                                                val reportText = onBuildDiagnosticReport()
                                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_TEXT, reportText)
                                                }
                                                val chooser = Intent.createChooser(sendIntent, shareChooserTitle)
                                                if (!DevicePlatform.safeStartActivity(context, chooser)) {
                                                    onPostMessage(noAppMsg)
                                                }
                                            },
                                            modifier = Modifier.testTag("share_diagnostic_report_button")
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
}

@Composable
private fun bufferbloatGradeLabel(grade: BufferbloatGrade?): String = when (grade) {
    BufferbloatGrade.GOOD -> stringResource(R.string.speed_grade_good)
    BufferbloatGrade.MODERATE -> stringResource(R.string.speed_grade_moderate)
    BufferbloatGrade.BAD -> stringResource(R.string.speed_grade_bad)
    null -> "-"
}

@Composable
private fun bufferbloatGradeColor(grade: BufferbloatGrade?): Color {
    val look = LocalGlassLook.current
    return when (grade) {
        BufferbloatGrade.GOOD -> look.success
        BufferbloatGrade.MODERATE -> look.warning
        BufferbloatGrade.BAD -> look.danger
        null -> look.textSecondary
    }
}

@Composable
private fun diagnosticGroupMeta(group: DiagnosticGroup): Pair<String, ImageVector> = when (group) {
    DiagnosticGroup.CONNECTION -> stringResource(R.string.diag_group_connection) to GlassIcons.Server
    DiagnosticGroup.ROUTING_GEO -> stringResource(R.string.diag_group_routing_geo) to GlassIcons.Routing
    DiagnosticGroup.LEAKS_DNS -> stringResource(R.string.diag_group_leaks_dns) to GlassIcons.LockShield
    DiagnosticGroup.DEVICE -> stringResource(R.string.diag_group_device) to GlassIcons.Shield
    DiagnosticGroup.SPEED -> stringResource(R.string.diag_group_speed) to GlassIcons.Speed
}

@Composable
private fun DiagnosticGroupAccordionCard(
    group: DiagnosticGroup,
    status: DiagnosticCheckStatus,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val (title, icon) = diagnosticGroupMeta(group)
    val stateLabel = stringResource(
        if (expanded) R.string.settings_section_expanded else R.string.settings_section_collapsed
    )
    val (statusColor, statusLabel) = when (status) {
        DiagnosticCheckStatus.OK -> look.success to stringResource(R.string.stats_diag_status_ok)
        DiagnosticCheckStatus.WARNING -> look.warning to stringResource(R.string.stats_diag_status_warn)
        DiagnosticCheckStatus.FAIL -> look.danger to stringResource(R.string.stats_diag_status_fail)
        DiagnosticCheckStatus.RUNNING -> look.accent to stringResource(R.string.stats_diag_status_running)
    }
    val chevronRot by animateFloatAsState(
        targetValue = accordionChevronRotation(expanded = expanded, isRtl = isRtl),
        animationSpec = tween(durationMillis = 220),
        label = "diag_group_chevron_${group.name}"
    )
    val headerShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 18.dp, bottomEnd = 18.dp)

    GlassCard(modifier = modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .tvFocusable(
                        shape = headerShape,
                        scaleOnFocus = 1.015f,
                        role = Role.Button,
                        onClick = onToggle
                    )
                    .semantics {
                        stateDescription = stateLabel
                        contentDescription = "$title, $statusLabel, $stateLabel"
                    }
                    .testTag("diag_group_header_${group.name.lowercase(Locale.US)}")
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GlassBadge(text = statusLabel, color = statusColor)
                    Icon(
                        imageVector = GlassIcons.ChevronRight,
                        contentDescription = null,
                        tint = look.textSecondary,
                        modifier = Modifier
                            .size(18.dp)
                            .graphicsLayer { rotationZ = chevronRot }
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(240)) + fadeIn(tween(200)),
                exit = shrinkVertically(tween(200)) + fadeOut(tween(150))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    GlassDivider()
                    content()
                }
            }
        }
    }
}

@Composable
private fun fixButtonLabel(check: DiagnosticCheckRow): String? = when (check.fixAction) {
    DiagnosticFixAction.APPLY_IRAN_DAT_PRESET -> stringResource(R.string.diag_fix_apply_iran_dat)
    DiagnosticFixAction.SWITCH_DNS_DOH -> stringResource(R.string.diag_fix_switch_doh)
    DiagnosticFixAction.ENFORCE_IPV6_DROP -> stringResource(R.string.diag_fix_enforce_ipv6_drop)
    DiagnosticFixAction.APPLY_PROBED_MTU -> {
        val mtu = check.fixValue?.toIntOrNull() ?: 1280
        fmtDigits(stringResource(R.string.diag_fix_set_mtu, mtu))
    }
    DiagnosticFixAction.CLEAR_STALE_GATEWAY_RECONNECT -> stringResource(R.string.diag_fix_clear_gateway)
    DiagnosticFixAction.REPLACE_BLOCKED_SNI -> stringResource(
        R.string.diag_fix_replace_sni,
        check.fixValue?.takeIf { it.isNotBlank() } ?: app.novavpn.domain.model.VpnProfile.DEFAULT_MASQUE_SNI
    )
    DiagnosticFixAction.REQUEST_BATTERY_EXEMPT -> stringResource(R.string.diag_fix_battery)
    DiagnosticFixAction.REQUEST_NOTIFICATIONS -> stringResource(R.string.diag_fix_notifications)
    DiagnosticFixAction.OPEN_VPN_SETTINGS -> stringResource(R.string.diag_fix_open_vpn_settings)
    DiagnosticFixAction.OPEN_DATE_SETTINGS -> stringResource(R.string.diag_fix_open_date_settings)
    DiagnosticFixAction.NONE,
    DiagnosticFixAction.MANUAL,
    DiagnosticFixAction.EXPLAIN_MISSING_BINARY -> null
}

@Composable
private fun DiagnosticFindingItem(
    check: DiagnosticCheckRow,
    onApplyFix: () -> Unit
) {
    val look = LocalGlassLook.current
    val statusColor: Color
    val statusLabel: String
    when (check.status) {
        DiagnosticCheckStatus.OK -> {
            statusColor = look.success
            statusLabel = stringResource(R.string.stats_diag_status_ok)
        }
        DiagnosticCheckStatus.WARNING -> {
            statusColor = look.warning
            statusLabel = stringResource(R.string.stats_diag_status_warn)
        }
        DiagnosticCheckStatus.FAIL -> {
            statusColor = look.danger
            statusLabel = stringResource(R.string.stats_diag_status_fail)
        }
        DiagnosticCheckStatus.RUNNING -> {
            statusColor = look.accent
            statusLabel = stringResource(R.string.stats_diag_status_running)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .tvReadOnlyFocusable(RoundedCornerShape(16.dp))
            .testTag("diag_check_${check.id.name.lowercase(Locale.US)}")
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                if (check.status == DiagnosticCheckStatus.RUNNING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = look.accent
                    )
                } else {
                    Icon(
                        imageVector = when (check.status) {
                            DiagnosticCheckStatus.OK -> GlassIcons.CheckCircle
                            DiagnosticCheckStatus.WARNING -> GlassIcons.Warning
                            DiagnosticCheckStatus.FAIL -> GlassIcons.Close
                            DiagnosticCheckStatus.RUNNING -> GlassIcons.Refresh
                        },
                        contentDescription = statusLabel,
                        tint = statusColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = check.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = look.textPrimary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                check.durationMs?.let { ms ->
                    Text(
                        text = fmtDigits("${ms} ms"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.textMuted
                    )
                }
                if (check.fixApplied && check.status == DiagnosticCheckStatus.OK) {
                    GlassBadge(text = stringResource(R.string.diag_fixed_badge), color = look.success)
                } else {
                    GlassBadge(text = statusLabel, color = statusColor)
                }
            }
        }

        Text(
            text = fmtDigits(check.summary),
            style = MaterialTheme.typography.bodyMedium,
            color = look.textPrimary
        )

        if (!check.beforeSummary.isNullOrBlank()) {
            Text(
                text = fmtDigits(stringResource(R.string.diag_before_summary, check.beforeSummary)),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )
        }
        if (!check.afterSummary.isNullOrBlank() && check.afterSummary != check.summary) {
            Text(
                text = fmtDigits(stringResource(R.string.diag_after_summary, check.afterSummary)),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
        }
        if (!check.fixEvidence.isNullOrBlank()) {
            Text(
                text = fmtDigits(stringResource(R.string.diag_fix_evidence, check.fixEvidence)),
                style = MaterialTheme.typography.bodySmall,
                color = if (check.fixApplied) look.success else look.textSecondary
            )
        }
        if (!check.fixError.isNullOrBlank() && !check.fixApplied) {
            Text(
                text = fmtDigits(stringResource(R.string.diag_fix_error, check.fixError)),
                style = MaterialTheme.typography.bodySmall,
                color = look.danger
            )
        }

        if (check.status != DiagnosticCheckStatus.OK && check.explanation.isNotBlank()) {
            Text(
                text = check.explanation,
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
        }

        val actionLabel = if (check.status != DiagnosticCheckStatus.OK) fixButtonLabel(check) else null
        if (actionLabel != null) {
            GlassCapsuleButton(
                text = actionLabel,
                icon = GlassIcons.Wand,
                prominent = true,
                onClick = onApplyFix,
                modifier = Modifier.testTag("diag_fix_${check.id.name.lowercase(Locale.US)}")
            )
        } else if (check.status != DiagnosticCheckStatus.OK && !check.suggestedFix.isNullOrBlank()) {
            val fixShape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(fixShape)
                    .background(statusColor.copy(alpha = 0.12f), fixShape)
                    .border(0.8.dp, statusColor.copy(alpha = 0.35f), fixShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = check.suggestedFix,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textPrimary
                )
            }
        }
    }
}

@Composable
private fun DiagnosticStatusRow(title: String, summary: String, safe: Boolean?) {
    val look = LocalGlassLook.current
    GlassRow(
        title = title,
        subtitle = summary,
        icon = if (safe == true) GlassIcons.CheckCircle else GlassIcons.Warning,
        iconTint = if (safe == true) look.success else look.warning
    )
}

@Composable
private fun UsageBarChart(days: List<DataUsageDay>) {
    val look = LocalGlassLook.current
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
    ) {
        if (days.isEmpty()) {
            drawLine(
                color = look.cardBorder.copy(alpha = 0.5f),
                start = Offset(0f, size.height - 6f),
                end = Offset(size.width, size.height - 6f),
                strokeWidth = 2f
            )
            return@Canvas
        }
        val maxBytes = days.maxOf { it.downloadBytes + it.uploadBytes }.coerceAtLeast(1024L).toFloat()
        val count = days.size.coerceAtLeast(1)
        val slotWidth = size.width / count
        val barWidth = (slotWidth * 0.52f).coerceIn(8f, 36f)

        days.forEachIndexed { idx, day ->
            val total = (day.downloadBytes + day.uploadBytes).toFloat()
            val h = (total / maxBytes) * (size.height - 16f)
            val x = idx * slotWidth + (slotWidth - barWidth) / 2f
            val y = size.height - h
            drawRoundRect(
                brush = Brush.verticalGradient(listOf(look.accent, look.secondaryAccent)),
                topLeft = Offset(x, y),
                size = Size(barWidth, h.coerceAtLeast(6f)),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DomainTesterCard(
    query: String,
    onQueryChange: (String) -> Unit,
    running: Boolean,
    result: DomainTestResult?,
    onRunTest: () -> Unit,
    onExcludeDomain: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    GlassCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = GlassIcons.Globe,
                    contentDescription = null,
                    tint = look.accent,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.diag_domain_tester_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = look.textPrimary
                )
            }
            Text(
                text = stringResource(R.string.diag_domain_tester_sub),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )

            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text(stringResource(R.string.diag_domain_tester_hint)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(shape = RoundedCornerShape(14.dp), scaleOnFocus = 1.01f)
                    .testTag("domain_tester_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassCapsuleButton(
                    text = if (running) stringResource(R.string.diag_domain_tester_running) else stringResource(R.string.diag_domain_tester_run),
                    icon = GlassIcons.Search,
                    prominent = true,
                    onClick = { if (!running && query.isNotBlank()) onRunTest() },
                    modifier = Modifier.testTag("domain_tester_run_button")
                )
                if (running) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = look.accent
                    )
                }
            }

            if (result != null) {
                GlassDivider(insetStart = 0.dp)
                val actionLabel = when (result.ruleMatch.action) {
                    DomainRuleAction.DIRECT -> stringResource(R.string.geo_dir_direct)
                    DomainRuleAction.BLOCK -> stringResource(R.string.geo_dir_block)
                    DomainRuleAction.PROXY -> stringResource(R.string.geo_dir_proxy)
                }
                val actionColor = when (result.ruleMatch.action) {
                    DomainRuleAction.DIRECT -> look.success
                    DomainRuleAction.BLOCK -> look.danger
                    DomainRuleAction.PROXY -> look.accent
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    GlassBadge(text = actionLabel, color = actionColor)
                    if (result.systemDnsIspBlocked) {
                        GlassBadge(
                            text = stringResource(R.string.diag_domain_tester_isp_blocked),
                            color = look.warning
                        )
                    }
                }

                Text(
                    text = stringResource(
                        R.string.diag_domain_tester_rule,
                        result.ruleMatch.matchedRule ?: stringResource(R.string.diag_domain_tester_rule_none),
                        actionLabel,
                        result.ruleMatch.sourceLabel
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = look.textPrimary
                )

                val sysIpsText = if (result.systemResolvedIps.isEmpty()) {
                    stringResource(R.string.diag_domain_tester_no_ips)
                } else {
                    result.systemResolvedIps.joinToString(", ")
                }
                Text(
                    text = fmtDigits(stringResource(R.string.diag_domain_tester_sys_dns, sysIpsText)),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = if (result.systemDnsIspBlocked) look.warning else look.textSecondary
                )

                if (result.tunnelResolvedIps.isNotEmpty()) {
                    Text(
                        text = fmtDigits(
                            stringResource(
                                R.string.diag_domain_tester_tun_dns,
                                result.tunnelResolvedIps.joinToString(", ")
                            )
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.textSecondary
                    )
                }

                result.directFetch?.let { direct ->
                    Text(
                        text = fmtDigits(
                            stringResource(
                                R.string.diag_domain_tester_direct_fetch,
                                formatFetchOutcomeLabel(direct)
                            )
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = if (direct.reachable) look.success else look.danger
                    )
                }

                result.tunnelFetch?.let { tunnel ->
                    Text(
                        text = fmtDigits(
                            stringResource(
                                R.string.diag_domain_tester_tunnel_fetch,
                                formatFetchOutcomeLabel(tunnel)
                            )
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = if (tunnel.reachable) look.success else look.danger
                    )
                }

                if (result.verdictMessage.isNotBlank()) {
                    val bannerColor = if (result.verdictWarning) look.warning else look.success
                    val bannerShape = RoundedCornerShape(14.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(bannerShape)
                            .background(bannerColor.copy(alpha = 0.14f), bannerShape)
                            .border(0.8.dp, bannerColor.copy(alpha = 0.36f), bannerShape)
                            .padding(12.dp)
                            .testTag("domain_tester_verdict_banner"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = result.verdictMessage,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = look.textPrimary
                        )
                        if (result.canExcludeFromDirect && result.queryDomain.isNotBlank()) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.diag_domain_tester_exclude_btn),
                                icon = GlassIcons.Shield,
                                prominent = true,
                                tint = look.warning,
                                onClick = { onExcludeDomain(result.queryDomain) },
                                modifier = Modifier.testTag("domain_tester_exclude_button")
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatFetchOutcomeLabel(outcome: DomainFetchOutcome): String {
    val latency = outcome.latencyMs?.let { "${it} ms" }
    return if (outcome.reachable) {
        listOfNotNull(
            outcome.httpCode?.let { "HTTP $it" } ?: "OK",
            latency
        ).joinToString(" · ")
    } else {
        val codeName = when (outcome.errorType) {
            DomainFetchErrorType.RESET -> "RESET"
            DomainFetchErrorType.TIMEOUT -> "TIMEOUT"
            DomainFetchErrorType.TLS_ERROR -> "TLS_ERROR"
            DomainFetchErrorType.HTTP_CODE -> outcome.httpCode?.let { "HTTP $it" } ?: "HTTP_ERROR"
            DomainFetchErrorType.DNS_BLOCK_PAGE -> "DNS_BLOCK_PAGE"
            DomainFetchErrorType.NETWORK_ERROR -> "NETWORK_ERROR"
            DomainFetchErrorType.NONE -> "FAILED"
        }
        listOfNotNull(codeName, latency, outcome.errorDetail?.take(48)).joinToString(" · ")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoNetworkProfileCard(
    profile: NetworkProfile?,
    running: Boolean,
    hasExitCountrySelected: Boolean,
    onCopyReport: (NetworkProfile) -> Unit,
    onRetryH3: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    GlassCard(modifier = modifier.testTag("auto_network_profile_card")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = GlassIcons.Bolt,
                        contentDescription = null,
                        tint = look.accent,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.stats_diag_auto_network_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary
                    )
                }
                if (running) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = look.accent
                    )
                } else if (profile != null) {
                    val plan = remember(profile, hasExitCountrySelected) {
                        NetworkProfiler.recommendPlan(profile, hasExitCountrySelected)
                    }
                    GlassBadge(
                        text = if (plan.carrier == CarrierChoice.H2) {
                            if (plan.usePsiphon) "H2 + Psiphon" else "H2"
                        } else {
                            "H3"
                        },
                        color = if (plan.carrier == CarrierChoice.H2) look.warning else look.success
                    )
                }
            }

            if (running && profile == null) {
                Text(
                    text = stringResource(R.string.stats_diag_auto_network_running),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }

            if (profile != null) {
                val plan = remember(profile, hasExitCountrySelected) {
                    NetworkProfiler.recommendPlan(profile, hasExitCountrySelected)
                }
                Text(
                    text = stringResource(R.string.stats_diag_auto_network_operator, profile.operatorKey),
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                    color = look.textSecondary
                )

                GlassDivider(insetStart = 0.dp)

                val udpValue = if (profile.udpOpen) {
                    fmtDigits(stringResource(R.string.stats_diag_auto_network_udp_open, profile.udpScore))
                } else {
                    fmtDigits(stringResource(R.string.stats_diag_auto_network_udp_closed, profile.udpScore))
                }
                NetworkProfileMetricRow(
                    label = stringResource(R.string.stats_diag_auto_network_udp),
                    value = udpValue,
                    valueColor = when {
                        profile.udpScore >= 2 -> look.success
                        profile.udpScore == 1 -> look.warning
                        else -> look.danger
                    }
                )

                NetworkProfileMetricRow(
                    label = stringResource(R.string.stats_diag_auto_network_quic),
                    value = stringResource(
                        if (profile.quicReachable) R.string.stats_diag_auto_network_quic_ok
                        else R.string.stats_diag_auto_network_quic_blocked
                    ),
                    valueColor = if (profile.quicReachable) look.success else look.danger
                )

                val h2Value = if (profile.h2Port != null) {
                    fmtDigits(
                        stringResource(
                            R.string.stats_diag_auto_network_h2_ok,
                            profile.h2Port,
                            (profile.h2LatencyMs ?: 0L).toInt()
                        )
                    )
                } else {
                    stringResource(R.string.stats_diag_auto_network_h2_fail)
                }
                NetworkProfileMetricRow(
                    label = stringResource(R.string.stats_diag_auto_network_h2),
                    value = h2Value,
                    valueColor = if (profile.h2Port != null) look.success else look.danger
                )

                NetworkProfileMetricRow(
                    label = stringResource(R.string.stats_diag_auto_network_dns),
                    value = stringResource(
                        if (profile.dnsPoisoned) R.string.stats_diag_auto_network_dns_poisoned
                        else R.string.stats_diag_auto_network_dns_clean
                    ),
                    valueColor = if (profile.dnsPoisoned) look.warning else look.success
                )

                NetworkProfileMetricRow(
                    label = stringResource(R.string.stats_diag_auto_network_tcp443),
                    value = stringResource(
                        if (profile.tcp443) R.string.stats_diag_auto_network_tcp443_ok
                        else R.string.stats_diag_auto_network_tcp443_fail
                    ),
                    valueColor = if (profile.tcp443) look.success else look.danger
                )

                NetworkProfileMetricRow(
                    label = "DoH / DoT (1.1.1.1)",
                    value = "${if (profile.dohReachable) "DoH OK" else "DoH X"} · ${if (profile.dotReachable) "DoT OK" else "DoT X"}",
                    valueColor = if (profile.dohReachable || profile.dotReachable) look.success else look.warning
                )

                NetworkProfileMetricRow(
                    label = "IPv6 (TCP 443)",
                    value = if (profile.ipv6Working) "OK" else "FAIL",
                    valueColor = if (profile.ipv6Working) look.success else look.warning
                )

                profile.tcpJitterStats?.let { jitter ->
                    NetworkProfileMetricRow(
                        label = "TLS Jitter",
                        value = fmtDigits(jitter),
                        valueColor = if (jitter.contains("THROTTLE", ignoreCase = true)) look.warning else look.success
                    )
                }

                val recTint = if (plan.carrier == CarrierChoice.H2) look.warning else look.success
                val bannerShape = RoundedCornerShape(14.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(bannerShape)
                        .background(recTint.copy(alpha = 0.14f), bannerShape)
                        .border(0.8.dp, recTint.copy(alpha = 0.36f), bannerShape)
                        .padding(12.dp)
                        .testTag("auto_network_profile_reason")
                ) {
                    Text(
                        text = plan.reasonFa,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.stats_diag_auto_network_copy_report),
                        icon = GlassIcons.Copy,
                        onClick = { onCopyReport(profile) },
                        modifier = Modifier.testTag("auto_network_profile_copy_button")
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.stats_diag_auto_network_retry_h3),
                        icon = GlassIcons.Refresh,
                        onClick = onRetryH3,
                        modifier = Modifier.testTag("auto_network_profile_retry_h3_button")
                    )
                }
            }
        }
    }
}

@Composable
private fun NetworkProfileMetricRow(
    label: String,
    value: String,
    valueColor: Color
) {
    val look = LocalGlassLook.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = look.textSecondary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
            fontWeight = FontWeight.SemiBold,
            color = valueColor
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosisFindingsSection(
    findings: List<Finding>,
    undoAvailable: Boolean,
    onApplyFinding: (Finding) -> Unit,
    onApplyAllFindings: () -> Unit,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val actionableCount = findings.count { it.fix != null }
        if (actionableCount > 0 || undoAvailable) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (actionableCount > 0) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.diagnostic_apply_all),
                        icon = GlassIcons.Wand,
                        prominent = true,
                        onClick = onApplyAllFindings,
                        modifier = Modifier.testTag("diag_findings_apply_all_button")
                    )
                }
                if (undoAvailable) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.diagnostic_undo),
                        icon = GlassIcons.Refresh,
                        onClick = onUndo,
                        modifier = Modifier.testTag("diag_findings_undo_button")
                    )
                }
            }
        }
        findings.forEach { finding ->
            val tint = when {
                finding.fixed -> look.success
                finding.severity == DiagnosticSeverity.FAIL -> look.danger
                finding.severity == DiagnosticSeverity.WARNING -> look.warning
                else -> look.accent
            }
            GlassCard(modifier = Modifier.fillMaxWidth().testTag("diag_finding_card_${finding.id}")) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = finding.titleFa,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = tint,
                            modifier = Modifier.weight(1f)
                        )
                        GlassBadge(
                            text = if (finding.fixed) stringResource(R.string.diag_fixed_badge) else finding.severity.name,
                            color = tint
                        )
                    }
                    Text(
                        text = finding.causeFa,
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    Text(
                        text = finding.actionFa,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary
                    )
                    if (finding.fix != null && !finding.fixed) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.diagnostic_apply),
                                icon = GlassIcons.Bolt,
                                onClick = { onApplyFinding(finding) },
                                modifier = Modifier.testTag("diag_finding_apply_${finding.id}")
                            )
                        }
                    }
                }
            }
        }
    }
}

