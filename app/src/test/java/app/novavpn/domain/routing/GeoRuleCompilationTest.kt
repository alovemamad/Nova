package app.novavpn.domain.routing

import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.GeoResourceFormat
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.GeoSourceType
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GeoRuleCompilationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeFakeIranDat(fileName: String = "iran.dat"): Pair<GeoResourceItem, File> {
        val bytes = GeoDatParserTest.buildGeoSiteList(
            "all" to listOf(2 to "aparat.com", 2 to "digikala.com"),
            "ads" to listOf(2 to "tapsell.ir", 3 to "ad.tracker.ir"),
            "proxy" to listOf(2 to "google.com"),
            "ir" to listOf(2 to "ir", 2 to "bankmellat.ir", 3 to "portal.bank.ir"),
            "other" to listOf(2 to "snapp.ir", 3 to "api.snapp.ir"),
            "tld-ir" to listOf(2 to "ir")
        )
        val file = File(tempFolder.root, fileName).apply { writeBytes(bytes) }
        val item = GeoResourceItem(
            id = "geo-iran-1",
            name = fileName,
            sourceType = GeoSourceType.URL,
            sourceUrl = "https://example.com/iran.dat",
            localFileName = fileName,
            sizeBytes = file.length(),
            sha256 = "sha-${file.length()}",
            lastUpdatedMs = 1_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 6,
            sampleTags = listOf("all", "ads", "proxy")
        )
        return item to file
    }

    @Test
    fun `logs unresolved category-ads-all with available tags and surfaces iran dat suggestion`() {
        val (item, file) = writeFakeIranDat()
        val profile = VpnProfile(
            id = "p1",
            name = "Default",
            directRules = "10.0.0.0/8\n*.ir\nmycustom.ir",
            blockRules = "geosite:category-ads-all\ncustomad.example.com"
        )

        val diagnostics = GeoResourceRepository.findGeoDiagnosticsInItems(
            profiles = listOf(profile),
            activeProfile = profile,
            readyItems = listOf(item),
            resolveFile = { file }
        )

        assertTrue(diagnostics.unresolvedTags.contains("geosite:category-ads-all"))
        assertEquals(listOf("all", "ads", "proxy", "ir", "other", "tld-ir"), diagnostics.availableTags)
        assertTrue(diagnostics.suggestIranDatPreset)

        val logs = mutableListOf<Triple<Boolean, String, String>>()
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = listOf(item),
            resolveFile = { file },
            logSink = { isWarn, tag, msg -> logs += Triple(isWarn, tag, msg) }
        )

        assertTrue(compiled.unresolvedTags.contains("category-ads-all"))
        assertTrue(
            logs.any { (warn, _, msg) ->
                warn && msg.contains("geosite:category-ads-all not found in imported geo files; available: all, ads, proxy, ir, other, tld-ir")
            }
        )
    }

    @Test
    fun `applyIranDatSuggestionToProfile updates rules non-destructively and compiles end to end`() {
        val (item, file) = writeFakeIranDat()
        val initialProfile = VpnProfile(
            id = "p-iran",
            name = "Aether",
            routeChain = RouteChain.AETHER,
            directRules = "10.0.0.0/8\n*.ir\nmycustom.example.org",
            blockRules = "geosite:category-ads-all\nmyblocked.example.com"
        )

        val updated = GeoResourceRepository.applyIranDatSuggestionToProfile(initialProfile)

        // Preserves user-edited direct & block rules, replaces unresolved category-ads-all with ads
        assertTrue(updated.directRules.contains("mycustom.example.org"))
        assertTrue(updated.directRules.contains("geosite:other"))
        assertTrue(updated.directRules.contains("geosite:ir"))
        assertTrue(updated.blockRules.contains("myblocked.example.com"))
        assertTrue(updated.blockRules.contains("geosite:ads"))
        assertFalse(updated.blockRules.contains("category-ads-all"))

        val logs = mutableListOf<Triple<Boolean, String, String>>()
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = updated,
            readyItems = listOf(item),
            resolveFile = { file },
            logSink = { isWarn, tag, msg -> logs += Triple(isWarn, tag, msg) }
        )

        assertTrue(compiled.unresolvedTags.isEmpty())
        // Default mode (useFullIranDatDirectList = true): .ir domains stay deduplicated under *.ir,
        // curated popular Iranian sites + full .dat non-.ir entries populate directDomains
        assertFalse(compiled.directDomains.contains("*.snapp.ir"))
        assertFalse(compiled.directDomains.contains("*.bankmellat.ir"))
        assertTrue(compiled.directDomains.contains("*.digikala.com"))
        assertTrue(compiled.directDomains.contains("*.aparat.com"))
        assertTrue(compiled.blockDomains.contains("*.tapsell.ir"))
        assertTrue(compiled.blockDomains.contains("ad.tracker.ir"))
        assertTrue(logs.any { !it.first && it.third.contains("geosite:other -> 2 entries found in loaded .dat") })
        assertTrue(logs.any { !it.first && it.third.contains("geosite:ir -> 3 entries found in loaded .dat") })
        assertTrue(logs.any { !it.first && it.third.contains("geosite:ads -> 2 entries found") })

        // Verify opt-out mode (useFullIranDatDirectList = false) still uses curated-only log path
        val optOutLogs = mutableListOf<Triple<Boolean, String, String>>()
        GeoResourceRepository.compileRulesFromItems(
            profile = updated,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(useFullIranDatDirectList = false),
            logSink = { isWarn, tag, msg -> optOutLogs += Triple(isWarn, tag, msg) }
        )
        assertTrue(optOutLogs.any { !it.first && it.third.contains("geosite:other -> 2 entries in .dat (curated non-.ir allow-list used instead of alphabetical cut)") })

        // Verify Aether CLI receives compiled rules in --route-direct and --route-block
        val nativeDir = tempFolder.newFolder("jni")
        val workDir = tempFolder.newFolder("work")
        val settings = AppSettings(vpnMode = VpnMode.VPN, localSocksPort = 24808)
        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = updated,
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            extraCompiledDirectRules = compiled.directRules,
            extraCompiledBlockRules = compiled.blockRules
        ).getOrThrow()
        val args = plan.aetherArgs!!
        val routeDirectIdx = args.indexOf("--route-direct")
        val routeBlockIdx = args.indexOf("--route-block")
        assertTrue(routeDirectIdx >= 0)
        assertTrue(routeBlockIdx >= 0)
        val directCsv = args[routeDirectIdx + 1]
        val blockCsv = args[routeBlockIdx + 1]
        assertTrue(directCsv.contains("*.ir"))
        assertTrue(directCsv.contains("*.digikala.com"))
        assertTrue(directCsv.contains("mycustom.example.org"))
        assertTrue(blockCsv.contains("*.tapsell.ir"))
        assertTrue(blockCsv.contains("myblocked.example.com"))

        // Verify sing-box TUN config receives compiled domain_suffix & domain rules
        val singBoxRaw = SingBoxTunEngine.buildSingBoxConfig(
            socksHost = "127.0.0.1",
            socksPort = 24808,
            auth = null,
            profile = updated,
            extraDirectCidrs = compiled.directCidrs,
            extraDirectDomains = compiled.directDomains,
            extraBlockCidrs = compiled.blockCidrs,
            extraBlockDomains = compiled.blockDomains
        )
        val singBoxRules = Json.parseToJsonElement(singBoxRaw)
            .jsonObject["route"]!!
            .jsonObject["rules"]!!
            .jsonArray
            .map { it.jsonObject }
        val directRuleObj = singBoxRules.first {
            it["outbound"]?.jsonPrimitive?.content == "direct" && it.containsKey("domain_suffix")
        }
        val directSuffixes = directRuleObj["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(directSuffixes.contains("digikala.com"))
        assertTrue(directSuffixes.contains("aparat.com"))
        assertTrue(directSuffixes.contains("ir"))

        val rejectRuleObj = singBoxRules.first {
            it["action"]?.jsonPrimitive?.content == "reject" && it.containsKey("domain_suffix")
        }
        val rejectSuffixes = rejectRuleObj["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(rejectSuffixes.contains("tapsell.ir"))
    }

    @Test
    fun `prioritizes domain suffixes over full domains and logs truncation warning when over limit`() {
        val fullDomains = (1..12).map { 3 to "host$it.example.com" } // Type 3 = Full (non-.ir)
        val suffixDomains = (1..600).map { 2 to "site$it.iranapp.com" } // Type 2 = RootDomain -> *.siteX.iranapp.com
        val bytes = GeoDatParserTest.buildGeoSiteList("other" to (fullDomains + suffixDomains))
        val file = File(tempFolder.root, "large_other.dat").apply { writeBytes(bytes) }
        val item = GeoResourceItem(
            id = "geo-large",
            name = "large_other.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            sourceUrl = null,
            localFileName = "large_other.dat",
            sizeBytes = file.length(),
            sha256 = "sha-large",
            lastUpdatedMs = 1_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 1
        )
        val profile = VpnProfile(
            id = "p-large",
            name = "Large",
            directRules = "geosite:other",
            blockRules = ""
        )

        val logs = mutableListOf<Triple<Boolean, String, String>>()
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(useFullIranDatDirectList = true),
            curatedIranList = emptyList(),
            maxPerDirection = 512,
            logSink = { isWarn, tag, msg -> logs += Triple(isWarn, tag, msg) }
        )

        assertEquals(512, compiled.directDomains.size)
        assertTrue("Expected all 512 retained rules to be wildcard suffixes", compiled.directDomains.all { it.startsWith("*.") })
        assertTrue(
            logs.any { (warn, _, msg) ->
                warn && msg.contains("truncated 512 of 612")
            }
        )
    }

    @Test
    fun `deny-list and proxy category entries are never included in compiled direct rules`() {
        val bytes = GeoDatParserTest.buildGeoSiteList(
            "other" to listOf(
                2 to "google.com",
                2 to "telegram.org",
                2 to "cloudflare.com",
                2 to "github.com",
                2 to "myproxyonly.example.org",
                2 to "safeiran.example.com"
            ),
            "proxy" to listOf(
                2 to "myproxyonly.example.org"
            )
        )
        val file = File(tempFolder.root, "iran_denylist.dat").apply { writeBytes(bytes) }
        val item = GeoResourceItem(
            id = "geo-deny",
            name = "iran.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            sourceUrl = null,
            localFileName = "iran_denylist.dat",
            sizeBytes = file.length(),
            sha256 = "sha-deny",
            lastUpdatedMs = 1_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 2
        )
        val profile = VpnProfile(
            id = "p-deny",
            name = "DenyTest",
            directRules = "*.ir\ngeosite:other",
            blockRules = ""
        )
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(useFullIranDatDirectList = true),
            curatedIranList = listOf("digikala.com", "google.com", "myproxyonly.example.org"),
            maxPerDirection = 512
        )

        assertFalse(compiled.directDomains.any { it.contains("google.com") })
        assertFalse(compiled.directDomains.any { it.contains("telegram.org") })
        assertFalse(compiled.directDomains.any { it.contains("cloudflare.com") })
        assertFalse(compiled.directDomains.any { it.contains("github.com") })
        assertFalse(compiled.directDomains.any { it.contains("myproxyonly.example.org") })
        assertTrue(compiled.forceProxyRules.contains("*.myproxyonly.example.org"))
        assertTrue(compiled.directDomains.contains("*.digikala.com"))
        assertTrue(compiled.directDomains.contains("*.safeiran.example.com"))
    }

    @Test
    fun `user exclusions apply before cap and individual dot-ir entries are deduplicated`() {
        val curated = listOf("digikala.com", "aparat.com", "snapp.ir", "excludedservice.com")
        val datDomains = (1..20).map { 2 to "iranhost$it.com" } + (1..10).map { 2 to "domestic$it.ir" }
        val bytes = GeoDatParserTest.buildGeoSiteList("other" to datDomains)
        val file = File(tempFolder.root, "dedupe.dat").apply { writeBytes(bytes) }
        val item = GeoResourceItem(
            id = "geo-dedupe",
            name = "dedupe.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            sourceUrl = null,
            localFileName = "dedupe.dat",
            sizeBytes = file.length(),
            sha256 = "sha-dedupe",
            lastUpdatedMs = 1_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 1
        )
        val profile = VpnProfile(id = "p-ex", name = "Ex", directRules = "*.ir\ngeosite:other")
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(
                useFullIranDatDirectList = true,
                excludedGeoRules = setOf("*.excludedservice.com", "*.iranhost1.com")
            ),
            curatedIranList = curated,
            maxPerDirection = 5
        )

        assertEquals(5, compiled.directDomains.size)
        assertFalse(compiled.directDomains.contains("*.excludedservice.com"))
        assertFalse(compiled.directDomains.contains("*.iranhost1.com"))
        assertFalse(compiled.directDomains.any { it.endsWith(".ir") })
        assertTrue(compiled.directDomains.contains("*.iranhost3.com"))
    }

    @Test
    fun `disableAllGeoDirectRules and chained routes skip geo direct rules appropriately`() {
        val (item, file) = writeFakeIranDat()
        val aetherProfile = VpnProfile(
            id = "p-dis",
            name = "Aether",
            routeChain = RouteChain.AETHER,
            directRules = "*.ir\ngeosite:other"
        )
        val disabled = GeoResourceRepository.compileRulesFromItems(
            profile = aetherProfile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(disableAllGeoDirectRules = true)
        )
        assertTrue(disabled.disabledByUser)
        assertTrue(disabled.directDomains.isEmpty())
        assertTrue(disabled.directCidrs.isEmpty())

        val chainedProfile = aetherProfile.copy(routeChain = RouteChain.AETHER_PSIPHON)
        val chainSkipped = GeoResourceRepository.compileRulesFromItems(
            profile = chainedProfile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(applyGeoDirectOnChainedRoutes = false),
            effectiveRoute = RouteChain.AETHER_PSIPHON
        )
        assertTrue(chainSkipped.geoDirectSkippedForChain)
        assertEquals("AETHER_PSIPHON", chainSkipped.skippedChainName)
        assertTrue(chainSkipped.directDomains.isEmpty())

        val chainForced = GeoResourceRepository.compileRulesFromItems(
            profile = chainedProfile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(applyGeoDirectOnChainedRoutes = true),
            effectiveRoute = RouteChain.AETHER_PSIPHON
        )
        assertFalse(chainForced.geoDirectSkippedForChain)
        assertTrue(chainForced.directDomains.contains("*.digikala.com"))
    }

    @Test
    fun `missing geo tag logs once per imported files signature, suppresses during connect, and cache key ignores unrelated settings`() {
        val profile = VpnProfile(
            id = "p-dedupe",
            name = "Default",
            directRules = "*.ir",
            blockRules = "geosite:category-ads-all"
        )
        val gate = app.novavpn.data.store.MissingGeoTagLogGate()
        val logs = mutableListOf<Triple<Boolean, String, String>>()
        val sink: (Boolean, String, String) -> Unit = { warn, tag, msg -> logs += Triple(warn, tag, msg) }

        // While connect is in progress, missing-tag warning is suppressed and does not consume the gate
        GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = emptyList(),
            resolveFile = { File(tempFolder.root, "missing.dat") },
            connectInProgress = true,
            missingTagLogGate = gate,
            logSink = sink
        )
        assertTrue(logs.none { it.third.contains("not found in imported geo files") })

        // Repeated compiles with same empty file signature log the warning only ONCE
        repeat(3) {
            GeoResourceRepository.compileRulesFromItems(
                profile = profile,
                readyItems = emptyList(),
                resolveFile = { File(tempFolder.root, "missing.dat") },
                connectInProgress = false,
                missingTagLogGate = gate,
                logSink = sink
            )
        }
        val firstPassWarnings = logs.count { (warn, _, msg) ->
            warn && msg.contains("geosite:category-ads-all not found in imported geo files; available: none")
        }
        assertEquals(1, firstPassWarnings)

        // When imported files change, gate resets and logs once for the new signature
        val file2 = File(tempFolder.root, "other_only.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoSiteList("other" to listOf(2 to "aparat.com")))
        }
        val item2 = GeoResourceItem(
            id = "geo-other-only",
            name = "other_only.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            sourceUrl = null,
            localFileName = "other_only.dat",
            sizeBytes = file2.length(),
            sha256 = "sha-other-only",
            lastUpdatedMs = 2_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 1
        )
        repeat(2) {
            GeoResourceRepository.compileRulesFromItems(
                profile = profile,
                readyItems = listOf(item2),
                resolveFile = { file2 },
                connectInProgress = false,
                missingTagLogGate = gate,
                logSink = sink
            )
        }
        val secondPassWarnings = logs.count { (warn, _, msg) ->
            warn && msg.contains("geosite:category-ads-all not found in imported geo files; available: other")
        }
        assertEquals(1, secondPassWarnings)

        // compileCacheKey remains identical when unrelated runtime telemetry/settings fields change
        val keyA = GeoResourceRepository.compileCacheKey(
            profile = profile,
            readyItems = listOf(item2),
            settings = AppSettings(lastCoreReadyMs = 100L, lastKnownGoodEndpoint = "1.2.3.4:443"),
            effectiveRoute = RouteChain.AETHER,
            maxPerDirection = 512
        )
        val keyB = GeoResourceRepository.compileCacheKey(
            profile = profile,
            readyItems = listOf(item2),
            settings = AppSettings(lastCoreReadyMs = 950L, lastKnownGoodEndpoint = "5.6.7.8:443"),
            effectiveRoute = RouteChain.AETHER,
            maxPerDirection = 512
        )
        assertEquals(keyA, keyB)
    }

    @Test
    fun `default unlimited compile handles over 50000 rules without truncation while reporting Aether 96KB limit`() {
        val hugeEntries = (1..52_000).map { 2 to "host$it.iran-service.com" }
        val bytes = GeoDatParserTest.buildGeoSiteList("other" to hugeEntries)
        val file = File(tempFolder.root, "huge_other.dat").apply { writeBytes(bytes) }
        val item = GeoResourceItem(
            id = "geo-huge",
            name = "huge_other.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            sourceUrl = null,
            localFileName = "huge_other.dat",
            sizeBytes = file.length(),
            sha256 = "sha-huge",
            lastUpdatedMs = 3_000L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 1
        )
        val profile = VpnProfile(
            id = "p-huge",
            name = "Huge",
            directRules = "geosite:other",
            blockRules = ""
        )

        val logs = mutableListOf<Triple<Boolean, String, String>>()
        val compiled = GeoResourceRepository.compileRulesFromItems(
            profile = profile,
            readyItems = listOf(item),
            resolveFile = { file },
            settings = AppSettings(useFullIranDatDirectList = true),
            curatedIranList = emptyList(),
            logSink = { isWarn, tag, msg -> logs += Triple(isWarn, tag, msg) }
        )

        assertTrue("Expected >50000 compiled direct rules, got ${compiled.directDomains.size}", compiled.directDomains.size >= 52_000)
        assertTrue(logs.none { it.third.contains("truncated ") })
        assertTrue(logs.any { !it.first && it.third.contains("Compiled geo rules: direct=") })

        val aetherCount = app.novavpn.core.process.AetherCoreAdapter.measureRoutingRulesCsv(
            rawRules = "",
            extraCompiledRules = compiled.directRules
        )
        assertTrue(aetherCount.clipped)
        assertTrue(aetherCount.applied < compiled.directRules.size)
        assertTrue(aetherCount.applied > 0)
    }
}
