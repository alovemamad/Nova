package app.novavpn.core.tun

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoCountryTesterTest {

    @Test
    fun `medianOfLatencies uses median of last 4 valid samples and null when all fail`() {
        // 5 samples -> discards earliest, takes median of last 4: [120, 140, 160, 220] -> (140 + 160) / 2 = 150
        assertEquals(150L, AutoCountryTester.medianOfLatencies(listOf(450L, 220L, 120L, 160L, 140L)))

        // Odd sample count (<5): [80, 110, 300] -> 110
        assertEquals(110L, AutoCountryTester.medianOfLatencies(listOf(300L, 80L, 110L)))

        // Empty or all invalid -> null
        assertNull(AutoCountryTester.medianOfLatencies(emptyList()))
        assertNull(AutoCountryTester.medianOfLatencies(listOf(0L, -5L)))
    }

    @Test
    fun `computeSteadyStateMbps ignores first 500ms slow start and fails below 100KB`() {
        // 4,000,000 bytes over 4,500ms where first 200,000 bytes happened in first 500ms:
        // steady = 3,800,000 bytes in 4.0s => 7.6 Mbps
        val mbps = AutoCountryTester.computeSteadyStateMbps(
            totalBytes = 4_000_000L,
            bytesAtWarmup = 200_000L,
            totalElapsedMs = 4_500L,
            warmupElapsedMs = 500L
        )
        assertNotNull(mbps)
        assertEquals(7.6f, mbps!!, 0.01f)

        // Below 100 KB -> failed (null)
        assertNull(
            AutoCountryTester.computeSteadyStateMbps(
                totalBytes = 80 * 1024L,
                bytesAtWarmup = 10_000L,
                totalElapsedMs = 2_000L,
                warmupElapsedMs = 500L
            )
        )

        // Ultra-fast completion before 500ms (>=100KB) falls back cleanly to total duration
        val fastMbps = AutoCountryTester.computeSteadyStateMbps(
            totalBytes = 2_000_000L,
            bytesAtWarmup = 0L,
            totalElapsedMs = 400L,
            warmupElapsedMs = 0L
        )
        assertNotNull(fastMbps)
        assertEquals(40.0f, fastMbps!!, 0.01f)
    }

    @Test
    fun `computeScore weights throughput first, rtt second, timeToReady minor, and excludes null rtt`() {
        // 10 Mbps, rtt=200ms, ready=4000ms => 10000 - 400 - 80 = 9520
        assertEquals(9520f, AutoCountryTester.computeScore(10f, 200L, 4000L), 0.01f)

        // Unknown rtt (null) excluded => 10000 - 0 - 80 = 9920
        assertEquals(9920f, AutoCountryTester.computeScore(10f, null, 4000L), 0.01f)
    }

    @Test
    fun `pickWinner selects highest score and breaks ties by throughput, lower RTT, lower readyMs`() {
        val failedFast = CountryTestResult(
            code = "FR",
            nameEn = "France",
            nameFa = "فرانسه",
            success = false,
            throughputMbps = 50f,
            score = 99999f,
            errorMessage = "timeout"
        )
        val slow = CountryTestResult(
            code = "DE",
            nameEn = "Germany",
            nameFa = "آلمان",
            success = true,
            timeToReadyMs = 4200L,
            rttMs = 140L,
            throughputMbps = 6.5f,
            score = AutoCountryTester.computeScore(6.5f, 140L, 4200L)
        )
        val fast = CountryTestResult(
            code = "NL",
            nameEn = "Netherlands",
            nameFa = "هلند",
            success = true,
            timeToReadyMs = 3100L,
            rttMs = 95L,
            throughputMbps = 18.4f,
            score = AutoCountryTester.computeScore(18.4f, 95L, 3100L)
        )

        val winner = AutoCountryTester.pickWinner(listOf(failedFast, slow, fast))
        assertNotNull(winner)
        assertEquals("NL", winner!!.code)

        // Exact same score -> lower RTT wins
        val tieHighRtt = CountryTestResult(
            code = "US",
            nameEn = "United States",
            nameFa = "آمریکا",
            success = true,
            timeToReadyMs = 2000L,
            rttMs = 220L,
            throughputMbps = 10.0f,
            score = 9000f
        )
        val tieLowRtt = CountryTestResult(
            code = "CH",
            nameEn = "Switzerland",
            nameFa = "سوئیس",
            success = true,
            timeToReadyMs = 2500L,
            rttMs = 80L,
            throughputMbps = 10.0f,
            score = 9000f
        )
        assertEquals("CH", AutoCountryTester.pickWinner(listOf(tieHighRtt, tieLowRtt))?.code)

        // Unknown RTT loses tie against known RTT
        val tieUnknownRtt = tieLowRtt.copy(code = "GB", rttMs = 0L, measuredRttMs = null)
        assertEquals("CH", AutoCountryTester.pickWinner(listOf(tieUnknownRtt, tieLowRtt))?.code)

        // Exact same score + throughput + RTT -> lower timeToReadyMs wins
        val tieSlowReady = tieLowRtt.copy(code = "SE", timeToReadyMs = 5000L)
        val tieFastReady = tieLowRtt.copy(code = "FI", timeToReadyMs = 1800L)
        assertEquals("FI", AutoCountryTester.pickWinner(listOf(tieSlowReady, tieFastReady))?.code)

        // All failed or empty -> null
        assertNull(AutoCountryTester.pickWinner(listOf(failedFast)))
        assertNull(AutoCountryTester.pickWinner(emptyList()))
    }

    @Test
    fun `isInconclusive flags null or scores below 300`() {
        assertTrue(AutoCountryTester.isInconclusive(null))
        val weak = CountryTestResult(
            code = "DE",
            nameEn = "Germany",
            nameFa = "آلمان",
            success = true,
            throughputMbps = 0.25f,
            score = 210f
        )
        assertTrue(AutoCountryTester.isInconclusive(weak))

        val ok = weak.copy(throughputMbps = 0.5f, score = 350f)
        assertFalse(AutoCountryTester.isInconclusive(ok))
    }

    @Test
    fun `shouldRematchTopTwo triggers only when top two scores are within 20 percent and combines averages`() {
        val first = CountryTestResult(
            code = "DE",
            nameEn = "Germany",
            nameFa = "آلمان",
            success = true,
            timeToReadyMs = 4000L,
            rttMs = 200L,
            measuredRttMs = 200L,
            throughputMbps = 10.0f,
            score = 9520f
        )
        val closeSecond = first.copy(code = "NL", throughputMbps = 8.5f, score = 8100f) // gap ~14.9%
        val farSecond = first.copy(code = "SE", throughputMbps = 5.0f, score = 4600f) // gap ~51.7%

        assertTrue(AutoCountryTester.shouldRematchTopTwo(first, closeSecond))
        assertFalse(AutoCountryTester.shouldRematchTopTwo(first, farSecond))

        val rematchSample = closeSecond.copy(
            rttMs = 160L,
            measuredRttMs = 160L,
            throughputMbps = 11.5f
        )
        val combined = AutoCountryTester.combineRematchResult(closeSecond, rematchSample)
        assertEquals(10.0f, combined.throughputMbps, 0.01f)
        assertEquals(180L, combined.measuredRttMs)
        assertEquals(AutoCountryTester.computeScore(10.0f, 180L, 4000L), combined.score, 0.01f)
    }

    @Test
    fun `estimateRemainingSeconds returns zero when complete and shrinks as items finish`() {
        val total = AutoCountryTester.CANDIDATE_CODES.size
        val initialEta = AutoCountryTester.estimateRemainingSeconds(completed = 0, total = total, elapsedMs = 0L)
        val midEta = AutoCountryTester.estimateRemainingSeconds(completed = 4, total = total, elapsedMs = 36_000L)
        val doneEta = AutoCountryTester.estimateRemainingSeconds(completed = total, total = total, elapsedMs = 72_000L)

        assertTrue(initialEta > midEta)
        assertTrue(midEta >= 1)
        assertEquals(0, doneEta)
    }

    @Test
    fun `cache respects 6h TTL and invalidation clears cached winner`() {
        var now = 1_000_000L
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tester = AutoCountryTester(context = app, nowMs = { now })

        val winner = CountryTestResult(
            code = "NL",
            nameEn = "Netherlands",
            nameFa = "هلند",
            success = true,
            timeToReadyMs = 2400L,
            rttMs = 90L,
            throughputMbps = 15.2f,
            score = AutoCountryTester.computeScore(15.2f, 90L, 2400L)
        )

        tester.putCacheForTesting(networkKey = "wifi:home", profileId = "p1", winner = winner, measuredAtMs = now)

        now += AutoCountryTester.CACHE_TTL_MS - 60_000L
        val hit = tester.getCachedWinner("wifi:home", "p1")
        assertNotNull(hit)
        assertEquals("NL", hit!!.winnerCode)
        assertEquals("NL", tester.lastCachedWinner.value?.winnerCode)

        now += 120_000L
        assertNull(tester.getCachedWinner("wifi:home", "p1"))
        assertNull(tester.lastCachedWinner.value)

        tester.putCacheForTesting(networkKey = "wifi:home", profileId = "p1", winner = winner, measuredAtMs = now)
        assertNotNull(tester.getCachedWinner("wifi:home", "p1"))
        tester.invalidateCache("wifi:home", "p1")
        assertNull(tester.getCachedWinner("wifi:home", "p1"))
        assertNull(tester.lastCachedWinner.value)
    }

    @Test
    fun `initial UI state is idle and empty`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tester = AutoCountryTester(context = app)
        val state = tester.uiState.value
        assertFalse(state.isTesting)
        assertEquals(0, state.completedCount)
        assertEquals(0, state.totalCount)
        assertTrue(state.items.isEmpty())
    }
}
