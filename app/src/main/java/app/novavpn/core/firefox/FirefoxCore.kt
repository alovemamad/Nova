package app.novavpn.core.firefox

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.validation.InputValidators
import com.example.R
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A core process the tunnel service keeps running and can stop. */
interface CoreHandle {
    val alive: Boolean
    fun stop(graceMs: Long = 1200)
}

/** Two cores run as one (Aether feeding the Firefox core): alive while both are, stopped together. */
class ChainCore(private val first: CoreHandle, private val last: CoreHandle) : CoreHandle {
    override val alive: Boolean get() = first.alive && last.alive
    override fun stop(graceMs: Long) {
        last.stop(graceMs)
        first.stop(graceMs)
    }
}

data class FxLocation(
    val code: String,
    val name: String,
    val city: String,
    val recommended: Boolean,
    val pingMs: Long = 0,
    val pingError: String = ""
)

data class FxAccountInfo(
    val id: String,
    val email: String,
    val status: String,
    val reason: String,
    val usedPercent: Double,
    val active: Boolean,
    val unlimited: Boolean = false,
    val limitBytes: Long = 0,
    val remainingBytes: Long = 0,
    val resetDate: String = "",
    /** In rotation: a disabled account is kept but never used. */
    val enabled: Boolean = true,
    /** The core keeps this account's password (encrypted), so "sign in again" needs only a code. */
    val hasPassword: Boolean = false
) {
    /** "12.3 GB / 50.0 GB · 2026-01-31", or "" when Mozilla has not reported the data yet. */
    fun quotaText(): String = fxQuotaText(unlimited, limitBytes, remainingBytes, resetDate)

    /** The stored sign-in no longer works: the person has to sign in again. */
    val needsSignIn: Boolean
        get() = status.contains("reauth", ignoreCase = true) ||
            status.contains("needs_login", ignoreCase = true) ||
            status.equals("sign_in", ignoreCase = true)
}

/** One sign-in as the core reports it; [step] is working, need_*, done, failed or cancelled. */
data class FxSignIn(
    val id: String,
    val step: String,
    val message: String,
    val error: String,
    val errorCode: String,
    val captcha: String,
    val updated: String = ""
) {
    val finished: Boolean get() = step == "done" || step == "failed" || step == "cancelled"
    val waitsForPerson: Boolean get() = step.startsWith("need_")
    val shouldPoll: Boolean get() = id.isNotEmpty() && !finished && (!waitsForPerson || step == "need_email_link")
}

fun isStaleSnapshot(previous: FxSignIn, next: FxSignIn): Boolean {
    if (!previous.waitsForPerson || !next.waitsForPerson) return false
    if (previous.step != next.step) return false
    val sameUpdated = previous.updated.isNotEmpty() && previous.updated == next.updated
    val sameCaptcha = previous.captcha.isNotEmpty() && previous.captcha == next.captcha
    val bothBlank = previous.updated.isEmpty() && next.updated.isEmpty() &&
        previous.captcha.isEmpty() && next.captcha.isEmpty()
    return sameUpdated || sameCaptcha || bothBlank
}

data class SignInPollResult(
    val flow: FxSignIn?,
    val timedOutOrUnreachable: Boolean = false
)

/**
 * Polls [get] every [pollIntervalMs] until the sign-in finishes, pauses for user input
 * (`need_captcha`, `need_email_code`, `need_unblock_code`, `need_totp`), hits [maxNullPolls]
 * consecutive null responses, or exceeds [timeoutMs]. `need_email_link` keeps polling.
 */
suspend fun pollSignIn(
    initial: FxSignIn,
    timeoutMs: Long = 180_000L,
    pollIntervalMs: Long = 1_000L,
    maxNullPolls: Int = 15,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    sleep: suspend (Long) -> Unit = { delay(it) },
    onStep: (FxSignIn) -> Unit = {},
    onTransition: (from: String, to: String) -> Unit = { _, _ -> },
    onNullPoll: (attempt: Int) -> Unit = {},
    get: suspend () -> FxSignIn?
): SignInPollResult {
    if (!initial.shouldPoll) {
        return SignInPollResult(flow = initial, timedOutOrUnreachable = false)
    }
    var current = initial
    var lastStep = initial.step
    var nulls = 0
    val deadline = nowMs() + timeoutMs
    while (nowMs() < deadline) {
        sleep(pollIntervalMs)
        val next = get()
        if (next == null) {
            nulls++
            onNullPoll(nulls)
            if (nulls >= maxNullPolls) {
                return SignInPollResult(flow = current, timedOutOrUnreachable = true)
            }
            continue
        }
        nulls = 0
        if (next.step != lastStep) {
            onTransition(lastStep, next.step)
            lastStep = next.step
        }
        current = next
        onStep(next)
        if (!next.shouldPoll) {
            return SignInPollResult(flow = next, timedOutOrUnreachable = false)
        }
    }
    return SignInPollResult(flow = current, timedOutOrUnreachable = true)
}

/** Parsed snapshot of `/status` from `libfxcore.so`. */
data class FxStatusSnapshot(
    val phase: String,
    val connectPending: Boolean,
    val hasProxy: Boolean,
    val stateCode: String,
    val stateReason: String,
    val connectFailure: String,
    val exitCountry: String = "",
    val exitCountryName: String = ""
) {
    val isConnectedWithoutPortCheck: Boolean
        get() = phase == "running" && !connectPending && hasProxy

    val isReadyForConnect: Boolean
        get() = phase == "running" && !connectPending && hasProxy
}

/** Daily VPN & direct byte totals reported by `GET /api/usage`. */
data class FxDailyUsageDay(
    val dayKey: String, // yyyyMMdd
    val vpnUpBytes: Long,
    val vpnDownBytes: Long,
    val directUpBytes: Long = 0L,
    val directDownBytes: Long = 0L
) {
    val vpnTotalBytes: Long get() = (vpnUpBytes + vpnDownBytes).coerceAtLeast(0L)
}

data class FxDailyUsageReport(
    val days: List<FxDailyUsageDay>
)

/** Incremental NDJSON event streamed from `POST /api/locations/ping` with `stream=true`. */
sealed class FxPingEvent {
    data class Start(val codes: List<String>) : FxPingEvent()
    data class Location(val location: FxLocation) : FxPingEvent()
    data class Result(val locations: List<FxLocation>) : FxPingEvent()
    data class Error(val message: String, val code: Int = 0) : FxPingEvent()
}

/**
 * Runs the Firefox VPN core (`libfxcore.so`) as a child process, mirroring `libaether.so`.
 *
 * The core listens as a combined SOCKS5 / HTTP proxy on `-listen`, while exposing its private
 * loopback HTTP API protected by `local-api.token` inside [Fx.dataDir].
 */
class FirefoxCore(
    private val ctx: Context,
    private val onUnexpectedExit: ((Int) -> Unit)? = null
) : CoreHandle {
    private var proc: Process? = null
    private val stdinLock = Any()
    private val logEventLock = Any()
    private val badGatewayEvents = ArrayDeque<Pair<Long, String>>()
    @Volatile private var stdinStream: OutputStream? = null
    @Volatile private var addr: String? = null
    @Volatile private var token: String? = null
    @Volatile var tunConfigPath: String? = null
        private set
    @Volatile var tunMtu: Int = FirefoxVpnConfig.DEFAULT_MTU
        private set
    @Volatile var directApps: List<String> = emptyList()
        private set
    @Volatile private var directAppsReceivedAtMs: Long = 0L
    private val failureLogLimiter = FirefoxFailureLogLimiter()
    @Volatile var upstreamAddress: String? = null
        private set
    @Volatile var listenAddress: String? = null
        private set
    @Volatile var hasConnectionTestPassed: Boolean = false
        private set
    @Volatile var proxyOffAgainDetected: Boolean = false
        private set
    @Volatile var connectedAtMs: Long = 0L
        private set
    @Volatile var onConnectionTestPassed: (() -> Unit)? = null
    @Volatile var onProxyOffAgain: (() -> Unit)? = null
    @Volatile var on502Burst: (() -> Unit)? = null
    @Volatile var lastCallFailure: String? = null
        private set
    @Volatile var lastHttpCode: Int = 0
        private set
    private val intentionalStop = AtomicBoolean(false)

    override val alive: Boolean get() = proc?.isAlive == true
    val apiReady: Boolean get() = addr != null && token != null
    val dashboardAddress: String? get() = addr
    val dashboardToken: String? get() = token

    fun resetConnectionTestSignal() {
        hasConnectionTestPassed = false
        proxyOffAgainDetected = false
    }

    /** Sends a single newline-delimited control command (e.g. `NET 1`, `NET 0`) to fxcore stdin. */
    fun sendControl(line: String): Boolean {
        val cmd = line.trim()
        if (cmd.isEmpty() || !alive) return false
        return try {
            synchronized(stdinLock) {
                val out = stdinStream ?: return false
                out.write((cmd + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                true
            }
        } catch (e: Exception) {
            LogRepository.w("FxCore", "sendControl($cmd) failed: ${e.message}")
            false
        }
    }

    /**
     * Starts `libfxcore.so` using explicit [listenAddress] (e.g. `"127.0.0.1:0"` for management or
     * a dedicated loopback/LAN port for VPN sessions).
     */
    fun start(
        fxSettings: FirefoxSettings,
        off: Boolean,
        upstream: String? = null,
        listenAddress: String,
        useTun: Boolean = false,
        tunMtu: Int = FirefoxVpnConfig.DEFAULT_MTU,
        dohReachable: Boolean = false,
        preferDotOnly: Boolean = false
    ) {
        val nl = ctx.applicationInfo.nativeLibraryDir
        val dir = Fx.dataDir(ctx).apply { mkdirs() }
        val cleanUpstream = upstream?.trim()?.takeIf { it.isNotEmpty() }
        this.listenAddress = listenAddress
        this.upstreamAddress = cleanUpstream
        this.hasConnectionTestPassed = false
        this.proxyOffAgainDetected = false
        this.connectedAtMs = 0L
        this.tunConfigPath = null
        this.tunMtu = if (tunMtu > 0) tunMtu else FirefoxVpnConfig.DEFAULT_MTU
        this.directApps = emptyList()
        this.directAppsReceivedAtMs = 0L
        failureLogLimiter.clear()
        synchronized(logEventLock) { badGatewayEvents.clear() }

        val configOk = writeFxCoreConfigFile(
            dataDir = dir,
            upstream = cleanUpstream,
            dohReachable = dohReachable,
            preferDotOnly = preferDotOnly
        )
        val dnsModeLog = if (cleanUpstream != null) {
            "upstream=$cleanUpstream"
        } else if (preferDotOnly) {
            "dns=dot_first"
        } else {
            "dns=udp_then_dot(doh=$dohReachable)"
        }
        LogRepository.i("FirefoxCore", "config.json written=$configOk mode=$dnsModeLog")

        val args = buildArgs(
            nativeLibDir = nl,
            dataDir = dir,
            listenAddress = listenAddress,
            settings = fxSettings,
            off = off,
            upstream = upstream,
            useTun = useTun,
            tunMtu = this.tunMtu
        )
        val pb = ProcessBuilder(args).directory(dir).redirectErrorStream(true)
        pb.environment().apply {
            put("HOME", dir.path)
            put("TMPDIR", ctx.cacheDir.path)
        }
        intentionalStop.set(false)
        runCatching { File(dir, "local-api.token").delete() }
        runCatching { File(dir, "tun2socks.yml").delete() }
        val sanitizedArgs = args.drop(1).joinToString(" ") { InputValidators.redactSensitiveForLog(it) }
        LogRepository.i("FirefoxStart", "exec: firefox core $sanitizedArgs")
        val p = pb.start()
        proc = p
        synchronized(stdinLock) {
            stdinStream = p.outputStream
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        thread(isDaemon = true, name = "firefox-log") {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    val tunCfg = FirefoxVpnConfig.parseTunReadyLine(line)
                    val parsedDirect = FirefoxVpnConfig.parseDirectAppsLine(line)
                    when {
                        line.startsWith(FirefoxVpnConfig.READY_PREFIX) -> {
                            val a = line.removePrefix(FirefoxVpnConfig.READY_PREFIX).trim()
                            token = readToken(dir)
                            addr = a
                            LogRepository.i("FirefoxStart", "FXCORE_READY $a elapsed=${SystemClock.elapsedRealtime() - startedAtMs}ms")
                        }
                        tunCfg != null -> {
                            this.tunMtu = tunCfg.mtu
                            this.tunConfigPath = tunCfg.configPath
                            LogRepository.i("FirefoxTun", "FXCORE_TUN mtu=${tunCfg.mtu} path=${tunCfg.configPath} elapsed=${SystemClock.elapsedRealtime() - startedAtMs}ms")
                        }
                        parsedDirect != null -> {
                            this.directApps = parsedDirect
                            this.directAppsReceivedAtMs = SystemClock.elapsedRealtime()
                            LogRepository.i("FirefoxTun", "FXCORE_DIRECT_APPS count=${parsedDirect.size}")
                        }
                        isWarnCoreLogLine(line) -> {
                            LogRepository.w("FxCore", line)
                        }
                        else -> {
                            LogRepository.i("fxcore", line)
                        }
                    }
                    FirefoxVpnConfig.extractDestinationFailure(line)?.let { fail ->
                        FxRejectedPortCounter.recordIfNonWebRejected(fail)
                        if (failureLogLimiter.shouldLog(fail.key)) {
                            LogRepository.i("FirefoxTun", "dest_fail name=${fail.destination} port=${fail.port} reason=${fail.reason}")
                        }
                    }
                    processLogEventSignals(line)
                }
            } catch (_: Exception) {
            }
            val code = try {
                if (p.waitFor(3, TimeUnit.SECONDS)) p.exitValue() else -1
            } catch (_: Exception) {
                -1
            }
            LogRepository.i("FirefoxCore", "firefox core exited (code $code)")
            if (!intentionalStop.get()) {
                onUnexpectedExit?.invoke(code)
            }
        }
    }

    private fun processLogEventSignals(line: String) {
        val low = line.lowercase(Locale.US)
        if (low.contains("connection test passed")) {
            hasConnectionTestPassed = true
            proxyOffAgainDetected = false
            if (connectedAtMs == 0L) {
                connectedAtMs = System.currentTimeMillis()
            }
            LogRepository.i("FirefoxStart", "fxcore info: connection test passed")
            runCatching { onConnectionTestPassed?.invoke() }
        }
        if (low.contains("connection attempts ended; the proxy is off again")) {
            proxyOffAgainDetected = true
            hasConnectionTestPassed = false
            runCatching { onProxyOffAgain?.invoke() }
        }
        if (low.contains("502 bad gateway")) {
            val dest = extractBadGatewayDestination(line)
            val triggerBurst = synchronized(logEventLock) {
                val now = SystemClock.elapsedRealtime()
                badGatewayEvents.addLast(now to dest)
                while (badGatewayEvents.isNotEmpty() && now - badGatewayEvents.first().first > 30_000L) {
                    badGatewayEvents.removeFirst()
                }
                val distinctDests = badGatewayEvents.asSequence().map { it.second }.filter { it.isNotEmpty() }.toSet().size
                val enoughDests = distinctDests >= 3 || (distinctDests == 0 && badGatewayEvents.size >= 10)
                if (!hasConnectionTestPassed && badGatewayEvents.size >= 10 && enoughDests) {
                    badGatewayEvents.clear()
                    true
                } else {
                    false
                }
            }
            if (triggerBurst) {
                runCatching { on502Burst?.invoke() }
            }
        }
    }

    private fun extractBadGatewayDestination(line: String): String {
        val hostRegex = Regex("""(?:https?://)?([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})(?::\d+)?""")
        return hostRegex.find(line)?.groupValues?.getOrNull(1)?.lowercase(Locale.US).orEmpty()
    }

    private fun isWarnCoreLogLine(line: String): Boolean {
        val low = line.lowercase(Locale.US)
        return low.contains("connection lost") ||
            low.contains("rebuilding proxy session") ||
            low.contains("the network keeps cutting the connection to this server") ||
            low.contains("using another location's server") ||
            low.contains("connected=false")
    }

    private fun readToken(dir: File): String? {
        val f = File(dir, "local-api.token")
        repeat(20) {
            val t = runCatching { f.readText().trim() }.getOrNull()
            if (!t.isNullOrEmpty()) return t
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    /** Waits until the API answers; false when the process died or [timeoutMs] passed. */
    fun awaitApi(timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (apiReady) return true
            if (!alive) return false
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return apiReady
    }

    /** Waits until fxcore emits `FXCORE_TUN <path> <mtu>`. */
    fun awaitTunConfig(timeoutMs: Long = 10_000L): FxTunConfig? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            val path = tunConfigPath
            if (!path.isNullOrBlank()) {
                return FxTunConfig(configPath = path, mtu = tunMtu)
            }
            if (!alive) return null
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return null
            }
        }
        val path = tunConfigPath
        return if (!path.isNullOrBlank()) FxTunConfig(configPath = path, mtu = tunMtu) else null
    }

    /** Sends `DIRECT_APPS` over stdin and waits briefly for `FXCORE_DIRECT_APPS`. */
    fun requestDirectApps(timeoutMs: Long = 2_000L): List<String> {
        val before = directAppsReceivedAtMs
        if (!sendControl("DIRECT_APPS")) return directApps
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (directAppsReceivedAtMs > before) return directApps
            if (!alive) return directApps
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return directApps
            }
        }
        return directApps
    }

    /** Asks fxcore to close its TUN listener and delete `tun2socks.yml`. */
    fun closeTun() {
        if (alive) {
            sendControl("TUN_CLOSE")
        }
        tunConfigPath = null
    }

    override fun stop(graceMs: Long) {
        intentionalStop.set(true)
        val p = proc ?: return
        runCatching { closeTun() }
        proc = null
        addr = null
        token = null
        tunConfigPath = null
        directApps = emptyList()
        runCatching { p.destroy() }
        try {
            if (!p.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                p.waitFor(800, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            runCatching { p.destroyForcibly() }
        }
        runCatching {
            synchronized(stdinLock) {
                stdinStream?.close()
                stdinStream = null
            }
        }
        runCatching { p.inputStream.close() }
        runCatching { p.errorStream.close() }
        runCatching { p.outputStream.close() }
    }

    // ------------------------------------------------------------------ API

    class Resp(val code: Int, val bytes: ByteArray) {
        val body: String get() = String(bytes, Charsets.UTF_8)
        val ok: Boolean get() = code in 200..299
        fun json(): JSONObject? = try { JSONObject(body) } catch (_: Exception) { null }

        /** The core's own words for a refused request ({"error": "..."}), or "". */
        fun errorText(): String = json()?.optString("error").orEmpty()
    }

    /** One HTTP/1.1 request to the core's private API; null when it cannot be reached. */
    fun call(
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutMs: Int = 15_000,
        limit: Int = 4_000_000
    ): Resp? {
        val a = addr
        val t = token
        if (a == null || t == null) {
            lastHttpCode = 0
            lastCallFailure = "null (api not ready: addr=${a != null}, token=${t != null})"
            return null
        }
        val host = a.substringBeforeLast(':')
        val port = a.substringAfterLast(':').toIntOrNull()
        if (port == null) {
            lastHttpCode = 0
            lastCallFailure = "null (invalid api address: $a)"
            return null
        }
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 3000)
                s.soTimeout = timeoutMs
                val get = method == "GET"
                val payload = if (get) ByteArray(0) else (body?.toString() ?: "{}").toByteArray(Charsets.UTF_8)
                val head = StringBuilder()
                    .append("$method /api$path HTTP/1.1\r\n")
                    .append("Host: $a\r\n")
                    .append("X-Local-Token: $t\r\n")
                    .append("Accept: application/json\r\n")
                    .append("Connection: close\r\n")
                if (!get) {
                    head.append("Content-Type: application/json\r\nContent-Length: ${payload.size}\r\n")
                }
                head.append("\r\n")
                val o = s.getOutputStream()
                o.write(head.toString().toByteArray(Charsets.ISO_8859_1))
                o.write(payload)
                o.flush()
                val raw = readAll(s.getInputStream(), limit)
                val resp = parse(raw)
                if (resp == null) {
                    lastHttpCode = 0
                    lastCallFailure = "null (malformed HTTP response, bytes=${raw.size})"
                } else {
                    lastHttpCode = resp.code
                    lastCallFailure = if (!resp.ok) {
                        "HTTP ${resp.code}: ${resp.errorText().ifBlank { resp.body.take(120) }}"
                    } else {
                        null
                    }
                }
                resp
            }
        } catch (e: SocketTimeoutException) {
            lastHttpCode = 0
            lastCallFailure = ctx.getString(R.string.fx_err_timeout)
            null
        } catch (e: Exception) {
            lastHttpCode = 0
            lastCallFailure = "null (${e::class.java.simpleName}: ${e.message})"
            null
        }
    }

    /**
     * Streams NDJSON ping updates from `POST /api/locations/ping` (`stream=true`).
     * Uses a 40 s inter-line socket timeout and a 150 s total cap.
     */
    fun pingStream(
        codes: List<String>? = null,
        fresh: Boolean = true,
        onUpdate: (FxPingEvent) -> Unit
    ): Boolean {
        val a = addr
        val t = token
        if (a == null || t == null) {
            lastHttpCode = 0
            lastCallFailure = "null (api not ready)"
            onUpdate(FxPingEvent.Error(ctx.getString(R.string.fx_core_failed)))
            return false
        }
        val host = a.substringBeforeLast(':')
        val port = a.substringAfterLast(':').toIntOrNull()
        if (port == null) {
            onUpdate(FxPingEvent.Error(ctx.getString(R.string.fx_core_failed)))
            return false
        }
        val reqBody = JSONObject().apply {
            put("fresh", fresh)
            put("stream", true)
            if (!codes.isNullOrEmpty()) {
                put("codes", JSONArray(codes.map { it.trim().uppercase(Locale.US) }))
            }
        }
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 3_000)
                s.soTimeout = 40_000
                val payload = reqBody.toString().toByteArray(Charsets.UTF_8)
                val head = StringBuilder()
                    .append("POST /api/locations/ping HTTP/1.1\r\n")
                    .append("Host: $a\r\n")
                    .append("X-Local-Token: $t\r\n")
                    .append("Accept: application/x-ndjson, application/json\r\n")
                    .append("Content-Type: application/json\r\n")
                    .append("Content-Length: ${payload.size}\r\n")
                    .append("Connection: close\r\n\r\n")
                val out = s.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
                out.write(payload)
                out.flush()

                val bis = BufferedInputStream(s.getInputStream())
                val headerText = readHttpHeader(bis)
                if (headerText == null) {
                    onUpdate(FxPingEvent.Error(ctx.getString(R.string.fx_err_timeout)))
                    return false
                }
                val code = headerText.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
                lastHttpCode = code
                val isChunked = headerText.contains("transfer-encoding: chunked", ignoreCase = true)
                if (code !in 200..299) {
                    val rest = readAll(bis, 64_000)
                    val decoded = if (isChunked) dechunk(rest) else rest
                    val bodyStr = String(decoded, Charsets.UTF_8)
                    val errText = runCatching { JSONObject(bodyStr).optString("error") }.getOrDefault("")
                    val mapped = mapApiErrorMessage(ctx, code, errText.ifBlank { bodyStr })
                    lastCallFailure = "HTTP $code: $mapped"
                    onUpdate(FxPingEvent.Error(mapped, code))
                    return false
                }

                val deadlineMs = SystemClock.elapsedRealtime() + 150_000L
                streamNdjsonBody(
                    input = bis,
                    chunked = isChunked,
                    isPastDeadline = { SystemClock.elapsedRealtime() > deadlineMs },
                    onEvent = onUpdate
                )
                lastCallFailure = null
                true
            }
        } catch (_: SocketTimeoutException) {
            val msg = ctx.getString(R.string.fx_err_timeout)
            lastCallFailure = msg
            onUpdate(FxPingEvent.Error(msg))
            false
        } catch (e: Exception) {
            val msg = mapApiErrorMessage(ctx, lastHttpCode, e.message.orEmpty())
            lastCallFailure = msg
            onUpdate(FxPingEvent.Error(msg, lastHttpCode))
            false
        }
    }

    private fun readHttpHeader(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 32_768) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return String(buf.toByteArray(), Charsets.ISO_8859_1) else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return null
    }

    private fun readAll(i: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < limit) {
            val n = i.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun parse(raw: ByteArray): Resp? {
        val sep = indexOf(raw, "\r\n\r\n".toByteArray())
        if (sep < 0) return null
        val head = String(raw, 0, sep, Charsets.ISO_8859_1)
        val code = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: return null
        var body = raw.copyOfRange(sep + 4, raw.size)
        if (head.contains("transfer-encoding: chunked", ignoreCase = true)) body = dechunk(body)
        return Resp(code, body)
    }

    private fun indexOf(b: ByteArray, pat: ByteArray, from: Int = 0): Int {
        var i = from
        while (i <= b.size - pat.size) {
            var k = 0
            while (k < pat.size && b[i + k] == pat[k]) k++
            if (k == pat.size) return i
            i++
        }
        return -1
    }

    private fun dechunk(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        val crlf = "\r\n".toByteArray()
        while (i < b.size) {
            val eol = indexOf(b, crlf, i)
            if (eol < 0) break
            val size = String(b, i, eol - i, Charsets.ISO_8859_1).trim().substringBefore(';').toIntOrNull(16) ?: break
            i = eol + 2
            if (size == 0) break
            val end = minOf(i + size, b.size)
            out.write(b, i, end - i)
            i = end + 2
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------- calls

    fun status(): JSONObject? = call("GET", "/status", timeoutMs = 8_000)?.takeIf { it.ok }?.json()

    fun statusSnapshot(): FxStatusSnapshot? = status()?.let(::parseStatusSnapshot)

    fun locations(): Pair<List<FxLocation>?, String?> {
        val r = call("GET", "/locations", timeoutMs = 25_000)
        if (r == null) {
            return null to (lastCallFailure ?: ctx.getString(R.string.fx_err_timeout))
        }
        if (!r.ok) {
            val mapped = mapApiErrorMessage(ctx, r.code, r.errorText().ifBlank { r.body })
            return null to mapped
        }
        val j = r.json() ?: return null to ctx.getString(R.string.fx_locations_failed)
        return parseLocationsJson(j) to null
    }

    /** Softly asks the core to retry its active session via `/api/retry`. */
    fun retryProxy(): Op {
        val r = call("POST", "/retry", JSONObject(), timeoutMs = 15_000)
        return if (r != null && r.ok) {
            Op(true, httpCode = r.code, body = r.body)
        } else {
            Op(false, mapApiErrorMessage(ctx, r?.code ?: 0, r?.errorText() ?: ""), httpCode = r?.code ?: 0)
        }
    }

    /** Softly restarts the core proxy via `/api/proxy/restart` without respawning the child process. */
    fun restartProxy(): Op {
        val r = call("POST", "/proxy/restart", JSONObject(), timeoutMs = 15_000)
        return if (r != null && r.ok) {
            Op(true, httpCode = r.code, body = r.body)
        } else {
            Op(false, mapApiErrorMessage(ctx, r?.code ?: 0, r?.errorText() ?: ""), httpCode = r?.code ?: 0)
        }
    }

    /** Triggers a core reconnect when underlying network changed (returns false if unsupported). */
    fun reconnect(): Op {
        val retryOp = retryProxy()
        if (retryOp.ok) return retryOp
        return restartProxy()
    }

    /** The stored accounts in priority order, and the share of data (percent) after which the next one takes over. */
    class AccountList(val accounts: List<FxAccountInfo>, val thresholdPercent: Double)

    fun accountList(): AccountList? {
        val r = call("GET", "/accounts")?.takeIf { it.ok }?.json() ?: return null
        return parseAccountListJson(r)
    }

    fun accounts(): List<FxAccountInfo>? = accountList()?.accounts

    fun usage(): FxDailyUsageReport? {
        val r = call("GET", "/usage", timeoutMs = 10_000)?.takeIf { it.ok }?.json() ?: return null
        return parseUsageJson(r)
    }

    fun signInStart(email: String, password: String): FxSignIn? =
        parseSignInResponse(
            call("POST", "/signin", JSONObject().put("email", email).put("password", password), timeoutMs = 30_000)
        )

    fun signInGetWithDiag(id: String): Pair<FxSignIn?, String?> {
        val r = call("GET", "/signin/$id") ?: return null to (lastCallFailure ?: "null (call returned null)")
        val parsed = parseSignInResponse(r, fallbackId = id) ?: return null to "HTTP ${r.code} (invalid JSON: ${r.body.take(120)})"
        val diag = if (!r.ok) "HTTP ${r.code}: ${r.errorText().ifBlank { r.body.take(120) }}" else null
        return parsed to diag
    }

    fun signInAnswer(id: String, value: String): FxSignIn? =
        parseSignInResponse(
            call("POST", "/signin/$id", JSONObject().put("value", value), timeoutMs = 30_000),
            fallbackId = id
        )

    fun signInCancel(id: String) {
        call("DELETE", "/signin/$id")
    }

    fun removeAccount(id: String): Boolean = call("DELETE", "/accounts/$id")?.ok == true

    /** The outcome of a request that answers only "done" or a reason; [error] is "" when the core could not be reached. */
    class Op(
        val ok: Boolean,
        val error: String = "",
        val httpCode: Int = 0,
        val body: String = ""
    )

    private fun op(method: String, path: String, r: Resp?): Op {
        if (r == null) return Op(false)
        val code = r.code
        val body = r.body
        val err = r.errorText()
        if (r.ok) {
            return Op(true, error = "", httpCode = code, body = body)
        }
        val safeBody = body.take(200).replace(Regex("""("token"|"password"|"captcha")\s*:\s*".*?" """), "$1:\"***\"")
        LogRepository.w("FirefoxApi", "$method $path -> HTTP $code: $safeBody")
        return Op(false, error = err.ifBlank { safeBody }, httpCode = code, body = body)
    }

    private fun op(r: Resp?): Op = op("", "", r)

    fun setAccountOrder(ids: List<String>): Op =
        op("POST", "/accounts/order", call("POST", "/accounts/order", JSONObject().put("ids", JSONArray(ids))))

    fun setAccountEnabled(id: String, enabled: Boolean): Op =
        op("POST", "/accounts/$id/enabled", call("POST", "/accounts/$id/enabled", JSONObject().put("enabled", enabled)))

    fun refreshAccount(id: String): Op =
        op("POST", "/accounts/$id/refresh", call("POST", "/accounts/$id/refresh", JSONObject(), timeoutMs = 70_000))

    fun activateAccount(id: String): Op =
        op("POST", "/accounts/$id/activate", call("POST", "/accounts/$id/activate", JSONObject(), timeoutMs = 30_000))

    fun setSwitchThreshold(percent: Double): Op {
        val cur = call("GET", "/settings")?.takeIf { it.ok }?.json() ?: return Op(false)
        val cfg = cur.optJSONObject("config") ?: return Op(false)
        val acc = cfg.optJSONObject("accounts") ?: JSONObject().also { cfg.put("accounts", it) }
        acc.put("switch_threshold_percent", percent)
        return op("PUT", "/settings", call("PUT", "/settings", JSONObject().put("config", cfg), timeoutMs = 20_000))
    }

    fun signInAgain(accountId: String): FxSignIn? {
        val r = call("POST", "/signin", JSONObject().put("account_id", accountId)) ?: return null
        if (r.code == 409) return FxSignIn("", "failed", "", "", "need_password", "")
        return parseSignInResponse(r)
    }

    fun openSignInProxy(): String? =
        call("POST", "/signin/browser/proxy", JSONObject().put("port", 0))
            ?.takeIf { it.ok }?.json()?.optString("address")?.takeIf { it.isNotEmpty() }

    fun closeSignInProxy() {
        call("DELETE", "/signin/browser/proxy", timeoutMs = 5_000)
    }

    fun signInBrowser(email: String, sessionToken: String): FxSignIn? =
        parseSignInResponse(
            call("POST", "/signin/browser", JSONObject().put("email", email).put("session_token", sessionToken))
        )

    class BackupAccount(val email: String, val hasPassword: Boolean, val exists: Boolean)
    class BackupPeek(val ok: Boolean, val accounts: List<BackupAccount> = emptyList(), val error: String = "")
    class BackupDone(val ok: Boolean, val added: Int = 0, val updated: Int = 0, val error: String = "")

    fun backupExport(): ByteArray? =
        call("GET", "/backup", timeoutMs = 30_000, limit = 20_000_000)?.takeIf { it.ok }?.bytes

    private fun backupBody(zip: ByteArray) = JSONObject().put("data", Base64.encodeToString(zip, Base64.NO_WRAP))

    fun backupInspect(zip: ByteArray): BackupPeek {
        val r = call("POST", "/backup/inspect", backupBody(zip), timeoutMs = 30_000) ?: return BackupPeek(false)
        if (!r.ok) return BackupPeek(false, error = r.errorText())
        val arr = r.json()?.optJSONArray("accounts") ?: return BackupPeek(true)
        val list = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            BackupAccount(o.optString("email"), o.optBoolean("has_password"), o.optBoolean("exists"))
        }
        return BackupPeek(true, list)
    }

    fun backupImport(zip: ByteArray): BackupDone {
        val r = call("POST", "/backup/import", backupBody(zip), timeoutMs = 60_000) ?: return BackupDone(false)
        if (!r.ok) return BackupDone(false, error = r.errorText())
        val o = r.json()
        return BackupDone(true, o?.optInt("added") ?: 0, o?.optInt("updated") ?: 0)
    }

    companion object {
        fun resolveFxCoreDnsServers(
            dohReachable: Boolean,
            preferDotOnly: Boolean = false
        ): List<String> = buildList {
            if (preferDotOnly) {
                add("tls://9.9.9.9")
                add("tls://1.1.1.1")
                add("1.1.1.1")
                add("8.8.8.8")
            } else {
                add("1.1.1.1")
                add("8.8.8.8")
                add("tls://9.9.9.9")
                add("tls://1.1.1.1")
                if (dohReachable) {
                    add("https://1.1.1.1/dns-query")
                }
            }
        }

        fun buildFxCoreConfigJson(
            existingJson: String?,
            upstream: String?,
            dohReachable: Boolean,
            preferDotOnly: Boolean = false
        ): JSONObject {
            val root = runCatching {
                if (existingJson.isNullOrBlank()) JSONObject() else JSONObject(existingJson)
            }.getOrElse { JSONObject() }

            val cleanUpstream = upstream?.trim()?.takeIf { it.isNotEmpty() }
            val dnsObj = root.optJSONObject("dns") ?: JSONObject()
            val servers = JSONArray().apply {
                resolveFxCoreDnsServers(dohReachable = dohReachable, preferDotOnly = preferDotOnly)
                    .forEach { put(it) }
            }
            dnsObj.put("servers", servers)
            dnsObj.put("fallback_to_system", true)
            root.put("dns", dnsObj)

            val netObj = root.optJSONObject("network") ?: JSONObject()
            if (cleanUpstream != null) {
                netObj.put("upstream_proxy_enabled", true)
                netObj.put("upstream_proxy", cleanUpstream)
                netObj.put("upstream_proxy_type", "socks5")
            } else {
                netObj.put("upstream_proxy_enabled", false)
                netObj.put("upstream_proxy", "")
                netObj.put("upstream_proxy_type", "")
            }
            netObj.put("upstream_proxy_username", "")
            netObj.put("upstream_proxy_password", "")
            root.put("network", netObj)
            return root
        }

        fun writeFxCoreConfigFile(
            dataDir: File,
            upstream: String?,
            dohReachable: Boolean,
            preferDotOnly: Boolean = false
        ): Boolean = runCatching {
            dataDir.mkdirs()
            val target = File(dataDir, "config.json")
            val existing = runCatching { if (target.exists()) target.readText(Charsets.UTF_8) else null }.getOrNull()
            val updated = buildFxCoreConfigJson(
                existingJson = existing,
                upstream = upstream,
                dohReachable = dohReachable,
                preferDotOnly = preferDotOnly
            )
            val tmp = File(dataDir, "config.json.tmp")
            tmp.writeText(updated.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)

        fun countryArg(settings: FirefoxSettings): String =
            when (FirefoxSettings.normalizeMode(settings.mode)) {
                FirefoxSettings.MODE_FAST -> "fastest"
                FirefoxSettings.MODE_PICK -> settings.country.trim().uppercase(Locale.ROOT)
                else -> ""
            }

        fun buildArgs(
            nativeLibDir: String,
            dataDir: File,
            listenAddress: String,
            settings: FirefoxSettings,
            off: Boolean,
            upstream: String? = null,
            useTun: Boolean = false,
            tunMtu: Int = FirefoxVpnConfig.DEFAULT_MTU
        ): List<String> {
            val norm = settings.normalized()
            val cleanUpstream = upstream?.trim()?.takeIf { it.isNotEmpty() }
            // When chained behind Aether, SOCKS5 carries TCP only so HTTP/2 is enforced in one place.
            val effectiveTransport = if (cleanUpstream != null) "h2" else norm.transport
            return buildList {
                add("$nativeLibDir/libfxcore.so")
                add("-data-dir"); add(dataDir.path)
                add("-listen"); add(listenAddress)
                add("-country"); add(countryArg(norm))
                add("-transport"); add(effectiveTransport)
                add("-ip-version"); add(norm.ipVersion)
                if (off) add("-off")
                if (useTun && !off) {
                    add("-tun")
                    add("-tun-mtu")
                    add((if (tunMtu > 0) tunMtu else FirefoxVpnConfig.DEFAULT_MTU).toString())
                }
                if (cleanUpstream != null) {
                    add("-upstream")
                    add(cleanUpstream)
                }
            }
        }

        fun parseStatusSnapshot(o: JSONObject): FxStatusSnapshot {
            val stateObj = o.optJSONObject("state")
            val phase = stateObj?.optString("phase").orEmpty().ifBlank { o.optString("phase") }
            val stateCode = stateObj?.optString("code").orEmpty()
            val stateReason = stateObj?.optString("message").orEmpty()
                .ifBlank { stateObj?.optString("detail").orEmpty() }
                .ifBlank { stateObj?.optString("reason").orEmpty() }
            val connectFailure = o.optString("connect_failure")
            val rawProxy = o.opt("proxy")
            val proxyObj = rawProxy as? JSONObject
            val exitObj = o.optJSONObject("exit")
            val locObj = o.optJSONObject("location")
            val hasProxy = when (rawProxy) {
                is String -> rawProxy.isNotBlank() && !rawProxy.equals("null", ignoreCase = true)
                is JSONObject -> rawProxy.optString("address").isNotBlank() ||
                    rawProxy.optString("listen").isNotBlank() ||
                    rawProxy.length() > 0
                else -> false
            }
            val exitCountry = listOf(
                o.optString("exit_country"),
                o.optString("country_code"),
                o.optString("country"),
                proxyObj?.optString("country_code").orEmpty(),
                proxyObj?.optString("country").orEmpty(),
                exitObj?.optString("code").orEmpty(),
                exitObj?.optString("country").orEmpty(),
                locObj?.optString("code").orEmpty()
            ).firstOrNull { it.isNotBlank() }?.trim()?.uppercase(Locale.US).orEmpty()
            val exitCountryName = listOf(
                o.optString("exit_country_name"),
                o.optString("country_name"),
                proxyObj?.optString("country_name").orEmpty(),
                exitObj?.optString("name").orEmpty(),
                locObj?.optString("name").orEmpty()
            ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()

            return FxStatusSnapshot(
                phase = phase,
                connectPending = o.optBoolean("connect_pending", false),
                hasProxy = hasProxy,
                stateCode = stateCode,
                stateReason = stateReason,
                connectFailure = connectFailure,
                exitCountry = exitCountry,
                exitCountryName = exitCountryName
            )
        }

        fun parseLocationsJson(r: JSONObject): List<FxLocation>? {
            val arr = r.optJSONArray("locations") ?: return null
            return parseLocationArray(arr)
        }

        private fun parseLocationArray(arr: JSONArray): List<FxLocation> =
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                parseSingleLocation(o)
            }

        private fun parseSingleLocation(o: JSONObject): FxLocation? {
            val code = o.optString("code").uppercase(Locale.US)
            if (code.length != 2) return null
            return FxLocation(
                code = code,
                name = o.optString("name", code),
                city = o.optString("city"),
                recommended = o.optBoolean("recommended"),
                pingMs = o.optLong("ping_ms"),
                pingError = o.optString("ping_error")
            )
        }

        fun parsePingNdjsonLine(rawLine: String): FxPingEvent? {
            val line = rawLine.trim()
            if (line.isEmpty()) return null
            val o = try {
                JSONObject(line)
            } catch (_: Exception) {
                return null
            }
            return when (o.optString("type").lowercase(Locale.US)) {
                "start" -> {
                    val arr = o.optJSONArray("codes")
                    val codes = if (arr != null) {
                        (0 until arr.length()).mapNotNull { i ->
                            arr.optString(i).trim().uppercase(Locale.US).takeIf { it.isNotEmpty() }
                        }
                    } else {
                        emptyList()
                    }
                    FxPingEvent.Start(codes)
                }
                "location" -> {
                    val locObj = o.optJSONObject("location") ?: o
                    val loc = parseSingleLocation(locObj) ?: return null
                    FxPingEvent.Location(loc)
                }
                "result" -> {
                    val locs = parseLocationsJson(o) ?: emptyList()
                    FxPingEvent.Result(locs)
                }
                "error" -> {
                    val msg = o.optString("error").ifBlank { o.optString("message") }
                    FxPingEvent.Error(msg)
                }
                else -> null
            }
        }

        internal fun streamNdjsonBody(
            input: InputStream,
            chunked: Boolean,
            isPastDeadline: () -> Boolean = { false },
            onEvent: (FxPingEvent) -> Unit
        ) {
            val lineBuf = ByteArrayOutputStream()
            fun emitAvailableLines() {
                val raw = lineBuf.toByteArray()
                var start = 0
                for (idx in raw.indices) {
                    if (raw[idx] == '\n'.code.toByte()) {
                        val line = String(raw, start, idx - start, Charsets.UTF_8).trimEnd('\r')
                        parsePingNdjsonLine(line)?.let(onEvent)
                        start = idx + 1
                    }
                }
                if (start > 0) {
                    lineBuf.reset()
                    if (start < raw.size) {
                        lineBuf.write(raw, start, raw.size - start)
                    }
                }
            }

            if (chunked) {
                while (!isPastDeadline()) {
                    val sizeLine = readCrLfLine(input) ?: break
                    val sizeHex = sizeLine.trim().substringBefore(';')
                    val chunkSize = sizeHex.toIntOrNull(16) ?: break
                    if (chunkSize == 0) break
                    var remaining = chunkSize
                    val buf = ByteArray(minOf(chunkSize, 4096))
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, remaining))
                        if (n < 0) break
                        lineBuf.write(buf, 0, n)
                        remaining -= n
                        emitAvailableLines()
                    }
                    // Consume trailing CRLF after chunk payload
                    readCrLfLine(input)
                }
            } else {
                val buf = ByteArray(2048)
                while (!isPastDeadline()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    lineBuf.write(buf, 0, n)
                    emitAvailableLines()
                }
            }
            if (lineBuf.size() > 0) {
                val tail = String(lineBuf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
                parsePingNdjsonLine(tail)?.let(onEvent)
            }
        }

        private fun readCrLfLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else String(out.toByteArray(), Charsets.ISO_8859_1)
                if (b == '\n'.code) {
                    return String(out.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
                }
                out.write(b)
            }
        }

        fun mapApiErrorMessage(ctx: Context, httpCode: Int, rawError: String): String {
            val lower = rawError.lowercase(Locale.ROOT)
            return when {
                httpCode == 409 ||
                    lower.contains("start the proxy first") ||
                    lower.contains("no account") ||
                    lower.contains("no_account") -> ctx.getString(R.string.fx_err_sign_in_first)
                lower.contains("timeout") || lower.contains("timed out") -> ctx.getString(R.string.fx_err_timeout)
                rawError.isNotBlank() -> rawError
                else -> ctx.getString(R.string.fx_err_timeout)
            }
        }

        fun stageProgressMessage(ctx: Context, snapshot: FxStatusSnapshot?, hasUpstream: Boolean): String {
            val code = snapshot?.stateCode?.lowercase(Locale.ROOT).orEmpty()
            val phase = snapshot?.phase?.lowercase(Locale.ROOT).orEmpty()
            val connectPending = snapshot?.connectPending == true
            return when {
                phase == "starting" -> ctx.getString(R.string.fx_stage_starting)
                phase == "waiting" -> ctx.getString(R.string.fx_stage_waiting)
                phase == "running" && connectPending -> ctx.getString(R.string.fx_stage_connecting)
                code.contains("auth") || code.contains("account") || code.contains("token") ||
                    code.contains("reauth") || phase.contains("auth") ->
                    ctx.getString(R.string.fx_stage_auth)
                code.contains("aether") || code.contains("upstream") || code.contains("warp") ||
                    (hasUpstream && phase != "running") ->
                    ctx.getString(R.string.fx_stage_aether)
                else -> ctx.getString(R.string.fx_stage_mozilla)
            }
        }

        fun parseAccountListJson(r: JSONObject): AccountList {
            val threshold = r.optDouble("switch_threshold_percent", 95.0)
            val arr = r.optJSONArray("accounts") ?: return AccountList(emptyList(), threshold)
            val list = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val usage = o.optJSONObject("usage")
                val rawReset = usage?.optString("reset_at").orEmpty().take(10)
                val cleanReset = rawReset.takeIf { it.isNotEmpty() && !it.startsWith("0001") } ?: ""
                val topUsed = if (o.has("used_percent")) o.optDouble("used_percent", Double.NaN) else Double.NaN
                val nestedUsed = if (usage != null && usage.has("used_percent")) {
                    usage.optDouble("used_percent", Double.NaN)
                } else {
                    Double.NaN
                }
                val resolvedUsed = when {
                    !topUsed.isNaN() -> topUsed
                    !nestedUsed.isNaN() -> nestedUsed
                    else -> {
                        val limit = usage?.optLong("limit_bytes") ?: 0L
                        val rem = usage?.optLong("remaining_bytes") ?: 0L
                        if (limit > 0L) ((limit - rem).coerceAtLeast(0L) * 100.0 / limit) else 0.0
                    }
                }.coerceIn(0.0, 100.0)
                FxAccountInfo(
                    id = o.optString("id"),
                    email = o.optString("email"),
                    status = o.optString("status"),
                    reason = o.optString("reason"),
                    usedPercent = resolvedUsed,
                    active = o.optBoolean("active"),
                    unlimited = usage?.optBoolean("unlimited") ?: false,
                    limitBytes = usage?.optLong("limit_bytes") ?: 0L,
                    remainingBytes = usage?.optLong("remaining_bytes") ?: 0L,
                    resetDate = cleanReset,
                    enabled = o.optBoolean("enabled", true),
                    hasPassword = o.optBoolean("has_password")
                )
            }
            return AccountList(list, threshold)
        }

        private fun normalizeUsageDayKey(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return if (digits.length >= 8) digits.substring(0, 8) else ""
        }

        private fun parseUsageDayObject(dayKey: String, obj: JSONObject): FxDailyUsageDay {
            val vpn = obj.optJSONObject("vpn")
            val direct = obj.optJSONObject("direct")
            val vpnUp = (vpn?.optLong("up") ?: obj.optLong("vpn_up", obj.optLong("up", 0L))).coerceAtLeast(0L)
            val vpnDown = (vpn?.optLong("down") ?: obj.optLong("vpn_down", obj.optLong("down", 0L))).coerceAtLeast(0L)
            val dirUp = (direct?.optLong("up") ?: obj.optLong("direct_up", 0L)).coerceAtLeast(0L)
            val dirDown = (direct?.optLong("down") ?: obj.optLong("direct_down", 0L)).coerceAtLeast(0L)
            return FxDailyUsageDay(
                dayKey = dayKey,
                vpnUpBytes = vpnUp,
                vpnDownBytes = vpnDown,
                directUpBytes = dirUp,
                directDownBytes = dirDown
            )
        }

        fun parseUsageJson(r: JSONObject): FxDailyUsageReport {
            val merged = linkedMapOf<String, FxDailyUsageDay>()
            val daysObj = r.optJSONObject("days")
            if (daysObj != null) {
                daysObj.keys().forEach { key ->
                    val norm = normalizeUsageDayKey(key)
                    val entry = daysObj.optJSONObject(key)
                    if (norm.isNotEmpty() && entry != null) {
                        merged[norm] = parseUsageDayObject(norm, entry)
                    }
                }
            }
            val daysArr = r.optJSONArray("days") ?: r.optJSONArray("history")
            if (daysArr != null) {
                for (i in 0 until daysArr.length()) {
                    val entry = daysArr.optJSONObject(i) ?: continue
                    val rawDay = entry.optString("day").ifBlank {
                        entry.optString("date").ifBlank { entry.optString("day_key") }
                    }
                    val norm = normalizeUsageDayKey(rawDay)
                    if (norm.isNotEmpty()) {
                        merged[norm] = parseUsageDayObject(norm, entry)
                    }
                }
            }
            if (merged.isEmpty()) {
                r.keys().forEach { key ->
                    val norm = normalizeUsageDayKey(key)
                    val entry = r.optJSONObject(key)
                    if (norm.isNotEmpty() && entry != null) {
                        merged[norm] = parseUsageDayObject(norm, entry)
                    }
                }
            }
            return FxDailyUsageReport(days = merged.values.sortedBy { it.dayKey })
        }

        fun parseSignInJson(o: JSONObject, httpOk: Boolean = true): FxSignIn {
            if (!httpOk) {
                val msg = o.optString("message")
                val err = o.optString("error").ifBlank { msg }.ifBlank { "error" }
                if (err.contains("unknown sign-in", ignoreCase = true)) {
                    return FxSignIn("", "failed", msg, err, "unknown_sign_in", "")
                }
                return FxSignIn("", "failed", msg, err, o.optString("error_code"), "")
            }
            return FxSignIn(
                id = o.optString("id"),
                step = o.optString("step"),
                message = o.optString("message"),
                error = o.optString("error"),
                errorCode = o.optString("error_code"),
                captcha = o.optString("captcha"),
                updated = o.optString("updated")
            )
        }

        fun parseSignInResponse(r: Resp?, fallbackId: String = ""): FxSignIn? {
            if (r == null) return null
            val o = r.json()
            val id = o?.optString("id")?.takeIf { it.isNotBlank() } ?: fallbackId
            val errText = (o?.optString("error").orEmpty() + " " + (o?.optString("message").orEmpty()) + " " + r.body).trim()
            if (r.code == 409 || errText.contains("not waiting for input", ignoreCase = true)) {
                return FxSignIn(
                    id = id,
                    step = "working",
                    message = "",
                    error = "",
                    errorCode = "already_answered",
                    captcha = "",
                    updated = o?.optString("updated").orEmpty()
                )
            }
            if (r.code == 404 || errText.contains("unknown sign-in", ignoreCase = true)) {
                val msg = o?.optString("message").orEmpty()
                val err = o?.optString("error").orEmpty().ifBlank { msg }.ifBlank { "unknown sign-in" }
                return FxSignIn(
                    id = id,
                    step = "failed",
                    message = msg,
                    error = err,
                    errorCode = "unknown_sign_in",
                    captcha = ""
                )
            }
            if (!r.ok) {
                return null
            }
            if (o != null) {
                return parseSignInJson(o, httpOk = true)
            }
            return null
        }

        /** Maps fatal `/status` states (`state.code` or `connect_failure`) to user-facing localized messages. */
        fun isFatalErrorCode(code: String?): Boolean {
            val norm = code?.trim()?.lowercase(Locale.US).orEmpty()
            return norm in FATAL_ERROR_CODES
        }

        private val FATAL_ERROR_CODES = setOf(
            "no_accounts",
            "no_usable_account",
            "sign_in",
            "quota",
            "not_entitled",
            "region",
            "location_refused"
        )

        fun fatalStatusMessage(ctx: Context, status: FxStatusSnapshot): String? {
            val stateCodeNorm = status.stateCode.trim().lowercase(Locale.US)
            val failureNorm = status.connectFailure.trim().lowercase(Locale.US)
            return when {
                stateCodeNorm == "no_accounts" || failureNorm == "no_accounts" ->
                    ctx.getString(R.string.fx_err_no_account)
                stateCodeNorm == "no_usable_account" || failureNorm == "no_usable_account" ->
                    ctx.getString(R.string.fx_err_no_usable, status.stateReason.ifBlank { "" }).trim()
                stateCodeNorm == "sign_in" || failureNorm == "sign_in" ->
                    ctx.getString(R.string.fx_err_sign_in)
                stateCodeNorm == "quota" || failureNorm == "quota" ->
                    ctx.getString(R.string.fx_err_quota)
                stateCodeNorm == "not_entitled" || failureNorm == "not_entitled" ->
                    ctx.getString(R.string.fx_err_not_entitled)
                stateCodeNorm == "region" || failureNorm == "region" ->
                    ctx.getString(R.string.fx_err_region)
                stateCodeNorm == "location_refused" || failureNorm == "location_refused" ->
                    ctx.getString(R.string.fx_err_location)
                status.phase.equals("error", ignoreCase = true) && status.stateCode.isNotBlank() ->
                    status.stateReason.ifBlank { "Error: ${status.stateCode}" }
                else -> status.connectFailure.takeIf { it.isNotBlank() }
            }
        }

        fun parseUpstreamPort(upstream: String?): Int? {
            val raw = upstream?.trim().orEmpty()
            if (raw.isEmpty()) return null
            return raw.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 }
        }

        fun probeSocks5Connect(
            socksHost: String = "127.0.0.1",
            socksPort: Int,
            targetHost: String = "vpn.mozilla.org",
            targetPort: Int = 443,
            timeoutMs: Int = 6_000
        ): Boolean {
            if (socksPort !in 1..65535) return false
            val hostBytes = targetHost.toByteArray(Charsets.US_ASCII)
            if (hostBytes.isEmpty() || hostBytes.size > 255) return false
            return runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(socksHost, socksPort), timeoutMs)
                    s.soTimeout = timeoutMs
                    val out = s.getOutputStream()
                    val inp = s.getInputStream()
                    // SOCKS5 no-auth greeting
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    val greet = ByteArray(2)
                    var read = 0
                    while (read < 2) {
                        val n = inp.read(greet, read, 2 - read)
                        if (n < 0) return@runCatching false
                        read += n
                    }
                    if (greet[0] != 0x05.toByte() || greet[1] != 0x00.toByte()) {
                        return@runCatching false
                    }
                    // SOCKS5 CONNECT domain
                    val req = ByteArray(7 + hostBytes.size)
                    req[0] = 0x05
                    req[1] = 0x01 // CONNECT
                    req[2] = 0x00 // RSV
                    req[3] = 0x03 // DOMAINNAME
                    req[4] = hostBytes.size.toByte()
                    System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
                    req[5 + hostBytes.size] = ((targetPort shr 8) and 0xFF).toByte()
                    req[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
                    out.write(req)
                    out.flush()
                    val respHead = ByteArray(4)
                    var respRead = 0
                    while (respRead < 4) {
                        val n = inp.read(respHead, respRead, 4 - respRead)
                        if (n < 0) return@runCatching false
                        respRead += n
                    }
                    respHead[0] == 0x05.toByte() && respHead[1] == 0x00.toByte()
                }
            }.getOrDefault(false)
        }

        suspend fun pollSocks5UpstreamReady(
            socksHost: String = "127.0.0.1",
            socksPort: Int,
            targetHost: String = "vpn.mozilla.org",
            targetPort: Int = 443,
            maxWaitMs: Long = 15_000L,
            intervalMs: Long = 1_000L,
            perTryTimeoutMs: Int = 6_000
        ): Boolean {
            if (socksPort !in 1..65535) return false
            val deadline = SystemClock.elapsedRealtime() + maxWaitMs
            while (SystemClock.elapsedRealtime() < deadline) {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    probeSocks5Connect(
                        socksHost = socksHost,
                        socksPort = socksPort,
                        targetHost = targetHost,
                        targetPort = targetPort,
                        timeoutMs = perTryTimeoutMs
                    )
                }
                if (ok) return true
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                delay(minOf(intervalMs, remaining))
            }
            return false
        }
    }
}
