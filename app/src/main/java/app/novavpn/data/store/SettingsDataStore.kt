package app.novavpn.data.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DigitMode
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.NovaBackupPayload
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators
import app.novavpn.ui.glass.WallpaperCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.util.UUID

private val Context.novaDataStore: DataStore<Preferences> by preferencesDataStore(name = "nova_vpn_settings")

object SettingsMigrator {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
    private val secureRandom = SecureRandom()

    data class LegacyScanCleanupHints(
        val schemaVersion: Int,
        val baseProfileId: String?,
        val scanCreatedProfileIds: Set<String>,
        val scanSetNoneProfileIds: Set<String>,
        val hasScanArtifacts: Boolean
    )

    data class CombinedMigrationResult(
        val settings: AppSettings,
        val profiles: List<VpnProfile>,
        val changed: Boolean,
        val migratedFirefoxSettings: FirefoxSettings? = null
    )

    fun generateRandomPorts(): Pair<Int, Int> {
        val socks = 20000 + secureRandom.nextInt(25000)
        return socks to (socks + 1)
    }

    internal fun extractLegacyScanCleanupHints(rawSettingsJson: String?): LegacyScanCleanupHints {
        if (rawSettingsJson.isNullOrBlank()) {
            return LegacyScanCleanupHints(
                schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                baseProfileId = null,
                scanCreatedProfileIds = emptySet(),
                scanSetNoneProfileIds = emptySet(),
                hasScanArtifacts = false
            )
        }
        return runCatching {
            val obj = json.parseToJsonElement(rawSettingsJson) as? JsonObject
            val version = obj?.get("schemaVersion")?.jsonPrimitive?.intOrNull ?: 1
            val baseProfileId = obj?.get("baseProfileId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val networkProfilesObj = obj?.get("networkProfiles") as? JsonObject
            val scanCreatedIds = mutableSetOf<String>()
            val scanSetNoneIds = mutableSetOf<String>()
            networkProfilesObj?.values?.forEach { elem ->
                val rec = elem as? JsonObject ?: return@forEach
                val pid = rec["profileId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (pid != null) {
                    scanCreatedIds += pid
                    val chosen = rec["chosenSettings"] as? JsonObject
                    val chosenObf = chosen?.get("obfuscation")?.jsonPrimitive?.contentOrNull
                    if (chosenObf == "NONE") {
                        scanSetNoneIds += pid
                    }
                }
            }
            val hasArtifacts = networkProfilesObj != null ||
                obj?.containsKey("baseProfileId") == true ||
                obj?.containsKey("autoApplyNetworkProfile") == true ||
                obj?.containsKey("autoQuickScanNewNetworks") == true
            LegacyScanCleanupHints(
                schemaVersion = version,
                baseProfileId = baseProfileId,
                scanCreatedProfileIds = scanCreatedIds,
                scanSetNoneProfileIds = scanSetNoneIds,
                hasScanArtifacts = hasArtifacts
            )
        }.getOrElse {
            LegacyScanCleanupHints(
                schemaVersion = 1,
                baseProfileId = null,
                scanCreatedProfileIds = emptySet(),
                scanSetNoneProfileIds = emptySet(),
                hasScanArtifacts = false
            )
        }
    }

    fun migrateSettingsJson(rawJson: String?, legacyVpnMode: String?, legacyWasOn: Boolean): AppSettings {
        if (rawJson.isNullOrBlank()) {
            val mode = when (legacyVpnMode) {
                "PROXY" -> VpnMode.PROXY_ONLY
                else -> VpnMode.VPN
            }
            val (socks, http) = generateRandomPorts()
            return AppSettings(
                schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                vpnMode = mode,
                localSocksPort = socks,
                localHttpPort = http,
                portsInitialized = true,
                wasVpnActiveBeforeKill = legacyWasOn,
                singBoxAutoMigrated = true,
                showSingBoxAutoNotice = false
            )
        }
        return runCatching {
            val obj = json.parseToJsonElement(rawJson) as? JsonObject
            val version = obj?.get("schemaVersion")?.jsonPrimitive?.intOrNull ?: 1
            val decoded = json.decodeFromString<AppSettings>(rawJson)
            val oldV14DefaultFallback = listOf(
                VpnProfile.CHATGPT_MASQUE_SNI,
                VpnProfile.LEGACY_DEFAULT_SNI,
                VpnProfile.ALT_MASQUE_SNI
            )
            val migratedSniFallback = when {
                decoded.sniFallbackList.isEmpty() -> VpnProfile.DEFAULT_SNI_FALLBACK_LIST
                version < 15 && decoded.sniFallbackList == oldV14DefaultFallback -> VpnProfile.DEFAULT_SNI_FALLBACK_LIST
                else -> decoded.sniFallbackList
            }
            val glassObj = obj?.get("glass") as? JsonObject
            val hasExplicitClarity = glassObj?.containsKey("clarity") == true
            val rawGlass = decoded.glass
            val migratedClarity = if (hasExplicitClarity) {
                rawGlass.clarity.coerceIn(0f, 1f)
            } else {
                clarityFromLegacyMaterial(rawGlass.material)
            }
            val cleanedWallpaper = if (rawGlass.wallpaperImage.isNotBlank() &&
                !WallpaperCatalog.isValidUserWallpaperId(rawGlass.wallpaperImage)
            ) {
                ""
            } else {
                rawGlass.wallpaperImage
            }
            val sanitizedGlass = sanitizeGlassPrefs(
                rawGlass.copy(
                    clarity = migratedClarity,
                    wallpaperImage = cleanedWallpaper
                )
            )
            val migratedAutoConnect = if (decoded.autoConnect.onUntrustedWifi) {
                decoded.autoConnect.copy(
                    onWifi = decoded.autoConnect.onWifi || true,
                    onUntrustedWifi = false
                )
            } else {
                decoded.autoConnect
            }
            if (version < AppSettings.CURRENT_SCHEMA_VERSION) {
                val safeSocks = if (decoded.localSocksPort in 1024..65535) decoded.localSocksPort else 10808
                val safeHttp = if (decoded.localHttpPort in 1024..65535 && decoded.localHttpPort != safeSocks) {
                    decoded.localHttpPort
                } else {
                    safeSocks + 1
                }
                decoded.copy(
                    schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                    digitMode = DigitMode.LATIN,
                    localSocksPort = safeSocks,
                    localHttpPort = safeHttp,
                    portsInitialized = true,
                    freshAfterDrop = if (version < 13) true else decoded.freshAfterDrop,
                    sniFallbackList = migratedSniFallback,
                    autoConnect = migratedAutoConnect,
                    useFullIranDatDirectList = if (version < 7) true else decoded.useFullIranDatDirectList,
                    applyGeoDirectOnChainedRoutes = if (version < 7) true else decoded.applyGeoDirectOnChainedRoutes,
                    autoHealEnabled = if (version < 9) true else decoded.autoHealEnabled,
                    glass = if (version < 10) {
                        sanitizedGlass.copy(connectControl = GlassConnectControl.ZED_GLASS)
                    } else {
                        sanitizedGlass
                    }
                )
            } else {
                decoded.copy(
                    digitMode = DigitMode.LATIN,
                    sniFallbackList = migratedSniFallback,
                    autoConnect = migratedAutoConnect,
                    glass = sanitizedGlass,
                    h3Opener = InputValidators.normalizeOpener(decoded.h3Opener)
                )
            }
        }.getOrElse {
            AppSettings(schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION, digitMode = DigitMode.LATIN)
        }
    }

    fun clarityFromLegacyMaterial(material: GlassMaterial): Float = when (material) {
        GlassMaterial.CLEAR -> 0.9f
        GlassMaterial.REGULAR -> 0.75f
        GlassMaterial.TINTED -> 0.4f
    }

    fun sanitizeGlassPrefs(glass: GlassPrefs): GlassPrefs = glass.copy(
        clarity = if (glass.clarity.isFinite()) glass.clarity.coerceIn(0f, 1f) else 0.75f,
        animationSpeed = if (glass.animationSpeed.isFinite()) glass.animationSpeed.coerceIn(0.5f, 2.0f) else 1.0f,
        interfaceScale = if (glass.interfaceScale.isFinite()) glass.interfaceScale.coerceIn(0.8f, 1.3f) else 1.0f
    )

    private fun extractFirefoxSettingsFromRawProfile(obj: JsonObject): FirefoxSettings {
        val routeRaw = obj["routeChain"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fxMode = obj["fxMode"]?.jsonPrimitive?.contentOrNull
        val fxCountry = obj["fxCountry"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fxTransport = obj["fxTransport"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fxIpVersion = obj["fxIpVersion"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fxFallback = obj["fxFallback"]?.jsonPrimitive?.booleanOrNull ?: true
        val fxAlertPercent = obj["fxAlertPercent"]?.jsonPrimitive?.intOrNull ?: FirefoxSettings.DEFAULT_ALERT_PERCENT
        val viaAether = routeRaw == "AETHER_FIREFOX"
        return FirefoxSettings(
            mode = FirefoxSettings.normalizeMode(fxMode),
            country = fxCountry,
            transport = fxTransport.ifBlank { FirefoxSettings.DEFAULT_TRANSPORT },
            ipVersion = fxIpVersion.ifBlank { FirefoxSettings.DEFAULT_IP_VERSION },
            viaAether = viaAether,
            fxFallback = fxFallback,
            alertPercent = fxAlertPercent,
            migratedFromProfile = true
        ).normalized().copy(migratedFromProfile = true)
    }

    internal data class ProfileCleanupOutcome(
        val profiles: List<VpnProfile>,
        val removedFirefoxProfiles: Boolean,
        val migratedFirefoxSettings: FirefoxSettings?
    )

    internal fun migrateProfilesWithFirefoxExtraction(
        rawJson: String?,
        schemaVersion: Int = 12,
        hints: LegacyScanCleanupHints = LegacyScanCleanupHints(
            schemaVersion = schemaVersion,
            baseProfileId = null,
            scanCreatedProfileIds = emptySet(),
            scanSetNoneProfileIds = emptySet(),
            hasScanArtifacts = false
        )
    ): ProfileCleanupOutcome {
        if (rawJson.isNullOrBlank()) {
            return ProfileCleanupOutcome(defaultProfiles(), removedFirefoxProfiles = false, migratedFirefoxSettings = null)
        }
        return runCatching {
            val rawArray = json.parseToJsonElement(rawJson) as? JsonArray
                ?: return ProfileCleanupOutcome(defaultProfiles(), removedFirefoxProfiles = false, migratedFirefoxSettings = null)
            var extractedFirefox: FirefoxSettings? = null
            var removedFx = false
            val filteredArray = JsonArray(
                rawArray.filter { elem ->
                    val obj = elem as? JsonObject ?: return@filter true
                    val route = obj["routeChain"]?.jsonPrimitive?.contentOrNull
                    val isFx = route == "FIREFOX" || route == "AETHER_FIREFOX"
                    if (isFx) {
                        removedFx = true
                        if (extractedFirefox == null) {
                            extractedFirefox = extractFirefoxSettingsFromRawProfile(obj)
                        }
                        false
                    } else {
                        true
                    }
                }
            )
            val parsed = json.decodeFromString<List<VpnProfile>>(filteredArray.toString())
                .filterNot { RouteChain.isFirefoxRoute(it.routeChain) }
            val resultProfiles = if (parsed.isEmpty()) {
                defaultProfiles()
            } else {
                val protectedIds = setOf(VpnProfile.PRESET_AETHER_ID, AppSettings.DEFAULT_PROFILE_ID)
                val cleaned = parsed.filterNot { profile ->
                    profile.id !in protectedIds && isScanCreatedProfile(profile, hints)
                }
                val nonEmpty = cleaned.ifEmpty { defaultProfiles() }
                val upgraded = if (schemaVersion < AppSettings.CURRENT_SCHEMA_VERSION) {
                    migrateLegacyDefaults(nonEmpty, hints)
                } else {
                    migrateValidateSecs(nonEmpty)
                }
                ensureIndependentAetherPreset(upgraded)
            }
            ProfileCleanupOutcome(
                profiles = resultProfiles,
                removedFirefoxProfiles = removedFx,
                migratedFirefoxSettings = extractedFirefox
            )
        }.getOrElse {
            ProfileCleanupOutcome(defaultProfiles(), removedFirefoxProfiles = false, migratedFirefoxSettings = null)
        }
    }

    fun migrateProfilesJson(
        rawJson: String?,
        schemaVersion: Int = 12,
        hints: LegacyScanCleanupHints = LegacyScanCleanupHints(
            schemaVersion = schemaVersion,
            baseProfileId = null,
            scanCreatedProfileIds = emptySet(),
            scanSetNoneProfileIds = emptySet(),
            hasScanArtifacts = false
        )
    ): List<VpnProfile> = migrateProfilesWithFirefoxExtraction(rawJson, schemaVersion, hints).profiles

    fun migrateSettingsAndProfiles(
        rawSettingsJson: String?,
        rawProfilesJson: String?,
        legacyVpnMode: String?,
        legacyWasOn: Boolean
    ): CombinedMigrationResult {
        val hints = extractLegacyScanCleanupHints(rawSettingsJson)
        var settings = migrateSettingsJson(rawSettingsJson, legacyVpnMode, legacyWasOn)
        val profileOutcome = migrateProfilesWithFirefoxExtraction(
            rawJson = rawProfilesJson,
            schemaVersion = hints.schemaVersion,
            hints = hints
        )
        val profiles = profileOutcome.profiles

        val survivingIds = profiles.mapTo(mutableSetOf()) { it.id }
        val activeStillPresent = settings.activeProfileId in survivingIds
        if (!activeStillPresent) {
            val restoredActive = when {
                hints.baseProfileId != null && hints.baseProfileId in survivingIds -> hints.baseProfileId
                VpnProfile.PRESET_AETHER_ID in survivingIds -> VpnProfile.PRESET_AETHER_ID
                else -> profiles.firstOrNull()?.id ?: VpnProfile.PRESET_AETHER_ID
            }
            settings = settings.copy(activeProfileId = restoredActive)
        }

        val rawWallpaperImage = runCatching {
            val obj = if (rawSettingsJson.isNullOrBlank()) null else json.parseToJsonElement(rawSettingsJson) as? JsonObject
            val glassObj = obj?.get("glass") as? JsonObject
            glassObj?.get("wallpaperImage")?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("")
        val wallpaperImageReset = rawWallpaperImage != settings.glass.wallpaperImage

        val rawUntrustedWifi = runCatching {
            val obj = if (rawSettingsJson.isNullOrBlank()) null else json.parseToJsonElement(rawSettingsJson) as? JsonObject
            val acObj = obj?.get("autoConnect") as? JsonObject
            acObj?.get("onUntrustedWifi")?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)

        val changed = rawSettingsJson.isNullOrBlank() ||
            hints.schemaVersion < AppSettings.CURRENT_SCHEMA_VERSION ||
            hints.hasScanArtifacts ||
            profileOutcome.removedFirefoxProfiles ||
            !activeStillPresent ||
            wallpaperImageReset ||
            rawUntrustedWifi

        return CombinedMigrationResult(
            settings = settings.copy(schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION),
            profiles = profiles,
            changed = changed,
            migratedFirefoxSettings = profileOutcome.migratedFirefoxSettings
        )
    }

    private fun isScanCreatedProfile(profile: VpnProfile, hints: LegacyScanCleanupHints): Boolean {
        if (profile.id in hints.scanCreatedProfileIds) return true
        if (profile.id.startsWith("netprofile-")) return true
        if (profile.name.endsWith(" (Tuned)") || profile.name.endsWith(" (Auto-Tuned)")) return true
        return false
    }

    /**
     * Migrates pre-v14 legacy profile defaults while preserving explicit custom values
     * and reverting scan-induced obfuscation=NONE back to AUTO.
     */
    internal fun migrateLegacyDefaults(
        profiles: List<VpnProfile>,
        hints: LegacyScanCleanupHints
    ): List<VpnProfile> = profiles.map { profile ->
        val migratedValidate = if (profile.validateSecs == VpnProfile.LEGACY_VALIDATE_SECS) {
            VpnProfile.DEFAULT_VALIDATE_SECS
        } else {
            profile.validateSecs
        }
        val migratedMtu = if (profile.mtu == VpnProfile.LEGACY_MTU) {
            VpnProfile.DEFAULT_MTU
        } else {
            profile.mtu
        }
        val migratedTcpBuffer = if (profile.tcpBufferKb == VpnProfile.LEGACY_TCP_BUFFER_KB) {
            VpnProfile.DEFAULT_TCP_BUFFER_KB
        } else {
            profile.tcpBufferKb
        }
        val migratedPing = if (profile.pingIntervalSec == VpnProfile.LEGACY_PING_INTERVAL_SEC) {
            VpnProfile.DEFAULT_PING_INTERVAL_SEC
        } else {
            profile.pingIntervalSec
        }
        val migratedScan = if (profile.scanLevel == VpnProfile.LEGACY_SCAN_LEVEL) {
            VpnProfile.DEFAULT_SCAN_LEVEL
        } else {
            profile.scanLevel
        }
        val migratedObfuscation = when {
            profile.obfuscation == ObfuscationProfile.NONE &&
                (profile.id in hints.scanSetNoneProfileIds || hints.schemaVersion in 11..12) ->
                ObfuscationProfile.AUTO
            (profile.id == VpnProfile.PRESET_AETHER_ID || profile.id == "preset-aether-masque") &&
                profile.obfuscation == ObfuscationProfile.QUIC_TLS_CAMO ->
                ObfuscationProfile.AUTO
            else -> profile.obfuscation
        }
        val migratedSni = when {
            profile.masqueSni.isBlank() -> VpnProfile.DEFAULT_MASQUE_SNI
            hints.schemaVersion < 15 && profile.masqueSni.trim().equals(VpnProfile.CHATGPT_MASQUE_SNI, ignoreCase = true) ->
                VpnProfile.DEFAULT_MASQUE_SNI
            else -> profile.masqueSni.trim()
        }
        val migratedName = if (app.novavpn.domain.model.ProfileNaming.isGenericLabel(profile.name)) {
            app.novavpn.domain.model.ProfileNaming.autoName(profile)
        } else {
            profile.name
        }
        profile.copy(
            name = migratedName,
            validateSecs = migratedValidate,
            mtu = migratedMtu,
            tcpBufferKb = migratedTcpBuffer,
            pingIntervalSec = migratedPing,
            scanLevel = migratedScan,
            obfuscation = migratedObfuscation,
            masqueSni = migratedSni,
            masqueSniList = InputValidators.normalizeMasqueSniList(profile.masqueSniList),
            exitCountry = InputValidators.normalizeExitCountry(
                profile.exitCountry.ifBlank {
                    profile.legacyExitCountryH3.ifBlank {
                        profile.psiphonRegion.takeUnless { it.equals("AUTO", ignoreCase = true) }.orEmpty()
                    }
                }
            ),
            legacyExitCountryH3 = "",
            goolNat64 = InputValidators.normalizeNat64(profile.goolNat64),
            opener = InputValidators.normalizeOpener(profile.opener)
        )
    }

    /**
     * v1.0.5 persisted validateSecs=5 for every profile (encodeDefaults). Real-device logs show healthy
     * gateways needing 5.7-7.8s for the data-plane probe, so 5 caused false rejections. Only the old
     * default is bumped; any other value was chosen by the user and is kept.
     */
    internal fun migrateValidateSecs(profiles: List<VpnProfile>): List<VpnProfile> =
        profiles.map {
            if (it.validateSecs == VpnProfile.LEGACY_VALIDATE_SECS) {
                it.copy(validateSecs = VpnProfile.DEFAULT_VALIDATE_SECS)
            } else {
                it
            }
        }

    internal fun migrateTunEnginePreference(
        settings: AppSettings,
        singBoxAvailable: Boolean
    ): Pair<AppSettings, Boolean> {
        if (!singBoxAvailable && settings.tunEnginePreference == TunEnginePreference.SINGBOX_ONLY) {
            return settings.copy(tunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV) to true
        }
        if (singBoxAvailable && !settings.singBoxAutoMigrated) {
            val showNotice = settings.tunEnginePreference == TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV
            return settings.copy(
                singBoxAutoMigrated = true,
                showSingBoxAutoNotice = settings.showSingBoxAutoNotice || showNotice
            ) to true
        }
        return settings to false
    }

    private fun ensureIndependentAetherPreset(profiles: List<VpnProfile>): List<VpnProfile> {
        val hasIndependentAether = profiles.any { it.id == VpnProfile.PRESET_AETHER_ID }
        val normalized = profiles.map { profile ->
            if (profile.id == VpnProfile.PRESET_AETHER_ID && profile.requiresCountry) {
                profile.copy(requiresCountry = false, psiphonRegion = "")
            } else {
                profile
            }
        }
        return if (hasIndependentAether) {
            normalized
        } else {
            val insertAt = if (normalized.firstOrNull()?.id == AppSettings.DEFAULT_PROFILE_ID) 1 else 0
            normalized.toMutableList().apply {
                add(insertAt, independentAetherPreset())
            }
        }
    }

    fun independentAetherPreset(): VpnProfile = VpnProfile(
        id = VpnProfile.PRESET_AETHER_ID,
        name = "Aether",
        routeChain = RouteChain.AETHER,
        aetherProtocol = AetherProtocol.MASQUE,
        masqueOverH2 = true,
        obfuscation = ObfuscationProfile.AUTO,
        psiphonRegion = "",
        requiresCountry = false,
        mtu = VpnProfile.DEFAULT_MTU
    )

    fun defaultProfiles(): List<VpnProfile> = listOf(
        VpnProfile(
            id = AppSettings.DEFAULT_PROFILE_ID,
            name = "Nova Smart (Auto)",
            routeChain = RouteChain.SMART_AUTO,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            obfuscation = ObfuscationProfile.AUTO,
            mtu = VpnProfile.DEFAULT_MTU
        ),
        independentAetherPreset(),
        VpnProfile(
            id = "preset-aether-masque",
            name = "Aether · MASQUE",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            obfuscation = ObfuscationProfile.AUTO,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = VpnProfile.DEFAULT_MTU
        ),
        VpnProfile(
            id = "preset-aether-wg",
            name = "Aether · WireGuard",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.WIREGUARD,
            obfuscation = ObfuscationProfile.WIREGUARD_NOISE,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = VpnProfile.DEFAULT_MTU
        ),
        VpnProfile(
            id = "preset-aether-psiphon",
            name = "Aether → Psiphon",
            routeChain = RouteChain.AETHER_PSIPHON,
            aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
            masqueOverH2 = true,
            psiphonRegion = "AUTO",
            requiresCountry = true,
            mtu = VpnProfile.DEFAULT_MTU
        ),
        VpnProfile(
            id = "preset-psiphon-reverse",
            name = "Psiphon → Aether",
            routeChain = RouteChain.PSIPHON_REVERSE,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            psiphonRegion = "AUTO",
            requiresCountry = true,
            mtu = VpnProfile.DEFAULT_MTU
        ),
        VpnProfile(
            id = "preset-aether-tor",
            name = "Aether → Tor",
            routeChain = RouteChain.AETHER_TOR,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            torUseBridges = false,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = VpnProfile.DEFAULT_MTU
        ),
        VpnProfile(
            id = "preset-tor-reverse",
            name = "Tor → Aether",
            routeChain = RouteChain.TOR_REVERSE,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            torUseBridges = false,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = VpnProfile.DEFAULT_MTU
        )
    )
}

class SettingsRepository(
    private val context: Context,
    private val firefoxSettingsRepository: FirefoxSettingsRepository? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
        coerceInputValues = true
    }
    private val exportJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
        coerceInputValues = true
    }
    private val mutex = Mutex()

    @Volatile
    private var startupMigrated = false

    private object Keys {
        val SCHEMA_VERSION = intPreferencesKey("schema_version")
        val SETTINGS_JSON = stringPreferencesKey("settings_json")
        val PROFILES_JSON = stringPreferencesKey("profiles_json")
        val WAS_VPN_ACTIVE = booleanPreferencesKey("was_vpn_active")
        val LEGACY_MODE = stringPreferencesKey("vpn_mode")
    }

    val settingsFlow: Flow<AppSettings> = context.novaDataStore.data
        .map { prefs ->
            Triple(
                prefs[Keys.SETTINGS_JSON],
                prefs[Keys.LEGACY_MODE],
                prefs[Keys.WAS_VPN_ACTIVE] ?: false
            )
        }
        .distinctUntilChanged()
        .map { (rawJson, legacyMode, legacyWasOn) ->
            SettingsMigrator.migrateSettingsJson(
                rawJson = rawJson,
                legacyVpnMode = legacyMode,
                legacyWasOn = legacyWasOn
            )
        }

    val profilesFlow: Flow<List<VpnProfile>> = context.novaDataStore.data
        .map { prefs ->
            prefs[Keys.SETTINGS_JSON] to prefs[Keys.PROFILES_JSON]
        }
        .distinctUntilChanged()
        .map { (rawSettingsJson, rawProfilesJson) ->
            val hints = SettingsMigrator.extractLegacyScanCleanupHints(rawSettingsJson)
            SettingsMigrator.migrateProfilesJson(
                rawJson = rawProfilesJson,
                schemaVersion = hints.schemaVersion,
                hints = hints
            )
        }

    suspend fun runStartupMigrationsIfNeeded() {
        if (startupMigrated) return
        var migratedFx: FirefoxSettings? = null
        mutex.withLock {
            if (startupMigrated) return
            context.novaDataStore.edit { prefs ->
                val result = SettingsMigrator.migrateSettingsAndProfiles(
                    rawSettingsJson = prefs[Keys.SETTINGS_JSON],
                    rawProfilesJson = prefs[Keys.PROFILES_JSON],
                    legacyVpnMode = prefs[Keys.LEGACY_MODE],
                    legacyWasOn = prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                migratedFx = result.migratedFirefoxSettings
                if (result.changed || prefs[Keys.PROFILES_JSON].isNullOrBlank()) {
                    prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                    prefs[Keys.SETTINGS_JSON] = json.encodeToString(result.settings)
                    prefs[Keys.PROFILES_JSON] = json.encodeToString(result.profiles)
                    prefs[Keys.WAS_VPN_ACTIVE] = result.settings.wasVpnActiveBeforeKill
                }
            }
            startupMigrated = true
        }
        migratedFx?.let { fx ->
            firefoxSettingsRepository?.applyMigratedFromProfileIfNeeded(fx)
        }
    }

    suspend fun getSettings(): AppSettings {
        runStartupMigrationsIfNeeded()
        return settingsFlow.first()
    }

    suspend fun getProfiles(): List<VpnProfile> {
        runStartupMigrationsIfNeeded()
        return profilesFlow.first()
    }

    suspend fun getActiveProfile(): VpnProfile {
        runStartupMigrationsIfNeeded()
        val settings = settingsFlow.first()
        val profiles = profilesFlow.first()
        return profiles.firstOrNull { it.id == settings.activeProfileId }
            ?: profiles.firstOrNull()
            ?: SettingsMigrator.defaultProfiles().first()
    }

    suspend fun ensurePerInstallRandomPorts() {
        runStartupMigrationsIfNeeded()
        updateSettings { current ->
            if (current.portsInitialized) current
            else {
                val socks = if (current.localSocksPort in 1024..65535) current.localSocksPort else 10808
                val http = if (current.localHttpPort in 1024..65535 && current.localHttpPort != socks) {
                    current.localHttpPort
                } else {
                    if (socks < 65535) socks + 1 else socks - 1
                }
                current.copy(
                    localSocksPort = socks,
                    localHttpPort = http,
                    portsInitialized = true,
                    customPortsFixed = true
                )
            }
        }
    }

    suspend fun ensureFixedSocksCredentials(): app.novavpn.core.SessionProxyAuth {
        var result: app.novavpn.core.SessionProxyAuth? = null
        updateSettings { current ->
            if (current.fixedSocksUser.isNotBlank() && current.fixedSocksPass.isNotBlank()) {
                result = app.novavpn.core.SessionProxyAuth(current.fixedSocksUser, current.fixedSocksPass)
                current
            } else {
                val generated = app.novavpn.core.SessionProxyAuth.generate()
                result = generated
                current.copy(
                    fixedSocksUser = generated.username,
                    fixedSocksPass = generated.password
                )
            }
        }
        return result ?: app.novavpn.core.SessionProxyAuth.generate()
    }

    suspend fun regenerateFixedSocksCredentials(): app.novavpn.core.SessionProxyAuth {
        val generated = app.novavpn.core.SessionProxyAuth.generate()
        updateSettings { current ->
            current.copy(
                fixedSocksUser = generated.username,
                fixedSocksPass = generated.password
            )
        }
        return generated
    }

    suspend fun migrateUnavailableTunEngineIfNeeded(
        singBoxAvailable: Boolean = SingBoxTunEngine.isAvailable()
    ) {
        runStartupMigrationsIfNeeded()
        var migrated = false
        updateSettings { current ->
            val (next, changed) = SettingsMigrator.migrateTunEnginePreference(current, singBoxAvailable)
            if (changed) migrated = true
            next
        }
        if (migrated) {
            if (!singBoxAvailable) {
                LogRepository.i(
                    "Settings",
                    "Migrated tunEnginePreference from SINGBOX_ONLY to AUTO (hev-socks5-tunnel) because libbox is unavailable"
                )
            } else {
                LogRepository.i(
                    "Settings",
                    "Completed one-time sing-box Auto engine availability check"
                )
            }
        }
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        mutex.withLock {
            context.novaDataStore.edit { prefs ->
                val result = SettingsMigrator.migrateSettingsAndProfiles(
                    rawSettingsJson = prefs[Keys.SETTINGS_JSON],
                    rawProfilesJson = prefs[Keys.PROFILES_JSON],
                    legacyVpnMode = prefs[Keys.LEGACY_MODE],
                    legacyWasOn = prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                if (result.changed) {
                    prefs[Keys.PROFILES_JSON] = json.encodeToString(result.profiles)
                }
                val updated = transform(result.settings).copy(schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION)
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(updated)
                prefs[Keys.WAS_VPN_ACTIVE] = updated.wasVpnActiveBeforeKill
            }
            startupMigrated = true
        }
    }

    suspend fun setVpnActiveState(active: Boolean) {
        updateSettings { it.copy(wasVpnActiveBeforeKill = active, wasFirefoxActiveBeforeKill = if (active) false else it.wasFirefoxActiveBeforeKill) }
    }

    suspend fun setFirefoxActiveState(active: Boolean) {
        updateSettings { it.copy(wasFirefoxActiveBeforeKill = active, wasVpnActiveBeforeKill = if (active) false else it.wasVpnActiveBeforeKill) }
    }

    suspend fun saveProfile(profile: VpnProfile, setActive: Boolean = false) {
        mutex.withLock {
            context.novaDataStore.edit { prefs ->
                val result = SettingsMigrator.migrateSettingsAndProfiles(
                    rawSettingsJson = prefs[Keys.SETTINGS_JSON],
                    rawProfilesJson = prefs[Keys.PROFILES_JSON],
                    legacyVpnMode = prefs[Keys.LEGACY_MODE],
                    legacyWasOn = prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                val list = result.profiles.toMutableList()
                val idx = list.indexOfFirst { it.id == profile.id }
                val stamped = profile.copy(
                    masqueSni = profile.masqueSni.trim(),
                    masqueSniList = InputValidators.normalizeMasqueSniList(profile.masqueSniList),
                    exitCountry = InputValidators.normalizeExitCountry(profile.effectiveExitCountry),
                    legacyExitCountryH3 = "",
                    goolNat64 = InputValidators.normalizeNat64(profile.goolNat64),
                    opener = InputValidators.normalizeOpener(profile.opener),
                    updatedAtEpochMs = System.currentTimeMillis()
                )
                if (idx >= 0) list[idx] = stamped else list.add(stamped)
                prefs[Keys.PROFILES_JSON] = json.encodeToString(list)
                val nextSettings = if (setActive) {
                    result.settings.copy(activeProfileId = stamped.id)
                } else {
                    result.settings
                }
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(nextSettings)
            }
            startupMigrated = true
        }
    }

    suspend fun duplicateProfile(id: String): VpnProfile? {
        val current = getProfiles().firstOrNull { it.id == id } ?: return null
        val copy = current.copy(
            id = UUID.randomUUID().toString(),
            name = "${current.name} (Copy)",
            updatedAtEpochMs = System.currentTimeMillis()
        )
        saveProfile(copy, setActive = false)
        return copy
    }

    suspend fun deleteProfile(id: String) {
        mutex.withLock {
            context.novaDataStore.edit { prefs ->
                val result = SettingsMigrator.migrateSettingsAndProfiles(
                    rawSettingsJson = prefs[Keys.SETTINGS_JSON],
                    rawProfilesJson = prefs[Keys.PROFILES_JSON],
                    legacyVpnMode = prefs[Keys.LEGACY_MODE],
                    legacyWasOn = prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                val list = result.profiles.toMutableList()
                if (list.size <= 1) return@edit
                list.removeAll { it.id == id }
                prefs[Keys.PROFILES_JSON] = json.encodeToString(list)
                val currentSettings = result.settings
                val updatedSettings = if (currentSettings.activeProfileId == id) {
                    currentSettings.copy(activeProfileId = list.firstOrNull()?.id ?: VpnProfile.PRESET_AETHER_ID)
                } else {
                    currentSettings
                }
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(updatedSettings)
            }
            startupMigrated = true
        }
    }

    suspend fun exportBackupJson(): String {
        val payload = NovaBackupPayload(
            settings = getSettings(),
            profiles = getProfiles()
        )
        return exportJson.encodeToString(payload)
    }

    suspend fun importBackupJson(raw: String): Result<Unit> = runCatching {
        val payload = json.decodeFromString<NovaBackupPayload>(raw)
        mutex.withLock {
            context.novaDataStore.edit { prefs ->
                val filtered = payload.profiles
                    .filterNot { RouteChain.isFirefoxRoute(it.routeChain) }
                    .map { p ->
                        p.copy(
                            masqueSni = p.masqueSni.trim(),
                            masqueSniList = InputValidators.normalizeMasqueSniList(p.masqueSniList),
                            exitCountry = InputValidators.normalizeExitCountry(p.effectiveExitCountry),
                            legacyExitCountryH3 = "",
                            goolNat64 = InputValidators.normalizeNat64(p.goolNat64),
                            opener = InputValidators.normalizeOpener(p.opener)
                        )
                    }
                val validProfiles = filtered.ifEmpty { SettingsMigrator.defaultProfiles() }
                val activeId = if (validProfiles.any { it.id == payload.settings.activeProfileId }) {
                    payload.settings.activeProfileId
                } else {
                    validProfiles.firstOrNull()?.id ?: VpnProfile.PRESET_AETHER_ID
                }
                val cleanGlass = SettingsMigrator.sanitizeGlassPrefs(
                    if (payload.settings.glass.wallpaperImage.isNotBlank() &&
                        !WallpaperCatalog.isValidUserWallpaperId(payload.settings.glass.wallpaperImage)
                    ) {
                        payload.settings.glass.copy(wallpaperImage = "")
                    } else {
                        payload.settings.glass
                    }
                )
                val cleanSettings = payload.settings.copy(
                    schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                    digitMode = DigitMode.LATIN,
                    activeProfileId = activeId,
                    glass = cleanGlass,
                    h3Opener = InputValidators.normalizeOpener(payload.settings.h3Opener),
                    wasVpnActiveBeforeKill = false,
                    wasFirefoxActiveBeforeKill = false
                )
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(cleanSettings)
                prefs[Keys.PROFILES_JSON] = json.encodeToString(validProfiles)
            }
            startupMigrated = true
        }
    }
}
