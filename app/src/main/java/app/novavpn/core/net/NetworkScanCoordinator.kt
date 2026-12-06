package app.novavpn.core.net

import android.content.Context
import app.novavpn.core.tun.NetworkTrialCandidate
import app.novavpn.core.tun.NetworkTrialRunner
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.NetworkScanRecord
import app.novavpn.domain.model.NetworkTrialResultRecord
import com.example.BuildConfig
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class NetworkScanUiState(
    val fingerprint: NetworkFingerprint? = null,
    val online: Boolean = true,
    val running: Boolean = false,
    val inStageB: Boolean = false,
    val progress: Float = 0f,
    val steps: List<NetworkScanStepUi> = emptyList(),
    val record: NetworkScanRecord? = null,
    val systemDeviceChecks: List<DiagnosticCheckRow> = emptyList(),
    val isRecordStale: Boolean = false,
    val pendingOverwritePrompt: Boolean = false,
    val offlineNotMeasured: Boolean = false,
    val scanError: String? = null
)

/**
 * Orchestrates Stage A (network probes) -> Stage B (isolated core throughput trials) ->
 * recommendation profile persistence, gateway caching, and overwrite protection.
 */
class NetworkScanCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsRepo: SettingsRepository,
    private val diagnosticsEngine: DiagnosticsEngine,
    private val autoApplyCoordinator: NetworkAutoApplyCoordinator,
    private val isFaLanguage: () -> Boolean,
    private val onProfileActivated: suspend (String, String) -> Unit,
    private val onPostMessage: (String) -> Unit
) {
    private val _state = MutableStateFlow(NetworkScanUiState())
    val state: StateFlow<NetworkScanUiState> = _state.asStateFlow()

    private var scanJob: Job? = null
    private var stageBJob: Job? = null
    private val skipStageBFlag = AtomicBoolean(false)
    private val activeTrialRunnerRef = AtomicReference<NetworkTrialRunner?>(null)

    suspend fun syncCurrentNetworkState() = withContext(Dispatchers.IO) {
        val fp = autoApplyCoordinator.refreshFingerprint()
        val settings = settingsRepo.getSettings()
        val existingRecord = settings.networkProfiles[fp.key]
        val now = System.currentTimeMillis()
        val sysChecks = diagnosticsEngine.collectDeviceSystemChecks(context, settings, isFaLanguage())
            .filter { it.status != DiagnosticCheckStatus.OK || it.id == DiagnosticCheckId.DEVICE_BATTERY || it.id == DiagnosticCheckId.DEVICE_VPN_PERMISSION }
        _state.update { cur ->
            if (cur.running) {
                cur.copy(systemDeviceChecks = sysChecks)
            } else {
                val activeRecord = if (cur.record?.fingerprintKey == fp.key) {
                    existingRecord ?: cur.record
                } else {
                    existingRecord
                }
                cur.copy(
                    fingerprint = fp,
                    record = activeRecord,
                    isRecordStale = activeRecord != null && !activeRecord.isValidAt(now),
                    systemDeviceChecks = sysChecks
                )
            }
        }
    }

    suspend fun refreshSystemChecks() = withContext(Dispatchers.IO) {
        val settings = settingsRepo.getSettings()
        val sysChecks = diagnosticsEngine.collectDeviceSystemChecks(context, settings, isFaLanguage())
            .filter { it.status != DiagnosticCheckStatus.OK || it.id == DiagnosticCheckId.DEVICE_BATTERY || it.id == DiagnosticCheckId.DEVICE_VPN_PERMISSION }
        _state.update { it.copy(systemDeviceChecks = sysChecks) }
    }

    fun confirmOverwriteAndScan() {
        _state.update { it.copy(pendingOverwritePrompt = false) }
        startScan(allowOverwriteEdited = true, includeStageB = true)
    }

    fun dismissOverwritePrompt() {
        _state.update { it.copy(pendingOverwritePrompt = false) }
    }

    fun skipStageB() {
        if (!_state.value.running) return
        skipStageBFlag.set(true)
        activeTrialRunnerRef.get()?.cancelActiveTrials()
        stageBJob?.cancel(CancellationException("user_skipped_stage_b"))
    }

    fun cancelScan() {
        skipStageBFlag.set(false)
        activeTrialRunnerRef.get()?.cancelActiveTrials()
        stageBJob?.cancel()
        stageBJob = null
        scanJob?.cancel()
        scanJob = null
        _state.update { cur ->
            cur.copy(
                running = false,
                inStageB = false,
                progress = 0f
            )
        }
    }

    fun startScan(allowOverwriteEdited: Boolean = false, includeStageB: Boolean = true) {
        if (_state.value.running) return
        scanJob = scope.launch(Dispatchers.IO) {
            val fpInitial = autoApplyCoordinator.refreshFingerprint()
            val settings = settingsRepo.getSettings()
            val profiles = settingsRepo.getProfiles()
            val existingRecord = settings.networkProfiles[fpInitial.key]
            val existingProfile = existingRecord?.let { rec -> profiles.firstOrNull { it.id == rec.profileId } }

            if (!allowOverwriteEdited &&
                existingRecord != null &&
                existingProfile != null &&
                existingProfile.updatedAtEpochMs > existingRecord.scannedAtEpochMs
            ) {
                _state.update {
                    it.copy(
                        fingerprint = fpInitial,
                        pendingOverwritePrompt = true
                    )
                }
                return@launch
            }

            skipStageBFlag.set(!includeStageB)
            _state.update {
                it.copy(
                    fingerprint = fpInitial,
                    online = true,
                    running = true,
                    inStageB = false,
                    progress = 0.02f,
                    steps = emptyList(),
                    pendingOverwritePrompt = false,
                    offlineNotMeasured = false,
                    scanError = null
                )
            }

            val engine = NetworkScanEngine(context)
            var currentFp = fpInitial
            var stageASteps: List<NetworkScanStepUi> = emptyList()

            try {
                val (measuredFp, stageA) = engine.runStageA(
                    onFingerprintUpdated = { updatedFp ->
                        currentFp = updatedFp
                        _state.update { it.copy(fingerprint = updatedFp) }
                    },
                    onStepUpdate = { steps ->
                        stageASteps = steps
                        _state.update { it.copy(steps = steps) }
                    },
                    onProgress = { pct ->
                        // Stage A occupies 0f..0.45f of total scan bar
                        val scaled = (pct * 0.45f).coerceIn(0.02f, 0.45f)
                        _state.update { it.copy(progress = scaled) }
                    }
                )
                currentFp = measuredFp

                val baselineProfile = profiles.firstOrNull { it.id == settings.activeProfileId }
                    ?: profiles.first()

                if (!stageA.online) {
                    val recWithoutChanges = NetworkRecommendationEngine.recommend(
                        fingerprint = currentFp,
                        baselineProfile = baselineProfile,
                        stageA = stageA,
                        trials = emptyList(),
                        hasExistingGoodGatewayForNetwork = false
                    )
                    val sysChecks = diagnosticsEngine.collectDeviceSystemChecks(context, settings, isFaLanguage())
                        .filter { it.status != DiagnosticCheckStatus.OK || it.id == DiagnosticCheckId.DEVICE_BATTERY || it.id == DiagnosticCheckId.DEVICE_VPN_PERMISSION }
                    _state.update { cur ->
                        cur.copy(
                            fingerprint = currentFp,
                            online = false,
                            running = false,
                            inStageB = false,
                            progress = 1f,
                            steps = stageASteps,
                            offlineNotMeasured = true,
                            systemDeviceChecks = sysChecks,
                            record = cur.record ?: NetworkScanRecord(
                                fingerprintKey = currentFp.key,
                                label = currentFp.label,
                                labelFa = currentFp.labelFa,
                                transport = currentFp.transport,
                                scannedAtEpochMs = 0L,
                                findings = recWithoutChanges.findings,
                                profileId = baselineProfile.id,
                                scanAppVersion = BuildConfig.VERSION_NAME
                            )
                        )
                    }
                    return@launch
                }

                // Stage B: Aether trials (if not skipped)
                val candidates = NetworkTrialRunner.buildCandidates(
                    baseProfile = baselineProfile,
                    udp443Status = stageA.udp443Status,
                    tlsResetCount = stageA.tlsResetCount
                )
                val trialStepState = candidates.map { cand ->
                    NetworkScanStepUi(
                        id = "trial_${cand.id}",
                        titleEn = cand.nameEn,
                        titleFa = cand.nameFa,
                        status = if (skipStageBFlag.get()) NetworkScanStepStatus.SKIPPED else NetworkScanStepStatus.PENDING,
                        resultEn = if (skipStageBFlag.get()) "Skipped" else "",
                        resultFa = if (skipStageBFlag.get()) "رد شد" else "",
                        isTrial = true
                    )
                }.toMutableList()

                fun publishCombinedSteps() {
                    _state.update { it.copy(steps = stageASteps + trialStepState) }
                }

                publishCombinedSteps()

                val completedTrialRecords = mutableListOf<NetworkTrialResultRecord>()
                if (!skipStageBFlag.get() && candidates.isNotEmpty()) {
                    _state.update { it.copy(inStageB = true, progress = 0.48f) }
                    val runner = NetworkTrialRunner(context)
                    activeTrialRunnerRef.set(runner)
                    val savedGateway = resolveReusableGatewayForNetwork(settings, baselineProfile)

                    try {
                        coroutineScope {
                            val job = launch {
                                val outcomes = runner.runTrials(
                                    candidates = candidates,
                                    appSettings = settings,
                                    savedEndpoint = savedGateway,
                                    onTrialStarted = { cand ->
                                        val idx = candidates.indexOfFirst { it.id == cand.id }
                                        if (idx >= 0) {
                                            trialStepState[idx] = trialStepState[idx].copy(
                                                status = NetworkScanStepStatus.RUNNING,
                                                resultEn = "Connecting…",
                                                resultFa = "در حال اتصال…"
                                            )
                                            publishCombinedSteps()
                                        }
                                    },
                                    onTrialFinished = { outcome, doneCount, totalCount ->
                                        val idx = candidates.indexOfFirst { it.id == outcome.candidate.id }
                                        if (idx >= 0) {
                                            val readySec = String.format(java.util.Locale.US, "%.1f", outcome.readyMs / 1000.0)
                                            val downStr = String.format(java.util.Locale.US, "%.1f", outcome.throughputMbps)
                                            trialStepState[idx] = trialStepState[idx].copy(
                                                status = if (outcome.success) NetworkScanStepStatus.DONE else NetworkScanStepStatus.FAILED,
                                                resultEn = if (outcome.success) {
                                                    "${readySec}s · ${downStr} Mbps"
                                                } else {
                                                    outcome.errorMessage ?: "failed"
                                                },
                                                resultFa = if (outcome.success) {
                                                    "${readySec} ثانیه · ${downStr} Mbps"
                                                } else {
                                                    outcome.errorMessage ?: "ناموفق"
                                                }
                                            )
                                            publishCombinedSteps()
                                        }
                                        val stageBFrac = doneCount.toFloat() / totalCount.coerceAtLeast(1).toFloat()
                                        _state.update { it.copy(progress = (0.48f + stageBFrac * 0.50f).coerceIn(0.48f, 0.98f)) }
                                    }
                                )
                                outcomes.forEach { completedTrialRecords += it.toRecord() }
                            }
                            stageBJob = job
                            job.join()
                        }
                    } catch (ce: CancellationException) {
                        if (!skipStageBFlag.get()) {
                            throw ce
                        }
                        // User clicked Skip Stage B -> mark remaining pending/running trials as skipped cleanly
                        for (i in trialStepState.indices) {
                            val st = trialStepState[i].status
                            if (st == NetworkScanStepStatus.PENDING || st == NetworkScanStepStatus.RUNNING) {
                                trialStepState[i] = trialStepState[i].copy(
                                    status = NetworkScanStepStatus.SKIPPED,
                                    resultEn = "Skipped",
                                    resultFa = "رد شد"
                                )
                            }
                        }
                        publishCombinedSteps()
                    } finally {
                        withContext(NonCancellable) {
                            runner.cancelActiveTrials()
                            activeTrialRunnerRef.compareAndSet(runner, null)
                            stageBJob = null
                        }
                    }
                }

                // Derive recommendations & persist ONE per-network VpnProfile + NetworkScanRecord
                val netKey = ConnectivityHelper.currentNetworkKey(context)
                val hasExistingGateway = settings.lastKnownGoodEndpoint.isNotBlank() &&
                    settings.lastKnownGoodEndpointNetworkKey == netKey

                // Keep original non-tuned profile fields from either baseline or current edited netprofile
                val recommendation = NetworkRecommendationEngine.recommend(
                    fingerprint = currentFp,
                    baselineProfile = baselineProfile,
                    stageA = stageA,
                    trials = completedTrialRecords,
                    hasExistingGoodGatewayForNetwork = hasExistingGateway
                )

                val shouldAutoActivate = settings.autoApplyNetworkProfile
                settingsRepo.saveProfile(recommendation.updatedProfile, setActive = shouldAutoActivate)
                val savedStamp = settingsRepo.getProfiles()
                    .firstOrNull { it.id == recommendation.updatedProfile.id }
                    ?.updatedAtEpochMs ?: System.currentTimeMillis()

                val winningGateway = recommendation.tuned.winningGateway?.takeIf { it.isNotBlank() }
                val record = NetworkScanRecord(
                    fingerprintKey = currentFp.key,
                    label = currentFp.label,
                    labelFa = currentFp.labelFa,
                    transport = currentFp.transport,
                    scannedAtEpochMs = savedStamp,
                    publicIp = stageA.publicIp,
                    isp = stageA.isp,
                    asn = stageA.asn,
                    dnsHijackDetected = stageA.dnsHijackDetected,
                    bestDnsMethod = recommendation.bestDnsMethod,
                    bestDnsPrimary = recommendation.bestDnsPrimary,
                    bestDnsSecondary = recommendation.bestDnsSecondary,
                    udp443Open = stageA.udp443Status.wireValue,
                    ipv6Healthy = stageA.ipv6Healthy,
                    lossPercent = stageA.lossPercent,
                    jitterMs = stageA.jitterMs,
                    medianRttMs = stageA.medianRttMs,
                    pathMtu = stageA.pathMtu,
                    edgeReachablePercent = stageA.edgeReachablePercent,
                    tlsResetCount = stageA.tlsResetCount,
                    tlsTamperDetected = stageA.tlsTamperCount > 0,
                    trials = completedTrialRecords,
                    chosenSettings = recommendation.tuned,
                    settingDiffs = recommendation.diffs,
                    findings = recommendation.findings,
                    profileId = recommendation.updatedProfile.id,
                    scanAppVersion = BuildConfig.VERSION_NAME
                )

                settingsRepo.updateSettings { current ->
                    val nextMap = current.networkProfiles.toMutableMap()
                    nextMap[currentFp.key] = record
                    var next = current.copy(networkProfiles = nextMap)
                    if (winningGateway != null) {
                        next = next.copy(
                            lastKnownGoodEndpoint = winningGateway,
                            lastKnownGoodEndpointProtocol = recommendation.updatedProfile.aetherProtocol,
                            lastKnownGoodEndpointNetworkKey = netKey,
                            lastKnownGoodEndpointSavedAtMs = savedStamp
                        )
                    }
                    next
                }

                autoApplyCoordinator.onScanCompleted(currentFp)
                val latestSettings = settingsRepo.getSettings()
                val sysChecks = diagnosticsEngine.collectDeviceSystemChecks(context, latestSettings, isFaLanguage())
                    .filter { it.status != DiagnosticCheckStatus.OK || it.id == DiagnosticCheckId.DEVICE_BATTERY || it.id == DiagnosticCheckId.DEVICE_VPN_PERMISSION }

                _state.update { cur ->
                    cur.copy(
                        fingerprint = currentFp,
                        online = true,
                        running = false,
                        inStageB = false,
                        progress = 1f,
                        steps = stageASteps + trialStepState,
                        record = record,
                        systemDeviceChecks = sysChecks,
                        isRecordStale = false,
                        offlineNotMeasured = false,
                        scanError = null
                    )
                }

                if (shouldAutoActivate) {
                    onProfileActivated(recommendation.updatedProfile.id, recommendation.updatedProfile.name)
                }
                onPostMessage(context.getString(R.string.netscan_completed_saved, recommendation.updatedProfile.name))
            } catch (ce: CancellationException) {
                LogRepository.i("NetScan", "Network scan cancelled")
                _state.update { cur ->
                    cur.copy(running = false, inStageB = false, progress = 0f)
                }
            } catch (t: Throwable) {
                LogRepository.e("NetScan", "Network scan error: ${t.message}")
                _state.update { cur ->
                    cur.copy(
                        running = false,
                        inStageB = false,
                        progress = 0f,
                        scanError = t.message ?: "Scan error"
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    activeTrialRunnerRef.getAndSet(null)?.cancelActiveTrials()
                }
            }
        }
    }

    private fun resolveReusableGatewayForNetwork(
        settings: AppSettings,
        baselineProfile: app.novavpn.domain.model.VpnProfile
    ): String? {
        val netKey = ConnectivityHelper.currentNetworkKey(context)
        return settings.lastKnownGoodEndpoint.takeIf {
            it.isNotBlank() &&
                settings.lastKnownGoodEndpointNetworkKey == netKey &&
                settings.lastKnownGoodEndpointProtocol == baselineProfile.aetherProtocol
        }
    }
}
