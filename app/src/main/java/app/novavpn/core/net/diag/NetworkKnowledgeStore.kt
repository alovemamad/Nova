package app.novavpn.core.net.diag

import app.novavpn.core.tun.LastGoodConnectionPolicy
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueAttemptSpec
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import java.util.concurrent.ConcurrentHashMap

/**
 * Single authoritative write point for all expiring network knowledge, block marks,
 * learned MASQUE combos, and [LastGoodConnection] records.
 *
 * Design rules:
 * - Every mark carries [key], [kind], [source], [timestampMs], [sampleCount], [ttlMs], [expiresAtMs].
 * - Only [DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL] may create persistent block marks
 *   (enforced with `require(...)`; probe failures throw [IllegalArgumentException]).
 * - Persistent block mark TTL is capped at 30 minutes ([MAX_MARK_TTL_MS]).
 * - Structured mark lifecycle logs use exact reasons: `success|manual_connect|diag_reset|self_heal`.
 */
object NetworkKnowledgeStore {
    const val LOG_TAG = "NetworkKnowledge"
    const val MAX_MARK_TTL_MS = LearnedComboPolicy.H3_BLOCKED_COOLDOWN_MS // 30m

    const val KIND_PLAIN_H3 = "plainH3"
    const val KIND_H3_VIA = "h3Via"
    const val KIND_H2 = "h2"
    const val KIND_WG = "wg"
    const val KIND_IPV6 = "ipv6"
    const val KIND_PSIPHON_SLOW = "psiphon_slow"
    const val KIND_PSIPHON_NO_TRAFFIC = "psiphon_no_traffic"

    const val H3_NETWORK_SUCCESS_TTL_MS = 6L * 60L * 60L * 1_000L // 6h

    const val REASON_SUCCESS = "success"
    const val REASON_MANUAL_CONNECT = "manual_connect"
    const val REASON_DIAG_RESET = "diag_reset"
    const val REASON_SELF_HEAL = "self_heal"

    data class KnowledgeMarkRecord(
        val key: String,
        val kind: String,
        val source: DiagnosticsPlaybook.EvidenceSource,
        val timestampMs: Long,
        val sampleCount: Int,
        val ttlMs: Long,
        val expiresAtMs: Long,
        val evidence: String = ""
    ) {
        fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
    }

    data class RecentCarrierSuccess(
        val networkKey: String,
        val country: String,
        val carrier: String,
        val timestampMs: Long
    ) {
        fun isFresh(nowMs: Long, ttlMs: Long = H3_NETWORK_SUCCESS_TTL_MS): Boolean =
            timestampMs > 0L && nowMs >= timestampMs && (nowMs - timestampMs) <= ttlMs
    }

    private val activeMarks = ConcurrentHashMap<String, KnowledgeMarkRecord>()
    private val recentCarrierSuccessByNetwork = ConcurrentHashMap<String, RecentCarrierSuccess>()
    private val recentH3SuccessByNetwork = ConcurrentHashMap<String, RecentCarrierSuccess>()

    private fun markRegistryKey(key: String, kind: String): String =
        "${key.trim().lowercase()}|${kind.trim().lowercase()}"

    private fun psiphonNoTrafficRegistryKey(key: String, country: String, carrier: String): String =
        "${key.trim().lowercase()}|$KIND_PSIPHON_NO_TRAFFIC|${country.trim().uppercase().ifEmpty { "NONE" }}|${carrier.trim().lowercase().ifEmpty { "any" }}"

    private fun validateRealTunnelMark(
        source: DiagnosticsPlaybook.EvidenceSource,
        ttlMs: Long,
        kind: String
    ): Long {
        require(source == DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL) {
            "Probe evidence must not create persistent mark (kind=$kind, source=$source)"
        }
        return ttlMs.coerceIn(1L, MAX_MARK_TTL_MS)
    }

    private fun formatTtlLabel(ttlMs: Long): String {
        val minutes = (ttlMs / 60_000L).coerceAtLeast(1L)
        return "${minutes}m"
    }

    fun markPlainH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        nowMs: Long,
        source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
        sampleCount: Int = 1,
        ttlMs: Long = MAX_MARK_TTL_MS,
        evidence: String = "real_tunnel_failure",
        logTag: String = LOG_TAG
    ): Map<String, LearnedMasqueCombo> {
        val effectiveTtl = validateRealTunnelMark(source, ttlMs, KIND_PLAIN_H3)
        if (key.isBlank()) return existing
        val updated = LearnedComboPolicy.markPlainH3Blocked(existing, key, nowMs)
        activeMarks[markRegistryKey(key, KIND_PLAIN_H3)] = KnowledgeMarkRecord(
            key = key,
            kind = KIND_PLAIN_H3,
            source = source,
            timestampMs = nowMs,
            sampleCount = sampleCount.coerceAtLeast(1),
            ttlMs = effectiveTtl,
            expiresAtMs = nowMs + effectiveTtl,
            evidence = evidence
        )
        LogRepository.i(
            logTag,
            "Mark set key=$key kind=$KIND_PLAIN_H3 source=real_tunnel_failure ttl=${formatTtlLabel(effectiveTtl)} evidence=$evidence"
        )
        return updated
    }

    fun markHandshakeViaBlocked(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        nowMs: Long,
        source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
        sampleCount: Int = 1,
        ttlMs: Long = LearnedComboPolicy.HANDSHAKE_VIA_COOLDOWN_MS,
        evidence: String = "real_tunnel_failure",
        logTag: String = LOG_TAG
    ): Map<String, LearnedMasqueCombo> {
        val effectiveTtl = validateRealTunnelMark(source, ttlMs, KIND_H3_VIA)
        if (key.isBlank()) return existing
        val updated = LearnedComboPolicy.markHandshakeViaBlocked(existing, key, nowMs)
        activeMarks[markRegistryKey(key, KIND_H3_VIA)] = KnowledgeMarkRecord(
            key = key,
            kind = KIND_H3_VIA,
            source = source,
            timestampMs = nowMs,
            sampleCount = sampleCount.coerceAtLeast(1),
            ttlMs = effectiveTtl,
            expiresAtMs = nowMs + effectiveTtl,
            evidence = evidence
        )
        LogRepository.i(
            logTag,
            "Mark set key=$key kind=$KIND_H3_VIA source=real_tunnel_failure ttl=${formatTtlLabel(effectiveTtl)} evidence=$evidence"
        )
        return updated
    }

    /**
     * A5: Scopes learned MASQUE combos by `(networkOperatorKey, requestedCountry)`.
     * Explicit country codes (e.g. `US`, `DE`) get disjoint `"$base|$cc"` keys while unrequested
     * (`NONE`) uses `base`, ensuring an IR/NONE learned combo never pollutes or overwrites an explicit
     * country entry and vice versa.
     */
    fun learnedComboKey(key: String, requestedCountry: String = ""): String {
        val base = key.trim()
        val cc = app.novavpn.core.tun.CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
        return if (cc.isEmpty()) base else "$base|$cc"
    }

    fun resolveLearnedComboForCountry(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        requestedCountry: String = ""
    ): LearnedMasqueCombo? {
        if (key.isBlank()) return null
        val cc = app.novavpn.core.tun.CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
        if (cc.isEmpty()) {
            val unrequested = existing[key] ?: return null
            // Never reuse a Psiphon/via-polluted entry for an unrequested (NONE) session.
            if (unrequested.usesPsiphon || unrequested.lastHandshakeVia.isNotBlank()) return null
            return if (unrequested.lastWorkedAtMs > 0L) unrequested else null
        }
        return existing[learnedComboKey(key, cc)]
    }

    fun recordSuccess(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        spec: MasqueAttemptSpec,
        nowMs: Long,
        simSubId: Int? = null,
        transport: String = "",
        logTag: String = LOG_TAG,
        requestedCountry: String = ""
    ): Map<String, LearnedMasqueCombo> {
        if (key.isBlank()) return existing
        val scopedKey = learnedComboKey(key, requestedCountry)
        val prevScoped = existing[scopedKey]
        val prevRoot = existing[key]
        val hadH3Mark = LearnedComboPolicy.isPlainH3Blocked(prevRoot, nowMs) ||
            LearnedComboPolicy.isPlainH3Blocked(prevScoped, nowMs) ||
            activeMarks[markRegistryKey(key, KIND_PLAIN_H3)]?.let { !it.isExpired(nowMs) } == true
        val hadViaMark = LearnedComboPolicy.isHandshakeViaBlocked(prevRoot, key, nowMs) ||
            LearnedComboPolicy.isHandshakeViaBlocked(prevScoped, key, nowMs) ||
            activeMarks[markRegistryKey(key, KIND_H3_VIA)]?.let { !it.isExpired(nowMs) } == true
        var updated = LearnedComboPolicy.recordSuccess(
            existing = existing,
            networkOperatorKey = scopedKey,
            spec = spec,
            nowMs = nowMs,
            simSubId = simSubId,
            transport = transport
        )
        if (!spec.masqueOverH2) {
            activeMarks.remove(markRegistryKey(key, KIND_PLAIN_H3))
            if (spec.handshakeVia.isNotBlank()) {
                activeMarks.remove(markRegistryKey(key, KIND_H3_VIA))
            }
            if (prevRoot != null) {
                updated = LearnedComboPolicy.clearH3Blocked(updated, key)
            }
            if (hadH3Mark || (spec.handshakeVia.isNotBlank() && hadViaMark)) {
                LogRepository.i(logTag, "Mark cleared key=$key reason=$REASON_SUCCESS")
            }
        }
        return updated
    }

    fun recordFailure(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        failedSpec: MasqueAttemptSpec? = null
    ): Map<String, LearnedMasqueCombo> =
        LearnedComboPolicy.recordFailure(
            existing = existing,
            networkOperatorKey = key,
            failedSpec = failedSpec
        )

    fun recordDeadTunnelEvent(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        carrier: String,
        sni: String,
        exitCountry: String,
        ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
        masqueOverH2: Boolean = true,
        nowMs: Long
    ): Pair<Map<String, LearnedMasqueCombo>, Boolean> =
        LearnedComboPolicy.recordDeadTunnelEvent(
            existing = existing,
            networkOperatorKey = key,
            carrier = carrier,
            sni = sni,
            exitCountry = exitCountry,
            ipVersion = ipVersion,
            masqueOverH2 = masqueOverH2,
            nowMs = nowMs
        )

    fun clearH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        reason: String = REASON_DIAG_RESET,
        logTag: String = LOG_TAG
    ): Map<String, LearnedMasqueCombo> {
        if (key.isBlank()) return existing
        activeMarks.remove(markRegistryKey(key, KIND_PLAIN_H3))
        activeMarks.remove(markRegistryKey(key, KIND_H3_VIA))
        val updated = LearnedComboPolicy.clearH3Blocked(existing, key)
        LogRepository.i(logTag, "Mark cleared key=$key reason=$reason")
        return updated
    }

    fun clearUnstableForNetwork(
        existing: Map<String, LearnedMasqueCombo>,
        key: String
    ): Map<String, LearnedMasqueCombo> =
        LearnedComboPolicy.clearUnstableForNetwork(existing, key)

    fun clearKey(
        existing: Map<String, LearnedMasqueCombo>,
        key: String,
        reason: String = REASON_DIAG_RESET,
        logTag: String = LOG_TAG
    ): Map<String, LearnedMasqueCombo> {
        if (key.isBlank()) return existing
        val normKey = key.trim().lowercase()
        val prefix = "$normKey|"
        activeMarks.keys.removeAll { it.startsWith(prefix) }
        recentCarrierSuccessByNetwork.remove(normKey)
        recentH3SuccessByNetwork.remove(normKey)
        var updated = LearnedComboPolicy.clearAllForKey(existing, key)
        val scopedKeys = updated.keys.filter { it.equals(key, ignoreCase = true) || it.startsWith("$key|", ignoreCase = true) }
        scopedKeys.forEach { sk ->
            updated = LearnedComboPolicy.clearAllForKey(updated, sk)
        }
        LogRepository.i(logTag, "Mark cleared key=$key reason=$reason")
        return updated
    }

    fun recordLastGoodSuccess(
        existing: Map<String, LastGoodConnection>,
        key: String,
        entry: LastGoodConnection,
        nowMs: Long
    ): Map<String, LastGoodConnection> =
        LastGoodConnectionPolicy.recordSuccess(existing, key, entry, nowMs)

    fun recordLastGoodFailure(
        existing: Map<String, LastGoodConnection>,
        key: String,
        nowMs: Long
    ): Map<String, LastGoodConnection> =
        LastGoodConnectionPolicy.recordFailure(existing, key, nowMs)

    fun removeLastGood(
        existing: Map<String, LastGoodConnection>,
        key: String
    ): Map<String, LastGoodConnection> =
        existing - key

    /**
     * Resets all learned network knowledge and block marks while preserving user profiles,
     * identity settings, and manual preferences.
     */
    fun resetAll(settings: AppSettings, reason: String = REASON_DIAG_RESET): AppSettings {
        activeMarks.clear()
        recentCarrierSuccessByNetwork.clear()
        recentH3SuccessByNetwork.clear()
        LearnedComboPolicy.clearInMemoryBlocks()
        LogRepository.i(LOG_TAG, "Mark cleared key=* reason=$reason")
        return settings.copy(
            learnedMasqueCombos = emptyMap(),
            lastGoodConnections = emptyMap(),
            smartAutoScores = emptyMap(),
            bestRoutePerNetwork = emptyMap(),
            bestCarrierPerNetwork = emptyMap(),
            networkCacheFailureStates = emptyMap(),
            lastKnownGoodEndpoint = "",
            lastKnownGoodEndpointProtocol = null,
            lastKnownGoodEndpointNetworkKey = "",
            lastKnownGoodEndpointSavedAtMs = 0L,
            lastSmartAutoDecisionReason = ""
        )
    }

    /**
     * Returns unexpired marks currently registered for [key] (or all keys if null/blank).
     * Useful for diagnostics copy reports and unit tests.
     */
    fun snapshotActiveMarks(key: String? = null, nowMs: Long = System.currentTimeMillis()): List<KnowledgeMarkRecord> {
        val prefix = key?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { "$it|" }
        return activeMarks.values
            .filter { !it.isExpired(nowMs) && (prefix == null || "${it.key.trim().lowercase()}|" == prefix) }
            .sortedByDescending { it.timestampMs }
    }

    /**
     * Y2: Records Psiphon helper slowness/timeout from a real tunnel attempt (TTL <= 30m).
     * Never accepts `source=probe`.
     */
    fun markPsiphonSlow(
        networkKey: String,
        country: String,
        nowMs: Long = System.currentTimeMillis(),
        source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
        ttlMs: Long = MAX_MARK_TTL_MS,
        evidence: String = "helper_slow"
    ) {
        if (networkKey.isBlank()) return
        val scoped = app.novavpn.core.tun.CountryFallbackPolicy.scopedNetworkCountryKey(networkKey, country)
        markPsiphonSlow(
            key = scoped,
            nowMs = nowMs,
            source = source,
            ttlMs = ttlMs,
            evidence = evidence
        )
    }

    fun markPsiphonSlow(
        key: String,
        nowMs: Long = System.currentTimeMillis(),
        source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
        ttlMs: Long = MAX_MARK_TTL_MS,
        evidence: String = "helper_slow"
    ) {
        if (key.isBlank()) return
        val cappedTtl = validateRealTunnelMark(source, ttlMs, KIND_PSIPHON_SLOW)
        val regKey = markRegistryKey(key, KIND_PSIPHON_SLOW)
        val prev = activeMarks[regKey]
        val nextSamples = if (prev != null && !prev.isExpired(nowMs)) prev.sampleCount + 1 else 1
        activeMarks[regKey] = KnowledgeMarkRecord(
            key = key,
            kind = KIND_PSIPHON_SLOW,
            source = source,
            timestampMs = nowMs,
            sampleCount = nextSamples,
            ttlMs = cappedTtl,
            expiresAtMs = nowMs + cappedTtl,
            evidence = evidence
        )
        LogRepository.i(
            LOG_TAG,
            "Mark set key=$key kind=$KIND_PSIPHON_SLOW source=real_tunnel_failure ttl=${formatTtlLabel(cappedTtl)} samples=$nextSamples evidence=$evidence"
        )
    }

    fun isPsiphonSlow(networkKey: String, country: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (networkKey.isBlank()) return false
        val scoped = app.novavpn.core.tun.CountryFallbackPolicy.scopedNetworkCountryKey(networkKey, country)
        return isPsiphonSlow(scoped, nowMs) || isPsiphonSlow(networkKey, nowMs)
    }

    fun isPsiphonSlow(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (key.isBlank()) return false
        val regKey = markRegistryKey(key, KIND_PSIPHON_SLOW)
        val rec = activeMarks[regKey] ?: return false
        if (rec.isExpired(nowMs)) {
            activeMarks.remove(regKey)
            return false
        }
        return true
    }

    /**
     * P2: Records the last real carrier success on [networkKey] (for any country, 6h TTL).
     * When an H3 carrier succeeds, also records it in [recentH3SuccessByNetwork] so another
     * country on the same network key prioritizes H3 over learned H2 while QUIC is open.
     */
    fun recordCarrierNetworkSuccess(
        networkKey: String,
        country: String,
        carrier: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (networkKey.isBlank()) return
        val normKey = networkKey.trim().lowercase()
        val normCc = country.trim().uppercase()
        val normCarrier = carrier.trim().lowercase()
        val record = RecentCarrierSuccess(
            networkKey = normKey,
            country = normCc,
            carrier = normCarrier,
            timestampMs = nowMs
        )
        recentCarrierSuccessByNetwork[normKey] = record
        if (normCarrier.startsWith("h3")) {
            recentH3SuccessByNetwork[normKey] = record
        }
    }

    fun recordH3NetworkSuccess(
        networkKey: String,
        country: String,
        carrier: String = "h3+psiphon",
        nowMs: Long = System.currentTimeMillis()
    ) {
        val normCarrier = carrier.trim().lowercase().ifEmpty { "h3+psiphon" }
        recordCarrierNetworkSuccess(
            networkKey = networkKey,
            country = country,
            carrier = if (normCarrier.startsWith("h3")) normCarrier else "h3+$normCarrier",
            nowMs = nowMs
        )
    }

    fun hasRecentH3Success(
        networkKey: String,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = H3_NETWORK_SUCCESS_TTL_MS
    ): Boolean {
        if (networkKey.isBlank()) return false
        val normKey = networkKey.trim().lowercase()
        val rec = recentH3SuccessByNetwork[normKey] ?: return false
        return rec.isFresh(nowMs, ttlMs)
    }

    fun lastNetworkCarrierSuccess(
        networkKey: String,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = H3_NETWORK_SUCCESS_TTL_MS
    ): RecentCarrierSuccess? {
        if (networkKey.isBlank()) return null
        val normKey = networkKey.trim().lowercase()
        val rec = recentCarrierSuccessByNetwork[normKey] ?: return null
        return if (rec.isFresh(nowMs, ttlMs)) rec else null
    }

    /**
     * P5: Records a Psiphon-port TrafficCheck failure scoped to (key, country, carrier)
     * instead of marking generic H2 suspicious across the entire network.
     */
    fun markPsiphonNoTraffic(
        key: String,
        country: String,
        carrier: String,
        nowMs: Long = System.currentTimeMillis(),
        source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
        ttlMs: Long = MAX_MARK_TTL_MS,
        evidence: String = "psiphon_no_traffic",
        logTag: String = LOG_TAG
    ) {
        if (key.isBlank()) return
        val cappedTtl = validateRealTunnelMark(source, ttlMs, KIND_PSIPHON_NO_TRAFFIC)
        val normCc = country.trim().uppercase().ifEmpty { "NONE" }
        val normCarrier = carrier.trim().lowercase().ifEmpty { "any" }
        val regKey = psiphonNoTrafficRegistryKey(key, normCc, normCarrier)
        val prev = activeMarks[regKey]
        val nextSamples = if (prev != null && !prev.isExpired(nowMs)) prev.sampleCount + 1 else 1
        activeMarks[regKey] = KnowledgeMarkRecord(
            key = key,
            kind = KIND_PSIPHON_NO_TRAFFIC,
            source = source,
            timestampMs = nowMs,
            sampleCount = nextSamples,
            ttlMs = cappedTtl,
            expiresAtMs = nowMs + cappedTtl,
            evidence = "country=$normCc carrier=$normCarrier $evidence"
        )
        LogRepository.w(
            logTag,
            "Mark set key=$key kind=$KIND_PSIPHON_NO_TRAFFIC country=$normCc carrier=$normCarrier source=real_tunnel_failure ttl=${formatTtlLabel(cappedTtl)} samples=$nextSamples evidence=$evidence"
        )
    }

    fun isPsiphonNoTraffic(
        key: String,
        country: String,
        carrier: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (key.isBlank()) return false
        val regKey = psiphonNoTrafficRegistryKey(key, country, carrier)
        val rec = activeMarks[regKey] ?: return false
        if (rec.isExpired(nowMs)) {
            activeMarks.remove(regKey)
            return false
        }
        return true
    }

    /** Clears only the in-memory mark registry (for test isolation). */
    internal fun clearRegistryForTests() {
        activeMarks.clear()
        recentCarrierSuccessByNetwork.clear()
        recentH3SuccessByNetwork.clear()
    }
}
