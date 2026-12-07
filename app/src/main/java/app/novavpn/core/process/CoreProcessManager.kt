package app.novavpn.core.process

import android.content.Context
import android.os.Process as AndroidProcess
import android.os.SystemClock
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.data.log.LogRepository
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
    data class Ready(val socksPort: Int, val httpPort: Int?, val detectedEndpoint: String?) : CoreStartResult()
    data class MissingBinary(val binaryName: String, val expectedPath: String) : CoreStartResult()
    data class PortConflict(val port: Int) : CoreStartResult()
    data class TimedOut(val reason: String) : CoreStartResult()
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
    private val onFastWatchdogSignal: ((String) -> Unit)? = null
) {
    internal data class ManagedProcess(
        val proc: Process,
        val generation: Long,
        val intentionalStop: AtomicBoolean = AtomicBoolean(false)
    )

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
    var psiphonSlot: Int = 0
        private set

    fun nativeDir(): File = File(context.applicationInfo.nativeLibraryDir)

    fun workDir(): File = File(context.filesDir, "nova_core").apply { mkdirs() }

    fun nonVpnDnsServers(): List<String> = ConnectivityHelper.nonVpnIpv4DnsServers(context)

    fun hasAliveProcess(): Boolean = synchronized(procLock) {
        activeProcesses.any { runCatching { it.proc.isAlive }.getOrDefault(false) }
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
        killOrphanedHelpers()
    }

    /**
     * Immediately interrupts any in-flight readiness wait and begins stopping live processes
     * without waiting for [mutex].
     */
    fun forceAbort() {
        markIntentionalStop()
        currentReadyDeferred?.complete(Result.failure(CancellationException("Aborted by user")))
        val snapshot = synchronized(procLock) { activeProcesses.toList() }
        snapshot.forEach { managed ->
            managed.intentionalStop.set(true)
            runCatching {
                if (managed.proc.isAlive) {
                    managed.proc.destroy()
                }
            }
        }
    }

    suspend fun startPlan(
        plan: BuiltLaunchPlan,
        bindHost: String,
        cleanupOrphans: Boolean = true,
        debugConnections: Boolean = false
    ): CoreStartResult = mutex.withLock {
        shuttingDown = true
        stopInternal()
        if (cleanupOrphans) {
            killOrphanedHelpers()
        }

        // Pre-check all required native binaries for every stage
        for (stage in plan.stages) {
            for (binFile in stage.preflightBinaries) {
                if (!binFile.exists() || !binFile.canExecute()) {
                    LogRepository.e("CoreProcess", "Missing or non-executable binary: ${binFile.name} at ${binFile.absolutePath}")
                    return@withLock CoreStartResult.MissingBinary(binFile.name, binFile.absolutePath)
                }
            }
        }

        // Pre-check TCP port conflicts (fail loudly if anything is still listening or bound).
        val portsToCheck = buildList {
            add(bindHost to plan.finalSocksPort)
            plan.finalHttpPort?.let { add(bindHost to it) }
            plan.internalChainPort?.let { add("127.0.0.1" to it) }
        }
        for ((host, port) in portsToCheck) {
            if (!isTcpPortFree(host, port)) {
                LogRepository.e("CoreProcess", "TCP port conflict on port $port")
                return@withLock CoreStartResult.PortConflict(port)
            }
        }

        val myGeneration = activeGeneration.incrementAndGet()
        shuttingDown = false
        val lastDetectedEndpoint = AtomicReference<String?>(null)

        for (stage in plan.stages) {
            if (shuttingDown || activeGeneration.get() != myGeneration) {
                stopInternal()
                return@withLock CoreStartResult.Failed("Cancelled before starting ${stage.adapter.id}")
            }

            val stageName = stage.adapter.id
            val readyDeferred = CompletableDeferred<Result<String?>>()
            currentReadyDeferred = readyDeferred
            val aetherValidatedSignal = AtomicBoolean(false)
            val psiphonOrTorSignal = AtomicBoolean(false)
            val aetherValidatedElapsedMs = AtomicLong(0L)
            val startElapsedMs = SystemClock.elapsedRealtime()
            val readinessDeadlineMs = startElapsedMs + stage.readinessTimeoutMs
            val lastErrorLine = AtomicReference<String?>(null)
            val effectiveDir = (plan.workDir ?: workDir()).apply { mkdirs() }
            val pb = ProcessBuilder(stage.args)
                .directory(effectiveDir)
                .redirectErrorStream(true)
            pb.environment()["HOME"] = effectiveDir.absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
            stage.envVars.forEach { (k, v) -> pb.environment()[k] = v }

            // Log the full Aether command line once per attempt (redacting secrets), matching 8VPN.
            val sanitizedCmdArgs = stage.args.drop(1).joinToString(" ") { InputValidators.redactSensitiveForLog(it) }
            LogRepository.i("CoreProcess", "exec: aether $sanitizedCmdArgs")

            val proc = try {
                withContext(Dispatchers.IO) { pb.start() }
            } catch (e: Exception) {
                currentReadyDeferred = null
                stopInternal()
                return@withLock CoreStartResult.Failed("Failed to launch $stageName: ${e.message}")
            }

            val managed = ManagedProcess(proc, myGeneration)
            synchronized(procLock) {
                activeProcesses.add(managed)
            }

            if (shuttingDown || activeGeneration.get() != myGeneration) {
                currentReadyDeferred = null
                stopInternal()
                return@withLock CoreStartResult.Failed("Aborted during launch of $stageName")
            }

            val resetTracker = if (debugConnections) ConnectionResetTracker() else null
            val job = scope.launch(Dispatchers.IO) {
                var readySignaled = false
                var fatalSignaled = false
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (isActive) {
                            line = reader.readLine() ?: break
                            LogRepository.i(stageName, line)
                            if (AetherCoreAdapter.isPsiphonDatastoreError(line)) {
                                psiphonSlot = (psiphonSlot + 1) % 8
                            }
                            if (line.contains("Error:", ignoreCase = true) ||
                                line.contains("[-]", ignoreCase = false) ||
                                line.contains("error", ignoreCase = true)
                            ) {
                                lastErrorLine.set(InputValidators.redactSensitiveForLog(line.trim()))
                            }
                            if (resetTracker != null) {
                                resetTracker.inspectLine(line, plan.effectiveRoute.name)?.let { warnMsg ->
                                    LogRepository.w("ConnReset", warnMsg)
                                }
                            }

                            stage.adapter.extractEndpoint(line)?.let { ep ->
                                lastDetectedEndpoint.set(ep)
                            }

                            if (!readySignaled) {
                                if (AetherCoreAdapter.isReadinessLine(line)) {
                                    if (aetherValidatedSignal.compareAndSet(false, true)) {
                                        aetherValidatedElapsedMs.set(SystemClock.elapsedRealtime())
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
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!managed.intentionalStop.get() &&
                        !shuttingDown &&
                        managed.generation == activeGeneration.get() &&
                        !readySignaled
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
                if (!readySignaled) {
                    val detail = lastErrorLine.get()?.let { ": $it" } ?: ""
                    readyDeferred.complete(
                        Result.failure(IllegalStateException("$stageName exited before ready (code=$code$why)$detail"))
                    )
                } else if (isCurrentGeneration) {
                    LogRepository.w("CoreProcess", "$stageName exited unexpectedly with code $code$why")
                    onUnexpectedExit(code, stageName)
                }
            }

            // Active 8VPN readiness watcher: enforces log readiness + port open (+ Psiphon 60s fallback / Tor SOCKS5 probe).
            val probeJob = scope.launch(Dispatchers.IO) {
                while (isActive && !readyDeferred.isCompleted && !shuttingDown && managed.generation == activeGeneration.get()) {
                    val now = SystemClock.elapsedRealtime()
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
                        ReadinessStrategy.TOR ->
                            psiphonOrTorSignal.get()
                    }

                    if (logConditionMet && isTcpPortAccepting("127.0.0.1", plan.finalSocksPort)) {
                        if (stage.readinessStrategy == ReadinessStrategy.TOR) {
                            if (probeThroughSocks5("127.0.0.1", plan.finalSocksPort, timeoutMs = 8_000)) {
                                readyDeferred.complete(Result.success(lastDetectedEndpoint.get()))
                                break
                            }
                            delay(1_500L)
                        } else {
                            readyDeferred.complete(Result.success(lastDetectedEndpoint.get()))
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

            val remainingMs = (readinessDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            val readyResult = withTimeoutOrNull(remainingMs) { readyDeferred.await() }
            probeJob.cancel()
            currentReadyDeferred = null

            if (readyResult == null) {
                stopInternal()
                return@withLock CoreStartResult.TimedOut("$stageName timed out waiting for readiness")
            }
            if (readyResult.isFailure) {
                val ex = readyResult.exceptionOrNull()
                stopInternal()
                val msg = ex?.message ?: "$stageName failed to start"
                return@withLock CoreStartResult.Failed(msg)
            }
        }

        CoreStartResult.Ready(plan.finalSocksPort, plan.finalHttpPort, lastDetectedEndpoint.get())
    }

    suspend fun stopAll(killOrphans: Boolean = true) = mutex.withLock {
        markIntentionalStop()
        currentReadyDeferred?.complete(Result.failure(CancellationException("Stopped")))
        stopInternal()
        if (killOrphans) {
            killOrphanedHelpers()
        }
    }

    private suspend fun stopInternal() = withContext(Dispatchers.IO) {
        activeGeneration.incrementAndGet()
        val (procs, jobs) = synchronized(procLock) {
            val p = activeProcesses.toList()
            val j = readerJobs.toList()
            activeProcesses.clear()
            readerJobs.clear()
            p to j
        }
        terminateManagedList(procs, waitTimeoutMs = GRACEFUL_STOP_WAIT_MS)
        jobs.forEach { it.cancel() }
        withTimeoutOrNull(600L) {
            jobs.forEach { it.join() }
        }
    }

    private fun terminateManagedList(procs: List<ManagedProcess>, waitTimeoutMs: Long) {
        if (procs.isEmpty()) return
        procs.forEach { managed ->
            managed.intentionalStop.set(true)
            runCatching {
                if (managed.proc.isAlive) {
                    managed.proc.destroy()
                }
            }
        }
        val deadlineMs = SystemClock.elapsedRealtime() + waitTimeoutMs
        for (managed in procs) {
            val remaining = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            runCatching {
                if (managed.proc.isAlive) {
                    val exited = managed.proc.waitFor(remaining, TimeUnit.MILLISECONDS)
                    if (!exited && managed.proc.isAlive) {
                        managed.proc.destroyForcibly()
                        managed.proc.waitFor(250, TimeUnit.MILLISECONDS)
                    }
                }
            }
            runCatching { managed.proc.inputStream.close() }
            runCatching { managed.proc.errorStream.close() }
            runCatching { managed.proc.outputStream.close() }
        }
    }

    /**
     * Kills orphaned helper binaries belonging strictly to our own Linux UID using SIGKILL, matching 8VPN.
     */
    private suspend fun killOrphanedHelpers() = withContext(Dispatchers.IO) {
        val myUid = AndroidProcess.myUid()
        val myPid = AndroidProcess.myPid()
        val targets = setOf("libaether.so", "libpsiphon.so", "libtor.so", "liblyrebird.so")
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return@withContext

        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            runCatching {
                val statusText = File(entry, "status").takeIf { it.canRead() }?.readText() ?: return@runCatching
                val uidLine = statusText.lineSequence().firstOrNull { it.startsWith("Uid:") } ?: return@runCatching
                val procUid = uidLine.removePrefix("Uid:").trim().split(Regex("""\s+""")).firstOrNull()?.toIntOrNull()
                if (procUid != myUid) return@runCatching

                val cmdline = File(entry, "cmdline").takeIf { it.canRead() }?.readText()?.replace('\u0000', ' ') ?: ""
                if (targets.any { cmdline.contains(it) }) {
                    LogRepository.w("CoreProcess", "Killing orphaned helper PID $pid with SIGKILL")
                    AndroidProcess.sendSignal(pid, 9)
                }
            }
        }
    }

    private fun isTcpPortFree(bindHost: String, port: Int): Boolean {
        if (isTcpPortAccepting("127.0.0.1", port)) return false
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
    }
}
