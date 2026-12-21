package com.thermiq.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.HISTORY_WINDOWS
import com.thermiq.android.model.HistoryWindowOption
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.TimedPoint
import com.thermiq.android.model.buildProbeSeriesData
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.computeScrollAnchorMs
import com.thermiq.android.model.formatClockMs
import com.thermiq.android.model.formatHistorySpan
import com.thermiq.android.model.formatRelativeAxisTick
import com.thermiq.android.model.formatRelativeOffset
import com.thermiq.android.model.formatShortClockMs
import com.thermiq.android.model.hasStartedOnHeat
import com.thermiq.android.model.mergeHistoryWindow
import com.thermiq.android.model.parseUtcInstant
import com.thermiq.android.model.toRelativeSeriesData
import com.thermiq.android.prediction.AmbientState
import com.thermiq.android.prediction.PREDICTION_HISTORY_WINDOW_MS
import com.thermiq.android.prediction.PredictionFit
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.ProbePredictionModel
import com.thermiq.android.prediction.ProbePredictionStatus
import com.thermiq.android.prediction.buildAmbientProjectionPoints
import com.thermiq.android.prediction.computePredictionHistorySeconds
import com.thermiq.android.prediction.formatPredictionSummary
import com.thermiq.android.ui.theme.ThermIqColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RollingTemperatureChart(
    liveHistory: List<TelemetrySnapshot>,
    serverHistory: List<TelemetrySnapshot>,
    serverBucketSeconds: Int,
    mode: ChartMode,
    selectedWindow: HistoryWindowOption,
    channel: ChartChannel,
    unit: TemperatureUnit,
    readOnly: Boolean,
    enableEyeChartModes: Boolean,
    plotEyeChart: Boolean,
    activeCookOnly: Boolean,
    predictionFit: PredictionFit?,
    actionBusy: Boolean,
    onModeChange: (ChartMode) -> Unit,
    onWindowChange: (String) -> Unit,
    onChannelChange: (ChartChannel) -> Unit,
    onPlotEyeChartChange: (Boolean) -> Unit,
    onActiveCookOnlyChange: (Boolean) -> Unit,
    onStartAllOnHeat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeEyeChart = enableEyeChartModes && plotEyeChart
    val effectiveMode = if (activeEyeChart) ChartMode.SCROLLING else mode
    val nowMs = remember(liveHistory.lastOrNull()?.observed_at, serverHistory.size, effectiveMode, selectedWindow.id, predictionFit?.fitTimeMs) {
        System.currentTimeMillis()
    }
    val latestFeed = liveHistory.lastOrNull() ?: serverHistory.lastOrNull()
    val probes = latestFeed?.probes.orEmpty()

    val activeProfileProbe: ProbeInfo? = (channel as? ChartChannel.ShaftProfile)?.let { req ->
        probes.firstOrNull { it.id == req.probeId }
    }
    val effectiveChannel: ChartChannel = if (channel is ChartChannel.ShaftProfile && activeProfileProbe == null) {
        ChartChannel.FoodCore
    } else {
        channel
    }
    val isShaftProfile = !activeEyeChart && activeProfileProbe != null
    val isPrediction = effectiveMode == ChartMode.PREDICTION
    val isScroll = effectiveMode == ChartMode.SCROLLING

    val predictionHistorySeconds = if (isPrediction) computePredictionHistorySeconds(probes, nowMs) else 0
    val mergeMs = if (isPrediction) {
        max(predictionHistorySeconds.toLong() * 1_000L, PREDICTION_HISTORY_WINDOW_MS)
    } else {
        selectedWindow.durationMs
    }
    val merged = remember(liveHistory, serverHistory, mergeMs, nowMs, isPrediction) {
        mergeHistoryWindow(
            serverSnapshots = serverHistory,
            liveHistory = liveHistory,
            windowMs = mergeMs,
            nowMs = nowMs,
            maxPoints = if (isPrediction) 900 else 600,
        )
    }
    val visibleHistory = merged.snapshots

    val validTimestamps = remember(visibleHistory, effectiveChannel, activeProfileProbe?.id, activeEyeChart) {
        visibleHistory.mapNotNull { snapshot ->
            val hasMatch = snapshot.readings.any { entry ->
                entry.quality == "valid" && entry.temperature_c != null && entry.temperature_c.isFinite() &&
                    when {
                        activeEyeChart -> entry.sensor_type == "food_core" ||
                            entry.sensor_type == "internal_shaft"
                        isShaftProfile -> entry.probe_id == activeProfileProbe.id && (
                            entry.sensor_type == "food_core" ||
                                entry.sensor_type == "internal_shaft" ||
                                entry.sensor_type == "ambient"
                            )
                        else -> {
                            val targetType = if (effectiveChannel is ChartChannel.Ambient) "ambient" else "food_core"
                            entry.sensor_type == targetType
                        }
                    }
            }
            if (hasMatch) parseUtcInstant(snapshot.observed_at)?.toEpochMilli() else null
        }
    }

    val earliestValid = validTimestamps.firstOrNull()
    val anchorNow = max(nowMs, validTimestamps.lastOrNull() ?: 0L)
    val sourceLabel = if ((visibleHistory.lastOrNull() ?: latestFeed)?.source == "simulator") {
        "Simulated readings"
    } else {
        "Probe readings"
    }

    val filterResolution = remember(probes, activeCookOnly, isPrediction) {
        resolveDisplayedProbesWithIndex(
            probes = probes,
            activeCookOnly = activeCookOnly,
            forceOnHeatOnly = isPrediction,
        )
    }
    val displayedIndexed = filterResolution.items
    val eyeChartAmbientReadouts = remember(activeEyeChart, latestFeed, displayedIndexed, unit) {
        if (activeEyeChart) buildEyeChartAmbientReadouts(latestFeed, displayedIndexed, unit) else emptyList()
    }

    val subtitle = when {
        isPrediction -> {
            val fitLabel = predictionFit?.let {
                "Updated ${formatClockMs(it.fitTimeMs)} · Refits every 30s"
            } ?: "Preparing projection…"
            "Auto-sized prediction window · $fitLabel · $sourceLabel"
        }
        earliestValid == null -> "No valid readings in the last ${selectedWindow.label} · $sourceLabel"
        else -> {
            val spanMs = minOf(selectedWindow.durationMs, max(0L, anchorNow - earliestValid))
            val eyeTag = if (activeEyeChart) "Eye chart (core + shafts) · " else ""
            val filterTag = if (!isShaftProfile && activeCookOnly) {
                if (filterResolution.fellBackToAll) " · All probes (none on heat)" else " · Active cook probes"
            } else {
                ""
            }
            if (spanMs < selectedWindow.durationMs * 0.9) {
                "${eyeTag}Showing last ${formatHistorySpan(spanMs)} (of ${selectedWindow.label} requested)$filterTag · $sourceLabel"
            } else {
                "${eyeTag}Last ${selectedWindow.label}$filterTag · $sourceLabel"
            }
        }
    }

    val predictionsByProbe = remember(predictionFit) {
        predictionFit?.predictions?.associateBy { it.probeId }.orEmpty()
    }

    val predStartMs = predictionFit?.window?.startMs ?: (nowMs - 10L * 60_000L)
    val predEndMs = predictionFit?.window?.endMs ?: (nowMs + 15L * 60_000L)
    val predFitMs = predictionFit?.window?.fitTimeMs ?: nowMs

    val plotSeries = mutableListOf<PlotSeries>()
    val targetLines = mutableListOf<TargetMarkerLine>()
    val onHeatIndexed = if (isPrediction) filterOnHeatProbesWithIndex(probes) else emptyList()
    val hasDisplayedOnHeat = if (!isPrediction) {
        true
    } else if (isShaftProfile) {
        hasStartedOnHeat(activeProfileProbe)
    } else {
        onHeatIndexed.isNotEmpty()
    }
    val heatStartMarkers = if (isPrediction && hasDisplayedOnHeat) {
        onHeatIndexed.mapNotNull { (_, p) ->
            p.prediction_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
        }.filter { it in predStartMs..nowMs }.distinct()
    } else {
        emptyList()
    }
    val restingMarkers = if (isPrediction && hasDisplayedOnHeat) {
        onHeatIndexed.mapNotNull { (_, p) ->
            p.resting_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
        }.filter { it in predStartMs..nowMs }.distinct()
    } else {
        emptyList()
    }

    if (isPrediction) {
        if (isShaftProfile) {
            if (hasStartedOnHeat(activeProfileProbe)) {
                val pred = predictionsByProbe[activeProfileProbe.id]
                PROFILE_DEPTH_CURVES.forEach { depth ->
                    val actual = buildProbeSeriesData(
                        snapshots = visibleHistory,
                        probeId = activeProfileProbe.id,
                        sensorType = depth.sensorType,
                        unit = unit,
                        recentCutoffMs = merged.recentCutoffMs,
                        stride = merged.stride,
                        bucketSeconds = serverBucketSeconds,
                        sensorIndex = depth.sensorIndex,
                    ).filter { it.timestampMs >= predStartMs }
                    plotSeries.add(
                        PlotSeries(
                            id = "${activeProfileProbe.id}:${depth.key}",
                            label = depth.label,
                            color = depth.color,
                            strokeDp = depth.strokeDp,
                            dashed = false,
                            points = actual,
                        ),
                    )
                }

                if (activeProfileProbe.target_temp_c != null &&
                    activeProfileProbe.target_temp_c.isFinite() &&
                    pred != null &&
                    pred.state != ProbePredictionStatus.DISABLED &&
                    pred.state != ProbePredictionStatus.NOT_STARTED &&
                    pred.state != ProbePredictionStatus.REMOVED
                ) {
                    val targetDisplay = round1(celsiusToDisplayValue(activeProfileProbe.target_temp_c, unit))
                    targetLines.add(
                        TargetMarkerLine(
                            valueDisplay = targetDisplay,
                            color = Color(0xFFFFBF85),
                            label = String.format(Locale.US, "%.1f%s", targetDisplay, unit.symbol),
                        ),
                    )
                }

                if (pred != null &&
                    (pred.state == ProbePredictionStatus.ESTIMATED || pred.state == ProbePredictionStatus.BEYOND_HORIZON) &&
                    pred.points.size >= 2
                ) {
                    plotSeries.add(
                        PlotSeries(
                            id = "${activeProfileProbe.id}:core:forecast",
                            label = "Food core (projected)",
                            color = Color(0xFFFFBF85),
                            strokeDp = 2.2f,
                            dashed = true,
                            points = pred.points.map { (ts, c) -> TimedPoint(ts, round1(celsiusToDisplayValue(c, unit))) },
                            showInLegend = false,
                        ),
                    )
                }
                if (pred != null && pred.ambient.state != AmbientState.UNAVAILABLE) {
                    val ambPts = buildAmbientProjectionPoints(pred.ambient, predFitMs, predEndMs, unit)
                    if (ambPts.size >= 2) {
                        plotSeries.add(
                            PlotSeries(
                                id = "${activeProfileProbe.id}:amb:forecast",
                                label = "Ambient (projected)",
                                color = Color(0xFF9FB0C0),
                                strokeDp = 1.6f,
                                dashed = true,
                                points = ambPts,
                                showInLegend = false,
                            ),
                        )
                    }
                }
            }
        } else {
            val baseType = if (effectiveChannel is ChartChannel.Ambient) "ambient" else "food_core"
            onHeatIndexed.forEach { (originalIdx, probe) ->
                val color = ThermIqColors.ProbePalette[originalIdx % ThermIqColors.ProbePalette.size]
                val pred = predictionsByProbe[probe.id]
                val actual = buildProbeSeriesData(
                    snapshots = visibleHistory,
                    probeId = probe.id,
                    sensorType = baseType,
                    unit = unit,
                    recentCutoffMs = merged.recentCutoffMs,
                    stride = merged.stride,
                    bucketSeconds = serverBucketSeconds,
                ).filter { it.timestampMs >= predStartMs }

                plotSeries.add(
                    PlotSeries(
                        id = probe.id,
                        label = probe.name,
                        color = color,
                        strokeDp = 2.1f,
                        dashed = false,
                        points = actual,
                    ),
                )

                if (baseType == "food_core" &&
                    probe.target_temp_c != null &&
                    probe.target_temp_c.isFinite() &&
                    pred != null &&
                    pred.state != ProbePredictionStatus.DISABLED &&
                    pred.state != ProbePredictionStatus.NOT_STARTED &&
                    pred.state != ProbePredictionStatus.REMOVED
                ) {
                    val targetDisplay = round1(celsiusToDisplayValue(probe.target_temp_c, unit))
                    targetLines.add(
                        TargetMarkerLine(
                            valueDisplay = targetDisplay,
                            color = color,
                            label = String.format(Locale.US, "%.1f%s", targetDisplay, unit.symbol),
                        ),
                    )
                }

                if (baseType == "food_core") {
                    if (pred != null &&
                        (pred.state == ProbePredictionStatus.ESTIMATED || pred.state == ProbePredictionStatus.BEYOND_HORIZON) &&
                        pred.points.size >= 2
                    ) {
                        plotSeries.add(
                            PlotSeries(
                                id = "${probe.id}:forecast",
                                label = "${probe.name} (projected)",
                                color = color,
                                strokeDp = 2.1f,
                                dashed = true,
                                points = pred.points.map { (ts, c) ->
                                    TimedPoint(ts, round1(celsiusToDisplayValue(c, unit)))
                                },
                                showInLegend = false,
                            ),
                        )
                    }
                } else if (pred != null && pred.ambient.state != AmbientState.UNAVAILABLE) {
                    val ambPts = buildAmbientProjectionPoints(pred.ambient, predFitMs, predEndMs, unit)
                    if (ambPts.size >= 2) {
                        plotSeries.add(
                            PlotSeries(
                                id = "${probe.id}:forecast",
                                label = "${probe.name} (projected)",
                                color = color,
                                strokeDp = 2.0f,
                                dashed = true,
                                points = ambPts,
                                showInLegend = false,
                            ),
                        )
                    }
                }
            }
        }
    } else {
        val baseType = if (effectiveChannel is ChartChannel.Ambient) "ambient" else "food_core"
        val rawEntries = when {
            activeEyeChart -> buildEyeChartPlotSeries(
                snapshots = visibleHistory,
                indexedProbes = displayedIndexed,
                unit = unit,
                recentCutoffMs = merged.recentCutoffMs,
                stride = merged.stride,
                bucketSeconds = serverBucketSeconds,
            )
            isShaftProfile -> PROFILE_DEPTH_CURVES.map { depth ->
                PlotSeries(
                    id = "${activeProfileProbe.id}:${depth.key}",
                    label = depth.label,
                    color = depth.color,
                    strokeDp = depth.strokeDp,
                    dashed = false,
                    points = buildProbeSeriesData(
                        snapshots = visibleHistory,
                        probeId = activeProfileProbe.id,
                        sensorType = depth.sensorType,
                        unit = unit,
                        recentCutoffMs = merged.recentCutoffMs,
                        stride = merged.stride,
                        bucketSeconds = serverBucketSeconds,
                        sensorIndex = depth.sensorIndex,
                    ),
                )
            }
            else -> displayedIndexed.map { (originalIdx, probe) ->
                PlotSeries(
                    id = probe.id,
                    label = probe.name,
                    color = ThermIqColors.ProbePalette[originalIdx % ThermIqColors.ProbePalette.size],
                    strokeDp = 2.1f,
                    dashed = false,
                    points = buildProbeSeriesData(
                        snapshots = visibleHistory,
                        probeId = probe.id,
                        sensorType = baseType,
                        unit = unit,
                        recentCutoffMs = merged.recentCutoffMs,
                        stride = merged.stride,
                        bucketSeconds = serverBucketSeconds,
                    ),
                )
            }
        }

        val scrollAnchor = computeScrollAnchorMs(nowMs, rawEntries.map { it.points }, anchorNow)
        rawEntries.forEach { entry ->
            plotSeries.add(entry.copy(points = toRelativeSeriesData(entry.points, scrollAnchor)))
        }
    }

    val scrollAnchorMs = if (isScroll) {
        computeScrollAnchorMs(nowMs, emptyList(), anchorNow)
    } else {
        0L
    }

    val xMin: Long
    val xMax: Long
    if (isPrediction) {
        xMin = predStartMs
        xMax = max(predStartMs + 60_000L, predEndMs)
    } else {
        xMin = -selectedWindow.durationMs
        xMax = 0L
    }
    val xSpan = max(1L, xMax - xMin).toDouble()

    val allValues = buildList {
        plotSeries.forEach { s -> s.points.forEach { pt -> pt.value?.let(::add) } }
        targetLines.forEach { add(it.valueDisplay) }
    }
    val rawMin = allValues.minOrNull() ?: 0.0
    val rawMax = allValues.maxOrNull() ?: 100.0
    val yPad = ((rawMax - rawMin) * 0.12).coerceAtLeast(2.0)
    val yMin = floor((rawMin - yPad) / 5.0) * 5.0
    val yMax = ceil((rawMax + yPad) / 5.0) * 5.0
    val ySpan = (yMax - yMin).coerceAtLeast(5.0)

    var scrubFraction by remember(effectiveMode, selectedWindow.id, effectiveChannel, activeEyeChart) {
        mutableStateOf<Float?>(null)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(ThermIqColors.Surface, RoundedCornerShape(12.dp))
            .border(1.dp, ThermIqColors.Border, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Recent temperatures",
                style = MaterialTheme.typography.titleMedium,
                color = ThermIqColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = ThermIqColors.TextSecondary,
            )
        }

        // Controls row: Eye chart checkbox, Mode, Window, Channel, All on heat now
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (enableEyeChartModes) {
                Row(
                    modifier = Modifier
                        .background(
                            if (activeEyeChart) ThermIqColors.TealContainer else ThermIqColors.Background,
                            RoundedCornerShape(8.dp),
                        )
                        .border(
                            1.dp,
                            if (activeEyeChart) ThermIqColors.TealBorder else ThermIqColors.Border,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable { onPlotEyeChartChange(!plotEyeChart) }
                        .padding(end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = activeEyeChart,
                        onCheckedChange = onPlotEyeChartChange,
                        colors = CheckboxDefaults.colors(
                            checkedColor = ThermIqColors.Teal,
                            checkmarkColor = ThermIqColors.Background,
                        ),
                        modifier = Modifier.size(34.dp),
                    )
                    Text(
                        text = "Plot the eye chart",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (activeEyeChart) ThermIqColors.TealText else ThermIqColors.TextPrimary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            val activeFilterEnabled = !isPrediction && !isShaftProfile
            val activeFilterChecked = if (isPrediction) true else activeCookOnly
            Row(
                modifier = Modifier
                    .background(
                        if (activeFilterChecked) ThermIqColors.TealContainer.copy(alpha = if (activeFilterEnabled) 1f else 0.55f)
                        else ThermIqColors.Background,
                        RoundedCornerShape(8.dp),
                    )
                    .border(
                        1.dp,
                        if (activeFilterChecked && activeFilterEnabled) ThermIqColors.TealBorder else ThermIqColors.Border,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable(enabled = activeFilterEnabled) { onActiveCookOnlyChange(!activeCookOnly) }
                    .padding(end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = activeFilterChecked,
                    enabled = activeFilterEnabled,
                    onCheckedChange = { if (activeFilterEnabled) onActiveCookOnlyChange(it) },
                    colors = CheckboxDefaults.colors(
                        checkedColor = ThermIqColors.Teal,
                        checkmarkColor = ThermIqColors.Background,
                    ),
                    modifier = Modifier.size(34.dp),
                )
                Text(
                    text = "Active cook only",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (activeFilterEnabled) {
                        if (activeFilterChecked) ThermIqColors.TealText else ThermIqColors.TextPrimary
                    } else {
                        ThermIqColors.TextMuted
                    },
                    fontWeight = FontWeight.Medium,
                )
            }

            ChartDropdownSelector(
                label = "Mode",
                selectedText = if (activeEyeChart) ChartMode.SCROLLING.label else mode.label,
                enabled = !activeEyeChart,
                options = ChartMode.entries.map { it.id to it.label },
                onSelect = { id -> onModeChange(ChartMode.fromId(id)) },
            )

            ChartDropdownSelector(
                label = "Window",
                selectedText = if (isPrediction) "Auto" else selectedWindow.label,
                enabled = !isPrediction,
                options = HISTORY_WINDOWS.map { it.id to it.label },
                onSelect = onWindowChange,
            )

            val channelLabel = when {
                activeEyeChart -> "All sensors"
                isShaftProfile -> "${activeProfileProbe.name} (6 curves)"
                effectiveChannel is ChartChannel.Ambient -> "Ambient"
                else -> "Food core"
            }
            val channelOptions = buildList {
                add("food_core" to "Food core")
                add("ambient" to "Ambient")
                probes.forEach { p ->
                    add("profile:${p.id}" to "${p.name} (Core + Shaft 1–4 + Ambient)")
                }
            }
            ChartDropdownSelector(
                label = "Channel",
                selectedText = channelLabel,
                enabled = !activeEyeChart,
                options = channelOptions,
                onSelect = { id ->
                    when {
                        id == "ambient" -> onChannelChange(ChartChannel.Ambient)
                        id.startsWith("profile:") -> onChannelChange(ChartChannel.ShaftProfile(id.removePrefix("profile:")))
                        else -> onChannelChange(ChartChannel.FoodCore)
                    }
                },
            )

            if (isPrediction && !readOnly && probes.isNotEmpty()) {
                Button(
                    onClick = onStartAllOnHeat,
                    enabled = !actionBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ThermIqColors.TealContainer,
                        contentColor = ThermIqColors.TealText,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("All on heat now", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Numeric ambient readout bar in Eye Chart mode (excluded from Y axis for readability)
        if (activeEyeChart && eyeChartAmbientReadouts.isNotEmpty()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                eyeChartAmbientReadouts.forEach { entry ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(entry.color, CircleShape),
                        )
                        Text(
                            text = "${entry.probeName} Amb: ${entry.tempText}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextPrimary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // Prediction summary rows (matches web dashboard)
        if (isPrediction && predictionFit != null) {
            val displayedPredictions = predictionFit.predictions.filter { entry ->
                entry.startedAtMs != null &&
                    (!isShaftProfile || entry.probeId == activeProfileProbe.id)
            }
            if (displayedPredictions.isNotEmpty()) {
                HorizontalDivider(color = ThermIqColors.BorderSubtle)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    displayedPredictions.forEach { entry ->
                        val originalIdx = probes.indexOfFirst { p -> p.id == entry.probeId }.coerceAtLeast(0)
                        val dotColor = ThermIqColors.ProbePalette[originalIdx % ThermIqColors.ProbePalette.size]
                        val foodBadge = if (entry.foodType != "general") " (${entry.foodLabel})" else ""
                        val lineText = if (effectiveChannel is ChartChannel.Ambient) {
                            val steadyText = entry.ambient.steadyStateC?.let {
                                "${round1(celsiusToDisplayValue(it, unit))}${unit.symbol} (${entry.ambient.state.label})"
                            } ?: "Unavailable"
                            val cookerTag = entry.targetAmbientC?.let {
                                " · cooker ${round1(celsiusToDisplayValue(it, unit))}${unit.symbol}"
                            }.orEmpty()
                            "${entry.probeName}$foodBadge: steady ambient $steadyText$cookerTag"
                        } else {
                            val targetText = entry.targetTempC?.let {
                                " → ${round1(celsiusToDisplayValue(it, unit))}${unit.symbol}"
                            }.orEmpty()
                            val modelTag = if (entry.state == ProbePredictionStatus.ESTIMATED &&
                                entry.model == ProbePredictionModel.TWO_NODE
                            ) {
                                " · ${entry.submergedShaftCount} shaft"
                            } else {
                                ""
                            }
                            "${entry.probeName}$foodBadge$targetText: ${formatPredictionSummary(entry, unit)}$modelTag"
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(dotColor, CircleShape),
                            )
                            Text(
                                text = lineText,
                                style = MaterialTheme.typography.bodySmall,
                                color = ThermIqColors.TextPrimary,
                            )
                        }
                    }
                }
            }
        }

        // Touch-drag scrub readout
        scrubFraction?.let { frac ->
            val scrubX = xMin + (xSpan * frac.toDouble()).roundToLong()
            val header = when {
                isScroll -> {
                    val clock = formatClockMs(scrollAnchorMs + scrubX)
                    "$clock (${formatRelativeOffset(scrubX)})"
                }
                isPrediction && scrubX > nowMs + 5_000L -> "${formatClockMs(scrubX)} (projected)"
                else -> formatClockMs(scrubX)
            }
            val valueParts = plotSeries.mapNotNull { series ->
                val nearest = findNearestValueAt(series.points, scrubX, (xSpan * 0.04).roundToLong().coerceAtLeast(10_000L))
                    ?: return@mapNotNull null
                val suffix = if (series.dashed) "*" else ""
                Triple(series.color, "${series.label.removeSuffix(" (projected)")}$suffix", String.format(Locale.US, "%.1f%s", nearest, unit.symbol))
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
                    .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = header,
                    style = MaterialTheme.typography.labelSmall,
                    color = ThermIqColors.TextSecondary,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    valueParts.forEach { (color, name, valText) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(modifier = Modifier.size(6.dp).background(color, CircleShape))
                            Text(
                                text = "$name: $valText",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextPrimary,
                            )
                        }
                    }
                }
            }
        }

        if (allValues.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp),
                contentAlignment = Alignment.Center,
            ) {
                val emptyMessage = when {
                    isPrediction && isShaftProfile && !hasDisplayedOnHeat ->
                        "${activeProfileProbe.name} is not marked On heat."
                    isPrediction && !hasDisplayedOnHeat ->
                        "No probes are marked On heat. Tap \"On heat\" on a probe card (or \"All on heat now\") to display predictions."
                    else -> "No valid readings in current window."
                }
                Text(
                    text = emptyMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ThermIqColors.TextSecondary,
                )
            }
        } else {
            val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) }
            val dotEffect = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 6f), 0f) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier
                        .height(195.dp)
                        .padding(end = 6.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        text = String.format(Locale.US, "%.0f%s", yMax, unit.symbol),
                        style = MaterialTheme.typography.labelSmall,
                        color = ThermIqColors.TextMuted,
                    )
                    Text(
                        text = String.format(Locale.US, "%.0f%s", (yMin + yMax) / 2.0, unit.symbol),
                        style = MaterialTheme.typography.labelSmall,
                        color = ThermIqColors.TextMuted,
                    )
                    Text(
                        text = String.format(Locale.US, "%.0f%s", yMin, unit.symbol),
                        style = MaterialTheme.typography.labelSmall,
                        color = ThermIqColors.TextMuted,
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(195.dp)
                            .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
                            .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .pointerInput(xMin, xMax) {
                                detectHorizontalDragGestures(
                                    onDragStart = { offset ->
                                        scrubFraction = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    },
                                    onDragEnd = {},
                                    onDragCancel = { scrubFraction = null },
                                    onHorizontalDrag = { change, _ ->
                                        change.consume()
                                        scrubFraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    },
                                )
                            }
                            .pointerInput(xMin, xMax) {
                                detectTapGestures { offset ->
                                    scrubFraction = if (scrubFraction != null) {
                                        null
                                    } else {
                                        (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    }
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                    ) {
                        val gridColor = Color(0xFF283442)
                        for (step in 0..4) {
                            val y = size.height * step / 4f
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                        for (step in 1..3) {
                            val x = size.width * step / 4f
                            drawLine(
                                color = gridColor,
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }

                        // Horizontal dotted target temperature lines in Prediction mode
                        targetLines.forEach { target ->
                            val yNorm = ((target.valueDisplay - yMin) / ySpan).toFloat().coerceIn(0f, 1f)
                            val y = size.height - yNorm * size.height
                            drawLine(
                                color = target.color.copy(alpha = 0.72f),
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 1.2.dp.toPx(),
                                pathEffect = dotEffect,
                            )
                        }

                        // Vertical "On heat" marker lines in Prediction mode
                        heatStartMarkers.forEach { startTs ->
                            val xNorm = ((startTs - xMin) / xSpan).toFloat().coerceIn(0f, 1f)
                            val x = xNorm * size.width
                            drawLine(
                                color = Color(0xFFFFBE76).copy(alpha = 0.85f),
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.3.dp.toPx(),
                                pathEffect = dotEffect,
                            )
                        }

                        // Vertical "Resting" marker lines in Prediction mode
                        restingMarkers.forEach { restTs ->
                            val xNorm = ((restTs - xMin) / xSpan).toFloat().coerceIn(0f, 1f)
                            val x = xNorm * size.width
                            drawLine(
                                color = Color(0xFF8EB9FF).copy(alpha = 0.85f),
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.3.dp.toPx(),
                                pathEffect = dotEffect,
                            )
                        }

                        // Vertical solid "Now" line in Prediction mode
                        if (isPrediction && nowMs in xMin..xMax) {
                            val xNorm = ((nowMs - xMin) / xSpan).toFloat().coerceIn(0f, 1f)
                            val x = xNorm * size.width
                            drawLine(
                                color = Color(0xFF9FB0C0),
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.2.dp.toPx(),
                            )
                        }

                        // Measured and forecast series
                        plotSeries.forEach { series ->
                            val path = Path()
                            var penDown = false
                            var lastSingle: Offset? = null
                            var validCount = 0

                            series.points.forEach { pt ->
                                val temp = pt.value
                                if (temp == null) {
                                    penDown = false
                                } else {
                                    val x = if (xSpan <= 1_000.0 && !isPrediction && !isScroll) {
                                        size.width / 2f
                                    } else {
                                        ((pt.timestampMs - xMin) / xSpan).toFloat().coerceIn(0f, 1f) * size.width
                                    }
                                    val yNorm = ((temp - yMin) / ySpan).toFloat().coerceIn(0f, 1f)
                                    val y = size.height - yNorm * size.height
                                    if (!penDown) {
                                        path.moveTo(x, y)
                                        penDown = true
                                    } else {
                                        path.lineTo(x, y)
                                    }
                                    lastSingle = Offset(x, y)
                                    validCount += 1
                                }
                            }

                            if (validCount > 1) {
                                drawPath(
                                    path = path,
                                    color = if (series.dashed) series.color.copy(alpha = 0.85f) else series.color,
                                    style = Stroke(
                                        width = series.strokeDp.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round,
                                        pathEffect = if (series.dashed) dashEffect else null,
                                    ),
                                )
                            } else if (lastSingle != null && !series.dashed) {
                                drawCircle(
                                    color = series.color,
                                    radius = 3.dp.toPx(),
                                    center = lastSingle,
                                )
                            }
                        }

                        // Active scrub crosshair
                        scrubFraction?.let { frac ->
                            val x = frac * size.width
                            drawLine(
                                color = Color(0xFFD1DBE4),
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                    }

                    // X-axis tick labels
                    val tickLabels = buildXAxisLabels(
                        xMin = xMin,
                        xMax = xMax,
                        isScroll = isScroll,
                        scrollAnchorMs = scrollAnchorMs,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        tickLabels.forEach { label ->
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextMuted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        // Legend & target markers note
        if (activeEyeChart) {
            val groups = buildEyeChartLegendGroups(displayedIndexed, plotSeries)
            if (groups.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    groups.forEach { group ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(group.accentColor, CircleShape),
                            )
                            Text(
                                text = "${group.probeName} (${group.sensorSummary})",
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextSecondary,
                            )
                        }
                    }
                    Text(
                        text = "· Bold = core · Dashed = S4 · Amb shown above",
                        style = MaterialTheme.typography.labelSmall,
                        color = ThermIqColors.TextMuted,
                    )
                }
            }
        } else {
            val legendSeries = plotSeries.filter { it.showInLegend }
            if (legendSeries.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    legendSeries.forEach { series ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(series.color, CircleShape),
                            )
                            Text(
                                text = series.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = ThermIqColors.TextSecondary,
                            )
                        }
                    }
                    if (isPrediction) {
                        Text(
                            text = "· Dashed = projected · Dotted = on heat / target",
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextMuted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChartDropdownSelector(
    label: String,
    selectedText: String,
    enabled: Boolean,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = Modifier
                .background(
                    if (enabled) ThermIqColors.Background else ThermIqColors.Background.copy(alpha = 0.5f),
                    RoundedCornerShape(8.dp),
                )
                .border(
                    1.dp,
                    if (enabled) ThermIqColors.Border else ThermIqColors.BorderSubtle,
                    RoundedCornerShape(8.dp),
                )
                .clickable(enabled = enabled) { expanded = true }
                .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "$label:",
                style = MaterialTheme.typography.labelSmall,
                color = ThermIqColors.TextMuted,
            )
            Text(
                text = selectedText,
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) ThermIqColors.TextPrimary else ThermIqColors.TextMuted,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                imageVector = Icons.Outlined.ArrowDropDown,
                contentDescription = null,
                tint = if (enabled) ThermIqColors.TextSecondary else ThermIqColors.TextMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (id, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        expanded = false
                        onSelect(id)
                    },
                )
            }
        }
    }
}

private fun buildXAxisLabels(
    xMin: Long,
    xMax: Long,
    isScroll: Boolean,
    scrollAnchorMs: Long,
): List<String> {
    val span = xMax - xMin
    val count = 4
    return List(count + 1) { idx ->
        val ts = xMin + (span.toDouble() * idx.toDouble() / count.toDouble()).roundToLong()
        if (isScroll) {
            formatRelativeAxisTick(ts, scrollAnchorMs, ::formatShortClockMs)
        } else {
            formatShortClockMs(ts)
        }
    }
}

private fun findNearestValueAt(
    points: List<TimedPoint>,
    targetTs: Long,
    maxDistanceMs: Long,
): Double? {
    var bestVal: Double? = null
    var bestDist = Long.MAX_VALUE
    for (pt in points) {
        val value = pt.value ?: continue
        val dist = abs(pt.timestampMs - targetTs)
        if (dist < bestDist) {
            bestDist = dist
            bestVal = value
        }
    }
    return if (bestDist <= maxDistanceMs) bestVal else null
}

private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
