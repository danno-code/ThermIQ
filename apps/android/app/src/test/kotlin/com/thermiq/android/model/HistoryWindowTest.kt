package com.thermiq.android.model

import com.thermiq.android.ui.IndexedProbe
import com.thermiq.android.ui.buildEyeChartAmbientReadouts
import com.thermiq.android.ui.buildEyeChartLegendGroups
import com.thermiq.android.ui.buildEyeChartPlotSeries
import com.thermiq.android.ui.filterOnHeatProbesWithIndex
import com.thermiq.android.ui.resolveDisplayedProbesWithIndex
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryWindowTest {
    private val baseMs = Instant.parse("2026-12-20T20:00:00Z").toEpochMilli()

    @Test
    fun historyWindowsMatchAll13WebDurations() {
        assertEquals(
            listOf("5m", "10m", "20m", "30m", "45m", "1h", "2h", "3h", "4h", "5h", "6h", "12h", "24h"),
            HISTORY_WINDOWS.map { it.id },
        )
        assertEquals(300, HISTORY_WINDOWS.first().windowSeconds)
        assertEquals(86_400, HISTORY_WINDOWS.last().windowSeconds)
        assertEquals("10m", findHistoryWindow("unknown").id)
        assertEquals(listOf(ChartMode.SCROLLING, ChartMode.PREDICTION), ChartMode.entries)
        assertEquals(ChartMode.SCROLLING, ChartMode.fromId("standard"))
        assertEquals(ChartMode.PREDICTION, ChartMode.fromId("prediction"))
    }

    @Test
    fun recordSnapshotRetains30mFullCadenceBucketsOlderAndEvictsPast24h() {
        val newestMs = baseMs + 25L * 60L * 60_000L
        var history = emptyList<TelemetrySnapshot>()

        // Older than 24h -> evicted
        history = recordSnapshot(history, snap(baseMs, 20.0))
        // 2h ago (two samples inside same 30s bucket -> only first retained)
        val oldMs = newestMs - 2L * 60L * 60_000L
        val oldBucketStart = (oldMs / 30_000L) * 30_000L
        history = recordSnapshot(history, snap(oldBucketStart + 2_000L, 40.0))
        history = recordSnapshot(history, snap(oldBucketStart + 10_000L, 41.0))
        // Inside last 30m (both retained at full 2s cadence)
        history = recordSnapshot(history, snap(newestMs - 60_000L, 60.0))
        history = recordSnapshot(history, snap(newestMs - 58_000L, 60.5))
        history = recordSnapshot(history, snap(newestMs, 61.0))

        val timestamps = history.map { parseUtcInstant(it.observed_at)!!.toEpochMilli() }
        assertTrue(baseMs !in timestamps)
        assertTrue(oldBucketStart + 2_000L in timestamps)
        assertTrue(oldBucketStart + 10_000L !in timestamps)
        assertTrue(newestMs - 60_000L in timestamps)
        assertTrue(newestMs - 58_000L in timestamps)
        assertEquals(newestMs, timestamps.last())
    }

    @Test
    fun mergeHistoryWindowDeduplicatesAndDownsamplesKeepingLatest() {
        val serverSnaps = (0 until 10).map { i -> snap(baseMs + i * 2_000L, 50.0 + i) }
        val liveSnaps = listOf(
            snap(baseMs + 9 * 2_000L, 99.0),
            snap(baseMs + 10 * 2_000L, 100.0),
        )
        val merged = mergeHistoryWindow(
            serverSnapshots = serverSnaps,
            liveHistory = liveSnaps,
            windowMs = 60_000L,
            nowMs = baseMs + 10 * 2_000L,
            maxPoints = 5,
        )
        assertTrue(merged.stride > 1)
        assertEquals(100.0, merged.snapshots.last().readings.first().temperature_c!!, 0.01)

        val exact = mergeHistoryWindow(
            serverSnapshots = serverSnaps,
            liveHistory = liveSnaps,
            windowMs = 60_000L,
            nowMs = baseMs + 10 * 2_000L,
            maxPoints = 50,
        )
        assertEquals(11, exact.snapshots.size)
        // Live snapshot overrides server snapshot at identical timestamp
        assertEquals(99.0, exact.snapshots[9].readings.first().temperature_c!!, 0.01)
    }

    @Test
    fun buildProbeSeriesDataInsertsBreaksOnMissingAndDropoutGaps() {
        val snaps = listOf(
            snap(baseMs, 50.0, quality = "valid"),
            snap(baseMs + 2_000L, null, quality = "missing"),
            snap(baseMs + 4_000L, 51.0, quality = "valid"),
            // Large dropout gap (> 10s for simulator)
            snap(baseMs + 30_000L, 55.0, quality = "valid"),
        )
        val series = buildProbeSeriesData(
            snapshots = snaps,
            probeId = "probe-1",
            sensorType = "food_core",
            unit = TemperatureUnit.C,
        )
        assertEquals(50.0, series[0].value!!, 0.01)
        assertNull(series[1].value)
        assertEquals(51.0, series[2].value!!, 0.01)
        assertNull(series[3].value)
        assertEquals(55.0, series[4].value!!, 0.01)
    }

    @Test
    fun relativeOffsetAndAxisTickFormatCorrectly() {
        assertEquals("now", formatRelativeOffset(0L))
        assertEquals("-30s", formatRelativeOffset(-30_000L))
        assertEquals("-5m", formatRelativeOffset(-5L * 60_000L))
        assertEquals("-1h 30m", formatRelativeOffset(-90L * 60_000L))
        assertEquals("20:00", formatRelativeAxisTick(0L, baseMs) { "20:00" })
        assertEquals("-10m", formatRelativeAxisTick(-10L * 60_000L, baseMs) { "20:00" })
    }

    @Test
    fun eyeChartPlotSeriesIncludesAllSensorsDashesAmbientAndOmitsEmpty() {
        val iso = Instant.ofEpochMilli(baseMs).toString()
        val probes = listOf(
            ProbeInfo(id = "p1", name = "Probe 1"),
            ProbeInfo(id = "p2", name = "Probe 2"),
        )
        val snapshot = TelemetrySnapshot(
            source = "ble",
            device_id = "ble-relay",
            observed_at = iso,
            probes = probes,
            readings = listOf(
                SensorReading("p1", "p1-core", "food_core", null, 55.0, null, iso, "valid"),
                SensorReading("p1", "p1-amb", "ambient", null, 125.0, null, iso, "valid"),
                SensorReading("p1", "p1-s0", "internal_shaft", 0, 57.0, null, iso, "valid"),
                SensorReading("p1", "p1-s1", "internal_shaft", 1, 61.0, null, iso, "valid"),
                SensorReading("p1", "p1-s2", "internal_shaft", 2, 68.0, null, iso, "valid"),
                SensorReading("p1", "p1-s3", "internal_shaft", 3, 76.0, null, iso, "valid"),
                SensorReading("p2", "p2-core", "food_core", null, 49.0, null, iso, "valid"),
                SensorReading("p2", "p2-amb", "ambient", null, 124.0, null, iso, "valid"),
            ),
        )
        val series = buildEyeChartPlotSeries(listOf(snapshot), probes, TemperatureUnit.C)
        assertEquals(6, series.size)
        assertEquals(
            listOf("p1:core", "p1:s0", "p1:s1", "p1:s2", "p1:s3", "p2:core"),
            series.map { it.id },
        )
        assertTrue(series.first { it.id == "p1:s3" }.dashed)
        assertTrue(!series.first { it.id == "p1:core" }.dashed)
        assertTrue(series.first { it.id == "p1:core" }.color != series.first { it.id == "p2:core" }.color)

        val groups = buildEyeChartLegendGroups(probes, series)
        assertEquals(2, groups.size)
        assertEquals("Core, S1, S2, S3, S4", groups[0].sensorSummary)
        assertEquals("Core", groups[1].sensorSummary)

        val readouts = buildEyeChartAmbientReadouts(
            latestSnapshot = snapshot,
            indexedProbes = listOf(IndexedProbe(0, probes[0]), IndexedProbe(1, probes[1])),
            unit = TemperatureUnit.F,
        )
        assertEquals("257.0°F", readouts[0].tempText)
        assertEquals("255.2°F", readouts[1].tempText)
    }

    @Test
    fun filterOnHeatProbesWithIndexExcludesIdleAndPreservesOriginalIndex() {
        val probes = listOf(
            ProbeInfo(id = "p1", name = "P1", prediction_started_at = null),
            ProbeInfo(id = "p2", name = "P2", prediction_started_at = "2026-12-20T20:00:00Z"),
            ProbeInfo(id = "p3", name = "P3", prediction_started_at = "invalid"),
            ProbeInfo(id = "p4", name = "P4", prediction_started_at = "2026-12-20T20:05:00Z"),
        )
        val filtered = filterOnHeatProbesWithIndex(probes)
        assertEquals(listOf(1, 3), filtered.map { it.originalIndex })
        assertEquals(listOf("p2", "p4"), filtered.map { it.probe.id })

        val resolved = resolveDisplayedProbesWithIndex(probes, activeCookOnly = true, forceOnHeatOnly = false)
        assertTrue(!resolved.fellBackToAll)
        assertEquals(listOf(1, 3), resolved.items.map { it.originalIndex })

        val allIdle = listOf(
            ProbeInfo(id = "p1", name = "P1", prediction_started_at = null),
            ProbeInfo(id = "p2", name = "P2", prediction_started_at = null),
        )
        val fallback = resolveDisplayedProbesWithIndex(allIdle, activeCookOnly = true, forceOnHeatOnly = false)
        assertTrue(fallback.fellBackToAll)
        assertEquals(2, fallback.items.size)

        val forced = resolveDisplayedProbesWithIndex(allIdle, activeCookOnly = true, forceOnHeatOnly = true)
        assertTrue(!forced.fellBackToAll)
        assertEquals(0, forced.items.size)
    }

    private fun snap(
        epochMs: Long,
        tempC: Double?,
        quality: String = "valid",
    ): TelemetrySnapshot {
        val iso = Instant.ofEpochMilli(epochMs).toString()
        return TelemetrySnapshot(
            source = "simulator",
            device_id = "sim-device",
            observed_at = iso,
            probes = listOf(ProbeInfo(id = "probe-1", name = "Probe 1")),
            readings = listOf(
                SensorReading(
                    probe_id = "probe-1",
                    sensor_id = "probe-1-core",
                    sensor_type = "food_core",
                    temperature_c = tempC,
                    measured_at = iso,
                    quality = quality,
                ),
            ),
        )
    }
}
