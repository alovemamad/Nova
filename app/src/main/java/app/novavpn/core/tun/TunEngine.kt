package app.novavpn.core.tun

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.process.HevCoreAdapter
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoRulePolicy
import app.novavpn.domain.routing.ParsedRoutingRule
import app.novavpn.domain.routing.RuleKind
import app.novavpn.domain.routing.RoutingRuleParser
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

class TunEngineException(message: String, cause: Throwable? = null) : Exception(message, cause)

fun TunEngineType.displayLabel(): String = when (this) {
    TunEngineType.SING_BOX_LIBBOX -> "sing-box (libbox)"
    TunEngineType.HEV_SOCKS5_TUNNEL -> "hev-socks5-tunnel"
    TunEngineType.NONE -> "—"
}

fun TunEngineType.shortTag(): String = when (this) {
    TunEngineType.SING_BOX_LIBBOX -> "singbox"
    TunEngineType.HEV_SOCKS5_TUNNEL -> "hev"
    TunEngineType.NONE -> "none"
}

interface TunEngine {
    val type: TunEngineType
    suspend fun start(
        tunFd: Int,
        socksHost: String,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        protectFd: (Int) -> Boolean
    ) {
        start(
            tunFd = tunFd,
            socksHost = socksHost,
            socksPort = socksPort,
            auth = auth,
            profile = profile,
            extraDirectCidrs = emptyList(),
            extraDirectDomains = emptyList(),
            extraBlockCidrs = emptyList(),
            extraBlockDomains = emptyList(),
            protectFd = protectFd
        )
    }

    suspend fun start(
        tunFd: Int,
        socksHost: String,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        extraDirectCidrs: List<String>,
        extraDirectDomains: List<String>,
        extraBlockCidrs: List<String>,
        extraBlockDomains: List<String>,
        protectFd: (Int) -> Boolean
    ) {
        start(
            tunFd = tunFd,
            socksHost = socksHost,
            socksPort = socksPort,
            auth = auth,
            profile = profile,
            extraDirectCidrs = extraDirectCidrs,
            extraDirectDomains = extraDirectDomains,
            extraBlockCidrs = extraBlockCidrs,
            extraBlockDomains = extraBlockDomains,
            settings = AppSettings(),
            effectiveRoute = profile.routeChain,
            debugConnections = false,
            protectFd = protectFd
        )
    }

    suspend fun start(
        tunFd: Int,
        socksHost: String,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        extraDirectCidrs: List<String>,
        extraDirectDomains: List<String>,
        extraBlockCidrs: List<String>,
        extraBlockDomains: List<String>,
        settings: AppSettings = AppSettings(),
        effectiveRoute: RouteChain = profile.routeChain,
        debugConnections: Boolean = false,
        protectFd: (Int) -> Boolean
    )
    suspend fun stop()
}

/**
 * Optional, experimental TUN engine backed by sing-box (`libbox.aar`, gVisor stack).
 * Delegates all `io.nekohasekai.libbox.*` calls to [TypedLibboxBridge] (in `src/libbox/kotlin`)
 * via [LibboxBridge], validating configuration with `Libbox.checkConfig` before startup and
 * bounding start/stop calls with timeouts.
 */
class SingBoxTunEngine(
    private val context: Context,
    private val bridgeFactory: () -> LibboxBridge? = { createDefaultBridge() }
) : TunEngine {
    override val type: TunEngineType = TunEngineType.SING_BOX_LIBBOX

    private val activeBridge = java.util.concurrent.atomic.AtomicReference<LibboxBridge?>(null)
    private val stopFuture = java.util.concurrent.atomic.AtomicReference<CompletableDeferred<Unit>?>(null)

    private val stopRequested = AtomicBoolean(false)

    data class ClashApiConfig(
        val port: Int,
        val secret: String
    )

    @Volatile
    private var fatalErrorListener: ((String) -> Unit)? = null

    @Volatile
    private var activeClashApiConfig: ClashApiConfig? = null

    fun setFatalErrorListener(listener: ((String) -> Unit)?) {
        fatalErrorListener = listener
    }

    fun getClashApiConfig(): ClashApiConfig? = if (isRunning()) activeClashApiConfig else null

    fun hasActiveBridge(): Boolean = activeBridge.get() != null || stopFuture.get() != null

    fun isRunning(): Boolean = activeBridge.get() != null && !stopRequested.get()

    fun markIntentionalStop() {
        stopRequested.set(true)
    }

    fun forceAbort() {
        activeClashApiConfig = null
        startStopAsync()
    }

    private fun startStopAsync(): CompletableDeferred<Unit>? {
        stopRequested.set(true)
        activeClashApiConfig = null
        val bridge = activeBridge.getAndSet(null) ?: return stopFuture.get()
        val deferred = CompletableDeferred<Unit>()
        if (stopFuture.compareAndSet(null, deferred)) {
            deferred.invokeOnCompletion {
                stopFuture.compareAndSet(deferred, null)
            }
            Thread({
                try {
                    runCatching { bridge.stop() }
                        .onFailure { err ->
                            val clean = InputValidators.redactSensitiveForLog(err.message ?: "stop error")
                            if (isExpectedCancelMessage(clean)) {
                                LogRepository.d("SingBoxTun", "libbox stop canceled: $clean")
                            } else {
                                LogRepository.w("SingBoxTun", "libbox stop error: $clean")
                            }
                        }
                } finally {
                    deferred.complete(Unit)
                }
            }, "nova-singbox-stop").apply {
                isDaemon = true
                start()
            }
            return deferred
        }
        return stopFuture.get() ?: deferred
    }

    override suspend fun start(
        tunFd: Int,
        socksHost: String,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        extraDirectCidrs: List<String>,
        extraDirectDomains: List<String>,
        extraBlockCidrs: List<String>,
        extraBlockDomains: List<String>,
        settings: AppSettings,
        effectiveRoute: RouteChain,
        debugConnections: Boolean,
        protectFd: (Int) -> Boolean
    ) = withContext(Dispatchers.IO) {
        stopRequested.set(false)
        val bridge = bridgeFactory()
            ?: throw TunEngineException(
                lastAvailabilityError ?: "libbox.aar is not bundled in app/libs/"
            )

        val srsRuleSets = discoverLocalSrsRuleSets(context, settings)
        val coreDir = File(context.filesDir, "nova_core").apply { mkdirs() }
        val localJsonRuleSets = writeLocalJsonRuleSetFiles(
            coreDir = coreDir,
            profile = profile,
            extraDirectCidrs = extraDirectCidrs,
            extraDirectDomains = extraDirectDomains,
            extraBlockCidrs = extraBlockCidrs,
            extraBlockDomains = extraBlockDomains,
            settings = settings,
            effectiveRoute = effectiveRoute
        )
        val combinedRuleSets = (srsRuleSets + localJsonRuleSets).distinctBy { it.tag }
        val clashPort = runCatching { allocateFreeLoopbackPort() }.getOrNull()
        val clashSecret = if (clashPort != null) generateClashApiSecret() else null
        val configJson = buildSingBoxConfig(
            socksHost = socksHost,
            socksPort = socksPort,
            auth = auth,
            profile = profile,
            extraDirectCidrs = if (localJsonRuleSets.any { !it.isBlock }) emptyList() else extraDirectCidrs,
            extraDirectDomains = if (localJsonRuleSets.any { !it.isBlock }) emptyList() else extraDirectDomains,
            extraBlockCidrs = if (localJsonRuleSets.any { it.isBlock }) emptyList() else extraBlockCidrs,
            extraBlockDomains = if (localJsonRuleSets.any { it.isBlock }) emptyList() else extraBlockDomains,
            settings = settings,
            effectiveRoute = effectiveRoute,
            debugConnections = debugConnections,
            srsRuleSets = combinedRuleSets,
            clashApiPort = clashPort,
            clashApiSecret = clashSecret
        )
        // Persist a redacted copy without ephemeral Clash API port/secret so credentials remain in memory only
        val debugConfigJson = buildSingBoxConfig(
            socksHost = socksHost,
            socksPort = socksPort,
            auth = auth,
            profile = profile,
            extraDirectCidrs = if (localJsonRuleSets.any { !it.isBlock }) emptyList() else extraDirectCidrs,
            extraDirectDomains = if (localJsonRuleSets.any { !it.isBlock }) emptyList() else extraDirectDomains,
            extraBlockCidrs = if (localJsonRuleSets.any { it.isBlock }) emptyList() else extraBlockCidrs,
            extraBlockDomains = if (localJsonRuleSets.any { it.isBlock }) emptyList() else extraBlockDomains,
            settings = settings,
            effectiveRoute = effectiveRoute,
            debugConnections = debugConnections,
            srsRuleSets = combinedRuleSets
        )
        File(coreDir, "singbox_tun.json").writeText(debugConfigJson)
        val libboxBaseDir = File(coreDir, "libbox").apply { mkdirs() }

        LogRepository.d("SingBoxTun", "Checking & starting libbox gVisor TUN on fd=$tunFd -> $socksHost:$socksPort ($effectiveRoute, rulesets=${combinedRuleSets.size})")

        stopFuture.get()?.let { previousStop ->
            withTimeoutOrNull(STOP_TIMEOUT_MS) { previousStop.await() }
        }
        activeBridge.set(bridge)
        runCatching {
            withTimeout(START_TIMEOUT_MS) {
                if (stopRequested.get()) {
                    throw CancellationException("libbox start aborted by stop()")
                }
                runCatching {
                    bridge.checkConfig(libboxBaseDir, configJson)
                }.getOrElse { checkErr ->
                    val redactedCheck = InputValidators.redactSensitiveForLog(
                        checkErr.cause?.message ?: checkErr.message ?: "invalid sing-box config"
                    )
                    LogRepository.e("SingBoxTun", "libbox checkConfig rejected configuration: $redactedCheck")
                    throw TunEngineException("sing-box config check failed: $redactedCheck", checkErr)
                }

                if (stopRequested.get()) {
                    throw CancellationException("libbox start aborted before native start")
                }

                bridge.start(
                    context = context,
                    baseDir = libboxBaseDir,
                    tunFd = tunFd,
                    configJson = configJson,
                    protectFd = protectFd,
                    onFatalError = { rawMsg ->
                        val clean = InputValidators.redactSensitiveForLog(rawMsg)
                        val isStopCancel = stopRequested.get() && isExpectedCancelMessage(clean)
                        if (isStopCancel || isExpectedCancelMessage(clean)) {
                            LogRepository.d("SingBoxTun", "libbox notice: $clean")
                        } else {
                            LogRepository.e("SingBoxTun", "libbox fatal error: $clean")
                            fatalErrorListener?.invoke(clean)
                        }
                    }
                )
            }
        }.onSuccess {
            if (stopRequested.get()) {
                activeClashApiConfig = null
                val removedHere = activeBridge.compareAndSet(bridge, null)
                withContext(NonCancellable) {
                    if (removedHere) {
                        withTimeoutOrNull(STOP_TIMEOUT_MS) { runCatching { bridge.stop() } }
                    } else {
                        stopFuture.get()?.let { existing ->
                            withTimeoutOrNull(STOP_TIMEOUT_MS) { existing.await() }
                        }
                    }
                }
                throw CancellationException("libbox stopped immediately after startup")
            }
            activeClashApiConfig = if (clashPort != null && clashSecret != null) {
                ClashApiConfig(port = clashPort, secret = clashSecret)
            } else {
                null
            }
            LogRepository.i("SingBoxTun", "libbox gVisor TUN started successfully")
        }.onFailure { err ->
            activeClashApiConfig = null
            val removedHere = activeBridge.compareAndSet(bridge, null)
            withContext(NonCancellable) {
                if (removedHere) {
                    withTimeoutOrNull(STOP_TIMEOUT_MS) { runCatching { bridge.stop() } }
                } else {
                    stopFuture.get()?.let { existing ->
                        withTimeoutOrNull(STOP_TIMEOUT_MS) { existing.await() }
                    }
                }
            }
            if (err is CancellationException) throw err
            val clean = InputValidators.redactSensitiveForLog(err.cause?.message ?: err.message ?: "unknown error")
            if (stopRequested.get() && isExpectedCancelMessage(clean)) {
                LogRepository.d("SingBoxTun", "libbox interrupted during stop: $clean")
                throw CancellationException(clean, err)
            }
            LogRepository.e("SingBoxTun", "libbox failed to start: $clean")
            if (err is TunEngineException) throw err
            throw TunEngineException("libbox failed to start: $clean", err)
        }
        Unit
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        val deferred = startStopAsync() ?: return@withContext
        withContext(NonCancellable) {
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                deferred.await()
            }
        }
        LogRepository.i("SingBoxTun", "libbox TUN stopped")
    }

    companion object {
        private const val START_TIMEOUT_MS = 15_000L
        private const val STOP_TIMEOUT_MS = 2_000L
        private const val LIBBOX_CLASS = "io.nekohasekai.libbox.Libbox"
        private const val STUB_MARKER_CLASS = "io.nekohasekai.libbox.StubMarker"
        private const val TYPED_BRIDGE_CLASS = "app.novavpn.core.tun.TypedLibboxBridge"
        internal const val STUB_ONLY_REASON = "libbox is only the compile stub (libbox.aar not bundled)"

        internal val TCP_ONLY_ROUTES = setOf(
            RouteChain.PSIPHON_ONLY,
            RouteChain.AETHER_PSIPHON,
            RouteChain.TOR_ONLY,
            RouteChain.AETHER_TOR
        )

        private val json = Json { prettyPrint = true }

        @Volatile
        private var cachedLibboxAvailable: Boolean? = null

        @Volatile
        private var cachedLibboxVersion: String? = null

        @Volatile
        var lastAvailabilityError: String? = null
            private set

        internal fun resetAvailabilityCacheForTest() {
            cachedLibboxAvailable = null
            cachedLibboxVersion = null
            lastAvailabilityError = null
        }

        fun isAvailable(): Boolean {
            if (cachedLibboxAvailable == true) return true
            val present = isAvailable(SingBoxTunEngine::class.java.classLoader)
            cachedLibboxAvailable = present
            return present
        }

        internal fun isAvailable(classLoader: ClassLoader?): Boolean {
            var checking = LIBBOX_CLASS
            return try {
                Class.forName(LIBBOX_CLASS, false, classLoader)
                val isStub = try {
                    Class.forName(STUB_MARKER_CLASS, false, classLoader)
                    true
                } catch (_: ClassNotFoundException) {
                    false
                } catch (_: NoClassDefFoundError) {
                    false
                }
                if (isStub) {
                    lastAvailabilityError = STUB_ONLY_REASON
                    return false
                }
                checking = TYPED_BRIDGE_CLASS
                Class.forName(TYPED_BRIDGE_CLASS, false, classLoader)
                lastAvailabilityError = null
                true
            } catch (t: Throwable) {
                val detail = t.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                lastAvailabilityError = "$checking: ${t::class.java.simpleName}$detail"
                false
            }
        }

        fun libboxVersion(): String? {
            if (!isAvailable()) return null
            cachedLibboxVersion?.let { return it }
            val ver = runCatching {
                createDefaultBridge()?.version()
                    ?: Class.forName(LIBBOX_CLASS).getMethod("version").invoke(null) as? String
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (ver != null) {
                cachedLibboxVersion = ver
            }
            return ver
        }

        private fun createDefaultBridge(): LibboxBridge? {
            if (!isAvailable()) return null
            return try {
                Class.forName(LIBBOX_CLASS)
                val clazz = Class.forName(TYPED_BRIDGE_CLASS)
                clazz.getDeclaredConstructor().newInstance() as? LibboxBridge
            } catch (_: ClassNotFoundException) {
                null
            } catch (_: NoClassDefFoundError) {
                null
            } catch (_: LinkageError) {
                null
            }
        }

        internal fun isExpectedCancelMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            return message.contains("operation was canceled", ignoreCase = true) ||
                message.contains("context canceled", ignoreCase = true)
        }

        data class SingBoxSrsRuleSet(
            val tag: String,
            val path: String,
            val isBlock: Boolean,
            val format: String = "binary"
        )

        internal fun writeLocalJsonRuleSetFiles(
            coreDir: File,
            profile: VpnProfile,
            extraDirectCidrs: List<String>,
            extraDirectDomains: List<String>,
            extraBlockCidrs: List<String>,
            extraBlockDomains: List<String>,
            settings: AppSettings,
            effectiveRoute: RouteChain
        ): List<SingBoxSrsRuleSet> {
            val result = mutableListOf<SingBoxSrsRuleSet>()
            val excluded = settings.excludedGeoRules
            val skipGeoDirect = GeoRulePolicy.shouldSkipGeoDirectForChain(effectiveRoute, settings)
            val disableGeoDirect = settings.disableAllGeoDirectRules

            val filteredBlockCidrs = extraBlockCidrs.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }.distinct()
            val filteredBlockDomains = extraBlockDomains.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }.distinct()
            if (filteredBlockCidrs.isNotEmpty() || filteredBlockDomains.isNotEmpty()) {
                val blockFile = File(coreDir, "nova_geo_block.json")
                blockFile.writeText(buildLocalRuleSetJson(filteredBlockCidrs, filteredBlockDomains))
                result += SingBoxSrsRuleSet(
                    tag = "geo-json-block",
                    path = blockFile.absolutePath,
                    isBlock = true,
                    format = "source"
                )
            }

            if (!skipGeoDirect && !disableGeoDirect) {
                val filteredDirectCidrs = extraDirectCidrs.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }.distinct()
                val filteredDirectDomains = extraDirectDomains.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }.distinct()
                if (filteredDirectCidrs.isNotEmpty() || filteredDirectDomains.isNotEmpty()) {
                    val directFile = File(coreDir, "nova_geo_direct.json")
                    directFile.writeText(buildLocalRuleSetJson(filteredDirectCidrs, filteredDirectDomains))
                    result += SingBoxSrsRuleSet(
                        tag = "geo-json-direct",
                        path = directFile.absolutePath,
                        isBlock = false,
                        format = "source"
                    )
                }
            }
            return result
        }

        internal fun buildLocalRuleSetJson(
            cidrs: List<String>,
            domainEntries: List<String>
        ): String {
            val domains = domainEntries.filterNot { it.startsWith("*.") }.map { it.trim().lowercase() }.distinct()
            val suffixes = domainEntries.filter { it.startsWith("*.") }.map { it.removePrefix("*.").trim().lowercase() }.distinct()
            val cleanCidrs = cidrs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val ruleObj = buildJsonObject {
                if (domains.isNotEmpty()) put("domain", JsonArray(domains.map(::JsonPrimitive)))
                if (suffixes.isNotEmpty()) put("domain_suffix", JsonArray(suffixes.map(::JsonPrimitive)))
                if (cleanCidrs.isNotEmpty()) put("ip_cidr", JsonArray(cleanCidrs.map(::JsonPrimitive)))
            }
            val root = buildJsonObject {
                put("version", 2)
                put("rules", buildJsonArray { add(ruleObj) })
            }
            return json.encodeToString(root)
        }

        internal fun discoverLocalSrsRuleSets(
            context: Context,
            settings: AppSettings
        ): List<SingBoxSrsRuleSet> {
            val geoDir = File(context.filesDir, "geo_resources")
            if (!geoDir.isDirectory) return emptyList()
            val srsFiles = geoDir.listFiles { file ->
                file.isFile && file.extension.equals("srs", ignoreCase = true) && file.length() > 3L
            }?.sortedBy { it.name.lowercase() }.orEmpty()
            return srsFiles.mapNotNull { file ->
                val lower = file.name.lowercase()
                if (GeoRulePolicy.isRuleExcluded(lower, settings.excludedGeoRules)) return@mapNotNull null
                val isBlock = lower.contains("ads") ||
                    lower.contains("malware") ||
                    lower.contains("phishing") ||
                    lower.contains("cryptominer") ||
                    lower.contains("nsfw") ||
                    lower.contains("security") ||
                    lower.contains("block")
                val safeTag = "srs-" + lower.removeSuffix(".srs")
                    .replace(Regex("[^a-z0-9_-]"), "-")
                    .trim('-')
                    .ifBlank { file.nameWithoutExtension.hashCode().toString() }
                SingBoxSrsRuleSet(
                    tag = safeTag,
                    path = file.absolutePath,
                    isBlock = isBlock
                )
            }
        }

        /**
         * Builds a sing-box 1.12.x JSON configuration aligned with 8VPN's proven TUN setup:
         * - TUN inbound: `198.18.0.1/32` (+ `fc00::1/128` only when IPv6 captured), `gvisor`, `auto_route: true`
         * - Route rules in order: `sniff` -> `hijack-dns` -> QUIC (`udp/443`) reject -> full UDP reject on TCP-only chains -> IPv6 leak policy -> block/direct rules (+ local `.srs` rule_set)
         * - DNS: single server `"remote"` of `type: "tcp"` with `detour: "proxy"` (no ISP `"local"` resolver)
         * - `proxy` SOCKS5 outbound: `network: "tcp"` for TCP-only chains (Psiphon / Tor), full TCP+UDP for Aether/Smart Auto
         */
        internal fun allocateFreeLoopbackPort(): Int =
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        internal fun generateClashApiSecret(): String {
            val bytes = ByteArray(18)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        internal fun mergeExperimentalWithClashApi(
            existingExperimental: JsonObject?,
            clashApiPort: Int,
            clashApiSecret: String
        ): JsonObject {
            val existingClash = existingExperimental?.get("clash_api") as? JsonObject
            val mergedClash = buildJsonObject {
                existingClash?.forEach { (k, v) ->
                    if (k != "external_controller" && k != "secret") put(k, v)
                }
                put("external_controller", "127.0.0.1:$clashApiPort")
                put("secret", clashApiSecret)
            }
            return buildJsonObject {
                existingExperimental?.forEach { (k, v) ->
                    if (k != "clash_api") put(k, v)
                }
                put("clash_api", mergedClash)
            }
        }

        fun buildSingBoxConfig(
            socksHost: String,
            socksPort: Int,
            auth: SessionProxyAuth?,
            profile: VpnProfile,
            extraDirectCidrs: List<String> = emptyList(),
            extraDirectDomains: List<String> = emptyList(),
            extraBlockCidrs: List<String> = emptyList(),
            extraBlockDomains: List<String> = emptyList(),
            settings: AppSettings = AppSettings(),
            effectiveRoute: RouteChain = profile.routeChain,
            debugConnections: Boolean = false,
            srsRuleSets: List<SingBoxSrsRuleSet> = emptyList(),
            clashApiPort: Int? = null,
            clashApiSecret: String? = null
        ): String {
            val isTcpOnlyChain = effectiveRoute in TCP_ONLY_ROUTES
            val remoteDnsServer = buildRemoteDnsServer(profile, effectiveRoute)
            val excluded = settings.excludedGeoRules
            val skipGeoDirect = GeoRulePolicy.shouldSkipGeoDirectForChain(effectiveRoute, settings)
            val disableGeoDirect = settings.disableAllGeoDirectRules

            val blockRules = RoutingRuleParser.parse(profile.blockRules).validRules
                .filterNot { GeoRulePolicy.isRuleExcluded(it.rawLine, excluded) }
            val filteredExtraBlockCidrs = extraBlockCidrs.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }
            val filteredExtraBlockDomains = extraBlockDomains.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }

            val directRules: List<ParsedRoutingRule>
            val filteredExtraDirectCidrs: List<String>
            val filteredExtraDirectDomains: List<String>
            if (skipGeoDirect) {
                directRules = RoutingRuleParser.parse(GeoRulePolicy.BUILTIN_SAFE_DIRECT_RULES.joinToString("\n")).validRules
                    .filterNot { GeoRulePolicy.isRuleExcluded(it.rawLine, excluded) }
                filteredExtraDirectCidrs = emptyList()
                filteredExtraDirectDomains = emptyList()
            } else if (disableGeoDirect) {
                directRules = RoutingRuleParser.parse(profile.directRules).validRules
                    .filterNot { GeoRulePolicy.isRuleExcluded(it.rawLine, excluded) }
                filteredExtraDirectCidrs = emptyList()
                filteredExtraDirectDomains = emptyList()
            } else {
                directRules = RoutingRuleParser.parse(profile.directRules).validRules
                    .filterNot { GeoRulePolicy.isRuleExcluded(it.rawLine, excluded) }
                filteredExtraDirectCidrs = extraDirectCidrs.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }
                filteredExtraDirectDomains = extraDirectDomains.filterNot { GeoRulePolicy.isRuleExcluded(it, excluded) }
            }

            val routeRules = buildJsonArray {
                // Sniff TLS SNI / HTTP Host even when apps use their own DoH or Private DNS
                add(buildJsonObject { put("action", "sniff") })
                add(buildJsonObject {
                    put("protocol", "dns")
                    put("action", "hijack-dns")
                })
                // Reject QUIC (UDP 443) on every route so HTTP/3 falls back to TCP immediately
                add(buildJsonObject {
                    put("network", "udp")
                    put("port", 443)
                    put("action", "reject")
                    put("method", "default")
                })
                // TCP-only chains (Psiphon / Tor) do not relay general UDP, DoT :853, or synthetic DNS CIDRs; reject fast
                if (isTcpOnlyChain) {
                    add(buildJsonObject {
                        put("network", "udp")
                        put("action", "reject")
                        put("method", "default")
                    })
                    add(buildJsonObject {
                        put("port", 853)
                        put("action", "reject")
                        put("method", "default")
                    })
                    add(buildJsonObject {
                        put("ip_cidr", buildJsonArray {
                            add("198.18.0.0/15")
                            add("100.64.0.0/10")
                        })
                        put("action", "reject")
                        put("method", "default")
                    })
                }
                // Capture & reject ::/0 only when ipv6Enabled == false AND opt-in blockIpv6Leak is enabled
                if (TunIpv6Policy.shouldDropIpv6InEngine(profile.ipv6Enabled, settings.blockIpv6Leak)) {
                    add(buildJsonObject {
                        put("ip_cidr", buildJsonArray { add("::/0") })
                        put("action", "reject")
                        put("method", "default")
                    })
                }

                // Reject Iran ISP DNS-hijack block-page IPs BEFORE direct rules so 10.0.0.0/8 never routes them direct
                add(buildJsonObject {
                    put("ip_cidr", buildJsonArray {
                        GeoRulePolicy.IRAN_ISP_BLOCK_PAGE_IPS.forEach { ip -> add("$ip/32") }
                    })
                    put("action", "reject")
                    put("method", "default")
                })

                val activeSrs = srsRuleSets.filter { spec ->
                    if (spec.isBlock) true else (!skipGeoDirect && !disableGeoDirect)
                }.distinctBy { it.tag }

                val blockSrsTags = activeSrs.filter { it.isBlock }.map { it.tag }
                if (blockSrsTags.isNotEmpty()) {
                    add(buildJsonObject {
                        put("rule_set", buildJsonArray { blockSrsTags.forEach(::add) })
                        put("action", "reject")
                        put("method", "default")
                    })
                }

                if (blockRules.isNotEmpty() || filteredExtraBlockCidrs.isNotEmpty() || filteredExtraBlockDomains.isNotEmpty()) {
                    addRuleGroup(
                        rules = blockRules,
                        extraCidrs = filteredExtraBlockCidrs,
                        extraDomainEntries = filteredExtraBlockDomains,
                        action = "reject",
                        outbound = null
                    )
                }

                val directSrsTags = activeSrs.filterNot { it.isBlock }.map { it.tag }
                if (directSrsTags.isNotEmpty()) {
                    add(buildJsonObject {
                        put("rule_set", buildJsonArray { directSrsTags.forEach(::add) })
                        put("action", "route")
                        put("outbound", "direct")
                    })
                }

                if (directRules.isNotEmpty() || filteredExtraDirectCidrs.isNotEmpty() || filteredExtraDirectDomains.isNotEmpty()) {
                    addRuleGroup(
                        rules = directRules,
                        extraCidrs = filteredExtraDirectCidrs,
                        extraDomainEntries = filteredExtraDirectDomains,
                        action = "route",
                        outbound = "direct"
                    )
                }
            }

            val root = buildJsonObject {
                put("log", buildJsonObject { put("level", if (debugConnections) "info" else "warn") })
                put("dns", buildJsonObject {
                    put("servers", buildJsonArray {
                        add(remoteDnsServer)
                    })
                    put("final", "remote")
                    put("strategy", if (profile.ipv6Enabled) "prefer_ipv4" else "ipv4_only")
                })
                put("inbounds", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "tun")
                        put("tag", "tun-in")
                        put("interface_name", "tun0")
                        put("address", buildJsonArray {
                            add("198.18.0.1/32")
                            if (TunIpv6Policy.shouldConfigureTunIpv6Capture(profile.ipv6Enabled, settings.blockIpv6Leak, TunEngineType.SING_BOX_LIBBOX)) {
                                add(TunIpv6Policy.TUN_IPV6_CIDR)
                            }
                        })
                        put("mtu", profile.mtu)
                        put("stack", "gvisor")
                        put("auto_route", true)
                        put("strict_route", false)
                    })
                })
                put("outbounds", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "socks")
                        put("tag", "proxy")
                        put("server", socksHost)
                        put("server_port", socksPort)
                        put("version", "5")
                        if (isTcpOnlyChain) {
                            put("network", "tcp")
                        }
                        if (auth != null && auth.username.isNotBlank() && auth.password.isNotBlank()) {
                            put("username", auth.username)
                            put("password", auth.password)
                        }
                    })
                    add(buildJsonObject {
                        put("type", "direct")
                        put("tag", "direct")
                    })
                })
                val routeSrs = srsRuleSets.filter { spec ->
                    if (spec.isBlock) true else (!skipGeoDirect && !disableGeoDirect)
                }.distinctBy { it.tag }
                put("route", buildJsonObject {
                    if (routeSrs.isNotEmpty()) {
                        put("rule_set", buildJsonArray {
                            routeSrs.forEach { spec ->
                                add(buildJsonObject {
                                    put("type", "local")
                                    put("tag", spec.tag)
                                    put("format", spec.format)
                                    put("path", spec.path)
                                })
                            }
                        })
                    }
                    put("rules", routeRules)
                    put("final", "proxy")
                    put("auto_detect_interface", false)
                })
                if (clashApiPort != null && clashApiPort in 1..65535 && !clashApiSecret.isNullOrBlank()) {
                    put(
                        "experimental",
                        mergeExperimentalWithClashApi(
                            existingExperimental = null,
                            clashApiPort = clashApiPort,
                            clashApiSecret = clashApiSecret
                        )
                    )
                }
            }
            return json.encodeToString(root)
        }

        private fun buildRemoteDnsServer(profile: VpnProfile, @Suppress("UNUSED_PARAMETER") effectiveRoute: RouteChain): JsonObject {
            val (host, port) = resolveTunnelTcpDnsTarget(profile)
            return buildJsonObject {
                put("tag", "remote")
                put("type", "tcp")
                put("server", host)
                put("server_port", port)
                put("detour", "proxy")
            }
        }

        private fun resolveTunnelTcpDnsTarget(profile: VpnProfile): Pair<String, Int> {
            val primary = profile.customDnsPrimary.trim()
            val secondary = profile.customDnsSecondary.trim()
            if (profile.dnsMode == DnsMode.PLAIN && primary.isNotBlank()) {
                val hostPart = primary.removePrefix("https://").removePrefix("http://").removePrefix("tls://")
                    .substringBefore('/')
                val host = hostPart.substringBefore(':').ifBlank { "1.1.1.1" }
                val port = hostPart.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: 53
                if (isLiteralIp(host)) return host to port
            }
            if (secondary.isNotBlank()) {
                val host = secondary.substringBefore(':').ifBlank { "1.1.1.1" }
                val port = secondary.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: 53
                if (isLiteralIp(host)) return host to port
            }
            if (primary.isNotBlank() && !primary.contains("://")) {
                val host = primary.substringBefore(':').trim()
                val port = primary.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: 53
                if (isLiteralIp(host)) return host to port
            }
            return "1.1.1.1" to 53
        }

        private fun isLiteralIp(candidate: String): Boolean {
            if (candidate.isBlank()) return false
            val parts = candidate.split('.')
            if (parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) {
                return true
            }
            return candidate.contains(':') && candidate.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' }
        }

        private fun kotlinx.serialization.json.JsonArrayBuilder.addRuleGroup(
            rules: List<ParsedRoutingRule>,
            extraCidrs: List<String> = emptyList(),
            extraDomainEntries: List<String> = emptyList(),
            action: String,
            outbound: String?
        ) {
            val domains = (rules.filter { it.kind == RuleKind.DOMAIN }.map { it.value } +
                extraDomainEntries.filterNot { it.startsWith("*.") }.map { it.trim().lowercase() })
                .distinct()
                .map(::JsonPrimitive)
            val suffixes = (rules.filter { it.kind == RuleKind.DOMAIN_SUFFIX }.map { it.value } +
                extraDomainEntries.filter { it.startsWith("*.") }.map { it.removePrefix("*.").trim().lowercase() })
                .distinct()
                .map(::JsonPrimitive)
            val cidrs = (rules.filter { it.kind == RuleKind.IP_CIDR }.map { it.value } +
                extraCidrs.map { it.trim() })
                .filter { it.isNotEmpty() }
                .distinct()
                .map(::JsonPrimitive)
            val ports = rules.filter { it.kind == RuleKind.PORT }.mapNotNull { it.value.toIntOrNull()?.let(::JsonPrimitive) }

            if (domains.isNotEmpty() || suffixes.isNotEmpty()) {
                add(buildJsonObject {
                    if (domains.isNotEmpty()) put("domain", JsonArray(domains))
                    if (suffixes.isNotEmpty()) put("domain_suffix", JsonArray(suffixes))
                    put("action", action)
                    if (outbound != null) put("outbound", outbound)
                    if (action == "reject") put("method", "default")
                })
            }
            if (cidrs.isNotEmpty()) {
                add(buildJsonObject {
                    put("ip_cidr", JsonArray(cidrs))
                    put("action", action)
                    if (outbound != null) put("outbound", outbound)
                    if (action == "reject") put("method", "default")
                })
            }
            if (ports.isNotEmpty()) {
                add(buildJsonObject {
                    put("port", JsonArray(ports))
                    put("action", action)
                    if (outbound != null) put("outbound", outbound)
                    if (action == "reject") put("method", "default")
                })
            }
        }
    }
}

// Adapted from armanlife/arman-vpn-client (GPL-3.0), app/android/app/src/main/kotlin/com/arman/firefoxvpn/Tun2Socks.kt
/**
 * TUN engine backed by hev-socks5-tunnel JNI (`hev.htproxy.TProxyService`).
 * Supports both Nova's generated YAML mode (for non-Firefox routes) and external core-owned YAML
 * mode (`startExternal`, matching Arman's `Tun2Socks.kt` lifecycle where the library borrows [tunFd]
 * and this class closes [ownedTun] on stop or start failure).
 */
class HevSocks5TunEngine(
    private val context: Context,
    private val enableUdp: Boolean = true
) : TunEngine {
    override val type: TunEngineType = TunEngineType.HEV_SOCKS5_TUNNEL

    private val lock = Any()

    @Volatile
    private var usingJni = false

    @Volatile
    private var lastConfPath: String? = null

    @Volatile
    private var ownedTun: ParcelFileDescriptor? = null

    @Volatile
    private var cachedClass: Class<*>? = null

    private fun resolveClass(): Class<*> =
        cachedClass ?: Class.forName(HevCoreAdapter.JNI_CLASS_NAME).also { cachedClass = it }

    override suspend fun start(
        tunFd: Int,
        socksHost: String,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        extraDirectCidrs: List<String>,
        extraDirectDomains: List<String>,
        extraBlockCidrs: List<String>,
        extraBlockDomains: List<String>,
        settings: AppSettings,
        effectiveRoute: RouteChain,
        debugConnections: Boolean,
        protectFd: (Int) -> Boolean
    ) = withContext(Dispatchers.IO) {
        val confFile = File(context.filesDir, "nova_core/hev_socks5.yml").apply {
            parentFile?.mkdirs()
            writeText(buildHevYaml(socksHost, socksPort, auth, profile, debugConnections, enableUdp))
        }
        startWithConfigPath(confFile.absolutePath, tunFd, tunOwner = null)
    }

    /**
     * Starts hev-socks5-tunnel using an external YAML written by `fxcore` (`tun2socks.yml`),
     * taking ownership of [tun] so it is closed on [stop] or if start fails (matching `Tun2Socks.kt`).
     */
    suspend fun startExternal(configPath: String, tun: ParcelFileDescriptor) = withContext(Dispatchers.IO) {
        if (configPath.isBlank()) {
            runCatching { tun.close() }
            throw TunEngineException("External hev-socks5-tunnel config path is blank")
        }
        startWithConfigPath(configPath, tun.fd, tunOwner = tun)
    }

    private fun startWithConfigPath(
        configPath: String,
        tunFd: Int,
        tunOwner: ParcelFileDescriptor?
    ) {
        synchronized(lock) {
            // Stop any prior run before starting a new one (never two TUN owners).
            stopLocked()
            val clazz = try {
                resolveClass()
            } catch (e: ClassNotFoundException) {
                runCatching { tunOwner?.close() }
                throw TunEngineException("hev-socks5-tunnel JNI wrapper (${HevCoreAdapter.JNI_CLASS_NAME}) is not bundled", e)
            }
            lastConfPath = configPath
            ownedTun = tunOwner
            try {
                val startMethod = clazz.getMethod("TProxyStartService", String::class.java, Int::class.javaPrimitiveType)
                val result = startMethod.invoke(null, configPath, tunFd)
                if (result is Boolean && !result) {
                    stopLocked()
                    throw TunEngineException("hev-socks5-tunnel TProxyStartService returned false")
                }
                usingJni = true
                LogRepository.i(
                    if (tunOwner != null) "FirefoxTun" else "HevTun",
                    "hev-socks5-tunnel started via JNI (fd=$tunFd, external=${tunOwner != null}, udp=$enableUdp)"
                )
            } catch (e: TunEngineException) {
                stopLocked()
                throw e
            } catch (e: Throwable) {
                stopLocked()
                throw TunEngineException("hev-socks5-tunnel JNI start failed: ${e.cause?.message ?: e.message}", e)
            }
        }
    }

    private fun stopLocked() {
        val hadJni = usingJni
        val tun = ownedTun
        usingJni = false
        ownedTun = null
        if (hadJni || tun != null) {
            runCatching {
                val clazz = resolveClass()
                clazz.getMethod("TProxyStopService").invoke(null)
            }
        }
        runCatching { tun?.close() }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (!usingJni && ownedTun == null) return@withContext
            stopLocked()
        }
        LogRepository.i("HevTun", "hev-socks5-tunnel stopped")
    }

    /** True when the tunnel was started and `TProxyIsRunning()` reports false without [stop]. */
    fun ended(): Boolean = synchronized(lock) {
        if (!usingJni) return@synchronized false
        val running = runCatching {
            val clazz = resolveClass()
            clazz.getMethod("TProxyIsRunning").invoke(null) as? Boolean
        }.getOrNull() ?: return@synchronized false
        !running
    }

    fun ownsTunFd(): Boolean = synchronized(lock) { ownedTun != null }

    fun getStats(): LongArray? {
        if (!usingJni) return null
        return runCatching {
            val clazz = resolveClass()
            clazz.getMethod("TProxyGetStats").invoke(null) as? LongArray
        }.getOrNull()
    }

    suspend fun recycle(tunFd: Int): Boolean = withContext(Dispatchers.IO) {
        val confPath = lastConfPath ?: return@withContext false
        if (!usingJni || tunFd < 0) return@withContext false
        val clazz = runCatching { resolveClass() }.getOrNull() ?: return@withContext false

        runCatching { clazz.getMethod("TProxyStopService").invoke(null) }
        kotlinx.coroutines.delay(300L)
        val ok = runCatching {
            val startMethod = clazz.getMethod("TProxyStartService", String::class.java, Int::class.javaPrimitiveType)
            val res = startMethod.invoke(null, confPath, tunFd)
            if (res is Boolean) res else true
        }.getOrDefault(false)
        usingJni = ok
        LogRepository.i("HevTun", if (ok) "hev-socks5-tunnel hot-recycled on fd=$tunFd" else "hev-socks5-tunnel recycle failed")
        ok
    }

    companion object {
        fun buildHevYaml(
            socksHost: String,
            socksPort: Int,
            auth: SessionProxyAuth?,
            profile: VpnProfile,
            debugConnections: Boolean = false,
            enableUdp: Boolean = true
        ): String = buildString {
            val isSlowRoute = profile.routeChain != RouteChain.AETHER &&
                profile.routeChain != RouteChain.SMART_AUTO
            appendLine("tunnel:")
            appendLine("  mtu: ${profile.mtu}")
            appendLine("  ipv4: 198.18.0.1")
            // Omit tunnel.ipv6 when ipv6Enabled == false (matching TUN interface).
            if (profile.ipv6Enabled) {
                appendLine("  ipv6: '${TunIpv6Policy.TUN_IPV6_ADDRESS}'")
            }
            appendLine("socks5:")
            appendLine("  port: $socksPort")
            appendLine("  address: $socksHost")
            if (auth != null && auth.username.isNotBlank() && auth.password.isNotBlank()) {
                appendLine("  username: '${auth.username}'")
                appendLine("  password: '${auth.password}'")
            }
            // Per hev-socks5-tunnel conf/main.yml, omitting `socks5.udp` defaults to UDP-in-TCP (SOCKS5
            // command 0x05), which Psiphon/Tor/Aether reject ("command was 0x05, not 0x01 or 0x03").
            // Keep `udp: 'udp'` (standard RFC 1928 UDP ASSOCIATE) for every route unless the user
            // explicitly picked `HEV_SOCKS5_TCP_ONLY` (`enableUdp = false`).
            if (enableUdp) {
                appendLine("  udp: 'udp'")
            }
            appendLine("mapdns:")
            appendLine("  address: 198.18.0.2")
            appendLine("  port: 53")
            // RFC 6598 CGNAT range avoids Class-E (240/4) rejection in Android/OkHttp/Chromium stacks
            appendLine("  network: 100.64.0.0")
            appendLine("  netmask: 255.192.0.0")
            appendLine("  cache-size: 10000")
            appendLine("misc:")
            appendLine("  task-stack-size: ${profile.tcpBufferKb * 1024}")
            appendLine("  tcp-buffer-size: ${profile.tcpBufferKb * 1024}")
            appendLine("  connect-timeout: ${if (isSlowRoute) 30000 else 15000}")
            appendLine("  read-write-timeout: 60000")
            appendLine("  tcp-read-write-timeout: 300000")
            appendLine("  udp-read-write-timeout: 60000")
            appendLine("  max-session-count: ${if (isSlowRoute) 1024 else 0}")
            appendLine("  log-level: ${if (debugConnections) "info" else "warn"}")
        }
    }
}

data class TunStartDetails(
    val engineType: TunEngineType,
    val startDurationMs: Long,
    val fellBackFromSingBox: Boolean,
    val fallbackReason: String?,
    val fellBackFromHev: Boolean = false
)

/**
 * Watchdog that listens for fatal sing-box failures or mid-session stalls and triggers
 * automatic fallback to `hev-socks5-tunnel` without looping (`watchDurationMs <= 0L` monitors continuously).
 */
class SingBoxWatchdog(
    private val watchDurationMs: Long = DEFAULT_WATCH_DURATION_MS
) {
    private val fallbackTriggered = AtomicBoolean(false)

    @Volatile
    private var watchJob: Job? = null

    @Volatile
    private var errorSignal: CompletableDeferred<String>? = null

    fun resetForConnect() {
        cancel()
        fallbackTriggered.set(false)
    }

    fun hasAttemptedFallback(): Boolean = fallbackTriggered.get()

    fun reportFailure(reason: String) {
        val clean = InputValidators.redactSensitiveForLog(reason.ifBlank { "libbox fatal error" })
        errorSignal?.complete(clean)
    }

    fun start(
        scope: CoroutineScope,
        onFallbackRequired: suspend (String) -> Unit
    ) {
        watchJob?.cancel()
        if (fallbackTriggered.get()) return
        val signal = CompletableDeferred<String>()
        errorSignal = signal
        watchJob = scope.launch {
            val failureReason = if (watchDurationMs > 0L) {
                withTimeoutOrNull(watchDurationMs) { signal.await() }
            } else {
                signal.await()
            } ?: return@launch
            if (fallbackTriggered.compareAndSet(false, true)) {
                onFallbackRequired(failureReason)
            }
        }
    }

    fun markFallbackAlreadyHandled() {
        fallbackTriggered.set(true)
        watchJob?.cancel()
        watchJob = null
    }

    fun cancel() {
        watchJob?.cancel()
        watchJob = null
        errorSignal = null
    }

    companion object {
        const val DEFAULT_WATCH_DURATION_MS = 0L
    }
}

class TunEngineManager(
    private val context: Context,
    private val singBox: TunEngine = SingBoxTunEngine(context),
    private val hev: TunEngine = HevSocks5TunEngine(context, enableUdp = true),
    private val singBoxAvailabilityProvider: () -> Boolean = { SingBoxTunEngine.isAvailable() },
    private val hevTcp: TunEngine = HevSocks5TunEngine(context, enableUdp = false)
) {
    @Volatile
    private var activeEngine: TunEngine? = null

    @Volatile
    var lastStartDetails: TunStartDetails? = null
        private set

    @Volatile
    var lastEngineError: String? = null
        private set

    val activeEngineType: TunEngineType
        get() = activeEngine?.type ?: TunEngineType.NONE

    fun isRunning(): Boolean {
        val current = activeEngine ?: return false
        return if (current is SingBoxTunEngine) current.isRunning() else true
    }

    fun markIntentionalStop() {
        (singBox as? SingBoxTunEngine)?.markIntentionalStop()
    }

    fun forceAbort() {
        (singBox as? SingBoxTunEngine)?.forceAbort()
    }

    fun setSingBoxFatalErrorListener(listener: ((String) -> Unit)?) {
        (singBox as? SingBoxTunEngine)?.setFatalErrorListener(listener)
    }

    fun getSingBoxClashApiConfig(): SingBoxTunEngine.ClashApiConfig? =
        (activeEngine as? SingBoxTunEngine)?.getClashApiConfig()

    fun getHevStats(): LongArray? = (activeEngine as? HevSocks5TunEngine)?.getStats()

    fun isHevEnded(): Boolean = (activeEngine as? HevSocks5TunEngine)?.ended() == true

    fun doesActiveHevOwnTunFd(): Boolean = (activeEngine as? HevSocks5TunEngine)?.ownsTunFd() == true

    /**
     * Starts `hev-socks5-tunnel` directly from an external core-generated YAML (`fxcore`'s `tun2socks.yml`),
     * bypassing sing-box and Nova's generated YAML. [hev] takes ownership of [tunInterface].
     */
    suspend fun startExternalHev(
        configPath: String,
        tunInterface: ParcelFileDescriptor
    ): Result<TunEngineType> {
        stopTun()
        val startElapsed = SystemClock.elapsedRealtime()
        val hevEngine = hev as? HevSocks5TunEngine
            ?: run {
                runCatching { tunInterface.close() }
                return Result.failure(TunEngineException("HevSocks5TunEngine unavailable"))
            }
        return try {
            hevEngine.startExternal(configPath = configPath, tun = tunInterface)
            activeEngine = hevEngine
            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
            lastStartDetails = TunStartDetails(
                engineType = TunEngineType.HEV_SOCKS5_TUNNEL,
                startDurationMs = elapsedMs,
                fellBackFromSingBox = false,
                fallbackReason = null
            )
            recordEngineError(null)
            LogRepository.i("FirefoxTun", "External hev-socks5-tunnel started in ${elapsedMs}ms")
            Result.success(TunEngineType.HEV_SOCKS5_TUNNEL)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            val clean = InputValidators.redactSensitiveForLog(e.message ?: "External hev start failed")
            recordEngineError(clean)
            LogRepository.w("FirefoxTun", "External hev start failed: $clean")
            Result.failure(e)
        }
    }

    suspend fun recycleHevIfActive(tunFd: Int): Boolean {
        return (activeEngine as? HevSocks5TunEngine)?.recycle(tunFd) ?: false
    }

    suspend fun startTun(
        tunInterface: ParcelFileDescriptor,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        preference: TunEnginePreference,
        extraDirectCidrs: List<String> = emptyList(),
        extraDirectDomains: List<String> = emptyList(),
        extraBlockCidrs: List<String> = emptyList(),
        extraBlockDomains: List<String> = emptyList(),
        settings: AppSettings = AppSettings(),
        effectiveRoute: RouteChain = profile.routeChain,
        debugConnections: Boolean = false,
        protectFd: (Int) -> Boolean
    ): Result<TunEngineType> = startTunWithFd(
        tunFd = tunInterface.fd,
        socksPort = socksPort,
        auth = auth,
        profile = profile,
        preference = preference,
        extraDirectCidrs = extraDirectCidrs,
        extraDirectDomains = extraDirectDomains,
        extraBlockCidrs = extraBlockCidrs,
        extraBlockDomains = extraBlockDomains,
        settings = settings,
        effectiveRoute = effectiveRoute,
        debugConnections = debugConnections,
        protectFd = protectFd
    )

    suspend fun startTunWithFd(
        tunFd: Int,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        preference: TunEnginePreference,
        extraDirectCidrs: List<String> = emptyList(),
        extraDirectDomains: List<String> = emptyList(),
        extraBlockCidrs: List<String> = emptyList(),
        extraBlockDomains: List<String> = emptyList(),
        settings: AppSettings = AppSettings(),
        effectiveRoute: RouteChain = profile.routeChain,
        debugConnections: Boolean = false,
        protectFd: (Int) -> Boolean
    ): Result<TunEngineType> {
        stopTun()
        val startElapsed = SystemClock.elapsedRealtime()
        val singBoxAvailable = singBoxAvailabilityProvider()
        val missingLibboxFallback = preference == TunEnginePreference.SINGBOX_ONLY && !singBoxAvailable
        if (missingLibboxFallback) {
            val detail = SingBoxTunEngine.lastAvailabilityError?.let { " ($it)" } ?: ""
            val msg = "sing-box requested but libbox is not available$detail"
            recordEngineError(msg)
            LogRepository.w("TunManager", "$msg; falling back to hev-socks5-tunnel")
        }

        val fallbackHev = if (preference == TunEnginePreference.HEV_SOCKS5_TCP_ONLY) hevTcp else hev
        val enginesToTry: List<TunEngine> = resolveEngineTypes(preference, singBoxAvailable).map { type ->
            when (type) {
                TunEngineType.SING_BOX_LIBBOX -> singBox
                TunEngineType.HEV_SOCKS5_TUNNEL, TunEngineType.NONE -> fallbackHev
            }
        }

        var lastError: Throwable? = null
        for ((index, engine) in enginesToTry.withIndex()) {
            try {
                engine.start(
                    tunFd = tunFd,
                    socksHost = "127.0.0.1",
                    socksPort = socksPort,
                    auth = auth,
                    profile = profile,
                    extraDirectCidrs = extraDirectCidrs,
                    extraDirectDomains = extraDirectDomains,
                    extraBlockCidrs = extraBlockCidrs,
                    extraBlockDomains = extraBlockDomains,
                    settings = settings,
                    effectiveRoute = effectiveRoute,
                    debugConnections = debugConnections,
                    protectFd = protectFd
                )
                activeEngine = engine
                val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                val primaryEngineType = enginesToTry.firstOrNull()?.type
                val fellBackFromSingBox = (index > 0 && primaryEngineType == TunEngineType.SING_BOX_LIBBOX) || missingLibboxFallback
                val fellBackFromHev = index > 0 && primaryEngineType == TunEngineType.HEV_SOCKS5_TUNNEL
                val fallbackReason = when {
                    index > 0 -> InputValidators.redactSensitiveForLog(lastError?.message ?: "${(primaryEngineType ?: TunEngineType.HEV_SOCKS5_TUNNEL).shortTag()} start failed")
                    missingLibboxFallback -> "libbox.aar not bundled"
                    else -> null
                }
                if (!fellBackFromSingBox && !fellBackFromHev) {
                    recordEngineError(null)
                }
                lastStartDetails = TunStartDetails(
                    engineType = engine.type,
                    startDurationMs = elapsedMs,
                    fellBackFromSingBox = fellBackFromSingBox,
                    fallbackReason = fallbackReason,
                    fellBackFromHev = fellBackFromHev
                )
                if (fellBackFromSingBox) {
                    LogRepository.w("TunManager", "sing-box failed ($fallbackReason); fell back to ${engine.type}")
                } else if (fellBackFromHev) {
                    LogRepository.w("TunManager", "hev-socks5-tunnel failed ($fallbackReason); fell back to ${engine.type}")
                }
                return Result.success(engine.type)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                lastError = e
                val clean = InputValidators.redactSensitiveForLog(e.message ?: "TUN engine start failed")
                recordEngineError(clean)
                LogRepository.w("TunManager", "TUN engine ${engine.type} failed to start: $clean")
                runCatching { engine.stop() }
            }
        }
        return Result.failure(lastError ?: TunEngineException("All TUN engines failed"))
    }

    /**
     * Stops sing-box cleanly and starts `hev-socks5-tunnel` on the existing [tunFd]
     * while keeping the upstream core process (Aether/Psiphon/Tor) and VpnService interface alive.
     */
    suspend fun switchFromSingBoxToHev(
        tunFd: Int,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        effectiveRoute: RouteChain,
        settings: AppSettings,
        debugConnections: Boolean,
        reason: String,
        extraDirectCidrs: List<String> = emptyList(),
        extraDirectDomains: List<String> = emptyList(),
        extraBlockCidrs: List<String> = emptyList(),
        extraBlockDomains: List<String> = emptyList(),
        protectFd: (Int) -> Boolean
    ): Result<TunStartDetails> {
        val cleanReason = InputValidators.redactSensitiveForLog(reason)
        recordEngineError(cleanReason)
        LogRepository.w("TunManager", "Switching TUN from sing-box to hev ($cleanReason)")
        stopTun()
        val targetHev = if (settings.tunEnginePreference == TunEnginePreference.HEV_SOCKS5_TCP_ONLY) hevTcp else hev
        val startElapsed = SystemClock.elapsedRealtime()
        return try {
            targetHev.start(
                tunFd = tunFd,
                socksHost = "127.0.0.1",
                socksPort = socksPort,
                auth = auth,
                profile = profile,
                extraDirectCidrs = extraDirectCidrs,
                extraDirectDomains = extraDirectDomains,
                extraBlockCidrs = extraBlockCidrs,
                extraBlockDomains = extraBlockDomains,
                settings = settings,
                effectiveRoute = effectiveRoute,
                debugConnections = debugConnections,
                protectFd = protectFd
            )
            activeEngine = targetHev
            val details = TunStartDetails(
                engineType = TunEngineType.HEV_SOCKS5_TUNNEL,
                startDurationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L),
                fellBackFromSingBox = true,
                fallbackReason = cleanReason
            )
            lastStartDetails = details
            Result.success(details)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            val cleanErr = InputValidators.redactSensitiveForLog(e.message ?: "hev fallback start failed")
            recordEngineError(cleanErr)
            Result.failure(e)
        }
    }

    /**
     * Stops `hev-socks5-tunnel` and promotes `sing-box (libbox)` onto the open [tunFd]
     * when `hev` experiences sustained mid-session stalls and `libbox` is bundled.
     */
    suspend fun switchFromHevToSingBox(
        tunFd: Int,
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        effectiveRoute: RouteChain,
        settings: AppSettings,
        debugConnections: Boolean,
        reason: String,
        extraDirectCidrs: List<String> = emptyList(),
        extraDirectDomains: List<String> = emptyList(),
        extraBlockCidrs: List<String> = emptyList(),
        extraBlockDomains: List<String> = emptyList(),
        protectFd: (Int) -> Boolean
    ): Result<TunStartDetails> {
        if (!singBoxAvailabilityProvider()) {
            return Result.failure(TunEngineException(SingBoxTunEngine.lastAvailabilityError ?: "libbox is not available"))
        }
        val cleanReason = InputValidators.redactSensitiveForLog(reason)
        recordEngineError(cleanReason)
        LogRepository.w("TunManager", "Switching TUN from hev to sing-box ($cleanReason)")
        stopTun()
        val startElapsed = SystemClock.elapsedRealtime()
        return try {
            singBox.start(
                tunFd = tunFd,
                socksHost = "127.0.0.1",
                socksPort = socksPort,
                auth = auth,
                profile = profile,
                extraDirectCidrs = extraDirectCidrs,
                extraDirectDomains = extraDirectDomains,
                extraBlockCidrs = extraBlockCidrs,
                extraBlockDomains = extraBlockDomains,
                settings = settings,
                effectiveRoute = effectiveRoute,
                debugConnections = debugConnections,
                protectFd = protectFd
            )
            activeEngine = singBox
            val details = TunStartDetails(
                engineType = TunEngineType.SING_BOX_LIBBOX,
                startDurationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L),
                fellBackFromSingBox = false,
                fallbackReason = cleanReason
            )
            lastStartDetails = details
            Result.success(details)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            val cleanErr = InputValidators.redactSensitiveForLog(e.message ?: "sing-box failover start failed")
            recordEngineError(cleanErr)
            Result.failure(e)
        }
    }

    suspend fun stopTun() {
        val current = activeEngine
        activeEngine = null
        if (current != null) {
            try {
                current.stop()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
            }
        }
        if (current !== singBox && (singBox as? SingBoxTunEngine)?.hasActiveBridge() == true) {
            try {
                singBox.stop()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
            }
        }
    }

    private fun recordEngineError(message: String?) {
        val clean = message?.let { InputValidators.redactSensitiveForLog(it) }
        lastEngineError = clean
        if (clean != null) {
            lastKnownEngineError = clean
        } else {
            lastKnownEngineError = null
        }
    }

    companion object {
        @Volatile
        var lastKnownEngineError: String? = null
            private set

        /**
         * Resolves ordered TUN engines to attempt:
         * - [TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV]: prefers `sing-box (libbox)` when
         *   bundled and automatically falls back to `hev-socks5-tunnel` on error or when absent.
         * - [TunEnginePreference.SINGBOX_ONLY]: attempts `sing-box (libbox)` with automatic
         *   `hev-socks5-tunnel` fallback on error or missing `libbox.aar`.
         * - [TunEnginePreference.HEV_SOCKS5_ONLY] / [TunEnginePreference.HEV_SOCKS5_TCP_ONLY]:
         *   uses `hev-socks5-tunnel`.
         */
        fun resolveEngineTypes(
            preference: TunEnginePreference,
            singBoxAvailable: Boolean
        ): List<TunEngineType> = when (preference) {
            TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
            TunEnginePreference.SINGBOX_ONLY ->
                if (singBoxAvailable) {
                    listOf(TunEngineType.SING_BOX_LIBBOX, TunEngineType.HEV_SOCKS5_TUNNEL)
                } else {
                    listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
                }
            TunEnginePreference.HEV_SOCKS5_ONLY ->
                if (singBoxAvailable) {
                    listOf(TunEngineType.HEV_SOCKS5_TUNNEL, TunEngineType.SING_BOX_LIBBOX)
                } else {
                    listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
                }
            TunEnginePreference.HEV_SOCKS5_TCP_ONLY ->
                listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
        }
    }
}
