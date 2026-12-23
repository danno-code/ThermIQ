from datetime import datetime
from typing import Annotated, Literal

from pydantic import AwareDatetime, BaseModel, Field, FiniteFloat, StringConstraints, model_validator

Source = Literal["simulator", "ble"]
SensorType = Literal["food_core", "internal_shaft", "ambient", "battery", "device_diagnostic", "unknown"]


class CookMilestone(BaseModel):
    id: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=40)]
    label: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=80)]
    kind: Literal["temp_c", "elapsed_minutes", "repeat_minutes"]
    value: FiniteFloat = Field(gt=-50, le=1440)

    @model_validator(mode="after")
    def validate_value(self):
        if self.kind == "temp_c":
            if not -50 <= self.value <= 500:
                raise ValueError("Temperature milestone must be between -50°C and 500°C")
        elif not 1 <= self.value <= 1440:
            raise ValueError("Time milestone must be between 1 and 1440 minutes")
        return self


class Probe(BaseModel):
    id: str
    name: str
    food_type: str | None = None
    target_temp_c: FiniteFloat | None = None
    target_ambient_c: FiniteFloat | None = None
    known_thickness_mm: FiniteFloat | None = None
    prediction_started_at: AwareDatetime | None = None
    resting_started_at: AwareDatetime | None = None
    min_ambient_c: FiniteFloat | None = None
    max_ambient_c: FiniteFloat | None = None
    milestones: list[CookMilestone] = Field(default_factory=list)


class SensorReading(BaseModel):
    device_id: str
    probe_id: str
    sensor_id: str
    sensor_type: SensorType
    sensor_index: int | None = None
    temperature_c: FiniteFloat | None = None
    battery_percent: FiniteFloat | None = None
    measured_at: AwareDatetime
    received_at: AwareDatetime
    source: Source
    quality: Literal["valid", "missing", "invalid", "stale", "unsupported"]
    simulated: bool


class TelemetrySnapshot(BaseModel):
    source: Source
    device_id: str
    observed_at: AwareDatetime
    probes: list[Probe]
    readings: list[SensorReading]
    active_relay_role: Literal["home", "travel"] | None = None
