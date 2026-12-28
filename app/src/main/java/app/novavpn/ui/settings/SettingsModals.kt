package app.novavpn.ui.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.novavpn.core.DevicePlatform
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.InstalledAppInfo
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.SplitTunnelMode
import app.novavpn.domain.validation.InputValidators
import app.novavpn.service.AutoConnectCoordinator
import app.novavpn.service.AutoConnectDecider
import app.novavpn.service.AutoConnectDecision
import app.novavpn.service.AutoConnectRuntimeStatus
import app.novavpn.service.AutoConnectSkipReason
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSwitch
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.tvReadOnlyFocusable
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.tr
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val splitTunnelAppIconCache = LruCache<String, ImageBitmap>(120)

@Composable
fun SplitTunnelPickerDialog(
    mode: SplitTunnelMode,
    selectedPackages: Set<String>,
    installedApps: List<InstalledAppInfo>,
    onLoadApps: () -> Unit,
    onSave: (SplitTunnelMode, Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val searchFocus = remember { FocusRequester() }
    var localMode by remember { mutableStateOf(mode) }
    var localSelected by remember { mutableStateOf(selectedPackages) }
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { onLoadApps() }

    val filtered = remember(installedApps, query, showSystem) {
        installedApps.filter { app ->
            (showSystem || !app.isSystem) &&
                (query.isBlank() || app.label.contains(query, ignoreCase = true) || app.packageName.contains(query, ignoreCase = true))
        }
    }

    val includeEmptyErr = stringResource(R.string.split_include_empty_error)

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.settings_split_tunnel),
        icon = GlassIcons.Apps,
        initialFocusRequester = searchFocus
    ) {
        GlassSegmented(
            options = listOf(
                SplitTunnelMode.DISABLED to stringResource(R.string.split_all),
                SplitTunnelMode.EXCLUDE to stringResource(R.string.split_exclude),
                SplitTunnelMode.INCLUDE to stringResource(R.string.split_include)
            ),
            selected = localMode,
            onSelect = {
                localMode = it
                errorMsg = null
            }
        )
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.split_search)) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            colors = novaOutlinedTextFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .tvFocusVisual(
                    shape = RoundedCornerShape(14.dp),
                    scaleOnFocus = 1.01f,
                    focusRequester = searchFocus
                )
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .then(
                    if (isTv) {
                        Modifier.tvFocusable(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.02f) {
                            showSystem = !showSystem
                        }
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                stringResource(R.string.split_show_system),
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary
            )
            GlassSwitch(
                checked = showSystem,
                onCheckedChange = if (isTv) null else { { showSystem = it } }
            )
        }
        errorMsg?.let { err ->
            Spacer(modifier = Modifier.height(4.dp))
            Text(err, color = look.danger, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(modifier = Modifier.height(6.dp))
        LazyColumn(modifier = Modifier.heightIn(max = if (isTv) 170.dp else 280.dp)) {
            items(filtered, key = { it.packageName }) { app ->
                val checked = app.packageName in localSelected
                val iconImg by produceState<ImageBitmap?>(
                    initialValue = splitTunnelAppIconCache.get(app.packageName),
                    key1 = app.packageName
                ) {
                    if (value != null) return@produceState
                    value = withContext(Dispatchers.IO) {
                        runCatching {
                            val bmp = context.packageManager
                                .getApplicationIcon(app.packageName)
                                .toBitmap(64, 64)
                                .asImageBitmap()
                            splitTunnelAppIconCache.put(app.packageName, bmp)
                            bmp
                        }.getOrNull()
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .tvFocusable(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.02f) {
                            errorMsg = null
                            localSelected = if (checked) localSelected - app.packageName else localSelected + app.packageName
                        }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (iconImg != null) {
                        Image(
                            bitmap = iconImg!!,
                            contentDescription = app.label,
                            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.bodyMedium, color = look.textPrimary)
                        Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = look.textSecondary)
                    }
                    Checkbox(
                        checked = checked,
                        onCheckedChange = if (isTv) {
                            null
                        } else {
                            { c ->
                                errorMsg = null
                                localSelected = if (c) localSelected + app.packageName else localSelected - app.packageName
                            }
                        }
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            GlassCapsuleButton(
                text = stringResource(R.string.common_cancel),
                onClick = onDismiss
            )
            Spacer(modifier = Modifier.width(10.dp))
            GlassCapsuleButton(
                text = stringResource(R.string.common_apply),
                prominent = true,
                onClick = {
                    if (localMode == SplitTunnelMode.INCLUDE && localSelected.isEmpty()) {
                        errorMsg = includeEmptyErr
                    } else {
                        onSave(localMode, localSelected)
                    }
                }
            )
        }
    }
}

@Composable
fun AutoConnectDialog(
    current: AutoConnectSettings,
    runtimeStatus: AutoConnectRuntimeStatus = AutoConnectRuntimeStatus(),
    installedApps: List<InstalledAppInfo> = emptyList(),
    userStoppedAtMs: Long = 0L,
    onLoadApps: () -> Unit = {},
    onTestRule: (suspend (AutoConnectSettings) -> AutoConnectDecision)? = null,
    onSave: (AutoConnectSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var startOnBoot by remember { mutableStateOf(current.startOnBoot) }
    var onCellular by remember { mutableStateOf(current.onCellular) }
    var onWifi by remember { mutableStateOf(current.onWifi || current.onUntrustedWifi) }
    var onAnyNetwork by remember { mutableStateOf(current.onAnyNetwork) }
    var onAppLaunch by remember { mutableStateOf(current.onAppLaunchEnabled && current.triggerPackages.isNotEmpty()) }
    var selectedPackages by remember { mutableStateOf(current.triggerPackages.toSet()) }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }
    var showSelectAppsHint by remember { mutableStateOf(false) }
    var hasUsageAccess by remember { mutableStateOf(AutoConnectCoordinator.hasUsageAccess(context)) }
    var hasVpnPerm by remember { mutableStateOf(AutoConnectCoordinator.hasVpnPermission(context)) }
    var hasNotifPerm by remember { mutableStateOf(AutoConnectCoordinator.hasNotificationPermission(context)) }
    var showVpnPermHint by remember { mutableStateOf(false) }
    var pendingRuleAfterVpn by remember { mutableStateOf<(() -> Unit)?>(null) }
    var manualDecision by remember { mutableStateOf<AutoConnectDecision?>(null) }
    var testingRule by remember { mutableStateOf(false) }

    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        hasVpnPerm = AutoConnectCoordinator.hasVpnPermission(context)
        if (hasVpnPerm) {
            showVpnPermHint = false
            pendingRuleAfterVpn?.invoke()
        }
        pendingRuleAfterVpn = null
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPerm = granted || AutoConnectCoordinator.hasNotificationPermission(context)
    }

    LaunchedEffect(Unit) {
        onLoadApps()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME || event == Lifecycle.Event.ON_START) {
                hasUsageAccess = AutoConnectCoordinator.hasUsageAccess(context)
                hasVpnPerm = AutoConnectCoordinator.hasVpnPermission(context)
                hasNotifPerm = AutoConnectCoordinator.hasNotificationPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val requestVpnOrRun: (() -> Unit) -> Unit = { action ->
        if (AutoConnectCoordinator.hasVpnPermission(context)) {
            hasVpnPerm = true
            showVpnPermHint = false
            action()
        } else {
            val prep = runCatching { VpnService.prepare(context) }.getOrNull()
            if (prep != null) {
                pendingRuleAfterVpn = action
                showVpnPermHint = true
                vpnPrepareLauncher.launch(prep)
            } else {
                hasVpnPerm = true
                showVpnPermHint = false
                action()
            }
        }
    }

    val draftSettings = remember(
        startOnBoot,
        onCellular,
        onWifi,
        onAnyNetwork,
        onAppLaunch,
        selectedPackages
    ) {
        AutoConnectSettings(
            startOnBoot = startOnBoot,
            onCellular = onCellular,
            onWifi = onWifi,
            onUntrustedWifi = false,
            trustedWifiSsids = current.trustedWifiSsids,
            onAppLaunchEnabled = onAppLaunch && selectedPackages.isNotEmpty(),
            triggerPackages = selectedPackages.toList(),
            onAnyNetwork = onAnyNetwork
        )
    }

    val hasAnyEnabledRule = AutoConnectDecider.hasAnyEnabledRule(draftSettings)

    val handleToggleVpnRule: (Boolean, (Boolean) -> Unit) -> Unit = { target, setter ->
        if (!target) {
            setter(false)
        } else {
            requestVpnOrRun { setter(true) }
        }
    }

    val handleToggleAppLaunch: (Boolean) -> Unit = { target ->
        if (!target) {
            showSelectAppsHint = false
            onAppLaunch = false
        } else if (selectedPackages.isEmpty()) {
            showSelectAppsHint = true
            onAppLaunch = false
        } else if (!AutoConnectCoordinator.hasUsageAccess(context)) {
            hasUsageAccess = false
            showSelectAppsHint = false
            onAppLaunch = false
        } else {
            hasUsageAccess = true
            showSelectAppsHint = false
            requestVpnOrRun { onAppLaunch = true }
        }
    }

    val lastTimeLabel = remember(runtimeStatus.lastEvalAtMs) {
        if (runtimeStatus.lastEvalAtMs > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(runtimeStatus.lastEvalAtMs))
        } else {
            "—"
        }
    }
    val lastReasonLabel = remember(runtimeStatus) {
        if (runtimeStatus.lastEvalAtMs <= 0L) {
            "هنوز بررسی ثبت نشده"
        } else {
            val skip = runCatching {
                AutoConnectSkipReason.valueOf(runtimeStatus.lastEvalSkipReason)
            }.getOrDefault(AutoConnectSkipReason.NONE)
            AutoConnectDecider.toPersianSummary(
                AutoConnectDecision(
                    shouldConnect = runtimeStatus.lastEvalShouldConnect,
                    matchedRule = runtimeStatus.lastEvalMatchedRule.ifBlank { null },
                    skipReason = skip,
                    reasonDetail = runtimeStatus.lastEvalDetail,
                    logMessage = ""
                )
            )
        }
    }

    val remainingCooldownMs = AutoConnectDecider.remainingCooldownMs(userStoppedAtMs, System.currentTimeMillis())
    val cooldownNote = if (remainingCooldownMs > 0L) {
        val mins = (remainingCooldownMs + 59_999L) / 60_000L
        " / مکث بعد از قطع دستی: $mins دقیقه"
    } else ""

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.settings_auto_connect),
        icon = GlassIcons.Sync,
        initialFocusRequester = firstFocus
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = if (isTv) 360.dp else 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!hasAnyEnabledRule) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(look.warning.copy(alpha = 0.14f))
                        .border(0.8.dp, look.warning.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                        .testTag("auto_connect_no_rules_banner"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.auto_connect_no_rules_banner),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textPrimary
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.auto_connect_enable_recommended),
                        icon = GlassIcons.Shield,
                        tint = look.accent,
                        onClick = { requestVpnOrRun { onAnyNetwork = true } },
                        modifier = Modifier.testTag("auto_connect_enable_recommended_btn")
                    )
                }
            }

            if (showVpnPermHint && !hasVpnPerm) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(look.warning.copy(alpha = 0.14f))
                        .border(0.8.dp, look.warning.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                        .testTag("auto_connect_vpn_perm_banner"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.auto_connect_vpn_perm_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textPrimary,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.auto_connect_grant_btn),
                        tint = look.warning,
                        onClick = {
                            val prep = runCatching { VpnService.prepare(context) }.getOrNull()
                            if (prep != null) vpnPrepareLauncher.launch(prep)
                            else {
                                hasVpnPerm = true
                                showVpnPermHint = false
                            }
                        },
                        modifier = Modifier.testTag("auto_connect_grant_vpn_btn")
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (isTv) {
                            Modifier.tvFocusable(
                                shape = RoundedCornerShape(12.dp),
                                scaleOnFocus = 1.02f,
                                focusRequester = firstFocus
                            ) { handleToggleVpnRule(!startOnBoot) { startOnBoot = it } }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr("Start on device boot", "اجرا هنگام روشن شدن دستگاه"), color = look.textPrimary)
                GlassSwitch(checked = startOnBoot, onCheckedChange = if (isTv) null else { { handleToggleVpnRule(it) { v -> startOnBoot = v } } })
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (isTv) {
                            Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) { handleToggleVpnRule(!onCellular) { onCellular = it } }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.auto_connect_on_cellular),
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                GlassSwitch(
                    checked = onCellular,
                    onCheckedChange = if (isTv) null else { { handleToggleVpnRule(it) { v -> onCellular = v } } },
                    modifier = Modifier.testTag("auto_connect_cellular_switch")
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (isTv) {
                            Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) { handleToggleVpnRule(!onWifi) { onWifi = it } }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.auto_connect_on_wifi),
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                GlassSwitch(
                    checked = onWifi,
                    onCheckedChange = if (isTv) null else { { handleToggleVpnRule(it) { v -> onWifi = v } } },
                    modifier = Modifier.testTag("auto_connect_wifi_switch")
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (isTv) {
                            Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) { handleToggleVpnRule(!onAnyNetwork) { onAnyNetwork = it } }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.auto_connect_on_any_network_short),
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                GlassSwitch(
                    checked = onAnyNetwork,
                    onCheckedChange = if (isTv) null else { { handleToggleVpnRule(it) { v -> onAnyNetwork = v } } },
                    modifier = Modifier.testTag("auto_connect_any_network_switch")
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (isTv) {
                            Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) { handleToggleAppLaunch(!onAppLaunch) }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr("Trigger on selected apps", "اتصال هنگام باز شدن برنامه‌ها"),
                    color = look.textPrimary,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                GlassSwitch(
                    checked = onAppLaunch,
                    onCheckedChange = if (isTv) null else handleToggleAppLaunch,
                    modifier = Modifier.testTag("auto_connect_app_launch_switch")
                )
            }

            if (showSelectAppsHint && selectedPackages.isEmpty()) {
                Text(
                    text = stringResource(R.string.auto_connect_select_apps_first),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.warning,
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .testTag("auto_connect_select_apps_hint")
                )
            }

            if (!hasUsageAccess && (onAppLaunch || selectedPackages.isNotEmpty())) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(look.warning.copy(alpha = 0.14f))
                        .border(0.8.dp, look.warning.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.auto_connect_usage_access_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textPrimary,
                        modifier = Modifier.testTag("auto_connect_usage_access_card")
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.auto_connect_grant_btn),
                        icon = GlassIcons.Gear,
                        tint = look.warning,
                        onClick = { AutoConnectCoordinator.openUsageAccessSettings(context) },
                        modifier = Modifier.testTag("auto_connect_usage_access_btn")
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPerm && hasAnyEnabledRule) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(look.fill2)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.auto_connect_notif_perm_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.auto_connect_grant_btn),
                        onClick = { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        modifier = Modifier.testTag("auto_connect_grant_notif_btn")
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(250.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(look.fill)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.auto_connect_selected_apps_title, selectedPackages.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = look.textSecondary
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.auto_connect_show_system_apps),
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textSecondary
                        )
                        GlassSwitch(
                            checked = showSystemApps,
                            onCheckedChange = { showSystemApps = it },
                            modifier = Modifier.testTag("auto_connect_show_system_apps_switch")
                        )
                    }
                }
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.auto_connect_app_search), color = look.textSecondary) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = novaOutlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )

                val filteredApps = remember(installedApps, selectedPackages, searchQuery, showSystemApps) {
                    AutoConnectAppPicker.filterAndSortApps(
                        installedApps = installedApps,
                        selectedPackages = selectedPackages.toList(),
                        query = searchQuery,
                        showSystemApps = showSystemApps
                    )
                }

                val uninstalledPkgs = remember(installedApps, selectedPackages) {
                    if (installedApps.isEmpty()) emptyList()
                    else AutoConnectAppPicker.uninstalledSelectedPackages(installedApps, selectedPackages.toList())
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    uninstalledPkgs.forEach { pkg ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(look.fill2.copy(alpha = 0.5f))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pkg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                                Text(
                                    text = stringResource(R.string.auto_connect_uninstalled),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.danger
                                )
                            }
                            IconButton(
                                onClick = {
                                    val next = selectedPackages - pkg
                                    selectedPackages = next
                                    if (next.isEmpty()) onAppLaunch = false
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = GlassIcons.Close,
                                    contentDescription = stringResource(R.string.common_cancel),
                                    tint = look.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    filteredApps.forEach { app ->
                        val isChecked = app.packageName in selectedPackages
                        val togglePkg: () -> Unit = {
                            val next = if (isChecked) {
                                selectedPackages - app.packageName
                            } else {
                                showSelectAppsHint = false
                                selectedPackages + app.packageName
                            }
                            selectedPackages = next
                            if (next.isEmpty()) onAppLaunch = false
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = togglePkg)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                val iconBitmap by produceState<ImageBitmap?>(
                                    initialValue = splitTunnelAppIconCache.get(app.packageName),
                                    key1 = app.packageName
                                ) {
                                    if (value != null) return@produceState
                                    val loaded = withContext(Dispatchers.IO) {
                                        runCatching {
                                            context.packageManager.getApplicationIcon(app.packageName)
                                                .toBitmap(56, 56)
                                                .asImageBitmap()
                                        }.getOrNull()
                                    }
                                    if (loaded != null) {
                                        splitTunnelAppIconCache.put(app.packageName, loaded)
                                        value = loaded
                                    }
                                }
                                if (iconBitmap != null) {
                                    Image(
                                        bitmap = iconBitmap!!,
                                        contentDescription = app.label,
                                        modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp))
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(look.fill2),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = GlassIcons.Apps,
                                            contentDescription = app.label,
                                            tint = look.textSecondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = app.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.textPrimary
                                    )
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.textSecondary
                                    )
                                }
                            }
                            Checkbox(
                                checked = isChecked,
                                onCheckedChange = { checked ->
                                    val next = if (checked) {
                                        showSelectAppsHint = false
                                        selectedPackages + app.packageName
                                    } else {
                                        selectedPackages - app.packageName
                                    }
                                    selectedPackages = next
                                    if (next.isEmpty()) onAppLaunch = false
                                },
                                modifier = Modifier.size(48.dp)
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.auto_connect_last_check, lastTimeLabel, lastReasonLabel) + cooldownNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary,
                    modifier = Modifier.testTag("auto_connect_last_check_text")
                )
                manualDecision?.let { decision ->
                    Text(
                        text = AutoConnectDecider.toPersianSummary(decision),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (decision.shouldConnect) MaterialTheme.colorScheme.primary else look.textPrimary,
                        modifier = Modifier.testTag("auto_connect_manual_decision_text")
                    )
                }
                if (onTestRule != null) {
                    TextButton(
                        enabled = !testingRule,
                        onClick = {
                            testingRule = true
                            scope.launch {
                                try {
                                    manualDecision = onTestRule(draftSettings)
                                } finally {
                                    testingRule = false
                                }
                            }
                        },
                        modifier = Modifier.testTag("auto_connect_test_rule_button")
                    ) {
                        Text(stringResource(R.string.auto_connect_run_now))
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = onDismiss
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.common_save),
                    prominent = true,
                    onClick = { onSave(draftSettings) }
                )
            }
        }
    }
}

@Composable
fun LogsViewerDialog(
    logs: List<LogEntry>,
    onClear: () -> Unit,
    onPostMessage: (String) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val closeFocus = remember { FocusRequester() }
    val visibleLogs = remember(logs) { logs.takeLast(500) }
    val coroutineScope = rememberCoroutineScope()
    val shareChooserTitle = tr("Share Nova VPN Logs", "اشتراک‌گذاری لاگ‌های Nova VPN")
    val copiedLabel = tr("Copied", "کپی شد")

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = tr("Redacted Logs", "لاگ‌های سیستم (سانسورشده)"),
        icon = GlassIcons.Logs,
        initialFocusRequester = closeFocus
    ) {
        LazyColumn(modifier = Modifier.heightIn(max = if (isTv) 210.dp else 320.dp)) {
            if (visibleLogs.isEmpty()) {
                item(key = "logs_empty") {
                    Text(
                        tr("No log entries yet.", "هنوز لاگی ثبت نشده است."),
                        color = look.textSecondary
                    )
                }
            } else {
                items(
                    count = visibleLogs.size,
                    key = { idx -> val e = visibleLogs[idx]; "${idx}_${e.timestampMs}_${e.tag}" }
                ) { idx ->
                    val entry = visibleLogs[idx]
                    Text(
                        text = "[${entry.level.name.firstOrNull() ?: 'I'}] ${entry.tag}: ${entry.message}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.textPrimary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .tvReadOnlyFocusable(RoundedCornerShape(8.dp))
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        @OptIn(ExperimentalLayoutApi::class)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            val text = withContext(Dispatchers.IO) {
                                app.novavpn.data.log.LogRepository.exportText()
                            }
                            app.novavpn.data.log.LogShareHelper.shareOrFallbackToDownloads(
                                context = context,
                                content = text,
                                chooserTitle = shareChooserTitle,
                                prefix = "nova-log",
                                label = "Nova VPN Logs",
                                onMessage = onPostMessage
                            )
                        }
                    },
                    modifier = Modifier
                        .tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                        .testTag("logs_share_file_button")
                ) { Text(stringResource(R.string.logs_share_file)) }
                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            val saved = withContext(Dispatchers.IO) {
                                val text = app.novavpn.data.log.LogRepository.exportText()
                                app.novavpn.data.log.LogShareHelper.saveToDownloads(
                                    context = context,
                                    content = text,
                                    prefix = "nova-log"
                                )
                            }
                            saved.onSuccess { path ->
                                onPostMessage(context.getString(R.string.msg_log_saved_downloads, path))
                            }.onFailure {
                                onPostMessage(context.getString(R.string.msg_log_save_failed))
                            }
                        }
                    },
                    modifier = Modifier
                        .tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                        .testTag("logs_save_downloads_button")
                ) { Text(stringResource(R.string.logs_save_downloads)) }
                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            val clipped = withContext(Dispatchers.IO) {
                                val text = app.novavpn.data.log.LogRepository.exportText()
                                app.novavpn.data.log.LogShareHelper.truncateForClipboard(text)
                            }
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Nova VPN Logs", clipped))
                            onPostMessage(copiedLabel)
                        }
                    },
                    modifier = Modifier
                        .tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                        .testTag("logs_copy_button")
                ) { Text(stringResource(R.string.common_copy)) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                ) { Text(stringResource(R.string.common_clear)) }
                GlassCapsuleButton(
                    text = stringResource(R.string.common_close),
                    prominent = true,
                    focusRequester = closeFocus,
                    onClick = onDismiss
                )
            }
        }
    }
}

@Composable
fun BackupRestoreDialog(
    exportedJson: String?,
    onImportJson: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val inputFocus = remember { FocusRequester() }
    var inputText by remember(exportedJson) { mutableStateOf(exportedJson.orEmpty()) }

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.settings_backup_restore),
        icon = GlassIcons.Archive,
        initialFocusRequester = inputFocus
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                label = { Text("Nova VPN JSON") },
                minLines = 4,
                maxLines = 8,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(
                        shape = RoundedCornerShape(14.dp),
                        scaleOnFocus = 1.01f,
                        focusRequester = inputFocus
                    )
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Nova VPN Backup", inputText))
                    },
                    modifier = Modifier.tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                ) { Text(stringResource(R.string.common_copy)) }
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        if (clip.isNotBlank()) inputText = clip
                    },
                    modifier = Modifier.tvFocusVisual(RoundedCornerShape(12.dp), 1.04f)
                ) { Text(stringResource(R.string.common_paste)) }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_close),
                    onClick = onDismiss
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = tr("Restore JSON", "بازیابی"),
                    prominent = true,
                    onClick = { onImportJson(inputText) }
                )
            }
        }
    }
}

@Composable
fun PortsEditorDialog(
    settings: AppSettings,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val socksFocus = remember { FocusRequester() }
    var socks by remember { mutableStateOf(settings.localSocksPort.toString()) }
    var http by remember { mutableStateOf(settings.localHttpPort.toString()) }
    var err by remember { mutableStateOf<String?>(null) }

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.settings_local_ports),
        icon = GlassIcons.Server,
        initialFocusRequester = socksFocus
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = socks,
                onValueChange = { socks = it.filter(Char::isDigit) },
                label = { Text("SOCKS5 Port (1024-65535)") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(
                        shape = RoundedCornerShape(14.dp),
                        scaleOnFocus = 1.01f,
                        focusRequester = socksFocus
                    )
            )
            OutlinedTextField(
                value = http,
                onValueChange = { http = it.filter(Char::isDigit) },
                label = { Text("HTTP Port (1024-65535)") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(shape = RoundedCornerShape(14.dp), scaleOnFocus = 1.01f)
            )
            err?.let { Text(it, color = look.danger, style = MaterialTheme.typography.bodySmall) }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        val base = (10808..11000).firstOrNull { port ->
                            runCatching {
                                java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).use { true }
                            }.getOrDefault(false)
                        } ?: 10808
                        socks = base.toString()
                        http = (if (base < 65535) base + 1 else base - 1).toString()
                        err = null
                    },
                    modifier = Modifier.testTag("ports_auto_button")
                ) {
                    Text(stringResource(R.string.ports_auto_btn))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        onClick = onDismiss
                    )
                    GlassCapsuleButton(
                        text = stringResource(R.string.common_save),
                        prominent = true,
                        onClick = {
                            val s = socks.toIntOrNull() ?: 0
                            val h = http.toIntOrNull() ?: 0
                            if (s !in 1024..65535 || h !in 1024..65535 || s == h) {
                                err = "پورت معتبر بین 1024 تا 65535 وارد کنید"
                            } else {
                                onSave(s, h)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun SniFallbackListDialog(
    currentList: List<String>,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val look = LocalGlassLook.current
    val inputFocus = remember { FocusRequester() }
    var text by remember(currentList) { mutableStateOf(currentList.joinToString("\n")) }
    val parseResult = remember(text) { InputValidators.parseAndValidateSniFallbackList(text) }
    var submitError by remember { mutableStateOf<String?>(null) }

    GlassModalDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.settings_sni_fallback_list),
        icon = GlassIcons.Globe,
        initialFocusRequester = inputFocus
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    submitError = null
                },
                label = { Text(stringResource(R.string.settings_sni_fallback_list)) },
                supportingText = {
                    val liveErr = parseResult.exceptionOrNull()?.message ?: submitError
                    if (liveErr != null) {
                        Text(liveErr, color = look.danger)
                    } else {
                        Text(
                            stringResource(R.string.settings_sni_fallback_dialog_hint),
                            color = look.textSecondary
                        )
                    }
                },
                isError = parseResult.isFailure,
                minLines = 3,
                maxLines = 8,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(
                        shape = RoundedCornerShape(14.dp),
                        scaleOnFocus = 1.01f,
                        focusRequester = inputFocus
                    )
                    .testTag("sni_fallback_input")
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = onDismiss
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.common_save),
                    prominent = true,
                    onClick = {
                        val res = InputValidators.parseAndValidateSniFallbackList(text)
                        if (res.isSuccess) {
                            onSave(res.getOrThrow())
                        } else {
                            submitError = res.exceptionOrNull()?.message ?: "Invalid hostname list"
                        }
                    },
                    modifier = Modifier.testTag("sni_fallback_save_button")
                )
            }
        }
    }
}
