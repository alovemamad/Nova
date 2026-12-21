package app.novavpn.ui.firefox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.novavpn.core.firefox.Fx
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.FirefoxSettings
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class FxNativeLocationItem(
    val code: String,
    val name: String,
    val city: String = "",
    val pingMs: Long? = null,
    val selected: Boolean = false
)

data class FxNativeAccountItem(
    val id: String,
    val email: String,
    val status: String,
    val active: Boolean
)

data class FxNativeDashboardSnapshot(
    val port: Int = 0,
    val reachable: Boolean = false,
    val statusText: String = "",
    val activeAccount: String = "",
    val activeLocation: String = "",
    val usageSummary: String = "",
    val statusSupported: Boolean = false,
    val accountsSupported: Boolean = false,
    val usageSupported: Boolean = false,
    val locationsSupported: Boolean = false,
    val accounts: List<FxNativeAccountItem> = emptyList(),
    val locations: List<FxNativeLocationItem> = emptyList(),
    val errorDetail: String? = null
)

/**
 * Strict loopback-only HTTP client for the local Firefox core dashboard API (`127.0.0.1:<port>`).
 * HTTP 404 responses silently hide the corresponding section for fxcore 1.0.22 compatibility.
 */
object FxLocalDashboardApi {
    private const val TAG = "FxNativeDashboard"
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 6_000

    private data class HttpResp(val code: Int, val body: String, val setCookie: String?)

    private fun request(
        port: Int,
        token: String,
        cookie: String?,
        method: String,
        path: String,
        jsonBody: String? = null
    ): HttpResp {
        require(port in 1..65535) { "Invalid loopback port: $port" }
        val url = URL("http://127.0.0.1:$port$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("X-Local-Token", token)
            if (!cookie.isNullOrBlank()) {
                setRequestProperty("Cookie", cookie)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val setCookie = conn.headerFields["Set-Cookie"]
                ?.firstOrNull()
                ?.substringBefore(';')
            HttpResp(code, body, setCookie)
        } finally {
            conn.disconnect()
        }
    }

    private fun safeRequest(
        port: Int,
        token: String,
        cookie: String?,
        method: String,
        path: String,
        jsonBody: String? = null
    ): Result<HttpResp> = runCatching {
        request(port, token, cookie, method, path, jsonBody)
    }.onFailure { ex ->
        LogRepository.w(TAG, "$method 127.0.0.1:$port$path failed: ${ex::class.java.simpleName}: ${ex.message}")
    }

    fun fetchSnapshot(port: Int, token: String): FxNativeDashboardSnapshot {
        // Call /api/session first to pick up optional loopback session cookie/token.
        val sessionRes = safeRequest(port, token, null, "GET", "/api/session")
        val sessionCookie = sessionRes.getOrNull()?.takeIf { it.code in 200..299 }?.setCookie

        val statusRes = safeRequest(port, token, sessionCookie, "GET", "/api/status")
        val accountsRes = safeRequest(port, token, sessionCookie, "GET", "/api/accounts")
        val usageRes = safeRequest(port, token, sessionCookie, "GET", "/api/usage")
        val locationsRes = safeRequest(port, token, sessionCookie, "GET", "/api/locations")

        val anyNetworkFailure = statusRes.isFailure && accountsRes.isFailure && usageRes.isFailure && locationsRes.isFailure
        if (anyNetworkFailure) {
            val ex = statusRes.exceptionOrNull()
            return FxNativeDashboardSnapshot(
                port = port,
                reachable = false,
                errorDetail = ex?.message
            )
        }

        val statusHttp = statusRes.getOrNull()
        val accountsHttp = accountsRes.getOrNull()
        val usageHttp = usageRes.getOrNull()
        val locationsHttp = locationsRes.getOrNull()

        if (statusHttp != null && statusHttp.code != 404 && statusHttp.code !in 200..299) {
            LogRepository.w(TAG, "GET 127.0.0.1:$port/api/status HTTP ${statusHttp.code}")
        }

        val statusJson = statusHttp?.takeIf { it.code in 200..299 }?.body?.let { runCatching { JSONObject(it) }.getOrNull() }
        val statusText = statusJson?.let {
            it.optString("status")
                .ifBlank { it.optString("state") }
                .ifBlank { if (it.optBoolean("connected", false)) "متصل" else "آماده" }
        }.orEmpty()
        val activeAccountFromStatus = statusJson?.let {
            it.optString("account").ifBlank { it.optString("active_email") }.ifBlank { it.optString("email") }
        }.orEmpty()
        val activeLocationFromStatus = statusJson?.let {
            it.optString("location").ifBlank { it.optString("country") }.ifBlank { it.optString("active_location") }
        }.orEmpty()

        val accountsSupported = accountsHttp != null && accountsHttp.code in 200..299
        val accounts = if (accountsSupported) parseAccounts(accountsHttp!!.body) else emptyList()
        val activeAccount = activeAccountFromStatus.ifBlank {
            accounts.firstOrNull { it.active }?.email.orEmpty()
        }

        val usageSupported = usageHttp != null && usageHttp.code in 200..299
        val usageSummary = if (usageSupported) parseUsageSummary(usageHttp!!.body) else ""

        val locationsSupported = locationsHttp != null && locationsHttp.code in 200..299
        val locations = if (locationsSupported) parseLocations(locationsHttp!!.body, activeLocationFromStatus) else emptyList()

        val anySuccess = listOf(statusHttp, accountsHttp, usageHttp, locationsHttp).any { it != null && it.code in 200..299 }
        val any404Only = listOf(statusHttp, accountsHttp, usageHttp, locationsHttp).all { it == null || it.code == 404 }
        return FxNativeDashboardSnapshot(
            port = port,
            reachable = anySuccess || any404Only,
            statusText = statusText,
            activeAccount = activeAccount,
            activeLocation = activeLocationFromStatus,
            usageSummary = usageSummary,
            statusSupported = statusHttp != null && statusHttp.code in 200..299,
            accountsSupported = accountsSupported,
            usageSupported = usageSupported,
            locationsSupported = locationsSupported,
            accounts = accounts,
            locations = locations
        )
    }

    fun postAction(port: Int, token: String, path: String, jsonBody: String? = null): Pair<Boolean, String> {
        val sessionCookie = safeRequest(port, token, null, "GET", "/api/session")
            .getOrNull()?.takeIf { it.code in 200..299 }?.setCookie
        val resp = safeRequest(port, token, sessionCookie, "POST", path, jsonBody).getOrNull()
            ?: return false to "هسته Firefox پاسخ نداد"
        if (resp.code == 404) {
            return false to "این قابلیت در این نسخه fxcore پشتیبانی نمی‌شود (404)"
        }
        return if (resp.code in 200..299) {
            true to "انجام شد"
        } else {
            LogRepository.w(TAG, "POST 127.0.0.1:$port$path HTTP ${resp.code}")
            false to "خطای HTTP ${resp.code}"
        }
    }

    private fun parseAccounts(body: String): List<FxNativeAccountItem> {
        val arr = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("accounts") ?: JSONArray()
        }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    FxNativeAccountItem(
                        id = obj.optString("id"),
                        email = obj.optString("email"),
                        status = obj.optString("status"),
                        active = obj.optBoolean("active", false)
                    )
                )
            }
        }
    }

    private fun parseUsageSummary(body: String): String {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return ""
        val used = obj.optLong("used_bytes", obj.optLong("used", -1L))
        val limit = obj.optLong("limit_bytes", obj.optLong("limit", -1L))
        return when {
            used >= 0L && limit > 0L -> "${formatMb(used)} / ${formatMb(limit)}"
            used >= 0L -> formatMb(used)
            else -> obj.optString("summary").ifBlank { "" }
        }
    }

    private fun parseLocations(body: String, activeCode: String): List<FxNativeLocationItem> {
        val arr = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("locations") ?: JSONArray()
        }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val code = obj.optString("code").ifBlank { obj.optString("id") }
                val pingRaw = obj.optLong("ping_ms", obj.optLong("ping", 0L))
                add(
                    FxNativeLocationItem(
                        code = code,
                        name = obj.optString("name").ifBlank { code },
                        city = obj.optString("city"),
                        pingMs = pingRaw.takeIf { it > 0L },
                        selected = obj.optBoolean("selected", false) || (activeCode.isNotBlank() && code.equals(activeCode, ignoreCase = true))
                    )
                )
            }
        }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0) else String.format("%.1f MB", mb)
    }
}

/**
 * Native Compose local Firefox dashboard talking strictly to `127.0.0.1:<port>`.
 * Polls ≥ 3 s only while visible (STARTED lifecycle) and hides 404 endpoints silently.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FxNativeDashboard(
    fxSettings: FirefoxSettings,
    onOpenAdvancedWebView: () -> Unit,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var endpoint by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var snapshot by remember { mutableStateOf(FxNativeDashboardSnapshot()) }
    var loading by remember { mutableStateOf(true) }
    var actionBusy by remember { mutableStateOf(false) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableIntStateOf(0) }

    BackHandler { onBack() }

    DisposableEffect(Unit) {
        Fx.setManagementScreenOpen(true)
        onDispose {
            Fx.setManagementScreenOpen(false)
        }
    }

    LaunchedEffect(retryNonce, fxSettings, lifecycleOwner) {
        loading = true
        actionMessage = null
        val resolved = withContext(Dispatchers.IO) {
            Fx.withApi(ctx, fxSettings) { core ->
                val addr = core.dashboardAddress?.trim().orEmpty()
                val token = core.dashboardToken?.trim().orEmpty()
                val port = addr.substringAfterLast(':').toIntOrNull() ?: 0
                if (port in 1..65535 && token.isNotEmpty()) port to token else null
            }
        }
        if (resolved == null) {
            LogRepository.w("FxNativeDashboard", "Dashboard endpoint unavailable (port/token missing)")
            endpoint = null
            snapshot = FxNativeDashboardSnapshot(reachable = false)
            loading = false
            return@LaunchedEffect
        }
        endpoint = resolved
        val (port, token) = resolved
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val snap = withContext(Dispatchers.IO) {
                    FxLocalDashboardApi.fetchSnapshot(port, token)
                }
                snapshot = snap
                loading = false
                delay(4_000L)
            }
        }
    }

    fun runAction(path: String, jsonBody: String? = null, label: String) {
        val ep = endpoint ?: return
        if (actionBusy) return
        actionBusy = true
        actionMessage = null
        scope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                FxLocalDashboardApi.postAction(ep.first, ep.second, path, jsonBody)
            }
            actionMessage = if (ok) "$label: $msg" else msg
            val refreshed = withContext(Dispatchers.IO) {
                FxLocalDashboardApi.fetchSnapshot(ep.first, ep.second)
            }
            snapshot = refreshed
            actionBusy = false
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "fx_native_header") {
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
                        modifier = Modifier.testTag("fx_native_dash_back")
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.fx_dashboard_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary
                        )
                        Text(
                            text = stringResource(R.string.fx_dashboard_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                    }
                    GlassCircleButton(
                        icon = GlassIcons.Refresh,
                        contentDescription = stringResource(R.string.fx_refresh_data),
                        onClick = { retryNonce++ },
                        size = 48.dp,
                        tint = look.accent,
                        modifier = Modifier.testTag("fx_native_dash_refresh")
                    )
                }
            }

            if (loading) {
                item(key = "fx_native_loading") {
                    GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(
                                color = look.accent,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(24.dp)
                            )
                            Text(
                                text = stringResource(R.string.fx_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = look.textSecondary
                            )
                        }
                    }
                }
            } else if (!snapshot.reachable) {
                item(key = "fx_native_error") {
                    GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.fx_native_dash_unreachable),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = look.danger
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_dashboard_retry),
                                    prominent = true,
                                    onClick = { retryNonce++ },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_retry")
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_native_dash_advanced_signin),
                                    onClick = onOpenAdvancedWebView,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_advanced_signin")
                                )
                            }
                        }
                    }
                }
            } else {
                // Status + Actions card
                item(key = "fx_native_status") {
                    GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.fx_native_dash_status_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = look.textPrimary
                                )
                                GlassBadge(
                                    text = snapshot.statusText.ifBlank { "127.0.0.1:${snapshot.port}" },
                                    color = look.success
                                )
                            }
                            if (snapshot.activeAccount.isNotBlank()) {
                                Text(
                                    text = "${stringResource(R.string.fx_native_dash_account)}: ${snapshot.activeAccount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            if (snapshot.activeLocation.isNotBlank()) {
                                Text(
                                    text = "${stringResource(R.string.fx_native_dash_location)}: ${snapshot.activeLocation}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            if (snapshot.usageSupported && snapshot.usageSummary.isNotBlank()) {
                                Text(
                                    text = fmtDigits("${stringResource(R.string.fx_native_dash_usage)}: ${snapshot.usageSummary}"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_native_dash_test_btn),
                                    enabled = !actionBusy,
                                    onClick = { runAction("/api/test", label = "Test") },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_test")
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_native_dash_restart_btn),
                                    enabled = !actionBusy,
                                    onClick = { runAction("/api/proxy/restart", label = "Restart") },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_restart")
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_native_dash_ping_btn),
                                    enabled = !actionBusy,
                                    onClick = { runAction("/api/locations/ping", label = "Ping") },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_ping")
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_native_dash_advanced_signin),
                                    onClick = onOpenAdvancedWebView,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("fx_native_dash_advanced_signin")
                                )
                            }
                            actionMessage?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.accent
                                )
                            }
                        }
                    }
                }

                // Accounts (hidden silently if 404)
                if (snapshot.accountsSupported && snapshot.accounts.isNotEmpty()) {
                    item(key = "fx_native_accounts_header") {
                        Text(
                            text = stringResource(R.string.fx_native_dash_accounts_header),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary,
                            modifier = Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                        )
                    }
                    items(snapshot.accounts, key = { "fx_acc_${it.id}_${it.email}" }) { acc ->
                        GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = acc.email.ifBlank { acc.id },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.textPrimary
                                    )
                                    if (acc.status.isNotBlank()) {
                                        Text(
                                            text = acc.status,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.textSecondary
                                        )
                                    }
                                }
                                if (acc.active) {
                                    GlassBadge(text = "فعال", color = look.success)
                                }
                            }
                        }
                    }
                }

                // Locations (hidden silently if 404)
                if (snapshot.locationsSupported && snapshot.locations.isNotEmpty()) {
                    item(key = "fx_native_locations_header") {
                        Text(
                            text = stringResource(R.string.fx_native_dash_locations_header),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary,
                            modifier = Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                        )
                    }
                    items(snapshot.locations, key = { "fx_loc_${it.code}_${it.city}" }) { loc ->
                        GlassCard(
                            modifier = Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = !actionBusy) {
                                    val payload = JSONObject().put("code", loc.code).toString()
                                    runAction("/api/location", payload, label = loc.name)
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = loc.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (loc.selected) FontWeight.Bold else FontWeight.Normal,
                                        color = look.textPrimary
                                    )
                                    if (loc.city.isNotBlank()) {
                                        Text(
                                            text = loc.city,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.textSecondary
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                loc.pingMs?.let { p ->
                                    GlassBadge(text = "${p}ms", color = look.accent)
                                }
                                if (loc.selected) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    GlassBadge(text = "انتخاب‌شده", color = look.success)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
