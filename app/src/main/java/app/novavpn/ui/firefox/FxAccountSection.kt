package app.novavpn.ui.firefox

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxAccountInfo
import app.novavpn.core.firefox.FxSignIn
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FxAccountItem(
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
fun FxSignInFormCard(
    email: String,
    password: String,
    busy: Boolean,
    errorText: String?,
    browserOffered: Boolean,
    showCancel: Boolean,
    showExtraLinks: Boolean,
    hasNoAccounts: Boolean,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onCancelAddMore: () -> Unit,
    onSubmitSignIn: () -> Unit,
    onOpenBrowserSignIn: () -> Unit
) {
    val look = LocalGlassLook.current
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
                if (showCancel) {
                    TextButton(onClick = onCancelAddMore) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            }

            OutlinedTextField(
                value = email,
                onValueChange = onEmailChange,
                label = { Text(stringResource(R.string.fx_email)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fx_email_input")
            )

            var showSignInPass by rememberSaveable { mutableStateOf(false) }
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text(stringResource(R.string.fx_password)) },
                singleLine = true,
                visualTransformation = if (showSignInPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    TextButton(onClick = { showSignInPass = !showSignInPass }) {
                        Text(
                            text = if (showSignInPass) "پنهان" else "نمایش",
                            style = MaterialTheme.typography.labelSmall,
                            color = look.accent
                        )
                    }
                },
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

            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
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
                onClick = onSubmitSignIn,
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
                text = stringResource(if (hasNoAccounts) R.string.fx_browser_signin else R.string.fx_add_browser),
                icon = GlassIcons.Globe,
                prominent = browserOffered,
                enabled = !busy,
                onClick = onOpenBrowserSignIn,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fx_browser_signin_button")
            )

            Text(
                text = stringResource(R.string.fx_browser_note),
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted
            )

            if (showExtraLinks) {
                GlassDivider()
                FxLinks()
            }
        }
    }
}

@Composable
fun FxStepCard(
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

                if (busy) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = look.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.fx_step_working),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        enabled = !busy,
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

@Composable
fun FxBackupDialogs(
    askRemoveTarget: FxAccountInfo?,
    exportAskPassword: Boolean,
    importAskPassword: Boolean,
    importWrongPass: Boolean,
    importPeek: Pair<ByteArray, List<FirefoxCore.BackupAccount>>?,
    onDismissRemove: () -> Unit,
    onConfirmRemove: (FxAccountInfo) -> Unit,
    onDismissExport: () -> Unit,
    onConfirmExport: (password: String, filename: String) -> Unit,
    onDismissImportPassword: () -> Unit,
    onClearImportWrongPass: () -> Unit,
    onUnlockImport: (password: String) -> Unit,
    onDismissImportPeek: () -> Unit,
    onConfirmImportZip: (ByteArray) -> Unit
) {
    val look = LocalGlassLook.current

    askRemoveTarget?.let { target ->
        GlassModalDialog(
            onDismissRequest = onDismissRemove,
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
                    onClick = onDismissRemove
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.fx_remove),
                    tint = look.danger,
                    prominent = true,
                    onClick = { onConfirmRemove(target) },
                    modifier = Modifier.testTag("fx_confirm_remove_button")
                )
            }
        }
    }

    if (exportAskPassword) {
        var pw1 by remember { mutableStateOf("") }
        var pw2 by remember { mutableStateOf("") }
        val pwOk = pw1.isEmpty() || (pw1.length >= 6 && pw1 == pw2)
        GlassModalDialog(
            onDismissRequest = onDismissExport,
            title = stringResource(R.string.fx_backup_pass_title),
            icon = GlassIcons.Lock
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.fx_backup_pass_rule),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
                var showExportPass1 by rememberSaveable { mutableStateOf(false) }
                var showExportPass2 by rememberSaveable { mutableStateOf(false) }
                OutlinedTextField(
                    value = pw1,
                    onValueChange = { pw1 = it },
                    label = { Text(stringResource(R.string.fx_password)) },
                    singleLine = true,
                    visualTransformation = if (showExportPass1) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showExportPass1 = !showExportPass1 }) {
                            Text(text = if (showExportPass1) "پنهان" else "نمایش", style = MaterialTheme.typography.labelSmall, color = look.accent)
                        }
                    },
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pw2,
                    onValueChange = { pw2 = it },
                    label = { Text(stringResource(R.string.fx_backup_pass2)) },
                    singleLine = true,
                    visualTransformation = if (showExportPass2) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showExportPass2 = !showExportPass2 }) {
                            Text(text = if (showExportPass2) "پنهان" else "نمایش", style = MaterialTheme.typography.labelSmall, color = look.accent)
                        }
                    },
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
                        onClick = onDismissExport
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_ok),
                        prominent = true,
                        enabled = pwOk,
                        onClick = {
                            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                            val ext = if (pw1.isEmpty()) "zip" else "8vbk"
                            onConfirmExport(pw1, "Nova-FX-accounts-$day.$ext")
                        }
                    )
                }
            }
        }
    }

    if (importAskPassword) {
        var pw by remember { mutableStateOf("") }
        GlassModalDialog(
            onDismissRequest = onDismissImportPassword,
            title = stringResource(R.string.fx_backup_locked_title),
            icon = GlassIcons.Lock
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.fx_backup_locked_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
                var showImportPass by rememberSaveable { mutableStateOf(false) }
                OutlinedTextField(
                    value = pw,
                    onValueChange = {
                        pw = it
                        onClearImportWrongPass()
                    },
                    label = { Text(stringResource(R.string.fx_password)) },
                    singleLine = true,
                    visualTransformation = if (showImportPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showImportPass = !showImportPass }) {
                            Text(text = if (showImportPass) "پنهان" else "نمایش", style = MaterialTheme.typography.labelSmall, color = look.accent)
                        }
                    },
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
                        onClick = onDismissImportPassword
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_ok),
                        prominent = true,
                        enabled = pw.isNotEmpty(),
                        onClick = { onUnlockImport(pw) }
                    )
                }
            }
        }
    }

    importPeek?.let { (zip, previewAccounts) ->
        GlassModalDialog(
            onDismissRequest = onDismissImportPeek,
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
                        onClick = onDismissImportPeek
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    GlassCapsuleButton(
                        text = stringResource(R.string.fx_backup_import_confirm),
                        prominent = true,
                        onClick = { onConfirmImportZip(zip) }
                    )
                }
            }
        }
    }
}

fun fxBrowserMayHelp(f: FxSignIn): Boolean {
    val c = f.errorCode.lowercase(Locale.ROOT)
    val m = (f.error + " " + f.message).lowercase(Locale.ROOT)
    return c == "blocked" || c == "token_blocked" || c == "captcha" ||
        c == "unblock" || m.contains("browser") || m.contains("captcha")
}
