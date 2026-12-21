package app.novavpn.ui.firefox

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxAutoBackup
import app.novavpn.core.firefox.FxBackupCrypto
import app.novavpn.core.firefox.FxSignIn
import app.novavpn.core.firefox.FxSignInErrorCategory
import app.novavpn.core.firefox.FxUsage
import app.novavpn.core.firefox.fxSignInErrorCategory
import app.novavpn.core.firefox.fxSignInErrorText
import app.novavpn.core.firefox.isStaleSnapshot
import app.novavpn.core.firefox.isValidFirefoxEmail
import app.novavpn.core.firefox.pollSignIn
import app.novavpn.core.firefox.sanitizeFirefoxEmail
import java.util.Locale
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FirefoxAccountScreen(
    status: VpnRuntimeStatus = VpnRuntimeStatus(),
    fxSettings: FirefoxSettings = FirefoxSettings(),
    onUpdateFxSettings: ((FirefoxSettings) -> FirefoxSettings) -> Unit = {},
    onApplyAndReconnect: (FirefoxSettings) -> Unit = {},
    onBack: () -> Unit = {},
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) {
    val ctx = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)

    var list by remember { mutableStateOf<List<FxAccountInfo>?>(null) }
    var loadingInitial by remember { mutableStateOf(true) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var flow by remember { mutableStateOf<FxSignIn?>(null) }
    var answer by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var browserOffered by remember { mutableStateOf(false) }
    var browserOpen by remember { mutableStateOf(false) }
    var addMore by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf<FxAccountInfo?>(null) }
    var thresholdPct by remember { mutableFloatStateOf(95f) }
    var workingId by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeAction by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var usageRefreshNonce by remember { mutableIntStateOf(0) }
    var answerInFlight by remember { mutableStateOf(false) }
    var answeredUpdated by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        Fx.setManagementScreenOpen(true)
        onDispose {
            Fx.setManagementScreenOpen(false)
        }
    }

    DisposableEffect(flow, busy) {
        val active = flow != null || busy
        Fx.markSignIn(active)
        onDispose {
            if (active) Fx.markSignIn(false)
        }
    }

    // 5 collapsible accordion cards
    var accountsExpanded by remember { mutableStateOf(true) }
    var signInExpanded by remember { mutableStateOf(false) }
    var connectionExpanded by remember { mutableStateOf(false) }
    var usageExpanded by remember { mutableStateOf(false) }
    var backupExpanded by remember { mutableStateOf(false) }

    var exportAskPassword by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf<String?>(null) }
    var exportBusy by remember { mutableStateOf(false) }
    var importBlob by remember { mutableStateOf<ByteArray?>(null) }
    var importAskPassword by remember { mutableStateOf(false) }
    var importWrongPass by remember { mutableStateOf(false) }
    var importPeek by remember { mutableStateOf<Pair<ByteArray, List<FirefoxCore.BackupAccount>>?>(null) }
    var importBusy by remember { mutableStateOf(false) }

    fun saveAutoBackup() {
        scope.launch {
            Fx.withApi(ctx, fxSettings) { core ->
                FxAutoBackup.saveFromCore(ctx, core)
            }
        }
    }

    fun load(syncBackupAfter: Boolean = false) {
        scope.launch {
            val res = Fx.withApi(ctx, fxSettings) { core ->
                val accList = core.accountList()
                val usageReport = core.usage()
                if (usageReport != null) {
                    FxUsage.syncCoreUsage(ctx, usageReport)
                }
                accList?.let { it to usageReport }
            }
            loadingInitial = false
            if (res != null) {
                val (accRes, _) = res
                list = accRes.accounts
                thresholdPct = accRes.thresholdPercent.toFloat().coerceIn(50f, 100f)
                if (accRes.accounts.isEmpty()) {
                    signInExpanded = true
                } else {
                    FxUsage.record(ctx, accRes.accounts, fxSettings.alertPercent, notifySwitch = false)
                }
                usageRefreshNonce++
                if (syncBackupAfter && accRes.accounts.isNotEmpty()) {
                    Fx.withApi(ctx, fxSettings) { core ->
                        FxAutoBackup.saveFromCore(ctx, core)
                    }
                }
            } else {
                usageRefreshNonce++
                // Keep cached account list intact when transient core startup returns null.
                if (list == null) {
                    list = emptyList()
                    signInExpanded = true
                } else {
                    notice = ctx.getString(R.string.fx_accounts_cached_notice)
                }
            }
            Fx.refresh(ctx)
        }
    }

    fun isSignInExpiredIndicator(errorText: String, httpCode: Int): Boolean {
        if (httpCode == 401 || httpCode == 403) return true
        val lower = errorText.lowercase(Locale.ROOT)
        return lower.contains("sign in") || lower.contains("sign_in") ||
            lower.contains("reauth") || lower.contains("expired")
    }

    fun startSignInAgain(account: FxAccountInfo) {
        workingId = account.id
        busy = true
        err = null
        browserOffered = false
        noticeAction = null
        scope.launch {
            val next = Fx.withApi(ctx, fxSettings) { it.signInAgain(account.id) }
            workingId = null
            busy = false
            when {
                next == null -> {
                    LogRepository.w("FirefoxSignIn", "firefox sign-in failed: category=CORE_UNAVAILABLE")
                    err = ctx.getString(R.string.fx_e_failed)
                    signInExpanded = true
                }
                next.errorCode == "need_password" -> {
                    email = account.email
                    password = ""
                    addMore = true
                    signInExpanded = true
                    err = ctx.getString(R.string.fx_e_no_password)
                }
                next.step == "done" -> {
                    notice = ctx.getString(R.string.fx_account_added)
                    load(syncBackupAfter = true)
                }
                next.step == "failed" -> {
                    val category = fxSignInErrorCategory(next)
                    LogRepository.w(
                        "FirefoxSignIn",
                        "firefox sign-in failed: category=$category errorCode=${next.errorCode.ifBlank { "none" }}"
                    )
                    err = fxSignInErrorText(ctx, next)
                    browserOffered = fxBrowserMayHelp(next)
                    if (category == FxSignInErrorCategory.INCORRECT_PASSWORD) {
                        password = ""
                    }
                    signInExpanded = true
                }
                next.step == "cancelled" -> flow = null
                else -> {
                    email = account.email
                    flow = next
                    signInExpanded = true
                }
            }
        }
    }

    LaunchedEffect(Unit) { load() }

    LaunchedEffect(flow?.id, flow?.step) {
        val f = flow ?: return@LaunchedEffect
        if (!f.shouldPoll) return@LaunchedEffect
        var lastPollFailure: String? = null
        val result = pollSignIn(
            initial = f,
            timeoutMs = 180_000L,
            pollIntervalMs = 1_000L,
            maxNullPolls = 15,
            nowMs = { SystemClock.elapsedRealtime() },
            onStep = { next ->
                val current = flow
                if (current != null && isStaleSnapshot(current, next)) {
                    return@pollSignIn
                }
                if (answeredUpdated != null && next.waitsForPerson && next.updated == answeredUpdated) {
                    return@pollSignIn
                }
                flow = next
            },
            onTransition = { from, to -> LogRepository.i("FirefoxSignIn", "firefox sign-in: $from -> $to") },
            onNullPoll = { attempt ->
                if (attempt <= 3) {
                    LogRepository.w(
                        "FirefoxSignIn",
                        "firefox sign-in poll #$attempt failed: ${lastPollFailure ?: "unknown"}"
                    )
                }
            }
        ) {
            lastPollFailure = null
            var diag: String? = null
            val res = Fx.withApi(ctx, fxSettings) { core ->
                val pair = core.signInGetWithDiag(f.id)
                diag = pair.second
                pair.first
            }
            if (res == null) lastPollFailure = diag ?: Fx.lastApiFailure ?: "Fx.withApi returned null"
            res
        }
        if (result.timedOutOrUnreachable && flow?.shouldPoll == true) {
            LogRepository.w("FirefoxSignIn", "firefox sign-in: ${f.step} -> timed_out")
            err = ctx.getString(R.string.fx_e_timed_out)
            flow = null
            answer = ""
            signInExpanded = true
        }
    }

    LaunchedEffect(flow?.step) {
        val f = flow ?: return@LaunchedEffect
        when (f.step) {
            "done" -> {
                flow = null
                email = ""
                password = ""
                answer = ""
                answeredUpdated = null
                addMore = false
                accountsExpanded = true
                notice = ctx.getString(R.string.fx_account_added)
                load(syncBackupAfter = true)
            }
            "failed" -> {
                val normalizedTypedEmail = email.trim().lowercase(Locale.ROOT)
                val existing = if (normalizedTypedEmail.isNotEmpty()) {
                    Fx.withApi(ctx, fxSettings) { core ->
                        core.accountList()?.accounts?.any { it.email.trim().equals(normalizedTypedEmail, ignoreCase = true) }
                    } ?: false
                } else false

                if (existing) {
                    flow = null
                    email = ""
                    password = ""
                    answer = ""
                    answeredUpdated = null
                    addMore = false
                    accountsExpanded = true
                    notice = ctx.getString(R.string.fx_account_added)
                    load(syncBackupAfter = true)
                } else {
                    val category = fxSignInErrorCategory(f)
                    LogRepository.w(
                        "FirefoxSignIn",
                        "firefox sign-in failed: category=$category errorCode=${f.errorCode.ifBlank { "none" }}"
                    )
                    err = fxSignInErrorText(ctx, f)
                    browserOffered = fxBrowserMayHelp(f)
                    if (category == FxSignInErrorCategory.INCORRECT_PASSWORD) {
                        password = ""
                    }
                    flow = null
                    answer = ""
                    answeredUpdated = null
                    signInExpanded = true
                }
            }
            "cancelled" -> {
                flow = null
                answer = ""
                answeredUpdated = null
            }
        }
    }

    val createBackupDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pw = exportPassword
        exportPassword = null
        if (uri == null) return@rememberLauncherForActivityResult
        exportBusy = true
        notice = null
        scope.launch {
            val rawZip = Fx.withApi(ctx, fxSettings) { it.backupExport() }
            val written = if (rawZip != null) {
                val payload = withContext(Dispatchers.Default) {
                    if (pw.isNullOrEmpty()) rawZip else FxBackupCrypto.encrypt(rawZip, pw)
                }
                withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { it.write(payload) } != null
                    }.getOrDefault(false)
                }
            } else false
            exportBusy = false
            notice = ctx.getString(if (written) R.string.fx_backup_saved else R.string.fx_backup_failed)
        }
    }

    fun inspectZipAndPrompt(zip: ByteArray) {
        importBusy = true
        notice = null
        scope.launch {
            val peek = Fx.withApi(ctx, fxSettings) { it.backupInspect(zip) }
            importBusy = false
            if (peek != null && peek.ok) {
                importPeek = zip to peek.accounts
            } else {
                notice = peek?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_backup_not_backup)
            }
        }
    }

    val openBackupDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importBusy = true
        notice = null
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            importBusy = false
            when {
                bytes == null -> notice = ctx.getString(R.string.fx_backup_read_failed)
                FxBackupCrypto.isEncrypted(bytes) -> {
                    importBlob = bytes
                    importWrongPass = false
                    importAskPassword = true
                }
                FxBackupCrypto.isZip(bytes) -> inspectZipAndPrompt(bytes)
                else -> notice = ctx.getString(R.string.fx_backup_not_backup)
            }
        }
    }

    if (browserOpen) {
        FxBrowserPage(
            email = email.trim(),
            back = { browserOpen = false },
            onDone = {
                browserOpen = false
                email = ""
                password = ""
                answer = ""
                flow = null
                err = null
                browserOffered = false
                addMore = false
                accountsExpanded = true
                load(syncBackupAfter = true)
            }
        )
        return
    }

    BackHandler { onBack() }

    val accounts = list
    val isFirefoxActive = status.isFirefoxSession &&
        status.state != VpnState.DISCONNECTED &&
        status.state != VpnState.ERROR

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header with Back arrow
        item(key = "fx_account_header") {
            Row(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    GlassCircleButton(
                        icon = GlassIcons.ChevronLeft,
                        contentDescription = stringResource(R.string.fx_screen_back),
                        onClick = onBack,
                        size = 48.dp,
                        tint = look.textPrimary,
                        backdrop = LocalGlassChrome.current?.wall,
                        modifier = Modifier.testTag("fx_account_back_button")
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.fx_account_manage),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary
                        )
                        if (accounts != null) {
                            Text(
                                text = when {
                                    accounts.isEmpty() -> stringResource(R.string.fx_noacc_title)
                                    accounts.size == 1 -> stringResource(R.string.fx_one_account_note)
                                    else -> stringResource(R.string.fx_multi_note)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
                GlassCircleButton(
                    icon = GlassIcons.Refresh,
                    contentDescription = stringResource(R.string.fx_refresh_data),
                    onClick = { load() },
                    size = 48.dp,
                    tint = look.accent,
                    modifier = Modifier.testTag("fx_account_refresh_button")
                )
            }
        }

        if (!notice.isNullOrBlank()) {
            item(key = "fx_account_notice") {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth(),
                    tintOverride = look.accent.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = notice.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        val action = noticeAction
                        if (action != null) {
                            TextButton(
                                onClick = {
                                    val act = action.second
                                    noticeAction = null
                                    notice = null
                                    act()
                                }
                            ) {
                                Text(action.first, color = look.accent, fontWeight = FontWeight.Bold)
                            }
                        }
                        TextButton(
                            onClick = {
                                notice = null
                                noticeAction = null
                            }
                        ) {
                            Text(stringResource(R.string.common_dismiss))
                        }
                    }
                }
            }
        }

        // Accordion 1: «حساب‌ها» (Accounts)
        item(key = "fx_acc_section_accounts") {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxAccordionCard(
                    title = stringResource(R.string.fx_acc_section_accounts),
                    icon = GlassIcons.PersonCircle,
                    expanded = accountsExpanded,
                    onToggle = { accountsExpanded = !accountsExpanded },
                    badgeText = accounts?.let { if (it.isNotEmpty()) fmtDigits(it.size.toString()) else null },
                    testTag = "fx_acc_section_accounts"
                ) {
                    when {
                        loadingInitial && accounts == null -> {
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
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = look.textPrimary
                                )
                            }
                        }
                        accounts.isNullOrEmpty() -> {
                            Text(
                                text = stringResource(R.string.fx_noacc_text),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                            GlassCapsuleButton(
                                text = stringResource(R.string.fx_signin_here),
                                icon = GlassIcons.PersonCircle,
                                prominent = true,
                                onClick = { signInExpanded = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fx_expand_signin_button")
                            )
                        }
                        else -> {
                            accounts.forEachIndexed { index, account ->
                                FxAccountItem(
                                    account = account,
                                    index = index,
                                    total = accounts.size,
                                    working = workingId == account.id,
                                    onMoveUp = {
                                        if (index > 0) {
                                            val reordered = accounts.toMutableList().apply { add(index - 1, removeAt(index)) }
                                            list = reordered
                                            scope.launch {
                                                val op = Fx.withApi(ctx, fxSettings) { it.setAccountOrder(reordered.map { a -> a.id }) }
                                                if (op?.ok != true) {
                                                    load()
                                                } else {
                                                    notice = ctx.getString(R.string.fx_saved)
                                                    saveAutoBackup()
                                                }
                                            }
                                        }
                                    },
                                    onMoveDown = {
                                        if (index < accounts.size - 1) {
                                            val reordered = accounts.toMutableList().apply { add(index + 1, removeAt(index)) }
                                            list = reordered
                                            scope.launch {
                                                val op = Fx.withApi(ctx, fxSettings) { it.setAccountOrder(reordered.map { a -> a.id }) }
                                                if (op?.ok != true) {
                                                    load()
                                                } else {
                                                    notice = ctx.getString(R.string.fx_saved)
                                                    saveAutoBackup()
                                                }
                                            }
                                        }
                                    },
                                    onToggleEnabled = { enabled ->
                                        workingId = account.id
                                        noticeAction = null
                                        scope.launch {
                                            val op = Fx.withApi(ctx, fxSettings) { it.setAccountEnabled(account.id, enabled) }
                                            workingId = null
                                            if (op?.ok == true) {
                                                load(syncBackupAfter = true)
                                            } else {
                                                notice = op?.error?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.fx_e_action_failed)
                                                val expired = (op != null && isSignInExpiredIndicator(op.error, op.httpCode)) || account.needsSignIn
                                                if (expired) {
                                                    noticeAction = ctx.getString(R.string.fx_reauth_action) to { startSignInAgain(account) }
                                                }
                                            }
                                        }
                                    },
                                    onRefresh = {
                                        workingId = account.id
                                        noticeAction = null
                                        scope.launch {
                                            val op = Fx.withApi(ctx, fxSettings) { it.refreshAccount(account.id) }
                                            workingId = null
                                            if (op?.ok == true) {
                                                load(syncBackupAfter = true)
                                            } else {
                                                notice = op?.error?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.fx_e_refresh_failed)
                                                val expired = (op != null && isSignInExpiredIndicator(op.error, op.httpCode)) || account.needsSignIn
                                                if (expired) {
                                                    noticeAction = ctx.getString(R.string.fx_reauth_action) to { startSignInAgain(account) }
                                                }
                                            }
                                        }
                                    },
                                    onActivate = {
                                        workingId = account.id
                                        noticeAction = null
                                        scope.launch {
                                            val op = Fx.withApi(ctx, fxSettings) { it.activateAccount(account.id) }
                                            workingId = null
                                            if (op?.ok == true) {
                                                load()
                                            } else {
                                                notice = op?.error?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.fx_e_action_failed)
                                                val expired = (op != null && isSignInExpiredIndicator(op.error, op.httpCode)) || account.needsSignIn
                                                if (expired) {
                                                    noticeAction = ctx.getString(R.string.fx_reauth_action) to { startSignInAgain(account) }
                                                }
                                            }
                                        }
                                    },
                                    onSignInAgain = { startSignInAgain(account) },
                                    onRemove = { askRemove = account }
                                )
                            }

                            if (accounts.size > 1) {
                                GlassDivider()
                                Text(
                                    text = stringResource(R.string.fx_threshold_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = look.accent
                                )
                                Text(
                                    text = fmtDigits(stringResource(R.string.fx_threshold_value, thresholdPct.toInt())),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.textPrimary
                                )
                                Slider(
                                    value = thresholdPct,
                                    onValueChange = { thresholdPct = it },
                                    valueRange = 50f..100f,
                                    steps = 9,
                                    onValueChangeFinished = {
                                        val value = thresholdPct.toInt().toDouble()
                                        scope.launch {
                                            val op = Fx.withApi(ctx, fxSettings) { it.setSwitchThreshold(value) }
                                            if (op?.ok == true) notice = ctx.getString(R.string.fx_saved)
                                        }
                                    },
                                    modifier = Modifier.testTag("fx_switch_threshold_slider")
                                )
                                Text(
                                    text = stringResource(R.string.fx_threshold_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textMuted
                                )
                            }

                            if (!addMore && flow == null) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.fx_add_another),
                                    icon = GlassIcons.Plus,
                                    prominent = true,
                                    onClick = {
                                        err = null
                                        browserOffered = false
                                        addMore = true
                                        signInExpanded = true
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("fx_add_another_button")
                                )
                            }
                        }
                    }
                }
            }
        }

        // Accordion 2: «ورود / افزودن حساب» (Sign in / Add account)
        item(key = "fx_acc_section_signin") {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxAccordionCard(
                    title = stringResource(R.string.fx_acc_section_signin),
                    icon = GlassIcons.Lock,
                    expanded = signInExpanded,
                    onToggle = { signInExpanded = !signInExpanded },
                    testTag = "fx_acc_section_signin"
                ) {
                    val activeFlow = flow
                    if (activeFlow != null) {
                        FxStepCard(
                            flow = activeFlow,
                            answer = answer,
                            busy = busy,
                            errorText = err,
                            onAnswerChange = {
                                answer = it
                                err = null
                            },
                            onSubmit = {
                                if (answer.isBlank() || busy || answerInFlight) return@FxStepCard
                                busy = true
                                answerInFlight = true
                                err = null
                                val currentAnswer = answer.trim()
                                answeredUpdated = activeFlow.updated.takeIf { it.isNotEmpty() }
                                scope.launch {
                                    val next = Fx.withApi(ctx, fxSettings) { it.signInAnswer(activeFlow.id, currentAnswer) }
                                    busy = false
                                    answerInFlight = false
                                    answer = ""
                                    if (next == null) {
                                        err = ctx.getString(R.string.fx_e_answer_not_delivered)
                                    } else if (isStaleSnapshot(activeFlow, next)) {
                                        flow = next.copy(step = "working", captcha = "", error = "", errorCode = "")
                                    } else {
                                        flow = next
                                    }
                                }
                            },
                            onCancel = {
                                scope.launch { Fx.withApi(ctx, fxSettings) { it.signInCancel(activeFlow.id) } }
                                flow = null
                                answer = ""
                                answeredUpdated = null
                                err = null
                            }
                        )
                    } else {
                        FxSignInFormCard(
                            email = email,
                            password = password,
                            busy = busy,
                            errorText = err,
                            browserOffered = browserOffered,
                            showCancel = !accounts.isNullOrEmpty() && addMore,
                            showExtraLinks = false,
                            hasNoAccounts = accounts.isNullOrEmpty(),
                            onEmailChange = {
                                email = it
                                err = null
                            },
                            onPasswordChange = {
                                password = it
                                err = null
                            },
                            onCancelAddMore = {
                                addMore = false
                                err = null
                                browserOffered = false
                            },
                            onSubmitSignIn = {
                                val cleanedEmail = sanitizeFirefoxEmail(email)
                                email = cleanedEmail
                                if (!isValidFirefoxEmail(cleanedEmail)) {
                                    LogRepository.w("FirefoxSignIn", "firefox sign-in blocked: category=INVALID_EMAIL")
                                    err = ctx.getString(R.string.fx_e_invalid_email)
                                    browserOffered = false
                                    return@FxSignInFormCard
                                }
                                busy = true
                                err = null
                                browserOffered = false
                                scope.launch {
                                    Fx.syncConfigBeforeSignIn(ctx)
                                    val liveUpstreamAtStart = Fx.resolveLiveAetherUpstream()
                                    var next = Fx.withApi(ctx, fxSettings) { it.signInStart(cleanedEmail, password) }
                                    val firstCat = next?.let { fxSignInErrorCategory(it) }
                                    val firstShouldRetry = next == null ||
                                        (next.step == "failed" && (firstCat == FxSignInErrorCategory.DNS_BLOCKED || firstCat == FxSignInErrorCategory.NETWORK))
                                    if (firstShouldRetry) {
                                        val firstRaw = next?.let { "${it.errorCode}: ${it.error} ${it.message}".trim() }
                                            ?: Fx.lastApiFailure.orEmpty()
                                        LogRepository.w(
                                            "FirefoxSignIn",
                                            "firefox sign-in attempt #1 failed (vpnUpstream=${liveUpstreamAtStart ?: "none"}): raw=$firstRaw -> retrying once with alternate mode"
                                        )
                                        val retryForceUpstream = liveUpstreamAtStart != null
                                        val retryPreferDot = liveUpstreamAtStart == null
                                        Fx.syncConfigBeforeSignIn(ctx, preferDotOnly = retryPreferDot)
                                        next = Fx.withApi(
                                            ctx = ctx,
                                            fxSettingsOverride = fxSettings,
                                            preferDotOnlyOverride = retryPreferDot,
                                            forceLiveUpstream = retryForceUpstream
                                        ) { it.signInStart(cleanedEmail, password) }
                                    }
                                    busy = false
                                    when {
                                        next == null -> {
                                            val raw = Fx.lastApiFailure.orEmpty()
                                            LogRepository.w("FirefoxSignIn", "firefox sign-in failed: category=CORE_UNAVAILABLE raw=$raw")
                                            err = if (app.novavpn.core.firefox.isFxDnsError(raw)) {
                                                ctx.getString(R.string.fx_e_dns_blocked)
                                            } else {
                                                ctx.getString(R.string.fx_e_failed)
                                            }
                                            browserOffered = true
                                        }
                                        next.step == "done" -> {
                                            flow = null
                                            email = ""
                                            password = ""
                                            answer = ""
                                            answeredUpdated = null
                                            addMore = false
                                            accountsExpanded = true
                                            notice = ctx.getString(R.string.fx_account_added)
                                            load(syncBackupAfter = true)
                                        }
                                        next.step == "failed" -> {
                                            val existing = Fx.withApi(ctx, fxSettings) { core ->
                                                core.accountList()?.accounts?.any { it.email.trim().equals(cleanedEmail, ignoreCase = true) }
                                            } ?: false
                                            if (existing) {
                                                flow = null
                                                email = ""
                                                password = ""
                                                answer = ""
                                                answeredUpdated = null
                                                addMore = false
                                                accountsExpanded = true
                                                notice = ctx.getString(R.string.fx_account_added)
                                                load(syncBackupAfter = true)
                                            } else {
                                                val category = fxSignInErrorCategory(next)
                                                LogRepository.w(
                                                    "FirefoxSignIn",
                                                    "firefox sign-in failed: category=$category errorCode=${next.errorCode.ifBlank { "none" }} raw=${next.error.ifBlank { next.message }}"
                                                )
                                                err = fxSignInErrorText(ctx, next)
                                                browserOffered = fxBrowserMayHelp(next)
                                                if (category == FxSignInErrorCategory.INCORRECT_PASSWORD) {
                                                    password = ""
                                                }
                                                flow = null
                                            }
                                        }
                                        next.step == "cancelled" -> flow = null
                                        else -> flow = next
                                    }
                                }
                            },
                            onOpenBrowserSignIn = { browserOpen = true }
                        )
                    }

                    GlassDivider()
                    FxLinks()
                }
            }
        }

        // Accordion 3: «تنظیمات اتصال» (Connection settings)
        item(key = "fx_acc_section_connection") {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxAccordionCard(
                    title = stringResource(R.string.fx_acc_section_connection),
                    icon = GlassIcons.Sliders,
                    expanded = connectionExpanded,
                    onToggle = { connectionExpanded = !connectionExpanded },
                    testTag = "fx_acc_section_connection"
                ) {
                    FxServerSettingsCard(fxSettings = fxSettings, onUpdate = onUpdateFxSettings)
                    if (isFirefoxActive) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_apply_reconnect),
                            icon = GlassIcons.Refresh,
                            prominent = true,
                            onClick = { onApplyAndReconnect(fxSettings) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("fx_account_apply_reconnect_button")
                        )
                    }
                }
            }
        }

        // Accordion 4: «مصرف و هشدار» (Usage & alerts)
        item(key = "fx_acc_section_usage_alert") {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxAccordionCard(
                    title = stringResource(R.string.fx_acc_section_usage_alert),
                    icon = GlassIcons.Bell,
                    expanded = usageExpanded,
                    onToggle = { usageExpanded = !usageExpanded },
                    testTag = "fx_acc_section_usage_alert"
                ) {
                    FxUsageCard(
                        list = accounts.orEmpty(),
                        refreshKey = usageRefreshNonce
                    )
                    FxAlertCard(
                        currentAlertPercent = fxSettings.alertPercent,
                        onPercentChanged = { pct ->
                            onUpdateFxSettings { it.copy(alertPercent = pct) }
                            notice = ctx.getString(R.string.fx_saved)
                        }
                    )
                }
            }
        }

        // Accordion 5: «پشتیبان‌گیری» (Backup)
        item(key = "fx_acc_section_backup") {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxAccordionCard(
                    title = stringResource(R.string.fx_acc_section_backup),
                    icon = GlassIcons.Archive,
                    expanded = backupExpanded,
                    onToggle = { backupExpanded = !backupExpanded },
                    testTag = "fx_acc_section_backup"
                ) {
                    Text(
                        text = stringResource(R.string.fx_backup_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_backup_save),
                            icon = GlassIcons.Archive,
                            enabled = !accounts.isNullOrEmpty() && !exportBusy && !importBusy,
                            onClick = { exportAskPassword = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("fx_backup_save_button")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_backup_restore),
                            icon = GlassIcons.Download,
                            enabled = !exportBusy && !importBusy,
                            onClick = { openBackupDoc.launch(arrayOf("*/*")) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("fx_backup_restore_button")
                        )
                    }
                }
            }
        }

        // Footer: Mozilla non-affiliation notice
        item(key = "fx_acc_mozilla_notice") {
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
                        text = stringResource(R.string.fx_credit_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.fx_credit_text),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    UrlButton("Mozilla", "mozilla.org") { uriHandler.openUri(MOZILLA_URL) }
                }
            }
        }
    }

    FxBackupDialogs(
        askRemoveTarget = askRemove,
        exportAskPassword = exportAskPassword,
        importAskPassword = importAskPassword,
        importWrongPass = importWrongPass,
        importPeek = importPeek,
        onDismissRemove = { askRemove = null },
        onConfirmRemove = { target ->
            askRemove = null
            workingId = target.id
            noticeAction = null
            scope.launch {
                val removed = Fx.withApi(ctx, fxSettings) { it.removeAccount(target.id) } ?: false
                workingId = null
                if (removed) {
                    FxUsage.removeAccount(ctx, target.id)
                    Fx.refresh(ctx)
                    if (Fx.accountCount(ctx) == 0) {
                        FxAutoBackup.clear(ctx)
                    } else {
                        saveAutoBackup()
                    }
                    load()
                } else {
                    notice = ctx.getString(R.string.fx_e_action_failed)
                }
            }
        },
        onDismissExport = { exportAskPassword = false },
        onConfirmExport = { pw1, filename ->
            exportAskPassword = false
            exportPassword = pw1
            createBackupDoc.launch(filename)
        },
        onDismissImportPassword = {
            importAskPassword = false
            importBlob = null
        },
        onClearImportWrongPass = { importWrongPass = false },
        onUnlockImport = { pw ->
            val blob = importBlob ?: return@FxBackupDialogs
            scope.launch {
                val zip = withContext(Dispatchers.Default) { FxBackupCrypto.decrypt(blob, pw) }
                if (zip == null) {
                    importWrongPass = true
                } else {
                    importAskPassword = false
                    importBlob = null
                    inspectZipAndPrompt(zip)
                }
            }
        },
        onDismissImportPeek = { importPeek = null },
        onConfirmImportZip = { zip ->
            importPeek = null
            importBusy = true
            scope.launch {
                val done = Fx.withApi(ctx, fxSettings) { it.backupImport(zip) }
                importBusy = false
                if (done != null && done.ok) {
                    notice = ctx.getString(R.string.fx_backup_imported, done.added, done.updated)
                    accountsExpanded = true
                    load(syncBackupAfter = true)
                } else {
                    notice = done?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_backup_failed)
                }
            }
        }
    )
}

@Composable
private fun FxAccordionCard(
    title: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    testTag: String,
    badgeText: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
        elevated = expanded
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("${testTag}_header"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = look.accent,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    if (!badgeText.isNullOrBlank()) {
                        GlassBadge(text = badgeText, color = look.accent)
                    }
                }
                Icon(
                    imageVector = if (expanded) GlassIcons.Up else GlassIcons.Down,
                    contentDescription = null,
                    tint = look.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content
                )
            }
        }
    }
}
