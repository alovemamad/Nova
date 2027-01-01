package app.novavpn.ui.home

import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeProxyCardVisibilityTest {

    @Test
    fun `proxy card shows only in PROXY_ONLY active states`() {
        assertTrue(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.CONNECTED))
        assertTrue(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.DEGRADED))
        assertTrue(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.RECONNECTING))

        assertFalse(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.DISCONNECTED))
        assertFalse(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.CONNECTING))
        assertFalse(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.PAUSED))
        assertFalse(shouldShowHomeProxyCard(VpnMode.PROXY_ONLY, VpnState.ERROR))
    }

    @Test
    fun `proxy card never shows in VPN mode even when connected`() {
        for (state in VpnState.entries) {
            assertFalse(
                "VPN mode should hide Home proxy card in $state regardless of relayActive/lanShareActive",
                shouldShowHomeProxyCard(VpnMode.VPN, state)
            )
        }
    }
}
