package com.thermiq.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.thermiq.android.alerts.CookAlertCoordinator
import com.thermiq.android.alerts.CookAlertEvent
import com.thermiq.android.data.EndpointConfig
import com.thermiq.android.data.EndpointSettingsRepository
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.CookMilestoneDto
import com.thermiq.android.model.CookSessionDto
import com.thermiq.android.model.HistoryWindowOption
import com.thermiq.android.model.ProbePreferenceDto
import com.thermiq.android.model.ProbePredictionPatch
import com.thermiq.android.model.PublicActiveCook
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.findHistoryWindow
import com.thermiq.android.model.mergeHistoryWindow
import com.thermiq.android.model.recordSnapshot
import com.thermiq.android.network.CandidateAttempt
import com.thermiq.android.network.ConnectedServer
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.network.DiscoveryResult
import com.thermiq.android.network.EndpointNormalizer
import com.thermiq.android.network.ReadOnlyServerException
import com.thermiq.android.network.ServerDiscoveryClient
import com.thermiq.android.network.ThermIqApiClient
import com.thermiq.android.prediction.PREDICTION_HISTORY_WINDOW_MS
import com.thermiq.android.prediction.PREDICTION_REFIT_INTERVAL_MS
import com.thermiq.android.prediction.PredictionFit
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.computePredictionHistorySeconds
import com.thermiq.android.prediction.computePredictionWindow
import com.thermiq.android.prediction.predictProbe
import com.thermiq.android.update.AppUpdateClient
import com.thermiq.android.update.AppUpdateUiState
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface ChartChannel {
    data object FoodCore : ChartChannel
    data object Ambient : ChartChannel
    data class ShaftProfile(val probeId: String) : ChartChannel
}

sealed interface ConnectionUiState {
    data object Discovering : ConnectionUiState
    data class Connected(val server: ConnectedServer) : ConnectionUiState
    data class Disconnected(
        val attempts: List<CandidateAttempt>,
        val lastServer: ConnectedServer? = null,
    ) : ConnectionUiState
}

data class TimingConfig(
    val pollIntervalMs: Long = 2_000L,
    val offlineRetryDelayMs: Long = 4_000L,
    val internalUpgradeIntervalMs: Long = 30_000L,
    val maxConsecutiveFailures: Int = 2,
    val metadataEveryNPolls: Int = 2,
)

data class DashboardUiState(
    val connectionState: ConnectionUiState = ConnectionUiState.Discovering,
    val isStale: Boolean = false,
    val statusMessage: String? = null,
    val snapshot: TelemetrySnapshot? = null,
    val rollingHistory: List<TelemetrySnapshot> = emptyList(),
    val serverHistorySnapshots: List<TelemetrySnapshot> = emptyList(),
    val serverBucketSeconds: Int = 2,
    val serverHistoryVersion: Int = 0,
    val chartChannel: ChartChannel = ChartChannel.FoodCore,
    val predictionFit: PredictionFit? = null,
    val predictionsByProbe: Map<String, ProbePrediction> = emptyMap(),
    val publicActiveCook: PublicActiveCook? = null,
    val sessions: List<CookSessionDto> = emptyList(),
    val endpointConfig: EndpointConfig,
    val defaultConfig: EndpointConfig,
    val latestAttempts: List<CandidateAttempt> = emptyList(),
    val actionFeedback: String? = null,
    val isActionBusy: Boolean = false,
    val activeAlerts: List<CookAlertEvent> = emptyList(),
    val appUpdateState: AppUpdateUiState = AppUpdateUiState.Idle,
    val appUpdateConfigured: Boolean = false,
) {
    val connectedServer: ConnectedServer?
        get() = (connectionState as? ConnectionUiState.Connected)?.server

    val isReadOnly: Boolean
        get() = connectedServer?.readOnly ?: true

    val activeSession: CookSessionDto?
        get() = sessions.firstOrNull { it.isActive }

    val debugMode: Boolean
        get() = endpointConfig.debugMode

    val collapsedProbeIds: Set<String>
        get() = endpointConfig.collapsedProbeIds

    val chartMode: ChartMode
        get() = endpointConfig.chartMode

    val chartWindow: HistoryWindowOption
        get() = findHistoryWindow(endpointConfig.chartWindowId)

    val enableEyeChartModes: Boolean
        get() = endpointConfig.enableEyeChartModes

    val plotEyeChart: Boolean
        get() = endpointConfig.enableEyeChartModes && endpointConfig.plotEyeChart

    val effectiveChartMode: ChartMode
        get() = if (plotEyeChart) ChartMode.SCROLLING else endpointConfig.chartMode

    val activeCookOnly: Boolean
        get() = endpointConfig.activeCookOnly

    val alertsEnabled: Boolean
        get() = endpointConfig.alertsEnabled
}

class ThermIqViewModel(
    private val settingsRepository: EndpointSettingsRepository,
    private val discoveryClient: ServerDiscoveryClient,
    private val apiClient: ThermIqApiClient,
    private val timing: TimingConfig = TimingConfig(),
    autoStart: Boolean = true,
    private val appUpdateClient: AppUpdateClient = AppUpdateClient(),
) : ViewModel() {
    private val initialConfig = settingsRepository.load()
    private val _uiState = MutableStateFlow(
        DashboardUiState(
            endpointConfig = initialConfig,
            defaultConfig = settingsRepository.defaults(),
            appUpdateConfigured = appUpdateClient.isConfigured,
        ),
    )
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private var monitorJob: Job? = null
    private var historyFetchJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var isForegroundActive: Boolean = true
    private var consecutiveFailures = 0
    private var pollCounter = 0
    private var lastUpgradeProbeElapsedMs = 0L
    private var lastUpdateCheckElapsedMs = 0L

    private var fetchedBaseUrl: String? = null
    private var fetchedFeedKey: String? = null
    private var fetchedWindowSeconds: Int = 0
    private var fetchedIncludeShaft: Boolean = false
    private var requestedPopoverShaftSeconds: Int = 0

    init {
        viewModelScope.launch {
            CookAlertCoordinator.events.collect { evt ->
                _uiState.update { state ->
                    if (!state.alertsEnabled) {
                        state
                    } else {
                        val merged = (listOf(evt) + state.activeAlerts.filterNot { it.id == evt.id }).take(6)
                        state.copy(activeAlerts = merged)
                    }
                }
            }
        }
        if (autoStart) {
            startMonitoring()
        }
    }

    /**
     * Pauses high-frequency 2s UI telemetry polling while the screen is off / app is backgrounded
     * to save battery. Active-cook push alerts remain active via [com.thermiq.android.alerts.CookAlertService].
     */
    fun setForegroundActive(active: Boolean) {
        if (isForegroundActive == active && (active == (monitorJob?.isActive == true))) return
        isForegroundActive = active
        if (active) {
            val latestConfig = settingsRepository.load()
            if (latestConfig.alertsEnabled != _uiState.value.endpointConfig.alertsEnabled) {
                _uiState.update { it.copy(endpointConfig = it.endpointConfig.copy(alertsEnabled = latestConfig.alertsEnabled)) }
            }
            if (monitorJob?.isActive != true) {
                startMonitoring()
            }
        } else {
            monitorJob?.cancel()
            monitorJob = null
            historyFetchJob?.cancel()
            historyFetchJob = null
        }
    }

    fun startMonitoring() {
        monitorJob?.cancel()
        monitorJob = viewModelScope.launch {
            runMonitorLoop()
        }
    }

    fun reconnectNow() {
        consecutiveFailures = 0
        pollCounter = 0
        lastUpgradeProbeElapsedMs = 0L
        resetHistoryFetchTracking()
        _uiState.update {
            it.copy(
                connectionState = ConnectionUiState.Discovering,
                statusMessage = "Searching configured servers…",
                actionFeedback = null,
            )
        }
        startMonitoring()
    }

    fun setUnit(unit: TemperatureUnit) {
        val updated = _uiState.value.endpointConfig.copy(unit = unit)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setDebugMode(enabled: Boolean) {
        val updated = _uiState.value.endpointConfig.copy(debugMode = enabled)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setKeepScreenAwake(enabled: Boolean) {
        val updated = _uiState.value.endpointConfig.copy(keepScreenAwake = enabled)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun toggleProbeCollapsed(probeId: String) {
        val current = _uiState.value.endpointConfig.collapsedProbeIds
        val next = if (probeId in current) current - probeId else current + probeId
        val updated = _uiState.value.endpointConfig.copy(collapsedProbeIds = next)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setAllProbesCollapsed(collapsed: Boolean) {
        val next = if (collapsed) {
            _uiState.value.snapshot?.probes?.map { it.id }?.toSet() ?: emptySet()
        } else {
            emptySet()
        }
        val updated = _uiState.value.endpointConfig.copy(collapsedProbeIds = next)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setChartMode(mode: ChartMode) {
        val updated = _uiState.value.endpointConfig.copy(chartMode = mode)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
        val state = _uiState.value
        val server = state.connectedServer
        val snapshot = state.snapshot
        val nowMs = System.currentTimeMillis()
        if (server != null && snapshot != null) {
            scheduleHistoryBackfillIfNeeded(server, snapshot, nowMs)
        }
        if (snapshot != null) {
            maybeRefitPredictions(nowMs, force = false)
        }
    }

    fun setChartWindow(windowId: String) {
        val option = findHistoryWindow(windowId)
        val updated = _uiState.value.endpointConfig.copy(chartWindowId = option.id)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
        val state = _uiState.value
        val server = state.connectedServer
        val snapshot = state.snapshot
        if (server != null && snapshot != null) {
            scheduleHistoryBackfillIfNeeded(server, snapshot, System.currentTimeMillis())
        }
    }

    fun setChartChannel(channel: ChartChannel) {
        _uiState.update { it.copy(chartChannel = channel) }
        val state = _uiState.value
        val server = state.connectedServer
        val snapshot = state.snapshot
        if (channel is ChartChannel.ShaftProfile && server != null && snapshot != null) {
            scheduleHistoryBackfillIfNeeded(server, snapshot, System.currentTimeMillis())
        }
    }

    fun setEnableEyeChartModes(enabled: Boolean) {
        val current = _uiState.value.endpointConfig
        val updated = current.copy(
            enableEyeChartModes = enabled,
            plotEyeChart = if (enabled) current.plotEyeChart else false,
        )
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setPlotEyeChart(enabled: Boolean) {
        val state = _uiState.value
        val effective = enabled && state.enableEyeChartModes
        val updated = state.endpointConfig.copy(plotEyeChart = effective)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
        val server = _uiState.value.connectedServer
        val snapshot = _uiState.value.snapshot
        if (effective && server != null && snapshot != null) {
            scheduleHistoryBackfillIfNeeded(server, snapshot, System.currentTimeMillis())
        }
    }

    fun setActiveCookOnly(enabled: Boolean) {
        val updated = _uiState.value.endpointConfig.copy(activeCookOnly = enabled)
        settingsRepository.save(updated)
        _uiState.update { it.copy(endpointConfig = updated) }
    }

    fun setAlertsEnabled(enabled: Boolean) {
        val updated = _uiState.value.endpointConfig.copy(alertsEnabled = enabled)
        settingsRepository.save(updated)
        if (enabled) {
            CookAlertCoordinator.reset()
        }
        _uiState.update {
            it.copy(
                endpointConfig = updated,
                activeAlerts = if (enabled) it.activeAlerts else emptyList(),
            )
        }
    }

    fun dismissAlert(alertId: String) {
        _uiState.update { state ->
            state.copy(activeAlerts = state.activeAlerts.filterNot { it.id == alertId })
        }
    }

    fun checkForAppUpdate(manual: Boolean = false) {
        if (!appUpdateClient.isConfigured) {
            if (manual) {
                _uiState.update {
                    it.copy(appUpdateState = AppUpdateUiState.Error("App updates are not configured in this build."))
                }
            }
            return
        }
        val server = _uiState.value.connectedServer
        if (server == null) {
            if (manual) {
                _uiState.update {
                    it.copy(appUpdateState = AppUpdateUiState.Error("Connect to your ThermIQ server to check for updates."))
                }
            }
            return
        }
        val currentState = _uiState.value.appUpdateState
        if (currentState is AppUpdateUiState.Downloading || currentState is AppUpdateUiState.Checking) {
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!manual && lastUpdateCheckElapsedMs > 0L && nowMs - lastUpdateCheckElapsedMs < UPDATE_CHECK_INTERVAL_MS) {
            return
        }
        lastUpdateCheckElapsedMs = nowMs
        updateCheckJob?.cancel()
        updateCheckJob = viewModelScope.launch {
            if (manual || currentState is AppUpdateUiState.Idle || currentState is AppUpdateUiState.UpToDate) {
                _uiState.update { it.copy(appUpdateState = AppUpdateUiState.Checking) }
            }
            try {
                val manifest = appUpdateClient.checkForUpdate(server.baseUrl)
                if (manifest != null) {
                    val prevDismissed = (currentState as? AppUpdateUiState.Available)
                        ?.takeIf { !manual && it.manifest.version_code == manifest.version_code }
                        ?.dismissed ?: false
                    _uiState.update {
                        it.copy(
                            appUpdateState = AppUpdateUiState.Available(
                                manifest = manifest,
                                dismissed = prevDismissed,
                            ),
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(appUpdateState = AppUpdateUiState.UpToDate(checkedAtMs = System.currentTimeMillis()))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (manual) {
                    _uiState.update {
                        it.copy(
                            appUpdateState = AppUpdateUiState.Error(
                                message = error.message ?: "Update check failed.",
                            ),
                        )
                    }
                } else if (currentState is AppUpdateUiState.Checking) {
                    _uiState.update { it.copy(appUpdateState = AppUpdateUiState.Idle) }
                }
            }
        }
    }

    fun downloadAndInstallAppUpdate() {
        val server = _uiState.value.connectedServer ?: run {
            _uiState.update {
                it.copy(appUpdateState = AppUpdateUiState.Error("Connect to your ThermIQ server to download updates."))
            }
            return
        }
        val manifest = when (val st = _uiState.value.appUpdateState) {
            is AppUpdateUiState.Available -> st.manifest
            is AppUpdateUiState.Error -> st.manifest
            is AppUpdateUiState.AwaitingInstallPermission -> {
                _uiState.update {
                    it.copy(appUpdateState = AppUpdateUiState.ReadyToInstall(st.manifest, st.apkFile))
                }
                return
            }
            else -> null
        } ?: return

        updateDownloadJob?.cancel()
        updateDownloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(appUpdateState = AppUpdateUiState.Downloading(manifest = manifest, progressPct = 0))
            }
            try {
                val apkFile = appUpdateClient.downloadUpdate(server.baseUrl, manifest) { pct ->
                    _uiState.update { state ->
                        if (state.appUpdateState is AppUpdateUiState.Downloading) {
                            state.copy(appUpdateState = AppUpdateUiState.Downloading(manifest = manifest, progressPct = pct))
                        } else {
                            state
                        }
                    }
                }
                _uiState.update {
                    it.copy(appUpdateState = AppUpdateUiState.ReadyToInstall(manifest = manifest, apkFile = apkFile))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        appUpdateState = AppUpdateUiState.Error(
                            message = error.message ?: "Update download failed.",
                            manifest = manifest,
                        ),
                    )
                }
            }
        }
    }

    fun dismissAppUpdateBanner() {
        _uiState.update { state ->
            when (val st = state.appUpdateState) {
                is AppUpdateUiState.Available -> state.copy(appUpdateState = st.copy(dismissed = true))
                is AppUpdateUiState.Error -> state.copy(appUpdateState = AppUpdateUiState.Idle)
                else -> state
            }
        }
    }

    fun onNeedsInstallPermission() {
        _uiState.update { state ->
            val st = state.appUpdateState
            if (st is AppUpdateUiState.ReadyToInstall) {
                state.copy(appUpdateState = AppUpdateUiState.AwaitingInstallPermission(st.manifest, st.apkFile))
            } else {
                state
            }
        }
    }

    fun onInstallPermissionGranted() {
        _uiState.update { state ->
            val st = state.appUpdateState
            if (st is AppUpdateUiState.AwaitingInstallPermission) {
                state.copy(appUpdateState = AppUpdateUiState.ReadyToInstall(st.manifest, st.apkFile))
            } else {
                state
            }
        }
    }

    fun onInstallIntentLaunched() {
        _uiState.update { state ->
            val st = state.appUpdateState
            if (st is AppUpdateUiState.ReadyToInstall) {
                state.copy(appUpdateState = AppUpdateUiState.Available(manifest = st.manifest, dismissed = true))
            } else {
                state
            }
        }
    }

    fun requestShaftHistoryWindow(windowSeconds: Int) {
        val clamped = windowSeconds.coerceIn(60, 86_400)
        if (clamped > requestedPopoverShaftSeconds) {
            requestedPopoverShaftSeconds = clamped
        }
        val state = _uiState.value
        val server = state.connectedServer
        val snapshot = state.snapshot
        if (server != null && snapshot != null) {
            scheduleHistoryBackfillIfNeeded(server, snapshot, System.currentTimeMillis())
        }
    }

    fun clearActionFeedback() {
        _uiState.update { it.copy(actionFeedback = null) }
    }

    fun saveEndpointSettings(internalHostsText: String, externalUrl: String) {
        val updated = _uiState.value.endpointConfig.copy(
            internalHostsText = internalHostsText.trim(),
            externalUrl = externalUrl.trim(),
        )
        settingsRepository.save(updated)
        resetHistoryFetchTracking()
        _uiState.update {
            it.copy(
                endpointConfig = updated,
                rollingHistory = emptyList(),
                serverHistorySnapshots = emptyList(),
                serverHistoryVersion = 0,
                predictionFit = null,
                predictionsByProbe = emptyMap(),
                snapshot = null,
                publicActiveCook = null,
                sessions = emptyList(),
                isStale = false,
                actionFeedback = null,
            )
        }
        reconnectNow()
    }

    fun resetEndpointDefaults() {
        val current = _uiState.value.endpointConfig
        val defaults = settingsRepository.defaults().copy(
            unit = current.unit,
            debugMode = current.debugMode,
            collapsedProbeIds = current.collapsedProbeIds,
            chartMode = current.chartMode,
            chartWindowId = current.chartWindowId,
            enableEyeChartModes = current.enableEyeChartModes,
            plotEyeChart = current.plotEyeChart,
            activeCookOnly = current.activeCookOnly,
            alertsEnabled = current.alertsEnabled,
        )
        settingsRepository.save(defaults)
        resetHistoryFetchTracking()
        _uiState.update {
            it.copy(
                endpointConfig = defaults,
                rollingHistory = emptyList(),
                serverHistorySnapshots = emptyList(),
                serverHistoryVersion = 0,
                predictionFit = null,
                predictionsByProbe = emptyMap(),
                snapshot = null,
                publicActiveCook = null,
                sessions = emptyList(),
                isStale = false,
            )
        }
        reconnectNow()
    }

    fun startCookSession(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(actionFeedback = "Enter a cook name to start.") }
            return
        }
        runOwnerAction("Cook started") { server ->
            apiClient.startSession(server, trimmed)
            val refreshed = apiClient.fetchSessions(server)
            _uiState.update { it.copy(sessions = refreshed) }
        }
    }

    fun finishActiveCook() {
        val activeId = _uiState.value.activeSession?.id ?: return
        runOwnerAction("Cook finished") { server ->
            apiClient.finishSession(server, activeId)
            val refreshed = apiClient.fetchSessions(server)
            _uiState.update { it.copy(sessions = refreshed) }
        }
    }

    fun updateProbeTarget(
        probeId: String,
        foodType: String?,
        targetTempC: Double?,
        targetAmbientC: Double?,
        applyCookerToAll: Boolean,
        minAmbientC: Double? = null,
        maxAmbientC: Double? = null,
        milestones: List<CookMilestoneDto>? = null,
    ) {
        val otherProbeIds = if (applyCookerToAll) {
            _uiState.value.snapshot?.probes
                ?.map { it.id }
                ?.filter { it != probeId }
                .orEmpty()
        } else {
            emptyList()
        }
        val successMessage = if (applyCookerToAll && otherProbeIds.isNotEmpty()) {
            "Probe target and cooker temp updated"
        } else {
            "Probe target updated"
        }
        runOwnerAction(successMessage) { server ->
            apiClient.updateProbePrediction(
                server = server,
                probeId = probeId,
                patch = ProbePredictionPatch(
                    setFoodType = true,
                    foodType = foodType,
                    setTargetTempC = true,
                    targetTempC = targetTempC,
                    setTargetAmbientC = true,
                    targetAmbientC = targetAmbientC,
                    setMinAmbientC = true,
                    minAmbientC = minAmbientC,
                    setMaxAmbientC = true,
                    maxAmbientC = maxAmbientC,
                    setMilestones = milestones != null,
                    milestones = milestones.orEmpty(),
                ),
            )
            if (otherProbeIds.isNotEmpty()) {
                val cookerPatch = ProbePredictionPatch(
                    setTargetAmbientC = true,
                    targetAmbientC = targetAmbientC,
                )
                for (otherId in otherProbeIds) {
                    apiClient.updateProbePrediction(
                        server = server,
                        probeId = otherId,
                        patch = cookerPatch,
                    )
                }
            }
            refreshSnapshotNow(server)
        }
    }

    fun startProbeOnHeat(probeId: String) {
        runOwnerAction("Probe marked on heat") { server ->
            apiClient.updateProbePrediction(
                server = server,
                probeId = probeId,
                patch = ProbePredictionPatch(startNow = true),
            )
            refreshSnapshotNow(server)
        }
    }

    fun restProbeNow(probeId: String) {
        runOwnerAction("Probe switched to resting") { server ->
            apiClient.updateProbePrediction(
                server = server,
                probeId = probeId,
                patch = ProbePredictionPatch(restNow = true),
            )
            refreshSnapshotNow(server)
        }
    }

    fun resumeProbeOnHeat(probeId: String) {
        runOwnerAction("Probe resumed on heat") { server ->
            apiClient.updateProbePrediction(
                server = server,
                probeId = probeId,
                patch = ProbePredictionPatch(clearRestingStartedAt = true),
            )
            refreshSnapshotNow(server)
        }
    }

    fun startAllProbesOnHeat() {
        val probeIds = _uiState.value.snapshot?.probes?.map { it.id }.orEmpty()
        if (probeIds.isEmpty()) return
        runOwnerAction("All probes marked on heat") { server ->
            apiClient.startPredictionsForProbes(server, probeIds)
            refreshSnapshotNow(server)
        }
    }

    fun clearProbeOnHeat(probeId: String) {
        runOwnerAction("Heat start cleared") { server ->
            apiClient.updateProbePrediction(
                server = server,
                probeId = probeId,
                patch = ProbePredictionPatch(clearStartedAt = true),
            )
            refreshSnapshotNow(server)
        }
    }

    fun renameProbe(probeId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(actionFeedback = "Enter a probe name.") }
            return
        }
        val currentProbes = _uiState.value.snapshot?.probes.orEmpty()
        if (currentProbes.isEmpty()) return
        runOwnerAction("Probe renamed") { server ->
            val items = currentProbes.mapIndexed { index, probe ->
                ProbePreferenceDto(
                    probe_id = probe.id,
                    name = if (probe.id == probeId) trimmed else probe.name,
                    sort_order = index,
                )
            }
            apiClient.saveProbePreferences(server, items)
            refreshSnapshotNow(server)
        }
    }

    private fun runOwnerAction(
        successMessage: String,
        block: suspend (ConnectedServer) -> Unit,
    ) {
        val server = _uiState.value.connectedServer
        if (server == null) {
            _uiState.update { it.copy(actionFeedback = "Not connected to a ThermIQ server.") }
            return
        }
        if (server.readOnly) {
            _uiState.update { it.copy(actionFeedback = "Action unavailable in external read-only mode.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isActionBusy = true, actionFeedback = null) }
            try {
                block(server)
                _uiState.update { it.copy(isActionBusy = false, actionFeedback = successMessage) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: ReadOnlyServerException) {
                _uiState.update {
                    it.copy(
                        isActionBusy = false,
                        actionFeedback = error.message ?: "Action unavailable in external read-only mode.",
                    )
                }
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        isActionBusy = false,
                        actionFeedback = error.message ?: "Request failed.",
                    )
                }
            }
        }
    }

    private fun resetHistoryFetchTracking() {
        historyFetchJob?.cancel()
        historyFetchJob = null
        fetchedBaseUrl = null
        fetchedFeedKey = null
        fetchedWindowSeconds = 0
        fetchedIncludeShaft = false
    }

    private data class HistoryFetchPlan(
        val feedKey: String,
        val windowSeconds: Int,
        val includeShaft: Boolean,
    )

    private fun computeHistoryFetchPlan(
        state: DashboardUiState,
        snapshot: TelemetrySnapshot,
        nowMs: Long,
    ): HistoryFetchPlan {
        val feedKey = "${snapshot.source}:${snapshot.device_id}"
        val hasActiveTargets = snapshot.probes.any {
            it.prediction_started_at != null || it.target_temp_c != null
        }
        val activeShaftProfile = (state.chartChannel as? ChartChannel.ShaftProfile)?.let { req ->
            snapshot.probes.any { it.id == req.probeId }
        } == true
        val needsShaft = state.effectiveChartMode == ChartMode.PREDICTION ||
            hasActiveTargets ||
            activeShaftProfile ||
            state.plotEyeChart ||
            requestedPopoverShaftSeconds > 0
        val predictionSeconds = if (needsShaft) computePredictionHistorySeconds(snapshot.probes, nowMs) else 0
        val selectedSeconds = state.chartWindow.windowSeconds
        val windowSeconds = when {
            state.effectiveChartMode == ChartMode.PREDICTION -> max(predictionSeconds, requestedPopoverShaftSeconds)
            needsShaft -> max(max(selectedSeconds, predictionSeconds), requestedPopoverShaftSeconds)
            else -> selectedSeconds
        }
        return HistoryFetchPlan(
            feedKey = feedKey,
            windowSeconds = windowSeconds,
            includeShaft = needsShaft,
        )
    }

    private fun needsBackfillFetch(server: ConnectedServer, plan: HistoryFetchPlan): Boolean {
        if (fetchedBaseUrl != server.baseUrl || fetchedFeedKey != plan.feedKey) return true
        if (plan.windowSeconds > fetchedWindowSeconds) return true
        if (plan.includeShaft && !fetchedIncludeShaft) return true
        return false
    }

    internal suspend fun ensureHistoryBackfill(
        server: ConnectedServer,
        snapshot: TelemetrySnapshot,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val plan = computeHistoryFetchPlan(_uiState.value, snapshot, nowMs)
        if (!needsBackfillFetch(server, plan)) return
        try {
            val history = apiClient.fetchTelemetryHistory(
                baseUrl = server.baseUrl,
                windowSeconds = plan.windowSeconds,
                includeShaft = plan.includeShaft,
            )
            fetchedBaseUrl = server.baseUrl
            fetchedFeedKey = plan.feedKey
            fetchedWindowSeconds = plan.windowSeconds
            fetchedIncludeShaft = plan.includeShaft
            _uiState.update { state ->
                state.copy(
                    serverHistorySnapshots = history.snapshots,
                    serverBucketSeconds = history.bucket_seconds.coerceAtLeast(1),
                    serverHistoryVersion = state.serverHistoryVersion + 1,
                )
            }
            maybeRefitPredictions(nowMs, force = true)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Keep live telemetry streaming if history backfill fails temporarily.
        }
    }

    private fun scheduleHistoryBackfillIfNeeded(
        server: ConnectedServer,
        snapshot: TelemetrySnapshot,
        nowMs: Long,
    ) {
        val plan = computeHistoryFetchPlan(_uiState.value, snapshot, nowMs)
        if (!needsBackfillFetch(server, plan)) return
        historyFetchJob?.cancel()
        historyFetchJob = viewModelScope.launch {
            ensureHistoryBackfill(server, snapshot, nowMs)
        }
    }

    private fun buildPredictionConfigKey(snapshot: TelemetrySnapshot): String {
        val feedKey = "${snapshot.source}:${snapshot.device_id}"
        val probesPart = snapshot.probes.joinToString(",") { p ->
            "${p.id}:${p.name}:${p.food_type.orEmpty()}:${p.target_temp_c ?: ""}:${p.target_ambient_c ?: ""}:${p.known_thickness_mm ?: ""}:${p.prediction_started_at.orEmpty()}:${p.resting_started_at.orEmpty()}"
        }
        return "$feedKey|$probesPart"
    }

    internal fun maybeRefitPredictions(nowMs: Long, force: Boolean = false) {
        val state = _uiState.value
        val snapshot = state.snapshot ?: return
        val probes = snapshot.probes
        if (probes.isEmpty()) {
            if (state.predictionFit != null) {
                _uiState.update { it.copy(predictionFit = null, predictionsByProbe = emptyMap()) }
            }
            return
        }

        val configKey = buildPredictionConfigKey(snapshot)
        val existing = state.predictionFit
        val shouldRefit = force ||
            existing == null ||
            existing.configKey != configKey ||
            existing.serverHistoryVersion != state.serverHistoryVersion ||
            nowMs - existing.fitTimeMs >= PREDICTION_REFIT_INTERVAL_MS

        if (!shouldRefit) return

        val sourceHistory = mergeHistoryWindow(
            serverSnapshots = state.serverHistorySnapshots,
            liveHistory = state.rollingHistory,
            windowMs = PREDICTION_HISTORY_WINDOW_MS,
            nowMs = nowMs,
            maxPoints = 900,
        ).snapshots

        val predictions = probes.map { probe ->
            predictProbe(sourceHistory, probe, nowMs)
        }
        val window = computePredictionWindow(predictions, nowMs)
        val nextFit = PredictionFit(
            fitTimeMs = nowMs,
            predictions = predictions,
            window = window,
            configKey = configKey,
            serverHistoryVersion = state.serverHistoryVersion,
        )
        _uiState.update {
            it.copy(
                predictionFit = nextFit,
                predictionsByProbe = predictions.associateBy { pred -> pred.probeId },
            )
        }
        if (state.alertsEnabled) {
            CookAlertCoordinator.evaluatePredictions(
                predictions = predictions,
                nowMs = nowMs,
                unit = state.endpointConfig.unit,
            )
        }
    }

    private suspend fun refreshSnapshotNow(server: ConnectedServer) {
        val nowMs = System.currentTimeMillis()
        val snapshot = apiClient.fetchTelemetry(server.baseUrl)
        _uiState.update { state ->
            state.copy(
                snapshot = snapshot,
                rollingHistory = recordSnapshot(state.rollingHistory, snapshot),
                isStale = false,
            )
        }
        ensureHistoryBackfill(server, snapshot, nowMs)
        maybeRefitPredictions(nowMs, force = true)
    }

    private suspend fun runMonitorLoop() {
        while (viewModelScope.isActive) {
            val currentServer = _uiState.value.connectedServer
            if (currentServer == null) {
                val found = performDiscovery(previousServer = null)
                if (found == null) {
                    delay(timing.offlineRetryDelayMs)
                    continue
                }
                delay(timing.pollIntervalMs)
                continue
            }

            // Periodically check whether an internal server came back while on external fallback.
            val nowMs = System.currentTimeMillis()
            if (currentServer.tier == ConnectionTier.EXTERNAL &&
                nowMs - lastUpgradeProbeElapsedMs >= timing.internalUpgradeIntervalMs
            ) {
                lastUpgradeProbeElapsedMs = nowMs
                val internalEntries = EndpointNormalizer.parseInternalHosts(
                    _uiState.value.endpointConfig.internalHostsText,
                )
                val upgraded = try {
                    discoveryClient.probeInternalUpgrade(internalEntries)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (upgraded != null) {
                    consecutiveFailures = 0
                    pollCounter = 0
                    resetHistoryFetchTracking()
                    _uiState.update {
                        it.copy(
                            connectionState = ConnectionUiState.Connected(upgraded),
                            statusMessage = "Switched back to internal server.",
                            publicActiveCook = null,
                        )
                    }
                    pollOnce(upgraded)
                    delay(timing.pollIntervalMs)
                    continue
                }
            }

            val ok = pollOnce(currentServer)
            if (ok) {
                consecutiveFailures = 0
            } else {
                consecutiveFailures += 1
                if (consecutiveFailures >= timing.maxConsecutiveFailures) {
                    consecutiveFailures = 0
                    pollCounter = 0
                    performDiscovery(previousServer = currentServer)
                }
            }

            val delayMs = if (_uiState.value.connectedServer == null) {
                timing.offlineRetryDelayMs
            } else {
                timing.pollIntervalMs
            }
            delay(delayMs)
        }
    }

    internal suspend fun performDiscovery(previousServer: ConnectedServer?): ConnectedServer? {
        val config = _uiState.value.endpointConfig
        val internalEntries = EndpointNormalizer.parseInternalHosts(config.internalHostsText)
        val result = try {
            discoveryClient.discover(internalEntries, config.externalUrl)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            DiscoveryResult.Unreachable(emptyList())
        }

        return when (result) {
            is DiscoveryResult.Connected -> {
                if (result.server.tier == ConnectionTier.EXTERNAL) {
                    lastUpgradeProbeElapsedMs = System.currentTimeMillis()
                }
                val isFailover = previousServer != null && previousServer.baseUrl != result.server.baseUrl
                if (isFailover) {
                    resetHistoryFetchTracking()
                }
                _uiState.update {
                    it.copy(
                        connectionState = ConnectionUiState.Connected(result.server),
                        latestAttempts = result.attempts,
                        statusMessage = when {
                            isFailover && result.server.tier == ConnectionTier.EXTERNAL ->
                                "Internal server unreachable. Switched to external read-only feed."
                            isFailover ->
                                "Switched to reachable internal server."
                            else -> null
                        },
                        publicActiveCook = if (result.server.readOnly) it.publicActiveCook else null,
                        sessions = if (result.server.readOnly) emptyList() else it.sessions,
                    )
                }
                pollOnce(result.server)
                if (appUpdateClient.isConfigured) {
                    checkForAppUpdate(manual = false)
                }
                result.server
            }
            is DiscoveryResult.Unreachable -> {
                _uiState.update { state ->
                    state.copy(
                        connectionState = ConnectionUiState.Disconnected(
                            attempts = result.attempts,
                            lastServer = previousServer,
                        ),
                        latestAttempts = result.attempts,
                        isStale = state.snapshot != null,
                        statusMessage = "No configured ThermIQ server responded. Retrying automatically…",
                    )
                }
                null
            }
        }
    }

    internal suspend fun pollOnce(server: ConnectedServer): Boolean {
        return try {
            val nowMs = System.currentTimeMillis()
            val snapshot = apiClient.fetchTelemetry(server.baseUrl)
            pollCounter += 1
            val shouldFetchMetadata = pollCounter == 1 ||
                pollCounter % timing.metadataEveryNPolls == 0

            var nextPublicCook = _uiState.value.publicActiveCook
            var nextSessions = _uiState.value.sessions

            if (shouldFetchMetadata) {
                try {
                    if (server.readOnly) {
                        nextPublicCook = apiClient.fetchPublicActiveCook(server.baseUrl)
                    } else {
                        nextSessions = apiClient.fetchSessions(server)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Metadata failure should not tear down a healthy live telemetry stream.
                }
            }

            _uiState.update { state ->
                val resolvedChannel = when (val ch = state.chartChannel) {
                    is ChartChannel.ShaftProfile -> {
                        if (snapshot.probes.any { it.id == ch.probeId }) ch else ChartChannel.FoodCore
                    }
                    else -> ch
                }
                state.copy(
                    snapshot = snapshot,
                    rollingHistory = recordSnapshot(state.rollingHistory, snapshot),
                    chartChannel = resolvedChannel,
                    publicActiveCook = nextPublicCook,
                    sessions = nextSessions,
                    isStale = false,
                )
            }
            ensureHistoryBackfill(server, snapshot, nowMs)
            maybeRefitPredictions(nowMs, force = false)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            _uiState.update { state ->
                state.copy(
                    isStale = state.snapshot != null,
                    statusMessage = "Telemetry refresh failed. Checking connection…",
                )
            }
            false
        }
    }

    companion object {
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

        fun factory(
            settingsRepository: EndpointSettingsRepository,
            discoveryClient: ServerDiscoveryClient = ServerDiscoveryClient(),
            apiClient: ThermIqApiClient = ThermIqApiClient(),
            appUpdateClient: AppUpdateClient = AppUpdateClient(),
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ThermIqViewModel(
                    settingsRepository = settingsRepository,
                    discoveryClient = discoveryClient,
                    apiClient = apiClient,
                    appUpdateClient = appUpdateClient,
                ) as T
            }
        }
    }
}
