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
AlertKind = Literal[
    "heads_up",
    "target_reached",
    "probe_offline",
    "probe_overheat",
    "ambient_low",
    "ambient_high",
    "milestone_reached",
]

HEADS_UP_LEAD_SEC = 120.0
OFFLINE_ALERT_DELAY_SEC = 60.0
STALE_READING_LIMIT_SEC = 60.0
SOC_STALE_LIMIT_SEC = 90.0
SOC_OVERHEAT_WARN_C = 85.0
SOC_OVERHEAT_CRIT_C = 95.0
SOC_OVERHEAT_RESET_C = 80.0
AMBIENT_LOW_HOLD_SEC = 75.0
AMBIENT_HIGH_HOLD_SEC = 30.0
AMBIENT_PREHEAT_GRACE_SEC = 180.0
AMBIENT_HYSTERESIS_C = 3.0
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
    overheat_level: dict[str, int] = field(default_factory=dict)
    ambient_low_since: dict[str, datetime] = field(default_factory=dict)
    ambient_high_since: dict[str, datetime] = field(default_factory=dict)
    ambient_entered_band: set[str] = field(default_factory=set)
    ambient_alert_active: dict[str, str | None] = field(default_factory=dict)
    session_initial_core: dict[str, float] = field(default_factory=dict)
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


def _fresh_channel_reading(
    snapshot: TelemetrySnapshot,
    probe_id: str,
    sensor_type: str,
    now: datetime,
    *,
    max_age_sec: float = STALE_READING_LIMIT_SEC,
) -> tuple[SensorReading | None, float | None, bool]:
    """Return (reading, valid_temp_c, is_stale) for the requested sensor channel."""
    reading = next(
        (r for r in snapshot.readings if r.probe_id == probe_id and r.sensor_type == sensor_type),
        None,
    )
    if reading is None:
        return None, None, True
    age_sec = (now - reading.measured_at.astimezone(UTC)).total_seconds()
    is_valid = (
        reading.quality == "valid"
        and reading.temperature_c is not None
        and math.isfinite(reading.temperature_c)
        and age_sec <= max_age_sec
    )
    if not is_valid:
        return reading, None, True
    return reading, float(reading.temperature_c), False


def _fresh_core_reading(
    snapshot: TelemetrySnapshot,
    probe_id: str,
    now: datetime,
) -> tuple[SensorReading | None, float | None, bool]:
    return _fresh_channel_reading(snapshot, probe_id, "food_core", now)


def _compute_progress_pct(
    initial_core_c: float | None,
    core_c: float | None,
    target_c: float | None,
    reached: bool,
) -> int | None:
    if target_c is None:
        return None
    if reached:
        return 100
    if core_c is None:
        return None
    base = min(initial_core_c if initial_core_c is not None else core_c, target_c - 15.0)
    span = max(1.0, target_c - base)
    frac = max(0.0, min(0.99, (core_c - base) / span))
    return int(round(frac * 100.0))


def evaluate_cook_alert_frame(
    snapshot: TelemetrySnapshot,
    now: datetime,
    unit: Unit,
    tracker: AlertTracker,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    """Evaluate active probes and return `(status_payload, alert_events)`."""
    now_utc = now.astimezone(UTC)
    now_epoch = now_utc.timestamp()
    is_first_pass = not tracker.initialized
    tracker.initialized = True

    active_probes_status: list[dict[str, Any]] = []
    events: list[dict[str, Any]] = []
    seen_probe_ids: set[str] = set()
    seen_session_keys: set[str] = set()

    for probe in snapshot.probes:
        # F2: Handle SoC overheat protection runs on ALL probes (even when not On heat).
        _soc_reading, soc_c, _soc_stale = _fresh_channel_reading(
            snapshot, probe.id, "device_diagnostic", now_utc, max_age_sec=SOC_STALE_LIMIT_SEC
        )
        if soc_c is not None:
            prev_level = tracker.overheat_level.get(probe.id, 0)
            if soc_c >= SOC_OVERHEAT_CRIT_C and prev_level < 2:
                tracker.overheat_level[probe.id] = 2
                events.append({
                    "id": f"probe_overheat:crit:{probe.id}:{int(now_epoch // 60)}",
                    "kind": "probe_overheat",
                    "probe_id": probe.id,
                    "probe_name": probe.name,
                    "title": f"{probe.name} CRITICAL handle overheat ({_format_temp(soc_c, unit)})",
                    "body": f"Move {probe.name} handle away from direct flame immediately (electronics limit {_format_temp(100.0, unit)}).",
                    "core_temp_c": None,
                    "target_temp_c": None,
                    "started_at": _iso_utc(probe.prediction_started_at) if probe.prediction_started_at else None,
                    "triggered_at": _iso_utc(now_utc),
                })
            elif soc_c >= SOC_OVERHEAT_WARN_C and prev_level < 1:
                tracker.overheat_level[probe.id] = 1
                events.append({
                    "id": f"probe_overheat:warn:{probe.id}:{int(now_epoch // 60)}",
                    "kind": "probe_overheat",
                    "probe_id": probe.id,
                    "probe_name": probe.name,
                    "title": f"{probe.name} handle hot ({_format_temp(soc_c, unit)})",
                    "body": f"{probe.name} internal handle electronics reached {_format_temp(soc_c, unit)} (max {_format_temp(100.0, unit)}).",
                    "core_temp_c": None,
                    "target_temp_c": None,
                    "started_at": _iso_utc(probe.prediction_started_at) if probe.prediction_started_at else None,
                    "triggered_at": _iso_utc(now_utc),
                })
            elif soc_c < SOC_OVERHEAT_RESET_C and prev_level > 0:
                tracker.overheat_level[probe.id] = 0

        if probe.prediction_started_at is None:
            tracker.unavailable_since.pop(probe.id, None)
            tracker.ambient_low_since.pop(probe.id, None)
            tracker.ambient_high_since.pop(probe.id, None)
            tracker.ambient_alert_active.pop(probe.id, None)
            continue

        seen_probe_ids.add(probe.id)
        started_utc = probe.prediction_started_at.astimezone(UTC)
        started_iso = _iso_utc(started_utc)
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
        _amb_reading, amb_c, _amb_stale = _fresh_channel_reading(snapshot, probe.id, "ambient", now_utc)
        reached = bool(core_c is not None and target_c is not None and core_c >= target_c)

        if core_c is not None:
            tracker.session_initial_core.setdefault(session_key, core_c)

        # Record core sample for heads-up slope & ETA estimation before building status payload.
        if not is_stale and core_c is not None:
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
        else:
            history = tracker.core_samples.get(session_key, [])

        eta_sec: float | None = None
        if reached:
            eta_sec = 0.0
        elif not is_resting and not is_stale and core_c is not None and target_c is not None:
            eta_sec = _estimate_remaining_sec(history, core_c, target_c)

        progress_pct = _compute_progress_pct(
            tracker.session_initial_core.get(session_key),
            core_c,
            target_c,
            reached,
        )

        active_probes_status.append({
            "probe_id": probe.id,
            "name": probe.name,
            "food_type": probe.food_type,
            "core_temp_c": round(core_c, 2) if core_c is not None else None,
            "ambient_temp_c": round(amb_c, 2) if amb_c is not None else None,
            "soc_temp_c": round(soc_c, 2) if soc_c is not None else None,
            "target_temp_c": round(target_c, 2) if target_c is not None else None,
            "eta_seconds": round(eta_sec) if eta_sec is not None else None,
            "progress_pct": progress_pct,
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

        cook_elapsed_sec = max(0.0, (now_utc - started_utc).total_seconds())
        cook_elapsed_min = cook_elapsed_sec / 60.0

        # F3: Cooker / smoker ambient guardrails (suppressed while resting)
        if not is_resting and amb_c is not None and (probe.min_ambient_c is not None or probe.max_ambient_c is not None):
            guard_key = f"{probe.id}:{started_iso}"
            in_low = probe.min_ambient_c is None or amb_c >= probe.min_ambient_c
            in_high = probe.max_ambient_c is None or amb_c <= probe.max_ambient_c
            if in_low and in_high:
                tracker.ambient_entered_band.add(guard_key)

            allow_low = guard_key in tracker.ambient_entered_band or cook_elapsed_sec >= AMBIENT_PREHEAT_GRACE_SEC
            if probe.min_ambient_c is not None and allow_low:
                if amb_c < probe.min_ambient_c:
                    since_low = tracker.ambient_low_since.setdefault(probe.id, now_utc)
                    if (now_utc - since_low).total_seconds() >= AMBIENT_LOW_HOLD_SEC and tracker.ambient_alert_active.get(probe.id) != "low":
                        tracker.ambient_alert_active[probe.id] = "low"
                        if not is_first_pass:
                            events.append({
                                "id": f"ambient_low:{probe.id}:{started_iso}:{int(now_epoch // 60)}",
                                "kind": "ambient_low",
                                "probe_id": probe.id,
                                "probe_name": probe.name,
                                "title": f"{probe.name} cooker low ({_format_temp(amb_c, unit)})",
                                "body": f"Cooker ambient stayed below {_format_temp(probe.min_ambient_c, unit)} for over 1 min.",
                                "core_temp_c": round(core_c, 2),
                                "target_temp_c": round(target_c, 2) if target_c is not None else None,
                                "started_at": started_iso,
                                "triggered_at": _iso_utc(now_utc),
                            })
                elif amb_c >= probe.min_ambient_c + AMBIENT_HYSTERESIS_C:
                    tracker.ambient_low_since.pop(probe.id, None)
                    if tracker.ambient_alert_active.get(probe.id) == "low":
                        tracker.ambient_alert_active[probe.id] = None

            if probe.max_ambient_c is not None:
                if amb_c > probe.max_ambient_c:
                    since_high = tracker.ambient_high_since.setdefault(probe.id, now_utc)
                    if (now_utc - since_high).total_seconds() >= AMBIENT_HIGH_HOLD_SEC and tracker.ambient_alert_active.get(probe.id) != "high":
                        tracker.ambient_alert_active[probe.id] = "high"
                        if not is_first_pass:
                            events.append({
                                "id": f"ambient_high:{probe.id}:{started_iso}:{int(now_epoch // 60)}",
                                "kind": "ambient_high",
                                "probe_id": probe.id,
                                "probe_name": probe.name,
                                "title": f"{probe.name} flare-up / high heat ({_format_temp(amb_c, unit)})",
                                "body": f"Cooker ambient exceeded {_format_temp(probe.max_ambient_c, unit)} ({_format_temp(amb_c, unit)}).",
                                "core_temp_c": round(core_c, 2),
                                "target_temp_c": round(target_c, 2) if target_c is not None else None,
                                "started_at": started_iso,
                                "triggered_at": _iso_utc(now_utc),
                            })
                elif amb_c <= probe.max_ambient_c - AMBIENT_HYSTERESIS_C:
                    tracker.ambient_high_since.pop(probe.id, None)
                    if tracker.ambient_alert_active.get(probe.id) == "high":
                        tracker.ambient_alert_active[probe.id] = None
        elif is_resting:
            tracker.ambient_low_since.pop(probe.id, None)
            tracker.ambient_high_since.pop(probe.id, None)
            tracker.ambient_alert_active.pop(probe.id, None)

        # F10: Custom temp & timer milestones (suppressed while resting)
        if not is_resting and probe.milestones:
            for ms in probe.milestones:
                if ms.kind == "temp_c" and core_c >= ms.value:
                    m_key = f"milestone:{probe.id}:{started_iso}:{ms.id}"
                    if is_first_pass:
                        tracker.fired_keys.add(m_key)
                    elif m_key not in tracker.fired_keys:
                        tracker.fired_keys.add(m_key)
                        events.append({
                            "id": m_key,
                            "kind": "milestone_reached",
                            "probe_id": probe.id,
                            "probe_name": probe.name,
                            "title": f"{probe.name} · {ms.label}",
                            "body": f"Reached {_format_temp(ms.value, unit)} ({_format_temp(core_c, unit)}).",
                            "core_temp_c": round(core_c, 2),
                            "target_temp_c": round(target_c, 2) if target_c is not None else None,
                            "started_at": started_iso,
                            "triggered_at": _iso_utc(now_utc),
                        })
                elif ms.kind == "elapsed_minutes" and cook_elapsed_min >= ms.value:
                    m_key = f"milestone:{probe.id}:{started_iso}:{ms.id}"
                    if is_first_pass:
                        tracker.fired_keys.add(m_key)
                    elif m_key not in tracker.fired_keys:
                        tracker.fired_keys.add(m_key)
                        events.append({
                            "id": m_key,
                            "kind": "milestone_reached",
                            "probe_id": probe.id,
                            "probe_name": probe.name,
                            "title": f"{probe.name} · {ms.label}",
                            "body": f"{int(round(ms.value))} min cook timer reached.",
                            "core_temp_c": round(core_c, 2),
                            "target_temp_c": round(target_c, 2) if target_c is not None else None,
                            "started_at": started_iso,
                            "triggered_at": _iso_utc(now_utc),
                        })
                elif ms.kind == "repeat_minutes" and ms.value >= 1.0:
                    step = int(cook_elapsed_min // ms.value)
                    if step >= 1:
                        if is_first_pass:
                            for s in range(1, step + 1):
                                tracker.fired_keys.add(f"milestone:{probe.id}:{started_iso}:{ms.id}:{s}")
                        else:
                            m_key = f"milestone:{probe.id}:{started_iso}:{ms.id}:{step}"
                            if m_key not in tracker.fired_keys:
                                tracker.fired_keys.add(m_key)
                                events.append({
                                    "id": m_key,
                                    "kind": "milestone_reached",
                                    "probe_id": probe.id,
                                    "probe_name": probe.name,
                                    "title": f"{probe.name} · {ms.label}",
                                    "body": f"Every {int(round(ms.value))}m reminder ({int(round(cook_elapsed_min))}m elapsed).",
                                    "core_temp_c": round(core_c, 2),
                                    "target_temp_c": round(target_c, 2) if target_c is not None else None,
                                    "started_at": started_iso,
                                    "triggered_at": _iso_utc(now_utc),
                                })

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
            remaining_sec = eta_sec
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
            tracker.session_initial_core.pop(key, None)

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
