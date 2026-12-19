package app.novavpn.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.AntiFilterStage
import app.novavpn.core.antifilter.Remedy
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import com.example.R

data class AntiFilterUiState(
    val running: Boolean = false,
    val stage: AntiFilterStage = AntiFilterStage.IDLE,
    val progressDetail: String = "",
    val lastScan: AntiFilterScanResult? = null,
    val recommendedRemedies: List<Remedy> = emptyList(),
    val pendingTemporaryRemedy: Remedy? = null,
    val savedApplied: Boolean = false
)

/**
 * X1.5 Settings > Network card using existing Glass* helpers (no restyling).
 * Keeps all interactive controls >= 48.dp touch height and exposes testTags.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AntiFilterSettingsCard(
    state: AntiFilterUiState,
    autoRunEnabled: Boolean,
    onToggleAutoRun: (Boolean) -> Unit,
    onRunScanAndFix: () -> Unit,
    onCancelScan: () -> Unit,
    onSaveRemedy: () -> Unit,
    onRevertRemedy: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current

    Column(modifier = modifier.fillMaxWidth()) {
        GlassSwitchRow(
            title = stringResource(R.string.antifilter_auto_run),
            subtitle = stringResource(R.string.antifilter_auto_run_desc),
            icon = GlassIcons.Shield,
            checked = autoRunEnabled,
            onCheckedChange = onToggleAutoRun,
            modifier = Modifier.testTag("antifilter_auto_run_switch")
        )
        GlassDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text = stringResource(R.string.antifilter_title),
                style = MaterialTheme.typography.titleSmall,
                color = look.textPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.antifilter_consent),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))

            if (state.running) {
                val stageText = when (state.stage) {
                    AntiFilterStage.GATEWAY_RACE -> stringResource(R.string.antifilter_step_gateway)
                    AntiFilterStage.SNI_SCAN -> stringResource(R.string.antifilter_step_sni)
                    AntiFilterStage.H3_CHECK -> stringResource(R.string.antifilter_step_h3)
                    AntiFilterStage.DNS_CHECK -> stringResource(R.string.antifilter_step_dns)
                    AntiFilterStage.REACHABILITY -> stringResource(R.string.antifilter_step_reachability)
                    AntiFilterStage.MTU_PROBE -> stringResource(R.string.antifilter_step_mtu)
                    AntiFilterStage.DIAGNOSING -> stringResource(R.string.antifilter_step_diagnosing)
                    AntiFilterStage.APPLYING_REMEDY -> stringResource(R.string.antifilter_step_applying)
                    else -> stringResource(R.string.antifilter_step_gateway)
                }
                Text(
                    text = stageText,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.accent
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = look.accent,
                    trackColor = look.fill2
                )
                Spacer(modifier = Modifier.height(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.antifilter_cancel_btn),
                    onClick = onCancelScan,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("antifilter_cancel_btn")
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.antifilter_scan_btn),
                        onClick = onRunScanAndFix,
                        prominent = true,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("antifilter_scan_btn")
                    )
                    if (state.pendingTemporaryRemedy != null && !state.savedApplied) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.antifilter_save_btn),
                            onClick = onSaveRemedy,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("antifilter_save_btn")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.antifilter_revert_btn),
                            onClick = onRevertRemedy,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("antifilter_revert_btn")
                        )
                    }
                    GlassCapsuleButton(
                        text = stringResource(R.string.antifilter_forget_btn),
                        onClick = onForget,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("antifilter_forget_btn")
                    )
                }
            }

            state.lastScan?.let { scan ->
                Spacer(modifier = Modifier.height(10.dp))
                val noneText = stringResource(R.string.antifilter_summary_none)
                val blocked = buildList {
                    if (scan.quicReachable == false) add("H3/QUIC")
                    if (scan.dns.poisoned) add("DNS")
                    if (!scan.dns.dohReachable) add("DoH")
                    if (scan.tcp443CfBlocked) add("CF/443")
                    scan.blockedServices.take(3).forEach { add(it.serviceId) }
                }.joinToString(", ").ifBlank { noneText }

                val applied = state.pendingTemporaryRemedy?.let { "${it.kind.name} (${it.cause.name})" } ?: noneText
                val working = buildList {
                    scan.bestGateway?.let { add(it.endpoint) }
                    scan.bestSni?.let { add("${it.sni} ${it.uploadKbps.toInt()}KB/s") }
                    scan.probedMtu?.let { add("MTU=$it") }
                }.joinToString(", ").ifBlank { noneText }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.antifilter_summary_blocked, blocked),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (blocked == noneText) look.textSecondary else look.warning
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.antifilter_summary_applied, applied),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.antifilter_summary_working, working),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }
        }
    }
}
