package app.novavpn.ui.stats

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.novavpn.core.DevicePlatform
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.displayLabel
import app.novavpn.domain.model.DataUsageDay
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticReport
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
import app.novavpn.ui.glass.tvReadOnlyFocusable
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
    activeTunEngine: TunEngineType = TunEngineType.NONE,
    tunEnginePreference: TunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
    onRunDiagnostics: () -> Unit,
    onRerunFailedDiagnostics: () -> Unit = {},
    onCancelDiagnostics: () -> Unit = {},
    onRunSpeedTest: () -> Unit = {},
    onCancelSpeedTest: () -> Unit = {},
    onApplySafeFix: () -> Unit,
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

    var subTab by remember { mutableStateOf(StatsSubTab.USAGE) }
    var period by remember { mutableStateOf(UsagePeriod.WEEKLY) }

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
                                    GlassBadge(text = session.routeChain.name, color = look.accent)
                                }
                            }
                        }
                    }
                } else {
                    // 1. Diagnostics Header & Controls Card
                    item {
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
                                        if (diagnosticReport.hasFailedChecks && diagnosticReport.checks.isNotEmpty()) {
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.stats_diag_rerun_failed),
                                                icon = GlassIcons.Refresh,
                                                onClick = onRerunFailedDiagnostics,
                                                modifier = Modifier.testTag("rerun_failed_diagnostics_button")
                                            )
                                        }
                                    }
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
                                val effectiveEngineLabel = if (activeTunEngine != TunEngineType.NONE) {
                                    activeTunEngine.displayLabel()
                                } else {
                                    TunEngineManager.resolveEngineTypes(tunEnginePreference, singBoxAvailable)
                                        .first()
                                        .displayLabel()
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

                    // 2. Per-check result cards (live streamed via Semaphore(4))
                    if (diagnosticReport.checks.isNotEmpty()) {
                        items(diagnosticReport.checks, key = { it.id.name }) { check ->
                            DiagnosticCheckCard(
                                check = check,
                                modifier = Modifier
                                    .widthIn(max = contentMaxWidth)
                                    .fillMaxWidth()
                            )
                        }
                    } else if (diagnosticReport.timestampMs > 0L) {
                        // Legacy summary fallback if checks list wasn't populated
                        item {
                            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val exitLabel = if (diagnosticReport.exitIp != null) {
                                        "${countryCodeToFlag(diagnosticReport.exitCountry)} ${diagnosticReport.exitIp} ${diagnosticReport.exitCity?.let { "($it)" } ?: ""}"
                                    } else {
                                        stringResource(R.string.stats_unreachable)
                                    }
                                    GlassRow(
                                        title = stringResource(R.string.stats_exit_ip),
                                        subtitle = exitLabel,
                                        icon = GlassIcons.Globe
                                    )
                                    GlassDivider()
                                    DiagnosticStatusRow(
                                        title = stringResource(R.string.stats_dns_check),
                                        summary = diagnosticReport.dnsSummary,
                                        safe = diagnosticReport.dnsLeakSafe
                                    )
                                    GlassDivider()
                                    DiagnosticStatusRow(
                                        title = stringResource(R.string.stats_ipv6_check),
                                        summary = diagnosticReport.ipv6Summary,
                                        safe = diagnosticReport.ipv6LeakSafe
                                    )
                                }
                            }
                        }
                    }

                    // 3. Opt-in Speed & Bufferbloat Test Card
                    item {
                        GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = stringResource(R.string.stats_speed_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = look.textPrimary
                                )
                                Text(
                                    text = stringResource(R.string.stats_speed_sub),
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
                                        onClick = onRunSpeedTest,
                                        modifier = Modifier.testTag("run_speed_test_button")
                                    )
                                }

                                diagnosticReport.speedTestError?.let { err ->
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.danger
                                    )
                                }

                                diagnosticReport.speedTestResult?.let { speed ->
                                    GlassDivider()
                                    val mbpsText = fmtDigits(String.format(Locale.US, "%.2f", speed.downloadMbps))
                                    val bytesText = fmtDigits(formatBytes(speed.bytesDownloaded))
                                    val durText = fmtDigits(speed.durationMs.toString())
                                    Text(
                                        text = stringResource(R.string.stats_speed_result, mbpsText, bytesText, durText),
                                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily),
                                        color = look.accent
                                    )
                                    if (speed.loadedLatencyMs != null && speed.baselineLatencyMs != null && speed.bufferbloatDeltaMs != null) {
                                        val deltaText = if (speed.bufferbloatDeltaMs >= 0) {
                                            "+${speed.bufferbloatDeltaMs}"
                                        } else {
                                            speed.bufferbloatDeltaMs.toString()
                                        }
                                        Text(
                                            text = fmtDigits(
                                                stringResource(
                                                    R.string.stats_speed_bufferbloat,
                                                    speed.loadedLatencyMs.toString(),
                                                    speed.baselineLatencyMs.toString(),
                                                    deltaText
                                                )
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (speed.bufferbloatDeltaMs > 150) look.warning else look.textSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 4. Safe Connection Fix + Copy/Share Masked Report Card
                    if (diagnosticReport.timestampMs > 0L || diagnosticReport.checks.isNotEmpty() || diagnosticReport.speedTestResult != null) {
                        item {
                            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.stats_fix_conn),
                                        icon = GlassIcons.Wand,
                                        prominent = true,
                                        onClick = onApplySafeFix,
                                        modifier = Modifier.fillMaxWidth().testTag("fix_connection_button")
                                    )
                                    diagnosticReport.safeFixAppliedNote?.let { note ->
                                        Text(note, style = MaterialTheme.typography.bodySmall, color = look.success)
                                    }

                                    GlassDivider()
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
private fun DiagnosticCheckCard(
    check: DiagnosticCheckRow,
    modifier: Modifier = Modifier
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

    GlassCard(
        modifier = modifier
            .tvReadOnlyFocusable(RoundedCornerShape(24.dp))
            .testTag("diag_check_${check.id.name.lowercase(Locale.US)}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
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
                    GlassBadge(text = statusLabel, color = statusColor)
                }
            }

            Text(
                text = fmtDigits(check.summary),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textPrimary
            )

            if (check.explanation.isNotBlank()) {
                Text(
                    text = check.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }

            if (!check.suggestedFix.isNullOrBlank()) {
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
