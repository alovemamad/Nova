package app.novavpn.ui.firefox

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxBackupCrypto
import app.novavpn.core.firefox.FxSignIn
import app.novavpn.core.firefox.fxSignInErrorText
import app.novavpn.core.firefox.pollSignIn
import app.novavpn.data.log.LogRepository
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FirefoxAccountScreen(
    isVpnIdle: Boolean,
    fxAlertPercent: Int,
    onAlertPercentChanged: (Int) -> Unit,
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

    // Backup state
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
            val res = Fx.withApi(ctx) { it.accountList() }
            if (res != null) {
                list = res.accounts
                thresholdPct = res.thresholdPercent.toFloat().coerceIn(50f, 100f)
            } else {
                list = emptyList()
            }
            Fx.refresh(ctx)
        }
    }

    LaunchedEffect(Unit) {
        load()
    }

    val currentVpnIdle by rememberUpdatedState(isVpnIdle)
    val currentFlow by rememberUpdatedState(flow)
    DisposableEffect(Unit) {
        onDispose {
            if (currentVpnIdle && currentFlow == null) {
                Fx.releaseManagement()
            }
        }
    }

    // Continuous 1-second polling while the sign-in flow is working or waiting on email link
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
                flow = next
            },
            onTransition = { from, to ->
                LogRepository.i("FirefoxSignIn", "firefox sign-in: $from -> $to")
            },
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
            val res = Fx.withApi(ctx) { core ->
                val pair = core.signInGetWithDiag(f.id)
                diag = pair.second
                pair.first
            }
            if (res == null) {
                lastPollFailure = diag ?: Fx.lastApiFailure ?: "Fx.withApi returned null"
            }
            res
        }
        if (result.timedOutOrUnreachable && flow?.shouldPoll == true) {
            LogRepository.w("FirefoxSignIn", "firefox sign-in: ${f.step} -> timed_out")
            err = ctx.getString(R.string.fx_e_timed_out)
            flow = null
            answer = ""
        }
    }

    // Handle terminal sign-in step transitions
    LaunchedEffect(flow?.step) {
        val f = flow ?: return@LaunchedEffect
        when (f.step) {
            "done" -> {
                flow = null
                email = ""
                password = ""
                answer = ""
                addMore = false
                load()
            }
            "failed" -> {
                err = fxSignInErrorText(ctx, f)
                browserOffered = fxBrowserMayHelp(f)
                flow = null
                answer = ""
            }
            "cancelled" -> {
                flow = null
                answer = ""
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
            val rawZip = Fx.withApi(ctx) { it.backupExport() }
            val written = if (rawZip != null) {
                val payload = withContext(Dispatchers.Default) {
                    if (pw.isNullOrEmpty()) rawZip else FxBackupCrypto.encrypt(rawZip, pw)
                }
                withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(payload)
                        } != null
                    }.getOrDefault(false)
                }
            } else {
                false
            }
            exportBusy = false
            notice = ctx.getString(if (written) R.string.fx_backup_saved else R.string.fx_backup_failed)
        }
    }

    fun inspectZipAndPrompt(zip: ByteArray) {
        importBusy = true
        notice = null
        scope.launch {
            val peek = Fx.withApi(ctx) { it.backupInspect(zip) }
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
                runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
            }
            importBusy = false
            if (bytes == null) {
                notice = ctx.getString(R.string.fx_backup_read_failed)
                return@launch
            }
            when {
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
                load()
            }
        )
        return
    }

    BackHandler {
        onBack()
    }

    val accounts = list
    val showSignInForm = accounts != null && (accounts.isEmpty() || addMore || flow != null)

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
        // Header
        item {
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
                        icon = GlassIcons.PersonCircle,
                        contentDescription = stringResource(R.string.fx_account_title),
                        onClick = { load() },
                        tint = look.accent,
                        modifier = Modifier.testTag("fx_refresh_accounts_header_button")
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.fx_account_title),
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

        // Loading indicator
        if (accounts == null) {
            item {
                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = look.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.fx_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textPrimary
                        )
                    }
                }
            }
        }

        // Status notice banner
        if (!notice.isNullOrBlank()) {
            item {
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
                        TextButton(onClick = { notice = null }) {
                            Text(stringResource(R.string.common_dismiss))
                        }
                    }
                }
            }
        }

        // No accounts card when list is empty
        if (accounts != null && accounts.isEmpty() && flow == null) {
            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxNoAccountCard(onOpenAccount = null)
                }
            }
        }

        // Signed-in accounts list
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
                                val reordered = accounts.toMutableList()
                                val item = reordered.removeAt(index)
                                reordered.add(index - 1, item)
                                list = reordered
                                scope.launch {
                                    val op = Fx.withApi(ctx) { it.setAccountOrder(reordered.map { a -> a.id }) }
                                    if (op?.ok != true) load()
                                    else notice = ctx.getString(R.string.fx_saved)
                                }
                            }
                        },
                        onMoveDown = {
                            if (index < accounts.size - 1) {
                                val reordered = accounts.toMutableList()
                                val item = reordered.removeAt(index)
                                reordered.add(index + 1, item)
                                list = reordered
                                scope.launch {
                                    val op = Fx.withApi(ctx) { it.setAccountOrder(reordered.map { a -> a.id }) }
                                    if (op?.ok != true) load()
                                    else notice = ctx.getString(R.string.fx_saved)
                                }
                            }
                        },
                        onToggleEnabled = { enabled ->
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx) { it.setAccountEnabled(account.id, enabled) }
                                workingId = null
                                if (op?.ok == true) load()
                                else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onRefresh = {
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx) { it.refreshAccount(account.id) }
                                workingId = null
                                if (op?.ok == true) load()
                                else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onActivate = {
                            workingId = account.id
                            scope.launch {
                                val op = Fx.withApi(ctx) { it.activateAccount(account.id) }
                                workingId = null
                                if (op?.ok == true) load()
                                else notice = op?.error?.ifBlank { null } ?: ctx.getString(R.string.fx_e_failed)
                            }
                        },
                        onSignInAgain = {
                            busy = true
                            err = null
                            browserOffered = false
                            scope.launch {
                                val next = Fx.withApi(ctx) { it.signInAgain(account.id) }
                                busy = false
                                when {
                                    next == null -> {
                                        LogRepository.w(
                                            "FirefoxSignIn",
                                            "firefox sign-in: reauth -> null (${Fx.lastApiFailure ?: "unknown"})"
                                        )
                                        err = ctx.getString(R.string.fx_e_failed)
                                    }
                                    next.errorCode == "need_password" -> {
                                        LogRepository.i("FirefoxSignIn", "firefox sign-in: reauth -> need_password")
                                        email = account.email
                                        password = ""
                                        addMore = true
                                        err = ctx.getString(R.string.fx_e_no_password)
                                    }
                                    next.step == "done" -> {
                                        LogRepository.i("FirefoxSignIn", "firefox sign-in: reauth -> done")
                                        load()
                                    }
                                    next.step == "failed" -> {
                                        LogRepository.w(
                                            "FirefoxSignIn",
                                            "firefox sign-in: reauth -> failed (${next.errorCode.ifBlank { next.error }})"
                                        )
                                        err = fxSignInErrorText(ctx, next)
                                        browserOffered = fxBrowserMayHelp(next)
                                    }
                                    next.step == "cancelled" -> {
                                        LogRepository.i("FirefoxSignIn", "firefox sign-in: reauth -> cancelled")
                                        flow = null
                                    }
                                    else -> {
                                        LogRepository.i("FirefoxSignIn", "firefox sign-in: reauth -> ${next.step}")
                                        email = account.email
                                        flow = next
                                    }
                                }
                            }
                        },
                        onRemove = { askRemove = account }
                    )
                }
            }

            // Daily usage & alert threshold cards
            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxUsageCard(list = accounts)
                }
            }

            item {
                Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    FxAlertCard(
                        currentAlertPercent = fxAlertPercent,
                        onPercentChanged = { pct ->
                            onAlertPercentChanged(pct)
                            notice = ctx.getString(R.string.fx_saved)
                        }
                    )
                }
            }

            // Auto-switch threshold slider when more than 1 account exists
            if (accounts.size > 1) {
                item {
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
                                text = stringResource(R.string.fx_threshold_title),
                                style = MaterialTheme.typography.titleMedium,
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
                                        val op = Fx.withApi(ctx) { it.setSwitchThreshold(value) }
                                        if (op?.ok == true) {
                                            notice = ctx.getString(R.string.fx_saved)
                                        }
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
                    }
                }
            }

            // "Add another account" button when form is collapsed
            if (!addMore && flow == null) {
                item {
                    Box(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.fx_add_another),
                            icon = GlassIcons.Plus,
                            prominent = true,
                            onClick = {
                                err = null
                                browserOffered = false
                                addMore = true
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("fx_add_another_button")
                        )
                    }
                }
            }
        }

        // Sign-in flow / form card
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
                                busy = true
                                err = null
                                scope.launch {
                                    val submittedStep = activeFlow.step
                                    val next = Fx.withApi(ctx) { it.signInAnswer(activeFlow.id, answer.trim()) }
                                    busy = false
                                    answer = ""
                                    if (next == null) {
                                        LogRepository.w(
                                            "FirefoxSignIn",
                                            "firefox sign-in: $submittedStep -> null (${Fx.lastApiFailure ?: "unknown"})"
                                        )
                                        err = ctx.getString(R.string.fx_e_failed)
                                    } else {
                                        LogRepository.i("FirefoxSignIn", "firefox sign-in: $submittedStep -> ${next.step}")
                                        flow = next
                                    }
                                }
                            },
                            onCancel = {
                                LogRepository.i("FirefoxSignIn", "firefox sign-in: ${activeFlow.step} -> cancelled")
                                scope.launch {
                                    Fx.withApi(ctx) { it.signInCancel(activeFlow.id) }
                                }
                                flow = null
                                answer = ""
                                err = null
                            }
                        )
                    } else {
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
                                        text = stringResource(R.string.fx_account_add),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = look.textPrimary
                                    )
                                    if (!accounts.isNullOrEmpty() && addMore) {
                                        TextButton(onClick = {
                                            addMore = false
                                            err = null
                                            browserOffered = false
                                        }) {
                                            Text(stringResource(R.string.common_cancel))
                                        }
                                    }
                                }

                                OutlinedTextField(
                                    value = email,
                                    onValueChange = { email = it; err = null },
                                    label = { Text(stringResource(R.string.fx_email)) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = novaOutlinedTextFieldColors(),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("fx_email_input")
                                )

                                OutlinedTextField(
                                    value = password,
                                    onValueChange = { password = it; err = null },
                                    label = { Text(stringResource(R.string.fx_password)) },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = novaOutlinedTextFieldColors(),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("fx_password_input")
                                )

                                Text(
                                    text = stringResource(R.string.fx_password_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textMuted
                                )

                                if (!err.isNullOrBlank()) {
                                    Text(
                                        text = err.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.danger,
                                        modifier = Modifier.testTag("fx_signin_error_text")
                                    )
                                    if (browserOffered) {
                                        Text(
                                            text = stringResource(R.string.fx_browser_offer),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.textSecondary
                                        )
                                    }
                                }

                                GlassCapsuleButton(
                                    text = stringResource(if (busy) R.string.fx_step_working else R.string.fx_signin),
                                    icon = GlassIcons.Lock,
                                    prominent = true,
                                    enabled = !busy && email.isNotBlank() && password.isNotBlank(),
                                    onClick = {
                                        busy = true
                                        err = null
                                        browserOffered = false
                                        scope.launch {
                                            val next = Fx.withApi(ctx) {
                                                it.signInStart(email.trim(), password)
                                            }
                                            busy = false
                                            when {
                                                next == null -> {
                                                    LogRepository.w(
                                                        "FirefoxSignIn",
                                                        "firefox sign-in: start -> null (${Fx.lastApiFailure ?: "unknown"})"
                                                    )
                                                    err = ctx.getString(R.string.fx_e_failed)
                                                    browserOffered = true
                                                }
                                                next.step == "done" -> {
                                                    LogRepository.i("FirefoxSignIn", "firefox sign-in: start -> done")
                                                    flow = null
                                                    email = ""
                                                    password = ""
                                                    answer = ""
                                                    addMore = false
                                                    load()
                                                }
                                                next.step == "failed" -> {
                                                    LogRepository.w(
                                                        "FirefoxSignIn",
                                                        "firefox sign-in: start -> failed (${next.errorCode.ifBlank { next.error }})"
                                                    )
                                                    err = fxSignInErrorText(ctx, next)
                                                    browserOffered = fxBrowserMayHelp(next)
                                                    flow = null
                                                }
                                                next.step == "cancelled" -> {
                                                    LogRepository.i("FirefoxSignIn", "firefox sign-in: start -> cancelled")
                                                    flow = null
                                                }
                                                else -> {
                                                    LogRepository.i("FirefoxSignIn", "firefox sign-in: start -> ${next.step}")
                                                    flow = next
                                                }
                                            }
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("fx_signin_button")
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        thickness = 0.5.dp,
                                        color = look.separator
                                    )
                                    Text(
                                        text = stringResource(R.string.fx_or),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.textMuted
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        thickness = 0.5.dp,
                                        color = look.separator
                                    )
                                }

                                GlassCapsuleButton(
                                    text = stringResource(
                                        if (accounts.isNullOrEmpty()) R.string.fx_browser_signin else R.string.fx_add_browser
                                    ),
                                    icon = GlassIcons.Globe,
                                    prominent = browserOffered,
                                    enabled = !busy,
                                    onClick = { browserOpen = true },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("fx_browser_signin_button")
                                )

                                Text(
                                    text = stringResource(R.string.fx_browser_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textMuted
                                )

                                if (addMore && !accounts.isNullOrEmpty()) {
                                    GlassDivider()
                                    FxLinks()
                                }
                            }
                        }
                    }
                }
            }
        }

        // Backup & Restore Card
        item {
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
                        text = stringResource(R.string.fx_backup_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.accent
                    )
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

        // Mozilla notice & core attribution
        item {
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
                    UrlButton("Mozilla", "mozilla.org") {
                        uriHandler.openUri(MOZILLA_URL)
                    }
                    Text(
                        text = stringResource(R.string.fx_core_credit),
                        style = MaterialTheme.typography.labelSmall,
                        color = look.textMuted
                    )
                }
            }
        }
    }

    // Remove Account confirmation dialog
    askRemove?.let { target ->
        GlassModalDialog(
            onDismissRequest = { askRemove = null },
            title = stringResource(R.string.fx_remove),
            icon = GlassIcons.Trash
        ) {
            Text(
                text = stringResource(R.string.fx_remove_warn, target.email),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textPrimary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = { askRemove = null }
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.fx_remove),
                    tint = look.danger,
                    prominent = true,
                    onClick = {
                        askRemove = null
                        workingId = target.id
                        scope.launch {
                            Fx.withApi(ctx) { it.removeAccount(target.id) }
                            workingId = null
                            load()
                        }
                    },
                    modifier = Modifier.testTag("fx_confirm_remove_button")
                )
            }
        }
    }

    // Export Backup password dialog
    if (exportAskPassword) {
        var pw1 by remember { mutableStateOf("") }
        var pw2 by remember { mutableStateOf("") }
        val pwOk = pw1.isEmpty() || (pw1.length >= 6 && pw1 == pw2)
        GlassModalDialog(
            onDismissRequest = { exportAskPassword = false },
            title = stringResource(R.string.fx_backup_pass_title),
            icon = GlassIcons.Lock
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.fx_backup_pass_rule),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
                OutlinedTextField(
                    value = pw1,
                    onValueChange = { pw1 = it },
                    label = { Text(stringResource(R.string.fx_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pw2,
                    onValueChange = { pw2 = it },
                    label = { Text(stringResource(R.string.fx_backup_pass2)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (pw1.isEmpty()) {
                    Text(
                        text = stringResource(R.string.fx_backup_nopass_warn),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.warning
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        onClick = { exportAskPassword = false }
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_ok),
                        prominent = true,
                        enabled = pwOk,
                        onClick = {
                            exportAskPassword = false
                            exportPassword = pw1
                            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                            val ext = if (pw1.isEmpty()) "zip" else "8vbk"
                            createBackupDoc.launch("Nova-FX-accounts-$day.$ext")
                        }
                    )
                }
            }
        }
    }

    // Unlock Encrypted Backup dialog
    if (importAskPassword) {
        var pw by remember { mutableStateOf("") }
        GlassModalDialog(
            onDismissRequest = {
                importAskPassword = false
                importBlob = null
            },
            title = stringResource(R.string.fx_backup_locked_title),
            icon = GlassIcons.Lock
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.fx_backup_locked_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
                OutlinedTextField(
                    value = pw,
                    onValueChange = { pw = it; importWrongPass = false },
                    label = { Text(stringResource(R.string.fx_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (importWrongPass) {
                    Text(
                        text = stringResource(R.string.fx_backup_wrong),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.danger
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        onClick = {
                            importAskPassword = false
                            importBlob = null
                        }
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_ok),
                        prominent = true,
                        enabled = pw.isNotEmpty(),
                        onClick = {
                            val blob = importBlob ?: return@GlassCapsuleButton
                            scope.launch {
                                val zip = withContext(Dispatchers.Default) {
                                    FxBackupCrypto.decrypt(blob, pw)
                                }
                                if (zip == null) {
                                    importWrongPass = true
                                } else {
                                    importAskPassword = false
                                    importBlob = null
                                    inspectZipAndPrompt(zip)
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    // Confirm Backup Import dialog
    importPeek?.let { (zip, previewAccounts) ->
        GlassModalDialog(
            onDismissRequest = { importPeek = null },
            title = stringResource(R.string.fx_backup_import_title),
            icon = GlassIcons.Download
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = fmtDigits(stringResource(R.string.fx_backup_import_text, previewAccounts.size)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = look.textPrimary
                )
                previewAccounts.forEach { a ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(look.fill2)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = a.email,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = look.textPrimary
                        )
                        Text(
                            text = stringResource(if (a.exists) R.string.fx_backup_update else R.string.fx_backup_new),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textMuted
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        onClick = { importPeek = null }
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.fx_backup_import_confirm),
                        prominent = true,
                        onClick = {
                            importPeek = null
                            importBusy = true
                            scope.launch {
                                val done = Fx.withApi(ctx) { it.backupImport(zip) }
                                importBusy = false
                                if (done != null && done.ok) {
                                    notice = ctx.getString(
                                        R.string.fx_backup_imported,
                                        done.added,
                                        done.updated
                                    )
                                    load()
                                } else {
                                    notice = done?.error?.ifBlank { null }
                                        ?: ctx.getString(R.string.fx_backup_failed)
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun FxAccountItem(
    account: FxAccountInfo,
    index: Int,
    total: Int,
    working: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onActivate: () -> Unit,
    onSignInAgain: () -> Unit,
    onRemove: () -> Unit
) {
    val look = LocalGlassLook.current
    val pct = account.usedPercent.toInt().coerceIn(0, 100)
    val quota = account.quotaText()
    val statusBadgeText = when {
        account.active -> stringResource(R.string.fx_status_active)
        !account.enabled -> stringResource(R.string.fx_status_disabled)
        account.needsSignIn -> stringResource(R.string.fx_status_signin)
        else -> stringResource(R.string.fx_status_ready)
    }
    val statusBadgeColor = when {
        account.active -> look.accent
        account.needsSignIn -> look.danger
        !account.enabled -> look.textMuted
        else -> look.success
    }

    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("fx_account_card_${account.id}"),
        elevated = account.active,
        tintOverride = if (account.active) look.accent.copy(alpha = 0.14f) else null
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = account.email,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (total > 1) {
                            GlassBadge(
                                text = fmtDigits(stringResource(R.string.fx_priority, index + 1)),
                                color = look.secondaryAccent
                            )
                        }
                        GlassBadge(
                            text = statusBadgeText,
                            color = statusBadgeColor
                        )
                    }
                }
                if (total > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassCircleButton(
                            icon = GlassIcons.Up,
                            contentDescription = "Move up",
                            size = 40.dp,
                            onClick = onMoveUp,
                            modifier = Modifier.alpha(if (index > 0) 1f else 0.35f)
                        )
                        GlassCircleButton(
                            icon = GlassIcons.Down,
                            contentDescription = "Move down",
                            size = 40.dp,
                            onClick = onMoveDown,
                            modifier = Modifier.alpha(if (index < total - 1) 1f else 0.35f)
                        )
                    }
                }
            }

            if (quota.isNotBlank() || !account.unlimited) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!account.unlimited) {
                        LinearProgressIndicator(
                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                            color = if (pct >= 90) look.danger else look.accent,
                            trackColor = look.fill2,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = fmtDigits(stringResource(R.string.fx_used, pct)),
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textMuted
                        )
                        if (quota.isNotBlank()) {
                            Text(
                                text = fmtDigits(quota),
                                style = MaterialTheme.typography.labelSmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
            }

            if (account.reason.isNotBlank() && account.needsSignIn) {
                Text(
                    text = account.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.danger
                )
            }

            GlassSwitchRow(
                title = stringResource(if (account.enabled) R.string.fx_account_on else R.string.fx_account_off),
                checked = account.enabled,
                onCheckedChange = { if (!working) onToggleEnabled(it) }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassCapsuleButton(
                    text = stringResource(if (working) R.string.fx_working else R.string.fx_refresh_data),
                    icon = GlassIcons.Refresh,
                    enabled = !working,
                    onClick = onRefresh,
                    modifier = Modifier.weight(1f)
                )

                if (Fx.sessionRunning && account.enabled && !account.active && !account.needsSignIn) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.fx_use_now),
                        icon = GlassIcons.Bolt,
                        prominent = true,
                        enabled = !working,
                        onClick = onActivate
                    )
                } else if (account.needsSignIn) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.fx_signin_again),
                        icon = GlassIcons.Lock,
                        prominent = true,
                        enabled = !working,
                        onClick = onSignInAgain
                    )
                }

                GlassCircleButton(
                    icon = GlassIcons.Trash,
                    contentDescription = stringResource(R.string.fx_remove),
                    size = 44.dp,
                    tint = look.danger,
                    onClick = { if (!working) onRemove() }
                )
            }
        }
    }
}

@Composable
private fun FxStepCard(
    flow: FxSignIn,
    answer: String,
    busy: Boolean,
    errorText: String? = null,
    onAnswerChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit
) {
    val look = LocalGlassLook.current
    val stepPrompt = when (flow.step) {
        "need_email_code" -> stringResource(R.string.fx_step_email_code)
        "need_totp" -> stringResource(R.string.fx_step_totp)
        "need_unblock_code" -> stringResource(R.string.fx_step_unblock)
        "need_captcha" -> stringResource(R.string.fx_step_captcha)
        "need_email_link" -> stringResource(R.string.fx_step_link)
        else -> stringResource(R.string.fx_step_working)
    }

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stepPrompt,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.textPrimary
            )

            if (flow.message.isNotBlank()) {
                Text(
                    text = flow.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }

            val shownErr = errorText?.takeIf { it.isNotBlank() } ?: flow.error.takeIf { it.isNotBlank() }
            if (shownErr != null) {
                Text(
                    text = shownErr,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.danger,
                    modifier = Modifier.testTag("fx_step_error_text")
                )
            }

            if (flow.step == "need_email_link") {
                Text(
                    text = stringResource(R.string.fx_step_link_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = look.accent, strokeWidth = 2.dp)
                }
            } else if (flow.step == "working") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = look.accent, strokeWidth = 2.dp)
                }
            } else {
                if (flow.step == "need_captcha" && flow.captcha.isNotBlank()) {
                    val bmp = remember(flow.captcha) {
                        runCatching {
                            val clean = flow.captcha.substringAfter("base64,", flow.captcha).trim()
                            val bytes = Base64.decode(clean, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }.getOrNull()
                    }
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = "Captcha",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(110.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White)
                                .padding(4.dp)
                        )
                    }
                }

                val isNumericStep = flow.step == "need_email_code" ||
                    flow.step == "need_unblock_code" ||
                    flow.step == "need_totp"
                OutlinedTextField(
                    value = answer,
                    onValueChange = onAnswerChange,
                    label = { Text(stringResource(R.string.fx_code)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (isNumericStep) KeyboardType.Number else KeyboardType.Text
                    ),
                    shape = RoundedCornerShape(14.dp),
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fx_step_code_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        onClick = onCancel,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fx_step_cancel_button")
                    )
                    GlassCapsuleButton(
                        text = stringResource(if (busy) R.string.fx_step_working else R.string.fx_send),
                        prominent = true,
                        enabled = !busy && answer.isNotBlank(),
                        onClick = onSubmit,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fx_step_submit_button")
                    )
                }
            }

            if (flow.step == "need_email_link" || flow.step == "working") {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = onCancel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fx_step_cancel_button")
                )
            }
        }
    }
}

private fun fxBrowserMayHelp(f: FxSignIn): Boolean {
    val c = f.errorCode.lowercase(Locale.ROOT)
    val m = (f.error + " " + f.message).lowercase(Locale.ROOT)
    return c == "blocked" || c == "token_blocked" || c == "captcha" ||
        c == "unblock" || m.contains("browser") || m.contains("captcha")
}
