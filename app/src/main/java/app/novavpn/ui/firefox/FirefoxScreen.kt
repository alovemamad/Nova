package app.novavpn.ui.firefox

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxBackupCrypto
import app.novavpn.core.firefox.FxSignIn
import app.novavpn.core.firefox.fxSignInErrorText
import app.novavpn.core.firefox.pollSignIn
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatSpeedRate
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FirefoxScreen(
    status: VpnRuntimeStatus,
    fxSettings: FirefoxSettings,
    onUpdateFxSettings: ((FirefoxSettings) -> FirefoxSettings) -> Unit,
    onToggleConnect: () -> Unit,
    onApplyAndReconnect: (FirefoxSettings) -> Unit,
    onDismissError: () -> Unit,
    onBack: () -> Unit,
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

    var exportAskPassword by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf<String?>(null) }
    var exportBusy by remember { mutableStateOf(false) }
    var importBlob by remember { mutableStateOf<ByteArray?>(null) }
    var importAskPassword by remember { mutableStateOf(false) }
    var importWrongPass by remember { mutableStateOf(false) }
    var importPeek by remember { mutableStateOf<Pair<ByteArray, List<FirefoxCore.BackupAccount>>?>(null) }
    var importBusy by remember { mutableStateOf(false) }

    fun load() {
        scope.launch {
            val res = Fx.withApi(ctx, fxSettings) { it.accountList() }
            if (res != null) {
                list = res.accounts
                thresholdPct = res.thresholdPercent.toFloat().coerceIn(50f, 100f)
            } else {
                list = emptyList()
            }
            Fx.refresh(ctx)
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
            onStep = { next -> flow = next },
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
        }
    }

    LaunchedEffect(flow?.step) {
        val f = flow ?: return@LaunchedEffect
        when (f.step) {
            "done" -> {
                flow = null; email = ""; password = ""; answer = ""; addMore = false; load()
            }
            "failed" -> {
                err = fxSignInErrorText(ctx, f); browserOffered = fxBrowserMayHelp(f); flow = null; answer = ""
            }
            "cancelled" -> {
                flow = null; answer = ""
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
                    importBlob = bytes; importWrongPass = false; importAskPassword = true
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
                browserOpen = false; email = ""; password = ""; answer = ""
                flow = null; err = null; browserOffered = false; addMore = false; load()
            }
        )
        return
    }

    BackHandler { onBack() }

    val accounts = list
    val showSignInForm = accounts != null && (accounts.isEmpty() || addMore || flow != null)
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
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    GlassCircleButton(
                        icon = GlassIcons.PersonCircle,
                        contentDescription = stringResource(R.string.fx_vpn_title),
                        onClick = { load() },
                        tint = look.accent,
                        modifier = Modifier.testTag("fx_refresh_accounts_header_button")
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.fx_vpn_title),
                            style = MaterialTheme.typography.headlineMedium,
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
            }
        }

        // Hero Firefox VPN Connection Card
        item {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxHeroConnectionCard(
                    status = status,
                    fxSettings = fxSettings,
                    isFirefoxActive = isFirefoxActive,
                    onToggleConnect = onToggleConnect,
                    onApplyAndReconnect = { onApplyAndReconnect(fxSettings) },
                    onDismissError = onDismissError
                )
            }
        }

        if (accounts == null) {
            item {
                GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(color = look.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.fx_loading), style = MaterialTheme.typography.bodyMedium, color = look.textPrimary)
                    }
                }
            }
        }

        if (!notice.isNullOrBlank()) {
            item {
                GlassCard(
                    modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth(),
                    tintOverride = look.accent.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(notice.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = look.textPrimary, modifier = Modifier.weight(1f))
                        TextButton(onClick = { notice = null }) { Text(stringResource(R.string.common_dismiss)) }
                    }
                }
            }
        }

        if (accounts != null && accounts.isEmpty() && flow == null) {
            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxNoAccountCard(onOpenAccount = null)
                }
            }
        }

        item {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxServerSettingsCard(fxSettings = fxSettings, onUpdate = onUpdateFxSettings)
            }
        }

        item {
            Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                FxLocationsSection(
                    fxSettings = fxSettings,
                    isFirefoxActive = isFirefoxActive,
                    onUpdate = onUpdateFxSettings,
                    onApplyAndReconnect = onApplyAndReconnect
                )
            }
        }

        if (!accounts.isNullOrEmpty()) {
            itemsIndexed(accounts, key = { _, a -> a.id }) { index, account ->
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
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
                                    if (op?.ok != true) load() else notice = ctx.getString(R.string.fx_saved)
                                }
                            }
                        },
                        onMoveDown = {
                            if (index < accounts.size - 1) {
                                val reordered = accounts.toMutableList().apply { add(index + 1, removeAt(index)) }
                                list = reordered
                                scope.launch {
                                    val op = Fx.withApi(ctx, fxSettings) { it.setAccountOrder(reordered.map { a -> a.id }) }
                                    if (op?.ok != true) load() else notice = ctx.getString(R.string.fx_saved)
                                }
                            }
                        },
                        onToggleEnabled = { enabled ->
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx, fxSettings) { it.setAccountEnabled(account.id, enabled) }
                                workingId = null
                                if (op?.ok == true) load() else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onRefresh = {
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx, fxSettings) { it.refreshAccount(account.id) }
                                workingId = null
                                if (op?.ok == true) load() else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onActivate = {
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx, fxSettings) { it.activateAccount(account.id) }
                                workingId = null
                                if (op?.ok == true) load() else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onSignInAgain = {
                            busy = true; err = null; browserOffered = false
                            scope.launch {
                                val next = Fx.withApi(ctx, fxSettings) { it.signInAgain(account.id) }
                                busy = false
                                when {
                                    next == null -> err = ctx.getString(R.string.fx_e_failed)
                                    next.errorCode == "need_password" -> {
                                        email = account.email; password = ""; addMore = true
                                        err = ctx.getString(R.string.fx_e_no_password)
                                    }
                                    next.step == "done" -> load()
                                    next.step == "failed" -> {
                                        err = fxSignInErrorText(ctx, next); browserOffered = fxBrowserMayHelp(next)
                                    }
                                    next.step == "cancelled" -> flow = null
                                    else -> { email = account.email; flow = next }
                                }
                            }
                        },
                        onRemove = { askRemove = account }
                    )
                }
            }

            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxUsageCard(list = accounts)
                }
            }

            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxAlertCard(
                        currentAlertPercent = fxSettings.alertPercent,
                        onPercentChanged = { pct ->
                            onUpdateFxSettings { it.copy(alertPercent = pct) }
                            notice = ctx.getString(R.string.fx_saved)
                        }
                    )
                }
            }

            if (accounts.size > 1) {
                item {
                    GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.fx_threshold_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = look.accent)
                            Text(fmtDigits(stringResource(R.string.fx_threshold_value, thresholdPct.toInt())), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = look.textPrimary)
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
                            Text(stringResource(R.string.fx_threshold_note), style = MaterialTheme.typography.bodySmall, color = look.textMuted)
                        }
                    }
                }
            }

            if (!addMore && flow == null) {
                item {
                    Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_add_another),
                            icon = GlassIcons.Plus,
                            prominent = true,
                            onClick = { err = null; browserOffered = false; addMore = true },
                            modifier = Modifier.fillMaxWidth().testTag("fx_add_another_button")
                        )
                    }
                }
            }
        }

        if (showSignInForm) {
            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    val activeFlow = flow
                    if (activeFlow != null) {
                        FxStepCard(
                            flow = activeFlow,
                            answer = answer,
                            busy = busy,
                            errorText = err,
                            onAnswerChange = { answer = it; err = null },
                            onSubmit = {
                                if (answer.isBlank()) return@FxStepCard
                                busy = true; err = null
                                scope.launch {
                                    val next = Fx.withApi(ctx, fxSettings) { it.signInAnswer(activeFlow.id, answer.trim()) }
                                    busy = false; answer = ""
                                    if (next == null) err = ctx.getString(R.string.fx_e_failed) else flow = next
                                }
                            },
                            onCancel = {
                                scope.launch { Fx.withApi(ctx, fxSettings) { it.signInCancel(activeFlow.id) } }
                                flow = null; answer = ""; err = null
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
                            showExtraLinks = addMore && !accounts.isNullOrEmpty(),
                            hasNoAccounts = accounts.isNullOrEmpty(),
                            onEmailChange = { email = it; err = null },
                            onPasswordChange = { password = it; err = null },
                            onCancelAddMore = { addMore = false; err = null; browserOffered = false },
                            onSubmitSignIn = {
                                busy = true; err = null; browserOffered = false
                                scope.launch {
                                    val next = Fx.withApi(ctx, fxSettings) { it.signInStart(email.trim(), password) }
                                    busy = false
                                    when {
                                        next == null -> { err = ctx.getString(R.string.fx_e_failed); browserOffered = true }
                                        next.step == "done" -> { flow = null; email = ""; password = ""; answer = ""; addMore = false; load() }
                                        next.step == "failed" -> { err = fxSignInErrorText(ctx, next); browserOffered = fxBrowserMayHelp(next); flow = null }
                                        next.step == "cancelled" -> flow = null
                                        else -> flow = next
                                    }
                                }
                            },
                            onOpenBrowserSignIn = { browserOpen = true }
                        )
                    }
                }
            }
        }

        item {
            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.fx_backup_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = look.accent)
                    Text(stringResource(R.string.fx_backup_note), style = MaterialTheme.typography.bodySmall, color = look.textSecondary)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_backup_save),
                            icon = GlassIcons.Archive,
                            enabled = !accounts.isNullOrEmpty() && !exportBusy && !importBusy,
                            onClick = { exportAskPassword = true },
                            modifier = Modifier.weight(1f).testTag("fx_backup_save_button")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_backup_restore),
                            icon = GlassIcons.Download,
                            enabled = !exportBusy && !importBusy,
                            onClick = { openBackupDoc.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f).testTag("fx_backup_restore_button")
                        )
                    }
                }
            }
        }

        item {
            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.fx_credit_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = look.textPrimary)
                    Text(stringResource(R.string.fx_credit_text), style = MaterialTheme.typography.bodySmall, color = look.textSecondary)
                    UrlButton("Mozilla", "mozilla.org") { uriHandler.openUri(MOZILLA_URL) }
                    Text(stringResource(R.string.fx_core_credit), style = MaterialTheme.typography.labelSmall, color = look.textMuted)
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
            scope.launch {
                Fx.withApi(ctx, fxSettings) { it.removeAccount(target.id) }
                workingId = null
                load()
            }
        },
        onDismissExport = { exportAskPassword = false },
        onConfirmExport = { pw1, filename ->
            exportAskPassword = false
            exportPassword = pw1
            createBackupDoc.launch(filename)
        },
        onDismissImportPassword = { importAskPassword = false; importBlob = null },
        onClearImportWrongPass = { importWrongPass = false },
        onUnlockImport = { pw ->
            val blob = importBlob ?: return@FxBackupDialogs
            scope.launch {
                val zip = withContext(Dispatchers.Default) { FxBackupCrypto.decrypt(blob, pw) }
                if (zip == null) importWrongPass = true
                else {
                    importAskPassword = false; importBlob = null; inspectZipAndPrompt(zip)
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
                    load()
                } else {
                    notice = done?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_backup_failed)
                }
            }
        }
    )
}

@Composable
private fun FxHeroConnectionCard(
    status: VpnRuntimeStatus,
    fxSettings: FirefoxSettings,
    isFirefoxActive: Boolean,
    onToggleConnect: () -> Unit,
    onApplyAndReconnect: () -> Unit,
    onDismissError: () -> Unit
) {
    val look = LocalGlassLook.current
    val stateLabel = when {
        status.isFirefoxSession && status.state == VpnState.CONNECTED -> stringResource(R.string.status_connected)
        status.isFirefoxSession && (status.state == VpnState.CONNECTING || status.state == VpnState.RECONNECTING || status.state == VpnState.RECOVERING) ->
            status.smartProbeStatus?.takeIf { it.isNotBlank() } ?: stringResource(R.string.fx_stage_mozilla)
        else -> stringResource(R.string.status_disconnected)
    }
    val stateColor = when {
        status.isFirefoxSession && status.state == VpnState.CONNECTED -> look.success
        status.isFirefoxSession && (status.state == VpnState.CONNECTING || status.state == VpnState.RECONNECTING) -> look.warning
        status.isFirefoxSession && status.state == VpnState.ERROR -> look.danger
        else -> look.textMuted
    }

    GlassCard(
        modifier = Modifier.fillMaxWidth().testTag("fx_connect_card"),
        elevated = isFirefoxActive,
        tintOverride = if (isFirefoxActive) look.accent.copy(alpha = 0.14f) else null
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.fx_vpn_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Text(
                        text = if (fxSettings.viaAether) "Aether → Firefox" else "Firefox Direct",
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                }
                GlassBadge(text = stateLabel, color = stateColor)
            }

            if (status.isFirefoxSession && status.state == VpnState.CONNECTED) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val countryLabel = status.exitCountryCode?.takeIf { it.isNotBlank() }?.let {
                        "${countryCodeToFlag(it)} ${status.exitCountry ?: it}"
                    } ?: stringResource(R.string.home_exit_ip_unknown)
                    Text(text = countryLabel, style = MaterialTheme.typography.bodyMedium, color = look.textPrimary)
                    Text(
                        text = fmtDigits("↓ ${formatSpeedRate(status.downSpeedBps)}  ↑ ${formatSpeedRate(status.upSpeedBps)}"),
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.accent
                    )
                }
            }

            if (!status.lastError.isNullOrBlank() && (status.isFirefoxSession || status.state == VpnState.ERROR)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = status.lastError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.danger,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissError) { Text(stringResource(R.string.home_dismiss)) }
                }
            }

            GlassCapsuleButton(
                text = stringResource(if (isFirefoxActive) R.string.fx_disconnect else R.string.fx_connect),
                icon = if (isFirefoxActive) GlassIcons.Stop else GlassIcons.Bolt,
                prominent = true,
                tint = if (isFirefoxActive) look.danger else look.accent,
                onClick = onToggleConnect,
                modifier = Modifier.fillMaxWidth().testTag("fx_connect_button")
            )

            if (isFirefoxActive) {
                GlassCapsuleButton(
                    text = stringResource(R.string.fx_apply_reconnect),
                    icon = GlassIcons.Refresh,
                    onClick = onApplyAndReconnect,
                    modifier = Modifier.fillMaxWidth().testTag("fx_hero_apply_reconnect_button")
                )
            }
        }
    }
}
