package app.novavpn.ui.settings

import app.novavpn.domain.model.AppSettings
import com.example.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Round21SettingsIaTest {

    @Test
    fun `search index has strictly unique IDs and non-empty coverage`() {
        assertTrue(SettingsSearchIndex.entries.isNotEmpty())
        assertTrue(
            "Duplicate IDs found: ${SettingsSearchIndex.findDuplicateIds()}",
            SettingsSearchIndex.hasUniqueIds()
        )
        assertTrue(SettingsSearchIndex.findDuplicateIds().isEmpty())
    }

    @Test
    fun `normalizeSettingsSearchText folds Persian Arabic variants diacritics tatweel and ZWNJ`() {
        // ي/ى/ے -> ی, ك -> ک, ة -> ه, ؤ -> و, أ/إ/آ/ٱ -> ا
        assertEquals("یکپارچه", normalizeSettingsSearchText("يَكْپارچه"))
        assertEquals("تنظیمات شبکه", normalizeSettingsSearchText("تنظيمات شبكة"))
        assertEquals("مسئول", normalizeSettingsSearchText("مسئول"))
        assertEquals("موسسه", normalizeSettingsSearchText("مؤسسة"))
        assertEquals("اپدیت انلاین", normalizeSettingsSearchText("آپدیت آنلاین"))
        assertEquals("ایران", normalizeSettingsSearchText("إيران"))
        assertEquals("امنیت", normalizeSettingsSearchText("أَمْنِيَت"))
        // Tatweel and ZWNJ / directional marks
        assertEquals("ضد فیلتر", normalizeSettingsSearchText("ضد\u200Cفـیلـتر"))
        assertEquals("عیب یابی", normalizeSettingsSearchText("\u200Fعیب\u200Cیابی\u200E"))
        // Whitespace collapsing and Latin lowercasing
        assertEquals("socks port 10808", normalizeSettingsSearchText("  SOCKS   Port\t10808  "))
        assertEquals("", normalizeSettingsSearchText("   \u200C  "))
    }

    @Test
    fun `search filter matches normalized Persian and English queries and preserves parent group`() {
        val titles = mapOf(
            R.string.settings_fixed_socks_title to "پورت ثابت SOCKS",
            R.string.settings_geo_resources to "منابع Geo",
            R.string.settings_shrink_tab_bar to "کوچک شدن نوار تب",
            R.string.settings_battery_opt to "بهینه‌سازی باتری"
        )
        val descs = mapOf(
            R.string.settings_fixed_socks_desc to "اتصال ثابت برای تلگرام",
            R.string.settings_geo_resources_desc to "فایل‌های geoip و geosite",
            R.string.battery_xiaomi_manual_steps to "تنظیمات شیائومی و MIUI"
        )
        val categories = mapOf(
            R.string.settings_cat_connection to "اتصال",
            R.string.settings_cat_network_sharing to "شبکه و اشتراک‌گذاری",
            R.string.settings_cat_appearance to "ظاهر"
        )

        // Blank query returns empty list
        assertTrue(
            SettingsSearchIndex.filter(
                query = "   ",
                titleProvider = { titles[it].orEmpty() },
                descProvider = { descs[it].orEmpty() },
                categoryTitleProvider = { categories[it].orEmpty() }
            ).isEmpty()
        )

        // Arabic ي and ك query matches Persian title inside collapsed Connection > Advanced group
        val fixedSocksHits = SettingsSearchIndex.filter(
            query = "پورت ثابت",
            titleProvider = { titles[it].orEmpty() },
            descProvider = { descs[it].orEmpty() },
            categoryTitleProvider = { categories[it].orEmpty() }
        )
        assertTrue(fixedSocksHits.any { it.id == SettingsRowIds.CONN_FIXED_SOCKS })
        val fixedSocksEntry = fixedSocksHits.first { it.id == SettingsRowIds.CONN_FIXED_SOCKS }
        assertEquals(SettingsCategory.CONNECTION, fixedSocksEntry.category)
        assertEquals(SettingsRowIds.GROUP_CONN_ADVANCED, fixedSocksEntry.parentGroupId)

        // Arabic variant "شيائومي" (ي instead of ی) matches battery row description
        val xiaomiHits = SettingsSearchIndex.filter(
            query = "شيائومي",
            titleProvider = { titles[it].orEmpty() },
            descProvider = { descs[it].orEmpty() },
            categoryTitleProvider = { categories[it].orEmpty() }
        )
        assertTrue(xiaomiHits.any { it.id == SettingsRowIds.CONN_PERM_BATTERY })

        // Arabic variant "باتري" (ي instead of ی) matches battery row title/keywords
        val batteryHits = SettingsSearchIndex.filter(
            query = "باتري",
            titleProvider = { titles[it].orEmpty() },
            descProvider = { descs[it].orEmpty() },
            categoryTitleProvider = { categories[it].orEmpty() }
        )
        assertTrue(batteryHits.any { it.id == SettingsRowIds.CONN_PERM_BATTERY })

        // Collapsed Appearance > Advanced effects entry retains parentGroupId
        val shrinkHits = SettingsSearchIndex.filter(
            query = "shrink tab",
            titleProvider = { titles[it].orEmpty() },
            descProvider = { descs[it].orEmpty() },
            categoryTitleProvider = { categories[it].orEmpty() }
        )
        assertEquals(listOf(SettingsRowIds.APP_SHRINK_TAB_BAR), shrinkHits.map { it.id })
        assertEquals(SettingsCategory.APPEARANCE, shrinkHits.first().category)
        assertEquals(SettingsRowIds.GROUP_APP_ADVANCED_EFFECTS, shrinkHits.first().parentGroupId)

        // Multi-token match across category name + row title
        val networkGeoHits = SettingsSearchIndex.filter(
            query = "شبكه geo",
            titleProvider = { titles[it].orEmpty() },
            descProvider = { descs[it].orEmpty() },
            categoryTitleProvider = { categories[it].orEmpty() }
        )
        assertTrue(networkGeoHits.any { it.id == SettingsRowIds.NET_GEO_RESOURCES })
    }

    @Test
    fun `SettingsCategory grouped layout matches 3-card spec and round-trips state IDs`() {
        assertEquals(
            listOf(
                listOf(SettingsCategory.CONNECTION, SettingsCategory.NETWORK, SettingsCategory.FIREFOX),
                listOf(SettingsCategory.APPEARANCE, SettingsCategory.PRIVACY),
                listOf(SettingsCategory.UPDATES, SettingsCategory.ABOUT)
            ),
            SettingsCategory.grouped
        )
        assertTrue(SettingsCategory.FIREFOX.isExternalScreen)
        assertFalse(SettingsCategory.CONNECTION.isExternalScreen)
        assertFalse(SettingsCategory.NETWORK.isExternalScreen)
        assertFalse(SettingsCategory.APPEARANCE.isExternalScreen)
        assertFalse(SettingsCategory.PRIVACY.isExternalScreen)
        assertFalse(SettingsCategory.UPDATES.isExternalScreen)
        assertFalse(SettingsCategory.ABOUT.isExternalScreen)

        // State restoration round-trip via rememberSaveable string ID
        for (cat in SettingsCategory.entries) {
            assertEquals(cat, SettingsCategory.fromId(cat.id))
        }
        assertNull(SettingsCategory.fromId(null))
        assertNull(SettingsCategory.fromId("nonexistent_category"))

        // Legacy DataStore preference field remains readable and unchanged
        assertEquals(setOf("connection"), AppSettings().expandedSettingsSections)
    }

    @Test
    fun `exhaustive manual coverage map verifies every previous setting appears exactly once`() {
        // Every setting present in the pre-Round-21 SettingsScreen.kt (one canonical ID each).
        val expectedCanonicalIds = setOf(
            // Connection (core + permissions)
            SettingsRowIds.CONN_OPERATION_MODE,
            SettingsRowIds.CONN_TUN_ENGINE,
            SettingsRowIds.CONN_PAUSE_AUTO_STOP,
            SettingsRowIds.CONN_AUTO_CONNECT,
            SettingsRowIds.CONN_PERM_NOTIFICATIONS,
            SettingsRowIds.CONN_PERM_VPN,
            SettingsRowIds.CONN_PERM_BATTERY,
            SettingsRowIds.CONN_PERM_USAGE_ACCESS,
            // Connection (progressive disclosure -> Advanced)
            SettingsRowIds.CONN_AUTO_HEAL,
            SettingsRowIds.CONN_AUTO_SELECT,
            SettingsRowIds.CONN_PREFER_LAST_GOOD,
            SettingsRowIds.CONN_FRESH_AFTER_DROP,
            SettingsRowIds.CONN_LOCAL_PORTS,
            SettingsRowIds.CONN_FIXED_SOCKS,
            SettingsRowIds.CONN_FIXED_SOCKS_NO_AUTH,
            SettingsRowIds.CONN_FIXED_SOCKS_REGEN,
            SettingsRowIds.CONN_SNI_FALLBACK,
            SettingsRowIds.CONN_ANTI_FILTER,
            SettingsRowIds.CONN_RESET_LEARNED,
            // Network & Sharing
            SettingsRowIds.NET_OPERATOR,
            SettingsRowIds.NET_OPERATOR_KEY,
            SettingsRowIds.NET_EXIT_INFO,
            SettingsRowIds.NET_ACTIVE_MTU,
            SettingsRowIds.NET_PROFILE_SUMMARY,
            SettingsRowIds.NET_DIAGNOSE,
            SettingsRowIds.NET_SPLIT_TUNNEL,
            SettingsRowIds.NET_GEO_RESOURCES,
            SettingsRowIds.NET_EXTENSIONS,
            SettingsRowIds.NET_LAN_SHARE,
            SettingsRowIds.NET_ADVANCED_MODE,
            SettingsRowIds.NET_H3_OPENER,
            // Firefox VPN (single canonical entry in Group 0)
            SettingsRowIds.FIREFOX_VPN,
            // Appearance
            SettingsRowIds.APP_DYNAMIC_COLOR,
            SettingsRowIds.APP_ACCENT_TINT,
            SettingsRowIds.APP_THEME,
            SettingsRowIds.APP_LANGUAGE,
            SettingsRowIds.APP_DIGITS,
            SettingsRowIds.APP_GLASS_MATERIAL,
            SettingsRowIds.APP_REDUCE_TRANSPARENCY,
            SettingsRowIds.APP_GLASS_LISTS,
            SettingsRowIds.APP_ADVANCED_GLASS,
            SettingsRowIds.APP_WALLPAPER,
            SettingsRowIds.APP_CONNECT_CONTROL,
            SettingsRowIds.APP_HOME_SPEED,
            SettingsRowIds.APP_HOME_TIMER,
            SettingsRowIds.APP_HOME_CARD,
            SettingsRowIds.APP_MOTION_TILT,
            SettingsRowIds.APP_SHRINK_TAB_BAR,
            // Privacy
            SettingsRowIds.PRIV_KEEP_TUN,
            SettingsRowIds.PRIV_ALWAYS_ON,
            SettingsRowIds.PRIV_BACKUP_RESTORE,
            SettingsRowIds.PRIV_DEBUG_CONNECTIONS,
            SettingsRowIds.PRIV_VIEW_LOGS,
            // Updates
            SettingsRowIds.UPD_CHECK,
            // About
            SettingsRowIds.ABOUT_VERSION,
            SettingsRowIds.ABOUT_ABI,
            SettingsRowIds.ABOUT_ENGINES,
            SettingsRowIds.ABOUT_GITHUB,
            SettingsRowIds.ABOUT_TELEGRAM
        )

        val counts = SettingsSearchIndex.entries.groupingBy { it.id }.eachCount()
        assertEquals(
            "Expected index IDs to match exhaustive canonical settings map 1-to-1",
            expectedCanonicalIds,
            counts.keys
        )
        for (id in expectedCanonicalIds) {
            assertEquals("Setting '$id' must appear exactly once", 1, counts[id])
        }

        // Verify progressive disclosure parent assignments
        val connAdvancedEntries = SettingsSearchIndex.entries.filter {
            it.parentGroupId == SettingsRowIds.GROUP_CONN_ADVANCED
        }
        assertEquals(11, connAdvancedEntries.size)
        assertTrue(connAdvancedEntries.all { it.category == SettingsCategory.CONNECTION })

        val appAdvancedEntries = SettingsSearchIndex.entries.filter {
            it.parentGroupId == SettingsRowIds.GROUP_APP_ADVANCED_EFFECTS
        }
        assertEquals(
            setOf(SettingsRowIds.APP_MOTION_TILT, SettingsRowIds.APP_SHRINK_TAB_BAR),
            appAdvancedEntries.map { it.id }.toSet()
        )
        assertTrue(appAdvancedEntries.all { it.category == SettingsCategory.APPEARANCE })
    }
}
