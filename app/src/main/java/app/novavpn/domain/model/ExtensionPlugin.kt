package app.novavpn.domain.model

import androidx.annotation.StringRes
import com.example.R

enum class ExtensionCoreCompat {
    SING_BOX,
    HEV_AETHER,
    UNIVERSAL
}

enum class ExtensionCategory {
    IRAN_ROUTING,
    AD_BLOCK,
    SECURITY,
    UTILITY
}

data class ExtensionPlugin(
    val id: String,
    val repoOwner: String,
    val repoName: String,
    val fileName: String,
    val downloadUrl: String,
    val compat: ExtensionCoreCompat,
    val category: ExtensionCategory,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int,
    val tagsSummary: String
)

object ExtensionCatalog {

    val plugins: List<ExtensionPlugin> = listOf(
        // --- sing-box Native Rule-Sets (.srs) — Chocolate4U/Iran-sing-box-rules ---
        ExtensionPlugin(
            id = "c4u_srs_geosite_ir",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-ir.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_srs_geosite_ir_title,
            descRes = R.string.ext_c4u_srs_geosite_ir_desc,
            tagsSummary = ".srs · ir · direct"
        ),
        ExtensionPlugin(
            id = "c4u_srs_geoip_ir",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geoip-ir.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geoip-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_srs_geoip_ir_title,
            descRes = R.string.ext_c4u_srs_geoip_ir_desc,
            tagsSummary = ".srs · geoip:ir · direct"
        ),
        ExtensionPlugin(
            id = "c4u_srs_category_ir",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-category-ir.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-category-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_srs_category_ir_title,
            descRes = R.string.ext_c4u_srs_category_ir_desc,
            tagsSummary = ".srs · category-ir · direct"
        ),
        ExtensionPlugin(
            id = "c4u_srs_ads_all",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-category-ads-all.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-category-ads-all.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.AD_BLOCK,
            titleRes = R.string.ext_c4u_srs_ads_all_title,
            descRes = R.string.ext_c4u_srs_ads_all_desc,
            tagsSummary = ".srs · category-ads-all · block"
        ),
        ExtensionPlugin(
            id = "c4u_srs_ads_ir",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-category-ads-ir.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-category-ads-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.AD_BLOCK,
            titleRes = R.string.ext_c4u_srs_ads_ir_title,
            descRes = R.string.ext_c4u_srs_ads_ir_desc,
            tagsSummary = ".srs · ads-ir · block"
        ),
        ExtensionPlugin(
            id = "c4u_srs_malware",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-malware.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-malware.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_srs_malware_title,
            descRes = R.string.ext_c4u_srs_malware_desc,
            tagsSummary = ".srs · malware · block"
        ),
        ExtensionPlugin(
            id = "c4u_srs_phishing",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-phishing.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-phishing.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_srs_phishing_title,
            descRes = R.string.ext_c4u_srs_phishing_desc,
            tagsSummary = ".srs · phishing · block"
        ),
        ExtensionPlugin(
            id = "c4u_srs_cryptominers",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-cryptominers.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-cryptominers.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_srs_cryptominers_title,
            descRes = R.string.ext_c4u_srs_cryptominers_desc,
            tagsSummary = ".srs · cryptominers · block"
        ),
        ExtensionPlugin(
            id = "c4u_srs_social",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-social.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-social.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.UTILITY,
            titleRes = R.string.ext_c4u_srs_social_title,
            descRes = R.string.ext_c4u_srs_social_desc,
            tagsSummary = ".srs · social"
        ),
        ExtensionPlugin(
            id = "c4u_srs_sanctioned",
            repoOwner = "Chocolate4U",
            repoName = "Iran-sing-box-rules",
            fileName = "geosite-sanctioned.srs",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-sanctioned.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.UTILITY,
            titleRes = R.string.ext_c4u_srs_sanctioned_title,
            descRes = R.string.ext_c4u_srs_sanctioned_desc,
            tagsSummary = ".srs · sanctioned"
        ),

        // --- bootmortis/sing-geosite (.srs) ---
        ExtensionPlugin(
            id = "bm_srs_other",
            repoOwner = "bootmortis",
            repoName = "sing-geosite",
            fileName = "geosite-other.srs",
            downloadUrl = "https://github.com/bootmortis/sing-geosite/releases/latest/download/geosite-other.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_srs_other_title,
            descRes = R.string.ext_bm_srs_other_desc,
            tagsSummary = ".srs · other · direct"
        ),
        ExtensionPlugin(
            id = "bm_srs_ads",
            repoOwner = "bootmortis",
            repoName = "sing-geosite",
            fileName = "geosite-ads.srs",
            downloadUrl = "https://github.com/bootmortis/sing-geosite/releases/latest/download/geosite-ads.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.AD_BLOCK,
            titleRes = R.string.ext_bm_srs_ads_title,
            descRes = R.string.ext_bm_srs_ads_desc,
            tagsSummary = ".srs · ads · block"
        ),
        ExtensionPlugin(
            id = "bm_srs_ir",
            repoOwner = "bootmortis",
            repoName = "sing-geosite",
            fileName = "geosite-ir.srs",
            downloadUrl = "https://github.com/bootmortis/sing-geosite/releases/latest/download/geosite-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_srs_ir_title,
            descRes = R.string.ext_bm_srs_ir_desc,
            tagsSummary = ".srs · ir · direct"
        ),

        // --- Chocolate4U/Iran-v2ray-rules (.dat & .txt) ---
        ExtensionPlugin(
            id = "c4u_dat_geosite",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "geosite.dat",
            downloadUrl = "https://github.com/Chocolate4U/Iran-v2ray-rules/releases/latest/download/geosite.dat",
            compat = ExtensionCoreCompat.UNIVERSAL,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_dat_geosite_title,
            descRes = R.string.ext_c4u_dat_geosite_desc,
            tagsSummary = ".dat · ir · category-ads-all · proxy"
        ),
        ExtensionPlugin(
            id = "c4u_dat_geoip",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "geoip.dat",
            downloadUrl = "https://github.com/Chocolate4U/Iran-v2ray-rules/releases/latest/download/geoip.dat",
            compat = ExtensionCoreCompat.UNIVERSAL,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_dat_geoip_title,
            descRes = R.string.ext_c4u_dat_geoip_desc,
            tagsSummary = ".dat · geoip:ir · geoip:private"
        ),
        ExtensionPlugin(
            id = "c4u_dat_geosite_lite",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "geosite-lite.dat",
            downloadUrl = "https://github.com/Chocolate4U/Iran-v2ray-rules/releases/latest/download/geosite-lite.dat",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_dat_geosite_lite_title,
            descRes = R.string.ext_c4u_dat_geosite_lite_desc,
            tagsSummary = ".dat · lite · fast"
        ),
        ExtensionPlugin(
            id = "c4u_dat_geoip_lite",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "geoip-lite.dat",
            downloadUrl = "https://github.com/Chocolate4U/Iran-v2ray-rules/releases/latest/download/geoip-lite.dat",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_dat_geoip_lite_title,
            descRes = R.string.ext_c4u_dat_geoip_lite_desc,
            tagsSummary = ".dat · geoip-lite"
        ),
        ExtensionPlugin(
            id = "c4u_dat_security",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "security.dat",
            downloadUrl = "https://github.com/Chocolate4U/Iran-v2ray-rules/releases/latest/download/security.dat",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_dat_security_title,
            descRes = R.string.ext_c4u_dat_security_desc,
            tagsSummary = ".dat · malware · phishing"
        ),
        ExtensionPlugin(
            id = "c4u_txt_ir",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "ir.txt",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-v2ray-rules/release/ir.txt",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_c4u_txt_ir_title,
            descRes = R.string.ext_c4u_txt_ir_desc,
            tagsSummary = ".txt · ir · plain list"
        ),
        ExtensionPlugin(
            id = "c4u_txt_ads",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "category-ads-all.txt",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-v2ray-rules/release/category-ads-all.txt",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.AD_BLOCK,
            titleRes = R.string.ext_c4u_txt_ads_title,
            descRes = R.string.ext_c4u_txt_ads_desc,
            tagsSummary = ".txt · ads · plain list"
        ),
        ExtensionPlugin(
            id = "c4u_txt_malware",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "malware.txt",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-v2ray-rules/release/malware.txt",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_txt_malware_title,
            descRes = R.string.ext_c4u_txt_malware_desc,
            tagsSummary = ".txt · malware · plain list"
        ),

        // --- bootmortis/iran-hosted-domains (.dat / .txt / .yaml / .acl) ---
        ExtensionPlugin(
            id = "bm_dat_iran",
            repoOwner = "bootmortis",
            repoName = "iran-hosted-domains",
            fileName = "iran.dat",
            downloadUrl = "https://github.com/bootmortis/iran-hosted-domains/releases/latest/download/iran.dat",
            compat = ExtensionCoreCompat.UNIVERSAL,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_dat_iran_title,
            descRes = R.string.ext_bm_dat_iran_desc,
            tagsSummary = ".dat · ir · other · ads · proxy"
        ),
        ExtensionPlugin(
            id = "bm_txt_domains",
            repoOwner = "bootmortis",
            repoName = "iran-hosted-domains",
            fileName = "domains.txt",
            downloadUrl = "https://github.com/bootmortis/iran-hosted-domains/releases/latest/download/domains.txt",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_txt_domains_title,
            descRes = R.string.ext_bm_txt_domains_desc,
            tagsSummary = ".txt · domains · plain list"
        ),
        ExtensionPlugin(
            id = "bm_yaml_clash_other",
            repoOwner = "bootmortis",
            repoName = "iran-hosted-domains",
            fileName = "clash_rules_other.yaml",
            downloadUrl = "https://github.com/bootmortis/iran-hosted-domains/releases/latest/download/clash_rules_other.yaml",
            compat = ExtensionCoreCompat.UNIVERSAL,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_yaml_clash_other_title,
            descRes = R.string.ext_bm_yaml_clash_other_desc,
            tagsSummary = ".yaml · clash · other"
        ),
        ExtensionPlugin(
            id = "bm_yaml_clash_ads",
            repoOwner = "bootmortis",
            repoName = "iran-hosted-domains",
            fileName = "clash_rules_ads.yaml",
            downloadUrl = "https://github.com/bootmortis/iran-hosted-domains/releases/latest/download/clash_rules_ads.yaml",
            compat = ExtensionCoreCompat.UNIVERSAL,
            category = ExtensionCategory.AD_BLOCK,
            titleRes = R.string.ext_bm_yaml_clash_ads_title,
            descRes = R.string.ext_bm_yaml_clash_ads_desc,
            tagsSummary = ".yaml · clash · ads"
        ),
        ExtensionPlugin(
            id = "bm_acl_hysteria",
            repoOwner = "bootmortis",
            repoName = "iran-hosted-domains",
            fileName = "hysteria_client.acl",
            downloadUrl = "https://github.com/bootmortis/iran-hosted-domains/releases/latest/download/hysteria_client.acl",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_acl_hysteria_title,
            descRes = R.string.ext_bm_acl_hysteria_desc,
            tagsSummary = ".acl · direct"
        )
    )

    fun usesSingBoxCore(preference: TunEnginePreference, singBoxAvailable: Boolean): Boolean {
        if (!singBoxAvailable) return false
        return preference == TunEnginePreference.SINGBOX_ONLY ||
            preference == TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV
    }

    fun isRecommendedFor(
        plugin: ExtensionPlugin,
        preference: TunEnginePreference,
        singBoxAvailable: Boolean
    ): Boolean {
        val singBox = usesSingBoxCore(preference, singBoxAvailable)
        return if (singBox) {
            plugin.compat == ExtensionCoreCompat.SING_BOX || plugin.compat == ExtensionCoreCompat.UNIVERSAL
        } else {
            plugin.compat == ExtensionCoreCompat.HEV_AETHER || plugin.compat == ExtensionCoreCompat.UNIVERSAL
        }
    }

    fun isCompatibleWith(
        plugin: ExtensionPlugin,
        preference: TunEnginePreference,
        singBoxAvailable: Boolean
    ): Boolean {
        val singBox = usesSingBoxCore(preference, singBoxAvailable)
        return when (plugin.compat) {
            ExtensionCoreCompat.UNIVERSAL -> true
            ExtensionCoreCompat.SING_BOX -> singBox
            ExtensionCoreCompat.HEV_AETHER -> true
        }
    }

    fun recommendedPack(
        preference: TunEnginePreference,
        singBoxAvailable: Boolean
    ): List<ExtensionPlugin> {
        val targetIds = if (usesSingBoxCore(preference, singBoxAvailable)) {
            listOf(
                "c4u_srs_geosite_ir",
                "c4u_srs_geoip_ir",
                "c4u_srs_category_ir",
                "c4u_srs_ads_all",
                "bm_srs_other",
                "bm_dat_iran"
            )
        } else {
            listOf(
                "bm_dat_iran",
                "c4u_dat_geosite_lite",
                "c4u_dat_geoip_lite",
                "c4u_txt_ads"
            )
        }
        return plugins.filter { it.id in targetIds }
    }
}
