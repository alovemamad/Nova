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

    fun buildXiaomiCustomIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        return (xiaomiPowerKeeperIntents(pkg) + xiaomiAutoStartIntents(pkg))
            .filter { canResolve(context, it) }
    }

    fun buildCandidateIntents(context: Context): List<Intent> {
        val pkg = context.packageName
        val isTv = DevicePlatform.isTv(context)
        val direct = directRequestIntent(pkg)
        val list = ignoreListIntent()
        val details = appDetailsIntent(pkg)
        val oemExtras = if (isXiaomiOrHyperOs()) buildXiaomiCustomIntents(context) else emptyList()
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
