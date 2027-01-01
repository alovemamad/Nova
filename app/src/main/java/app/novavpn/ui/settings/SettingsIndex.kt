// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import androidx.annotation.StringRes
import com.example.R

/**
 * Top-level Settings categories arranged into 3 grouped cards:
 * - Group 0: CONNECTION | NETWORK | FIREFOX
 * - Group 1: APPEARANCE | PRIVACY
 * - Group 2: UPDATES | ABOUT
 */
enum class SettingsCategory(
    val id: String,
    @StringRes val titleRes: Int,
    val groupIndex: Int,
    val isExternalScreen: Boolean = false
) {
    CONNECTION("connection", R.string.settings_cat_connection, groupIndex = 0),
    NETWORK("network", R.string.settings_cat_network_sharing, groupIndex = 0),
    FIREFOX("firefox", R.string.fx_vpn_title, groupIndex = 0, isExternalScreen = true),
    APPEARANCE("appearance", R.string.settings_cat_appearance, groupIndex = 1),
    PRIVACY("privacy", R.string.settings_cat_privacy, groupIndex = 1),
    UPDATES("updates", R.string.settings_cat_updates, groupIndex = 2),
    ABOUT("about", R.string.settings_cat_about, groupIndex = 2);

    companion object {
        fun fromId(id: String?): SettingsCategory? =
            if (id == null) null else entries.firstOrNull { it.id == id }

        val grouped: List<List<SettingsCategory>> by lazy {
            listOf(
                entries.filter { it.groupIndex == 0 },
                entries.filter { it.groupIndex == 1 },
                entries.filter { it.groupIndex == 2 }
            )
        }
    }
}

/**
 * Search index entry mapping every setting row to its category and optional collapsible parent group.
 */
data class SettingsIndexEntry(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int? = null,
    val category: SettingsCategory,
    val parentGroupId: String? = null,
    val extraKeywords: String = ""
)

object SettingsRowIds {
    // Connection (core)
    const val CONN_OPERATION_MODE = "conn_operation_mode"
    const val CONN_TUN_ENGINE = "conn_tun_engine"
    const val CONN_PAUSE_AUTO_STOP = "conn_pause_auto_stop"
    const val CONN_AUTO_CONNECT = "conn_auto_connect"
    const val CONN_PERM_NOTIFICATIONS = "conn_perm_notifications"
    const val CONN_PERM_VPN = "conn_perm_vpn"
    const val CONN_PERM_BATTERY = "conn_perm_battery"
    const val CONN_PERM_USAGE_ACCESS = "conn_perm_usage_access"

    // Connection (progressive disclosure -> Advanced)
    const val CONN_AUTO_HEAL = "conn_auto_heal"
    const val CONN_AUTO_SELECT = "conn_auto_select"
    const val CONN_PREFER_LAST_GOOD = "conn_prefer_last_good"
    const val CONN_FRESH_AFTER_DROP = "conn_fresh_after_drop"
    const val CONN_LOCAL_PORTS = "conn_local_ports"
    const val CONN_SNI_FALLBACK = "conn_sni_fallback"
    const val CONN_RESET_LEARNED = "conn_reset_learned"

    // Network & Sharing
    const val NET_OPERATOR = "net_operator"
    const val NET_OPERATOR_KEY = "net_operator_key"
    const val NET_EXIT_INFO = "net_exit_info"
    const val NET_ACTIVE_MTU = "net_active_mtu"
    const val NET_PROFILE_SUMMARY = "net_profile_summary"
    const val NET_DIAGNOSE = "net_diagnose"
    const val NET_SPLIT_TUNNEL = "net_split_tunnel"
    const val NET_GEO_RESOURCES = "net_geo_resources"
    const val NET_EXTENSIONS = "net_extensions"
    const val NET_LAN_SHARE = "net_lan_share"
    const val NET_ADVANCED_MODE = "net_advanced_mode"
    const val NET_H3_OPENER = "net_h3_opener"

    // Firefox VPN (top-level external entry)
    const val FIREFOX_VPN = "firefox_vpn_entry"

    // Appearance
    const val APP_DYNAMIC_COLOR = "app_dynamic_color"
    const val APP_ACCENT_TINT = "app_accent_tint"
    const val APP_GLASS_CLARITY = "app_glass_clarity"
    const val APP_FULL_LIQUID_GLASS = "app_full_liquid_glass"
    const val APP_GLASS_OUTLINES = "app_glass_outlines"
    const val APP_ICON = "app_icon"
    const val APP_ICON_MATCH_COLOR = "app_icon_match_color"
    const val APP_THEME = "app_theme"
    const val APP_USE_SYSTEM_FONT = "app_use_system_font"
    const val APP_HERO_ANIMATIONS = "app_hero_animations"
    const val APP_ANIMATION_SPEED = "app_animation_speed"
    const val APP_PERFORMANCE_MODE = "app_performance_mode"
    const val APP_CUSTOM_FONT = "app_custom_font"
    const val APP_ALWAYS_BLUR = "app_always_blur"
    const val APP_LANGUAGE = "app_language"
    const val APP_INTERFACE_SIZE = "app_interface_size"
    const val APP_HIDE_STATUS_BAR = "app_hide_status_bar"
    const val APP_SHRINK_TAB_BAR = "app_shrink_tab_bar"
    const val APP_CONNECT_CONTROL = "app_connect_control"
    const val APP_HOME_SPEED = "app_home_speed"
    const val APP_HOME_TIMER = "app_home_timer"
    const val APP_HOME_CARD = "app_home_card"

    // Privacy
    const val PRIV_KEEP_TUN = "priv_keep_tun"
    const val PRIV_ALWAYS_ON = "priv_always_on"
    const val PRIV_BACKUP_RESTORE = "priv_backup_restore"
    const val PRIV_DEBUG_CONNECTIONS = "priv_debug_connections"
    const val PRIV_VIEW_LOGS = "priv_view_logs"

    // Updates
    const val UPD_CHECK = "upd_check"

    // About
    const val ABOUT_VERSION = "about_version"
    const val ABOUT_ABI = "about_abi"
    const val ABOUT_ENGINES = "about_engines"
    const val ABOUT_GITHUB = "about_github"
    const val ABOUT_TELEGRAM = "about_telegram"

    // Collapsible parent groups
    const val GROUP_CONN_ADVANCED = "group_conn_advanced"
    const val GROUP_APP_ADVANCED_EFFECTS = "group_app_advanced_effects"
}

/**
 * Normalizes Persian/Arabic/Latin text for forgiving settings search:
 * folds ي->ی, ك->ک, ة->ه, ؤ->و, أ/إ/آ->ا, removes harakat/diacritics, tatweel, and ZWNJ.
 */
fun normalizeSettingsSearchText(raw: String): String {
    if (raw.isBlank()) return ""
    val sb = StringBuilder(raw.length)
    var lastWasSpace = true
    for (ch in raw.lowercase()) {
        val code = ch.code
        // Strip Arabic combining diacritics / harakat / superscript alef / Quranic annotation marks
        if (code in 0x064B..0x065F || code == 0x0670 || code in 0x06D6..0x06ED || code == 0x0640) {
            continue
        }
        // Treat ZWNJ and various spaces/punctuation separators softly
        val mapped = when (ch) {
            '\u064A', '\u0649', '\u06D2' -> '\u06CC' // ي, ى, ے -> ی
            '\u0643' -> '\u06A9' // ك -> ک
            '\u0629' -> '\u0647' // ة -> ه
            '\u0624' -> '\u0648' // ؤ -> و
            '\u0622', '\u0623', '\u0625', '\u0671' -> '\u0627' // آ, أ, إ, ٱ -> ا
            '\u200C', '\u200D', '\u200E', '\u200F' -> ' ' // ZWNJ / ZWJ / dir marks -> space
            else -> ch
        }
        if (mapped.isWhitespace()) {
            if (!lastWasSpace) {
                sb.append(' ')
                lastWasSpace = true
            }
        } else {
            sb.append(mapped)
            lastWasSpace = false
        }
    }
    return sb.toString().trim()
}

object SettingsSearchIndex {
    val entries: List<SettingsIndexEntry> = listOf(
        // Connection (core)
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_OPERATION_MODE,
            titleRes = R.string.settings_operation_mode,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "vpn proxy mode تونل پروکسی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_TUN_ENGINE,
            titleRes = R.string.settings_tun_engine,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "singbox hev tun motor موتور"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PAUSE_AUTO_STOP,
            titleRes = R.string.settings_pause_auto_stop,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "pause stop timer توقف مکث"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_AUTO_CONNECT,
            titleRes = R.string.settings_auto_connect,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "boot wifi cellular trigger خودکار"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PERM_NOTIFICATIONS,
            titleRes = R.string.onb_notif_perm,
            descRes = R.string.first_run_notif_reason,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "notification permission اعلان مجوز"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PERM_VPN,
            titleRes = R.string.onb_vpn_perm,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "vpn permission مجوز"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PERM_BATTERY,
            titleRes = R.string.settings_battery_opt,
            descRes = R.string.battery_xiaomi_manual_steps,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "battery miui xiaomi hyperos autostart باتری شیائومی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PERM_USAGE_ACCESS,
            titleRes = R.string.perms_usage_access_title,
            descRes = R.string.perms_usage_access_missing,
            category = SettingsCategory.CONNECTION,
            extraKeywords = "usage access app launch"
        ),

        // Connection (Advanced - collapsed by default)
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_AUTO_HEAL,
            titleRes = R.string.settings_auto_heal,
            descRes = R.string.settings_auto_heal_desc,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "heal sensitivity ترمیم خودکار"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_AUTO_SELECT,
            titleRes = R.string.settings_auto_select_title,
            descRes = R.string.settings_auto_select_desc,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "smart sweep margin country exclude انتخاب هوشمند"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_PREFER_LAST_GOOD,
            titleRes = R.string.settings_prefer_last,
            descRes = R.string.settings_prefer_last_desc,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "gateway last good"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_FRESH_AFTER_DROP,
            titleRes = R.string.settings_fresh_after_drop,
            descRes = R.string.settings_fresh_after_drop_desc,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "drop scan reconnect"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_LOCAL_PORTS,
            titleRes = R.string.settings_local_ports,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "socks http port 10808 10809 پورت"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_SNI_FALLBACK,
            titleRes = R.string.settings_sni_fallback_list,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "sni fallback list دامنه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.CONN_RESET_LEARNED,
            titleRes = R.string.settings_reset_learned,
            descRes = R.string.settings_reset_learned_desc,
            category = SettingsCategory.CONNECTION,
            parentGroupId = SettingsRowIds.GROUP_CONN_ADVANCED,
            extraKeywords = "reset cache learned بازنشانی"
        ),

        // Network & Sharing
        SettingsIndexEntry(
            id = SettingsRowIds.NET_OPERATOR,
            titleRes = R.string.settings_net_detected_operator,
            category = SettingsCategory.NETWORK,
            extraKeywords = "operator carrier mci irancell اپراتور"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_OPERATOR_KEY,
            titleRes = R.string.settings_net_operator_key,
            category = SettingsCategory.NETWORK
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_EXIT_INFO,
            titleRes = R.string.settings_net_exit_info,
            category = SettingsCategory.NETWORK,
            extraKeywords = "ip country exit خروجی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_ACTIVE_MTU,
            titleRes = R.string.settings_net_active_mtu,
            category = SettingsCategory.NETWORK,
            extraKeywords = "mtu packet"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_PROFILE_SUMMARY,
            titleRes = R.string.settings_net_profile_summary,
            category = SettingsCategory.NETWORK,
            extraKeywords = "quic doh udp ipv6"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_DIAGNOSE,
            titleRes = R.string.settings_net_run_diagnose,
            category = SettingsCategory.NETWORK,
            extraKeywords = "diagnose unified عیب یابی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_SPLIT_TUNNEL,
            titleRes = R.string.settings_split_tunnel,
            category = SettingsCategory.NETWORK,
            extraKeywords = "split apps bypass تفکیک برنامه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_GEO_RESOURCES,
            titleRes = R.string.settings_geo_resources,
            descRes = R.string.settings_geo_resources_desc,
            category = SettingsCategory.NETWORK,
            extraKeywords = "geoip geosite iran dat"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_EXTENSIONS,
            titleRes = R.string.settings_extensions,
            descRes = R.string.settings_extensions_desc,
            category = SettingsCategory.NETWORK,
            extraKeywords = "plugin extensions افزونه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_LAN_SHARE,
            titleRes = R.string.settings_lan_share,
            descRes = R.string.settings_lan_share_desc,
            category = SettingsCategory.NETWORK,
            extraKeywords = "lan hotspot share wifi اشتراک شبکه محلی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_ADVANCED_MODE,
            titleRes = R.string.settings_advanced_mode,
            descRes = R.string.settings_advanced_mode_desc,
            category = SettingsCategory.NETWORK,
            extraKeywords = "advanced technical args"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.NET_H3_OPENER,
            titleRes = R.string.settings_h3_opener_title,
            descRes = R.string.settings_h3_opener_desc,
            category = SettingsCategory.NETWORK,
            extraKeywords = "h3 opener stun quic"
        ),

        // Firefox VPN (external top-level destination)
        SettingsIndexEntry(
            id = SettingsRowIds.FIREFOX_VPN,
            titleRes = R.string.fx_vpn_title,
            descRes = R.string.fx_shortcut_desc,
            category = SettingsCategory.FIREFOX,
            extraKeywords = "mozilla firefox فایرفاکس"
        ),

        // Appearance (Mornye R27)
        SettingsIndexEntry(
            id = SettingsRowIds.APP_DYNAMIC_COLOR,
            titleRes = R.string.settings_dynamic_color,
            descRes = R.string.settings_dynamic_color_active,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "material you dynamic رنگ پویا"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_ACCENT_TINT,
            titleRes = R.string.settings_accent_tint,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "accent color tint رنگ"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_GLASS_CLARITY,
            titleRes = R.string.settings_glass_clarity,
            descRes = R.string.settings_glass_clarity_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "clarity tinted clear blur opacity glass شفافیت مات شیشه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_FULL_LIQUID_GLASS,
            titleRes = R.string.settings_full_liquid_glass,
            descRes = R.string.settings_full_liquid_glass_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "liquid glass refraction lens انکسار لنز شیشه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_GLASS_OUTLINES,
            titleRes = R.string.settings_glass_outlines,
            descRes = R.string.settings_glass_outlines_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "glass outlines rim border حاشیه خط دور شیشه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_ICON,
            titleRes = R.string.settings_group_app_icon,
            descRes = R.string.settings_app_icon_note,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "app icon launcher teal violet blue آیکون برنامه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_ICON_MATCH_COLOR,
            titleRes = R.string.settings_app_icon_match_color,
            descRes = R.string.settings_app_icon_match_color_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "match app color icon هماهنگ آیکون"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_THEME,
            titleRes = R.string.settings_theme,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "dark light amoled system تم تیره روشن"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_USE_SYSTEM_FONT,
            titleRes = R.string.settings_use_system_font,
            descRes = R.string.settings_use_system_font_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "system font typeface فونت سیستم"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_HERO_ANIMATIONS,
            titleRes = R.string.settings_hero_animations,
            descRes = R.string.settings_hero_animations_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "hero animations transition انیمیشن جابجایی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_ANIMATION_SPEED,
            titleRes = R.string.settings_animation_speed,
            descRes = R.string.settings_animation_speed_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "animation speed slower faster سرعت انیمیشن"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_PERFORMANCE_MODE,
            titleRes = R.string.settings_performance_mode,
            descRes = R.string.settings_performance_mode_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "performance refresh rate fps کارایی نرخ نوسازی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_CUSTOM_FONT,
            titleRes = R.string.settings_custom_font,
            descRes = R.string.settings_custom_font_import,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "custom font ttf otf فونت سفارشی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_ALWAYS_BLUR,
            titleRes = R.string.settings_always_blur,
            descRes = R.string.settings_always_blur_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "always blur effect تار شیشه همیشه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_LANGUAGE,
            titleRes = R.string.settings_language,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "english persian farsi زبان فارسی"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_INTERFACE_SIZE,
            titleRes = R.string.settings_interface_size,
            descRes = R.string.settings_interface_size_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "interface size scale smaller larger اندازه رابط کاربری"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_HIDE_STATUS_BAR,
            titleRes = R.string.settings_hide_status_bar,
            descRes = R.string.settings_hide_status_bar_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "hide status bar fullscreen مخفی نوار وضعیت"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_SHRINK_TAB_BAR,
            titleRes = R.string.settings_shrink_tab_bar,
            descRes = R.string.settings_shrink_tab_bar_desc,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "shrink tab bar scroll کوچک شدن نوار تب"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_CONNECT_CONTROL,
            titleRes = R.string.settings_connect_control,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "orb button switch slider دکمه اتصال"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_HOME_SPEED,
            titleRes = R.string.settings_home_speed,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "speed home سرعت"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_HOME_TIMER,
            titleRes = R.string.settings_home_timer,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "timer home تایمر"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.APP_HOME_CARD,
            titleRes = R.string.settings_home_card,
            category = SettingsCategory.APPEARANCE,
            extraKeywords = "card home route کارت"
        ),

        // Privacy
        SettingsIndexEntry(
            id = SettingsRowIds.PRIV_KEEP_TUN,
            titleRes = R.string.settings_keep_tun_reconnect,
            descRes = R.string.settings_keep_tun_reconnect_desc,
            category = SettingsCategory.PRIVACY,
            extraKeywords = "leak tun reconnect نشت"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.PRIV_ALWAYS_ON,
            titleRes = R.string.settings_always_on,
            descRes = R.string.settings_always_on_desc,
            category = SettingsCategory.PRIVACY,
            extraKeywords = "kill switch always on کلید قطع"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.PRIV_BACKUP_RESTORE,
            titleRes = R.string.settings_backup_restore,
            descRes = R.string.settings_backup_desc,
            category = SettingsCategory.PRIVACY,
            extraKeywords = "export import json پشتیبان"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.PRIV_DEBUG_CONNECTIONS,
            titleRes = R.string.settings_debug_connections,
            descRes = R.string.settings_debug_connections_desc,
            category = SettingsCategory.PRIVACY,
            extraKeywords = "debug verbose دیباگ"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.PRIV_VIEW_LOGS,
            titleRes = R.string.settings_view_logs,
            category = SettingsCategory.PRIVACY,
            extraKeywords = "logs export share لاگ"
        ),

        // Updates
        SettingsIndexEntry(
            id = SettingsRowIds.UPD_CHECK,
            titleRes = R.string.updates_check_now,
            descRes = R.string.updates_repo_sub,
            category = SettingsCategory.UPDATES,
            extraKeywords = "update release github apk بروزرسانی آپدیت"
        ),

        // About
        SettingsIndexEntry(
            id = SettingsRowIds.ABOUT_VERSION,
            titleRes = R.string.about_version,
            category = SettingsCategory.ABOUT,
            extraKeywords = "version build نسخه"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.ABOUT_ABI,
            titleRes = R.string.about_abi,
            category = SettingsCategory.ABOUT,
            extraKeywords = "abi arm64 cpu معماری"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.ABOUT_ENGINES,
            titleRes = R.string.about_engines,
            descRes = R.string.about_engines_list,
            category = SettingsCategory.ABOUT,
            extraKeywords = "aether singbox hev fxcore هسته"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.ABOUT_GITHUB,
            titleRes = R.string.about_github,
            descRes = R.string.about_github_url,
            category = SettingsCategory.ABOUT,
            extraKeywords = "github source repo گیت هاب"
        ),
        SettingsIndexEntry(
            id = SettingsRowIds.ABOUT_TELEGRAM,
            titleRes = R.string.about_telegram_support,
            category = SettingsCategory.ABOUT,
            extraKeywords = "telegram support تلگرام پشتیبانی"
        )
    )

    fun hasUniqueIds(items: List<SettingsIndexEntry> = entries): Boolean =
        items.map { it.id }.toSet().size == items.size

    fun findDuplicateIds(items: List<SettingsIndexEntry> = entries): Set<String> {
        val seen = mutableSetOf<String>()
        val dupes = mutableSetOf<String>()
        for (item in items) {
            if (!seen.add(item.id)) dupes.add(item.id)
        }
        return dupes
    }

    fun filter(
        query: String,
        titleProvider: (Int) -> String,
        descProvider: (Int) -> String,
        categoryTitleProvider: (Int) -> String = { "" },
        items: List<SettingsIndexEntry> = entries
    ): List<SettingsIndexEntry> {
        val normQuery = normalizeSettingsSearchText(query)
        if (normQuery.isEmpty()) return emptyList()
        val tokens = normQuery.split(' ').filter { it.isNotEmpty() }
        return items.filter { entry ->
            val haystack = normalizeSettingsSearchText(
                buildString {
                    append(titleProvider(entry.titleRes))
                    entry.descRes?.let {
                        append(' ')
                        append(descProvider(it))
                    }
                    append(' ')
                    append(categoryTitleProvider(entry.category.titleRes))
                    if (entry.extraKeywords.isNotBlank()) {
                        append(' ')
                        append(entry.extraKeywords)
                    }
                }
            )
            tokens.all { token -> haystack.contains(token) }
        }
    }
}
