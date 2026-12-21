package com.thermiq.android.prediction

import com.thermiq.android.model.BLE_STALE_GAP_MS
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.TimedPoint
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.formatShortClockMs
import com.thermiq.android.model.parseUtcInstant
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sign
import kotlin.math.sqrt

const val PREDICTION_REFIT_INTERVAL_MS = 30_000L
const val PREDICTION_HISTORY_WINDOW_MS = 4L * 60L * 60_000L
const val PREDICTION_MAX_HORIZON_MS = 12L * 60L * 60_000L
const val PREDICTION_STALE_LIMIT_MS = 60_000L

private const val FIT_WINDOW_MS = 60L * 60_000L
private const val AMBIENT_WINDOW_MS = 45L * 60_000L
private const val START_TOLERANCE_MS = 2_000L
private const val UNREACHABLE_MARGIN_C = 0.5
private const val MIN_CURVE_POINTS = 24
private const val MAX_CURVE_POINTS = 96
private const val REMOVAL_CLIFF_C_PER_MIN = -10.0
private const val AMBIENT_HANDOFF_TAU_MS = 150_000.0
private val HISTORY_FETCH_BUCKETS_SEC = listOf(600, 1200, 1800, 3600, 7200, 14400)

data class SamplePoint(
    val t: Long,
    val v: Double,
)

enum class AmbientState(val label: String) {
    STEADY("steady"),
    RAMPING("ramping"),
    UNAVAILABLE("unavailable"),
}

data class AmbientPrediction(
    val state: AmbientState,
    val currentC: Double?,
    val steadyStateC: Double?,
    val targetAmbientC: Double?,
    val tauMs: Double,
    val points: List<Pair<Long, Double>>,
    val evaluate: (Long) -> Double?,
)

enum class ProbePredictionStatus {
    DISABLED,
    NOT_STARTED,
    UNAVAILABLE,
    WARMING_UP,
    REACHED,
    RESTING,
    REMOVED,
    INSUFFICIENT,
    UNREACHABLE,
    STALLED,
    BEYOND_HORIZON,
    ESTIMATED,
}

enum class ProbePredictionModel {
    TWO_NODE,
    ONE_NODE,
    LINEAR,
    NONE,
}

data class ProbePrediction(
    val probeId: String,
    val probeName: String,
    val foodType: String,
    val foodLabel: String,
    val state: ProbePredictionStatus,
    val model: ProbePredictionModel,
    val targetTempC: Double?,
    val targetAmbientC: Double?,
    val knownThicknessMm: Double?,
    val startedAtMs: Long?,
    val restingStartedAtMs: Long? = null,
    val targetReached: Boolean = false,
    val currentCoreC: Double?,
    val etaMs: Long?,
    val remainingMs: Long?,
    val elapsedMs: Long?,
    val steadyAmbientC: Double?,
    val effectiveShellCeilingC: Double?,
    val submergedShaftCount: Int,
    val points: List<Pair<Long, Double>>,
    val ambient: AmbientPrediction,
)

data class PredictionWindow(
    val startMs: Long,
    val endMs: Long,
    val fitTimeMs: Long,
)

data class PredictionFit(
    val fitTimeMs: Long,
    val predictions: List<ProbePrediction>,
    val window: PredictionWindow,
    val configKey: String,
    val serverHistoryVersion: Int,
)

private data class TwoNodeParams(
    val teffC: Double,
    val kShell: Double,
    val beta0: Double,
    val ambRefC: Double,
)

private data class KnownThicknessPriors(
    val betaPrior: RatePrior,
    val kShellPrior: RatePrior,
    val oneNodePrior: RatePrior,
)

private data class ShapeParams(
    val g2: Double,
    val g1: Double,
    val filmMm: Double,
)

private val THICKNESS_SHAPE_PARAMS = mapOf(
    FoodGeometryShape.SLAB to ShapeParams(g2 = 2.85, g1 = 2.95, filmMm = 8.5),
    FoodGeometryShape.HYBRID to ShapeParams(g2 = 3.45, g1 = 3.50, filmMm = 10.0),
    FoodGeometryShape.CYLINDER to ShapeParams(g2 = 3.90, g1 = 4.00, filmMm = 10.5),
    FoodGeometryShape.OVAL to ShapeParams(g2 = 4.15, g1 = 4.05, filmMm = 12.0),
)

private fun clamp(value: Double, minVal: Double, maxVal: Double): Double =
    max(minVal, min(maxVal, value))

private fun clampLong(value: Long, minVal: Long, maxVal: Long): Long =
    max(minVal, min(maxVal, value))

private fun roundToDecimals(value: Double, decimals: Int): Double {
    val factor = 10.0.pow(decimals.toDouble())
    return (value * factor).roundToLong() / factor
}

private fun readingTimestamp(reading: SensorReading, snapshotTs: Long): Long =
    parseUtcInstant(reading.measured_at)?.toEpochMilli() ?: snapshotTs

private fun extractChannelSeries(
    snapshots: List<TelemetrySnapshot>,
    probeId: String,
    sensorType: String,
    minTs: Long,
    sensorIndex: Int? = null,
): List<SamplePoint> {
    val byTime = HashMap<Long, Double>()
    for (snapshot in snapshots) {
        val snapTs = parseUtcInstant(snapshot.observed_at)?.toEpochMilli() ?: continue
        for (reading in snapshot.readings) {
            if (reading.probe_id != probeId || reading.sensor_type != sensorType) continue
            if (sensorIndex != null && reading.sensor_index != sensorIndex) continue
            val temp = reading.temperature_c
            if (reading.quality != "valid" || temp == null || !temp.isFinite()) continue
            val ts = readingTimestamp(reading, snapTs)
            if (ts < minTs) continue
            byTime[ts] = temp
        }
    }
    return byTime.entries
        .sortedBy { it.key }
        .map { SamplePoint(it.key, it.value) }
}

private data class ReadingStatus(
    val quality: String,
    val ts: Long,
    val value: Double?,
)

private fun latestReadingStatus(
    snapshots: List<TelemetrySnapshot>,
    probeId: String,
    sensorType: String,
    sensorIndex: Int? = null,
): ReadingStatus? {
    for (i in snapshots.indices.reversed()) {
        val snapshot = snapshots[i]
        val snapTs = parseUtcInstant(snapshot.observed_at)?.toEpochMilli() ?: continue
        val reading = snapshot.readings.firstOrNull { entry ->
            entry.probe_id == probeId &&
                entry.sensor_type == sensorType &&
                (sensorIndex == null || entry.sensor_index == sensorIndex)
        } ?: continue
        val temp = reading.temperature_c
        return ReadingStatus(
            quality = reading.quality,
            ts = readingTimestamp(reading, snapTs),
            value = if (reading.quality == "valid" && temp != null && temp.isFinite()) temp else null,
        )
    }
    return null
}

private fun interpolateAt(points: List<SamplePoint>, t: Long, maxGapMs: Long): Double? {
    if (points.isEmpty() || t < points.first().t || t > points.last().t) return null
    var lo = 0
    var hi = points.lastIndex
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val midT = points[mid].t
        when {
            midT == t -> return points[mid].v
            midT < t -> lo = mid + 1
            else -> hi = mid - 1
        }
    }
    val prev = points.getOrNull(hi) ?: return null
    val next = points.getOrNull(lo) ?: return null
    val dt = next.t - prev.t
    if (dt <= 0L || dt > maxGapMs) return null
    val frac = (t - prev.t).toDouble() / dt.toDouble()
    return prev.v + (next.v - prev.v) * frac
}

private fun smoothSeries(values: List<Double?>): List<Double?> {
    val n = values.size
    return List(n) { i ->
        val curr = values[i] ?: return@List null
        val prev = if (i > 0) values[i - 1] else null
        val next = if (i < n - 1) values[i + 1] else null
        when {
            prev != null && next != null -> 0.25 * prev + 0.5 * curr + 0.25 * next
            prev != null -> 0.35 * prev + 0.65 * curr
            next != null -> 0.65 * curr + 0.35 * next
            else -> curr
        }
    }
}

private fun median(values: List<Double>): Double {
    if (values.isEmpty()) return Double.NaN
    val sorted = values.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
}

private fun theilSenSlopePerMin(points: List<SamplePoint>): Double {
    if (points.size < 2) return 0.0
    val stride = max(1, points.size / 36)
    val sub = points.filterIndexed { idx, _ -> idx % stride == 0 || idx == points.lastIndex }
    val slopes = ArrayList<Double>()
    for (i in sub.indices) {
        for (j in i + 1 until sub.size) {
            val dtMin = (sub[j].t - sub[i].t) / 60_000.0
            if (dtMin >= 0.25) {
                slopes.add((sub[j].v - sub[i].v) / dtMin)
            }
        }
    }
    return if (slopes.isNotEmpty()) median(slopes) else 0.0
}

private fun sampleCurveTimestamps(startMs: Long, horizonMs: Long): List<Long> {
    val safeHorizon = max(60_000L, horizonMs)
    val count = ((safeHorizon / 30_000.0).roundToInt()).coerceIn(MIN_CURVE_POINTS, MAX_CURVE_POINTS)
    return List(count + 1) { i ->
        startMs + ((safeHorizon.toDouble() * i.toDouble()) / count.toDouble()).roundToLong()
    }
}

/**
 * Selects the smallest history fetch bucket covering all active cook start times plus 5m padding
 * so early-cook queries get high-resolution (2s–4s) buckets.
 */
fun computePredictionHistorySeconds(
    probes: List<ProbeInfo>,
    nowMs: Long,
): Int {
    val starts = probes.mapNotNull { p ->
        p.prediction_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
    }.filter { it <= nowMs + 60_000L }
    if (starts.isEmpty()) return HISTORY_FETCH_BUCKETS_SEC.first()
    val earliest = starts.minOrNull() ?: return HISTORY_FETCH_BUCKETS_SEC.first()
    val neededSec = max(0, ceil((nowMs - earliest) / 1_000.0).toInt()) + 300
    for (bucket in HISTORY_FETCH_BUCKETS_SEC) {
        if (neededSec <= bucket) return bucket
    }
    return HISTORY_FETCH_BUCKETS_SEC.last()
}

fun detectProbeRemoved(
    coreSamples: List<SamplePoint>,
    ambientSamples: List<SamplePoint>,
): Boolean {
    if (coreSamples.size < 3) return false
    val latest = coreSamples.last()
    var peak = coreSamples[0].v
    var peakIdx = 0
    for (i in 1 until coreSamples.size) {
        if (coreSamples[i].v > peak) {
            peak = coreSamples[i].v
            peakIdx = i
        }
    }
    if (peak < 45.0 || peak - latest.v < 6.0) return false

    val recentTail = coreSamples.filter { it.t >= latest.t - 90_000L }
    if (recentTail.size >= 3 && theilSenSlopePerMin(recentTail) > 1.0) {
        return false
    }

    var sawCliff = false
    for (i in max(1, peakIdx + 1) until coreSamples.size) {
        val dtMin = (coreSamples[i].t - coreSamples[i - 1].t) / 60_000.0
        if (dtMin > 0.0 && dtMin <= 2.5) {
            val rate = (coreSamples[i].v - coreSamples[i - 1].v) / dtMin
            if (rate <= REMOVAL_CLIFF_C_PER_MIN) {
                sawCliff = true
                break
            }
        }
    }
    if (sawCliff && latest.v < peak - 8.0) return true

    val latestAmb = ambientSamples.lastOrNull()?.v
    if (latestAmb != null && latestAmb < 38.0 && latest.v < 38.0 && abs(latest.v - latestAmb) < 8.0 && peak >= 55.0) {
        return true
    }
    return false
}

fun detectPulledForRest(
    ambientSamples: List<SamplePoint>,
    currentCoreC: Double,
    @Suppress("UNUSED_PARAMETER") targetTempC: Double?,
    fitTimeMs: Long,
    totalCoreRiseC: Double = 10.0,
): Boolean {
    if (ambientSamples.size < 3) return false
    if (currentCoreC < 38.0 && totalCoreRiseC < 4.0) return false
    val latestAmb = ambientSamples.last()
    if (fitTimeMs - latestAmb.t > PREDICTION_STALE_LIMIT_MS) return false

    val maxAmb = ambientSamples.maxOf { it.v }
    if (maxAmb < max(75.0, currentCoreC + 25.0)) return false

    val dropFromPeakC = maxAmb - latestAmb.v
    val pulledOut = dropFromPeakC >= 28.0 || latestAmb.v < currentCoreC + 10.0
    if (!pulledOut) return false

    val recentAmb = ambientSamples.filter { it.t >= latestAmb.t - 90_000L }
    if (recentAmb.size >= 3 && theilSenSlopePerMin(recentAmb) > 3.0) {
        return false
    }
    return true
}

private fun measureContiguousSteadyMs(
    series: List<SamplePoint>,
    steadyCenterC: Double,
    toleranceC: Double = 8.0,
): Long {
    if (series.size < 2) return 0L
    val latestTs = series.last().t
    var earliestSteadyTs = latestTs
    for (i in series.indices.reversed()) {
        if (abs(series[i].v - steadyCenterC) > toleranceC) break
        earliestSteadyTs = series[i].t
    }
    return max(0L, latestTs - earliestSteadyTs)
}

fun predictAmbient(
    ambientSamples: List<SamplePoint>,
    fitTimeMs: Long,
    horizonMs: Long = 30L * 60_000L,
    targetAmbientC: Double? = null,
    startedAtMs: Long? = null,
): AmbientPrediction {
    val validTargetAmb = targetAmbientC?.takeIf { it.isFinite() }

    fun fallbackFromTarget(): AmbientPrediction {
        if (validTargetAmb == null) {
            return AmbientPrediction(
                state = AmbientState.UNAVAILABLE,
                currentC = null,
                steadyStateC = null,
                targetAmbientC = null,
                tauMs = 5.0 * 60_000.0,
                points = emptyList(),
                evaluate = { null },
            )
        }
        val pts = sampleCurveTimestamps(fitTimeMs, horizonMs).map { it to roundToDecimals(validTargetAmb, 2) }
        return AmbientPrediction(
            state = AmbientState.RAMPING,
            currentC = null,
            steadyStateC = validTargetAmb,
            targetAmbientC = validTargetAmb,
            tauMs = 3.0 * 60_000.0,
            points = pts,
            evaluate = { validTargetAmb },
        )
    }

    if (ambientSamples.isEmpty()) return fallbackFromTarget()

    val recentCutoff = fitTimeMs - AMBIENT_WINDOW_MS
    val recent = ambientSamples.filter { it.t in recentCutoff..(fitTimeMs + 5_000L) }
    val series = if (recent.isNotEmpty()) recent else listOf(ambientSamples.last())
    val latest = series.last()
    if (fitTimeMs - latest.t > max(PREDICTION_STALE_LIMIT_MS, 2L * BLE_STALE_GAP_MS)) {
        return fallbackFromTarget()
    }

    val currentC = latest.v
    val spanMs = latest.t - series.first().t
    val elapsedMs = if (startedAtMs != null) max(0L, fitTimeMs - startedAtMs) else spanMs

    if (series.size < 4 || spanMs < 45_000L) {
        val steadyStateC = validTargetAmb ?: currentC
        val tauMs = if (validTargetAmb != null) 3.0 * 60_000.0 else 5.0 * 60_000.0
        val state = if (validTargetAmb != null && abs(validTargetAmb - currentC) > 3.0) {
            AmbientState.RAMPING
        } else {
            AmbientState.STEADY
        }
        val evaluate: (Long) -> Double = { dtMs ->
            steadyStateC + (currentC - steadyStateC) * exp(-max(0L, dtMs).toDouble() / tauMs)
        }
        val pts = sampleCurveTimestamps(fitTimeMs, horizonMs).map { t ->
            t to roundToDecimals(evaluate(t - fitTimeMs), 2)
        }
        return AmbientPrediction(state, currentC, steadyStateC, validTargetAmb, tauMs, pts, evaluate)
    }

    data class WindowStats(
        val slice: List<SamplePoint>,
        val slope: Double,
        val netDelta: Double,
        val mono: Double,
        val span: Long,
    )

    fun computeWindowStats(winMs: Long): WindowStats {
        val win = series.filter { it.t >= latest.t - winMs }
        val slice = if (win.size >= 3) win else series
        val slope = theilSenSlopePerMin(slice)
        val netDelta = slice.last().v - slice.first().v
        val lo = slice.minOf { it.v }
        val hi = slice.maxOf { it.v }
        val mono = abs(netDelta) / max(0.5, hi - lo)
        val span = slice.last().t - slice.first().t
        return WindowStats(slice, slope, netDelta, mono, span)
    }

    val stats5m = computeWindowStats(5L * 60_000L)
    val stats10m = computeWindowStats(10L * 60_000L)
    val slope5m = stats5m.slope
    val netDelta5m = stats5m.netDelta

    val prev5mSlice = series.filter { it.t >= latest.t - 10L * 60_000L && it.t < latest.t - 5L * 60_000L }
    val recentMean5m = stats5m.slice.sumOf { it.v } / max(1, stats5m.slice.size)
    val prevMean5m = if (prev5mSlice.size >= 3) {
        prev5mSlice.sumOf { it.v } / prev5mSlice.size
    } else {
        recentMean5m
    }
    val halfWindowMeanShift = recentMean5m - prevMean5m

    val isFastRamp = abs(slope5m) >= 0.5 &&
        abs(netDelta5m) >= 2.0 &&
        stats5m.mono >= 0.65 &&
        sign(slope5m) == sign(netDelta5m)

    val isSlowBoundaryRamp = stats10m.span >= (7.5 * 60_000.0).toLong() &&
        prev5mSlice.size >= 3 &&
        abs(halfWindowMeanShift) >= 2.2 &&
        abs(stats10m.slope) >= 0.25 &&
        abs(stats10m.netDelta) >= 3.2 &&
        stats10m.mono >= 0.78 &&
        sign(stats10m.slope) == sign(stats10m.netDelta) &&
        sign(halfWindowMeanShift) == sign(stats10m.netDelta) &&
        (abs(slope5m) < 0.1 || sign(slope5m) == sign(stats10m.slope))

    val isRamping = isFastRamp || isSlowBoundaryRamp
    val activeRampSlope = if (isFastRamp) slope5m else stats10m.slope

    var sensorState = AmbientState.STEADY
    var sensorSteadyC = currentC
    var sensorTauMs = 5.0 * 60_000.0

    if (!isRamping) {
        val steadyWin = series.filter { it.t >= latest.t - 6L * 60_000L }
        val halfLifeMs = 2.0 * 60_000.0
        var wSum = 0.0
        var vSum = 0.0
        for (pt in steadyWin) {
            val w = exp(-(latest.t - pt.t).toDouble() * ln(2.0) / halfLifeMs)
            wSum += w
            vSum += w * pt.v
        }
        var avgC = if (wSum > 0.0) vSum / wSum else currentC
        if (abs(netDelta5m) >= 1.2 && stats5m.mono >= 0.6) {
            avgC = if (netDelta5m > 0.0) max(avgC, currentC) else min(avgC, currentC)
        }
        sensorSteadyC = avgC
        sensorTauMs = 5.0 * 60_000.0
        sensorState = AmbientState.STEADY
    } else {
        sensorState = AmbientState.RAMPING
        val fitWinMs = if (isFastRamp) 10L * 60_000L else 16L * 60_000L
        val fitSlice = series.filter { it.t >= latest.t - fitWinMs }
        val t0 = fitSlice.first().t
        val n = fitSlice.size
        val rising = activeRampSlope > 0.0
        val defaultUpper = if (validTargetAmb != null && currentC < validTargetAmb) {
            min(290.0, validTargetAmb + 5.0)
        } else {
            min(290.0, currentC + 80.0)
        }
        val minBound = if (rising) currentC + 0.5 else max(15.0, currentC - 110.0)
        val maxBound = if (rising) max(minBound + 1.0, defaultUpper) else currentC - 0.5

        var bestSse = Double.POSITIVE_INFINITY
        var bestTss: Double? = null
        var bestTauMin = 6.0
        val tauCandidates = doubleArrayOf(1.0, 1.5, 2.5, 4.0, 5.5, 7.0, 8.0, 10.0, 13.0, 17.0, 22.0, 30.0, 40.0)

        for (tauMin in tauCandidates) {
            var s00 = 0.0
            var s01 = 0.0
            var s11 = 0.0
            var r0 = 0.0
            var r1 = 0.0
            for (i in 0 until n) {
                val dtMin = (fitSlice[i].t - t0) / 60_000.0
                val e = exp(-dtMin / tauMin)
                val w = 0.5 + 0.5 * (i.toDouble() / max(1, n - 1).toDouble())
                s00 += w
                s01 += w * e
                s11 += w * e * e
                r0 += w * fitSlice[i].v
                r1 += w * e * fitSlice[i].v
            }
            val det = s00 * s11 - s01 * s01
            if (abs(det) < 1e-9) continue
            val a = (r0 * s11 - r1 * s01) / det
            val b = (s00 * r1 - s01 * r0) / det
            if (rising && b >= -0.2) continue
            if (!rising && b <= 0.2) continue
            if (a < minBound || a > maxBound) continue

            var sse = 0.0
            for (i in 0 until n) {
                val dtMin = (fitSlice[i].t - t0) / 60_000.0
                val pred = a + b * exp(-dtMin / tauMin)
                val err = fitSlice[i].v - pred
                sse += err * err
            }
            if (sse < bestSse) {
                bestSse = sse
                bestTss = a
                bestTauMin = tauMin
            }
        }

        if (bestTss != null) {
            sensorSteadyC = bestTss
            sensorTauMs = bestTauMin * 60_000.0
        } else {
            val lo = min(minBound, maxBound)
            val hi = max(minBound, maxBound)
            sensorSteadyC = clamp(currentC + activeRampSlope * 4.0, lo, hi)
            sensorTauMs = 5.0 * 60_000.0
        }
    }

    var state = sensorState
    var steadyStateC = sensorSteadyC
    var tauMs = sensorTauMs

    if (validTargetAmb != null) {
        val stillPreWarmup = elapsedMs < 6L * 60_000L && validTargetAmb - currentC > 45.0 && slope5m > -1.0
        val activeSlope = if (sensorState == AmbientState.RAMPING) activeRampSlope else slope5m
        val fallingAwayFromCooker = activeSlope <= -1.2 && validTargetAmb > currentC + 10.0

        if (fallingAwayFromCooker) {
            steadyStateC = sensorSteadyC
            tauMs = sensorTauMs
            state = sensorState
        } else if (sensorState == AmbientState.RAMPING || stillPreWarmup) {
            val movingTowardTarget = sign(validTargetAmb - currentC) == sign(activeSlope) || stillPreWarmup
            val warmupDecay = exp(-max(0.0, elapsedMs - 150_000.0) / 270_000.0)
            val targetWeight = if (movingTowardTarget) 0.88 * warmupDecay else 0.0
            steadyStateC = targetWeight * validTargetAmb + (1.0 - targetWeight) * sensorSteadyC

            tauMs = if (stillPreWarmup && elapsedMs < 3L * 60_000L) {
                3.5 * 60_000.0
            } else {
                val gap = steadyStateC - currentC
                if (abs(activeSlope) >= 0.2 && sign(gap) == sign(activeSlope)) {
                    clamp(abs(gap) / abs(activeSlope), 2.5, 35.0) * 60_000.0
                } else {
                    sensorTauMs
                }
            }
            state = if (abs(steadyStateC - currentC) > 2.0) AmbientState.RAMPING else AmbientState.STEADY
        } else {
            val steadyDurationMs = measureContiguousSteadyMs(series, sensorSteadyC)
            val steadyDecay = exp(-steadyDurationMs.toDouble() / AMBIENT_HANDOFF_TAU_MS)
            val elapsedDecay = exp(-max(0.0, elapsedMs - 150_000.0) / 270_000.0)
            val targetWeight = min(steadyDecay, elapsedDecay)
            steadyStateC = targetWeight * validTargetAmb + (1.0 - targetWeight) * sensorSteadyC
            tauMs = 5.0 * 60_000.0
            state = AmbientState.STEADY
        }
    }

    val evaluate: (Long) -> Double = { dtMs ->
        steadyStateC + (currentC - steadyStateC) * exp(-max(0L, dtMs).toDouble() / tauMs)
    }
    val pts = sampleCurveTimestamps(fitTimeMs, horizonMs).map { t ->
        t to roundToDecimals(evaluate(t - fitTimeMs), 2)
    }

    return AmbientPrediction(state, currentC, steadyStateC, validTargetAmb, tauMs, pts, evaluate)
}

private data class ShellSeriesResult(
    val shellGrid: List<Double?>,
    val submergedIndices: List<Int>,
)

private fun buildSubmergedShellSeries(
    snapshots: List<TelemetrySnapshot>,
    probeId: String,
    minTs: Long,
    gridTimes: List<Long>,
    coreGrid: List<Double?>,
    ambientGrid: List<Double?>,
    maxGapMs: Long,
    maxSubmergedRatio: Double,
): ShellSeriesResult {
    val shaftGrids = (0..3).mapNotNull { idx ->
        val raw = extractChannelSeries(snapshots, probeId, "internal_shaft", minTs, idx)
        if (raw.size < 4) return@mapNotNull null
        idx to gridTimes.map { t -> interpolateAt(raw, t, maxGapMs) }
    }
    if (shaftGrids.isEmpty()) {
        return ShellSeriesResult(List(gridTimes.size) { null }, emptyList())
    }

    val recentStart = max(0, gridTimes.size - max(6, (gridTimes.size * 0.4).toInt()))
    val submerged = ArrayList<Pair<Int, List<Double?>>>()

    for ((idx, values) in shaftGrids) {
        val ratios = ArrayList<Double>()
        val deltas = ArrayList<Double>()
        for (i in recentStart until gridTimes.size) {
            val sVal = values[i] ?: continue
            val cVal = coreGrid[i] ?: continue
            val aVal = ambientGrid[i]
            deltas.add(sVal - cVal)
            if (aVal != null && aVal - cVal > 5.0) {
                ratios.add((sVal - cVal) / (aVal - cVal))
            }
        }
        if (deltas.size < 3) continue
        val medDelta = median(deltas)
        val medRatio = if (ratios.size >= 3) median(ratios) else 0.35
        if (medRatio > maxSubmergedRatio) break
        if (medDelta >= 0.4) submerged.add(idx to values)
    }

    if (submerged.isEmpty()) {
        return ShellSeriesResult(List(gridTimes.size) { null }, emptyList())
    }

    val shellGrid = List(gridTimes.size) { i ->
        var wSum = 0.0
        var vSum = 0.0
        for ((idx, values) in submerged) {
            val value = values[i] ?: continue
            val weight = (idx + 1).toDouble()
            wSum += weight
            vSum += weight * value
        }
        if (wSum > 0.0) vSum / wSum else null
    }
    return ShellSeriesResult(shellGrid, submerged.map { it.first })
}

private fun fitTwoNodeParams(
    gridTimes: List<Long>,
    coreSmooth: List<Double?>,
    shellSmooth: List<Double?>,
    ambientSmooth: List<Double?>,
    ambientSS: Double,
    stepMin: Double,
    decayMs: Double,
    initialMinCoreC: Double,
    coreRiseC: Double,
    profile: FoodThermalProfile,
    knownPriors: KnownThicknessPriors? = null,
): TwoNodeParams? {
    val n = gridTimes.size
    if (n < 5) return null
    val endTs = gridTimes.last()

    val validShell = shellSmooth.filterNotNull()
    if (validShell.size < 5) return null
    val latestShell = validShell.last()
    val shellRise = latestShell - validShell.first()

    var betaStartIdx = 1
    if (coreRiseC >= 1.0) {
        val latestCore = coreSmooth.filterNotNull().lastOrNull() ?: initialMinCoreC
        val thawFloorC = if (initialMinCoreC <= 2.5 && latestCore >= 8.0) 5.0 else initialMinCoreC + 0.3
        val toeThresholdC = max(thawFloorC, initialMinCoreC + min(2.5, max(0.3, 0.18 * coreRiseC)))
        val activeIdx = coreSmooth.indexOfFirst { it != null && it >= toeThresholdC }
        if (activeIdx > 1 && n - activeIdx >= 5) betaStartIdx = activeIdx
    }

    val activeBetaPrior = knownPriors?.betaPrior ?: profile.betaPrior
    val activeKShellPrior = knownPriors?.kShellPrior ?: profile.kShellPrior
    val phaseFn = profile.phaseFactor

    var betaNum = if (activeBetaPrior != null) activeBetaPrior.weight * activeBetaPrior.value else 0.0
    var betaDen = activeBetaPrior?.weight ?: 0.0
    var betaPairs = 0

    for (i in betaStartIdx until n - 1) {
        val cPrev = coreSmooth[i - 1] ?: continue
        val cCurr = coreSmooth[i] ?: continue
        val cNext = coreSmooth[i + 1] ?: continue
        val sCurr = shellSmooth[i] ?: continue
        val phase = phaseFn?.invoke(cCurr) ?: 1.0
        val grad = (sCurr - cCurr) * phase
        if (grad <= 0.3) continue
        val dTc = (cNext - cPrev) / (2.0 * stepMin)
        val w = exp(-(endTs - gridTimes[i]).toDouble() / decayMs)
        betaNum += w * grad * dTc
        betaDen += w * grad * grad
        betaPairs += 1
    }

    if ((betaPairs < 3 && activeBetaPrior == null) || betaDen <= 1e-6) return null
    val rawBeta = betaNum / betaDen
    if (!rawBeta.isFinite() || rawBeta <= 0.0003) return null
    val beta0 = clamp(rawBeta, 0.0005, 0.3)

    val wetPrior = max(latestShell + 2.0, wetSurfaceCeilingForProfile(ambientSS, profile))
    val minTeff = max(
        latestShell + 1.5,
        if (ambientSS > 115.0) {
            min(wetPrior - 8.0, profile.wetCeilingBaseC - 4.0)
        } else {
            min(ambientSS - 1.0, max(latestShell + 2.0, 70.0))
        },
    )
    val maxTeff = max(minTeff + 0.5, min(ambientSS, max(wetPrior + 10.0, latestShell + 15.0)))
    val priorTeff = clamp(wetPrior, minTeff, maxTeff)
    val hasCalibratedK = activeKShellPrior != null
    val priorWeight = if (hasCalibratedK) {
        if (shellRise < 25.0 || latestShell < 75.0) 0.12 else 0.03
    } else {
        if (shellRise < 25.0 || latestShell < 75.0) 0.05 else 0.008
    }

    var bestScore = Double.POSITIVE_INFINITY
    var bestTeff = priorTeff
    var bestKShell = 0.0
    var found = false

    val steps = 32
    for (g in 0..steps) {
        val teff = minTeff + (maxTeff - minTeff) * (g.toDouble() / steps.toDouble())
        var num = if (activeKShellPrior != null) activeKShellPrior.weight * activeKShellPrior.value else 0.0
        var den = activeKShellPrior?.weight ?: 0.0
        var pairs = 0
        for (i in 1 until n - 1) {
            val sPrev = shellSmooth[i - 1] ?: continue
            val sCurr = shellSmooth[i] ?: continue
            val sNext = shellSmooth[i + 1] ?: continue
            val aCurr = ambientSmooth[i]
            val teffI = if (aCurr != null) {
                min(aCurr, teff + profile.wetCeilingSlope * (aCurr - ambientSS))
            } else {
                teff
            }
            val gap = teffI - sCurr
            if (gap <= 0.5) continue
            val dTs = (sNext - sPrev) / (2.0 * stepMin)
            val w = exp(-(endTs - gridTimes[i]).toDouble() / decayMs)
            num += w * gap * dTs
            den += w * gap * gap
            pairs += 1
        }
        if ((pairs < 3 && !hasCalibratedK) || den <= 1e-6) continue
        val k = clamp(num / den, 0.0005, 0.3)

        var residSum = 0.0
        var wTotal = 0.0
        for (i in 1 until n - 1) {
            val sPrev = shellSmooth[i - 1] ?: continue
            val sCurr = shellSmooth[i] ?: continue
            val sNext = shellSmooth[i + 1] ?: continue
            val aCurr = ambientSmooth[i]
            val teffI = if (aCurr != null) {
                min(aCurr, teff + profile.wetCeilingSlope * (aCurr - ambientSS))
            } else {
                teff
            }
            val dTs = (sNext - sPrev) / (2.0 * stepMin)
            val pred = k * (teffI - sCurr)
            val w = exp(-(endTs - gridTimes[i]).toDouble() / decayMs)
            val err = dTs - pred
            residSum += w * err * err
            wTotal += w
        }
        if (wTotal <= 0.0) continue
        val mse = residSum / wTotal
        val priorPenalty = priorWeight * ((teff - priorTeff) / 10.0).pow(2.0)
        val score = mse + priorPenalty
        if (score < bestScore) {
            bestScore = score
            bestTeff = teff
            bestKShell = k
            found = true
        }
    }

    if (!found || bestKShell <= 0.0002) return null
    return TwoNodeParams(teffC = bestTeff, kShell = bestKShell, beta0 = beta0, ambRefC = ambientSS)
}

private fun fitOneNodeK(
    gridTimes: List<Long>,
    coreSmooth: List<Double?>,
    ambientSmooth: List<Double?>,
    stepMin: Double,
    decayMs: Double,
    targetTempC: Double,
    profile: FoodThermalProfile,
    kPrior: RatePrior? = null,
): Double? {
    val n = gridTimes.size
    if (n < 5) return null
    val endTs = gridTimes.last()

    var num = if (kPrior != null) kPrior.weight * kPrior.value else 0.0
    var den = kPrior?.weight ?: 0.0
    var pairs = 0
    for (i in 1 until n - 1) {
        val cPrev = coreSmooth[i - 1] ?: continue
        val cCurr = coreSmooth[i] ?: continue
        val cNext = coreSmooth[i + 1] ?: continue
        val aCurr = ambientSmooth[i] ?: continue
        val effAmb = min(aCurr, max(targetTempC + 2.0, wetSurfaceCeilingForProfile(aCurr, profile)))
        val gap = effAmb - cCurr
        if (gap <= 1.0) continue
        val dTc = (cNext - cPrev) / (2.0 * stepMin)
        val w = exp(-(endTs - gridTimes[i]).toDouble() / decayMs)
        num += w * gap * dTc
        den += w * gap * gap
        pairs += 1
    }
    if ((pairs < 3 && kPrior == null) || den <= 1e-6) return null
    val k = num / den
    if (!k.isFinite() || k <= 0.0002) return null
    return clamp(k, 0.0003, 0.25)
}

private data class IntegrationResult(
    val etaMs: Long?,
    val remainingMs: Long?,
    val points: List<Pair<Long, Double>>,
)

private fun downsampleTrace(
    trace: List<Pair<Long, Double>>,
    maxPoints: Int = MAX_CURVE_POINTS,
): List<Pair<Long, Double>> {
    if (trace.size <= maxPoints) {
        return trace.map { (t, v) -> t to roundToDecimals(v, 2) }
    }
    val stride = ceil((trace.size - 1).toDouble() / (maxPoints - 1).toDouble()).toInt().coerceAtLeast(1)
    val out = ArrayList<Pair<Long, Double>>(maxPoints)
    var i = 0
    while (i < trace.lastIndex) {
        val item = trace[i]
        out.add(item.first to roundToDecimals(item.second, 2))
        i += stride
    }
    val last = trace.last()
    out.add(last.first to roundToDecimals(last.second, 2))
    return out
}

private fun integrateTwoNode(
    fitTimeMs: Long,
    core0: Double,
    shell0: Double,
    targetTempC: Double,
    params: TwoNodeParams,
    ambient: AmbientPrediction,
    profile: FoodThermalProfile,
): IntegrationResult {
    val dtMin = if (profile.minSpanMs <= 90_000L) 0.25 else 0.5
    val maxSteps = ceil(PREDICTION_MAX_HORIZON_MS / 60_000.0 / dtMin).toInt()
    val rawTrace = ArrayList<Pair<Long, Double>>(min(maxSteps + 1, 512))
    rawTrace.add(fitTimeMs to core0)

    var tc = core0
    var ts = max(shell0, core0)
    var etaMs: Long? = null
    var remainingMs: Long? = null
    val phaseFn = profile.phaseFactor

    fun teffAt(minElapsed: Double): Double {
        val ambNow = ambient.evaluate((minElapsed * 60_000.0).roundToLong()) ?: params.ambRefC
        val ambDelta = ambNow - params.ambRefC
        return min(ambNow, params.teffC + profile.wetCeilingSlope * ambDelta)
    }

    for (step in 1..maxSteps) {
        val tMin = (step - 1) * dtMin
        val teff1 = teffAt(tMin)
        val beta1 = params.beta0 * (phaseFn?.invoke(tc) ?: 1.0)
        val k1c = beta1 * (ts - tc)
        val k1s = params.kShell * (teff1 - ts)

        val tcMid = tc + 0.5 * dtMin * k1c
        val tsMid = ts + 0.5 * dtMin * k1s
        val teffMid = teffAt(tMin + 0.5 * dtMin)
        val betaMid = params.beta0 * (phaseFn?.invoke(tcMid) ?: 1.0)
        val k2c = betaMid * (tsMid - tcMid)
        val k2s = params.kShell * (teffMid - tsMid)

        val nextTc = tc + dtMin * k2c
        val nextTs = ts + dtMin * k2s
        val nextTimeMs = fitTimeMs + (step * dtMin * 60_000.0).roundToLong()

        if (nextTc >= targetTempC && tc < targetTempC) {
            val frac = if (nextTc > tc) (targetTempC - tc) / (nextTc - tc) else 1.0
            val crossMin = (step - 1 + frac) * dtMin
            remainingMs = (crossMin * 60_000.0).roundToLong()
            etaMs = fitTimeMs + remainingMs
            rawTrace.add(etaMs to targetTempC)
            break
        }

        tc = nextTc
        ts = nextTs
        rawTrace.add(nextTimeMs to tc)
    }

    return IntegrationResult(etaMs, remainingMs, downsampleTrace(rawTrace))
}

private fun integrateOneNode(
    fitTimeMs: Long,
    core0: Double,
    targetTempC: Double,
    k: Double,
    ambient: AmbientPrediction,
    profile: FoodThermalProfile,
): IntegrationResult {
    val dtMin = if (profile.minSpanMs <= 90_000L) 0.25 else 0.5
    val maxSteps = ceil(PREDICTION_MAX_HORIZON_MS / 60_000.0 / dtMin).toInt()
    val rawTrace = ArrayList<Pair<Long, Double>>(min(maxSteps + 1, 512))
    rawTrace.add(fitTimeMs to core0)

    var tc = core0
    var etaMs: Long? = null
    var remainingMs: Long? = null

    fun ambAt(minElapsed: Double): Double {
        val rawAmb = ambient.evaluate((minElapsed * 60_000.0).roundToLong()) ?: (ambient.steadyStateC ?: tc)
        return min(rawAmb, max(targetTempC + 2.0, wetSurfaceCeilingForProfile(rawAmb, profile)))
    }

    for (step in 1..maxSteps) {
        val tMin = (step - 1) * dtMin
        val k1 = k * (ambAt(tMin) - tc)
        val tcMid = tc + 0.5 * dtMin * k1
        val k2 = k * (ambAt(tMin + 0.5 * dtMin) - tcMid)

        val nextTc = tc + dtMin * k2
        val nextTimeMs = fitTimeMs + (step * dtMin * 60_000.0).roundToLong()

        if (nextTc >= targetTempC && tc < targetTempC) {
            val frac = if (nextTc > tc) (targetTempC - tc) / (nextTc - tc) else 1.0
            val crossMin = (step - 1 + frac) * dtMin
            remainingMs = (crossMin * 60_000.0).roundToLong()
            etaMs = fitTimeMs + remainingMs
            rawTrace.add(etaMs to targetTempC)
            break
        }

        tc = nextTc
        rawTrace.add(nextTimeMs to tc)
    }

    return IntegrationResult(etaMs, remainingMs, downsampleTrace(rawTrace))
}

private fun effectiveSurfaceFilmMm(baseFilmMm: Double, ambSteadyC: Double): Double {
    val scale = clamp((195.0 / max(85.0, ambSteadyC)).pow(0.95), 0.85, 1.85)
    return baseFilmMm * scale
}

private fun deriveKnownThicknessPriors(
    knownThicknessMm: Double,
    ambSteadyC: Double?,
    profile: FoodThermalProfile,
): KnownThicknessPriors {
    val hMm = clamp(knownThicknessMm, 5.0, 300.0)
    val shapeParams = THICKNESS_SHAPE_PARAMS[profile.geometryShape] ?: ShapeParams(3.45, 3.50, 10.0)
    val alpha = profile.thermalDiffusivityMm2PerMin
    val ambRef = ambSteadyC ?: 180.0
    val filmActual = effectiveSurfaceFilmMm(shapeParams.filmMm, ambRef)

    val lamRef = (alpha * shapeParams.g2 * shapeParams.g2) / ((hMm + shapeParams.filmMm).pow(2.0))
    val r0 = if (profile.betaPrior != null && profile.kShellPrior != null && profile.betaPrior.value > 0.0) {
        clamp(profile.kShellPrior.value / profile.betaPrior.value, 0.35, 0.85)
    } else {
        0.52
    }
    val betaKnown = clamp(lamRef * ((1.0 + r0) / r0), 0.002, 0.28)
    val lamAmb = (alpha * shapeParams.g2 * shapeParams.g2) / ((hMm + filmActual).pow(2.0))
    val invKs = max(1.0 / 0.28, 1.0 / max(0.0005, lamAmb) - 1.0 / betaKnown)
    val ksKnown = clamp(1.0 / invKs, 0.002, 0.28)
    val k1Known = clamp((alpha * shapeParams.g1 * shapeParams.g1) / ((hMm + filmActual).pow(2.0)), 0.001, 0.25)

    return KnownThicknessPriors(
        betaPrior = RatePrior(betaKnown, 6000.0),
        kShellPrior = RatePrior(ksKnown, 90_000.0),
        oneNodePrior = RatePrior(k1Known, 90_000.0),
    )
}

fun predictProbe(
    snapshots: List<TelemetrySnapshot>,
    probe: ProbeInfo,
    fitTimeMs: Long,
    ambientHorizonMs: Long = 30L * 60_000L,
): ProbePrediction {
    val profile = getFoodThermalProfile(probe.food_type)
    val targetTempC = probe.target_temp_c?.takeIf { it.isFinite() }
    val targetAmbientC = probe.target_ambient_c?.takeIf { it.isFinite() }
    val knownThicknessMm = probe.known_thickness_mm?.takeIf { it.isFinite() && it in 5.0..300.0 }
    val startedAtMs = probe.prediction_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
    val restingStartedAtMs = if (startedAtMs != null) {
        probe.resting_started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
    } else {
        null
    }

    val ambientMinTs = if (startedAtMs != null) {
        max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - AMBIENT_WINDOW_MS)
    } else {
        fitTimeMs - AMBIENT_WINDOW_MS
    }
    val ambientSamples = extractChannelSeries(snapshots, probe.id, "ambient", ambientMinTs)
    val ambient = predictAmbient(
        ambientSamples = ambientSamples,
        fitTimeMs = fitTimeMs,
        horizonMs = ambientHorizonMs,
        targetAmbientC = targetAmbientC,
        startedAtMs = startedAtMs,
    )

    val latestCore = latestReadingStatus(snapshots, probe.id, "food_core")
    val coreValidAndFresh = latestCore != null &&
        latestCore.quality == "valid" &&
        latestCore.value != null &&
        fitTimeMs - latestCore.ts <= PREDICTION_STALE_LIMIT_MS
    val currentCoreC = if (coreValidAndFresh) latestCore.value else null

    val base = ProbePrediction(
        probeId = probe.id,
        probeName = probe.name,
        foodType = profile.id,
        foodLabel = profile.label,
        state = ProbePredictionStatus.DISABLED,
        model = ProbePredictionModel.NONE,
        targetTempC = targetTempC,
        targetAmbientC = targetAmbientC,
        knownThicknessMm = knownThicknessMm,
        startedAtMs = startedAtMs,
        restingStartedAtMs = restingStartedAtMs,
        targetReached = false,
        currentCoreC = currentCoreC,
        etaMs = null,
        remainingMs = null,
        elapsedMs = startedAtMs?.let { max(0L, fitTimeMs - it) },
        steadyAmbientC = ambient.steadyStateC,
        effectiveShellCeilingC = null,
        submergedShaftCount = 0,
        points = emptyList(),
        ambient = ambient,
    )

    if (startedAtMs == null) {
        return base.copy(state = if (targetTempC == null) ProbePredictionStatus.DISABLED else ProbePredictionStatus.NOT_STARTED)
    }
    if (currentCoreC == null) {
        return base.copy(state = if (targetTempC == null) ProbePredictionStatus.DISABLED else ProbePredictionStatus.UNAVAILABLE)
    }

    val allCoreSinceStart = extractChannelSeries(snapshots, probe.id, "food_core", startedAtMs - START_TOLERANCE_MS)
    if (detectProbeRemoved(allCoreSinceStart, ambientSamples)) {
        return base.copy(state = if (targetTempC == null) ProbePredictionStatus.DISABLED else ProbePredictionStatus.REMOVED)
    }
    val initialSliceAll = allCoreSinceStart.take(min(8, allCoreSinceStart.size))
    val initialMinAllC = initialSliceAll.minOfOrNull { it.v } ?: currentCoreC
    val totalCoreRiseC = currentCoreC - initialMinAllC
    val peakCoreC = max(currentCoreC, allCoreSinceStart.maxOfOrNull { it.v } ?: currentCoreC)
    val targetReached = targetTempC != null && peakCoreC >= targetTempC
    val baseWithPeak = base.copy(targetReached = targetReached)

    if (restingStartedAtMs != null) {
        return baseWithPeak.copy(
            state = ProbePredictionStatus.RESTING,
            restingStartedAtMs = restingStartedAtMs,
            remainingMs = 0L,
            etaMs = fitTimeMs,
        )
    }

    if (detectPulledForRest(ambientSamples, currentCoreC, targetTempC, fitTimeMs, totalCoreRiseC)) {
        return baseWithPeak.copy(
            state = ProbePredictionStatus.RESTING,
            restingStartedAtMs = fitTimeMs,
            remainingMs = 0L,
            etaMs = fitTimeMs,
        )
    }

    if (targetTempC == null) {
        return baseWithPeak.copy(state = ProbePredictionStatus.DISABLED)
    }

    if (currentCoreC >= targetTempC) {
        return baseWithPeak.copy(
            state = ProbePredictionStatus.REACHED,
            targetReached = true,
            remainingMs = 0L,
            etaMs = fitTimeMs,
        )
    }

    if (peakCoreC >= targetTempC) {
        return baseWithPeak.copy(state = ProbePredictionStatus.RESTING, targetReached = true, remainingMs = 0L, etaMs = fitTimeMs)
    }

    val fitMinTs = max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - FIT_WINDOW_MS)
    val coreSamples = allCoreSinceStart.filter { it.t >= fitMinTs }
    val coreSpanMs = if (coreSamples.size >= 2) coreSamples.last().t - coreSamples.first().t else 0L
    if (coreSamples.size < 5 || coreSpanMs < profile.minSpanMs) {
        return base.copy(state = ProbePredictionStatus.INSUFFICIENT)
    }

    val steadyAmb = ambient.steadyStateC
    if (steadyAmb != null && targetTempC >= steadyAmb - UNREACHABLE_MARGIN_C) {
        return base.copy(state = ProbePredictionStatus.UNREACHABLE)
    }

    val initialSlice = allCoreSinceStart.take(min(8, allCoreSinceStart.size))
    val initialMinCoreC = initialSlice.minOf { it.v }
    val coreRiseC = currentCoreC - initialMinCoreC
    val elapsedMs = max(0L, fitTimeMs - startedAtMs)
    val requiredWarmupRiseC = if (initialMinCoreC <= 2.5 && knownThicknessMm == null) {
        max(2.5, profile.warmupMinCoreRiseC)
    } else {
        profile.warmupMinCoreRiseC
    }
    if (elapsedMs < profile.warmupMaxMs && coreRiseC < requiredWarmupRiseC) {
        return base.copy(state = ProbePredictionStatus.WARMING_UP)
    }

    val gridStart = coreSamples.first().t
    val gridEnd = coreSamples.last().t
    val minStepMs = if (profile.minSpanMs <= 90_000L) 5_000L else 10_000L
    val stepMs = clampLong(((gridEnd - gridStart) / 60.0).roundToLong(), minStepMs, 60_000L)
    val stepMin = stepMs / 60_000.0
    val maxGapMs = max(BLE_STALE_GAP_MS * 2L, stepMs * 4L)

    val gridTimes = ArrayList<Long>()
    var t = gridStart
    while (t < gridEnd) {
        gridTimes.add(t)
        t += stepMs
    }
    gridTimes.add(gridEnd)

    val coreGrid = gridTimes.map { ts -> interpolateAt(coreSamples, ts, maxGapMs) }
    val ambientGrid = if (ambientSamples.isNotEmpty()) {
        gridTimes.map { ts -> interpolateAt(ambientSamples, ts, maxGapMs) ?: ambient.steadyStateC }
    } else {
        List(gridTimes.size) { ambient.steadyStateC }
    }

    val shellResult = buildSubmergedShellSeries(
        snapshots = snapshots,
        probeId = probe.id,
        minTs = fitMinTs,
        gridTimes = gridTimes,
        coreGrid = coreGrid,
        ambientGrid = ambientGrid,
        maxGapMs = maxGapMs,
        maxSubmergedRatio = profile.maxSubmergedRatio,
    )

    val coreSmooth = smoothSeries(coreGrid)
    val shellSmooth = smoothSeries(shellResult.shellGrid)
    val ambientSmooth = smoothSeries(ambientGrid)

    val recentCoreSlice = coreSamples.filter { it.t >= gridEnd - min(coreSpanMs, 12L * 60_000L) }
    val recentCoreSlope = theilSenSlopePerMin(if (recentCoreSlice.size >= 4) recentCoreSlice else coreSamples)

    val spanMs = max(60_000L, gridEnd - gridStart)
    val decayMs = clamp(0.22 * spanMs, profile.decayBoundsMs.first.toDouble(), profile.decayBoundsMs.second.toDouble())
    val latestShellC = shellSmooth.lastOrNull { it != null }
    val knownPriors = knownThicknessMm?.let { deriveKnownThicknessPriors(it, ambient.steadyStateC, profile) }

    if (shellResult.submergedIndices.isNotEmpty() &&
        latestShellC != null &&
        ambient.state != AmbientState.UNAVAILABLE &&
        steadyAmb != null
    ) {
        if (elapsedMs >= 30L * 60_000L && recentCoreSlope <= 0.015) {
            return base.copy(
                state = ProbePredictionStatus.STALLED,
                submergedShaftCount = shellResult.submergedIndices.size,
            )
        }
        val twoNode = fitTwoNodeParams(
            gridTimes = gridTimes,
            coreSmooth = coreSmooth,
            shellSmooth = shellSmooth,
            ambientSmooth = ambientSmooth,
            ambientSS = steadyAmb,
            stepMin = stepMin,
            decayMs = decayMs,
            initialMinCoreC = initialMinCoreC,
            coreRiseC = coreRiseC,
            profile = profile,
            knownPriors = knownPriors,
        )
        if (twoNode != null) {
            val sim = integrateTwoNode(fitTimeMs, currentCoreC, latestShellC, targetTempC, twoNode, ambient, profile)
            return base.copy(
                state = if (sim.etaMs != null) ProbePredictionStatus.ESTIMATED else ProbePredictionStatus.BEYOND_HORIZON,
                model = ProbePredictionModel.TWO_NODE,
                effectiveShellCeilingC = twoNode.teffC,
                submergedShaftCount = shellResult.submergedIndices.size,
                etaMs = sim.etaMs,
                remainingMs = sim.remainingMs,
                points = sim.points,
            )
        }
    }

    if (recentCoreSlope <= 0.02) {
        return base.copy(
            state = ProbePredictionStatus.STALLED,
            submergedShaftCount = shellResult.submergedIndices.size,
        )
    }

    if (ambient.state != AmbientState.UNAVAILABLE) {
        val k = fitOneNodeK(
            gridTimes = gridTimes,
            coreSmooth = coreSmooth,
            ambientSmooth = ambientSmooth,
            stepMin = stepMin,
            decayMs = decayMs,
            targetTempC = targetTempC,
            profile = profile,
            kPrior = knownPriors?.oneNodePrior,
        )
        if (k != null) {
            val sim = integrateOneNode(fitTimeMs, currentCoreC, targetTempC, k, ambient, profile)
            return base.copy(
                state = if (sim.etaMs != null) ProbePredictionStatus.ESTIMATED else ProbePredictionStatus.BEYOND_HORIZON,
                model = ProbePredictionModel.ONE_NODE,
                submergedShaftCount = shellResult.submergedIndices.size,
                etaMs = sim.etaMs,
                remainingMs = sim.remainingMs,
                points = sim.points,
            )
        }
    }

    val remainingMin = (targetTempC - currentCoreC) / recentCoreSlope
    if (!remainingMin.isFinite() || remainingMin <= 0.0) {
        return base.copy(state = ProbePredictionStatus.STALLED)
    }
    val remainingMs = (remainingMin * 60_000.0).roundToLong()
    if (remainingMs > PREDICTION_MAX_HORIZON_MS) {
        val endTemp = currentCoreC + recentCoreSlope * (PREDICTION_MAX_HORIZON_MS / 60_000.0)
        return base.copy(
            state = ProbePredictionStatus.BEYOND_HORIZON,
            model = ProbePredictionModel.LINEAR,
            points = listOf(
                fitTimeMs to roundToDecimals(currentCoreC, 2),
                (fitTimeMs + PREDICTION_MAX_HORIZON_MS) to roundToDecimals(endTemp, 2),
            ),
        )
    }
    val etaMs = fitTimeMs + remainingMs
    val pts = sampleCurveTimestamps(fitTimeMs, remainingMs).map { ts ->
        val frac = if (remainingMs > 0L) (ts - fitTimeMs).toDouble() / remainingMs.toDouble() else 1.0
        ts to roundToDecimals(currentCoreC + (targetTempC - currentCoreC) * frac, 2)
    }
    return base.copy(
        state = ProbePredictionStatus.ESTIMATED,
        model = ProbePredictionModel.LINEAR,
        etaMs = etaMs,
        remainingMs = remainingMs,
        points = pts,
    )
}

fun computePredictionWindow(
    predictions: List<ProbePrediction>,
    fitTimeMs: Long,
): PredictionWindow {
    val etas = predictions
        .filter { it.state == ProbePredictionStatus.ESTIMATED && it.etaMs != null }
        .mapNotNull { it.etaMs }
    val starts = predictions
        .filter {
            it.state != ProbePredictionStatus.DISABLED &&
                it.state != ProbePredictionStatus.REMOVED &&
                it.startedAtMs != null
        }
        .mapNotNull { it.startedAtMs }

    val futureSpanMs = when {
        etas.isNotEmpty() -> {
            val rawFuture = max(0L, etas.max() - fitTimeMs)
            val padded = max((rawFuture * 1.1).roundToLong(), rawFuture + 2L * 60_000L)
            clampLong(padded, 5L * 60_000L, PREDICTION_MAX_HORIZON_MS)
        }
        predictions.any { it.state == ProbePredictionStatus.BEYOND_HORIZON } -> PREDICTION_MAX_HORIZON_MS
        else -> 15L * 60_000L
    }

    var pastSpanMs = clampLong(futureSpanMs / 3L, 10L * 60_000L, PREDICTION_HISTORY_WINDOW_MS)
    if (starts.isNotEmpty()) {
        val cookElapsed = max(0L, fitTimeMs - starts.min())
        if (cookElapsed < pastSpanMs) {
            pastSpanMs = max(min(10L * 60_000L, pastSpanMs), cookElapsed + 2L * 60_000L)
        }
    }

    return PredictionWindow(
        startMs = fitTimeMs - pastSpanMs,
        endMs = fitTimeMs + futureSpanMs,
        fitTimeMs = fitTimeMs,
    )
}

fun formatRemainingDuration(ms: Long): String {
    val totalSeconds = max(0L, (ms / 1_000.0).roundToLong())
    if (totalSeconds < 60L) return "<1m"
    val totalMinutes = (totalSeconds / 60.0).roundToLong()
    if (totalMinutes < 60L) return "${totalMinutes}m"
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return if (minutes == 0L) "${hours}h" else "${hours}h ${minutes}m"
}

fun formatPredictionSummary(
    result: ProbePrediction,
    unit: TemperatureUnit,
    formatClock: (Long) -> String = ::formatShortClockMs,
): String {
    val minSpan = getFoodThermalProfile(result.foodType).minSpanMs
    return when (result.state) {
        ProbePredictionStatus.DISABLED -> "N/A"
        ProbePredictionStatus.NOT_STARTED -> "Tap \"On heat\" to start"
        ProbePredictionStatus.UNAVAILABLE -> "Core reading unavailable"
        ProbePredictionStatus.WARMING_UP -> "Warming up…"
        ProbePredictionStatus.REACHED -> "Target reached"
        ProbePredictionStatus.RESTING ->
            if (result.targetReached) "Target reached · Resting" else "Off heat · Resting"
        ProbePredictionStatus.REMOVED -> "Probe removed"
        ProbePredictionStatus.INSUFFICIENT -> {
            val remainingSec = max(0L, ceil((minSpan - (result.elapsedMs ?: 0L)) / 1_000.0).toLong())
            if (remainingSec > 0L) "Gathering data (~${remainingSec}s)" else "Gathering data…"
        }
        ProbePredictionStatus.UNREACHABLE -> {
            val amb = result.steadyAmbientC?.let {
                "${celsiusToDisplayValue(it, unit).roundToInt()}${unit.symbol}"
            } ?: "ambient"
            "Unreachable (ambient ~$amb)"
        }
        ProbePredictionStatus.STALLED -> "Stalled / flat trend"
        ProbePredictionStatus.BEYOND_HORIZON -> ">12h remaining"
        ProbePredictionStatus.ESTIMATED -> {
            val dur = formatRemainingDuration(result.remainingMs ?: 0L)
            val prefix = if (dur.startsWith("<")) "" else "~"
            val eta = result.etaMs?.let(formatClock).orEmpty()
            if (eta.isNotEmpty()) "$prefix$dur ($eta)" else "$prefix$dur"
        }
    }
}

fun buildAmbientProjectionPoints(
    ambient: AmbientPrediction,
    fitTimeMs: Long,
    endMs: Long,
    unit: TemperatureUnit,
): List<TimedPoint> {
    if (ambient.state == AmbientState.UNAVAILABLE) return emptyList()
    val horizonMs = max(60_000L, endMs - fitTimeMs)
    return sampleCurveTimestamps(fitTimeMs, horizonMs).mapNotNull { ts ->
        val valC = ambient.evaluate(ts - fitTimeMs) ?: return@mapNotNull null
        if (!valC.isFinite()) return@mapNotNull null
        TimedPoint(ts, roundToDecimals(celsiusToDisplayValue(valC, unit), 1))
    }
}
