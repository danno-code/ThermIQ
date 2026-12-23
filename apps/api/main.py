import argparse
import asyncio
import logging
import os
import sqlite3
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path
from secrets import compare_digest
from typing import Annotated, Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.exception_handlers import request_validation_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from starlette.concurrency import run_in_threadpool

from alerts import alerts_router
from app_updates import app_updates_router
from cook_lifecycle import CookLifecycleMonitor
from cook_reports import cook_reports_router
from debug_log import RawTelemetryLogger, default_raw_log_path, parse_debug_flags
from direct_ble import DirectBluetoothProvider
from equipment import EquipmentStore, equipment_router
from probes import ProbeStore, probes_router
from providers import ProviderUnavailable, SimulatedThermometerProvider
from relay import RelayHeartbeat, RelayHistory, RelaySample, RelayStore, SampleConflict, parse_retention_hours
from pydantic import ValidationError

from sessions import (
    ActiveSessionExists, CookSession, EquipmentNotFound, PlacementChanges,
    PlacementConflict, PlacementEvent, SessionInput, SessionNotFound, SessionStore,
)
from simulator import scenario_adapter
from telemetry import TelemetrySnapshot


def create_app(
    mode: str | None = None,
    *,
    scanner_factory=None,
    debug: str | None = None,
    raw_log_path: str | Path | None = None,
) -> FastAPI:
    if mode is None:
        mode = os.getenv("THERMIQ_TELEMETRY_SOURCE", "simulator")
    if mode not in {"simulator", "ble", "ble_simulator", "ble_direct"}:
        raise ValueError("THERMIQ_TELEMETRY_SOURCE must be simulator, ble, ble_simulator or ble_direct")

    debug_value = os.getenv("THERMIQ_DEBUG", "") if debug is None else debug
    debug_flags = parse_debug_flags(debug_value)
    raw_logger = RawTelemetryLogger(
        raw_log_path or default_raw_log_path(),
        enabled=("storelog" in debug_flags),
    )

    sessions = SessionStore(os.getenv("THERMIQ_SESSION_DB", "sessions.sqlite3"))
    equipment = EquipmentStore(sessions.path)
    probes = ProbeStore(sessions.path)
    direct = (
        DirectBluetoothProvider(scanner_factory, raw_logger=raw_logger)
        if mode == "ble_direct"
        else None
    )

    async def latest_snapshot() -> TelemetrySnapshot:
        if simulator is not None:
            snapshot = await simulator.latest_snapshot()
        elif direct is not None:
            snapshot = await direct.latest_snapshot()
        else:
            snapshot = await run_in_threadpool(store.latest_snapshot)
        return await run_in_threadpool(probes.apply, snapshot)

    def load_recent_snapshots(window_seconds: int) -> list[TelemetrySnapshot]:
        if store is None:
            return []
        history = store.history(window_seconds, include_shaft=False)
        return [probes.apply(item) for item in history.snapshots]

    lifecycle = CookLifecycleMonitor(probes, sessions=sessions, history_loader=load_recent_snapshots)

    async def capture():
        while True:
            try:
                session = await run_in_threadpool(sessions.active_capture, mode)
                has_probe_cooks = await run_in_threadpool(probes.has_active_cooks)
                if session is not None or has_probe_cooks:
                    snapshot = await latest_snapshot()
                    now_utc = datetime.now(UTC)
                    if session is not None and snapshot.observed_at <= now_utc:
                        readings = [reading for reading in snapshot.readings if reading.measured_at >= session.started_at]
                        await run_in_threadpool(sessions.record, session, snapshot.model_copy(update={"readings": readings}))
                    if has_probe_cooks:
                        await run_in_threadpool(lifecycle.step, snapshot, now_utc, session)
            except ProviderUnavailable:
                pass
            except sqlite3.Error:
                logging.getLogger(__name__).exception("Cook session sampling failed")
            await asyncio.sleep(2)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        await run_in_threadpool(sessions.initialize)
        await run_in_threadpool(equipment.initialize)
        await run_in_threadpool(probes.initialize)
        task = asyncio.create_task(capture())
        try:
            yield
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            if direct is not None:
                try:
                    await direct.stop()
                except ProviderUnavailable as error:
                    logging.getLogger(__name__).warning("%s", error)

    app = FastAPI(title="ThermIQ", lifespan=lifespan)
    app.include_router(equipment_router(equipment))
    app.include_router(probes_router(probes))
    app.include_router(cook_reports_router(sessions.path))
    app.include_router(alerts_router(latest_snapshot))
    app.include_router(app_updates_router())
    token = os.getenv("THERMIQ_RELAY_TOKEN", "").encode()
    store = None
    simulator = None
    if mode == "simulator":
        scenario = scenario_adapter.validate_python(os.getenv("THERMIQ_SIMULATOR_SCENARIO", "uniform"))
        simulator = SimulatedThermometerProvider(scenario)
    elif direct is None:
        if len(token) < 32:
            raise ValueError("Set THERMIQ_RELAY_TOKEN to a random token of at least 32 bytes")
        retention_hours = parse_retention_hours(os.getenv("THERMIQ_RELAY_RETENTION_HOURS"))
        store = RelayStore(
            os.getenv("THERMIQ_RELAY_DB", "relay.sqlite3"),
            mode == "ble_simulator",
            retention_hours=retention_hours,
        )
        device_id = "simulated-relay" if store.simulated else "ble-relay"
        bearer = HTTPBearer(auto_error=False)

        async def authenticate(credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)]):
            if credentials is None or not compare_digest(credentials.credentials.encode(), token):
                raw_logger.log_relay_rejection(
                    datetime.now(UTC),
                    http_status=401,
                    outcome="unauthorized",
                    device_id=device_id,
                    simulated=store.simulated,
                    detail="Invalid relay credentials",
                )
                raise HTTPException(401, "Invalid relay credentials", {"WWW-Authenticate": "Bearer"})

        @app.post("/api/v1/relay/readings", dependencies=[Depends(authenticate)])
        def ingest_reading(sample: RelaySample) -> dict[str, bool]:
            received_at = datetime.now(UTC)
            if sample.measured_at > received_at + timedelta(seconds=5):
                detail = "Measurement time is ahead of the server clock"
                raw_logger.log_relay_sample(
                    sample,
                    received_at,
                    http_status=422,
                    outcome="clock_ahead",
                    device_id=device_id,
                    detail=detail,
                )
                raise HTTPException(422, detail)
            if sample.simulated != store.simulated:
                detail = "Reading provenance does not match the relay mode"
                raw_logger.log_relay_sample(
                    sample,
                    received_at,
                    http_status=422,
                    outcome="provenance_mismatch",
                    device_id=device_id,
                    detail=detail,
                )
                raise HTTPException(422, detail)
            try:
                stored, standby = store.record_with_status(sample, received_at)
            except SampleConflict as error:
                detail = "Sample ID already belongs to a different reading"
                raw_logger.log_relay_sample(
                    sample,
                    received_at,
                    http_status=409,
                    outcome="conflict",
                    device_id=device_id,
                    detail=detail,
                )
                raise HTTPException(409, detail) from error
            outcome = "standby" if standby else ("stored" if stored else "duplicate_retry")
            raw_logger.log_relay_sample(
                sample,
                received_at,
                http_status=200,
                outcome=outcome,
                device_id=device_id,
                stored=stored,
            )
            if standby:
                return {"stored": False, "standby": True}
            return {"stored": stored}

        @app.post("/api/v1/relay/heartbeat", dependencies=[Depends(authenticate)])
        def ingest_heartbeat(heartbeat: RelayHeartbeat) -> dict[str, Any]:
            if heartbeat.simulated != store.simulated:
                raise HTTPException(422, "Heartbeat provenance does not match the relay mode")
            return store.record_heartbeat(heartbeat, datetime.now(UTC))

        if raw_logger.enabled:
            @app.exception_handler(RequestValidationError)
            async def log_relay_validation_error(request: Request, exc: RequestValidationError):
                if request.url.path == "/api/v1/relay/readings" and request.method == "POST":
                    detail = (
                        "; ".join(err.get("msg", "Validation error") for err in exc.errors()[:3])
                        or "Validation error"
                    )
                    raw_logger.log_relay_rejection(
                        datetime.now(UTC),
                        http_status=422,
                        outcome="validation_error",
                        device_id=device_id,
                        simulated=store.simulated,
                        detail=detail,
                        raw_body=exc.body,
                    )
                return await request_validation_exception_handler(request, exc)

    if direct is not None:
        async def require_dashboard(x_thermiq_local: Annotated[str | None, Header()] = None):
            if x_thermiq_local != "1":
                raise HTTPException(403, "Use the local ThermIQ dashboard to control scanning")

        @app.get("/api/v1/bluetooth/scan")
        async def scan_status():
            return direct.status()

        @app.post("/api/v1/bluetooth/scan", dependencies=[Depends(require_dashboard)])
        async def start_scan():
            try:
                await direct.start()
            except ProviderUnavailable as error:
                raise HTTPException(503, detail=str(error)) from error
            return direct.status()

        @app.delete("/api/v1/bluetooth/scan", dependencies=[Depends(require_dashboard)])
        async def stop_scan():
            try:
                await direct.stop()
            except ProviderUnavailable as error:
                raise HTTPException(503, detail=str(error)) from error
            return direct.status()

    @app.get("/api/access")
    async def access() -> dict[str, bool]:
        return {"read_only": False}

    @app.get("/api/v1/view/active-cook")
    def public_active_cook():
        return sessions.public_active_cook()

    @app.get("/api/health")
    async def health() -> dict[str, Any]:
        payload: dict[str, Any] = {"status": "ok", "telemetry_source": mode}
        if store is not None:
            relay_status = await run_in_threadpool(store.relay_status)
            if relay_status["sources"]:
                payload["relay"] = relay_status
        if debug_flags:
            payload["debug"] = sorted(debug_flags)
            if raw_logger.enabled:
                payload["raw_log_path"] = str(raw_logger.path)
        return payload

    @app.get("/api/v1/telemetry")
    async def telemetry() -> TelemetrySnapshot:
        try:
            return await latest_snapshot()
        except ProviderUnavailable as error:
            raise HTTPException(status_code=503, detail=str(error)) from error

    @app.get("/api/v1/telemetry/history")
    async def telemetry_history(
        window_seconds: Annotated[int, Query(ge=60, le=86400)] = 600,
        include_shaft: bool = False,
    ) -> RelayHistory:
        if store is None:
            return RelayHistory(snapshots=[], bucket_seconds=2, window_seconds=window_seconds)
        def load_history() -> RelayHistory:
            history = store.history(window_seconds, include_shaft=include_shaft)
            if not history.snapshots:
                return history
            return history.model_copy(update={"snapshots": [probes.apply(item) for item in history.snapshots]})
        return await run_in_threadpool(load_history)

    @app.get("/api/v1/sessions")
    def list_sessions() -> list[CookSession]:
        return sessions.list_sessions()

    @app.post("/api/v1/sessions", status_code=201)
    def start_session(request: SessionInput) -> CookSession:
        name = request.name.strip()
        if not name:
            raise HTTPException(422, "Enter a session name")
        try:
            return sessions.start(name, request.equipment_id, mode)
        except EquipmentNotFound as error:
            raise HTTPException(404, "Equipment profile not found") from error
        except ActiveSessionExists as error:
            raise HTTPException(409, "Finish the active cook before starting another") from error

    @app.post("/api/v1/sessions/{session_id}/finish")
    def finish_session(session_id: str) -> CookSession:
        session = sessions.finish(session_id)
        if session is None:
            raise HTTPException(404, "Cook session not found")
        return session

    @app.get("/api/v1/sessions/{session_id}/placements")
    def list_placements(session_id: str) -> list[PlacementEvent]:
        try:
            return sessions.placement_events(session_id)
        except SessionNotFound as error:
            raise HTTPException(404, "Cook session not found") from error

    @app.post("/api/v1/sessions/{session_id}/placements", status_code=201)
    def record_placement(session_id: str, changes: PlacementChanges) -> PlacementEvent:
        try:
            return sessions.record_placement(session_id, changes)
        except SessionNotFound as error:
            raise HTTPException(404, "Cook session not found") from error
        except PlacementConflict as error:
            raise HTTPException(409, str(error)) from error
        except ValidationError as error:
            raise HTTPException(422, error.errors()[0]["msg"]) from error

    @app.get("/api/v1/sessions/{session_id}/history")
    def session_history(
        session_id: str, after: Annotated[int, Query(ge=0)] = 0,
        limit: Annotated[int, Query(ge=1, le=500)] = 500,
    ) -> dict:
        history = sessions.history(session_id, after, limit)
        if history is None:
            raise HTTPException(404, "Cook session not found")
        return history

    return app


def parse_cli_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run the ThermIQ API server.")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=8000, help="Bind port (default: 8000)")
    parser.add_argument("--reload", action="store_true", help="Enable auto-reload for development")
    parser.add_argument(
        "--debug",
        action="append",
        default=[],
        metavar="MODE",
        help="Enable debug mode(s), e.g. --debug storelog",
    )
    parser.add_argument(
        "--raw-log-path",
        default=None,
        help="Override path for raw telemetry JSONL log when --debug storelog is active",
    )
    return parser.parse_args(argv)


def run_cli(argv: list[str] | None = None) -> None:
    import uvicorn

    args = parse_cli_args(argv)
    combined = ",".join(args.debug)
    try:
        flags = parse_debug_flags(combined)
    except ValueError as error:
        raise SystemExit(str(error)) from error
    if flags:
        os.environ["THERMIQ_DEBUG"] = ",".join(sorted(flags))
    if args.raw_log_path:
        os.environ["THERMIQ_RAW_LOG_PATH"] = args.raw_log_path
    uvicorn.run(
        "main:app",
        host=args.host,
        port=args.port,
        reload=args.reload,
        app_dir=str(Path(__file__).resolve().parent),
    )


if __name__ == "__main__":
    run_cli()
else:
    app = create_app()
