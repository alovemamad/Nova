package app.novavpn.domain.routing

import android.content.Context
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CompiledRuleDirection
import app.novavpn.domain.model.CompiledRuleEntry
import app.novavpn.domain.model.DomainRuleAction
import app.novavpn.domain.model.DomainRuleMatch
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import com.example.R
import java.util.Locale

object GeoRulePolicy {

    const val PRIVATE_AND_IR_DEFAULT_CSV = "10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,*.ir"
    val BUILTIN_SAFE_DIRECT_RULES = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "*.ir"
    )

    val IRAN_ISP_BLOCK_PAGE_IPS: Set<String> = setOf(
        "10.10.34.34",
        "10.10.34.35",
        "10.10.34.36"
    )

    val DEFAULT_DENY_LIST: Set<String> = linkedSetOf(
        "google.com", "google.ir", "googleapis.com", "googleusercontent.com",
        "gstatic.com", "googlevideo.com", "ggpht.com", "gvt1.com", "gvt2.com",
        "youtube.com", "youtu.be", "ytimg.com", "gmail.com", "android.com",
        "play.google.com", "facebook.com", "fbcdn.net", "fbsbx.com",
        "instagram.com", "cdninstagram.com", "threads.net", "twitter.com",
        "x.com", "twimg.com", "t.co", "telegram.org", "t.me", "telegram.me",
        "tdesktop.com", "telesco.pe", "whatsapp.com", "whatsapp.net", "signal.org",
        "cloudflare.com", "cloudflare-dns.com", "one.one.one.one",
        "cloudflareinsights.com", "workers.dev", "pages.dev",
        "github.com", "githubusercontent.com", "githubassets.com",
        "gitlab.com", "bitbucket.org", "wikipedia.org", "wikimedia.org",
        "wiktionary.org", "wikidata.org", "openai.com", "chatgpt.com",
        "oaistatic.com", "oaiusercontent.com", "anthropic.com", "claude.ai",
        "perplexity.ai", "huggingface.co", "gemini.google.com",
        "netflix.com", "nflxvideo.net", "spotify.com", "scdn.co",
        "discord.com", "discordapp.com", "discord.gg",
        "reddit.com", "redd.it", "redditmedia.com",
        "tiktok.com", "tiktokcdn.com", "twitch.tv", "ttvnw.net",
        "vimeo.com", "soundcloud.com", "linkedin.com", "licdn.com",
        "pinterest.com", "snapchat.com", "medium.com", "substack.com",
        "proton.me", "protonmail.com", "archive.org",
        "torproject.org", "psiphon3.com", "mozilla.org",
        "apple.com", "icloud.com", "mzstatic.com",
        "microsoft.com", "live.com", "office.com", "azure.com",
        "amazonaws.com", "cloudfront.net", "akamaized.net", "akamaihd.net",
        "fastly.net", "fastlylb.net", "edgekey.net", "edgesuite.net",
        "stackoverflow.com", "stackexchange.com", "npmjs.org", "pypi.org",
        "docker.com", "docker.io", "quay.io", "ghcr.io",
        "ebay.com", "amazon.com", "steamstatic.com", "steampowered.com",
        "epicgames.com", "roblox.com", "zoom.us", "dropbox.com",
        "mega.nz", "mega.io", "wordpress.com", "blogspot.com",
        "bbc.com", "bbc.co.uk", "cnn.com", "reuters.com", "nytimes.com",
        "dw.com", "iranintl.com", "radiofarda.com", "voanews.com", "manototv.com"
    )

    val DEFAULT_CURATED_IRAN_LIST: List<String> = listOf(
        "digikala.com", "digistyle.com", "fidibo.com", "komodaa.com",
        "aparat.com", "aparatgame.com", "filimo.com", "filimomadrase.com",
        "namava.com", "telewebion.com", "lenz.tv", "tamasha.com",
        "rubika.com", "eitaa.com", "bale.ai", "bale.im", "igap.net", "virasty.com",
        "torob.com", "basalam.com", "snapp.taxi", "snapp.market",
        "snappfood.com", "snapppay.com", "snappbox.com", "snappdoctor.com",
        "snapptrip.com", "snapp.cab", "snapp-box.com", "tapsi.cab",
        "divarcdn.com", "sheypoor.com", "sheypoorcdn.com", "alopeyk.com",
        "mrbilit.com", "jabama.com", "jajiga.com", "otaghak.com", "flightio.com",
        "varzesh3.com", "tarafdari.com", "akharinkhabar.com", "zoomit.com", "digiato.com",
        "yasdl.com", "downloadha.com", "sarzamindownload.com",
        "faradars.org", "maktabkhooneh.org", "taaghche.com", "shenoto.com",
        "cafebazaar.org", "sibche.com", "zarinpal.com", "behpardakht.com",
        "pasargad.com", "blubank.com", "mellatbank.com", "resalatbank.com",
        "mofidonline.com", "emofid.com", "agah.com", "tsetmc.com",
        "arvancloud.com", "arvancdn.com", "arvanvod.com", "abrbaran.com",
        "parsvds.com", "parspack.com", "hostiran.net", "limoo.host",
        "iranserver.com", "parsonline.com", "shatel.net", "asiatech.net",
        "pishgaman.net", "mobinnet.net", "neshan.org", "tasnimnews.com",
        "mehrnews.com", "asriran.com", "eghtesadnews.com", "donya-e-eqtesad.com",
        "irantalent.com", "karboom.io", "kilid.com", "shabesh.com",
        "hamrah-mechanic.com", "iranecar.com", "saipacorp.com", "iranair.com",
        "mahan.aero", "qeshm-air.com", "tipaxco.com", "mahex.com",
        "mizbanfa.net", "blogfa.com", "mihanblog.com", "ninisite.com",
        "doctoreto.com", "paziresh24.com", "darmankade.com", "sanjesh.org",
        "sharif.edu", "bazicenter.com", "vigiato.net", "ramzinex.com",
        "tabdeal.org", "tetherland.com", "abantether.com", "exir.io",
        "chabok.io", "chetor.com", "beytoote.com", "namnak.com",
        "delgarm.com", "topnaz.com", "iranicard.com", "persiangig.com",
        "rozblog.com", "tebyan.net", "tabnak.com", "yjc.club",
        "mashreghnews.com", "khabaronline.com", "hamshahri.com", "boursenews.com",
        "tgju.org", "digipay.com", "jibit.com", "zibal.net",
        "kavenegar.com", "ghasedak.me", "payping.com", "idpay.com",
        "chamedoon.com", "pinorest.com", "tik8.com", "cinematicket.org",
        "tiwall.com", "fidibo.net", "taaghchecdn.com", "filimo.net",
        "namava.net", "aparatcdn.com", "digikala-cdn.com", "divar.cloud",
        "sotoon.com", "abrarvan.com", "parspooyesh.com", "fanap.com",
        "sadad.co", "bmi.co", "parsianbank.com", "samanbank.com",
        "eghtesadnovin.com", "sina24h.com", "shahr-bank.com", "postbank.com",
        "tejaratbank.com", "gardeshgari.com", "day24.com", "irankish.com",
        "sepehrpay.com", "samanpay.com", "fanava.com", "tapsell.com",
        "yektanet.com", "mediaad.org", "sabavision.com", "sanjagh.pro",
        "karlancer.com", "ponisha.com", "quera.org", "quera.com",
        "daneshjooyar.com", "faranesh.com", "toplearn.com", "sabzlearn.com",
        "neonlearn.com", "webprog.io", "roocket.com", "limonad.io",
        "zoomg.com", "gamenews.com", "vgdl.org", "par30games.net",
        "dlfox.com", "p30download.com", "softgozar.com", "sarzamin.org",
        "patoghu.com", "niksalehi.com", "akairan.com", "bartarinha.com",
        "seemorgh.com", "setare.com", "hamsafar.com", "alibaba.org",
        "safarmarket.com", "respina24.com", "ghasedak24.com", "pateh.com",
        "snapptrip.net", "zoodex.com", "delino.com", "chilivery.com",
        "raychat.io", "goftino.com", "crisp-ir.com", "kavenegar.io",
        "farapayamak.com", "melipayamak.com", "nic.org", "irnic.net",
        "iranhost.com", "netafraz.com", "mihanwebhost.com", "bertina.com",
        "iranpress.com"
    )

    @Volatile
    private var cachedDenyList: Set<String>? = null

    @Volatile
    private var cachedCuratedIranList: List<String>? = null

    fun parseListLines(rawText: String): List<String> = rawText
        .lineSequence()
        .map { it.substringBefore('#').trim().lowercase(Locale.US) }
        .filter { it.isNotEmpty() && !it.startsWith("geo:") }
        .distinct()
        .toList()

    fun loadDenyList(context: Context?): Set<String> {
        cachedDenyList?.let { return it }
        if (context == null) return DEFAULT_DENY_LIST
        val parsed = runCatching {
            context.resources.openRawResource(R.raw.geo_direct_denylist)
                .bufferedReader()
                .use { parseListLines(it.readText()) }
        }.getOrNull().orEmpty()
        val combined = if (parsed.isNotEmpty()) parsed.toSet() else DEFAULT_DENY_LIST
        cachedDenyList = combined
        return combined
    }

    fun loadCuratedIranList(context: Context?): List<String> {
        cachedCuratedIranList?.let { return it }
        if (context == null) return DEFAULT_CURATED_IRAN_LIST
        val parsed = runCatching {
            context.resources.openRawResource(R.raw.geo_iran_curated)
                .bufferedReader()
                .use { parseListLines(it.readText()) }
        }.getOrNull().orEmpty()
        val combined = if (parsed.isNotEmpty()) parsed else DEFAULT_CURATED_IRAN_LIST
        cachedCuratedIranList = combined
        return combined
    }

    fun isChainedBypassUnsafeRoute(routeChain: RouteChain): Boolean = when (routeChain) {
        RouteChain.PSIPHON_ONLY,
        RouteChain.AETHER_PSIPHON,
        RouteChain.PSIPHON_REVERSE,
        RouteChain.TOR_ONLY,
        RouteChain.AETHER_TOR,
        RouteChain.TOR_REVERSE -> true
        RouteChain.AETHER,
        RouteChain.SMART_AUTO,
        RouteChain.FIREFOX,
        RouteChain.AETHER_FIREFOX -> false
    }

    fun shouldSkipGeoDirectForChain(routeChain: RouteChain, settings: AppSettings): Boolean =
        isChainedBypassUnsafeRoute(routeChain) && !settings.applyGeoDirectOnChainedRoutes

    fun normalizeRuleKey(raw: String): String =
        raw.trim().lowercase(Locale.US)

    fun extractHostFromRule(raw: String): String {
        val trimmed = normalizeRuleKey(raw)
        return when {
            trimmed.startsWith("*.") -> trimmed.removePrefix("*.")
            trimmed.startsWith("domain:") -> trimmed.removePrefix("domain:")
            trimmed.startsWith("full:") -> trimmed.removePrefix("full:")
            trimmed.startsWith("regexp:") -> trimmed.removePrefix("regexp:")
            else -> trimmed
        }.trim('.')
    }

    /**
     * Returns true if the rule is an individual `.ir` domain/suffix covered already by `*.ir`.
     * Returns false for `*.ir` itself or for CIDRs/ports/geo tags.
     */
    fun isCoveredByWildcardIr(rule: String): Boolean {
        val norm = normalizeRuleKey(rule)
        if (norm == "*.ir" || norm == "domain:ir" || norm == ".ir" || norm == "ir") return false
        if (norm.contains('/') || norm.startsWith("port:") || norm.startsWith("geo")) return false
        val host = extractHostFromRule(norm)
        return host.endsWith(".ir") && host.length > 3
    }

    fun isDomainMatchedBySet(rule: String, forbiddenHosts: Set<String>): Boolean {
        if (forbiddenHosts.isEmpty()) return false
        val norm = normalizeRuleKey(rule)
        if (norm.contains('/') || norm.startsWith("port:") || norm.startsWith("geo")) return false
        val host = extractHostFromRule(norm)
        if (host.isEmpty()) return false
        for (forbiddenRaw in forbiddenHosts) {
            val forbidden = extractHostFromRule(forbiddenRaw)
            if (forbidden.isEmpty()) continue
            if (host == forbidden || host.endsWith(".$forbidden")) return true
            if ((norm.startsWith("*.") || norm.startsWith("domain:")) && forbidden.endsWith(".$host")) {
                return true
            }
        }
        return false
    }

    fun isRuleExcluded(rule: String, excludedGeoRules: Set<String>): Boolean {
        if (excludedGeoRules.isEmpty()) return false
        val norm = normalizeRuleKey(rule)
        val bare = extractHostFromRule(norm)
        return excludedGeoRules.any { ex ->
            val exNorm = normalizeRuleKey(ex)
            val exBare = extractHostFromRule(exNorm)
            exNorm == norm || (bare.isNotEmpty() && exBare == bare) ||
                (norm.startsWith("*.") && exNorm == bare) ||
                (exNorm.startsWith("*.") && norm == exBare)
        }
    }

    fun isIranIspBlockPageIp(ip: String): Boolean = ip.trim() in IRAN_ISP_BLOCK_PAGE_IPS

    fun normalizeQueryDomain(rawInput: String): String {
        var s = rawInput.trim().lowercase(Locale.US)
        if (s.isEmpty()) return ""
        val schemeIdx = s.indexOf("://")
        if (schemeIdx >= 0) {
            s = s.substring(schemeIdx + 3)
        }
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        if (s.contains('@')) s = s.substringAfter('@')
        if (s.startsWith("[") && s.contains("]")) {
            s = s.substringAfter("[").substringBefore("]")
        } else if (s.count { it == ':' } == 1) {
            s = s.substringBefore(':')
        }
        return s.trim('.')
    }

    fun matchesDomain(queryHost: String, rulePattern: String): Boolean {
        val host = normalizeQueryDomain(queryHost)
        val norm = normalizeRuleKey(rulePattern)
        if (host.isEmpty() || norm.isEmpty() || norm.contains('/') || norm.startsWith("port:") || norm.startsWith("geo")) {
            return false
        }
        return when {
            norm.startsWith("*.") -> {
                val suffix = norm.removePrefix("*.").trim('.')
                suffix.isNotEmpty() && (host == suffix || host.endsWith(".$suffix"))
            }
            norm.startsWith("domain:") -> {
                val suffix = norm.removePrefix("domain:").trim('.')
                suffix.isNotEmpty() && (host == suffix || host.endsWith(".$suffix"))
            }
            norm.startsWith("full:") -> {
                val exact = norm.removePrefix("full:").trim('.')
                host == exact
            }
            else -> host == norm || host.endsWith(".$norm")
        }
    }

    fun matchDomainAgainstRules(
        rawQuery: String,
        profile: VpnProfile,
        compiledEntries: List<CompiledRuleEntry>,
        settings: AppSettings,
        effectiveRoute: RouteChain
    ): DomainRuleMatch {
        val host = normalizeQueryDomain(rawQuery)
        if (host.isEmpty()) {
            return DomainRuleMatch(DomainRuleAction.PROXY, null, "default")
        }

        // 1. Check compiled BLOCK rules first
        for (entry in compiledEntries) {
            if (entry.direction == CompiledRuleDirection.BLOCK && matchesDomain(host, entry.rule)) {
                return DomainRuleMatch(DomainRuleAction.BLOCK, entry.rule, entry.sourceTag)
            }
        }
        // Check explicit profile block rules
        val profileBlock = RoutingRuleParser.parse(profile.blockRules).validRules
        for (parsed in profileBlock) {
            if (parsed.kind == RuleKind.DOMAIN || parsed.kind == RuleKind.DOMAIN_SUFFIX) {
                val pattern = if (parsed.kind == RuleKind.DOMAIN_SUFFIX) "*.${parsed.value}" else parsed.value
                if (!isRuleExcluded(pattern, settings.excludedGeoRules) && matchesDomain(host, pattern)) {
                    return DomainRuleMatch(DomainRuleAction.BLOCK, pattern, "profile")
                }
            }
        }

        // 2. Check built-in *.ir default (always active unless user explicitly excluded *.ir)
        if (host.endsWith(".ir") && !isRuleExcluded("*.ir", settings.excludedGeoRules)) {
            return DomainRuleMatch(DomainRuleAction.DIRECT, "*.ir", "built-in")
        }

        val skipGeoDirect = shouldSkipGeoDirectForChain(effectiveRoute, settings)
        val disableGeoDirect = settings.disableAllGeoDirectRules

        // 3. Check compiled DIRECT rules when not skipped/disabled
        if (!disableGeoDirect && !skipGeoDirect) {
            for (entry in compiledEntries) {
                if (entry.direction == CompiledRuleDirection.DIRECT && matchesDomain(host, entry.rule)) {
                    return DomainRuleMatch(DomainRuleAction.DIRECT, entry.rule, entry.sourceTag)
                }
            }
            val profileDirect = RoutingRuleParser.parse(profile.directRules).validRules
            for (parsed in profileDirect) {
                if (parsed.kind == RuleKind.DOMAIN || parsed.kind == RuleKind.DOMAIN_SUFFIX) {
                    val pattern = if (parsed.kind == RuleKind.DOMAIN_SUFFIX) "*.${parsed.value}" else parsed.value
                    if (!isRuleExcluded(pattern, settings.excludedGeoRules) && matchesDomain(host, pattern)) {
                        return DomainRuleMatch(DomainRuleAction.DIRECT, pattern, "profile")
                    }
                }
            }
        }

        return DomainRuleMatch(DomainRuleAction.PROXY, null, "tunnel")
    }
}
