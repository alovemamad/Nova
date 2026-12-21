package app.novavpn.core.net

import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.VpnProfile

data class OperatorPreset(
    val id: OperatorId,
    val displayNameEn: String,
    val displayNameFa: String,
    val preferredSniOrder: List<String>,
    val recommendedMtu: Int,
    val prefersH2OverH3: Boolean,
    val preferredH3Openers: List<String> = emptyList(),
    val ipv6PreferredSni: String? = null,
    val earlyWireGuard: Boolean = false,
    val wireGuardLast: Boolean = false,
    val disableIpv6Prior: Boolean = false,
    val hintFa: String? = null,
    val hintEn: String? = null
)

object OperatorConfigCatalog {
    // TCI/Mokhaberat uses the same preset as MCI.
    private val presets: Map<OperatorId, OperatorPreset> = mapOf(
        // unverified community reports, Dec 2026
        OperatorId.AUTO to OperatorPreset(
            id = OperatorId.AUTO,
            displayNameEn = "Auto",
            displayNameFa = "خودکار",
            preferredSniOrder = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            recommendedMtu = VpnProfile.DEFAULT_MTU,
            prefersH2OverH3 = true
        ),
        // unverified community reports, Dec 2026 (MCI / Hamrah-e Aval & TCI/Mokhaberat)
        OperatorId.MCI to OperatorPreset(
            id = OperatorId.MCI,
            displayNameEn = "MCI (Hamrah-e Aval)",
            displayNameFa = "همراه اول",
            preferredSniOrder = listOf(
                "grok.com",
                "www.chess.com",
                "chess.com",
                "chatgpt.com",
                "discord.com",
                "www.cloudflare.com",
                "cloudflare.com",
                "one.one.one.one",
                "spotify.com"
            ),
            recommendedMtu = 1420,
            prefersH2OverH3 = false,
            preferredH3Openers = listOf("stun", "quic-v2"),
            ipv6PreferredSni = "www.chess.com",
            earlyWireGuard = false,
            wireGuardLast = true,
            hintFa = "روی همراه اول H3 پایدارتر از H2 است؛ SNI پیشنهادی grok.com",
            hintEn = "On MCI, H3 is more stable than H2; suggested SNI: grok.com"
        ),
        // unverified community reports, Dec 2026
        OperatorId.IRANCELL to OperatorPreset(
            id = OperatorId.IRANCELL,
            displayNameEn = "Irancell (MTN)",
            displayNameFa = "ایرانسل",
            preferredSniOrder = listOf(
                "chatgpt.com",
                "www.cloudflare.com",
                "spotify.com",
                "discord.com",
                "cloudflareaccess.com",
                "one.one.one.one"
            ),
            recommendedMtu = 1440,
            prefersH2OverH3 = true,
            disableIpv6Prior = true,
            earlyWireGuard = true
        ),
        // unverified community reports, Dec 2026
        OperatorId.RIGHTEL to OperatorPreset(
            id = OperatorId.RIGHTEL,
            displayNameEn = "Rightel",
            displayNameFa = "رایتل",
            preferredSniOrder = listOf(
                "chatgpt.com",
                "cloudflare.com",
                "www.cloudflare.com",
                "discord.com",
                "one.one.one.one"
            ),
            recommendedMtu = 1380,
            prefersH2OverH3 = true
        ),
        // unverified community reports, Dec 2026
        OperatorId.OTHER to OperatorPreset(
            id = OperatorId.OTHER,
            displayNameEn = "Other Carrier",
            displayNameFa = "سایر اپراتورها",
            preferredSniOrder = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            recommendedMtu = 1440,
            prefersH2OverH3 = true
        )
    )

    fun resolveOperatorId(operatorId: OperatorId, carrierName: String? = null): OperatorId {
        if (operatorId != OperatorId.OTHER && operatorId != OperatorId.AUTO) return operatorId
        val classified = OperatorDetector.classifyMccMnc(null, carrierName)
        return if (classified == OperatorId.MCI) OperatorId.MCI else operatorId
    }

    fun presetFor(operatorId: OperatorId, carrierName: String? = null): OperatorPreset {
        val resolved = resolveOperatorId(operatorId, carrierName)
        return presets[resolved] ?: presets.getValue(OperatorId.AUTO)
    }

    fun mergeSniFallbackForOperator(
        operatorId: OperatorId,
        userFallbackList: List<String>
    ): List<String> {
        if (operatorId == OperatorId.AUTO || operatorId == OperatorId.OTHER) {
            return userFallbackList
        }
        val preferred = presetFor(operatorId).preferredSniOrder
        return (preferred + userFallbackList)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
