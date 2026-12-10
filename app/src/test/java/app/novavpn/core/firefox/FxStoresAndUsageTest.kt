package app.novavpn.core.firefox

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class FxStoresAndUsageTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        FxPingStore.clearAll()
        FxAutoBackup.clear(ctx)
        ctx.getSharedPreferences("fx", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("fx_usage", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `parseAccountListJson detects reauth needsSignIn states and used_percent fallback`() {
        val json = JSONObject(
            """
            {
              "switch_threshold_percent": 90,
              "accounts": [
                {
                  "id": "acc1",
                  "email": "one@example.com",
                  "enabled": true,
                  "active": true,
                  "status": "needs_login",
                  "usage": {
                    "unlimited": false,
                    "limit_bytes": 1000000000,
                    "remaining_bytes": 700000000,
                    "used_percent": 30.0
                  }
                },
                {
                  "id": "acc2",
                  "email": "two@example.com",
                  "enabled": true,
                  "active": false,
                  "status": "reauth",
                  "used_percent": 15.5,
                  "usage": {
                    "unlimited": false,
                    "limit_bytes": 2000000000,
                    "remaining_bytes": 1690000000
                  }
                }
              ]
            }
            """.trimIndent()
        )

        val parsed = FirefoxCore.parseAccountListJson(json)
        assertEquals(90.0, parsed.thresholdPercent, 0.01)
        assertEquals(2, parsed.accounts.size)
        assertTrue(parsed.accounts[0].needsSignIn)
        assertEquals(30.0, parsed.accounts[0].usedPercent, 0.01)
        assertTrue(parsed.accounts[1].needsSignIn)
        assertEquals(15.5, parsed.accounts[1].usedPercent, 0.01)
    }

    @Test
    fun `parseUsageJson supports object map and day array responses`() {
        val mapJson = JSONObject(
            """
            {
              "days": {
                "2026-12-10": {
                  "vpn": { "up": 12428800, "down": 40000000 },
                  "direct": { "up": 1000, "down": 2000 }
                }
              }
            }
            """.trimIndent()
        )
        val reportA = FirefoxCore.parseUsageJson(mapJson)
        assertEquals(1, reportA.days.size)
        assertEquals("20261210", reportA.days[0].dayKey)
        assertEquals(52428800L, reportA.days[0].vpnTotalBytes)
        assertEquals(1000L, reportA.days[0].directUpBytes)

        val arrayJson = JSONObject(
            """
            {
              "days": [
                { "date": "2026-12-09", "vpn_up": 485760, "vpn_down": 10000000 }
              ]
            }
            """.trimIndent()
        )
        val reportB = FirefoxCore.parseUsageJson(arrayJson)
        assertEquals(1, reportB.days.size)
        assertEquals("20261209", reportB.days[0].dayKey)
        assertEquals(10485760L, reportB.days[0].vpnTotalBytes)
    }

    @Test
    fun `FxUsage keeps account history across empty refresh syncs core days and deletes only removed account`() {
        val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val todayCompact = todayIso.replace("-", "")

        val acc1 = FxAccountInfo(
            id = "a1",
            email = "a1@example.com",
            status = "ready",
            reason = "",
            usedPercent = 20.0,
            active = true,
            unlimited = false,
            limitBytes = 10_000_000L,
            remainingBytes = 8_000_000L,
            resetDate = "2026-12-31",
            enabled = true
        )
        FxUsage.record(ctx, listOf(acc1), alertPercent = 90, notifySwitch = false)
        assertNotNull(FxUsage.summary(ctx))

        // Empty list must not delete saved summary or data.
        FxUsage.record(ctx, emptyList(), alertPercent = 90, notifySwitch = false)
        assertNotNull(FxUsage.summary(ctx))

        // Syncing GET /api/usage populates today's daily chart even before quota drops.
        FxUsage.syncCoreUsage(
            ctx,
            FxDailyUsageReport(
                days = listOf(
                    FxDailyUsageDay(
                        dayKey = todayCompact,
                        vpnUpBytes = 2_345_678L,
                        vpnDownBytes = 10_000_000L
                    )
                )
            )
        )
        assertTrue(FxUsage.hasData(ctx))
        val daily = FxUsage.daily(ctx, null, 7)
        assertEquals(12_345_678L, daily.last().bytes)

        // Removing account clears only that account's summary.
        FxUsage.removeAccount(ctx, "a1")
        assertNull(FxUsage.summary(ctx))
    }

    @Test
    fun `FxPingStore persists pings across location list refreshes and FxLocationCache strips ping fields`() {
        val baseLocs = listOf(
            FxLocation(code = "DE", name = "Germany", city = "Berlin", recommended = true),
            FxLocation(code = "NL", name = "Netherlands", city = "Amsterdam", recommended = false)
        )
        FxPingStore.recordLocationResult(
            FxLocation(code = "DE", name = "Germany", city = "Berlin", recommended = true, pingMs = 82L),
            nowMs = 1_700_000_000_000L
        )
        assertEquals(1_700_000_000_000L, FxPingStore.lastTestedAtMs.value)

        // Fresh list without pings should retain stored DE ping.
        val merged = FxPingStore.applyToLocations(baseLocs)
        assertEquals(82L, merged.first { it.code == "DE" }.pingMs)
        assertEquals(0L, merged.first { it.code == "NL" }.pingMs)

        // Disk cache must strip pingMs and pingError so fresh cold loads don't store stale ping on disk.
        FxLocationCache.save(ctx, merged)
        val diskLoaded = FxLocationCache.load(ctx)
        assertEquals(2, diskLoaded.size)
        assertEquals(0L, diskLoaded.first { it.code == "DE" }.pingMs)
        assertEquals("", diskLoaded.first { it.code == "DE" }.pingError)
    }

    @Test
    fun `FxAutoBackup encrypts restores and clears only when explicitly cleared`() {
        val fakeZip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4, 5, 6)
        assertFalse(FxAutoBackup.hasBackup(ctx))

        assertTrue(FxAutoBackup.saveZipBytes(ctx, fakeZip))
        assertTrue(FxAutoBackup.hasBackup(ctx))

        val restored = FxAutoBackup.restoreZipBytes(ctx)
        assertNotNull(restored)
        assertArrayEquals(fakeZip, restored)

        FxAutoBackup.clear(ctx)
        assertFalse(FxAutoBackup.hasBackup(ctx))
        assertNull(FxAutoBackup.restoreZipBytes(ctx))
    }
}
