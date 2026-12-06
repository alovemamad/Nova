package app.novavpn.core.net

import app.novavpn.core.tun.NetworkTrialRunner
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.NetworkScanRecord
import app.novavpn.domain.model.NetworkTransportKind
import app.novavpn.domain.model.NetworkTrialResultRecord
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkScanLogicTest {

    @Test
    fun `MCC-MNC maps Iranian operators and keeps system name for others`() {
        assertEquals("Hamrah-e Aval (MCI)", ConnectivityHelper.operatorNamesForMccMnc("43211", "IR-MCI").first)
        assertEquals("Irancell", ConnectivityHelper.operatorNamesForMccMnc("43235", "Irancell").first)
        assertEquals("Rightel", ConnectivityHelper.operatorNamesForMccMnc("43220", "RighTel").first)
        assertEquals("AT&T", ConnectivityHelper.operatorNamesForMccMnc("310410", "AT&T").first)
        assertEquals("Mobile (26201)", ConnectivityHelper.operatorNamesForMccMnc("26201", "").first)
    }

    @Test
    fun `fingerprint key building covers cellular, wifi SSID hashing, unknown ssid, fallback ISP, and other`() {
        val cellFp = ConnectivityHelper.buildNetworkFingerprint(
            transport = NetworkTransportKind.MOBILE,
            mccmnc = "43211",
            systemOperatorName = "MCI",
            rawSsid = null,
            publicIsp = "Mobile Telecommunication Company",
            publicAsn = "AS197207"
        )
        assertEquals("cell:43211", cellFp.key)
        assertEquals("Hamrah-e Aval (MCI)", cellFp.label)

        // Cellular missing MCC-MNC falls back to ISP
        val cellFallbackFp = ConnectivityHelper.buildNetworkFingerprint(
            transport = NetworkTransportKind.MOBILE,
            mccmnc = "",
            systemOperatorName = "",
            rawSsid = null,
            publicIsp = "MTN Irancell",
            publicAsn = "AS44244"
        )
        assertTrue(cellFallbackFp.key.startsWith("cell:as44244") || cellFallbackFp.key.startsWith("cell:mtn_irancell"))
        assertEquals("MTN Irancell", cellFallbackFp.label)

        // Wi-Fi with readable SSID hashes to 8 hex chars
        val wifiWithSsid = ConnectivityHelper.buildNetworkFingerprint(
            transport = NetworkTransportKind.WIFI,
            mccmnc = null,
            systemOperatorName = null,
            rawSsid = "\"HomeNet5G\"",
            publicIsp = "Shatel",
            publicAsn = "AS31549"
        )
        val expectedHash = ConnectivityHelper.hashReadableSsid("\"HomeNet5G\"")
        assertEquals(8, expectedHash.length)
        assertEquals("wifi:as31549|$expectedHash", wifiWithSsid.key)
        assertEquals("Wi-Fi: Shatel", wifiWithSsid.label)

        // "<unknown ssid>" is skipped -> "none"
        val wifiUnknownSsid = ConnectivityHelper.buildNetworkFingerprint(
            transport = NetworkTransportKind.WIFI,
            mccmnc = null,
            systemOperatorName = null,
            rawSsid = "<unknown ssid>",
            publicIsp = "Shatel",
            publicAsn = "AS31549"
        )
        assertEquals("wifi:as31549|none", wifiUnknownSsid.key)

        // Ethernet / Other
        val ethFp = ConnectivityHelper.buildNetworkFingerprint(
            transport = NetworkTransportKind.ETHERNET,
            mccmnc = null,
            systemOperatorName = null,
            rawSsid = null,
            publicIsp = "ParsOnline",
            publicAsn = "AS16322"
        )
        assertEquals("other:as16322", ethFp.key)
    }

    @Test
    fun `profile id hashing returns stable netprofile-8hex format`() {
        val id1 = ConnectivityHelper.buildNetworkProfileId("cell:43211")
        val id2 = ConnectivityHelper.buildNetworkProfileId("cell:43211")
        val idOther = ConnectivityHelper.buildNetworkProfileId("cell:43235")

        assertTrue(id1.matches(Regex("^netprofile-[0-9a-f]{8}$")))
        assertEquals(id1, id2)
        assertNotEquals(id1, idOther)
    }

    @Test
    fun `record validity honors 14-day TTL`() {
        val now = 1_750_000_000_000L
        val rec13d = NetworkScanRecord(
            fingerprintKey = "cell:43211",
            label = "Hamrah-e Aval",
            scannedAtEpochMs = now - (13L * 24L * 3600L * 1000L)
        )
        val rec15d = NetworkScanRecord(
            fingerprintKey = "cell:43211",
            label = "Hamrah-e Aval",
            scannedAtEpochMs = now - (15L * 24L * 3600L * 1000L)
        )
        assertTrue(rec13d.isValidAt(now))
        assertFalse(rec15d.isValidAt(now))
    }

    @Test
    fun `DNS hijack detector flags 10_10_34_x, private ranges, and majority disagreement`() {
        assertTrue(DnsHijackDetector.isBogusOrHijackedIp("10.10.34.35"))
        assertTrue(DnsHijackDetector.isBogusOrHijackedIp("127.0.0.1"))
        assertTrue(DnsHijackDetector.isBogusOrHijackedIp("192.168.1.1"))
        assertTrue(DnsHijackDetector.isBogusOrHijackedIp("0.0.0.0"))
        assertFalse(DnsHijackDetector.isBogusOrHijackedIp("142.250.185.78"))

        val hijackedByDisagreement = DnsHijackDetector.isMethodHijacked(
            methodAnswersByDomain = mapOf(
                "google.com" to listOf("203.0.113.99"),
                "github.com" to listOf("198.51.100.77")
            ),
            allOtherAnswersByDomain = mapOf(
                "google.com" to setOf("142.250.185.78"),
                "github.com" to setOf("140.82.121.4")
            )
        )
        assertTrue(hijackedByDisagreement)

        val cleanOverlap = DnsHijackDetector.isMethodHijacked(
            methodAnswersByDomain = mapOf(
                "google.com" to listOf("142.250.185.78"),
                "github.com" to listOf("140.82.121.4")
            ),
            allOtherAnswersByDomain = mapOf(
                "google.com" to setOf("142.250.185.78", "142.250.185.46"),
                "github.com" to setOf("140.82.121.4")
            )
        )
        assertFalse(cleanOverlap)
    }

    @Test
    fun `DNS method choice selects DoH when hijacked and lowest latency when clean`() {
        val hijacked = StageASummary(
            online = true,
            dnsHijackDetected = true,
            systemDnsWorks = true,
            plainCleanWorks = true,
            plainMedianMs = 20L,
            dohWorks = true,
            dohMedianMs = 70L,
            dotWorks = true,
            dotMedianMs = 40L
        )
        assertEquals(DnsMode.DOH, NetworkRecommendationEngine.recommendDns(hijacked)?.first)

        val dohDownDotUp = hijacked.copy(dohWorks = false)
        assertEquals(DnsMode.DOT, NetworkRecommendationEngine.recommendDns(dohDownDotUp)?.first)

        val cleanPickFastest = StageASummary(
            online = true,
            dnsHijackDetected = false,
            systemDnsWorks = true,
            plainCleanWorks = true,
            plainMedianMs = 15L,
            fastestCleanPlainPrimary = "9.9.9.9",
            fastestCleanPlainSecondary = "1.1.1.1",
            dohWorks = true,
            dohMedianMs = 80L,
            dotWorks = true,
            dotMedianMs = 55L
        )
        val picked = NetworkRecommendationEngine.recommendDns(cleanPickFastest)
        assertEquals(DnsMode.PLAIN, picked?.first)
        assertEquals("9.9.9.9", picked?.second)
    }

    @Test
    fun `MTU path computation adds 28 header bytes and clamps tunnel MTU between 1280 and 1500`() {
        assertNull(NetworkRecommendationEngine.computePathMtuFromMaxUdpPayload(null))
        assertNull(NetworkRecommendationEngine.computeRecommendedTunnelMtu(null))

        // 1350 UDP payload + 28 IP/UDP = 1378 path -> 1378 - 80 = 1298
        val path = NetworkRecommendationEngine.computePathMtuFromMaxUdpPayload(1350)
        assertEquals(1378, path)
        assertEquals(1298, NetworkRecommendationEngine.computeRecommendedTunnelMtu(path))

        // Very small path MTU (1228) clamps at 1280 floor
        assertEquals(1280, NetworkRecommendationEngine.computeRecommendedTunnelMtu(1228))

        // Full 1480+ path caps cleanly at 1500 ceiling (1500 path -> 1420 tunnel)
        assertEquals(1420, NetworkRecommendationEngine.computeRecommendedTunnelMtu(1500))
        assertEquals(1500, NetworkRecommendationEngine.computeRecommendedTunnelMtu(1620))
    }

    @Test
    fun `recommendation rules preserve untouched profile fields and apply only evidence-backed settings`() {
        val baseline = VpnProfile(
            id = "user-custom-1",
            name = "My Profile",
            routeChain = RouteChain.AETHER_PSIPHON,
            psiphonRegion = "DE",
            directRules = "geosite:ir,example.ir",
            blockRules = "geosite:ads",
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            ipv6Enabled = true,
            mtu = 1420,
            validateSecs = 8,
            pingIntervalSec = 20,
            pingFailureLimit = 3
        )
        val fp = NetworkFingerprint(
            key = "cell:43211",
            label = "Hamrah-e Aval",
            labelFa = "همراه اول",
            transport = NetworkTransportKind.MOBILE
        )
        val stageA = StageASummary(
            online = true,
            dnsHijackDetected = true,
            dohWorks = true,
            dohMedianMs = 45L,
            udp443Status = Udp443Status.NO,
            ipv4MedianMs = 50L,
            ipv6MedianMs = 150L,
            ipv6Healthy = NetworkRecommendationEngine.isIpv6Healthy(50L, 150L), // 150 > 1.5*50 -> false
            lossPercent = 8f,
            jitterMs = 180L,
            pathMtu = 1400
        )
        val trials = listOf(
            NetworkTrialResultRecord(
                name = "Firewall (H2)",
                nameFa = "فایروال (H2)",
                success = true,
                readyMs = 5_200L,
                rttMs = 180L,
                throughputMbps = 14.5f,
                selectedGateway = "162.159.192.10:443",
                aetherProtocol = AetherProtocol.MASQUE,
                obfuscation = ObfuscationProfile.FIREWALL,
                masqueOverH2 = true
            ),
            NetworkTrialResultRecord(
                name = "Baseline (Balanced, H2)",
                nameFa = "پایه",
                success = false,
                errorMessage = "timeout"
            )
        )

        val out = NetworkRecommendationEngine.recommend(
            fingerprint = fp,
            baselineProfile = baseline,
            stageA = stageA,
            trials = trials,
            hasExistingGoodGatewayForNetwork = false
        )

        val updated = out.updatedProfile
        assertEquals(ConnectivityHelper.buildNetworkProfileId("cell:43211"), updated.id)
        assertEquals("Nova - Hamrah-e Aval", updated.name)
        // Untouched fields preserved
        assertEquals(RouteChain.AETHER_PSIPHON, updated.routeChain)
        assertEquals("DE", updated.psiphonRegion)
        assertEquals("geosite:ir,example.ir", updated.directRules)
        assertEquals("geosite:ads", updated.blockRules)
        // Tuned fields
        assertEquals(DnsMode.DOH, updated.dnsMode)
        assertTrue(updated.masqueOverH2)
        assertEquals(ObfuscationProfile.FIREWALL, updated.obfuscation)
        assertFalse(updated.ipv6Enabled)
        assertEquals(1320, updated.mtu)
        assertEquals(9, updated.validateSecs) // ceil(5.2) + 3 = 9
        assertEquals(10, updated.pingIntervalSec)
        assertEquals(4, updated.pingFailureLimit)
        assertEquals(1, updated.scanLevel)
        assertEquals("162.159.192.10:443", out.tuned.winningGateway)
    }

    @Test
    fun `trial candidate builder skips H3 and WireGuard when UDP 443 is blocked and caps at 6`() {
        val wgBase = VpnProfile(
            id = "wg",
            name = "WG",
            aetherProtocol = AetherProtocol.WIREGUARD,
            masqueOverH2 = false
        )
        val blockedCandidates = NetworkTrialRunner.buildCandidates(
            baseProfile = wgBase,
            udp443Status = Udp443Status.NO,
            tlsResetCount = 2
        )
        assertTrue(blockedCandidates.size <= NetworkTrialRunner.MAX_TRIALS)
        assertTrue(blockedCandidates.none { it.profile.aetherProtocol == AetherProtocol.WIREGUARD })
        assertTrue(blockedCandidates.all { it.profile.masqueOverH2 })

        val openCandidates = NetworkTrialRunner.buildCandidates(
            baseProfile = VpnProfile(id = "m", name = "MASQUE", masqueOverH2 = false),
            udp443Status = Udp443Status.YES,
            tlsResetCount = 1
        )
        assertTrue(openCandidates.size <= NetworkTrialRunner.MAX_TRIALS)
        assertTrue(openCandidates.any { it.profile.masqueOverH2 })
        assertTrue(openCandidates.any { !it.profile.masqueOverH2 })
    }

    @Test
    fun `auto-apply decision respects validity, toggle, and session manual override`() {
        val fp = NetworkFingerprint(
            key = "cell:43211",
            label = "Hamrah-e Aval",
            labelFa = "همراه اول",
            transport = NetworkTransportKind.MOBILE
        )
        val now = 1_750_000_000_000L
        val netProfile = VpnProfile(id = "netprofile-abcd1234", name = "Nova - Hamrah-e Aval")
        val otherProfile = VpnProfile(id = "default-smart-auto", name = "Nova Smart")
        val record = NetworkScanRecord(
            fingerprintKey = fp.key,
            label = fp.label,
            scannedAtEpochMs = now - 3600_000L,
            profileId = netProfile.id
        )
        val settings = AppSettings(
            activeProfileId = otherProfile.id,
            autoApplyNetworkProfile = true,
            networkProfiles = mapOf(fp.key to record)
        )

        val switchDecision = NetworkAutoApplyCoordinator.resolveAutoApplyAction(
            settings = settings,
            profiles = listOf(otherProfile, netProfile),
            fingerprint = fp,
            nowMs = now,
            manualOverrideFingerprintKey = null
        )
        assertTrue(switchDecision is NetworkAutoApplyDecision.SwitchToProfile)

        // Manual override for same network -> NoOp
        val overriddenDecision = NetworkAutoApplyCoordinator.resolveAutoApplyAction(
            settings = settings,
            profiles = listOf(otherProfile, netProfile),
            fingerprint = fp,
            nowMs = now,
            manualOverrideFingerprintKey = fp.key
        )
        assertEquals(NetworkAutoApplyDecision.NoOp, overriddenDecision)

        // Expired record (> 14d) -> SuggestRescanStale
        val staleSettings = settings.copy(
            networkProfiles = mapOf(fp.key to record.copy(scannedAtEpochMs = now - NetworkScanRecord.VALIDITY_MS - 1000L))
        )
        val staleDecision = NetworkAutoApplyCoordinator.resolveAutoApplyAction(
            settings = staleSettings,
            profiles = listOf(otherProfile, netProfile),
            fingerprint = fp,
            nowMs = now,
            manualOverrideFingerprintKey = null
        )
        assertTrue(staleDecision is NetworkAutoApplyDecision.SuggestRescanStale)
    }
}
