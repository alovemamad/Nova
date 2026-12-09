package app.novavpn.ui.firefox

import androidx.compose.runtime.Composable
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.VpnRuntimeStatus

@Composable
fun FirefoxAccountScreen(
    status: VpnRuntimeStatus = VpnRuntimeStatus(),
    fxSettings: FirefoxSettings = FirefoxSettings(),
    onUpdateFxSettings: ((FirefoxSettings) -> FirefoxSettings) -> Unit = {},
    onToggleConnect: () -> Unit = {},
    onApplyAndReconnect: (FirefoxSettings) -> Unit = {},
    onDismissError: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    FirefoxScreen(
        status = status,
        fxSettings = fxSettings,
        onUpdateFxSettings = onUpdateFxSettings,
        onToggleConnect = onToggleConnect,
        onApplyAndReconnect = onApplyAndReconnect,
        onDismissError = onDismissError,
        onBack = onBack
    )
}
