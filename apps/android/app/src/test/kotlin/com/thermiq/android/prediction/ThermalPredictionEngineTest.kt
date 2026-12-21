package com.thermiq.android.prediction

import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.SensorReading
import com.thermiq.android.model.TelemetrySnapshot
import com.thermiq.android.model.TemperatureUnit
import java.time.Instant
import kotlin.math.exp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPredictionEngineTest {
    private val startMs = Instant.parse("2026-12-20T20:00:00Z").toEpochMilli()

    @Test
    fun computePredictionHistorySecondsPicksTightBucket() {
        val probeShort = ProbeInfo(
            id = "p1",
            name = "P1",
            prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
        )
        assertEquals(600, computePredictionHistorySeconds(listOf(probeShort), startMs + 4L * 60_000L))
        assertEquals(1800, computePredictionHistorySeconds(listOf(probeShort), startMs + 20L * 60_000L))
        assertEquals(7200, computePredictionHistorySeconds(listOf(probeShort), startMs + 90L * 60_000L))
        assertEquals(14400, computePredictionHistorySeconds(listOf(probeShort), startMs + 5L * 3600_000L))
    }

    @Test
    fun twoNodePredictionEstimatesEtaWithSubmergedShaftSensors() {
        val fitTimeMs = startMs + 12L * 60_000L
        val snapshots = syntheticCook(
            startMs = startMs,
            endMs = fitTimeMs,
            stepMs = 15_000L,
            ambientC = 190.0,
            includeShaft = true,
        )
        val probe = ProbeInfo(
            id = "p1",
            name = "Probe 1",
            food_type = "russet_potato",
            target_temp_c = 96.0,
            prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
        )

        val pred = predictProbe(snapshots, probe, fitTimeMs)
        assertEquals(ProbePredictionStatus.ESTIMATED, pred.state)
        assertEquals(ProbePredictionModel.TWO_NODE, pred.model)
        assertTrue(pred.submergedShaftCount > 0)
        assertNotNull(pred.etaMs)
        assertTrue(pred.remainingMs!! > 0L)
        assertTrue(pred.points.size >= 2)
        assertEquals(96.0, pred.points.last().second, 0.5)

        val window = computePredictionWindow(listOf(pred), fitTimeMs)
        assertTrue(window.startMs < fitTimeMs)
        assertTrue(window.endMs > pred.etaMs!!)
        assertTrue(formatPredictionSummary(pred, TemperatureUnit.F).contains("("))
    }

    @Test
    fun oneNodeFallbackEstimatesEtaWithoutShaftSensors() {
        val fitTimeMs = startMs + 10L * 60_000L
        val snapshots = syntheticCook(
            startMs = startMs,
            endMs = fitTimeMs,
            stepMs = 15_000L,
            ambientC = 180.0,
            includeShaft = false,
        )
        val probe = ProbeInfo(
            id = "p1",
            name = "Probe 1",
            food_type = "general",
            target_temp_c = 70.0,
            prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
        )

        val pred = predictProbe(snapshots, probe, fitTimeMs)
        assertEquals(ProbePredictionStatus.ESTIMATED, pred.state)
        assertEquals(ProbePredictionModel.ONE_NODE, pred.model)
        assertEquals(0, pred.submergedShaftCount)
        assertTrue(pred.etaMs!! > fitTimeMs)
    }

    @Test
    fun handlesNotStartedUnreachableReachedRestingAndRemovedStates() {
        val fitTimeMs = startMs + 10L * 60_000L
        val baseSnaps = syntheticCook(startMs, fitTimeMs, 20_000L, ambientC = 180.0, includeShaft = false)

        // Not started
        val idle = ProbeInfo(id = "p1", name = "P1", target_temp_c = 65.0, prediction_started_at = null)
        assertEquals(ProbePredictionStatus.NOT_STARTED, predictProbe(baseSnaps, idle, fitTimeMs).state)

        // Unreachable (target above ambient)
        val tooHigh = ProbeInfo(
            id = "p1",
            name = "P1",
            target_temp_c = 210.0,
            prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
        )
        assertEquals(ProbePredictionStatus.UNREACHABLE, predictProbe(baseSnaps, tooHigh, fitTimeMs).state)

        // Reached
        val reachedSnaps = listOf(
            snap(fitTimeMs - 20_000L, coreC = 64.0, ambientC = 180.0),
            snap(fitTimeMs, coreC = 66.0, ambientC = 180.0),
        )
        val reachedProbe = ProbeInfo(
            id = "p1",
            name = "P1",
            target_temp_c = 65.0,
            prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
        )
        assertEquals(ProbePredictionStatus.REACHED, predictProbe(reachedSnaps, reachedProbe, fitTimeMs).state)

        // Pulled for rest (ambient drops sharply while core >= target)
        val restingSnaps = listOf(
            snap(fitTimeMs - 60_000L, coreC = 64.0, ambientC = 180.0),
            snap(fitTimeMs - 30_000L, coreC = 66.0, ambientC = 120.0),
            snap(fitTimeMs, coreC = 66.5, ambientC = 45.0),
        )
        assertEquals(ProbePredictionStatus.RESTING, predictProbe(restingSnaps, reachedProbe, fitTimeMs).state)

        // Probe removed (steep core cliff)
        val removedSnaps = listOf(
            snap(fitTimeMs - 60_000L, coreC = 72.0, ambientC = 180.0),
            snap(fitTimeMs - 30_000L, coreC = 50.0, ambientC = 40.0),
            snap(fitTimeMs, coreC = 32.0, ambientC = 28.0),
        )
        assertEquals(ProbePredictionStatus.REMOVED, predictProbe(removedSnaps, reachedProbe, fitTimeMs).state)
    }

    @Test
    fun ambientPredictionAnchorsEarlyToTargetCookerTemp() {
        val early = listOf(
            SamplePoint(startMs, 24.0),
            SamplePoint(startMs + 20_000L, 28.0),
            SamplePoint(startMs + 40_000L, 35.0),
            SamplePoint(startMs + 60_000L, 42.0),
            SamplePoint(startMs + 80_000L, 50.0),
            SamplePoint(startMs + 100_000L, 58.0),
        )
        val pred = predictAmbient(
            ambientSamples = early,
            fitTimeMs = startMs + 100_000L,
            targetAmbientC = 200.0,
            startedAtMs = startMs,
        )
        assertEquals(AmbientState.RAMPING, pred.state)
        assertNotNull(pred.steadyStateC)
        assertTrue(pred.steadyStateC!! > 140.0)
    }

    private fun syntheticCook(
        startMs: Long,
        endMs: Long,
        stepMs: Long,
        ambientC: Double,
        includeShaft: Boolean,
    ): List<TelemetrySnapshot> {
        val out = ArrayList<TelemetrySnapshot>()
        var t = startMs
        while (t <= endMs) {
            val min = (t - startMs) / 60_000.0
            val core = 100.0 + (15.0 - 100.0) * exp(-0.045 * min)
            val shell = 102.0 + (18.0 - 102.0) * exp(-0.08 * min)
            out.add(
                snap(
                    epochMs = t,
                    coreC = core,
                    ambientC = ambientC,
                    shaftTemps = if (includeShaft) {
                        listOf(
                            core + 0.15 * (shell - core),
                            core + 0.45 * (shell - core),
                            shell,
                            shell + 0.18 * (ambientC - shell),
                        )
                    } else {
                        null
                    },
                ),
            )
            t += stepMs
        }
        return out
    }

    private fun snap(
        epochMs: Long,
        coreC: Double,
        ambientC: Double,
        shaftTemps: List<Double>? = null,
    ): TelemetrySnapshot {
        val iso = Instant.ofEpochMilli(epochMs).toString()
        val readings = mutableListOf(
            SensorReading(
                probe_id = "p1",
                sensor_id = "p1-core",
                sensor_type = "food_core",
                temperature_c = coreC,
                measured_at = iso,
                quality = "valid",
            ),
            SensorReading(
                probe_id = "p1",
                sensor_id = "p1-ambient",
                sensor_type = "ambient",
                temperature_c = ambientC,
                measured_at = iso,
                quality = "valid",
            ),
        )
        shaftTemps?.forEachIndexed { idx, temp ->
            readings.add(
                SensorReading(
                    probe_id = "p1",
                    sensor_id = "p1-s$idx",
                    sensor_type = "internal_shaft",
                    sensor_index = idx,
                    temperature_c = temp,
                    measured_at = iso,
                    quality = "valid",
                ),
            )
        }
        return TelemetrySnapshot(
            source = "simulator",
            device_id = "sim",
            observed_at = iso,
            probes = listOf(ProbeInfo(id = "p1", name = "P1")),
            readings = readings,
        )
    }

    @Test
    fun chickenBreastCalibratedProfileTracksAmbientRampCook() {
        val startMs = 1_766_275_200_000L
        val targetC = 76.67
        val snaps = ArrayList<TelemetrySnapshot>()
        var tc = 6.5
        var ts = 10.0
        val dtMin = 10.0 / 60.0
        var trueCrossMs: Long? = null

        for (step in 0..360) {
            val min = step * dtMin
            val tMs = startMs + step * 10_000L
            val ovenAmb = 165.0 - (165.0 - 25.0) * exp(-min / 2.2)
            val effAmb = minOf(ovenAmb, 101.0 + 0.095 * maxOf(0.0, ovenAmb - 101.0))
            if (trueCrossMs == null && tc >= targetC) trueCrossMs = tMs
            snaps.add(
                snap(
                    epochMs = tMs,
                    coreC = tc,
                    ambientC = ovenAmb,
                    shaftTemps = listOf(
                        tc + 0.2 * (ts - tc),
                        tc + 0.5 * (ts - tc),
                        ts,
                        ts + 0.1 * (effAmb - ts),
                    ),
                ),
            )
            val k1c = 0.18 * (ts - tc)
            val k1s = 0.056 * (effAmb - ts) - 0.025 * (ts - tc)
            val tcMid = tc + 0.5 * dtMin * k1c
            val tsMid = ts + 0.5 * dtMin * k1s
            val ovenMid = 165.0 - (165.0 - 25.0) * exp(-(min + 0.5 * dtMin) / 2.2)
            val effMid = minOf(ovenMid, 101.0 + 0.095 * maxOf(0.0, ovenMid - 101.0))
            tc += dtMin * (0.18 * (tsMid - tcMid))
            ts += dtMin * (0.056 * (effMid - tsMid) - 0.025 * (tsMid - tcMid))
        }

        assertNotNull(trueCrossMs)
        val fitMs = startMs + 15L * 60_000L
        val observed = snaps.filter { Instant.parse(it.observed_at).toEpochMilli() <= fitMs }
        val pred = predictProbe(
            snapshots = observed,
            probe = ProbeInfo(
                id = "p1",
                name = "Chicken Breast",
                food_type = "chicken_breast",
                target_temp_c = targetC,
                target_ambient_c = 190.56,
                prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
            ),
            fitTimeMs = fitMs,
        )

        assertEquals(ProbePredictionStatus.ESTIMATED, pred.state)
        assertEquals(ProbePredictionModel.TWO_NODE, pred.model)
        assertNotNull(pred.remainingMs)
        val trueRemMin = (trueCrossMs!! - fitMs) / 60_000.0
        val predRemMin = pred.remainingMs!! / 60_000.0
        assertTrue(
            "expected remaining within 3.5m of $trueRemMin, got $predRemMin",
            kotlin.math.abs(predRemMin - trueRemMin) <= 3.5,
        )
    }

    @Test
    fun belowTargetPullAndServerRestingStartedAtReportOffHeatResting() {
        val startMs = 1_766_275_200_000L
        val restMs = startMs + 16L * 60_000L
        val snaps = (0..18).map { min ->
            val tMs = startMs + min * 60_000L
            val core = if (min <= 15) 12.0 + min * 3.8 else 69.0 + (min - 15) * 0.5
            val amb = if (min <= 15) 170.0 else 170.0 - (min - 15) * 25.0
            snap(epochMs = tMs, coreC = core, ambientC = amb)
        }
        val fitMs = startMs + 18L * 60_000L
        val autoRest = predictProbe(
            snapshots = snaps,
            probe = ProbeInfo(
                id = "p1",
                name = "Probe 1",
                target_temp_c = 76.67,
                prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
            ),
            fitTimeMs = fitMs,
        )
        assertEquals(ProbePredictionStatus.RESTING, autoRest.state)
        assertEquals(false, autoRest.targetReached)
        assertEquals("Off heat · Resting", formatPredictionSummary(autoRest, TemperatureUnit.F))

        val serverRest = predictProbe(
            snapshots = snaps.take(10),
            probe = ProbeInfo(
                id = "p1",
                name = "Probe 1",
                target_temp_c = null,
                prediction_started_at = Instant.ofEpochMilli(startMs).toString(),
                resting_started_at = Instant.ofEpochMilli(restMs).toString(),
            ),
            fitTimeMs = startMs + 10L * 60_000L,
        )
        assertEquals(ProbePredictionStatus.RESTING, serverRest.state)
        assertEquals(restMs, serverRest.restingStartedAtMs)
        assertEquals("Off heat · Resting", formatPredictionSummary(serverRest, TemperatureUnit.F))
    }
}
