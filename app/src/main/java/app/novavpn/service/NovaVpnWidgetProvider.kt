package app.novavpn.service

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import app.novavpn.ServiceLocator
import app.novavpn.core.DevicePlatform

class NovaVpnWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (DevicePlatform.isTv(context)) return
        ServiceLocator.init(context.applicationContext)
        NovaWidgetUpdater.updateNovaWidgets(context, appWidgetManager, appWidgetIds)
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
        NovaWidgetUpdater.updateNovaWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
    }
}
