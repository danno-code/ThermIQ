package com.thermiq.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.thermiq.android.data.EndpointConfig
import com.thermiq.android.data.EndpointSettingsRepository
import com.thermiq.android.model.CookSessionDto
import com.thermiq.android.model.ProbePreferenceDto
import com.thermiq.android.model.ProbePredictionPatch
import com.thermiq.android.model.PublicActiveCook
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.parseUtcInstant
import com.thermiq.android.network.CandidateAttempt
import com.thermiq.android.network.ConnectedServer
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.network.DiscoveryResult
import com.thermiq.android.network.EndpointNormalizer
import com.thermiq.android.network.ReadOnlyServerException
import com.thermiq.android.network.ServerDiscoveryClient
import com.thermiq.android.network.ThermIqApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ChartChannel {
    FOOD_CORE,
    AMBIENT,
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
    val maxHistorySamples: Int = 180,
)

data class DashboardUiState(
    val connectionState: ConnectionUiState = ConnectionUiState.Discovering,
    val isStale: Boolean = false,
    val statusMessage: String? = null,
    val snapshot: TelemetrySnapshot? = null,
    val rollingHistory: List<TelemetrySnapshot> = emptyList(),
    val chartChannel: ChartChannel = ChartChannel.FOOD_CORE,
    val publicActiveCook: PublicActiveCook? = null,
    val sessions: List<CookSessionDto> = emptyList(),
    val endpointConfig: EndpointConfig,
    val defaultConfig: EndpointConfig,
    val latestAttempts: List<CandidateAttempt> = emptyList(),
    val actionFeedback: String? = null,
    val isActionBusy: Boolean = false,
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
}

class ThermIqViewModel(
    private val settingsRepository: EndpointSettingsRepository,
    private val discoveryClient: ServerDiscoveryClient,
    private val apiClient: ThermIqApiClient,
    private val timing: TimingConfig = TimingConfig(),
    autoStart: Boolean = true,
) : ViewModel() {
    private val initialConfig = settingsRepository.load()
    private val _uiState = MutableStateFlow(
        DashboardUiState(
            endpointConfig = initialConfig,
            defaultConfig = settingsRepository.defaults(),
        ),
    )
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private var monitorJob: Job? = null
    private var consecutiveFailures = 0
    private var pollCounter = 0
    private var lastUpgradeProbeElapsedMs = 0L

    init {
        if (autoStart) {
            startMonitoring()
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

    fun setChartChannel(channel: ChartChannel) {
        _uiState.update { it.copy(chartChannel = channel) }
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
        _uiState.update {
            it.copy(
                endpointConfig = updated,
                rollingHistory = emptyList(),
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
        )
        settingsRepository.save(defaults)
        _uiState.update {
            it.copy(
                endpointConfig = defaults,
                rollingHistory = emptyList(),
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

    private suspend fun refreshSnapshotNow(server: ConnectedServer) {
        val snapshot = apiClient.fetchTelemetry(server.baseUrl)
        _uiState.update { state ->
            state.copy(
                snapshot = snapshot,
                rollingHistory = appendSnapshot(state.rollingHistory, snapshot, timing.maxHistorySamples),
                isStale = false,
            )
        }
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
                state.copy(
                    snapshot = snapshot,
                    rollingHistory = appendSnapshot(
                        state.rollingHistory,
                        snapshot,
                        timing.maxHistorySamples,
                    ),
                    publicActiveCook = nextPublicCook,
                    sessions = nextSessions,
                    isStale = false,
                )
            }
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
        fun appendSnapshot(
            history: List<TelemetrySnapshot>,
            next: TelemetrySnapshot,
            maxSamples: Int,
        ): List<TelemetrySnapshot> {
            val existingIndex = history.indexOfLast { it.observed_at == next.observed_at }
            val updated = if (existingIndex >= 0) {
                history.toMutableList().apply { set(existingIndex, next) }
            } else {
                history + next
            }
            val sorted = updated.sortedBy { parseUtcInstant(it.observed_at)?.toEpochMilli() ?: Long.MIN_VALUE }
            return if (sorted.size > maxSamples) sorted.takeLast(maxSamples) else sorted
        }

        fun factory(
            settingsRepository: EndpointSettingsRepository,
            discoveryClient: ServerDiscoveryClient = ServerDiscoveryClient(),
            apiClient: ThermIqApiClient = ThermIqApiClient(),
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ThermIqViewModel(
                    settingsRepository = settingsRepository,
                    discoveryClient = discoveryClient,
                    apiClient = apiClient,
                ) as T
            }
        }
    }
}
