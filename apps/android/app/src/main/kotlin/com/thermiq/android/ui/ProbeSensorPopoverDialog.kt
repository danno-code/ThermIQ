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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.thermiq.android.model.ChartMode
import com.thermiq.android.model.HISTORY_WINDOWS
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.TimedPoint
import com.thermiq.android.model.buildProbeSeriesData
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.computeScrollAnchorMs
import com.thermiq.android.model.findHistoryWindow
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
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.ProbePredictionStatus
import com.thermiq.android.prediction.buildAmbientProjectionPoints
import com.thermiq.android.prediction.computePredictionHistorySeconds
import com.thermiq.android.prediction.computePredictionWindow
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
fun ProbeSensorPopoverDialog(
    probe: ProbeInfo,
    liveHistory: List<TelemetrySnapshot>,
    serverHistory: List<TelemetrySnapshot>,
    serverBucketSeconds: Int,
    unit: TemperatureUnit,
    initialWindowId: String,
    prediction: ProbePrediction?,
    onEnsureShaftHistory: (windowSeconds: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var mode by remember(probe.id) { mutableStateOf(ChartMode.SCROLLING) }
    var windowId by remember(probe.id) { mutableStateOf(initialWindowId) }
    var scrubFraction by remember(probe.id, mode, windowId) { mutableStateOf<Float?>(null) }

    val selectedWindow = findHistoryWindow(windowId)
    val nowMs = remember(liveHistory.lastOrNull()?.observed_at, serverHistory.size, mode, windowId) {
        System.currentTimeMillis()
    }
    val isPrediction = mode == ChartMode.PREDICTION
    val predictionHistorySeconds = computePredictionHistorySeconds(listOf(probe), nowMs)
    val requiredSeconds = if (isPrediction) {
        predictionHistorySeconds
    } else {
        max(selectedWindow.windowSeconds, predictionHistorySeconds)
    }

    LaunchedEffect(probe.id, mode, windowId, requiredSeconds) {
        onEnsureShaftHistory(requiredSeconds)
    }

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

    val validTimestamps = remember(visibleHistory, probe.id) {
        visibleHistory.mapNotNull { snapshot ->
            val hasMatch = snapshot.readings.any { entry ->
                entry.probe_id == probe.id &&
                    entry.quality == "valid" &&
                    entry.temperature_c != null &&
                    entry.temperature_c.isFinite() &&
                    (entry.sensor_type == "food_core" ||
                        entry.sensor_type == "internal_shaft" ||
                        entry.sensor_type == "ambient")
            }
            if (hasMatch) parseUtcInstant(snapshot.observed_at)?.toEpochMilli() else null
        }
    }
    val earliestValid = validTimestamps.firstOrNull()
    val anchorNow = max(nowMs, validTimestamps.lastOrNull() ?: 0L)

    val subtitle = when {
        isPrediction -> "All 6 sensors · Auto-sized prediction window"
        earliestValid == null -> "No valid sensor readings in the last ${selectedWindow.label}"
        else -> {
            val spanMs = minOf(selectedWindow.durationMs, max(0L, anchorNow - earliestValid))
            if (spanMs < selectedWindow.durationMs * 0.9) {
                "Showing last ${formatHistorySpan(spanMs)} (of ${selectedWindow.label} requested)"
            } else {
                "All 6 sensors · Last ${selectedWindow.label}"
            }
        }
    }

    val predWindow = remember(prediction, nowMs, isPrediction) {
        if (isPrediction && prediction != null) {
            computePredictionWindow(listOf(prediction), nowMs)
        } else {
            null
        }
    }
    val predStartMs = predWindow?.startMs ?: (nowMs - 10L * 60_000L)
    val predEndMs = predWindow?.endMs ?: (nowMs + 15L * 60_000L)
    val predFitMs = predWindow?.fitTimeMs ?: nowMs

    val plotSeries = mutableListOf<PlotSeries>()
    val targetLines = mutableListOf<TargetMarkerLine>()
    val onHeat = hasStartedOnHeat(probe)
    val startTs = probe.prediction_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
    val restTs = if (onHeat) probe.resting_started_at?.let { parseUtcInstant(it)?.toEpochMilli() } else null
    val heatStartMarkers = if (isPrediction && onHeat && startTs != null && startTs in predStartMs..nowMs) {
        listOf(startTs)
    } else {
        emptyList()
    }
    val restingMarkers = if (isPrediction && onHeat && restTs != null && restTs in predStartMs..nowMs) {
        listOf(restTs)
    } else {
        emptyList()
    }

    if (isPrediction) {
        if (onHeat) {
            PROFILE_DEPTH_CURVES.forEach { depth ->
                val actual = buildProbeSeriesData(
                    snapshots = visibleHistory,
                    probeId = probe.id,
                    sensorType = depth.sensorType,
                    unit = unit,
                    recentCutoffMs = merged.recentCutoffMs,
                    stride = merged.stride,
                    bucketSeconds = serverBucketSeconds,
                    sensorIndex = depth.sensorIndex,
                ).filter { it.timestampMs >= predStartMs }
                plotSeries.add(
                    PlotSeries(
                        id = "${probe.id}:${depth.key}",
                        label = depth.label,
                        color = depth.color,
                        strokeDp = depth.strokeDp,
                        dashed = false,
                        points = actual,
                    ),
                )
            }
            if (probe.target_temp_c != null &&
                probe.target_temp_c.isFinite() &&
                prediction != null &&
                prediction.state != ProbePredictionStatus.DISABLED &&
                prediction.state != ProbePredictionStatus.NOT_STARTED &&
                prediction.state != ProbePredictionStatus.REMOVED
            ) {
                val targetDisplay = ((celsiusToDisplayValue(probe.target_temp_c, unit) * 10.0).roundToInt()) / 10.0
                targetLines.add(
                    TargetMarkerLine(
                        valueDisplay = targetDisplay,
                        color = Color(0xFFFFBF85),
                        label = String.format(Locale.US, "%.1f%s", targetDisplay, unit.symbol),
                    ),
                )
            }
            if (prediction != null &&
                (prediction.state == ProbePredictionStatus.ESTIMATED ||
                    prediction.state == ProbePredictionStatus.BEYOND_HORIZON) &&
                prediction.points.size >= 2
            ) {
                plotSeries.add(
                    PlotSeries(
                        id = "${probe.id}:core:forecast",
                        label = "Food core (projected)",
                        color = Color(0xFFFFBF85),
                        strokeDp = 2.2f,
                        dashed = true,
                        points = prediction.points.map { (ts, c) ->
                            TimedPoint(ts, ((celsiusToDisplayValue(c, unit) * 10.0).roundToInt()) / 10.0)
                        },
                        showInLegend = false,
                    ),
                )
            }
            if (prediction != null && prediction.ambient.state != AmbientState.UNAVAILABLE) {
                val ambPts = buildAmbientProjectionPoints(prediction.ambient, predFitMs, predEndMs, unit)
                if (ambPts.size >= 2) {
                    plotSeries.add(
                        PlotSeries(
                            id = "${probe.id}:amb:forecast",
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
        val rawEntries = PROFILE_DEPTH_CURVES.map { depth ->
            PlotSeries(
                id = "${probe.id}:${depth.key}",
                label = depth.label,
                color = depth.color,
                strokeDp = depth.strokeDp,
                dashed = false,
                points = buildProbeSeriesData(
                    snapshots = visibleHistory,
                    probeId = probe.id,
                    sensorType = depth.sensorType,
                    unit = unit,
                    recentCutoffMs = merged.recentCutoffMs,
                    stride = merged.stride,
                    bucketSeconds = serverBucketSeconds,
                    sensorIndex = depth.sensorIndex,
                ),
            )
        }
        val scrollAnchor = computeScrollAnchorMs(nowMs, rawEntries.map { it.points }, anchorNow)
        rawEntries.forEach { entry ->
            plotSeries.add(entry.copy(points = toRelativeSeriesData(entry.points, scrollAnchor)))
        }
    }

    val scrollAnchorMs = if (!isPrediction) computeScrollAnchorMs(nowMs, emptyList(), anchorNow) else 0L
    val xMin = if (isPrediction) predStartMs else -selectedWindow.durationMs
    val xMax = if (isPrediction) max(predStartMs + 60_000L, predEndMs) else 0L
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Surface(
            color = ThermIqColors.Surface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 20.dp)
                .border(1.dp, ThermIqColors.Border, RoundedCornerShape(16.dp)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Header with top-right X close button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "${probe.name} · Sensor plot",
                            style = MaterialTheme.typography.titleLarge,
                            color = ThermIqColors.TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextSecondary,
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(38.dp)
                            .border(1.dp, ThermIqColors.Border, RoundedCornerShape(8.dp)),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close sensor plot",
                            tint = ThermIqColors.TextPrimary,
                        )
                    }
                }

                // Mode (Scrolling / Prediction only) and Window selector
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PopoverDropdown(
                        label = "Mode",
                        selectedText = mode.label,
                        enabled = true,
                        options = ChartMode.entries.map { it.id to it.label },
                        onSelect = { id -> mode = ChartMode.fromId(id) },
                    )
                    PopoverDropdown(
                        label = "Window",
                        selectedText = if (isPrediction) "Auto" else selectedWindow.label,
                        enabled = !isPrediction,
                        options = HISTORY_WINDOWS.map { it.id to it.label },
                        onSelect = { id -> windowId = id },
                    )
                }

                if (isPrediction && onHeat && prediction != null) {
                    HorizontalDivider(color = ThermIqColors.BorderSubtle)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(Color(0xFFFFBF85), CircleShape),
                        )
                        val targetText = prediction.targetTempC?.let {
                            " → ${String.format(Locale.US, "%.1f%s", celsiusToDisplayValue(it, unit), unit.symbol)}"
                        }.orEmpty()
                        Text(
                            text = "${probe.name}$targetText: ${formatPredictionSummary(prediction, unit)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextPrimary,
                        )
                    }
                }

                scrubFraction?.let { frac ->
                    val scrubX = xMin + (xSpan * frac.toDouble()).roundToLong()
                    val header = when {
                        !isPrediction -> "${formatClockMs(scrollAnchorMs + scrubX)} (${formatRelativeOffset(scrubX)})"
                        scrubX > nowMs + 5_000L -> "${formatClockMs(scrubX)} (projected)"
                        else -> formatClockMs(scrubX)
                    }
                    val parts = plotSeries.mapNotNull { series ->
                        val maxDist = (xSpan * 0.04).roundToLong().coerceAtLeast(10_000L)
                        var bestVal: Double? = null
                        var bestDist = Long.MAX_VALUE
                        for (pt in series.points) {
                            val v = pt.value ?: continue
                            val d = abs(pt.timestampMs - scrubX)
                            if (d < bestDist) {
                                bestDist = d
                                bestVal = v
                            }
                        }
                        if (bestVal == null || bestDist > maxDist) return@mapNotNull null
                        val suffix = if (series.dashed) "*" else ""
                        Triple(
                            series.color,
                            "${series.label.removeSuffix(" (projected)")}$suffix",
                            String.format(Locale.US, "%.1f%s", bestVal, unit.symbol),
                        )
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
                            parts.forEach { (color, name, valText) ->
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
                            .height(220.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isPrediction && !onHeat) {
                                "${probe.name} is not marked On heat. Mark it On heat on the probe card to view predictions, or switch to Scrolling mode."
                            } else {
                                "No valid sensor readings in current window."
                            },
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
                                .height(250.dp)
                                .padding(end = 6.dp),
                            verticalArrangement = Arrangement.SpaceBetween,
                            horizontalAlignment = Alignment.End,
                        ) {
                            Text(String.format(Locale.US, "%.0f%s", yMax, unit.symbol), style = MaterialTheme.typography.labelSmall, color = ThermIqColors.TextMuted)
                            Text(String.format(Locale.US, "%.0f%s", (yMin + yMax) / 2.0, unit.symbol), style = MaterialTheme.typography.labelSmall, color = ThermIqColors.TextMuted)
                            Text(String.format(Locale.US, "%.0f%s", yMin, unit.symbol), style = MaterialTheme.typography.labelSmall, color = ThermIqColors.TextMuted)
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(250.dp)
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
                                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                                }
                                for (step in 1..3) {
                                    val x = size.width * step / 4f
                                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                                }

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

                                heatStartMarkers.forEach { markerTs ->
                                    val x = ((markerTs - xMin) / xSpan).toFloat().coerceIn(0f, 1f) * size.width
                                    drawLine(
                                        color = Color(0xFFFFBE76).copy(alpha = 0.85f),
                                        start = Offset(x, 0f),
                                        end = Offset(x, size.height),
                                        strokeWidth = 1.3.dp.toPx(),
                                        pathEffect = dotEffect,
                                    )
                                }
                                restingMarkers.forEach { markerTs ->
                                    val x = ((markerTs - xMin) / xSpan).toFloat().coerceIn(0f, 1f) * size.width
                                    drawLine(
                                        color = Color(0xFF8EB9FF).copy(alpha = 0.85f),
                                        start = Offset(x, 0f),
                                        end = Offset(x, size.height),
                                        strokeWidth = 1.3.dp.toPx(),
                                        pathEffect = dotEffect,
                                    )
                                }

                                if (isPrediction && nowMs in xMin..xMax) {
                                    val x = ((nowMs - xMin) / xSpan).toFloat().coerceIn(0f, 1f) * size.width
                                    drawLine(Color(0xFF9FB0C0), Offset(x, 0f), Offset(x, size.height), 1.2.dp.toPx())
                                }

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
                                            val x = ((pt.timestampMs - xMin) / xSpan).toFloat().coerceIn(0f, 1f) * size.width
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
                                        drawCircle(series.color, 3.dp.toPx(), lastSingle)
                                    }
                                }

                                scrubFraction?.let { frac ->
                                    val x = frac * size.width
                                    drawLine(Color(0xFFD1DBE4), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                                }
                            }

                            val span = xMax - xMin
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                for (idx in 0..4) {
                                    val ts = xMin + (span.toDouble() * idx.toDouble() / 4.0).roundToLong()
                                    val label = if (!isPrediction) {
                                        formatRelativeAxisTick(ts, scrollAnchorMs, ::formatShortClockMs)
                                    } else {
                                        formatShortClockMs(ts)
                                    }
                                    Text(label, style = MaterialTheme.typography.labelSmall, color = ThermIqColors.TextMuted, maxLines = 1)
                                }
                            }
                        }
                    }
                }

                // Legend
                if (!isPrediction || onHeat) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PROFILE_DEPTH_CURVES.forEach { depth ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(modifier = Modifier.size(8.dp).background(depth.color, CircleShape))
                                Text(
                                    text = depth.label,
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
}

@Composable
private fun PopoverDropdown(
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
            Text("$label:", style = MaterialTheme.typography.labelSmall, color = ThermIqColors.TextMuted)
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
