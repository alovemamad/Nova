package app.novavpn.service

import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        btnResume = "ادامه",
        btnPause = "توقف موقت",
        btnOpenFirefox = "باز کردن بخش Firefox",
        btnOpenApp = "باز کردن برنامه",
        btnChangeCountry = "تغییر کشور",
        fxAutoCountry = "خودکار"
    )

    @Test
    fun `every VpnState maps to expected visual state for Nova and Firefox`() {
        val expected = mapOf(
            VpnState.CONNECTED to WidgetVisualState.CONNECTED,
            VpnState.DEGRADED to WidgetVisualState.CONNECTED,
            VpnState.CONNECTING to WidgetVisualState.CONNECTING,
            VpnState.VALIDATING to WidgetVisualState.CONNECTING,
            VpnState.RECONNECTING to WidgetVisualState.CONNECTING,
            VpnState.RECOVERING to WidgetVisualState.CONNECTING,
            VpnState.DISCONNECTING to WidgetVisualState.CONNECTING,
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
        assertFalse(model.showPauseResumeAction)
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
    fun `disconnected state hides speed ping chronometer and session totals`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(
                state = VpnState.DISCONNECTED,
                downSpeedBps = 100_000L,
                upSpeedBps = 50_000L,
                sessionDownBytes = 10_000_000L,
                sessionUpBytes = 5_000_000L,
                pingMs = 120,
                uptimeSeconds = 500L,
                exitCountryCode = "IR",
                exitIp = "203.0.113.45"
            ),
            kind = WidgetKind.NOVA,
            strings = testStrings
        )

        assertEquals(WidgetVisualState.DISCONNECTED, model.visualState)
        assertFalse(model.showTelemetry)
        assertFalse(model.showChronometer)
        assertNull(model.downSpeedText)
        assertNull(model.upSpeedText)
        assertNull(model.sessionDownText)
        assertNull(model.sessionUpText)
        assertNull(model.pingText)
        assertNull(model.locationLabel)
        assertNull(model.maskedExitIp)
        assertEquals(0L, model.uptimeSeconds)
    }

    @Test
    fun `firefox widget without signed-in account prompts to open Firefox section`() {
        val model = WidgetUiModel.fromStatus(
            status = VpnRuntimeStatus(state = VpnState.DISCONNECTED),
            kind = WidgetKind.FIREFOX,
            strings = testStrings,
            hasFirefoxAccount = false,
            fxSettings = FirefoxSettings(mode = FirefoxSettings.MODE_PICK, country = "DE", transport = "h3")
        )

        assertEquals(WidgetClickAction.OPEN_FIREFOX, model.clickAction)
        assertEquals("برای ورود به Firefox باز کنید", model.subtext)
        val routeChip = requireNotNull(model.routeChipText)
        assertTrue(routeChip.contains("DE"))
        assertTrue(routeChip.contains("H3"))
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

    @Test
    fun `widget size tier selects tiny small medium large accurately across boundaries`() {
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(40, 40))
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(56, 56))
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(109, 109))
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(109, 250))
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(140, 56))
        assertEquals(WidgetSizeTier.TINY, selectWidgetSizeTier(250, 64))
        assertEquals(WidgetSizeTier.SMALL, selectWidgetSizeTier(110, 96))
        assertEquals(WidgetSizeTier.SMALL, selectWidgetSizeTier(110, 110))
        assertEquals(WidgetSizeTier.MEDIUM, selectWidgetSizeTier(220, 96))
        assertEquals(WidgetSizeTier.MEDIUM, selectWidgetSizeTier(250, 110))
        assertEquals(WidgetSizeTier.LARGE, selectWidgetSizeTier(250, 250))
        assertEquals(WidgetSizeTier.SMALL, selectWidgetSizeTier(219, 300))
        assertEquals(WidgetSizeTier.MEDIUM, selectWidgetSizeTier(220, 199))
        assertEquals(WidgetSizeTier.LARGE, selectWidgetSizeTier(220, 200))
    }

    @Test
    fun `maskWidgetIp masks IPv4 handles malformed inputs and never crashes on IPv6`() {
        assertEquals("203.0.•.•", maskWidgetIp("203.0.113.45"))
        assertEquals("10.20.•.•", maskWidgetIp(" 10.20.30.40 "))
        assertEquals("", maskWidgetIp(null))
        assertEquals("", maskWidgetIp(""))
        assertEquals("", maskWidgetIp("invalid"))
        assertEquals("", maskWidgetIp("999.0.1.2"))
        assertEquals("", maskWidgetIp("1.2.3"))
        assertEquals("2001:db8:••••", maskWidgetIp("2001:db8:85a3::8a2e:370:7334"))
        assertEquals("1:••••", maskWidgetIp("::1"))
        assertEquals("::••••", maskWidgetIp("::"))
    }

    @Test
    fun `sparkline geometry handles empty data and bitmap size stays under 0_5MB`() {
        assertTrue(WidgetSparkline.estimateBitmapByteCount() <= WidgetSparkline.MAX_SAFE_BITMAP_BYTES)

        val emptyGeo = WidgetSparkline.computeGeometry(emptyList(), 480, 120)
        assertTrue(emptyGeo.isFlatBaseline)
        assertEquals(2, emptyGeo.downPoints.size)
        assertEquals(2, emptyGeo.upPoints.size)

        val zeroGeo = WidgetSparkline.computeGeometry(listOf(0L to 0L, 0L to 0L), 480, 120)
        assertTrue(zeroGeo.isFlatBaseline)

        val sampleGeo = WidgetSparkline.computeGeometry(
            listOf(1_000L to 200L, 4_000L to 1_000L, 2_000L to 500L),
            widthPx = 480,
            heightPx = 120
        )
        assertFalse(sampleGeo.isFlatBaseline)
        assertEquals(4_000L, sampleGeo.peakBps)
        assertEquals(3, sampleGeo.downPoints.size)
        sampleGeo.downPoints.forEach { (_, y) ->
            assertTrue(y in 8f..112f)
        }
    }
}
