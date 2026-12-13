package app.novavpn.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CompiledRuleDirection
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.GeoBatchUpdateProgress
import app.novavpn.domain.model.GeoResourceFormat
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.GeoSourceType
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvReadOnlyFocusable
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class GeoPreviewFilter { ALL, DIRECT, BLOCK }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GeoResourcesDialog(
    resources: List<GeoResourceItem>,
    isUpdatingAll: Boolean,
    batchProgress: GeoBatchUpdateProgress? = null,
    updatingIds: Set<String> = emptySet(),
    unresolvedTags: List<String> = emptyList(),
    availableTags: List<String> = emptyList(),
    suggestIranDatPreset: Boolean = false,
    errorMessage: String?,
    settings: AppSettings = AppSettings(),
    compiledGeo: GeoDatParser.CompiledProfileGeoRules = GeoDatParser.CompiledProfileGeoRules(),
    onClearError: () -> Unit,
    onAddFromFile: (Uri) -> Unit,
    onAddFromUrl: (String, String?) -> Unit,
    onImportFromQr: (Uri) -> Unit,
    onUpdateAll: () -> Unit,
    onRefreshSingle: (String) -> Unit,
    onDeleteResource: (String) -> Unit,
    onApplyIranDatSuggestion: () -> Unit = {},
    onToggleRuleExclusion: (String) -> Unit = {},
    onSetDisableAllGeoDirect: (Boolean) -> Unit = {},
    onSetUseFullIranDat: (Boolean) -> Unit = {},
    onSetApplyOnChainedRoutes: (Boolean) -> Unit = {},
    onOpenExtensions: () -> Unit = {},
    onPostMessage: (String) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val addUrlFocus = remember { FocusRequester() }
    var showUrlInputDialog by rememberSaveable { mutableStateOf(false) }
    var urlInput by rememberSaveable { mutableStateOf("") }
    var customNameInput by rememberSaveable { mutableStateOf("") }
    var urlValidationError by rememberSaveable { mutableStateOf<String?>(null) }

    var previewSearch by rememberSaveable { mutableStateOf("") }
    var previewFilter by rememberSaveable { mutableStateOf(GeoPreviewFilter.ALL) }

    val dateFormatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }

    // Zero-permission SAF Document Picker for importing .dat files from device storage
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onAddFromFile(uri)
        }
    }

    // Zero-permission Android Photo Picker for decoding geo-resource URL from QR code image
    val qrPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onImportFromQr(uri)
        }
    }

    val filteredPreviewEntries = remember(compiledGeo.compiledEntries, previewSearch, previewFilter) {
        val q = previewSearch.trim().lowercase(Locale.US)
        compiledGeo.compiledEntries.filter { entry ->
            val dirOk = when (previewFilter) {
                GeoPreviewFilter.ALL -> true
                GeoPreviewFilter.DIRECT -> entry.direction == CompiledRuleDirection.DIRECT
                GeoPreviewFilter.BLOCK -> entry.direction == CompiledRuleDirection.BLOCK
            }
            val queryOk = q.isEmpty() ||
                entry.rule.lowercase(Locale.US).contains(q) ||
                entry.sourceTag.lowercase(Locale.US).contains(q)
            dirOk && queryOk
        }.take(200)
    }

    val excludedRulesSorted = remember(settings.excludedGeoRules, previewSearch) {
        val q = previewSearch.trim().lowercase(Locale.US)
        settings.excludedGeoRules
            .sorted()
            .filter { q.isEmpty() || it.lowercase(Locale.US).contains(q) }
    }

    GlassSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.geo_title),
        icon = GlassIcons.Globe,
        initialFocusRequester = addUrlFocus
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "geo_actions_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.geo_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GlassCapsuleButton(
                            text = stringResource(R.string.geo_add_file),
                            icon = GlassIcons.Archive,
                            onClick = {
                                onClearError()
                                runCatching {
                                    filePicker.launch(arrayOf("application/octet-stream", "*/*"))
                                }.onFailure {
                                    onPostMessage(context.getString(R.string.msg_file_picker_unavailable))
                                }
                            },
                            modifier = Modifier.testTag("geo_add_file_button")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.geo_add_url),
                            icon = GlassIcons.Link,
                            focusRequester = addUrlFocus,
                            onClick = {
                                onClearError()
                                urlValidationError = null
                                showUrlInputDialog = true
                            },
                            modifier = Modifier.testTag("geo_add_url_button")
                        )
                        if (!isTv) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.geo_scan_qr),
                                icon = GlassIcons.Qr,
                                onClick = {
                                    onClearError()
                                    qrPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                },
                                modifier = Modifier.testTag("geo_scan_qr_button")
                            )
                        }
                        GlassCapsuleButton(
                            text = stringResource(R.string.geo_open_extensions),
                            icon = GlassIcons.Layers,
                            prominent = true,
                            onClick = {
                                onClearError()
                                onOpenExtensions()
                            },
                            modifier = Modifier.testTag("geo_open_extensions_button")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GlassCapsuleButton(
                            text = if (isUpdatingAll) stringResource(R.string.geo_updating_all) else stringResource(R.string.geo_update_all),
                            icon = GlassIcons.Refresh,
                            prominent = true,
                            onClick = {
                                if (!isUpdatingAll) onUpdateAll()
                            },
                            modifier = Modifier.testTag("geo_update_all_button")
                        )
                        if (isUpdatingAll) {
                            if (batchProgress != null && batchProgress.totalCount > 0) {
                                Text(
                                    text = fmtDigits(
                                        stringResource(
                                            R.string.geo_batch_progress,
                                            batchProgress.currentIndex,
                                            batchProgress.totalCount,
                                            batchProgress.currentName
                                        )
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("geo_batch_progress_text")
                                )
                            } else {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                                color = look.accent
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                onClearError()
                                onOpenExtensions()
                            }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .testTag("geo_extensions_one_line_hint"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = GlassIcons.Sparkles,
                            contentDescription = null,
                            tint = look.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.geo_extensions_one_line_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.accent,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            if (compiledGeo.geoDirectSkippedForChain) {
                item(key = "geo_chain_skip_banner") {
                    val bannerShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(bannerShape)
                            .background(look.warning.copy(alpha = 0.14f), bannerShape)
                            .border(0.8.dp, look.warning.copy(alpha = 0.36f), bannerShape)
                            .tvReadOnlyFocusable(bannerShape)
                            .testTag("geo_chain_skip_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = GlassIcons.Warning,
                                contentDescription = null,
                                tint = look.warning,
                                modifier = Modifier.padding(top = 2.dp).size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(
                                        R.string.geo_chain_skip_title,
                                        compiledGeo.skippedChainName ?: "Psiphon/Tor"
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.warning
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.geo_chain_skip_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textPrimary
                                )
                            }
                        }
                    }
                }
            }

            if (unresolvedTags.isNotEmpty()) {
                item(key = "geo_unresolved_warning") {
                    val bannerShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(bannerShape)
                            .background(look.warning.copy(alpha = 0.14f), bannerShape)
                            .border(0.8.dp, look.warning.copy(alpha = 0.36f), bannerShape)
                            .testTag("geo_unresolved_warning_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = GlassIcons.Warning,
                                contentDescription = null,
                                tint = look.warning,
                                modifier = Modifier.padding(top = 2.dp).size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.geo_unresolved_warning_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.warning
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(
                                        R.string.geo_unresolved_warning_body,
                                        unresolvedTags.joinToString(", ")
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textPrimary
                                )
                                if (availableTags.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.geo_available_tags,
                                            availableTags.joinToString(", ")
                                        ),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                        color = look.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (suggestIranDatPreset) {
                item(key = "geo_iran_suggest") {
                    val suggestShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(suggestShape)
                            .background(look.accent.copy(alpha = 0.14f), suggestShape)
                            .border(0.8.dp, look.accent.copy(alpha = 0.42f), suggestShape)
                            .testTag("geo_iran_suggest_banner")
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = GlassIcons.Bolt,
                                    contentDescription = null,
                                    tint = look.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.geo_iran_suggest_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.accent
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.geo_iran_suggest_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            GlassCapsuleButton(
                                text = stringResource(R.string.geo_iran_suggest_apply),
                                icon = GlassIcons.CheckCircle,
                                prominent = true,
                                onClick = onApplyIranDatSuggestion,
                                modifier = Modifier.testTag("geo_iran_suggest_apply_button")
                            )
                        }
                    }
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                item(key = "geo_error") {
                    val errorShape = RoundedCornerShape(16.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(errorShape)
                            .background(look.danger.copy(alpha = 0.14f), errorShape)
                            .border(0.8.dp, look.danger.copy(alpha = 0.36f), errorShape)
                            .testTag("geo_error_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = GlassIcons.Warning,
                                contentDescription = null,
                                tint = look.danger,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            GlassCircleButton(
                                icon = GlassIcons.Close,
                                contentDescription = stringResource(R.string.geo_dismiss_error),
                                size = 36.dp,
                                tint = look.textSecondary,
                                onClick = onClearError,
                                modifier = Modifier.testTag("geo_error_dismiss_button")
                            )
                        }
                    }
                }
            }

            item(key = "geo_controls_card") {
                val panelShape = RoundedCornerShape(18.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(panelShape)
                        .background(look.fill2, panelShape)
                        .border(0.8.dp, look.separator, panelShape)
                ) {
                    GlassSwitchRow(
                        title = stringResource(R.string.geo_disable_all_direct_toggle),
                        subtitle = stringResource(R.string.geo_disable_all_direct_desc),
                        icon = GlassIcons.Shield,
                        checked = settings.disableAllGeoDirectRules,
                        onCheckedChange = onSetDisableAllGeoDirect,
                        modifier = Modifier.testTag("geo_disable_all_direct_switch")
                    )
                    GlassDivider()
                    GlassSwitchRow(
                        title = stringResource(R.string.geo_apply_chained_toggle),
                        subtitle = stringResource(R.string.geo_apply_chained_desc),
                        icon = GlassIcons.Warning,
                        checked = settings.applyGeoDirectOnChainedRoutes,
                        onCheckedChange = onSetApplyOnChainedRoutes,
                        modifier = Modifier.testTag("geo_apply_chained_switch")
                    )
                    GlassDivider()
                    GlassSwitchRow(
                        title = stringResource(R.string.geo_use_full_dat_toggle),
                        subtitle = stringResource(R.string.geo_use_full_dat_desc),
                        icon = GlassIcons.Routing,
                        checked = settings.useFullIranDatDirectList,
                        onCheckedChange = onSetUseFullIranDat,
                        modifier = Modifier.testTag("geo_use_full_dat_switch")
                    )
                }
            }

            item(key = "geo_categories_and_stats") {
                val panelShape = RoundedCornerShape(18.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(panelShape)
                        .background(look.fill2, panelShape)
                        .border(0.8.dp, look.separator, panelShape)
                        .padding(14.dp)
                        .tvReadOnlyFocusable(panelShape),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.geo_categories_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.geo_categories_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    GlassDivider(insetStart = 0.dp)
                    val compiledSummaryText = if (compiledGeo.maxPerDirection == Int.MAX_VALUE) {
                        fmtDigits(
                            stringResource(
                                R.string.geo_compiled_summary_unlimited,
                                compiledGeo.directRules.size,
                                compiledGeo.blockRules.size
                            )
                        )
                    } else {
                        fmtDigits(
                            stringResource(
                                R.string.geo_compiled_summary,
                                compiledGeo.directRules.size,
                                compiledGeo.maxPerDirection,
                                compiledGeo.blockRules.size,
                                compiledGeo.maxPerDirection
                            )
                        )
                    }
                    Text(
                        text = compiledSummaryText,
                        style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFamily),
                        color = look.accent,
                        modifier = Modifier.testTag("geo_compiled_summary_text")
                    )
                    val singBoxAvailable = remember { SingBoxTunEngine.isAvailable() }
                    val usesSingBox = remember(settings.tunEnginePreference, singBoxAvailable) {
                        ExtensionCatalog.usesSingBoxCore(settings.tunEnginePreference, singBoxAvailable)
                    }
                    val aetherRuleCount = remember(compiledGeo.directRules, settings.excludedGeoRules) {
                        AetherCoreAdapter.measureRoutingRulesCsv(
                            rawRules = "",
                            extraCompiledRules = compiledGeo.directRules,
                            excludedRules = settings.excludedGeoRules
                        )
                    }
                    if (!usesSingBox && aetherRuleCount.clipped) {
                        val warnShape = RoundedCornerShape(12.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(warnShape)
                                .background(look.warning.copy(alpha = 0.14f), warnShape)
                                .border(0.8.dp, look.warning.copy(alpha = 0.45f), warnShape)
                                .padding(10.dp)
                                .testTag("geo_aether_limit_warning_banner"),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = GlassIcons.Warning,
                                contentDescription = null,
                                tint = look.warning,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = fmtDigits(
                                    stringResource(
                                        R.string.geo_aether_limit_warning,
                                        compiledGeo.directRules.size,
                                        aetherRuleCount.applied
                                    )
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    if (compiledGeo.tagStats.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            compiledGeo.tagStats.forEach { stat ->
                                val dirLabel = if (stat.direction == CompiledRuleDirection.DIRECT) {
                                    stringResource(R.string.geo_dir_direct)
                                } else {
                                    stringResource(R.string.geo_dir_block)
                                }
                                val text = fmtDigits(
                                    stringResource(
                                        R.string.geo_tag_count_badge,
                                        stat.tag,
                                        dirLabel,
                                        stat.includedCount,
                                        stat.totalAvailable
                                    )
                                )
                                GlassBadge(
                                    text = text,
                                    color = look.secondaryAccent
                                )
                            }
                        }
                    }
                }
            }

            if (resources.isEmpty()) {
                item(key = "geo_empty") {
                    val emptyShape = RoundedCornerShape(18.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(emptyShape)
                            .background(look.fill2, emptyShape)
                            .border(0.8.dp, look.separator, emptyShape)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = stringResource(R.string.geo_empty),
                                style = MaterialTheme.typography.titleMedium,
                                color = look.textPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.geo_empty_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
            } else {
                items(resources, key = { "res_${it.id}" }) { item ->
                    val statusColor = when (item.status) {
                        GeoResourceStatus.READY -> look.success
                        GeoResourceStatus.UPDATING -> look.secondaryAccent
                        GeoResourceStatus.ERROR -> look.danger
                    }
                    val statusLabel = when (item.status) {
                        GeoResourceStatus.READY -> stringResource(R.string.geo_status_ready)
                        GeoResourceStatus.UPDATING -> stringResource(R.string.geo_status_updating)
                        GeoResourceStatus.ERROR -> stringResource(R.string.geo_status_error)
                    }
                    val sourceLabel = if (item.sourceType == GeoSourceType.URL) {
                        stringResource(R.string.geo_source_url)
                    } else {
                        stringResource(R.string.geo_source_local)
                    }
                    val formattedTime = if (item.lastUpdatedMs > 0L) {
                        fmtDigits(dateFormatter.format(Date(item.lastUpdatedMs)))
                    } else "—"

                    val itemShape = RoundedCornerShape(18.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(itemShape)
                            .background(look.fill2, itemShape)
                            .border(0.8.dp, look.separator, itemShape)
                            .tvReadOnlyFocusable(itemShape)
                            .testTag("geo_item_${item.id}")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.titleSmall.copy(fontFamily = JetBrainsMonoFamily),
                                        fontWeight = FontWeight.SemiBold,
                                        color = look.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    GlassBadge(text = statusLabel, color = statusColor)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "$sourceLabel · ${fmtDigits(formatBytes(item.sizeBytes))}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                                val formatLabel = when (item.format) {
                                    GeoResourceFormat.V2RAY_GEOIP -> "V2Ray GeoIP (.dat)"
                                    GeoResourceFormat.V2RAY_GEOSITE -> "V2Ray GeoSite (.dat)"
                                    GeoResourceFormat.SINGBOX_SRS -> "sing-box Rule-Set (.srs)"
                                    GeoResourceFormat.SINGBOX_DB -> "sing-box GeoDB (.db)"
                                    GeoResourceFormat.TEXT_RULES -> "Rule List"
                                    GeoResourceFormat.UNKNOWN -> "Raw"
                                }
                                val sampleSuffix = if (item.sampleTags.isNotEmpty()) {
                                    " (${item.sampleTags.take(3).joinToString(", ")})"
                                } else ""
                                Text(
                                    text = fmtDigits(
                                        stringResource(
                                            R.string.geo_format_info,
                                            formatLabel,
                                            item.entryCount,
                                            sampleSuffix
                                        )
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(R.string.geo_core_compat),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(R.string.geo_last_updated, formattedTime),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.textMuted
                                )
                                if (!item.sourceUrl.isNullOrBlank()) {
                                    Text(
                                        text = item.sourceUrl,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                        color = look.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (!item.lastError.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = item.lastError,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = look.danger
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val itemUpdating = item.id in updatingIds || item.status == GeoResourceStatus.UPDATING
                                if (item.sourceType == GeoSourceType.URL) {
                                    if (itemUpdating) {
                                        Box(
                                            modifier = Modifier.size(44.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(20.dp),
                                                strokeWidth = 2.dp,
                                                color = look.accent
                                            )
                                        }
                                    } else {
                                        GlassCircleButton(
                                            icon = GlassIcons.Refresh,
                                            contentDescription = stringResource(R.string.geo_refresh_single),
                                            size = 44.dp,
                                            tint = look.accent,
                                            onClick = { onRefreshSingle(item.id) }
                                        )
                                    }
                                }
                                GlassCircleButton(
                                    icon = GlassIcons.Trash,
                                    contentDescription = stringResource(R.string.geo_delete),
                                    size = 44.dp,
                                    tint = look.danger,
                                    onClick = { onDeleteResource(item.id) }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "geo_preview_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassDivider(insetStart = 0.dp)
                    Text(
                        text = stringResource(R.string.geo_preview_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = look.textPrimary
                    )
                    OutlinedTextField(
                        value = previewSearch,
                        onValueChange = { previewSearch = it },
                        placeholder = { Text(stringResource(R.string.geo_preview_search_hint)) },
                        leadingIcon = {
                            Icon(
                                imageVector = GlassIcons.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .tvFocusVisual(shape = RoundedCornerShape(14.dp), scaleOnFocus = 1.01f)
                            .testTag("geo_preview_search_input")
                    )
                    GlassSegmented(
                        options = listOf(
                            GeoPreviewFilter.ALL to stringResource(R.string.split_all),
                            GeoPreviewFilter.DIRECT to stringResource(R.string.geo_dir_direct),
                            GeoPreviewFilter.BLOCK to stringResource(R.string.geo_dir_block)
                        ),
                        selected = previewFilter,
                        onSelect = { previewFilter = it },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (excludedRulesSorted.isNotEmpty()) {
                item(key = "geo_excluded_header") {
                    Text(
                        text = fmtDigits(stringResource(R.string.geo_preview_excluded_header, excludedRulesSorted.size)),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.warning
                    )
                }
                items(excludedRulesSorted, key = { "ex_$it" }) { rule ->
                    val rowShape = RoundedCornerShape(14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(rowShape)
                            .background(look.warning.copy(alpha = 0.10f), rowShape)
                            .border(0.8.dp, look.warning.copy(alpha = 0.30f), rowShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = rule,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = look.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.geo_preview_restore),
                            icon = GlassIcons.Refresh,
                            onClick = { onToggleRuleExclusion(rule) },
                            modifier = Modifier.testTag("geo_preview_restore_$rule")
                        )
                    }
                }
            }

            if (filteredPreviewEntries.isEmpty()) {
                item(key = "geo_preview_empty") {
                    Text(
                        text = stringResource(R.string.geo_preview_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            } else {
                items(
                    items = filteredPreviewEntries,
                    key = { "prev_${it.direction.name}_${it.rule}_${it.sourceTag}" }
                ) { entry ->
                    val rowShape = RoundedCornerShape(14.dp)
                    val isDirect = entry.direction == CompiledRuleDirection.DIRECT
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(rowShape)
                            .background(look.fill2, rowShape)
                            .border(0.8.dp, look.separator, rowShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = entry.rule,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                fontWeight = FontWeight.Medium,
                                color = look.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                GlassBadge(
                                    text = stringResource(if (isDirect) R.string.geo_dir_direct else R.string.geo_dir_block),
                                    color = if (isDirect) look.success else look.danger
                                )
                                GlassBadge(
                                    text = entry.sourceTag,
                                    color = look.secondaryAccent
                                )
                            }
                        }
                        if (isDirect && entry.sourceTag != "built-in") {
                            GlassCapsuleButton(
                                text = stringResource(R.string.geo_preview_exclude),
                                icon = GlassIcons.Close,
                                tint = look.warning,
                                onClick = { onToggleRuleExclusion(entry.rule) },
                                modifier = Modifier.testTag("geo_preview_exclude_${entry.rule}")
                            )
                        }
                    }
                }
            }
        }
    }

    if (showUrlInputDialog) {
        val urlFocus = remember { FocusRequester() }
        GlassModalDialog(
            onDismissRequest = { showUrlInputDialog = false },
            title = stringResource(R.string.geo_url_dialog_title),
            icon = GlassIcons.Link,
            initialFocusRequester = urlFocus
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = {
                    urlInput = it
                    urlValidationError = null
                },
                label = { Text(stringResource(R.string.geo_url_hint)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(
                        shape = RoundedCornerShape(14.dp),
                        scaleOnFocus = 1.01f,
                        focusRequester = urlFocus
                    )
                    .testTag("geo_url_input")
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = customNameInput,
                onValueChange = { customNameInput = it },
                label = { Text(stringResource(R.string.geo_name_hint)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = novaOutlinedTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusVisual(shape = RoundedCornerShape(14.dp), scaleOnFocus = 1.01f)
            )
            if (!urlValidationError.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = urlValidationError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = look.danger
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = { showUrlInputDialog = false }
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.common_save),
                    prominent = true,
                    onClick = {
                        val valid = GeoResourceRepository.validateUrl(urlInput)
                        valid.onSuccess { cleanUrl ->
                            showUrlInputDialog = false
                            onAddFromUrl(cleanUrl, customNameInput.trim().ifBlank { null })
                            urlInput = ""
                            customNameInput = ""
                        }.onFailure { err ->
                            urlValidationError = err.message ?: "Invalid URL"
                        }
                    },
                    modifier = Modifier.testTag("geo_url_confirm_button")
                )
            }
        }
    }
}
