package app.novavpn.ui.theme

import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicColorPolicyTest {

    @Test
    fun `pre-Android 12 devices never activate native dynamic wallpaper color`() {
        for (sdk in Build.VERSION_CODES.O..Build.VERSION_CODES.R) {
            assertFalse(
                "Expected dynamic color disabled on API $sdk",
                isDynamicColorActive(sdkInt = sdk, toggleEnabled = true, schemeAvailable = true)
            )
        }
    }

    @Test
    fun `Android 12 plus activates dynamic color only when both toggle and native scheme are active`() {
        assertTrue(isDynamicColorActive(sdkInt = Build.VERSION_CODES.S, toggleEnabled = true, schemeAvailable = true))
        assertTrue(isDynamicColorActive(sdkInt = 35, toggleEnabled = true, schemeAvailable = true))
        assertFalse(isDynamicColorActive(sdkInt = Build.VERSION_CODES.S, toggleEnabled = false, schemeAvailable = true))
        assertFalse(isDynamicColorActive(sdkInt = Build.VERSION_CODES.S, toggleEnabled = true, schemeAvailable = false))
    }
}
