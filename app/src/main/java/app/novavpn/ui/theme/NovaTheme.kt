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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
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
import app.novavpn.core.NovaTrace
import app.novavpn.domain.model.AppLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.ui.glass.GlassThemeProvider
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.WallpaperCatalog
import app.novavpn.ui.glass.WallpaperPalette
import app.novavpn.ui.glass.WallpaperPaletteCache
import app.novavpn.ui.glass.WallpaperThemeOverride
import app.novavpn.ui.glass.computeGlassLook
import app.novavpn.ui.glass.computeWallpaperPalette
import app.novavpn.ui.glass.computeWallpaperThemeOverride
import app.novavpn.ui.glass.deriveAdaptiveContainerColor
import app.novavpn.ui.glass.loadWallpaperSamplePixels
import app.novavpn.ui.glass.selectOnAccentColor
import com.example.R
import java.util.Locale

private object NoOpHapticFeedback : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

val NovaTeal = Color(0xFF4FD1C5)
val NovaViolet = Color(0xFF7C5CFF)
val NovaNavyDeep = Color(0xFF000000)
val NovaSurfaceDark = Color(0xFF1C1C1E)
val NovaSurfaceVariantDark = Color(0xFF2C2C2E)
val NovaLightBg = Color(0xFFF2F2F7)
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
    onPrimary = Color(0xFF0A1E1E),
    primaryContainer = Color(0xFF1E4E4F),
    onPrimaryContainer = Color(0xFFBBEBEC),
    secondary = NovaViolet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF2D235C),
    onSecondaryContainer = Color(0xFFE3DCFF),
    tertiary = Color(0xFF5AC8FA),
    background = NovaNavyDeep,
    onBackground = Color(0xFFFFFFFF),
    surface = NovaSurfaceDark,
    onSurface = Color(0xFFFFFFFF),
    surfaceVariant = NovaSurfaceVariantDark,
    onSurfaceVariant = Color(0xFF98989F),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF141416),
    surfaceContainer = Color(0xFF1C1C1E),
    surfaceContainerHigh = Color(0xFF2C2C2E),
    surfaceContainerHighest = Color(0xFF3A3A3C),
    outline = Color(0xFF48484A),
    outlineVariant = Color(0xFF38383A),
    error = Color(0xFFFF453A),
    onError = Color.White
)

private val NovaLightColorScheme = lightColorScheme(
    primary = Color(0xFF1E4E4F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBBEBEC),
    onPrimaryContainer = Color(0xFF0C2425),
    secondary = Color(0xFF5856D6),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE8E6FF),
    onSecondaryContainer = Color(0xFF1A0E4D),
    tertiary = Color(0xFF0071E3),
    background = NovaLightBg,
    onBackground = Color(0xFF121616),
    surface = NovaLightSurface,
    onSurface = Color(0xFF121616),
    surfaceVariant = Color(0xFFE5E5EA),
    onSurfaceVariant = Color(0xFF6C6C70),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F7FA),
    surfaceContainer = Color(0xFFF2F2F7),
    surfaceContainerHigh = Color(0xFFEBEBF0),
    surfaceContainerHighest = Color(0xFFE5E5EA),
    outline = Color(0xFFAEAEB2),
    outlineVariant = Color(0xFFC6C6C8),
    error = Color(0xFFCC2E33),
    onError = Color.White
)

private val NovaShapes = Shapes(
    small = app.novavpn.ui.glass.mornyeSquircle(12.dp),
    medium = app.novavpn.ui.glass.mornyeSquircle(20.dp),
    large = app.novavpn.ui.glass.mornyeSquircle(24.dp),
    extraLarge = app.novavpn.ui.glass.mornyeSquircle(32.dp)
)

private fun buildTypography(isFa: Boolean, isTv: Boolean = false): Typography {
    val bodyFamily = if (isFa) VazirmatnFamily else PlusJakartaFamily
    val headingTrack = if (isFa) 0.sp else (-0.4).sp
    val titleTrack = if (isFa) 0.sp else (-0.2).sp
    if (isTv) {
        return Typography(
            displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = headingTrack),
            headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp, letterSpacing = headingTrack),
            headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = titleTrack),
            titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = titleTrack),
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
        displaySmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = headingTrack),
        headlineMedium = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 32.sp, letterSpacing = headingTrack),
        headlineSmall = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = titleTrack),
        titleLarge = TextStyle(fontFamily = bodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp, letterSpacing = titleTrack),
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

    val baseColorScheme = remember(dynamicActive, nativeDynamicScheme, isDark) {
        when {
            dynamicActive && nativeDynamicScheme != null -> nativeDynamicScheme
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

    val activeWallpaperId = remember(baseContext, effectiveGlassPrefs.wallpaperImage) {
        val rawId = effectiveGlassPrefs.wallpaperImage
        if (rawId.isNotBlank() && WallpaperCatalog.resolveFile(baseContext, rawId) != null) {
            rawId
        } else {
            ""
        }
    }

    var extractedPalette by remember(activeWallpaperId) {
        mutableStateOf<WallpaperPalette?>(null)
    }

    LaunchedEffect(activeWallpaperId) {
        if (activeWallpaperId.isBlank()) {
            extractedPalette = null
            return@LaunchedEffect
        }
        val resolved = withContext(Dispatchers.IO) {
            NovaTrace.section("Nova:WallpaperPalette") {
                WallpaperPaletteCache.getOrLoadPersisted(baseContext, activeWallpaperId)?.let { cached ->
                    return@section cached
                }
                val pixels = loadWallpaperSamplePixels(baseContext, activeWallpaperId)
                if (pixels != null) {
                    val palette = computeWallpaperPalette(pixels)
                    WallpaperPaletteCache.put(baseContext, activeWallpaperId, palette)
                    palette
                } else {
                    null
                }
            }
        }
        extractedPalette = resolved
    }

    val lowPowerOrWeak = remember(baseContext) {
        val pm = runCatching { baseContext.getSystemService(android.os.PowerManager::class.java) }.getOrNull()
        val am = runCatching { baseContext.getSystemService(android.app.ActivityManager::class.java) }.getOrNull()
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            pm?.isPowerSaveMode == true ||
            am?.isLowRamDevice == true
    }
    val powerAwareGlassPrefs = remember(effectiveGlassPrefs, lowPowerOrWeak) {
        if (lowPowerOrWeak && !effectiveGlassPrefs.reduceTransparency) {
            effectiveGlassPrefs.copy(reduceTransparency = true)
        } else {
            effectiveGlassPrefs
        }
    }
    val baseLook = remember(isDark, powerAwareGlassPrefs, dynamicActive, baseColorScheme, isFa) {
        computeGlassLook(
            isDark = isDark,
            glassPrefs = powerAwareGlassPrefs,
            dynamicColor = dynamicActive,
            colorScheme = baseColorScheme,
            latin = !isFa
        )
    }

    val rawWallpaperTheme: WallpaperThemeOverride? = remember(
        extractedPalette,
        isDark,
        baseLook,
        effectiveGlassPrefs.reduceTransparency,
        effectiveGlassPrefs.wallpaperSyncTheme
    ) {
        val palette = extractedPalette ?: return@remember null
        computeWallpaperThemeOverride(
            palette = palette,
            isDark = isDark,
            page = baseLook.page,
            cardSurface = baseLook.cardSurface,
            textPrimary = baseLook.textPrimary,
            textSecondary = baseLook.textSecondary,
            reduceTransparency = effectiveGlassPrefs.reduceTransparency,
            syncTheme = effectiveGlassPrefs.wallpaperSyncTheme
        )
    }

    val photoSyncOverriding = rawWallpaperTheme?.isActive == true &&
        effectiveGlassPrefs.wallpaperSyncTheme &&
        rawWallpaperTheme.accent.isSpecified

    val targetAccent = if (photoSyncOverriding) rawWallpaperTheme!!.accent else baseLook.accent
    val targetSecondary = if (photoSyncOverriding) {
        if (rawWallpaperTheme!!.secondary.isSpecified) rawWallpaperTheme.secondary else targetAccent
    } else {
        baseLook.secondaryAccent
    }

    val animatedAccent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 300),
        label = "wallpaper_accent"
    )
    val animatedSecondary by animateColorAsState(
        targetValue = targetSecondary,
        animationSpec = tween(durationMillis = 300),
        label = "wallpaper_secondary"
    )
    val animatedScrimColor by animateColorAsState(
        targetValue = rawWallpaperTheme?.scrim?.color ?: baseLook.page,
        animationSpec = tween(durationMillis = 300),
        label = "wallpaper_scrim_color"
    )
    val animatedScrimAlpha by animateFloatAsState(
        targetValue = rawWallpaperTheme?.scrim?.alpha ?: 0f,
        animationSpec = tween(durationMillis = 300),
        label = "wallpaper_scrim_alpha"
    )

    val animatedWallpaperTheme = rawWallpaperTheme?.let { override ->
        override.copy(
            accent = if (photoSyncOverriding) animatedAccent else Color.Unspecified,
            secondary = if (photoSyncOverriding) animatedSecondary else Color.Unspecified,
            onAccent = if (photoSyncOverriding) selectOnAccentColor(animatedAccent) else override.onAccent,
            onSecondary = if (photoSyncOverriding) selectOnAccentColor(animatedSecondary) else override.onSecondary,
            scrim = override.scrim.copy(
                color = animatedScrimColor,
                alpha = animatedScrimAlpha
            )
        )
    }

    val colorScheme = remember(
        baseColorScheme,
        photoSyncOverriding,
        animatedAccent,
        animatedSecondary,
        isDark
    ) {
        if (!photoSyncOverriding) {
            baseColorScheme
        } else {
            val primaryContainer = deriveAdaptiveContainerColor(baseColorScheme.surface, animatedAccent, isDark)
            val secondaryContainer = deriveAdaptiveContainerColor(baseColorScheme.surface, animatedSecondary, isDark)
            baseColorScheme.copy(
                primary = animatedAccent,
                onPrimary = selectOnAccentColor(animatedAccent),
                secondary = animatedSecondary,
                onSecondary = selectOnAccentColor(animatedSecondary),
                primaryContainer = primaryContainer,
                onPrimaryContainer = selectOnAccentColor(primaryContainer),
                secondaryContainer = secondaryContainer,
                onSecondaryContainer = selectOnAccentColor(secondaryContainer)
            )
        }
    }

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
                wallpaperTheme = animatedWallpaperTheme,
                content = content
            )
        }
    }
}
