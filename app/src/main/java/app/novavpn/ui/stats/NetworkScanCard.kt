package app.novavpn.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.core.net.NetworkFingerprint
import app.novavpn.core.net.NetworkScanStepStatus
import app.novavpn.core.net.NetworkScanStepUi
import app.novavpn.core.net.NetworkScanUiState
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticFixAction
import app.novavpn.domain.model.NetworkFindingSeverity
import app.novavpn.domain.model.NetworkSettingDiff
import app.novavpn.domain.model.NetworkTransportKind
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.isPersianUi
import com.example.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun NewNetworkHintBanner(
    fingerprint: NetworkFingerprint,
    onScanNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    GlassCard(
        modifier = modifier.testTag("new_network_hint_banner"),
        tintOverride = look.accent.copy(alpha = 0.14f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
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
                    text = stringResource(R.string.netscan_new_network_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                text = fmtDigits(stringResource(R.string.netscan_new_network_sub, fingerprint.label)),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.netscan_new_network_scan_cta),
                    icon = GlassIcons.Bolt,
                    prominent = true,
                    onClick = onScanNow,
                    modifier = Modifier.testTag("new_network_hint_scan_button")
                )
                GlassCapsuleButton(
                    text = stringResource(R.string.home_dismiss),
                    icon = GlassIcons.Check,
                    onClick = onDismiss,
                    modifier = Modifier.testTag("new_network_hint_dismiss_button")
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NetworkScanCard(
    scanState: NetworkScanUiState,
    activeProfileId: String,
    onStartScan: () -> Unit,
    onSkipTrials: () -> Unit,
    onCancelScan: () -> Unit,
    onConfirmOverwrite: () -> Unit,
    onDismissOverwrite: () -> Unit,
    onActivateProfile: (String) -> Unit,
    onApplyDiagnosticFix: (DiagnosticCheckRow) -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val isFa = isPersianUi()
    val fp = scanState.fingerprint
    val record = scanState.record

    val transportLabel = when (fp?.transport) {
        NetworkTransportKind.MOBILE -> stringResource(R.string.netscan_transport_cellular)
        NetworkTransportKind.WIFI -> stringResource(R.string.netscan_transport_wifi)
        NetworkTransportKind.ETHERNET, NetworkTransportKind.OTHER -> stringResource(R.string.netscan_transport_other)
        else -> stringResource(R.string.netscan_transport_unknown)
    }

    if (scanState.pendingOverwritePrompt) {
        val profileDisplay = "Nova - ${fp?.label ?: ""}"
        GlassModalDialog(
            onDismissRequest = onDismissOverwrite,
            title = stringResource(R.string.netscan_overwrite_title)
        ) {
            Text(
                text = fmtDigits(stringResource(R.string.netscan_overwrite_body, profileDisplay)),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textPrimary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.netscan_cancel),
                    onClick = onDismissOverwrite,
                    modifier = Modifier.testTag("netscan_overwrite_cancel_button")
                )
                GlassCapsuleButton(
                    text = stringResource(R.string.netscan_overwrite_confirm),
                    prominent = true,
                    onClick = onConfirmOverwrite,
                    modifier = Modifier.testTag("netscan_overwrite_confirm_button")
                )
            }
        }
    }

    GlassCard(
        modifier = modifier.testTag("network_scan_card"),
        tintOverride = look.accent.copy(alpha = 0.08f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Card Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = GlassIcons.Globe,
                    contentDescription = null,
                    tint = look.accent,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.netscan_card_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.netscan_card_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
            }

            // Detected Network Box
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(look.fill)
                    .border(0.8.dp, look.cardBorder, RoundedCornerShape(14.dp))
                    .padding(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.netscan_detected_network),
                            style = MaterialTheme.typography.labelMedium,
                            color = look.textSecondary
                        )
                        GlassBadge(
                            text = transportLabel,
                            color = look.accent
                        )
                    }
                    Text(
                        text = (if (isFa) fp?.labelFa else fp?.label)
                            ?: stringResource(R.string.netscan_transport_unknown),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary,
                        modifier = Modifier.testTag("netscan_detected_label")
                    )
                    val ipText = record?.publicIp
                    val ispText = record?.isp ?: fp?.isp
                    if (!ipText.isNullOrBlank() || !ispText.isNullOrBlank()) {
                        Text(
                            text = fmtDigits(
                                listOfNotNull(ipText?.takeIf { it.isNotBlank() }, ispText?.takeIf { it.isNotBlank() })
                                    .joinToString(" · ")
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = look.textSecondary
                        )
                    }
                    if (record != null && record.scannedAtEpochMs > 0L) {
                        val dateStr = remember(record.scannedAtEpochMs) {
                            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)
                                .withZone(ZoneId.systemDefault())
                                .format(Instant.ofEpochMilli(record.scannedAtEpochMs))
                        }
                        Text(
                            text = fmtDigits(stringResource(R.string.netscan_last_scan, dateStr)),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (scanState.isRecordStale) look.warning else look.textSecondary,
                            modifier = Modifier.testTag("netscan_last_scan_text")
                        )
                    }
                }
            }

            if (scanState.isRecordStale && !scanState.running) {
                Text(
                    text = fmtDigits(stringResource(R.string.netscan_stale_prompt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.warning,
                    modifier = Modifier.testTag("netscan_stale_prompt_text")
                )
            }

            if (scanState.offlineNotMeasured && !scanState.running) {
                Text(
                    text = stringResource(R.string.netscan_offline_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.danger,
                    modifier = Modifier.testTag("netscan_offline_notice")
                )
            }

            scanState.scanError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.danger
                )
            }

            // Action Buttons & Overall Progress
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (scanState.running) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.netscan_cancel),
                        icon = GlassIcons.Stop,
                        tint = look.danger,
                        onClick = onCancelScan,
                        modifier = Modifier.testTag("netscan_cancel_button")
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.netscan_skip_trials),
                        icon = GlassIcons.ChevronRight,
                        onClick = onSkipTrials,
                        modifier = Modifier.testTag("netscan_skip_trials_button")
                    )
                } else {
                    val hasPrior = record != null && record.scannedAtEpochMs > 0L
                    GlassCapsuleButton(
                        text = stringResource(if (hasPrior) R.string.netscan_rescan else R.string.netscan_start),
                        icon = if (hasPrior) GlassIcons.Refresh else GlassIcons.Play,
                        prominent = true,
                        onClick = onStartScan,
                        modifier = Modifier.testTag("netscan_start_rescan_button")
                    )
                }
            }

            if (scanState.running) {
                LinearProgressIndicator(
                    progress = { scanState.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .testTag("netscan_progress_bar"),
                    color = look.accent,
                    trackColor = look.fill2
                )
            }

            // Live Step List (Stage A probes + Stage B trials)
            if (scanState.steps.isNotEmpty()) {
                GlassDivider()
                Text(
                    text = stringResource(R.string.netscan_steps_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.textSecondary
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    scanState.steps.forEach { step ->
                        NetworkScanStepRow(step = step, isFa = isFa)
                    }
                }
            }

            // Findings list
            val findings = record?.findings.orEmpty()
            if (findings.isNotEmpty()) {
                GlassDivider()
                Text(
                    text = stringResource(R.string.netscan_findings_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.textSecondary
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    findings.forEach { finding ->
                        val (sevColor, sevLabel) = when (finding.severity) {
                            NetworkFindingSeverity.OK -> look.success to stringResource(R.string.stats_diag_status_ok)
                            NetworkFindingSeverity.WARNING -> look.warning to stringResource(R.string.stats_diag_status_warn)
                            NetworkFindingSeverity.PROBLEM -> look.danger to stringResource(R.string.stats_diag_status_fail)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = fmtDigits(if (isFa) finding.titleFa else finding.titleEn),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textPrimary
                                )
                                val autoTag = if (isFa) finding.autoAppliedFa else finding.autoAppliedEn
                                if (!autoTag.isNullOrBlank()) {
                                    Text(
                                        text = fmtDigits(stringResource(R.string.netscan_auto_applied_badge, autoTag)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.accent
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            GlassBadge(text = sevLabel, color = sevColor)
                        }
                    }
                }
            }

            // System/Device checks needing action (battery optimization, VPN permission, notifications, always-on)
            val actionableSysChecks = scanState.systemDeviceChecks.filter {
                it.fixAction != DiagnosticFixAction.NONE && it.fixAction != DiagnosticFixAction.MANUAL
            }
            if (actionableSysChecks.isNotEmpty()) {
                GlassDivider()
                Text(
                    text = stringResource(R.string.netscan_system_checks_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.textSecondary
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    actionableSysChecks.forEach { check ->
                        val actionLabel = systemFixButtonLabel(check.fixAction)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = check.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.textPrimary
                                )
                                Text(
                                    text = check.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            if (actionLabel != null) {
                                Spacer(modifier = Modifier.width(8.dp))
                                GlassCapsuleButton(
                                    text = actionLabel,
                                    onClick = { onApplyDiagnosticFix(check) },
                                    modifier = Modifier.testTag("netscan_sysfix_${check.id.name.lowercase(Locale.US)}")
                                )
                            }
                        }
                    }
                }
            }

            // Settings applied table (before -> after) + Activate profile CTA
            if (record != null && record.scannedAtEpochMs > 0L) {
                GlassDivider()
                Text(
                    text = stringResource(R.string.netscan_settings_applied_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.textSecondary
                )
                if (record.settingDiffs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.netscan_settings_no_changes),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                } else {
                    SettingsDiffTable(diffs = record.settingDiffs, isFa = isFa)
                }

                Spacer(modifier = Modifier.height(4.dp))
                val isProfileActive = record.profileId == activeProfileId
                if (isProfileActive) {
                    GlassBadge(
                        text = stringResource(R.string.netscan_profile_active_badge),
                        color = look.success,
                        modifier = Modifier.testTag("netscan_profile_active_badge")
                    )
                } else {
                    GlassCapsuleButton(
                        text = stringResource(R.string.netscan_activate_profile),
                        icon = GlassIcons.CheckCircle,
                        prominent = true,
                        onClick = { onActivateProfile(record.profileId) },
                        modifier = Modifier.testTag("netscan_activate_profile_button")
                    )
                }
            }
        }
    }
}

@Composable
private fun NetworkScanStepRow(
    step: NetworkScanStepUi,
    isFa: Boolean
) {
    val look = LocalGlassLook.current
    val notMeasuredLabel = stringResource(R.string.netscan_not_measured)
    val resultText = when (step.status) {
        NetworkScanStepStatus.NOT_MEASURED -> notMeasuredLabel
        else -> (if (isFa) step.resultFa else step.resultEn).ifBlank {
            if (step.status == NetworkScanStepStatus.PENDING) "…" else ""
        }
    }
    val statusColor = when (step.status) {
        NetworkScanStepStatus.DONE -> look.success
        NetworkScanStepStatus.RUNNING -> look.accent
        NetworkScanStepStatus.FAILED -> look.danger
        NetworkScanStepStatus.NOT_MEASURED, NetworkScanStepStatus.SKIPPED -> look.warning
        NetworkScanStepStatus.PENDING -> look.textMuted
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("netscan_step_${step.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier.size(18.dp),
            contentAlignment = Alignment.Center
        ) {
            if (step.status == NetworkScanStepStatus.RUNNING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = look.accent
                )
            } else {
                val icon = when (step.status) {
                    NetworkScanStepStatus.DONE -> GlassIcons.CheckCircle
                    NetworkScanStepStatus.FAILED -> GlassIcons.Warning
                    NetworkScanStepStatus.NOT_MEASURED, NetworkScanStepStatus.SKIPPED -> GlassIcons.Warning
                    else -> GlassIcons.Timer
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
        Text(
            text = if (isFa) step.titleFa else step.titleEn,
            style = MaterialTheme.typography.bodySmall,
            color = look.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (resultText.isNotBlank()) {
            Text(
                text = fmtDigits(resultText),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsDiffTable(
    diffs: List<NetworkSettingDiff>,
    isFa: Boolean
) {
    val look = LocalGlassLook.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(look.fill)
            .border(0.8.dp, look.cardBorder, RoundedCornerShape(12.dp))
            .padding(10.dp)
            .testTag("netscan_settings_diff_table"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.netscan_settings_col_setting),
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(R.string.netscan_settings_col_before),
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(R.string.netscan_settings_col_after),
                style = MaterialTheme.typography.labelSmall,
                color = look.accent,
                modifier = Modifier.weight(1f)
            )
        }
        GlassDivider(insetStart = 0.dp)
        diffs.forEach { diff ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isFa) diff.labelFa else diff.labelEn,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = fmtDigits(diff.beforeValue),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = look.textSecondary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = fmtDigits(diff.afterValue),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                    fontWeight = FontWeight.SemiBold,
                    color = look.accent,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun systemFixButtonLabel(action: DiagnosticFixAction): String? = when (action) {
    DiagnosticFixAction.REQUEST_BATTERY_EXEMPT -> stringResource(R.string.diag_fix_battery)
    DiagnosticFixAction.REQUEST_NOTIFICATIONS -> stringResource(R.string.diag_fix_notifications)
    DiagnosticFixAction.OPEN_VPN_SETTINGS -> stringResource(R.string.diag_fix_open_vpn_settings)
    DiagnosticFixAction.OPEN_DATE_SETTINGS -> stringResource(R.string.diag_fix_open_date_settings)
    else -> null
}
