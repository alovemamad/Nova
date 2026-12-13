package app.novavpn.domain.model

import androidx.annotation.StringRes
import com.example.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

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
    val tagsSummary: String,
    val mirrorUrls: List<String> = emptyList(),
    val hasDirectRules: Boolean = false,
    val customTitle: String? = null,
    val customDesc: String? = null
)

@Serializable
private data class GitHubContentEntry(
    val name: String = "",
    val type: String = "",
    val download_url: String? = null
)

@Serializable
private data class JsDelivrFlatPackageEntry(
    val name: String = ""
)

@Serializable
private data class JsDelivrFlatPackageResponse(
    val files: List<JsDelivrFlatPackageEntry> = emptyList()
)

object ExtensionCatalog {

    private val catalogJson = Json { ignoreUnknownKeys = true }

    fun jsDelivrMirrorFor(githubUrl: String): String? {
        val trimmed = githubUrl.trim()
        if (trimmed.startsWith("https://raw.githubusercontent.com/", ignoreCase = true)) {
            val rest = trimmed.substringAfter("https://raw.githubusercontent.com/")
            val parts = rest.split('/', limit = 4)
            if (parts.size == 4 && parts[0].isNotBlank() && parts[1].isNotBlank() && parts[2].isNotBlank() && parts[3].isNotBlank()) {
                return "https://cdn.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}"
            }
        }
        val relMatch = Regex(
            "^https://github\\.com/([^/]+)/([^/]+)/releases/latest/download/([^/?#]+)$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (relMatch != null) {
            val owner = relMatch.groupValues[1]
            val repo = relMatch.groupValues[2]
            val file = relMatch.groupValues[3]
            val branch = when ("$owner/$repo".lowercase(Locale.US)) {
                "chocolate4u/iran-v2ray-rules",
                "bootmortis/iran-hosted-domains" -> "release"
                else -> null
            }
            if (branch != null) {
                return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$file"
            }
        }
        return null
    }

    private fun withAutoMirror(base: ExtensionPlugin): ExtensionPlugin {
        val mirrors = if (base.mirrorUrls.isNotEmpty()) {
            base.mirrorUrls
        } else {
            listOfNotNull(jsDelivrMirrorFor(base.downloadUrl))
        }
        return base.copy(mirrorUrls = mirrors)
    }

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
            tagsSummary = ".srs · ir · direct",
            hasDirectRules = true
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
            tagsSummary = ".srs · geoip:ir · direct",
            hasDirectRules = true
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
            tagsSummary = ".srs · category-ir · direct",
            hasDirectRules = true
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
            tagsSummary = ".srs · category-ads-all · block",
            hasDirectRules = false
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
            tagsSummary = ".srs · ads-ir · block",
            hasDirectRules = false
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
            tagsSummary = ".srs · malware · block",
            hasDirectRules = false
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
            tagsSummary = ".srs · phishing · block",
            hasDirectRules = false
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
            tagsSummary = ".srs · cryptominers · block",
            hasDirectRules = false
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
            tagsSummary = ".srs · social",
            hasDirectRules = false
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
            tagsSummary = ".srs · sanctioned",
            hasDirectRules = false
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
            tagsSummary = ".srs · other · direct",
            hasDirectRules = true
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
            tagsSummary = ".srs · ads · block",
            hasDirectRules = false
        ),
        ExtensionPlugin(
            id = "bm_srs_ir",
            repoOwner = "bootmortis",
            repoName = "sing-geosite",
            fileName = "bootmortis-geosite-ir.srs",
            downloadUrl = "https://github.com/bootmortis/sing-geosite/releases/latest/download/geosite-ir.srs",
            compat = ExtensionCoreCompat.SING_BOX,
            category = ExtensionCategory.IRAN_ROUTING,
            titleRes = R.string.ext_bm_srs_ir_title,
            descRes = R.string.ext_bm_srs_ir_desc,
            tagsSummary = ".srs · ir · direct",
            hasDirectRules = true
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
            tagsSummary = ".dat · ir · category-ads-all · proxy",
            hasDirectRules = true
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
            tagsSummary = ".dat · geoip:ir · geoip:private",
            hasDirectRules = true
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
            tagsSummary = ".dat · lite · fast",
            hasDirectRules = true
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
            tagsSummary = ".dat · geoip-lite",
            hasDirectRules = true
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
            tagsSummary = ".dat · malware · phishing",
            hasDirectRules = false
        ),
        ExtensionPlugin(
            id = "c4u_dat_security_ip",
            repoOwner = "Chocolate4U",
            repoName = "Iran-v2ray-rules",
            fileName = "security-ip.dat",
            downloadUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-v2ray-rules/release/security-ip.dat",
            compat = ExtensionCoreCompat.HEV_AETHER,
            category = ExtensionCategory.SECURITY,
            titleRes = R.string.ext_c4u_dat_security_ip_title,
            descRes = R.string.ext_c4u_dat_security_ip_desc,
            tagsSummary = ".dat · geoip:security · block",
            hasDirectRules = false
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
            tagsSummary = ".txt · ir · plain list",
            hasDirectRules = true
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
            tagsSummary = ".txt · ads · plain list",
            hasDirectRules = false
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
            tagsSummary = ".txt · malware · plain list",
            hasDirectRules = false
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
            tagsSummary = ".dat · ir · other · ads · proxy",
            hasDirectRules = true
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
            tagsSummary = ".txt · domains · plain list",
            hasDirectRules = true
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
            tagsSummary = ".yaml · clash · other",
            hasDirectRules = true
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
            tagsSummary = ".yaml · clash · ads",
            hasDirectRules = false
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
            tagsSummary = ".acl · direct",
            hasDirectRules = true
        )
    ).map(::withAutoMirror)

    fun usesSingBoxCore(preference: TunEnginePreference, singBoxAvailable: Boolean): Boolean {
        if (!singBoxAvailable) return false
        return preference == TunEnginePreference.SINGBOX_ONLY ||
            preference == TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV
    }

    fun sortPluginsForCore(
        plugins: List<ExtensionPlugin>,
        singBoxActive: Boolean
    ): List<ExtensionPlugin> = plugins.sortedBy { plugin ->
        if (singBoxActive) {
            when (plugin.compat) {
                ExtensionCoreCompat.SING_BOX -> 0
                ExtensionCoreCompat.UNIVERSAL -> 1
                ExtensionCoreCompat.HEV_AETHER -> 2
            }
        } else {
            when (plugin.compat) {
                ExtensionCoreCompat.HEV_AETHER -> 0
                ExtensionCoreCompat.UNIVERSAL -> 1
                ExtensionCoreCompat.SING_BOX -> 2
            }
        }
    }

    fun parseGitHubContentsSrsJson(jsonText: String): List<ExtensionPlugin> {
        val entries = runCatching {
            catalogJson.decodeFromString<List<GitHubContentEntry>>(jsonText)
        }.getOrDefault(emptyList())
        return entries.mapNotNull { entry ->
            val name = entry.name.trim()
            if (entry.type.isNotBlank() && !entry.type.equals("file", ignoreCase = true)) return@mapNotNull null
            if (!name.lowercase(Locale.US).endsWith(".srs")) return@mapNotNull null
            val dlUrl = entry.download_url?.trim()?.takeIf {
                it.startsWith("https://", ignoreCase = true)
            } ?: "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/$name"
            buildDynamicSrsPlugin(name = name, dlUrl = dlUrl)
        }
    }

    fun parseJsDelivrFlatSrsJson(jsonText: String): List<ExtensionPlugin> {
        val pkg = runCatching {
            catalogJson.decodeFromString<JsDelivrFlatPackageResponse>(jsonText)
        }.getOrNull() ?: return emptyList()
        return pkg.files.mapNotNull { file ->
            val cleanName = file.name.trim().removePrefix("/").substringAfterLast('/')
            if (!cleanName.lowercase(Locale.US).endsWith(".srs")) return@mapNotNull null
            val rawUrl = "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/$cleanName"
            buildDynamicSrsPlugin(name = cleanName, dlUrl = rawUrl)
        }
    }

    private fun buildDynamicSrsPlugin(name: String, dlUrl: String): ExtensionPlugin {
        val lower = name.lowercase(Locale.US)
        val category = when {
            "ads" in lower -> ExtensionCategory.AD_BLOCK
            "malware" in lower || "phishing" in lower || "cryptominer" in lower || "security" in lower ->
                ExtensionCategory.SECURITY
            lower == "geosite-ir.srs" || lower == "geoip-ir.srs" || lower == "geosite-category-ir.srs" ||
                lower.contains("-ir.") || lower.startsWith("geoip-ir") -> ExtensionCategory.IRAN_ROUTING
            else -> ExtensionCategory.UTILITY
        }
        val direct = category == ExtensionCategory.IRAN_ROUTING
        val slug = name.removeSuffix(".srs").replace(Regex("[^A-Za-z0-9_]+"), "_").lowercase(Locale.US)
        return withAutoMirror(
            ExtensionPlugin(
                id = "c4u_dyn_srs_$slug",
                repoOwner = "Chocolate4U",
                repoName = "Iran-sing-box-rules",
                fileName = name,
                downloadUrl = dlUrl,
                compat = ExtensionCoreCompat.SING_BOX,
                category = category,
                titleRes = R.string.ext_title,
                descRes = R.string.ext_subtitle,
                tagsSummary = ".srs · ${name.removeSuffix(".srs")}",
                hasDirectRules = direct,
                customTitle = name.removeSuffix(".srs"),
                customDesc = "Chocolate4U/Iran-sing-box-rules ($name)"
            )
        )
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
