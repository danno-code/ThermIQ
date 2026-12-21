"""Server-Sent Events (SSE) active-cook alert monitor for ThermIQ.

Evaluates fresh probe telemetry transitions on the server so low-power mobile clients
(such as Android with the screen turned off) can receive heads-up, target-reached, and
probe-offline push notifications without polling full telemetry payloads every 2 seconds.
"""

from __future__ import annotations

import asyncio
import json
import math
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Annotated, Any, Awaitable, Callable, Literal

from fastapi import APIRouter, Query, Request
from fastapi.responses import StreamingResponse

from providers import ProviderUnavailable
from telemetry import SensorReading, TelemetrySnapshot

Unit = Literal["F", "C"]
AlertKind = Literal["heads_up", "target_reached", "probe_offline"]

HEADS_UP_LEAD_SEC = 120.0
OFFLINE_ALERT_DELAY_SEC = 60.0
STALE_READING_LIMIT_SEC = 60.0
MIN_HEADS_UP_SPAN_SEC = 90.0
MIN_HEADS_UP_SLOPE_C_PER_MIN = 0.25
STATUS_HEARTBEAT_SEC = 12.0
IDLE_KEEPALIVE_SEC = 20.0
MAX_HISTORY_PER_SESSION = 180


def _format_temp(temp_c: float, unit: Unit) -> str:
    value = temp_c * 9.0 / 5.0 + 32.0 if unit == "F" else temp_c
    return f"{value:.1f}°{unit}"


def _target_key(target_temp_c: float | None) -> str:
    return "na" if target_temp_c is None else f"{target_temp_c:.2f}"


def _format_sse(event: str, payload: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(payload, separators=(',', ':'))}\n\n"


def _iso_utc(dt: datetime) -> str:
    return dt.astimezone(UTC).isoformat().replace("+00:00", "Z")


@dataclass
class AlertTracker:
    fired_keys: set[str] = field(default_factory=set)
    unavailable_since: dict[str, datetime] = field(default_factory=dict)
    core_samples: dict[str, list[tuple[float, float]]] = field(default_factory=dict)
    initialized: bool = False


def _estimate_remaining_sec(
    samples: list[tuple[float, float]],
    current_core_c: float,
    target_temp_c: float,
) -> float | None:
    if len(samples) < 3:
        return None
    span_sec = samples[-1][0] - samples[0][0]
    if span_sec < MIN_HEADS_UP_SPAN_SEC:
        return None

    # Use ordinary least squares over the recent window (up to last 6 minutes).
    cutoff = samples[-1][0] - 360.0
    window = [pt for pt in samples if pt[0] >= cutoff]
    if len(window) < 3 or (window[-1][0] - window[0][0]) < MIN_HEADS_UP_SPAN_SEC:
        window = samples

    t0 = window[0][0]
    xs = [(pt[0] - t0) / 60.0 for pt in window]
    ys = [pt[1] for pt in window]
    n = len(window)
    mean_x = sum(xs) / n
    mean_y = sum(ys) / n
    denom = sum((x - mean_x) ** 2 for x in xs)
    if denom <= 1e-6:
        return None
    slope_c_per_min = sum((x - mean_x) * (y - mean_y) for x, y in zip(xs, ys)) / denom
    if not math.isfinite(slope_c_per_min) or slope_c_per_min < MIN_HEADS_UP_SLOPE_C_PER_MIN:
        return None

    remaining_c = target_temp_c - current_core_c
    if remaining_c <= 0:
        return 0.0
    return (remaining_c / slope_c_per_min) * 60.0


def _fresh_core_reading(
    snapshot: TelemetrySnapshot,
    probe_id: str,
    now: datetime,
) -> tuple[SensorReading | None, float | None, bool]:
    """Return (reading, valid_temp_c, is_stale) for the probe's food_core channel."""
    reading = next(
        (r for r in snapshot.readings if r.probe_id == probe_id and r.sensor_type == "food_core"),
        None,
    )
    if reading is None:
        return None, None, True
    age_sec = (now - reading.measured_at.astimezone(UTC)).total_seconds()
    is_valid = (
        reading.quality == "valid"
        and reading.temperature_c is not None
        and math.isfinite(reading.temperature_c)
        and age_sec <= STALE_READING_LIMIT_SEC
    )
    if not is_valid:
        return reading, None, True
    return reading, float(reading.temperature_c), False


def evaluate_cook_alert_frame(
    snapshot: TelemetrySnapshot,
    now: datetime,
    unit: Unit,
    tracker: AlertTracker,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    """Evaluate active On-heat probes and return `(status_payload, alert_events)`."""
    now_utc = now.astimezone(UTC)
    now_epoch = now_utc.timestamp()
    is_first_pass = not tracker.initialized
    tracker.initialized = True

    active_probes_status: list[dict[str, Any]] = []
    events: list[dict[str, Any]] = []
    seen_probe_ids: set[str] = set()
    seen_session_keys: set[str] = set()

    for probe in snapshot.probes:
        if probe.prediction_started_at is None:
            tracker.unavailable_since.pop(probe.id, None)
            continue

        seen_probe_ids.add(probe.id)
        started_iso = _iso_utc(probe.prediction_started_at)
        is_resting = probe.resting_started_at is not None
        phase = "resting" if is_resting else "on_heat"
        resting_iso = _iso_utc(probe.resting_started_at) if probe.resting_started_at is not None else None
        target_c = (
            float(probe.target_temp_c)
            if probe.target_temp_c is not None and math.isfinite(probe.target_temp_c)
            else None
        )
        session_key = f"{probe.id}:{started_iso}:{_target_key(target_c)}"
        seen_session_keys.add(session_key)

        reading, core_c, is_stale = _fresh_core_reading(snapshot, probe.id, now_utc)
        reached = bool(core_c is not None and target_c is not None and core_c >= target_c)

        active_probes_status.append({
            "probe_id": probe.id,
            "name": probe.name,
            "food_type": probe.food_type,
            "core_temp_c": round(core_c, 2) if core_c is not None else None,
            "target_temp_c": round(target_c, 2) if target_c is not None else None,
            "started_at": started_iso,
            "phase": phase,
            "resting_started_at": resting_iso,
            "reached": reached,
            "stale": is_stale,
        })

        # 1. Offline / stale check on an active On-heat probe (suppressed while resting)
        if is_stale or core_c is None:
            if is_resting:
                tracker.unavailable_since.pop(probe.id, None)
                continue
            since = tracker.unavailable_since.setdefault(probe.id, now_utc)
            offline_key = f"probe_offline:{probe.id}:{_iso_utc(since)}"
            if (now_utc - since).total_seconds() >= OFFLINE_ALERT_DELAY_SEC and offline_key not in tracker.fired_keys:
                tracker.fired_keys.add(offline_key)
                events.append({
                    "id": offline_key,
                    "kind": "probe_offline",
                    "probe_id": probe.id,
                    "probe_name": probe.name,
                    "title": f"{probe.name} offline",
                    "body": f"{probe.name} has not reported valid readings for over 1 minute during an active cook.",
                    "core_temp_c": None,
                    "target_temp_c": target_c,
                    "started_at": started_iso,
                    "triggered_at": _iso_utc(now_utc),
                })
            continue

        tracker.unavailable_since.pop(probe.id, None)

        # Record core sample for heads-up slope estimation.
        sample_epoch = (
            reading.measured_at.astimezone(UTC).timestamp()
            if reading is not None
            else now_epoch
        )
        history = tracker.core_samples.setdefault(session_key, [])
        if not history or sample_epoch > history[-1][0]:
            history.append((sample_epoch, core_c))
            if len(history) > MAX_HISTORY_PER_SESSION:
                del history[: len(history) - MAX_HISTORY_PER_SESSION]

        if target_c is None:
            continue

        target_label = _format_temp(target_c, unit)

        # 2. Target reached
        reached_key = f"target_reached:{session_key}"
        heads_up_key = f"heads_up:{session_key}"
        if reached:
            if is_first_pass:
                # Seed already-reached cooks on initial connect so re-opening doesn't replay old chimes.
                tracker.fired_keys.add(reached_key)
                tracker.fired_keys.add(heads_up_key)
            elif reached_key not in tracker.fired_keys:
                tracker.fired_keys.add(reached_key)
                tracker.fired_keys.add(heads_up_key)
                events.append({
                    "id": reached_key,
                    "kind": "target_reached",
                    "probe_id": probe.id,
                    "probe_name": probe.name,
                    "title": f"{probe.name} reached {target_label}",
                    "body": f"{probe.name} reached target {target_label} ({_format_temp(core_c, unit)}).",
                    "core_temp_c": round(core_c, 2),
                    "target_temp_c": round(target_c, 2),
                    "started_at": started_iso,
                    "triggered_at": _iso_utc(now_utc),
                })
            continue

        # 3. ~2-minute heads-up estimate (suppressed while already resting off heat)
        if not is_resting and heads_up_key not in tracker.fired_keys and reached_key not in tracker.fired_keys:
            remaining_sec = _estimate_remaining_sec(history, core_c, target_c)
            if remaining_sec is not None and 0 < remaining_sec <= HEADS_UP_LEAD_SEC:
                tracker.fired_keys.add(heads_up_key)
                mins = max(1, round(remaining_sec / 60.0))
                events.append({
                    "id": heads_up_key,
                    "kind": "heads_up",
                    "probe_id": probe.id,
                    "probe_name": probe.name,
                    "title": f"{probe.name} ~{mins}m from {target_label}",
                    "body": f"{probe.name} is about {mins} min from {target_label} (currently {_format_temp(core_c, unit)}).",
                    "core_temp_c": round(core_c, 2),
                    "target_temp_c": round(target_c, 2),
                    "started_at": started_iso,
                    "triggered_at": _iso_utc(now_utc),
                })

    for tracked_id in list(tracker.unavailable_since):
        if tracked_id not in seen_probe_ids:
            tracker.unavailable_since.pop(tracked_id, None)

    for key in list(tracker.core_samples):
        if key not in seen_session_keys:
            tracker.core_samples.pop(key, None)

    status_payload: dict[str, Any] = {
        "observed_at": _iso_utc(snapshot.observed_at),
        "simulated": snapshot.source == "simulator",
        "active_cook": len(active_probes_status) > 0,
        "active_probes": active_probes_status,
    }
    return status_payload, events


def _status_signature(status_payload: dict[str, Any]) -> tuple[Any, ...]:
    return tuple(
        (
            item["probe_id"],
            item["name"],
            item["target_temp_c"],
            item["started_at"],
            item.get("phase"),
            item.get("resting_started_at"),
            item["reached"],
            item["stale"],
        )
        for item in status_payload.get("active_probes", [])
    )


def alerts_router(
    latest_snapshot: Callable[[], Awaitable[TelemetrySnapshot]],
    *,
    poll_seconds: float = 2.0,
    status_heartbeat_seconds: float = STATUS_HEARTBEAT_SEC,
    idle_keepalive_seconds: float = IDLE_KEEPALIVE_SEC,
) -> APIRouter:
    router = APIRouter()

    @router.get("/api/v1/alerts/stream")
    async def stream_alerts(
        request: Request,
        unit: Annotated[Unit, Query()] = "F",
        max_events: Annotated[int | None, Query(ge=1, le=100)] = None,
    ) -> StreamingResponse:
        async def event_generator():
            tracker = AlertTracker()
            last_signature: tuple[Any, ...] | None = None
            last_status_mono = 0.0
            last_keepalive_mono = 0.0
            emitted = 0
            loop = asyncio.get_running_loop()

            while True:
                if await request.is_disconnected():
                    break
                now_utc = datetime.now(UTC)
                now_mono = loop.time()

                try:
                    snapshot = await latest_snapshot()
                except ProviderUnavailable:
                    if (now_mono - last_keepalive_mono) >= idle_keepalive_seconds:
                        last_keepalive_mono = now_mono
                        yield ": keepalive\n\n"
                    await asyncio.sleep(poll_seconds)
                    continue

                status_payload, events = evaluate_cook_alert_frame(snapshot, now_utc, unit, tracker)
                sig = _status_signature(status_payload)
                should_emit_status = (
                    last_signature is None
                    or sig != last_signature
                    or (status_payload["active_cook"] and (now_mono - last_status_mono) >= status_heartbeat_seconds)
                )

                if should_emit_status:
                    last_signature = sig
                    last_status_mono = now_mono
                    last_keepalive_mono = now_mono
                    yield _format_sse("status", status_payload)
                    emitted += 1
                    if max_events is not None and emitted >= max_events:
                        break

                for evt in events:
                    last_keepalive_mono = now_mono
                    yield _format_sse("alert", evt)
                    emitted += 1
                    if max_events is not None and emitted >= max_events:
                        return

                if not should_emit_status and not events and (now_mono - last_keepalive_mono) >= idle_keepalive_seconds:
                    last_keepalive_mono = now_mono
                    yield ": keepalive\n\n"

                await asyncio.sleep(poll_seconds)

        return StreamingResponse(
            event_generator(),
            media_type="text/event-stream",
            headers={
                "Cache-Control": "no-cache, no-store",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )

    return router
