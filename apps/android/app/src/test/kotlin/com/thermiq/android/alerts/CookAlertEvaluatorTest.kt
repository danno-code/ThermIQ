package com.thermiq.android.alerts

import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.prediction.AmbientPrediction
import com.thermiq.android.prediction.AmbientState
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.ProbePredictionModel
import com.thermiq.android.prediction.ProbePredictionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookAlertEvaluatorTest {
    private val t0 = 1_766_275_200_000L

    private fun pred(
        probeId: String = "p1",
        name: String = "Probe 1",
        state: ProbePredictionStatus = ProbePredictionStatus.ESTIMATED,
        coreC: Double? = 60.0,
        targetC: Double? = 76.67,
        remainingMs: Long? = 5L * 60_000L,
        startedAtMs: Long? = t0 - 20L * 60_000L,
    ): ProbePrediction = ProbePrediction(
        probeId = probeId,
        probeName = name,
        foodType = "chicken_breast",
        foodLabel = "Chicken Breast / Thigh",
        state = state,
        model = ProbePredictionModel.TWO_NODE,
        targetTempC = targetC,
        targetAmbientC = 190.56,
        knownThicknessMm = null,
        startedAtMs = startedAtMs,
        currentCoreC = coreC,
        etaMs = remainingMs?.let { t0 + it },
        remainingMs = remainingMs,
        elapsedMs = startedAtMs?.let { t0 - it },
        steadyAmbientC = 165.0,
        effectiveShellCeilingC = 104.0,
        submergedShaftCount = 3,
        points = emptyList(),
        ambient = AmbientPrediction(
            state = AmbientState.STEADY,
            currentC = 165.0,
            steadyStateC = 165.0,
            targetAmbientC = 190.56,
            tauMs = 300_000.0,
            points = emptyList(),
            evaluate = { 165.0 },
        ),
    )

    @Test
    fun evaluatesSeedingHeadsUpTargetReachedOfflineAndRecovery() {
        val tracker = CookAlertTracker()

        // First pass seeds already-reached probes silently.
        val initial = evaluateCookAlerts(
            predictions = listOf(
                pred(probeId = "p1", remainingMs = 5L * 60_000L),
                pred(probeId = "p2", name = "Probe 2", state = ProbePredictionStatus.REACHED, coreC = 77.0),
            ),
            tracker = tracker,
            nowMs = t0,
            unit = TemperatureUnit.F,
        )
        assertTrue(initial.isEmpty())

        // <=2m remaining fires heads_up once.
        val headsUp = evaluateCookAlerts(
            predictions = listOf(pred(probeId = "p1", remainingMs = 95_000L, coreC = 74.0)),
            tracker = tracker,
            nowMs = t0 + 30_000L,
            unit = TemperatureUnit.F,
        )
        assertEquals(1, headsUp.size)
        assertEquals(CookAlertKind.HEADS_UP, headsUp[0].kind)
        assertTrue(headsUp[0].title.contains("170.0°F"))

        val dupHeadsUp = evaluateCookAlerts(
            predictions = listOf(pred(probeId = "p1", remainingMs = 70_000L, coreC = 74.8)),
            tracker = tracker,
            nowMs = t0 + 45_000L,
            unit = TemperatureUnit.F,
        )
        assertTrue(dupHeadsUp.isEmpty())

        // Reaching target fires target_reached once.
        val reached = evaluateCookAlerts(
            predictions = listOf(pred(probeId = "p1", state = ProbePredictionStatus.REACHED, remainingMs = 0L, coreC = 76.9)),
            tracker = tracker,
            nowMs = t0 + 120_000L,
            unit = TemperatureUnit.F,
        )
        assertEquals(1, reached.size)
        assertEquals(CookAlertKind.TARGET_REACHED, reached[0].kind)

        // Offline fires after 60s and resets after recovery.
        val offlineBase = pred(probeId = "p3", name = "Probe 3", state = ProbePredictionStatus.UNAVAILABLE, coreC = null)
        assertTrue(evaluateCookAlerts(listOf(offlineBase), tracker, t0 + 200_000L, TemperatureUnit.F).isEmpty())
        val offlineFired = evaluateCookAlerts(
            listOf(offlineBase),
            tracker,
            t0 + 200_000L + OFFLINE_ALERT_DELAY_MS,
            TemperatureUnit.F,
        )
        assertEquals(1, offlineFired.size)
        assertEquals(CookAlertKind.PROBE_OFFLINE, offlineFired[0].kind)
        assertTrue(
            evaluateCookAlerts(
                listOf(offlineBase),
                tracker,
                t0 + 200_000L + OFFLINE_ALERT_DELAY_MS + 10_000L,
                TemperatureUnit.F,
            ).isEmpty(),
        )
        evaluateCookAlerts(listOf(pred(probeId = "p3", name = "Probe 3")), tracker, t0 + 300_000L, TemperatureUnit.F)
        assertTrue(evaluateCookAlerts(listOf(offlineBase), tracker, t0 + 320_000L, TemperatureUnit.F).isEmpty())
        val offlineAgain = evaluateCookAlerts(
            listOf(offlineBase),
            tracker,
            t0 + 320_000L + OFFLINE_ALERT_DELAY_MS,
            TemperatureUnit.F,
        )
        assertEquals(1, offlineAgain.size)
    }

    @Test
    fun sseParserAndDeduplicationMatchForegroundSessionKeys() {
        val frames = mutableListOf<SseFrame>()
        val parser = SseLineParser { frames.add(it) }
        listOf(
            ": keepalive",
            "",
            "event: status",
            """data: {"observed_at":"2026-12-20T02:20:00Z","active_cook":true,"active_probes":[{"probe_id":"p1","name":"Probe 1","core_temp_c":74.0,"target_temp_c":76.67,"started_at":"2026-12-20T02:00:00Z","reached":false,"stale":false}]}""",
            "",
            "event: alert",
            """data: {"id":"target_reached:p1:2026-12-20T02:00:00Z:76.67","kind":"target_reached","probe_id":"p1","probe_name":"Probe 1","title":"Probe 1 reached 170.0°F","body":"Done","core_temp_c":76.8,"target_temp_c":76.67,"started_at":"2026-12-20T02:00:00Z","triggered_at":"2026-12-20T02:22:00Z"}""",
            "",
        ).forEach(parser::feed)

        assertEquals(2, frames.size)
        val status = parseSseStatusJson(frames[0].data)
        assertNotNull(status)
        assertTrue(status!!.active_cook)

        val tracker = CookAlertTracker()
        assertTrue(evaluateSseStatus(status, tracker, t0, TemperatureUnit.F).isEmpty())

        val alertPayload = parseSseAlertJson(frames[1].data)
        assertNotNull(alertPayload)
        val emitted = acceptSseAlert(alertPayload!!, tracker, t0)
        assertNotNull(emitted)
        assertEquals(CookAlertKind.TARGET_REACHED, emitted!!.kind)

        // Foreground duplicate for same probe/start/target must be suppressed.
        val duplicate = evaluateCookAlerts(
            predictions = listOf(
                pred(
                    probeId = "p1",
                    state = ProbePredictionStatus.REACHED,
                    coreC = 76.9,
                    targetC = 76.67,
                    startedAtMs = java.time.Instant.parse("2026-12-20T02:00:00Z").toEpochMilli(),
                ),
            ),
            tracker = tracker,
            nowMs = t0 + 1_000L,
            unit = TemperatureUnit.F,
        )
        assertTrue(duplicate.isEmpty())
        assertNull(acceptSseAlert(alertPayload, tracker, t0 + 2_000L))

        // Carryover target crossing while resting fires TARGET_REACHED once.
        val restCarryover = evaluateCookAlerts(
            predictions = listOf(
                pred(
                    probeId = "p9",
                    name = "Probe 9",
                    state = ProbePredictionStatus.RESTING,
                    coreC = 77.0,
                    targetC = 76.67,
                    startedAtMs = t0 - 15L * 60_000L,
                ).copy(targetReached = true, restingStartedAtMs = t0 - 60_000L),
            ),
            tracker = tracker,
            nowMs = t0 + 3_000L,
            unit = TemperatureUnit.F,
        )
        assertEquals(1, restCarryover.size)
        assertEquals(CookAlertKind.TARGET_REACHED, restCarryover[0].kind)

        // SSE status with phase="resting" parses cleanly.
        val restingJson = """{"observed_at":"2026-12-20T02:25:00Z","active_cook":true,"active_probes":[{"probe_id":"p1","name":"Probe 1","core_temp_c":74.0,"target_temp_c":76.67,"started_at":"2026-12-20T02:00:00Z","phase":"resting","resting_started_at":"2026-12-20T02:24:00Z","reached":false,"stale":false}]}"""
        val parsedResting = parseSseStatusJson(restingJson)
        assertNotNull(parsedResting)
        assertEquals("resting", parsedResting!!.active_probes[0].phase)
        assertEquals("2026-12-20T02:24:00Z", parsedResting.active_probes[0].resting_started_at)
    }
}
