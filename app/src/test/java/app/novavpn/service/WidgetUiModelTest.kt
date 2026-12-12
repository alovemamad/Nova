package app.novavpn.service

import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetUiModelTest {

    private val testStrings = WidgetStrings(
        labelNova = "Nova",
        labelFirefox = "Firefox",
        statusConnected = "متصل",
        statusConnecting = "در حال اتصال…",
        statusReconnecting = "اتصال مجدد…",
        statusRecovering = "در حال بازیابی…",
        statusPaused = "متوقف موقت",
        statusError = "خطای اتصال",
        statusDisconnected = "قطع‌شده",
        otherSessionFirefoxActive = "Firefox فعال است",
        otherSessionNovaActive = "Nova فعال است",
        openFirefoxSignIn = "برای ورود به Firefox باز کنید",
        waitingForNetwork = "در انتظار شبکه…",
        btnConnectNova = "اتصال Nova",
        btnConnectFirefox = "اتصال Firefox",
        btnDisconnect = "قطع اتصال",
        btnResume = "ادامه اتصال",
        btnOpenFirefox = "باز کردن بخش Firefox"
    )

    @Test
    fun `every VpnState maps to expected visual state for Nova and Firefox`() {
        val expected = mapOf(
            VpnState.CONNECTED to WidgetVisualState.CONNECTED,
            VpnState.CONNECTING to WidgetVisualState.CONNECTING,
            VpnState.RECONNECTING to WidgetVisualState.CONNECTING,
            VpnState.RECOVERING to WidgetVisualState.CONNECTING,
            VpnState.PAUSED to WidgetVisualState.PAUSED,
            VpnState.ERROR to WidgetVisualState.ERROR,
            VpnState.DISCONNECTED to WidgetVisualState.DISCONNECTED
        )

        expected.forEach { (vpnState, visualState) ->
            val novaModel = WidgetUiModel.fromStatus(
                status = VpnRuntimeStatus(state = vpnState, isFirefoxSession = false),
                kind = WidgetKind.NOVA,
                strings = testStrings
            )
            assertEquals("Nova $vpnState", visualState, novaModel.visualState)

            val fxModel = WidgetUiModel.fromStatus(
                status = VpnRuntimeStatus(state = vpnState, isFirefoxSession = true),
                kind = WidgetKind.FIREFOX,
                strings = testStrings,
                hasFirefoxAccount = true
            )
            assertEquals("Firefox $vpnState", visualState, fxModel.visualState)
        }
    }

    @Test
    fun `active Firefox session shows Firefox active and disconnect action on Nova widget`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(
                state = VpnState.CONNECTED,
                isFirefoxSession = true,
                downSpeedBps = 4096L,
                upSpeedBps = 2048L,
                pingMs = 95,
                exitCountryCode = "DE"
            ),
            kind = WidgetKind.NOVA,
            strings = testStrings
        )

        assertTrue(model.isOtherSessionActive)
        assertEquals(WidgetVisualState.DISCONNECTED, model.visualState)
        assertEquals("Firefox فعال است", model.statusText)
        assertEquals(WidgetClickAction.DISCONNECT, model.clickAction)
        assertFalse(model.showTelemetry)
        assertFalse(model.showChronometer)
    }

    @Test
    fun `active Nova session shows Nova active and disconnect action on Firefox widget`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(
                state = VpnState.CONNECTING,
                isFirefoxSession = false
            ),
            kind = WidgetKind.FIREFOX,
            strings = testStrings,
            hasFirefoxAccount = true
        )

        assertTrue(model.isOtherSessionActive)
        assertEquals(WidgetVisualState.DISCONNECTED, model.visualState)
        assertEquals("Nova فعال است", model.statusText)
        assertEquals(WidgetClickAction.DISCONNECT, model.clickAction)
        assertFalse(model.showProgress)
    }

    @Test
    fun `disconnected state hides speed ping and chronometer`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(
                state = VpnState.DISCONNECTED,
                downSpeedBps = 100_000L,
                upSpeedBps = 50_000L,
                pingMs = 120,
                uptimeSeconds = 500L,
                exitCountryCode = "IR"
            ),
            kind = WidgetKind.NOVA,
            strings = testStrings
        )

        assertEquals(WidgetVisualState.DISCONNECTED, model.visualState)
        assertFalse(model.showTelemetry)
        assertFalse(model.showChronometer)
        assertNull(model.downSpeedText)
        assertNull(model.upSpeedText)
        assertNull(model.pingText)
        assertNull(model.locationLabel)
        assertEquals(0L, model.uptimeSeconds)
    }

    @Test
    fun `firefox widget without signed-in account prompts to open Firefox section`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(state = VpnState.DISCONNECTED),
            kind = WidgetKind.FIREFOX,
            strings = testStrings,
            hasFirefoxAccount = false
        )

        assertEquals(WidgetClickAction.OPEN_FIREFOX, model.clickAction)
        assertEquals("برای ورود به Firefox باز کنید", model.subtext)
    }

    @Test
    fun `country code maps to flag emoji or fallback globe`() {
        assertEquals("🇮🇷", widgetCountryCodeToFlag("IR"))
        assertEquals("🇩🇪", widgetCountryCodeToFlag("de"))
        assertEquals("🌐", widgetCountryCodeToFlag(""))
        assertEquals("🌐", widgetCountryCodeToFlag("xx1"))
        assertEquals("🌐", widgetCountryCodeToFlag("12"))
        assertEquals("🌐", widgetCountryCodeToFlag(null))
    }

    @Test
    fun `ping tone classifies latency thresholds accurately`() {
        assertEquals(WidgetPingTone.GOOD, classifyWidgetPingTone(80L))
        assertEquals(WidgetPingTone.WARN, classifyWidgetPingTone(300L))
        assertEquals(WidgetPingTone.BAD, classifyWidgetPingTone(900L))
        assertEquals(WidgetPingTone.NEUTRAL, classifyWidgetPingTone(null))
        assertEquals(WidgetPingTone.NEUTRAL, classifyWidgetPingTone(0L))
    }
}
