package app.novavpn.core.net

import app.novavpn.core.SessionProxyAuth
import app.novavpn.data.log.LogRepository
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 18 (S1 + S2): Lightweight persistent SOCKS5 TCP relay (RFC 1928 + RFC 1929).
 *
 * - Keeps a stable listening port (default 10808, auto-falling back to the next free port if busy)
 *   and persistent credentials across core restarts / reconnects in both VPN and PROXY_ONLY modes.
 * - Dynamically swaps upstream `(host, port, auth)` via [updateUpstream] without dropping the listener.
 * - Rejects UDP ASSOCIATE / BIND with RFC 1928 command-not-supported (0x07).
 * - When bound for LAN sharing (`0.0.0.0`), accepts only private IPv4 ranges (10/8, 172.16/12,
 *   192.168/16, 169.254/16) plus loopback for local apps/self-tests.
 */
class FixedPortSocksRelay(
    private val logger: (String) -> Unit = { LogRepository.i("FixedRelay", it) },
    private val upstreamReadyTimeoutMs: Long = DEFAULT_UPSTREAM_READY_TIMEOUT_MS,
    private val clientSocketTimeoutMs: Int = DEFAULT_CLIENT_SO_TIMEOUT_MS
) {
    data class UpstreamTarget(
        val host: String = "127.0.0.1",
        val port: Int,
        val auth: SessionProxyAuth? = null
    )

    data class StartResult(
        val bindHost: String,
        val requestedPort: Int,
        val actualPort: Int,
        val authRequired: Boolean,
        val portFallbackUsed: Boolean
    )

    private val running = AtomicBoolean(false)
    private val upstreamRef = AtomicReference<UpstreamTarget?>(null)
    private val lock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var activeBindHost: String = "127.0.0.1"

    @Volatile
    private var activeRequestedPort: Int = 0

    @Volatile
    private var activePort: Int = 0

    @Volatile
    private var activeAuth: SessionProxyAuth? = null

    @Volatile
    private var activeLanRestricted: Boolean = false

    private val activeSockets: MutableSet<Socket> = Collections.synchronizedSet(mutableSetOf())
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nova-fixed-relay").apply { isDaemon = true }
    }

    val isRunning: Boolean get() = running.get()
    val listeningPort: Int get() = activePort
    val requestedPort: Int get() = activeRequestedPort
    val bindHost: String get() = activeBindHost
    val authRequired: Boolean get() = activeAuth != null
    val portFallbackUsed: Boolean get() = activePort > 0 && activeRequestedPort > 0 && activePort != activeRequestedPort

    fun startOrUpdate(
        bindHost: String,
        requestedPort: Int,
        clientAuth: SessionProxyAuth?,
        upstream: UpstreamTarget?,
        enforcePrivateLanAcl: Boolean = bindHost == "0.0.0.0"
    ): StartResult = synchronized(lock) {
        val safeRequested = requestedPort.coerceIn(1024, 65535)
        val sameListener = running.get() &&
            serverSocket?.isClosed == false &&
            activeBindHost == bindHost &&
            activeRequestedPort == safeRequested &&
            activeAuth == clientAuth &&
            activeLanRestricted == enforcePrivateLanAcl

        if (sameListener) {
            updateUpstream(upstream)
            return StartResult(
                bindHost = activeBindHost,
                requestedPort = activeRequestedPort,
                actualPort = activePort,
                authRequired = activeAuth != null,
                portFallbackUsed = portFallbackUsed
            )
        }

        if (running.get()) {
            stopLocked(logStopped = false)
        }

        val (ss, actualPort) = bindWithFallback(bindHost, safeRequested)
        if (actualPort != safeRequested) {
            logger("FixedRelay port busy $safeRequested -> $actualPort")
        }

        serverSocket = ss
        activeBindHost = bindHost
        activeRequestedPort = safeRequested
        activePort = actualPort
        activeAuth = clientAuth
        activeLanRestricted = enforcePrivateLanAcl
        upstreamRef.set(upstream?.takeIf { it.port in 1..65535 })
        running.set(true)

        val upPort = upstreamRef.get()?.port ?: 0
        logger("FixedRelay started bind=$bindHost port=$actualPort upstream=$upPort auth=${clientAuth != null}")

        executor.submit { acceptLoop(ss) }

        return StartResult(
            bindHost = bindHost,
            requestedPort = safeRequested,
            actualPort = actualPort,
            authRequired = clientAuth != null,
            portFallbackUsed = actualPort != safeRequested
        )
    }

    fun updateUpstream(upstream: UpstreamTarget?) {
        val normalized = upstream?.takeIf { it.port in 1..65535 }
        val prev = upstreamRef.getAndSet(normalized)
        val oldPort = prev?.port ?: 0
        val newPort = normalized?.port ?: 0
        if (oldPort != newPort || prev?.auth != normalized?.auth) {
            logger("FixedRelay upstream changed old=$oldPort new=$newPort")
        }
    }

    fun currentUpstream(): UpstreamTarget? = upstreamRef.get()

    fun stop() = synchronized(lock) {
        stopLocked(logStopped = true)
    }

    private fun stopLocked(logStopped: Boolean) {
        val wasRunning = running.getAndSet(false)
        upstreamRef.set(null)
        runCatching { serverSocket?.close() }
        serverSocket = null
        val snapshot = synchronized(activeSockets) {
            val copy = activeSockets.toList()
            activeSockets.clear()
            copy
        }
        snapshot.forEach { runCatching { it.close() } }
        activePort = 0
        if (wasRunning && logStopped) {
            logger("FixedRelay stopped")
        }
    }

    private fun bindWithFallback(bindHost: String, requestedPort: Int): Pair<ServerSocket, Int> {
        val bindAddr = InetAddress.getByName(bindHost)
        val maxAttempts = 50
        var lastError: IOException? = null
        for (offset in 0..maxAttempts) {
            val candidate = requestedPort + offset
            if (candidate > 65535) break
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(bindAddr, candidate), 64)
                return ss to candidate
            } catch (e: BindException) {
                lastError = e
            } catch (e: IOException) {
                lastError = e
                break
            }
        }
        throw lastError ?: BindException("Unable to bind FixedPortSocksRelay near port $requestedPort")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: IOException) {
                if (!running.get() || ss.isClosed) break
                continue
            }
            val remote = client.inetAddress
            if (activeLanRestricted && !isClientAllowedForLan(remote)) {
                logger("FixedRelay rejected non-LAN client=${remote?.hostAddress ?: "unknown"}")
                runCatching { client.close() }
                continue
            }
            activeSockets.add(client)
            executor.submit { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = clientSocketTimeoutMs
            client.tcpNoDelay = true
            val clientIn = BufferedInputStream(client.getInputStream())
            val clientOut = client.getOutputStream()

            // RFC 1928 Greeting
            val ver = readByte(clientIn)
            if (ver != SOCKS_VERSION_5) return
            val nMethods = readByte(clientIn)
            if (nMethods <= 0) return
            val methods = readExact(clientIn, nMethods)

            val requiredAuth = activeAuth
            if (requiredAuth != null) {
                if (!methods.contains(METHOD_USER_PASS)) {
                    clientOut.write(byteArrayOf(SOCKS_VERSION_5.toByte(), METHOD_NO_ACCEPTABLE.toByte()))
                    clientOut.flush()
                    return
                }
                clientOut.write(byteArrayOf(SOCKS_VERSION_5.toByte(), METHOD_USER_PASS.toByte()))
                clientOut.flush()
                if (!handleRfc1929Auth(clientIn, clientOut, requiredAuth)) {
                    return
                }
            } else {
                if (!methods.contains(METHOD_NO_AUTH)) {
                    clientOut.write(byteArrayOf(SOCKS_VERSION_5.toByte(), METHOD_NO_ACCEPTABLE.toByte()))
                    clientOut.flush()
                    return
                }
                clientOut.write(byteArrayOf(SOCKS_VERSION_5.toByte(), METHOD_NO_AUTH.toByte()))
                clientOut.flush()
            }

            // RFC 1928 Request
            val reqVer = readByte(clientIn)
            val cmd = readByte(clientIn)
            readByte(clientIn) // RSV
            val atyp = readByte(clientIn)
            if (reqVer != SOCKS_VERSION_5) return

            val targetBytes = readTargetAddress(clientIn, atyp) ?: run {
                sendReply(clientOut, REPLY_ADDR_TYPE_NOT_SUPPORTED)
                return
            }
            val portBytes = readExact(clientIn, 2)

            if (cmd != CMD_CONNECT) {
                // Reject UDP ASSOCIATE (0x03) and BIND (0x02) cleanly per S1
                sendReply(clientOut, REPLY_COMMAND_NOT_SUPPORTED)
                return
            }

            // Wait up to upstreamReadyTimeoutMs for upstream SOCKS5 core to become available
            val target = awaitUpstreamTarget(upstreamReadyTimeoutMs)
            if (target == null) {
                sendReply(clientOut, REPLY_GENERAL_FAILURE)
                return
            }

            upstream = connectAndHandshakeUpstream(target, targetBytes, portBytes)
            if (upstream == null) {
                sendReply(clientOut, REPLY_GENERAL_FAILURE)
                return
            }
            activeSockets.add(upstream)

            val upIn = BufferedInputStream(upstream.getInputStream())
            val upReply = readSocksReply(upIn)
            if (upReply == null) {
                sendReply(clientOut, REPLY_GENERAL_FAILURE)
                return
            }
            clientOut.write(upReply)
            clientOut.flush()
            if (upReply.size < 2 || upReply[1].toInt() != REPLY_SUCCEEDED) {
                return
            }

            // Remove short handshake timeout for long-lived streaming pipes
            client.soTimeout = 0
            upstream.soTimeout = 0
            pipeBidirectional(clientIn, clientOut, upIn, upstream.getOutputStream(), client, upstream)
        } catch (_: IOException) {
            // Normal socket closure / timeout
        } finally {
            upstream?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
            activeSockets.remove(client)
            runCatching { client.close() }
        }
    }

    private fun handleRfc1929Auth(
        input: InputStream,
        output: OutputStream,
        expected: SessionProxyAuth
    ): Boolean {
        val authVer = readByte(input)
        if (authVer != AUTH_VERSION_1) {
            output.write(byteArrayOf(AUTH_VERSION_1.toByte(), AUTH_FAILURE.toByte()))
            output.flush()
            return false
        }
        val uLen = readByte(input)
        val user = String(readExact(input, uLen), StandardCharsets.UTF_8)
        val pLen = readByte(input)
        val pass = String(readExact(input, pLen), StandardCharsets.UTF_8)
        val ok = constantTimeEquals(user, expected.username) && constantTimeEquals(pass, expected.password)
        output.write(byteArrayOf(AUTH_VERSION_1.toByte(), if (ok) AUTH_SUCCESS.toByte() else AUTH_FAILURE.toByte()))
        output.flush()
        return ok
    }

    private fun awaitUpstreamTarget(timeoutMs: Long): UpstreamTarget? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        while (running.get()) {
            val current = upstreamRef.get()
            if (current != null && current.port in 1..65535) {
                return current
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                Thread.sleep(minOf(100L, remaining))
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    private fun connectAndHandshakeUpstream(
        target: UpstreamTarget,
        targetBytes: ByteArray,
        portBytes: ByteArray
    ): Socket? {
        val deadline = System.currentTimeMillis() + upstreamReadyTimeoutMs.coerceAtLeast(500L)
        var lastAttempt: Socket? = null
        while (running.get()) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining <= 0) break
            val sock = Socket()
            lastAttempt = sock
            try {
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(target.host, target.port), minOf(2_000, remaining))
                sock.soTimeout = clientSocketTimeoutMs
                val out = sock.getOutputStream()
                val inp = BufferedInputStream(sock.getInputStream())

                val auth = target.auth
                if (auth != null) {
                    out.write(byteArrayOf(SOCKS_VERSION_5.toByte(), 1, METHOD_USER_PASS.toByte()))
                    out.flush()
                    val gVer = readByte(inp)
                    val gMethod = readByte(inp)
                    if (gVer != SOCKS_VERSION_5 || gMethod != METHOD_USER_PASS.toInt()) {
                        sock.close()
                        return null
                    }
                    val uBytes = auth.username.toByteArray(StandardCharsets.UTF_8)
                    val pBytes = auth.password.toByteArray(StandardCharsets.UTF_8)
                    out.write(AUTH_VERSION_1)
                    out.write(uBytes.size)
                    out.write(uBytes)
                    out.write(pBytes.size)
                    out.write(pBytes)
                    out.flush()
                    val aVer = readByte(inp)
                    val aStatus = readByte(inp)
                    if (aVer != AUTH_VERSION_1 || aStatus != AUTH_SUCCESS) {
                        sock.close()
                        return null
                    }
                } else {
                    out.write(byteArrayOf(SOCKS_VERSION_5.toByte(), 1, METHOD_NO_AUTH.toByte()))
                    out.flush()
                    val gVer = readByte(inp)
                    val gMethod = readByte(inp)
                    if (gVer != SOCKS_VERSION_5 || gMethod != METHOD_NO_AUTH.toInt()) {
                        sock.close()
                        return null
                    }
                }

                // Forward CONNECT request
                out.write(SOCKS_VERSION_5)
                out.write(CMD_CONNECT)
                out.write(0x00)
                out.write(targetBytes)
                out.write(portBytes)
                out.flush()
                return sock
            } catch (_: IOException) {
                runCatching { sock.close() }
                val latest = upstreamRef.get()
                if (latest == null || latest.port !in 1..65535) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        return null
                    }
                } else if (latest.port != target.port) {
                    return connectAndHandshakeUpstream(latest, targetBytes, portBytes)
                } else {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
            }
        }
        runCatching { lastAttempt?.close() }
        return null
    }

    private fun readTargetAddress(input: InputStream, atyp: Int): ByteArray? = when (atyp) {
        ATYP_IPV4 -> byteArrayOf(ATYP_IPV4.toByte()) + readExact(input, 4)
        ATYP_DOMAIN -> {
            val len = readByte(input)
            byteArrayOf(ATYP_DOMAIN.toByte(), len.toByte()) + readExact(input, len)
        }
        ATYP_IPV6 -> byteArrayOf(ATYP_IPV6.toByte()) + readExact(input, 16)
        else -> null
    }

    private fun readSocksReply(input: InputStream): ByteArray? {
        val header = readExact(input, 4)
        if (header[0].toInt() != SOCKS_VERSION_5) return null
        val atyp = header[3].toInt() and 0xFF
        val restLen = when (atyp) {
            ATYP_IPV4 -> 4 + 2
            ATYP_IPV6 -> 16 + 2
            ATYP_DOMAIN -> {
                val len = readByte(input)
                val body = readExact(input, len + 2)
                return header + byteArrayOf(len.toByte()) + body
            }
            else -> return null
        }
        return header + readExact(input, restLen)
    }

    private fun sendReply(output: OutputStream, rep: Int) {
        runCatching {
            output.write(byteArrayOf(SOCKS_VERSION_5.toByte(), rep.toByte(), 0x00, ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
            output.flush()
        }
    }

    private fun pipeBidirectional(
        clientIn: InputStream,
        clientOut: OutputStream,
        upIn: InputStream,
        upOut: OutputStream,
        client: Socket,
        upstream: Socket
    ) {
        val forward = executor.submit {
            copyStream(clientIn, upOut)
            runCatching { upstream.shutdownOutput() }
        }
        copyStream(upIn, clientOut)
        runCatching { client.shutdownOutput() }
        runCatching { forward.get() }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (running.get()) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    output.write(buf, 0, n)
                    output.flush()
                }
            }
        } catch (_: SocketTimeoutException) {
            // Ignored
        } catch (_: IOException) {
            // Stream closed
        }
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw IOException("Unexpected EOF")
        return b and 0xFF
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) throw IOException("Unexpected EOF")
            off += n
        }
        return buf
    }

    companion object {
        private const val SOCKS_VERSION_5 = 0x05
        private const val METHOD_NO_AUTH: Byte = 0x00
        private const val METHOD_USER_PASS: Byte = 0x02
        private const val METHOD_NO_ACCEPTABLE: Byte = 0xFF.toByte()
        private const val AUTH_VERSION_1 = 0x01
        private const val AUTH_SUCCESS = 0x00
        private const val AUTH_FAILURE = 0x01
        private const val CMD_CONNECT = 0x01
        private const val ATYP_IPV4 = 0x01
        private const val ATYP_DOMAIN = 0x03
        private const val ATYP_IPV6 = 0x04
        private const val REPLY_SUCCEEDED = 0x00
        private const val REPLY_GENERAL_FAILURE = 0x01
        private const val REPLY_COMMAND_NOT_SUPPORTED = 0x07
        private const val REPLY_ADDR_TYPE_NOT_SUPPORTED = 0x08

        const val DEFAULT_UPSTREAM_READY_TIMEOUT_MS = 5_000L
        const val DEFAULT_CLIENT_SO_TIMEOUT_MS = 10_000

        /**
         * S2: Accepts only private IPv4 LAN ranges (10/8, 172.16/12, 192.168/16, 169.254/16)
         * plus loopback (for local apps and LAN self-tests).
         */
        fun isClientAllowedForLan(addr: InetAddress?): Boolean {
            if (addr == null) return false
            if (addr.isLoopbackAddress) return true
            if (addr is Inet4Address) {
                return LanShareHelper.isPrivateLanIpv4(addr.hostAddress.orEmpty())
            }
            if (addr is Inet6Address) {
                return addr.isLinkLocalAddress || addr.isSiteLocalAddress
            }
            return false
        }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            val ab = a.toByteArray(StandardCharsets.UTF_8)
            val bb = b.toByteArray(StandardCharsets.UTF_8)
            if (ab.size != bb.size) return false
            var diff = 0
            for (i in ab.indices) {
                diff = diff or (ab[i].toInt() xor bb[i].toInt())
            }
            return diff == 0
        }
    }
}
