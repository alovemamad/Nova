package app.novavpn.ui.glass

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GlassSegmentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `single touch tap and semantic click invoke onSelect exactly once with clicked option`() {
        val selections = mutableListOf<GlassMaterial>()

        composeRule.setContent {
            var material by remember { mutableStateOf(GlassMaterial.CLEAR) }
            GlassThemeProvider(
                isDark = true,
                glassPrefs = GlassPrefs(material = material, reduceTransparency = true)
            ) {
                CompositionLocalProvider(LocalIsTv provides false) {
                    GlassSegmented(
                        options = listOf(
                            GlassMaterial.CLEAR to "Clear",
                            GlassMaterial.TINTED to "Tinted"
                        ),
                        selected = material,
                        onSelect = { chosen ->
                            selections.add(chosen)
                            material = chosen
                        }
                    )
                }
            }
        }

        // Single touch tap on "Tinted" must fire onSelect once with TINTED immediately
        composeRule.onNodeWithText("Tinted").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(listOf(GlassMaterial.TINTED), selections)

        // Single touch tap back to "Clear" must fire once with CLEAR (verifying non-stale state!)
        composeRule.onNodeWithText("Clear").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(listOf(GlassMaterial.TINTED, GlassMaterial.CLEAR), selections)

        // Accessibility / TV click must also fire cleanly once
        composeRule.onNodeWithText("Tinted").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(GlassMaterial.TINTED, GlassMaterial.CLEAR, GlassMaterial.TINTED), selections)
    }
}
