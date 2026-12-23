package com.thermiq.android.ui

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import com.thermiq.android.alerts.CookAlertEvent
import com.thermiq.android.alerts.CookAlertKind
import com.thermiq.android.model.CookMilestoneDto
import com.thermiq.android.model.parseUtcInstant
import com.thermiq.android.prediction.HandleHeatLevel
import com.thermiq.android.prediction.ProbeCookInsights
import com.thermiq.android.prediction.computeProbeCookInsights
import com.thermiq.android.prediction.formatMinutesCompact
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.CookSessionDto
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.PublicActiveCook
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.batteryStatus
import com.thermiq.android.model.foodProfileLabel
import com.thermiq.android.model.formatCookerTemperature
import com.thermiq.android.model.formatLocalDateTime
import com.thermiq.android.model.formatLocalHourMinute
import com.thermiq.android.model.formatLocalTime
import com.thermiq.android.model.formatTargetTemperature
import com.thermiq.android.model.formatTemperature
import com.thermiq.android.model.hasStartedOnHeat
import com.thermiq.android.model.isProbeResting
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.ProbePredictionStatus
import com.thermiq.android.prediction.formatPredictionSummary
import com.thermiq.android.ui.theme.ThermIqColors
import com.thermiq.android.update.AppUpdateUiState

internal fun computeProbeGridColumns(
    screenWidthDp: Int,
    smallestScreenWidthDp: Int,
    isLandscape: Boolean,
    probeCount: Int,
): Int {
    if (probeCount <= 1) return 1
    val maxColumns = when {
        smallestScreenWidthDp >= 600 && isLandscape && screenWidthDp >= 840 -> 4
        screenWidthDp >= 600 -> 2
        else -> 1
    }
    return minOf(maxColumns, probeCount)
}

@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onUnitChange: (TemperatureUnit) -> Unit,
    onChartModeChange: (ChartMode) -> Unit,
    onChartWindowChange: (String) -> Unit,
    onChartChannelChange: (ChartChannel) -> Unit,
    onEnableEyeChartModesChange: (Boolean) -> Unit,
    onPlotEyeChartChange: (Boolean) -> Unit,
    onActiveCookOnlyChange: (Boolean) -> Unit,
    onAlertsEnabledChange: (Boolean) -> Unit,
    onKeepScreenAwakeChange: (Boolean) -> Unit,
    onDismissAlert: (String) -> Unit,
    onCheckForUpdate: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onDismissUpdateBanner: () -> Unit,
    onEnsureShaftHistory: (Int) -> Unit,
    onStartAllOnHeat: () -> Unit,
    onReconnect: () -> Unit,
    onDebugModeChange: (Boolean) -> Unit,
    onToggleProbeCollapsed: (String) -> Unit,
    onSetAllProbesCollapsed: (Boolean) -> Unit,
    onSaveEndpoints: (internalHostsText: String, externalUrl: String) -> Unit,
    onResetEndpoints: () -> Unit,
    onStartCook: (String) -> Unit,
    onFinishCook: () -> Unit,
    onUpdateProbeTarget: (
        probeId: String,
        foodType: String?,
        targetTempC: Double?,
        targetAmbientC: Double?,
        applyCookerToAll: Boolean,
        minAmbientC: Double?,
        maxAmbientC: Double?,
        milestones: List<CookMilestoneDto>,
    ) -> Unit,
    onStartProbeOnHeat: (String) -> Unit,
    onRestProbe: (String) -> Unit,
    onResumeProbe: (String) -> Unit,
    onClearProbeOnHeat: (String) -> Unit,
    onRenameProbe: (probeId: String, newName: String) -> Unit,
    onDismissFeedback: () -> Unit,
) {
    var showSettings by remember { mutableStateOf(false) }
    var showTravelProvisioning by remember { mutableStateOf(false) }
    var showPartyShare by remember { mutableStateOf(false) }
    var targetProbe by remember { mutableStateOf<ProbeInfo?>(null) }
    var renameProbe by remember { mutableStateOf<ProbeInfo?>(null) }
    var sensorPlotProbeId by remember { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    LaunchedEffect(state.endpointConfig.keepScreenAwake) {
        view.keepScreenOn = state.endpointConfig.keepScreenAwake
    }

    LaunchedEffect(state.actionFeedback) {
        val message = state.actionFeedback ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        onDismissFeedback()
    }

    Scaffold(
        containerColor = ThermIqColors.Background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                TopBar(
                    unit = state.endpointConfig.unit,
                    alertsEnabled = state.alertsEnabled,
                    onUnitChange = onUnitChange,
                    onToggleAlerts = { onAlertsEnabledChange(!state.alertsEnabled) },
                    onOpenPartyShare = { showPartyShare = true },
                    onOpenSettings = { showSettings = true },
                )
            }

            item {
                ConnectionStatusPillRow(
                    state = state,
                    onReconnect = onReconnect,
                    onOpenSettings = { showSettings = true },
                )
            }

            // Self-hosted OTA app update banner (non-intrusive; never auto-restarts mid-cook)
            when (val updateState = state.appUpdateState) {
                is AppUpdateUiState.Available -> if (!updateState.dismissed) {
                    item {
                        AppUpdateBannerCard(
                            title = "Update available: v${updateState.manifest.version_name}",
                            body = updateState.manifest.release_notes.ifBlank {
                                "Download and install the latest signed ThermIQ build from your server."
                            },
                            primaryLabel = "Update",
                            onPrimary = onDownloadUpdate,
                            onDismiss = onDismissUpdateBanner,
                        )
                    }
                }
                is AppUpdateUiState.Downloading -> {
                    item {
                        Surface(
                            color = ThermIqColors.TealContainer,
                            border = BorderStroke(1.dp, ThermIqColors.TealBorder),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "Downloading v${updateState.manifest.version_name}… ${updateState.progressPct}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = ThermIqColors.TealText,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                LinearProgressIndicator(
                                    progress = { updateState.progressPct / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ThermIqColors.Teal,
                                    trackColor = ThermIqColors.Background,
                                )
                            }
                        }
                    }
                }
                is AppUpdateUiState.AwaitingInstallPermission -> {
                    item {
                        AppUpdateBannerCard(
                            title = "Allow installs to finish v${updateState.manifest.version_name}",
                            body = "Enable 'Install unknown apps' for ThermIQ, then return here to complete the update.",
                            primaryLabel = "Install",
                            onPrimary = onDownloadUpdate,
                            onDismiss = null,
                        )
                    }
                }
                is AppUpdateUiState.Error -> {
                    item {
                        AppUpdateBannerCard(
                            title = "Update error",
                            body = updateState.message,
                            primaryLabel = if (updateState.manifest != null) "Retry" else "Check again",
                            onPrimary = if (updateState.manifest != null) onDownloadUpdate else onCheckForUpdate,
                            onDismiss = onDismissUpdateBanner,
                            isError = true,
                        )
                    }
                }
                else -> Unit
            }

            // In-app cook alerts (mirrored from foreground prediction and SSE background service)
            if (state.activeAlerts.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.activeAlerts.forEach { evt ->
                            CookAlertBannerCard(
                                event = evt,
                                onDismiss = { onDismissAlert(evt.id) },
                            )
                        }
                    }
                }
            }

            // Read-only external boundary banner
            if (state.connectedServer?.readOnly == true) {
                item {
                    BannerCard(
                        background = ThermIqColors.ExternalBlueBg,
                        border = ThermIqColors.ExternalBlueBorder,
                        textColor = ThermIqColors.ExternalBlueText,
                        text = "Read-only external feed · Live probes and active cook are available; editing controls are disabled.",
                        leadingLock = true,
                    )
                }
            }

            // Simulator provenance banner (AGENTS.md: always visibly labeled regardless of debug mode)
            if (state.snapshot?.isSimulated == true) {
                item {
                    BannerCard(
                        background = ThermIqColors.AmberBg,
                        border = ThermIqColors.AmberBorder,
                        textColor = ThermIqColors.AmberText,
                        text = "SIMULATOR · Synthetic probe readings",
                    )
                }
            }

            // Offline or stale warning banner
            if (state.connectionState is ConnectionUiState.Disconnected || state.isStale) {
                item {
                    val lastSample = state.snapshot?.observed_at?.let { " Last sample ${formatLocalTime(it)}." }.orEmpty()
                    val bannerText = when (state.connectionState) {
                        is ConnectionUiState.Disconnected ->
                            "Offline · No configured ThermIQ server responded.$lastSample"
                        else ->
                            "Stale readings · Telemetry refresh failed, retrying automatically.$lastSample"
                    }
                    Surface(
                        color = ThermIqColors.ErrorBg,
                        border = BorderStroke(1.dp, ThermIqColors.ErrorBorder),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = bannerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.ErrorText,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = onReconnect) {
                                    Text("Retry now")
                                }
                                OutlinedButton(onClick = { showSettings = true }) {
                                    Text("Settings")
                                }
                            }
                        }
                    }
                }
            }

            // Discovering indicator before first snapshot
            if (state.connectionState is ConnectionUiState.Discovering && state.snapshot == null) {
                item {
                    Surface(
                        color = ThermIqColors.Surface,
                        border = BorderStroke(1.dp, ThermIqColors.Border),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = ThermIqColors.Teal,
                            )
                            Text(
                                text = "Finding your ThermIQ server (internal:8080 → external:8081)…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ThermIqColors.TextSecondary,
                            )
                        }
                    }
                }
            }

            // Probe dashboard cards
            state.snapshot?.let { snapshot ->
                val allCollapsed = snapshot.probes.isNotEmpty() &&
                    snapshot.probes.all { it.id in state.collapsedProbeIds }

                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Probes",
                                style = MaterialTheme.typography.titleLarge,
                                color = ThermIqColors.TextPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                            val subtitle = if (state.debugMode) {
                                "${snapshot.sourceLabel} · ${snapshot.device_id} · ${formatLocalTime(snapshot.observed_at)}"
                            } else {
                                "${snapshot.sourceLabel} · ${formatLocalTime(snapshot.observed_at)}"
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextSecondary,
                            )
                        }
                        if (snapshot.probes.isNotEmpty()) {
                            TextButton(
                                onClick = { onSetAllProbesCollapsed(!allCollapsed) },
                            ) {
                                Text(
                                    text = if (allCollapsed) "Expand all" else "Collapse all",
                                    color = ThermIqColors.Teal,
                                )
                            }
                        }
                    }
                }

                if (snapshot.probes.isEmpty()) {
                    item {
                        Text(
                            text = "No probes discovered yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ThermIqColors.TextSecondary,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                } else {
                    val mergedHistory = (state.serverHistorySnapshots + state.rollingHistory)
                    val renderProbe: @Composable (Int, ProbeInfo, Modifier) -> Unit = { idx, probe, mod ->
                        val probeReadings = snapshot.readings.filter { it.probe_id == probe.id }
                        val pred = state.predictionsByProbe[probe.id]
                        val startedMs = probe.prediction_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
                        val restingMs = probe.resting_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
                        val isResting = isProbeResting(probe) || (startedMs != null && pred?.state == ProbePredictionStatus.RESTING)
                        val insights = computeProbeCookInsights(
                            probeReadings = probeReadings,
                            historySnapshots = mergedHistory,
                            probeId = probe.id,
                            foodType = probe.food_type,
                            targetTempC = probe.target_temp_c,
                            knownThicknessMm = probe.known_thickness_mm,
                            startedAtMs = startedMs,
                            restingStartedAtMs = restingMs,
                            isResting = isResting,
                            predictedRemainingMs = pred?.remainingMs,
                            submergedShaftCount = pred?.submergedShaftCount ?: 0,
                        )
                        Box(modifier = mod) {
                            ProbeCard(
                                probe = probe,
                                readings = probeReadings,
                                accentColor = ThermIqColors.ProbePalette[idx % ThermIqColors.ProbePalette.size],
                                unit = state.endpointConfig.unit,
                                readOnly = state.isReadOnly,
                                debugMode = state.debugMode,
                                collapsed = probe.id in state.collapsedProbeIds,
                                actionBusy = state.isActionBusy,
                                prediction = pred,
                                insights = insights,
                                onToggleCollapsed = { onToggleProbeCollapsed(probe.id) },
                                onEditTarget = { targetProbe = probe },
                                onStartOnHeat = { onStartProbeOnHeat(probe.id) },
                                onRest = { onRestProbe(probe.id) },
                                onResumeOnHeat = { onResumeProbe(probe.id) },
                                onClearOnHeat = { onClearProbeOnHeat(probe.id) },
                                onOpenSensorPlot = { sensorPlotProbeId = probe.id },
                                onRename = { renameProbe = probe },
                            )
                        }
                    }

                    val columns = computeProbeGridColumns(
                        screenWidthDp = configuration.screenWidthDp,
                        smallestScreenWidthDp = configuration.smallestScreenWidthDp,
                        isLandscape = isLandscape,
                        probeCount = snapshot.probes.size,
                    )
                    if (columns > 1) {
                        val rows = snapshot.probes.withIndex().toList().chunked(columns)
                        rows.forEachIndexed { rowIdx, rowItems ->
                            item(key = "probe_row_${columns}_$rowIdx") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    rowItems.forEach { (idx, probe) ->
                                        renderProbe(idx, probe, Modifier.weight(1f))
                                    }
                                    repeat(columns - rowItems.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    } else {
                        snapshot.probes.forEachIndexed { idx, probe ->
                            item(key = "probe_${probe.id}") {
                                renderProbe(idx, probe, Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }

            // Rolling temperature chart
            if (state.rollingHistory.isNotEmpty() || state.serverHistorySnapshots.isNotEmpty()) {
                item {
                    RollingTemperatureChart(
                        liveHistory = state.rollingHistory,
                        serverHistory = state.serverHistorySnapshots,
                        serverBucketSeconds = state.serverBucketSeconds,
                        mode = state.effectiveChartMode,
                        selectedWindow = state.chartWindow,
                        channel = state.chartChannel,
                        unit = state.endpointConfig.unit,
                        readOnly = state.isReadOnly,
                        enableEyeChartModes = state.enableEyeChartModes,
                        plotEyeChart = state.plotEyeChart,
                        activeCookOnly = state.activeCookOnly,
                        predictionFit = state.predictionFit,
                        actionBusy = state.isActionBusy,
                        onModeChange = onChartModeChange,
                        onWindowChange = onChartWindowChange,
                        onChannelChange = onChartChannelChange,
                        onPlotEyeChartChange = onPlotEyeChartChange,
                        onActiveCookOnlyChange = onActiveCookOnlyChange,
                        onStartAllOnHeat = onStartAllOnHeat,
                    )
                }
            }

            // Active cook & session controls
            if (state.connectedServer != null) {
                if (state.isReadOnly) {
                    item {
                        ReadOnlyActiveCookCard(cook = state.publicActiveCook)
                    }
                } else {
                    item {
                        OwnerSessionsCard(
                            sessions = state.sessions,
                            busy = state.isActionBusy,
                            onStartCook = onStartCook,
                            onFinishCook = onFinishCook,
                        )
                    }
                }
            }
        }
    }

    if (showSettings) {
        ConnectionSettingsSheet(
            config = state.endpointConfig,
            isDisconnected = state.connectionState is ConnectionUiState.Disconnected,
            latestAttempts = state.latestAttempts,
            appUpdateState = state.appUpdateState,
            appUpdateConfigured = state.appUpdateConfigured,
            onDismiss = { showSettings = false },
            onDebugModeChange = onDebugModeChange,
            onEnableEyeChartModesChange = onEnableEyeChartModesChange,
            onAlertsEnabledChange = onAlertsEnabledChange,
            onKeepScreenAwakeChange = onKeepScreenAwakeChange,
            onCheckForUpdate = onCheckForUpdate,
            onDownloadUpdate = onDownloadUpdate,
            onOpenTravelProvisioning = {
                showSettings = false
                showTravelProvisioning = true
            },
            onOpenPartyShare = {
                showSettings = false
                showPartyShare = true
            },
            onSave = { internalText, externalText ->
                showSettings = false
                onSaveEndpoints(internalText, externalText)
            },
            onResetDefaults = {
                showSettings = false
                onResetEndpoints()
            },
        )
    }

    if (showPartyShare) {
        PartyShareSheet(
            externalUrl = state.endpointConfig.externalUrl,
            onDismiss = { showPartyShare = false },
        )
    }

    if (showTravelProvisioning) {
        RelayProvisioningSheet(
            onDismiss = { showTravelProvisioning = false },
        )
    }

    targetProbe?.let { probe ->
        ProbeTargetDialog(
            probe = probe,
            probeCount = state.snapshot?.probes?.size ?: 1,
            unit = state.endpointConfig.unit,
            onDismiss = { targetProbe = null },
            onSave = { foodType, targetTempC, targetAmbientC, applyCookerToAll, minAmbientC, maxAmbientC, milestones ->
                targetProbe = null
                onUpdateProbeTarget(probe.id, foodType, targetTempC, targetAmbientC, applyCookerToAll, minAmbientC, maxAmbientC, milestones)
            },
        )
    }

    renameProbe?.let { probe ->
        RenameProbeDialog(
            probe = probe,
            onDismiss = { renameProbe = null },
            onSave = { newName ->
                renameProbe = null
                onRenameProbe(probe.id, newName)
            },
        )
    }

    sensorPlotProbeId?.let { activeId ->
        val activeProbe = state.snapshot?.probes?.firstOrNull { it.id == activeId }
        if (activeProbe != null) {
            ProbeSensorPopoverDialog(
                probe = activeProbe,
                liveHistory = state.rollingHistory,
                serverHistory = state.serverHistorySnapshots,
                serverBucketSeconds = state.serverBucketSeconds,
                unit = state.endpointConfig.unit,
                initialWindowId = state.chartWindow.id,
                prediction = state.predictionsByProbe[activeProbe.id],
                onEnsureShaftHistory = onEnsureShaftHistory,
                onDismiss = { sensorPlotProbeId = null },
            )
        }
    }
}

@Composable
private fun TopBar(
    unit: TemperatureUnit,
    alertsEnabled: Boolean,
    onUnitChange: (TemperatureUnit) -> Unit,
    onToggleAlerts: () -> Unit,
    onOpenPartyShare: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = ThermIqColors.TextPrimary, fontWeight = FontWeight.Bold)) {
                    append("Therm")
                }
                withStyle(SpanStyle(color = ThermIqColors.Teal, fontWeight = FontWeight.Bold)) {
                    append("IQ")
                }
            },
            fontSize = 24.sp,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = onOpenPartyShare,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.QrCode2,
                    contentDescription = "Share Party Board QR",
                    tint = ThermIqColors.TextSecondary,
                )
            }

            IconButton(
                onClick = onToggleAlerts,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = if (alertsEnabled) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsOff,
                    contentDescription = if (alertsEnabled) "Cook alerts enabled" else "Cook alerts muted",
                    tint = if (alertsEnabled) ThermIqColors.Teal else ThermIqColors.TextMuted,
                )
            }

            Row(
                modifier = Modifier
                    .border(1.dp, ThermIqColors.Border, RoundedCornerShape(9.dp))
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TemperatureUnit.entries.forEach { option ->
                    val selected = option == unit
                    Box(
                        modifier = Modifier
                            .background(
                                if (selected) ThermIqColors.TealContainer else Color.Transparent,
                                RoundedCornerShape(6.dp),
                            )
                            .clickable { onUnitChange(option) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = option.symbol,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) ThermIqColors.TealText else ThermIqColors.TextSecondary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = "Server settings",
                    tint = ThermIqColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun CookAlertBannerCard(
    event: CookAlertEvent,
    onDismiss: () -> Unit,
) {
    val (bg, border, textColor) = when (event.kind) {
        CookAlertKind.TARGET_REACHED -> Triple(ThermIqColors.TealContainer, ThermIqColors.TealBorder, ThermIqColors.TealText)
        CookAlertKind.HEADS_UP, CookAlertKind.AMBIENT_LOW, CookAlertKind.MILESTONE_REACHED ->
            Triple(ThermIqColors.AmberBg, ThermIqColors.AmberBorder, ThermIqColors.AmberText)
        CookAlertKind.PROBE_OFFLINE, CookAlertKind.PROBE_OVERHEAT, CookAlertKind.AMBIENT_HIGH ->
            Triple(ThermIqColors.ErrorBg, ThermIqColors.ErrorBorder, ThermIqColors.ErrorText)
    }
    Surface(
        color = bg,
        border = BorderStroke(1.dp, border),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                )
                Text(
                    text = event.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.9f),
                )
            }
            TextButton(onClick = onDismiss) {
                Text("Dismiss", color = textColor)
            }
        }
    }
}

@Composable
private fun ConnectionStatusPillRow(
    state: DashboardUiState,
    onReconnect: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val (label, bg, border, textColor) = when (val conn = state.connectionState) {
        ConnectionUiState.Discovering ->
            Quad("DISCOVERING…", ThermIqColors.SurfaceElevated, ThermIqColors.Border, ThermIqColors.TextSecondary)
        is ConnectionUiState.Connected -> when {
            conn.server.tier == ConnectionTier.INTERNAL && !conn.server.readOnly ->
                Quad("INTERNAL · Read/Write", ThermIqColors.TealContainer, ThermIqColors.TealBorder, ThermIqColors.TealText)
            conn.server.tier == ConnectionTier.EXTERNAL ->
                Quad("EXTERNAL · Read-only", ThermIqColors.ExternalBlueBg, ThermIqColors.ExternalBlueBorder, ThermIqColors.ExternalBlueText)
            else ->
                Quad("INTERNAL · Read-only", ThermIqColors.ExternalBlueBg, ThermIqColors.ExternalBlueBorder, ThermIqColors.ExternalBlueText)
        }
        is ConnectionUiState.Disconnected ->
            Quad("OFFLINE", ThermIqColors.ErrorBg, ThermIqColors.ErrorBorder, ThermIqColors.ErrorText)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .background(bg, RoundedCornerShape(999.dp))
                    .border(1.dp, border, RoundedCornerShape(999.dp))
                    .clickable { onOpenSettings() }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = textColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (state.snapshot?.isTravelRelay == true) {
                Box(
                    modifier = Modifier
                        .background(ThermIqColors.AmberBg, RoundedCornerShape(999.dp))
                        .border(1.dp, ThermIqColors.AmberBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = "Travel relay",
                        style = MaterialTheme.typography.labelMedium,
                        color = ThermIqColors.AmberText,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        IconButton(
            onClick = onReconnect,
            modifier = Modifier.size(34.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = "Reconnect",
                tint = ThermIqColors.TextSecondary,
            )
        }
    }
}

private data class Quad(
    val first: String,
    val second: Color,
    val third: Color,
    val fourth: Color,
)

@Composable
private fun AppUpdateBannerCard(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    onDismiss: (() -> Unit)?,
    isError: Boolean = false,
) {
    val bg = if (isError) ThermIqColors.ErrorBg else ThermIqColors.TealContainer
    val border = if (isError) ThermIqColors.ErrorBorder else ThermIqColors.TealBorder
    val textColor = if (isError) ThermIqColors.ErrorText else ThermIqColors.TealText
    Surface(
        color = bg,
        border = BorderStroke(1.dp, border),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = textColor,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.9f),
                )
            }
            if (onDismiss != null) {
                TextButton(onClick = onDismiss) {
                    Text("Later", color = textColor.copy(alpha = 0.85f))
                }
            }
            Button(
                onClick = onPrimary,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isError) ThermIqColors.ErrorBorder else ThermIqColors.Teal,
                    contentColor = ThermIqColors.Background,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(primaryLabel, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun BannerCard(
    background: Color,
    border: Color,
    textColor: Color,
    text: String,
    leadingLock: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(10.dp))
            .border(1.dp, border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (leadingLock) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = textColor,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = textColor,
            fontWeight = FontWeight.Medium,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProbeCard(
    probe: ProbeInfo,
    readings: List<SensorReading>,
    accentColor: Color,
    unit: TemperatureUnit,
    readOnly: Boolean,
    debugMode: Boolean,
    collapsed: Boolean,
    actionBusy: Boolean,
    prediction: ProbePrediction?,
    insights: ProbeCookInsights,
    onToggleCollapsed: () -> Unit,
    onEditTarget: () -> Unit,
    onStartOnHeat: () -> Unit,
    onRest: () -> Unit,
    onResumeOnHeat: () -> Unit,
    onClearOnHeat: () -> Unit,
    onOpenSensorPlot: () -> Unit,
    onRename: () -> Unit,
) {
    val core = readings.firstOrNull { it.sensor_type == "food_core" }
    val ambient = readings.firstOrNull { it.sensor_type == "ambient" }
    val shafts = readings
        .filter { it.sensor_type == "internal_shaft" }
        .sortedBy { it.sensor_index ?: Int.MAX_VALUE }
    val battery = batteryStatus(readings.firstOrNull { it.sensor_type == "battery" })
    val onHeat = hasStartedOnHeat(probe)
    val isResting = isProbeResting(probe) || (onHeat && prediction?.state == ProbePredictionStatus.RESTING)
    val startedTimeLabel = probe.prediction_started_at
        ?.takeIf { onHeat }
        ?.let(::formatLocalHourMinute)
    val restingTimeLabel = probe.resting_started_at
        ?.takeIf { isResting }
        ?.let(::formatLocalHourMinute)

    Surface(
        color = ThermIqColors.Surface,
        border = BorderStroke(1.dp, ThermIqColors.Border),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(accentColor)
                    .padding(top = 3.dp),
            )
            Column(
                modifier = Modifier.padding(
                    horizontal = 14.dp,
                    vertical = if (collapsed) 10.dp else 12.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(if (collapsed) 6.dp else 10.dp),
            ) {
                // Header row (always visible, tappable to collapse/expand)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleCollapsed() },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = probe.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = ThermIqColors.TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (isResting) {
                            Box(
                                modifier = Modifier
                                    .background(ThermIqColors.AmberBg, RoundedCornerShape(6.dp))
                                    .border(1.dp, ThermIqColors.AmberBorder, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "Resting",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ThermIqColors.AmberText,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        } else if (onHeat) {
                            Box(
                                modifier = Modifier
                                    .background(ThermIqColors.TealContainer, RoundedCornerShape(6.dp))
                                    .border(1.dp, ThermIqColors.TealBorder, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "On heat",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ThermIqColors.TealText,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (collapsed && prediction != null && (
                                prediction.state == ProbePredictionStatus.ESTIMATED ||
                                    prediction.state == ProbePredictionStatus.REACHED ||
                                    prediction.state == ProbePredictionStatus.RESTING
                                )
                        ) {
                            Text(
                                text = formatPredictionSummary(prediction, unit),
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TealText,
                            )
                        } else if (collapsed && probe.target_temp_c != null) {
                            Text(
                                text = "→ ${formatTargetTemperature(probe.target_temp_c, unit)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextMuted,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        battery?.let { status ->
                            val badgeBg = when {
                                status.low -> ThermIqColors.ErrorBg
                                status.stale -> ThermIqColors.Background
                                else -> ThermIqColors.SurfaceElevated
                            }
                            val badgeText = when {
                                status.low -> ThermIqColors.ErrorText
                                status.stale -> ThermIqColors.TextMuted
                                else -> ThermIqColors.TextSecondary
                            }
                            Box(
                                modifier = Modifier
                                    .background(badgeBg, RoundedCornerShape(6.dp))
                                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = status.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeText,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        Icon(
                            imageVector = if (collapsed) {
                                Icons.Outlined.KeyboardArrowDown
                            } else {
                                Icons.Outlined.KeyboardArrowUp
                            },
                            contentDescription = if (collapsed) "Expand probe details" else "Collapse probe details",
                            tint = ThermIqColors.TextSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                // Side-by-side Food Core & Ambient row (always visible)
                val coreValue = formatTemperature(core?.temperature_c, core?.quality, unit)
                val ambientValue = formatTemperature(ambient?.temperature_c, ambient?.quality, unit)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Food core",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextSecondary,
                        )
                        Text(
                            text = coreValue,
                            style = if (collapsed) {
                                MaterialTheme.typography.titleLarge
                            } else {
                                MaterialTheme.typography.headlineSmall
                            },
                            color = if (coreValue == "Unavailable") {
                                ThermIqColors.TextMuted
                            } else {
                                ThermIqColors.CoreWarm
                            },
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "Ambient",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextSecondary,
                        )
                        Text(
                            text = ambientValue,
                            style = if (collapsed) {
                                MaterialTheme.typography.titleMedium
                            } else {
                                MaterialTheme.typography.titleLarge
                            },
                            color = if (ambientValue == "Unavailable") {
                                ThermIqColors.TextMuted
                            } else {
                                ThermIqColors.TextPrimary
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                // F2: Handle Overheat Warning (shown even when collapsed if warning/critical)
                insights.handleHeat?.let { heat ->
                    if (heat.level == HandleHeatLevel.CRITICAL || heat.level == HandleHeatLevel.WARNING || (!collapsed && heat.level == HandleHeatLevel.WARM)) {
                        val (hBg, hBorder, hText) = when (heat.level) {
                            HandleHeatLevel.CRITICAL -> Triple(ThermIqColors.ErrorBg, ThermIqColors.ErrorBorder, ThermIqColors.ErrorText)
                            else -> Triple(ThermIqColors.AmberBg, ThermIqColors.AmberBorder, ThermIqColors.AmberText)
                        }
                        val msg = when (heat.level) {
                            HandleHeatLevel.CRITICAL -> "CRITICAL handle temp: ${formatTemperature(heat.tempC, "valid", unit)} — pull from flame!"
                            HandleHeatLevel.WARNING -> "Handle hot: ${formatTemperature(heat.tempC, "valid", unit)}"
                            else -> "Handle warm: ${formatTemperature(heat.tempC, "valid", unit)}"
                        }
                        BannerCard(background = hBg, border = hBorder, textColor = hText, text = msg)
                    }
                }

                // Expanded details
                if (!collapsed) {
                    if (debugMode) {
                        Text(
                            text = "ID: ${probe.id}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                    }

                    if (shafts.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            shafts.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    pair.forEach { shaft ->
                                        val label = shaft.sensor_index?.let { "Shaft ${it + 1}" } ?: "Shaft"
                                        CompactMetricCell(
                                            label = label,
                                            value = formatTemperature(shaft.temperature_c, shaft.quality, unit),
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = ThermIqColors.BorderSubtle)

                    // F6: 1D Radial Meat Cross-Section Cutaway
                    ProbeCrossSectionBar(section = insights.crossSection, unit = unit)

                    // F1: Carryover Peak & Pull-Now Advisor
                    insights.carryover?.takeIf { onHeat }?.let { co ->
                        if (co.isResting) {
                            val peakLabel = formatTargetTemperature(co.observedPeakTempC ?: co.estPeakTempC, unit)
                            val text = if (co.peaked) {
                                "Rest peak: $peakLabel (peaked)"
                            } else {
                                "Est. rest peak: ${formatTargetTemperature(co.estPeakTempC, unit)} (~${formatMinutesCompact(((co.estTimeToPeakMs ?: 0L) / 60_000L).toInt())})"
                            }
                            BannerCard(ThermIqColors.AmberBg, ThermIqColors.AmberBorder, ThermIqColors.AmberText, text)
                        } else if (co.pullNow) {
                            BannerCard(
                                ThermIqColors.TealContainer,
                                ThermIqColors.TealBorder,
                                ThermIqColors.TealText,
                                "Pull now! Est. rest peak ${formatTargetTemperature(co.estPeakTempC, unit)}",
                            )
                        } else if (co.estRiseC >= 0.8 && co.recommendedPullTempC != null) {
                            Text(
                                text = "Pull at ${formatTargetTemperature(co.recommendedPullTempC, unit)} → est. ${formatTargetTemperature(probe.target_temp_c ?: co.estPeakTempC, unit)} peak",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TealText,
                            )
                        }
                    }

                    // F4: USDA Pasteurization Meter
                    insights.pasteurization?.takeIf { onHeat }?.let { past ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = past.standardLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextSecondary,
                            )
                            Text(
                                text = if (past.pasteurized) "100% Safe" else "${past.percent.toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (past.pasteurized) ThermIqColors.TealText else ThermIqColors.CoreWarm,
                            )
                        }
                    }

                    // F5: BBQ Stall Detector
                    insights.stall?.takeIf { it.active }?.let { stall ->
                        val saved = stall.timeSavedMin?.let { " (wrapping saves ~${formatMinutesCompact(it)})" }.orEmpty()
                        BannerCard(ThermIqColors.AmberBg, ThermIqColors.AmberBorder, ThermIqColors.AmberText, "Stall detected · Consider wrapping$saved")
                    }

                    // F10: Custom Milestones Checklist
                    if (probe.milestones.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            probe.milestones.forEach { ms ->
                                val tag = when (ms.kind) {
                                    "temp_c" -> formatTargetTemperature(ms.value, unit)
                                    "elapsed_minutes" -> "@${ms.value.toInt()}m"
                                    else -> "q${ms.value.toInt()}m"
                                }
                                Box(
                                    modifier = Modifier
                                        .background(ThermIqColors.Background, RoundedCornerShape(999.dp))
                                        .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(999.dp))
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = "${ms.label} ($tag)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ThermIqColors.TextSecondary,
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = foodProfileLabel(probe.food_type),
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextSecondary,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "Target: ${formatTargetTemperature(probe.target_temp_c, unit)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextPrimary,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "Cooker: ${formatCookerTemperature(probe.target_ambient_c, unit)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextPrimary,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (isResting) {
                            Text(
                                text = "Off heat · Resting${restingTimeLabel?.let { " · $it" }.orEmpty()}",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.AmberText,
                                fontWeight = FontWeight.SemiBold,
                            )
                        } else if (onHeat && startedTimeLabel != null) {
                            Text(
                                text = "On heat · $startedTimeLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TealText,
                            )
                        }
                        if (prediction != null && probe.target_temp_c != null) {
                            Text(
                                text = "ETA: ${formatPredictionSummary(prediction, unit)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = when (prediction.state) {
                                    ProbePredictionStatus.ESTIMATED,
                                    ProbePredictionStatus.REACHED,
                                    ProbePredictionStatus.RESTING,
                                    -> ThermIqColors.TealText
                                    ProbePredictionStatus.UNREACHABLE,
                                    ProbePredictionStatus.STALLED,
                                    -> ThermIqColors.AmberText
                                    else -> ThermIqColors.TextSecondary
                                },
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenSensorPlot,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("Sensor plot")
                        }
                        if (!readOnly) {
                            if (!onHeat) {
                                Button(
                                    onClick = onStartOnHeat,
                                    enabled = !actionBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = ThermIqColors.TealContainer,
                                        contentColor = ThermIqColors.TealText,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("On heat")
                                }
                            } else if (isResting) {
                                Button(
                                    onClick = onResumeOnHeat,
                                    enabled = !actionBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = ThermIqColors.TealContainer,
                                        contentColor = ThermIqColors.TealText,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("Resume heat")
                                }
                                OutlinedButton(
                                    onClick = onClearOnHeat,
                                    enabled = !actionBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("End cook")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onRest,
                                    enabled = !actionBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("Rest")
                                }
                                OutlinedButton(
                                    onClick = onStartOnHeat,
                                    enabled = !actionBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("Restart")
                                }
                                OutlinedButton(
                                    onClick = onClearOnHeat,
                                    enabled = !actionBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("End cook")
                                }
                            }

                            Button(
                                onClick = onEditTarget,
                                enabled = !actionBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ThermIqColors.SurfaceElevated,
                                    contentColor = ThermIqColors.TextPrimary,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("Target")
                            }

                            if (debugMode) {
                                OutlinedButton(
                                    onClick = onRename,
                                    enabled = !actionBusy,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("Rename")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactMetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(ThermIqColors.Background, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = ThermIqColors.TextSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = if (value == "Unavailable") ThermIqColors.TextMuted else ThermIqColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ReadOnlyActiveCookCard(cook: PublicActiveCook?) {
    Surface(
        color = ThermIqColors.Surface,
        border = BorderStroke(1.dp, ThermIqColors.Border),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Active cook",
                style = MaterialTheme.typography.titleMedium,
                color = ThermIqColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
            )
            if (cook == null) {
                Text(
                    text = "No cook is active. Live readings are still available above.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ThermIqColors.TextSecondary,
                )
            } else {
                Text(
                    text = cook.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = ThermIqColors.TealText,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Started ${formatLocalDateTime(cook.started_at)} · Mode: ${cook.capture_mode}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ThermIqColors.TextSecondary,
                )
            }
            Text(
                text = "Owner controls are disabled while connected to the external read-only feed.",
                style = MaterialTheme.typography.labelSmall,
                color = ThermIqColors.TextMuted,
            )
        }
    }
}

@Composable
private fun OwnerSessionsCard(
    sessions: List<CookSessionDto>,
    busy: Boolean,
    onStartCook: (String) -> Unit,
    onFinishCook: () -> Unit,
) {
    val active = sessions.firstOrNull { it.isActive }
    var nameDraft by remember { mutableStateOf("") }

    Surface(
        color = ThermIqColors.Surface,
        border = BorderStroke(1.dp, ThermIqColors.Border),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Cook sessions",
                style = MaterialTheme.typography.titleMedium,
                color = ThermIqColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
            )

            if (active != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
                        .border(1.dp, ThermIqColors.TealBorder, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Active: ${active.name}",
                        style = MaterialTheme.typography.bodyLarge,
                        color = ThermIqColors.TealText,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Started ${formatLocalDateTime(active.started_at)} · Mode: ${active.capture_mode}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.TextSecondary,
                    )
                    Button(
                        onClick = onFinishCook,
                        enabled = !busy,
                    ) {
                        Text("Finish cook")
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        label = { Text("Cook name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            onStartCook(nameDraft)
                            nameDraft = ""
                        },
                        enabled = !busy && nameDraft.isNotBlank(),
                    ) {
                        Text("Start")
                    }
                }
            }

            val recent = sessions.take(5)
            if (recent.isNotEmpty()) {
                HorizontalDivider(color = ThermIqColors.BorderSubtle)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    recent.forEach { session ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = session.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextPrimary,
                            )
                            Text(
                                text = if (session.isActive) "Active" else formatLocalDateTime(session.started_at),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (session.isActive) ThermIqColors.TealText else ThermIqColors.TextMuted,
                            )
                        }
                    }
                }
            }
        }
    }
}
