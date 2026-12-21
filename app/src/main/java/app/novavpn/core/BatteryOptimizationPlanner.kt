package app.novavpn.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

enum class BatteryExemptResolution {
    ALREADY_EXEMPT,
    LAUNCH_DIRECT_REQUEST,
    FALLBACK_IGNORE_LIST,
    FALLBACK_APP_DETAILS,
    UNAVAILABLE
}

enum class BatteryExemptionStatus {
    EXEMPT,
    OEM_UNKNOWN,
    NOT_EXEMPT
}

object BatteryOptimizationPlanner {

    fun isXiaomiOrHyperOs(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        val combined = "$manufacturer $brand".lowercase()
        return combined.contains("xiaomi") ||
            combined.contains("redmi") ||
            combined.contains("poco")
    }

    fun isSamsung(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean = "$manufacturer $brand".lowercase().contains("samsung")

    fun isHuaweiOrHonor(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        val combined = "$manufacturer $brand".lowercase()
        return combined.contains("huawei") || combined.contains("honor")
    }

    fun isOppoOrColorOs(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        val combined = "$manufacturer $brand".lowercase()
        return combined.contains("oppo") || combined.contains("coloros")
    }

    fun isRealme(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean = "$manufacturer $brand".lowercase().contains("realme")

    fun isOnePlus(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean = "$manufacturer $brand".lowercase().contains("oneplus")

    fun isVivo(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        val combined = "$manufacturer $brand".lowercase()
        return combined.contains("vivo") || combined.contains("iqoo")
    }

    fun detectedOemName(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): String = when {
        isXiaomiOrHyperOs(manufacturer, brand) -> "Xiaomi/HyperOS"
        isSamsung(manufacturer, brand) -> "Samsung"
        isHuaweiOrHonor(manufacturer, brand) -> "Huawei/Honor"
        isOppoOrColorOs(manufacturer, brand) -> "Oppo/ColorOS"
        isRealme(manufacturer, brand) -> "Realme"
        isOnePlus(manufacturer, brand) -> "OnePlus"
        isVivo(manufacturer, brand) -> "Vivo"
        else -> manufacturer.ifBlank { brand }.ifBlank { "Android" }
    }

    fun needsOemAutostartGuidance(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean = isXiaomiOrHyperOs(manufacturer, brand) ||
        isSamsung(manufacturer, brand) ||
        isHuaweiOrHonor(manufacturer, brand) ||
        isOppoOrColorOs(manufacturer, brand) ||
        isRealme(manufacturer, brand) ||
        isOnePlus(manufacturer, brand) ||
        isVivo(manufacturer, brand)

    fun evaluateStatus(
        isIgnoringBatteryOptimizations: Boolean,
        isXiaomiOrHyperOs: Boolean = isXiaomiOrHyperOs()
    ): BatteryExemptionStatus = when {
        isIgnoringBatteryOptimizations -> BatteryExemptionStatus.EXEMPT
        isXiaomiOrHyperOs -> BatteryExemptionStatus.OEM_UNKNOWN
        else -> BatteryExemptionStatus.NOT_EXEMPT
    }

    fun isEffectivelyOk(
        isIgnoringBatteryOptimizations: Boolean,
        isXiaomiOrHyperOs: Boolean = isXiaomiOrHyperOs(),
        userConfirmedXiaomi: Boolean = false
    ): Boolean = isIgnoringBatteryOptimizations || (isXiaomiOrHyperOs && userConfirmedXiaomi)

    fun xiaomiAutoStartIntents(packageName: String): List<Intent> = listOf(
        Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
            putExtra("package_name", packageName)
        },
        Intent("miui.intent.action.OP_AUTO_START").apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            putExtra("package_name", packageName)
        }
    )

    fun xiaomiPowerKeeperIntents(packageName: String): List<Intent> = listOf(
        Intent().apply {
            component = ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
            )
            putExtra("package_name", packageName)
            putExtra("package_label", packageName)
        }
    )

    fun oemBackgroundIntents(
        packageName: String,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): List<Intent> = when {
        isXiaomiOrHyperOs(manufacturer, brand) ->
            xiaomiAutoStartIntents(packageName) + xiaomiPowerKeeperIntents(packageName)
        isSamsung(manufacturer, brand) -> listOf(
            Intent().apply {
                component = ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.battery.ui.BatteryActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"
                )
            }
        )
        isHuaweiOrHonor(manufacturer, brand) -> listOf(
            Intent().apply {
                component = ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            }
        )
        isOppoOrColorOs(manufacturer, brand) || isRealme(manufacturer, brand) -> listOf(
            Intent().apply {
                component = ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            }
        )
        isOnePlus(manufacturer, brand) -> listOf(
            Intent().apply {
                component = ComponentName(
                    "com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            }
        )
        isVivo(manufacturer, brand) -> listOf(
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            }
        )
        else -> emptyList()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        return pm?.let {
            runCatching { it.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
        } ?: false
    }

    fun directRequestIntent(packageName: String): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))

    fun ignoreListIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun appDetailsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))

    fun resolveAction(
        isTv: Boolean,
        isAlreadyExempt: Boolean,
        canResolveDirect: Boolean,
        canResolveIgnoreList: Boolean,
        canResolveAppDetails: Boolean
    ): BatteryExemptResolution = when {
        isAlreadyExempt -> BatteryExemptResolution.ALREADY_EXEMPT
        !isTv && canResolveDirect -> BatteryExemptResolution.LAUNCH_DIRECT_REQUEST
        canResolveIgnoreList -> BatteryExemptResolution.FALLBACK_IGNORE_LIST
        canResolveAppDetails -> BatteryExemptResolution.FALLBACK_APP_DETAILS
        else -> BatteryExemptResolution.UNAVAILABLE
    }

    fun canResolve(context: Context, intent: Intent): Boolean =
        runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)

    fun buildOemBackgroundIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return (oemBackgroundIntents(pkg) + listOf(ignoreListIntent(), appDetailsIntent(pkg)))
            .filter { canResolve(context, it) }
    }

    fun buildXiaomiCustomIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return (xiaomiPowerKeeperIntents(pkg) + xiaomiAutoStartIntents(pkg))
            .filter { canResolve(context, it) }
    }

    fun resolveXiaomiBatterySaverIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return (xiaomiPowerKeeperIntents(pkg) + listOf(appDetailsIntent(pkg)))
            .filter { canResolve(context, it) }
    }

    fun resolveXiaomiAutoStartIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return (xiaomiAutoStartIntents(pkg) + listOf(appDetailsIntent(pkg)))
            .filter { canResolve(context, it) }
    }

    fun resolveXiaomiAppBatteryIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return listOf(appDetailsIntent(pkg), ignoreListIntent())
            .filter { canResolve(context, it) }
    }

    fun buildCandidateIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        val isTv = DevicePlatform.isTv(context)
        val direct = directRequestIntent(pkg)
        val list = ignoreListIntent()
        val details = appDetailsIntent(pkg)
        val oemExtras = oemBackgroundIntents(pkg).filter { canResolve(context, it) }
        val resolution = resolveAction(
            isTv = isTv,
            isAlreadyExempt = isIgnoringBatteryOptimizations(context),
            canResolveDirect = canResolve(context, direct),
            canResolveIgnoreList = canResolve(context, list),
            canResolveAppDetails = canResolve(context, details)
        )
        return when (resolution) {
            BatteryExemptResolution.ALREADY_EXEMPT -> emptyList()
            BatteryExemptResolution.LAUNCH_DIRECT_REQUEST -> listOf(direct) + oemExtras + listOf(list, details)
            BatteryExemptResolution.FALLBACK_IGNORE_LIST -> oemExtras + listOf(list, details)
            BatteryExemptResolution.FALLBACK_APP_DETAILS -> oemExtras + listOf(details)
            BatteryExemptResolution.UNAVAILABLE -> oemExtras
        }
    }
}
