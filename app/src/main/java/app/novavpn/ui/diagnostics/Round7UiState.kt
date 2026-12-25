package app.novavpn.ui.diagnostics

import androidx.compose.runtime.Immutable
import app.novavpn.core.net.DnsResolverProbeResult

@Immutable
data class ProfileBatchTestState(
    val running: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val currentProfileName: String = "",
    val bestProfileId: String? = null,
    val bestProfileName: String? = null,
    val bestPingMs: Long? = null,
    val bestConnectMs: Long? = null,
    val bestExitCountry: String = "",
    val previousProfileId: String? = null,
    val wasConnectedBeforeTest: Boolean = false,
    val summaryMessage: String? = null,
    val unsuitableIds: Set<String> = emptySet(),
    val skippedSlowIds: Set<String> = emptySet(),
    val incompleteIds: Set<String> = emptySet(),
    val errorsById: Map<String, String> = emptyMap()
)

@Immutable
data class DnsScanUiState(
    val running: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val results: List<DnsResolverProbeResult> = emptyList(),
    val poisonedWarning: Boolean = false,
    val cachedPool: List<String> = emptyList(),
    val message: String? = null
)

@Immutable
data class MtuFinderUiState(
    val running: Boolean = false,
    val currentProbeMtu: Int? = null,
    val suggestedMtu: Int? = null,
    val carrierLabel: String = "",
    val savedNetworkMtu: Int? = null,
    val message: String? = null
)
