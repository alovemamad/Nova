package app.novavpn.service

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import app.novavpn.ServiceLocator
import app.novavpn.core.DevicePlatform

open class NovaVpnWidgetProvider : AppWidgetProvider() {

    protected open val fixedSizeTier: WidgetSizeTier? = null

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (DevicePlatform.isTv(context)) return
        ServiceLocator.init(context.applicationContext)
        NovaWidgetUpdater.updateNovaWidgets(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetIds = appWidgetIds,
            fixedTier = fixedSizeTier
        )
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        if (DevicePlatform.isTv(context)) return
        ServiceLocator.init(context.applicationContext)
        NovaWidgetUpdater.updateNovaWidgets(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetIds = intArrayOf(appWidgetId),
            fixedTier = fixedSizeTier
        )
    }
}
