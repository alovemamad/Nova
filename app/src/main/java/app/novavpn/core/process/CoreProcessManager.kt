package app.novavpn.core.process

import android.content.Context
import android.os.Looper
import android.os.Process as AndroidProcess
import android.os.SystemClock
import app.novavpn.core.firefox.CoreHandle
import app.novavpn.core.firefox.Fx
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.ExitCountryCatalog
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed class CoreStartResult {
    data class Ready(
        val socksPort: Int,
        val httpPort: Int?,
        val detectedEndpoint: String?,
        val internalChainPort: Int? = null,
        val detectedExitCountry: String? = null
    ) : CoreStartResult()
    data class MissingBinary(val binaryName: String, val expectedPath: String) : CoreStartResult()
    data class PortConflict(val port: Int) : CoreStartResult()
    data class TimedOut(val reason: String) : CoreStartResult()
    data class H3NoGateway(val reason: String) : CoreStartResult()
    data class HandshakeViaFailed(val reason: String) : CoreStartResult()
    data class Failed(val reason: String) : CoreStartResult()
}

internal class ConnectionResetTracker(
    private val windowMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val recentByDest = LinkedHashMap<String, MutableList<Long>>()
    private val totalRecent = ArrayDeque<Long>()
    private var lastWarnMs = 0L

    fun inspectLine(line: String, activeRouteName: String): String? {
        val kind = detectFailureKind(line) ?: return null
        val t = nowMs()
        val rawDest = extractDestination(line) ?: "unknown"
        val safeDest = InputValidators.redactSensitiveForLog(rawDest)

        val timestamps = recentByDest.getOrPut(safeDest) { mutableListOf() }
        timestamps.removeAll { t - it > windowMs }
        timestamps.add(t)

        while (totalRecent.isNotEmpty() && t - totalRecent.first() > windowMs) {
            totalRecent.removeFirst()
        }
        totalRecent.addLast(t)

        val repeatedForDest = safeDest != "unknown" && timestamps.size >= 2
        val repeatedOverall = totalRecent.size >= 3
        if ((repeatedForDest || repeatedOverall) && (t - lastWarnMs >= 5_000L)) {
            lastWarnMs = t
            val count = if (repeatedForDest) timestamps.size else totalRecent.size
            return "Repeated $kind ($count in ${windowMs / 1000}s) dest=$safeDest route=$activeRouteName"
        }
        return null
    }

    companion object {
        private val HOST_PORT_REGEX = Regex("""([a-zA-Z0-9.-]+\.[a-zA-Z]{2,}|\d{1,3}(?:\.\d{1,3}){3}):\d{2,5}""")
        private val KEY_HOST_REGEX = Regex("""(?:host|dst|dest|target|domain)[=:\s]+([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})""", RegexOption.IGNORE_CASE)

        fun detectFailureKind(line: String): String? {
            val lower = line.lowercase()
            return when {
                lower.contains("software caused connection abort") ||
                    lower.contains("econnaborted") ||
                    lower.contains("connection aborted") -> "connection abort"
                lower.contains("connection reset") || lower.contains("econnreset") || lower.contains("reset by peer") -> "connection reset"
                lower.contains("broken pipe") -> "broken pipe"
                lower.contains("unexpected eof") -> "unexpected EOF"
                lower.contains("tls handshake") -> "TLS handshake failure"
                lower.contains("i/o timeout") -> "I/O timeout"
                else -> null
            }
        }

        fun extractDestination(line: String): String? {
            KEY_HOST_REGEX.find(line)?.groupValues?.getOrNull(1)?.let { return it }
            HOST_PORT_REGEX.find(line)?.value?.let { return it }
            return null
        }
    }
}

class CoreProcessManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onUnexpectedExit: (Int, String) -> Unit,
    private val onFatalTunnelError: ((String) -> Unit)? = null,
    private val onFastWatchdogSignal: ((String) -> Unit)? = null,
    private val findHelperPids: () -> List<Int> = { findOwnHelperPidsInProc() },
    private val sendSignal: (Int, Int) -> Unit = { pid, sig -> AndroidProcess.sendSignal(pid, sig) },
    private val portFreeChecker: (String, Int) -> Boolean = { host, port -> checkTcpPortFree(host, port) },
    private val ephemeralPortAllocator: (String, Set<Int>) -> Int = { host, excluded -> allocateEphemeralTcpPort(host, excluded) },
    private val elapsedMsFn: () -> Long = { SystemClock.elapsedRealtime() },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val processStarter: ((List<String>, File, Map<String, String>) -> Process)? = null,
    private val onCoreTunnelEnded: ((String) -> Unit)? = null,
    private val onCoreReconnected: ((String) -> Unit)? = null
) {
    internal data class ManagedProcess(
        val proc: Process,
        val generation: Long,
        val intentionalStop: AtomicBoolean = AtomicBoolean(false)
    )

    private class PortConflictException(val port: Int) : RuntimeException("TCP port $port in use")
    private class H3NoUsableGatewayException(message: String) : RuntimeException(message)
    private class HandshakeViaFailedException(message: String) : RuntimeException(message)

    private val mutex = Mutex()
    private val procLock = Any()
    private val activeProcesses = mutableListOf<ManagedProcess>()
    private val readerJobs = mutableListOf<Job>()
    private val activeGeneration = AtomicLong(0L)

    @Volatile
    private var currentReadyDeferred: CompletableDeferred<Result<String?>>? = null

    @Volatile
    private var shuttingDown = false

    @Volatile
    private var activeExternalHandle: CoreHandle? = null

    @Volatile
    private var activeExternalClearedOnStop: Boolean = false

    @Volatile
    var psiphonSlot: Int = 0
        private set

    fun nativeDir(): File = File(context.applicationInfo.nativeLibraryDir)

    fun workDir(): File = File(context.filesDir, "nova_core").apply { mkdirs() }

    fun nonVpnDnsServers(): List<String> = ConnectivityHelper.nonVpnIpv4DnsServers(context)

    fun hasAliveProcess(): Boolean = synchronized(procLock) {
        val managedAlive = activeProcesses.any { runCatching { it.proc.isAlive }.getOrDefault(false) }
        val ext = activeExternalHandle
        when {
            ext != null && activeProcesses.isNotEmpty() -> managedAlive && ext.alive
            ext != null -> ext.alive
            else -> managedAlive
        }
    }

    fun attachExternalHandle(handle: CoreHandle) {
        synchronized(procLock) {
            activeExternalHandle = handle
            shuttingDown = false
        }
    }

    /**
     * Stops only the active external core handle (e.g. `libfxcore.so`) while keeping
     * all managed processes (e.g. Aether upstream) running uninterrupted.
     */
    suspend fun stopExternalHandleOnly() = withContext(Dispatchers.IO) {
        val ext = synchronized(procLock) {
            activeExternalHandle.also { activeExternalHandle = null }
        }
        Fx.session = null
        runCatching { ext?.stop() }
    }

    fun notifyExternalUnexpectedExit(code: Int, binaryName: String) {
        if (!shuttingDown) {
            LogRepository.w("CoreProcess", "$binaryName exited unexpectedly with code $code")
            onUnexpectedExit(code, binaryName)
        }
    }

    /**
     * Marks all active processes as intentionally stopping BEFORE sending SIGTERM so exit/crash
     * detectors ignore exit code 143 and do not trigger Watchdog / AutoHeal.
     */
    fun markIntentionalStop() {
        shuttingDown = true
        activeGeneration.incrementAndGet()
        synchronized(procLock) {
            activeProcesses.forEach { it.intentionalStop.set(true) }
        }
    }

    suspend fun cleanupOrphansNow() {
        killAndWaitOrphanedHelpers()
    }

    /**
     * A1: Advances the isolated Psiphon state directory slot and clears Aether state cache
     * so `via_retry` starts with a completely fresh Psiphon helper state.
     */
    fun rotatePsiphonStateForFreshRetry(workDir: File? = null) {
        psiphonSlot = (psiphonSlot + 1) % 8
        workDir?.let { AetherCoreAdapter.clearAetherStateCacheFiles(it) }
    }

    /**
     * Immediately interrupts any in-flight readiness wait and begins stopping live processes.
     * When called off the Android UI main thread, polls up to 5s (sending SIGKILL after 1.5s) until
     * managed processes and own-UID helper processes have exited.
     */
    fun forceAbort() {
        markIntentionalStop()
        currentReadyDeferred?.complete(Result.failure(CancellationException("Aborted by user")))
        val ext = synchronized(procLock) { activeExternalHandle.also { activeExternalHandle = null } }
        Fx.session = null
        val snapshot = synchronized(procLock) { activeProcesses.toList() }
        val isMainThread = runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)
        if (isMainThread) {
            ext?.let { handle ->
                scope.launch(Dispatchers.IO) { runCatching { handle.stop() } }
            }
            snapshot.forEach { managed ->
                managed.intentionalStop.set(true)
                runCatching { if (managed.proc.isAlive) managed.proc.destroy() }
            }
            findHelperPids().forEach { pid -> runCatching { sendSignal(pid, SIGTERM) } }
            scope.launch(Dispatchers.IO) {
                stopAll(killOrphans = true)
            }
            return
        }
        runCatching { ext?.stop() }
        waitForProcessesAndHelpersExitBlocking(snapshot, killOrphans = true)
    }

    suspend fun startPlan(
        plan: BuiltLaunchPlan,
        bindHost: String,
        cleanupOrphans: Boolean = true,
        debugConnections: Boolean = false,
        allowAutoReplacePorts: Boolean = true,
        rebuildPlanWithPorts: ((socksPort: Int, httpPort: Int?, internalChainPort: Int?) -> Result<BuiltLaunchPlan>)? = null,
        h3NoGatewayAbortThreshold: Int = NO_GATEWAY_ABORT_THRESHOLD,
        isPhysicalLinkHealthy: () -> Boolean = { true },
        onHandoffProgress: ((String) -> Unit)? = null,
        networkOperatorKey: String = "",
        onPsiphonStartupMeasured: ((country: String, durationMs: Long) -> Unit)? = null
    ): CoreStartResult = mutex.withLock {
        shuttingDown = true
        stopInternal(killOrphans = cleanupOrphans)

        // Pre-check all required native binaries for every stage
        for (stage in plan.stages) {
            for (binFile in stage.preflightBinaries) {
                if (!binFile.exists() || !binFile.canExecute()) {
                    LogRepository.e("CoreProcess", "Missing or non-executable binary: ${binFile.name} at ${binFile.absolutePath}")
                    return@withLock CoreStartResult.MissingBinary(binFile.name, binFile.absolutePath)
                }
            }
        }

        // Check TCP ports: poll up to 8s if busy, and auto-replace when port was auto-chosen.
        var currentSocksPort = plan.finalSocksPort
        var currentHttpPort = plan.finalHttpPort
        var currentInternalPort = plan.internalChainPort
        val reservedPorts = mutableSetOf<Int>().apply {
            add(currentSocksPort)
            currentHttpPort?.let(::add)
            currentInternalPort?.let(::add)
        }
        var portsChanged = false
        var killedOrphansDuringWait = false

        suspend fun resolvePort(host: String, port: Int): Result<Pair<Int, Boolean>> {
            if (portFreeChecker(host, port)) {
                return Result.success(port to false)
            }
            val waitStart = elapsedMsFn()
            if (cleanupOrphans && !killedOrphansDuringWait) {
                killedOrphansDuringWait = true
                findHelperPids().forEach { pid ->
                    LogRepository.w("CoreProcess", "Killing leftover helper PID $pid while waiting on busy port $port")
                    runCatching { sendSignal(pid, SIGKILL) }
                }
            }
            while ((elapsedMsFn() - waitStart) < PORT_FREE_WAIT_MS) {
                delayFn(PORT_FREE_POLL_MS)
                if (portFreeChecker(host, port)) {
                    val waited = (elapsedMsFn() - waitStart).coerceAtLeast(1L)
                    LogRepository.i("CoreProcess", "port $port busy, waited $waited ms")
                    return Result.success(port to false)
                }
            }
            if (!allowAutoReplacePorts) {
                LogRepository.e("CoreProcess", "TCP port conflict on port $port")
                return Result.failure(PortConflictException(port))
            }
            val replacement = runCatching { ephemeralPortAllocator(host, reservedPorts) }.getOrElse {
                return Result.failure(PortConflictException(port))
            }
            reservedPorts += replacement
            LogRepository.w("CoreProcess", "port $port busy, using $replacement")
            return Result.success(replacement to true)
        }

        val socksResolved = resolvePort(bindHost, currentSocksPort)
        if (socksResolved.isFailure) {
            val conflictPort = (socksResolved.exceptionOrNull() as? PortConflictException)?.port ?: currentSocksPort
            return@withLock CoreStartResult.PortConflict(conflictPort)
        }
        socksResolved.getOrThrow().let { (port, replaced) ->
            if (replaced) {
                currentSocksPort = port
                portsChanged = true
            }
        }

        if (currentHttpPort != null) {
            val httpResolved = resolvePort(bindHost, currentHttpPort)
            if (httpResolved.isFailure) {
                val conflictPort = (httpResolved.exceptionOrNull() as? PortConflictException)?.port ?: currentHttpPort
                return@withLock CoreStartResult.PortConflict(conflictPort)
            }
            httpResolved.getOrThrow().let { (port, replaced) ->
                if (replaced) {
                    currentHttpPort = port
                    portsChanged = true
                }
            }
        }

        if (currentInternalPort != null) {
            val internalResolved = resolvePort("127.0.0.1", currentInternalPort)
            if (internalResolved.isFailure) {
                val conflictPort = (internalResolved.exceptionOrNull() as? PortConflictException)?.port ?: currentInternalPort
                return@withLock CoreStartResult.PortConflict(conflictPort)
            }
            internalResolved.getOrThrow().let { (port, replaced) ->
                if (replaced) {
                    currentInternalPort = port
                    portsChanged = true
                }
            }
        }

        val effectivePlan = if (portsChanged) {
            if (rebuildPlanWithPorts != null) {
                val rebuilt = rebuildPlanWithPorts(currentSocksPort, currentHttpPort, currentInternalPort)
                if (rebuilt.isFailure) {
                    return@withLock CoreStartResult.Failed(
                        rebuilt.exceptionOrNull()?.message ?: "Failed to rebuild launch plan with replacement ports"
                    )
                }
                rebuilt.getOrThrow()
            } else {
                rewritePlanPorts(plan, bindHost, currentSocksPort, currentHttpPort, currentInternalPort)
            }
        } else {
            plan
        }

        val myGeneration = activeGeneration.incrementAndGet()
        shuttingDown = false
        val lastDetectedEndpoint = AtomicReference<String?>(null)
        val lastPsiphonExitCountry = AtomicReference<String?>(null)
        val lastGoolExitCountry = AtomicReference<String?>(null)
        val lastWireguardExitCountry = AtomicReference<String?>(null)
        val lastMasqueExitCountry = AtomicReference<String?>(null)
        val lastFirefoxExitCountry = AtomicReference<String?>(null)
        val isPsiphonRoute = effectivePlan.effectiveRoute == RouteChain.AETHER_PSIPHON ||
            effectivePlan.effectiveRoute == RouteChain.PSIPHON_ONLY ||
            effectivePlan.effectiveRoute == RouteChain.PSIPHON_REVERSE ||
            effectivePlan.stages.any {
                it.readinessStrategy == ReadinessStrategy.AETHER_PSIPHON_CHAIN ||
                    it.readinessStrategy == ReadinessStrategy.PSIPHON_ONLY
            }
        val isGoolRoute = effectivePlan.stages.any { it.args.contains("--gool") }
        val isWireguardRoute = effectivePlan.stages.any {
            it.args.contains("--wg") || it.args.contains("wireguard")
        }
        val isFirefoxRoute = RouteChain.isFirefoxRoute(effectivePlan.effectiveRoute) ||
            effectivePlan.stages.any { it.readinessStrategy == ReadinessStrategy.FIREFOX }

        for (stage in effectivePlan.stages) {
            if (shuttingDown || activeGeneration.get() != myGeneration) {
                stopInternal(killOrphans = cleanupOrphans)
                return@withLock CoreStartResult.Failed("Cancelled before starting ${stage.adapter.id}")
            }

            val stageName = stage.adapter.id
            val readyDeferred = CompletableDeferred<Result<String?>>()
            currentReadyDeferred = readyDeferred
            val stageReady = AtomicBoolean(false)
            val aetherValidatedSignal = AtomicBoolean(false)
            val psiphonOrTorSignal = AtomicBoolean(false)
            val aetherValidatedElapsedMs = AtomicLong(0L)
            val startElapsedMs = elapsedMsFn()
            val readinessDeadlineMs = startElapsedMs + stage.readinessTimeoutMs
            val lastErrorLine = AtomicReference<String?>(null)
            val exitCountryMismatchLine = AtomicReference<String?>(null)
            val isH3Stage = stage.adapter == AetherCoreAdapter && stage.args.contains("--h3")
            val effectiveAbortThreshold = h3NoGatewayAbortThreshold.coerceAtLeast(1)
            val noGatewayCount = java.util.concurrent.atomic.AtomicInteger(0)
            val effectiveDir = (effectivePlan.workDir ?: workDir()).apply { mkdirs() }

            // Log the Aether command line once per attempt (redacting secrets and summarizing huge route CSVs).
            val rawArgs = stage.args.drop(1)
            val summarizedArgs = buildList(rawArgs.size) {
                var i = 0
                while (i < rawArgs.size) {
                    val tok = rawArgs[i]
                    if ((tok == "--route-direct" || tok == "--route-block") && i + 1 < rawArgs.size) {
                        val csv = rawArgs[i + 1]
                        val count = csv.split(',').count { it.isNotBlank() }
                        val kb = csv.toByteArray(Charsets.UTF_8).size / 1024.0
                        add(tok)
                        add("<$count rules, ${String.format(java.util.Locale.US, "%.1f", kb)} KB>")
                        i += 2
                    } else {
                        add(InputValidators.redactSensitiveForLog(tok))
                        i++
                    }
                }
            }
            val sanitizedCmdArgs = summarizedArgs.joinToString(" ")
            LogRepository.i("CoreProcess", "exec: aether $sanitizedCmdArgs")

            val proc = try {
                val starter = processStarter
                if (starter != null) {
                    withContext(Dispatchers.IO) { starter(stage.args, effectiveDir, stage.envVars) }
                } else {
                    val pb = ProcessBuilder(stage.args)
                        .directory(effectiveDir)
                        .redirectErrorStream(true)
                    pb.environment()["HOME"] = effectiveDir.absolutePath
                    pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
                    stage.envVars.forEach { (k, v) -> pb.environment()[k] = v }
                    withContext(Dispatchers.IO) { pb.start() }
                }
            } catch (e: Exception) {
                currentReadyDeferred = null
                stopInternal(killOrphans = cleanupOrphans)
                return@withLock CoreStartResult.Failed("Failed to launch $stageName: ${e.message}")
            }

            val managed = ManagedProcess(proc, myGeneration)
            synchronized(procLock) {
                activeProcesses.add(managed)
            }

            if (shuttingDown || activeGeneration.get() != myGeneration) {
                currentReadyDeferred = null
                stopInternal(killOrphans = cleanupOrphans)
                return@withLock CoreStartResult.Failed("Aborted during launch of $stageName")
            }

            val resetTracker = if (debugConnections) ConnectionResetTracker() else null
            val psiphonCountryForHealth = run {
                var cc = ""
                var i = 0
                while (i + 1 < rawArgs.size) {
                    if (rawArgs[i] == "--psiphon-region" || rawArgs[i] == "--handshake-via") {
                        cc = rawArgs[i + 1].trim().uppercase()
                        break
                    }
                    i++
                }
                cc
            }
            val handshakeWatchdog = PsiphonHandshakeWatchdog(
                initialTimeoutMs = 15_000L,
                extendedTimeoutMs = 18_000L,
                maxTimeoutMs = 18_000L
            )
            var handshakeTimerJob: Job? = null
            val job = scope.launch(Dispatchers.IO) {
                var readySignaled = false
                var fatalSignaled = false
                var sawTunnelEnded = false
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (isActive) {
                            line = reader.readLine() ?: break
                            if (line.contains("unable to determine ipv6 route", ignoreCase = true)) {
                                LogRepository.d(stageName, line)
                            } else {
                                LogRepository.i(stageName, line)
                            }
                            when (handshakeWatchdog.onLine(line, elapsedMsFn())) {
                                HandshakeWatchdogAction.START_TIMER -> {
                                    handshakeTimerJob?.cancel()
                                    handshakeTimerJob = scope.launch(Dispatchers.IO) {
                                        while (isActive) {
                                            val rem = handshakeWatchdog.remainingBudgetMs(elapsedMsFn())
                                            if (rem > 0L) {
                                                delayFn(rem)
                                                continue
                                            }
                                            if (handshakeWatchdog.onTimerExpired(elapsedMsFn()) == HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA) {
                                                val effSec = handshakeWatchdog.effectiveTimeoutMs / 1000L
                                                val healthNetKey = networkOperatorKey.ifBlank { effectivePlan.effectiveRoute.name }
                                                app.novavpn.core.net.diag.NetworkKnowledgeStore.markPsiphonSlow(
                                                    networkKey = healthNetKey,
                                                    country = psiphonCountryForHealth,
                                                    evidence = "helper_timeout_${effSec}s"
                                                )
                                                LogRepository.w(
                                                    "CoreProcess",
                                                    "Psiphon handshake helper not up in ${effSec}s; triggering country-first fallback"
                                                )
                                                readyDeferred.complete(
                                                    Result.failure(HandshakeViaFailedException("Psiphon handshake helper not up in ${effSec}s"))
                                                )
                                            }
                                            break
                                        }
                                    }
                                }
                                HandshakeWatchdogAction.EXTEND_TIMER -> {
                                    LogRepository.i(
                                        "CoreProcess",
                                        "Budget extended reason=handoff_progress stage=psiphon_can_leave_from newBudgetMs=${handshakeWatchdog.effectiveTimeoutMs}"
                                    )
                                }
                                HandshakeWatchdogAction.CANCEL_TIMER -> {
                                    handshakeWatchdog.elapsedSinceStart(elapsedMsFn())?.let { startupMs ->
                                        val healthNetKey = networkOperatorKey.ifBlank { effectivePlan.effectiveRoute.name }
                                        PsiphonHealthTracker.recordStartupMs(
                                            networkKey = healthNetKey,
                                            country = psiphonCountryForHealth,
                                            durationMs = startupMs
                                        )
                                        if (startupMs > PsiphonHealthTracker.SLOW_THRESHOLD_MS) {
                                            app.novavpn.core.net.diag.NetworkKnowledgeStore.markPsiphonSlow(
                                                networkKey = healthNetKey,
                                                country = psiphonCountryForHealth,
                                                evidence = "helper_up_${startupMs}ms"
                                            )
                                        }
                                        onPsiphonStartupMeasured?.invoke(psiphonCountryForHealth, startupMs)
                                        LogRepository.i(
                                            "CoreProcess",
                                            "Psiphon startup recorded net=$healthNetKey country=${psiphonCountryForHealth.ifEmpty { "NONE" }} ms=$startupMs medianMs=${PsiphonHealthTracker.medianStartupMs(healthNetKey, psiphonCountryForHealth)} slow=${PsiphonHealthTracker.isSlow(healthNetKey, psiphonCountryForHealth)}"
                                        )
                                    }
                                    handshakeTimerJob?.cancel()
                                    handshakeTimerJob = null
                                }
                                HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA -> {
                                    handshakeTimerJob?.cancel()
                                    handshakeTimerJob = null
                                    val healthNetKey = networkOperatorKey.ifBlank { effectivePlan.effectiveRoute.name }
                                    app.novavpn.core.net.diag.NetworkKnowledgeStore.markPsiphonSlow(
                                        networkKey = healthNetKey,
                                        country = psiphonCountryForHealth,
                                        evidence = "helper_fetch_failed"
                                    )
                                    LogRepository.w(
                                        "CoreProcess",
                                        "Psiphon handshake helper failed to fetch server list; triggering country-first fallback"
                                    )
                                    readyDeferred.complete(
                                        Result.failure(HandshakeViaFailedException("Psiphon handshake helper failed to fetch server list"))
                                    )
                                    break
                                }
                                HandshakeWatchdogAction.NONE -> Unit
                            }
                            if (stageName == AetherCoreAdapter.id &&
                                !readySignaled &&
                                line.contains("did not carry over to this line in time", ignoreCase = true)
                            ) {
                                handshakeTimerJob?.cancel()
                                handshakeTimerJob = null
                                LogRepository.w(
                                    "CoreProcess",
                                    "Handoff failed to carry over on cached gateway; aborting fast for fresh scan retry"
                                )
                                readyDeferred.complete(
                                    Result.failure(HandshakeViaFailedException("handoff: the connection did not carry over to this line in time"))
                                )
                                break
                            }
                            if (stageName == AetherCoreAdapter.id) {
                                AetherCoreAdapter.captureVersionFromLine(line)
                                ExitCountryCatalog.parsePsiphonCanLeaveFromLine(line, context)
                            }
                            if (AetherCoreAdapter.isPsiphonDatastoreError(line)) {
                                psiphonSlot = (psiphonSlot + 1) % 8
                            }
                            if (AetherCoreAdapter.isExitCountryMismatchLine(line)) {
                                exitCountryMismatchLine.compareAndSet(
                                    null,
                                    InputValidators.redactSensitiveForLog(line.trim())
                                )
                            }
                            if (line.contains("Error:", ignoreCase = true) ||
                                line.contains("[-]", ignoreCase = false) ||
                                line.contains("error", ignoreCase = true)
                            ) {
                                lastErrorLine.set(InputValidators.redactSensitiveForLog(line.trim()))
                            }
                            if (resetTracker != null) {
                                resetTracker.inspectLine(line, effectivePlan.effectiveRoute.name)?.let { warnMsg ->
                                    LogRepository.w("ConnReset", warnMsg)
                                }
                            }

                            stage.adapter.extractEndpoint(line)?.let { ep ->
                                lastDetectedEndpoint.set(ep)
                            }
                            AetherCoreAdapter.extractExitCountryWithSource(line)?.let { (src, cc) ->
                                when (src) {
                                    AetherCoreAdapter.ExitLogSource.PSIPHON_TUNNEL -> lastPsiphonExitCountry.set(cc)
                                    AetherCoreAdapter.ExitLogSource.GOOL -> lastGoolExitCountry.set(cc)
                                    AetherCoreAdapter.ExitLogSource.WIREGUARD -> lastWireguardExitCountry.set(cc)
                                    AetherCoreAdapter.ExitLogSource.MASQUE -> lastMasqueExitCountry.set(cc)
                                    AetherCoreAdapter.ExitLogSource.FIREFOX -> lastFirefoxExitCountry.set(cc)
                                }
                                LogRepository.i("ExitCountry", "Detected exit country from core log: $cc (source=${src.name})")
                            } ?: stage.adapter.extractExitCountry(line)?.let { cc ->
                                if (stage.readinessStrategy == ReadinessStrategy.FIREFOX) {
                                    lastFirefoxExitCountry.set(cc)
                                } else {
                                    lastMasqueExitCountry.set(cc)
                                }
                                LogRepository.i("ExitCountry", "Detected exit country from stage log: $cc (stage=$stageName)")
                            }

                            if (!readySignaled && stageReady.get()) {
                                readySignaled = true
                            }

                            if (!readySignaled) {
                                if (onHandoffProgress != null) {
                                    app.novavpn.core.tun.RouteTimeoutBudgets.detectHandoffProgressStage(line)?.let { progressStage ->
                                        onHandoffProgress(progressStage)
                                    }
                                }
                                if (isH3Stage) {
                                    if (AetherCoreAdapter.isValidationProgressLine(line)) {
                                        noGatewayCount.set(0)
                                    } else if (AetherCoreAdapter.isNoUsableMasqueGatewayLine(line)) {
                                        if (!isPhysicalLinkHealthy()) {
                                            LogRepository.i(
                                                "CoreProcess",
                                                "Ignoring 'no usable MASQUE gateway found' while physical link is down/unvalidated"
                                            )
                                        } else {
                                            val hits = noGatewayCount.incrementAndGet()
                                            LogRepository.w(
                                                "CoreProcess",
                                                "H3 MASQUE no usable gateway ($hits/$effectiveAbortThreshold)"
                                            )
                                            if (hits >= effectiveAbortThreshold) {
                                                val summary = InputValidators.redactSensitiveForLog(line.trim())
                                                LogRepository.w(
                                                    "CoreProcess",
                                                    "Aborting fruitless H3 attempt after $hits consecutive 'no usable MASQUE gateway found' lines"
                                                )
                                                readyDeferred.complete(Result.failure(H3NoUsableGatewayException(summary)))
                                                break
                                            }
                                        }
                                    }
                                }
                                if (AetherCoreAdapter.isReadinessLine(line)) {
                                    if (aetherValidatedSignal.compareAndSet(false, true)) {
                                        aetherValidatedElapsedMs.set(elapsedMsFn())
                                    }
                                }
                                when (stage.readinessStrategy) {
                                    ReadinessStrategy.AETHER -> {
                                        val customMatch = stage.readinessMatcher?.invoke(line) == true
                                        if (customMatch || AetherCoreAdapter.isReadinessLine(line)) {
                                            psiphonOrTorSignal.set(true)
                                        }
                                    }
                                    ReadinessStrategy.PSIPHON_ONLY -> {
                                        if (AetherCoreAdapter.isPsiphonReadinessLine(line)) {
                                            psiphonOrTorSignal.set(true)
                                        }
                                    }
                                    ReadinessStrategy.AETHER_PSIPHON_CHAIN -> {
                                        if (AetherCoreAdapter.isPsiphonReadinessLine(line)) {
                                            psiphonOrTorSignal.set(true)
                                        }
                                    }
                                    ReadinessStrategy.TOR -> {
                                        if (AetherCoreAdapter.isTorReadinessLine(line)) {
                                            psiphonOrTorSignal.set(true)
                                        }
                                    }
                                    ReadinessStrategy.FIREFOX -> {
                                        if (stage.readinessMatcher?.invoke(line) == true) {
                                            psiphonOrTorSignal.set(true)
                                        }
                                    }
                                }
                            } else if (!managed.intentionalStop.get() &&
                                !shuttingDown &&
                                managed.generation == activeGeneration.get()
                            ) {
                                if (!fatalSignaled && AetherCoreAdapter.isFatalTunnelLine(line)) {
                                    fatalSignaled = true
                                    val summary = InputValidators.redactSensitiveForLog(line.trim())
                                    LogRepository.w("CoreProcess", "Detected fatal tunnel error: $summary")
                                    onFatalTunnelError?.invoke(summary)
                                } else if (AetherCoreAdapter.isFastWatchdogSignal(line)) {
                                    val summary = InputValidators.redactSensitiveForLog(line.trim())
                                    LogRepository.w("CoreProcess", "Detected fast watchdog signal: $summary")
                                    onFastWatchdogSignal?.invoke(summary)
                                } else if (AetherCoreAdapter.isMasqueTunnelEndedLine(line)) {
                                    sawTunnelEnded = true
                                    val summary = InputValidators.redactSensitiveForLog(line.trim())
                                    LogRepository.w("CoreEvent", "MASQUE tunnel ended: $summary")
                                    onCoreTunnelEnded?.invoke(summary)
                                } else if (AetherCoreAdapter.isCoreSelfReconnectLine(line) &&
                                    (sawTunnelEnded || line.contains("moved to this line", ignoreCase = true))
                                ) {
                                    sawTunnelEnded = false
                                    val summary = InputValidators.redactSensitiveForLog(line.trim())
                                    LogRepository.i("CoreEvent", "Core self-reconnected: $summary")
                                    onCoreReconnected?.invoke(summary)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    val isReady = readySignaled || stageReady.get()
                    if (!managed.intentionalStop.get() &&
                        !shuttingDown &&
                        managed.generation == activeGeneration.get() &&
                        !isReady
                    ) {
                        readyDeferred.complete(Result.failure(e))
                    }
                }

                val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                val why = when (code) {
                    137 -> " (SIGKILL)"
                    139 -> " (SIGSEGV)"
                    134 -> " (SIGABRT)"
                    143 -> " (SIGTERM)"
                    else -> ""
                }
                val isCurrentGeneration = !managed.intentionalStop.get() &&
                    !shuttingDown &&
                    managed.generation == activeGeneration.get()
                val isReady = readySignaled || stageReady.get()
                if (!isReady) {
                    val errorDetail = exitCountryMismatchLine.get() ?: lastErrorLine.get()
                    val detail = errorDetail?.let { ": $it" } ?: ""
                    readyDeferred.complete(
                        Result.failure(IllegalStateException("$stageName exited before ready (code=$code$why)$detail"))
                    )
                } else if (isCurrentGeneration) {
                    LogRepository.w("CoreProcess", "$stageName exited unexpectedly with code $code$why")
                    onUnexpectedExit(code, stageName)
                }
            }

            // Active 8VPN readiness watcher: enforces log readiness + port open (+ Psiphon 60s fallback / Tor SOCKS5 probe).
            val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
            val probeJob = scope.launch(Dispatchers.IO) {
                while (isActive && !readyDeferred.isCompleted && !shuttingDown && managed.generation == activeGeneration.get()) {
                    val now = elapsedMsFn()
                    if (now >= readinessDeadlineMs) break
                    val elapsed = now - startElapsedMs

                    val logConditionMet = when (stage.readinessStrategy) {
                        ReadinessStrategy.AETHER ->
                            aetherValidatedSignal.get() || psiphonOrTorSignal.get()
                        ReadinessStrategy.PSIPHON_ONLY ->
                            psiphonOrTorSignal.get() || elapsed >= AetherCommandBuilder.PSIPHON_WAIT_FALLBACK_MS
                        ReadinessStrategy.AETHER_PSIPHON_CHAIN -> {
                            val aetherAt = aetherValidatedElapsedMs.get()
                            psiphonOrTorSignal.get() ||
                                (aetherValidatedSignal.get() && aetherAt > 0L && (now - aetherAt) >= AetherCommandBuilder.PSIPHON_WAIT_FALLBACK_MS)
                        }
                        ReadinessStrategy.TOR,
                        ReadinessStrategy.FIREFOX ->
                            psiphonOrTorSignal.get()
                    }

                    if (logConditionMet && isTcpPortAccepting(probeHost, effectivePlan.finalSocksPort)) {
                        if (stage.readinessStrategy == ReadinessStrategy.TOR) {
                            if (probeThroughSocks5(probeHost, effectivePlan.finalSocksPort, timeoutMs = 8_000)) {
                                if (readyDeferred.complete(Result.success(lastDetectedEndpoint.get()))) {
                                    stageReady.set(true)
                                }
                                break
                            }
                            delay(1_500L)
                        } else {
                            // For Psiphon-based routes, give the inner `psiphon through the tunnel exit:`
                            // log up to 3s after readiness before resolving so outer MASQUE exit is never mistaken as final.
                            if ((stage.readinessStrategy == ReadinessStrategy.AETHER_PSIPHON_CHAIN ||
                                    stage.readinessStrategy == ReadinessStrategy.PSIPHON_ONLY) &&
                                lastPsiphonExitCountry.get() == null
                            ) {
                                val waitExitDeadline = minOf(readinessDeadlineMs, elapsedMsFn() + 3_000L)
                                while (isActive &&
                                    !readyDeferred.isCompleted &&
                                    lastPsiphonExitCountry.get() == null &&
                                    elapsedMsFn() < waitExitDeadline
                                ) {
                                    delay(150L)
                                }
                            }
                            if (readyDeferred.complete(Result.success(lastDetectedEndpoint.get()))) {
                                stageReady.set(true)
                            }
                            break
                        }
                    } else {
                        delay(150L)
                    }
                }
            }

            synchronized(procLock) {
                readerJobs.add(job)
                readerJobs.add(probeJob)
            }

            val remainingMs = (readinessDeadlineMs - elapsedMsFn()).coerceAtLeast(1L)
            val readyResult = withTimeoutOrNull(remainingMs) { readyDeferred.await() }
            probeJob.cancel()
            handshakeTimerJob?.cancel()
            currentReadyDeferred = null

            if (readyResult == null) {
                stopInternal(killOrphans = cleanupOrphans)
                val mismatch = exitCountryMismatchLine.get()
                val timeoutMsg = if (mismatch != null) {
                    "$stageName timed out waiting for readiness: $mismatch"
                } else {
                    "$stageName timed out waiting for readiness"
                }
                return@withLock CoreStartResult.TimedOut(timeoutMsg)
            }
            if (readyResult.isFailure) {
                val ex = readyResult.exceptionOrNull()
                stopInternal(killOrphans = cleanupOrphans)
                if (ex is H3NoUsableGatewayException) {
                    return@withLock CoreStartResult.H3NoGateway(ex.message ?: "no usable MASQUE gateway found")
                }
                if (ex is HandshakeViaFailedException) {
                    return@withLock CoreStartResult.HandshakeViaFailed(ex.message ?: "Psiphon handshake helper failed")
                }
                val msg = ex?.message ?: "$stageName failed to start"
                return@withLock CoreStartResult.Failed(msg)
            }
        }

        val resolvedFinalExitCountry = when {
            isPsiphonRoute -> lastPsiphonExitCountry.get()
            isGoolRoute -> lastGoolExitCountry.get() ?: lastMasqueExitCountry.get()
            isWireguardRoute -> lastWireguardExitCountry.get() ?: lastMasqueExitCountry.get()
            isFirefoxRoute -> lastFirefoxExitCountry.get()
            else -> lastMasqueExitCountry.get() ?: lastGoolExitCountry.get() ?: lastWireguardExitCountry.get()
        }
        CoreStartResult.Ready(
            socksPort = effectivePlan.finalSocksPort,
            httpPort = effectivePlan.finalHttpPort,
            detectedEndpoint = lastDetectedEndpoint.get(),
            internalChainPort = effectivePlan.internalChainPort,
            detectedExitCountry = resolvedFinalExitCountry
        )
    }

    suspend fun stopAll(killOrphans: Boolean = true) = mutex.withLock {
        markIntentionalStop()
        currentReadyDeferred?.complete(Result.failure(CancellationException("Stopped")))
        stopInternal(killOrphans = killOrphans)
    }

    private suspend fun stopInternal(killOrphans: Boolean = true) = withContext(Dispatchers.IO) {
        activeGeneration.incrementAndGet()
        val (procs, jobs, ext) = synchronized(procLock) {
            val p = activeProcesses.toList()
            val j = readerJobs.toList()
            val e = activeExternalHandle
            activeProcesses.clear()
            readerJobs.clear()
            activeExternalHandle = null
            Triple(p, j, e)
        }
        Fx.session = null
        runCatching { ext?.stop() }
        waitForProcessesAndHelpersExit(procs, killOrphans = killOrphans)
        jobs.forEach { it.cancel() }
        withTimeoutOrNull(600L) {
            jobs.forEach { it.join() }
        }
    }

    private suspend fun killAndWaitOrphanedHelpers() = withContext(Dispatchers.IO) {
        waitForProcessesAndHelpersExit(emptyList(), killOrphans = true)
    }

    private suspend fun waitForProcessesAndHelpersExit(
        procs: List<ManagedProcess>,
        killOrphans: Boolean
    ) {
        val stopStartMs = elapsedMsFn()
        val termSentHelpers = HashSet<Int>()
        val killedHelpers = HashSet<Int>()
        var sigkillSentToManaged = false

        procs.forEach { managed ->
            managed.intentionalStop.set(true)
            runCatching {
                if (managed.proc.isAlive) managed.proc.destroy()
            }
        }

        if (killOrphans) {
            findHelperPids().forEach { pid ->
                if (termSentHelpers.add(pid)) {
                    runCatching { sendSignal(pid, SIGTERM) }
                }
            }
        }

        while (true) {
            val elapsed = (elapsedMsFn() - stopStartMs).coerceAtLeast(0L)
            val aliveManaged = procs.filter { runCatching { it.proc.isAlive }.getOrDefault(false) }
            val aliveHelpers = if (killOrphans) findHelperPids() else emptyList()

            if (aliveManaged.isEmpty() && aliveHelpers.isEmpty()) {
                break
            }
            if (elapsed >= TOTAL_STOP_WAIT_MS) {
                // Best-effort final SIGKILL before giving up at 5s
                aliveManaged.forEach { runCatching { it.proc.destroyForcibly() } }
                aliveHelpers.forEach { pid ->
                    LogRepository.w("CoreProcess", "Killing orphaned helper PID $pid with SIGKILL")
                    runCatching { sendSignal(pid, SIGKILL) }
                    killedHelpers.add(pid)
                }
                break
            }
            if (elapsed >= GRACEFUL_STOP_WAIT_MS) {
                if (!sigkillSentToManaged) {
                    sigkillSentToManaged = true
                    aliveManaged.forEach { runCatching { it.proc.destroyForcibly() } }
                }
                if (killOrphans) {
                    aliveHelpers.forEach { pid ->
                        if (killedHelpers.add(pid)) {
                            LogRepository.w("CoreProcess", "Killing orphaned helper PID $pid with SIGKILL")
                            runCatching { sendSignal(pid, SIGKILL) }
                        }
                    }
                }
            }
            delayFn(STOP_POLL_MS)
        }

        procs.forEach { managed ->
            runCatching { managed.proc.inputStream.close() }
            runCatching { managed.proc.errorStream.close() }
            runCatching { managed.proc.outputStream.close() }
        }

        val totalMs = (elapsedMsFn() - stopStartMs).coerceAtLeast(0L)
        if (procs.isNotEmpty() || killedHelpers.isNotEmpty() || termSentHelpers.isNotEmpty()) {
            LogRepository.i("CoreProcess", "stop complete in $totalMs ms (helpers killed: ${killedHelpers.size})")
        }
    }

    private fun waitForProcessesAndHelpersExitBlocking(
        procs: List<ManagedProcess>,
        killOrphans: Boolean
    ) {
        val stopStartMs = elapsedMsFn()
        val termSentHelpers = HashSet<Int>()
        val killedHelpers = HashSet<Int>()
        var sigkillSentToManaged = false

        procs.forEach { managed ->
            managed.intentionalStop.set(true)
            runCatching { if (managed.proc.isAlive) managed.proc.destroy() }
        }

        if (killOrphans) {
            findHelperPids().forEach { pid ->
                if (termSentHelpers.add(pid)) {
                    runCatching { sendSignal(pid, SIGTERM) }
                }
            }
        }

        while (true) {
            val elapsed = (elapsedMsFn() - stopStartMs).coerceAtLeast(0L)
            val aliveManaged = procs.filter { runCatching { it.proc.isAlive }.getOrDefault(false) }
            val aliveHelpers = if (killOrphans) findHelperPids() else emptyList()

            if (aliveManaged.isEmpty() && aliveHelpers.isEmpty()) break
            if (elapsed >= TOTAL_STOP_WAIT_MS) {
                aliveManaged.forEach { runCatching { it.proc.destroyForcibly() } }
                aliveHelpers.forEach { pid ->
                    LogRepository.w("CoreProcess", "Killing orphaned helper PID $pid with SIGKILL")
                    runCatching { sendSignal(pid, SIGKILL) }
                    killedHelpers.add(pid)
                }
                break
            }
            if (elapsed >= GRACEFUL_STOP_WAIT_MS) {
                if (!sigkillSentToManaged) {
                    sigkillSentToManaged = true
                    aliveManaged.forEach { runCatching { it.proc.destroyForcibly() } }
                }
                if (killOrphans) {
                    aliveHelpers.forEach { pid ->
                        if (killedHelpers.add(pid)) {
                            LogRepository.w("CoreProcess", "Killing orphaned helper PID $pid with SIGKILL")
                            runCatching { sendSignal(pid, SIGKILL) }
                        }
                    }
                }
            }
            runCatching { Thread.sleep(STOP_POLL_MS) }
        }
        val totalMs = (elapsedMsFn() - stopStartMs).coerceAtLeast(0L)
        if (procs.isNotEmpty() || killedHelpers.isNotEmpty() || termSentHelpers.isNotEmpty()) {
            LogRepository.i("CoreProcess", "stop complete in $totalMs ms (helpers killed: ${killedHelpers.size})")
        }
    }

    private fun rewritePlanPorts(
        plan: BuiltLaunchPlan,
        bindHost: String,
        newSocksPort: Int,
        newHttpPort: Int?,
        newInternalPort: Int?
    ): BuiltLaunchPlan {
        val usesChain = plan.internalChainPort != null
        val isReverse = plan.effectiveRoute == app.novavpn.domain.model.RouteChain.PSIPHON_REVERSE ||
            plan.effectiveRoute == app.novavpn.domain.model.RouteChain.TOR_REVERSE
        val updatedStages = plan.stages.map { stage ->
            val args = stage.args.toMutableList()
            fun replaceFlag(flag: String, value: String) {
                val idx = args.indexOf(flag)
                if (idx >= 0 && idx + 1 < args.size) {
                    args[idx + 1] = value
                }
            }
            if (usesChain && newInternalPort != null) {
                if (isReverse) {
                    replaceFlag("--bind", "$bindHost:$newSocksPort")
                    newHttpPort?.let { replaceFlag("--http-proxy", "$bindHost:$it") }
                    replaceFlag("--psiphon-bind", "127.0.0.1:$newInternalPort")
                    replaceFlag("--tor-bind", "127.0.0.1:$newInternalPort")
                } else {
                    replaceFlag("--bind", "127.0.0.1:$newInternalPort")
                    replaceFlag("--psiphon-bind", "$bindHost:$newSocksPort")
                    replaceFlag("--tor-bind", "$bindHost:$newSocksPort")
                    newHttpPort?.let {
                        replaceFlag("--psiphon-http", "$bindHost:$it")
                        replaceFlag("--tor-http", "$bindHost:$it")
                    }
                }
            } else {
                replaceFlag("--bind", "$bindHost:$newSocksPort")
                newHttpPort?.let { replaceFlag("--http-proxy", "$bindHost:$it") }
            }
            stage.copy(args = args)
        }
        return plan.copy(
            stages = updatedStages,
            finalSocksPort = newSocksPort,
            finalHttpPort = newHttpPort,
            internalChainPort = newInternalPort
        )
    }

    private fun isTcpPortAccepting(host: String, port: Int): Boolean = try {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), 150)
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Performs a lightweight SOCKS5 CONNECT + HTTP generate_204 probe through Tor's SOCKS5 port
     * to confirm the circuit passes traffic before reporting Tor Ready.
     */
    private fun probeThroughSocks5(socksHost: String, socksPort: Int, timeoutMs: Int): Boolean = try {
        Socket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(socksHost, socksPort), 2_000)
            val out = socket.getOutputStream()
            val inp = socket.getInputStream()

            // SOCKS5 no-auth greeting
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greetResp = ByteArray(2)
            if (inp.read(greetResp) != 2 || greetResp[0] != 0x05.toByte() || greetResp[1] != 0x00.toByte()) {
                return false
            }

            // SOCKS5 CONNECT domain: cp.cloudflare.com:80
            val hostBytes = "cp.cloudflare.com".toByteArray(StandardCharsets.US_ASCII)
            val req = ByteArray(7 + hostBytes.size)
            req[0] = 0x05
            req[1] = 0x01 // CONNECT
            req[2] = 0x00
            req[3] = 0x03 // DOMAINNAME
            req[4] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
            req[5 + hostBytes.size] = 0x00
            req[6 + hostBytes.size] = 80.toByte()
            out.write(req)
            out.flush()

            val connResp = ByteArray(10)
            if (inp.read(connResp) < 4 || connResp[0] != 0x05.toByte() || connResp[1] != 0x00.toByte()) {
                return false
            }

            val httpReq = "GET /generate_204 HTTP/1.1\r\nHost: cp.cloudflare.com\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII)
            out.write(httpReq)
            out.flush()

            val buf = ByteArray(32)
            val read = inp.read(buf)
            if (read <= 0) return false
            val line = String(buf, 0, read, StandardCharsets.US_ASCII)
            line.startsWith("HTTP/1.")
        }
    } catch (_: Exception) {
        false
    }

    companion object {
        const val GRACEFUL_STOP_WAIT_MS = 1_500L
        const val TOTAL_STOP_WAIT_MS = 5_000L
        const val STOP_POLL_MS = 100L
        const val PORT_FREE_WAIT_MS = 8_000L
        const val PORT_FREE_POLL_MS = 200L
        const val NO_GATEWAY_ABORT_THRESHOLD = 2
        private const val SIGKILL = 9
        private const val SIGTERM = 15

        private val HELPER_TARGETS = setOf(
            "libaether.so",
            "libpsiphon.so",
            "libtor.so",
            "liblyrebird.so",
            "libfxcore.so"
        )

        fun findOwnHelperPidsInProc(): List<Int> {
            val myUid = AndroidProcess.myUid()
            val myPid = AndroidProcess.myPid()
            val procDir = File("/proc")
            val entries = procDir.listFiles() ?: return emptyList()
            val found = mutableListOf<Int>()
            for (entry in entries) {
                val pid = entry.name.toIntOrNull() ?: continue
                if (pid == myPid) continue
                runCatching {
                    val statusText = File(entry, "status").takeIf { it.canRead() }?.readText() ?: return@runCatching
                    val uidLine = statusText.lineSequence().firstOrNull { it.startsWith("Uid:") } ?: return@runCatching
                    val procUid = uidLine.removePrefix("Uid:").trim().split(Regex("""\s+""")).firstOrNull()?.toIntOrNull()
                    if (procUid != myUid) return@runCatching

                    val cmdline = File(entry, "cmdline").takeIf { it.canRead() }?.readText()?.replace('\u0000', ' ') ?: ""
                    if (HELPER_TARGETS.any { cmdline.contains(it) }) {
                        found += pid
                    }
                }
            }
            return found
        }

        fun isTcpPortAccepting(host: String, port: Int): Boolean = try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 150)
                true
            }
        } catch (_: Exception) {
            false
        }

        fun checkTcpPortFree(bindHost: String, port: Int): Boolean {
            val accepting = try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress("127.0.0.1", port), 150)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (accepting) return false
            return try {
                val addr = InetAddress.getByName(bindHost)
                ServerSocket().use { ss ->
                    ss.reuseAddress = false
                    ss.bind(InetSocketAddress(addr, port), 1)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun allocateEphemeralTcpPort(bindHost: String, excludedPorts: Set<Int> = emptySet()): Int {
            val addr = runCatching { InetAddress.getByName(bindHost) }.getOrNull()
            repeat(32) {
                val candidate = runCatching {
                    ServerSocket().use { ss ->
                        ss.reuseAddress = true
                        ss.bind(InetSocketAddress(addr ?: InetAddress.getByName("127.0.0.1"), 0), 1)
                        ss.localPort
                    }
                }.getOrNull()
                if (candidate != null && candidate in 1024..65535 && candidate !in excludedPorts) {
                    return candidate
                }
            }
            error("Unable to allocate a free ephemeral TCP port on $bindHost")
        }
    }
}
