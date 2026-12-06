package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.DnsMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs
import kotlin.random.Random

enum class NetworkScanStepStatus {
    PENDING,
    RUNNING,
    DONE,
    NOT_MEASURED,
    SKIPPED,
    FAILED
}

data class NetworkScanStepUi(
    val id: String,
    val titleEn: String,
    val titleFa: String,
    val status: NetworkScanStepStatus = NetworkScanStepStatus.PENDING,
    val resultEn: String = "",
    val resultFa: String = "",
    val isTrial: Boolean = false
)

/**
 * Executes Stage A network probes strictly bound to the underlying physical (non-VPN) [Network]
 * so all measurements reflect the real ISP even if the VPN tunnel is currently active.
 */
class NetworkScanEngine(
    private val context: Context,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun runStageA(
        onFingerprintUpdated: (NetworkFingerprint) -> Unit = {},
        onStepUpdate: (List<NetworkScanStepUi>) -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ): Pair<NetworkFingerprint, StageASummary> = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val underlyingNet = ConnectivityHelper.underlyingNetwork(cm)
        var fingerprint = ConnectivityHelper.fingerprint(context)
        onFingerprintUpdated(fingerprint)

        val steps = initialStageASteps().toMutableList()
        fun emitSteps() {
            val doneCount = steps.count {
                it.status == NetworkScanStepStatus.DONE ||
                    it.status == NetworkScanStepStatus.NOT_MEASURED ||
                    it.status == NetworkScanStepStatus.SKIPPED ||
                    it.status == NetworkScanStepStatus.FAILED
            }
            onStepUpdate(steps.toList())
            onProgress((doneCount.toFloat() / steps.size.coerceAtLeast(1)) * 0.45f)
        }

        fun updateStep(
            id: String,
            status: NetworkScanStepStatus,
            resultEn: String = "",
            resultFa: String = ""
        ) {
            val idx = steps.indexOfFirst { it.id == id }
            if (idx >= 0) {
                steps[idx] = steps[idx].copy(
                    status = status,
                    resultEn = resultEn,
                    resultFa = resultFa
                )
            }
            emitSteps()
        }

        emitSteps()

        if (underlyingNet == null || fingerprint.transport == app.novavpn.domain.model.NetworkTransportKind.OFFLINE) {
            steps.indices.forEach { idx ->
                steps[idx] = steps[idx].copy(
                    status = NetworkScanStepStatus.NOT_MEASURED,
                    resultEn = "not measured",
                    resultFa = "اندازه‌گیری نشد"
                )
            }
            emitSteps()
            return@withContext fingerprint to StageASummary(online = false)
        }

        val stageStartedMs = nowMs()
        fun remainingStageBudgetMs(): Long = (STAGE_A_BUDGET_MS - (nowMs() - stageStartedMs)).coerceAtLeast(0L)

        // 1. Public IP + ISP/ASN
        updateStep("public_ip", NetworkScanStepStatus.RUNNING)
        val ipInfo = withTimeoutOrNull(minOf(8_000L, remainingStageBudgetMs())) {
            probePublicIpAndIsp(underlyingNet)
        }
        if (ipInfo != null) {
            ConnectivityHelper.cacheResolvedIsp(
                network = underlyingNet,
                ssid = null,
                isp = ipInfo.isp,
                asn = ipInfo.asn
            )
            fingerprint = ConnectivityHelper.fingerprint(
                context = context,
                publicIsp = ipInfo.isp,
                publicAsn = ipInfo.asn
            )
            onFingerprintUpdated(fingerprint)
            val ispLabel = ipInfo.isp ?: ipInfo.asn ?: "Unknown ISP"
            updateStep(
                "public_ip",
                NetworkScanStepStatus.DONE,
                resultEn = "${ipInfo.ip ?: "?"} · $ispLabel",
                resultFa = "${ipInfo.ip ?: "?"} · $ispLabel"
            )
        } else {
            updateStep("public_ip", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 2. DNS (System, UDP plain, DoH, DoT) + Hijack detection
        updateStep("dns", NetworkScanStepStatus.RUNNING)
        val dnsProbe = withTimeoutOrNull(minOf(11_000L, remainingStageBudgetMs())) {
            probeDnsMethods(underlyingNet)
        }
        if (dnsProbe != null) {
            val hijackTextEn = when (dnsProbe.hijacked) {
                true -> "Hijack detected"
                false -> "Clean"
                null -> "Unknown"
            }
            val hijackTextFa = when (dnsProbe.hijacked) {
                true -> "دستکاری شناسایی شد"
                false -> "سالم"
                null -> "نامشخص"
            }
            val bestTag = listOfNotNull(
                dnsProbe.dohMedianMs?.let { "DoH ${it}ms" },
                dnsProbe.dotMedianMs?.let { "DoT ${it}ms" },
                dnsProbe.plainMedianMs?.let { "UDP ${it}ms" }
            ).joinToString(" · ").ifBlank { "not measured" }
            updateStep(
                "dns",
                NetworkScanStepStatus.DONE,
                resultEn = "$hijackTextEn ($bestTag)",
                resultFa = "$hijackTextFa ($bestTag)"
            )
        } else {
            updateStep("dns", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 3. IPv4 & IPv6 Reachability
        updateStep("ip_versions", NetworkScanStepStatus.RUNNING)
        val ipVerProbe = withTimeoutOrNull(minOf(5_000L, remainingStageBudgetMs())) {
            probeIpv4AndIpv6(underlyingNet)
        }
        if (ipVerProbe != null && (ipVerProbe.ipv4MedianMs != null || ipVerProbe.ipv6MedianMs != null)) {
            val v4Str = ipVerProbe.ipv4MedianMs?.let { "${it}ms" } ?: "fail"
            val v6Str = when {
                ipVerProbe.ipv6Healthy -> "${ipVerProbe.ipv6MedianMs}ms OK"
                ipVerProbe.ipv6MedianMs != null -> "${ipVerProbe.ipv6MedianMs}ms slow"
                else -> "unavailable"
            }
            updateStep(
                "ip_versions",
                NetworkScanStepStatus.DONE,
                resultEn = "IPv4 $v4Str · IPv6 $v6Str",
                resultFa = "IPv4 $v4Str · IPv6 $v6Str"
            )
        } else {
            updateStep("ip_versions", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 4. HTTPS + TLS Integrity (8 hosts)
        updateStep("tls", NetworkScanStepStatus.RUNNING)
        val tlsProbe = withTimeoutOrNull(minOf(6_500L, remainingStageBudgetMs())) {
            probeHttpsTlsIntegrity(underlyingNet)
        }
        if (tlsProbe != null && tlsProbe.total > 0) {
            updateStep(
                "tls",
                NetworkScanStepStatus.DONE,
                resultEn = "${tlsProbe.ok}/${tlsProbe.total} OK · ${tlsProbe.resets} resets · ${tlsProbe.tamper} cert err",
                resultFa = "${tlsProbe.ok}/${tlsProbe.total} موفق · ${tlsProbe.resets} قطع · ${tlsProbe.tamper} خطای گواهی"
            )
        } else {
            updateStep("tls", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 5. QUIC / UDP 443 + UDP DNS 53
        updateStep("quic", NetworkScanStepStatus.RUNNING)
        val quicProbe = withTimeoutOrNull(minOf(4_500L, remainingStageBudgetMs())) {
            probeQuicUdp443(underlyingNet)
        }
        if (quicProbe != null) {
            val resEn = when (quicProbe.udp443Status) {
                Udp443Status.YES -> "UDP 443 Open"
                Udp443Status.NO -> "UDP 443 Blocked"
                Udp443Status.UNKNOWN -> "not measured"
            }
            val resFa = when (quicProbe.udp443Status) {
                Udp443Status.YES -> "UDP 443 باز"
                Udp443Status.NO -> "UDP 443 مسدود"
                Udp443Status.UNKNOWN -> "اندازه‌گیری نشد"
            }
            updateStep(
                "quic",
                if (quicProbe.udp443Status == Udp443Status.UNKNOWN) NetworkScanStepStatus.NOT_MEASURED else NetworkScanStepStatus.DONE,
                resultEn = resEn,
                resultFa = resFa
            )
        } else {
            updateStep("quic", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 6. Latency / Loss / Jitter (20 sequential TCP connects per endpoint)
        updateStep("latency", NetworkScanStepStatus.RUNNING)
        val qualityProbe = withTimeoutOrNull(minOf(7_000L, remainingStageBudgetMs())) {
            probeLatencyLossJitter(underlyingNet)
        }
        if (qualityProbe != null && qualityProbe.totalAttempts > 0) {
            val lossStr = String.format(Locale.US, "%.0f%%", qualityProbe.lossPercent)
            val rttStr = qualityProbe.medianRttMs?.let { "${it}ms" } ?: "-"
            val jitStr = qualityProbe.jitterMs?.let { "${it}ms" } ?: "-"
            updateStep(
                "latency",
                NetworkScanStepStatus.DONE,
                resultEn = "RTT $rttStr · Loss $lossStr · Jitter $jitStr",
                resultFa = "پینگ $rttStr · افت $lossStr · جیتر $jitStr"
            )
        } else {
            updateStep("latency", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 7. Path MTU Estimate (UDP DF + EDNS0 padded DNS)
        updateStep("mtu", NetworkScanStepStatus.RUNNING)
        val mtuProbe = withTimeoutOrNull(minOf(4_000L, remainingStageBudgetMs())) {
            probePathMtu(underlyingNet)
        }
        if (mtuProbe != null) {
            updateStep(
                "mtu",
                NetworkScanStepStatus.DONE,
                resultEn = "~$mtuProbe B",
                resultFa = "~$mtuProbe بایت"
            )
        } else {
            updateStep("mtu", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        // 8. Cloudflare Edge Reachability (10 sample IPs across 4 ranges)
        updateStep("cf_edge", NetworkScanStepStatus.RUNNING)
        val edgeProbe = withTimeoutOrNull(minOf(4_500L, remainingStageBudgetMs())) {
            probeCloudflareEdge(underlyingNet)
        }
        if (edgeProbe != null && edgeProbe.total > 0) {
            val pctStr = String.format(Locale.US, "%.0f%%", edgeProbe.reachablePercent)
            val rttStr = edgeProbe.medianRttMs?.let { " · ${it}ms" }.orEmpty()
            updateStep(
                "cf_edge",
                NetworkScanStepStatus.DONE,
                resultEn = "$pctStr (${edgeProbe.reachable}/${edgeProbe.total})$rttStr",
                resultFa = "$pctStr (${edgeProbe.reachable}/${edgeProbe.total})$rttStr"
            )
        } else {
            updateStep("cf_edge", NetworkScanStepStatus.NOT_MEASURED, "not measured", "اندازه‌گیری نشد")
        }

        val anyInternet = ipInfo != null ||
            (dnsProbe?.dohWorks == true) ||
            (dnsProbe?.dotWorks == true) ||
            (dnsProbe?.plainCleanWorks == true) ||
            (ipVerProbe?.ipv4MedianMs != null) ||
            (tlsProbe != null && tlsProbe.ok > 0) ||
            (edgeProbe != null && edgeProbe.reachable > 0) ||
            (qualityProbe != null && qualityProbe.medianRttMs != null)

        val summary = StageASummary(
            online = anyInternet,
            publicIp = ipInfo?.ip,
            isp = ipInfo?.isp,
            asn = ipInfo?.asn,
            dnsHijackDetected = dnsProbe?.hijacked,
            aaaaHijackDetected = dnsProbe?.aaaaHijacked,
            systemDnsWorks = dnsProbe?.systemWorks,
            plainCleanWorks = dnsProbe?.plainCleanWorks,
            plainMedianMs = dnsProbe?.plainMedianMs,
            fastestCleanPlainPrimary = dnsProbe?.fastestCleanPlainPrimary,
            fastestCleanPlainSecondary = dnsProbe?.fastestCleanPlainSecondary,
            dohWorks = dnsProbe?.dohWorks,
            dohMedianMs = dnsProbe?.dohMedianMs,
            dotWorks = dnsProbe?.dotWorks,
            dotMedianMs = dnsProbe?.dotMedianMs,
            ipv4MedianMs = ipVerProbe?.ipv4MedianMs,
            ipv6MedianMs = ipVerProbe?.ipv6MedianMs,
            ipv6Healthy = ipVerProbe?.ipv6Healthy,
            tlsReachableCount = tlsProbe?.ok,
            tlsTotalCount = tlsProbe?.total,
            tlsResetCount = tlsProbe?.resets ?: 0,
            tlsTimeoutCount = tlsProbe?.timeouts ?: 0,
            tlsTamperCount = tlsProbe?.tamper ?: 0,
            udp443Status = quicProbe?.udp443Status ?: Udp443Status.UNKNOWN,
            udp53DnsWorks = quicProbe?.udp53Works,
            lossPercent = qualityProbe?.lossPercent,
            jitterMs = qualityProbe?.jitterMs,
            medianRttMs = qualityProbe?.medianRttMs,
            pathMtu = mtuProbe,
            edgeReachablePercent = edgeProbe?.reachablePercent,
            edgeMedianRttMs = edgeProbe?.medianRttMs
        )

        return@withContext fingerprint to summary
    }

    private fun buildBoundHttpClient(network: Network, timeoutMs: Long): OkHttpClient {
        return SharedHttpClient.base.newBuilder()
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val list = runCatching { network.getAllByName(hostname).toList() }.getOrNull().orEmpty()
                    if (list.isEmpty()) throw java.net.UnknownHostException(hostname)
                    return list
                }
            })
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 800L, TimeUnit.MILLISECONDS)
            .build()
    }

    private data class PublicIpProbeResult(val ip: String?, val isp: String?, val asn: String?)

    private suspend fun probePublicIpAndIsp(network: Network): PublicIpProbeResult? {
        val client = buildBoundHttpClient(network, timeoutMs = 3_200L)
        for (url in IP_LOOKUP_URLS) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder().url(url).header("Accept", "application/json").get().build()
            val parsed = runInterruptible(Dispatchers.IO) {
                runCatching {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val body = resp.body?.string()?.trim().orEmpty()
                        if (body.isBlank()) return@use null
                        val obj = json.parseToJsonElement(body).jsonObject
                        val ip = obj["ip"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        val isp = listOf("isp", "org", "organization", "as")
                            .firstNotNullOfOrNull { k ->
                                val v = obj[k]?.jsonPrimitive?.content?.trim()
                                v?.takeIf { it.isNotBlank() }
                            }
                            ?.replace(Regex("^AS\\d+\\s+", RegexOption.IGNORE_CASE), "")
                        val connObj = runCatching { obj["connection"]?.jsonObject }.getOrNull()
                        val connIsp = connObj?.get("isp")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        val connAsn = connObj?.get("asn")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        val rawAsn = connAsn
                            ?: obj["asn"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                            ?: obj["org"]?.jsonPrimitive?.content?.let {
                                Regex("^(AS\\d+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.getOrNull(1)
                            }
                        val normalizedAsn = rawAsn?.let {
                            if (it.startsWith("AS", ignoreCase = true)) it.uppercase(Locale.US) else "AS$it"
                        }
                        val finalIsp = connIsp ?: isp
                        if (ip != null || finalIsp != null || normalizedAsn != null) {
                            PublicIpProbeResult(ip = ip, isp = finalIsp, asn = normalizedAsn)
                        } else {
                            null
                        }
                    }
                }.getOrNull()
            }
            if (parsed != null) return parsed
        }
        return null
    }

    private data class DnsProbeOutcome(
        val hijacked: Boolean?,
        val aaaaHijacked: Boolean?,
        val systemWorks: Boolean,
        val plainCleanWorks: Boolean,
        val plainMedianMs: Long?,
        val fastestCleanPlainPrimary: String?,
        val fastestCleanPlainSecondary: String?,
        val dohWorks: Boolean,
        val dohMedianMs: Long?,
        val dotWorks: Boolean,
        val dotMedianMs: Long?
    )

    private suspend fun probeDnsMethods(network: Network): DnsProbeOutcome = coroutineScope {
        val dohClient = buildBoundHttpClient(network, timeoutMs = 2_600L)

        val systemDeferred = async(Dispatchers.IO) {
            val aMap = LinkedHashMap<String, List<String>>()
            val aaaaMap = LinkedHashMap<String, List<String>>()
            val latencies = mutableListOf<Long>()
            for (domain in DNS_PROBE_DOMAINS) {
                currentCoroutineContext().ensureActive()
                val t0 = nowMs()
                val resolved = runCatching { network.getAllByName(domain).toList() }.getOrNull().orEmpty()
                val dt = (nowMs() - t0).coerceAtLeast(1L)
                val v4 = resolved.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
                val v6 = resolved.filterIsInstance<Inet6Address>().mapNotNull { it.hostAddress }
                aMap[domain] = v4
                aaaaMap[domain] = v6
                if (v4.isNotEmpty() || v6.isNotEmpty()) latencies += dt
            }
            Triple(aMap, aaaaMap, latencies)
        }

        val plainDeferred = async(Dispatchers.IO) {
            // Query each plain resolver on all 4 domains
            val resolverLatencies = LinkedHashMap<String, MutableList<Long>>()
            val resolverAnswers = LinkedHashMap<String, LinkedHashMap<String, List<String>>>()
            for (ip in PLAIN_DNS_SERVERS) {
                val perDomain = LinkedHashMap<String, List<String>>()
                val lats = mutableListOf<Long>()
                for (domain in DNS_PROBE_DOMAINS) {
                    currentCoroutineContext().ensureActive()
                    val t0 = nowMs()
                    val ans = queryPlainUdpDns(network, ip, domain, qType = 1, timeoutMs = 1_600)
                    val dt = (nowMs() - t0).coerceAtLeast(1L)
                    perDomain[domain] = ans
                    if (ans.isNotEmpty()) lats += dt
                }
                resolverLatencies[ip] = lats
                resolverAnswers[ip] = perDomain
            }
            resolverLatencies to resolverAnswers
        }

        val dohDeferred = async(Dispatchers.IO) {
            val providerAnswers = LinkedHashMap<String, LinkedHashMap<String, List<String>>>()
            val providerAaaa = LinkedHashMap<String, List<String>>()
            val lats = mutableListOf<Long>()
            for (endpoint in DOH_ENDPOINTS) {
                val perDomain = LinkedHashMap<String, List<String>>()
                for (domain in DNS_PROBE_DOMAINS) {
                    currentCoroutineContext().ensureActive()
                    val t0 = nowMs()
                    val ans = queryDohDns(dohClient, endpoint, domain, qType = 1)
                    val dt = (nowMs() - t0).coerceAtLeast(1L)
                    perDomain[domain] = ans
                    if (ans.isNotEmpty()) lats += dt
                }
                providerAnswers[endpoint] = perDomain
            }
            // Check AAAA on primary DoH endpoint for one reference domain too
            for (domain in DNS_PROBE_DOMAINS.take(2)) {
                providerAaaa[domain] = queryDohDns(dohClient, DOH_ENDPOINTS.first(), domain, qType = 28)
            }
            Triple(providerAnswers, providerAaaa, lats)
        }

        val dotDeferred = async(Dispatchers.IO) {
            val lats = mutableListOf<Long>()
            val answers = LinkedHashMap<String, List<String>>()
            for ((ip, host) in DOT_ENDPOINTS) {
                for (domain in DNS_PROBE_DOMAINS.take(2)) {
                    currentCoroutineContext().ensureActive()
                    val t0 = nowMs()
                    val ans = queryDotDns(network, ip, host, domain, qType = 1, timeoutMs = 2_400)
                    val dt = (nowMs() - t0).coerceAtLeast(1L)
                    if (ans.isNotEmpty()) {
                        lats += dt
                        answers[domain] = (answers[domain].orEmpty() + ans).distinct()
                    }
                }
            }
            answers to lats
        }

        val (sysA, sysAaaa, sysLats) = systemDeferred.await()
        val (plainLats, plainAnsByServer) = plainDeferred.await()
        val (dohAnsByEp, _, dohLats) = dohDeferred.await()
        val (dotAns, dotLats) = dotDeferred.await()

        // Combine all reliable non-system IPv4 answers to form reference majority per domain
        val referenceByDomain = LinkedHashMap<String, MutableSet<String>>()
        dohAnsByEp.values.forEach { map ->
            map.forEach { (dom, ips) ->
                ips.filterNot { DnsHijackDetector.isBogusOrHijackedIp(it) }
                    .forEach { referenceByDomain.getOrPut(dom) { LinkedHashSet() }.add(it) }
            }
        }
        dotAns.forEach { (dom, ips) ->
            ips.filterNot { DnsHijackDetector.isBogusOrHijackedIp(it) }
                .forEach { referenceByDomain.getOrPut(dom) { LinkedHashSet() }.add(it) }
        }

        val sysHijacked = DnsHijackDetector.isMethodHijacked(sysA, referenceByDomain)
        val sysBogusAaaa = sysAaaa.values.flatten().any { DnsHijackDetector.isBogusOrHijackedIp(it) }

        val cleanPlainServers = PLAIN_DNS_SERVERS.mapNotNull { server ->
            val domMap = plainAnsByServer[server].orEmpty()
            val lats = plainLats[server].orEmpty()
            val okCount = domMap.values.count { it.isNotEmpty() }
            val hijacked = DnsHijackDetector.isMethodHijacked(domMap, referenceByDomain)
            if (okCount > 0 && !hijacked) {
                server to medianLong(lats)
            } else null
        }.sortedBy { it.second ?: Long.MAX_VALUE }

        val anyPlainHijacked = PLAIN_DNS_SERVERS.any { server ->
            DnsHijackDetector.isMethodHijacked(plainAnsByServer[server].orEmpty(), referenceByDomain)
        }
        val anyDohOk = dohAnsByEp.values.any { m -> m.values.any { ips -> ips.any { !DnsHijackDetector.isBogusOrHijackedIp(it) } } }
        val anyDotOk = dotAns.values.any { ips -> ips.any { !DnsHijackDetector.isBogusOrHijackedIp(it) } }
        val sysWorks = sysA.values.count { it.isNotEmpty() } >= 2 && !sysHijacked

        val overallMeasured = sysA.values.any { it.isNotEmpty() } || anyPlainHijacked || anyDohOk || anyDotOk || cleanPlainServers.isNotEmpty()
        val hijackDetected = if (!overallMeasured) null else (sysHijacked || anyPlainHijacked)

        DnsProbeOutcome(
            hijacked = hijackDetected,
            aaaaHijacked = if (sysAaaa.values.flatten().isEmpty()) null else sysBogusAaaa,
            systemWorks = sysWorks,
            plainCleanWorks = cleanPlainServers.isNotEmpty(),
            plainMedianMs = cleanPlainServers.firstOrNull()?.second,
            fastestCleanPlainPrimary = cleanPlainServers.getOrNull(0)?.first,
            fastestCleanPlainSecondary = cleanPlainServers.getOrNull(1)?.first ?: cleanPlainServers.getOrNull(0)?.first,
            dohWorks = anyDohOk,
            dohMedianMs = medianLong(dohLats),
            dotWorks = anyDotOk,
            dotMedianMs = medianLong(dotLats)
        )
    }

    private data class IpVersionProbeResult(
        val ipv4MedianMs: Long?,
        val ipv6MedianMs: Long?,
        val ipv6Healthy: Boolean
    )

    private suspend fun probeIpv4AndIpv6(network: Network): IpVersionProbeResult = coroutineScope {
        val v4Jobs = listOf("1.1.1.1", "8.8.8.8").map { host ->
            async(Dispatchers.IO) {
                val samples = mutableListOf<Long>()
                repeat(3) {
                    currentCoroutineContext().ensureActive()
                    tcpConnectRtt(network, host, 443, timeoutMs = 1_800)?.let { samples += it }
                }
                samples
            }
        }
        val v6Job = async(Dispatchers.IO) {
            val samples = mutableListOf<Long>()
            repeat(3) {
                currentCoroutineContext().ensureActive()
                tcpConnectRtt(network, "2606:4700:4700::1111", 443, timeoutMs = 1_800)?.let { samples += it }
            }
            samples
        }

        val v4All = v4Jobs.awaitAll().flatten()
        val v6All = v6Job.await()
        val v4Med = medianLong(v4All)
        val v6Med = medianLong(v6All)
        IpVersionProbeResult(
            ipv4MedianMs = v4Med,
            ipv6MedianMs = v6Med,
            ipv6Healthy = NetworkRecommendationEngine.isIpv6Healthy(v4Med, v6Med)
        )
    }

    private data class TlsProbeResult(val ok: Int, val total: Int, val resets: Int, val timeouts: Int, val tamper: Int)

    private suspend fun probeHttpsTlsIntegrity(network: Network): TlsProbeResult = coroutineScope {
        val client = buildBoundHttpClient(network, timeoutMs = 3_000L).newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        val results = TLS_TEST_HOSTS.map { host ->
            async(Dispatchers.IO) {
                runInterruptible(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url("https://$host/")
                        .header("User-Agent", "Mozilla/5.0")
                        .head()
                        .build()
                    try {
                        client.newCall(req).execute().use { resp ->
                            resp.body?.close()
                            "OK"
                        }
                    } catch (e: SSLPeerUnverifiedException) {
                        "TAMPER"
                    } catch (e: SSLException) {
                        val msg = e.message?.lowercase(Locale.US).orEmpty()
                        when {
                            e.cause is CertificateException || e.cause is CertPathValidatorException ||
                                msg.contains("cert") || msg.contains("trust") || msg.contains("verify") -> "TAMPER"
                            msg.contains("reset") || msg.contains("closed") || msg.contains("eof") -> "RESET"
                            else -> "RESET"
                        }
                    } catch (e: SocketTimeoutException) {
                        "TIMEOUT"
                    } catch (e: EOFException) {
                        "RESET"
                    } catch (e: Throwable) {
                        val msg = e.message?.lowercase(Locale.US).orEmpty()
                        when {
                            msg.contains("timeout") || msg.contains("timed out") -> "TIMEOUT"
                            msg.contains("reset") || msg.contains("broken pipe") || msg.contains("eof") -> "RESET"
                            else -> "FAIL"
                        }
                    }
                }
            }
        }.awaitAll()

        TlsProbeResult(
            ok = results.count { it == "OK" },
            total = results.size,
            resets = results.count { it == "RESET" },
            timeouts = results.count { it == "TIMEOUT" },
            tamper = results.count { it == "TAMPER" }
        )
    }

    private data class QuicProbeResult(val udp443Status: Udp443Status, val udp53Works: Boolean)

    private suspend fun probeQuicUdp443(network: Network): QuicProbeResult = coroutineScope {
        val dnsJob = async(Dispatchers.IO) {
            queryPlainUdpDns(network, "1.1.1.1", "cloudflare.com", qType = 1, timeoutMs = 1_500).isNotEmpty()
        }
        val quicJobs = listOf("1.1.1.1" to "one.one.one.one", "162.159.192.1" to "cloudflare.com").map { (ip, sni) ->
            async(Dispatchers.IO) {
                sendQuicV1InitialAndAwaitReply(network, ip, 443, sni, timeoutMs = 2_800)
            }
        }
        val dnsOk = dnsJob.await()
        val quicResults = quicJobs.awaitAll()
        val gotReply = quicResults.any { it == true }
        val anyAttempted = quicResults.any { it != null }
        val status = when {
            gotReply -> Udp443Status.YES
            anyAttempted -> Udp443Status.NO
            else -> Udp443Status.UNKNOWN
        }
        QuicProbeResult(udp443Status = status, udp53Works = dnsOk)
    }

    private data class LatencyQualityResult(
        val totalAttempts: Int,
        val lossPercent: Float,
        val medianRttMs: Long?,
        val jitterMs: Long?
    )

    private suspend fun probeLatencyLossJitter(network: Network): LatencyQualityResult = coroutineScope {
        val perTarget = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9").map { host ->
            async(Dispatchers.IO) {
                val rtts = mutableListOf<Long?>()
                repeat(20) { idx ->
                    currentCoroutineContext().ensureActive()
                    val t = tcpConnectRtt(network, host, 443, timeoutMs = 1_500)
                    rtts += t
                    if (idx < 19) delay(150L)
                }
                rtts
            }
        }.awaitAll()

        val allAttempts = perTarget.flatten()
        val total = allAttempts.size
        if (total == 0) {
            return@coroutineScope LatencyQualityResult(0, 100f, null, null)
        }
        val successes = allAttempts.filterNotNull()
        val lost = total - successes.size
        val lossPct = (lost.toFloat() / total.toFloat()) * 100f
        val medianRtt = medianLong(successes)

        val diffs = mutableListOf<Long>()
        perTarget.forEach { series ->
            val clean = series.filterNotNull()
            for (i in 1 until clean.size) {
                diffs += abs(clean[i] - clean[i - 1])
            }
        }
        val jitter = if (diffs.isNotEmpty()) (diffs.sum() / diffs.size) else null

        LatencyQualityResult(
            totalAttempts = total,
            lossPercent = lossPct,
            medianRttMs = medianRtt,
            jitterMs = jitter
        )
    }

    private suspend fun probePathMtu(network: Network): Int? = runInterruptible(Dispatchers.IO) {
        val ds = DatagramSocket()
        var pfd: ParcelFileDescriptor? = null
        try {
            network.bindSocket(ds)
            ds.soTimeout = 1_200
            pfd = ParcelFileDescriptor.fromDatagramSocket(ds)
            // Linux IPPROTO_IP(0) / IP_MTU_DISCOVER(10) = IP_PMTUDISC_DO(2)
            val dfApplied = runCatching {
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_IP, IP_MTU_DISCOVER, IP_PMTUDISC_DO)
                true
            }.getOrDefault(false)
            if (!dfApplied) {
                return@runInterruptible null
            }

            val dest = InetAddress.getByName("1.1.1.1")
            var largestPayload: Int? = null
            for (payloadSize in MTU_PROBE_PAYLOADS) {
                val txId = Random.nextInt(1, 0xFFFF)
                val query = DnsWireCodec.buildQuery("cloudflare.com", qType = 1, txId = txId, targetUdpPayloadBytes = payloadSize)
                val sent = runCatching {
                    ds.send(DatagramPacket(query, query.size, dest, 53))
                    val recvBuf = ByteArray(2048)
                    val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                    ds.receive(recvPkt)
                    recvPkt.length >= 12
                }.getOrDefault(false)
                if (sent) {
                    largestPayload = payloadSize
                } else {
                    break
                }
            }

            NetworkRecommendationEngine.computePathMtuFromMaxUdpPayload(largestPayload)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { pfd?.close() }
            runCatching { ds.close() }
        }
    }

    private data class EdgeProbeResult(
        val reachable: Int,
        val total: Int,
        val reachablePercent: Float,
        val medianRttMs: Long?
    )

    private suspend fun probeCloudflareEdge(network: Network): EdgeProbeResult = coroutineScope {
        val outcomes = CLOUDFLARE_EDGE_SAMPLES.map { ip ->
            async(Dispatchers.IO) {
                tcpConnectRtt(network, ip, 443, timeoutMs = 2_000)
            }
        }.awaitAll()
        val rtts = outcomes.filterNotNull()
        val reachablePct = if (outcomes.isNotEmpty()) (rtts.size.toFloat() / outcomes.size.toFloat()) * 100f else 0f
        EdgeProbeResult(
            reachable = rtts.size,
            total = outcomes.size,
            reachablePercent = reachablePct,
            medianRttMs = medianLong(rtts)
        )
    }

    private suspend fun tcpConnectRtt(network: Network, ip: String, port: Int, timeoutMs: Int): Long? =
        runInterruptible(Dispatchers.IO) {
            val sock = network.socketFactory.createSocket()
            try {
                val addr = InetSocketAddress(InetAddress.getByName(ip), port)
                val t0 = nowMs()
                sock.connect(addr, timeoutMs)
                (nowMs() - t0).coerceAtLeast(1L)
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { sock.close() }
            }
        }

    private suspend fun queryPlainUdpDns(
        network: Network,
        serverIp: String,
        domain: String,
        qType: Int,
        timeoutMs: Int
    ): List<String> = runInterruptible(Dispatchers.IO) {
        val ds = DatagramSocket()
        try {
            network.bindSocket(ds)
            ds.soTimeout = timeoutMs
            val txId = Random.nextInt(1, 0xFFFF)
            val query = DnsWireCodec.buildQuery(domain, qType = qType, txId = txId)
            ds.send(DatagramPacket(query, query.size, InetAddress.getByName(serverIp), 53))
            val recvBuf = ByteArray(1500)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            ds.receive(recvPkt)
            DnsWireCodec.parseResponseIps(recvBuf.copyOf(recvPkt.length), expectedTxId = txId)
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { ds.close() }
        }
    }

    private suspend fun queryDohDns(
        client: OkHttpClient,
        endpoint: String,
        domain: String,
        qType: Int
    ): List<String> = runInterruptible(Dispatchers.IO) {
        val txId = 0 // RFC 8484 recommends ID 0
        val wire = DnsWireCodec.buildQuery(domain, qType = qType, txId = txId)
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/dns-message")
            .post(wire.toRequestBody("application/dns-message".toMediaType()))
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val bytes = resp.body?.bytes() ?: return@use emptyList()
                DnsWireCodec.parseResponseIps(bytes, expectedTxId = txId)
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun queryDotDns(
        network: Network,
        serverIp: String,
        sniHost: String,
        domain: String,
        qType: Int,
        timeoutMs: Int
    ): List<String> = runInterruptible(Dispatchers.IO) {
        var rawSock: java.net.Socket? = null
        var sslSock: SSLSocket? = null
        try {
            rawSock = network.socketFactory.createSocket()
            rawSock.soTimeout = timeoutMs
            rawSock.connect(InetSocketAddress(InetAddress.getByName(serverIp), 853), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            sslSock = factory.createSocket(rawSock, sniHost, 853, true) as SSLSocket
            sslSock.soTimeout = timeoutMs
            sslSock.sslParameters = sslSock.sslParameters.apply {
                serverNames = listOf(SNIHostName(sniHost))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            sslSock.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(sniHost, sslSock.session)) {
                return@runInterruptible emptyList()
            }
            val txId = Random.nextInt(1, 0xFFFF)
            val query = DnsWireCodec.buildQuery(domain, qType = qType, txId = txId)
            val dos = DataOutputStream(sslSock.outputStream)
            dos.writeShort(query.size)
            dos.write(query)
            dos.flush()

            val dis = DataInputStream(sslSock.inputStream)
            val len = dis.readUnsignedShort()
            if (len !in 12..4096) return@runInterruptible emptyList()
            val resp = ByteArray(len)
            dis.readFully(resp)
            DnsWireCodec.parseResponseIps(resp, expectedTxId = txId)
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { sslSock?.close() }
            runCatching { rawSock?.close() }
        }
    }

    /**
     * Sends a real AEAD-encrypted QUIC v1 Initial packet (>= 1200 bytes, valid long header)
     * containing a TLS 1.3 ClientHello with SNI + ALPN h3 and waits up to [timeoutMs] for any reply.
     * Returns true on reply, false on timeout, or null if local socket creation failed.
     */
    private suspend fun sendQuicV1InitialAndAwaitReply(
        network: Network,
        ip: String,
        port: Int,
        sniHost: String,
        timeoutMs: Int
    ): Boolean? = runInterruptible(Dispatchers.IO) {
        val ds = DatagramSocket()
        try {
            network.bindSocket(ds)
            ds.soTimeout = timeoutMs
            val pktBytes = QuicV1InitialPacketBuilder.buildEncryptedInitial(sniHost)
            ds.send(DatagramPacket(pktBytes, pktBytes.size, InetAddress.getByName(ip), port))
            val recvBuf = ByteArray(2048)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            ds.receive(recvPkt)
            recvPkt.length > 0
        } catch (_: SocketTimeoutException) {
            false
        } catch (t: Throwable) {
            LogRepository.d("NetScan", "QUIC probe to $ip:$port error: ${t.message}")
            null
        } finally {
            runCatching { ds.close() }
        }
    }

    companion object {
        const val STAGE_A_BUDGET_MS = 35_000L
        private const val IP_MTU_DISCOVER = 10
        private const val IP_PMTUDISC_DO = 2
        private const val IP_MTU = 14

        val IP_LOOKUP_URLS = listOf(
            "https://ipwho.is/",
            "https://ipinfo.io/json",
            "https://api.ip.sb/geoip"
        )

        val DNS_PROBE_DOMAINS = listOf(
            "google.com",
            "cloudflare.com",
            "github.com",
            "wikipedia.org"
        )

        val PLAIN_DNS_SERVERS = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "9.9.9.9",
            "208.67.222.222"
        )

        val DOH_ENDPOINTS = listOf(
            "https://cloudflare-dns.com/dns-query",
            "https://dns.google/dns-query"
        )

        val DOT_ENDPOINTS = listOf(
            "1.1.1.1" to "cloudflare-dns.com",
            "8.8.8.8" to "dns.google"
        )

        val TLS_TEST_HOSTS = listOf(
            "cloudflare.com",
            "google.com",
            "github.com",
            "wikipedia.org",
            "microsoft.com",
            "apple.com",
            "telegram.org",
            "whatsapp.com"
        )

        val MTU_PROBE_PAYLOADS = listOf(1200, 1280, 1350, 1400, 1452)

        val CLOUDFLARE_EDGE_SAMPLES = listOf(
            "162.159.192.1",
            "162.159.192.10",
            "162.159.192.100",
            "162.159.198.1",
            "162.159.198.2",
            "188.114.96.1",
            "188.114.96.3",
            "104.16.123.96",
            "104.16.132.229",
            "104.16.133.229"
        )

        fun initialStageASteps(): List<NetworkScanStepUi> = listOf(
            NetworkScanStepUi("public_ip", "Public IP & ISP", "IP عمومی و اپراتور"),
            NetworkScanStepUi("dns", "DNS & hijack check", "بررسی DNS و دستکاری"),
            NetworkScanStepUi("ip_versions", "IPv4 & IPv6 reachability", "دسترسی IPv4 و IPv6"),
            NetworkScanStepUi("tls", "HTTPS & TLS integrity", "سلامت HTTPS و گواهی TLS"),
            NetworkScanStepUi("quic", "QUIC / UDP 443", "تست QUIC / UDP 443"),
            NetworkScanStepUi("latency", "Latency, loss & jitter", "تأخیر، افت بسته و جیتر"),
            NetworkScanStepUi("mtu", "Path MTU estimate", "تخمین MTU مسیر"),
            NetworkScanStepUi("cf_edge", "Cloudflare edge reachability", "دسترسی به لبه کلودفلر")
        )

        fun medianLong(samples: List<Long>): Long? {
            val valid = samples.filter { it >= 0L }.sorted()
            if (valid.isEmpty()) return null
            val n = valid.size
            return if (n % 2 == 1) valid[n / 2] else (valid[n / 2 - 1] + valid[n / 2]) / 2L
        }
    }
}

/**
 * Minimal RFC 1035 + EDNS(0) Padding (RFC 7830) DNS wire query builder and response parser.
 */
object DnsWireCodec {
    fun buildQuery(
        domain: String,
        qType: Int = 1,
        txId: Int = 0x1234,
        targetUdpPayloadBytes: Int? = null
    ): ByteArray {
        val baseOut = ByteArrayOutputStream()
        // Header (12 bytes)
        baseOut.write((txId ushr 8) and 0xFF)
        baseOut.write(txId and 0xFF)
        baseOut.write(0x01) // RD = 1
        baseOut.write(0x00)
        baseOut.write(0x00); baseOut.write(0x01) // QDCOUNT = 1
        baseOut.write(0x00); baseOut.write(0x00) // ANCOUNT = 0
        baseOut.write(0x00); baseOut.write(0x00) // NSCOUNT = 0
        val useEdns = targetUdpPayloadBytes != null
        baseOut.write(0x00); baseOut.write(if (useEdns) 0x01 else 0x00) // ARCOUNT

        // QNAME
        domain.trimEnd('.').split('.').filter { it.isNotEmpty() }.forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            baseOut.write(bytes.size.coerceAtMost(63))
            baseOut.write(bytes, 0, bytes.size.coerceAtMost(63))
        }
        baseOut.write(0x00)
        // QTYPE & QCLASS
        baseOut.write((qType ushr 8) and 0xFF); baseOut.write(qType and 0xFF)
        baseOut.write(0x00); baseOut.write(0x01) // IN

        if (useEdns) {
            // OPT RR fixed prefix = 11 bytes + 4 bytes Option(12) header = 15 bytes overhead
            val baseSize = baseOut.size()
            val padLen = (targetUdpPayloadBytes!! - baseSize - 15).coerceAtLeast(0)
            val rdLen = 4 + padLen
            baseOut.write(0x00) // Root name
            baseOut.write(0x00); baseOut.write(41) // OPT (41)
            baseOut.write(0x05); baseOut.write(0xC0) // UDP payload 1472
            baseOut.write(0x00); baseOut.write(0x00); baseOut.write(0x00); baseOut.write(0x00) // ext rcode/flags
            baseOut.write((rdLen ushr 8) and 0xFF); baseOut.write(rdLen and 0xFF)
            baseOut.write(0x00); baseOut.write(12) // Option 12 = Padding
            baseOut.write((padLen ushr 8) and 0xFF); baseOut.write(padLen and 0xFF)
            repeat(padLen) { baseOut.write(0x00) }
        }
        return baseOut.toByteArray()
    }

    fun parseResponseIps(packet: ByteArray, expectedTxId: Int? = null): List<String> {
        if (packet.size < 12) return emptyList()
        val rxId = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
        if (expectedTxId != null && rxId != (expectedTxId and 0xFFFF)) return emptyList()
        val rcode = packet[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()

        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)

        var offset = 12
        repeat(qdCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return emptyList()
            offset += 4 // QTYPE + QCLASS
        }

        val out = mutableListOf<String>()
        repeat(anCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) return out
            val type = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
            val rdLen = ((packet[offset + 8].toInt() and 0xFF) shl 8) or (packet[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLen > packet.size) return out
            if (type == 1 && rdLen == 4) {
                val addr = InetAddress.getByAddress(packet.copyOfRange(offset, offset + 4)).hostAddress
                if (!addr.isNullOrBlank()) out += addr
            } else if (type == 28 && rdLen == 16) {
                val addr = InetAddress.getByAddress(packet.copyOfRange(offset, offset + 16)).hostAddress
                if (!addr.isNullOrBlank()) out += addr
            }
            offset += rdLen
        }
        return out
    }

    private fun skipName(packet: ByteArray, start: Int): Int {
        var idx = start
        var steps = 0
        while (idx < packet.size && steps++ < 128) {
            val len = packet[idx].toInt() and 0xFF
            when {
                len == 0 -> return idx + 1
                (len and 0xC0) == 0xC0 -> return if (idx + 1 < packet.size) idx + 2 else -1
                else -> idx += 1 + len
            }
        }
        return -1
    }
}

/**
 * Builds an RFC 9000/9001 compliant AEAD-protected QUIC v1 Initial packet (>= 1200 bytes)
 * containing a minimal TLS 1.3 ClientHello with SNI and ALPN h3 so real QUIC servers respond.
 */
object QuicV1InitialPacketBuilder {
    private val QUIC_V1_INITIAL_SALT = byteArrayOf(
        0x38, 0x76, 0x2c, 0xf7.toByte(), 0xf5.toByte(), 0x59, 0x34, 0xb3.toByte(),
        0x4d, 0x17, 0x9a.toByte(), 0xe6.toByte(), 0xa4.toByte(), 0xc8.toByte(), 0x0c, 0xad.toByte(),
        0xcc.toByte(), 0xbb.toByte(), 0x7f, 0x0a
    )

    fun buildEncryptedInitial(sniHost: String): ByteArray {
        val dcid = Random.nextBytes(8)
        val initialSecret = hkdfExtract(QUIC_V1_INITIAL_SALT, dcid)
        val clientSecret = hkdfExpandLabel(initialSecret, "client in", ByteArray(0), 32)
        val quicKey = hkdfExpandLabel(clientSecret, "quic key", ByteArray(0), 16)
        val quicIv = hkdfExpandLabel(clientSecret, "quic iv", ByteArray(0), 12)
        val quicHp = hkdfExpandLabel(clientSecret, "quic hp", ByteArray(0), 16)

        val clientHello = buildMinimalTls13ClientHello(sniHost)
        // CRYPTO frame: type=0x06, offset=0x00, length=varint, data
        val cryptoFrame = ByteArrayOutputStream().apply {
            write(0x06)
            write(0x00)
            writeVarInt(clientHello.size)
            write(clientHello)
        }.toByteArray()

        // Total packet target = 1200 bytes
        // Header without PN: 1(flags) + 4(version) + 1(dcidLen) + 8(dcid) + 1(scidLen) + 1(tokLen=0) + 2(length varint) = 18
        // PN length = 2 bytes (firstByte = 0xC1)
        val pnBytes = byteArrayOf(0x00, 0x01)
        val aeadTagLen = 16
        val headerLenWithPn = 18 + pnBytes.size
        val plaintextLen = (1200 - headerLenWithPn - aeadTagLen).coerceAtLeast(cryptoFrame.size)
        val plaintext = ByteArray(plaintextLen)
        System.arraycopy(cryptoFrame, 0, plaintext, 0, cryptoFrame.size)

        val quicLengthField = pnBytes.size + plaintextLen + aeadTagLen
        val header = ByteArrayOutputStream().apply {
            write(0xC1) // Long header, Fixed=1, Initial=00, Reserved=00, PN len=01 (2 bytes)
            write(0x00); write(0x00); write(0x00); write(0x01) // QUIC v1
            write(dcid.size)
            write(dcid)
            write(0x00) // SCID len = 0
            write(0x00) // Token len = 0
            // 2-byte varint length
            write(0x40 or ((quicLengthField ushr 8) and 0x3F))
            write(quicLengthField and 0xFF)
            write(pnBytes)
        }.toByteArray()

        val nonce = quicIv.copyOf()
        nonce[10] = (nonce[10].toInt() xor (pnBytes[0].toInt() and 0xFF)).toByte()
        nonce[11] = (nonce[11].toInt() xor (pnBytes[1].toInt() and 0xFF)).toByte()

        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(quicKey, "AES"), GCMParameterSpec(128, nonce))
        gcm.updateAAD(header)
        val ciphertext = gcm.doFinal(plaintext)

        // Header protection sample starts 4 bytes after start of Packet Number
        val pnOffset = header.size - pnBytes.size
        val sampleOffset = 4 - pnBytes.size
        val sample = ciphertext.copyOfRange(sampleOffset, sampleOffset + 16)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(quicHp, "AES"))
        val mask = ecb.doFinal(sample)

        val packet = ByteArray(header.size + ciphertext.size)
        System.arraycopy(header, 0, packet, 0, header.size)
        System.arraycopy(ciphertext, 0, packet, header.size, ciphertext.size)
        packet[0] = (packet[0].toInt() xor (mask[0].toInt() and 0x0F)).toByte()
        for (i in pnBytes.indices) {
            packet[pnOffset + i] = (packet[pnOffset + i].toInt() xor (mask[1 + i].toInt() and 0xFF)).toByte()
        }
        return packet
    }

    private fun buildMinimalTls13ClientHello(sniHost: String): ByteArray {
        val sniBytes = sniHost.toByteArray(Charsets.US_ASCII)
        val extOut = ByteArrayOutputStream()

        // server_name extension (0x0000)
        val sniEntryLen = 3 + sniBytes.size
        val sniListLen = sniEntryLen
        val sniExtLen = 2 + sniListLen
        extOut.writeShortBE(0x0000)
        extOut.writeShortBE(sniExtLen)
        extOut.writeShortBE(sniListLen)
        extOut.write(0x00) // host_name
        extOut.writeShortBE(sniBytes.size)
        extOut.write(sniBytes)

        // supported_versions (0x002b): TLS 1.3 (0x0304)
        extOut.writeShortBE(0x002B)
        extOut.writeShortBE(3)
        extOut.write(2)
        extOut.writeShortBE(0x0304)

        // signature_algorithms (0x000d): ecdsa_secp256r1_sha256, rsa_pss_rsae_sha256
        extOut.writeShortBE(0x000D)
        extOut.writeShortBE(6)
        extOut.writeShortBE(4)
        extOut.writeShortBE(0x0403)
        extOut.writeShortBE(0x0804)

        // supported_groups (0x000a): x25519 (0x001d)
        extOut.writeShortBE(0x000A)
        extOut.writeShortBE(4)
        extOut.writeShortBE(2)
        extOut.writeShortBE(0x001D)

        // key_share (0x0033): dummy x25519 32 bytes
        extOut.writeShortBE(0x0033)
        extOut.writeShortBE(38)
        extOut.writeShortBE(36)
        extOut.writeShortBE(0x001D)
        extOut.writeShortBE(32)
        extOut.write(Random.nextBytes(32))

        // ALPN (0x0010): "h3"
        extOut.writeShortBE(0x0010)
        extOut.writeShortBE(5)
        extOut.writeShortBE(3)
        extOut.write(2)
        extOut.write('h'.code)
        extOut.write('3'.code)

        // quic_transport_parameters (0x0039): initial_source_connection_id (0x0f, len 0)
        extOut.writeShortBE(0x0039)
        extOut.writeShortBE(2)
        extOut.write(0x0F)
        extOut.write(0x00)

        val exts = extOut.toByteArray()
        val body = ByteArrayOutputStream().apply {
            writeShortBE(0x0303) // legacy_version TLS 1.2
            write(Random.nextBytes(32)) // random
            write(0x00) // session_id len
            writeShortBE(2) // cipher_suites len
            writeShortBE(0x1301) // TLS_AES_128_GCM_SHA256
            write(0x01); write(0x00) // legacy_compression_methods = null
            writeShortBE(exts.size)
            write(exts)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(0x01) // HandshakeType: client_hello
            write((body.size ushr 16) and 0xFF)
            write((body.size ushr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeShortBE(v: Int) {
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeVarInt(v: Int) {
        if (v < 64) {
            write(v and 0x3F)
        } else {
            write(0x40 or ((v ushr 8) and 0x3F))
            write(v and 0xFF)
        }
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    private fun hkdfExpandLabel(secret: ByteArray, label: String, context: ByteArray, len: Int): ByteArray {
        val fullLabel = ("tls13 $label").toByteArray(Charsets.US_ASCII)
        val info = ByteArrayOutputStream().apply {
            write((len ushr 8) and 0xFF); write(len and 0xFF)
            write(fullLabel.size)
            write(fullLabel)
            write(context.size)
            write(context)
        }.toByteArray()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01)
        return mac.doFinal().copyOf(len)
    }
}
