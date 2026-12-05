// DO NOT DELETE OR REWRITE: sing-box engine. Compiles against app/src/libbox-stub (compile-only stub sources) when libbox.aar is absent. See docs/SINGBOX.md.
package app.novavpn.core.tun

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import androidx.annotation.RequiresApi
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.validation.InputValidators
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface

/**
 * Typed adapter for io.nekohasekai.libbox (sing-box v1.14.0+ CommandServer API).
 * SetupOptions and PlatformInterface signatures mirror SagerNet/sing-box v1.14.0.
 */
class TypedLibboxBridge : LibboxBridge {

    private val serverRef = AtomicReference<CommandServer?>(null)

    @Volatile
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var registeredCm: ConnectivityManager? = null

    @Volatile
    private var activeInterfaceListener: InterfaceUpdateListener? = null

    @Volatile
    private var underlyingNetwork: Network? = null

    private val setupDone = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val openedDupFd = AtomicInteger(-1)
    private val openedDupIdentity = AtomicReference<TunFdIdentity?>(null)
    private val inFlightCloseLatch = AtomicReference<CountDownLatch?>(null)
    private val activeDnsCancels = ConcurrentHashMap.newKeySet<() -> Unit>()

    private fun ensureSetup(baseDir: File) {
        if (setupDone.compareAndSet(false, true)) {
            val working = File(baseDir, "working").apply { mkdirs() }
            val temp = File(baseDir, "temp").apply { mkdirs() }

            val opts = SetupOptions().apply {
                basePath = baseDir.absolutePath
                workingPath = working.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                debug = true
                logMaxLines = 200L
                crashReportSource = "NovaVPN"
            }

            try {
                Libbox.setup(opts)
            } catch (t: Throwable) {
                setupDone.set(false)
                throw t
            }
        }
    }

    override fun version(): String? = runCatching {
        Libbox.version()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    override fun checkConfig(baseDir: File, configJson: String) {
        ensureSetup(baseDir)
        Libbox.checkConfig(configJson)
    }

    override fun start(
        context: Context,
        baseDir: File,
        tunFd: Int,
        configJson: String,
        protectFd: (Int) -> Boolean,
        onFatalError: (String) -> Unit
    ) {
        require(tunFd >= 0) { "Invalid TUN file descriptor: $tunFd" }
        stopRequested.set(false)
        closeLeakedDupFd()

        ensureSetup(baseDir)
        Libbox.checkConfig(configJson)

        val appContext = context.applicationContext
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val pm = appContext.packageManager

        underlyingNetwork = findNonVpnNetwork(cm)

        val platform = object : PlatformInterface {

            private val dnsTransport = AndroidLocalDnsTransport(cm)

            override fun localDNSTransport(): LocalDNSTransport = dnsTransport

            override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

            override fun autoDetectInterfaceControl(fd: Int) {
                if (fd < 0 || !protectFd(fd)) {
                    throw IllegalStateException("VpnService.protect($fd) failed")
                }
            }

            /**
             * Give libbox a duplicated TUN descriptor.
             * libbox owns and closes only the duplicated descriptor.
             */
            override fun openTun(options: TunOptions?): Int {
                if (stopRequested.get()) {
                    throw IllegalStateException("libbox stop already requested before openTun")
                }
                val dupFd = ParcelFileDescriptor.fromFd(tunFd).detachFd()
                val dupIdentity = TunFdReaper.captureIdentity(dupFd)
                if (stopRequested.get()) {
                    if (!TunFdReaper.closeSingleFdIfMatches(dupFd, dupIdentity, allowPathFallback = true)) {
                        runCatching { ParcelFileDescriptor.adoptFd(dupFd).close() }
                    }
                    throw IllegalStateException("libbox stop requested during openTun")
                }
                val prevId = openedDupIdentity.getAndSet(dupIdentity)
                val prev = openedDupFd.getAndSet(dupFd)
                if (prev >= 0 && prev != dupFd) {
                    TunFdReaper.closeSingleFdIfMatches(prev, prevId, allowPathFallback = true)
                }

                LogRepository.d(
                    "LibboxTun",
                    "openTun dupFd=$dupFd (from $tunFd) mtu=${options?.mtu ?: -1} autoRoute=${options?.autoRoute ?: false}"
                )

                return dupFd
            }

            override fun useProcFS(): Boolean =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

            override fun findConnectionOwner(
                ipProtocol: Int,
                sourceAddress: String?,
                sourcePort: Int,
                destinationAddress: String?,
                destinationPort: Int
            ): ConnectionOwner {
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    cm != null &&
                    !sourceAddress.isNullOrBlank() &&
                    !destinationAddress.isNullOrBlank()
                ) {
                    val uid = cm.getConnectionOwnerUid(
                        ipProtocol,
                        InetSocketAddress(sourceAddress, sourcePort),
                        InetSocketAddress(destinationAddress, destinationPort)
                    )

                    if (uid != Process.INVALID_UID) {
                        val pkgs = runCatching {
                            pm.getPackagesForUid(uid)?.toList()
                        }.getOrNull().orEmpty()
                        return ConnectionOwner().apply {
                            userId = uid
                            if (pkgs.isNotEmpty()) {
                                setAndroidPackageNames(StringArray(pkgs))
                            }
                        }
                    }
                }

                throw IllegalStateException("Connection owner not found")
            }

            override fun startDefaultInterfaceMonitor(
                listener: InterfaceUpdateListener?
            ) {
                activeInterfaceListener = listener

                if (cm == null || listener == null) return

                unregisterMonitor()

                emitInterfaceUpdate(
                    cm,
                    findNonVpnNetwork(cm),
                    listener
                )

                val cb = object : ConnectivityManager.NetworkCallback() {

                    override fun onAvailable(network: Network) {
                        val caps = cm.getNetworkCapabilities(network) ?: return

                        if (
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN
                            )
                        ) return

                        underlyingNetwork = network

                        emitInterfaceUpdate(
                            cm,
                            network,
                            activeInterfaceListener
                        )
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        if (
                            networkCapabilities.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN
                            )
                        ) return

                        underlyingNetwork = network

                        emitInterfaceUpdate(
                            cm,
                            network,
                            activeInterfaceListener
                        )
                    }

                    override fun onLost(network: Network) {
                        if (network == underlyingNetwork) {
                            val replacement = findNonVpnNetwork(cm)
                            underlyingNetwork = replacement

                            emitInterfaceUpdate(
                                cm,
                                replacement,
                                activeInterfaceListener
                            )
                        }
                    }
                }

                registeredCm = cm
                defaultNetworkCallback = cb

                runCatching {
                    cm.registerDefaultNetworkCallback(cb)
                }
            }

            override fun closeDefaultInterfaceMonitor(
                listener: InterfaceUpdateListener?
            ) {
                activeInterfaceListener = null
                unregisterMonitor()
            }

            @SuppressLint("SoonBlockedPrivateApi")
            override fun getInterfaces(): NetworkInterfaceIterator {
                if (cm == null) {
                    return InterfaceArray(emptyList<LibboxNetworkInterface>().iterator())
                }

                val sysInterfaces = runCatching {
                    NetworkInterface.getNetworkInterfaces()?.toList()
                }.getOrNull().orEmpty()

                val result = mutableListOf<LibboxNetworkInterface>()

                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue

                    if (
                        caps.hasTransport(
                            NetworkCapabilities.TRANSPORT_VPN
                        )
                    ) continue

                    val lp = cm.getLinkProperties(network) ?: continue
                    val ifName = lp.interfaceName ?: continue

                    val sysIf = sysInterfaces.firstOrNull {
                        it.name == ifName
                    } ?: continue

                    val boxIf = LibboxNetworkInterface().apply {
                        index = sysIf.index
                        mtu = sysIf.mtu
                        name = ifName

                        addresses = StringArray(
                            sysIf.interfaceAddresses.map {
                                it.toCidr()
                            }
                        )

                        flags = runCatching {
                            NetworkInterface::class.java
                                .getDeclaredMethod("getFlags")
                                .invoke(sysIf) as Int
                        }.getOrDefault(0)

                        type = when {
                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_WIFI
                            ) -> Libbox.InterfaceTypeWIFI

                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_CELLULAR
                            ) -> Libbox.InterfaceTypeCellular

                            caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_ETHERNET
                            ) -> Libbox.InterfaceTypeEthernet

                            else -> Libbox.InterfaceTypeOther
                        }

                        dnsServer = StringArray(
                            lp.dnsServers.mapNotNull {
                                it.hostAddress
                            }
                        )

                        gateway = StringArray(
                            lp.routes
                                .filter { it.isDefaultRoute }
                                .mapNotNull { it.gateway?.hostAddress }
                                .distinct()
                        )

                        metered = !caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                        )
                    }

                    result.add(boxIf)
                }

                return InterfaceArray(result.iterator())
            }

            override fun underNetworkExtension(): Boolean = false

            override fun includeAllNetworks(): Boolean = false

            override fun readWIFIState(): WIFIState? = null

            override fun clearDNSCache() = Unit

            override fun sendNotification(notification: Notification?) {
                val title = notification?.title.orEmpty()
                val body = notification?.body.orEmpty()

                if (title.isNotBlank() || body.isNotBlank()) {
                    LogRepository.i(
                        "LibboxNotify",
                        "$title: $body"
                    )
                }
            }

            override fun cancelNotification(identifier: String?, typeID: Int) = Unit

            override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit

            override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

            override fun registerMyInterface(name: String?) {
                if (!name.isNullOrBlank()) {
                    LogRepository.d("LibboxTun", "registerMyInterface name=$name")
                }
            }

            override fun usePlatformShell(): Boolean = false

            override fun checkPlatformShell() {
                throw UnsupportedOperationException("Platform shell is not enabled on Android")
            }

            override fun openShellSession(
                user: PlatformUser?,
                command: String?,
                environ: StringIterator?,
                term: String?,
                rows: Int,
                cols: Int
            ): ShellSession {
                throw UnsupportedOperationException("Platform shell is not enabled on Android")
            }

            override fun lookupUser(username: String?): PlatformUser {
                throw UnsupportedOperationException("Platform user lookup is not enabled on Android")
            }

            override fun lookupSFTPServer(): String {
                throw UnsupportedOperationException("Platform SFTP server is not enabled on Android")
            }

            override fun readSystemSSHHostKey(): String {
                throw UnsupportedOperationException("Platform SSH host key is not enabled on Android")
            }

            override fun tailscaleHostname(): String = ""

            override fun usePlatformBridge(): Boolean = false

            override fun createBridge(options: BridgeOptions?): BridgeSession {
                throw UnsupportedOperationException("Platform bridge is not enabled on Android")
            }
        }

        val handler = object : CommandServerHandler {
            override fun serviceStop() {
                LogRepository.d("Libbox", "CommandServer requested serviceStop")
            }

            override fun serviceReload() = Unit

            override fun getSystemProxyStatus(): SystemProxyStatus =
                SystemProxyStatus().apply {
                    available = false
                    enabled = false
                }

            override fun setSystemProxyEnabled(enabled: Boolean) = Unit

            override fun triggerNativeCrash() {
                throw UnsupportedOperationException("Native crash trigger is disabled")
            }

            override fun writeDebugMessage(message: String?) {
                val clean = InputValidators
                    .redactSensitiveForLog(message.orEmpty().trim())

                if (clean.isEmpty()) return

                LogRepository.d("Libbox", clean)

                val isExpectedStopCancel = stopRequested.get() && isExpectedCancelMessage(clean)
                if (!isExpectedStopCancel && (
                        clean.contains("FATAL", ignoreCase = true) ||
                        clean.contains("panic:", ignoreCase = true)
                    )
                ) {
                    onFatalError(clean)
                }
            }

            override fun connectSSHAgent(): Int {
                throw UnsupportedOperationException("SSH agent is not supported on Android")
            }
        }

        if (stopRequested.get()) {
            throw TunEngineException("libbox start aborted before command server creation")
        }

        val commandServer = Libbox.newCommandServer(handler, platform)
            ?: throw TunEngineException("Libbox.newCommandServer returned null")

        serverRef.set(commandServer)
        try {
            if (stopRequested.get()) {
                throw TunEngineException("libbox start aborted before command server start")
            }
            commandServer.start()
            if (stopRequested.get()) {
                throw TunEngineException("libbox start aborted before service start")
            }
            val overrideOptions = OverrideOptions().apply {
                autoRedirect = false
            }
            commandServer.startOrReloadService(configJson, overrideOptions)
            if (stopRequested.get()) {
                throw TunEngineException("libbox stopped during service startup")
            }
        } catch (t: Throwable) {
            serverRef.compareAndSet(commandServer, null)
            closeServiceAndCleanup(commandServer)
            throw t
        }
    }

    override fun stop() {
        stopRequested.set(true)
        val instance = serverRef.getAndSet(null)
        closeServiceAndCleanup(instance)
    }

    private fun closeServiceAndCleanup(instance: CommandServer?) {
        unregisterMonitor()
        activeInterfaceListener = null
        cancelActiveDnsQueries()

        if (instance == null) {
            inFlightCloseLatch.get()?.let { existing ->
                runCatching { existing.await(LIBBOX_CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) }
            }
            closeLeakedDupFd()
            return
        }

        val doneLatch = CountDownLatch(1)
        inFlightCloseLatch.set(doneLatch)
        val closeError = AtomicReference<Throwable?>(null)
        val closerThread = Thread({
            try {
                runCatching { instance.closeService() }
                    .onFailure { closeError.set(it) }
            } finally {
                runCatching { instance.close() }
                    .onFailure { err ->
                        if (closeError.get() == null) {
                            closeError.set(err)
                        }
                    }
                inFlightCloseLatch.compareAndSet(doneLatch, null)
                doneLatch.countDown()
            }
        }, "NovaLibboxCloser").apply { isDaemon = true }
        closerThread.start()

        val finishedInTime = runCatching {
            doneLatch.await(LIBBOX_CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)

        val err = closeError.get()
        if (finishedInTime && err == null) {
            // Verify Go actually closed dupFd instead of silently retaining it after instance.close()
            val closedLeaked = closeLeakedDupFd()
            if (closedLeaked) {
                LogRepository.w("LibboxTun", "libbox close returned cleanly but left dupFd open; force-closed")
            }
        } else {
            val errMsg = err?.message.orEmpty()
            if (isExpectedCancelMessage(errMsg)) {
                LogRepository.d("LibboxTun", "libbox close ended with expected cancel: $errMsg")
            } else {
                val why = if (!finishedInTime) {
                    "close timed out (>${LIBBOX_CLOSE_WAIT_MS}ms)"
                } else {
                    "close threw $errMsg"
                }
                LogRepository.w("LibboxTun", "Force-closing duplicated TUN fd after libbox $why")
            }
            closeLeakedDupFd()
        }
    }

    private fun closeLeakedDupFd(): Boolean {
        val leakedFd = openedDupFd.getAndSet(-1)
        val leakedIdentity = openedDupIdentity.getAndSet(null)
        if (leakedFd < 0) return false
        return if (TunFdReaper.isMatchingTunFd(leakedFd, leakedIdentity, allowPathFallback = true)) {
            val closed = TunFdReaper.closeSingleFdIfMatches(leakedFd, leakedIdentity, allowPathFallback = true)
            if (closed) {
                LogRepository.d("LibboxTun", "Closed remaining libbox dupFd=$leakedFd")
            } else {
                LogRepository.w("LibboxTun", "Failed to close matching libbox dupFd=$leakedFd")
            }
            closed
        } else {
            // Either already closed by Go (ENOENT/EBADF) or fd number reused for a non-TUN descriptor
            false
        }
    }

    private fun cancelActiveDnsQueries() {
        val snapshot = activeDnsCancels.toList()
        activeDnsCancels.clear()
        for (cancelFn in snapshot) {
            runCatching { cancelFn() }
        }
    }

    private fun isExpectedCancelMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("operation was canceled", ignoreCase = true) ||
            message.contains("context canceled", ignoreCase = true)
    }

    private fun unregisterMonitor() {
        val cb = defaultNetworkCallback ?: return

        defaultNetworkCallback = null

        val cm = registeredCm
        registeredCm = null

        runCatching {
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun findNonVpnNetwork(
        cm: ConnectivityManager?
    ): Network? {
        if (cm == null) return null

        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (
            active != null &&
            activeCaps != null &&
            !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) {
            return active
        }

        val networks = cm.allNetworks
        val validated = networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        if (validated != null) return validated

        if (
            active != null &&
            activeCaps != null &&
            !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            return active
        }

        return networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
                ?: return@firstOrNull false

            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                )
        }
    }

    private fun emitInterfaceUpdate(
        cm: ConnectivityManager,
        network: Network?,
        listener: InterfaceUpdateListener?
    ) {
        if (listener == null) return

        if (network == null) {
            runCatching {
                listener.updateDefaultInterface("", -1, false, false)
            }
            return
        }

        val lp: LinkProperties =
            cm.getLinkProperties(network) ?: return

        val ifName = lp.interfaceName ?: return

        val ifIndex = runCatching {
            NetworkInterface.getByName(ifName)?.index ?: -1
        }.getOrDefault(-1)

        if (ifIndex < 0) return

        val caps = cm.getNetworkCapabilities(network)

        val isExpensive =
            caps?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_METERED
            ) == false

        runCatching {
            listener.updateDefaultInterface(
                ifName,
                ifIndex,
                isExpensive,
                false
            )
        }
    }

    private inner class AndroidLocalDnsTransport(
        private val cm: ConnectivityManager?
    ) : LocalDNSTransport {

        override fun raw(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        @RequiresApi(Build.VERSION_CODES.Q)
        override fun exchange(
            ctx: ExchangeContext?,
            message: ByteArray?
        ) {
            if (ctx == null || message == null) return
            if (stopRequested.get()) {
                runCatching { ctx.errorCode(2) }
                return
            }

            val net = underlyingNetwork ?: findNonVpnNetwork(cm)

            if (net == null) {
                runCatching { ctx.errorCode(2) }
                return
            }

            val resolved = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(4_000L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val signal = CancellationSignal()
                        val replied = AtomicBoolean(false)
                        lateinit var cancelEntry: () -> Unit
                        cancelEntry = {
                            activeDnsCancels.remove(cancelEntry)
                            runCatching { signal.cancel() }
                            if (replied.compareAndSet(false, true)) {
                                runCatching { ctx.errorCode(2) }
                            }
                            if (cont.isActive) {
                                cont.resume(Unit)
                            }
                        }
                        activeDnsCancels.add(cancelEntry)

                        cont.invokeOnCancellation {
                            activeDnsCancels.remove(cancelEntry)
                            runCatching { signal.cancel() }
                        }

                        ctx.onCancel {
                            activeDnsCancels.remove(cancelEntry)
                            runCatching { signal.cancel() }
                            if (replied.compareAndSet(false, true)) {
                                runCatching { ctx.errorCode(2) }
                            }
                            if (cont.isActive) {
                                cont.resume(Unit)
                            }
                        }

                        DnsResolver.getInstance().rawQuery(
                            net,
                            message,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            object : DnsResolver.Callback<ByteArray> {

                                override fun onAnswer(
                                    answer: ByteArray,
                                    rcode: Int
                                ) {
                                    activeDnsCancels.remove(cancelEntry)
                                    if (replied.compareAndSet(false, true)) {
                                        if (rcode == 0) {
                                            ctx.rawSuccess(answer)
                                        } else {
                                            ctx.errorCode(rcode)
                                        }
                                    }

                                    if (cont.isActive) {
                                        cont.resume(Unit)
                                    }
                                }

                                override fun onError(
                                    error: DnsResolver.DnsException
                                ) {
                                    activeDnsCancels.remove(cancelEntry)
                                    if (replied.compareAndSet(false, true)) {
                                        val cause = error.cause
                                        if (cause is ErrnoException) {
                                            ctx.errnoCode(cause.errno)
                                        } else {
                                            ctx.errorCode(2)
                                        }
                                    }

                                    if (cont.isActive) {
                                        cont.resume(Unit)
                                    }
                                }
                            }
                        )
                    }
                }
            }
            if (resolved == null) {
                runCatching { ctx.errorCode(2) }
            }
        }

        override fun lookup(
            ctx: ExchangeContext?,
            network: String?,
            domain: String?
        ) {
            if (ctx == null || domain.isNullOrBlank()) return
            if (stopRequested.get()) {
                runCatching { ctx.errorCode(2) }
                return
            }

            val net = underlyingNetwork ?: findNonVpnNetwork(cm)

            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                net != null
            ) {
                val resolved = runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(4_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            val signal = CancellationSignal()
                            val replied = AtomicBoolean(false)
                            lateinit var cancelEntry: () -> Unit
                            cancelEntry = {
                                activeDnsCancels.remove(cancelEntry)
                                runCatching { signal.cancel() }
                                if (replied.compareAndSet(false, true)) {
                                    runCatching { ctx.errorCode(2) }
                                }
                                if (cont.isActive) {
                                    cont.resume(Unit)
                                }
                            }
                            activeDnsCancels.add(cancelEntry)

                            cont.invokeOnCancellation {
                                activeDnsCancels.remove(cancelEntry)
                                runCatching { signal.cancel() }
                            }

                            ctx.onCancel {
                                activeDnsCancels.remove(cancelEntry)
                                runCatching { signal.cancel() }
                                if (replied.compareAndSet(false, true)) {
                                    runCatching { ctx.errorCode(2) }
                                }
                                if (cont.isActive) {
                                    cont.resume(Unit)
                                }
                            }

                            val qType = when (network) {
                                "ip4" -> DnsResolver.TYPE_A
                                "ip6" -> DnsResolver.TYPE_AAAA
                                else -> DnsResolver.TYPE_A
                            }

                            DnsResolver.getInstance().query(
                                net,
                                domain,
                                qType,
                                DnsResolver.FLAG_NO_RETRY,
                                Dispatchers.IO.asExecutor(),
                                signal,
                                object : DnsResolver.Callback<Collection<InetAddress>> {

                                    override fun onAnswer(
                                        answer: Collection<InetAddress>,
                                        rcode: Int
                                    ) {
                                        activeDnsCancels.remove(cancelEntry)
                                        if (replied.compareAndSet(false, true)) {
                                            if (rcode == 0) {
                                                val joined = answer
                                                    .mapNotNull { it.hostAddress }
                                                    .joinToString("\n")

                                                ctx.success(joined)
                                            } else {
                                                ctx.errorCode(rcode)
                                            }
                                        }

                                        if (cont.isActive) {
                                            cont.resume(Unit)
                                        }
                                    }

                                    override fun onError(
                                        error: DnsResolver.DnsException
                                    ) {
                                        activeDnsCancels.remove(cancelEntry)
                                        if (replied.compareAndSet(false, true)) {
                                            val cause = error.cause
                                            if (cause is ErrnoException) {
                                                ctx.errnoCode(cause.errno)
                                            } else {
                                                ctx.errorCode(2)
                                            }
                                        }

                                        if (cont.isActive) {
                                            cont.resume(Unit)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
                if (resolved == null) {
                    runCatching { ctx.errorCode(2) }
                }
            } else {
                val replied = AtomicBoolean(false)
                val resolved = runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(2_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            lateinit var cancelEntry: () -> Unit
                            cancelEntry = {
                                activeDnsCancels.remove(cancelEntry)
                                if (replied.compareAndSet(false, true)) {
                                    runCatching { ctx.errorCode(2) }
                                }
                                if (cont.isActive) {
                                    cont.resume(Unit)
                                }
                            }
                            activeDnsCancels.add(cancelEntry)
                            ctx.onCancel { cancelEntry() }
                            Dispatchers.IO.asExecutor().execute {
                                if (!stopRequested.get() && !replied.get()) {
                                    val addrsResult = runCatching {
                                        val all = (
                                            net?.getAllByName(domain)
                                                ?: InetAddress.getAllByName(domain)
                                        ).toList()

                                        when (network) {
                                            "ip4" -> all.filterIsInstance<Inet4Address>()
                                            "ip6" -> all.filterIsInstance<Inet6Address>()
                                            else -> all
                                        }
                                    }
                                    activeDnsCancels.remove(cancelEntry)
                                    if (replied.compareAndSet(false, true)) {
                                        addrsResult.onSuccess { addrs ->
                                            runCatching {
                                                ctx.success(
                                                    addrs.mapNotNull { it.hostAddress }
                                                        .joinToString("\n")
                                                )
                                            }
                                        }.onFailure {
                                            runCatching { ctx.errorCode(2) }
                                        }
                                    }
                                } else {
                                    activeDnsCancels.remove(cancelEntry)
                                }
                                if (cont.isActive) {
                                    cont.resume(Unit)
                                }
                            }
                        }
                    }
                }
                if (resolved == null && replied.compareAndSet(false, true)) {
                    runCatching { ctx.errorCode(2) }
                }
            }
        }
    }

    companion object {
        private const val LIBBOX_CLOSE_WAIT_MS = 1_800L
    }

    private fun InterfaceAddress.toCidr(): String =
        if (address is Inet6Address) {
            "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
        } else {
            "${address.hostAddress}/$networkPrefixLength"
        }

    private class InterfaceArray(
        private val iterator: Iterator<LibboxNetworkInterface>
    ) : NetworkInterfaceIterator {

        override fun hasNext(): Boolean = iterator.hasNext()

        override fun next(): LibboxNetworkInterface = iterator.next()
    }

    private class StringArray(
        private val items: Collection<String>
    ) : StringIterator {

        private val iterator: Iterator<String> = items.iterator()

        override fun len(): Int = items.size

        override fun hasNext(): Boolean = iterator.hasNext()

        override fun next(): String = iterator.next()
    }
}
