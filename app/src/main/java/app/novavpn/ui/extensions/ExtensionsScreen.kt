package app.novavpn.ui.extensions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.ExtensionCategory
import app.novavpn.domain.model.ExtensionCoreCompat
import app.novavpn.domain.model.ExtensionPlugin
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassCircleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.JetBrainsMonoFamily
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ExtensionFilter {
    RECOMMENDED,
    ALL,
    IRAN_ROUTING,
    AD_BLOCK,
    SECURITY
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtensionsScreen(
    settings: AppSettings,
    geoResources: List<GeoResourceItem>,
    installingIds: Set<String>,
    isInstallingRecommendedPack: Boolean = false,
    isInstallingCustomUrl: Boolean = false,
    discoveredPlugins: List<ExtensionPlugin> = emptyList(),
    isRefreshingCatalog: Boolean = false,
    onRefreshCatalog: () -> Unit = {},
    onInstallCustomUrl: (String) -> Unit = {},
    onInstallPlugin: (ExtensionPlugin) -> Unit,
    onInstallRecommendedPack: (List<ExtensionPlugin>) -> Unit,
    onDeleteResource: (String) -> Unit,
    onRefreshResource: (String) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)

    BackHandler(onBack = onBack)

    val singBoxAvailable = remember { SingBoxTunEngine.isAvailable() }
    val usesSingBox = remember(settings.tunEnginePreference, singBoxAvailable) {
        ExtensionCatalog.usesSingBoxCore(settings.tunEnginePreference, singBoxAvailable)
    }

    var selectedFilter by rememberSaveable { mutableStateOf(ExtensionFilter.RECOMMENDED) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var customUrlInput by rememberSaveable { mutableStateOf("") }
    var customUrlError by rememberSaveable { mutableStateOf<String?>(null) }
    val dateFormatter = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

    val allCatalogPlugins = remember(discoveredPlugins) {
        val seenFiles = HashSet<String>()
        buildList {
            ExtensionCatalog.plugins.forEach { plugin ->
                if (seenFiles.add(plugin.fileName.lowercase(Locale.US))) add(plugin)
            }
            discoveredPlugins.forEach { plugin ->
                if (seenFiles.add(plugin.fileName.lowercase(Locale.US))) add(plugin)
            }
        }
    }

    val recommendedPack = remember(settings.tunEnginePreference, singBoxAvailable) {
        ExtensionCatalog.recommendedPack(settings.tunEnginePreference, singBoxAvailable)
    }

    val installedByPluginId = remember(geoResources, allCatalogPlugins) {
        allCatalogPlugins.associate { plugin ->
            val match = geoResources.firstOrNull { res ->
                res.sourceUrl == plugin.downloadUrl ||
                    (res.sourceUrl != null && res.sourceUrl in plugin.mirrorUrls) ||
                    res.name.equals(plugin.fileName, ignoreCase = true)
            }
            plugin.id to match
        }
    }

    val missingRecommended = remember(recommendedPack, installedByPluginId) {
        recommendedPack.filter { plugin ->
            val installed = installedByPluginId[plugin.id]
            installed == null || installed.status != GeoResourceStatus.READY
        }
    }

    val anyRecommendedInstalling = isInstallingRecommendedPack ||
        remember(recommendedPack, installingIds) {
            recommendedPack.any { it.id in installingIds }
        }

    val filteredPlugins = remember(
        allCatalogPlugins,
        selectedFilter,
        searchQuery,
        settings.tunEnginePreference,
        singBoxAvailable,
        usesSingBox
    ) {
        val q = searchQuery.trim().lowercase(Locale.US)
        val filtered = allCatalogPlugins.filter { plugin ->
            val matchesFilter = when (selectedFilter) {
                ExtensionFilter.RECOMMENDED -> ExtensionCatalog.isRecommendedFor(
                    plugin,
                    settings.tunEnginePreference,
                    singBoxAvailable
                )
                ExtensionFilter.ALL -> true
                ExtensionFilter.IRAN_ROUTING -> plugin.category == ExtensionCategory.IRAN_ROUTING
                ExtensionFilter.AD_BLOCK -> plugin.category == ExtensionCategory.AD_BLOCK
                ExtensionFilter.SECURITY -> plugin.category == ExtensionCategory.SECURITY
            }
            val matchesSearch = q.isEmpty() ||
                plugin.fileName.lowercase(Locale.US).contains(q) ||
                plugin.repoOwner.lowercase(Locale.US).contains(q) ||
                plugin.repoName.lowercase(Locale.US).contains(q) ||
                plugin.tagsSummary.lowercase(Locale.US).contains(q) ||
                (plugin.customTitle?.lowercase(Locale.US)?.contains(q) == true)
            matchesFilter && matchesSearch
        }
        ExtensionCatalog.sortPluginsForCore(filtered, usesSingBox)
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (!isTv) Modifier.statusBarsPadding() else Modifier),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "extensions_header") {
            Row(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GlassCircleButton(
                    icon = GlassIcons.ChevronLeft,
                    contentDescription = stringResource(R.string.ext_back),
                    onClick = onBack,
                    size = 48.dp,
                    tint = look.textPrimary,
                    backdrop = LocalGlassChrome.current?.wall,
                    modifier = Modifier.testTag("extensions_back_button")
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ext_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.ext_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        item(key = "extensions_core_banner") {
            GlassCard(
                modifier = Modifier.widthIn(max = contentMaxWidth),
                elevated = true,
                tintOverride = look.accent.copy(alpha = 0.14f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = GlassIcons.Sparkles,
                            contentDescription = null,
                            tint = look.accent,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(
                                if (usesSingBox) R.string.ext_active_core_singbox
                                else R.string.ext_active_core_hev
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = look.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = stringResource(
                            if (usesSingBox) R.string.ext_active_core_singbox_desc
                            else R.string.ext_active_core_hev_desc
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    val packComplete = missingRecommended.isEmpty()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GlassCapsuleButton(
                            text = when {
                                anyRecommendedInstalling -> stringResource(R.string.ext_installing)
                                packComplete -> stringResource(R.string.ext_recommended_pack_installed)
                                else -> fmtDigits(
                                    stringResource(
                                        R.string.ext_install_recommended_pack,
                                        missingRecommended.size
                                    )
                                )
                            },
                            icon = if (packComplete) GlassIcons.CheckCircle else GlassIcons.Download,
                            prominent = !packComplete,
                            tint = if (packComplete) look.success else look.accent,
                            onClick = {
                                if (!packComplete && !anyRecommendedInstalling) {
                                    onInstallRecommendedPack(missingRecommended)
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("extensions_install_recommended_button")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.ext_refresh_catalog),
                            icon = GlassIcons.Refresh,
                            onClick = {
                                if (!isRefreshingCatalog) onRefreshCatalog()
                            },
                            modifier = Modifier.testTag("extensions_refresh_catalog_button")
                        )
                        if (isRefreshingCatalog) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = look.accent
                            )
                        }
                    }
                }
            }
        }

        item(key = "extensions_custom_url_card") {
            val httpsOnlyMsg = stringResource(R.string.ext_custom_url_https_only)
            GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.ext_custom_url_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = look.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.ext_custom_url_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customUrlInput,
                            onValueChange = {
                                customUrlInput = it
                                customUrlError = null
                            },
                            placeholder = { Text(stringResource(R.string.ext_custom_url_hint)) },
                            singleLine = true,
                            isError = customUrlError != null,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier
                                .weight(1f)
                                .tvFocusVisual(shape = RoundedCornerShape(14.dp), scaleOnFocus = 1.01f)
                                .testTag("extensions_custom_url_input")
                        )
                        GlassCapsuleButton(
                            text = if (isInstallingCustomUrl) stringResource(R.string.ext_installing) else stringResource(R.string.ext_custom_url_download),
                            icon = GlassIcons.Download,
                            prominent = true,
                            onClick = {
                                if (isInstallingCustomUrl) return@GlassCapsuleButton
                                val trimmed = customUrlInput.trim()
                                if (!trimmed.startsWith("https://", ignoreCase = true)) {
                                    customUrlError = httpsOnlyMsg
                                } else {
                                    customUrlError = null
                                    onInstallCustomUrl(trimmed)
                                }
                            },
                            modifier = Modifier.testTag("extensions_custom_url_download")
                        )
                    }
                    customUrlError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = look.danger
                        )
                    }
                }
            }
        }

        item(key = "extensions_search_and_filters") {
            Column(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.ext_search_hint)) },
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
                        .testTag("extensions_search_input")
                )

                val filterItems = listOf(
                    ExtensionFilter.RECOMMENDED to R.string.ext_filter_recommended,
                    ExtensionFilter.ALL to R.string.ext_filter_all,
                    ExtensionFilter.IRAN_ROUTING to R.string.ext_filter_iran,
                    ExtensionFilter.AD_BLOCK to R.string.ext_filter_ads,
                    ExtensionFilter.SECURITY to R.string.ext_filter_security
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    filterItems.forEach { (filter, labelRes) ->
                        val selected = selectedFilter == filter
                        val chipShape = RoundedCornerShape(50)
                        Row(
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(chipShape)
                                .background(
                                    color = if (selected) look.accent.copy(alpha = 0.24f) else look.fill2,
                                    shape = chipShape
                                )
                                .border(
                                    width = 1.dp,
                                    color = if (selected) look.accent.copy(alpha = 0.72f) else look.separator,
                                    shape = chipShape
                                )
                                .tvFocusable(
                                    shape = chipShape,
                                    scaleOnFocus = 1.04f,
                                    role = Role.Tab,
                                    onClick = { selectedFilter = filter }
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("extensions_filter_${filter.name.lowercase(Locale.US)}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(labelRes),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) look.textPrimary else look.textSecondary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        if (filteredPlugins.isEmpty()) {
            item(key = "extensions_empty") {
                GlassCard(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.ext_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = look.textSecondary
                        )
                    }
                }
            }
        } else {
            items(filteredPlugins, key = { it.id }) { plugin ->
                val installed = installedByPluginId[plugin.id]
                val isInstalling = plugin.id in installingIds ||
                    installed?.status == GeoResourceStatus.UPDATING
                val isRecommended = ExtensionCatalog.isRecommendedFor(
                    plugin,
                    settings.tunEnginePreference,
                    singBoxAvailable
                )
                val isInstalledReady = installed != null && installed.status == GeoResourceStatus.READY
                val cardShape = RoundedCornerShape(20.dp)

                GlassCard(
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .testTag("extension_card_${plugin.id}"),
                    elevated = isRecommended
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = plugin.customTitle ?: stringResource(plugin.titleRes),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            if (isInstalledReady) {
                                Spacer(modifier = Modifier.width(8.dp))
                                GlassBadge(
                                    text = stringResource(R.string.ext_installed_badge),
                                    color = look.success
                                )
                            } else if (isRecommended) {
                                Spacer(modifier = Modifier.width(8.dp))
                                GlassBadge(
                                    text = stringResource(R.string.ext_recommended_badge),
                                    color = look.accent
                                )
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            GlassBadge(
                                text = "${plugin.repoOwner}/${plugin.repoName}",
                                color = look.secondaryAccent
                            )
                            val compatLabel = when (plugin.compat) {
                                ExtensionCoreCompat.SING_BOX -> stringResource(R.string.ext_compat_singbox)
                                ExtensionCoreCompat.HEV_AETHER -> stringResource(R.string.ext_compat_hev)
                                ExtensionCoreCompat.UNIVERSAL -> stringResource(R.string.ext_compat_universal)
                            }
                            GlassBadge(
                                text = compatLabel,
                                color = if (plugin.compat == ExtensionCoreCompat.SING_BOX) look.accent else look.textSecondary
                            )
                            if (usesSingBox && plugin.compat == ExtensionCoreCompat.SING_BOX) {
                                GlassBadge(
                                    text = stringResource(R.string.ext_badge_recommended_singbox),
                                    color = look.accent
                                )
                            }
                            if (plugin.compat == ExtensionCoreCompat.HEV_AETHER) {
                                GlassBadge(
                                    text = stringResource(R.string.ext_badge_aether_only),
                                    color = look.warning
                                )
                            }
                            if (plugin.hasDirectRules) {
                                GlassBadge(
                                    text = stringResource(R.string.ext_badge_creates_direct_rules),
                                    color = look.success
                                )
                            }
                            GlassBadge(
                                text = plugin.tagsSummary,
                                color = look.textMuted
                            )
                        }

                        Text(
                            text = plugin.customDesc ?: stringResource(plugin.descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )

                        Text(
                            text = plugin.fileName,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = look.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        if (installed != null) {
                            val sizeInfo = fmtDigits(formatBytes(installed.sizeBytes))
                            val datePart = if (installed.lastUpdatedMs > 0L) {
                                " · " + fmtDigits(
                                    stringResource(
                                        R.string.ext_installed_date,
                                        dateFormatter.format(Date(installed.lastUpdatedMs))
                                    )
                                )
                            } else {
                                ""
                            }
                            Text(
                                text = fmtDigits("${installed.name} · $sizeInfo · ${installed.entryCount}$datePart"),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (installed.status == GeoResourceStatus.ERROR) look.danger else look.success
                            )
                            if (!installed.lastError.isNullOrBlank()) {
                                Text(
                                    text = installed.lastError,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.danger
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isInstalling) {
                                Row(
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(look.accent.copy(alpha = 0.14f))
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = look.accent
                                    )
                                    Text(
                                        text = stringResource(R.string.ext_installing),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = look.accent
                                    )
                                }
                            } else if (installed != null) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.ext_update_action),
                                    icon = GlassIcons.Refresh,
                                    onClick = { onRefreshResource(installed.id) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("extension_action_${plugin.id}")
                                )
                                GlassCapsuleButton(
                                    text = stringResource(R.string.ext_delete_action),
                                    icon = GlassIcons.Trash,
                                    tint = look.danger,
                                    onClick = { onDeleteResource(installed.id) },
                                    modifier = Modifier.testTag("extension_delete_${plugin.id}")
                                )
                            } else {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.ext_install_action),
                                    icon = GlassIcons.Download,
                                    prominent = isRecommended,
                                    onClick = { onInstallPlugin(plugin) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("extension_action_${plugin.id}")
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
