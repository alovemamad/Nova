package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterDiagnosis
import app.novavpn.core.net.Finding

/**
 * X2.6 Enriched finding view model exposing cause, evidence, measured value, and
 * whether a Remedy button should be rendered (ONLY when X1.2 defines a rule for it).
 */
data class DiagnosticFindingRow(
    val id: String,
    val title: String,
    val cause: String,
    val evidence: String,
    val measuredValue: String,
    val canRemedy: Boolean,
    val source: Finding
)

object FindingRemedyMapper {

    fun toRows(
        findings: List<Finding>,
        measuredValuesById: Map<String, String> = emptyMap()
    ): List<DiagnosticFindingRow> = findings.map { finding ->
        val canRemedy = !finding.fixed && AntiFilterDiagnosis.hasRuleForFindingId(finding.id)
        val measured = measuredValuesById[finding.id]
            ?: extractMeasuredValue(finding.causeFa)
        DiagnosticFindingRow(
            id = finding.id,
            title = finding.titleFa,
            cause = finding.causeFa,
            evidence = finding.actionFa,
            measuredValue = measured,
            canRemedy = canRemedy,
            source = finding
        )
    }

    private fun extractMeasuredValue(text: String): String {
        val match = Regex("(\\d+\\s*(?:ms|KB/s|%|/4)|MTU=\\d+|UDP=\\d+/4)").find(text)
        return match?.value ?: "-"
    }
}
