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
}
