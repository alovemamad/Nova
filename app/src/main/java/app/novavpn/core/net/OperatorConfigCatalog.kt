package app.novavpn.core.net

import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.VpnProfile

data class OperatorPreset(
    val id: OperatorId,
    val displayNameEn: String,
    val displayNameFa: String,
    val preferredSniOrder: List<String>,
    val recommendedMtu: Int,
    val prefersH2OverH3: Boolean
)

object OperatorConfigCatalog {
    private val presets: Map<OperatorId, OperatorPreset> = mapOf(
        OperatorId.AUTO to OperatorPreset(
            id = OperatorId.AUTO,
            displayNameEn = "Auto",
            displayNameFa = "خودکار",
            preferredSniOrder = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            recommendedMtu = VpnProfile.DEFAULT_MTU,
            prefersH2OverH3 = true
        ),
        OperatorId.MCI to OperatorPreset(
            id = OperatorId.MCI,
            displayNameEn = "MCI (Hamrah-e Aval)",
            displayNameFa = "همراه اول",
            preferredSniOrder = listOf(
                "chatgpt.com",
                "discord.com",
                "www.cloudflare.com",
                "cloudflare.com",
                "one.one.one.one",
                "spotify.com"
            ),
            recommendedMtu = 1420,
            prefersH2OverH3 = true
        ),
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
            prefersH2OverH3 = false
        ),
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
        OperatorId.OTHER to OperatorPreset(
            id = OperatorId.OTHER,
            displayNameEn = "Other Carrier",
            displayNameFa = "سایر اپراتورها",
            preferredSniOrder = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            recommendedMtu = 1440,
            prefersH2OverH3 = true
        )
    )

    fun presetFor(operatorId: OperatorId): OperatorPreset =
        presets[operatorId] ?: presets.getValue(OperatorId.AUTO)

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
