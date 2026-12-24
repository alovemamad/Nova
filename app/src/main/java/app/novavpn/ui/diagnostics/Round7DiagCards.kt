package app.novavpn.ui.diagnostics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.NovaSpacing
import app.novavpn.ui.theme.fmtDigits
import com.example.R

/**
 * In-screen DNS Resolver Scanner card for UnifiedDiagnosticsScreen (S3).
 * Fully D-pad focusable on TV with zero hover dependency.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DnsScannerCard(
    state: DnsScanUiState,
    onRunScan: () -> Unit,
    onCancelScan: () -> Unit,
    onApplyBestDns: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val bestReachable = state.results.firstOrNull { it.reachable }

    GlassCard(modifier = modifier.testTag("udiag_dns_scanner_card")) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(NovaSpacing.m),
            verticalArrangement = Arrangement.spacedBy(NovaSpacing.s)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.udiag_dns_scan_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (state.cachedPool.isNotEmpty()) {
                    GlassBadge(
                        text = fmtDigits("Pool: ${state.cachedPool.size}"),
                        color = look.accent
                    )
                }
            }
            Text(
                text = stringResource(R.string.udiag_dns_scan_desc),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
            if (state.poisonedWarning) {
                Text(
                    text = stringResource(R.string.udiag_dns_scan_poisoned),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = look.danger,
                    modifier = Modifier.testTag("udiag_dns_poisoned_warning")
                )
            }
            if (state.running) {
                val frac = if (state.total > 0) state.completed.toFloat() / state.total.toFloat() else 0f
                LinearProgressIndicator(
                    progress = { frac.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = look.accent,
                    trackColor = look.fill2
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = fmtDigits(stringResource(R.string.udiag_dns_scan_running, state.completed, state.total)),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.accent
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.udiag_cancel_btn),
                        onClick = onCancelScan,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("udiag_dns_scan_cancel")
                    )
                }
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(NovaSpacing.s),
                    verticalArrangement = Arrangement.spacedBy(NovaSpacing.s)
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.udiag_dns_scan_btn),
                        icon = GlassIcons.Globe,
                        prominent = bestReachable == null,
                        onClick = onRunScan,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("udiag_dns_scan_start")
                    )
                    if (bestReachable != null) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.udiag_dns_scan_apply_best, bestReachable.ip),
                            icon = GlassIcons.Check,
                            prominent = true,
                            onClick = { onApplyBestDns(bestReachable.ip) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("udiag_dns_scan_apply_best")
                        )
                    }
                }
            }

            state.message?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = fmtDigits(msg),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.accent
                )
            }

            if (state.results.isNotEmpty()) {
                GlassDivider()
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    state.results.take(8).forEach { entry ->
                        val ms = entry.latencyMs
                        val statusColor = when {
                            !entry.reachable || ms == null -> look.danger
                            ms < 120L -> look.success
                            ms < 300L -> look.warning
                            else -> look.danger
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${entry.label} · ${entry.ip}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = if (entry.reachable) look.textPrimary else look.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (entry.reachable && ms != null) fmtDigits("$ms ms") else "✗",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = statusColor
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * In-screen Path MTU Finder card for UnifiedDiagnosticsScreen (S4).
 * Uses MtuOverhead binary search with H3/QUIC 1280 cap and per-network persistence.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MtuFinderCard(
    state: MtuFinderUiState,
    onStartFinder: () -> Unit,
    onCancelFinder: () -> Unit,
    onApplyMtu: (Int) -> Unit,
    onResetMtu: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current

    GlassCard(modifier = modifier.testTag("udiag_mtu_finder_card")) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(NovaSpacing.m),
            verticalArrangement = Arrangement.spacedBy(NovaSpacing.s)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.udiag_mtu_finder_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                state.savedNetworkMtu?.let { saved ->
                    GlassBadge(
                        text = fmtDigits("MTU $saved"),
                        color = look.accent
                    )
                }
            }
            Text(
                text = stringResource(R.string.udiag_mtu_finder_desc),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )

            if (state.running) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = look.accent,
                    trackColor = look.fill2
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val probeLabel = state.currentProbeMtu?.let { fmtDigits("MTU $it…") }
                        ?: stringResource(R.string.udiag_running)
                    Text(
                        text = probeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = look.accent
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.udiag_cancel_btn),
                        onClick = onCancelFinder,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("udiag_mtu_finder_cancel")
                    )
                }
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(NovaSpacing.s),
                    verticalArrangement = Arrangement.spacedBy(NovaSpacing.s)
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.udiag_mtu_finder_btn),
                        icon = GlassIcons.Gauge,
                        prominent = state.suggestedMtu == null,
                        onClick = onStartFinder,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("udiag_mtu_finder_start")
                    )
                    state.suggestedMtu?.let { found ->
                        GlassCapsuleButton(
                            text = stringResource(R.string.udiag_mtu_finder_apply),
                            icon = GlassIcons.Check,
                            prominent = true,
                            onClick = { onApplyMtu(found) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("udiag_mtu_finder_apply")
                        )
                    }
                    if (state.savedNetworkMtu != null) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.udiag_mtu_finder_reset),
                            icon = GlassIcons.Refresh,
                            onClick = onResetMtu,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("udiag_mtu_finder_reset")
                        )
                    }
                }
            }

            state.suggestedMtu?.let { found ->
                Text(
                    text = fmtDigits(stringResource(R.string.udiag_mtu_finder_result, found, state.carrierLabel.ifBlank { "AUTO" })),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = look.success,
                    modifier = Modifier.testTag("udiag_mtu_finder_result")
                )
            }
            state.message?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = fmtDigits(msg),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.accent
                )
            }
        }
    }
}
