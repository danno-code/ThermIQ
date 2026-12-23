package com.thermiq.android.model

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

enum class TemperatureUnit(val symbol: String) {
    F("°F"),
    C("°C"),
}

@Serializable
data class AccessResponse(
    val read_only: Boolean,
)

@Serializable
data class CookMilestoneDto(
    val id: String,
    val label: String,
    val kind: String,
    val value: Double,
)

@Serializable
data class ProbeInfo(
    val id: String,
    val name: String,
    val food_type: String? = null,
    val target_temp_c: Double? = null,
    val target_ambient_c: Double? = null,
    val known_thickness_mm: Double? = null,
    val prediction_started_at: String? = null,
    val resting_started_at: String? = null,
    val min_ambient_c: Double? = null,
    val max_ambient_c: Double? = null,
    val milestones: List<CookMilestoneDto> = emptyList(),
)

@Serializable
data class SensorReading(
    val probe_id: String,
    val sensor_id: String,
    val sensor_type: String,
    val sensor_index: Int? = null,
    val temperature_c: Double? = null,
    val battery_percent: Double? = null,
    val measured_at: String,
    val quality: String,
)

@Serializable
data class TelemetrySnapshot(
    val source: String,
    val device_id: String,
    val observed_at: String,
    val probes: List<ProbeInfo> = emptyList(),
    val readings: List<SensorReading> = emptyList(),
    val active_relay_role: String? = null,
) {
    val isSimulated: Boolean
        get() = source == "simulator"

    val isTravelRelay: Boolean
        get() = source == "ble" && active_relay_role == "travel"

    val sourceLabel: String
        get() = when {
            source == "simulator" -> "Simulator"
            device_id == "direct-ble" -> "Direct Bluetooth"
            active_relay_role == "travel" -> "Bluetooth relay · Travel"
            else -> "Bluetooth relay"
        }
}

@Serializable
data class PublicActiveCook(
    val name: String,
    val started_at: String,
    val capture_mode: String,
    val layout_since: String? = null,
)

@Serializable
data class CookSessionDto(
    val id: String,
    val name: String,
    val started_at: String,
    val ended_at: String? = null,
    val capture_mode: String = "simulator",
) {
    val isActive: Boolean
        get() = ended_at == null
}

@Serializable
data class StartSessionRequest(
    val name: String,
)

@Serializable
data class ProbePredictionStartRequest(
    val probe_ids: List<String>,
)

@Serializable
data class ProbePredictionUpdateRequest(
    val food_type: String? = null,
    val target_temp_c: Double? = null,
    val target_ambient_c: Double? = null,
    val start_now: Boolean = false,
)

/**
 * Explicit partial JSON patch builder matching FastAPI's `model_fields_set` semantics:
 * omitted keys preserve existing server values; keys explicitly set to `null` clear them.
 */
data class ProbePredictionPatch(
    val setFoodType: Boolean = false,
    val foodType: String? = null,
    val setTargetTempC: Boolean = false,
    val targetTempC: Double? = null,
    val setTargetAmbientC: Boolean = false,
    val targetAmbientC: Double? = null,
    val startNow: Boolean = false,
    val clearStartedAt: Boolean = false,
    val restNow: Boolean = false,
    val clearRestingStartedAt: Boolean = false,
    val setMinAmbientC: Boolean = false,
    val minAmbientC: Double? = null,
    val setMaxAmbientC: Boolean = false,
    val maxAmbientC: Double? = null,
    val setMilestones: Boolean = false,
    val milestones: List<CookMilestoneDto> = emptyList(),
) {
    fun toJsonString(): String = buildJsonObject {
        if (setFoodType) {
            put("food_type", foodType?.let(::JsonPrimitive) ?: JsonNull)
        }
        if (setTargetTempC) {
            put("target_temp_c", targetTempC?.let(::JsonPrimitive) ?: JsonNull)
        }
        if (setTargetAmbientC) {
            put("target_ambient_c", targetAmbientC?.let(::JsonPrimitive) ?: JsonNull)
        }
        if (setMinAmbientC) {
            put("min_ambient_c", minAmbientC?.let(::JsonPrimitive) ?: JsonNull)
        }
        if (setMaxAmbientC) {
            put("max_ambient_c", maxAmbientC?.let(::JsonPrimitive) ?: JsonNull)
        }
        if (setMilestones) {
            put("milestones", Json.parseToJsonElement(Json.encodeToString(milestones)))
        }
        if (startNow) {
            put("start_now", JsonPrimitive(true))
        } else if (clearStartedAt) {
            put("started_at", JsonNull)
        }
        if (restNow) {
            put("rest_now", JsonPrimitive(true))
        } else if (clearRestingStartedAt) {
            put("resting_started_at", JsonNull)
        }
    }.toString()
}

@Serializable
data class ProbePredictionStateDto(
    val probe_id: String,
    val food_type: String? = null,
    val target_temp_c: Double? = null,
    val target_ambient_c: Double? = null,
    val known_thickness_mm: Double? = null,
    val started_at: String? = null,
    val resting_started_at: String? = null,
    val min_ambient_c: Double? = null,
    val max_ambient_c: Double? = null,
    val milestones: List<CookMilestoneDto> = emptyList(),
)

@Serializable
data class ProbePreferenceDto(
    val probe_id: String,
    val name: String,
    val sort_order: Int,
)

data class BatteryStatus(
    val percent: Int?,
    val text: String,
    val label: String,
    val low: Boolean,
    val stale: Boolean,
)

data class FoodProfileOption(
    val id: String,
    val label: String,
    val defaultTargetC: Double?,
)

val FOOD_PROFILE_OPTIONS: List<FoodProfileOption> = listOf(
    FoodProfileOption("general", "General (Auto)", null),
    FoodProfileOption("salmon", "Salmon", 51.67),
    FoodProfileOption("white_fish", "White Fish (Cod / Halibut)", 57.22),
    FoodProfileOption("chicken_breast", "Chicken Breast / Thigh", 73.89),
    FoodProfileOption("whole_poultry", "Whole Chicken / Turkey", 73.89),
    FoodProfileOption("steak", "Beef Steak", 54.44),
    FoodProfileOption("beef_roast", "Beef Roast", 57.22),
    FoodProfileOption("brisket", "Beef Brisket", 95.0),
    FoodProfileOption("pork_chop_loin", "Pork Chop / Tenderloin", 62.78),
    FoodProfileOption("pork_shoulder", "Pork Shoulder", 95.0),
    FoodProfileOption("sausage", "Sausage / Bratwurst", 71.11),
    FoodProfileOption("russet_potato", "Potato (Russet)", 96.11),
)

fun foodProfileLabel(foodType: String?): String {
    if (foodType.isNullOrBlank()) return "General (Auto)"
    return FOOD_PROFILE_OPTIONS.firstOrNull { it.id == foodType }?.label ?: foodType
}

fun celsiusToDisplayValue(celsius: Double, unit: TemperatureUnit): Double =
    when (unit) {
        TemperatureUnit.C -> celsius
        TemperatureUnit.F -> celsius * 9.0 / 5.0 + 32.0
    }

fun displayValueToCelsius(displayValue: Double, unit: TemperatureUnit): Double =
    when (unit) {
        TemperatureUnit.C -> displayValue
        TemperatureUnit.F -> (displayValue - 32.0) * 5.0 / 9.0
    }

/**
 * Formats a telemetry reading while preserving missing/invalid states as "Unavailable".
 * Never coerces null or non-valid readings to 0.0.
 */
fun formatTemperature(
    celsius: Double?,
    quality: String?,
    unit: TemperatureUnit,
): String {
    if (quality != "valid" || celsius == null || !celsius.isFinite()) {
        return "Unavailable"
    }
    val value = celsiusToDisplayValue(celsius, unit)
    return String.format(Locale.US, "%.1f%s", value, unit.symbol)
}

fun formatTargetTemperature(
    celsius: Double?,
    unit: TemperatureUnit,
): String {
    if (celsius == null || !celsius.isFinite()) return "Not set"
    val value = celsiusToDisplayValue(celsius, unit)
    return String.format(Locale.US, "%.1f%s", value, unit.symbol)
}

fun formatCookerTemperature(
    celsius: Double?,
    unit: TemperatureUnit,
): String {
    if (celsius == null || !celsius.isFinite()) return "Auto"
    val value = celsiusToDisplayValue(celsius, unit)
    return String.format(Locale.US, "%.1f%s", value, unit.symbol)
}

fun hasStartedOnHeat(probe: ProbeInfo): Boolean {
    val raw = probe.prediction_started_at ?: return false
    return parseUtcInstant(raw) != null
}

fun isProbeResting(probe: ProbeInfo): Boolean {
    if (!hasStartedOnHeat(probe)) return false
    val raw = probe.resting_started_at ?: return false
    return parseUtcInstant(raw) != null
}

fun batteryStatus(reading: SensorReading?): BatteryStatus? {
    if (reading == null) return null
    val percentValue = reading.battery_percent
    if (reading.quality != "valid" || percentValue == null || !percentValue.isFinite()) {
        return BatteryStatus(
            percent = null,
            text = "--%",
            label = "Battery unavailable",
            low = false,
            stale = true,
        )
    }
    val percent = percentValue.roundToInt().coerceIn(0, 100)
    val low = percent <= 15
    return BatteryStatus(
        percent = percent,
        text = "$percent%",
        label = if (low) "Battery low: $percent%" else "Battery $percent%",
        low = low,
        stale = false,
    )
}

fun parseUtcInstant(isoTimestamp: String): Instant? =
    try {
        Instant.parse(isoTimestamp)
    } catch (_: Exception) {
        null
    }

fun formatLocalTime(isoTimestamp: String): String {
    val instant = parseUtcInstant(isoTimestamp) ?: return isoTimestamp
    return LOCAL_TIME_FORMATTER.format(instant.atZone(ZoneId.systemDefault()))
}

fun formatLocalHourMinute(isoTimestamp: String): String {
    val instant = parseUtcInstant(isoTimestamp) ?: return isoTimestamp
    return LOCAL_HOUR_MINUTE_FORMATTER.format(instant.atZone(ZoneId.systemDefault()))
}

fun formatLocalDateTime(isoTimestamp: String): String {
    val instant = parseUtcInstant(isoTimestamp) ?: return isoTimestamp
    return LOCAL_DATE_TIME_FORMATTER.format(instant.atZone(ZoneId.systemDefault()))
}

private val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
private val LOCAL_HOUR_MINUTE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val LOCAL_DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
