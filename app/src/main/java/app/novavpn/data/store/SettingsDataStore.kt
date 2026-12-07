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
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.NovaBackupPayload
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

    fun generateRandomPorts(): Pair<Int, Int> {
        val socks = 20000 + secureRandom.nextInt(25000)
        return socks to (socks + 1)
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
            if (version < AppSettings.CURRENT_SCHEMA_VERSION) {
                val safeSocks = if (decoded.localSocksPort in 1024..65535) decoded.localSocksPort else 10808
                val safeHttp = if (decoded.localHttpPort in 1024..65535 && decoded.localHttpPort != safeSocks) {
                    decoded.localHttpPort
                } else {
                    safeSocks + 1
                }
                decoded.copy(
                    schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                    localSocksPort = safeSocks,
                    localHttpPort = safeHttp,
                    portsInitialized = true,
                    useFullIranDatDirectList = if (version < 7) true else decoded.useFullIranDatDirectList,
                    applyGeoDirectOnChainedRoutes = if (version < 7) true else decoded.applyGeoDirectOnChainedRoutes,
                    autoHealEnabled = if (version < 9) true else decoded.autoHealEnabled,
                    autoApplyNetworkProfile = if (version < 11) true else decoded.autoApplyNetworkProfile,
                    autoQuickScanNewNetworks = if (version < 12) false else decoded.autoQuickScanNewNetworks,
                    baseProfileId = if (version < 12) decoded.activeProfileId else decoded.baseProfileId,
                    glass = if (version < 10) {
                        decoded.glass.copy(connectControl = GlassConnectControl.ZED_GLASS)
                    } else {
                        decoded.glass
                    }
                )
            } else {
                decoded
            }
        }.getOrElse {
            AppSettings(schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION)
        }
    }

    fun migrateProfilesJson(rawJson: String?): List<VpnProfile> {
        if (rawJson.isNullOrBlank()) return defaultProfiles()
        return runCatching {
            val parsed = json.decodeFromString<List<VpnProfile>>(rawJson)
            if (parsed.isEmpty()) {
                defaultProfiles()
            } else {
                ensureIndependentAetherPreset(migrateValidateSecs(parsed))
            }
        }.getOrElse { defaultProfiles() }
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

    /**
     * - When `libbox.aar` is not bundled, an older preference of [TunEnginePreference.SINGBOX_ONLY]
     *   would fail if not routed to `hev-socks5-tunnel`; automatically migrate it to
     *   [TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV].
     * - When `libbox.aar` IS bundled, migrate existing Auto users once by showing the informational
     *   notice (`Auto now uses sing-box`), while explicit `HEV_SOCKS5_ONLY` / `HEV_SOCKS5_TCP_ONLY`
     *   choices remain untouched.
     */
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
        obfuscation = ObfuscationProfile.QUIC_TLS_CAMO,
        psiphonRegion = "",
        requiresCountry = false,
        mtu = 1280
    )

    fun defaultProfiles(): List<VpnProfile> = listOf(
        VpnProfile(
            id = AppSettings.DEFAULT_PROFILE_ID,
            name = "Nova Smart (Auto)",
            routeChain = RouteChain.SMART_AUTO,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            obfuscation = ObfuscationProfile.AUTO,
            mtu = 1280
        ),
        independentAetherPreset(),
        VpnProfile(
            id = "preset-aether-masque",
            name = "Aether · MASQUE",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            obfuscation = ObfuscationProfile.QUIC_TLS_CAMO,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = 1280
        ),
        VpnProfile(
            id = "preset-aether-wg",
            name = "Aether · WireGuard",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.WIREGUARD,
            obfuscation = ObfuscationProfile.WIREGUARD_NOISE,
            requiresCountry = false,
            psiphonRegion = "",
            mtu = 1280
        ),
        VpnProfile(
            id = "preset-aether-psiphon",
            name = "Aether → Psiphon",
            routeChain = RouteChain.AETHER_PSIPHON,
            aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
            masqueOverH2 = true,
            psiphonRegion = "AUTO",
            requiresCountry = true,
            mtu = 1280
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
            mtu = 1280
        )
    )
}

class SettingsRepository(private val context: Context) {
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
        .map { prefs -> prefs[Keys.PROFILES_JSON] }
        .distinctUntilChanged()
        .map { rawJson -> SettingsMigrator.migrateProfilesJson(rawJson) }

    suspend fun getSettings(): AppSettings = settingsFlow.first()

    suspend fun getProfiles(): List<VpnProfile> = profilesFlow.first()

    suspend fun getActiveProfile(): VpnProfile {
        val settings = getSettings()
        val profiles = getProfiles()
        return profiles.firstOrNull { it.id == settings.activeProfileId } ?: profiles.first()
    }

    suspend fun ensurePerInstallRandomPorts() {
        updateSettings { current ->
            if (current.portsInitialized) current
            else {
                val (socks, http) = SettingsMigrator.generateRandomPorts()
                current.copy(localSocksPort = socks, localHttpPort = http, portsInitialized = true)
            }
        }
    }

    suspend fun migrateUnavailableTunEngineIfNeeded(
        singBoxAvailable: Boolean = SingBoxTunEngine.isAvailable()
    ) {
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
                val current = SettingsMigrator.migrateSettingsJson(
                    rawJson = prefs[Keys.SETTINGS_JSON],
                    legacyVpnMode = prefs[Keys.LEGACY_MODE],
                    legacyWasOn = prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                val updated = transform(current).copy(schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION)
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(updated)
                prefs[Keys.WAS_VPN_ACTIVE] = updated.wasVpnActiveBeforeKill
            }
        }
    }

    suspend fun setVpnActiveState(active: Boolean) {
        updateSettings { it.copy(wasVpnActiveBeforeKill = active) }
    }

    suspend fun saveProfile(profile: VpnProfile, setActive: Boolean = false) {
        mutex.withLock {
            context.novaDataStore.edit { prefs ->
                val list = SettingsMigrator.migrateProfilesJson(prefs[Keys.PROFILES_JSON]).toMutableList()
                val idx = list.indexOfFirst { it.id == profile.id }
                val stamped = profile.copy(updatedAtEpochMs = System.currentTimeMillis())
                if (idx >= 0) list[idx] = stamped else list.add(stamped)
                prefs[Keys.PROFILES_JSON] = json.encodeToString(list)
                if (setActive) {
                    val currentSettings = SettingsMigrator.migrateSettingsJson(
                        prefs[Keys.SETTINGS_JSON],
                        prefs[Keys.LEGACY_MODE],
                        prefs[Keys.WAS_VPN_ACTIVE] ?: false
                    )
                    prefs[Keys.SETTINGS_JSON] = json.encodeToString(
                        currentSettings.copy(activeProfileId = stamped.id)
                    )
                }
            }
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
                val list = SettingsMigrator.migrateProfilesJson(prefs[Keys.PROFILES_JSON]).toMutableList()
                if (list.size <= 1) return@edit
                list.removeAll { it.id == id }
                prefs[Keys.PROFILES_JSON] = json.encodeToString(list)
                val currentSettings = SettingsMigrator.migrateSettingsJson(
                    prefs[Keys.SETTINGS_JSON],
                    prefs[Keys.LEGACY_MODE],
                    prefs[Keys.WAS_VPN_ACTIVE] ?: false
                )
                if (currentSettings.activeProfileId == id) {
                    prefs[Keys.SETTINGS_JSON] = json.encodeToString(
                        currentSettings.copy(activeProfileId = list.first().id)
                    )
                }
            }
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
                val validProfiles = payload.profiles.ifEmpty { SettingsMigrator.defaultProfiles() }
                val activeId = if (validProfiles.any { it.id == payload.settings.activeProfileId }) {
                    payload.settings.activeProfileId
                } else {
                    validProfiles.first().id
                }
                val cleanSettings = payload.settings.copy(
                    schemaVersion = AppSettings.CURRENT_SCHEMA_VERSION,
                    activeProfileId = activeId,
                    wasVpnActiveBeforeKill = false
                )
                prefs[Keys.SCHEMA_VERSION] = AppSettings.CURRENT_SCHEMA_VERSION
                prefs[Keys.SETTINGS_JSON] = json.encodeToString(cleanSettings)
                prefs[Keys.PROFILES_JSON] = json.encodeToString(validProfiles)
            }
        }
    }
}
