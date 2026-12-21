package app.novavpn.service

import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.VpnState

enum class AutoConnectTrigger {
    MANUAL_CHECK,
    NETWORK_CHANGE,
    BOOT,
    APP_LAUNCH,
    PERIODIC
}

enum class AutoConnectSkipReason {
    NONE,
    ALREADY_ACTIVE,
    USER_STOPPED_COOLDOWN,
    MISSING_VPN_PERMISSION,
    RULE_DISABLED,
    NOT_ON_WIFI,
    NOT_ON_CELLULAR,
    NO_APPS,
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

    fun shouldApplyCooldown(trigger: AutoConnectTrigger): Boolean =
        trigger == AutoConnectTrigger.NETWORK_CHANGE ||
            trigger == AutoConnectTrigger.PERIODIC ||
            trigger == AutoConnectTrigger.MANUAL_CHECK

    fun hasAnyEnabledRule(settings: AutoConnectSettings): Boolean =
        settings.startOnBoot ||
            settings.onWifi ||
            settings.onUntrustedWifi ||
            settings.onCellular ||
            settings.onAnyNetwork ||
            (settings.onAppLaunchEnabled && settings.triggerPackages.isNotEmpty())

    fun remainingCooldownMs(userStoppedAtMs: Long, nowMs: Long): Long {
        if (userStoppedAtMs <= 0L) return 0L
        val elapsed = nowMs - userStoppedAtMs
        if (elapsed < 0L || elapsed >= USER_STOP_COOLDOWN_MS) return 0L
        return USER_STOP_COOLDOWN_MS - elapsed
    }

    fun evaluate(
        trigger: AutoConnectTrigger,
        settings: AutoConnectSettings,
        vpnState: VpnState,
        hasValidatedWifi: Boolean = false,
        hasValidatedCellular: Boolean = false,
        userStoppedAtMs: Long,
        nowMs: Long,
        hasVpnPermission: Boolean,
        isProxyOnly: Boolean,
        hasUsageAccess: Boolean = false,
        foregroundPackage: String? = null,
        hasValidatedNonVpnNetwork: Boolean = hasValidatedWifi || hasValidatedCellular
    ): AutoConnectDecision {
        if (vpnState != VpnState.DISCONNECTED && vpnState != VpnState.ERROR) {
            return skip(
                reason = AutoConnectSkipReason.ALREADY_ACTIVE,
                detail = vpnState.name,
                log = "[$trigger] Skip: VPN already active/busy ($vpnState)"
            )
        }

        if (shouldApplyCooldown(trigger)) {
            val cooldownRemaining = remainingCooldownMs(userStoppedAtMs, nowMs)
            if (cooldownRemaining > 0L) {
                val minsLeft = ((cooldownRemaining + 59_999L) / 60_000L).coerceAtLeast(1L)
                return skip(
                    reason = AutoConnectSkipReason.USER_STOPPED_COOLDOWN,
                    detail = "${minsLeft}m",
                    log = "[$trigger] Skip: User stopped VPN recently ($minsLeft min cooldown remaining)"
                )
            }
        }

        val hasTunnelPermission = isProxyOnly || hasVpnPermission
        val anyValidated = hasValidatedNonVpnNetwork || hasValidatedWifi || hasValidatedCellular

        return when (trigger) {
            AutoConnectTrigger.BOOT -> evaluateBoot(settings, hasTunnelPermission)
            AutoConnectTrigger.NETWORK_CHANGE -> evaluateNetworkChange(
                settings = settings,
                hasValidatedWifi = hasValidatedWifi,
                hasValidatedCellular = hasValidatedCellular,
                hasValidatedNonVpnNetwork = anyValidated,
                hasTunnelPermission = hasTunnelPermission,
                trigger = trigger
            )
            AutoConnectTrigger.APP_LAUNCH -> evaluateAppLaunch(settings, hasUsageAccess, foregroundPackage, hasTunnelPermission, trigger)
            AutoConnectTrigger.MANUAL_CHECK, AutoConnectTrigger.PERIODIC -> evaluateManualCheck(
                settings = settings,
                hasValidatedWifi = hasValidatedWifi,
                hasValidatedCellular = hasValidatedCellular,
                hasValidatedNonVpnNetwork = anyValidated,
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

    private fun evaluateNetworkChange(
        settings: AutoConnectSettings,
        hasValidatedWifi: Boolean,
        hasValidatedCellular: Boolean,
        hasValidatedNonVpnNetwork: Boolean,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        val wifiEnabled = settings.onWifi || settings.onUntrustedWifi
        if (!wifiEnabled && !settings.onCellular && !settings.onAnyNetwork) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "onWifi=false, onCellular=false, onAnyNetwork=false",
                log = "[$trigger] Skip: Network auto-connect rules are disabled"
            )
        }
        val wifiDecision = if (wifiEnabled) {
            evaluateWifi(hasValidatedWifi, hasTunnelPermission, trigger)
        } else null
        if (wifiDecision?.shouldConnect == true) return wifiDecision

        val cellularDecision = if (settings.onCellular) {
            evaluateCellular(hasValidatedCellular, hasTunnelPermission, trigger)
        } else null
        if (cellularDecision?.shouldConnect == true) return cellularDecision

        val anyNetDecision = if (settings.onAnyNetwork) {
            evaluateAnyNetwork(hasValidatedNonVpnNetwork, hasTunnelPermission, trigger)
        } else null
        if (anyNetDecision?.shouldConnect == true) return anyNetDecision

        val permDecision = listOfNotNull(wifiDecision, cellularDecision, anyNetDecision)
            .firstOrNull { it.skipReason == AutoConnectSkipReason.MISSING_VPN_PERMISSION }
        if (permDecision != null) return permDecision

        return wifiDecision ?: cellularDecision ?: anyNetDecision ?: skip(
            reason = AutoConnectSkipReason.RULE_DISABLED,
            detail = "network_rules_off",
            log = "[$trigger] Skip: Network auto-connect rules are disabled"
        )
    }

    private fun evaluateWifi(
        hasValidatedWifi: Boolean,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!hasValidatedWifi) {
            return skip(
                reason = AutoConnectSkipReason.NOT_ON_WIFI,
                detail = "not_on_validated_wifi",
                log = "[$trigger] Skip (NOT_ON_WIFI): not on validated Wi-Fi"
            )
        }
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = "wifi",
                log = "[$trigger] Skip: Validated Wi-Fi detected but VPN permission missing"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "wifi",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = "validated_wifi",
            logMessage = "[$trigger] Connect: Validated Wi-Fi active"
        )
    }

    private fun evaluateCellular(
        hasValidatedCellular: Boolean,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!hasValidatedCellular) {
            return skip(
                reason = AutoConnectSkipReason.NOT_ON_CELLULAR,
                detail = "not_on_validated_cellular",
                log = "[$trigger] Skip (NOT_ON_CELLULAR): not on validated cellular data"
            )
        }
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = "cellular",
                log = "[$trigger] Skip: Validated cellular detected but VPN permission missing"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "cellular",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = "validated_cellular",
            logMessage = "[$trigger] Connect: Validated cellular data active"
        )
    }

    private fun evaluateAnyNetwork(
        hasValidatedNonVpnNetwork: Boolean,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!hasValidatedNonVpnNetwork) {
            return skip(
                reason = AutoConnectSkipReason.NO_RULE_MATCHED,
                detail = "no_validated_non_vpn_network",
                log = "[$trigger] Skip: No validated non-VPN network available"
            )
        }
        if (!hasTunnelPermission) {
            return skip(
                reason = AutoConnectSkipReason.MISSING_VPN_PERMISSION,
                detail = "any_network",
                log = "[$trigger] Skip: Validated network detected but VPN permission missing"
            )
        }
        return AutoConnectDecision(
            shouldConnect = true,
            matchedRule = "any_network",
            skipReason = AutoConnectSkipReason.NONE,
            reasonDetail = "validated_network",
            logMessage = "[$trigger] Connect: Validated non-VPN network active (any_network)"
        )
    }

    private fun evaluateAppLaunch(
        settings: AutoConnectSettings,
        hasUsageAccess: Boolean,
        foregroundPackage: String?,
        hasTunnelPermission: Boolean,
        trigger: AutoConnectTrigger
    ): AutoConnectDecision {
        if (!settings.onAppLaunchEnabled) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "onAppLaunch=false",
                log = "[$trigger] Skip: App-launch rule disabled"
            )
        }
        if (settings.triggerPackages.isEmpty()) {
            return skip(
                reason = AutoConnectSkipReason.NO_APPS,
                detail = "triggerPackages_empty",
                log = "[$trigger] Skip: No trigger apps selected"
            )
        }
        if (!hasUsageAccess) {
            return skip(
                reason = AutoConnectSkipReason.USAGE_ACCESS_MISSING,
                detail = "PACKAGE_USAGE_STATS",
                log = "[$trigger] Skip: Usage access missing"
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
        hasValidatedWifi: Boolean,
        hasValidatedCellular: Boolean,
        hasValidatedNonVpnNetwork: Boolean,
        hasUsageAccess: Boolean,
        foregroundPackage: String?,
        hasTunnelPermission: Boolean
    ): AutoConnectDecision {
        val wifiEnabled = settings.onWifi || settings.onUntrustedWifi
        if (!settings.startOnBoot &&
            !wifiEnabled &&
            !settings.onCellular &&
            !settings.onAnyNetwork &&
            !settings.onAppLaunchEnabled
        ) {
            return skip(
                reason = AutoConnectSkipReason.RULE_DISABLED,
                detail = "all_disabled",
                log = "[MANUAL_CHECK] Skip: No auto-connect rules enabled"
            )
        }
        val wifiDecision = if (wifiEnabled) {
            evaluateWifi(hasValidatedWifi, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (wifiDecision?.shouldConnect == true) return wifiDecision

        val cellularDecision = if (settings.onCellular) {
            evaluateCellular(hasValidatedCellular, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (cellularDecision?.shouldConnect == true) return cellularDecision

        val anyNetDecision = if (settings.onAnyNetwork) {
            evaluateAnyNetwork(hasValidatedNonVpnNetwork, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (anyNetDecision?.shouldConnect == true) return anyNetDecision

        val appDecision = if (settings.onAppLaunchEnabled) {
            evaluateAppLaunch(settings, hasUsageAccess, foregroundPackage, hasTunnelPermission, AutoConnectTrigger.MANUAL_CHECK)
        } else null
        if (appDecision?.shouldConnect == true) return appDecision

        val permDecision = listOfNotNull(wifiDecision, cellularDecision, anyNetDecision, appDecision)
            .firstOrNull { it.skipReason == AutoConnectSkipReason.MISSING_VPN_PERMISSION }
        if (permDecision != null) return permDecision

        if (appDecision != null && (appDecision.skipReason == AutoConnectSkipReason.USAGE_ACCESS_MISSING || appDecision.skipReason == AutoConnectSkipReason.NO_APPS)) {
            return appDecision
        }
        if (wifiDecision != null) return wifiDecision
        if (cellularDecision != null) return cellularDecision
        if (anyNetDecision != null) return anyNetDecision
        if (appDecision != null) return appDecision

        return skip(
            reason = AutoConnectSkipReason.NO_RULE_MATCHED,
            detail = "boot_only",
            log = "[MANUAL_CHECK] Skip: Only Start on Boot is enabled (no immediate trigger active)"
        )
    }

    fun toPersianSummary(decision: AutoConnectDecision): String {
        return if (decision.shouldConnect) {
            when (decision.matchedRule) {
                "any_network" -> "قانون فعال: روی هر شبکه"
                "wifi" -> "قانون فعال: روی Wi‑Fi"
                "cellular" -> "قانون فعال: روی داده همراه"
                "boot" -> "قانون فعال: شروع خودکار هنگام بوت"
                "app_launch" -> "قانون فعال: اجرای برنامه (${decision.reasonDetail})"
                else -> "اتصال خودکار مجاز"
            }
        } else {
            when (decision.skipReason) {
                AutoConnectSkipReason.ALREADY_ACTIVE -> "رد شد: VPN از قبل فعال است"
                AutoConnectSkipReason.USER_STOPPED_COOLDOWN -> {
                    val mins = decision.reasonDetail.removeSuffix("m").ifBlank { "۱۰" }
                    "رد شد: مکث بعد از قطع دستی ($mins دقیقه باقیمانده)"
                }
                AutoConnectSkipReason.MISSING_VPN_PERMISSION -> "رد شد: مجوز VPN صادر نشده است"
                AutoConnectSkipReason.RULE_DISABLED -> "رد شد: قانون غیرفعال است"
                AutoConnectSkipReason.NOT_ON_WIFI -> "رد شد: اتصال روی Wi‑Fi معتبر نیست"
                AutoConnectSkipReason.NOT_ON_CELLULAR -> "رد شد: اتصال روی داده همراه معتبر نیست"
                AutoConnectSkipReason.NO_APPS -> "رد شد: هیچ برنامه‌ای انتخاب نشده است"
                AutoConnectSkipReason.USAGE_ACCESS_MISSING -> "رد شد: دسترسی «استفاده از برنامه‌ها» فعال نیست"
                AutoConnectSkipReason.FOREGROUND_APP_NOT_IN_LIST -> "رد شد: برنامه فعلی در لیست نیست"
                AutoConnectSkipReason.NO_RULE_MATCHED -> "رد شد: شبکه معتبر غیرازVPN یافت نشد یا قانون منطبق نبود"
                AutoConnectSkipReason.NONE -> "رد شد"
            }
        }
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
