package com.thermiq.android.model

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

enum class ChartMode(val id: String, val label: String) {
    STANDARD("standard", "Standard"),
    SCROLLING("scroll", "Scrolling"),
    PREDICTION("prediction", "Prediction"),
    ;

    companion object {
        fun fromId(raw: String?): ChartMode =
            entries.firstOrNull { it.id == raw } ?: STANDARD
    }
}

data class HistoryWindowOption(
    val id: String,
    val label: String,
    val durationMs: Long,
    val tickMs: Long,
) {
    val windowSeconds: Int
        get() = (durationMs / 1_000L).toInt()
}

val HISTORY_WINDOWS: List<HistoryWindowOption> = listOf(
    HistoryWindowOption("5m", "5 minutes", 5L * 60_000L, 60_000L),
    HistoryWindowOption("10m", "10 minutes", 10L * 60_000L, 2L * 60_000L),
    HistoryWindowOption("20m", "20 minutes", 20L * 60_000L, 5L * 60_000L),
    HistoryWindowOption("30m", "30 minutes", 30L * 60_000L, 5L * 60_000L),
    HistoryWindowOption("45m", "45 minutes", 45L * 60_000L, 15L * 60_000L),
    HistoryWindowOption("1h", "1 hour", 60L * 60_000L, 15L * 60_000L),
    HistoryWindowOption("2h", "2 hours", 2L * 60L * 60_000L, 30L * 60_000L),
    HistoryWindowOption("3h", "3 hours", 3L * 60L * 60_000L, 60L * 60_000L),
    HistoryWindowOption("4h", "4 hours", 4L * 60L * 60_000L, 60L * 60_000L),
    HistoryWindowOption("5h", "5 hours", 5L * 60L * 60_000L, 60L * 60_000L),
    HistoryWindowOption("6h", "6 hours", 6L * 60L * 60_000L, 60L * 60_000L),
    HistoryWindowOption("12h", "12 hours", 12L * 60L * 60_000L, 3L * 60L * 60_000L),
    HistoryWindowOption("24h", "24 hours", 24L * 60L * 60_000L, 6L * 60L * 60_000L),
)

const val DEFAULT_HISTORY_WINDOW_ID = "10m"
const val MAX_HISTORY_MS = 24L * 60L * 60_000L
const val RECENT_FULL_MS = 30L * 60_000L
const val OLDER_BUCKET_MS = 30_000L
const val BLE_STALE_GAP_MS = 30_000L

fun findHistoryWindow(id: String?): HistoryWindowOption =
    HISTORY_WINDOWS.firstOrNull { it.id == id } ?: HISTORY_WINDOWS[1]

@Serializable
data class RelayHistoryDto(
    val snapshots: List<TelemetrySnapshot> = emptyList(),
    val bucket_seconds: Int = 2,
    val window_seconds: Int = 600,
)

/**
 * A single plotted point where `value == null` denotes a gap break in the curve.
 */
data class TimedPoint(
    val timestampMs: Long,
    val value: Double?,
)

data class MergedHistory(
    val snapshots: List<TelemetrySnapshot>,
    val stride: Int,
    val recentCutoffMs: Long,
)

/**
 * Matches `apps/web/src/history.ts`: keeps 24h max, full cadence for the most recent 30m,
 * and 30s bucketing for older points. Resets if `(device_id, source)` changes.
 */
fun recordSnapshot(
    history: List<TelemetrySnapshot>,
    snapshot: TelemetrySnapshot,
): List<TelemetrySnapshot> {
    val timestamp = parseUtcInstant(snapshot.observed_at)?.toEpochMilli() ?: return history
    val previous = history.lastOrNull()
    if (previous == null || previous.device_id != snapshot.device_id || previous.source != snapshot.source) {
        return listOf(snapshot)
    }
    val prevTs = parseUtcInstant(previous.observed_at)?.toEpochMilli() ?: Long.MIN_VALUE
    if (timestamp <= prevTs) return history

    val windowCutoff = timestamp - MAX_HISTORY_MS
    val fullCutoff = timestamp - RECENT_FULL_MS
    val retained = ArrayList<TelemetrySnapshot>(history.size + 1)
    var lastBucket = -1L

    for (entry in history) {
        val entryTs = parseUtcInstant(entry.observed_at)?.toEpochMilli() ?: continue
        if (entryTs < windowCutoff) continue
        if (entryTs >= fullCutoff) {
            retained.add(entry)
            continue
        }
        val bucket = floor(entryTs.toDouble() / OLDER_BUCKET_MS.toDouble()).toLong()
        if (bucket > lastBucket) {
            retained.add(entry)
            lastBucket = bucket
        }
    }
    retained.add(snapshot)
    return retained
}

/**
 * Deduplicates server backfill and live snapshots matching the active `(device_id, source)`,
 * clips to `[anchorMs - windowMs .. anchorMs + 5s]`, and stride-samples to `maxPoints` while
 * always retaining the newest point.
 */
fun mergeHistoryWindow(
    serverSnapshots: List<TelemetrySnapshot>,
    liveHistory: List<TelemetrySnapshot>,
    windowMs: Long,
    nowMs: Long,
    maxPoints: Int = 600,
): MergedHistory {
    val reference = liveHistory.lastOrNull() ?: serverSnapshots.lastOrNull()
        ?: return MergedHistory(emptyList(), stride = 1, recentCutoffMs = 0L)

    val refTs = parseUtcInstant(reference.observed_at)?.toEpochMilli() ?: nowMs
    val anchorMs = max(nowMs, refTs)
    val cutoff = anchorMs - windowMs
    val byTime = HashMap<Long, TelemetrySnapshot>()

    for (collection in listOf(serverSnapshots, liveHistory)) {
        for (entry in collection) {
            if (entry.device_id != reference.device_id || entry.source != reference.source) continue
            val ts = parseUtcInstant(entry.observed_at)?.toEpochMilli() ?: continue
            if (ts < cutoff || ts > anchorMs + 5_000L) continue
            byTime[ts] = entry
        }
    }

    val ordered = byTime.entries
        .sortedBy { it.key }
        .map { it.value }

    val recentCutoffMs = anchorMs - RECENT_FULL_MS
    if (ordered.size <= maxPoints) {
        return MergedHistory(ordered, stride = 1, recentCutoffMs = recentCutoffMs)
    }
    val stride = ceil(ordered.size.toDouble() / maxPoints.toDouble()).toInt().coerceAtLeast(1)
    val lastIdx = ordered.lastIndex
    val sampled = ordered.filterIndexed { index, _ -> index % stride == 0 || index == lastIdx }
    return MergedHistory(sampled, stride = stride, recentCutoffMs = recentCutoffMs)
}

/**
 * Builds plotted points for one probe channel in the requested display unit, inserting `null`
 * gap breaks for missing/invalid readings and dropouts matching `apps/web/src/history.ts`.
 */
fun buildProbeSeriesData(
    snapshots: List<TelemetrySnapshot>,
    probeId: String,
    sensorType: String,
    unit: TemperatureUnit,
    saved: Boolean = false,
    recentCutoffMs: Long = 0L,
    stride: Int = 1,
    bucketSeconds: Int = 2,
    sensorIndex: Int? = null,
): List<TimedPoint> {
    val points = ArrayList<TimedPoint>(snapshots.size)
    var lastValidTs: Long? = null
    var hasBreak = false

    for (snapshot in snapshots) {
        val snapshotTs = parseUtcInstant(snapshot.observed_at)?.toEpochMilli() ?: continue
        val reading = snapshot.readings.firstOrNull { entry ->
            entry.probe_id == probeId &&
                entry.sensor_type == sensorType &&
                (sensorIndex == null || entry.sensor_index == sensorIndex)
        } ?: continue

        val measuredTs = parseUtcInstant(reading.measured_at)?.toEpochMilli()
        val timestamp = measuredTs ?: snapshotTs

        val tempC = reading.temperature_c
        if (reading.quality != "valid" || tempC == null || !tempC.isFinite()) {
            val prevTs = lastValidTs
            if (prevTs != null && !hasBreak) {
                points.add(TimedPoint(max(prevTs + 1L, snapshotTs), null))
                hasBreak = true
            }
            continue
        }

        val prevTs = lastValidTs
        if (prevTs != null && timestamp <= prevTs) continue

        val displayValue = ((celsiusToDisplayValue(tempC, unit) * 10.0).roundToInt()) / 10.0
        if (prevTs != null && !hasBreak) {
            val cadence = if (!saved && prevTs < recentCutoffMs) OLDER_BUCKET_MS else 2_000L
            val serverGap = if (!saved) bucketSeconds.toLong() * 1_000L * 5L else 10_000L
            val baseGap = if (snapshot.source == "ble" || snapshot.device_id == "simulated-relay") {
                BLE_STALE_GAP_MS
            } else {
                10_000L
            }
            val gapLimit = if (saved) {
                baseGap
            } else {
                max(baseGap, max(serverGap, cadence * stride.toLong() * 5L))
            }
            if (timestamp - prevTs > gapLimit) {
                points.add(TimedPoint(timestamp - 1L, null))
            }
        }

        points.add(TimedPoint(timestamp, displayValue))
        lastValidTs = timestamp
        hasBreak = false
    }

    return points
}

fun formatHistorySpan(ms: Long): String {
    val seconds = max(1L, (ms / 1_000.0).roundToLong())
    if (seconds < 60L) return "${seconds}s"
    val minutes = (seconds / 60.0).roundToLong()
    if (minutes < 60L) return "${minutes}m"
    val hours = minutes / 60L
    val remainderMinutes = minutes % 60L
    return if (remainderMinutes == 0L) "${hours}h" else "${hours}h ${remainderMinutes}m"
}

fun formatRelativeOffset(offsetMs: Long): String {
    val totalSeconds = (abs(offsetMs) / 1_000.0).roundToLong()
    if (totalSeconds == 0L) return "now"
    val sign = if (offsetMs > 0L) "+" else "-"
    if (totalSeconds < 60L) return "$sign${totalSeconds}s"
    if (totalSeconds < 3_600L) {
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return if (seconds == 0L) "$sign${minutes}m" else "$sign${minutes}m ${seconds}s"
    }
    val roundedMinutes = (totalSeconds / 60.0).roundToLong()
    val hours = roundedMinutes / 60L
    val minutes = roundedMinutes % 60L
    return if (minutes == 0L) "$sign${hours}h" else "$sign${hours}h ${minutes}m"
}

fun formatRelativeAxisTick(
    offsetMs: Long,
    anchorMs: Long,
    formatClock: (Long) -> String = ::formatClockMs,
): String {
    if (abs(offsetMs) < 500L) return formatClock(anchorMs)
    return formatRelativeOffset(offsetMs)
}

fun computeScrollAnchorMs(
    nowMs: Long,
    seriesList: List<List<TimedPoint>>,
    fallbackTs: Long = 0L,
): Long {
    var anchor = max(nowMs, fallbackTs)
    for (points in seriesList) {
        for (pt in points) {
            if (pt.timestampMs > anchor) anchor = pt.timestampMs
        }
    }
    return anchor
}

fun toRelativeSeriesData(
    points: List<TimedPoint>,
    anchorMs: Long,
): List<TimedPoint> = points.map { TimedPoint(it.timestampMs - anchorMs, it.value) }

fun formatClockMs(epochMs: Long): String =
    CHART_CLOCK_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

fun formatShortClockMs(epochMs: Long): String =
    CHART_SHORT_CLOCK_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

private val CHART_CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
private val CHART_SHORT_CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
