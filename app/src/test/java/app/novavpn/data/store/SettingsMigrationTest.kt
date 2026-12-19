package app.novavpn.data.store

import app.novavpn.core.tun.TunEngineManager
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsMigrationTest {

    @Test
    fun `migrates legacy pre-JSON proxy preferences into v8 schema with random ports`() {
        val migrated = SettingsMigrator.migrateSettingsJson(
            rawJson = null,
            legacyVpnMode = "PROXY",
            legacyWasOn = true
        )
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
        assertEquals(VpnMode.PROXY_ONLY, migrated.vpnMode)
        assertTrue(migrated.wasVpnActiveBeforeKill)
        assertTrue(migrated.portsInitialized)
        assertTrue(migrated.singBoxAutoMigrated)
        assertFalse(migrated.showSingBoxAutoNotice)
        assertEquals(10, migrated.pauseAutoStopMinutes)
        assertTrue(migrated.localSocksPort in 20000..44999)
        assertEquals(migrated.localSocksPort + 1, migrated.localHttpPort)
    }

    @Test
    fun `migrates schema v1 JSON preserving user settings and clamping invalid ports`() {
        val v1Json = """
            {
              "schemaVersion": 1,
              "vpnMode": "VPN",
              "localSocksPort": 80,
              "localHttpPort": 10809,
              "keepTunOnReconnect": false,
              "activeProfileId": "custom-id-1"
            }
        """.trimIndent()

        val migrated = SettingsMigrator.migrateSettingsJson(v1Json, null, false)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
        assertEquals(10808, migrated.localSocksPort) // clamped from privileged 80 to 10808
        assertEquals(10809, migrated.localHttpPort)
        assertEquals(false, migrated.keepTunOnReconnect)
        assertTrue(migrated.portsInitialized)
        assertEquals("custom-id-1", migrated.activeProfileId)
    }

    @Test
    fun `generateRandomPorts yields valid distinct unprivileged ports`() {
        repeat(20) {
            val (socks, http) = SettingsMigrator.generateRandomPorts()
            assertTrue(socks in 20000..44999)
            assertEquals(socks + 1, http)
        }
    }

    @Test
    fun `falls back cleanly on corrupted profiles JSON`() {
        val profiles = SettingsMigrator.migrateProfilesJson("{not valid json")
        assertTrue(profiles.isNotEmpty())
        assertEquals(AppSettings.DEFAULT_PROFILE_ID, profiles.first().id)
    }

    @Test
    fun `defaultProfiles includes country-independent Aether preset`() {
        val profiles = SettingsMigrator.defaultProfiles()
        val aether = profiles.firstOrNull { it.id == VpnProfile.PRESET_AETHER_ID }
        assertNotNull(aether)
        assertEquals("Aether", aether!!.name)
        assertEquals(RouteChain.AETHER, aether.routeChain)
        assertFalse(aether.requiresCountry)
        assertTrue(aether.isCountryIndependent)
    }

    @Test
    fun `migrateProfilesJson backfills independent Aether preset into older user profile lists`() {
        val legacyProfilesJson = """
            [
              {
                "id": "custom-user-1",
                "name": "My Psiphon",
                "routeChain": "AETHER_PSIPHON",
                "psiphonRegion": "DE"
              }
            ]
        """.trimIndent()
        val migrated = SettingsMigrator.migrateProfilesJson(legacyProfilesJson)
        assertEquals(2, migrated.size)
        assertTrue(migrated.any { it.id == "custom-user-1" && it.requiresCountry })
        val aether = migrated.firstOrNull { it.id == VpnProfile.PRESET_AETHER_ID }
        assertNotNull(aether)
        assertEquals("Aether", aether!!.name)
        assertFalse(aether.requiresCountry)
        assertTrue(aether.isCountryIndependent)
    }

    @Test
    fun `migrates the old validateSecs default of 5 to 8 and keeps user-chosen values`() {
        val profiles = listOf(
            VpnProfile(id = "legacy", name = "Legacy", validateSecs = VpnProfile.LEGACY_VALIDATE_SECS),
            VpnProfile(id = "custom", name = "Custom", validateSecs = 12),
            VpnProfile(id = "new", name = "New")
        )
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val raw = json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(VpnProfile.serializer()),
            profiles
        )

        val migrated = SettingsMigrator.migrateProfilesJson(raw).associateBy { it.id }

        assertEquals(VpnProfile.DEFAULT_VALIDATE_SECS, migrated.getValue("legacy").validateSecs)
        assertEquals(12, migrated.getValue("custom").validateSecs)
        assertEquals(VpnProfile.DEFAULT_VALIDATE_SECS, migrated.getValue("new").validateSecs)
        assertEquals(8, VpnProfile.DEFAULT_VALIDATE_SECS)
    }

    @Test
    fun `migrates SINGBOX_ONLY to AUTO when libbox is missing and performs one-time AUTO notice migration when available`() {
        val (migrated, changed) = SettingsMigrator.migrateTunEnginePreference(
            AppSettings(tunEnginePreference = TunEnginePreference.SINGBOX_ONLY),
            singBoxAvailable = false
        )
        assertTrue(changed)
        assertEquals(TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV, migrated.tunEnginePreference)

        val (unchangedWhenPresent, changedPresent) = SettingsMigrator.migrateTunEnginePreference(
            AppSettings(tunEnginePreference = TunEnginePreference.SINGBOX_ONLY),
            singBoxAvailable = true
        )
        assertTrue(changedPresent)
        assertTrue(unchangedWhenPresent.singBoxAutoMigrated)
        assertFalse(unchangedWhenPresent.showSingBoxAutoNotice)
        assertEquals(TunEnginePreference.SINGBOX_ONLY, unchangedWhenPresent.tunEnginePreference)

        val (explicitHevMigrated, changedExplicitHev) = SettingsMigrator.migrateTunEnginePreference(
            AppSettings(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY),
            singBoxAvailable = true
        )
        assertTrue(changedExplicitHev)
        assertTrue(explicitHevMigrated.singBoxAutoMigrated)
        assertFalse(explicitHevMigrated.showSingBoxAutoNotice)
        assertEquals(TunEnginePreference.HEV_SOCKS5_ONLY, explicitHevMigrated.tunEnginePreference)

        val (unchangedHev, changedHev) = SettingsMigrator.migrateTunEnginePreference(
            AppSettings(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY),
            singBoxAvailable = false
        )
        assertFalse(changedHev)
        assertEquals(TunEnginePreference.HEV_SOCKS5_ONLY, unchangedHev.tunEnginePreference)
    }

    @Test
    fun `TunEngineManager resolveEngineTypes uses sing-box with hev fallback for AUTO when libbox is available`() {
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV, singBoxAvailable = false)
        )
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.SINGBOX_ONLY, singBoxAvailable = false)
        )
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.HEV_SOCKS5_ONLY, singBoxAvailable = false)
        )
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.HEV_SOCKS5_TCP_ONLY, singBoxAvailable = false)
        )

        assertEquals(
            listOf(TunEngineType.SING_BOX_LIBBOX, TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV, singBoxAvailable = true)
        )
        assertEquals(
            listOf(TunEngineType.SING_BOX_LIBBOX, TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.SINGBOX_ONLY, singBoxAvailable = true)
        )
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL, TunEngineType.SING_BOX_LIBBOX),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.HEV_SOCKS5_ONLY, singBoxAvailable = true)
        )
        assertEquals(
            listOf(TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(TunEnginePreference.HEV_SOCKS5_TCP_ONLY, singBoxAvailable = true)
        )
    }

    @Test
    fun `existing AUTO user gets one-time sing-box notice migration while explicit hev users stay untouched`() {
        val legacyAutoJson = """
            {
              "schemaVersion": 7,
              "tunEnginePreference": "AUTO_SINGBOX_FALLBACK_HEV"
            }
        """.trimIndent()
        val migratedSettings = SettingsMigrator.migrateSettingsJson(legacyAutoJson, null, false)
        assertEquals(TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV, migratedSettings.tunEnginePreference)
        assertFalse(migratedSettings.singBoxAutoMigrated)

        val (postTunCheck, changed) = SettingsMigrator.migrateTunEnginePreference(
            migratedSettings,
            singBoxAvailable = true
        )
        assertTrue(changed)
        assertTrue(postTunCheck.singBoxAutoMigrated)
        assertTrue(postTunCheck.showSingBoxAutoNotice)
        assertEquals(
            listOf(TunEngineType.SING_BOX_LIBBOX, TunEngineType.HEV_SOCKS5_TUNNEL),
            TunEngineManager.resolveEngineTypes(postTunCheck.tunEnginePreference, singBoxAvailable = true)
        )

        val (_, secondChanged) = SettingsMigrator.migrateTunEnginePreference(
            postTunCheck.copy(showSingBoxAutoNotice = false),
            singBoxAvailable = true
        )
        assertFalse(secondChanged)
    }

    @Test
    fun `migrates schema v6 geo direct flags to true and preserves explicit v7 user choices`() {
        val v6Json = """
            {
              "schemaVersion": 6,
              "useFullIranDatDirectList": false,
              "applyGeoDirectOnChainedRoutes": false,
              "debugConnections": false
            }
        """.trimIndent()
        val migrated = SettingsMigrator.migrateSettingsJson(v6Json, null, false)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
        assertTrue(migrated.useFullIranDatDirectList)
        assertTrue(migrated.applyGeoDirectOnChainedRoutes)
        assertFalse(migrated.debugConnections)
        assertFalse(migrated.blockIpv6Leak)

        val v7Json = """
            {
              "schemaVersion": 7,
              "useFullIranDatDirectList": false,
              "applyGeoDirectOnChainedRoutes": false
            }
        """.trimIndent()
        val preserved = SettingsMigrator.migrateSettingsJson(v7Json, null, false)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, preserved.schemaVersion)
        assertFalse(preserved.useFullIranDatDirectList)
        assertFalse(preserved.applyGeoDirectOnChainedRoutes)
        assertEquals(10, preserved.pauseAutoStopMinutes)
    }

    @Test
    fun `migrates v12 network-scan artifacts cleanly to v13 and preserves v13 freshAfterDrop choice`() {
        val v12Json = """
            {
              "schemaVersion": 12,
              "activeProfileId": "netprofile-12345678",
              "baseProfileId": "custom-profile-1",
              "autoApplyNetworkProfile": true,
              "networkProfiles": {
                "cell:43211": {
                  "fingerprintKey": "cell:43211",
                  "label": "Hamrah-e Aval",
                  "profileId": "netprofile-12345678",
                  "chosenSettings": { "obfuscation": "NONE" }
                }
              }
            }
        """.trimIndent()
        val v12ProfilesJson = """
            [
              {
                "id": "custom-profile-1",
                "name": "Custom",
                "routeChain": "AETHER",
                "mtu": 1280,
                "tcpBufferKb": 64,
                "pingIntervalSec": 15,
                "scanLevel": 2,
                "obfuscation": "AUTO"
              },
              {
                "id": "netprofile-12345678",
                "name": "Custom (Tuned)",
                "routeChain": "AETHER"
              }
            ]
        """.trimIndent()

        val combined = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = v12Json,
            rawProfilesJson = v12ProfilesJson,
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, AppSettings.CURRENT_SCHEMA_VERSION)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, combined.settings.schemaVersion)
        assertTrue(combined.settings.freshAfterDrop)
        assertEquals("custom-profile-1", combined.settings.activeProfileId)
        assertFalse(combined.profiles.any { it.id.startsWith("netprofile-") || it.name.endsWith(" (Tuned)") })
        val customMigrated = combined.profiles.first { it.id == "custom-profile-1" }
        assertEquals(1500, customMigrated.mtu)
        assertEquals(256, customMigrated.tcpBufferKb)
        assertEquals(5, customMigrated.pingIntervalSec)
        assertEquals(1, customMigrated.scanLevel)

        val v13Json = """
            {
              "schemaVersion": 13,
              "activeProfileId": "custom-profile-1",
              "freshAfterDrop": false
            }
        """.trimIndent()
        val preserved13 = SettingsMigrator.migrateSettingsJson(v13Json, null, false)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, preserved13.schemaVersion)
        assertFalse(preserved13.freshAfterDrop)
    }

    @Test
    fun `migrates pre-v15 profiles to auto MASQUE SNI and preserves v14 explicit empty SNI`() {
        val v13SettingsJson = """
            {
              "schemaVersion": 13,
              "activeProfileId": "custom-v13"
            }
        """.trimIndent()
        val v13ProfilesJson = """
            [
              {
                "id": "custom-v13",
                "name": "Pre-v14 Profile",
                "routeChain": "AETHER"
              },
              {
                "id": "custom-v13-empty",
                "name": "Legacy Blank",
                "routeChain": "AETHER",
                "masqueSni": ""
              }
            ]
        """.trimIndent()

        val migratedV13 = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = v13SettingsJson,
            rawProfilesJson = v13ProfilesJson,
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertTrue(migratedV13.changed)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, migratedV13.settings.schemaVersion)
        assertEquals(VpnProfile.DEFAULT_SNI_FALLBACK_LIST, migratedV13.settings.sniFallbackList)
        val p1 = migratedV13.profiles.first { it.id == "custom-v13" }
        val p2 = migratedV13.profiles.first { it.id == "custom-v13-empty" }
        assertEquals(VpnProfile.DEFAULT_MASQUE_SNI, p1.masqueSni)
        assertEquals(VpnProfile.DEFAULT_MASQUE_SNI, p2.masqueSni)

        val v14SettingsJson = """
            {
              "schemaVersion": 14,
              "activeProfileId": "custom-v14-default",
              "sniFallbackList": ["example.org", "cdn.example.net"]
            }
        """.trimIndent()
        val v14ProfilesJson = """
            [
              {
                "id": "custom-v14-default",
                "name": "Explicit Aether Default",
                "routeChain": "AETHER",
                "masqueSni": ""
              }
            ]
        """.trimIndent()

        val preservedV14 = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = v14SettingsJson,
            rawProfilesJson = v14ProfilesJson,
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertEquals(listOf("example.org", "cdn.example.net"), preservedV14.settings.sniFallbackList)
        assertEquals(VpnProfile.DEFAULT_MASQUE_SNI, preservedV14.profiles.first { it.id == "custom-v14-default" }.masqueSni)
    }

    @Test
    fun `migrates legacy bundled wallpaper ids to empty while preserving user gallery ids and sync toggle`() {
        val legacyBundledJson = """
            {
              "schemaVersion": ${AppSettings.CURRENT_SCHEMA_VERSION},
              "activeProfileId": "${AppSettings.DEFAULT_PROFILE_ID}",
              "glass": {
                "material": "TINTED",
                "wallpaperImage": "03",
                "wallpaperSyncTheme": false
              }
            }
        """.trimIndent()

        val migratedBundled = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = legacyBundledJson,
            rawProfilesJson = null,
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertTrue(migratedBundled.changed)
        assertEquals("", migratedBundled.settings.glass.wallpaperImage)
        assertFalse(migratedBundled.settings.glass.wallpaperSyncTheme)

        val traversalJson = """
            {
              "schemaVersion": ${AppSettings.CURRENT_SCHEMA_VERSION},
              "activeProfileId": "${AppSettings.DEFAULT_PROFILE_ID}",
              "glass": {
                "wallpaperImage": "user:../evil.webp",
                "wallpaperSyncTheme": true
              }
            }
        """.trimIndent()
        val migratedTraversal = SettingsMigrator.migrateSettingsJson(traversalJson, null, false)
        assertEquals("", migratedTraversal.glass.wallpaperImage)
        assertTrue(migratedTraversal.glass.wallpaperSyncTheme)

        val validGalleryJson = """
            {
              "schemaVersion": ${AppSettings.CURRENT_SCHEMA_VERSION},
              "activeProfileId": "${AppSettings.DEFAULT_PROFILE_ID}",
              "glass": {
                "wallpaperImage": "user:user_1734090000000.webp",
                "wallpaperSyncTheme": true
              }
            }
        """.trimIndent()
        val preservedGallery = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = validGalleryJson,
            rawProfilesJson = "[]",
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertEquals("user:user_1734090000000.webp", preservedGallery.settings.glass.wallpaperImage)
        assertTrue(preservedGallery.settings.glass.wallpaperSyncTheme)
    }

    @Test
    fun `migrates legacy onUntrustedWifi to onWifi and keeps trustedWifiSsids ignored without loss`() {
        val legacyAutoConnectJson = """
            {
              "schemaVersion": ${AppSettings.CURRENT_SCHEMA_VERSION},
              "autoConnect": {
                "startOnBoot": true,
                "onUntrustedWifi": true,
                "trustedWifiSsids": ["HomeWifi", "OfficeWifi"],
                "onAppLaunchEnabled": false,
                "onAnyNetwork": false
              }
            }
        """.trimIndent()
        val combined = SettingsMigrator.migrateSettingsAndProfiles(
            rawSettingsJson = legacyAutoConnectJson,
            rawProfilesJson = "[]",
            legacyVpnMode = null,
            legacyWasOn = false
        )
        assertTrue(combined.changed)
        assertTrue(combined.settings.autoConnect.startOnBoot)
        assertTrue(combined.settings.autoConnect.onWifi)
        assertFalse(combined.settings.autoConnect.onUntrustedWifi)
        assertEquals(listOf("HomeWifi", "OfficeWifi"), combined.settings.autoConnect.trustedWifiSsids)
    }
}
