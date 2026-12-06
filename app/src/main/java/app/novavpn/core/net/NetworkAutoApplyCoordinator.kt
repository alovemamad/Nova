package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.NetworkScanRecord
import app.novavpn.domain.model.NetworkTransportKind
import app.novavpn.domain.model.VpnProfile
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed class NetworkAutoApplyDecision {
    data class SwitchToProfile(val profile: VpnProfile, val record: NetworkScanRecord) : NetworkAutoApplyDecision()
    data class AlreadyOnNetworkProfile(val profile: VpnProfile, val record: NetworkScanRecord) : NetworkAutoApplyDecision()
    data class SuggestScanNewNetwork(val fingerprint: NetworkFingerprint) : NetworkAutoApplyDecision()
    data class SuggestRescanStale(val fingerprint: NetworkFingerprint, val record: NetworkScanRecord) : NetworkAutoApplyDecision()
    data object NoOp : NetworkAutoApplyDecision()
}

/**
 * Coordinates B7 per-network profile auto-application on connect & network switches,
 * session manual-override tracking, and dismissible one-time unseen-network prompts.
 */
class NetworkAutoApplyCoordinator(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val wallNowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()

    private val _currentFingerprint = MutableStateFlow(ConnectivityHelper.fingerprint(context))
    val currentFingerprint: StateFlow<NetworkFingerprint> = _currentFingerprint.asStateFlow()

    private val _unseenNetworkHint = MutableStateFlow<NetworkFingerprint?>(null)
    val unseenNetworkHint: StateFlow<NetworkFingerprint?> = _unseenNetworkHint.asStateFlow()

    private val _staleRecordHint = MutableStateFlow<NetworkScanRecord?>(null)
    val staleRecordHint: StateFlow<NetworkScanRecord?> = _staleRecordHint.asStateFlow()

    @Volatile
    private var lastObservedKey: String? = null

    @Volatile
    private var manualOverrideFingerprintKey: String? = null

    private val dismissedHintKeys = LinkedHashSet<String>()

    suspend fun refreshFingerprint(): NetworkFingerprint = mutex.withLock {
        val fp = ConnectivityHelper.fingerprint(context)
        val settings = settingsRepo.getSettings()
        val profiles = settingsRepo.getProfiles()
        updateFingerprintLocked(fp, settings, profiles)
        fp
    }

    suspend fun recordManualProfilePick(profileId: String) = mutex.withLock {
        val fp = ConnectivityHelper.fingerprint(context)
        val settings = settingsRepo.getSettings()
        val matchingRecord = settings.networkProfiles[fp.key]
        manualOverrideFingerprintKey = if (matchingRecord != null && matchingRecord.profileId == profileId) {
            null
        } else {
            fp.key
        }
        LogRepository.d("NetAutoApply", "Manual profile pick ($profileId) on ${fp.key}; override=${manualOverrideFingerprintKey != null}")
    }

    suspend fun onScanCompleted(fingerprint: NetworkFingerprint) = mutex.withLock {
        lastObservedKey = fingerprint.key
        manualOverrideFingerprintKey = null
        dismissedHintKeys.remove(fingerprint.key)
        _currentFingerprint.value = fingerprint
        _unseenNetworkHint.value = null
        _staleRecordHint.value = null
    }

    suspend fun dismissNewNetworkHint() = mutex.withLock {
        val current = _unseenNetworkHint.value
        if (current != null) {
            dismissedHintKeys.add(current.key)
        }
        _unseenNetworkHint.value = null
    }

    suspend fun applyBeforeConnectIfNeeded(emitNotice: (String) -> Unit): Boolean = mutex.withLock {
        val fp = ConnectivityHelper.fingerprint(context)
        val settings = settingsRepo.getSettings()
        val profiles = settingsRepo.getProfiles()
        val prevKey = lastObservedKey
        if (prevKey != null && prevKey != fp.key) {
            manualOverrideFingerprintKey = null
        }
        lastObservedKey = fp.key
        _currentFingerprint.value = fp

        if (!isOnlineUnderlying(context)) {
            _unseenNetworkHint.value = null
            _staleRecordHint.value = null
            return@withLock false
        }

        val decision = resolveAutoApplyAction(
            settings = settings,
            profiles = profiles,
            fingerprint = fp,
            nowMs = wallNowMs(),
            manualOverrideFingerprintKey = manualOverrideFingerprintKey
        )
        applyDecisionLocked(decision, fp, emitNotice)
    }

    suspend fun onPhysicalNetworkSwitched(emitNotice: (String) -> Unit): Boolean = mutex.withLock {
        val fp = ConnectivityHelper.fingerprint(context)
        val settings = settingsRepo.getSettings()
        val profiles = settingsRepo.getProfiles()
        if (lastObservedKey != fp.key) {
            manualOverrideFingerprintKey = null
        }
        lastObservedKey = fp.key
        _currentFingerprint.value = fp

        if (!isOnlineUnderlying(context)) {
            _unseenNetworkHint.value = null
            _staleRecordHint.value = null
            return@withLock false
        }

        val decision = resolveAutoApplyAction(
            settings = settings,
            profiles = profiles,
            fingerprint = fp,
            nowMs = wallNowMs(),
            manualOverrideFingerprintKey = manualOverrideFingerprintKey
        )
        applyDecisionLocked(decision, fp, emitNotice)
    }

    private suspend fun applyDecisionLocked(
        decision: NetworkAutoApplyDecision,
        fp: NetworkFingerprint,
        emitNotice: (String) -> Unit
    ): Boolean {
        return when (decision) {
            is NetworkAutoApplyDecision.SwitchToProfile -> {
                settingsRepo.updateSettings { it.copy(activeProfileId = decision.profile.id) }
                _unseenNetworkHint.value = null
                _staleRecordHint.value = null
                val msg = context.getString(R.string.netscan_switched_profile, decision.record.label)
                LogRepository.i("NetAutoApply", "Switched active profile to ${decision.profile.name} for ${fp.key}")
                emitNotice(msg)
                true
            }
            is NetworkAutoApplyDecision.AlreadyOnNetworkProfile -> {
                _unseenNetworkHint.value = null
                _staleRecordHint.value = null
                false
            }
            is NetworkAutoApplyDecision.SuggestScanNewNetwork -> {
                _staleRecordHint.value = null
                _unseenNetworkHint.value = if (fp.key !in dismissedHintKeys && isScannableFingerprint(fp)) fp else null
                false
            }
            is NetworkAutoApplyDecision.SuggestRescanStale -> {
                _unseenNetworkHint.value = null
                _staleRecordHint.value = decision.record
                false
            }
            NetworkAutoApplyDecision.NoOp -> false
        }
    }

    private fun updateFingerprintLocked(
        fp: NetworkFingerprint,
        settings: AppSettings,
        profiles: List<VpnProfile>
    ) {
        if (lastObservedKey != null && lastObservedKey != fp.key) {
            manualOverrideFingerprintKey = null
        }
        lastObservedKey = fp.key
        _currentFingerprint.value = fp

        if (!isOnlineUnderlying(context)) {
            _unseenNetworkHint.value = null
            _staleRecordHint.value = null
            return
        }

        when (
            val decision = resolveAutoApplyAction(
                settings = settings,
                profiles = profiles,
                fingerprint = fp,
                nowMs = wallNowMs(),
                manualOverrideFingerprintKey = manualOverrideFingerprintKey
            )
        ) {
            is NetworkAutoApplyDecision.SuggestScanNewNetwork -> {
                _staleRecordHint.value = null
                _unseenNetworkHint.value = if (fp.key !in dismissedHintKeys && isScannableFingerprint(fp)) fp else null
            }
            is NetworkAutoApplyDecision.SuggestRescanStale -> {
                _unseenNetworkHint.value = null
                _staleRecordHint.value = decision.record
            }
            else -> {
                _unseenNetworkHint.value = null
                _staleRecordHint.value = null
            }
        }
    }

    companion object {
        fun isScannableFingerprint(fp: NetworkFingerprint): Boolean =
            fp.transport != NetworkTransportKind.OFFLINE && fp.key != "offline" && fp.key != "other:unknown"

        private fun isOnlineUnderlying(context: Context): Boolean = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            ConnectivityHelper.underlyingNetworkCapabilities(cm) != null
        }.getOrDefault(false)

        /**
         * Pure decision rule for B7 auto-apply + 14-day validity + session manual override.
         */
        fun resolveAutoApplyAction(
            settings: AppSettings,
            profiles: List<VpnProfile>,
            fingerprint: NetworkFingerprint,
            nowMs: Long,
            manualOverrideFingerprintKey: String?
        ): NetworkAutoApplyDecision {
            val record = settings.networkProfiles[fingerprint.key]
                ?: return if (isScannableFingerprint(fingerprint)) {
                    NetworkAutoApplyDecision.SuggestScanNewNetwork(fingerprint)
                } else {
                    NetworkAutoApplyDecision.NoOp
                }

            if (!record.isValidAt(nowMs)) {
                return NetworkAutoApplyDecision.SuggestRescanStale(fingerprint, record)
            }

            if (!settings.autoApplyNetworkProfile) {
                return NetworkAutoApplyDecision.NoOp
            }

            if (manualOverrideFingerprintKey == fingerprint.key) {
                return NetworkAutoApplyDecision.NoOp
            }

            val target = profiles.firstOrNull { it.id == record.profileId }
                ?: return NetworkAutoApplyDecision.NoOp

            return if (settings.activeProfileId == target.id) {
                NetworkAutoApplyDecision.AlreadyOnNetworkProfile(target, record)
            } else {
                NetworkAutoApplyDecision.SwitchToProfile(target, record)
            }
        }
    }
}
