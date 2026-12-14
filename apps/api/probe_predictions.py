from contextlib import closing
from datetime import UTC, datetime
from pathlib import Path
import re
import sqlite3
import threading

from fastapi import APIRouter, HTTPException
from pydantic import AwareDatetime, BaseModel, FiniteFloat, Field

from telemetry import TelemetrySnapshot

FOOD_TYPE_PATTERN = re.compile(r"^[a-z][a-z0-9_]{0,39}$")


class ProbePredictionConfig(BaseModel):
    probe_id: str
    food_type: str | None = None
    target_temp_c: FiniteFloat | None = None
    target_ambient_c: FiniteFloat | None = None
    known_thickness_mm: FiniteFloat | None = None
    started_at: AwareDatetime | None = None
    updated_at: AwareDatetime | None = None


class ProbePredictionUpdate(BaseModel):
    food_type: str | None = Field(default=None, max_length=40)
    target_temp_c: FiniteFloat | None = Field(default=None, ge=-100.0, le=1000.0)
    target_ambient_c: FiniteFloat | None = Field(default=None, ge=-100.0, le=1000.0)
    known_thickness_mm: FiniteFloat | None = Field(default=None, ge=5.0, le=300.0)
    started_at: AwareDatetime | None = None
    start_now: bool = False


class StartProbesRequest(BaseModel):
    probe_ids: list[str] = Field(min_length=1, max_length=32)


def _clean_food_type(value: str | None) -> str | None:
    if value is None:
        return None
    cleaned = value.strip().lower()
    if not cleaned:
        return None
    if not FOOD_TYPE_PATTERN.match(cleaned):
        raise ValueError("food_type must be a lowercase identifier (letters, digits, underscores)")
    return cleaned


class ProbePredictionStore:
    def __init__(self, path: str | Path) -> None:
        self.path = Path(path)
        self._lock = threading.Lock()
        self.initialize()

    def _connect(self) -> sqlite3.Connection:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        connection = sqlite3.connect(self.path, timeout=30)
        connection.row_factory = sqlite3.Row
        return connection

    def initialize(self) -> None:
        with self._lock, closing(self._connect()) as connection:
            connection.execute(
                """
                CREATE TABLE IF NOT EXISTS probe_targets (
                    probe_id TEXT PRIMARY KEY,
                    food_type TEXT,
                    target_temp_c REAL,
                    target_ambient_c REAL,
                    known_thickness_mm REAL,
                    started_at TEXT,
                    updated_at TEXT NOT NULL
                )
                """
            )
            cols = {
                row["name"]
                for row in connection.execute("PRAGMA table_info(probe_targets)").fetchall()
            }
            if "food_type" not in cols:
                connection.execute("ALTER TABLE probe_targets ADD COLUMN food_type TEXT")
            if "target_ambient_c" not in cols:
                connection.execute("ALTER TABLE probe_targets ADD COLUMN target_ambient_c REAL")
            if "known_thickness_mm" not in cols:
                connection.execute("ALTER TABLE probe_targets ADD COLUMN known_thickness_mm REAL")
            connection.commit()

    def list_predictions(self) -> list[ProbePredictionConfig]:
        with self._lock, closing(self._connect()) as connection:
            rows = connection.execute(
                """
                SELECT probe_id, food_type, target_temp_c, target_ambient_c, known_thickness_mm, started_at, updated_at
                FROM probe_targets
                ORDER BY probe_id ASC
                """
            ).fetchall()
        return [
            ProbePredictionConfig(
                probe_id=row["probe_id"],
                food_type=row["food_type"],
                target_temp_c=row["target_temp_c"],
                target_ambient_c=row["target_ambient_c"],
                known_thickness_mm=row["known_thickness_mm"],
                started_at=datetime.fromisoformat(row["started_at"]) if row["started_at"] else None,
                updated_at=datetime.fromisoformat(row["updated_at"]) if row["updated_at"] else None,
            )
            for row in rows
        ]

    def update_prediction(
        self, probe_id: str, update: ProbePredictionUpdate
    ) -> ProbePredictionConfig:
        cleaned_id = probe_id.strip()
        if not cleaned_id:
            raise ValueError("probe_id is required")
        now = datetime.now(UTC)
        with self._lock, closing(self._connect()) as connection:
            existing = connection.execute(
                """
                SELECT food_type, target_temp_c, target_ambient_c, known_thickness_mm, started_at
                FROM probe_targets
                WHERE probe_id = ?
                """,
                (cleaned_id,),
            ).fetchone()

            food_type = existing["food_type"] if existing else None
            target_temp_c = existing["target_temp_c"] if existing else None
            target_ambient_c = existing["target_ambient_c"] if existing else None
            known_thickness_mm = existing["known_thickness_mm"] if existing else None
            started_at = (
                datetime.fromisoformat(existing["started_at"])
                if existing and existing["started_at"]
                else None
            )

            fields = update.model_fields_set
            if "food_type" in fields:
                food_type = _clean_food_type(update.food_type)
            if "target_temp_c" in fields:
                target_temp_c = update.target_temp_c
            if "target_ambient_c" in fields:
                target_ambient_c = update.target_ambient_c
            if "known_thickness_mm" in fields:
                known_thickness_mm = (
                    round(float(update.known_thickness_mm), 2)
                    if update.known_thickness_mm is not None
                    else None
                )
            if update.start_now:
                started_at = now
            elif "started_at" in fields:
                started_at = update.started_at.astimezone(UTC) if update.started_at else None

            connection.execute(
                """
                INSERT INTO probe_targets (
                    probe_id, food_type, target_temp_c, target_ambient_c, known_thickness_mm, started_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(probe_id) DO UPDATE SET
                    food_type = excluded.food_type,
                    target_temp_c = excluded.target_temp_c,
                    target_ambient_c = excluded.target_ambient_c,
                    known_thickness_mm = excluded.known_thickness_mm,
                    started_at = excluded.started_at,
                    updated_at = excluded.updated_at
                """,
                (
                    cleaned_id,
                    food_type,
                    target_temp_c,
                    target_ambient_c,
                    known_thickness_mm,
                    started_at.isoformat() if started_at else None,
                    now.isoformat(),
                ),
            )
            connection.commit()
        return ProbePredictionConfig(
            probe_id=cleaned_id,
            food_type=food_type,
            target_temp_c=target_temp_c,
            target_ambient_c=target_ambient_c,
            known_thickness_mm=known_thickness_mm,
            started_at=started_at,
            updated_at=now,
        )

    def start_probes_now(self, probe_ids: list[str]) -> list[ProbePredictionConfig]:
        now = datetime.now(UTC)
        results: list[ProbePredictionConfig] = []
        with self._lock, closing(self._connect()) as connection:
            for raw_id in probe_ids:
                probe_id = raw_id.strip()
                if not probe_id:
                    continue
                existing = connection.execute(
                    """
                    SELECT food_type, target_temp_c, target_ambient_c, known_thickness_mm
                    FROM probe_targets
                    WHERE probe_id = ?
                    """,
                    (probe_id,),
                ).fetchone()
                food_type = existing["food_type"] if existing else None
                target_temp_c = existing["target_temp_c"] if existing else None
                target_ambient_c = existing["target_ambient_c"] if existing else None
                known_thickness_mm = existing["known_thickness_mm"] if existing else None
                connection.execute(
                    """
                    INSERT INTO probe_targets (
                        probe_id, food_type, target_temp_c, target_ambient_c, known_thickness_mm, started_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(probe_id) DO UPDATE SET
                        started_at = excluded.started_at,
                        updated_at = excluded.updated_at
                    """,
                    (
                        probe_id,
                        food_type,
                        target_temp_c,
                        target_ambient_c,
                        known_thickness_mm,
                        now.isoformat(),
                        now.isoformat(),
                    ),
                )
                results.append(
                    ProbePredictionConfig(
                        probe_id=probe_id,
                        food_type=food_type,
                        target_temp_c=target_temp_c,
                        target_ambient_c=target_ambient_c,
                        known_thickness_mm=known_thickness_mm,
                        started_at=now,
                        updated_at=now,
                    )
                )
            connection.commit()
        return results

    def apply(self, snapshot: TelemetrySnapshot) -> TelemetrySnapshot:
        by_id = {cfg.probe_id: cfg for cfg in self.list_predictions()}
        if not by_id:
            return snapshot
        enriched = []
        for probe in snapshot.probes:
            cfg = by_id.get(probe.id)
            if cfg is None:
                enriched.append(probe)
            else:
                enriched.append(
                    probe.model_copy(
                        update={
                            "food_type": cfg.food_type,
                            "target_temp_c": cfg.target_temp_c,
                            "target_ambient_c": cfg.target_ambient_c,
                            "known_thickness_mm": cfg.known_thickness_mm,
                            "prediction_started_at": cfg.started_at,
                        }
                    )
                )
        return snapshot.model_copy(update={"probes": enriched})


def probe_predictions_router(store: ProbePredictionStore) -> APIRouter:
    router = APIRouter(prefix="/api/v1/probes", tags=["probes"])

    @router.get("/predictions")
    def list_predictions() -> list[ProbePredictionConfig]:
        return store.list_predictions()

    @router.post("/predictions/start")
    def start_predictions(request: StartProbesRequest) -> list[ProbePredictionConfig]:
        return store.start_probes_now(request.probe_ids)

    @router.put("/{probe_id}/prediction")
    def update_prediction(
        probe_id: str, update: ProbePredictionUpdate
    ) -> ProbePredictionConfig:
        try:
            return store.update_prediction(probe_id, update)
        except ValueError as error:
            raise HTTPException(422, str(error)) from error

    return router
