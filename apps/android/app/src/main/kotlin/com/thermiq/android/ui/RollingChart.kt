package com.thermiq.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.formatLocalTime
import com.thermiq.android.model.parseUtcInstant
import com.thermiq.android.ui.theme.ThermIqColors
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RollingTemperatureChart(
    history: List<TelemetrySnapshot>,
    channel: ChartChannel,
    unit: TemperatureUnit,
    onChannelChange: (ChartChannel) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestProbes = history.lastOrNull()?.probes.orEmpty()
    val sensorType = when (channel) {
        ChartChannel.FOOD_CORE -> "food_core"
        ChartChannel.AMBIENT -> "ambient"
    }

    val timestamps = history.mapIndexed { idx, snap ->
        parseUtcInstant(snap.observed_at)?.toEpochMilli() ?: idx.toLong()
    }
    val minTime = timestamps.minOrNull() ?: 0L
    val maxTime = timestamps.maxOrNull() ?: 1L
    val timeSpan = (maxTime - minTime).coerceAtLeast(1L).toDouble()

    data class Series(
        val id: String,
        val name: String,
        val color: Color,
        val points: List<Pair<Long, Double?>>,
    )

    val seriesList = latestProbes.mapIndexed { idx, probe ->
        val points = history.mapIndexed { sampleIdx, snap ->
            val reading = snap.readings.firstOrNull {
                it.probe_id == probe.id && it.sensor_type == sensorType
            }
            val value = if (reading?.quality == "valid" &&
                reading.temperature_c != null &&
                reading.temperature_c.isFinite()
            ) {
                celsiusToDisplayValue(reading.temperature_c, unit)
            } else {
                null
            }
            timestamps[sampleIdx] to value
        }
        Series(
            id = probe.id,
            name = probe.name,
            color = ThermIqColors.ProbePalette[idx % ThermIqColors.ProbePalette.size],
            points = points,
        )
    }

    val allValues = seriesList.flatMap { it.points.mapNotNull { p -> p.second } }
    val rawMin = allValues.minOrNull() ?: 0.0
    val rawMax = allValues.maxOrNull() ?: 100.0
    val padding = ((rawMax - rawMin) * 0.12).coerceAtLeast(2.0)
    val yMin = floor((rawMin - padding) / 5.0) * 5.0
    val yMax = ceil((rawMax + padding) / 5.0) * 5.0
    val ySpan = (yMax - yMin).coerceAtLeast(5.0)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(ThermIqColors.Surface, RoundedCornerShape(12.dp))
            .border(1.dp, ThermIqColors.Border, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "Rolling chart",
                    style = MaterialTheme.typography.titleMedium,
                    color = ThermIqColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${history.size} samples · last ${formatLocalTime(history.last().observed_at)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ThermIqColors.TextSecondary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChannelChip(
                    label = "Core",
                    selected = channel == ChartChannel.FOOD_CORE,
                    onClick = { onChannelChange(ChartChannel.FOOD_CORE) },
                )
                ChannelChip(
                    label = "Ambient",
                    selected = channel == ChartChannel.AMBIENT,
                    onClick = { onChannelChange(ChartChannel.AMBIENT) },
                )
            }
        }

        if (allValues.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No valid readings in current rolling window.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ThermIqColors.TextSecondary,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .height(170.dp)
                        .padding(end = 8.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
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

                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(170.dp)
                        .background(ThermIqColors.Background, RoundedCornerShape(8.dp))
                        .border(1.dp, ThermIqColors.BorderSubtle, RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 10.dp),
                ) {
                    val gridColor = Color(0xFF283442)
                    val steps = 4
                    for (step in 0..steps) {
                        val y = size.height * step / steps.toFloat()
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }

                    seriesList.forEach { series ->
                        val path = Path()
                        var penDown = false
                        var singlePoint: Offset? = null
                        var validCount = 0

                        series.points.forEach { (t, temp) ->
                            if (temp == null) {
                                // Leave visible gap for missing / invalid telemetry samples.
                                penDown = false
                            } else {
                                val x = if (history.size == 1) {
                                    size.width / 2f
                                } else {
                                    ((t - minTime) / timeSpan).toFloat().coerceIn(0f, 1f) * size.width
                                }
                                val yNorm = ((temp - yMin) / ySpan).toFloat().coerceIn(0f, 1f)
                                val y = size.height - yNorm * size.height
                                if (!penDown) {
                                    path.moveTo(x, y)
                                    penDown = true
                                } else {
                                    path.lineTo(x, y)
                                }
                                singlePoint = Offset(x, y)
                                validCount += 1
                            }
                        }

                        if (validCount > 1) {
                            drawPath(
                                path = path,
                                color = series.color,
                                style = Stroke(
                                    width = 2.4.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                        }
                        singlePoint?.let { pt ->
                            drawCircle(
                                color = series.color,
                                radius = 3.2.dp.toPx(),
                                center = pt,
                            )
                        }
                    }
                }
            }
        }

        if (seriesList.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                seriesList.forEach { series ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .background(series.color, CircleShape),
                        )
                        Text(
                            text = series.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = ThermIqColors.TextSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = ThermIqColors.TealContainer,
            selectedLabelColor = ThermIqColors.TealText,
            labelColor = ThermIqColors.TextSecondary,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = ThermIqColors.Border,
            selectedBorderColor = ThermIqColors.TealBorder,
        ),
    )
}
