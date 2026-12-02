package app.novavpn.ui.theme

import android.app.Activity
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.novavpn.core.DevicePlatform
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.ui.glass.GlassThemeProvider
import app.novavpn.ui.glass.LocalIsTv
import com.example.R
import java.util.Locale

private object NoOpHapticFeedback : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

val NovaTeal = Color(0xFF00E5CC)
val NovaViolet = Color(0xFF7C5CFF)
val NovaNavyDeep = Color(0xFF070B14)
val NovaSurfaceDark = Color(0xFF0E1525)
val NovaSurfaceVariantDark = Color(0xFF172035)
val NovaLightBg = Color(0xFFF3F6FC)
val NovaLightSurface = Color(0xFFFFFFFF)

val PlusJakartaFamily = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans, FontWeight.Bold)
)

val VazirmatnFamily = FontFamily(
    Font(R.font.vazirmatn, FontWeight.Normal),
    Font(R.font.vazirmatn, FontWeight.Medium),
    Font(R.font.vazirmatn, FontWeight.SemiBold),
    Font(R.font.vazirmatn, FontWeight.Bold)
)

val JetBrainsMonoFamily = FontFamily(
    Font(R.font.jetbrains_mono, FontWeight.Normal),
    Font(R.font.jetbrains_mono, FontWeight.Medium)
)

private val NovaDarkColorScheme = darkColorScheme(
    primary = NovaTeal,
    onPrimary = Color(0xFF00201C),
    primaryContainer = Color(0xFF004F45),
    onPrimaryContainer = Color(0xFFA7FFF1),
    secondary = NovaViolet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF2D235C),
    onSecondaryContainer = Color(0xFFE3DCFF),
    tertiary = Color(0xFF38BDF8),
    background = NovaNavyDeep,
    onBackground = Color(0xFFF1F5FB),
    surface = NovaSurfaceDark,
    onSurface = Color(0xFFF1F5FB),
    surfaceVariant = NovaSurfaceVariantDark,
    onSurfaceVariant = Color(0xFFB3BFD4),
    outline = Color(0xFF2B3854),
    error = Color(0xFFFF5C77),
    onError = Color.White
)

private val NovaLightColorScheme = lightColorScheme(
    primary = Color(0xFF008777),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB5F7EA),
    onPrimaryContainer = Color(0xFF00201B),
    secondary = Color(0xFF5D3FD3),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE8E2FF),
    onSecondaryContainer = Color(0xFF1A0E4D),
    tertiary = Color(0xFF0284C7),
    background = NovaLightBg,
    onBackground = Color(0xFF0D1422),
    surface = NovaLightSurface,
    onSurface = Color(0xFF0D1422),
    surfaceVariant = Color(0xFFE4EAF5),
    onSurfaceVariant = Color(0xFF4B5873),
    outline = Color(0xFFC5D0E4),
    error = Color(0xFFD92D4E),
    onError = Color.White
)

private val NovaShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

private fun buildTypography(isFa: Boolean, isTv: Boolean = false): Typography {
    val bodyFamily = if (isFa) VazirmatnFamily else PlusJakartaFamily
    if (isTv) {
        return Typography(
            displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp),
            headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp),
            headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp),
            titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
            titleMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
            bodyLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 17.sp, lineHeight = 24.sp),
            bodyMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp),
            bodySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 19.sp),
            labelLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
            labelMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 19.sp),
            labelSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 17.sp)
        )
    }
    return Typography(
        displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 38.sp),
        headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp),
        headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
        titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
        titleMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp),
        bodyLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.sp),
        bodyMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 13.5.sp, lineHeight = 19.sp),
        bodySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
        labelLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, lineHeight = 18.sp),
        labelMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
        labelSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp)
    )
}

private class LocaleContextWrapper(
    base: Context,
    private val localized: Context
) : ContextWrapper(base) {
    override fun getResources(): Resources = localized.resources
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Immutable
private data class WallpaperPaletteColors(
    val primary: Color,
    val secondary: Color,
    val tertiary: Color
)

private fun queryWallpaperPalette(context: Context): WallpaperPaletteColors? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
    val rawColors: WallpaperColors = runCatching {
        val wm = WallpaperManager.getInstance(context)
        wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            ?: wm.getWallpaperColors(WallpaperManager.FLAG_LOCK)
    }.getOrNull() ?: return null

    return rawColors.toPaletteColors()
}

private fun WallpaperColors.toPaletteColors(): WallpaperPaletteColors? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
    val rawPrimary = Color(primaryColor.toArgb())
    val rawSecondary = secondaryColor?.let { Color(it.toArgb()) }
    val rawTertiary = tertiaryColor?.let { Color(it.toArgb()) }

    val primarySat = colorSaturation(rawPrimary)
    val chosenPrimary = when {
        primarySat >= 0.08f -> rawPrimary
        rawSecondary != null && colorSaturation(rawSecondary) >= 0.08f -> rawSecondary
        rawTertiary != null && colorSaturation(rawTertiary) >= 0.08f -> rawTertiary
        else -> rawPrimary
    }
    val chosenSecondary = rawSecondary?.takeIf { colorSaturation(it) >= 0.06f && it != chosenPrimary }
        ?: shiftHue(chosenPrimary, 42f)
    val chosenTertiary = rawTertiary?.takeIf { colorSaturation(it) >= 0.06f && it != chosenPrimary }
        ?: shiftHue(chosenPrimary, -48f)

    return WallpaperPaletteColors(
        primary = chosenPrimary,
        secondary = chosenSecondary,
        tertiary = chosenTertiary
    )
}

private fun colorSaturation(color: Color): Float {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    return hsl[1]
}

private fun shiftHue(color: Color, deltaDegrees: Float): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    hsl[0] = ((hsl[0] + deltaDegrees) % 360f + 360f) % 360f
    if (hsl[1] < 0.35f) hsl[1] = 0.55f
    return Color(ColorUtils.HSLToColor(hsl))
}

private fun tuneHsl(
    color: Color,
    minLightness: Float,
    maxLightness: Float,
    minSaturation: Float,
    maxSaturation: Float
): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    // Preserve pure grayscale only when almost zero chroma
    if (hsl[1] >= 0.05f) {
        hsl[1] = hsl[1].coerceIn(minSaturation, maxSaturation)
    } else {
        hsl[1] = min(hsl[1], 0.08f)
    }
    hsl[2] = hsl[2].coerceIn(minLightness, maxLightness)
    return Color(ColorUtils.HSLToColor(hsl))
}

private fun min(a: Float, b: Float): Float = if (a < b) a else b

@Composable
private fun rememberLiveWallpaperPalette(enabled: Boolean): WallpaperPaletteColors? {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    var palette by remember(enabled) {
        mutableStateOf(if (enabled) queryWallpaperPalette(context) else null)
    }

    DisposableEffect(context, enabled, lifecycleOwner) {
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            palette = null
            return@DisposableEffect onDispose {}
        }
        palette = queryWallpaperPalette(context)
        val wm = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
        val colorsListener = WallpaperManager.OnColorsChangedListener { colors, _ ->
            palette = colors?.toPaletteColors() ?: queryWallpaperPalette(context)
        }
        runCatching {
            wm?.addOnColorsChangedListener(colorsListener, Handler(Looper.getMainLooper()))
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                palette = queryWallpaperPalette(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            runCatching { wm?.removeOnColorsChangedListener(colorsListener) }
        }
    }

    return palette
}

private fun buildDynamicWallpaperColorScheme(
    isDark: Boolean,
    baseContext: Context,
    wallpaper: WallpaperPaletteColors?
): ColorScheme {
    val systemScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (isDark) dynamicDarkColorScheme(baseContext) else dynamicLightColorScheme(baseContext)
    } else {
        null
    }
    val base = systemScheme ?: if (isDark) NovaDarkColorScheme else NovaLightColorScheme
    val wp = wallpaper ?: return base

    return if (isDark) {
        val primary = tuneHsl(wp.primary, minLightness = 0.65f, maxLightness = 0.78f, minSaturation = 0.56f, maxSaturation = 0.88f)
        val secondary = tuneHsl(wp.secondary, minLightness = 0.66f, maxLightness = 0.80f, minSaturation = 0.52f, maxSaturation = 0.86f)
        val tertiary = tuneHsl(wp.tertiary, minLightness = 0.66f, maxLightness = 0.80f, minSaturation = 0.50f, maxSaturation = 0.86f)
        val primaryContainer = tuneHsl(wp.primary, minLightness = 0.22f, maxLightness = 0.30f, minSaturation = 0.48f, maxSaturation = 0.74f)
        val secondaryContainer = tuneHsl(wp.secondary, minLightness = 0.20f, maxLightness = 0.28f, minSaturation = 0.42f, maxSaturation = 0.68f)
        val tertiaryContainer = tuneHsl(wp.tertiary, minLightness = 0.20f, maxLightness = 0.28f, minSaturation = 0.42f, maxSaturation = 0.68f)
        val background = tuneHsl(wp.primary, minLightness = 0.055f, maxLightness = 0.08f, minSaturation = 0.20f, maxSaturation = 0.42f)
        val surface = tuneHsl(wp.primary, minLightness = 0.085f, maxLightness = 0.11f, minSaturation = 0.18f, maxSaturation = 0.38f)
        val surfaceLowest = tuneHsl(wp.primary, minLightness = 0.045f, maxLightness = 0.065f, minSaturation = 0.18f, maxSaturation = 0.34f)
        val surfaceLow = tuneHsl(wp.primary, minLightness = 0.105f, maxLightness = 0.135f, minSaturation = 0.18f, maxSaturation = 0.34f)
        val surfaceContainer = tuneHsl(wp.primary, minLightness = 0.135f, maxLightness = 0.165f, minSaturation = 0.18f, maxSaturation = 0.36f)
        val surfaceHigh = tuneHsl(wp.primary, minLightness = 0.17f, maxLightness = 0.205f, minSaturation = 0.20f, maxSaturation = 0.38f)
        val surfaceHighest = tuneHsl(wp.primary, minLightness = 0.21f, maxLightness = 0.245f, minSaturation = 0.20f, maxSaturation = 0.40f)
        val onPrimary = if (primary.luminance() > 0.42f) Color(0xFF0A1014) else Color.White

        base.copy(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primaryContainer,
            onPrimaryContainer = Color(0xFFF4F7FC),
            secondary = secondary,
            onSecondary = if (secondary.luminance() > 0.42f) Color(0xFF0A1014) else Color.White,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = Color(0xFFF2F5FA),
            tertiary = tertiary,
            onTertiary = if (tertiary.luminance() > 0.42f) Color(0xFF0A1014) else Color.White,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = Color(0xFFF2F5FA),
            background = background,
            onBackground = Color(0xFFF3F6FC),
            surface = surface,
            onSurface = Color(0xFFF3F6FC),
            surfaceVariant = surfaceHigh,
            onSurfaceVariant = Color(0xFFC8D2E5),
            surfaceContainerLowest = surfaceLowest,
            surfaceContainerLow = surfaceLow,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceHigh,
            surfaceContainerHighest = surfaceHighest,
            outline = primary.copy(alpha = 0.35f),
            outlineVariant = Color(0x38FFFFFF)
        )
    } else {
        val primary = tuneHsl(wp.primary, minLightness = 0.36f, maxLightness = 0.48f, minSaturation = 0.56f, maxSaturation = 0.88f)
        val secondary = tuneHsl(wp.secondary, minLightness = 0.38f, maxLightness = 0.50f, minSaturation = 0.52f, maxSaturation = 0.85f)
        val tertiary = tuneHsl(wp.tertiary, minLightness = 0.38f, maxLightness = 0.50f, minSaturation = 0.50f, maxSaturation = 0.85f)
        val primaryContainer = tuneHsl(wp.primary, minLightness = 0.84f, maxLightness = 0.90f, minSaturation = 0.44f, maxSaturation = 0.72f)
        val secondaryContainer = tuneHsl(wp.secondary, minLightness = 0.85f, maxLightness = 0.91f, minSaturation = 0.40f, maxSaturation = 0.68f)
        val tertiaryContainer = tuneHsl(wp.tertiary, minLightness = 0.85f, maxLightness = 0.91f, minSaturation = 0.40f, maxSaturation = 0.68f)
        val background = tuneHsl(wp.primary, minLightness = 0.945f, maxLightness = 0.97f, minSaturation = 0.18f, maxSaturation = 0.36f)
        val surface = tuneHsl(wp.primary, minLightness = 0.965f, maxLightness = 0.99f, minSaturation = 0.14f, maxSaturation = 0.30f)
        val surfaceLow = tuneHsl(wp.primary, minLightness = 0.935f, maxLightness = 0.96f, minSaturation = 0.16f, maxSaturation = 0.34f)
        val surfaceContainer = tuneHsl(wp.primary, minLightness = 0.91f, maxLightness = 0.935f, minSaturation = 0.18f, maxSaturation = 0.34f)
        val surfaceHigh = tuneHsl(wp.primary, minLightness = 0.88f, maxLightness = 0.91f, minSaturation = 0.18f, maxSaturation = 0.36f)
        val surfaceHighest = tuneHsl(wp.primary, minLightness = 0.85f, maxLightness = 0.885f, minSaturation = 0.20f, maxSaturation = 0.38f)

        base.copy(
            primary = primary,
            onPrimary = Color.White,
            primaryContainer = primaryContainer,
            onPrimaryContainer = Color(0xFF0E1420),
            secondary = secondary,
            onSecondary = Color.White,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = Color(0xFF0E1420),
            tertiary = tertiary,
            onTertiary = Color.White,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = Color(0xFF0E1420),
            background = background,
            onBackground = Color(0xFF0D1422),
            surface = surface,
            onSurface = Color(0xFF0D1422),
            surfaceVariant = surfaceHigh,
            onSurfaceVariant = Color(0xFF3E4A61),
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = surfaceLow,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceHigh,
            surfaceContainerHighest = surfaceHighest,
            outline = primary.copy(alpha = 0.38f),
            outlineVariant = Color(0x2E1A2233)
        )
    }
}

@Composable
fun NovaVpnTheme(
    settings: AppSettings,
    content: @Composable () -> Unit
) {
    val isDark = when (settings.themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val baseContext = LocalContext.current
    val view = LocalView.current

    if (!view.isInEditMode) {
        SideEffect {
            val window = baseContext.findActivity()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }

    val dynamicActive = settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
    val liveWallpaper = rememberLiveWallpaperPalette(enabled = dynamicActive)

    val colorScheme = remember(dynamicActive, isDark, baseContext, liveWallpaper) {
        when {
            dynamicActive -> buildDynamicWallpaperColorScheme(isDark, baseContext, liveWallpaper)
            isDark -> NovaDarkColorScheme
            else -> NovaLightColorScheme
        }
    }

    val targetLocale = when (settings.language) {
        AppLanguage.FA -> Locale.forLanguageTag("fa")
        AppLanguage.EN -> Locale.ENGLISH
        AppLanguage.SYSTEM -> Locale.getDefault()
    }
    val isFa = targetLocale.language.startsWith("fa", ignoreCase = true)
    val direction = if (isFa) LayoutDirection.Rtl else LayoutDirection.Ltr

    val localizedContext = remember(baseContext, targetLocale) {
        val config = Configuration(baseContext.resources.configuration).apply {
            setLocale(targetLocale)
            setLayoutDirection(targetLocale)
        }
        LocaleContextWrapper(baseContext, baseContext.createConfigurationContext(config))
    }

    val isTv = remember(baseContext) { DevicePlatform.isTv(baseContext) }
    val effectiveGlassPrefs = remember(settings.glass, isTv) {
        if (isTv) {
            settings.glass.copy(
                reduceTransparency = true,
                motionHighlights = false,
                shrinkTabBar = false
            )
        } else {
            settings.glass
        }
    }
    val haptic = if (isTv) NoOpHapticFeedback else LocalHapticFeedback.current

    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        LocalAppLanguage provides settings.language,
        LocalDigitMode provides settings.digitMode,
        LocalLayoutDirection provides direction,
        LocalIsTv provides isTv,
        LocalHapticFeedback provides haptic
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = buildTypography(isFa = isFa, isTv = isTv),
            shapes = NovaShapes
        ) {
            GlassThemeProvider(
                isDark = isDark,
                glassPrefs = effectiveGlassPrefs,
                dynamicColor = dynamicActive,
                colorScheme = colorScheme,
                latin = !isFa,
                content = content
            )
        }
    }
}
