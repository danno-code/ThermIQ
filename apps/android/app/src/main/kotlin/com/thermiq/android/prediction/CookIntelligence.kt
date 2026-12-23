package com.thermiq.android.prediction

import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.parseUtcInstant
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class HandleHeatLevel {
    NORMAL,
    WARM,
    WARNING,
    CRITICAL,
}

data class HandleHeatStatus(
    val tempC: Double,
    val level: HandleHeatLevel,
)

data class CarryoverAdvice(
    val isResting: Boolean,
    val estRiseC: Double,
    val recommendedPullTempC: Double?,
    val estPeakTempC: Double,
    val observedPeakTempC: Double?,
    val pullNow: Boolean,
    val peaked: Boolean,
    val estTimeToPeakMs: Long?,
)

data class PasteurizationProgress(
    val percent: Double,
    val pasteurized: Boolean,
    val standardLabel: String,
)

data class StallAdvice(
    val active: Boolean,
    val coreC: Double,
    val slopeCPerMin: Double,
    val unwrappedRemainingMin: Int?,
    val wrappedRemainingMin: Int?,
    val timeSavedMin: Int?,
)

data class CrossSectionNode(
    val id: String,
    val label: String,
    val distanceMm: Double,
    val normalizedX: Double,
    val tempC: Double?,
    val inMeat: Boolean,
)

data class RadialCrossSection(
    val meatDepthMm: Double,
    val maxSpanMm: Double,
    val boundaryX: Double,
    val nodes: List<CrossSectionNode>,
)

data class ProbeCookInsights(
    val handleHeat: HandleHeatStatus?,
    val carryover: CarryoverAdvice?,
    val pasteurization: PasteurizationProgress?,
    val stall: StallAdvice?,
    val crossSection: RadialCrossSection,
)

const val SOC_WARM_C = 75.0
const val SOC_WARNING_C = 85.0
const val SOC_CRITICAL_C = 95.0

private fun clamp(v: Double, lo: Double, hi: Double): Double = v.coerceIn(lo, hi)

private fun olsSlopeCPerMin(samples: List<SamplePoint>): Double? {
    if (samples.size < 2) return null
    val t0 = samples.first().t
    val spanMin = (samples.last().t - t0) / 60_000.0
    if (spanMin <= 0.25) return null
    var sumX = 0.0
    var sumY = 0.0
    for (s in samples) {
        sumX += (s.t - t0) / 60_000.0
        sumY += s.v
    }
    val meanX = sumX / samples.size
    val meanY = sumY / samples.size
    var num = 0.0
    var den = 0.0
    for (s in samples) {
        val x = (s.t - t0) / 60_000.0 - meanX
        num += x * (s.v - meanY)
        den += x * x
    }
    if (den <= 1e-6) return null
    val slope = num / den
    return slope.takeIf { it.isFinite() }
}

/**
 * F2: Classifies probe handle SoC temperature from `device_diagnostic` readings.
 */
fun evaluateProbeHandleHeat(
    socReading: SensorReading?,
    nowMs: Long = System.currentTimeMillis(),
): HandleHeatStatus? {
    if (socReading == null || socReading.quality != "valid") return null
    val tempC = socReading.temperature_c ?: return null
    if (!tempC.isFinite()) return null
    val measuredMs = parseUtcInstant(socReading.measured_at)?.toEpochMilli()
    if (measuredMs != null && nowMs - measuredMs > 120_000L) return null
    val level = when {
        tempC >= SOC_CRITICAL_C -> HandleHeatLevel.CRITICAL
        tempC >= SOC_WARNING_C -> HandleHeatLevel.WARNING
        tempC >= SOC_WARM_C -> HandleHeatLevel.WARM
        else -> HandleHeatLevel.NORMAL
    }
    return HandleHeatStatus(tempC = tempC, level = level)
}

/**
 * F1: Carryover peak temperature estimator and "Pull Now" advisor.
 */
fun computeCarryoverAdvice(
    isResting: Boolean,
    coreC: Double?,
    targetTempC: Double?,
    submergedShaftTempsC: List<Double>,
    coreSamples: List<SamplePoint>,
    restingStartedAtMs: Long?,
    knownThicknessMm: Double?,
    estimatedThicknessMm: Double? = null,
): CarryoverAdvice? {
    if (coreC == null || !coreC.isFinite()) return null
    val thicknessMm = knownThicknessMm ?: estimatedThicknessMm ?: 35.0
    val recentEnd = coreSamples.lastOrNull()?.t ?: 0L

    if (isResting) {
        val cutoff = restingStartedAtMs ?: (recentEnd - 15L * 60_000L)
        val restSamples = coreSamples.filter { it.t >= cutoff }
        val observedPeak = restSamples.maxOfOrNull { it.v }?.coerceAtLeast(coreC) ?: coreC
        val slopeWindow = restSamples.filter { it.t >= recentEnd - 150_000L }
        val restSlope = olsSlopeCPerMin(slopeWindow) ?: 0.0
        return if (restSlope > 0.05) {
            val tauRestMin = clamp(thicknessMm / 9.0, 2.5, 12.0)
            val remRiseC = clamp(restSlope * tauRestMin * 0.55, 0.1, 6.0)
            val estPeak = maxOf(observedPeak, coreC + remRiseC)
            CarryoverAdvice(
                isResting = true,
                estRiseC = (estPeak - coreC).coerceAtLeast(0.0),
                recommendedPullTempC = null,
                estPeakTempC = estPeak,
                observedPeakTempC = observedPeak,
                pullNow = false,
                peaked = false,
                estTimeToPeakMs = (tauRestMin * 0.75 * 60_000.0).toLong(),
            )
        } else {
            CarryoverAdvice(
                isResting = true,
                estRiseC = 0.0,
                recommendedPullTempC = null,
                estPeakTempC = observedPeak,
                observedPeakTempC = observedPeak,
                pullNow = false,
                peaked = true,
                estTimeToPeakMs = 0L,
            )
        }
    }

    val maxShaft = submergedShaftTempsC.filter { it.isFinite() }.maxOrNull()
    val deltaShellCore = ((maxShaft ?: coreC) - coreC).coerceAtLeast(0.0)
    val slopeWindow = coreSamples.filter { it.t >= recentEnd - 240_000L }
    val heatingRate = (olsSlopeCPerMin(slopeWindow) ?: 0.0).coerceAtLeast(0.0)
    val alpha = clamp((thicknessMm - 15.0) / 55.0, 0.12, 0.42)
    val estRiseC = if (coreC < 38.0 || (deltaShellCore < 1.5 && heatingRate < 0.15)) {
        0.0
    } else {
        clamp(deltaShellCore * alpha + heatingRate * 1.4, 0.0, 10.0)
    }
    val estPeak = coreC + estRiseC
    val pullTemp = targetTempC?.let { it - estRiseC }
    val pullNow = targetTempC != null && estRiseC >= 0.8 && coreC < targetTempC && estPeak >= targetTempC - 0.15

    return CarryoverAdvice(
        isResting = false,
        estRiseC = estRiseC,
        recommendedPullTempC = pullTemp,
        estPeakTempC = estPeak,
        observedPeakTempC = null,
        pullNow = pullNow,
        peaked = false,
        estTimeToPeakMs = null,
    )
}

private data class PasteurizationCurve(
    val label: String,
    val tRefC: Double,
    val refSec: Double,
    val zC: Double,
    val minTempC: Double,
    val instantTempC: Double,
)

private fun pasteurizationCurveFor(foodType: String?, targetTempC: Double?): PasteurizationCurve? =
    when (foodType ?: "general") {
        "russet_potato" -> null
        "chicken_breast", "whole_poultry" -> PasteurizationCurve("USDA 7-log", 60.0, 1650.0, 5.556, 54.4, 73.89)
        "salmon", "white_fish" -> PasteurizationCurve("FDA 6-log", 60.0, 720.0, 7.5, 52.0, 68.0)
        "general" -> if (targetTempC == null || targetTempC > 82.0) {
            null
        } else {
            PasteurizationCurve("USDA 6.5-log", 54.44, 6720.0, 5.556, 54.44, 70.0)
        }
        else -> PasteurizationCurve("USDA 6.5-log", 54.44, 6720.0, 5.556, 54.44, 70.0)
    }

/**
 * F4: USDA/FDA cumulative pathogen log-reduction progress meter.
 */
fun computePasteurizationProgress(
    foodType: String?,
    targetTempC: Double?,
    coreSamplesSinceHeatStart: List<SamplePoint>,
): PasteurizationProgress? {
    if (coreSamplesSinceHeatStart.isEmpty()) return null
    val curve = pasteurizationCurveFor(foodType, targetTempC) ?: return null
    var fraction = if (coreSamplesSinceHeatStart.first().v >= curve.instantTempC) 1.0 else 0.0
    for (i in 1 until coreSamplesSinceHeatStart.size) {
        val prev = coreSamplesSinceHeatStart[i - 1]
        val curr = coreSamplesSinceHeatStart[i]
        if (curr.v >= curve.instantTempC || prev.v >= curve.instantTempC) {
            fraction = 1.0
            break
        }
        val dtMs = curr.t - prev.t
        if (dtMs <= 0L || dtMs > 120_000L) continue
        val midC = (prev.v + curr.v) / 2.0
        if (midC < curve.minTempC) continue
        val reqSec = curve.refSec * 10.0.pow((curve.tRefC - midC) / curve.zC)
        fraction += (dtMs / 1000.0) / reqSec
        if (fraction >= 1.0) {
            fraction = 1.0
            break
        }
    }
    return PasteurizationProgress(
        percent = clamp(fraction * 100.0, 0.0, 100.0),
        pasteurized = fraction >= 1.0,
        standardLabel = curve.label,
    )
}

/**
 * F5: Detects evaporative BBQ cooling stalls (140–178°F core plateau under hot cooker heat).
 */
fun detectEvaporativeStall(
    foodType: String?,
    targetTempC: Double?,
    isResting: Boolean,
    startedAtMs: Long?,
    coreC: Double?,
    ambientC: Double?,
    coreSamples: List<SamplePoint>,
    predictedRemainingMs: Long?,
): StallAdvice? {
    if (isResting || startedAtMs == null || coreC == null || ambientC == null) return null
    val lowAndSlow = foodType == "brisket" || foodType == "pork_shoulder" || foodType == "beef_roast" ||
        (targetTempC != null && targetTempC >= 82.0)
    if (!lowAndSlow || coreC !in 60.0..81.0 || ambientC < coreC + 25.0 || coreSamples.size < 4) return null
    val endMs = coreSamples.last().t
    val window = coreSamples.filter { it.t >= endMs - 25L * 60_000L }
    if (window.size < 4 || (window.last().t - window.first().t) / 60_000.0 < 15.0) return null
    val slope = olsSlopeCPerMin(window) ?: return null
    if (slope < -0.04 || slope > 0.12) return null

    val baseRemainingMin = when {
        predictedRemainingMs != null && predictedRemainingMs > 0L -> (predictedRemainingMs / 60_000.0).roundToInt()
        targetTempC != null && targetTempC > coreC -> ((targetTempC - coreC) / maxOf(0.06, slope)).roundToInt()
        else -> null
    }
    val wrappedMin = baseRemainingMin?.let { maxOf(20, (it * 0.58).roundToInt()) }
    val savedMin = if (baseRemainingMin != null && wrappedMin != null) maxOf(15, baseRemainingMin - wrappedMin) else null
    return StallAdvice(
        active = true,
        coreC = coreC,
        slopeCPerMin = slope,
        unwrappedRemainingMin = baseRemainingMin,
        wrappedRemainingMin = wrappedMin,
        timeSavedMin = savedMin,
    )
}

/**
 * F6: Maps physical CQ60 node offsets from tip (4..92 mm) onto estimated meat depth.
 */
fun buildRadialCrossSection(
    coreC: Double?,
    shaftTempsByIndex: Map<Int, Double?>,
    ambientC: Double?,
    knownThicknessMm: Double?,
    submergedShaftCount: Int,
): RadialCrossSection {
    val meatDepthMm = clamp(
        knownThicknessMm ?: if (submergedShaftCount > 0) submergedShaftCount * 16.0 + 10.0 else 48.0,
        12.0,
        88.0,
    )
    val maxSpanMm = 98.0
    val raw = listOf(
        Triple("core", "Core", 4.0) to coreC,
        Triple("s1", "S1", 16.0) to shaftTempsByIndex[0],
        Triple("s2", "S2", 30.0) to shaftTempsByIndex[1],
        Triple("s3", "S3", 44.0) to shaftTempsByIndex[2],
        Triple("s4", "S4", 58.0) to shaftTempsByIndex[3],
        Triple("ambient", "Amb", 92.0) to ambientC,
    )
    val nodes = raw.map { (meta, temp) ->
        CrossSectionNode(
            id = meta.first,
            label = meta.second,
            distanceMm = meta.third,
            normalizedX = meta.third / maxSpanMm,
            tempC = temp?.takeIf { it.isFinite() },
            inMeat = meta.first != "ambient" && meta.third <= meatDepthMm,
        )
    }
    return RadialCrossSection(
        meatDepthMm = meatDepthMm,
        maxSpanMm = maxSpanMm,
        boundaryX = clamp(meatDepthMm / maxSpanMm, 0.1, 0.9),
        nodes = nodes,
    )
}

fun extractCoreSamplesForProbe(
    snapshots: List<TelemetrySnapshot>,
    probeId: String,
    startedAtMs: Long?,
): List<SamplePoint> {
    val seen = HashSet<Long>()
    val out = ArrayList<SamplePoint>()
    for (snap in snapshots) {
        val r = snap.readings.firstOrNull { it.probe_id == probeId && it.sensor_type == "food_core" } ?: continue
        val v = r.temperature_c ?: continue
        if (r.quality != "valid" || !v.isFinite()) continue
        val t = parseUtcInstant(r.measured_at)?.toEpochMilli() ?: continue
        if (startedAtMs != null && t < startedAtMs - 2_000L) continue
        if (!seen.add(t)) continue
        out.add(SamplePoint(t, v))
    }
    out.sortBy { it.t }
    return out
}

fun computeProbeCookInsights(
    probeReadings: List<SensorReading>,
    historySnapshots: List<TelemetrySnapshot>,
    probeId: String,
    foodType: String?,
    targetTempC: Double?,
    knownThicknessMm: Double?,
    startedAtMs: Long?,
    restingStartedAtMs: Long?,
    isResting: Boolean,
    predictedRemainingMs: Long?,
    submergedShaftCount: Int,
    nowMs: Long = System.currentTimeMillis(),
): ProbeCookInsights {
    val core = probeReadings.firstOrNull { it.sensor_type == "food_core" }
        ?.takeIf { it.quality == "valid" }?.temperature_c?.takeIf { it.isFinite() }
    val ambient = probeReadings.firstOrNull { it.sensor_type == "ambient" }
        ?.takeIf { it.quality == "valid" }?.temperature_c?.takeIf { it.isFinite() }
    val socReading = probeReadings.firstOrNull { it.sensor_type == "device_diagnostic" }
    val shaftByIndex = probeReadings
        .filter { it.sensor_type == "internal_shaft" && it.sensor_index != null }
        .associate {
            it.sensor_index!! to it.temperature_c?.takeIf { v -> it.quality == "valid" && v.isFinite() }
        }
    val submergedTemps = shaftByIndex.entries
        .sortedBy { it.key }
        .filter { (_, v) -> v != null && (ambient == null || abs(ambient - v) > 12.0) }
        .mapNotNull { it.value }

    val coreSamples = extractCoreSamplesForProbe(historySnapshots, probeId, startedAtMs)
    val handleHeat = evaluateProbeHandleHeat(socReading, nowMs)
    val carryover = if (startedAtMs != null) {
        computeCarryoverAdvice(
            isResting = isResting,
            coreC = core,
            targetTempC = targetTempC,
            submergedShaftTempsC = submergedTemps,
            coreSamples = coreSamples,
            restingStartedAtMs = restingStartedAtMs,
            knownThicknessMm = knownThicknessMm,
        )
    } else {
        null
    }
    val pasteurization = if (startedAtMs != null) {
        computePasteurizationProgress(foodType, targetTempC, coreSamples)
    } else {
        null
    }
    val stall = detectEvaporativeStall(
        foodType = foodType,
        targetTempC = targetTempC,
        isResting = isResting,
        startedAtMs = startedAtMs,
        coreC = core,
        ambientC = ambient,
        coreSamples = coreSamples,
        predictedRemainingMs = predictedRemainingMs,
    )
    val crossSection = buildRadialCrossSection(
        coreC = core,
        shaftTempsByIndex = shaftByIndex,
        ambientC = ambient,
        knownThicknessMm = knownThicknessMm,
        submergedShaftCount = submergedShaftCount,
    )
    return ProbeCookInsights(
        handleHeat = handleHeat,
        carryover = carryover,
        pasteurization = pasteurization,
        stall = stall,
        crossSection = crossSection,
    )
}

fun formatMinutesCompact(minutes: Int): String {
    if (minutes < 60) return "${minutes.coerceAtLeast(1)}m"
    val h = minutes / 60
    val m = minutes % 60
    return if (m == 0) "${h}h" else "${h}h ${m}m"
}
