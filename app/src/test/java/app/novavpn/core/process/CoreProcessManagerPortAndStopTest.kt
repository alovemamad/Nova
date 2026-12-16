package app.novavpn.core.process

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.domain.model.RouteChain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CoreProcessManagerPortAndStopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeProcess(
        private val stdoutText: String,
        private val exitCode: Int = 0
    ) : Process() {
        @Volatile
        private var alive = true
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(stdoutText.toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            alive = false
            return exitCode
        }
        override fun exitValue(): Int = exitCode
        override fun destroy() { alive = false }
        override fun destroyForcibly(): Process {
            alive = false
            return this
        }
        override fun isAlive(): Boolean = alive
    }

    private fun dummyPlan(nativeDir: File, socksPort: Int): BuiltLaunchPlan {
        val bin = File(nativeDir, "libaether.so").apply {
            writeText("stub")
            setExecutable(true)
        }
        return BuiltLaunchPlan(
            effectiveRoute = RouteChain.AETHER,
            stages = listOf(
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = listOf(bin.absolutePath, "--bind", "127.0.0.1:$socksPort"),
                    preflightBinaries = listOf(bin),
                    readinessStrategy = ReadinessStrategy.AETHER,
                    readinessMatcher = { false }
                )
            ),
            finalSocksPort = socksPort,
            finalHttpPort = null,
            internalChainPort = null,
            sessionAuth = null,
            generatedConfigFiles = emptyList(),
            workDir = nativeDir
        )
    }

    @Test
    fun `stopAll sends SIGTERM then SIGKILL after 1500ms until helper PIDs exit`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var fakeClockMs = 0L
        var helperPids = listOf(4242)
        val sentSignals = mutableListOf<Pair<Int, Int>>()

        val manager = CoreProcessManager(
            context = ctx,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            findHelperPids = { helperPids },
            sendSignal = { pid, sig ->
                sentSignals += pid to sig
                if (sig == 9) {
                    helperPids = emptyList()
                }
            },
            elapsedMsFn = { fakeClockMs },
            delayFn = { ms -> fakeClockMs += ms }
        )

        manager.stopAll(killOrphans = true)

        assertTrue(sentSignals.contains(4242 to 15))
        assertTrue(sentSignals.contains(4242 to 9))
        assertTrue(fakeClockMs >= CoreProcessManager.GRACEFUL_STOP_WAIT_MS)
        assertTrue(helperPids.isEmpty())
    }

    @Test
    fun `startPlan polls busy port up to 8s and succeeds once freed before 8s`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var fakeClockMs = 0L
        var portCheckCount = 0
        var startedWithArgs: List<String> = emptyList()

        val manager = CoreProcessManager(
            context = ctx,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            findHelperPids = { emptyList() },
            sendSignal = { _, _ -> },
            portFreeChecker = { _, _ ->
                portCheckCount++
                portCheckCount >= 3 // free after 2 poll cycles (400ms < 8000ms)
            },
            elapsedMsFn = { fakeClockMs },
            delayFn = { ms -> fakeClockMs += ms },
            processStarter = { args, _, _ ->
                startedWithArgs = args
                FakeProcess("started\n")
            }
        )

        val plan = dummyPlan(tempFolder.root, socksPort = 25000)
        // Expected to progress past port check to processStarter and fail only because FakeProcess exits before ready
        val result = manager.startPlan(
            plan = plan,
            bindHost = "127.0.0.1",
            cleanupOrphans = false,
            allowAutoReplacePorts = true
        )
        assertTrue(result is CoreStartResult.Failed)
        assertTrue(startedWithArgs.contains("127.0.0.1:25000"))
        assertEquals(3, portCheckCount)
    }

    @Test
    fun `startPlan auto-replaces busy port after 8s when allowAutoReplacePorts is true and emits PortConflict only when false`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var fakeClockMs = 0L
        var rebuiltPort: Int? = null
        var startedWithArgs: List<String> = emptyList()

        val autoManager = CoreProcessManager(
            context = ctx,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            findHelperPids = { emptyList() },
            sendSignal = { _, _ -> },
            portFreeChecker = { _, port -> port != 25001 },
            ephemeralPortAllocator = { _, _ -> 35001 },
            elapsedMsFn = { fakeClockMs },
            delayFn = { ms -> fakeClockMs += ms },
            processStarter = { args, _, _ ->
                startedWithArgs = args
                FakeProcess("started\n")
            }
        )

        val busyPlan = dummyPlan(tempFolder.root, socksPort = 25001)
        val autoRes = autoManager.startPlan(
            plan = busyPlan,
            bindHost = "127.0.0.1",
            cleanupOrphans = true,
            allowAutoReplacePorts = true,
            rebuildPlanWithPorts = { socks, _, _ ->
                rebuiltPort = socks
                Result.success(dummyPlan(tempFolder.root, socksPort = socks))
            }
        )
        assertTrue(autoRes is CoreStartResult.Failed) // reached processStarter cleanly!
        assertEquals(35001, rebuiltPort)
        assertTrue(startedWithArgs.contains("127.0.0.1:35001"))

        // Now verify allowAutoReplacePorts=false returns CoreStartResult.PortConflict after 8s
        var manualClockMs = 0L
        val fixedManager = CoreProcessManager(
            context = ctx,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            findHelperPids = { emptyList() },
            sendSignal = { _, _ -> },
            portFreeChecker = { _, _ -> false },
            elapsedMsFn = { manualClockMs },
            delayFn = { ms -> manualClockMs += ms }
        )
        val fixedRes = fixedManager.startPlan(
            plan = busyPlan,
            bindHost = "127.0.0.1",
            cleanupOrphans = false,
            allowAutoReplacePorts = false
        )
        assertEquals(CoreStartResult.PortConflict(25001), fixedRes)
        assertTrue(manualClockMs >= CoreProcessManager.PORT_FREE_WAIT_MS)
    }

    @Test
    fun `startPlan aborts H3 stage cleanly with H3NoGateway after 2 consecutive no usable MASQUE gateway lines`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var fakeClockMs = 0L

        val h3Stdout = """
            no usable MASQUE gateway found: prober: no clean endpoint found; rescanning shortly
            no usable MASQUE gateway found: prober: no clean endpoint found; rescanning shortly
        """.trimIndent() + "\n"

        val manager = CoreProcessManager(
            context = ctx,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            findHelperPids = { emptyList() },
            sendSignal = { _, _ -> },
            portFreeChecker = { _, _ -> true },
            elapsedMsFn = { fakeClockMs },
            delayFn = { ms -> fakeClockMs += ms },
            processStarter = { _, _, _ -> FakeProcess(h3Stdout) }
        )

        val bin = File(tempFolder.root, "libaether.so").apply {
            writeText("stub")
            setExecutable(true)
        }
        val h3Plan = BuiltLaunchPlan(
            effectiveRoute = RouteChain.AETHER,
            stages = listOf(
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = listOf(bin.absolutePath, "--h3", "--bind", "127.0.0.1:25002"),
                    preflightBinaries = listOf(bin),
                    readinessStrategy = ReadinessStrategy.AETHER,
                    readinessTimeoutMs = 300_000L,
                    readinessMatcher = AetherCoreAdapter::isReadinessLine
                )
            ),
            finalSocksPort = 25002,
            finalHttpPort = null,
            internalChainPort = null,
            sessionAuth = null,
            generatedConfigFiles = emptyList(),
            workDir = tempFolder.root
        )

        val res = manager.startPlan(
            plan = h3Plan,
            bindHost = "127.0.0.1",
            cleanupOrphans = false
        )
        assertTrue("Expected CoreStartResult.H3NoGateway but got $res", res is CoreStartResult.H3NoGateway)
    }
}
