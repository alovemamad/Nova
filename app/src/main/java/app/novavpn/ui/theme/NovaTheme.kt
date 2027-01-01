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
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.novavpn.core.DevicePlatform
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTheme
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.GlassThemeProvider
import app.novavpn.ui.glass.LocalIsTv
import com.example.R
import java.util.Locale

private object NoOpHapticFeedback : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

val NovaTeal = Color(0xFF4FD1C5)
val NovaViolet = Color(0xFF7C5CFF)
val NovaNavyDeep = NovaPalette.Dark.background
val NovaSurfaceDark = NovaPalette.Dark.card
val NovaSurfaceVariantDark = NovaPalette.Dark.sheet
val NovaLightBg = NovaPalette.Light.background
val NovaLightSurface = NovaPalette.Light.card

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
    primary = NovaPalette.Dark.accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1E4E4F),
    onPrimaryContainer = Color(0xFFBBEBEC),
    secondary = NovaPalette.Dark.secondaryAccent,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF2C2C2E),
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFF5AC8FA),
    background = NovaPalette.Dark.background,
    onBackground = NovaPalette.Dark.textPrimary,
    surface = NovaPalette.Dark.card,
    onSurface = NovaPalette.Dark.textPrimary,
    surfaceVariant = NovaPalette.Dark.sheet,
    onSurfaceVariant = NovaPalette.Dark.textSecondary,
    surfaceContainerLowest = NovaPalette.Amoled.background,
    surfaceContainerLow = NovaPalette.Dark.background,
    surfaceContainer = NovaPalette.Dark.card,
    surfaceContainerHigh = NovaPalette.Dark.sheet,
    surfaceContainerHighest = NovaPalette.Dark.elevated,
    outline = Color(0xFF48484A),
    outlineVariant = NovaPalette.Dark.divider,
    error = NovaPalette.Dark.red,
    onError = Color.White
)

private val NovaAmoledColorScheme = NovaDarkColorScheme.copy(
    background = NovaPalette.Amoled.background
)

private val NovaLightColorScheme = lightColorScheme(
    primary = NovaPalette.Light.accent,
    onPrimary = Color.White,
    primaryContainer = NovaPalette.Light.background,
    onPrimaryContainer = NovaPalette.Light.accent,
    secondary = NovaPalette.Light.secondaryAccent,
    onSecondary = Color.White,
    secondaryContainer = NovaPalette.Light.background,
    onSecondaryContainer = NovaPalette.Light.textPrimary,
    tertiary = NovaPalette.Light.blue,
    background = NovaPalette.Light.background,
    onBackground = NovaPalette.Light.textPrimary,
    surface = NovaPalette.Light.card,
    onSurface = NovaPalette.Light.textPrimary,
    surfaceVariant = NovaPalette.Light.elevated,
    onSurfaceVariant = NovaPalette.Light.textSecondary,
    surfaceContainerLowest = NovaPalette.Light.card,
    surfaceContainerLow = NovaPalette.Light.background,
    surfaceContainer = NovaPalette.Light.background,
    surfaceContainerHigh = NovaPalette.Light.elevated,
    surfaceContainerHighest = NovaPalette.Light.elevated,
    outline = Color(0xFFAEAEB2),
    outlineVariant = NovaPalette.Light.divider,
    error = NovaPalette.Light.red,
    onError = Color.White
)

private val NovaShapes = Shapes(
    small = app.novavpn.ui.glass.mornyeSquircle(NovaTokens.radiusControl),
    medium = app.novavpn.ui.glass.mornyeSquircle(NovaTokens.radiusCard),
    large = app.novavpn.ui.glass.mornyeSquircle(NovaTokens.radiusGroup),
    extraLarge = app.novavpn.ui.glass.mornyeSquircle(NovaTokens.radiusSheet)
)

private fun buildTypography(
    isFa: Boolean,
    isTv: Boolean = false,
    overrideFamily: FontFamily? = null
): Typography {
    val bodyFamily = overrideFamily ?: if (isFa) VazirmatnFamily else PlusJakartaFamily
    val headingTrack = if (isFa) 0.sp else (-0.3).sp
    val titleTrack = if (isFa) 0.sp else (-0.2).sp
    val bodyTrack = if (isFa) 0.sp else (-0.1).sp
    if (isTv) {
        return Typography(
            displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = headingTrack),
            headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = headingTrack),
            headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = titleTrack),
            titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = titleTrack),
            titleMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
            bodyLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 17.sp, lineHeight = 24.sp, letterSpacing = bodyTrack),
            bodyMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = bodyTrack),
            bodySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 19.sp),
            labelLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
            labelMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 19.sp),
            labelSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp)
        )
    }
    return Typography(
        displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = headingTrack),
        headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = headingTrack),
        headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = titleTrack),
        titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = titleTrack),
        titleMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = bodyTrack),
        bodyLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = bodyTrack),
        bodyMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = bodyTrack),
        bodySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp),
        labelLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 19.sp),
        labelMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 18.sp),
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

/**
 * Dynamic Material You system colors are only supported natively on Android 12 (API 31+).
 * Pre-Android 12 devices must always fall back cleanly to Nova's built-in palette.
 */
fun isDynamicColorActive(
    sdkInt: Int,
    toggleEnabled: Boolean,
    schemeAvailable: Boolean
): Boolean = sdkInt >= Build.VERSION_CODES.S && toggleEnabled && schemeAvailable

@Composable
private fun rememberLiveDynamicColorRevision(enabled: Boolean): Int {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    var revision by remember(enabled) { mutableStateOf(0) }

    DisposableEffect(context, enabled, lifecycleOwner) {
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return@DisposableEffect onDispose {}
        }
        revision++
        val wm = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
        val colorsListener = WallpaperManager.OnColorsChangedListener { _, _ ->
            revision++
        }
        runCatching {
            wm?.addOnColorsChangedListener(colorsListener, Handler(Looper.getMainLooper()))
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                revision++
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            runCatching { wm?.removeOnColorsChangedListener(colorsListener) }
        }
    }

    return revision
}

@Composable
fun NovaVpnTheme(
    settings: AppSettings,
    content: @Composable () -> Unit
) {
    val isDark = when (settings.themeMode) {
        AppThemeMode.DARK, AppThemeMode.AMOLED -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val baseContext = LocalContext.current
    val view = LocalView.current

    val isTv = remember(baseContext) { DevicePlatform.isTv(baseContext) }
    if (!view.isInEditMode) {
        SideEffect {
            val window = baseContext.findActivity()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
            if (settings.glass.hideStatusBar && !isTv) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.show(WindowInsetsCompat.Type.statusBars())
            }
        }
    }

    val dynamicRequested = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && settings.dynamicColor
    val dynamicRevision = rememberLiveDynamicColorRevision(enabled = dynamicRequested)

    val nativeDynamicScheme = remember(dynamicRequested, isDark, baseContext, dynamicRevision) {
        if (dynamicRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                if (isDark) dynamicDarkColorScheme(baseContext) else dynamicLightColorScheme(baseContext)
            }.getOrNull()
        } else {
            null
        }
    }
    val dynamicActive = isDynamicColorActive(
        sdkInt = Build.VERSION.SDK_INT,
        toggleEnabled = settings.dynamicColor,
        schemeAvailable = nativeDynamicScheme != null
    )

    val targetAccent = if (dynamicActive && nativeDynamicScheme != null) {
        nativeDynamicScheme.primary
    } else {
        NovaPalette.accentPair(settings.glass.tint, isDark).first
    }
    val animatedAccent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = NovaTokens.motionMediumMs),
        label = "mornye_accent"
    )

    val baseScheme = when {
        dynamicActive && nativeDynamicScheme != null -> nativeDynamicScheme.let {
            if (settings.themeMode == AppThemeMode.AMOLED) {
                it.copy(background = Color.Black, surface = NovaPalette.Amoled.card)
            } else {
                it.copy(
                    background = if (isDark) NovaPalette.Dark.background else NovaPalette.Light.background,
                    surface = if (isDark) NovaPalette.Dark.card else NovaPalette.Light.card
                )
            }
        }
        settings.themeMode == AppThemeMode.AMOLED -> NovaAmoledColorScheme
        isDark -> NovaDarkColorScheme
        else -> NovaLightColorScheme
    }
    val colorScheme = remember(baseScheme, animatedAccent, dynamicActive) {
        if (dynamicActive) {
            baseScheme
        } else {
            baseScheme.copy(
                primary = animatedAccent,
                secondary = animatedAccent,
                onPrimary = if (animatedAccent.luminance() < 0.35f) Color.White else Color.Black
            )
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

    val customFontFamily = remember(settings.glass.customFontPath) {
        CustomFontManager.loadFontFamily(settings.glass.customFontPath)
    }
    val overrideFontFamily: FontFamily? = when {
        customFontFamily != null -> customFontFamily
        settings.glass.useSystemFont -> FontFamily.Default
        else -> null
    }
    val baseDensity = LocalDensity.current
    val interfaceScale = if (isTv) 1.0f else settings.glass.interfaceScale.coerceIn(0.8f, 1.3f)
    val scaledDensity = remember(baseDensity, interfaceScale) {
        Density(
            density = baseDensity.density * interfaceScale,
            fontScale = baseDensity.fontScale
        )
    }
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
        LocalDensity provides scaledDensity,
        LocalAppLanguage provides settings.language,
        LocalDigitMode provides settings.digitMode,
        LocalLayoutDirection provides direction,
        LocalIsTv provides isTv,
        LocalHapticFeedback provides haptic
    ) {
        NovaTheme(
            themeMode = settings.themeMode,
            tint = settings.glass.tint,
            customAccent = if (dynamicActive && nativeDynamicScheme != null) nativeDynamicScheme.primary else null,
            customSecondaryAccent = if (dynamicActive && nativeDynamicScheme != null) nativeDynamicScheme.tertiary else null
        ) {
            MaterialTheme(
                colorScheme = colorScheme,
                typography = buildTypography(isFa = isFa, isTv = isTv, overrideFamily = overrideFontFamily),
                shapes = NovaShapes
            ) {
                GlassThemeProvider(
                    isDark = isDark,
                    glassPrefs = effectiveGlassPrefs,
                    dynamicColor = dynamicActive,
                    colorScheme = colorScheme,
                    latin = !isFa,
                    wallpaperTheme = null,
                    themeMode = settings.themeMode,
                    content = content
                )
            }
        }
    }
}
