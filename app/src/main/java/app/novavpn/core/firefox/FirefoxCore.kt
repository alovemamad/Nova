package app.novavpn.core.firefox

import android.content.Context
import android.util.Base64
import app.novavpn.ServiceLocator
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.VpnProfile
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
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
    val hasPassword: Boolean = false,
) {
    /** "12.3 GB / 50.0 GB · 2026-01-31", or "" when Mozilla has not reported the data yet. */
    fun quotaText(): String = fxQuotaText(unlimited, limitBytes, remainingBytes, resetDate)

    /** The stored sign-in no longer works: the person has to sign in again. */
    val needsSignIn: Boolean get() = status.contains("reauth", ignoreCase = true)
}

/** One sign-in as the core reports it; [step] is working, need_*, done, failed or cancelled. */
data class FxSignIn(
    val id: String,
    val step: String,
    val message: String,
    val error: String,
    val errorCode: String,
    val captcha: String,
) {
    val finished: Boolean get() = step == "done" || step == "failed" || step == "cancelled"
    val waitsForPerson: Boolean get() = step.startsWith("need_")
    val shouldPoll: Boolean get() = id.isNotEmpty() && !finished && (!waitsForPerson || step == "need_email_link")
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
) {
    val isConnectedWithoutPortCheck: Boolean
        get() = phase == "running" && !connectPending && hasProxy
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
    @Volatile private var addr: String? = null
    @Volatile private var token: String? = null
    @Volatile var lastCallFailure: String? = null
        private set
    private val intentionalStop = AtomicBoolean(false)

    override val alive: Boolean get() = proc?.isAlive == true
    val apiReady: Boolean get() = addr != null && token != null

    /**
     * Starts the core using explicit [listenAddress] (or [AppSettings.localSocksPort] when null).
     * With [off] = true it only manages accounts and locations (`-off`).
     */
    fun start(
        profile: VpnProfile,
        settings: AppSettings = AppSettings(),
        off: Boolean,
        upstream: String? = null,
        listenAddress: String? = null
    ) {
        val nl = ctx.applicationInfo.nativeLibraryDir
        val dir = Fx.dataDir(ctx).apply { mkdirs() }
        val bindHost = if (settings.shareProxyOnLan && !off) "0.0.0.0" else "127.0.0.1"
        val listen = listenAddress ?: "$bindHost:${settings.localSocksPort}"
        val args = buildArgs(
            nativeLibDir = nl,
            dataDir = dir,
            listenAddress = listen,
            profile = profile,
            off = off,
            upstream = upstream
        )
        val pb = ProcessBuilder(args).directory(dir).redirectErrorStream(true)
        pb.environment().apply {
            put("HOME", dir.path)
            put("TMPDIR", ctx.cacheDir.path)
        }
        intentionalStop.set(false)
        // A token left by an earlier run must never be mistaken for this run's.
        runCatching { File(dir, "local-api.token").delete() }
        LogRepository.i("FirefoxCore", "exec: firefox core " + args.drop(1).joinToString(" "))
        val p = pb.start()
        proc = p
        thread(isDaemon = true, name = "firefox-log") {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.startsWith("FXCORE_READY ")) {
                        val a = line.removePrefix("FXCORE_READY ").trim()
                        token = readToken(dir)
                        addr = a
                    } else {
                        LogRepository.i("fxcore", line)
                    }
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

    override fun stop(graceMs: Long) {
        intentionalStop.set(true)
        val p = proc ?: return
        proc = null
        addr = null
        token = null
        // Closing the pipes ends the core's standard input, which stops it cleanly; SIGTERM does the same.
        runCatching { p.destroy() }
        try {
            if (!p.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
            }
        } catch (_: InterruptedException) {
            runCatching { p.destroyForcibly() }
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
            lastCallFailure = "null (api not ready: addr=${a != null}, token=${t != null})"
            return null
        }
        val host = a.substringBeforeLast(':')
        val port = a.substringAfterLast(':').toIntOrNull()
        if (port == null) {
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
                    lastCallFailure = "null (malformed HTTP response, bytes=${raw.size})"
                } else if (!resp.ok) {
                    lastCallFailure = "HTTP ${resp.code}: ${resp.errorText().ifBlank { resp.body.take(120) }}"
                } else {
                    lastCallFailure = null
                }
                resp
            }
        } catch (e: Exception) {
            lastCallFailure = "null (${e::class.java.simpleName}: ${e.message})"
            null
        }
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

    fun locations(): List<FxLocation>? {
        val r = call("GET", "/locations", timeoutMs = 45_000)?.takeIf { it.ok }?.json() ?: return null
        return parseLocationsJson(r)
    }

    /** Measures the delay of every location through the running tunnel (409 when off). */
    fun pingLocations(): Boolean =
        call("POST", "/locations/ping", JSONObject().put("fresh", true), timeoutMs = 150_000)?.ok == true

    /** The stored accounts in priority order, and the share of data (percent) after which the next one takes over. */
    class AccountList(val accounts: List<FxAccountInfo>, val thresholdPercent: Double)

    fun accountList(): AccountList? {
        val r = call("GET", "/accounts")?.takeIf { it.ok }?.json() ?: return null
        return parseAccountListJson(r)
    }

    fun accounts(): List<FxAccountInfo>? = accountList()?.accounts

    fun signInStart(email: String, password: String): FxSignIn? =
        parseSignInResponse(call("POST", "/signin", JSONObject().put("email", email).put("password", password)))

    fun signInGet(id: String): FxSignIn? = signInGetWithDiag(id).first

    fun signInGetWithDiag(id: String): Pair<FxSignIn?, String?> {
        val r = call("GET", "/signin/$id") ?: return null to (lastCallFailure ?: "null (call returned null)")
        val parsed = parseSignInResponse(r)
        if (parsed == null) {
            return null to "HTTP ${r.code} (invalid JSON: ${r.body.take(120)})"
        }
        val diag = if (!r.ok) "HTTP ${r.code}: ${r.errorText().ifBlank { r.body.take(120) }}" else null
        return parsed to diag
    }

    fun signInAnswer(id: String, value: String): FxSignIn? =
        parseSignInResponse(call("POST", "/signin/$id", JSONObject().put("value", value)))

    fun signInCancel(id: String) {
        call("DELETE", "/signin/$id")
    }

    fun removeAccount(id: String): Boolean = call("DELETE", "/accounts/$id")?.ok == true

    // ------------------------------------------------- account management

    /** The outcome of a request that answers only "done" or a reason; [error] is "" when the core could not be reached. */
    class Op(val ok: Boolean, val error: String = "")

    private fun op(r: Resp?): Op = when {
        r == null -> Op(false)
        r.ok -> Op(true)
        else -> Op(false, r.errorText())
    }

    fun setAccountOrder(ids: List<String>): Op =
        op(call("POST", "/accounts/order", JSONObject().put("ids", JSONArray(ids))))

    fun setAccountEnabled(id: String, enabled: Boolean): Op =
        op(call("POST", "/accounts/$id/enabled", JSONObject().put("enabled", enabled)))

    fun refreshAccount(id: String): Op =
        op(call("POST", "/accounts/$id/refresh", JSONObject(), timeoutMs = 70_000))

    fun activateAccount(id: String): Op =
        op(call("POST", "/accounts/$id/activate", JSONObject(), timeoutMs = 30_000))

    fun setSwitchThreshold(percent: Double): Op {
        val cur = call("GET", "/settings")?.takeIf { it.ok }?.json() ?: return Op(false)
        val cfg = cur.optJSONObject("config") ?: return Op(false)
        val acc = cfg.optJSONObject("accounts") ?: JSONObject().also { cfg.put("accounts", it) }
        acc.put("switch_threshold_percent", percent)
        return op(call("PUT", "/settings", JSONObject().put("config", cfg), timeoutMs = 20_000))
    }

    // ------------------------------------------------------ sign-in again

    fun signInAgain(accountId: String): FxSignIn? {
        val r = call("POST", "/signin", JSONObject().put("account_id", accountId)) ?: return null
        if (r.code == 409) return FxSignIn("", "failed", "", "", "need_password", "")
        return parseSignInResponse(r)
    }

    // ------------------------------------------------------ browser sign-in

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

    // ------------------------------------------------------ backup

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
        fun countryArg(profile: VpnProfile): String = when (profile.fxMode.lowercase(Locale.ROOT)) {
            "fast" -> "fastest"
            "pick" -> profile.fxCountry.trim().uppercase(Locale.ROOT)
            else -> ""
        }

        fun buildArgs(
            nativeLibDir: String,
            dataDir: File,
            listenAddress: String,
            profile: VpnProfile,
            off: Boolean,
            upstream: String? = null
        ): List<String> {
            val cleanUpstream = upstream?.trim()?.takeIf { it.isNotEmpty() }
            val requestedTransport = profile.fxTransport.trim().lowercase(Locale.ROOT).ifBlank { "h2" }
            val effectiveTransport = if (cleanUpstream != null) "h2" else requestedTransport
            val effectiveIpVersion = profile.fxIpVersion.trim().lowercase(Locale.ROOT).ifBlank { "auto" }
            return buildList {
                add("$nativeLibDir/libfxcore.so")
                add("-data-dir"); add(dataDir.path)
                add("-listen"); add(listenAddress)
                add("-country"); add(countryArg(profile))
                add("-transport"); add(effectiveTransport)
                add("-ip-version"); add(effectiveIpVersion)
                if (off) add("-off")
                if (cleanUpstream != null) {
                    add("-upstream")
                    add(cleanUpstream)
                }
            }
        }

        fun parseStatusSnapshot(o: JSONObject): FxStatusSnapshot {
            val stateObj = o.optJSONObject("state")
            val stateCode = stateObj?.optString("code").orEmpty()
            val stateReason = stateObj?.optString("message").orEmpty()
                .ifBlank { stateObj?.optString("detail").orEmpty() }
                .ifBlank { stateObj?.optString("reason").orEmpty() }
            val connectFailure = o.optString("connect_failure")
            val rawProxy = o.opt("proxy")
            val hasProxy = when (rawProxy) {
                is String -> rawProxy.isNotBlank() && !rawProxy.equals("null", ignoreCase = true)
                is JSONObject -> rawProxy.optString("address").isNotBlank() ||
                    rawProxy.optString("listen").isNotBlank() ||
                    rawProxy.length() > 0
                else -> false
            }
            return FxStatusSnapshot(
                phase = o.optString("phase"),
                connectPending = o.optBoolean("connect_pending", false),
                hasProxy = hasProxy,
                stateCode = stateCode,
                stateReason = stateReason,
                connectFailure = connectFailure
            )
        }

        fun parseLocationsJson(r: JSONObject): List<FxLocation>? {
            val arr = r.optJSONArray("locations") ?: return null
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("code").uppercase(Locale.US)
                if (code.length != 2) {
                    null
                } else {
                    FxLocation(
                        code = code,
                        name = o.optString("name", code),
                        city = o.optString("city"),
                        recommended = o.optBoolean("recommended"),
                        pingMs = o.optLong("ping_ms"),
                        pingError = o.optString("ping_error")
                    )
                }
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
                FxAccountInfo(
                    id = o.optString("id"),
                    email = o.optString("email"),
                    status = o.optString("status"),
                    reason = o.optString("reason"),
                    usedPercent = o.optDouble("used_percent", 0.0),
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

        fun parseSignInJson(o: JSONObject, httpOk: Boolean = true): FxSignIn {
            if (!httpOk) {
                val err = o.optString("error", "error")
                if (err.contains("unknown sign-in", ignoreCase = true)) {
                    return FxSignIn("", "failed", "", "", "unknown_sign_in", "")
                }
                return FxSignIn("", "failed", "", err, o.optString("error_code"), "")
            }
            return FxSignIn(
                id = o.optString("id"),
                step = o.optString("step"),
                message = o.optString("message"),
                error = o.optString("error"),
                errorCode = o.optString("error_code"),
                captcha = o.optString("captcha")
            )
        }

        private fun parseSignInResponse(r: Resp?): FxSignIn? {
            if (r == null) return null
            val o = r.json()
            if (o != null) return parseSignInJson(o, httpOk = r.ok)
            if (!r.ok && (r.code == 404 || r.body.contains("unknown sign-in", ignoreCase = true))) {
                return FxSignIn("", "failed", "", "", "unknown_sign_in", "")
            }
            return null
        }

        /** Maps fatal `/status` states (`state.code` or `connect_failure`) to user-facing localized messages. */
        fun fatalStatusMessage(ctx: Context, status: FxStatusSnapshot): String? = when (status.stateCode) {
            "no_accounts" -> ctx.getString(R.string.fx_err_no_account)
            "no_usable_account" -> ctx.getString(R.string.fx_err_no_usable, status.stateReason.ifBlank { "" }).trim()
            else -> when (status.connectFailure) {
                "sign_in" -> ctx.getString(R.string.fx_err_sign_in)
                "quota" -> ctx.getString(R.string.fx_err_quota)
                "not_entitled" -> ctx.getString(R.string.fx_err_not_entitled)
                "region" -> ctx.getString(R.string.fx_err_region)
                "location_refused" -> ctx.getString(R.string.fx_err_location)
                else -> null
            }
        }
    }
}

/**
 * Process-wide helper for everything about the Firefox core that is not the VPN session itself:
 * the data folder, whether an account exists, and a short-lived "management" core (proxy off) that
 * the sign-in screen and the location list talk to while the VPN is not running.
 */
object Fx {
    /** The running VPN session's core, set by [TunnelStartOrchestrator] while it runs. */
    @Volatile
    var session: FirefoxCore? = null

    /** True when at least one Firefox account is stored on this device. */
    val hasAccount = MutableStateFlow(false)

    @Volatile
    var lastApiFailure: String? = null
        private set

    private var adhoc: FirefoxCore? = null

    fun dataDir(ctx: Context): File = File(ctx.filesDir, "firefox")

    /** A core whose API is up right now (never starts one), or null. */
    fun peek(): FirefoxCore? {
        val running = session
        if (running != null && running.alive && running.apiReady) return running
        val a = synchronized(this) { adhoc }
        return if (a != null && a.alive && a.apiReady) a else null
    }

    /** True while a VPN session's own Firefox core runs. */
    val sessionRunning: Boolean get() = session?.alive == true

    fun accountCount(ctx: Context): Int =
        File(dataDir(ctx), "accounts").listFiles()?.count { it.isDirectory } ?: 0

    fun refresh(ctx: Context) {
        hasAccount.value = accountCount(ctx) > 0
    }

    /**
     * Runs [block] against a core whose API answers: the VPN session's own while it runs, else a
     * management core started for the purpose (and kept until [releaseManagement]). Null when no
     * core could be reached.
     */
    suspend fun <T> withApi(ctx: Context, block: (FirefoxCore) -> T?): T? = withContext(Dispatchers.IO) {
        lastApiFailure = null
        // The VPN session owns the data folder while it runs: talk to its core, never start a second one.
        val running = session
        if (running != null && running.alive) {
            if (running.awaitApi(20_000)) return@withContext block(running)
            lastApiFailure = "session core awaitApi timed out (alive=${running.alive})"
            return@withContext null
        }
        val (settings, profile) = runCatching {
            val repo = ServiceLocator.settingsRepository
            repo.getSettings() to repo.getActiveProfile()
        }.getOrElse { AppSettings() to VpnProfile(id = "default", name = "Default") }

        var startErr: String? = null
        val c: FirefoxCore? = synchronized(this@Fx) {
            var cur = adhoc
            if (cur == null || !cur.alive) {
                cur = FirefoxCore(ctx.applicationContext)
                try {
                    cur.start(profile = profile, settings = settings, off = true)
                    adhoc = cur
                } catch (e: Exception) {
                    startErr = "${e::class.java.simpleName}: ${e.message}"
                    LogRepository.e("FirefoxCore", "Could not start the Firefox core: ${e.message}")
                    cur = null
                }
            }
            cur
        }
        if (c == null) {
            lastApiFailure = "management core start failed (${startErr ?: "unknown"})"
            return@withContext null
        }
        if (!c.awaitApi(20_000)) {
            lastApiFailure = "management core awaitApi timed out (alive=${c.alive}, apiReady=${c.apiReady})"
            return@withContext null
        }
        block(c)
    }

    /** Stops the management core (the VPN session's core is left alone). */
    fun releaseManagement() {
        val c = synchronized(this) { adhoc.also { adhoc = null } }
        c?.stop()
    }
}

private fun gb(b: Long): String = String.format(Locale.US, "%.1f GB", b / 1_073_741_824.0)

fun fxQuotaText(unlimited: Boolean, limit: Long, remaining: Long, reset: String): String {
    if (unlimited) return "Unlimited"
    if (limit <= 0) return ""
    return "${gb(remaining.coerceAtLeast(0))} / ${gb(limit)}" + if (reset.isNotBlank()) " · $reset" else ""
}

/** Localized sign-in error text from `FxSignIn`. */
fun fxSignInErrorText(ctx: Context, f: FxSignIn): String {
    if (f.errorCode == "unknown_sign_in" || f.error.contains("unknown sign-in", ignoreCase = true)) {
        return ctx.getString(R.string.fx_e_failed)
    }
    val id = when (f.errorCode) {
        "no_account" -> R.string.fx_e_no_account
        "wrong_password" -> R.string.fx_e_wrong_password
        "no_password" -> R.string.fx_e_no_password
        "too_many_attempts", "too_many_codes" -> R.string.fx_e_too_many
        "unblock_code_rejected", "wrong_code", "wrong_totp" -> R.string.fx_e_wrong_code
        "timed_out" -> R.string.fx_e_timed_out
        "network" -> R.string.fx_e_network
        "blocked", "token_blocked" -> R.string.fx_e_blocked
        else -> 0
    }
    return if (id != 0) ctx.getString(id) else f.error.ifBlank { ctx.getString(R.string.fx_e_failed) }
}

/** What the Firefox location list holds when no core could be asked: the last list that was fetched. */
object FxLocationCache {
    private const val KEY = "locations"

    fun load(ctx: Context): List<FxLocation> = try {
        val arr = JSONArray(ctx.getSharedPreferences("fx", Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            FxLocation(o.getString("c"), o.optString("n"), o.optString("t"), o.optBoolean("r"))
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
