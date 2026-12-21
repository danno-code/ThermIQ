package com.thermiq.android.ui

import androidx.compose.ui.graphics.Color
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.TimedPoint
import com.thermiq.android.model.buildProbeSeriesData
import com.thermiq.android.model.hasStartedOnHeat

data class ProfileDepthCurve(
    val key: String,
    val label: String,
    val shortLabel: String,
    val sensorType: String,
    val sensorIndex: Int?,
    val color: Color,
    val strokeDp: Float,
)

val PROFILE_DEPTH_CURVES: List<ProfileDepthCurve> = listOf(
    ProfileDepthCurve("core", "Food core", "Core", "food_core", null, Color(0xFFFFBF85), 2.5f),
    ProfileDepthCurve("s0", "Shaft 1 (tip)", "S1", "internal_shaft", 0, Color(0xFF67DDC7), 1.8f),
    ProfileDepthCurve("s1", "Shaft 2", "S2", "internal_shaft", 1, Color(0xFF8EB9FF), 1.8f),
    ProfileDepthCurve("s2", "Shaft 3", "S3", "internal_shaft", 2, Color(0xFFC3A6FF), 1.8f),
    ProfileDepthCurve("s3", "Shaft 4 (outer)", "S4", "internal_shaft", 3, Color(0xFFE5A2F5), 1.8f),
    ProfileDepthCurve("amb", "Ambient", "Amb", "ambient", null, Color(0xFF9FB0C0), 1.6f),
)

/**
 * Distinct hue family per probe (Core, Shaft 1–4, Ambient) so all sensors across
 * multiple probes remain distinguishable on the eye chart.
 */
val EYE_CHART_PALETTES: List<List<Color>> = listOf(
    // Probe 1 — Teal / Cyan
    listOf(
        Color(0xFF67DDC7),
        Color(0xFF3CC2AD),
        Color(0xFF56D4C4),
        Color(0xFF7CE5D6),
        Color(0xFFA8F0E6),
        Color(0xFF2C9A89),
    ),
    // Probe 2 — Blue / Sky
    listOf(
        Color(0xFF8EB9FF),
        Color(0xFF538EE8),
        Color(0xFF6DA1F2),
        Color(0xFF8DB6F7),
        Color(0xFFB4D0FB),
        Color(0xFF3E73C4),
    ),
    // Probe 3 — Violet / Magenta
    listOf(
        Color(0xFFE5A2F5),
        Color(0xFFC166DB),
        Color(0xFFCF7FE6),
        Color(0xFFDD99EE),
        Color(0xFFECC0F6),
        Color(0xFF9B48B5),
    ),
    // Probe 4 — Amber / Gold
    listOf(
        Color(0xFFFFBE76),
        Color(0xFFE88B35),
        Color(0xFFF2A14C),
        Color(0xFFF7B66B),
        Color(0xFFFCCE92),
        Color(0xFFC96F22),
    ),
)

data class PlotSeries(
    val id: String,
    val label: String,
    val color: Color,
    val strokeDp: Float,
    val dashed: Boolean,
    val points: List<TimedPoint>,
    val showInLegend: Boolean = true,
)

data class TargetMarkerLine(
    val valueDisplay: Double,
    val color: Color,
    val label: String,
)

data class EyeChartProbeLegendGroup(
    val probeId: String,
    val probeName: String,
    val accentColor: Color,
    val sensorSummary: String,
)

data class IndexedProbe(
    val originalIndex: Int,
    val probe: ProbeInfo,
)

/**
 * Returns only probes currently marked "On heat" while preserving each probe's original
 * index in `probes` so chart line/dot colors stay consistent.
 */
fun filterOnHeatProbesWithIndex(probes: List<ProbeInfo>): List<IndexedProbe> =
    probes.mapIndexedNotNull { originalIndex, probe ->
        if (hasStartedOnHeat(probe)) IndexedProbe(originalIndex, probe) else null
    }

/**
 * Builds multi-sensor eye-chart series across every probe (`Food core` bold solid,
 * `Shaft 1–4` solid, `Ambient` dashed). Channels with zero valid points are omitted.
 */
fun buildEyeChartPlotSeries(
    snapshots: List<TelemetrySnapshot>,
    probes: List<ProbeInfo>,
    unit: TemperatureUnit,
    recentCutoffMs: Long = 0L,
    stride: Int = 1,
    bucketSeconds: Int = 2,
): List<PlotSeries> {
    val result = mutableListOf<PlotSeries>()
    probes.forEachIndexed { probeIdx, probe ->
        val palette = EYE_CHART_PALETTES[probeIdx % EYE_CHART_PALETTES.size]
        PROFILE_DEPTH_CURVES.forEachIndexed { depthIdx, depth ->
            val points = buildProbeSeriesData(
                snapshots = snapshots,
                probeId = probe.id,
                sensorType = depth.sensorType,
                unit = unit,
                recentCutoffMs = recentCutoffMs,
                stride = stride,
                bucketSeconds = bucketSeconds,
                sensorIndex = depth.sensorIndex,
            )
            if (points.none { it.value != null && it.value.isFinite() }) return@forEachIndexed
            result.add(
                PlotSeries(
                    id = "${probe.id}:${depth.key}",
                    label = "${probe.name} · ${depth.shortLabel}",
                    color = palette[depthIdx % palette.size],
                    strokeDp = when (depth.key) {
                        "core" -> 2.3f
                        "amb" -> 1.8f
                        else -> 1.4f
                    },
                    dashed = depth.key == "amb",
                    points = points,
                    showInLegend = false,
                ),
            )
        }
    }
    return result
}

fun buildEyeChartLegendGroups(
    probes: List<ProbeInfo>,
    series: List<PlotSeries>,
): List<EyeChartProbeLegendGroup> {
    val ids = series.map { it.id }.toSet()
    return probes.mapIndexedNotNull { idx, probe ->
        val labels = PROFILE_DEPTH_CURVES
            .filter { "${probe.id}:${it.key}" in ids }
            .map { it.shortLabel }
        if (labels.isEmpty()) return@mapIndexedNotNull null
        EyeChartProbeLegendGroup(
            probeId = probe.id,
            probeName = probe.name,
            accentColor = EYE_CHART_PALETTES[idx % EYE_CHART_PALETTES.size].first(),
            sensorSummary = labels.joinToString(", "),
        )
    }
}
