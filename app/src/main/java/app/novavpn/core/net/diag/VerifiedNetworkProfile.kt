package app.novavpn.core.net.diag

import android.content.Context
import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.net.NetworkProfile
import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.Locale

@Serializable
data class VerifiedNetworkProfile(
    val scopeKey: String,
    val operatorId: OperatorId = OperatorId.OTHER,
    val operatorDisplayNameFa: String = "نامشخص",
    val transportType: String = "cellular",
    val chain: RouteChain = RouteChain.AETHER,
    val protocol: AetherProtocol = AetherProtocol.MASQUE,
    val masqueOverH2: Boolean = true,
    val sni: String = "",
    val endpoint: String = "",
    val dnsMode: DnsMode = DnsMode.PLAIN,
    val ipv6Enabled: Boolean = false,
    val mtu: Int = VpnProfile.DEFAULT_MTU,
    val connectMs: Long = 0L,
    val score: Int = 0,
    val verifiedAtMs: Long = 0L,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val needsReverify: Boolean = false,
    val handshakeVia: String = ""
) {
    fun isExpired(nowMs: Long): Boolean =
        verifiedAtMs <= 0L || (nowMs - verifiedAtMs) > ttlMs

    fun routeSummaryLabel(): String {
        val proto = when {
            chain == RouteChain.FIREFOX -> "FIREFOX"
            chain == RouteChain.AETHER_FIREFOX -> "AETHER+FIREFOX"
            chain == RouteChain.AETHER_PSIPHON -> "AETHER+PSIPHON"
            protocol == AetherProtocol.WIREGUARD -> "WIREGUARD"
            masqueOverH2 -> "AETHER/H2"
            handshakeVia.isNotBlank() -> "AETHER/H3+via($handshakeVia)"
            else -> "AETHER/H3"
        }
        val extra = buildList {
            if (sni.isNotBlank()) add("SNI=$sni")
            if (endpoint.isNotBlank()) add("GW=$endpoint")
            add("DNS=${dnsMode.name}")
            add("MTU=$mtu")
        }.joinToString(" · ")
        return "$proto ($extra)"
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 14L * 86_400_000L
    }
}

data class VerifiedProfileCandidate(
    val id: String,
    val labelFa: String,
    val chain: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean,
    val sni: String,
    val endpoint: String,
    val dnsMode: DnsMode,
    val ipv6Enabled: Boolean,
    val mtu: Int,
    val sourceTag: String,
    val handshakeVia: String = ""
)

data class VerifiedCandidateOutcome(
    val candidate: VerifiedProfileCandidate,
    val ok: Boolean,
    val connectMs: Long,
    val httpsOkCount: Int,
    val httpsTargetCount: Int,
    val score: Int,
    val error: String? = null
)

data class DnsRemedyEvaluation(
    val dotReachable: Boolean?,
    val udpDirectOk: Boolean,
    val tcp53Reachable: Boolean?,
    val dotUnstable: Boolean,
    val bestRemedyCode: String,
    val bestRemedyFa: String,
    val recommendedDnsMode: DnsMode
)

/**
 * Pure helper engine for building, filtering, scoring, prioritizing, and formatting
 * local-only verified network profiles. Sends nothing to any server.
 */
object VerifiedNetworkProfileEngine {
    const val MAX_CONCURRENT_PROBES = 2
    const val MAX_PER_CANDIDATE_TIMEOUT_MS = 15_000L

    fun operatorLabelFa(operatorId: OperatorId): String = when (operatorId) {
        OperatorId.MCI -> "همراه اول"
        OperatorId.IRANCELL -> "ایرانسل"
        OperatorId.RIGHTEL -> "رایتل"
        OperatorId.AUTO, OperatorId.OTHER -> "نامشخص"
    }

    fun buildScopeKey(
        operatorId: OperatorId,
        transportType: String,
        wifiSsid: String? = null
    ): String {
        val cleanTransport = if (transportType.lowercase(Locale.ROOT).contains("wifi")) "wifi" else "cellular"
        if (operatorId != OperatorId.AUTO && operatorId != OperatorId.OTHER) {
            return "op|${operatorId.name.lowercase(Locale.ROOT)}|$cleanTransport"
        }
        val cleanSsid = wifiSsid?.trim()?.trim('"')
            ?.replace(Regex("[^A-Za-z0-9_\\-.\u0600-\u06FF ]"), "")
            ?.take(40)
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        return if (cleanTransport == "wifi" && cleanSsid.isNotBlank() && cleanSsid != "<unknown ssid>") {
            "ssid:$cleanSsid|wifi"
        } else {
            "unknown|$cleanTransport"
        }
    }

    fun buildCandidates(
        operatorId: OperatorId,
        networkProfile: NetworkProfile?,
        scanResult: AntiFilterScanResult?,
        baseProfile: VpnProfile = VpnProfile(id = "diag", name = "diag"),
        lastHandshakeViaCountry: String = ""
    ): List<VerifiedProfileCandidate> {
        val preset = OperatorConfigCatalog.presetFor(operatorId)
        val bestGateway = scanResult?.bestGateway?.endpoint?.takeIf { it.isNotBlank() }
            ?: baseProfile.customEndpoint.trim()
        val bestSni = scanResult?.bestSni?.sni?.takeIf { it.isNotBlank() }
            ?: preset.preferredSniOrder.firstOrNull()
            ?: baseProfile.masqueSni.ifBlank { VpnProfile.DEFAULT_MASQUE_SNI }
        val quicReachable = scanResult?.quicReachable ?: networkProfile?.quicReachable
        val udpPossible = networkProfile == null || networkProfile.udpScore > 0 || quicReachable == true
        val ipv6Working = scanResult?.ipv6Working ?: networkProfile?.ipv6Working ?: false
        val ipv6Choice = if (preset.disableIpv6Prior) false else ipv6Working
        val mtu = scanResult?.probedMtu
            ?: networkProfile?.probedMtu
            ?: preset.recommendedMtu
        val dnsEval = evaluateDnsRemedies(networkProfile, previousDotReachable = null)
        val dnsMode = dnsEval.recommendedDnsMode

        val out = mutableListOf<VerifiedProfileCandidate>()

        // 1. AETHER/H2 (with scanned gateway/SNI when available)
        out += VerifiedProfileCandidate(
            id = "aether_h2",
            labelFa = "AETHER / H2 ($bestSni)",
            chain = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            sni = bestSni,
            endpoint = bestGateway,
            dnsMode = dnsMode,
            ipv6Enabled = ipv6Choice,
            mtu = mtu,
            sourceTag = if (scanResult?.bestSni != null || scanResult?.bestGateway != null) "scan" else "preset"
        )

        // 2. AETHER/H3 — plain AND with handshake-via countries (last successful, US, + at most 1 other)
        if (quicReachable == true) {
            val viaCountries = buildList {
                listOf(lastHandshakeViaCountry, "US", baseProfile.effectiveExitCountry, "DE").forEach { raw ->
                    val cc = raw.trim().uppercase(Locale.ROOT)
                    if (cc.matches(Regex("^[A-Z]{2}$")) && cc !in this && size < 3) {
                        add(cc)
                    }
                }
            }
            viaCountries.forEach { cc ->
                out += VerifiedProfileCandidate(
                    id = "aether_h3_via_${cc.lowercase(Locale.ROOT)}",
                    labelFa = "AETHER / H3 + via=$cc ($bestSni)",
                    chain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    sni = bestSni,
                    endpoint = bestGateway,
                    dnsMode = dnsMode,
                    ipv6Enabled = ipv6Choice,
                    mtu = mtu,
                    sourceTag = "handshake_via",
                    handshakeVia = cc
                )
            }
            out += VerifiedProfileCandidate(
                id = "aether_h3",
                labelFa = "AETHER / MASQUE H3 ($bestSni)",
                chain = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                sni = bestSni,
                endpoint = bestGateway,
                dnsMode = dnsMode,
                ipv6Enabled = ipv6Choice,
                mtu = mtu,
                sourceTag = "quic_ok"
            )
        }

        // 3. AETHER/WIREGUARD — skip if UDP completely dead
        if (udpPossible) {
            out += VerifiedProfileCandidate(
                id = "aether_wg",
                labelFa = "AETHER / WIREGUARD",
                chain = RouteChain.AETHER,
                protocol = AetherProtocol.WIREGUARD,
                masqueOverH2 = false,
                sni = "",
                endpoint = bestGateway,
                dnsMode = dnsMode,
                ipv6Enabled = ipv6Choice,
                mtu = mtu.coerceAtMost(1420),
                sourceTag = "preset"
            )
        }

        // 4. AETHER_PSIPHON (anti-filter remedy for TCP/SNI blocking)
        out += VerifiedProfileCandidate(
            id = "aether_psiphon",
            labelFa = "AETHER_PSIPHON (H2)",
            chain = RouteChain.AETHER_PSIPHON,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            sni = bestSni,
            endpoint = bestGateway,
            dnsMode = DnsMode.PLAIN,
            ipv6Enabled = false,
            mtu = mtu.coerceAtMost(1400),
            sourceTag = "remedy"
        )

        // 5. FIREFOX direct route
        out += VerifiedProfileCandidate(
            id = "firefox",
            labelFa = "FIREFOX (مستقیم)",
            chain = RouteChain.FIREFOX,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            sni = "",
            endpoint = "",
            dnsMode = if (dnsEval.udpDirectOk) DnsMode.PLAIN else DnsMode.DOT,
            ipv6Enabled = ipv6Choice,
            mtu = mtu,
            sourceTag = "route"
        )

        // 6. AETHER_FIREFOX chained route
        out += VerifiedProfileCandidate(
            id = "aether_firefox",
            labelFa = "AETHER_FIREFOX (زنجیره‌ای)",
            chain = RouteChain.AETHER_FIREFOX,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            sni = bestSni,
            endpoint = bestGateway,
            dnsMode = DnsMode.PLAIN,
            ipv6Enabled = false,
            mtu = mtu.coerceAtMost(1400),
            sourceTag = "route"
        )

        return out
    }

    suspend fun verifyCandidates(
        candidates: List<VerifiedProfileCandidate>,
        maxConcurrent: Int = MAX_CONCURRENT_PROBES,
        perCandidateTimeoutMs: Long = MAX_PER_CANDIDATE_TIMEOUT_MS,
        probeFn: suspend (VerifiedProfileCandidate) -> VerifiedCandidateOutcome,
        onProgress: (completed: Int, total: Int, latest: VerifiedCandidateOutcome) -> Unit = { _, _, _ -> }
    ): List<VerifiedCandidateOutcome> {
        if (candidates.isEmpty()) return emptyList()
        val limit = maxConcurrent.coerceIn(1, MAX_CONCURRENT_PROBES)
        val timeout = perCandidateTimeoutMs.coerceIn(1_000L, MAX_PER_CANDIDATE_TIMEOUT_MS)
        val semaphore = Semaphore(limit)
        val lock = Any()
        var doneCount = 0

        val results = coroutineScope {
            candidates.map { cand ->
                async {
                    semaphore.withPermit {
                        val t0 = System.currentTimeMillis()
                        val outcome = try {
                            withTimeoutOrNull(timeout) {
                                probeFn(cand)
                            } ?: VerifiedCandidateOutcome(
                                candidate = cand,
                                ok = false,
                                connectMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                                httpsOkCount = 0,
                                httpsTargetCount = 1,
                                score = 0,
                                error = "timeout"
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            VerifiedCandidateOutcome(
                                candidate = cand,
                                ok = false,
                                connectMs = (System.currentTimeMillis() - t0).coerceAtLeast(1L),
                                httpsOkCount = 0,
                                httpsTargetCount = 1,
                                score = 0,
                                error = t.message?.take(80) ?: "probe_failed"
                            )
                        }
                        val snap = synchronized(lock) {
                            doneCount += 1
                            doneCount
                        }
                        onProgress(snap, candidates.size, outcome)
                        outcome
                    }
                }
            }.awaitAll()
        }

        return results.sortedWith(
            compareByDescending<VerifiedCandidateOutcome> { it.ok }
                .thenByDescending { it.score }
                .thenBy { if (it.ok) it.connectMs else Long.MAX_VALUE }
        )
    }

    fun scoreOutcome(ok: Boolean, connectMs: Long, httpsOkCount: Int, httpsTargetCount: Int): Int {
        if (!ok || httpsOkCount <= 0) return 0
        val ratio = httpsOkCount.toDouble() / httpsTargetCount.coerceAtLeast(1).toDouble()
        val latencyBonus = ((5_000L - connectMs.coerceIn(0L, 5_000L)) / 100L).toInt()
        return (ratio * 70.0).toInt() + latencyBonus.coerceIn(0, 30)
    }

    fun toVerifiedProfile(
        scopeKey: String,
        operatorId: OperatorId,
        transportType: String,
        outcome: VerifiedCandidateOutcome,
        nowMs: Long = System.currentTimeMillis()
    ): VerifiedNetworkProfile {
        val c = outcome.candidate
        return VerifiedNetworkProfile(
            scopeKey = scopeKey,
            operatorId = operatorId,
            operatorDisplayNameFa = operatorLabelFa(operatorId),
            transportType = if (transportType.lowercase(Locale.ROOT).contains("wifi")) "wifi" else "cellular",
            chain = c.chain,
            protocol = c.protocol,
            masqueOverH2 = c.masqueOverH2,
            sni = c.sni,
            endpoint = c.endpoint,
            dnsMode = c.dnsMode,
            ipv6Enabled = c.ipv6Enabled,
            mtu = c.mtu,
            connectMs = outcome.connectMs,
            score = outcome.score,
            verifiedAtMs = nowMs,
            ttlMs = VerifiedNetworkProfile.DEFAULT_TTL_MS,
            needsReverify = false,
            handshakeVia = c.handshakeVia
        )
    }

    /**
     * Verified valid profile gets priority #1 ahead of operator presets.
     * Manual user selection always wins.
     */
    fun <T> prioritizeWithVerifiedProfile(
        items: List<T>,
        verifiedProfile: VerifiedNetworkProfile?,
        manualOverride: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        matcher: (T, VerifiedNetworkProfile) -> Boolean
    ): List<T> {
        if (manualOverride || verifiedProfile == null) return items
        if (verifiedProfile.isExpired(nowMs) || verifiedProfile.needsReverify) return items
        val idx = items.indexOfFirst { matcher(it, verifiedProfile) }
        if (idx <= 0) return items
        val target = items[idx]
        return buildList(items.size) {
            add(target)
            for (i in items.indices) {
                if (i != idx) add(items[i])
            }
        }
    }

    fun detectMomentaryThrottle(
        networkProfile: NetworkProfile?,
        scanResult: AntiFilterScanResult?
    ): Boolean {
        if (networkProfile == null || scanResult?.bestGateway == null) return false
        return networkProfile.h2Port == null || !networkProfile.tcp443
    }

    fun evaluateDnsRemedies(
        networkProfile: NetworkProfile?,
        previousDotReachable: Boolean?
    ): DnsRemedyEvaluation {
        val dot = networkProfile?.dotReachable
        val udpOk = networkProfile != null && (networkProfile.udpOpen || networkProfile.udpScore >= 1)
        val tcp53 = networkProfile?.dnsOverTcpReachable
        val dotUnstable = previousDotReachable != null && dot != null && previousDotReachable != dot

        val (code, labelFa, mode) = when {
            dot == true && !dotUnstable -> Triple("dot", "DoT (tls://1.1.1.1)", DnsMode.DOT)
            udpOk -> Triple("udp_1_1_1_1", "UDP مستقیم 1.1.1.1", DnsMode.PLAIN)
            tcp53 == true -> Triple("tcp_53", "DNS روی TCP/53", DnsMode.PLAIN)
            dot == true -> Triple("dot_unstable", "DoT (ناپایدار)", DnsMode.DOT)
            else -> Triple("in_tunnel", "DNS داخل تونل", DnsMode.PLAIN)
        }
        return DnsRemedyEvaluation(
            dotReachable = dot,
            udpDirectOk = udpOk,
            tcp53Reachable = tcp53,
            dotUnstable = dotUnstable,
            bestRemedyCode = code,
            bestRemedyFa = labelFa,
            recommendedDnsMode = mode
        )
    }

    fun buildThreeLineSummaryFa(
        mainProblemFa: String,
        bestRouteFa: String,
        momentaryThrottle: Boolean
    ): List<String> {
        val problemLine = if (momentaryThrottle) {
            "مشکل اصلی: ${mainProblemFa.ifBlank { "اختلال شبکه" }} (احتمال throttle لحظه‌ای)"
        } else {
            "مشکل اصلی: ${mainProblemFa.ifBlank { "مشکل جدی در شبکه دیده نشد" }}"
        }
        val routeLine = "بهترین مسیر پیشنهادی: ${bestRouteFa.ifBlank { "AETHER/H2 (پیش‌فرض امن)" }}"
        val actionLine = "برای استفاده سریع از «اعمال» و برای راستی‌آزمایی واقعی از «تأیید پروفایل» استفاده کنید."
        return listOf(problemLine, routeLine, actionLine)
    }
}

/**
 * Local-only SharedPreferences store for verified network profiles and previous DoT reachability.
 * Sends nothing over the network.
 */
object VerifiedNetworkProfileStore {
    private const val PREFS_NAME = "nova_verified_net_profiles"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_DOT_PREFIX = "dot_prev:"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mapSerializer = MapSerializer(String.serializer(), VerifiedNetworkProfile.serializer())

    fun loadAll(context: Context): Map<String, VerifiedNetworkProfile> = runCatching {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES_JSON, null)
            ?.takeIf { it.isNotBlank() } ?: return@runCatching emptyMap()
        json.decodeFromString(mapSerializer, raw)
    }.getOrDefault(emptyMap())

    fun loadValid(
        context: Context,
        scopeKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): VerifiedNetworkProfile? {
        val entry = loadAll(context)[scopeKey] ?: return null
        return entry.takeIf { !it.isExpired(nowMs) }
    }

    fun save(context: Context, profile: VerifiedNetworkProfile) {
        val updated = loadAll(context).toMutableMap()
        updated[profile.scopeKey] = profile
        persistAll(context, updated)
    }

    fun markNeedsReverify(context: Context, scopeKey: String) {
        val updated = loadAll(context).toMutableMap()
        val existing = updated[scopeKey] ?: return
        if (existing.needsReverify) return
        updated[scopeKey] = existing.copy(needsReverify = true)
        persistAll(context, updated)
    }

    fun delete(context: Context, scopeKey: String) {
        val updated = loadAll(context).toMutableMap()
        if (updated.remove(scopeKey) != null) {
            persistAll(context, updated)
        }
    }

    fun readPreviousDotReachable(context: Context, scopeKey: String): Boolean? = runCatching {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = KEY_DOT_PREFIX + scopeKey
        if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    }.getOrNull()

    fun savePreviousDotReachable(context: Context, scopeKey: String, dotReachable: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DOT_PREFIX + scopeKey, dotReachable)
                .apply()
        }
    }

    // Pure map helpers for JVM unit tests
    fun saveInMap(
        map: Map<String, VerifiedNetworkProfile>,
        profile: VerifiedNetworkProfile
    ): Map<String, VerifiedNetworkProfile> = map + (profile.scopeKey to profile)

    fun loadValidFromMap(
        map: Map<String, VerifiedNetworkProfile>,
        scopeKey: String,
        nowMs: Long
    ): VerifiedNetworkProfile? = map[scopeKey]?.takeIf { !it.isExpired(nowMs) }

    fun markNeedsReverifyInMap(
        map: Map<String, VerifiedNetworkProfile>,
        scopeKey: String
    ): Map<String, VerifiedNetworkProfile> {
        val existing = map[scopeKey] ?: return map
        return map + (scopeKey to existing.copy(needsReverify = true))
    }

    private fun persistAll(context: Context, map: Map<String, VerifiedNetworkProfile>) {
        runCatching {
            val encoded = json.encodeToString(mapSerializer, map)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PROFILES_JSON, encoded)
                .apply()
        }
    }
}
