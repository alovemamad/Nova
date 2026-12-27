package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterCause
import app.novavpn.core.antifilter.AntiFilterDiagnosis
import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.GatewayProbeEntry
import app.novavpn.core.antifilter.Remedy
import app.novavpn.core.antifilter.RemedyContext
import app.novavpn.core.antifilter.RemedyKind
import app.novavpn.core.net.DnsResolverCatalog
import app.novavpn.core.net.H3DataplaneState
import app.novavpn.core.net.H3ProbeState
import app.novavpn.core.net.MtuOverhead
import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import java.util.Locale

/**
 * Pure Kotlin Playbook causes ("symptom -> real test -> remedy") for Round 11 diagnostics.
 * Summary lines are always built strictly from [PlaybookCause] values — never from remedy labels.
 */
enum class PlaybookCause(val labelFa: String, val labelEn: String) {
    QUIC_BLOCKED("QUIC بسته", "QUIC blocked"),
    H3_DATAPLANE_NEEDS_VIA("مسیر H3 ساده بسته است؛ نیاز به handshake-via", "Plain H3 data-plane blocked; needs handshake-via"),
    H2_STALL("توقف/stall روی H2", "H2 keepalive stall"),
    IPV6_DATAPLANE_BAD("مسیر IPv6 بدون انتقال داده", "IPv6 data-plane failed"),
    DNS_POISONED("DNS مسموم", "DNS poisoned"),
    DOH_DOT_BLOCKED("DoH/DoT بسته", "DoH/DoT blocked"),
    GATEWAY_CACHE_STALE("کش دروازه قدیمی است", "Gateway cache stale"),
    SNI_THROTTLED("SNI محدود (upload کند)", "SNI throttled"),
    MTU_BLACKHOLE("افت بسته‌های بزرگ (MTU)", "MTU black-hole"),
    NETWORK_VERY_SLOW("شبکه کند", "Very slow/congested network"),
    CAPTIVE_PORTAL("نیاز به ورود شبکه (Captive Portal)", "Captive portal detected"),
    CLOCK_SKEW("اختلاف ساعت دستگاه", "Device clock skew"),
    PORT_53_HIJACKED("پورت ۵۳ ربوده شده", "Port 53 hijacked"),
    UNKNOWN_FLAKY("نامشخص/نوسانی", "Unknown/Flaky"),
    ALL_FAILED_FIREFOX("تمام مسیرهای اصلی پاسخ ندادند", "All primary paths failed");

    fun formatWithDetail(rttMedianMs: Long? = null): String = when (this) {
        NETWORK_VERY_SLOW -> if (rttMedianMs != null && rttMedianMs > 0L) {
            "شبکه کند (${rttMedianMs}ms)"
        } else {
            labelFa
        }
        else -> labelFa
    }
}

/**
 * A concrete executable remedy candidate emitted by [DiagnosticsPlaybook].
 */
data class PlaybookRemedy(
    val id: String,
    val cause: PlaybookCause,
    val labelFa: String,
    val routeChain: RouteChain = RouteChain.AETHER,
    val protocol: AetherProtocol = AetherProtocol.MASQUE,
    val masqueOverH2: Boolean = true,
    val handshakeVia: String = "",
    val sni: String = "",
    val gatewayEndpoint: String = "",
    val useInTunnelDns: Boolean = false,
    val dnsResolver: String = "",
    val mtu: Int? = null,
    val ipv4Only: Boolean = false,
    val maxVerifyTimeoutMs: Long = DEFAULT_VERIFY_TIMEOUT_MS,
    val isFirefoxFallback: Boolean = false,
    val limitationsFa: String = "",
    val sourceTag: String = "playbook",
    val legacyRemedy: Remedy? = null
) {
    companion object {
        const val DEFAULT_VERIFY_TIMEOUT_MS = app.novavpn.core.tun.RouteTimeoutBudgets.H2_MS
        const val PSIPHON_VERIFY_TIMEOUT_MS = app.novavpn.core.tun.RouteTimeoutBudgets.H2_PSIPHON_MS
    }
}

data class PlaybookInput(
    val operatorId: OperatorId = OperatorId.OTHER,
    val operatorKey: String = "",
    val networkProfile: NetworkProfile? = null,
    val scanResult: AntiFilterScanResult? = null,
    val learnedCombo: LearnedMasqueCombo? = null,
    val requestedExitCountry: String = "",
    val currentGateway: String = "",
    val currentSni: String = "",
    val currentMtu: Int = MtuOverhead.MAX_MTU,
    val isConnected: Boolean = false,
    val hasH2Stall: Boolean = false,
    val hasMtuDataPlaneDrop: Boolean = false,
    val v6GatewayTrafficFailed: Boolean = false,
    val gatewayCacheStale: Boolean = false,
    val captivePortalDetected: Boolean = false,
    val clockSkewDetected: Boolean = false,
    val port53Hijacked: Boolean = false,
    val tcp443LatencyMs: Long? = null,
    val alternateSnis: List<String> = emptyList(),
    val nowMs: Long = System.currentTimeMillis()
)

data class PlaybookPlan(
    val causes: List<PlaybookCause>,
    val remedies: List<PlaybookRemedy>,
    val slowNetworkMode: Boolean,
    val timeoutMultiplier: Int,
    val skipSuspiciousAndBlockedMarks: Boolean,
    val ipv4Only: Boolean,
    val filteredGateways: List<GatewayProbeEntry>,
    val userNoticeFa: String?,
    val rttMedianMs: Long?,
    val recommendedRouteSummaryFa: String,
    val effectiveMtuCap: Int
) {
    /**
     * Strictly constructs the 3-line honest Persian summary from [PlaybookCause] values.
     * NEVER outputs a remedy label as the main problem.
     */
    fun buildSummaryLinesFa(
        appliedActionFa: String? = null,
        actionDurationMs: Long? = null,
        outcomeFa: String? = null
    ): List<String> {
        val causeText = if (causes.isEmpty()) {
            "مشکل جدی در شبکه دیده نشد"
        } else {
            causes.joinToString(" + ") { it.formatWithDetail(rttMedianMs) }
        }
        val firstAction = appliedActionFa?.takeIf { it.isNotBlank() }
            ?: remedies.firstOrNull()?.labelFa
            ?: "بررسی مجدد شبکه"
        val actionSuffix = if (actionDurationMs != null && actionDurationMs > 0L) {
            val secs = (actionDurationMs / 1000L).coerceAtLeast(1L)
            " (تست‌شده، ${secs}s)"
        } else {
            ""
        }
        val finalOutcome = outcomeFa?.takeIf { it.isNotBlank() }
            ?: if (causes.isEmpty()) "اتصال عادی است" else "در انتظار تأیید با تونل واقعی"
        return listOf(
            "علت: $causeText",
            "اقدام: $firstAction$actionSuffix",
            "نتیجه: $finalOutcome"
        )
    }

    fun mainCauseTextFa(): String = if (causes.isEmpty()) {
        "مشکل جدی در شبکه دیده نشد"
    } else {
        causes.joinToString(" + ") { it.formatWithDetail(rttMedianMs) }
    }
}

object DiagnosticsPlaybook {
    const val VERY_SLOW_RTT_MS = 600L
    const val KNOWLEDGE_BASE_TTL_MS = 24L * 60L * 60L * 1000L // 24h expiry
    const val PROBE_HYPOTHESIS_TTL_MS = 30L * 60L * 1000L // 30m max for probe hypotheses (R8/R9)
    const val KNOWLEDGE_BASE_MAX_CONSEC_FAILS = 2
    const val MAX_PRIMARY_REMEDIES = 3
    const val SLOW_NETWORK_NOTICE_FA = "شبکه فعلاً کند است؛ دوباره تلاش می‌کنم"
    const val H3_LOCK_TEMP_OVERRIDE_NOTICE_FA = "قفل H3 روی این شبکه کار نکرد؛ موقتاً از مسیر دیگر وصل شدم"
    const val FIREFOX_LIMITATIONS_FA = "محدودیت: مناسب مرور وب و ترافیک سازگار با پروکسی؛ بدون تضمین انتخاب کشور دلخواه."

    enum class EvidenceSource {
        REAL_TUNNEL,
        PROBE
    }

    data class KnowledgeHypothesis(
        val key: String,
        val value: String,
        val source: EvidenceSource,
        val timestampMs: Long,
        val sampleCount: Int,
        val expiresAtMs: Long
    ) {
        fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
    }

    /**
     * R9: Resolves a conflict between an existing hypothesis and a new observation.
     * A [EvidenceSource.PROBE] result MUST NEVER override an unexpired [EvidenceSource.REAL_TUNNEL] result.
     * When a real tunnel observation arrives, it always wins and replaces stale hypotheses.
     */
    fun resolveHypothesisConflict(
        existing: KnowledgeHypothesis?,
        incoming: KnowledgeHypothesis,
        nowMs: Long
    ): KnowledgeHypothesis {
        if (existing == null || existing.isExpired(nowMs)) return incoming
        if (incoming.source == EvidenceSource.REAL_TUNNEL) return incoming
        if (existing.source == EvidenceSource.REAL_TUNNEL && incoming.source == EvidenceSource.PROBE) {
            return existing
        }
        return if (incoming.timestampMs >= existing.timestampMs) incoming else existing
    }

    /**
     * Evaluates real MASQUE plain-H3 data-plane state strictly from real tunnel history.
     * Direct QUIC probes NEVER produce [H3DataplaneState.OK].
     */
    fun computeRealH3Dataplane(
        learnedCombo: LearnedMasqueCombo?,
        nowMs: Long,
        ttlMs: Long = KNOWLEDGE_BASE_TTL_MS
    ): H3DataplaneState {
        if (learnedCombo == null) return H3DataplaneState.UNKNOWN
        val plainBlocked = learnedCombo.plainH3BlockedUntilMs > nowMs ||
            learnedCombo.h3BlockedUntilMs > nowMs ||
            (learnedCombo.lastH3PlainFailAtMs > 0L && (nowMs - learnedCombo.lastH3PlainFailAtMs) in 0L..ttlMs)
        if (plainBlocked) return H3DataplaneState.FAIL
        val hasFreshPlainSuccess = learnedCombo.lastH3SuccessAtMs > 0L &&
            (nowMs - learnedCombo.lastH3SuccessAtMs) in 0L..ttlMs &&
            learnedCombo.lastH3ViaSuccessAtMs < learnedCombo.lastH3SuccessAtMs
        return if (hasFreshPlainSuccess) H3DataplaneState.OK else H3DataplaneState.UNKNOWN
    }

    /** True when real MASQUE tunnel history proves H3+handshake-via succeeded within TTL. */
    fun hasFreshH3ViaSuccess(
        learnedCombo: LearnedMasqueCombo?,
        nowMs: Long,
        ttlMs: Long = KNOWLEDGE_BASE_TTL_MS
    ): Boolean {
        if (learnedCombo == null) return false
        return learnedCombo.lastH3ViaSuccessAtMs > 0L &&
            (nowMs - learnedCombo.lastH3ViaSuccessAtMs) in 0L..ttlMs
    }

    /**
     * Single canonical producer for [AntiFilterCause.H3_DATAPLANE_BLOCKED] remedies.
     * Consumers (AntiFilterDiagnosis, NovaVpnViewModel, DiagnosticsPlaybook) reuse this helper
     * instead of constructing duplicate H3_DATAPLANE_BLOCKED diagnoses inline.
     */
    fun buildH3DataplaneRemedy(
        viaCountry: String,
        sni: String = "auto",
        evidence: String,
        confidence: Double = 0.96,
        kind: RemedyKind = RemedyKind.ENABLE_HANDSHAKE_VIA,
        carrier: String? = null
    ): Remedy {
        val normCountry = viaCountry.trim().uppercase(Locale.ROOT).ifBlank { "US" }
        val params = buildMap {
            if (carrier != null) {
                put("carrier", carrier)
            } else {
                put("country", normCountry)
            }
            if (sni.isNotBlank()) put("sni", sni.trim())
        }
        return Remedy(
            kind = kind,
            cause = AntiFilterCause.H3_DATAPLANE_BLOCKED,
            params = params,
            evidence = evidence,
            confidence = confidence
        )
    }

    /**
     * W5: Determines whether an existing user profile that locked plain H3 should be temporarily
     * overridden (in-memory only, never modifying disk profile) with H3+handshake-via.
     */
    fun shouldTemporarilyOverrideH3Lock(
        profileMasqueOverH2: Boolean,
        quicReachable: Boolean?,
        plainH3Failed: Boolean,
        operatorId: OperatorId = OperatorId.OTHER
    ): Boolean {
        if (profileMasqueOverH2) return false // not H3-locked
        return quicReachable == true && (plainH3Failed || operatorId == OperatorId.MCI)
    }

    fun resolveViaCountry(
        requestedExitCountry: String,
        learnedCombo: LearnedMasqueCombo?
    ): String {
        val learnedVia = learnedCombo?.lastHandshakeVia?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val reqVia = requestedExitCountry.trim().uppercase(Locale.ROOT)
        return when {
            reqVia.matches(Regex("^[A-Z]{2}$")) -> reqVia
            learnedVia.matches(Regex("^[A-Z]{2}$")) -> learnedVia
            else -> "DE"
        }
    }

    fun isVerySlowNetwork(
        networkProfile: NetworkProfile?,
        tcp443LatencyMs: Long? = null
    ): Boolean {
        val rtt = networkProfile?.rttMedianMs ?: 0L
        val h2Lat = networkProfile?.h2LatencyMs ?: 0L
        val tcpLat = tcp443LatencyMs ?: 0L
        return rtt > VERY_SLOW_RTT_MS || tcpLat > VERY_SLOW_RTT_MS || (networkProfile?.tcp443 == true && h2Lat > VERY_SLOW_RTT_MS && rtt == 0L)
    }

    /**
     * Evaluates the full playbook from real measurements, reusing [AntiFilterDiagnosis],
     * [DnsResolverCatalog], and [MtuOverhead].
     */
    fun evaluate(input: PlaybookInput): PlaybookPlan {
        val net = input.networkProfile
        val scan = input.scanResult
        val learned = input.learnedCombo
        val nowMs = input.nowMs

        val causes = linkedSetOf<PlaybookCause>()
        val candidates = mutableListOf<PlaybookRemedy>()

        val rttMedian = net?.rttMedianMs
        val slowNetworkMode = isVerySlowNetwork(net, input.tcp443LatencyMs)
        if (slowNetworkMode) {
            causes += PlaybookCause.NETWORK_VERY_SLOW
        }

        if (input.captivePortalDetected) causes += PlaybookCause.CAPTIVE_PORTAL
        if (input.clockSkewDetected) causes += PlaybookCause.CLOCK_SKEW
        if (input.port53Hijacked) causes += PlaybookCause.PORT_53_HIJACKED

        val dnsPoisoned = (scan?.dns?.poisoned == true) || (net?.dnsPoisoned == true)
        val dohReachable = scan?.dns?.dohReachable ?: net?.dohReachable ?: true
        val dotReachable = scan?.dns?.dotReachable ?: net?.dotReachable ?: true
        if (dnsPoisoned) causes += PlaybookCause.DNS_POISONED
        if (!dohReachable && !dotReachable) causes += PlaybookCause.DOH_DOT_BLOCKED

        // IPv6 data-plane guard: never trust IPv6 gateways unless verified by real data-plane test.
        val v6Verified = net?.h2V6Reachable == true && !input.v6GatewayTrafficFailed
        val ipv6DataPlaneBad = input.v6GatewayTrafficFailed ||
            net?.ipv6Working == false ||
            net?.h2V6Reachable == false ||
            (scan?.gateways?.any { it.isIpv6 } == true && !v6Verified)
        if (ipv6DataPlaneBad) {
            causes += PlaybookCause.IPV6_DATAPLANE_BAD
        }
        val filteredGateways = scan?.gateways.orEmpty().filter { gw -> !gw.isIpv6 || v6Verified }
        val bestV4Gateway = filteredGateways.firstOrNull { !it.isIpv6 }?.endpoint
            ?: filteredGateways.firstOrNull()?.endpoint
            ?: ""

        // Reuse real MASQUE tunnel H3 data-plane evaluation (never direct QUIC probe alone)
        val realH3State = computeRealH3Dataplane(learned, nowMs)
        val plainH3Failed = (net?.plainH3Failed == true) ||
            realH3State == H3DataplaneState.FAIL ||
            (learned != null && learned.plainH3BlockedUntilMs > nowMs)

        val h3ProbePartial = net?.h3ProbeState == H3ProbeState.PARTIAL
        val h3ProbeClosed = net?.h3ProbeState == H3ProbeState.CLOSED
        val quicOpen = h3ProbePartial || (scan?.quicReachable ?: net?.quicReachable) == true
        val quicDead = !h3ProbePartial && (h3ProbeClosed || (scan?.quicReachable == false) || (net?.quicReachable == false))
        if (h3ProbePartial) {
            causes += PlaybookCause.UNKNOWN_FLAKY
        }

        val requestedCc = input.requestedExitCountry.trim().uppercase(Locale.ROOT)
        val hasCountry = requestedCc.matches(Regex("^[A-Z]{2}$"))
        val viaCountry = resolveViaCountry(requestedCc, learned)

        val baseSni = scan?.bestSni?.sni?.takeIf { it.isNotBlank() }
            ?: input.currentSni.trim().takeIf { it.isNotBlank() }
            ?: "www.cloudflare.com"
        val altSni = (input.alternateSnis + scan?.sniResults.orEmpty().filter { it.ok }.map { it.sni } + listOf("chatgpt.com", "www.cloudflare.com", "speed.cloudflare.com"))
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.equals(baseSni, ignoreCase = true) }
            ?: "speed.cloudflare.com"

        // Reuse AntiFilterDiagnosis rule table where applicable for legacy remedy metadata
        val legacyRemedies = if (scan != null) {
            AntiFilterDiagnosis.diagnoseRemedies(
                scan = scan.copy(gateways = filteredGateways),
                ctx = RemedyContext(
                    hasCountry = hasCountry,
                    currentGateway = input.currentGateway,
                    currentSni = baseSni,
                    currentMtu = input.currentMtu,
                    lastHandshakeViaCountry = viaCountry,
                    h2Suspicious = slowNetworkMode
                )
            )
        } else {
            emptyList()
        }

        val h3NeedsVia = !h3ProbePartial && quicOpen && (plainH3Failed || input.operatorId == OperatorId.MCI)
        if (quicDead) {
            causes += PlaybookCause.QUIC_BLOCKED
        } else if (h3NeedsVia) {
            causes += PlaybookCause.H3_DATAPLANE_NEEDS_VIA
        }
        if (input.hasH2Stall) causes += PlaybookCause.H2_STALL
        if (input.gatewayCacheStale) causes += PlaybookCause.GATEWAY_CACHE_STALE

        val sniThrottled = scan?.throttledSnis?.isNotEmpty() == true ||
            legacyRemedies.any { it.cause == AntiFilterCause.SNI_THROTTLED }
        if (sniThrottled) causes += PlaybookCause.SNI_THROTTLED

        val mtuBlackHole = input.isConnected && input.hasMtuDataPlaneDrop
        if (mtuBlackHole) causes += PlaybookCause.MTU_BLACKHOLE

        // Candidate 1: Knowledge base (LastGood) when fresh, < 2 consecutive failures, and compatible
        val validLearned = learned?.takeIf {
            it.lastWorkedAtMs > 0L &&
                (nowMs - it.lastWorkedAtMs) in 0L..KNOWLEDGE_BASE_TTL_MS &&
                it.consecutiveFailures < KNOWLEDGE_BASE_MAX_CONSEC_FAILS &&
                (!quicDead || it.masqueOverH2) &&
                (!h3NeedsVia || !it.masqueOverH2 && it.lastHandshakeVia.isNotBlank() || it.masqueOverH2) &&
                (!ipv6DataPlaneBad || it.ipVersion.name != "V6")
        }
        if (validLearned != null) {
            val isVia = !validLearned.masqueOverH2 && validLearned.lastHandshakeVia.isNotBlank()
            val label = when {
                isVia -> "H3 با handshake از ${validLearned.lastHandshakeVia} (آخرین مسیر سالم)"
                !validLearned.masqueOverH2 -> "H3 (آخرین مسیر سالم)"
                validLearned.usesPsiphon -> "H2 + Psiphon (آخرین مسیر سالم)"
                else -> "H2 (آخرین مسیر سالم)"
            }
            candidates += PlaybookRemedy(
                id = "kb_last_good",
                cause = causes.firstOrNull() ?: PlaybookCause.NETWORK_VERY_SLOW,
                labelFa = label,
                routeChain = if (validLearned.usesPsiphon && validLearned.masqueOverH2) RouteChain.AETHER_PSIPHON else RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = validLearned.masqueOverH2,
                handshakeVia = validLearned.lastHandshakeVia,
                sni = validLearned.sni.ifBlank { baseSni },
                gatewayEndpoint = bestV4Gateway,
                ipv4Only = ipv6DataPlaneBad,
                maxVerifyTimeoutMs = if (isVia || validLearned.usesPsiphon) PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS else PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS,
                sourceTag = "knowledge_base",
                legacyRemedy = if (isVia) {
                    buildH3DataplaneRemedy(
                        viaCountry = validLearned.lastHandshakeVia,
                        sni = validLearned.sni.ifBlank { baseSni },
                        evidence = "knowledge_base_last_good",
                        confidence = 0.98
                    )
                } else {
                    Remedy(
                        kind = RemedyKind.SWITCH_H2_PSIPHON,
                        cause = AntiFilterCause.H3_BLOCKED,
                        params = buildMap {
                            put("carrier", if (validLearned.masqueOverH2) "H2" else "H3")
                            if (validLearned.usesPsiphon) put("usePsiphon", "true")
                        },
                        evidence = "knowledge_base_last_good",
                        confidence = 0.95
                    )
                }
            )
        }

        // Ordered Playbook remedies per cause
        when {
            h3ProbePartial -> {
                // R8/R9: Flaky/PARTIAL H3 -> try plain H3 (short timeout) AND H3+via without any lock.
                candidates += PlaybookRemedy(
                    id = "h3_partial_plain_short",
                    cause = PlaybookCause.UNKNOWN_FLAKY,
                    labelFa = "H3 ساده (تایم‌اوت کوتاه، نامشخص/نوسانی)",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    sni = baseSni,
                    gatewayEndpoint = bestV4Gateway,
                    mtu = MtuOverhead.QUIC_H3_CAP_MTU,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = 12_000L,
                    legacyRemedy = buildH3DataplaneRemedy(
                        viaCountry = viaCountry,
                        sni = baseSni,
                        evidence = net?.h3ProbeSummary ?: "h3_probe=PARTIAL",
                        confidence = 0.70,
                        kind = RemedyKind.SWITCH_H2_PSIPHON,
                        carrier = "H3"
                    )
                )
                candidates += PlaybookRemedy(
                    id = "h3_partial_via",
                    cause = PlaybookCause.UNKNOWN_FLAKY,
                    labelFa = "H3 با handshake از $viaCountry",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    handshakeVia = viaCountry,
                    sni = baseSni,
                    gatewayEndpoint = bestV4Gateway,
                    mtu = MtuOverhead.QUIC_H3_CAP_MTU,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                    legacyRemedy = buildH3DataplaneRemedy(
                        viaCountry = viaCountry,
                        sni = baseSni,
                        evidence = net?.h3ProbeSummary ?: "h3_probe=PARTIAL",
                        confidence = 0.80
                    )
                )
            }
            h3NeedsVia -> {
                candidates += PlaybookRemedy(
                    id = "h3_via_primary",
                    cause = PlaybookCause.H3_DATAPLANE_NEEDS_VIA,
                    labelFa = "H3 با handshake از $viaCountry",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    handshakeVia = viaCountry,
                    sni = baseSni,
                    gatewayEndpoint = bestV4Gateway,
                    mtu = MtuOverhead.QUIC_H3_CAP_MTU,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                    legacyRemedy = buildH3DataplaneRemedy(
                        viaCountry = viaCountry,
                        sni = baseSni,
                        evidence = "quic=true plain_h3=FAIL",
                        confidence = 0.96
                    )
                )
                candidates += PlaybookRemedy(
                    id = "h3_via_alt_sni",
                    cause = PlaybookCause.H3_DATAPLANE_NEEDS_VIA,
                    labelFa = "H3 با handshake از $viaCountry و SNI جایگزین ($altSni)",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    handshakeVia = viaCountry,
                    sni = altSni,
                    gatewayEndpoint = bestV4Gateway,
                    mtu = MtuOverhead.QUIC_H3_CAP_MTU,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                    legacyRemedy = buildH3DataplaneRemedy(
                        viaCountry = viaCountry,
                        sni = altSni,
                        evidence = "quic=true plain_h3=FAIL alt_sni=$altSni",
                        confidence = 0.90
                    )
                )
            }
            quicDead -> {
                candidates += PlaybookRemedy(
                    id = "h2_rotating_sni",
                    cause = PlaybookCause.QUIC_BLOCKED,
                    labelFa = "H2 با چرخش SNI ($baseSni)",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = true,
                    sni = baseSni,
                    gatewayEndpoint = bestV4Gateway,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS,
                    legacyRemedy = Remedy(
                        kind = RemedyKind.SWITCH_H2_PSIPHON,
                        cause = AntiFilterCause.H3_BLOCKED,
                        params = mapOf("carrier" to "H2", "sni" to baseSni),
                        evidence = "quic=false",
                        confidence = 0.92
                    )
                )
                if (hasCountry) {
                    candidates += PlaybookRemedy(
                        id = "h2_psiphon_country",
                        cause = PlaybookCause.QUIC_BLOCKED,
                        labelFa = "H2 + Psiphon ($requestedCc)",
                        routeChain = RouteChain.AETHER_PSIPHON,
                        protocol = AetherProtocol.MASQUE,
                        masqueOverH2 = true,
                        sni = baseSni,
                        gatewayEndpoint = bestV4Gateway,
                        ipv4Only = ipv6DataPlaneBad,
                        maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                        legacyRemedy = Remedy(
                            kind = RemedyKind.SWITCH_H2_PSIPHON,
                            cause = AntiFilterCause.H3_BLOCKED,
                            params = mapOf("carrier" to "H2", "usePsiphon" to "true"),
                            evidence = "quic=false country=$requestedCc",
                            confidence = 0.89
                        )
                    )
                }
                candidates += PlaybookRemedy(
                    id = "wg_fallback",
                    cause = PlaybookCause.QUIC_BLOCKED,
                    labelFa = "WireGuard",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.WIREGUARD,
                    masqueOverH2 = false,
                    gatewayEndpoint = bestV4Gateway,
                    ipv4Only = ipv6DataPlaneBad,
                    maxVerifyTimeoutMs = PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS,
                    legacyRemedy = Remedy(
                        kind = RemedyKind.FALLBACK_ROUTE,
                        cause = AntiFilterCause.H3_BLOCKED,
                        params = mapOf("route" to RouteChain.AETHER.name, "protocol" to AetherProtocol.WIREGUARD.name),
                        evidence = "quic=false fallback=WG",
                        confidence = 0.78
                    )
                )
            }
            input.hasH2Stall -> {
                if (quicOpen) {
                    candidates += PlaybookRemedy(
                        id = "h2_stall_to_h3_via",
                        cause = PlaybookCause.H2_STALL,
                        labelFa = "H3 با handshake از $viaCountry",
                        routeChain = RouteChain.AETHER,
                        protocol = AetherProtocol.MASQUE,
                        masqueOverH2 = false,
                        handshakeVia = viaCountry,
                        sni = baseSni,
                        gatewayEndpoint = bestV4Gateway,
                        mtu = MtuOverhead.QUIC_H3_CAP_MTU,
                        ipv4Only = ipv6DataPlaneBad,
                        maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                        legacyRemedy = buildH3DataplaneRemedy(
                            viaCountry = viaCountry,
                            sni = baseSni,
                            evidence = "h2_stall quic=true",
                            confidence = 0.90
                        )
                    )
                } else {
                    candidates += PlaybookRemedy(
                        id = "h2_stall_to_psiphon",
                        cause = PlaybookCause.H2_STALL,
                        labelFa = "Psiphon",
                        routeChain = RouteChain.PSIPHON_ONLY,
                        masqueOverH2 = true,
                        ipv4Only = ipv6DataPlaneBad,
                        maxVerifyTimeoutMs = PlaybookRemedy.PSIPHON_VERIFY_TIMEOUT_MS,
                        legacyRemedy = Remedy(
                            kind = RemedyKind.FALLBACK_ROUTE,
                            cause = AntiFilterCause.TCP443_CF_BLOCKED,
                            params = mapOf("route" to RouteChain.PSIPHON_ONLY.name),
                            evidence = "h2_stall quic=false",
                            confidence = 0.85
                        )
                    )
                    candidates += PlaybookRemedy(
                        id = "h2_stall_to_wg",
                        cause = PlaybookCause.H2_STALL,
                        labelFa = "WireGuard",
                        routeChain = RouteChain.AETHER,
                        protocol = AetherProtocol.WIREGUARD,
                        masqueOverH2 = false,
                        ipv4Only = ipv6DataPlaneBad,
                        maxVerifyTimeoutMs = PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS
                    )
                }
            }
        }

        // DNS remedy only when actually needed (poisoned or DoH/DoT blocked)
        if ((dnsPoisoned || (!dohReachable && !dotReachable)) && candidates.size < MAX_PRIMARY_REMEDIES) {
            val resolverIp = DnsResolverCatalog.PUBLIC_RESOLVERS.firstOrNull()?.first ?: "1.1.1.1"
            val dnsCause = if (dnsPoisoned) PlaybookCause.DNS_POISONED else PlaybookCause.DOH_DOT_BLOCKED
            candidates += PlaybookRemedy(
                id = "dns_in_tunnel_or_udp",
                cause = dnsCause,
                labelFa = "DNS داخل تونل / UDP $resolverIp",
                useInTunnelDns = true,
                dnsResolver = resolverIp,
                ipv4Only = ipv6DataPlaneBad,
                maxVerifyTimeoutMs = PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS,
                legacyRemedy = legacyRemedies.firstOrNull { it.kind == RemedyKind.USE_IN_TUNNEL_DNS }
                    ?: Remedy(
                        kind = RemedyKind.USE_IN_TUNNEL_DNS,
                        cause = if (dnsPoisoned) AntiFilterCause.DNS_POISONED else AntiFilterCause.DOH_BLOCKED,
                        params = mapOf("dnsMode" to "PLAIN", "resolver" to resolverIp),
                        evidence = "dns_poisoned=$dnsPoisoned doh=$dohReachable dot=$dotReachable",
                        confidence = 0.84
                    )
            )
        }

        // Deduplicate & keep at most 3 primary remedies
        val primary = candidates
            .distinctBy { "${it.routeChain}|${it.protocol}|${it.masqueOverH2}|${it.handshakeVia}|${it.sni}|${it.useInTunnelDns}" }
            .take(MAX_PRIMARY_REMEDIES)

        // Firefox core as last-resort remedy with limitations explained
        val firefoxFallback = PlaybookRemedy(
            id = "firefox_last_resort",
            cause = PlaybookCause.ALL_FAILED_FIREFOX,
            labelFa = "هسته Firefox (آخرین گزینه)",
            routeChain = RouteChain.FIREFOX,
            masqueOverH2 = true,
            ipv4Only = ipv6DataPlaneBad,
            maxVerifyTimeoutMs = PlaybookRemedy.DEFAULT_VERIFY_TIMEOUT_MS,
            isFirefoxFallback = true,
            limitationsFa = FIREFOX_LIMITATIONS_FA,
            legacyRemedy = Remedy(
                kind = RemedyKind.FALLBACK_ROUTE,
                cause = AntiFilterCause.TCP443_CF_BLOCKED,
                params = mapOf("route" to RouteChain.FIREFOX.name),
                evidence = "last_resort_firefox",
                confidence = 0.60
            )
        )

        val finalRemedies = primary + firefoxFallback
        val topRoute = primary.firstOrNull()
        val recommendedRouteSummary = when {
            topRoute == null -> "FIREFOX (آخرین گزینه)"
            !topRoute.masqueOverH2 && topRoute.handshakeVia.isNotBlank() ->
                "AETHER/H3+via:${topRoute.handshakeVia} (${topRoute.sni.ifBlank { baseSni }})"
            topRoute.routeChain == RouteChain.AETHER_PSIPHON ->
                "AETHER_PSIPHON/H2 (${topRoute.sni.ifBlank { baseSni }})"
            topRoute.routeChain == RouteChain.FIREFOX -> "FIREFOX"
            topRoute.protocol == AetherProtocol.WIREGUARD -> "WIREGUARD"
            topRoute.masqueOverH2 -> "AETHER/H2 (${topRoute.sni.ifBlank { baseSni }})"
            else -> "AETHER/H3 (${topRoute.sni.ifBlank { baseSni }})"
        }
        val effectiveMtuCap = if (topRoute != null && !topRoute.masqueOverH2 &&
            topRoute.protocol == AetherProtocol.MASQUE
        ) {
            MtuOverhead.QUIC_H3_CAP_MTU
        } else {
            MtuOverhead.effectiveTunnelMtu(
                baseMtu = scan?.probedMtu ?: net?.probedMtu ?: MtuOverhead.MAX_MTU,
                protocol = topRoute?.protocol ?: AetherProtocol.MASQUE,
                masqueOverH2 = topRoute?.masqueOverH2 ?: true
            )
        }

        return PlaybookPlan(
            causes = causes.toList(),
            remedies = finalRemedies,
            slowNetworkMode = slowNetworkMode,
            timeoutMultiplier = if (slowNetworkMode) 2 else 1,
            skipSuspiciousAndBlockedMarks = slowNetworkMode,
            ipv4Only = ipv6DataPlaneBad,
            filteredGateways = filteredGateways,
            userNoticeFa = if (slowNetworkMode) SLOW_NETWORK_NOTICE_FA else null,
            rttMedianMs = rttMedian,
            recommendedRouteSummaryFa = recommendedRouteSummary,
            effectiveMtuCap = effectiveMtuCap
        )
    }
}
