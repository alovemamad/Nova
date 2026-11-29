package app.novavpn.ui.settings

import app.novavpn.domain.model.AppSettings
import app.novavpn.ui.NovaVpnViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsAccordionTest {

    @Test
    fun `accordionChevronRotation respects LTR and RTL expanded states`() {
        assertEquals(0f, accordionChevronRotation(expanded = false, isRtl = false), 0.01f)
        assertEquals(90f, accordionChevronRotation(expanded = true, isRtl = false), 0.01f)
        assertEquals(0f, accordionChevronRotation(expanded = false, isRtl = true), 0.01f)
        assertEquals(-90f, accordionChevronRotation(expanded = true, isRtl = true), 0.01f)
    }

    @Test
    fun `default AppSettings expands only connection section while ALL_SETTINGS_SECTION_KEYS covers all 6 sections`() {
        val defaults = AppSettings()
        assertEquals(setOf("connection"), defaults.expandedSettingsSections)
        assertEquals(
            listOf("connection", "network", "appearance", "privacy", "updates", "about"),
            NovaVpnViewModel.ALL_SETTINGS_SECTION_KEYS
        )
        assertTrue(defaults.expandedSettingsSections.all { it in NovaVpnViewModel.ALL_SETTINGS_SECTION_KEYS })
    }
}
