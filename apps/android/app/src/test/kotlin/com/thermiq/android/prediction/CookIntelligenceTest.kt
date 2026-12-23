package com.thermiq.android.prediction

import com.thermiq.android.model.SensorReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookIntelligenceTest {
    @Test
    fun classifiesHandleOverheatThresholds() {
        val nowIso = "2026-12-23T16:00:00Z"
        val nowMs = 1_798_041_600_000L
        fun soc(temp: Double) = SensorReading("p1", "p1/soc", "device_diagnostic", null, temp, null, nowIso, "valid")

        assertEquals(HandleHeatLevel.NORMAL, evaluateProbeHandleHeat(soc(50.0), nowMs)?.level)
        assertEquals(HandleHeatLevel.WARM, evaluateProbeHandleHeat(soc(78.0), nowMs)?.level)
        assertEquals(HandleHeatLevel.WARNING, evaluateProbeHandleHeat(soc(88.0), nowMs)?.level)
        assertEquals(HandleHeatLevel.CRITICAL, evaluateProbeHandleHeat(soc(96.0), nowMs)?.level)
    }

    @Test
    fun computesCarryoverPullNowAndRestingPeak() {
        val t0 = 1_000_000L
        val onHeat = computeCarryoverAdvice(
            isResting = false,
            coreC = 71.0,
            targetTempC = 73.9,
            submergedShaftTempsC = listOf(72.5, 79.0),
            coreSamples = listOf(SamplePoint(t0, 68.0), SamplePoint(t0 + 60_000L, 69.5), SamplePoint(t0 + 120_000L, 71.0)),
            restingStartedAtMs = null,
            knownThicknessMm = 45.0,
        )
        assertNotNull(onHeat)
        assertTrue(onHeat!!.pullNow)
        assertTrue(onHeat.recommendedPullTempC!! < 73.9)

        val resting = computeCarryoverAdvice(
            isResting = true,
            coreC = 74.0,
            targetTempC = 73.9,
            submergedShaftTempsC = emptyList(),
            coreSamples = listOf(SamplePoint(t0, 74.6), SamplePoint(t0 + 60_000L, 74.4), SamplePoint(t0 + 120_000L, 74.0)),
            restingStartedAtMs = t0,
            knownThicknessMm = 45.0,
        )
        assertTrue(resting!!.peaked)
        assertEquals(74.6, resting.observedPeakTempC!!, 0.01)
    }

    @Test
    fun computesPasteurizationAndDetectsStall() {
        val partial = computePasteurizationProgress("chicken_breast", 65.5, listOf(SamplePoint(0L, 65.5), SamplePoint(60_000L, 65.5)))
        assertNotNull(partial)
        assertFalse(partial!!.pasteurized)
        assertTrue(partial.percent > 15.0)

        val instant = computePasteurizationProgress("chicken_breast", 73.9, listOf(SamplePoint(0L, 74.0)))
        assertTrue(instant!!.pasteurized)

        val plateau = (0 until 10).map { SamplePoint(it * 120_000L, 71.0 + (it % 2) * 0.1) }
        val stall = detectEvaporativeStall("brisket", 95.0, false, 0L, 71.1, 110.0, plateau, 180 * 60_000L)
        assertNotNull(stall)
        assertTrue(stall!!.active)
        assertTrue(stall.timeSavedMin!! > 20)

        assertNull(computePasteurizationProgress("russet_potato", 96.0, listOf(SamplePoint(0L, 96.0))))
    }

    @Test
    fun buildsRadialCrossSectionBoundary() {
        val cs = buildRadialCrossSection(55.0, mapOf(0 to 57.0, 1 to 62.0, 2 to 90.0, 3 to 112.0), 120.0, 35.0, 2)
        assertTrue(cs.nodes.first { it.id == "core" }.inMeat)
        assertTrue(cs.nodes.first { it.id == "s2" }.inMeat)
        assertFalse(cs.nodes.first { it.id == "s3" }.inMeat)
        assertFalse(cs.nodes.first { it.id == "ambient" }.inMeat)
    }
}
