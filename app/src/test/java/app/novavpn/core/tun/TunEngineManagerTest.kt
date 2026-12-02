package app.novavpn.core.tun

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.SessionProxyAuth
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TunEngineManagerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

@Test
fun `SingBoxTunEngine isAvailable records exact missing class reason, avoids sticky false, and returns true when present`() {
    SingBoxTunEngine.resetAvailabilityCacheForTest()
    try {
        fun loaderFor(vararg allowedNames: String): ClassLoader = object : ClassLoader(null) {
            private val allowed = allowedNames.toSet()
            override fun findClass(name: String): Class<*> {
                if (name !in allowed) throw ClassNotFoundException(name)
                val bytes = minimalClassBytes(name.replace('.', '/'))
                return defineClass(name, bytes, 0, bytes.size)
            }
        }

        assertFalse(SingBoxTunEngine.isAvailable(loaderFor()))
        val firstErr = SingBoxTunEngine.lastAvailabilityError
        assertNotNull(firstErr)
        assertTrue(firstErr!!.contains("io.nekohasekai.libbox.Libbox"))
        assertTrue(firstErr.contains("ClassNotFoundException"))
        assertNull(SingBoxTunEngine.libboxVersion())

        assertFalse(SingBoxTunEngine.isAvailable(loaderFor("io.nekohasekai.libbox.Libbox")))
        val bridgeMissingErr = SingBoxTunEngine.lastAvailabilityError
        assertNotNull(bridgeMissingErr)
        assertTrue(bridgeMissingErr!!.contains("app.novavpn.core.tun.TypedLibboxBridge"))
        assertTrue(bridgeMissingErr.contains("ClassNotFoundException"))

        assertFalse(SingBoxTunEngine.isAvailable(loaderFor("app.novavpn.core.tun.TypedLibboxBridge")))
        assertNotNull(SingBoxTunEngine.lastAvailabilityError)

        assertFalse(
            SingBoxTunEngine.isAvailable(
                loaderFor(
                    "io.nekohasekai.libbox.Libbox",
                    "io.nekohasekai.libbox.StubMarker",
                    "app.novavpn.core.tun.TypedLibboxBridge"
                )
            )
        )
        assertEquals(
            "libbox is only the compile stub (libbox.aar not bundled)",
            SingBoxTunEngine.lastAvailabilityError
        )
        assertNull(SingBoxTunEngine.libboxVersion())

        assertTrue(
            SingBoxTunEngine.isAvailable(
                loaderFor(
                    "io.nekohasekai.libbox.Libbox",
                    "app.novavpn.core.tun.TypedLibboxBridge"
                )
            )
        )
        assertNull(SingBoxTunEngine.lastAvailabilityError)
    } finally {
        SingBoxTunEngine.resetAvailabilityCacheForTest()
    }
}

    private fun minimalClassBytes(internalName: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val dos = java.io.DataOutputStream(out)
        dos.writeInt(0xCAFEBABE.toInt())
        dos.writeShort(0) // minor
        dos.writeShort(52) // Java 8 major
        dos.writeShort(5) // constant pool count (1..4)
        // #1 Utf8 internalName
        dos.writeByte(1)
        dos.writeUTF(internalName)
        // #2 Class #1
        dos.writeByte(7)
        dos.writeShort(1)
        // #3 Utf8 java/lang/Object
        dos.writeByte(1)
        dos.writeUTF("java/lang/Object")
        // #4 Class #3
        dos.writeByte(7)
        dos.writeShort(3)
        // access_flags, this_class, super_class
        dos.writeShort(0x0021)
        dos.writeShort(2)
        dos.writeShort(4)
        // interfaces, fields, methods, attributes counts
        dos.writeShort(0)
        dos.writeShort(0)
        dos.writeShort(0)
        dos.writeShort(0)
        dos.flush()
        return out.toByteArray()
    }

    @Test
    fun `SingBoxTunEngine calls checkConfig before start, delegates stop, and redacts secrets on failure`() = runBlocking {
        val calls = mutableListOf<String>()
        var capturedFatalCallback: ((String) -> Unit)? = null
        val bridge = object : LibboxBridge {
            override fun version(): String = "1.12.25"
            override fun checkConfig(baseDir: File, configJson: String) {
                calls += "checkConfig"
                assertTrue(configJson.contains("\"auto_route\": true"))
                assertTrue(configJson.contains("\"strict_route\": false"))
            }
            override fun start(
                context: Context,
                baseDir: File,
                tunFd: Int,
                configJson: String,
                protectFd: (Int) -> Boolean,
                onFatalError: (String) -> Unit
            ) {
                calls += "start:$tunFd"
                capturedFatalCallback = onFatalError
            }
            override fun stop() {
                calls += "stop"
            }
        }

        val engine = SingBoxTunEngine(context, bridgeFactory = { bridge })
        var reportedFatal: String? = null
        engine.setFatalErrorListener { reportedFatal = it }

        engine.start(
            tunFd = 42,
            socksHost = "127.0.0.1",
            socksPort = 24808,
            auth = SessionProxyAuth("u1", "s3cr3t"),
            profile = VpnProfile(id = "p", name = "Test"),
            protectFd = { true }
        )
        assertEquals(listOf("checkConfig", "start:42"), calls)

        capturedFatalCallback?.invoke("dial socks5://u1:s3cr3t@127.0.0.1:24808 failed")
        assertNotNull(reportedFatal)
        assertFalse(reportedFatal!!.contains("s3cr3t"))

        engine.stop()
        assertEquals(listOf("checkConfig", "start:42", "stop"), calls)
    }

    @Test
    fun `TunEngineManager AUTO tries sing-box first when available and falls back to hev, while HEV_SOCKS5_TCP_ONLY uses hevTcp`() = runBlocking {
        val sbStarts = AtomicInteger(0)
        val hevStarts = AtomicInteger(0)
        val hevTcpStarts = AtomicInteger(0)

        val failingSingBox = object : TunEngine {
            override val type: TunEngineType = TunEngineType.SING_BOX_LIBBOX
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
            ) {
                sbStarts.incrementAndGet()
                throw TunEngineException("boom: socks5://alice:topsecret@127.0.0.1:24808")
            }
            override suspend fun stop() = Unit
        }

        val workingHev = object : TunEngine {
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
            ) {
                hevStarts.incrementAndGet()
            }
            override suspend fun stop() = Unit
        }

        val workingHevTcp = object : TunEngine {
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
            ) {
                hevTcpStarts.incrementAndGet()
            }
            override suspend fun stop() = Unit
        }

        val manager = TunEngineManager(
            context = context,
            singBox = failingSingBox,
            hev = workingHev,
            singBoxAvailabilityProvider = { true },
            hevTcp = workingHevTcp
        )

        val autoResult = manager.startTunWithFd(
            tunFd = 10,
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "a", name = "Auto"),
            preference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, autoResult.getOrNull())
        assertEquals(1, sbStarts.get())
        assertEquals(1, hevStarts.get())
        assertEquals(0, hevTcpStarts.get())
        assertTrue(manager.lastStartDetails!!.fellBackFromSingBox)
        assertFalse(manager.lastEngineError!!.contains("topsecret"))
        assertFalse(TunEngineManager.lastKnownEngineError!!.contains("topsecret"))

        val hevTcpResult = manager.startTunWithFd(
            tunFd = 12,
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "t", name = "HevTcp"),
            preference = TunEnginePreference.HEV_SOCKS5_TCP_ONLY,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, hevTcpResult.getOrNull())
        assertEquals(1, sbStarts.get())
        assertEquals(1, hevStarts.get())
        assertEquals(1, hevTcpStarts.get())
        assertFalse(manager.lastStartDetails!!.fellBackFromSingBox)

        val singBoxFallbackResult = manager.startTunWithFd(
            tunFd = 11,
            socksPort = 24808,
            auth = null,
            profile = VpnProfile(id = "s", name = "SB"),
            preference = TunEnginePreference.SINGBOX_ONLY,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, singBoxFallbackResult.getOrNull())
        assertEquals(2, sbStarts.get())
        assertEquals(2, hevStarts.get())
        assertTrue(manager.lastStartDetails!!.fellBackFromSingBox)

        val psiphonProfile = VpnProfile(id = "ap", name = "AetherPsiphon", routeChain = RouteChain.AETHER_PSIPHON)
        val psiphonAuto = manager.startTunWithFd(
            tunFd = 13,
            socksPort = 24808,
            auth = null,
            profile = psiphonProfile,
            preference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
            effectiveRoute = RouteChain.AETHER_PSIPHON,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, psiphonAuto.getOrNull())
        assertEquals(3, hevStarts.get())
        assertEquals(1, hevTcpStarts.get())

        val psiphonHevOnly = manager.startTunWithFd(
            tunFd = 14,
            socksPort = 24808,
            auth = null,
            profile = psiphonProfile,
            preference = TunEnginePreference.HEV_SOCKS5_ONLY,
            effectiveRoute = RouteChain.AETHER_PSIPHON,
            protectFd = { true }
        )
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, psiphonHevOnly.getOrNull())
        assertEquals(4, hevStarts.get())
        assertEquals(1, hevTcpStarts.get())
    }

    @Test
    fun `SingBoxWatchdog switches from sing-box to hev at most once per connect`() = runBlocking {
        var singBoxStopped = false
        var hevStarted = false
        val singBox = object : TunEngine {
            override val type: TunEngineType = TunEngineType.SING_BOX_LIBBOX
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
                singBoxStopped = true
            }
        }
        val hev = object : TunEngine {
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
            ) {
                hevStarted = true
            }
            override suspend fun stop() = Unit
        }

        val manager = TunEngineManager(
            context = context,
            singBox = singBox,
            hev = hev,
            singBoxAvailabilityProvider = { true }
        )
        assertEquals(
            TunEngineType.SING_BOX_LIBBOX,
            manager.startTunWithFd(
                tunFd = 20,
                socksPort = 24808,
                auth = null,
                profile = VpnProfile(id = "sb", name = "SB"),
                preference = TunEnginePreference.SINGBOX_ONLY,
                protectFd = { true }
            ).getOrNull()
        )

        val watchdog = SingBoxWatchdog(watchDurationMs = 2_000L)
        val fallbackCount = AtomicInteger(0)
        watchdog.start(this) { reason ->
            fallbackCount.incrementAndGet()
            val switchRes = manager.switchFromSingBoxToHev(
                tunFd = 20,
                socksPort = 24808,
                auth = null,
                profile = VpnProfile(id = "sb", name = "SB"),
                effectiveRoute = RouteChain.AETHER,
                settings = AppSettings(),
                debugConnections = false,
                reason = reason,
                protectFd = { true }
            )
            assertTrue(switchRes.isSuccess)
        }

        watchdog.reportFailure("FATAL: gvisor panic")
        watchdog.reportFailure("FATAL: second failure must not loop")
        delay(100)

        assertEquals(1, fallbackCount.get())
        assertTrue(watchdog.hasAttemptedFallback())
        assertTrue(singBoxStopped)
        assertTrue(hevStarted)
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, manager.activeEngineType)
        assertTrue(manager.lastStartDetails!!.fellBackFromSingBox)
        watchdog.cancel()
    }
}
