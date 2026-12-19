package app.novavpn.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FirstRunPermissionsPlannerTest {

    @Test
    fun `returns empty when firstRunDone is true even if permissions are missing`() {
        val steps = FirstRunPermissionsPlanner.decideFirstRunSteps(
            sdk = 34,
            notifGranted = false,
            vpnGranted = false,
            batteryExempt = false,
            firstRunDone = true
        )
        assertEquals(emptyList<FirstRunStep>(), steps)
    }

    @Test
    fun `includes notifications vpn and battery on Android 13+ when none granted`() {
        val steps = FirstRunPermissionsPlanner.decideFirstRunSteps(
            sdk = 33,
            notifGranted = false,
            vpnGranted = false,
            batteryExempt = false,
            firstRunDone = false
        )
        assertEquals(
            listOf(FirstRunStep.NOTIFICATIONS, FirstRunStep.VPN, FirstRunStep.BATTERY),
            steps
        )
    }

    @Test
    fun `omits notifications on Android 12 and below even if notifGranted is false`() {
        val steps = FirstRunPermissionsPlanner.decideFirstRunSteps(
            sdk = 32,
            notifGranted = false,
            vpnGranted = false,
            batteryExempt = false,
            firstRunDone = false
        )
        assertEquals(
            listOf(FirstRunStep.VPN, FirstRunStep.BATTERY),
            steps
        )
    }

    @Test
    fun `omits already granted steps and returns empty when everything is satisfied`() {
        assertEquals(
            listOf(FirstRunStep.VPN),
            FirstRunPermissionsPlanner.decideFirstRunSteps(
                sdk = 34,
                notifGranted = true,
                vpnGranted = false,
                batteryExempt = true,
                firstRunDone = false
            )
        )
        assertEquals(
            emptyList<FirstRunStep>(),
            FirstRunPermissionsPlanner.decideFirstRunSteps(
                sdk = 34,
                notifGranted = true,
                vpnGranted = true,
                batteryExempt = true,
                firstRunDone = false
            )
        )
    }
}
