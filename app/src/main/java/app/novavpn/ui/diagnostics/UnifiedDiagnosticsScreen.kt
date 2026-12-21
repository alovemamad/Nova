package app.novavpn.ui.diagnostics

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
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
    onBack: () -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val clipboard = LocalClipboardManager.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    var detailsExpanded by remember { mutableStateOf(false) }

    BackHandler { onBack() }

    val doneSteps = state.steps.count {
        it.status != UnifiedDiagStepStatus.PENDING && it.status != UnifiedDiagStepStatus.RUNNING
    }
    val progressFraction = if (state.steps.isNotEmpty()) {
        doneSteps.toFloat() / state.steps.size.toFloat()
    } else 0f

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            item(key = "udiag_header") {
                Row(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    GlassCircleButton(
                        icon = GlassIcons.ChevronRight,
                        contentDescription = stringResource(R.string.fx_screen_back),
                        onClick = onBack,
                        size = 48.dp,
                        tint = look.textPrimary,
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("udiag_back_button")
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.udiag_title),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary
                        )
                        state.lastRunTimestampMs?.let { ts ->
                            val formatted = remember(ts) {
                                SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(ts))
                            }
                            Text(
                                text = fmtDigits(stringResource(R.string.udiag_last_run, formatted)),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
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
                                if (state.technicalReport.isNotBlank()) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_copy_report_btn),
                                        icon = GlassIcons.Copy,
                                        onClick = {
                                            clipboard.setText(AnnotatedString(state.technicalReport))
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

            // N5: Verified Network Profile card (replaces extra manual "Test")
            item(key = "udiag_verified_profile_card") {
                val opLabel = state.verifiedOperatorLabelFa.ifBlank { "نامشخص" }
                val vp = state.verifiedProfile
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                        .testTag("udiag_verified_profile_card")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.udiag_verify_card_title, opLabel),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            if (vp?.needsReverify == true) {
                                GlassBadge(
                                    text = stringResource(R.string.udiag_verify_needs_reverify),
                                    color = look.warning
                                )
                            } else if (vp != null) {
                                GlassBadge(
                                    text = fmtDigits("${vp.connectMs}ms"),
                                    color = look.success
                                )
                            }
                        }

                        if (vp != null) {
                            Text(
                                text = vp.routeSummaryLabel(),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = look.textPrimary
                            )
                            val verifiedDate = remember(vp.verifiedAtMs) {
                                SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(vp.verifiedAtMs))
                            }
                            Text(
                                text = fmtDigits(stringResource(R.string.udiag_verify_last_checked, verifiedDate)),
                                style = MaterialTheme.typography.labelSmall,
                                color = look.textSecondary
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.udiag_verify_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }

                        if (state.verifyRunning) {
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
                                    Text(
                                        text = state.verifyProgressText.ifBlank { stringResource(R.string.udiag_running) },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.accent
                                    )
                                }
                                GlassCapsuleButton(
                                    text = stringResource(R.string.udiag_verify_cancel_btn),
                                    onClick = onCancelVerifyProfile,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("udiag_verify_cancel_button")
                                )
                            }
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                GlassCapsuleButton(
                                    text = if (vp != null) {
                                        stringResource(R.string.udiag_reverify_btn)
                                    } else {
                                        stringResource(R.string.udiag_verify_btn)
                                    },
                                    icon = GlassIcons.Shield,
                                    prominent = vp == null || vp.needsReverify,
                                    onClick = onVerifyProfile,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("udiag_verify_profile_button")
                                )
                                if (state.verifyRecommended != null) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_verify_save_btn),
                                        icon = GlassIcons.Check,
                                        prominent = true,
                                        onClick = onSaveVerifiedProfile,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_save_verified_profile_button")
                                    )
                                }
                                if (vp != null) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.udiag_verify_delete_btn),
                                        tint = look.danger,
                                        onClick = onDeleteVerifiedProfile,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("udiag_delete_verified_profile_button")
                                    )
                                }
                            }
                        }

                        if (state.verifyCandidates.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                state.verifyCandidates.forEachIndexed { idx, outcome ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = fmtDigits("${idx + 1}. ${outcome.candidate.labelFa}"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (outcome.ok) look.textPrimary else look.textMuted,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        GlassBadge(
                                            text = if (outcome.ok) {
                                                fmtDigits("${outcome.connectMs}ms · ${outcome.httpsOkCount}/${outcome.httpsTargetCount}")
                                            } else {
                                                outcome.error ?: "ناموفق"
                                            },
                                            color = if (outcome.ok) look.success else look.danger
                                        )
                                    }
                                }
                            }
                        }

                        state.verifyMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.accent
                            )
                        }

                        Text(
                            text = stringResource(R.string.udiag_verify_local_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textMuted
                        )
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
                                GlassCapsuleButton(
                                    text = stringResource(R.string.udiag_verify_btn),
                                    icon = GlassIcons.Shield,
                                    onClick = onVerifyProfile,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("udiag_summary_verify_button")
                                )
                            }
                        }
                    }
                }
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
