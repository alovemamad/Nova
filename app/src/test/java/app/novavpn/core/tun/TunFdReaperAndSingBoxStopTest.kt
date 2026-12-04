package app.novavpn.core.tun

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.SessionProxyAuth
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnState
import app.novavpn.service.TunnelLifecycleCoordinator
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TunFdReaperAndSingBoxStopTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class FakeFdOps(
        initialFds: Map<Int, Pair<TunFdIdentity, String>>
    ) : TunFdReaper.FdOps {
        private val entries = initialFds.toMutableMap()
        val closedOrder = mutableListOf<Int>()

        override fun listFdNumbers(): List<Int> = entries.keys.filter { it > 2 }.sorted()

        override fun statFd(fd: Int): TunFdIdentity? = entries[fd]?.first

        override fun readlinkFd(fd: Int): String? = entries[fd]?.second

        override fun closeFd(fd: Int): Boolean {
            if (entries.remove(fd) != null) {
                closedOrder += fd
                return true
            }
            return false
        }

        fun remainingKeys(): Set<Int> = entries.keys.toSet()
    }

    @Test
    fun `reapLeakedTunFds closes matching dup tun descriptors while sparing stdio, sockets, files, and binder`() {
        val tunId = TunFdIdentity(stDev = 17L, stIno = 9001L, stRdev = 2560L, isCharDevice = true)
        val binderId = TunFdIdentity(stDev = 17L, stIno = 42L, stRdev = 2561L, isCharDevice = true)
        val socketId = TunFdIdentity(stDev = 8L, stIno = 777L, stRdev = 0L, isCharDevice = false)
        val pipeId = TunFdIdentity(stDev = 9L, stIno = 888L, stRdev = 0L, isCharDevice = false)

        val fakeOps = FakeFdOps(
            mapOf(
                0 to (tunId to "/dev/tun"), // stdio must never be touched
                1 to (tunId to "/dev/tun"),
                2 to (tunId to "/dev/tun"),
                14 to (socketId to "socket:[777]"),
                18 to (pipeId to "pipe:[888]"),
                21 to (binderId to "/dev/binder"),
                45 to (tunId to "/dev/tun"), // leaked Go dup #1
                62 to (tunId to "/dev/tun")  // leaked Go dup #2
            )
        )

        val res = TunFdReaper.reapLeakedTunFds(
            expectedIdentity = tunId,
            allowPathFallback = true,
            ops = fakeOps
        )

        assertEquals(listOf(45, 62), res.matchedFds)
        assertEquals(listOf(45, 62), res.closedFds)
        assertTrue(res.remainingFds.isEmpty())
        assertEquals(listOf(45, 62), fakeOps.closedOrder)
        assertEquals(setOf(0, 1, 2, 14, 18, 21), fakeOps.remainingKeys())
    }

    @Test
    fun `closeSingleFdIfMatches refuses to close fd reused for socket or different device`() {
        val tunId = TunFdIdentity(stDev = 17L, stIno = 9001L, stRdev = 2560L, isCharDevice = true)
        val socketId = TunFdIdentity(stDev = 8L, stIno = 777L, stRdev = 0L, isCharDevice = false)
        val binderId = TunFdIdentity(stDev = 17L, stIno = 42L, stRdev = 2561L, isCharDevice = true)

        val fakeOps = FakeFdOps(
            mapOf(
                50 to (socketId to "socket:[777]"),
                51 to (binderId to "/dev/binder"),
                52 to (tunId to "/dev/tun")
            )
        )

        assertFalse(TunFdReaper.closeSingleFdIfMatches(50, tunId, allowPathFallback = true, ops = fakeOps))
        assertFalse(TunFdReaper.closeSingleFdIfMatches(51, tunId, allowPathFallback = true, ops = fakeOps))
        assertTrue(TunFdReaper.closeSingleFdIfMatches(52, tunId, allowPathFallback = true, ops = fakeOps))
        assertEquals(listOf(52), fakeOps.closedOrder)
        assertEquals(setOf(50, 51), fakeOps.remainingKeys())
    }

    @Test
    fun `reapLeakedTunFds supports dev tun path fallback when expectedIdentity is null`() {
        val unknownTun = TunFdIdentity(stDev = 19L, stIno = 1234L, stRdev = 3000L, isCharDevice = true)
        val fakeSocketWithWeirdPath = TunFdIdentity(stDev = 8L, stIno = 99L, stRdev = 0L, isCharDevice = false)

        val fakeOps = FakeFdOps(
            mapOf(
                33 to (unknownTun to "/dev/net/tun"),
                34 to (fakeSocketWithWeirdPath to "/dev/tun")
            )
        )

        val res = TunFdReaper.reapLeakedTunFds(
            expectedIdentity = null,
            allowPathFallback = true,
            ops = fakeOps
        )

        assertEquals(listOf(33), res.closedFds)
        assertTrue(res.remainingFds.isEmpty())
        assertEquals(setOf(34), fakeOps.remainingKeys())
    }

    @Test
    fun `SingBoxTunEngine stop completes bounded wait cleanly even when bridge close blocks and clears active after exit`() = runBlocking {
        val stopFinishedGate = CountDownLatch(1)
        val fakeBridge = object : LibboxBridge {
            override fun version(): String? = "1.12.0"
            override fun checkConfig(baseDir: File, configJson: String) = Unit
            override fun start(
                context: Context,
                baseDir: File,
                tunFd: Int,
                configJson: String,
                protectFd: (Int) -> Boolean,
                onFatalError: (String) -> Unit
            ) = Unit

            override fun stop() {
                // Block longer than SingBoxTunEngine's 2000ms STOP_TIMEOUT_MS
                Thread.sleep(2_350L)
                stopFinishedGate.countDown()
            }
        }

        val engine = SingBoxTunEngine(context) { fakeBridge }
        engine.start(
            tunFd = 99,
            socksHost = "127.0.0.1",
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "sb", name = "SingBoxTest"),
            protectFd = { true }
        )
        assertTrue(engine.hasActiveBridge())

        withTimeout(2_600L) {
            engine.stop()
        }
        // Still running in background immediately after timeout
        assertTrue(stopFinishedGate.await(1_000L, TimeUnit.MILLISECONDS))
        delay(50L)
        assertFalse(engine.hasActiveBridge())
    }

    @Test
    fun `TunEngineManager stopTun stops both active hev and any still-active sing-box bridge`() = runBlocking {
        val singBoxStops = AtomicInteger(0)
        val hevStops = AtomicInteger(0)
        val releaseSlowBridgeStop = CountDownLatch(1)

        val slowBridge = object : LibboxBridge {
            override fun version(): String? = "1.12.0"
            override fun checkConfig(baseDir: File, configJson: String) = Unit
            override fun start(
                context: Context,
                baseDir: File,
                tunFd: Int,
                configJson: String,
                protectFd: (Int) -> Boolean,
                onFatalError: (String) -> Unit
            ) = Unit

            override fun stop() {
                singBoxStops.incrementAndGet()
                releaseSlowBridgeStop.await(1_500L, TimeUnit.MILLISECONDS)
            }
        }

        val realSingBoxEngine = SingBoxTunEngine(context) { slowBridge }

        val fakeHev = object : TunEngine {
            override val type: TunEngineType = TunEngineType.HEV_SOCKS5_TUNNEL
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
            ) = Unit

            override suspend fun stop() {
                hevStops.incrementAndGet()
            }
        }

        val manager = TunEngineManager(
            context = context,
            singBox = realSingBoxEngine,
            hev = fakeHev,
            singBoxAvailabilityProvider = { true },
            hevTcp = fakeHev
        )

        val sbRes = manager.startTunWithFd(
            tunFd = 42,
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "sb", name = "SingBoxTest"),
            preference = TunEnginePreference.SINGBOX_ONLY,
            protectFd = { true }
        )
        assertEquals(TunEngineType.SING_BOX_LIBBOX, sbRes.getOrNull())
        assertTrue(realSingBoxEngine.hasActiveBridge())

        val hevRes = manager.startTunWithFd(
            tunFd = 42,
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "hev", name = "HevTest"),
            preference = TunEnginePreference.HEV_SOCKS5_ONLY,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, hevRes.getOrNull())
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, manager.activeEngineType)
        assertTrue(singBoxStops.get() >= 1)

        releaseSlowBridgeStop.countDown()
        manager.stopTun()
        assertEquals(TunEngineType.NONE, manager.activeEngineType)
        assertTrue(hevStops.get() >= 1)
        delay(50L)
        assertFalse(realSingBoxEngine.hasActiveBridge())
    }

    @Test
    fun `TunnelLifecycleCoordinator start with stale preCapturedEpoch aborts when requestStop ran first`() = runBlocking {
        var coreStartCalls = 0
        val coordinator = TunnelLifecycleCoordinator(
            ops = object : TunnelLifecycleCoordinator.Ops {
                override suspend fun onConnecting() = Unit
                override suspend fun startCoreAndProbe(
                    useFreshScan: Boolean,
                    isUserStopping: () -> Boolean
                ): TunnelLifecycleCoordinator.CoreStepResult {
                    coreStartCalls++
                    return TunnelLifecycleCoordinator.CoreStepResult.Ready(
                        route = RouteChain.AETHER,
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        pingMs = 15
                    )
                }

                override suspend fun hasTunOpen(): Boolean = false
                override suspend fun openAndStartTun(
                    socksPort: Int,
                    auth: SessionProxyAuth?,
                    preferenceOverride: TunEnginePreference?
                ): TunnelLifecycleCoordinator.TunStepResult =
                    TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)

                override suspend fun stopTunOnly(closeTunFd: Boolean) = Unit
                override suspend fun stopAllCoreAndTun() = Unit
                override suspend fun onConnected(
                    route: RouteChain,
                    tunEngine: TunEngineType,
                    socksPort: Int,
                    httpPort: Int?,
                    auth: SessionProxyAuth?,
                    pingMs: Int?,
                    resumed: Boolean
                ) = Unit

                override suspend fun onPaused() = Unit
                override suspend fun onStopped(
                    reason: DropReason,
                    errorMessage: String?,
                    suggestedFix: SuggestedFixAction,
                    stopService: Boolean
                ) = Unit
            }
        )

        val enqueueEpoch = coordinator.currentStopEpoch()
        coordinator.requestStop()
        coordinator.start(useFreshScan = false, preCapturedEpoch = enqueueEpoch)

        assertEquals(0, coreStartCalls)
        assertTrue(coordinator.isUserStopping)
        assertEquals(VpnState.DISCONNECTED, coordinator.state)
    }
}
