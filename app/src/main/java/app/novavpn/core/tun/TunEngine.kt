package app.novavpn.core.tun

import android.content.Context
import android.os.ParcelFileDescriptor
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

class TunEngineException(message: String, cause: Throwable? = null) : Exception(message, cause)

fun TunEngineType.displayLabel(): String = when (this) {
    TunEngineType.SING_BOX_LIBBOX -> "sing-box (libbox)"
    TunEngineType.HEV_SOCKS5_TUNNEL -> "hev-socks5-tunnel"
    TunEngineType.NONE -> "—"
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
 * Default TUN engine backed by sing-box (libbox.aar, gVisor stack).
 * Uses reflection against io.nekohasekai.libbox.* so the Kotlin codebase compiles cleanly
 * without libbox.aar, while providing a functional PlatformInterface adapter.
 */
class SingBoxTunEngine(private val context: Context) : TunEngine {
    override val type: TunEngineType = TunEngineType.SING_BOX_LIBBOX

    @Volatile
    private var boxServiceInstance: Any? = null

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
        val libboxClass = try {
            Class.forName("io.nekohasekai.libbox.Libbox")
        } catch (e: ClassNotFoundException) {
            throw TunEngineException("libbox.aar is not bundled in app/libs/", e)
        }

        val configJson = buildSingBoxConfig(
            socksHost = socksHost,
            socksPort = socksPort,
            auth = auth,
            profile = profile,
            extraDirectCidrs = extraDirectCidrs,
            extraDirectDomains = extraDirectDomains,
            extraBlockCidrs = extraBlockCidrs,
            extraBlockDomains = extraBlockDomains,
            settings = settings,
            effectiveRoute = effectiveRoute,
            debugConnections = debugConnections
        )
        val configFile = File(context.filesDir, "nova_core/singbox_tun.json").apply {
            parentFile?.mkdirs()
            writeText(configJson)
        }
        LogRepository.d("SingBoxTun", "Starting libbox gVisor TUN on fd=$tunFd -> $socksHost:$socksPort")

        try {
            val platformInterfaceClass = Class.forName("io.nekohasekai.libbox.PlatformInterface")
            val newServiceMethod = libboxClass.getMethod("newService", String::class.java, platformInterfaceClass)

            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                platformInterfaceClass.classLoader,
                arrayOf(platformInterfaceClass)
            ) { _, method, args ->
                when (method.name) {
                    "openTun" -> tunFd
                    "autoDetectInterfaceControl", "protect" -> {
                        val fd = (args?.firstOrNull() as? Int) ?: -1
                        val ok = if (fd >= 0) protectFd(fd) else false
                        if (method.returnType == Boolean::class.javaPrimitiveType) ok else Unit
                    }
                    "usePlatformAutoDetectInterfaceControl" -> true
                    "useProcFS" -> false
                    "underNetworkExtension", "includeAllNetworks" -> false
                    "findConnectionOwner" -> 0
                    "packageNameByUid" -> ""
                    "uidByPackageName" -> 0
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        String::class.java -> ""
                        Void.TYPE -> Unit
                        else -> null
                    }
                }
            }

            val service = newServiceMethod.invoke(null, configFile.readText(), proxy)
                ?: throw TunEngineException("Libbox.newService returned null")
            service.javaClass.getMethod("start").invoke(service)
            boxServiceInstance = service
            LogRepository.i("SingBoxTun", "libbox gVisor TUN started successfully")
        } catch (e: Throwable) {
            boxServiceInstance = null
            throw TunEngineException("libbox failed to start: ${e.cause?.message ?: e.message}", e)
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        val instance = boxServiceInstance ?: return@withContext
        boxServiceInstance = null
        runCatching {
            instance.javaClass.getMethod("close").invoke(instance)
        }
        LogRepository.i("SingBoxTun", "libbox TUN stopped")
    }

    companion object {
        private val json = Json { prettyPrint = true }

        @Volatile
        private var cachedLibboxAvailable: Boolean? = null

        fun isAvailable(): Boolean {
            cachedLibboxAvailable?.let { return it }
            val present = try {
                Class.forName("io.nekohasekai.libbox.Libbox", false, SingBoxTunEngine::class.java.classLoader)
                true
            } catch (_: Throwable) {
                false
            }
            cachedLibboxAvailable = present
            return present
        }

        /**
         * Builds a modern sing-box 1.12+ JSON configuration using kotlinx.serialization.json
         * (no string interpolation or deprecated `block`/`dns` outbounds or inbound `sniff`).
         */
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
            debugConnections: Boolean = false
        ): String {
            val remoteDnsServer = buildRemoteDnsServer(profile)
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
                // Current sing-box protocol sniffing + DNS hijacking via route action rules
                add(buildJsonObject { put("action", "sniff") })
                add(buildJsonObject {
                    put("protocol", "dns")
                    put("action", "hijack-dns")
                })
                // Reject QUIC (UDP 443) immediately so apps fall back to TCP fast instead of stalling
                add(buildJsonObject {
                    put("network", "udp")
                    put("port", 443)
                    put("action", "reject")
                })
                // Tor routes carry TCP only; reject all other UDP immediately
                if (effectiveRoute == RouteChain.TOR_ONLY ||
                    effectiveRoute == RouteChain.AETHER_TOR
                ) {
                    add(buildJsonObject {
                        put("network", "udp")
                        put("action", "reject")
                    })
                }
                // Explicit IPv6 drop when ipv6Enabled == false: TUN still captures ::/0 on dual-stack networks
                // so other apps cannot bypass the VPN, and sing-box immediately drops IPv6 traffic here.
                if (TunIpv6Policy.shouldDropIpv6InEngine(profile.ipv6Enabled)) {
                    add(buildJsonObject {
                        put("ip_cidr", buildJsonArray { add("::/0") })
                        put("action", "reject")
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
                        add(buildJsonObject {
                            put("tag", "local")
                            put("type", "local")
                        })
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
                            add("10.10.0.1/24")
                            if (TunIpv6Policy.shouldConfigureTunIpv6Capture(profile.ipv6Enabled)) {
                                add(TunIpv6Policy.TUN_IPV6_CIDR)
                            }
                        })
                        put("mtu", profile.mtu)
                        put("stack", "gvisor")
                        put("auto_route", false)
                    })
                })
                put("outbounds", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "socks")
                        put("tag", "proxy")
                        put("server", socksHost)
                        put("server_port", socksPort)
                        put("version", "5")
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
                put("route", buildJsonObject {
                    put("rules", routeRules)
                    put("final", "proxy")
                    put("auto_detect_interface", false)
                })
            }
            return json.encodeToString(root)
        }

        private fun buildRemoteDnsServer(profile: VpnProfile): JsonObject {
            val raw = profile.customDnsPrimary.trim()
            return when (profile.dnsMode) {
                DnsMode.DOH -> {
                    val hostPortPath = raw.removePrefix("https://").removePrefix("http://")
                        .ifBlank { "cloudflare-dns.com/dns-query" }
                    val hostPart = hostPortPath.substringBefore('/')
                    val host = hostPart.substringBefore(':')
                    val port = hostPart.substringAfter(':', "").toIntOrNull() ?: 443
                    val path = "/" + hostPortPath.substringAfter('/', "dns-query").trimStart('/')
                    buildJsonObject {
                        put("tag", "remote")
                        put("type", "https")
                        put("server", host)
                        put("server_port", port)
                        put("path", path)
                        put("detour", "proxy")
                    }
                }
                DnsMode.DOT -> {
                    val hostPart = raw.removePrefix("tls://").ifBlank { "1.1.1.1" }
                    val host = hostPart.substringBefore(':')
                    val port = hostPart.substringAfter(':', "").toIntOrNull() ?: 853
                    buildJsonObject {
                        put("tag", "remote")
                        put("type", "tls")
                        put("server", host)
                        put("server_port", port)
                        put("detour", "proxy")
                    }
                }
                DnsMode.PLAIN -> {
                    val hostPart = raw.ifBlank { "1.1.1.1" }
                    val host = hostPart.substringBefore(':')
                    val port = hostPart.substringAfter(':', "").toIntOrNull() ?: 53
                    buildJsonObject {
                        put("tag", "remote")
                        put("type", "udp")
                        put("server", host)
                        put("server_port", port)
                        put("detour", "proxy")
                    }
                }
            }
        }

        private fun kotlinx.serialization.json.JsonArrayBuilder.addRuleGroup(
            rules: List<app.novavpn.domain.routing.ParsedRoutingRule>,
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
                })
            }
            if (cidrs.isNotEmpty()) {
                add(buildJsonObject {
                    put("ip_cidr", JsonArray(cidrs))
                    put("action", action)
                    if (outbound != null) put("outbound", outbound)
                })
            }
            if (ports.isNotEmpty()) {
                add(buildJsonObject {
                    put("port", JsonArray(ports))
                    put("action", action)
                    if (outbound != null) put("outbound", outbound)
                })
            }
        }
    }
}

/**
 * Automatic fallback TUN engine backed strictly by hev-socks5-tunnel JNI (`hev.htproxy.TProxyService`).
 * Includes `mapdns` so virtual DNS at `10.10.0.2:53` resolves over SOCKS5 without leaking.
 */
class HevSocks5TunEngine(private val context: Context) : TunEngine {
    override val type: TunEngineType = TunEngineType.HEV_SOCKS5_TUNNEL

    @Volatile
    private var usingJni = false

    @Volatile
    private var lastConfPath: String? = null

    @Volatile
    private var cachedClass: Class<*>? = null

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
            writeText(buildHevYaml(socksHost, socksPort, auth, profile, debugConnections))
        }
        lastConfPath = confFile.absolutePath

        val clazz = try {
            Class.forName(HevCoreAdapter.JNI_CLASS_NAME).also { cachedClass = it }
        } catch (e: ClassNotFoundException) {
            throw TunEngineException("hev-socks5-tunnel JNI wrapper (${HevCoreAdapter.JNI_CLASS_NAME}) is not bundled", e)
        }

        try {
            val startMethod = clazz.getMethod("TProxyStartService", String::class.java, Int::class.javaPrimitiveType)
            val result = startMethod.invoke(null, confFile.absolutePath, tunFd)
            if (result is Boolean && !result) {
                throw TunEngineException("hev-socks5-tunnel TProxyStartService returned false")
            }
            usingJni = true
            LogRepository.i("HevTun", "hev-socks5-tunnel started via JNI (fd=$tunFd)")
        } catch (e: TunEngineException) {
            usingJni = false
            throw e
        } catch (e: Throwable) {
            usingJni = false
            throw TunEngineException("hev-socks5-tunnel JNI start failed: ${e.cause?.message ?: e.message}", e)
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        if (!usingJni) return@withContext
        usingJni = false
        runCatching {
            val clazz = cachedClass ?: Class.forName(HevCoreAdapter.JNI_CLASS_NAME)
            clazz.getMethod("TProxyStopService").invoke(null)
        }
        LogRepository.i("HevTun", "hev-socks5-tunnel stopped")
    }

    fun getStats(): LongArray? {
        if (!usingJni) return null
        return runCatching {
            val clazz = cachedClass ?: Class.forName(HevCoreAdapter.JNI_CLASS_NAME).also { cachedClass = it }
            clazz.getMethod("TProxyGetStats").invoke(null) as? LongArray
        }.getOrNull()
    }

    suspend fun recycle(tunFd: Int): Boolean = withContext(Dispatchers.IO) {
        val confPath = lastConfPath ?: return@withContext false
        if (!usingJni || tunFd < 0) return@withContext false
        val clazz = runCatching { cachedClass ?: Class.forName(HevCoreAdapter.JNI_CLASS_NAME) }.getOrNull()
            ?: return@withContext false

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
            debugConnections: Boolean = false
        ): String = buildString {
            val isSlowRoute = profile.routeChain in setOf(
                RouteChain.PSIPHON_ONLY,
                RouteChain.AETHER_PSIPHON,
                RouteChain.TOR_ONLY,
                RouteChain.AETHER_TOR
            )
            appendLine("tunnel:")
            appendLine("  mtu: ${profile.mtu}")
            appendLine("  ipv4: 10.10.0.1")
            // Omit tunnel.ipv6 when ipv6Enabled == false so hev-socks5-tunnel's lwIP stack drops
            // captured IPv6 packets instead of forwarding or leaking them.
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
            appendLine("  udp: 'udp'")
            appendLine("mapdns:")
            appendLine("  address: 10.10.0.2")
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

class TunEngineManager(private val context: Context) {
    private val singBox = SingBoxTunEngine(context)
    private val hev = HevSocks5TunEngine(context)

    @Volatile
    private var activeEngine: TunEngine? = null

    val activeEngineType: TunEngineType
        get() = activeEngine?.type ?: TunEngineType.NONE

    fun getHevStats(): LongArray? = if (activeEngine === hev) hev.getStats() else null

    suspend fun recycleHevIfActive(tunFd: Int): Boolean {
        return if (activeEngine === hev) hev.recycle(tunFd) else false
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
    ): Result<TunEngineType> {
        stopTun()
        val fd = tunInterface.fd
        val singBoxAvailable = SingBoxTunEngine.isAvailable()
        if (preference == TunEnginePreference.SINGBOX_ONLY && !singBoxAvailable) {
            LogRepository.w("TunManager", "sing-box requested but libbox missing; using hev")
        }
        val enginesToTry: List<TunEngine> = resolveEngineTypes(preference, singBoxAvailable).map { type ->
            when (type) {
                TunEngineType.SING_BOX_LIBBOX -> singBox
                TunEngineType.HEV_SOCKS5_TUNNEL, TunEngineType.NONE -> hev
            }
        }

        var lastError: Throwable? = null
        for ((index, engine) in enginesToTry.withIndex()) {
            try {
                engine.start(
                    tunFd = fd,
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
                if (index > 0) {
                    LogRepository.w("TunManager", "Default TUN failed (${lastError?.message}); fell back to ${engine.type}")
                }
                return Result.success(engine.type)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Throwable) {
                lastError = e
                LogRepository.w("TunManager", "TUN engine ${engine.type} failed to start: ${e.message}")
                runCatching { engine.stop() }
            }
        }
        return Result.failure(lastError ?: TunEngineException("All TUN engines failed"))
    }

    suspend fun stopTun() {
        val current = activeEngine
        activeEngine = null
        if (current != null) {
            try {
                current.stop()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        fun resolveEngineTypes(
            preference: TunEnginePreference,
            singBoxAvailable: Boolean
        ): List<TunEngineType> = when (preference) {
            TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV ->
                if (singBoxAvailable) {
                    listOf(TunEngineType.SING_BOX_LIBBOX, TunEngineType.HEV_SOCKS5_TUNNEL)
                } else {
                    listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
                }
            TunEnginePreference.SINGBOX_ONLY ->
                if (singBoxAvailable) {
                    listOf(TunEngineType.SING_BOX_LIBBOX)
                } else {
                    listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
                }
            TunEnginePreference.HEV_SOCKS5_ONLY ->
                listOf(TunEngineType.HEV_SOCKS5_TUNNEL)
        }
    }
}
