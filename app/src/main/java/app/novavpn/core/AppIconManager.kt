package app.novavpn.core

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import app.novavpn.domain.model.GlassTint
import com.example.R

@Immutable
data class AppIconPreset(
    val id: String,
    val aliasClassName: String,
    @StringRes val labelRes: Int,
    @DrawableRes val backgroundRes: Int,
    @DrawableRes val foregroundRes: Int,
    val startColor: Color,
    val endColor: Color,
    val accentDotColor: Color
)

/**
 * Manages launcher icon variants via `<activity-alias>` components in [AndroidManifest.xml].
 * Notifications, widgets, Quick Settings tiles, and deep links always target [com.example.MainActivity] directly.
 */
object AppIconManager {

    const val DEFAULT_ID = "default"

    val presets: List<AppIconPreset> = listOf(
        AppIconPreset(
            id = "default",
            aliasClassName = "com.example.MainActivityAliasDefault",
            labelRes = R.string.app_icon_default,
            backgroundRes = R.drawable.ic_launcher_background,
            foregroundRes = R.drawable.ic_launcher_foreground,
            startColor = Color(0xFF070E1C),
            endColor = Color(0xFF102240),
            accentDotColor = Color(0xFF00E5CC)
        ),
        AppIconPreset(
            id = "teal",
            aliasClassName = "com.example.MainActivityAliasTeal",
            labelRes = R.string.app_icon_teal,
            backgroundRes = R.drawable.ic_launcher_bg_teal,
            foregroundRes = R.drawable.ic_launcher_fg_teal,
            startColor = Color(0xFF06292B),
            endColor = Color(0xFF0F6B66),
            accentDotColor = Color(0xFF4FE0D4)
        ),
        AppIconPreset(
            id = "blue",
            aliasClassName = "com.example.MainActivityAliasBlue",
            labelRes = R.string.app_icon_blue,
            backgroundRes = R.drawable.ic_launcher_bg_blue,
            foregroundRes = R.drawable.ic_launcher_fg_blue,
            startColor = Color(0xFF071B3E),
            endColor = Color(0xFF0B4CA8),
            accentDotColor = Color(0xFF3B9CFF)
        ),
        AppIconPreset(
            id = "orange",
            aliasClassName = "com.example.MainActivityAliasOrange",
            labelRes = R.string.app_icon_orange,
            backgroundRes = R.drawable.ic_launcher_bg_orange,
            foregroundRes = R.drawable.ic_launcher_fg_orange,
            startColor = Color(0xFF2D1505),
            endColor = Color(0xFF9C4D06),
            accentDotColor = Color(0xFFFFA940)
        ),
        AppIconPreset(
            id = "green",
            aliasClassName = "com.example.MainActivityAliasGreen",
            labelRes = R.string.app_icon_green,
            backgroundRes = R.drawable.ic_launcher_bg_green,
            foregroundRes = R.drawable.ic_launcher_fg_green,
            startColor = Color(0xFF082617),
            endColor = Color(0xFF177041),
            accentDotColor = Color(0xFF34D86A)
        ),
        AppIconPreset(
            id = "violet",
            aliasClassName = "com.example.MainActivityAliasViolet",
            labelRes = R.string.app_icon_violet,
            backgroundRes = R.drawable.ic_launcher_bg_violet,
            foregroundRes = R.drawable.ic_launcher_fg_violet,
            startColor = Color(0xFF170D33),
            endColor = Color(0xFF48289E),
            accentDotColor = Color(0xFFC77DFF)
        ),
        AppIconPreset(
            id = "red",
            aliasClassName = "com.example.MainActivityAliasRed",
            labelRes = R.string.app_icon_red,
            backgroundRes = R.drawable.ic_launcher_bg_red,
            foregroundRes = R.drawable.ic_launcher_fg_red,
            startColor = Color(0xFF2E0812),
            endColor = Color(0xFF991B36),
            accentDotColor = Color(0xFFFF5C8D)
        ),
        AppIconPreset(
            id = "mono_light",
            aliasClassName = "com.example.MainActivityAliasMonoLight",
            labelRes = R.string.app_icon_mono_light,
            backgroundRes = R.drawable.ic_launcher_bg_mono_light,
            foregroundRes = R.drawable.ic_launcher_fg_mono_light,
            startColor = Color(0xFFE6EAF2),
            endColor = Color(0xFFFFFFFF),
            accentDotColor = Color(0xFFCBD5E1)
        ),
        AppIconPreset(
            id = "mono_dark",
            aliasClassName = "com.example.MainActivityAliasMonoDark",
            labelRes = R.string.app_icon_mono_dark,
            backgroundRes = R.drawable.ic_launcher_bg_mono_dark,
            foregroundRes = R.drawable.ic_launcher_fg_mono_dark,
            startColor = Color(0xFF0E1014),
            endColor = Color(0xFF252830),
            accentDotColor = Color(0xFF8E939E)
        )
    )

    fun normalizeId(iconId: String?): String =
        presets.firstOrNull { it.id == iconId }?.id ?: DEFAULT_ID

    fun presetFor(iconId: String?): AppIconPreset =
        presets.firstOrNull { it.id == iconId } ?: presets.first()

    fun closestIconForTint(tint: GlassTint): String = when (tint) {
        GlassTint.TEAL, GlassTint.CYAN, GlassTint.MINT -> "teal"
        GlassTint.VIOLET, GlassTint.INDIGO, GlassTint.PURPLE -> "violet"
        GlassTint.BLUE -> "blue"
        GlassTint.GREEN -> "green"
        GlassTint.ORANGE, GlassTint.BROWN -> "orange"
        GlassTint.RED, GlassTint.PINK -> "red"
        GlassTint.GRAPHITE -> "mono_dark"
    }

    fun applyIcon(context: Context, iconId: String): Result<String> = runCatching {
        val normalized = normalizeId(iconId)
        val pm = context.packageManager
        val pkg = context.packageName
        presets.forEach { preset ->
            val targetState = if (preset.id == normalized) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            val cn = ComponentName(pkg, preset.aliasClassName)
            val current = runCatching { pm.getComponentEnabledSetting(cn) }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            if (current != targetState) {
                pm.setComponentEnabledSetting(
                    cn,
                    targetState,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
        normalized
    }
}
