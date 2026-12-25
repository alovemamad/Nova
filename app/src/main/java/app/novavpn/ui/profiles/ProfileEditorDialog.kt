package app.novavpn.ui.profiles

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.RoutingRuleParser
import app.novavpn.domain.validation.InputValidators
import app.novavpn.domain.validation.ValidationResult
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassOptionPill
import app.novavpn.ui.glass.GlassSectionHeader
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.GlassSwitch
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusVisual
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.countryCodeToFlag
import app.novavpn.ui.theme.isPersianUi
import app.novavpn.ui.theme.tr
import com.example.R
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorDialog(
    initial: VpnProfile?,
    onSave: (VpnProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val faUi = isPersianUi()
    val isNew = initial == null
    val nameFocus = remember { FocusRequester() }

    var name by remember { mutableStateOf(initial?.name ?: "") }
    var routeChain by remember { mutableStateOf(initial?.routeChain ?: RouteChain.SMART_AUTO) }
    var protocol by remember { mutableStateOf(initial?.aetherProtocol ?: AetherProtocol.MASQUE) }
    // Default new profiles to HTTP/2 (TCP) for higher reliability on constrained networks
    var masqueOverH2 by remember { mutableStateOf(initial?.masqueOverH2 ?: true) }
    var masqueSni by remember { mutableStateOf(initial?.masqueSni ?: VpnProfile.DEFAULT_MASQUE_SNI) }
    var tlsFragment by remember { mutableStateOf(initial?.tlsFragment ?: false) }
    var obfuscation by remember { mutableStateOf(initial?.obfuscation ?: ObfuscationProfile.AUTO) }
    var endpoint by remember { mutableStateOf(initial?.customEndpoint ?: "") }
    var scanLevel by remember { mutableIntStateOf(initial?.scanLevel ?: 1) }
    var ipv4 by remember { mutableStateOf(initial?.ipv4Enabled ?: true) }
    var ipv6 by remember { mutableStateOf(initial?.ipv6Enabled ?: false) }
    var mtuText by remember { mutableStateOf((initial?.mtu ?: 1500).toString()) }
    var tcpBufText by remember { mutableStateOf((initial?.tcpBufferKb ?: 256).toString()) }
    var pingSecText by remember { mutableStateOf((initial?.pingIntervalSec ?: 5).toString()) }
    var pingLimitText by remember { mutableStateOf((initial?.pingFailureLimit ?: 3).toString()) }
    var extraArgs by remember { mutableStateOf(initial?.extraCoreArgs ?: "") }
    var psiphonRegion by remember { mutableStateOf(initial?.psiphonRegion ?: "AUTO") }
    val isPresetAether = initial?.id == VpnProfile.PRESET_AETHER_ID
    var requiresCountry by remember {
        mutableStateOf(
            if (isPresetAether) false
            else initial?.requiresCountry ?: (
                routeChain == RouteChain.AETHER_PSIPHON ||
                    routeChain == RouteChain.PSIPHON_ONLY ||
                    routeChain == RouteChain.PSIPHON_REVERSE ||
                    routeChain == RouteChain.SMART_AUTO
                )
        )
    }
    var torUseBridges by remember { mutableStateOf(initial?.torUseBridges ?: false) }
    var torBridgesText by remember { mutableStateOf((initial?.torBridges ?: emptyList()).joinToString("\n")) }
    var dnsMode by remember { mutableStateOf(initial?.dnsMode ?: DnsMode.DOH) }
    var dnsPrimary by remember { mutableStateOf(initial?.customDnsPrimary ?: "https://cloudflare-dns.com/dns-query") }
    var dnsSecondary by remember { mutableStateOf(initial?.customDnsSecondary ?: "1.1.1.1") }
    var upstreamProxy by remember { mutableStateOf(initial?.upstreamProxyUri ?: "") }
    var directRules by remember { mutableStateOf(initial?.directRules ?: "10.0.0.0/8\n172.16.0.0/12\n192.168.0.0/16\n*.ir") }
    var blockRules by remember { mutableStateOf(initial?.blockRules ?: "geosite:category-ads-all") }
    var firefoxFastRejectPorts by remember { mutableStateOf(initial?.firefoxFastRejectPorts ?: true) }

    val presetExitCountries = remember {
        listOf("DE", "NL", "GB", "FI", "US", "FR", "SE", "CH", "AT", "CA", "JP", "SG")
    }
    val initialExitNorm = remember(initial) {
        InputValidators.normalizeExitCountry(initial?.effectiveExitCountry.orEmpty())
    }
    var exitMode by remember {
        mutableStateOf(
            when {
                initialExitNorm.isEmpty() -> ExitCountryUiMode.OFF
                initialExitNorm in presetExitCountries -> ExitCountryUiMode.PRESET
                initialExitNorm.matches(Regex("^[A-Za-z]{2}$")) -> ExitCountryUiMode.OTHER_CODE
                else -> ExitCountryUiMode.PROXY
            }
        )
    }
    var exitPresetCode by remember {
        mutableStateOf(if (initialExitNorm in presetExitCountries) initialExitNorm else "")
    }
    var exitCustomCode by remember {
        mutableStateOf(
            if (initialExitNorm.matches(Regex("^[A-Za-z]{2}$")) && initialExitNorm !in presetExitCountries) {
                initialExitNorm
            } else {
                ""
            }
        )
    }
    var exitProxyUrl by remember {
        mutableStateOf(
            if (initialExitNorm.startsWith("socks5://") || initialExitNorm.startsWith("http://")) {
                initialExitNorm
            } else {
                ""
            }
        )
    }
    var goolNat64 by remember {
        mutableStateOf(InputValidators.normalizeNat64(initial?.goolNat64.orEmpty()))
    }
    var opener by remember {
        mutableStateOf(InputValidators.normalizeOpener(initial?.opener.orEmpty()))
    }
    var advancedExpanded by remember { mutableStateOf(opener.isNotEmpty()) }

    var validationError by remember { mutableStateOf<String?>(null) }

    val validateAndSave = save@{
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            validationError = "Profile name cannot be empty"
            return@save
        }
        val masqueSniCheck = InputValidators.validateMasqueSni(masqueSni, allowEmpty = true)
        if (masqueSniCheck is ValidationResult.Invalid) {
            validationError = masqueSniCheck.reason
            return@save
        }
        val epCheck = InputValidators.validateEndpoint(endpoint, allowEmpty = true)
        if (epCheck is ValidationResult.Invalid) {
            validationError = epCheck.reason
            return@save
        }
        val mtu = mtuText.toIntOrNull() ?: 0
        val mtuCheck = InputValidators.validateMtu(mtu)
        if (mtuCheck is ValidationResult.Invalid) {
            validationError = mtuCheck.reason
            return@save
        }
        val tcpBuf = (tcpBufText.toIntOrNull() ?: 256).coerceIn(16, 512)
        val pingSec = (pingSecText.toIntOrNull() ?: 5).coerceIn(5, 120)
        val pingLimit = (pingLimitText.toIntOrNull() ?: 3).coerceIn(1, 20)
        val dnsCheck = InputValidators.validateDnsServer(dnsPrimary)
        if (dnsCheck is ValidationResult.Invalid) {
            validationError = dnsCheck.reason
            return@save
        }
        val upstreamCheck = InputValidators.validateUpstreamProxy(upstreamProxy)
        if (upstreamCheck is ValidationResult.Invalid) {
            validationError = upstreamCheck.reason
            return@save
        }
        val extraRes = InputValidators.parseAndValidateExtraArgs(extraArgs)
        if (extraRes.isFailure) {
            validationError = extraRes.exceptionOrNull()?.message
            return@save
        }
        val bridges = torBridgesText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (torUseBridges) {
            for (b in bridges) {
                val bCheck = InputValidators.validateTorBridgeLine(b)
                if (bCheck is ValidationResult.Invalid) {
                    validationError = bCheck.reason
                    return@save
                }
            }
        }
        val directParse = RoutingRuleParser.parse(directRules)
        if (directParse.invalidLines.isNotEmpty()) {
            val (lineNum, raw) = directParse.invalidLines.first()
            validationError = "Invalid direct rule on line $lineNum: $raw"
            return@save
        }
        val blockParse = RoutingRuleParser.parse(blockRules)
        if (blockParse.invalidLines.isNotEmpty()) {
            val (lineNum, raw) = blockParse.invalidLines.first()
            validationError = "Invalid block rule on line $lineNum: $raw"
            return@save
        }

        val isReverseRoute = routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE
        val isMasqueFamily = !isReverseRoute && (
            protocol == AetherProtocol.MASQUE ||
                protocol == AetherProtocol.WARP_IN_MASQUE ||
                protocol == AetherProtocol.MASQUE_IN_MASQUE
            )
        val routeAllowsH3Exit = routeChain == RouteChain.AETHER ||
            routeChain == RouteChain.SMART_AUTO ||
            routeChain == RouteChain.AETHER_PSIPHON ||
            routeChain == RouteChain.AETHER_TOR
        val ipv6Only = !ipv4 && ipv6
        val exitH3Compatible = isMasqueFamily && !masqueOverH2 && !ipv6Only && routeAllowsH3Exit

        val resolvedExitH3 = when (exitMode) {
            ExitCountryUiMode.OFF -> ""
            ExitCountryUiMode.PRESET -> InputValidators.normalizeExitCountry(exitPresetCode)
            ExitCountryUiMode.OTHER_CODE -> {
                val trimmedCode = exitCustomCode.trim()
                if (!trimmedCode.matches(Regex("^[A-Za-z]{2}$"))) {
                    if (!exitH3Compatible) {
                        InputValidators.normalizeExitCountry(initial?.effectiveExitCountry.orEmpty())
                    } else {
                        validationError = context.getString(R.string.exit_country_other_code_invalid)
                        return@save
                    }
                } else {
                    trimmedCode.uppercase()
                }
            }
            ExitCountryUiMode.PROXY -> {
                val normProxy = InputValidators.normalizeExitCountry(exitProxyUrl)
                if (normProxy.isEmpty() || !normProxy.contains("://")) {
                    if (!exitH3Compatible) {
                        InputValidators.normalizeExitCountry(initial?.effectiveExitCountry.orEmpty())
                    } else {
                        validationError = context.getString(R.string.exit_country_proxy_invalid)
                        return@save
                    }
                } else {
                    normProxy
                }
            }
        }

        onSave(
            VpnProfile(
                id = initial?.id ?: UUID.randomUUID().toString(),
                name = cleanName,
                routeChain = routeChain,
                aetherProtocol = if (isReverseRoute) AetherProtocol.MASQUE else protocol,
                masqueOverH2 = if (isReverseRoute) true else masqueOverH2,
                masqueSni = masqueSni.trim(),
                masqueSniList = InputValidators.normalizeMasqueSniList(initial?.masqueSniList.orEmpty()),
                tlsFragment = tlsFragment,
                customEndpoint = endpoint.trim(),
                scanLevel = scanLevel,
                validateSecs = initial?.validateSecs ?: VpnProfile.DEFAULT_VALIDATE_SECS,
                obfuscation = obfuscation,
                ipv4Enabled = ipv4,
                ipv6Enabled = ipv6,
                mtu = mtu,
                tcpBufferKb = tcpBuf,
                pingIntervalSec = pingSec,
                pingFailureLimit = pingLimit,
                extraCoreArgs = extraArgs.trim(),
                psiphonRegion = if (isPresetAether || !requiresCountry) "" else psiphonRegion.ifBlank { "AUTO" },
                requiresCountry = if (isPresetAether) false else requiresCountry,
                torUseBridges = torUseBridges,
                torBridges = bridges,
                dnsMode = dnsMode,
                customDnsPrimary = dnsPrimary.trim(),
                customDnsSecondary = dnsSecondary.trim(),
                upstreamProxyUri = upstreamProxy.trim(),
                directRules = directRules,
                blockRules = blockRules,
                firefoxFastRejectPorts = firefoxFastRejectPorts,
                exitCountry = resolvedExitH3,
                legacyExitCountryH3 = "",
                goolNat64 = InputValidators.normalizeNat64(goolNat64),
                opener = InputValidators.normalizeOpener(opener)
            )
        )
    }

    GlassSheet(
        onDismissRequest = onDismiss,
        title = stringResource(if (isNew) R.string.profiles_new else R.string.profiles_edit),
        icon = GlassIcons.Pencil,
        initialFocusRequester = nameFocus
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Section 1: Identity & Route
            GlassSectionHeader(title = stringResource(R.string.profiles_section_identity))
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(tr("Profile Name", "نام پروفایل")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .tvFocusVisual(
                                shape = RoundedCornerShape(14.dp),
                                scaleOnFocus = 1.01f,
                                focusRequester = nameFocus
                            )
                            .testTag("profile_name_input")
                    )

                    Text(
                        tr("Route Chain", "زنجیره مسیر"),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        RouteChain.SELECTABLE.forEach { r ->
                            val routeLabel = when (r) {
                                RouteChain.PSIPHON_REVERSE -> tr("Psiphon → Aether", "سایفون → اتر")
                                RouteChain.TOR_REVERSE -> tr("Tor → Aether", "تور → اتر")
                                else -> r.name.replace("_", " ")
                            }
                            GlassOptionPill(
                                label = routeLabel,
                                selected = routeChain == r,
                                onClick = {
                                    routeChain = r
                                    if (r == RouteChain.PSIPHON_REVERSE || r == RouteChain.TOR_REVERSE) {
                                        protocol = AetherProtocol.MASQUE
                                        masqueOverH2 = true
                                    }
                                    if (!isPresetAether) {
                                        requiresCountry = when (r) {
                                            RouteChain.AETHER_PSIPHON, RouteChain.PSIPHON_ONLY, RouteChain.PSIPHON_REVERSE -> true
                                            RouteChain.SMART_AUTO -> requiresCountry
                                            else -> false
                                        }
                                    }
                                }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .then(
                                if (isTv) {
                                    Modifier.tvFocusable(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.02f) {
                                        if (!isPresetAether) {
                                            requiresCountry = !requiresCountry
                                        }
                                    }
                                } else {
                                    Modifier
                                }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                stringResource(R.string.profile_requires_country),
                                style = MaterialTheme.typography.bodyMedium,
                                color = look.textPrimary
                            )
                            Text(
                                stringResource(R.string.profile_requires_country_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                        GlassSwitch(
                            checked = !isPresetAether && requiresCountry,
                            onCheckedChange = if (isTv) {
                                null
                            } else {
                                { checked ->
                                    if (!isPresetAether) {
                                        requiresCountry = checked
                                    }
                                }
                            },
                            modifier = Modifier.testTag("profile_requires_country_switch")
                        )
                    }

                    val showPsiphonRegionPicker = !isPresetAether && requiresCountry &&
                        (routeChain == RouteChain.AETHER_PSIPHON ||
                            routeChain == RouteChain.PSIPHON_ONLY ||
                            routeChain == RouteChain.PSIPHON_REVERSE ||
                            routeChain == RouteChain.SMART_AUTO)
                    AnimatedVisibility(visible = showPsiphonRegionPicker) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                tr("Psiphon Exit Region", "کشور خروجی سایفون"),
                                style = MaterialTheme.typography.labelLarge,
                                color = look.textSecondary
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(PsiphonRegions.ALL, key = { it.code }) { reg ->
                                    val regLabel = if (reg.code == "AUTO") {
                                        if (faUi) "خودکار" else "Auto"
                                    } else {
                                        if (faUi) "${reg.nameFa} (${reg.code})" else "${reg.nameEn} (${reg.code})"
                                    }
                                    GlassOptionPill(
                                        label = "${countryCodeToFlag(reg.code)} $regLabel",
                                        selected = psiphonRegion.ifBlank { "AUTO" } == reg.code,
                                        onClick = { psiphonRegion = reg.code }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Transport & Carrier
            GlassSectionHeader(title = stringResource(R.string.profiles_section_transport))
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                val isReverseRouteSelected = routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!isReverseRouteSelected) {
                        Text(
                            tr("Aether Protocol", "پروتکل اتر"),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AetherProtocol.entries.forEach { p ->
                                GlassOptionPill(
                                    label = p.name.replace("_", "-"),
                                    selected = protocol == p,
                                    onClick = { protocol = p }
                                )
                            }
                        }

                        val supportsMasqueCarrier = protocol == AetherProtocol.MASQUE ||
                            protocol == AetherProtocol.WARP_IN_MASQUE ||
                            protocol == AetherProtocol.MASQUE_IN_MASQUE
                        AnimatedVisibility(visible = supportsMasqueCarrier) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    stringResource(R.string.profile_masque_carrier),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = look.textSecondary
                                )
                                GlassSegmented(
                                    options = listOf(
                                        true to stringResource(R.string.profile_masque_h2),
                                        false to stringResource(R.string.profile_masque_h3)
                                    ),
                                    selected = masqueOverH2,
                                    onSelect = { masqueOverH2 = it }
                                )
                            }
                        }
                    } else {
                        Text(
                            tr(
                                "Reverse tunnel routes through MASQUE over HTTP/2.",
                                "مسیر معکوس از پروتکل MASQUE روی HTTP/2 استفاده می‌کند."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                    }

                    val showMasqueSni = isReverseRouteSelected ||
                        routeChain == RouteChain.SMART_AUTO ||
                        protocol == AetherProtocol.MASQUE ||
                        protocol == AetherProtocol.WARP_IN_MASQUE ||
                        protocol == AetherProtocol.MASQUE_IN_MASQUE
                    val liveMasqueSniCheck = remember(masqueSni) {
                        InputValidators.validateMasqueSni(masqueSni, allowEmpty = true)
                    }
                    AnimatedVisibility(visible = showMasqueSni) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = masqueSni,
                                onValueChange = {
                                    masqueSni = it
                                    validationError = null
                                },
                                label = { Text(stringResource(R.string.profile_masque_sni)) },
                                placeholder = { Text(VpnProfile.DEFAULT_MASQUE_SNI) },
                                singleLine = true,
                                isError = liveMasqueSniCheck is ValidationResult.Invalid,
                                supportingText = {
                                    if (liveMasqueSniCheck is ValidationResult.Invalid) {
                                        Text(liveMasqueSniCheck.reason, color = look.danger)
                                    } else {
                                        Text(
                                            stringResource(R.string.profile_masque_sni_hint),
                                            color = look.textSecondary
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                colors = novaOutlinedTextFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                                    .testTag("profile_masque_sni_input")
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val presets = listOf(
                                    VpnProfile.DEFAULT_MASQUE_SNI to VpnProfile.DEFAULT_MASQUE_SNI,
                                    VpnProfile.LEGACY_DEFAULT_SNI to VpnProfile.LEGACY_DEFAULT_SNI,
                                    VpnProfile.ALT_MASQUE_SNI to VpnProfile.ALT_MASQUE_SNI,
                                    VpnProfile.AUTO_MASQUE_SNI to stringResource(R.string.profile_masque_sni_default_chip)
                                )
                                presets.forEach { (value, label) ->
                                    GlassOptionPill(
                                        label = label,
                                        selected = masqueSni.trim() == value,
                                        onClick = {
                                            masqueSni = value
                                            validationError = null
                                        }
                                    )
                                }
                            }
                        }
                    }

                    val isMasqueFamily = !isReverseRouteSelected && (
                        protocol == AetherProtocol.MASQUE ||
                            protocol == AetherProtocol.WARP_IN_MASQUE ||
                            protocol == AetherProtocol.MASQUE_IN_MASQUE
                        )
                    val routeAllowsH3Exit = routeChain == RouteChain.AETHER ||
                        routeChain == RouteChain.SMART_AUTO ||
                        routeChain == RouteChain.AETHER_PSIPHON ||
                        routeChain == RouteChain.AETHER_TOR
                    val ipv6Only = !ipv4 && ipv6
                    val exitH3Compatible = isMasqueFamily && !masqueOverH2 && !ipv6Only && routeAllowsH3Exit

                    GlassDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("exit_country_section"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.exit_country_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = look.textSecondary
                            )
                            if (!exitH3Compatible) {
                                Text(
                                    text = stringResource(R.string.exit_country_needs_h3),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = look.warning,
                                    modifier = Modifier.testTag("exit_country_requires_h3_note")
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.exit_country_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item(key = "exit_off") {
                                GlassOptionPill(
                                    label = stringResource(R.string.exit_country_off),
                                    selected = exitMode == ExitCountryUiMode.OFF,
                                    enabled = exitH3Compatible,
                                    modifier = Modifier.testTag("exit_country_off_pill"),
                                    onClick = {
                                        exitMode = ExitCountryUiMode.OFF
                                        validationError = null
                                    }
                                )
                            }
                            items(presetExitCountries, key = { "exit_$it" }) { code ->
                                val info = PsiphonRegions.find(code)
                                val label = if (faUi) "${countryCodeToFlag(code)} ${info.nameFa} ($code)"
                                else "${countryCodeToFlag(code)} $code"
                                GlassOptionPill(
                                    label = label,
                                    selected = exitMode == ExitCountryUiMode.PRESET && exitPresetCode == code,
                                    enabled = exitH3Compatible,
                                    modifier = Modifier.testTag("exit_country_pill_$code"),
                                    onClick = {
                                        exitMode = ExitCountryUiMode.PRESET
                                        exitPresetCode = code
                                        validationError = null
                                    }
                                )
                            }
                            item(key = "exit_other") {
                                GlassOptionPill(
                                    label = stringResource(R.string.exit_country_other_code),
                                    selected = exitMode == ExitCountryUiMode.OTHER_CODE,
                                    enabled = exitH3Compatible,
                                    modifier = Modifier.testTag("exit_country_other_pill"),
                                    onClick = {
                                        exitMode = ExitCountryUiMode.OTHER_CODE
                                        validationError = null
                                    }
                                )
                            }
                            item(key = "exit_proxy") {
                                GlassOptionPill(
                                    label = stringResource(R.string.exit_country_proxy_advanced),
                                    selected = exitMode == ExitCountryUiMode.PROXY,
                                    enabled = exitH3Compatible,
                                    modifier = Modifier.testTag("exit_country_proxy_pill"),
                                    onClick = {
                                        exitMode = ExitCountryUiMode.PROXY
                                        validationError = null
                                    }
                                )
                            }
                        }
                        AnimatedVisibility(visible = exitH3Compatible && exitMode == ExitCountryUiMode.OTHER_CODE) {
                            OutlinedTextField(
                                value = exitCustomCode,
                                onValueChange = {
                                    exitCustomCode = it.take(2).uppercase()
                                    validationError = null
                                },
                                label = { Text(stringResource(R.string.exit_country_other_code_hint)) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = novaOutlinedTextFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                                    .testTag("exit_country_other_input")
                            )
                        }
                        AnimatedVisibility(visible = exitH3Compatible && exitMode == ExitCountryUiMode.PROXY) {
                            OutlinedTextField(
                                value = exitProxyUrl,
                                onValueChange = {
                                    exitProxyUrl = it
                                    validationError = null
                                },
                                label = { Text(stringResource(R.string.exit_country_proxy_hint)) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = novaOutlinedTextFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                                    .testTag("exit_country_proxy_input")
                            )
                        }
                        Text(
                            text = stringResource(R.string.exit_country_psiphon_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textMuted
                        )
                    }

                    AnimatedVisibility(visible = !isReverseRouteSelected && protocol == AetherProtocol.WARP_IN_MASQUE) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("gool_nat64_section"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GlassDivider()
                            Text(
                                text = stringResource(R.string.gool_nat64_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = look.textSecondary
                            )
                            Text(
                                text = stringResource(R.string.gool_nat64_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                            val natPresets = listOf(
                                "" to stringResource(R.string.gool_nat64_auto),
                                "NL" to "${countryCodeToFlag("NL")} NL",
                                "GB" to "${countryCodeToFlag("GB")} GB",
                                "FI" to "${countryCodeToFlag("FI")} FI",
                                "US" to "${countryCodeToFlag("US")} US",
                                "off" to stringResource(R.string.gool_nat64_off)
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                natPresets.forEach { (value, label) ->
                                    GlassOptionPill(
                                        label = label,
                                        selected = goolNat64.equals(value, ignoreCase = true) ||
                                            (value.isEmpty() && goolNat64.isEmpty()),
                                        modifier = Modifier.testTag("gool_nat64_pill_${value.ifEmpty { "auto" }}"),
                                        onClick = { goolNat64 = value }
                                    )
                                }
                                if (goolNat64.isNotEmpty() && natPresets.none { it.first.equals(goolNat64, ignoreCase = true) }) {
                                    GlassOptionPill(
                                        label = goolNat64,
                                        selected = true,
                                        onClick = {}
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .then(
                                if (isTv) {
                                    Modifier.tvFocusable(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.02f) {
                                        tlsFragment = !tlsFragment
                                    }
                                } else {
                                    Modifier
                                }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                stringResource(R.string.profile_tls_fragment),
                                style = MaterialTheme.typography.bodyMedium,
                                color = look.textPrimary
                            )
                            Text(
                                stringResource(R.string.profile_tls_fragment_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                        GlassSwitch(
                            checked = tlsFragment,
                            onCheckedChange = if (isTv) null else { { tlsFragment = it } },
                            modifier = Modifier.testTag("profile_tls_fragment_switch")
                        )
                    }

                    GlassDivider()

                    Text(
                        tr("Obfuscation", "مبهم‌سازی"),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ObfuscationProfile.entries.forEach { o ->
                            val shortLabel = when (o) {
                                ObfuscationProfile.AUTO -> tr("Auto", "خودکار")
                                ObfuscationProfile.NONE -> tr("Off", "خاموش")
                                ObfuscationProfile.QUIC_TLS_CAMO -> tr("Light", "سبک")
                                ObfuscationProfile.WIREGUARD_NOISE -> tr("WG Noise", "نویز WG")
                                ObfuscationProfile.AGGRESSIVE_DPI -> "GFW"
                                ObfuscationProfile.FIREWALL -> tr("Firewall", "فایروال")
                                ObfuscationProfile.AGGRESSIVE -> tr("Aggressive", "تهاجمی")
                            }
                            GlassOptionPill(
                                label = shortLabel,
                                selected = obfuscation == o,
                                onClick = { obfuscation = o }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = endpoint,
                        onValueChange = { endpoint = it },
                        label = { Text(tr("Custom Endpoint (ip:port, optional)", "سرور دلخواه (ip:port اختیاری)")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )

                    Text(
                        tr("Gateway Scan Level", "سطح اسکن"),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    GlassSegmented(
                        options = listOf(
                            1 to tr("Fast", "سریع"),
                            2 to tr("Balanced", "متعادل"),
                            3 to tr("Deep", "عمیق")
                        ),
                        selected = scanLevel,
                        onSelect = { scanLevel = it }
                    )
                }
            }

            // Section 3: Tunnel Tuning & Tor Bridges
            GlassSectionHeader(title = stringResource(R.string.profiles_section_tuning))
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = mtuText,
                            onValueChange = { mtuText = it.filter(Char::isDigit) },
                            label = { Text("MTU (576-1500)") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.weight(1f).tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                        )
                        OutlinedTextField(
                            value = tcpBufText,
                            onValueChange = { tcpBufText = it.filter(Char::isDigit) },
                            label = { Text("TCP Buf KB") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.weight(1f).tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = pingSecText,
                            onValueChange = { pingSecText = it.filter(Char::isDigit) },
                            label = { Text("Ping (s)") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.weight(1f).tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                        )
                        OutlinedTextField(
                            value = pingLimitText,
                            onValueChange = { pingLimitText = it.filter(Char::isDigit) },
                            label = { Text("Ping Limit") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.weight(1f).tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    if (isTv) {
                                        Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.04f) { ipv4 = !ipv4 }
                                    } else {
                                        Modifier
                                    }
                                )
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("IPv4", color = look.textPrimary)
                            GlassSwitch(checked = ipv4, onCheckedChange = if (isTv) null else { { ipv4 = it } })
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    if (isTv) {
                                        Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.04f) { ipv6 = !ipv6 }
                                    } else {
                                        Modifier
                                    }
                                )
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("IPv6", color = look.textPrimary)
                            GlassSwitch(checked = ipv6, onCheckedChange = if (isTv) null else { { ipv6 = it } })
                        }
                    }

                    if (routeChain == RouteChain.AETHER_FIREFOX) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    if (isTv) {
                                        Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) {
                                            firefoxFastRejectPorts = !firefoxFastRejectPorts
                                        }
                                    } else {
                                        Modifier
                                    }
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                stringResource(R.string.firefox_fast_reject_ports),
                                color = look.textPrimary,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            GlassSwitch(
                                checked = firefoxFastRejectPorts,
                                onCheckedChange = if (isTv) null else { { firefoxFastRejectPorts = it } },
                                modifier = Modifier.testTag("profile_firefox_fast_reject_ports_switch")
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .then(
                                if (isTv) {
                                    Modifier.tvFocusable(RoundedCornerShape(12.dp), 1.02f) {
                                        torUseBridges = !torUseBridges
                                    }
                                } else {
                                    Modifier
                                }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(tr("Use Custom Tor Bridges", "استفاده از پل‌های Tor"), color = look.textPrimary)
                        GlassSwitch(checked = torUseBridges, onCheckedChange = if (isTv) null else { { torUseBridges = it } })
                    }

                    AnimatedVisibility(visible = torUseBridges) {
                        OutlinedTextField(
                            value = torBridgesText,
                            onValueChange = { torBridgesText = it },
                            label = { Text("obfs4 / webtunnel bridges (1 per line)") },
                            minLines = 2,
                            maxLines = 4,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                        )
                    }
                }
            }

            // Section 4: DNS & Upstream
            GlassSectionHeader(title = stringResource(R.string.profiles_section_dns))
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(tr("DNS Mode", "حالت DNS"), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    GlassSegmented(
                        options = DnsMode.entries.map { it to it.name },
                        selected = dnsMode,
                        onSelect = { dnsMode = it }
                    )
                    OutlinedTextField(
                        value = dnsPrimary,
                        onValueChange = { dnsPrimary = it },
                        label = { Text(tr("Primary DNS (DoH / DoT / IP)", "DNS اصلی")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                    OutlinedTextField(
                        value = dnsSecondary,
                        onValueChange = { dnsSecondary = it },
                        label = { Text(tr("Fallback DNS IP", "DNS دوم")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                    OutlinedTextField(
                        value = upstreamProxy,
                        onValueChange = { upstreamProxy = it },
                        label = { Text(tr("Upstream Proxy URI (optional)", "پروکسی بالادستی (اختیاری)")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                    OutlinedTextField(
                        value = extraArgs,
                        onValueChange = { extraArgs = it },
                        label = { Text(tr("Extra Core Args (validated)", "پارامترهای اضافی هسته")) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                }
            }

            // Collapsible Advanced section (Opener)
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .tvFocusable(shape = RoundedCornerShape(12.dp), scaleOnFocus = 1.01f) {
                                advancedExpanded = !advancedExpanded
                            }
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .testTag("profile_advanced_toggle"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.profiles_section_advanced),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = look.textPrimary
                        )
                        Icon(
                            imageVector = if (advancedExpanded) GlassIcons.Up else GlassIcons.Down,
                            contentDescription = null,
                            tint = look.textSecondary
                        )
                    }
                    AnimatedVisibility(visible = advancedExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = stringResource(R.string.profile_opener_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = look.textSecondary
                            )
                            Text(
                                text = stringResource(R.string.profile_opener_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.warning
                            )
                            val openerOptions = listOf(
                                "" to stringResource(R.string.profile_opener_auto),
                                "stun" to "stun",
                                "quic-v2" to "quic-v2",
                                "off" to stringResource(R.string.profile_opener_off)
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                openerOptions.forEach { (value, label) ->
                                    GlassOptionPill(
                                        label = label,
                                        selected = opener == value,
                                        modifier = Modifier.testTag("opener_pill_${value.ifEmpty { "auto" }}"),
                                        onClick = { opener = value }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Section 5: Split Rules
            GlassSectionHeader(title = stringResource(R.string.profiles_section_rules))
            GlassCard(cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = directRules,
                        onValueChange = { directRules = it },
                        label = { Text(tr("Direct Rules (IP/CIDR/Domain/Port)", "قوانین مستقیم (بدون تونل)")) },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                    OutlinedTextField(
                        value = blockRules,
                        onValueChange = { blockRules = it },
                        label = { Text(tr("Block Rules", "قوانین مسدودسازی")) },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(14.dp),
                        colors = novaOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().tvFocusVisual(RoundedCornerShape(14.dp), 1.01f)
                    )
                }
            }

            if (validationError != null) {
                Text(
                    text = validationError!!,
                    color = look.danger,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        GlassDivider()
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            GlassCapsuleButton(
                text = tr("Cancel", "لغو"),
                onClick = onDismiss
            )
            Spacer(modifier = Modifier.width(10.dp))
            GlassCapsuleButton(
                text = tr("Save", "ذخیره"),
                prominent = true,
                onClick = validateAndSave,
                modifier = Modifier.testTag("save_profile_button")
            )
        }
    }
}

private enum class ExitCountryUiMode {
    OFF,
    PRESET,
    OTHER_CODE,
    PROXY
}
