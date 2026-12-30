// Adapted from mornyeapp/Mornye (LGPL-3.0), theme/mornye_theme.dart
package app.novavpn.ui.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.GlassTint

/**
 * Provides [NovaPalette.Local] and [NovaPalette.LocalInsideSheet] across the Compose tree.
 * Designed to wrap [app.novavpn.ui.theme.NovaVpnTheme] and bridge cleanly into Material 3 & glass chrome.
 */
@Composable
fun NovaTheme(
    themeMode: AppThemeMode,
    tint: GlassTint = GlassTint.BLUE,
    customAccent: Color? = null,
    customSecondaryAccent: Color? = null,
    insideSheet: Boolean = false,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val palette = remember(themeMode, systemDark, tint, customAccent, customSecondaryAccent) {
        NovaPalette.resolve(
            themeMode = themeMode,
            systemIsDark = systemDark,
            tint = tint,
            customAccent = customAccent,
            customSecondaryAccent = customSecondaryAccent
        )
    }

    CompositionLocalProvider(
        NovaPalette.Local provides palette,
        NovaPalette.LocalInsideSheet provides insideSheet,
        content = content
    )
}
