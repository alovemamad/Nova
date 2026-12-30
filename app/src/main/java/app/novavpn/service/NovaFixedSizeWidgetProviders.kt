package app.novavpn.service

/**
 * Round 18 (S3): Fixed-size Nova widget providers for launchers (e.g. MIUI on Android 11)
 * that do not resize widgets or omit OPTION_APPWIDGET_MIN_WIDTH/HEIGHT updates.
 * Existing [NovaVpnWidgetProvider] stays unchanged for full backward compatibility.
 */
class NovaVpnWidgetSmallProvider : NovaVpnWidgetProvider() {
    override val fixedSizeTier: WidgetSizeTier = WidgetSizeTier.SMALL
}

class NovaVpnWidgetMediumProvider : NovaVpnWidgetProvider() {
    override val fixedSizeTier: WidgetSizeTier = WidgetSizeTier.MEDIUM
}

class NovaVpnWidgetLargeProvider : NovaVpnWidgetProvider() {
    override val fixedSizeTier: WidgetSizeTier = WidgetSizeTier.LARGE
}
