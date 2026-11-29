#!/usr/bin/env python3
"""Diagnostic analyzer and viewer for ThermIQ raw telemetry JSONL captures."""

from __future__ import annotations

import argparse
import html
import json
import os
import re
import sqlite3
import statistics
import subprocess
import sys
import urllib.error
import urllib.request
from contextlib import closing
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_LOG_PATH = REPO_ROOT / "logs" / "raw_telemetry.jsonl"
DEFAULT_HTML_PATH = REPO_ROOT / "logs" / "diagnostic_report.html"
DEFAULT_SESSIONS_DB = REPO_ROOT / "apps" / "api" / "sessions.sqlite3"
_DURATION_RE = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*([smhd]?)\s*$", re.IGNORECASE)


def parse_duration(spec: str) -> timedelta:
    """Parse durations like '120', '90s', '2m', '1.5h', '1d'."""
    match = _DURATION_RE.match(spec)
    if not match:
        raise ValueError(f"Invalid duration '{spec}'. Use e.g. 120s, 2m, 1h.")
    amount = float(match.group(1))
    unit = (match.group(2) or "s").lower()
    scale = {"s": 1, "m": 60, "h": 3600, "d": 86400}[unit]
    return timedelta(seconds=amount * scale)


def _parse_iso(value: Any) -> datetime | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return parsed.astimezone(UTC) if parsed.tzinfo else parsed.replace(tzinfo=UTC)


def load_probe_names(
    sessions_db: Path | None = None, api_url: str | None = "http://127.0.0.1:8080"
) -> dict[str, str]:
    """Resolve friendly probe names from SQLite or the local API, if available."""
    names: dict[str, str] = {}
    db_path = sessions_db if sessions_db is not None else (
        DEFAULT_SESSIONS_DB if DEFAULT_SESSIONS_DB.exists() else None
    )
    if db_path is not None and db_path.exists():
        try:
            with closing(sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)) as db:
                exists = db.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='probe_preferences'"
                ).fetchone()
                if exists:
                    for probe_id, name in db.execute(
                        "SELECT probe_id, name FROM probe_preferences"
                    ):
                        names[str(probe_id)] = str(name)
        except sqlite3.Error:
            pass
    if not names and api_url:
        try:
            url = f"{api_url.rstrip('/')}/api/v1/probes"
            with urllib.request.urlopen(url, timeout=0.5) as response:
                data = json.load(response)
            if isinstance(data, list):
                for item in data:
                    if isinstance(item, dict) and item.get("probe_id") and item.get("name"):
                        names[str(item["probe_id"])] = str(item["name"])
        except (OSError, urllib.error.URLError, ValueError):
            pass
    return names


def parse_events(log_path: Path) -> tuple[list[dict[str, Any]], int]:
    """Load JSONL events from disk and count malformed lines."""
    events: list[dict[str, Any]] = []
    parse_errors = 0
    with log_path.open("r", encoding="utf-8") as handle:
        for line in handle:
            text = line.strip()
            if not text:
                continue
            try:
                record = json.loads(text)
            except json.JSONDecodeError:
                parse_errors += 1
                continue
            if not isinstance(record, dict):
                parse_errors += 1
                continue
            received_dt = _parse_iso(record.get("received_at"))
            if received_dt is None:
                parse_errors += 1
                continue
            measured_dt = _parse_iso(record.get("measured_at")) or received_dt
            record["_received_dt"] = received_dt
            record["_measured_dt"] = measured_dt
            events.append(record)
    return events, parse_errors


def _percentile(sorted_values: list[float], pct: float) -> float:
    if not sorted_values:
        return 0.0
    if len(sorted_values) == 1:
        return sorted_values[0]
    rank = (len(sorted_values) - 1) * pct
    low = int(rank)
    high = min(low + 1, len(sorted_values) - 1)
    frac = rank - low
    return sorted_values[low] * (1.0 - frac) + sorted_values[high] * frac


def _format_ts(dt: datetime | None, use_local: bool = False) -> str:
    if dt is None:
        return "n/a"
    target = dt.astimezone() if use_local else dt.astimezone(UTC)
    return target.strftime("%Y-%m-%d %H:%M:%S.%f")[:-3] + (" local" if use_local else "Z")


def _format_hms(dt: datetime, use_local: bool = False) -> str:
    target = dt.astimezone() if use_local else dt.astimezone(UTC)
    return target.strftime("%H:%M:%S")


def _c_to_f(celsius: float) -> float:
    return celsius * 9.0 / 5.0 + 32.0


def _probe_display(probe_id: str, probe_names: dict[str, str]) -> str:
    friendly = probe_names.get(probe_id)
    return f"{friendly} ({probe_id})" if friendly and friendly != probe_id else probe_id


def analyze_events(
    events: list[dict[str, Any]],
    *,
    since: timedelta | None = None,
    probe_filter: str | None = None,
    temp_gap_s: float = 4.5,
    status_gap_s: float = 20.0,
    lag_warn_ms: float = 1500.0,
    rssi_warn_dbm: int = -85,
    bucket_s: int = 10,
    probe_names: dict[str, str] | None = None,
    parse_errors: int = 0,
) -> dict[str, Any]:
    """Compute per-probe signal health, gaps, upload lag, and bucket timeline."""
    names = probe_names or {}
    if not events:
        return {
            "event_count": 0,
            "parse_errors": parse_errors,
            "window_start": None,
            "window_end": None,
            "window_span_s": 0.0,
            "bucket_seconds": bucket_s,
            "temp_gap_threshold_s": temp_gap_s,
            "status_gap_threshold_s": status_gap_s,
            "lag_warn_ms": lag_warn_ms,
            "rssi_warn_dbm": rssi_warn_dbm,
            "sources": [],
            "simulated_any": False,
            "outcomes": {},
            "probes": [],
            "timeline": [],
            "anomalies": [],
            "raw_tail": [],
        }

    latest_received = max(item["_received_dt"] for item in events)
    filtered = list(events)
    if since is not None:
        cutoff = latest_received - since
        filtered = [item for item in filtered if item["_received_dt"] >= cutoff]

    if probe_filter:
        needle = probe_filter.lower()
        filtered = [
            item
            for item in filtered
            if (item.get("probe_id") or "").lower().find(needle) >= 0
            or names.get(item.get("probe_id") or "", "").lower().find(needle) >= 0
        ]

    if not filtered:
        return {
            "event_count": 0,
            "parse_errors": parse_errors,
            "window_start": None,
            "window_end": None,
            "window_span_s": 0.0,
            "bucket_seconds": bucket_s,
            "temp_gap_threshold_s": temp_gap_s,
            "status_gap_threshold_s": status_gap_s,
            "lag_warn_ms": lag_warn_ms,
            "rssi_warn_dbm": rssi_warn_dbm,
            "sources": [],
            "simulated_any": False,
            "outcomes": {},
            "probes": [],
            "timeline": [],
            "anomalies": [],
            "raw_tail": [],
        }

    window_start_rx = min(item["_received_dt"] for item in filtered)
    window_end_rx = max(item["_received_dt"] for item in filtered)
    accepted = [item for item in filtered if item.get("outcome") == "stored"]
    timeline_anchor_events = accepted or filtered
    window_start = min(item["_measured_dt"] for item in timeline_anchor_events)
    window_end = max(item["_measured_dt"] for item in timeline_anchor_events)
    window_span_s = max(0.0, (window_end - window_start).total_seconds())

    outcomes: dict[str, int] = {}
    sources: set[str] = set()
    simulated_any = False
    by_probe: dict[str, list[dict[str, Any]]] = {}
    probe_temp_times: dict[str, list[datetime]] = {}
    anomalies: list[dict[str, Any]] = []

    for item in filtered:
        outcome = str(item.get("outcome") or "unknown")
        outcomes[outcome] = outcomes.get(outcome, 0) + 1
        if item.get("device_id"):
            sources.add(str(item["device_id"]))
        if item.get("simulated"):
            simulated_any = True
        pid = item.get("probe_id") or "<unknown>"
        by_probe.setdefault(pid, []).append(item)
        if outcome == "stored" and item.get("packet_kind") == "temperature":
            probe_temp_times.setdefault(pid, []).append(item["_measured_dt"])
        if outcome not in {"stored"}:
            anomalies.append({
                "kind": outcome,
                "received_at": item["_received_dt"].isoformat(),
                "measured_at": item["_measured_dt"].isoformat(),
                "probe_id": item.get("probe_id"),
                "http_status": item.get("http_status"),
                "detail": item.get("detail"),
            })
        elif isinstance(item.get("ingest_delay_ms"), (int, float)) and item["ingest_delay_ms"] > lag_warn_ms:
            anomalies.append({
                "kind": "high_upload_lag",
                "received_at": item["_received_dt"].isoformat(),
                "measured_at": item["_measured_dt"].isoformat(),
                "probe_id": item.get("probe_id"),
                "ingest_delay_ms": item["ingest_delay_ms"],
                "detail": f"Upload delayed {item['ingest_delay_ms']:.0f} ms after BLE capture",
            })

    for pid in probe_temp_times:
        probe_temp_times[pid].sort()

    expected_run_slots = max(1, int(round(window_span_s / 2.0)) + 1)
    probe_summaries: list[dict[str, Any]] = []
    ordered_probe_ids = sorted(
        by_probe,
        key=lambda pid: (0 if pid in names else 1, names.get(pid, pid), pid),
    )

    for pid in ordered_probe_ids:
        items = sorted(by_probe[pid], key=lambda item: item["_received_dt"])
        stored_items = [item for item in items if item.get("outcome") == "stored"]
        temp_items = sorted(
            [item for item in stored_items if item.get("packet_kind") == "temperature"],
            key=lambda item: item["_measured_dt"],
        )
        status_items = sorted(
            [item for item in stored_items if item.get("packet_kind") == "status"],
            key=lambda item: item["_measured_dt"],
        )

        # Out-of-order count in arrival sequence
        out_of_order = 0
        max_seen_temp: datetime | None = None
        for item in items:
            if item.get("outcome") == "stored" and item.get("packet_kind") == "temperature":
                ts = item["_measured_dt"]
                if max_seen_temp is not None and ts < max_seen_temp:
                    out_of_order += 1
                if max_seen_temp is None or ts > max_seen_temp:
                    max_seen_temp = ts

        temp_intervals: list[float] = []
        temp_gaps: list[dict[str, Any]] = []
        other_probe_ids = [other for other in probe_temp_times if other != pid and other != "<unknown>"]

        for prev, curr in zip(temp_items, temp_items[1:]):
            dt_s = (curr["_measured_dt"] - prev["_measured_dt"]).total_seconds()
            temp_intervals.append(dt_s)
            if dt_s > temp_gap_s:
                concurrent_others = sum(
                    1
                    for other in other_probe_ids
                    if any(prev["_measured_dt"] < t < curr["_measured_dt"] for t in probe_temp_times[other])
                )
                scope = (
                    "single_probe_or_subset"
                    if concurrent_others > 0
                    else ("all_probes_dark" if other_probe_ids else "only_probe")
                )
                temp_gaps.append({
                    "start_at": prev["_measured_dt"].isoformat(),
                    "end_at": curr["_measured_dt"].isoformat(),
                    "duration_s": round(dt_s, 2),
                    "est_missed_packets": max(1, int(round(dt_s / 2.0)) - 1),
                    "concurrent_other_probes": concurrent_others,
                    "other_probe_count": len(other_probe_ids),
                    "scope": scope,
                })

        status_intervals = [
            (curr["_measured_dt"] - prev["_measured_dt"]).total_seconds()
            for prev, curr in zip(status_items, status_items[1:])
        ]
        status_gaps_count = sum(1 for dt_s in status_intervals if dt_s > status_gap_s)

        lags = sorted(
            float(item["ingest_delay_ms"])
            for item in stored_items
            if isinstance(item.get("ingest_delay_ms"), (int, float))
        )
        high_lag_count = sum(1 for lag in lags if lag > lag_warn_ms)

        rssis = [
            int(item["rssi_dbm"])
            for item in items
            if isinstance(item.get("rssi_dbm"), int) and not isinstance(item.get("rssi_dbm"), bool)
        ]
        weak_rssi_count = sum(1 for rssi in rssis if rssi < rssi_warn_dbm)

        channels: dict[str, dict[str, Any]] = {}
        for item in stored_items:
            values = item.get("values")
            if not isinstance(values, dict):
                continue
            for key, val in values.items():
                entry = channels.setdefault(
                    key,
                    {"present": 0, "missing_null": 0, "min": None, "max": None, "latest": None},
                )
                if val is None:
                    entry["missing_null"] += 1
                elif isinstance(val, (int, float)):
                    fval = float(val)
                    entry["present"] += 1
                    entry["latest"] = fval
                    entry["min"] = fval if entry["min"] is None else min(entry["min"], fval)
                    entry["max"] = fval if entry["max"] is None else max(entry["max"], fval)

        first_temp = temp_items[0]["_measured_dt"] if temp_items else None
        last_temp = temp_items[-1]["_measured_dt"] if temp_items else None
        leading_silence_s = round((first_temp - window_start).total_seconds(), 2) if first_temp else None
        trailing_silence_s = round((window_end - last_temp).total_seconds(), 2) if last_temp else None

        sorted_intervals = sorted(temp_intervals)
        unique_2s_slots = len({int(item["_measured_dt"].timestamp() // 2) for item in temp_items})
        coverage_pct = min(100.0, round(unique_2s_slots / expected_run_slots * 100.0, 1)) if temp_items else 0.0

        retries = sum(1 for item in items if item.get("outcome") == "duplicate_retry")
        errors = sum(
            1 for item in items if item.get("outcome") not in {"stored", "duplicate_retry"}
        )

        flags: list[str] = []
        if temp_gaps:
            flags.append(f"BLE DROPOUTS ({len(temp_gaps)} gap(s))")
        if trailing_silence_s is not None and trailing_silence_s > temp_gap_s:
            flags.append(f"END SILENCE ({trailing_silence_s:.1f}s)")
        if leading_silence_s is not None and leading_silence_s > temp_gap_s:
            flags.append(f"LATE START ({leading_silence_s:.1f}s)")
        if high_lag_count:
            flags.append(f"WIFI/QUEUE LAG ({high_lag_count}x)")
        if weak_rssi_count:
            flags.append(f"WEAK RSSI ({weak_rssi_count}x <{rssi_warn_dbm}dBm)")
        if retries:
            flags.append(f"RETRIES ({retries})")
        if errors:
            flags.append(f"ERRORS ({errors})")
        if any(ch["missing_null"] > 0 for ch in channels.values()):
            flags.append("NULL CHANNELS")
        if not flags:
            flags.append("HEALTHY")

        probe_summaries.append({
            "probe_id": pid,
            "name": names.get(pid),
            "display_name": _probe_display(pid, names),
            "total_events": len(items),
            "stored_events": len(stored_items),
            "temp_packets": len(temp_items),
            "status_packets": len(status_items),
            "retries": retries,
            "errors": errors,
            "out_of_order": out_of_order,
            "first_temp_at": first_temp.isoformat() if first_temp else None,
            "last_temp_at": last_temp.isoformat() if last_temp else None,
            "leading_silence_s": leading_silence_s,
            "trailing_silence_s": trailing_silence_s,
            "coverage_pct": coverage_pct,
            "temp_cadence_s": {
                "min": round(sorted_intervals[0], 2) if sorted_intervals else None,
                "median": round(statistics.median(sorted_intervals), 2) if sorted_intervals else None,
                "p95": round(_percentile(sorted_intervals, 0.95), 2) if sorted_intervals else None,
                "max": round(sorted_intervals[-1], 2) if sorted_intervals else None,
            },
            "temp_gaps": temp_gaps,
            "status_gaps_count": status_gaps_count,
            "ingest_delay_ms": {
                "min": round(lags[0], 1) if lags else None,
                "median": round(statistics.median(lags), 1) if lags else None,
                "p95": round(_percentile(lags, 0.95), 1) if lags else None,
                "max": round(lags[-1], 1) if lags else None,
                "high_lag_count": high_lag_count,
            },
            "rssi_dbm": {
                "count": len(rssis),
                "min": min(rssis) if rssis else None,
                "avg": round(statistics.mean(rssis), 1) if rssis else None,
                "max": max(rssis) if rssis else None,
                "weak_count": weak_rssi_count,
            },
            "channels": channels,
            "health_flags": flags,
        })

    # Build bucket timeline over [window_start, window_end]
    start_bucket = int(window_start.timestamp() // bucket_s)
    end_bucket = int(window_end.timestamp() // bucket_s)
    bucket_headers = [
        datetime.fromtimestamp(bid * bucket_s, UTC).isoformat()
        for bid in range(start_bucket, end_bucket + 1)
    ]
    timeline_rows: list[dict[str, Any]] = []
    expected_per_bucket = max(1.0, bucket_s / 2.0)

    for summary in probe_summaries:
        pid = summary["probe_id"]
        if pid == "<unknown>":
            continue
        items = by_probe[pid]
        cells: list[dict[str, Any]] = []
        for bid in range(start_bucket, end_bucket + 1):
            b_items = [
                item for item in items if int(item["_measured_dt"].timestamp() // bucket_s) == bid
            ]
            temp_cnt = sum(
                1
                for item in b_items
                if item.get("outcome") == "stored" and item.get("packet_kind") == "temperature"
            )
            status_cnt = sum(
                1
                for item in b_items
                if item.get("outcome") == "stored" and item.get("packet_kind") == "status"
            )
            err_cnt = sum(1 for item in b_items if item.get("outcome") not in {"stored"})
            high_lag = any(
                isinstance(item.get("ingest_delay_ms"), (int, float))
                and item["ingest_delay_ms"] > lag_warn_ms
                for item in b_items
            )
            if err_cnt > 0 or high_lag:
                symbol = "!"
            elif temp_cnt >= max(1, int(round(expected_per_bucket * 0.8))):
                symbol = "█"
            elif temp_cnt >= 2:
                symbol = "▓"
            elif temp_cnt == 1:
                symbol = "░"
            elif status_cnt > 0:
                symbol = "+"
            else:
                symbol = "·"
            cells.append({
                "symbol": symbol,
                "temp_count": temp_cnt,
                "status_count": status_cnt,
                "anomaly_count": err_cnt + (1 if high_lag else 0),
            })
        timeline_rows.append({
            "probe_id": pid,
            "display_name": summary["display_name"],
            "cells": cells,
        })

    raw_tail = [
        {k: v for k, v in item.items() if not k.startswith("_")}
        for item in sorted(filtered, key=lambda item: item["_received_dt"])
    ]

    return {
        "event_count": len(filtered),
        "parse_errors": parse_errors,
        "window_start": window_start.isoformat(),
        "window_end": window_end.isoformat(),
        "received_start": window_start_rx.isoformat(),
        "received_end": window_end_rx.isoformat(),
        "window_span_s": round(window_span_s, 2),
        "bucket_seconds": bucket_s,
        "temp_gap_threshold_s": temp_gap_s,
        "status_gap_threshold_s": status_gap_s,
        "lag_warn_ms": lag_warn_ms,
        "sources": sorted(sources),
        "simulated_any": simulated_any,
        "outcomes": outcomes,
        "probes": probe_summaries,
        "bucket_starts": bucket_headers,
        "timeline": timeline_rows,
        "anomalies": anomalies,
        "raw_tail": raw_tail,
    }


def format_terminal_report(
    report: dict[str, Any], *, show_raw: bool = False, tail: int = 20
) -> str:
    """Format a human-readable diagnostic report for terminal output."""
    if report["event_count"] == 0:
        return "No matching raw telemetry records found."

    lines: list[str] = []
    start_dt = _parse_iso(report["window_start"])
    end_dt = _parse_iso(report["window_end"])
    lines.append("=== ThermIQ Raw Telemetry Diagnostic Report ===")
    lines.append(
        f"Window (measured UTC): {_format_ts(start_dt)} -> {_format_ts(end_dt)} "
        f"({report['window_span_s']:.1f}s)"
    )
    lines.append(
        f"Window (local):        {_format_ts(start_dt, use_local=True)} -> "
        f"{_format_ts(end_dt, use_local=True)}"
    )
    lines.append(
        f"Sources: {', '.join(report['sources']) or 'unknown'} | "
        f"Simulated: {'YES' if report['simulated_any'] else 'NO (hardware)'} | "
        f"Events: {report['event_count']} | Parse errors: {report['parse_errors']}"
    )
    outcome_str = ", ".join(f"{k}={v}" for k, v in sorted(report["outcomes"].items()))
    lines.append(f"Outcomes: {outcome_str}")
    lines.append("")

    lines.append("--- Per-Probe Signal & Receive Health ---")
    for probe in report["probes"]:
        cad = probe["temp_cadence_s"]
        lag = probe["ingest_delay_ms"]
        rssi = probe["rssi_dbm"]
        rssi_str = (
            f"{rssi['min']}..{rssi['max']} dBm (avg {rssi['avg']}"
            + (f", {rssi['weak_count']} weak" if rssi.get("weak_count") else "")
            + ")"
            if rssi["count"] > 0
            else "n/a (not sent by relay)"
        )
        cad_str = (
            f"min {cad['min']}s / med {cad['median']}s / p95 {cad['p95']}s / max {cad['max']}s"
            if cad["median"] is not None
            else "n/a"
        )
        lag_str = (
            f"min {lag['min']}ms / med {lag['median']}ms / max {lag['max']}ms"
            if lag["median"] is not None
            else "n/a"
        )
        lines.append(f"[{probe['display_name']}] -> {', '.join(probe['health_flags'])}")
        lines.append(
            f"  Packets: temp={probe['temp_packets']} status={probe['status_packets']} "
            f"retries={probe['retries']} errors={probe['errors']} ooo={probe['out_of_order']} "
            f"| 2s-slot coverage={probe['coverage_pct']}%"
        )
        lines.append(f"  Temp cadence: {cad_str} (gap threshold >{report['temp_gap_threshold_s']}s)")
        lines.append(f"  Upload lag:   {lag_str} | RSSI: {rssi_str}")

        if probe["channels"]:
            ch_parts = []
            for ch_name, stats in sorted(probe["channels"].items()):
                latest = stats["latest"]
                if latest is None:
                    val_str = "null"
                elif ch_name == "battery_percent":
                    val_str = f"{latest:.0f}%"
                else:
                    val_str = f"{latest:.1f}°C ({_c_to_f(latest):.1f}°F)"
                null_note = f" [{stats['missing_null']} null]" if stats["missing_null"] else ""
                ch_parts.append(f"{ch_name}={val_str}{null_note}")
            lines.append(f"  Channels:     {', '.join(ch_parts)}")

        if probe["temp_gaps"]:
            for gap in probe["temp_gaps"]:
                gs = _parse_iso(gap["start_at"])
                ge = _parse_iso(gap["end_at"])
                scope_msg = (
                    f"{gap['concurrent_other_probes']}/{gap['other_probe_count']} other probes active -> BLE/probe issue"
                    if gap["scope"] == "single_probe_or_subset"
                    else (
                        "all probes silent -> Atom/Wi-Fi/receiver"
                        if gap["scope"] == "all_probes_dark"
                        else "single probe in run"
                    )
                )
                lines.append(
                    f"  GAP {gap['duration_s']}s (~{gap['est_missed_packets']} missed): "
                    f"{_format_hms(gs, True)} -> {_format_hms(ge, True)} local ({scope_msg})"
                )
        lines.append("")

    if report["timeline"]:
        bucket_s = report["bucket_seconds"]
        lines.append(
            f"--- Timeline ({bucket_s}s buckets; Legend: █ steady <=2.5s, ▓ 2-3 pkts, "
            "░ 1 pkt, + status only, · GAP/0 pkts, ! lag/error) ---"
        )
        starts = [_parse_iso(ts) for ts in report["bucket_starts"]]
        if starts and starts[0] is not None and starts[-1] is not None:
            lines.append(
                f"Span (local): {_format_hms(starts[0], True)} -> "
                f"{_format_hms(starts[-1] + timedelta(seconds=bucket_s), True)} "
                f"({len(starts)} buckets)"
            )
        label_width = max(len(row["display_name"]) for row in report["timeline"])
        for row in report["timeline"]:
            strip = "".join(cell["symbol"] for cell in row["cells"])
            lines.append(f"  {row['display_name']:<{label_width}} | {strip}")
        lines.append("")

    if report["anomalies"]:
        lines.append(f"--- Non-stored Events & Lag Spikes ({len(report['anomalies'])}) ---")
        for item in report["anomalies"][:25]:
            ts = _parse_iso(item["received_at"])
            lines.append(
                f"  {_format_hms(ts, True)} local | {item.get('probe_id') or '-'} | "
                f"{item['kind']}: {item.get('detail') or ''}"
            )
        if len(report["anomalies"]) > 25:
            lines.append(f"  ... ({len(report['anomalies']) - 25} more)")
        lines.append("")

    if show_raw:
        sample_rows = report["raw_tail"][-tail:] if tail > 0 else report["raw_tail"]
        lines.append(f"--- Raw Packets (showing {len(sample_rows)} of {len(report['raw_tail'])}) ---")
        for row in sample_rows:
            ts = _parse_iso(row.get("measured_at") or row.get("received_at"))
            lines.append(
                f"  {_format_ts(ts, True)} | {row.get('probe_id') or '-'} | "
                f"{row.get('packet_kind')} | lag={row.get('ingest_delay_ms')}ms | "
                f"gap={row.get('gap_since_prev_ms')}ms | {row.get('outcome')} | "
                f"{json.dumps(row.get('values'), separators=(',', ':'))}"
            )
        lines.append("")

    return "\n".join(lines).rstrip() + "\n"


def render_html_report(report: dict[str, Any]) -> str:
    """Render a self-contained HTML diagnostic report for local browser review."""
    esc = html.escape
    start_dt = _parse_iso(report["window_start"])
    end_dt = _parse_iso(report["window_end"])
    span_label = (
        f"{_format_ts(start_dt, True)} &rarr; {_format_ts(end_dt, True)} ({report['window_span_s']:.1f}s)"
        if start_dt and end_dt
        else "No data"
    )
    sim_badge = (
        '<span class="badge warn">SIMULATED</span>'
        if report["simulated_any"]
        else '<span class="badge ok">HARDWARE BLE</span>'
    )

    probe_cards: list[str] = []
    for probe in report["probes"]:
        cad = probe["temp_cadence_s"]
        lag = probe["ingest_delay_ms"]
        rssi = probe["rssi_dbm"]
        is_healthy = probe["health_flags"] == ["HEALTHY"]
        badge_cls = "ok" if is_healthy else "warn"
        flags_html = " ".join(
            f'<span class="badge {badge_cls}">{esc(flag)}</span>' for flag in probe["health_flags"]
        )
        rssi_html = (
            f"{rssi['min']}..{rssi['max']} dBm (avg {rssi['avg']}"
            + (f", {rssi['weak_count']} weak" if rssi.get("weak_count") else "")
            + ")"
            if rssi["count"] > 0
            else "n/a (not in relay payload)"
        )
        cad_html = (
            f"min {cad['min']}s · med {cad['median']}s · p95 {cad['p95']}s · max {cad['max']}s"
            if cad["median"] is not None
            else "n/a"
        )
        lag_html = (
            f"min {lag['min']}ms · med {lag['median']}ms · max {lag['max']}ms"
            if lag["median"] is not None
            else "n/a"
        )
        ch_rows = "".join(
            "<tr>"
            f"<td>{esc(name)}</td>"
            f"<td>{esc('null' if st['latest'] is None else (f'{st['latest']:.0f}%' if name == 'battery_percent' else f'{st['latest']:.1f}°C / {_c_to_f(st['latest']):.1f}°F'))}</td>"
            f"<td>{st['present']}</td>"
            f"<td>{st['missing_null']}</td>"
            "</tr>"
            for name, st in sorted(probe["channels"].items())
        )
        gap_rows = "".join(
            "<tr>"
            f"<td>{esc(_format_hms(_parse_iso(g['start_at']), True))} &rarr; {esc(_format_hms(_parse_iso(g['end_at']), True))}</td>"
            f"<td>{g['duration_s']}s</td>"
            f"<td>~{g['est_missed_packets']}</td>"
            f"<td>{esc('Other probes active (BLE/probe)' if g['scope'] == 'single_probe_or_subset' else ('All probes dark (Atom/Wi-Fi)' if g['scope'] == 'all_probes_dark' else 'Single probe'))}</td>"
            "</tr>"
            for g in probe["temp_gaps"]
        )
        gaps_block = (
            f"<table><thead><tr><th>Gap Window (Local)</th><th>Duration</th><th>Est. Missed</th><th>Diagnosis</th></tr></thead><tbody>{gap_rows}</tbody></table>"
            if gap_rows
            else '<p class="muted">No temperature gaps exceeding threshold.</p>'
        )
        probe_cards.append(
            f"""
            <article class="card">
              <div class="card-head">
                <h2>{esc(probe['display_name'])}</h2>
                <div class="badges">{flags_html}</div>
              </div>
              <div class="stats-grid">
                <div><span>Coverage (2s slots)</span><strong>{probe['coverage_pct']}%</strong></div>
                <div><span>Temp / Status Pkts</span><strong>{probe['temp_packets']} / {probe['status_packets']}</strong></div>
                <div><span>Retries / Errors</span><strong>{probe['retries']} / {probe['errors']}</strong></div>
                <div><span>RSSI</span><strong>{esc(rssi_html)}</strong></div>
              </div>
              <p class="meta"><strong>Cadence:</strong> {esc(cad_html)}</p>
              <p class="meta"><strong>Upload lag:</strong> {esc(lag_html)}</p>
              <table><thead><tr><th>Channel</th><th>Latest</th><th>Present</th><th>Null</th></tr></thead><tbody>{ch_rows}</tbody></table>
              <h3>Dropout Gaps (&gt;{report['temp_gap_threshold_s']}s)</h3>
              {gaps_block}
            </article>
            """
        )

    timeline_html = ""
    if report["timeline"]:
        starts = report["bucket_starts"]
        rows_html = []
        for row in report["timeline"]:
            cells_html = []
            for idx, cell in enumerate(row["cells"]):
                sym = cell["symbol"]
                cls = {
                    "█": "cell-ok",
                    "▓": "cell-mid",
                    "░": "cell-low",
                    "+": "cell-status",
                    "·": "cell-gap",
                    "!": "cell-err",
                }.get(sym, "cell-gap")
                ts_label = _format_hms(_parse_iso(starts[idx]), True)
                tip = (
                    f"{ts_label} local: {cell['temp_count']} temp, "
                    f"{cell['status_count']} status, {cell['anomaly_count']} anomaly"
                )
                cells_html.append(f'<span class="cell {cls}" title="{esc(tip)}"></span>')
            rows_html.append(
                f'<div class="tl-row"><span class="tl-label">{esc(row["display_name"])}</span>'
                f'<div class="tl-strip">{"".join(cells_html)}</div></div>'
            )
        timeline_html = f"""
        <section class="card">
          <h2>Signal Continuity Timeline ({report['bucket_seconds']}s buckets)</h2>
          <p class="muted">Green = steady (&le;2.5s), Amber = partial misses, Gray = status-only, Red = 0 temp packets (gap) or lag/error.</p>
          {"".join(rows_html)}
        </section>
        """

    raw_rows = "".join(
        "<tr>"
        f"<td>{esc(_format_hms(_parse_iso(r.get('measured_at') or r.get('received_at')), True))}</td>"
        f"<td>{esc(str(r.get('probe_id') or '-'))}</td>"
        f"<td>{esc(str(r.get('packet_kind') or '-'))}</td>"
        f"<td>{esc(str(r.get('outcome') or '-'))}</td>"
        f"<td>{esc(str(r.get('gap_since_prev_ms')))}</td>"
        f"<td>{esc(str(r.get('ingest_delay_ms')))}</td>"
        f"<td>{esc(str(r.get('rssi_dbm') if r.get('rssi_dbm') is not None else '-'))}</td>"
        f"<td><code>{esc(json.dumps(r.get('values'), separators=(',', ':')))}</code></td>"
        "</tr>"
        for r in reversed(report["raw_tail"][-200:])
    )

    return f"""<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>ThermIQ Raw Telemetry Diagnostic Report</title>
  <style>
    :root {{ color-scheme: dark; --bg:#0f141a; --card:#171f29; --border:#2a3646; --text:#e6edf3; --muted:#93a1b3; --ok:#2ea043; --warn:#d29922; --bad:#f85149; }}
    * {{ box-sizing: border-box; }}
    body {{ margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background: var(--bg); color: var(--text); padding: 24px; line-height: 1.45; }}
    h1, h2, h3 {{ margin: 0 0 10px; }}
    header {{ display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 18px; }}
    .muted {{ color: var(--muted); font-size: 13px; }}
    .badge {{ display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 12px; font-weight: 600; }}
    .badge.ok {{ background: rgba(46,160,67,0.2); color: #7ee787; border: 1px solid rgba(46,160,67,0.5); }}
    .badge.warn {{ background: rgba(210,153,34,0.2); color: #f2cc60; border: 1px solid rgba(210,153,34,0.5); }}
    .card {{ background: var(--card); border: 1px solid var(--border); border-radius: 10px; padding: 16px; margin-bottom: 16px; }}
    .card-head {{ display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }}
    .stats-grid {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; margin-bottom: 10px; }}
    .stats-grid > div {{ background: #111820; border: 1px solid var(--border); border-radius: 8px; padding: 8px 10px; }}
    .stats-grid span {{ display: block; font-size: 11px; color: var(--muted); }}
    .stats-grid strong {{ font-size: 14px; }}
    .meta {{ margin: 4px 0 8px; font-size: 13px; color: var(--muted); }}
    .meta strong {{ color: var(--text); }}
    table {{ width: 100%; border-collapse: collapse; font-size: 12px; margin-top: 8px; margin-bottom: 12px; }}
    th, td {{ text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--border); vertical-align: top; }}
    th {{ color: var(--muted); font-weight: 600; }}
    code {{ font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; word-break: break-all; }}
    .tl-row {{ display: flex; align-items: center; gap: 10px; margin: 6px 0; }}
    .tl-label {{ min-width: 210px; font-size: 12px; font-family: ui-monospace, monospace; }}
    .tl-strip {{ display: flex; flex: 1; gap: 2px; min-height: 18px; }}
    .cell {{ flex: 1; min-width: 4px; height: 18px; border-radius: 2px; }}
    .cell-ok {{ background: #2ea043; }}
    .cell-mid {{ background: #9e6a03; }}
    .cell-low {{ background: #d29922; }}
    .cell-status {{ background: #388bfd; }}
    .cell-gap {{ background: #da3633; opacity: 0.85; }}
    .cell-err {{ background: #f85149; outline: 1px solid #ffdcd7; }}
  </style>
</head>
<body>
  <header>
    <div>
      <h1>ThermIQ Raw Telemetry Diagnostics</h1>
      <div class="muted">{span_label} &middot; Events: {report['event_count']} &middot; Sources: {esc(', '.join(report['sources']) or 'none')}</div>
    </div>
    <div>{sim_badge}</div>
  </header>
  {timeline_html}
  {"".join(probe_cards)}
  <section class="card">
    <h2>Recent Raw Events (latest {min(200, len(report['raw_tail']))} of {len(report['raw_tail'])})</h2>
    <table>
      <thead><tr><th>Measured (Local)</th><th>Probe</th><th>Kind</th><th>Outcome</th><th>Gap ms</th><th>Lag ms</th><th>RSSI</th><th>Raw Values (°C)</th></tr></thead>
      <tbody>{raw_rows}</tbody>
    </table>
  </section>
</body>
</html>
"""


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Inspect ThermIQ raw telemetry JSONL logs and diagnose probe signal gaps."
    )
    parser.add_argument(
        "log_path",
        nargs="?",
        default=str(DEFAULT_LOG_PATH),
        help=f"Path to raw JSONL log (default: {DEFAULT_LOG_PATH})",
    )
    parser.add_argument(
        "--since",
        default=None,
        help="Analyze trailing duration relative to latest sample, e.g. 2m, 120s, 1h",
    )
    parser.add_argument("--probe", default=None, help="Filter by probe ID or friendly name")
    parser.add_argument(
        "--temp-gap",
        type=float,
        default=4.5,
        help="Gap threshold in seconds for temperature packets (default: 4.5)",
    )
    parser.add_argument(
        "--status-gap",
        type=float,
        default=20.0,
        help="Gap threshold in seconds for status packets (default: 20.0)",
    )
    parser.add_argument(
        "--lag-warn-ms",
        type=float,
        default=1500.0,
        help="Flag upload delay > N milliseconds (default: 1500)",
    )
    parser.add_argument(
        "--rssi-warn",
        type=int,
        default=-85,
        help="Flag BLE RSSI < N dBm when reported (default: -85)",
    )
    parser.add_argument(
        "--bucket",
        type=int,
        default=10,
        help="Timeline bucket width in seconds (default: 10)",
    )
    parser.add_argument(
        "--sessions-db",
        default=None,
        help="Optional sessions.sqlite3 path to resolve probe names",
    )
    parser.add_argument(
        "--api-url",
        default="http://127.0.0.1:8080",
        help="Optional API base URL for resolving probe names (default: http://127.0.0.1:8080)",
    )
    parser.add_argument("--no-api", action="store_true", help="Do not query API for probe names")
    parser.add_argument("--raw", action="store_true", help="Include raw packet table in terminal output")
    parser.add_argument(
        "--tail",
        type=int,
        default=20,
        help="Number of raw packets to show with --raw (default: 20, 0 for all)",
    )
    parser.add_argument("--json", action="store_true", help="Output summary as JSON")
    parser.add_argument("--html", default=None, help="Write standalone HTML diagnostic report")
    parser.add_argument(
        "--open",
        action="store_true",
        help="Open generated HTML report in the default browser (implies --html if unset)",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    log_path = Path(args.log_path)
    if not log_path.exists():
        print(f"Raw telemetry log not found: {log_path}", file=sys.stderr)
        print(
            "Start the server with `--debug storelog` (or THERMIQ_DEBUG=storelog) to record raw readings.",
            file=sys.stderr,
        )
        return 1

    try:
        since_delta = parse_duration(args.since) if args.since else None
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return 2

    events, parse_errors = parse_events(log_path)
    probe_names = load_probe_names(
        Path(args.sessions_db) if args.sessions_db else None,
        None if args.no_api else args.api_url,
    )
    report = analyze_events(
        events,
        since=since_delta,
        probe_filter=args.probe,
        temp_gap_s=args.temp_gap,
        status_gap_s=args.status_gap,
        lag_warn_ms=args.lag_warn_ms,
        rssi_warn_dbm=args.rssi_warn,
        bucket_s=max(2, args.bucket),
        probe_names=probe_names,
        parse_errors=parse_errors,
    )

    html_out = args.html or (str(DEFAULT_HTML_PATH) if args.open else None)
    if html_out:
        html_path = Path(html_out)
        html_path.parent.mkdir(parents=True, exist_ok=True)
        html_path.write_text(render_html_report(report), encoding="utf-8")
        print(f"Wrote HTML report: {html_path}", file=sys.stderr)
        if args.open and sys.platform == "darwin":
            subprocess.run(["open", str(html_path)], check=False)

    if args.json:
        print(json.dumps(report, indent=2, default=str))
    else:
        print(format_terminal_report(report, show_raw=args.raw, tail=args.tail), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
