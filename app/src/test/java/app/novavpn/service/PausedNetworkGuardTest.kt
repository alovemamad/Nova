package app.novavpn.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PausedNetworkGuardTest {

    private val wifiSnapshot = PhysicalNetworkSnapshot(
        networkHandle = 101L,
        transport = NetworkTransportKind.WIFI,
        interfaceName = "wlan0"
    )

    private val cellularSnapshot = PhysicalNetworkSnapshot(
        networkHandle = 202L,
        transport = NetworkTransportKind.CELLULAR,
        interfaceName = "rmnet_data0"
    )

    @Test
    fun `evaluate ignores initial onAvailable and keeps same network identity`() {
        assertEquals(
            PausedNetworkAction.KEEP,
            PausedNetworkPolicy.evaluate(
                baseline = wifiSnapshot,
                currentDefault = cellularSnapshot,
                isInitialOnAvailable = true
            )
        )
        assertEquals(
            PausedNetworkAction.KEEP,
            PausedNetworkPolicy.evaluate(
                baseline = wifiSnapshot,
                currentDefault = wifiSnapshot.copy(),
                isInitialOnAvailable = false
            )
        )
        assertEquals(
            PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE,
            PausedNetworkPolicy.evaluate(
                baseline = wifiSnapshot,
                currentDefault = cellularSnapshot,
                isInitialOnAvailable = false
            )
        )
    }

    @Test
    fun `controller ignores initial onAvailable and re-announced same network without stopping paused core`() = runBlocking {
        var current = wifiSnapshot
        val stops = AtomicInteger(0)
        val controller = PausedNetworkMonitorController(
            scope = this,
            debounceMs = 120L,
            snapshotProvider = { current },
            onConfirmedNetworkChange = { stops.incrementAndGet() }
        )

        controller.onPauseStarted(wifiSnapshot)
        controller.onCallbackRegistered(wifiSnapshot)

        // Initial onAvailable immediately upon registerDefaultNetworkCallback (even if current looks different momentarily)
        current = cellularSnapshot
        assertEquals(
            PausedNetworkAction.KEEP,
            controller.onNetworkEvent("available", isOnAvailable = true, isPaused = true)
        )
        delay(180L)
        assertEquals(0, stops.get())

        // Re-announced same Wi-Fi network
        current = wifiSnapshot
        assertEquals(
            PausedNetworkAction.KEEP,
            controller.onNetworkEvent("capabilities", isOnAvailable = false, isPaused = true)
        )
        delay(180L)
        assertEquals(0, stops.get())

        controller.onResumedOrStopped()
    }

    @Test
    fun `controller stops paused core after debounce when Wi-Fi genuinely switches to Mobile`() = runBlocking {
        var current = wifiSnapshot
        val stops = AtomicInteger(0)
        var lastReason: String? = null
        val controller = PausedNetworkMonitorController(
            scope = this,
            debounceMs = 120L,
            snapshotProvider = { current },
            onConfirmedNetworkChange = { reason ->
                lastReason = reason
                stops.incrementAndGet()
            }
        )

        controller.onPauseStarted(wifiSnapshot)
        controller.onCallbackRegistered(wifiSnapshot)
        // Consume initial onAvailable
        assertEquals(
            PausedNetworkAction.KEEP,
            controller.onNetworkEvent("available", isOnAvailable = true, isPaused = true)
        )

        // Real switch from Wi-Fi -> Mobile
        current = cellularSnapshot
        assertEquals(
            PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE,
            controller.onNetworkEvent("available", isOnAvailable = true, isPaused = true)
        )
        // Should not fire immediately before debounce elapses
        assertEquals(0, stops.get())

        delay(200L)
        assertEquals(1, stops.get())
        assertEquals("available", lastReason)

        controller.onResumedOrStopped()
    }

    @Test
    fun `controller cancels stop when network flaps back to baseline within debounce window`() = runBlocking {
        var current = wifiSnapshot
        val stops = AtomicInteger(0)
        val controller = PausedNetworkMonitorController(
            scope = this,
            debounceMs = 200L,
            snapshotProvider = { current },
            onConfirmedNetworkChange = { stops.incrementAndGet() }
        )

        controller.onPauseStarted(wifiSnapshot)
        controller.onCallbackRegistered(wifiSnapshot)
        controller.onNetworkEvent("available", isOnAvailable = true, isPaused = true)

        // Brief flap away from Wi-Fi
        current = cellularSnapshot
        assertEquals(
            PausedNetworkAction.SCHEDULE_STOP_DEBOUNCE,
            controller.onNetworkEvent("lost", isOnAvailable = false, isPaused = true)
        )
        delay(60L)

        // Flaps back to the exact baseline Wi-Fi network before 200ms debounce finishes
        current = wifiSnapshot
        assertEquals(
            PausedNetworkAction.KEEP,
            controller.onNetworkEvent("available", isOnAvailable = true, isPaused = true)
        )
        delay(250L)
        assertEquals(0, stops.get())

        controller.onResumedOrStopped()
    }
}
