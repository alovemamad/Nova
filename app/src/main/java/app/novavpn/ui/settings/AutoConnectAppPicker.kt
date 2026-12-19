package app.novavpn.ui.settings

import app.novavpn.domain.model.InstalledAppInfo
import java.util.Locale

object AutoConnectAppPicker {
    fun filterAndSortApps(
        installedApps: List<InstalledAppInfo>,
        selectedPackages: List<String>,
        query: String,
        showSystemApps: Boolean = true
    ): List<InstalledAppInfo> {
        val trimmed = query.trim().lowercase(Locale.US)
        val selectedSet = selectedPackages.toSet()

        val filtered = installedApps.filter { app ->
            val matchesSystemFilter = showSystemApps || !app.isSystem || app.packageName in selectedSet
            val matchesQuery = trimmed.isEmpty() ||
                app.label.lowercase(Locale.US).contains(trimmed) ||
                app.packageName.lowercase(Locale.US).contains(trimmed)
            matchesSystemFilter && matchesQuery
        }

        // Sort: selected apps pinned at top, then alphabetically by label
        return filtered.sortedWith(
            compareBy<InstalledAppInfo> { app ->
                if (app.packageName in selectedSet) 0 else 1
            }.thenBy { it.label.lowercase(Locale.US) }
        )
    }

    fun uninstalledSelectedPackages(
        installedApps: List<InstalledAppInfo>,
        selectedPackages: List<String>
    ): List<String> {
        val installedSet = installedApps.map { it.packageName }.toSet()
        return selectedPackages.filter { it !in installedSet }
    }

    fun formatTriggerAppsSummary(
        triggerPackages: List<String>,
        installedApps: List<InstalledAppInfo>,
        isFa: Boolean
    ): String {
        if (triggerPackages.isEmpty()) {
            return if (isFa) "هیچ برنامه‌ای انتخاب نشده است" else "No apps selected"
        }
        val labelMap = installedApps.associate { it.packageName to it.label }
        val names = triggerPackages.map { pkg ->
            labelMap[pkg] ?: pkg.substringAfterLast('.')
        }
        val count = names.size
        return if (isFa) {
            when {
                count == 1 -> names.first()
                count == 2 -> "${names[0]} و ${names[1]}"
                else -> "${names[0]}، ${names[1]} و ${count - 2} مورد دیگر"
            }
        } else {
            when {
                count == 1 -> names.first()
                count == 2 -> "${names[0]} and ${names[1]}"
                else -> "${names[0]}, ${names[1]} and ${count - 2} more"
            }
        }
    }
}
