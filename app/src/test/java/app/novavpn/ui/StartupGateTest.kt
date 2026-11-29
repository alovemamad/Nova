package app.novavpn.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class StartupGateTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `resolveStartupDestination returns LOADING and never ONBOARDING while settings are null`() {
        val dest = resolveStartupDestination(null)
        assertEquals(StartupDestination.LOADING, dest)
        assertNotEquals(StartupDestination.ONBOARDING, dest)
        assertNotEquals(StartupDestination.MAIN, dest)
    }

    @Test
    fun `resolveStartupDestination routes to MAIN when onboardingCompleted is true and ONBOARDING when false`() {
        assertEquals(
            StartupDestination.MAIN,
            resolveStartupDestination(AppSettings(onboardingCompleted = true))
        )
        assertEquals(
            StartupDestination.ONBOARDING,
            resolveStartupDestination(AppSettings(onboardingCompleted = false))
        )
    }

    @Test
    fun `resolveLanguageCode respects explicit override and system locale`() {
        assertEquals("fa", resolveLanguageCode(AppLanguage.FA, Locale.US))
        assertEquals("en", resolveLanguageCode(AppLanguage.EN, Locale.forLanguageTag("fa-IR")))
        assertEquals("fa", resolveLanguageCode(AppLanguage.SYSTEM, Locale.forLanguageTag("fa-IR")))
        assertEquals("en", resolveLanguageCode(AppLanguage.SYSTEM, Locale.US))
    }

    @Test
    fun `NovaVpnStartupGate never composes Onboarding before settings load when onboardingCompleted is true`() {
        val settingsState = mutableStateOf<AppSettings?>(null)

        composeRule.setContent {
            NovaVpnStartupGate(loadedSettings = settingsState.value) { loaded ->
                if (!loaded.onboardingCompleted) {
                    Text("Onboarding", modifier = Modifier.testTag("test_onboarding_screen"))
                } else {
                    Text("Home", modifier = Modifier.testTag("test_main_screen"))
                }
            }
        }

        // Before DataStore emits: only loading gate is shown; neither Onboarding nor Main is composed
        composeRule.onNodeWithTag("startup_loading_gate").assertExists()
        composeRule.onNodeWithTag("test_onboarding_screen").assertDoesNotExist()
        composeRule.onNodeWithTag("test_main_screen").assertDoesNotExist()

        // Once DataStore emits persisted onboardingCompleted = true: jumps directly to Main
        settingsState.value = AppSettings(onboardingCompleted = true)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("startup_loading_gate").assertDoesNotExist()
        composeRule.onNodeWithTag("test_onboarding_screen").assertDoesNotExist()
        composeRule.onNodeWithTag("test_main_screen").assertIsDisplayed()
    }

    @Test
    fun `NovaVpnStartupGate shows Onboarding only after settings emit onboardingCompleted false`() {
        val settingsState = mutableStateOf<AppSettings?>(null)

        composeRule.setContent {
            NovaVpnStartupGate(loadedSettings = settingsState.value) { loaded ->
                if (!loaded.onboardingCompleted) {
                    Text("Onboarding", modifier = Modifier.testTag("test_onboarding_screen"))
                } else {
                    Text("Home", modifier = Modifier.testTag("test_main_screen"))
                }
            }
        }

        composeRule.onNodeWithTag("startup_loading_gate").assertExists()
        composeRule.onNodeWithTag("test_onboarding_screen").assertDoesNotExist()

        settingsState.value = AppSettings(onboardingCompleted = false)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("startup_loading_gate").assertDoesNotExist()
        composeRule.onNodeWithTag("test_onboarding_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("test_main_screen").assertDoesNotExist()
    }
}
