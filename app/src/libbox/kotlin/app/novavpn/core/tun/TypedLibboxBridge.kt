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
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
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
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface

/**
 * Typed adapter for io.nekohasekai.libbox.
 * SetupOptions properties are kept compatible with the available AAR API.
 */
class TypedLibboxBridge : LibboxBridge {

    private val serviceRef = AtomicReference<BoxService?>(null)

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

            override fun writeLog(message: String?) {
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

            override fun useProcFS(): Boolean =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

            override fun findConnectionOwner(
                ipProtocol: Int,
                sourceAddress: String?,
                sourcePort: Int,
                destinationAddress: String?,
                destinationPort: Int
            ): Int {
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
                        return uid
                    }
                }

                throw IllegalStateException("Connection owner not found")
            }

            override fun packageNameByUid(uid: Int): String =
                runCatching {
                    pm.getPackagesForUid(uid)?.firstOrNull()
                }.getOrNull() ?: ""

            override fun uidByPackageName(packageName: String?): Int {
                if (packageName.isNullOrBlank()) return -1

                return runCatching {
                    pm.getPackageUid(packageName, 0)
                }.getOrDefault(-1)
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

            override fun systemCertificates(): StringIterator {
                val pems = runCatching {
                    val ks = KeyStore.getInstance("AndroidCAStore").apply {
                        load(null, null)
                    }

                    val list = mutableListOf<String>()
                    val aliases = ks.aliases()

                    while (aliases.hasMoreElements()) {
                        val cert = ks.getCertificate(
                            aliases.nextElement()
                        ) as? X509Certificate ?: continue

                        val b64 = Base64.getEncoder()
                            .encodeToString(cert.encoded)

                        list.add(
                            "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
                        )
                    }

                    list
                }.getOrDefault(emptyList())

                return StringArray(pems)
            }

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
        }

        if (stopRequested.get()) {
            throw TunEngineException("libbox start aborted before service creation")
        }

        val boxService = Libbox.newService(configJson, platform)
            ?: throw TunEngineException("Libbox.newService returned null")

        serviceRef.set(boxService)
        try {
            if (stopRequested.get()) {
                throw TunEngineException("libbox start aborted before service start")
            }
            boxService.start()
            if (stopRequested.get()) {
                throw TunEngineException("libbox stopped during service startup")
            }
        } catch (t: Throwable) {
            serviceRef.compareAndSet(boxService, null)
            closeServiceAndCleanup(boxService)
            throw t
        }
    }

    override fun stop() {
        stopRequested.set(true)
        val instance = serviceRef.getAndSet(null)
        closeServiceAndCleanup(instance)
    }

    private fun closeServiceAndCleanup(instance: BoxService?) {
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
                instance.close()
            } catch (t: Throwable) {
                closeError.set(t)
            } finally {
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
