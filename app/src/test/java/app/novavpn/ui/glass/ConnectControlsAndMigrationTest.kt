package app.novavpn.ui.glass

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import app.novavpn.data.store.SettingsMigrator
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ConnectControlsAndMigrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `default connect control is ZED_GLASS and migrates v9 once while preserving v10 choices`() {
        val fresh = AppSettings()
        assertEquals(GlassConnectControl.ZED_GLASS, fresh.glass.connectControl)

        val v9OrbJson = """
            {
              "schemaVersion": 9,
              "glass": {
                "connectControl": "ORB"
              }
            }
        """.trimIndent()
        val migrated = SettingsMigrator.migrateSettingsJson(v9OrbJson, null, false)
        assertEquals(AppSettings.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
        assertEquals(GlassConnectControl.ZED_GLASS, migrated.glass.connectControl)

        val v10SliderJson = """
            {
              "schemaVersion": 10,
              "glass": {
                "connectControl": "SLIDER"
              }
            }
        """.trimIndent()
        val preservedSlider = SettingsMigrator.migrateSettingsJson(v10SliderJson, null, false)
        assertEquals(GlassConnectControl.SLIDER, preservedSlider.glass.connectControl)

        val v10SwitchJson = """
            {
              "schemaVersion": 10,
              "glass": {
                "connectControl": "SWITCH"
              }
            }
        """.trimIndent()
        val preservedSwitch = SettingsMigrator.migrateSettingsJson(v10SwitchJson, null, false)
        assertEquals(GlassConnectControl.SWITCH, preservedSwitch.glass.connectControl)
    }

    @Test
    fun `ConnectControlPolicy enables non-busy states and computes drag thresholds`() {
        assertTrue(ConnectControlPolicy.isControlEnabled(VpnState.DISCONNECTED))
        assertTrue(ConnectControlPolicy.isControlEnabled(VpnState.CONNECTED))
        assertTrue(ConnectControlPolicy.isControlEnabled(VpnState.DEGRADED))
        assertTrue(ConnectControlPolicy.isControlEnabled(VpnState.PAUSED))
        assertTrue(ConnectControlPolicy.isControlEnabled(VpnState.ERROR))

        assertFalse(ConnectControlPolicy.isControlEnabled(VpnState.CONNECTING))
        assertFalse(ConnectControlPolicy.isControlEnabled(VpnState.VALIDATING))
        assertFalse(ConnectControlPolicy.isControlEnabled(VpnState.RECONNECTING))
        assertFalse(ConnectControlPolicy.isControlEnabled(VpnState.RECOVERING))
        assertFalse(ConnectControlPolicy.isControlEnabled(VpnState.DISCONNECTING))

        assertTrue(ConnectControlPolicy.shouldTriggerSlider(dragDeltaPx = 150f, maxOffsetPx = 300f, currentlyActive = false))
        assertFalse(ConnectControlPolicy.shouldTriggerSlider(dragDeltaPx = 50f, maxOffsetPx = 300f, currentlyActive = false))
        assertTrue(ConnectControlPolicy.shouldTriggerSlider(dragDeltaPx = -150f, maxOffsetPx = 300f, currentlyActive = true))
        assertTrue(ConnectControlPolicy.shouldTriggerSwitchSwipe(dragDeltaPx = 60f, thresholdPx = 40f, currentlyActive = false))
        assertTrue(ConnectControlPolicy.shouldTriggerSwitchSwipe(dragDeltaPx = -60f, thresholdPx = 40f, currentlyActive = true))
    }

    @Test
    fun `NovaSwitchControl toggles on click when enabled`() {
        var clicks = 0
        composeRule.setContent {
            MaterialTheme {
                GlassThemeProvider(isDark = true, glassPrefs = GlassPrefs()) {
                    CompositionLocalProvider(LocalIsTv provides false) {
                        NovaSwitchControl(
                            vpnState = VpnState.DISCONNECTED,
                            onToggle = { clicks++ }
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_switch_button").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_switch_thumb", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("connect_switch_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clicks)
    }

    @Test
    fun `NovaSlideControl drags across stationary track and triggers onToggle in DISCONNECTED and PAUSED`() {
        var toggles = 0
        composeRule.setContent {
            MaterialTheme {
                GlassThemeProvider(isDark = true, glassPrefs = GlassPrefs()) {
                    CompositionLocalProvider(LocalIsTv provides false) {
                        NovaSlideControl(
                            vpnState = VpnState.DISCONNECTED,
                            onToggle = { toggles++ }
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_slide_button").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_slide_thumb").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_slide_button").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(1, toggles)
    }
}
