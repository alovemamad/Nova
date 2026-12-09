package app.novavpn.ui.firefox

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.firefox.DayUsage
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxLocation
import app.novavpn.core.firefox.FxLocationCache
import app.novavpn.core.firefox.FxUsage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.VpnProfile
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassOptionPill
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.launch

const val MOZILLA_URL = "https://www.mozilla.org"
const val FX_ACCOUNTS_MOZILLA = "https://accounts.mozilla.org"
const val FX_ACCOUNTS_FIREFOX = "https://accounts.firefox.com"
const val TEMP_MAIL_URL = "https://boomlify.com/"

@Composable
fun FxServerFields(
    profile: VpnProfile,
    enabled: Boolean,
    onUpdateProfile: (VpnProfile) -> Unit
) {
    val look = LocalGlassLook.current
    var locationDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.fx_server),
            style = MaterialTheme.typography.labelLarge,
            color = look.textPrimary,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                "auto" to stringResource(R.string.fx_mode_auto),
                "fast" to stringResource(R.string.fx_mode_fast),
                "pick" to stringResource(R.string.fx_mode_pick)
            ).forEach { (value, label) ->
                GlassOptionPill(
                    label = label,
                    selected = profile.fxMode == value,
                    onClick = {
                        if (enabled) {
                            onUpdateProfile(profile.copy(fxMode = value))
                            if (value == "pick" && profile.fxCountry.isBlank()) {
                                locationDialog = true
                            }
                        }
                    }
                )
            }
        }
        Text(
            text = stringResource(
                when (profile.fxMode) {
                    "fast" -> R.string.fx_mode_fast_hint
                    "pick" -> R.string.fx_mode_pick_hint
                    else -> R.string.fx_mode_auto_hint
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = look.textMuted
        )

        if (profile.fxMode == "pick") {
            FxLocationButton(
                countryCode = profile.fxCountry,
                enabled = enabled,
                onClick = { locationDialog = true }
            )
        }

        if (locationDialog) {
            FxLocationDialog(
                current = profile.fxCountry,
                onPick = { cc ->
                    onUpdateProfile(profile.copy(fxMode = "pick", fxCountry = cc))
                    locationDialog = false
                },
                onDismiss = { locationDialog = false }
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.fx_transport),
            style = MaterialTheme.typography.labelLarge,
            color = look.textPrimary,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("h2" to "HTTP/2", "h3" to "HTTP/3").forEach { (value, label) ->
                GlassOptionPill(
                    label = label,
                    selected = profile.fxTransport.equals(value, ignoreCase = true),
                    onClick = { if (enabled) onUpdateProfile(profile.copy(fxTransport = value)) }
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.prof_ip_version),
            style = MaterialTheme.typography.labelLarge,
            color = look.textPrimary,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("auto" to "Auto", "ipv4" to "IPv4", "ipv6" to "IPv6").forEach { (value, label) ->
                GlassOptionPill(
                    label = label,
                    selected = profile.fxIpVersion.equals(value, ignoreCase = true),
                    onClick = { if (enabled) onUpdateProfile(profile.copy(fxIpVersion = value)) }
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = stringResource(R.string.fx_fallback),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = look.textPrimary
                )
                Text(
                    text = stringResource(R.string.fx_fallback_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textMuted
                )
            }
            Switch(
                checked = profile.fxFallback,
                onCheckedChange = { if (enabled) onUpdateProfile(profile.copy(fxFallback = it)) },
                enabled = enabled,
                colors = SwitchDefaults.colors(checkedThumbColor = look.accent, checkedTrackColor = look.accent.copy(alpha = 0.4f))
            )
        }
    }
}

@Composable
fun FxLocationButton(
    countryCode: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val look = LocalGlassLook.current
    val hasCode = countryCode.length == 2
    val label = if (hasCode) {
        "${countryCodeToFlag(countryCode)}  ${countryCode.uppercase()}"
    } else {
        stringResource(R.string.fx_pick_location)
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (hasCode) countryCodeToFlag(countryCode) else "🌐",
                    fontSize = 20.sp
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = look.textPrimary
                )
            }
            Icon(
                imageVector = GlassIcons.ChevronRight,
                contentDescription = null,
                tint = look.textMuted,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
fun FxLocationDialog(
    current: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    val scope = rememberCoroutineScope()
    var q by remember { mutableStateOf("") }
    var list by remember { mutableStateOf(FxLocationCache.load(ctx)) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var pinging by remember { mutableStateOf(false) }
    val sessionRunning = Fx.sessionRunning

    LaunchedEffect(Unit) {
        val r = Fx.withApi(ctx) { it.locations() }
        if (!r.isNullOrEmpty()) {
            list = r
            FxLocationCache.save(ctx, r)
        } else if (list.isEmpty()) {
            failed = true
        }
        loading = false
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!sessionRunning) Fx.releaseManagement()
        }
    }

    val shown = remember(list, q) {
        list.filter { !it.recommended }
            .sortedWith(compareBy({ if (it.pingMs > 0) 0 else 1 }, { it.pingMs }))
            .filter {
                q.isBlank() || it.name.contains(q, true) || it.code.contains(q, true) || it.city.contains(q, true)
            }
    }

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.fx_location)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = q,
                onValueChange = { q = it },
                label = { Text(stringResource(R.string.split_search)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                colors = novaOutlinedTextFieldColors()
            )

            if (sessionRunning) {
                GlassCapsuleButton(
                    text = stringResource(if (pinging) R.string.fx_step_working else R.string.fx_ping_all),
                    icon = GlassIcons.Bolt,
                    onClick = {
                        pinging = true
                        scope.launch {
                            val r = Fx.withApi(ctx) { c ->
                                if (c.pingLocations()) c.locations() else null
                            }
                            if (r != null) {
                                list = r
                                FxLocationCache.save(ctx, r)
                            }
                            pinging = false
                        }
                    }
                )
            } else {
                Text(
                    text = stringResource(R.string.fx_ping_need_connect),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textMuted
                )
            }

            if (loading && list.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = look.accent, strokeWidth = 2.dp)
                }
            }

            if (failed) {
                Text(
                    text = stringResource(R.string.fx_locations_failed),
                    color = look.danger,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            LazyColumn(modifier = Modifier.height(300.dp)) {
                items(shown, key = { it.code }) { loc ->
                    val isSelected = loc.code.equals(current, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isSelected) look.accent.copy(alpha = 0.15f) else Color.Transparent)
                            .clickable { onPick(loc.code) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(countryCodeToFlag(loc.code), fontSize = 22.sp)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = loc.name + if (loc.city.isNotBlank()) " · ${loc.city}" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isSelected) look.accent else look.textPrimary
                            )
                            if (loc.pingMs > 0) {
                                Text(
                                    text = "${loc.pingMs} ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textMuted
                                )
                            }
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = GlassIcons.Check,
                                contentDescription = null,
                                tint = look.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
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
                tint = look.textMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
fun FxUsageCard(list: List<FxAccountInfo>) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    var daysCount by remember { mutableIntStateOf(7) }
    var selectedAccId by remember { mutableStateOf<String?>(null) }

    val usageList = remember(daysCount, selectedAccId) {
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
    var percent by remember { mutableFloatStateOf(currentAlertPercent.toFloat().coerceIn(50f, 100f)) }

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
                onValueChangeFinished = { onPercentChanged(percent.toInt()) }
            )
            Text(
                text = stringResource(R.string.fx_alert_note),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )
        }
    }
}
