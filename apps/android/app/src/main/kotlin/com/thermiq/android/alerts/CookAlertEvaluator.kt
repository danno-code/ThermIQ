package com.thermiq.android.alerts

import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.parseUtcInstant
import com.thermiq.android.prediction.ProbePrediction
import com.thermiq.android.prediction.ProbePredictionStatus
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val HEADS_UP_LEAD_MS: Long = 2L * 60_000L
const val OFFLINE_ALERT_DELAY_MS: Long = 60_000L

enum class CookAlertKind(val wireId: String) {
    HEADS_UP("heads_up"),
    TARGET_REACHED("target_reached"),
    PROBE_OFFLINE("probe_offline"),
    PROBE_OVERHEAT("probe_overheat"),
    AMBIENT_LOW("ambient_low"),
    AMBIENT_HIGH("ambient_high"),
    MILESTONE_REACHED("milestone_reached");

    companion object {
        fun fromWire(value: String?): CookAlertKind = when (value) {
            "target_reached" -> TARGET_REACHED
            "probe_offline" -> PROBE_OFFLINE
            "probe_overheat" -> PROBE_OVERHEAT
            "ambient_low" -> AMBIENT_LOW
            "ambient_high" -> AMBIENT_HIGH
            "milestone_reached" -> MILESTONE_REACHED
            else -> HEADS_UP
        }
    }
}

data class CookAlertEvent(
    val id: String,
    val kind: CookAlertKind,
    val probeId: String,
    val probeName: String,
    val title: String,
    val body: String,
    val triggeredAtMs: Long,
)

class CookAlertTracker {
    val firedKeys: MutableSet<String> = linkedSetOf()
    val unavailableSinceMs: MutableMap<String, Long> = linkedMapOf()
    var initialized: Boolean = false

    fun reset() {
        firedKeys.clear()
        unavailableSinceMs.clear()
        initialized = false
    }
}

@Serializable
data class SseActiveProbeStatus(
    val probe_id: String,
    val name: String,
    val food_type: String? = null,
    val core_temp_c: Double? = null,
    val ambient_temp_c: Double? = null,
    val soc_temp_c: Double? = null,
    val target_temp_c: Double? = null,
    val eta_seconds: Int? = null,
    val progress_pct: Int? = null,
    val started_at: String,
    val phase: String = "on_heat",
    val resting_started_at: String? = null,
    val reached: Boolean = false,
    val stale: Boolean = false,
)

@Serializable
data class SseStatusPayload(
    val observed_at: String,
    val simulated: Boolean = false,
    val active_cook: Boolean = false,
    val active_probes: List<SseActiveProbeStatus> = emptyList(),
)

@Serializable
data class SseAlertPayload(
    val id: String,
    val kind: String,
    val probe_id: String,
    val probe_name: String,
    val title: String,
    val body: String,
    val core_temp_c: Double? = null,
    val target_temp_c: Double? = null,
    val started_at: String? = null,
    val triggered_at: String? = null,
)

data class SseFrame(
    val event: String,
    val data: String,
)

private val sseJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

private fun targetKeyFor(targetTempC: Double?): String =
    if (targetTempC == null || !targetTempC.isFinite()) "na" else String.format(Locale.US, "%.2f", targetTempC)

private fun formatTempLabel(tempC: Double, unit: TemperatureUnit): String =
    String.format(Locale.US, "%.1f%s", celsiusToDisplayValue(tempC, unit), unit.symbol)

/**
 * Evaluates foreground [ProbePrediction] results and emits deduplicated alert events for:
 * - `heads_up`: <= 2 minutes remaining to target
 * - `target_reached`: core temperature reached target
 * - `probe_offline`: active On-heat probe unavailable for >= 60 seconds
 */
fun evaluateCookAlerts(
    predictions: Iterable<ProbePrediction>,
    tracker: CookAlertTracker,
    nowMs: Long,
    unit: TemperatureUnit,
): List<CookAlertEvent> {
    val events = mutableListOf<CookAlertEvent>()
    val isFirstPass = !tracker.initialized
    tracker.initialized = true

    val seenProbeIds = mutableSetOf<String>()

    for (pred in predictions) {
        seenProbeIds.add(pred.probeId)
        val startedAtMs = pred.startedAtMs
        if (startedAtMs == null) {
            tracker.unavailableSinceMs.remove(pred.probeId)
            continue
        }

        val sessionKey = "${pred.probeId}:$startedAtMs:${targetKeyFor(pred.targetTempC)}"

        if (pred.state == ProbePredictionStatus.UNAVAILABLE) {
            val since = tracker.unavailableSinceMs.getOrPut(pred.probeId) { nowMs }
            val offlineKey = "probe_offline:${pred.probeId}:$since"
            if (nowMs - since >= OFFLINE_ALERT_DELAY_MS && offlineKey !in tracker.firedKeys) {
                tracker.firedKeys.add(offlineKey)
                events.add(
                    CookAlertEvent(
                        id = offlineKey,
                        kind = CookAlertKind.PROBE_OFFLINE,
                        probeId = pred.probeId,
                        probeName = pred.probeName,
                        title = "${pred.probeName} offline",
                        body = "${pred.probeName} has not reported valid readings for over 1 minute during an active cook.",
                        triggeredAtMs = nowMs,
                    ),
                )
            }
            continue
        }

        tracker.unavailableSinceMs.remove(pred.probeId)

        val targetTempC = pred.targetTempC ?: continue
        val targetDisplay = formatTempLabel(targetTempC, unit)
        val reachedKey = "target_reached:$sessionKey"
        val headsUpKey = "heads_up:$sessionKey"

        if (pred.state == ProbePredictionStatus.REACHED ||
            (pred.state == ProbePredictionStatus.RESTING && pred.targetReached)
        ) {
            if (isFirstPass) {
                tracker.firedKeys.add(reachedKey)
                tracker.firedKeys.add(headsUpKey)
            } else if (reachedKey !in tracker.firedKeys) {
                tracker.firedKeys.add(reachedKey)
                tracker.firedKeys.add(headsUpKey)
                val coreDisplay = pred.currentCoreC?.let { " (${formatTempLabel(it, unit)})" }.orEmpty()
                events.add(
                    CookAlertEvent(
                        id = reachedKey,
                        kind = CookAlertKind.TARGET_REACHED,
                        probeId = pred.probeId,
                        probeName = pred.probeName,
                        title = "${pred.probeName} reached $targetDisplay",
                        body = "${pred.probeName} reached target $targetDisplay$coreDisplay.",
                        triggeredAtMs = nowMs,
                    ),
                )
            }
            continue
        }

        val remainingMs = pred.remainingMs
        if (
            pred.state == ProbePredictionStatus.ESTIMATED &&
            remainingMs != null &&
            remainingMs in 1..HEADS_UP_LEAD_MS &&
            headsUpKey !in tracker.firedKeys &&
            reachedKey !in tracker.firedKeys
        ) {
            tracker.firedKeys.add(headsUpKey)
            val mins = max(1, (remainingMs / 60_000.0).roundToInt())
            val coreDisplay = pred.currentCoreC?.let { " (currently ${formatTempLabel(it, unit)})" }.orEmpty()
            events.add(
                CookAlertEvent(
                    id = headsUpKey,
                    kind = CookAlertKind.HEADS_UP,
                    probeId = pred.probeId,
                    probeName = pred.probeName,
                    title = "${pred.probeName} ~${mins}m from $targetDisplay",
                    body = "${pred.probeName} is about $mins min from $targetDisplay$coreDisplay.",
                    triggeredAtMs = nowMs,
                ),
            )
        }
    }

    val iterator = tracker.unavailableSinceMs.keys.iterator()
    while (iterator.hasNext()) {
        if (iterator.next() !in seenProbeIds) iterator.remove()
    }

    return events
}

/**
 * Reconciles an incoming SSE `status` frame against the shared tracker so target crossings
 * that occurred during a Wi-Fi -> LTE reconnect still fire once, without duplicating alerts.
 */
fun evaluateSseStatus(
    status: SseStatusPayload,
    tracker: CookAlertTracker,
    nowMs: Long,
    unit: TemperatureUnit,
): List<CookAlertEvent> {
    val events = mutableListOf<CookAlertEvent>()
    val isFirstPass = !tracker.initialized
    tracker.initialized = true

    for (probe in status.active_probes) {
        val startedMs = parseUtcInstant(probe.started_at)?.toEpochMilli() ?: continue
        val targetC = probe.target_temp_c ?: continue
        val sessionKey = "${probe.probe_id}:$startedMs:${targetKeyFor(targetC)}"
        val reachedKey = "target_reached:$sessionKey"
        val headsUpKey = "heads_up:$sessionKey"

        if (probe.reached) {
            if (isFirstPass) {
                tracker.firedKeys.add(reachedKey)
                tracker.firedKeys.add(headsUpKey)
            } else if (reachedKey !in tracker.firedKeys) {
                tracker.firedKeys.add(reachedKey)
                tracker.firedKeys.add(headsUpKey)
                val targetDisplay = formatTempLabel(targetC, unit)
                val coreDisplay = probe.core_temp_c?.let { " (${formatTempLabel(it, unit)})" }.orEmpty()
                events.add(
                    CookAlertEvent(
                        id = reachedKey,
                        kind = CookAlertKind.TARGET_REACHED,
                        probeId = probe.probe_id,
                        probeName = probe.name,
                        title = "${probe.name} reached $targetDisplay",
                        body = "${probe.name} reached target $targetDisplay$coreDisplay.",
                        triggeredAtMs = nowMs,
                    ),
                )
            }
        }
    }

    return events
}

/**
 * Registers an SSE `alert` frame with the shared tracker (normalizing session key format
 * to match foreground [evaluateCookAlerts]) and returns a [CookAlertEvent] if not yet fired.
 */
fun acceptSseAlert(
    payload: SseAlertPayload,
    tracker: CookAlertTracker,
    nowMs: Long,
): CookAlertEvent? {
    tracker.initialized = true
    val kind = CookAlertKind.fromWire(payload.kind)
    val startedMs = payload.started_at?.let { parseUtcInstant(it)?.toEpochMilli() }
    val normalizedKey = if (startedMs != null && kind != CookAlertKind.PROBE_OFFLINE) {
        val sessionKey = "${payload.probe_id}:$startedMs:${targetKeyFor(payload.target_temp_c)}"
        "${kind.wireId}:$sessionKey"
    } else {
        payload.id
    }

    if (normalizedKey in tracker.firedKeys) return null
    tracker.firedKeys.add(normalizedKey)
    if (kind == CookAlertKind.TARGET_REACHED && startedMs != null) {
        tracker.firedKeys.add("heads_up:${payload.probe_id}:$startedMs:${targetKeyFor(payload.target_temp_c)}")
    }
    return CookAlertEvent(
        id = normalizedKey,
        kind = kind,
        probeId = payload.probe_id,
        probeName = payload.probe_name,
        title = payload.title,
        body = payload.body,
        triggeredAtMs = payload.triggered_at?.let { parseUtcInstant(it)?.toEpochMilli() } ?: nowMs,
    )
}

fun parseSseStatusJson(data: String): SseStatusPayload? =
    try {
        sseJson.decodeFromString<SseStatusPayload>(data)
    } catch (_: Exception) {
        null
    }

fun parseSseAlertJson(data: String): SseAlertPayload? =
    try {
        sseJson.decodeFromString<SseAlertPayload>(data)
    } catch (_: Exception) {
        null
    }

/**
 * Parses a stream of raw SSE lines (event/data/blank separator, ignoring `:` comments)
 * via [onFrame].
 */
class SseLineParser(
    private val onFrame: (SseFrame) -> Unit,
) {
    private var currentEvent: String = "message"
    private val dataLines = mutableListOf<String>()

    fun feed(line: String) {
        when {
            line.isEmpty() -> {
                if (dataLines.isNotEmpty()) {
                    onFrame(SseFrame(event = currentEvent, data = dataLines.joinToString("\n")))
                }
                currentEvent = "message"
                dataLines.clear()
            }
            line.startsWith(":") -> return
            line.startsWith("event:") -> {
                currentEvent = line.removePrefix("event:").trim()
            }
            line.startsWith("data:") -> {
                dataLines.add(line.removePrefix("data:").trimStart())
            }
        }
    }
}

/**
 * Process-wide deduplicating coordinator shared by [com.thermiq.android.ui.ThermIqViewModel]
 * (foreground prediction fits) and [CookAlertService] (background SSE stream).
 */
object CookAlertCoordinator {
    private val lock = Any()
    private val tracker = CookAlertTracker()
    private val _events = MutableSharedFlow<CookAlertEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<CookAlertEvent> = _events.asSharedFlow()

    fun reset() {
        synchronized(lock) { tracker.reset() }
    }

    fun evaluatePredictions(
        predictions: Iterable<ProbePrediction>,
        nowMs: Long,
        unit: TemperatureUnit,
    ): List<CookAlertEvent> {
        val fired = synchronized(lock) {
            evaluateCookAlerts(predictions, tracker, nowMs, unit)
        }
        fired.forEach { _events.tryEmit(it) }
        return fired
    }

    fun handleSseStatus(
        status: SseStatusPayload,
        nowMs: Long,
        unit: TemperatureUnit,
    ): List<CookAlertEvent> {
        val fired = synchronized(lock) {
            evaluateSseStatus(status, tracker, nowMs, unit)
        }
        fired.forEach { _events.tryEmit(it) }
        return fired
    }

    fun handleSseAlert(
        payload: SseAlertPayload,
        nowMs: Long,
    ): CookAlertEvent? {
        val event = synchronized(lock) {
            acceptSseAlert(payload, tracker, nowMs)
        }
        if (event != null) {
            _events.tryEmit(event)
        }
        return event
    }
}
