package app.novavpn.core.net

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.NetworkFindingSeverity
import app.novavpn.domain.model.NetworkScanFinding
import app.novavpn.domain.model.NetworkScanRecord
import app.novavpn.domain.model.NetworkSettingDiff
import app.novavpn.domain.model.NetworkTrialResultRecord
import app.novavpn.domain.model.NetworkTunedSettings
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.VpnProfile
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class Udp443Status(val wireValue: String) {
    YES("yes"),
    NO("no"),
    UNKNOWN("unknown")
}

data class StageASummary(
    val online: Boolean,
    val publicIp: String? = null,
    val isp: String? = null,
    val asn: String? = null,
    val dnsHijackDetected: Boolean? = null,
    val aaaaHijackDetected: Boolean? = null,
    val systemDnsWorks: Boolean? = null,
    val plainCleanWorks: Boolean? = null,
    val plainMedianMs: Long? = null,
    val fastestCleanPlainPrimary: String? = null,
    val fastestCleanPlainSecondary: String? = null,
    val dohWorks: Boolean? = null,
    val dohMedianMs: Long? = null,
    val dotWorks: Boolean? = null,
    val dotMedianMs: Long? = null,
    val ipv4MedianMs: Long? = null,
    val ipv6MedianMs: Long? = null,
    val ipv6Healthy: Boolean? = null,
    val tlsReachableCount: Int? = null,
    val tlsTotalCount: Int? = null,
    val tlsResetCount: Int = 0,
    val tlsTimeoutCount: Int = 0,
    val tlsTamperCount: Int = 0,
    val udp443Status: Udp443Status = Udp443Status.UNKNOWN,
    val udp53DnsWorks: Boolean? = null,
    val lossPercent: Float? = null,
    val jitterMs: Long? = null,
    val medianRttMs: Long? = null,
    val pathMtu: Int? = null,
    val edgeReachablePercent: Float? = null,
    val edgeMedianRttMs: Long? = null
)

data class NetworkRecommendationOutput(
    val tuned: NetworkTunedSettings,
    val updatedProfile: VpnProfile,
    val diffs: List<NetworkSettingDiff>,
    val findings: List<NetworkScanFinding>,
    val bestDnsMethod: DnsMode?,
    val bestDnsPrimary: String?,
    val bestDnsSecondary: String?
)

/**
 * Pure recommendation & DNS hijack logic per B2/B5/B6/B8.
 */
object NetworkRecommendationEngine {

    val KNOWN_PUBLIC_DOH_PRIMARY = "https://cloudflare-dns.com/dns-query"
    val KNOWN_PUBLIC_DOH_SECONDARY = "1.1.1.1"
    val KNOWN_PUBLIC_DOT_PRIMARY = "1.1.1.1"
    val KNOWN_PUBLIC_DOT_SECONDARY = "8.8.8.8"

    fun computePathMtuFromMaxUdpPayload(maxAnsweredPayload: Int?): Int? {
        if (maxAnsweredPayload == null || maxAnsweredPayload <= 0) return null
        return maxAnsweredPayload + 28
    }

    fun computeRecommendedTunnelMtu(estimatedPathMtu: Int?): Int? {
        if (estimatedPathMtu == null) return null
        return minOf(1500, estimatedPathMtu - 80).coerceIn(1280, 1500)
    }

    fun isIpv6Healthy(ipv4MedianMs: Long?, ipv6MedianMs: Long?): Boolean {
        if (ipv4MedianMs == null || ipv6MedianMs == null || ipv4MedianMs <= 0L) return false
        return ipv6MedianMs <= (ipv4MedianMs * 1.5)
    }

    fun computeRecommendedValidateSecs(successfulReadyMs: List<Long>): Int? {
        val valid = successfulReadyMs.filter { it > 0L }.sorted()
        if (valid.isEmpty()) return null
        val p90Idx = ((valid.size - 1) * 0.9).toInt().coerceIn(0, valid.lastIndex)
        val p90Ms = valid[p90Idx]
        val secs = ceil(p90Ms / 1000.0).toInt() + 3
        return secs.coerceIn(8, 20)
    }

    fun recommendDns(stageA: StageASummary): Triple<DnsMode, String, String>? {
        val hijack = stageA.dnsHijackDetected == true
        val systemBroken = stageA.systemDnsWorks == false
        val dohOk = stageA.dohWorks == true
        val dotOk = stageA.dotWorks == true
        val plainOk = stageA.plainCleanWorks == true

        val plainPrimary = stageA.fastestCleanPlainPrimary ?: "1.1.1.1"
        val plainSecondary = stageA.fastestCleanPlainSecondary ?: "8.8.8.8"

        if (hijack || systemBroken) {
            return when {
                dohOk -> Triple(DnsMode.DOH, KNOWN_PUBLIC_DOH_PRIMARY, KNOWN_PUBLIC_DOH_SECONDARY)
                dotOk -> Triple(DnsMode.DOT, KNOWN_PUBLIC_DOT_PRIMARY, KNOWN_PUBLIC_DOT_SECONDARY)
                plainOk -> Triple(DnsMode.PLAIN, plainPrimary, plainSecondary)
                else -> null
            }
        }

        val candidates = buildList {
            if (dohOk) add(Triple(DnsMode.DOH, stageA.dohMedianMs ?: Long.MAX_VALUE, KNOWN_PUBLIC_DOH_PRIMARY to KNOWN_PUBLIC_DOH_SECONDARY))
            if (dotOk) add(Triple(DnsMode.DOT, stageA.dotMedianMs ?: Long.MAX_VALUE, KNOWN_PUBLIC_DOT_PRIMARY to KNOWN_PUBLIC_DOT_SECONDARY))
            if (plainOk) add(Triple(DnsMode.PLAIN, stageA.plainMedianMs ?: Long.MAX_VALUE, plainPrimary to plainSecondary))
        }
        val best = candidates.minByOrNull { it.second } ?: return null
        return Triple(best.first, best.third.first, best.third.second)
    }

    fun pickWinnerTrial(trials: List<NetworkTrialResultRecord>): NetworkTrialResultRecord? {
        return trials
            .filter { it.success }
            .maxWithOrNull(
                compareBy<NetworkTrialResultRecord> { it.throughputMbps }
                    .thenByDescending { it.readyMs }
                    .thenByDescending { it.rttMs ?: Long.MAX_VALUE }
            )
    }

    fun recommend(
        fingerprint: NetworkFingerprint,
        baselineProfile: VpnProfile,
        stageA: StageASummary,
        trials: List<NetworkTrialResultRecord>,
        hasExistingGoodGatewayForNetwork: Boolean
    ): NetworkRecommendationOutput {
        val dnsChoice = recommendDns(stageA)
        val winner = pickWinnerTrial(trials)
        val h3Trial = trials.firstOrNull {
            it.success && (it.masqueOverH2 == false || it.name.contains("H3", ignoreCase = true) || it.name.contains("HTTP/3", ignoreCase = true))
        }
        val h2Trial = trials.firstOrNull {
            it.success && (it.masqueOverH2 == true || it.name.contains("H2", ignoreCase = true) || it.name.contains("HTTP/2", ignoreCase = true))
        }

        val recommendedMasqueOverH2: Boolean? = when {
            stageA.udp443Status == Udp443Status.NO || stageA.udp443Status == Udp443Status.UNKNOWN -> true
            h2Trial != null && h3Trial != null -> h2Trial.throughputMbps >= h3Trial.throughputMbps
            h3Trial != null && winner?.name == h3Trial.name && stageA.udp443Status == Udp443Status.YES -> false
            winner?.masqueOverH2 != null -> winner.masqueOverH2
            winner != null && winner.name.contains("H2", ignoreCase = true) -> true
            else -> null
        }

        val recommendedObfuscation: ObfuscationProfile? = winner?.let { w ->
            w.obfuscation ?: inferObfuscationFromTrialName(w.name)
        }
        val recommendedProtocol: AetherProtocol? = winner?.let { w ->
            w.aetherProtocol ?: inferProtocolFromTrialName(w.name)
        }
        val recommendedTlsFragment: Boolean? = when {
            winner?.tlsFragment == true -> true
            winner?.name?.contains("Fragment", ignoreCase = true) == true -> true
            else -> null
        }

        val recommendedIpv6: Boolean? = if (stageA.ipv6Healthy != null || stageA.aaaaHijackDetected != null) {
            (stageA.ipv6Healthy == true) && (stageA.aaaaHijackDetected != true)
        } else {
            null
        }

        val recommendedMtu = computeRecommendedTunnelMtu(stageA.pathMtu)
        val recommendedValidateSecs = computeRecommendedValidateSecs(
            trials.filter { it.success }.map { it.readyMs }
        )

        val highLossOrJitter = (stageA.lossPercent != null && stageA.lossPercent > 5f) ||
            (stageA.jitterMs != null && stageA.jitterMs > 150L)
        val recommendedPingInterval = if (highLossOrJitter) 10 else null
        val recommendedPingLimit = if (highLossOrJitter) 4 else null
        val recommendedScanLevel = if (hasExistingGoodGatewayForNetwork || !winner?.selectedGateway.isNullOrBlank()) 1 else null

        val tuned = NetworkTunedSettings(
            dnsMode = dnsChoice?.first,
            customDnsPrimary = dnsChoice?.second,
            customDnsSecondary = dnsChoice?.third,
            masqueOverH2 = recommendedMasqueOverH2,
            tlsFragment = recommendedTlsFragment,
            obfuscation = recommendedObfuscation,
            aetherProtocol = recommendedProtocol,
            ipv6Enabled = recommendedIpv6,
            mtu = recommendedMtu,
            validateSecs = recommendedValidateSecs,
            pingIntervalSec = recommendedPingInterval,
            pingFailureLimit = recommendedPingLimit,
            scanLevel = recommendedScanLevel,
            winningGateway = winner?.selectedGateway
        )

        val profileId = ConnectivityHelper.buildNetworkProfileId(fingerprint.key)
        val profileName = "Nova - ${fingerprint.label}"
        var next = baselineProfile.copy(
            id = profileId,
            name = profileName
        )
        tuned.dnsMode?.let { next = next.copy(dnsMode = it) }
        tuned.customDnsPrimary?.let { next = next.copy(customDnsPrimary = it) }
        tuned.customDnsSecondary?.let { next = next.copy(customDnsSecondary = it) }
        tuned.masqueOverH2?.let { next = next.copy(masqueOverH2 = it) }
        tuned.tlsFragment?.let { next = next.copy(tlsFragment = it) }
        tuned.obfuscation?.let { next = next.copy(obfuscation = it) }
        tuned.aetherProtocol?.let { next = next.copy(aetherProtocol = it) }
        tuned.ipv6Enabled?.let { next = next.copy(ipv6Enabled = it) }
        tuned.mtu?.let { next = next.copy(mtu = it) }
        tuned.validateSecs?.let { next = next.copy(validateSecs = it) }
        tuned.pingIntervalSec?.let { next = next.copy(pingIntervalSec = it) }
        tuned.pingFailureLimit?.let { next = next.copy(pingFailureLimit = it) }
        tuned.scanLevel?.let { next = next.copy(scanLevel = it) }

        val diffs = buildSettingDiffs(baselineProfile, next)
        val findings = buildFindings(stageA, trials, winner, tuned)

        return NetworkRecommendationOutput(
            tuned = tuned,
            updatedProfile = next,
            diffs = diffs,
            findings = findings,
            bestDnsMethod = dnsChoice?.first,
            bestDnsPrimary = dnsChoice?.second,
            bestDnsSecondary = dnsChoice?.third
        )
    }

    fun buildSettingDiffs(before: VpnProfile, after: VpnProfile): List<NetworkSettingDiff> = buildList {
        if (before.dnsMode != after.dnsMode || before.customDnsPrimary != after.customDnsPrimary) {
            add(
                NetworkSettingDiff(
                    key = "dns",
                    labelEn = "DNS",
                    labelFa = "DNS",
                    beforeValue = "${before.dnsMode.name} (${before.customDnsPrimary})",
                    afterValue = "${after.dnsMode.name} (${after.customDnsPrimary})"
                )
            )
        }
        if (before.aetherProtocol != after.aetherProtocol) {
            add(
                NetworkSettingDiff(
                    key = "protocol",
                    labelEn = "Protocol",
                    labelFa = "پروتکل",
                    beforeValue = before.aetherProtocol.name,
                    afterValue = after.aetherProtocol.name
                )
            )
        }
        if (before.masqueOverH2 != after.masqueOverH2) {
            add(
                NetworkSettingDiff(
                    key = "carrier",
                    labelEn = "Transport",
                    labelFa = "حامل",
                    beforeValue = if (before.masqueOverH2) "HTTP/2" else "HTTP/3",
                    afterValue = if (after.masqueOverH2) "HTTP/2" else "HTTP/3"
                )
            )
        }
        if (before.obfuscation != after.obfuscation) {
            add(
                NetworkSettingDiff(
                    key = "obfuscation",
                    labelEn = "Obfuscation",
                    labelFa = "مبهم‌سازی",
                    beforeValue = shortObfLabelEn(before.obfuscation),
                    afterValue = shortObfLabelEn(after.obfuscation)
                )
            )
        }
        if (before.tlsFragment != after.tlsFragment) {
            add(
                NetworkSettingDiff(
                    key = "tls_fragment",
                    labelEn = "TLS Fragment",
                    labelFa = "تکه‌سازی TLS",
                    beforeValue = if (before.tlsFragment) "ON" else "OFF",
                    afterValue = if (after.tlsFragment) "ON" else "OFF"
                )
            )
        }
        if (before.ipv6Enabled != after.ipv6Enabled) {
            add(
                NetworkSettingDiff(
                    key = "ipv6",
                    labelEn = "IPv6",
                    labelFa = "IPv6",
                    beforeValue = if (before.ipv6Enabled) "ON" else "OFF",
                    afterValue = if (after.ipv6Enabled) "ON" else "OFF"
                )
            )
        }
        if (before.mtu != after.mtu) {
            add(
                NetworkSettingDiff(
                    key = "mtu",
                    labelEn = "MTU",
                    labelFa = "MTU",
                    beforeValue = before.mtu.toString(),
                    afterValue = after.mtu.toString()
                )
            )
        }
        if (before.validateSecs != after.validateSecs) {
            add(
                NetworkSettingDiff(
                    key = "validate_secs",
                    labelEn = "Probe timeout",
                    labelFa = "مهلت بررسی",
                    beforeValue = "${before.validateSecs}s",
                    afterValue = "${after.validateSecs}s"
                )
            )
        }
        if (before.pingIntervalSec != after.pingIntervalSec || before.pingFailureLimit != after.pingFailureLimit) {
            add(
                NetworkSettingDiff(
                    key = "ping",
                    labelEn = "Health check",
                    labelFa = "بررسی سلامت",
                    beforeValue = "${before.pingIntervalSec}s / ${before.pingFailureLimit}",
                    afterValue = "${after.pingIntervalSec}s / ${after.pingFailureLimit}"
                )
            )
        }
        if (before.scanLevel != after.scanLevel) {
            add(
                NetworkSettingDiff(
                    key = "scan_level",
                    labelEn = "Scan level",
                    labelFa = "سطح اسکن",
                    beforeValue = scanLevelName(before.scanLevel),
                    afterValue = scanLevelName(after.scanLevel)
                )
            )
        }
    }

    private fun buildFindings(
        stageA: StageASummary,
        trials: List<NetworkTrialResultRecord>,
        winner: NetworkTrialResultRecord?,
        tuned: NetworkTunedSettings
    ): List<NetworkScanFinding> = buildList {
        if (!stageA.online) {
            add(
                NetworkScanFinding(
                    id = "offline",
                    severity = NetworkFindingSeverity.PROBLEM,
                    titleEn = "Device offline — network probes not measured",
                    titleFa = "دستگاه آفلاین است — تست‌ها اندازه‌گیری نشدند"
                )
            )
            return@buildList
        }

        // DNS finding
        when {
            stageA.dnsHijackDetected == true -> {
                val applied = tuned.dnsMode?.name ?: "DoH"
                add(
                    NetworkScanFinding(
                        id = "dns",
                        severity = NetworkFindingSeverity.PROBLEM,
                        titleEn = "DNS hijacked by ISP -> $applied set",
                        titleFa = "DNS توسط اپراتور دستکاری شده ← $applied تنظیم شد",
                        autoAppliedEn = applied,
                        autoAppliedFa = applied
                    )
                )
            }
            stageA.systemDnsWorks == false -> {
                val applied = tuned.dnsMode?.name ?: "DoH"
                add(
                    NetworkScanFinding(
                        id = "dns",
                        severity = NetworkFindingSeverity.WARNING,
                        titleEn = "System DNS failing -> $applied set",
                        titleFa = "DNS سیستم با خطا مواجه شد ← $applied تنظیم شد",
                        autoAppliedEn = applied,
                        autoAppliedFa = applied
                    )
                )
            }
            stageA.dnsHijackDetected == false -> {
                val applied = tuned.dnsMode?.name ?: "Clean"
                add(
                    NetworkScanFinding(
                        id = "dns",
                        severity = NetworkFindingSeverity.OK,
                        titleEn = "DNS clean -> fastest ($applied) chosen",
                        titleFa = "DNS سالم است ← سریع‌ترین ($applied) انتخاب شد"
                    )
                )
            }
        }

        // UDP 443 / QUIC finding
        when (stageA.udp443Status) {
            Udp443Status.NO -> add(
                NetworkScanFinding(
                    id = "udp443",
                    severity = NetworkFindingSeverity.WARNING,
                    titleEn = "UDP 443 blocked -> using HTTP/2",
                    titleFa = "پورت UDP 443 مسدود است ← استفاده از HTTP/2"
                )
            )
            Udp443Status.YES -> add(
                NetworkScanFinding(
                    id = "udp443",
                    severity = NetworkFindingSeverity.OK,
                    titleEn = "UDP 443 / QUIC is open",
                    titleFa = "پورت UDP 443 / QUIC باز است"
                )
            )
            Udp443Status.UNKNOWN -> Unit
        }

        // Path MTU
        if (stageA.pathMtu != null && tuned.mtu != null) {
            add(
                NetworkScanFinding(
                    id = "mtu",
                    severity = if (stageA.pathMtu < 1400) NetworkFindingSeverity.WARNING else NetworkFindingSeverity.OK,
                    titleEn = "Path MTU ~${stageA.pathMtu} -> MTU ${tuned.mtu}",
                    titleFa = "MTU مسیر ~${stageA.pathMtu} ← MTU ${tuned.mtu}"
                )
            )
        }

        // TLS integrity
        if (stageA.tlsTamperCount > 0 || stageA.tlsResetCount > 0) {
            add(
                NetworkScanFinding(
                    id = "tls",
                    severity = if (stageA.tlsTamperCount > 0) NetworkFindingSeverity.PROBLEM else NetworkFindingSeverity.WARNING,
                    titleEn = "TLS interference: ${stageA.tlsResetCount} resets, ${stageA.tlsTamperCount} cert errors",
                    titleFa = "اختلال TLS: ${stageA.tlsResetCount} قطع ناگهانی، ${stageA.tlsTamperCount} خطای گواهی"
                )
            )
        }

        // Loss & Jitter
        if (stageA.lossPercent != null || stageA.jitterMs != null) {
            val loss = stageA.lossPercent?.roundToInt() ?: 0
            val jitter = stageA.jitterMs ?: 0L
            val isBad = (stageA.lossPercent ?: 0f) > 5f || jitter > 150L
            add(
                NetworkScanFinding(
                    id = "quality",
                    severity = if (isBad) NetworkFindingSeverity.WARNING else NetworkFindingSeverity.OK,
                    titleEn = if (isBad) {
                        "Unstable link (${loss}% loss, ${jitter} ms jitter) -> faster health checks"
                    } else {
                        "Link quality good (${loss}% loss, ${jitter} ms jitter)"
                    },
                    titleFa = if (isBad) {
                        "لینک ناپایدار (${loss}٪ افت، جیتر ${jitter} ms) ← بررسی سلامت سریع‌تر"
                    } else {
                        "کیفیت لینک مطلوب (${loss}٪ افت، جیتر ${jitter} ms)"
                    }
                )
            )
        }

        // IPv6
        if (stageA.ipv6Healthy != null) {
            add(
                NetworkScanFinding(
                    id = "ipv6",
                    severity = if (stageA.ipv6Healthy && stageA.aaaaHijackDetected != true) {
                        NetworkFindingSeverity.OK
                    } else {
                        NetworkFindingSeverity.WARNING
                    },
                    titleEn = if (stageA.ipv6Healthy && stageA.aaaaHijackDetected != true) {
                        "IPv6 healthy -> enabled"
                    } else {
                        "IPv6 unavailable/slow -> IPv4 only"
                    },
                    titleFa = if (stageA.ipv6Healthy && stageA.aaaaHijackDetected != true) {
                        "IPv6 سالم است ← فعال شد"
                    } else {
                        "IPv6 کند یا غیرفعال ← فقط IPv4"
                    }
                )
            )
        }

        // Trial winner summary
        if (winner != null) {
            val failedExample = trials.firstOrNull { !it.success }
            val readySec = (winner.readyMs / 1000.0)
            val failedSuffixEn = failedExample?.let { ", ${it.name} failed" }.orEmpty()
            val failedSuffixFa = failedExample?.let { "، ${it.nameFa.ifBlank { it.name }} ناموفق" }.orEmpty()
            add(
                NetworkScanFinding(
                    id = "trial_winner",
                    severity = NetworkFindingSeverity.OK,
                    titleEn = "${winner.name} connected in ${String.format("%.1f", readySec)} s (${String.format("%.1f", winner.throughputMbps)} Mbps)$failedSuffixEn",
                    titleFa = "${winner.nameFa.ifBlank { winner.name }} در ${String.format("%.1f", readySec)} ثانیه وصل شد (${String.format("%.1f", winner.throughputMbps)} Mbps)$failedSuffixFa"
                )
            )
        } else if (trials.isNotEmpty()) {
            add(
                NetworkScanFinding(
                    id = "trial_none",
                    severity = NetworkFindingSeverity.PROBLEM,
                    titleEn = "No Aether trial succeeded on this network",
                    titleFa = "هیچ ترایال Aether در این شبکه موفق نشد"
                )
            )
        }
    }

    fun inferObfuscationFromTrialName(name: String): ObfuscationProfile? = when {
        name.contains("Firewall", ignoreCase = true) -> ObfuscationProfile.FIREWALL
        name.contains("Aggressive", ignoreCase = true) -> ObfuscationProfile.AGGRESSIVE
        name.contains("GFW", ignoreCase = true) -> ObfuscationProfile.AGGRESSIVE_DPI
        name.contains("Light", ignoreCase = true) -> ObfuscationProfile.QUIC_TLS_CAMO
        name.contains("Off", ignoreCase = true) || name.contains("None", ignoreCase = true) -> ObfuscationProfile.NONE
        name.contains("Balanced", ignoreCase = true) -> ObfuscationProfile.AUTO
        else -> null
    }

    fun inferProtocolFromTrialName(name: String): AetherProtocol? = when {
        name.contains("WireGuard", ignoreCase = true) -> AetherProtocol.WIREGUARD
        name.contains("MASQUE", ignoreCase = true) -> AetherProtocol.MASQUE
        else -> null
    }

    fun shortObfLabelEn(obf: ObfuscationProfile): String = when (obf) {
        ObfuscationProfile.AUTO -> "Balanced"
        ObfuscationProfile.NONE -> "Off"
        ObfuscationProfile.QUIC_TLS_CAMO -> "Light"
        ObfuscationProfile.WIREGUARD_NOISE -> "WG Noise"
        ObfuscationProfile.AGGRESSIVE_DPI -> "GFW"
        ObfuscationProfile.FIREWALL -> "Firewall"
        ObfuscationProfile.AGGRESSIVE -> "Aggressive"
    }

    private fun scanLevelName(level: Int): String = when (level) {
        1 -> "Fast"
        3 -> "Deep"
        else -> "Balanced"
    }
}

object DnsHijackDetector {
    fun isBogusOrHijackedIp(ip: String): Boolean {
        val clean = ip.trim().lowercase()
        if (clean.isBlank()) return true
        if (clean == "0.0.0.0" || clean == "::" || clean == "::1") return true
        // 10.10.34.0/24 Iran censorship DNS hijack range
        if (clean.startsWith("10.10.34.")) return true
        // IPv4 private / loopback / link-local / CGNAT
        if (clean.startsWith("127.") || clean.startsWith("10.") || clean.startsWith("192.168.")) return true
        if (clean.startsWith("169.254.")) return true
        val parts = clean.split('.')
        if (parts.size == 4) {
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true
        }
        // IPv6 ULA fc00::/7 or link-local fe80::/10
        if (clean.startsWith("fc") || clean.startsWith("fd") || clean.startsWith("fe80:")) return true
        return false
    }

    /**
     * Evaluates resolved IPs per resolver method across domains to detect bogus/hijack IPs
     * or disagreement with the majority of resolvers.
     */
    fun isMethodHijacked(
        methodAnswersByDomain: Map<String, List<String>>,
        allOtherAnswersByDomain: Map<String, Set<String>>
    ): Boolean {
        var disagreementCount = 0
        var comparableDomains = 0
        for ((domain, ips) in methodAnswersByDomain) {
            if (ips.isEmpty()) continue
            if (ips.any { isBogusOrHijackedIp(it) }) return true
            val others = allOtherAnswersByDomain[domain].orEmpty()
            if (others.isNotEmpty()) {
                comparableDomains++
                val overlap = ips.any { it in others }
                if (!overlap && !sameSlash16(ips, others)) {
                    disagreementCount++
                }
            }
        }
        return comparableDomains >= 2 && disagreementCount >= 2
    }

    private fun sameSlash16(a: List<String>, b: Set<String>): Boolean {
        fun prefix16(ip: String): String? {
            val p = ip.split('.')
            return if (p.size == 4) "${p[0]}.${p[1]}" else null
        }
        val pa = a.mapNotNull(::prefix16).toSet()
        val pb = b.mapNotNull(::prefix16).toSet()
        return pa.isNotEmpty() && pa.any { it in pb }
    }
}
