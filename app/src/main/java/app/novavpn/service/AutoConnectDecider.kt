package app.novavpn.service

import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.VpnState

sealed class WifiSsidStatus {
    data object NotOnWifi : WifiSsidStatus()
    data class Known(val ssid: String) : WifiSsidStatus()
    data class Unknown(val reason: String = "unknown_ssid") : WifiSsidStatus()
}

enum class AutoConnectTrigger {
    MANUAL_CHECK,
    NETWORK_CHANGE,
    BOOT,
    APP_LAUNCH
}

enum class AutoConnectSkipReason {
    NONE,
    ALREADY_ACTIVE,
    USER_STOPPED_COOLDOWN,
    MISSING_VPN_PERMISSION,
    RULE_DISABLED,
    NOT_ON_WIFI,
    WIFI_SSID_UNKNOWN,
    WIFI_SSID_TRUSTED,
    USAGE_ACCESS_MISSING,
    FOREGROUND_APP_NOT_IN_LIST,
    NO_RULE_MATCHED
}

data class AutoConnectDecision(
    val shouldConnect: Boolean,
    val matchedRule: String?,
    val skipReason: AutoConnectSkipReason,
    val reasonDetail: String,
    val logMessage: String
)

object AutoConnectDecider {
    const val USER_STOP_COOLDOWN_MS: Long = 10 * 60_000L

    fun remainingCooldownMs(userStoppedAtMs: Long, nowMs: Long): Long {
        if (userStoppedAtMs <= 0L) return 0L
        val elapsed = nowMs - userStoppedAtMs
        if (elapsed < 0L || elapsed >= USER_STOP_COOLDOWN_MS) return 0L
        return USER_STOP_COOLDOWN_MS - elapsed
    }

    fun isSsidUntrusted(
        wifiStatus: WifiSsidStatus,
        trustedSsids: List<String>
    ): Pair<Boolean, AutoConnectSkipReason> {
        return when (wifiStatus) {
            is WifiSsidStatus.NotOnWifi -> false to AutoConnectSkipReason.NOT_ON_WIFI
            is WifiSsidStatus.Unknown -> false to AutoConnectSkipReason.WIFI_SSID_UNKNOWN
            is WifiSsidStatus.Known -> {
                val trusted = trustedSsids.any { entry ->
                    val normalized = entry.trim()
                    normalized.isNotEmpty() && normalized.equals(wifiStatus.ssid.trim(), ignoreCase = true)
                }
                if (trusted) {
                    false to AutoConnectSkipReason.WIFI_SSID_TRUSTED
                } else {
                    true to AutoConnectSkipReason.NONE
                }
            }
        }
    }

    fun evaluate(
        trigger: AutoConnectTrigger,
        settings: AutoConnectSettings,
        vpnState: VpnState,
        wifiStatus: WifiSsidStatus,
        userStoppedAtMs: Long,
        nowMs: Long,
        hasVpnPermission: Boolean,
        isProxyOnly: Boolean,
        hasUsageAccess: Boolean = false,
        foregroundPackage: String? = null
    ): AutoConnectDecision {
        if (vpnState != VpnState.DISCONNECTED && vpnState != VpnState.ERROR) {
            return skip(
                reason = AutoConnectSkipReason.ALREADY_ACTIVE,
                detail = vpnState.name,
                log = "[$trigger] Skip: VPN already active/busy ($vpnState)"
            )
        }

        val cooldownRemaining = remainingCooldownMs(userStoppedAtMs, nowMs)
        if (cooldownRemaining > 0L) {
            val minsLeft = ((cooldownRemaining + 59_999L) / 60_000L).coerceAtLeast(1L)
            return skip(
                reason = AutoConnectSkipReason.USER_STOPPED_COOLDOWN,
                detail = "${minsLeft}m",
                log = "[$trigger] Skip: User stopped VPN recently ($minsLeft min cooldown remaining)"
            )
        }

        val hasTunnelPermission = isProxyOnly || hasVpnPermission

        return when (trigger) {
            AutoConnectTrigger.BOOT -> evaluateBoot(settings, hasTunnelPermission)
            AutoConnectTrigger.NETWORK_CHANGE -> evaluateUntrustedWifi(settings, wifiStatus, hasTunnelPermission, trigger)
            AutoConnectTrigger.APP_LAUNCH -> evaluateAppLaunch(settings, hasUsageAccess, foregroundPackage, hasTunnelPermission, trigger)
            AutoConnectTrigger.MANUAL_CHECK -> evaluateManualCheck(
                settings = settings,
                wifiStatus = wifiStatus,
                hasUsageAccess = hasUsageAccess,
                foregroundPackage = foregroundPackage,
                hasTunnelPermission = hasTunnelPermission
            )
        }
    }

    private fun evaluateBoot(
        settings: AutoConnectSettings,
        hasTunnelPermission: Boolean
    ): AutoConnectDecision {
        if (!settings.startOnBoot) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "startOnBoot=false",
                log = "[BOOT] Skip: startOnBoot is disabled"
            )
        }
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = "VpnService.prepare required",
                log = "[BOOT] Skip: VPN permission not granted"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "boot",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = "startOnBoot",
            logMessage = "[BOOT] Connect: startOnBoot rule matched"
        )
    }

    private fun evaluateUntrustedWifi(
        settings: AutoConnectSettings,
        wifiStatus: WifiSsidStatus,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!settings.onUntrustedWifi) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "onUntrustedWifi=false",
                log = "[$trigger] Skip: Untrusted Wi-Fi rule is disabled"
            )
        }
        val (untrusted, skipReason) = isSsidUntrusted(wifiStatus, settings.trustedWifiSsids)
        if (!untrusted) {
            val detail = when (wifiStatus) {
                is WifiSsidStatus.NotOnWifi -> "not_on_wifi"
                is WifiSsidStatus.Unknown -> wifiStatus.reason
                is WifiSsidStatus.Known -> wifiStatus.ssid
            }
            return skip(
                reason = skipReason,
                detail = detail,
                log = "[$trigger] Skip ($skipReason): $detail"
            )
        }
        val ssid = (wifiStatus as WifiSsidStatus.Known).ssid
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = ssid,
                log = "[$trigger] Skip: Untrusted Wi-Fi '$ssid' detected but VPN permission missing"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "untrusted_wifi",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = ssid,
            logMessage = "[$trigger] Connect: Untrusted Wi-Fi '$ssid'"
        )
    }

    private fun evaluateAppLaunch(
        settings: AutoConnectSettings,
        hasUsageAccess: Boolean,
        foregroundPackage: String?,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!settings.onAppLaunchEnabled || settings.triggerPackages.isEmpty()) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "onAppLaunch=${settings.onAppLaunchEnabled}, pkgs=${settings.triggerPackages.size}",
                log = "[$trigger] Skip: App-launch rule disabled or empty"
            )
        }
        if (!hasUsageAccess) {
            return skip(
                reason = AutoConnectSkipReason.USAGE_ACCESS_MISSING,
                detail = "PACKAGE_USAGE_STATS",
                log = "[$trigger] Skip: Usage Access permission not granted"
            )
        }
        val pkg = foregroundPackage?.trim().orEmpty()
        val matched = pkg.isNotEmpty() && settings.triggerPackages.any {
            val target = it.trim()
            target.isNotEmpty() && target.equals(pkg, ignoreCase = true)
        }
        if (!matched) {
            return skip(
                reason = AutoConnectSkipReason.FOREGROUND_APP_NOT_IN_LIST,
                detail = pkg.ifEmpty { "none" },
                log = "[$trigger] Skip: Foreground app '${pkg.ifEmpty { "none" }}' not in trigger list"
            )
        }
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = pkg,
                log = "[$trigger] Skip: Trigger app '$pkg' opened but VPN permission missing"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "app_launch",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = pkg,
            logMessage = "[$trigger] Connect: Trigger app '$pkg' launched"
        )
    }

    private fun evaluateManualCheck(
        settings: AutoConnectSettings,
        wifiStatus: WifiSsidStatus,
        hasUsageAccess: Boolean,
        foregroundPackage: String?,
        hasTunnelPermission: Boolean
    ): AutoConnectDecision {
        if (!settings.startOnBoot && !settings.onUntrustedWifi && !settings.onAppLaunchEnabled) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "all_disabled",
                log = "[MANUAL_CHECK] Skip: No auto-connect rules enabled"
            )
        }
        val wifiDecision = if (settings.onUntrustedWifi) {
            evaluateUntrustedWifi(settings, wifiStatus, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (wifiDecision?.shouldConnect == true) return wifiDecision

        val appDecision = if (settings.onAppLaunchEnabled) {
            evaluateAppLaunch(settings, hasUsageAccess, foregroundPackage, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (appDecision?.shouldConnect == true) return appDecision

        if (wifiDecision != null) return wifiDecision
        if (appDecision != null) return appDecision

        return skip(
            reason = AutoConnectSkipReason.NO_RULE_MATCHED,
            detail = "boot_only",
            log = "[MANUAL_CHECK] Skip: Only Start on Boot is enabled (no immediate trigger active)"
        )
    }

    private fun skip(
        reason: AutoConnectSkipReason,
        detail: String,
        log: String
    ): AutoConnectDecision = AutoConnectDecision(
        shouldConnect = false,
        matchedRule = null,
        skipReason = reason,
        reasonDetail = detail,
        logMessage = log
    )
}
