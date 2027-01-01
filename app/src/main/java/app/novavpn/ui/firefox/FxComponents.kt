package app.novavpn.ui.firefox

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxUsage
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassOptionPill
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.theme.fmtDigits
import com.example.R

const val MOZILLA_URL = "https://www.mozilla.org"
const val FX_ACCOUNTS_MOZILLA = "https://accounts.mozilla.org"
const val FX_ACCOUNTS_FIREFOX = "https://accounts.firefox.com"
const val TEMP_MAIL_URL = "https://boomlify.com/"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FxServerSettingsCard(
    fxSettings: FirefoxSettings,
    modifier: Modifier = Modifier,
    onUpdate: ((FirefoxSettings) -> FirefoxSettings) -> Unit
) {
    val look = LocalGlassLook.current
    val norm = fxSettings.normalized()

    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("fx_server_settings_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.fx_server),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.accent
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    FirefoxSettings.MODE_RECOMMENDED to stringResource(R.string.fx_mode_recommended),
                    FirefoxSettings.MODE_FAST to stringResource(R.string.fx_mode_fast),
                    FirefoxSettings.MODE_PICK to stringResource(R.string.fx_mode_pick)
                ).forEach { (value, label) ->
                    GlassOptionPill(
                        label = label,
                        selected = norm.mode == value,
                        onClick = { onUpdate { it.copy(mode = value) } },
                        modifier = Modifier.testTag("fx_mode_$value")
                    )
                }
            }

            Text(
                text = stringResource(
                    when (norm.mode) {
                        FirefoxSettings.MODE_FAST -> R.string.fx_mode_fast_hint
                        FirefoxSettings.MODE_PICK -> R.string.fx_mode_pick_hint
                        else -> R.string.fx_mode_auto_hint
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )

            GlassDivider()

            GlassSwitchRow(
                title = stringResource(R.string.fx_via_aether),
                subtitle = stringResource(R.string.fx_via_aether_desc),
                icon = GlassIcons.Shield,
                checked = norm.viaAether,
                onCheckedChange = { checked ->
                    onUpdate { cur ->
                        cur.copy(
                            viaAether = checked,
                            transport = if (checked) "h2" else cur.transport
                        )
                    }
                },
                modifier = Modifier.testTag("fx_via_aether_switch")
            )

            if (!norm.viaAether) {
                GlassSwitchRow(
                    title = stringResource(R.string.fx_fallback),
                    subtitle = stringResource(R.string.fx_fallback_note),
                    icon = GlassIcons.Routing,
                    checked = norm.fxFallback,
                    onCheckedChange = { checked ->
                        onUpdate { cur -> cur.copy(fxFallback = checked) }
                    },
                    modifier = Modifier.testTag("fx_fallback_switch")
                )
            }

            GlassSwitchRow(
                title = stringResource(R.string.firefox_fast_reject_ports),
                subtitle = stringResource(R.string.firefox_fast_reject_ports_desc),
                icon = GlassIcons.Bolt,
                checked = norm.firefoxFastRejectPorts,
                onCheckedChange = { checked ->
                    onUpdate { cur -> cur.copy(firefoxFastRejectPorts = checked) }
                },
                modifier = Modifier.testTag("fx_fast_reject_ports_switch")
            )

            GlassDivider()

            Text(
                text = stringResource(R.string.fx_transport),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = look.textPrimary
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val effectiveTransport = if (norm.viaAether) "h2" else norm.transport
                listOf("h2" to "HTTP/2", "h3" to "HTTP/3", "h1" to "HTTP/1.1").forEach { (value, label) ->
                    val enabled = !norm.viaAether || value == "h2"
                    GlassOptionPill(
                        label = label,
                        selected = effectiveTransport == value,
                        onClick = {
                            if (enabled) {
                                onUpdate { it.copy(transport = value) }
                            }
                        },
                        modifier = Modifier
                            .alpha(if (enabled) 1f else 0.42f)
                            .testTag("fx_transport_$value")
                    )
                }
            }

            if (norm.viaAether) {
                Text(
                    text = stringResource(R.string.fx_h2_only_with_aether),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textMuted
                )
            }

            GlassDivider()

            Text(
                text = stringResource(R.string.prof_ip_version),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = look.textPrimary
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    "auto" to "Auto",
                    "dual" to "Dual",
                    "ipv6_first" to "IPv6 First",
                    "ipv4" to "IPv4",
                    "ipv6" to "IPv6"
                ).forEach { (value, label) ->
                    GlassOptionPill(
                        label = label,
                        selected = norm.ipVersion == value,
                        onClick = { onUpdate { it.copy(ipVersion = value) } },
                        modifier = Modifier.testTag("fx_ip_$value")
                    )
                }
            }
        }
    }
}

@Composable
fun FxNoAccountCard(
    onOpenAccount: (() -> Unit)? = null
) {
    val look = LocalGlassLook.current
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.fx_noacc_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.accent
            )
            Text(
                text = stringResource(R.string.fx_noacc_text),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textPrimary
            )
            FxLinks()
            if (onOpenAccount != null) {
                GlassCapsuleButton(
                    text = stringResource(R.string.fx_signin_here),
                    icon = GlassIcons.PersonCircle,
                    prominent = true,
                    onClick = onOpenAccount
                )
            }
        }
    }
}

@Composable
fun FxLinks() {
    val uri = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        UrlButton(stringResource(R.string.fx_create_account), "accounts.mozilla.org") {
            uri.openUri(FX_ACCOUNTS_MOZILLA)
        }
        UrlButton(stringResource(R.string.fx_create_account), "accounts.firefox.com") {
            uri.openUri(FX_ACCOUNTS_FIREFOX)
        }
        UrlButton(stringResource(R.string.fx_temp_mail), "boomlify.com") {
            uri.openUri(TEMP_MAIL_URL)
        }
        Text(
            text = stringResource(R.string.fx_temp_mail_note),
            style = MaterialTheme.typography.bodySmall,
            color = LocalGlassLook.current.textMuted
        )
    }
}

@Composable
fun UrlButton(title: String, host: String, onClick: () -> Unit) {
    val look = LocalGlassLook.current
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(look.accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.Link,
                    contentDescription = null,
                    tint = look.accent,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = look.textPrimary
                )
                Text(
                    text = host,
                    fontSize = 12.sp,
                    color = look.textMuted,
                    fontFamily = FontFamily.Monospace
                )
            }
            Icon(
                imageVector = GlassIcons.ChevronRight,
                contentDescription = null,
                tint = look.textPrimary.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
fun FxUsageCard(
    list: List<FxAccountInfo>,
    refreshKey: Int = 0
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    var daysCount by remember { mutableIntStateOf(7) }
    var selectedAccId by remember { mutableStateOf<String?>(null) }

    val usageList = remember(daysCount, selectedAccId, refreshKey) {
        FxUsage.daily(ctx, selectedAccId, daysCount)
    }
    val totalBytes = remember(usageList) { usageList.sumOf { it.bytes } }
    val peakBytes = remember(usageList) { usageList.maxOfOrNull { it.bytes } ?: 0L }
    val todayBytes = remember(usageList) { usageList.lastOrNull()?.bytes ?: 0L }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.fx_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = look.accent
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassOptionPill(
                        label = stringResource(R.string.fx_usage_7),
                        selected = daysCount == 7,
                        onClick = { daysCount = 7 }
                    )
                    GlassOptionPill(
                        label = stringResource(R.string.fx_usage_30),
                        selected = daysCount == 30,
                        onClick = { daysCount = 30 }
                    )
                }
            }

            if (list.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    GlassOptionPill(
                        label = stringResource(R.string.fx_usage_all),
                        selected = selectedAccId == null,
                        onClick = { selectedAccId = null }
                    )
                    list.forEach { a ->
                        GlassOptionPill(
                            label = FxUsage.shortName(a.email),
                            selected = selectedAccId == a.id,
                            onClick = { selectedAccId = a.id }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = fmtDigits(stringResource(R.string.fx_usage_total, FxUsage.size(totalBytes))),
                    style = MaterialTheme.typography.labelSmall,
                    color = look.textMuted
                )
                Text(
                    text = fmtDigits(stringResource(R.string.fx_usage_today, FxUsage.size(todayBytes))),
                    style = MaterialTheme.typography.labelSmall,
                    color = look.textMuted
                )
                Text(
                    text = fmtDigits(stringResource(R.string.fx_usage_peak, FxUsage.size(peakBytes))),
                    style = MaterialTheme.typography.labelSmall,
                    color = look.textMuted
                )
            }

            if (peakBytes <= 0L) {
                Text(
                    text = stringResource(R.string.fx_usage_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textMuted
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(80.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    usageList.forEach { day ->
                        val ratio = if (peakBytes > 0) (day.bytes.toFloat() / peakBytes).coerceIn(0.05f, 1f) else 0.05f
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height((80 * ratio).dp)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                .background(if (day.bytes > 0) look.accent else look.cardBorder.copy(alpha = 0.3f))
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.fx_usage_note),
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted
            )
        }
    }
}

@Composable
fun FxAlertCard(
    currentAlertPercent: Int = 90,
    onPercentChanged: (Int) -> Unit = {}
) {
    val look = LocalGlassLook.current
    var percent by remember(currentAlertPercent) {
        mutableFloatStateOf(currentAlertPercent.toFloat().coerceIn(50f, 100f))
    }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.fx_alert_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.accent
            )
            Text(
                text = fmtDigits(stringResource(R.string.fx_alert_value, percent.toInt())),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium,
                color = look.textPrimary
            )
            Slider(
                value = percent,
                onValueChange = { percent = it },
                valueRange = 50f..100f,
                steps = 9,
                onValueChangeFinished = { onPercentChanged(percent.toInt()) },
                modifier = Modifier.testTag("fx_alert_percent_slider")
            )
            Text(
                text = stringResource(R.string.fx_alert_note),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )
        }
    }
}
