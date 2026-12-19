package app.novavpn.ui.firefox

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxLocation
import app.novavpn.core.firefox.FxLocationCache
import app.novavpn.core.firefox.FxPingEvent
import app.novavpn.core.firefox.FxPingStore
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FxLocationsSection(
    fxSettings: FirefoxSettings,
    isFirefoxActive: Boolean,
    onUpdate: ((FirefoxSettings) -> FirefoxSettings) -> Unit,
    onApplyAndReconnect: (FirefoxSettings) -> Unit,
    embeddedInModal: Boolean = false
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    val scope = rememberCoroutineScope()
    val directFallback by Fx.lastManagementDirectFallback.collectAsStateWithLifecycle()
    val pingsMap by FxPingStore.pings.collectAsStateWithLifecycle()
    val lastTestedAtMs by FxPingStore.lastTestedAtMs.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var locations by remember { mutableStateOf(FxLocationCache.load(ctx)) }
    var loading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var pingingAll by remember { mutableStateOf(false) }
    var pingingCode by remember { mutableStateOf<String?>(null) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(lastTestedAtMs) {
        if (lastTestedAtMs == null) return@LaunchedEffect
        nowMs = System.currentTimeMillis()
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    LaunchedEffect(fxSettings.viaAether, reloadNonce, isFirefoxActive) {
        if (!isFirefoxActive && !Fx.isManagementScreenOpen.value && reloadNonce == 0) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        errorText = null
        val (fresh, err) = Fx.withApi(ctx, fxSettings) { it.locations() }
            ?: (null to ctx.getString(R.string.fx_err_timeout))
        if (!fresh.isNullOrEmpty()) {
            locations = fresh
            FxLocationCache.save(ctx, fresh)
            errorText = null
        } else if (err != null) {
            errorText = err
        }
        loading = false
    }

    val displayLocations = remember(locations, pingsMap) {
        FxPingStore.applyToLocations(locations)
    }

    val filtered = remember(displayLocations, query) {
        displayLocations
            .sortedWith(
                compareBy<FxLocation>(
                    { if (it.recommended) 0 else 1 },
                    { if (it.pingMs > 0L) 0 else 1 },
                    { if (it.pingMs > 0L) it.pingMs else Long.MAX_VALUE },
                    { it.name }
                )
            )
            .filter {
                query.isBlank() ||
                    it.name.contains(query, ignoreCase = true) ||
                    it.code.contains(query, ignoreCase = true) ||
                    it.city.contains(query, ignoreCase = true)
            }
    }

    fun startPing(codes: List<String>?) {
        if (pingingAll || pingingCode != null) return
        errorText = null
        if (codes.isNullOrEmpty()) {
            pingingAll = true
        } else {
            pingingCode = codes.firstOrNull()
        }
        scope.launch {
            var streamErr: String? = null
            val ok = Fx.withApi(ctx, fxSettings) { core ->
                core.pingStream(codes = codes, fresh = true) { ev ->
                    when (ev) {
                        is FxPingEvent.Start -> Unit
                        is FxPingEvent.Location -> {
                            FxPingStore.recordLocationResult(ev.location)
                            nowMs = System.currentTimeMillis()
                        }
                        is FxPingEvent.Result -> {
                            if (ev.locations.isNotEmpty()) {
                                FxPingStore.recordBatch(ev.locations)
                                nowMs = System.currentTimeMillis()
                            }
                        }
                        is FxPingEvent.Error -> {
                            streamErr = ev.message
                        }
                    }
                }
            } ?: false
            withContext(Dispatchers.Main) {
                pingingAll = false
                pingingCode = null
                if (!ok && !streamErr.isNullOrBlank()) {
                    errorText = streamErr
                }
            }
        }
    }

    val contentColumn: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .then(if (embeddedInModal) Modifier.fillMaxWidth() else Modifier.padding(16.dp))
                .testTag("fx_locations_content"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (!embeddedInModal) {
                        Text(
                            text = stringResource(R.string.fx_locations_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = look.accent
                        )
                    }
                    lastTestedAtMs?.let { testedAt ->
                        val diffMs = (nowMs - testedAt).coerceAtLeast(0L)
                        val label = when {
                            diffMs < 60_000L -> stringResource(R.string.fx_last_ping_just_now)
                            diffMs < 3_600_000L -> fmtDigits(
                                stringResource(
                                    R.string.fx_last_ping_minutes_ago,
                                    (diffMs / 60_000L).toInt().coerceAtLeast(1)
                                )
                            )
                            else -> fmtDigits(
                                stringResource(
                                    R.string.fx_last_ping_hours_ago,
                                    (diffMs / 3_600_000L).toInt().coerceAtLeast(1)
                                )
                            )
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textMuted,
                            modifier = Modifier.testTag("fx_last_ping_timestamp")
                        )
                    }
                }
                GlassCapsuleButton(
                    text = stringResource(if (pingingAll) R.string.fx_step_working else R.string.fx_ping_all),
                    icon = GlassIcons.Bolt,
                    enabled = !pingingAll && pingingCode == null,
                    onClick = { startPing(null) },
                    modifier = Modifier.testTag("fx_ping_all")
                )
            }

            if (directFallback) {
                Text(
                    text = stringResource(R.string.fx_ping_direct_warn),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.warning,
                    modifier = Modifier.testTag("fx_ping_direct_warn")
                )
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.split_search)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fx_locations_search")
            )

            if (loading && locations.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        color = look.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.fx_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
            }

            if (!errorText.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = errorText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.danger,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    if (locations.isEmpty()) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_retry),
                            icon = GlassIcons.Refresh,
                            onClick = { reloadNonce++ },
                            modifier = Modifier.testTag("fx_locations_retry")
                        )
                    }
                }
            }

            if (filtered.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (embeddedInModal) 360.dp else 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filtered, key = { it.code }) { loc ->
                        val isSelected = fxSettings.mode == FirefoxSettings.MODE_PICK &&
                            loc.code.equals(fxSettings.country, ignoreCase = true)
                        val rowPinging = pingingCode.equals(loc.code, ignoreCase = true)
                        FxLocationRow(
                            location = loc,
                            selected = isSelected,
                            pinging = rowPinging,
                            onSelect = {
                                onUpdate {
                                    it.copy(
                                        mode = FirefoxSettings.MODE_PICK,
                                        country = loc.code.uppercase()
                                    )
                                }
                            },
                            onPing = { startPing(listOf(loc.code)) }
                        )
                    }
                }
            }

            if (isFirefoxActive) {
                GlassCapsuleButton(
                    text = stringResource(R.string.fx_apply_reconnect),
                    icon = GlassIcons.Refresh,
                    prominent = true,
                    onClick = { onApplyAndReconnect(fxSettings) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fx_apply_reconnect_button")
                )
            }
        }
    }

    if (embeddedInModal) {
        contentColumn()
    } else {
        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("fx_locations_card")
        ) {
            contentColumn()
        }
    }
}

@Composable
private fun FxLocationRow(
    location: FxLocation,
    selected: Boolean,
    pinging: Boolean,
    onSelect: () -> Unit,
    onPing: () -> Unit
) {
    val look = LocalGlassLook.current
    val pingColor = when {
        location.pingMs in 1..119 -> look.success
        location.pingMs in 120..250 -> look.warning
        location.pingMs > 250 -> look.danger
        else -> look.textMuted
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) look.accent.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(onClick = onSelect)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("fx_location_row_${location.code}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = countryCodeToFlag(location.code), fontSize = 22.sp)
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = location.name + if (location.city.isNotBlank()) " · ${location.city}" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) look.accent else look.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (location.recommended) {
                    GlassBadge(
                        text = stringResource(R.string.fx_recommended_badge),
                        color = look.success
                    )
                }
            }
            when {
                location.pingMs > 0L -> {
                    Text(
                        text = fmtDigits("${location.pingMs} ms"),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = pingColor
                    )
                }
                location.pingError.isNotBlank() -> {
                    Text(
                        text = location.pingError,
                        style = MaterialTheme.typography.labelSmall,
                        color = look.danger,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(6.dp))
        if (pinging) {
            CircularProgressIndicator(
                color = look.accent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp)
            )
        } else {
            GlassCircleButton(
                icon = GlassIcons.Speed,
                contentDescription = stringResource(R.string.fx_ping_row),
                size = 48.dp,
                onClick = onPing,
                modifier = Modifier.testTag("fx_ping_row_${location.code}")
            )
        }
        if (selected) {
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = GlassIcons.Check,
                contentDescription = null,
                tint = look.accent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
