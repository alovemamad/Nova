package app.novavpn.ui.diagnostics

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.novavpn.core.net.diag.UnifiedDiagFinding
import app.novavpn.core.net.diag.UnifiedDiagState
import app.novavpn.core.net.diag.UnifiedDiagStepState
import app.novavpn.core.net.diag.UnifiedDiagStepStatus
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.TopBarFrostOverlay
import app.novavpn.ui.glass.layerBackdrop
import app.novavpn.ui.glass.rememberLayerBackdrop
import app.novavpn.ui.glass.rememberTopBarFrostProgress
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unified full-screen Glass diagnostics page ("عیب‌یابی شبکه") merging diagnostics checks,
 * NetworkProfiler, anti-filter scan, and service reachability into one fast flow.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnifiedDiagnosticsScreen(
    state: UnifiedDiagState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onAutoFix: () -> Unit,
    onApplyFinding: (UnifiedDiagFinding) -> Unit,
    onRevert: () -> Unit,
    onSaveForNetwork: () -> Unit,
    onVerifyProfile: () -> Unit = {},
    onCancelVerifyProfile: () -> Unit = {},
    onSaveVerifiedProfile: () -> Unit = {},
    onDeleteVerifiedProfile: () -> Unit = {},
    onCopyReportToast: () -> Unit,
    onBack: () -> Unit,
    dnsScanState: DnsScanUiState = DnsScanUiState(),
    onRunDnsScan: () -> Unit = {},
    onCancelDnsScan: () -> Unit = {},
    onApplyBestDns: (String) -> Unit = {},
    mtuFinderState: MtuFinderUiState = MtuFinderUiState(),
    onStartMtuFinder: () -> Unit = {},
    onCancelMtuFinder: () -> Unit = {},
    onApplyMtu: (Int) -> Unit = {},
    onResetMtu: () -> Unit = {}
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val clipboard = LocalClipboardManager.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    var detailsExpanded by remember { mutableStateOf(false) }
    var advancedToolsExpanded by remember { mutableStateOf(false) }

    BackHandler { onBack() }

    val doneSteps = state.steps.count {
        it.status != UnifiedDiagStepStatus.PENDING && it.status != UnifiedDiagStepStatus.RUNNING
    }
    val progressFraction = if (state.steps.isNotEmpty()) {
        doneSteps.toFloat() / state.steps.size.toFloat()
    } else 0f

    val listState = rememberLazyListState()
    val diagBackdrop = rememberLayerBackdrop()
    val diagFrost = rememberTopBarFrostProgress(listState = listState)
    val palette = NovaPalette.current
    val subtitle = state.lastRunTimestampMs?.let { ts ->
        val formatted = remember(ts) {
            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(ts))
        }
        fmtDigits(stringResource(R.string.udiag_last_run, formatted))
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(diagBackdrop),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header spacer
                item(key = "udiag_header") {
                    Spacer(
                        modifier = Modifier
                            .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                            .height(if (subtitle != null) 104.dp else 92.dp)
                    )
                }

            // Primary action card
            item(key = "udiag_actions_card") {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.udiag_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                        if (state.running) {
                            LinearProgressIndicator(
                                progress = { progressFraction.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = look.accent,
                                trackColor = look.fill2
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(
                                        color = look.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    val activeStep = state.steps.firstOrNull { it.status == UnifiedDiagStepStatus.RUNNING }
                                    Text(
                                        text = fmtDigits("${activeStep?.titleFa ?: stringResource(R.string.udiag_running)} ($doneSteps/${state.steps.size})"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.accent
                                    )
                                }
                                GlassCapsuleButton(
                                    text = stringResource(R.string.udiag_cancel_btn),
                                    onClick = onCancel,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("udiag_cancel_button")
                                )
                            }
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.udiag_start_btn),
                                    icon = GlassIcons.Play,
                                    prominent = true,
                                    onClick = onStart,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("udiag_start_button")
                                )
                                val hasActionable = state.findings.any { it.remedy != null || it.legacyFinding != null }
                                if (hasActionable || state.autoFixRunning) {
                                    GlassCapsuleButton(
                                        text = if (state.autoFixRunning) {
                                            stringResource(R.string.udiag_autofix_running)
                                        } else {
                                            stringResource(R.string.udiag_autofix_btn)
                                        },
                                        icon = GlassIcons.Wand,
                                        enabled = !state.autoFixRunning,
                                        onClick = onAutoFix,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_autofix_button")
                                    )
                                }
                                val scanStep = state.steps.firstOrNull {
                                    it.id == app.novavpn.core.net.diag.UnifiedDiagStepId.GATEWAY_SNI_SCAN
                                }
                                val scanFailedOrIncomplete = scanStep != null && (
                                    scanStep.status == UnifiedDiagStepStatus.FAIL ||
                                        scanStep.status == UnifiedDiagStepStatus.INCOMPLETE ||
                                        (scanStep.status == UnifiedDiagStepStatus.WARN &&
                                            (scanStep.detail.contains("ناقص") || scanStep.detail.contains("زمان")))
                                    )
                                if (scanFailedOrIncomplete) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_retry_scan_btn),
                                        icon = GlassIcons.Refresh,
                                        onClick = onStart,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_retry_scan_button")
                                    )
                                }
                                if (state.canRevert) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_revert_btn),
                                        icon = GlassIcons.Refresh,
                                        onClick = onRevert,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_revert_button")
                                    )
                                }
                                if (state.canSaveForNetwork) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_save_network_btn),
                                        icon = GlassIcons.Shield,
                                        onClick = onSaveForNetwork,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_save_network_button")
                                    )
                                }
                                if (state.compactReport.isNotBlank() || state.technicalReport.isNotBlank()) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_copy_report_btn),
                                        icon = GlassIcons.Copy,
                                        onClick = {
                                            clipboard.setText(AnnotatedString(state.compactReport.ifBlank { state.technicalReport }))
                                            onCopyReportToast()
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_copy_report_button")
                                    )
                                }
                            }
                            if (state.lastRunTimestampMs != null &&
                                state.findings.none { it.remedy != null || it.legacyFinding != null }
                            ) {
                                Text(
                                    text = stringResource(R.string.udiag_no_remedy),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary,
                                    modifier = Modifier.testTag("udiag_no_remedy_text")
                                )
                            }
                        }

                        state.autoFixMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.accent
                            )
                        }
                    }
                }
            }

            // Plain-Persian top summary
            state.summary?.let { summary ->
                item(key = "udiag_summary_card") {
                    val tint = when (summary.severity) {
                        UnifiedDiagStepStatus.FAIL -> look.danger.copy(alpha = 0.14f)
                        UnifiedDiagStepStatus.WARN -> look.warning.copy(alpha = 0.14f)
                        UnifiedDiagStepStatus.PASS -> look.success.copy(alpha = 0.14f)
                        else -> look.fill2
                    }
                    GlassCard(
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxWidth()
                            .testTag("udiag_summary_card"),
                        tintOverride = tint
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.udiag_main_problem, summary.mainProblemFa),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = look.textPrimary
                            )
                            Text(
                                text = stringResource(R.string.udiag_suggested_fix, summary.suggestedFixFa),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                            if (state.momentaryThrottleDetected) {
                                GlassBadge(
                                    text = stringResource(R.string.udiag_throttle_hint),
                                    color = look.warning
                                )
                            }
                            state.slowNetworkNoticeFa?.takeIf { it.isNotBlank() }?.let { notice ->
                                GlassBadge(
                                    text = notice,
                                    color = look.warning
                                )
                            }
                            state.h3LockOverrideNoticeFa?.takeIf { it.isNotBlank() }?.let { notice ->
                                Text(
                                    text = notice,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.accent
                                )
                            }
                            state.postConnectReachabilityLineFa?.takeIf { it.isNotBlank() }?.let { reachLine ->
                                Text(
                                    text = reachLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.success
                                )
                            }
                        }
                    }
                }
            }

            // 5 per-step progress / result chips
            item(key = "udiag_steps_card") {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.udiag_steps_header),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary
                        )
                        state.steps.forEach { step ->
                            StepResultRow(step = step)
                        }
                    }
                }
            }

            // Findings list
            if (state.findings.isNotEmpty()) {
                items(state.findings, key = { it.id }) { finding ->
                    GlassCard(
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxWidth()
                            .testTag("udiag_finding_${finding.id}")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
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
                                    fontWeight = FontWeight.Bold,
                                    color = look.textPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                val badgeColor = when (finding.severity) {
                                    UnifiedDiagStepStatus.FAIL -> look.danger
                                    UnifiedDiagStepStatus.WARN -> look.warning
                                    else -> look.success
                                }
                                GlassBadge(
                                    text = if (finding.severity == UnifiedDiagStepStatus.FAIL) "مهم" else "هشدار",
                                    color = badgeColor
                                )
                            }
                            Text(
                                text = finding.causeFa,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary
                            )
                            if (finding.evidence.isNotBlank()) {
                                Text(
                                    text = finding.evidence,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            if (finding.measuredValue.isNotBlank()) {
                                Text(
                                    text = finding.measuredValue,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textMuted
                                )
                            }
                            if (finding.remedy != null || finding.legacyFinding != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_apply_btn),
                                        onClick = { onApplyFinding(finding) },
                                        prominent = true,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_apply_${finding.id}")
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible technical details
            if (state.technicalReport.isNotBlank()) {
                item(key = "udiag_details_card") {
                    GlassCard(
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            TextButton(
                                onClick = { detailsExpanded = !detailsExpanded },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("udiag_details_toggle")
                            ) {
                                Text(
                                    text = stringResource(R.string.udiag_details_toggle),
                                    color = look.accent,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            AnimatedVisibility(visible = detailsExpanded) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = state.technicalReport,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = look.textSecondary,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // N5: 3-line Persian summary at end of report with Apply + Verify actions
            if (state.threeLineSummaryFa.isNotEmpty()) {
                item(key = "udiag_three_line_summary") {
                    GlassCard(
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxWidth()
                            .testTag("udiag_three_line_summary"),
                        tintOverride = look.accent.copy(alpha = 0.10f)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.udiag_summary_header),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = look.textPrimary
                            )
                            state.threeLineSummaryFa.forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (state.findings.any { it.remedy != null || it.legacyFinding != null }) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_apply_btn),
                                        icon = GlassIcons.Wand,
                                        prominent = true,
                                        onClick = onAutoFix,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_summary_apply_button")
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Collapsed advanced tools row (manual DNS / MTU triggers only, default closed)
            item(key = "udiag_advanced_tools") {
                Column(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                ) {
                    TextButton(
                        onClick = { advancedToolsExpanded = !advancedToolsExpanded },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("udiag_advanced_tools_toggle")
                    ) {
                        Text(
                            text = stringResource(R.string.udiag_advanced_tools_toggle),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                    }
                    AnimatedVisibility(visible = advancedToolsExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (dnsScanState.running) {
                                    GlassCapsuleButton(
                                        text = fmtDigits(stringResource(R.string.udiag_dns_scan_running, dnsScanState.completed, dnsScanState.total)),
                                        onClick = onCancelDnsScan,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_dns_scan_cancel")
                                    )
                                } else {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_dns_scan_btn),
                                        onClick = onRunDnsScan,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_dns_scan_start")
                                    )
                                }
                                dnsScanState.results.firstOrNull { it.reachable }?.let { best ->
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_dns_scan_apply_best, best.ip),
                                        onClick = { onApplyBestDns(best.ip) },
                                        prominent = true,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_dns_scan_apply_best")
                                    )
                                }
                                if (mtuFinderState.running) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_cancel_btn),
                                        onClick = onCancelMtuFinder,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_mtu_finder_cancel")
                                    )
                                } else {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_mtu_finder_btn),
                                        onClick = onStartMtuFinder,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_mtu_finder_start")
                                    )
                                }
                                mtuFinderState.suggestedMtu?.let { found ->
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_mtu_finder_apply),
                                        onClick = { onApplyMtu(found) },
                                        prominent = true,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_mtu_finder_apply")
                                    )
                                }
                                if (mtuFinderState.savedNetworkMtu != null) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_mtu_finder_reset),
                                        onClick = onResetMtu,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_mtu_finder_reset")
                                    )
                                }
                            }
                            dnsScanState.message?.takeIf { it.isNotBlank() }?.let { msg ->
                                Text(text = msg, style = MaterialTheme.typography.bodySmall, color = look.textSecondary)
                            }
                            mtuFinderState.suggestedMtu?.let { found ->
                                Text(
                                    text = fmtDigits(stringResource(R.string.udiag_mtu_finder_result, found, mtuFinderState.carrierLabel.ifBlank { "AUTO" })),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.accent
                                )
                            }
                            mtuFinderState.message?.takeIf { it.isNotBlank() }?.let { msg ->
                                Text(text = msg, style = MaterialTheme.typography.bodySmall, color = look.textSecondary)
                            }
                        }
                    }
                }
            }
            }

            TopBarFrostOverlay(
                progress = diagFrost,
                surfaceColor = palette.background,
                backdrop = diagBackdrop,
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                NovaLargeHeader(
                    title = stringResource(R.string.udiag_title),
                    subtitle = subtitle,
                    listState = listState,
                    onBack = onBack,
                    backContentDescription = stringResource(R.string.fx_screen_back),
                    backTestTag = "udiag_back_button",
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .then(if (isTv) Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun StepResultRow(step: UnifiedDiagStepState) {
    val look = LocalGlassLook.current
    val (label, color) = when (step.status) {
        UnifiedDiagStepStatus.PENDING -> stringResource(R.string.udiag_status_pending) to look.textMuted
        UnifiedDiagStepStatus.RUNNING -> stringResource(R.string.udiag_status_running) to look.accent
        UnifiedDiagStepStatus.PASS -> stringResource(R.string.udiag_status_pass) to look.success
        UnifiedDiagStepStatus.WARN -> stringResource(R.string.udiag_status_warn) to look.warning
        UnifiedDiagStepStatus.FAIL -> stringResource(R.string.udiag_status_fail) to look.danger
        UnifiedDiagStepStatus.SKIPPED -> stringResource(R.string.udiag_status_skipped) to look.textMuted
        UnifiedDiagStepStatus.CANCELLED -> stringResource(R.string.udiag_status_cancelled) to look.textSecondary
        UnifiedDiagStepStatus.INCOMPLETE -> stringResource(R.string.udiag_status_incomplete) to look.textMuted
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("udiag_step_${step.id.name.lowercase()}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = fmtDigits("${step.id.order}. ${step.titleFa}"),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = look.textPrimary
            )
            if (step.detail.isNotBlank()) {
                Text(
                    text = step.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        GlassBadge(text = label, color = color)
    }
}
