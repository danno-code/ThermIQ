import json
import sqlite3
from contextlib import closing
from datetime import UTC, datetime
from typing import Annotated

from fastapi import APIRouter, HTTPException
from pydantic import AwareDatetime, BaseModel, Field, FiniteFloat, StringConstraints

from telemetry import CookMilestone, TelemetrySnapshot

ProbeText = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=100)]
FoodTypeSlug = Annotated[str, StringConstraints(strip_whitespace=True, pattern=r"^[a-z][a-z0-9_]{0,39}$")]
TargetTemperature = Annotated[FiniteFloat, Field(ge=-100, le=1000)]
KnownThicknessMm = Annotated[FiniteFloat, Field(ge=5, le=300)]


class ProbePreference(BaseModel):
    probe_id: ProbeText
    name: ProbeText
    sort_order: int = Field(default=0, ge=0, le=1000)


class ProbePredictionUpdate(BaseModel):
    food_type: FoodTypeSlug | None = None
    target_temp_c: TargetTemperature | None = None
    target_ambient_c: TargetTemperature | None = None
    known_thickness_mm: KnownThicknessMm | None = None
    started_at: AwareDatetime | None = None
    start_now: bool = False
    resting_started_at: AwareDatetime | None = None
    rest_now: bool = False
    min_ambient_c: TargetTemperature | None = None
    max_ambient_c: TargetTemperature | None = None
    milestones: Annotated[list[CookMilestone], Field(max_length=12)] | None = None


class ProbePredictionStartRequest(BaseModel):
    probe_ids: Annotated[list[ProbeText], Field(min_length=1, max_length=32)]
    started_at: AwareDatetime | None = None


class ProbePredictionState(BaseModel):
    probe_id: ProbeText
    food_type: FoodTypeSlug | None = None
    target_temp_c: TargetTemperature | None = None
    target_ambient_c: TargetTemperature | None = None
    known_thickness_mm: KnownThicknessMm | None = None
    started_at: AwareDatetime | None = None
    resting_started_at: AwareDatetime | None = None
    min_ambient_c: TargetTemperature | None = None
    max_ambient_c: TargetTemperature | None = None
    milestones: list[CookMilestone] = Field(default_factory=list)


def _decode_milestones(raw: str | None) -> list[CookMilestone]:
    if not raw:
        return []
    try:
        items = json.loads(raw)
        if not isinstance(items, list):
            return []
        return [CookMilestone.model_validate(item) for item in items]
    except Exception:
        return []


def _encode_milestones(items: list[CookMilestone]) -> str | None:
    if not items:
        return None
    return json.dumps([item.model_dump(mode="json") for item in items], separators=(",", ":"))


class ProbeStore:
    def __init__(self, path: str):
        self.path = path

    def initialize(self):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS probe_preferences (
                    probe_id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    sort_order INTEGER NOT NULL
                )
            """)
            db.execute("""
                CREATE TABLE IF NOT EXISTS probe_targets (
                    probe_id TEXT PRIMARY KEY,
                    target_temp_c REAL,
                    started_at TEXT,
                    food_type TEXT,
                    target_ambient_c REAL,
                    known_thickness_mm REAL,
                    resting_started_at TEXT,
                    min_ambient_c REAL,
                    max_ambient_c REAL,
                    milestones_json TEXT
                )
            """)
            columns = {row[1] for row in db.execute("PRAGMA table_info(probe_targets)").fetchall()}
            if "started_at" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN started_at TEXT")
            if "food_type" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN food_type TEXT")
            if "target_ambient_c" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN target_ambient_c REAL")
            if "known_thickness_mm" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN known_thickness_mm REAL")
            if "resting_started_at" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN resting_started_at TEXT")
            if "min_ambient_c" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN min_ambient_c REAL")
            if "max_ambient_c" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN max_ambient_c REAL")
            if "milestones_json" not in columns:
                db.execute("ALTER TABLE probe_targets ADD COLUMN milestones_json TEXT")

    def list_preferences(self) -> list[ProbePreference]:
        with closing(sqlite3.connect(self.path)) as db:
            exists = db.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'probe_preferences'"
            ).fetchone()
            if not exists:
                return []
            return [
                ProbePreference(probe_id=probe_id, name=name, sort_order=sort_order)
                for probe_id, name, sort_order in db.execute(
                    "SELECT probe_id, name, sort_order FROM probe_preferences ORDER BY sort_order ASC, probe_id ASC"
                )
            ]

    def list_predictions(self) -> dict[str, ProbePredictionState]:
        with closing(sqlite3.connect(self.path)) as db:
            exists = db.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'probe_targets'"
            ).fetchone()
            if not exists:
                return {}
            columns = {row[1] for row in db.execute("PRAGMA table_info(probe_targets)").fetchall()}
            started_expr = "started_at" if "started_at" in columns else "NULL"
            food_expr = "food_type" if "food_type" in columns else "NULL"
            ambient_expr = "target_ambient_c" if "target_ambient_c" in columns else "NULL"
            thickness_expr = "known_thickness_mm" if "known_thickness_mm" in columns else "NULL"
            resting_expr = "resting_started_at" if "resting_started_at" in columns else "NULL"
            min_amb_expr = "min_ambient_c" if "min_ambient_c" in columns else "NULL"
            max_amb_expr = "max_ambient_c" if "max_ambient_c" in columns else "NULL"
            milestones_expr = "milestones_json" if "milestones_json" in columns else "NULL"
            rows = db.execute(
                f"SELECT probe_id, target_temp_c, {started_expr}, {food_expr}, {ambient_expr}, {thickness_expr}, "
                f"{resting_expr}, {min_amb_expr}, {max_amb_expr}, {milestones_expr} "
                "FROM probe_targets ORDER BY probe_id ASC"
            ).fetchall()
            return {
                probe_id: ProbePredictionState(
                    probe_id=probe_id,
                    food_type=None if not food_type or food_type == "general" else str(food_type),
                    target_temp_c=None if target_temp_c is None else float(target_temp_c),
                    target_ambient_c=None if target_ambient_c is None else float(target_ambient_c),
                    known_thickness_mm=None if known_thickness_mm is None else float(known_thickness_mm),
                    started_at=None if started_at is None else datetime.fromisoformat(started_at).astimezone(UTC),
                    resting_started_at=None if resting_started_at is None else datetime.fromisoformat(resting_started_at).astimezone(UTC),
                    min_ambient_c=None if min_ambient_c is None else float(min_ambient_c),
                    max_ambient_c=None if max_ambient_c is None else float(max_ambient_c),
                    milestones=_decode_milestones(milestones_json),
                )
                for (
                    probe_id, target_temp_c, started_at, food_type, target_ambient_c,
                    known_thickness_mm, resting_started_at, min_ambient_c, max_ambient_c, milestones_json,
                ) in rows
            }

    def has_active_cooks(self) -> bool:
        with closing(sqlite3.connect(self.path)) as db:
            exists = db.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'probe_targets'"
            ).fetchone()
            if not exists:
                return False
            row = db.execute(
                "SELECT 1 FROM probe_targets WHERE started_at IS NOT NULL LIMIT 1"
            ).fetchone()
            return row is not None

    def update_prediction(self, probe_id: str, update: ProbePredictionUpdate) -> ProbePredictionState:
        cleaned = probe_id.strip()
        if not cleaned or len(cleaned) > 100:
            raise HTTPException(422, "Invalid probe identifier")
        self.initialize()
        with closing(sqlite3.connect(self.path)) as db, db:
            existing = db.execute(
                "SELECT target_temp_c, started_at, food_type, target_ambient_c, known_thickness_mm, "
                "resting_started_at, min_ambient_c, max_ambient_c, milestones_json "
                "FROM probe_targets WHERE probe_id = ?",
                (cleaned,),
            ).fetchone()
            target_c: float | None = None if existing is None or existing[0] is None else float(existing[0])
            started_iso: str | None = None if existing is None else existing[1]
            food_type: str | None = None if existing is None or not existing[2] else str(existing[2])
            ambient_c: float | None = None if existing is None or existing[3] is None else float(existing[3])
            thickness_mm: float | None = None if existing is None or existing[4] is None else float(existing[4])
            resting_iso: str | None = None if existing is None else existing[5]
            min_ambient_c: float | None = None if existing is None or existing[6] is None else float(existing[6])
            max_ambient_c: float | None = None if existing is None or existing[7] is None else float(existing[7])
            milestones: list[CookMilestone] = [] if existing is None else _decode_milestones(existing[8])

            if "food_type" in update.model_fields_set:
                food_type = None if not update.food_type or update.food_type == "general" else update.food_type
            if "target_temp_c" in update.model_fields_set:
                target_c = None if update.target_temp_c is None else round(float(update.target_temp_c), 2)
            if "target_ambient_c" in update.model_fields_set:
                ambient_c = None if update.target_ambient_c is None else round(float(update.target_ambient_c), 2)
            if "known_thickness_mm" in update.model_fields_set:
                thickness_mm = None if update.known_thickness_mm is None else round(float(update.known_thickness_mm), 2)
            if "min_ambient_c" in update.model_fields_set:
                min_ambient_c = None if update.min_ambient_c is None else round(float(update.min_ambient_c), 2)
            if "max_ambient_c" in update.model_fields_set:
                max_ambient_c = None if update.max_ambient_c is None else round(float(update.max_ambient_c), 2)
            if min_ambient_c is not None and max_ambient_c is not None and min_ambient_c >= max_ambient_c:
                raise HTTPException(422, "Minimum cooker temperature must be below maximum")
            if "milestones" in update.model_fields_set:
                incoming = update.milestones or []
                seen_ids: set[str] = set()
                for item in incoming:
                    if item.id in seen_ids:
                        raise HTTPException(422, "Milestone identifiers must be unique")
                    seen_ids.add(item.id)
                milestones = incoming

            cleared_started = "started_at" in update.model_fields_set and update.started_at is None
            explicit_resting = update.rest_now or "resting_started_at" in update.model_fields_set

            if update.start_now:
                started_iso = datetime.now(UTC).isoformat()
                if not explicit_resting:
                    resting_iso = None
            elif "started_at" in update.model_fields_set:
                if update.started_at is None:
                    started_iso = None
                    resting_iso = None
                else:
                    started_iso = update.started_at.astimezone(UTC).isoformat()
                    if not explicit_resting:
                        resting_iso = None

            if update.rest_now:
                now_iso = datetime.now(UTC).isoformat()
                resting_iso = now_iso
                if started_iso is None:
                    started_iso = now_iso
            elif "resting_started_at" in update.model_fields_set and not cleared_started:
                if update.resting_started_at is None:
                    resting_iso = None
                else:
                    resting_iso = update.resting_started_at.astimezone(UTC).isoformat()
                    if started_iso is None:
                        started_iso = resting_iso

            if (
                target_c is None
                and started_iso is None
                and resting_iso is None
                and food_type is None
                and ambient_c is None
                and thickness_mm is None
                and min_ambient_c is None
                and max_ambient_c is None
                and not milestones
            ):
                db.execute("DELETE FROM probe_targets WHERE probe_id = ?", (cleaned,))
            else:
                db.execute(
                    """
                    INSERT INTO probe_targets(
                        probe_id, target_temp_c, started_at, food_type, target_ambient_c, known_thickness_mm,
                        resting_started_at, min_ambient_c, max_ambient_c, milestones_json
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(probe_id) DO UPDATE SET
                        target_temp_c = excluded.target_temp_c,
                        started_at = excluded.started_at,
                        food_type = excluded.food_type,
                        target_ambient_c = excluded.target_ambient_c,
                        known_thickness_mm = excluded.known_thickness_mm,
                        resting_started_at = excluded.resting_started_at,
                        min_ambient_c = excluded.min_ambient_c,
                        max_ambient_c = excluded.max_ambient_c,
                        milestones_json = excluded.milestones_json
                    """,
                    (
                        cleaned, target_c, started_iso, food_type, ambient_c, thickness_mm,
                        resting_iso, min_ambient_c, max_ambient_c, _encode_milestones(milestones),
                    ),
                )
        return ProbePredictionState(
            probe_id=cleaned,
            food_type=food_type,
            target_temp_c=target_c,
            target_ambient_c=ambient_c,
            known_thickness_mm=thickness_mm,
            started_at=None if started_iso is None else datetime.fromisoformat(started_iso).astimezone(UTC),
            resting_started_at=None if resting_iso is None else datetime.fromisoformat(resting_iso).astimezone(UTC),
            min_ambient_c=min_ambient_c,
            max_ambient_c=max_ambient_c,
            milestones=milestones,
        )

    def start_predictions(
        self, probe_ids: list[str], started_at: datetime | None = None
    ) -> list[ProbePredictionState]:
        cleaned_ids: list[str] = []
        seen: set[str] = set()
        for raw_id in probe_ids:
            cleaned = raw_id.strip()
            if not cleaned or len(cleaned) > 100:
                raise HTTPException(422, "Invalid probe identifier")
            if cleaned not in seen:
                seen.add(cleaned)
                cleaned_ids.append(cleaned)
        timestamp = (started_at or datetime.now(UTC)).astimezone(UTC)
        started_iso = timestamp.isoformat()
        self.initialize()
        results: list[ProbePredictionState] = []
        with closing(sqlite3.connect(self.path)) as db, db:
            for cleaned in cleaned_ids:
                existing = db.execute(
                    "SELECT target_temp_c, food_type, target_ambient_c, known_thickness_mm, "
                    "min_ambient_c, max_ambient_c, milestones_json "
                    "FROM probe_targets WHERE probe_id = ?",
                    (cleaned,),
                ).fetchone()
                target_c = None if existing is None or existing[0] is None else float(existing[0])
                food_type = None if existing is None or not existing[1] or existing[1] == "general" else str(existing[1])
                ambient_c = None if existing is None or existing[2] is None else float(existing[2])
                thickness_mm = None if existing is None or existing[3] is None else float(existing[3])
                min_ambient_c = None if existing is None or existing[4] is None else float(existing[4])
                max_ambient_c = None if existing is None or existing[5] is None else float(existing[5])
                milestones_json = None if existing is None else existing[6]
                db.execute(
                    """
                    INSERT INTO probe_targets(
                        probe_id, target_temp_c, started_at, food_type, target_ambient_c, known_thickness_mm,
                        resting_started_at, min_ambient_c, max_ambient_c, milestones_json
                    )
                    VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                    ON CONFLICT(probe_id) DO UPDATE SET
                        started_at = excluded.started_at,
                        resting_started_at = NULL
                    """,
                    (
                        cleaned, target_c, started_iso, food_type, ambient_c, thickness_mm,
                        min_ambient_c, max_ambient_c, milestones_json,
                    ),
                )
                results.append(
                    ProbePredictionState(
                        probe_id=cleaned,
                        food_type=food_type,
                        target_temp_c=target_c,
                        target_ambient_c=ambient_c,
                        known_thickness_mm=thickness_mm,
                        started_at=timestamp,
                        resting_started_at=None,
                        min_ambient_c=min_ambient_c,
                        max_ambient_c=max_ambient_c,
                        milestones=_decode_milestones(milestones_json),
                    )
                )
        return results

    def replace(self, items: list[ProbePreference]) -> list[ProbePreference]:
        if len({item.probe_id for item in items}) != len(items):
            raise HTTPException(422, "Probe identifiers must be unique")
        ordered = [
            ProbePreference(probe_id=item.probe_id, name=item.name, sort_order=index)
            for index, item in enumerate(items)
        ]
        self.initialize()
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("DELETE FROM probe_preferences")
            db.executemany(
                "INSERT INTO probe_preferences(probe_id, name, sort_order) VALUES (?, ?, ?)",
                [(item.probe_id, item.name, item.sort_order) for item in ordered],
            )
        return ordered

    def apply(self, snapshot: TelemetrySnapshot) -> TelemetrySnapshot:
        preferences = self.list_preferences()
        predictions = self.list_predictions()
        if not preferences and not predictions:
            return snapshot
        by_id = {item.probe_id: item for item in preferences}
        fallback_rank = len(preferences)
        ordered = [
            probe.model_copy(update={
                "name": by_id[probe.id].name if probe.id in by_id else probe.name,
                "food_type": predictions[probe.id].food_type if probe.id in predictions else None,
                "target_temp_c": predictions[probe.id].target_temp_c if probe.id in predictions else None,
                "target_ambient_c": predictions[probe.id].target_ambient_c if probe.id in predictions else None,
                "known_thickness_mm": predictions[probe.id].known_thickness_mm if probe.id in predictions else None,
                "prediction_started_at": predictions[probe.id].started_at if probe.id in predictions else None,
                "resting_started_at": predictions[probe.id].resting_started_at if probe.id in predictions else None,
                "min_ambient_c": predictions[probe.id].min_ambient_c if probe.id in predictions else None,
                "max_ambient_c": predictions[probe.id].max_ambient_c if probe.id in predictions else None,
                "milestones": predictions[probe.id].milestones if probe.id in predictions else [],
            })
            for _, probe in sorted(
                enumerate(snapshot.probes),
                key=lambda entry: (
                    by_id[entry[1].id].sort_order if entry[1].id in by_id else fallback_rank,
                    entry[0],
                ),
            )
        ]
        return snapshot.model_copy(update={"probes": ordered})


def probes_router(store: ProbeStore) -> APIRouter:
    router = APIRouter(prefix="/api/v1/probes", tags=["probes"])

    @router.get("")
    def list_probes() -> list[ProbePreference]:
        return store.list_preferences()

    @router.put("")
    def save_probes(items: Annotated[list[ProbePreference], Field(max_length=32)]) -> list[ProbePreference]:
        return store.replace(items)

    @router.get("/predictions")
    def list_predictions() -> dict[str, ProbePredictionState]:
        return store.list_predictions()

    @router.post("/predictions/start")
    def start_predictions(request: ProbePredictionStartRequest) -> list[ProbePredictionState]:
        return store.start_predictions(request.probe_ids, request.started_at)

    @router.put("/{probe_id}/prediction")
    def save_prediction(probe_id: str, update: ProbePredictionUpdate) -> ProbePredictionState:
        return store.update_prediction(probe_id, update)

    return router
