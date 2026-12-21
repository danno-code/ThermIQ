"""Automatic per-probe cook lifecycle state machine for ThermIQ.

Detects and persists three real-world transitions on the server (so Web, Android, and
background SSE push alerts all stay in sync even when no dashboard tab is open):
1. Off heat -> Resting: ambient drops sharply from a hot cooker (debounced 25s).
2. Resting -> On heat (resume): probe returns to a hot cooker (debounced 20s).
3. Probe removed -> Cook ended: steep extraction cliff, post-cook room-air equilibration,
   or orphaned bare-probe room-air session (clears both `started_at` and `resting_started_at`,
   and finishes an active `CookSession` if it had active On-heat probes and none remain).
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any, Callable

from probes import ProbePredictionUpdate, ProbeStore
from sessions import CookSession, SessionStore
from telemetry import SensorReading, TelemetrySnapshot

STALE_READING_LIMIT_SEC = 60.0
HISTORY_RETENTION_SEC = 300.0
MAX_HISTORY_SEED_SEC = 14400

REST_DEBOUNCE_SEC = 25.0
RESUME_DEBOUNCE_SEC = 20.0
REMOVE_COOL_DEBOUNCE_SEC = 25.0
REMOVE_WARM_DEBOUNCE_SEC = 55.0
ORPHAN_ROOM_MIN_ELAPSED_SEC = 1800.0
ORPHAN_ROOM_DEBOUNCE_SEC = 60.0


def _iso_utc(dt: datetime) -> str:
    return dt.astimezone(UTC).isoformat()


def _slope_c_per_min(hist: list[tuple[float, float]], window_sec: float = 60.0) -> float:
    if len(hist) < 3:
        return 0.0
    t_end = hist[-1][0]
    sub = [pt for pt in hist if pt[0] >= t_end - window_sec]
    if len(sub) < 3 or (sub[-1][0] - sub[0][0]) < 15.0:
        return 0.0
    t0 = sub[0][0]
    xs = [(pt[0] - t0) / 60.0 for pt in sub]
    ys = [pt[1] for pt in sub]
    n = len(sub)
    mean_x = sum(xs) / n
    mean_y = sum(ys) / n
    denom = sum((x - mean_x) ** 2 for x in xs)
    if denom <= 1e-6:
        return 0.0
    return sum((x - mean_x) * (y - mean_y) for x, y in zip(xs, ys)) / denom


def _fresh_reading_value(
    reading: SensorReading | None,
    now_utc: datetime,
) -> tuple[float | None, float | None]:
    """Return `(temperature_c, measured_epoch_sec)` if valid and fresh, else `(None, None)`."""
    if reading is None:
        return None, None
    measured_utc = reading.measured_at.astimezone(UTC)
    if (now_utc - measured_utc).total_seconds() > STALE_READING_LIMIT_SEC:
        return None, None
    if reading.quality != "valid" or reading.temperature_c is None or not math.isfinite(reading.temperature_c):
        return None, None
    return float(reading.temperature_c), measured_utc.timestamp()


@dataclass
class _ProbeTrack:
    init_cores: list[float] = field(default_factory=list)
    max_core: float = float("-inf")
    max_amb: float = float("-inf")
    min_rest_amb: float = float("inf")
    saw_removal_cliff: bool = False
    core_hist: list[tuple[float, float]] = field(default_factory=list)
    amb_hist: list[tuple[float, float]] = field(default_factory=list)
    pull_since: datetime | None = None
    resume_since: datetime | None = None
    remove_since: datetime | None = None
    orphan_room_since: datetime | None = None
    seeded: bool = False

    def record_core(self, ts_sec: float, temp_c: float) -> None:
        if self.core_hist and ts_sec <= self.core_hist[-1][0]:
            return
        if len(self.init_cores) < 8:
            self.init_cores.append(temp_c)
        if self.core_hist and self.max_core >= 42.0:
            dt_min = (ts_sec - self.core_hist[-1][0]) / 60.0
            if 0.0 < dt_min <= 2.5 and (temp_c - self.core_hist[-1][1]) / dt_min <= -10.0:
                self.saw_removal_cliff = True
            recent_30 = [pt for pt in self.core_hist if ts_sec - 35.0 <= pt[0] <= ts_sec - 6.0]
            if recent_30:
                dt30_min = (ts_sec - recent_30[0][0]) / 60.0
                if dt30_min > 0.0 and (temp_c - recent_30[0][1]) / dt30_min <= -10.0:
                    self.saw_removal_cliff = True
        if temp_c > self.max_core:
            self.max_core = temp_c
        self.core_hist.append((ts_sec, temp_c))
        cutoff = ts_sec - HISTORY_RETENTION_SEC
        if self.core_hist[0][0] < cutoff:
            self.core_hist = [pt for pt in self.core_hist if pt[0] >= cutoff]

    def record_ambient(self, ts_sec: float, temp_c: float, *, is_resting: bool) -> None:
        if self.amb_hist and ts_sec <= self.amb_hist[-1][0]:
            return
        if temp_c > self.max_amb:
            self.max_amb = temp_c
        if is_resting and temp_c < self.min_rest_amb:
            self.min_rest_amb = temp_c
        self.amb_hist.append((ts_sec, temp_c))
        cutoff = ts_sec - HISTORY_RETENTION_SEC
        if self.amb_hist[0][0] < cutoff:
            self.amb_hist = [pt for pt in self.amb_hist if pt[0] >= cutoff]


class CookLifecycleMonitor:
    def __init__(
        self,
        probes: ProbeStore,
        sessions: SessionStore | None = None,
        history_loader: Callable[[int], list[TelemetrySnapshot]] | None = None,
    ) -> None:
        self.probes = probes
        self.sessions = sessions
        self.history_loader = history_loader
        self._tracks: dict[tuple[str, str], _ProbeTrack] = {}
        self.session_saw_on_heat_probes: set[str] = set()

    def _seed_track(
        self,
        track: _ProbeTrack,
        probe_id: str,
        started_at: datetime,
        now_utc: datetime,
        is_resting: bool,
    ) -> None:
        track.seeded = True
        if self.history_loader is None:
            return
        elapsed_sec = max(0.0, (now_utc - started_at).total_seconds())
        window_sec = max(120, min(MAX_HISTORY_SEED_SEC, int(elapsed_sec) + 120))
        try:
            snapshots = self.history_loader(window_sec)
        except Exception:
            return
        started_epoch = started_at.timestamp()
        for snap in snapshots:
            for r in snap.readings:
                if r.probe_id != probe_id or r.quality != "valid" or r.temperature_c is None:
                    continue
                if not math.isfinite(r.temperature_c):
                    continue
                r_ts = r.measured_at.astimezone(UTC).timestamp()
                if r_ts < started_epoch:
                    continue
                if r.sensor_type == "food_core":
                    track.record_core(r_ts, float(r.temperature_c))
                elif r.sensor_type == "ambient":
                    track.record_ambient(r_ts, float(r.temperature_c), is_resting=is_resting)

    def step(
        self,
        snapshot: TelemetrySnapshot,
        now: datetime,
        active_session: CookSession | None = None,
    ) -> list[dict[str, Any]]:
        now_utc = now.astimezone(UTC)
        transitions: list[dict[str, Any]] = []
        active_keys: set[tuple[str, str]] = set()
        any_cook_ended = False

        if active_session is not None and any(p.prediction_started_at is not None for p in snapshot.probes):
            self.session_saw_on_heat_probes.add(active_session.id)

        readings_by_probe: dict[str, list[SensorReading]] = {}
        for r in snapshot.readings:
            readings_by_probe.setdefault(r.probe_id, []).append(r)

        for probe in snapshot.probes:
            if probe.prediction_started_at is None:
                continue
            started_at = probe.prediction_started_at.astimezone(UTC)
            started_iso = _iso_utc(started_at)
            key = (probe.id, started_iso)
            active_keys.add(key)
            is_resting = probe.resting_started_at is not None

            track = self._tracks.get(key)
            if track is None:
                track = _ProbeTrack()
                self._tracks[key] = track
            if not track.seeded:
                self._seed_track(track, probe.id, started_at, now_utc, is_resting=is_resting)

            p_readings = readings_by_probe.get(probe.id, [])
            core_reading = next((r for r in p_readings if r.sensor_type == "food_core"), None)
            amb_reading = next((r for r in p_readings if r.sensor_type == "ambient"), None)
            core_c, core_ts = _fresh_reading_value(core_reading, now_utc)
            amb_c, amb_ts = _fresh_reading_value(amb_reading, now_utc)

            if core_c is not None and core_ts is not None:
                track.record_core(core_ts, core_c)
            if amb_c is not None and amb_ts is not None:
                track.record_ambient(amb_ts, amb_c, is_resting=is_resting)

            if core_c is None:
                continue

            elapsed_sec = max(0.0, (now_utc - started_at).total_seconds())
            core_slope = _slope_c_per_min(track.core_hist, 60.0)
            amb_slope = _slope_c_per_min(track.amb_hist, 60.0)
            init_min = min(track.init_cores) if track.init_cores else core_c
            core_rise = track.max_core - init_min if track.max_core > float("-inf") else 0.0

            # 1. Auto probe removed -> end cook
            removal_candidate = False
            orphan_candidate = False
            if core_slope <= 0.8:
                if (
                    track.saw_removal_cliff
                    and track.max_core - core_c >= 8.0
                    and ((amb_c is not None and amb_c < 65.0) or (track.max_core - core_c >= 12.0))
                ):
                    removal_candidate = True
                elif (
                    (track.max_core >= 48.0 or is_resting)
                    and core_c < 36.0
                    and amb_c is not None
                    and amb_c < 38.0
                    and abs(core_c - amb_c) < 6.0
                    and core_slope <= 0.5
                ):
                    removal_candidate = True

            if (
                not removal_candidate
                and elapsed_sec >= ORPHAN_ROOM_MIN_ELAPSED_SEC
                and 14.0 <= core_c <= 32.0
                and amb_c is not None
                and 14.0 <= amb_c <= 34.0
                and abs(core_c - amb_c) <= 2.5
                and abs(core_slope) <= 0.4
            ):
                shaft_vals = [
                    val
                    for r in p_readings
                    if r.sensor_type == "internal_shaft"
                    for val, _ in (_fresh_reading_value(r, now_utc),)
                    if val is not None
                ]
                if all(abs(sv - amb_c) <= 2.5 for sv in shaft_vals):
                    orphan_candidate = True

            if removal_candidate:
                track.orphan_room_since = None
                if track.remove_since is None:
                    track.remove_since = now_utc
                req_sec = REMOVE_COOL_DEBOUNCE_SEC if (amb_c is not None and amb_c < 65.0) else REMOVE_WARM_DEBOUNCE_SEC
                if (now_utc - track.remove_since).total_seconds() >= req_sec:
                    self.probes.update_prediction(probe.id, ProbePredictionUpdate(started_at=None))
                    self._tracks.pop(key, None)
                    active_keys.discard(key)
                    any_cook_ended = True
                    transitions.append({
                        "probe_id": probe.id,
                        "action": "cook_ended",
                        "reason": "probe_removed",
                    })
                    continue
            elif orphan_candidate:
                track.remove_since = None
                if track.orphan_room_since is None:
                    track.orphan_room_since = now_utc
                if (now_utc - track.orphan_room_since).total_seconds() >= ORPHAN_ROOM_DEBOUNCE_SEC:
                    self.probes.update_prediction(probe.id, ProbePredictionUpdate(started_at=None))
                    self._tracks.pop(key, None)
                    active_keys.discard(key)
                    any_cook_ended = True
                    transitions.append({
                        "probe_id": probe.id,
                        "action": "cook_ended",
                        "reason": "room_air_orphan",
                    })
                    continue
            else:
                track.remove_since = None
                track.orphan_room_since = None
                if core_slope > 1.2:
                    track.saw_removal_cliff = False

            if amb_c is None:
                continue

            # 2. Auto Off-heat -> Resting
            if not is_resting:
                track.resume_since = None
                was_in_hot_cooker = (
                    elapsed_sec >= 150.0
                    and track.max_amb >= 75.0
                    and track.max_amb >= core_c + 25.0
                    and (track.max_core >= 38.0 or core_rise >= 4.0)
                )
                pulled_out = (
                    was_in_hot_cooker
                    and ((track.max_amb - amb_c >= 28.0) or (amb_c <= core_c + 10.0))
                    and amb_slope <= 2.5
                )
                if pulled_out and not removal_candidate:
                    if track.pull_since is None:
                        track.pull_since = now_utc
                    if (now_utc - track.pull_since).total_seconds() >= REST_DEBOUNCE_SEC:
                        resting_ts = track.pull_since
                        self.probes.update_prediction(
                            probe.id,
                            ProbePredictionUpdate(resting_started_at=resting_ts),
                        )
                        track.min_rest_amb = amb_c
                        track.pull_since = None
                        transitions.append({
                            "probe_id": probe.id,
                            "action": "resting",
                            "resting_started_at": resting_ts,
                        })
                else:
                    track.pull_since = None
            else:
                # 3. Auto Resume On heat when returned to a hot cooker
                track.pull_since = None
                back_in_heat = (
                    amb_c >= max(75.0, core_c + 25.0)
                    and (amb_c >= track.min_rest_amb + 20.0 or amb_slope >= 4.0)
                )
                if back_in_heat:
                    if track.resume_since is None:
                        track.resume_since = now_utc
                    if (now_utc - track.resume_since).total_seconds() >= RESUME_DEBOUNCE_SEC:
                        self.probes.update_prediction(
                            probe.id,
                            ProbePredictionUpdate(resting_started_at=None),
                        )
                        track.resume_since = None
                        track.min_rest_amb = float("inf")
                        transitions.append({
                            "probe_id": probe.id,
                            "action": "resumed_on_heat",
                        })
                else:
                    track.resume_since = None

        # Prune stale tracker entries no longer active.
        for key in list(self._tracks):
            if key not in active_keys:
                self._tracks.pop(key, None)

        # Auto-finish an active CookSession if all On-heat probes ended automatically.
        if (
            any_cook_ended
            and active_session is not None
            and active_session.id in self.session_saw_on_heat_probes
            and self.sessions is not None
            and not self.probes.has_active_cooks()
        ):
            self.sessions.finish(active_session.id)
            self.session_saw_on_heat_probes.discard(active_session.id)
            transitions.append({
                "session_id": active_session.id,
                "action": "session_finished",
            })

        return transitions
