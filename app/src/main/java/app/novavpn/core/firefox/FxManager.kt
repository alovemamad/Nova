package app.novavpn.core.firefox

import android.content.Context
import android.os.SystemClock
import app.novavpn.ServiceLocator
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.domain.validation.InputValidators
import com.example.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

enum class FxCoreState {
    IDLE,
    MANAGEMENT,
    SESSION,
    STOPPING
}

/**
 * Abstract handle used by [FxCoordinator] so unit tests can exercise the state machine,
 * single-core ownership, and `STOPPING` wait without spawning native processes.
 */
internal interface ManagedFxApiHandle : CoreHandle {
    val apiReady: Boolean
    fun awaitApi(timeoutMs: Long): Boolean
}

internal class LiveFirefoxCoreHandle(
    val core: FirefoxCore,
    private val upstreamAether: CoreHandle? = null
) : ManagedFxApiHandle {
    override val alive: Boolean get() = core.alive
    override val apiReady: Boolean get() = core.apiReady
    override fun awaitApi(timeoutMs: Long): Boolean = core.awaitApi(timeoutMs)
    override fun stop(graceMs: Long) {
        core.stop(graceMs)
        upstreamAether?.stop(graceMs)
    }
}

/**
 * Race-free coordinator enforcing that at most ONE `fxcore` process owns `files/firefox` at a time:
 * `IDLE -> MANAGEMENT -> SESSION -> IDLE` (waiting up to 20 s if `STOPPING` is in progress).
 */
internal class FxCoordinator<H : ManagedFxApiHandle>(
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) {
    private val mutex = Mutex()
    @Volatile var state: FxCoreState = FxCoreState.IDLE
        private set
    @Volatile var managementHandle: H? = null
        private set
    @Volatile var managementViaAether: Boolean? = null
        private set
    @Volatile var managementConfigKey: String? = null
        private set
    @Volatile var sessionHandle: H? = null
        private set
    @Volatile private var stoppingWaiter: CompletableDeferred<Unit>? = null

    suspend fun waitWhileStopping(maxWaitMs: Long = 20_000L): Boolean {
        val deadline = nowMs() + maxWaitMs
        while (state == FxCoreState.STOPPING) {
            val remaining = deadline - nowMs()
            if (remaining <= 0L) return false
            val w = stoppingWaiter
            if (w != null && !w.isCompleted) {
                kotlinx.coroutines.withTimeoutOrNull(minOf(remaining, 250L)) { w.await() }
            } else {
                delayFn(minOf(remaining, 100L))
            }
        }
        return state != FxCoreState.STOPPING
    }

    suspend fun <T> withApi(
        viaAether: Boolean,
        configKey: String = if (viaAether) "aether" else "direct",
        allowRestart: Boolean = true,
        startManagement: suspend (viaAether: Boolean) -> H?,
        runBlock: suspend (H) -> T?
    ): T? {
        if (!waitWhileStopping(20_000L)) return null
        val acquired: H = mutex.withLock {
            if (!waitWhileStopping(20_000L)) return null
            val sess = sessionHandle
            if (state == FxCoreState.SESSION && sess != null && sess.alive) {
                sess
            } else {
                val cur = managementHandle
                val viaChanged = managementViaAether != null && managementViaAether != viaAether
                val cfgChanged = managementConfigKey != null && managementConfigKey != configKey
                if (cur != null && cur.alive && (!allowRestart || (!viaChanged && !cfgChanged))) {
                    cur
                } else {
                    if (cur != null) {
                        state = FxCoreState.STOPPING
                        val waiter = CompletableDeferred<Unit>()
                        stoppingWaiter = waiter
                        try {
                            cur.stop(1200)
                        } finally {
                            managementHandle = null
                            managementViaAether = null
                            managementConfigKey = null
                            state = FxCoreState.IDLE
                            waiter.complete(Unit)
                            stoppingWaiter = null
                        }
                    }
                    val started = startManagement(viaAether) ?: return null
                    managementHandle = started
                    managementViaAether = viaAether
                    managementConfigKey = configKey
                    state = FxCoreState.MANAGEMENT
                    started
                }
            }
        }
        if (!acquired.awaitApi(20_000L)) return null
        return runBlock(acquired)
    }

    suspend fun prepareForSession() {
        mutex.withLock {
            waitWhileStopping(20_000L)
            val mgmt = managementHandle
            if (mgmt != null) {
                state = FxCoreState.STOPPING
                val waiter = CompletableDeferred<Unit>()
                stoppingWaiter = waiter
                try {
                    mgmt.stop(1200)
                } finally {
                    managementHandle = null
                    managementViaAether = null
                    state = FxCoreState.IDLE
                    waiter.complete(Unit)
                    stoppingWaiter = null
                }
            }
            val oldSess = sessionHandle
            if (oldSess != null) {
                state = FxCoreState.STOPPING
                val waiter = CompletableDeferred<Unit>()
                stoppingWaiter = waiter
                try {
                    oldSess.stop(1200)
                } finally {
                    sessionHandle = null
                    state = FxCoreState.IDLE
                    waiter.complete(Unit)
                    stoppingWaiter = null
                }
            }
            state = FxCoreState.SESSION
        }
    }

    fun attachSession(handle: H) {
        sessionHandle = handle
        state = FxCoreState.SESSION
    }

    suspend fun releaseSession() {
        mutex.withLock {
            val s = sessionHandle
            if (s != null) {
                state = FxCoreState.STOPPING
                val waiter = CompletableDeferred<Unit>()
                stoppingWaiter = waiter
                try {
                    s.stop(1200)
                } finally {
                    sessionHandle = null
                    state = FxCoreState.IDLE
                    waiter.complete(Unit)
                    stoppingWaiter = null
                }
            } else if (state == FxCoreState.SESSION) {
                state = FxCoreState.IDLE
            }
        }
    }

    suspend fun releaseManagement() {
        mutex.withLock {
            val mgmt = managementHandle
            if (mgmt != null) {
                state = FxCoreState.STOPPING
                val waiter = CompletableDeferred<Unit>()
                stoppingWaiter = waiter
                try {
                    mgmt.stop(1200)
                } finally {
                    managementHandle = null
                    managementViaAether = null
                    managementConfigKey = null
                    if (sessionHandle?.alive != true) {
                        state = FxCoreState.IDLE
                    } else {
                        state = FxCoreState.SESSION
                    }
                    waiter.complete(Unit)
                    stoppingWaiter = null
                }
            }
        }
    }
}

private class ManagementAetherProcess(
    private val proc: Process,
    val socksPort: Int
) : CoreHandle {
    private val intentionalStop = AtomicBoolean(false)
    override val alive: Boolean get() = proc.isAlive

    override fun stop(graceMs: Long) {
        intentionalStop.set(true)
        LogRepository.i("FirefoxMgmt", "Stopping lightweight management Aether on 127.0.0.1:$socksPort")
        runCatching { proc.destroy() }
        try {
            if (!proc.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(600, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            runCatching { proc.destroyForcibly() }
        }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        runCatching { proc.outputStream.close() }
    }

    companion object {
        fun start(
            ctx: Context,
            fxSettings: FirefoxSettings,
            excludedPorts: Set<Int> = emptySet()
        ): ManagementAetherProcess? {
            val nativeDir = File(ctx.applicationInfo.nativeLibraryDir)
            val aetherBin = File(nativeDir, "libaether.so")
            if (!aetherBin.exists() || !aetherBin.canExecute()) {
                LogRepository.w("FirefoxMgmt", "libaether.so unavailable for Firefox management upstream")
                return null
            }
            val mgmtWorkDir = File(ctx.filesDir, "nova_core_fx_mgmt").apply { mkdirs() }
            val port = (0 until 12).firstNotNullOfOrNull {
                Fx.findFreeLoopbackPort()?.takeIf { candidate -> candidate !in excludedPorts }
            } ?: return null
            // Strip exit country so lightweight management never alters or reuses user's tunnel country.
            val transientProfile = fxSettings.copy(country = "").toTransientProfile().copy(
                routeChain = RouteChain.AETHER,
                scanLevel = 2,
                masqueOverH2 = true
            )
            val planResult = AetherCommandBuilder.build(
                nativeDir = nativeDir,
                workDir = mgmtWorkDir,
                profile = transientProfile,
                settings = AppSettings(),
                resolvedRoute = RouteChain.AETHER,
                useFreshScan = false,
                forceQuickReconnect = true,
                scanLevelOverride = 2,
                socksPortOverride = port,
                httpPortOverride = null,
                workDirOverride = mgmtWorkDir
            )
            if (planResult.isFailure) return null
            val args = planResult.getOrThrow().stages.firstOrNull()?.args ?: return null
            LogRepository.i(
                "FirefoxMgmt",
                "Starting lightweight management Aether on 127.0.0.1:$port (isolated workDir=nova_core_fx_mgmt)"
            )
            Fx.managementStage.value = "در حال آماده‌سازی اتصال امن (Aether)…"
            val pb = ProcessBuilder(args).directory(mgmtWorkDir).redirectErrorStream(true)
            pb.environment().apply {
                put("TMPDIR", ctx.cacheDir.path)
                put("HOME", mgmtWorkDir.path)
            }
            val proc = runCatching { pb.start() }.getOrNull() ?: return null
            val readyFlag = AtomicBoolean(false)
            val readerThread = thread(isDaemon = true, name = "fx-mgmt-aether") {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        AetherCoreAdapter.captureVersionFromLine(line)
                        if (line.contains("socks5 server listening", ignoreCase = true) || AetherCoreAdapter.isReadinessLine(line)) {
                            readyFlag.set(true)
                        }
                        if (line.contains("error", ignoreCase = true) || line.contains("ready", ignoreCase = true) || line.contains("socks5 server listening", ignoreCase = true)) {
                            LogRepository.i("fx-mgmt-aether", InputValidators.redactSensitiveForLog(line))
                        }
                    }
                }
            }
            val deadline = SystemClock.elapsedRealtime() + 60_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!proc.isAlive) {
                    readerThread.interrupt()
                    return null
                }
                if (readyFlag.get() && CoreProcessManager.isTcpPortAccepting("127.0.0.1", port)) {
                    Fx.managementStage.value = ""
                    return ManagementAetherProcess(proc, port)
                }
                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                    proc.destroyForcibly()
                    Fx.managementStage.value = ""
                    return null
                }
            }
            Fx.managementStage.value = ""
            LogRepository.w("FirefoxMgmt", "Lightweight management Aether timed out; falling back to direct ping")
            runCatching { proc.destroyForcibly() }
            return null
        }
    }
}

/**
 * Process-wide coordinator for Firefox core lifecycle, data folder ownership, management upstream,
 * and dedicated port selection.
 */
object Fx {
    @Volatile
    var session: FirefoxCore? = null

    val hasAccount = MutableStateFlow(false)
    val lastManagementDirectFallback = MutableStateFlow(false)
    val managementStage = MutableStateFlow("")
    val isManagementScreenOpen = MutableStateFlow(false)

    @Volatile
    var signInActive = false

    @Volatile
    var lastApiUseMs = 0L

    fun setManagementScreenOpen(open: Boolean) {
        val prev = isManagementScreenOpen.value
        isManagementScreenOpen.value = open
        if (prev != open) {
            LogRepository.i("FirefoxMgmt", "Management screen open=$open")
        }
        if (!open && !signInActive) {
            thread(isDaemon = true, name = "fx-mgmt-close-release") {
                releaseManagement()
            }
        }
    }

    fun markSignIn(active: Boolean) {
        signInActive = active
        if (active) {
            lastApiUseMs = SystemClock.elapsedRealtime()
        }
    }

    @Volatile
    private var pendingRestartAfterVpnChange = false

    fun resolveLiveAetherUpstream(status: VpnRuntimeStatus? = null): String? {
        val st = status ?: runCatching { ServiceLocator.vpnController.status.value }.getOrNull() ?: return null
        if (st.state != VpnState.CONNECTED || st.isFirefoxSession) return null
        val port = st.tunnelSocksPort.takeIf { it > 0 } ?: st.socksPort.takeIf { it > 0 } ?: return null
        return if (CoreProcessManager.isTcpPortAccepting("127.0.0.1", port)) "127.0.0.1:$port" else null
    }

    fun isDohReachableFromProfile(): Boolean =
        runCatching { ServiceLocator.networkProfiler.latestProfile.value?.dohReachable == true }.getOrDefault(false)

    /**
     * Updates fxcore `config.json` after VPN connect/disconnect and restarts an idle management
     * core once so the new upstream/DNS settings apply. Never restarts mid-sign-in.
     */
    fun onVpnStateChanged(ctx: Context, connected: Boolean, socksPort: Int) {
        val appCtx = ctx.applicationContext
        val upstream = if (connected && socksPort > 0) "127.0.0.1:$socksPort" else null
        val dohOk = isDohReachableFromProfile()
        thread(isDaemon = true, name = "fx-vpn-cfg-sync") {
            val verifiedUpstream = upstream?.takeIf {
                val p = it.substringAfterLast(':').toIntOrNull() ?: return@takeIf false
                CoreProcessManager.isTcpPortAccepting("127.0.0.1", p)
            }
            FirefoxCore.writeFxCoreConfigFile(
                dataDir = dataDir(appCtx),
                upstream = verifiedUpstream,
                dohReachable = dohOk,
                preferDotOnly = false
            )
            LogRepository.i(
                "FirefoxCore",
                "onVpnStateChanged connected=$connected upstream=${verifiedUpstream ?: "none"} doh=$dohOk signInActive=$signInActive"
            )
            if (sessionRunning) return@thread
            if (signInActive) {
                pendingRestartAfterVpnChange = true
                return@thread
            }
            val mgmt = coordinator.managementHandle
            if (mgmt != null && mgmt.alive) {
                pendingRestartAfterVpnChange = false
                releaseManagement()
            }
        }
    }

    /** Writes fresh config before starting sign-in and restarts an idle management core if needed. */
    suspend fun syncConfigBeforeSignIn(
        ctx: Context,
        preferDotOnly: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val liveUpstream = resolveLiveAetherUpstream()
        val dohOk = isDohReachableFromProfile()
        val targetKey = "up=${liveUpstream.orEmpty()}|dot=$preferDotOnly|doh=$dohOk"
        FirefoxCore.writeFxCoreConfigFile(
            dataDir = dataDir(ctx.applicationContext),
            upstream = liveUpstream,
            dohReachable = dohOk,
            preferDotOnly = preferDotOnly
        )
        val cur = coordinator.managementHandle
        if (!sessionRunning && cur != null && cur.alive &&
            (pendingRestartAfterVpnChange || coordinator.managementConfigKey != targetKey)
        ) {
            pendingRestartAfterVpnChange = false
            LogRepository.i("FirefoxCore", "Restarting management fxcore before sign-in ($targetKey)")
            coordinator.releaseManagement()
        }
    }

    @Volatile
    var lastApiFailure: String? = null
        private set

    internal val coordinator = FxCoordinator<LiveFirefoxCoreHandle>()

    fun dataDir(ctx: Context): File = File(ctx.filesDir, "firefox")

    /** A core whose API is up right now (never starts one), or null. */
    fun peek(): FirefoxCore? {
        val running = session
        if (running != null && running.alive && running.apiReady) return running
        val mgmt = coordinator.managementHandle?.core
        return if (mgmt != null && mgmt.alive && mgmt.apiReady) mgmt else null
    }

    /** True while a VPN session's own Firefox core runs. */
    val sessionRunning: Boolean get() = session?.alive == true

    fun accountCount(ctx: Context): Int =
        File(dataDir(ctx), "accounts").listFiles()?.count { it.isDirectory } ?: 0

    fun refresh(ctx: Context) {
        hasAccount.value = accountCount(ctx) > 0
    }

    /**
     * Dedicated fixed SOCKS5 port for Firefox VPN sessions, distinct from [appSocksPort],
     * [appHttpPort], and any excluded ports.
     */
    fun resolveDedicatedSessionPort(
        appSocksPort: Int,
        appHttpPort: Int,
        excluded: Set<Int> = emptySet()
    ): Int {
        val span = 65535 - 1024
        val candidate = 1024 + ((appSocksPort + 17 - 1024).mod(span))
        val forbidden = excluded + setOf(appSocksPort, appHttpPort)
        if (candidate !in forbidden && CoreProcessManager.checkTcpPortFree("127.0.0.1", candidate)) {
            return candidate
        }
        repeat(24) {
            val free = findFreeLoopbackPort()
            if (free != null && free !in forbidden) return free
        }
        return (20000..49999).firstOrNull { it !in forbidden && CoreProcessManager.checkTcpPortFree("127.0.0.1", it) }
            ?: candidate
    }

    fun findFreeLoopbackPort(): Int? = runCatching {
        ServerSocket().use { ss ->
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("127.0.0.1", 0))
            ss.localPort.takeIf { it > 0 }
        }
    }.getOrNull()

    fun waitUntilPortFree(host: String, port: Int, maxWaitMs: Long = 3_000L): Boolean {
        val probeHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (CoreProcessManager.checkTcpPortFree(probeHost, port)) return true
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return CoreProcessManager.checkTcpPortFree(probeHost, port)
    }

    suspend fun prepareForSession() {
        session = null
        coordinator.prepareForSession()
        // Allow up to 3s for any lingering previous fxcore process/socket teardown.
        val deadline = SystemClock.elapsedRealtime() + 3_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (coordinator.managementHandle == null && coordinator.state != FxCoreState.STOPPING) break
            delay(50)
        }
    }

    fun registerSession(core: FirefoxCore, upstream: CoreHandle? = null) {
        session = core
        coordinator.attachSession(LiveFirefoxCoreHandle(core, upstream))
    }

    suspend fun clearSessionAndRelease() {
        session = null
        coordinator.releaseSession()
    }

    /**
     * Runs [block] against a core whose API answers: the VPN session's own while it runs, else a
     * management core started for the purpose (never reading [AppSettings] profiles).
     */
    suspend fun <T> withApi(
        ctx: Context,
        fxSettingsOverride: FirefoxSettings? = null,
        preferDotOnlyOverride: Boolean = false,
        forceLiveUpstream: Boolean = false,
        block: (FirefoxCore) -> T?
    ): T? = withContext(Dispatchers.IO) {
        lastApiUseMs = SystemClock.elapsedRealtime()
        lastApiFailure = null
        val fxSettings = fxSettingsOverride ?: runCatching {
            ServiceLocator.firefoxSettingsRepository.getSettings()
        }.getOrElse { FirefoxSettings() }

        val allowMgmtStart = isManagementScreenOpen.value || signInActive || sessionRunning
        if (!allowMgmtStart) {
            LogRepository.i("FirefoxMgmt", "Skipped management Aether auto-start (UI closed and no Firefox tunnel running)")
            lastApiFailure = "management UI closed"
            return@withContext null
        }

        val liveAetherUpstream = resolveLiveAetherUpstream()
        val dohOk = isDohReachableFromProfile()
        val configKey = "up=${liveAetherUpstream.orEmpty()}|via=${fxSettings.viaAether}|dot=$preferDotOnlyOverride|doh=$dohOk|force=$forceLiveUpstream"
        val allowRestart = !signInActive || preferDotOnlyOverride || forceLiveUpstream

        val res = try {
            coordinator.withApi(
                viaAether = fxSettings.viaAether || liveAetherUpstream != null,
                configKey = configKey,
                allowRestart = allowRestart,
                startManagement = { useAether ->
                    var mgmtAether: ManagementAetherProcess? = null
                    var upstreamUri: String? = liveAetherUpstream
                    if (upstreamUri != null) {
                        lastManagementDirectFallback.value = false
                        LogRepository.i("FirefoxMgmt", "Reusing active VPN Aether upstream $upstreamUri for fxcore management")
                    } else if (useAether && !preferDotOnlyOverride && (isManagementScreenOpen.value || signInActive)) {
                        val tunnelStatus = runCatching { ServiceLocator.vpnController.status.value }.getOrNull()
                        val excluded = buildSet {
                            tunnelStatus?.socksPort?.takeIf { it > 0 }?.let(::add)
                            tunnelStatus?.tunnelSocksPort?.takeIf { it > 0 }?.let(::add)
                            tunnelStatus?.httpPort?.takeIf { it > 0 }?.let(::add)
                        }
                        mgmtAether = ManagementAetherProcess.start(
                            ctx = ctx.applicationContext,
                            fxSettings = fxSettings,
                            excludedPorts = excluded
                        )
                        if (mgmtAether != null) {
                            upstreamUri = "127.0.0.1:${mgmtAether.socksPort}"
                            lastManagementDirectFallback.value = false
                        } else {
                            lastManagementDirectFallback.value = true
                        }
                    } else {
                        lastManagementDirectFallback.value = false
                    }
                    val core = FirefoxCore(ctx.applicationContext)
                    try {
                        core.start(
                            fxSettings = fxSettings,
                            off = true,
                            upstream = upstreamUri,
                            listenAddress = "127.0.0.1:0",
                            dohReachable = dohOk,
                            preferDotOnly = preferDotOnlyOverride
                        )
                        LiveFirefoxCoreHandle(core, mgmtAether)
                    } catch (e: Exception) {
                        mgmtAether?.stop(800)
                        lastApiFailure = "management core start failed (${e::class.java.simpleName}: ${e.message})"
                        LogRepository.e("FirefoxCore", "Could not start management Firefox core: ${e.message}")
                        null
                    }
                },
                runBlock = { handle ->
                    FxAutoBackup.restoreIfNeeded(ctx, handle.core)
                    block(handle.core)
                }
            )
        } finally {
            lastApiUseMs = SystemClock.elapsedRealtime()
        }
        if (res == null && lastApiFailure == null) {
            lastApiFailure = coordinator.managementHandle?.core?.lastCallFailure
                ?: session?.lastCallFailure
                ?: "management core unavailable"
        }
        res
    }

    /** Stops the management core + lightweight management Aether proxy asynchronously. */
    fun releaseManagement() {
        coordinator.managementHandle?.let { h ->
            thread(isDaemon = true, name = "fx-mgmt-stop") {
                h.stop(1200)
            }
        }
        kotlinx.coroutines.runBlocking {
            coordinator.releaseManagement()
        }
    }

    suspend fun releaseManagementAsync() {
        coordinator.releaseManagement()
    }
}

private fun gb(b: Long): String = String.format(Locale.US, "%.1f GB", b / 1_073_741_824.0)

fun fxQuotaText(unlimited: Boolean, limit: Long, remaining: Long, reset: String): String {
    if (unlimited) return "Unlimited"
    if (limit <= 0) return ""
    return "${gb(remaining.coerceAtLeast(0))} / ${gb(limit)}" + if (reset.isNotBlank()) " · $reset" else ""
}

enum class FxSignInErrorCategory {
    UNKNOWN_ACCOUNT,
    INCORRECT_PASSWORD,
    RATE_LIMITED,
    UNBLOCK_REQUIRED,
    NO_PASSWORD,
    WRONG_CODE,
    TIMED_OUT,
    DNS_BLOCKED,
    NETWORK,
    BLOCKED,
    OTHER
}

fun isFxDnsError(rawError: String): Boolean {
    val msg = rawError.trim().lowercase(Locale.ROOT)
    if (msg.isEmpty()) return false
    return msg.contains("resolving ") ||
        msg.contains("no such host") ||
        msg.contains("dns-query") ||
        msg.contains("lookup ") ||
        msg.contains("failed to resolve") ||
        (msg.contains("dns") && (msg.contains("fail") || msg.contains("reset") || msg.contains("block") || msg.contains("timeout"))) ||
        (msg.contains("connection reset") && (msg.contains("accounts.firefox") || msg.contains("dns") || msg.contains("1.1.1.1") || msg.contains("8.8.8.8") || msg.contains("9.9.9.9")))
}

/**
 * Maps a raw sign-in error/message string from the Firefox core case-insensitively to an error category.
 */
fun classifySignInError(rawError: String): FxSignInErrorCategory {
    val msg = rawError.trim().lowercase(Locale.ROOT)
    if (msg.isEmpty()) return FxSignInErrorCategory.OTHER
    val rateLimitRegex = Regex("\\brate[ _-]?limit(ed)?\\b|\\bthrottl|\\btoo many\\b", RegexOption.IGNORE_CASE)
    return when {
        msg.contains("unknown account") -> FxSignInErrorCategory.UNKNOWN_ACCOUNT
        msg.contains("incorrect password") || msg.contains("invalid password") ->
            FxSignInErrorCategory.INCORRECT_PASSWORD
        rateLimitRegex.containsMatchIn(msg) -> FxSignInErrorCategory.RATE_LIMITED
        msg.contains("unblock") -> FxSignInErrorCategory.UNBLOCK_REQUIRED
        isFxDnsError(msg) -> FxSignInErrorCategory.DNS_BLOCKED
        else -> FxSignInErrorCategory.OTHER
    }
}

fun shouldReleaseManagement(signInActive: Boolean, lastUseMs: Long, nowMs: Long, sessionActive: Boolean): Boolean {
    if (signInActive) return false
    if (sessionActive) return false
    if (nowMs - lastUseMs < 600_000L) return false
    return true
}

fun fxSignInCoreMessage(f: FxSignIn): String {
    val err = f.error.trim()
    val msg = f.message.trim()
    return when {
        err.isNotEmpty() && !err.equals("error", ignoreCase = true) -> err
        msg.isNotEmpty() -> msg
        else -> err
    }
}

fun fxSignInErrorCategory(f: FxSignIn): FxSignInErrorCategory {
    val combined = listOf(f.error, f.message)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
    val byMessage = classifySignInError(combined)
    if (byMessage != FxSignInErrorCategory.OTHER) {
        return byMessage
    }
    return when (f.errorCode.trim().lowercase(Locale.ROOT)) {
        "no_account" -> FxSignInErrorCategory.UNKNOWN_ACCOUNT
        "wrong_password" -> FxSignInErrorCategory.INCORRECT_PASSWORD
        "no_password" -> FxSignInErrorCategory.NO_PASSWORD
        "too_many_attempts", "too_many_codes" -> FxSignInErrorCategory.RATE_LIMITED
        "unblock_code_rejected", "wrong_code", "wrong_totp" -> FxSignInErrorCategory.WRONG_CODE
        "timed_out" -> FxSignInErrorCategory.TIMED_OUT
        "network" -> FxSignInErrorCategory.NETWORK
        "blocked", "token_blocked" -> FxSignInErrorCategory.BLOCKED
        else -> FxSignInErrorCategory.OTHER
    }
}

/**
 * Trims surrounding spaces and strips invisible Unicode formatting/zero-width/RTL characters
 * without altering letter case or converting Persian/Arabic digits.
 */
fun sanitizeFirefoxEmail(raw: String): String {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            val isInvisible = ch == '\u00AD' ||
                ch == '\u061C' ||
                ch in '\u200B'..'\u200F' ||
                ch in '\u202A'..'\u202E' ||
                ch == '\u2060' ||
                ch in '\u2066'..'\u2069' ||
                ch == '\uFEFF' ||
                Character.getType(ch.code) == Character.FORMAT.toInt()
            if (!isInvisible) {
                append(ch)
            }
        }
    }
    return cleaned.trim { it.isWhitespace() || it == '\u00A0' }
}

/** Basic email format check: non-empty, no spaces, '@' followed by a domain containing '.'. */
fun isValidFirefoxEmail(sanitizedEmail: String): Boolean {
    if (sanitizedEmail.isEmpty()) return false
    if (sanitizedEmail.any { it.isWhitespace() || it == '\u00A0' }) return false
    val atIdx = sanitizedEmail.indexOf('@')
    if (atIdx <= 0 || sanitizedEmail.indexOf('@', atIdx + 1) != -1) return false
    val domain = sanitizedEmail.substring(atIdx + 1)
    val dotIdx = domain.indexOf('.')
    return dotIdx > 0 && dotIdx < domain.length - 1
}

/** Localized sign-in error text from `FxSignIn`, preserving the core's real error for unmapped cases. */
fun fxSignInErrorText(ctx: Context, f: FxSignIn): String {
    val category = fxSignInErrorCategory(f)
    val resId = when (category) {
        FxSignInErrorCategory.UNKNOWN_ACCOUNT -> R.string.fx_e_no_account
        FxSignInErrorCategory.INCORRECT_PASSWORD -> R.string.fx_e_wrong_password
        FxSignInErrorCategory.NO_PASSWORD -> R.string.fx_e_no_password
        FxSignInErrorCategory.RATE_LIMITED -> R.string.fx_e_too_many
        FxSignInErrorCategory.UNBLOCK_REQUIRED -> R.string.fx_e_unblock
        FxSignInErrorCategory.WRONG_CODE -> R.string.fx_e_wrong_code
        FxSignInErrorCategory.TIMED_OUT -> R.string.fx_e_timed_out
        FxSignInErrorCategory.DNS_BLOCKED -> R.string.fx_e_dns_blocked
        FxSignInErrorCategory.NETWORK -> R.string.fx_e_network
        FxSignInErrorCategory.BLOCKED -> R.string.fx_e_blocked
        FxSignInErrorCategory.OTHER -> 0
    }
    if (resId != 0) return ctx.getString(resId)
    val coreMessage = fxSignInCoreMessage(f)
    return if (coreMessage.isNotBlank() && !coreMessage.equals("error", ignoreCase = true)) {
        ctx.getString(R.string.fx_e_failed_with_reason, coreMessage)
    } else {
        ctx.getString(R.string.fx_e_failed)
    }
}

/** Process-wide in-memory store for Firefox location pings (survives navigation and tab switches). */
data class FxPingEntry(
    val pingMs: Long = 0L,
    val pingError: String = ""
)

object FxPingStore {
    private val _pings = MutableStateFlow<Map<String, FxPingEntry>>(emptyMap())
    val pings: StateFlow<Map<String, FxPingEntry>> = _pings.asStateFlow()

    private val _lastTestedAtMs = MutableStateFlow<Long?>(null)
    val lastTestedAtMs: StateFlow<Long?> = _lastTestedAtMs.asStateFlow()

    fun applyToLocations(list: List<FxLocation>): List<FxLocation> {
        val snapshot = _pings.value
        return list.map { loc ->
            val entry = snapshot[loc.code.uppercase(Locale.US)]
            if (entry != null) {
                loc.copy(pingMs = entry.pingMs, pingError = entry.pingError)
            } else {
                loc.copy(pingMs = 0L, pingError = "")
            }
        }
    }

    fun recordLocationResult(location: FxLocation, nowMs: Long = System.currentTimeMillis()) {
        val code = location.code.uppercase(Locale.US)
        if (code.isBlank()) return
        if (location.pingMs > 0L || location.pingError.isNotBlank()) {
            _pings.update { cur -> cur + (code to FxPingEntry(location.pingMs, location.pingError)) }
            _lastTestedAtMs.value = nowMs
        }
    }

    fun recordBatch(list: List<FxLocation>, nowMs: Long = System.currentTimeMillis()) {
        var updatedAny = false
        val next = _pings.value.toMutableMap()
        for (loc in list) {
            val code = loc.code.uppercase(Locale.US)
            if (code.isNotBlank() && (loc.pingMs > 0L || loc.pingError.isNotBlank())) {
                next[code] = FxPingEntry(loc.pingMs, loc.pingError)
                updatedAny = true
            }
        }
        if (updatedAny) {
            _pings.value = next
            _lastTestedAtMs.value = nowMs
        }
    }

    fun clearAll() {
        _pings.value = emptyMap()
        _lastTestedAtMs.value = null
    }
}

/** Encrypted local auto-backup so Firefox accounts are restored if core state is lost unexpectedly. */
object FxAutoBackup {
    private const val BACKUP_FILE = "fx_accounts_autobackup.8vbk"
    private const val KEY_FILE = ".fx_autobackup.key"
    private val lock = Any()
    private val restoreAttemptedInProcess = AtomicBoolean(false)

    private fun backupFile(ctx: Context): File = File(ctx.filesDir, BACKUP_FILE)
    private fun keyFile(ctx: Context): File = File(ctx.filesDir, KEY_FILE)

    private fun getOrCreateKey(ctx: Context): String {
        val kf = keyFile(ctx)
        val existing = runCatching { kf.readText(Charsets.UTF_8).trim() }.getOrNull()
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val generated = bytes.joinToString("") { "%02x".format(it) }
        runCatching {
            kf.parentFile?.mkdirs()
            kf.writeText(generated, Charsets.UTF_8)
        }
        return generated
    }

    fun hasBackup(ctx: Context): Boolean = synchronized(lock) {
        val f = backupFile(ctx)
        f.exists() && f.length() > 0L
    }

    fun saveZipBytes(ctx: Context, zip: ByteArray): Boolean = synchronized(lock) {
        if (!FxBackupCrypto.isZip(zip)) return@synchronized false
        val enc = FxBackupCrypto.encrypt(zip, getOrCreateKey(ctx))
        val target = backupFile(ctx)
        val tmp = File(target.parentFile, "$BACKUP_FILE.tmp")
        return@synchronized runCatching {
            target.parentFile?.mkdirs()
            tmp.writeBytes(enc)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun saveFromCore(ctx: Context, core: FirefoxCore): Boolean {
        val zip = core.backupExport() ?: return false
        return saveZipBytes(ctx, zip)
    }

    fun restoreZipBytes(ctx: Context): ByteArray? = synchronized(lock) {
        val f = backupFile(ctx)
        if (!f.exists() || f.length() <= 0L) return@synchronized null
        val blob = runCatching { f.readBytes() }.getOrNull() ?: return@synchronized null
        FxBackupCrypto.decrypt(blob, getOrCreateKey(ctx))
    }

    fun restoreIfNeeded(ctx: Context, core: FirefoxCore): Boolean {
        if (Fx.accountCount(ctx) > 0) return false
        if (!hasBackup(ctx)) return false
        if (!restoreAttemptedInProcess.compareAndSet(false, true)) return false
        val zip = restoreZipBytes(ctx) ?: return false
        val done = core.backupImport(zip)
        if (done.ok) {
            Fx.refresh(ctx)
        }
        return done.ok
    }

    /** Clears local auto-backup ONLY when the user explicitly removes the last Firefox account. */
    fun clear(ctx: Context) = synchronized(lock) {
        restoreAttemptedInProcess.set(false)
        runCatching { backupFile(ctx).delete() }
        Unit
    }
}

/** Cached location list from `fxcore` so the Locations UI is never blank on slow/offline start (metadata only; no ping persistence). */
object FxLocationCache {
    private const val KEY = "locations"

    fun load(ctx: Context): List<FxLocation> = try {
        val arr = JSONArray(ctx.getSharedPreferences("fx", Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            FxLocation(
                code = o.getString("c"),
                name = o.optString("n"),
                city = o.optString("t"),
                recommended = o.optBoolean("r"),
                pingMs = 0L,
                pingError = ""
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun save(ctx: Context, list: List<FxLocation>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("c", it.code)
                    .put("n", it.name)
                    .put("t", it.city)
                    .put("r", it.recommended)
            )
        }
        ctx.getSharedPreferences("fx", Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}
