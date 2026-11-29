"""Thread-safe local JSONL raw telemetry logger for relay and BLE diagnostics."""

from __future__ import annotations

import json
import logging
import os
import threading
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from relay import RelaySample

SUPPORTED_DEBUG_FLAGS = frozenset({"storelog"})
_MAX_DETAIL_LEN = 240
_MAX_RAW_KEYS = 16


def parse_debug_flags(raw: str | None) -> frozenset[str]:
    """Parse comma/whitespace-separated debug flags and validate supported values."""
    if not raw:
        return frozenset()
    tokens = {
        part.strip().lower()
        for chunk in raw.replace(",", " ").split()
        for part in [chunk.strip()]
        if part
    }
    unsupported = sorted(tokens - SUPPORTED_DEBUG_FLAGS)
    if unsupported:
        supported = ", ".join(sorted(SUPPORTED_DEBUG_FLAGS))
        raise ValueError(
            f"Unsupported debug option(s): {', '.join(unsupported)}. Supported: {supported}"
        )
    return frozenset(tokens)


def default_raw_log_path() -> Path:
    """Resolve the default local JSONL log path for raw telemetry captures."""
    configured = os.getenv("THERMIQ_RAW_LOG_PATH", "").strip()
    if configured:
        return Path(configured)
    here = Path(__file__).resolve()
    if len(here.parents) > 2:
        repo_root = here.parents[2]
        if (repo_root / "docker-compose.yml").exists():
            return repo_root / "logs" / "raw_telemetry.jsonl"
    if Path("/logs").is_dir():
        return Path("/logs/raw_telemetry.jsonl")
    return Path("logs/raw_telemetry.jsonl")


def classify_packet_kind(values: dict[str, Any]) -> str:
    """Classify a decoded CQ60 payload as temperature, status, mixed, or unknown."""
    has_temp = any(
        key == "food_temperature"
        or key == "ambient_temperature"
        or key.startswith("probe_tip_")
        for key in values
    )
    has_status = any(key in {"battery_percent", "soc_temperature"} for key in values)
    if has_temp and has_status:
        return "mixed"
    if has_temp:
        return "temperature"
    if has_status:
        return "status"
    return "unknown"


def _sanitize_rejected_body(body: Any) -> dict[str, Any]:
    """Extract safe diagnostic fields from a rejected relay body without secrets."""
    if not isinstance(body, dict):
        return {}
    safe: dict[str, Any] = {}
    for key in ("probe_id", "sample_id", "measured_at", "simulated", "rssi_dbm"):
        value = body.get(key)
        if isinstance(value, (str, int, float, bool)) or value is None:
            if key in body:
                safe[key] = value[:120] if isinstance(value, str) else value
    values = body.get("values")
    if isinstance(values, dict):
        safe["values"] = {
            str(k)[:64]: (v[:40] if isinstance(v, str) else v)
            for k, v in list(values.items())[:_MAX_RAW_KEYS]
            if isinstance(v, (int, float, bool, str)) or v is None
        }
    return safe


class RawTelemetryLogger:
    """Append raw received telemetry events as JSON Lines for local diagnostics."""

    def __init__(self, path: str | Path, enabled: bool = False):
        self.path = Path(path)
        self.enabled = enabled
        self._lock = threading.Lock()
        self._warned = False
        self._last_measured: dict[tuple[str, str], datetime] = {}

    def _next_gap_ms(
        self, probe_id: str, packet_kind: str, measured_at: datetime, *, advance: bool
    ) -> float | None:
        key = (probe_id, packet_kind)
        prev = self._last_measured.get(key)
        gap_ms = round((measured_at - prev).total_seconds() * 1000, 1) if prev is not None else None
        if advance and (prev is None or measured_at > prev):
            self._last_measured[key] = measured_at
        return gap_ms

    def _write_record(self, record: dict[str, Any]) -> None:
        if not self.enabled:
            return
        line = json.dumps(record, separators=(",", ":"), sort_keys=True) + "\n"
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            with self.path.open("a", encoding="utf-8") as handle:
                handle.write(line)
                handle.flush()
        except OSError as error:
            if not self._warned:
                self._warned = True
                logging.getLogger(__name__).warning(
                    "Could not write raw telemetry log at %s: %s", self.path, error
                )

    def log_relay_sample(
        self,
        sample: RelaySample,
        received_at: datetime,
        *,
        http_status: int,
        outcome: str,
        device_id: str,
        stored: bool | None = None,
        detail: str | None = None,
    ) -> None:
        if not self.enabled:
            return
        values = sample.values.model_dump(exclude_unset=True)
        measured_utc = sample.measured_at.astimezone(UTC)
        received_utc = received_at.astimezone(UTC)
        packet_kind = classify_packet_kind(values)
        present_channels = [key for key, value in values.items() if value is not None]
        missing_channels = [key for key, value in values.items() if value is None]
        ingest_delay_ms = round((received_utc - measured_utc).total_seconds() * 1000, 1)

        with self._lock:
            gap_ms = (
                self._next_gap_ms(
                    sample.probe_id,
                    packet_kind,
                    measured_utc,
                    advance=(outcome == "stored"),
                )
                if outcome in {"stored", "conflict"}
                else None
            )
            record: dict[str, Any] = {
                "event": "relay_sample",
                "received_at": received_utc.isoformat(timespec="microseconds"),
                "measured_at": measured_utc.isoformat(timespec="microseconds"),
                "ingest_delay_ms": ingest_delay_ms,
                "gap_since_prev_ms": gap_ms,
                "http_status": http_status,
                "outcome": outcome,
                "stored": stored,
                "device_id": device_id,
                "probe_id": sample.probe_id,
                "sample_id": str(sample.sample_id),
                "simulated": sample.simulated,
                "packet_kind": packet_kind,
                "unit": "C",
                "rssi_dbm": sample.rssi_dbm,
                "values": values,
                "present_channels": present_channels,
                "missing_channels": missing_channels,
            }
            if detail is not None:
                record["detail"] = detail[:_MAX_DETAIL_LEN]
            self._write_record(record)

    def log_relay_rejection(
        self,
        received_at: datetime,
        *,
        http_status: int,
        outcome: str,
        device_id: str,
        simulated: bool,
        detail: str,
        raw_body: Any = None,
    ) -> None:
        if not self.enabled:
            return
        received_utc = received_at.astimezone(UTC)
        safe_body = _sanitize_rejected_body(raw_body)
        values = safe_body.get("values") if isinstance(safe_body.get("values"), dict) else {}
        record: dict[str, Any] = {
            "event": "relay_rejection",
            "received_at": received_utc.isoformat(timespec="microseconds"),
            "measured_at": safe_body.get("measured_at"),
            "http_status": http_status,
            "outcome": outcome,
            "stored": None,
            "device_id": device_id,
            "probe_id": safe_body.get("probe_id"),
            "sample_id": safe_body.get("sample_id"),
            "simulated": safe_body.get("simulated", simulated),
            "packet_kind": classify_packet_kind(values) if values else "unknown",
            "unit": "C",
            "rssi_dbm": safe_body.get("rssi_dbm"),
            "values": values or None,
            "detail": detail[:_MAX_DETAIL_LEN],
        }
        with self._lock:
            self._write_record(record)

    def log_direct_advertisement(
        self,
        *,
        probe_id: str,
        observed_at: datetime,
        values: dict[str, float | None],
        rssi_dbm: int | None,
        device_id: str,
    ) -> None:
        if not self.enabled:
            return
        observed_utc = observed_at.astimezone(UTC)
        packet_kind = classify_packet_kind(values)
        present_channels = [key for key, value in values.items() if value is not None]
        missing_channels = [key for key, value in values.items() if value is None]
        with self._lock:
            gap_ms = self._next_gap_ms(probe_id, packet_kind, observed_utc, advance=True)
            record = {
                "event": "ble_advertisement",
                "received_at": observed_utc.isoformat(timespec="microseconds"),
                "measured_at": observed_utc.isoformat(timespec="microseconds"),
                "ingest_delay_ms": 0.0,
                "gap_since_prev_ms": gap_ms,
                "http_status": None,
                "outcome": "stored",
                "stored": True,
                "device_id": device_id,
                "probe_id": probe_id,
                "sample_id": None,
                "simulated": False,
                "packet_kind": packet_kind,
                "unit": "C",
                "rssi_dbm": rssi_dbm,
                "values": values,
                "present_channels": present_channels,
                "missing_channels": missing_channels,
            }
            self._write_record(record)
