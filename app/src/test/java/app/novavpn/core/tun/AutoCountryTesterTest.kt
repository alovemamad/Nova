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
    fun `pickWinner selects highest score and uses throughput, lower RTT, lower readyMs as tie-breakers`() {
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

        // Exact same score + throughput + RTT -> lower timeToReadyMs wins
        val tieSlowReady = tieLowRtt.copy(code = "SE", timeToReadyMs = 5000L)
        val tieFastReady = tieLowRtt.copy(code = "FI", timeToReadyMs = 1800L)
        assertEquals("FI", AutoCountryTester.pickWinner(listOf(tieSlowReady, tieFastReady))?.code)

        // All failed or empty -> null
        assertNull(AutoCountryTester.pickWinner(listOf(failedFast)))
        assertNull(AutoCountryTester.pickWinner(emptyList()))
    }

    @Test
    fun `estimateRemainingSeconds returns zero when complete and shrinks as items finish`() {
        val total = AutoCountryTester.CANDIDATE_CODES.size
        val initialEta = AutoCountryTester.estimateRemainingSeconds(completed = 0, total = total, elapsedMs = 0L)
        val midEta = AutoCountryTester.estimateRemainingSeconds(completed = 4, total = total, elapsedMs = 16_000L)
        val doneEta = AutoCountryTester.estimateRemainingSeconds(completed = total, total = total, elapsedMs = 32_000L)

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

        // Within 6h TTL -> cache hit
        now += AutoCountryTester.CACHE_TTL_MS - 60_000L
        val hit = tester.getCachedWinner("wifi:home", "p1")
        assertNotNull(hit)
        assertEquals("NL", hit!!.winnerCode)
        assertEquals("NL", tester.lastCachedWinner.value?.winnerCode)

        // Past 6h TTL -> expired & evicted
        now += 120_000L
        assertNull(tester.getCachedWinner("wifi:home", "p1"))
        assertNull(tester.lastCachedWinner.value)

        // Re-populate then manually invalidate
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
