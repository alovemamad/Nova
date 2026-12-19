package app.novavpn.core

enum class FirstRunStep {
    NOTIFICATIONS,
    VPN,
    BATTERY
}

object FirstRunPermissionsPlanner {

    fun decideFirstRunSteps(
        sdk: Int,
        notifGranted: Boolean,
        vpnGranted: Boolean,
        batteryExempt: Boolean,
        firstRunDone: Boolean
    ): List<FirstRunStep> {
        if (firstRunDone) return emptyList()
        return buildList {
            if (sdk >= 33 && !notifGranted) {
                add(FirstRunStep.NOTIFICATIONS)
            }
            if (!vpnGranted) {
                add(FirstRunStep.VPN)
            }
            if (!batteryExempt) {
                add(FirstRunStep.BATTERY)
            }
        }
    }
}
