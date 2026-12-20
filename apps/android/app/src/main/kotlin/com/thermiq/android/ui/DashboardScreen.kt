package com.thermiq.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import com.thermiq.android.model.CookSessionDto
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.PublicActiveCook
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.batteryStatus
import com.thermiq.android.model.foodProfileLabel
import com.thermiq.android.model.formatLocalDateTime
import com.thermiq.android.model.formatLocalTime
import com.thermiq.android.model.formatTargetTemperature
import com.thermiq.android.model.formatTemperature
import com.thermiq.android.network.ConnectionTier
import com.thermiq.android.ui.theme.ThermIqColors

@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onUnitChange: (TemperatureUnit) -> Unit,
    onChartChannelChange: (ChartChannel) -> Unit,
    onReconnect: () -> Unit,
    onSaveEndpoints: (internalHostsText: String, externalUrl: String) -> Unit,
    onResetEndpoints: () -> Unit,
    onStartCook: (String) -> Unit,
    onFinishCook: () -> Unit,
    onUpdateProbeTarget: (probeId: String, foodType: String?, targetTempC: Double?, startNow: Boolean) -> Unit,
    onRenameProbe: (probeId: String, newName: String) -> Unit,
    onDismissFeedback: () -> Unit,
) {
    var showSettings by remember { mutableStateOf(false) }
    var targetProbe by remember { mutableStateOf<ProbeInfo?>(null) }
    var renameProbe by remember { mutableStateOf<ProbeInfo?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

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
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                TopBar(
                    unit = state.endpointConfig.unit,
                    onUnitChange = onUnitChange,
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

            // Simulator provenance banner (AGENTS.md: always visibly labeled)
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
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = "Probe dashboard",
                                style = MaterialTheme.typography.headlineSmall,
                                color = ThermIqColors.TextPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "${snapshot.sourceLabel} · ${snapshot.device_id}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextSecondary,
                            )
                        }
                        Text(
                            text = formatLocalTime(snapshot.observed_at),
                            style = MaterialTheme.typography.labelMedium,
                            color = ThermIqColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                        )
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
                    snapshot.probes.forEachIndexed { idx, probe ->
                        val probeReadings = snapshot.readings.filter { it.probe_id == probe.id }
                        item(key = "probe_${probe.id}") {
                            ProbeCard(
                                probe = probe,
                                readings = probeReadings,
                                accentColor = ThermIqColors.ProbePalette[idx % ThermIqColors.ProbePalette.size],
                                unit = state.endpointConfig.unit,
                                readOnly = state.isReadOnly,
                                onEditTarget = { targetProbe = probe },
                                onRename = { renameProbe = probe },
                            )
                        }
                    }
                }
            }

            // Rolling temperature chart
            if (state.rollingHistory.isNotEmpty()) {
                item {
                    RollingTemperatureChart(
                        history = state.rollingHistory,
                        channel = state.chartChannel,
                        unit = state.endpointConfig.unit,
                        onChannelChange = onChartChannelChange,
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
            latestAttempts = state.latestAttempts,
            onDismiss = { showSettings = false },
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

    targetProbe?.let { probe ->
        ProbeTargetDialog(
            probe = probe,
            unit = state.endpointConfig.unit,
            onDismiss = { targetProbe = null },
            onSave = { foodType, targetTempC, startNow ->
                targetProbe = null
                onUpdateProbeTarget(probe.id, foodType, targetTempC, startNow)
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
}

@Composable
private fun TopBar(
    unit: TemperatureUnit,
    onUnitChange: (TemperatureUnit) -> Unit,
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
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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
                            .padding(horizontal = 12.dp, vertical = 6.dp),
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

            IconButton(onClick = onOpenSettings) {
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
        Box(
            modifier = Modifier
                .background(bg, RoundedCornerShape(999.dp))
                .border(1.dp, border, RoundedCornerShape(999.dp))
                .clickable { onOpenSettings() }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = textColor,
                fontWeight = FontWeight.SemiBold,
            )
        }

        IconButton(onClick = onReconnect) {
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
            .padding(horizontal = 12.dp, vertical = 10.dp),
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

@Composable
private fun ProbeCard(
    probe: ProbeInfo,
    readings: List<SensorReading>,
    accentColor: Color,
    unit: TemperatureUnit,
    readOnly: Boolean,
    onEditTarget: () -> Unit,
    onRename: () -> Unit,
) {
    val core = readings.firstOrNull { it.sensor_type == "food_core" }
    val ambient = readings.firstOrNull { it.sensor_type == "ambient" }
    val shafts = readings
        .filter { it.sensor_type == "internal_shaft" }
        .sortedBy { it.sensor_index ?: Int.MAX_VALUE }
    val battery = batteryStatus(readings.firstOrNull { it.sensor_type == "battery" })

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
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = probe.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = ThermIqColors.TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "ID: ${probe.id}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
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
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = status.text,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeText,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                Column {
                    Text(
                        text = "Food core",
                        style = MaterialTheme.typography.labelMedium,
                        color = ThermIqColors.TextSecondary,
                    )
                    Text(
                        text = formatTemperature(core?.temperature_c, core?.quality, unit),
                        style = MaterialTheme.typography.headlineMedium,
                        color = ThermIqColors.CoreWarm,
                        fontWeight = FontWeight.Bold,
                    )
                }

                MetricRow(
                    label = "Ambient",
                    value = formatTemperature(ambient?.temperature_c, ambient?.quality, unit),
                )

                shafts.forEach { shaft ->
                    val label = shaft.sensor_index?.let { "Shaft ${it + 1}" } ?: "Shaft"
                    MetricRow(
                        label = label,
                        value = formatTemperature(shaft.temperature_c, shaft.quality, unit),
                    )
                }

                HorizontalDivider(color = ThermIqColors.BorderSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = foodProfileLabel(probe.food_type),
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextSecondary,
                        )
                        Text(
                            text = "Target: ${formatTargetTemperature(probe.target_temp_c, unit)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextPrimary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (!readOnly) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onRename) {
                                Text("Rename")
                            }
                            Button(
                                onClick = onEditTarget,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = ThermIqColors.TealContainer,
                                    contentColor = ThermIqColors.TealText,
                                ),
                            ) {
                                Text("Target")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = ThermIqColors.TextSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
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
