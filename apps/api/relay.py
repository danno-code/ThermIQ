import hashlib
import json
import sqlite3
from contextlib import closing
from datetime import UTC, datetime, timedelta
from typing import Annotated
from uuid import UUID

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator

from providers import ProviderUnavailable
from telemetry import Probe, SensorReading, TelemetrySnapshot

EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
CHANNEL_NAMES = (
    "food_temperature",
    "ambient_temperature",
    "probe_tip_1_temperature",
    "probe_tip_2_temperature",
    "probe_tip_3_temperature",
    "probe_tip_4_temperature",
    "battery_percent",
    "soc_temperature",
)
CHANNEL_INDEX = {name: idx for idx, name in enumerate(CHANNEL_NAMES)}


def _to_us(dt: datetime) -> int:
    delta = dt.astimezone(UTC) - EPOCH
    return (delta.days * 86_400 + delta.seconds) * 1_000_000 + delta.microseconds


def _from_us(us: int) -> datetime:
    return EPOCH + timedelta(microseconds=us)


Temperature = Annotated[float, Field(strict=True, ge=-100, le=1000)]
Battery = Annotated[float, Field(strict=True, ge=0, le=100)]
CHANNELS = {
    "food_temperature": ("food_core", None),
    "ambient_temperature": ("ambient", None),
    **{f"probe_tip_{i}_temperature": ("internal_shaft", i - 1) for i in range(1, 5)},
    "battery_percent": ("battery", None),
    "soc_temperature": ("device_diagnostic", None),
}


class RelayValues(BaseModel):
    model_config = ConfigDict(extra="forbid")
    food_temperature: Temperature | None = None
    ambient_temperature: Temperature | None = None
    probe_tip_1_temperature: Temperature | None = None
    probe_tip_2_temperature: Temperature | None = None
    probe_tip_3_temperature: Temperature | None = None
    probe_tip_4_temperature: Temperature | None = None
    battery_percent: Battery | None = None
    soc_temperature: Temperature | None = None

    @model_validator(mode="after")
    def require_channel(self):
        if not self.model_fields_set:
            raise ValueError("At least one channel is required")
        return self


class RelaySample(BaseModel):
    model_config = ConfigDict(extra="forbid")
    sample_id: UUID
    probe_id: Annotated[str, Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$")]
    measured_at: AwareDatetime
    simulated: bool = False
    values: RelayValues


class SampleConflict(Exception):
    """A retry changed an already stored sample."""


class RelayStore:
    def __init__(self, path: str, simulated: bool):
        self.path = path
        self.simulated = simulated
        migrated = False
        with closing(sqlite3.connect(path)) as db:
            with db:
                db.executescript("""
                    PRAGMA journal_mode = WAL;
                    PRAGMA synchronous = NORMAL;
                    CREATE TABLE IF NOT EXISTS relay_probes (
                        id INTEGER PRIMARY KEY,
                        probe_id TEXT NOT NULL UNIQUE
                    );
                    CREATE TABLE IF NOT EXISTS relay_packets (
                        sample_id BLOB PRIMARY KEY,
                        simulated INTEGER NOT NULL,
                        probe_pk INTEGER NOT NULL,
                        measured_us INTEGER NOT NULL,
                        received_us INTEGER NOT NULL,
                        payload_hash BLOB NOT NULL,
                        present_mask INTEGER NOT NULL,
                        food_temperature REAL,
                        ambient_temperature REAL,
                        probe_tip_1_temperature REAL,
                        probe_tip_2_temperature REAL,
                        probe_tip_3_temperature REAL,
                        probe_tip_4_temperature REAL,
                        battery_percent REAL,
                        soc_temperature REAL
                    ) WITHOUT ROWID;
                    CREATE INDEX IF NOT EXISTS relay_packets_measured
                        ON relay_packets(measured_us);
                    CREATE INDEX IF NOT EXISTS relay_packets_history
                        ON relay_packets(simulated, measured_us)
                        WHERE food_temperature IS NOT NULL OR ambient_temperature IS NOT NULL;
                    CREATE TABLE IF NOT EXISTS relay_latest_state (
                        simulated INTEGER NOT NULL,
                        probe_pk INTEGER NOT NULL,
                        channel_idx INTEGER NOT NULL,
                        sample_id BLOB NOT NULL,
                        measured_us INTEGER NOT NULL,
                        received_us INTEGER NOT NULL,
                        value REAL,
                        PRIMARY KEY (simulated, probe_pk, channel_idx)
                    ) WITHOUT ROWID;
                """)
                migrated = self._migrate_legacy_tables(db)
            if migrated:
                db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                db.execute("VACUUM")

    def _migrate_legacy_tables(self, db: sqlite3.Connection) -> bool:
        has_legacy = db.execute(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'relay_values'"
        ).fetchone()
        if not has_legacy:
            return False

        payload_hashes: dict[str, bytes] = {}
        has_samples = db.execute(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'relay_samples'"
        ).fetchone()
        if has_samples:
            for sample_id, payload in db.execute("SELECT id, payload FROM relay_samples"):
                payload_hashes[sample_id] = hashlib.sha256(payload.encode("utf-8")).digest()

        grouped: dict[str, list[object]] = {}
        probe_pks: dict[str, int] = {}

        def get_probe_pk(probe_id: str) -> int:
            pk = probe_pks.get(probe_id)
            if pk is None:
                db.execute("INSERT OR IGNORE INTO relay_probes (probe_id) VALUES (?)", (probe_id,))
                pk, = db.execute("SELECT id FROM relay_probes WHERE probe_id = ?", (probe_id,)).fetchone()
                probe_pks[probe_id] = pk
            return pk

        rows = db.execute(
            "SELECT sample_id, simulated, probe_id, channel, measured_at, received_at, value FROM relay_values"
        ).fetchall()
        for sample_id, simulated, probe_id, channel, measured, received, value in rows:
            idx = CHANNEL_INDEX.get(channel)
            if idx is None:
                continue
            entry = grouped.get(sample_id)
            if entry is None:
                sample_bytes = UUID(sample_id).bytes
                probe_pk = get_probe_pk(probe_id)
                measured_us = _to_us(datetime.fromisoformat(measured))
                received_us = _to_us(datetime.fromisoformat(received))
                payload_hash = payload_hashes.get(
                    sample_id, hashlib.sha256(sample_id.encode("utf-8")).digest()
                )
                entry = [
                    sample_bytes, int(bool(simulated)), probe_pk, measured_us, received_us,
                    payload_hash, 0, None, None, None, None, None, None, None, None,
                ]
                grouped[sample_id] = entry
            entry[6] = int(entry[6]) | (1 << idx)
            entry[7 + idx] = value

        if grouped:
            db.executemany(
                """
                INSERT INTO relay_packets (
                    sample_id, simulated, probe_pk, measured_us, received_us, payload_hash, present_mask,
                    food_temperature, ambient_temperature,
                    probe_tip_1_temperature, probe_tip_2_temperature,
                    probe_tip_3_temperature, probe_tip_4_temperature,
                    battery_percent, soc_temperature
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(sample_id) DO NOTHING
                """,
                list(grouped.values()),
            )
            latest_rows = []
            for entry in grouped.values():
                sample_bytes, simulated, probe_pk, measured_us, received_us = entry[:5]
                mask = int(entry[6])
                for idx in range(len(CHANNEL_NAMES)):
                    if mask & (1 << idx):
                        latest_rows.append(
                            (simulated, probe_pk, idx, sample_bytes, measured_us, received_us, entry[7 + idx])
                        )
            db.executemany(
                """
                INSERT INTO relay_latest_state (
                    simulated, probe_pk, channel_idx, sample_id, measured_us, received_us, value
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(simulated, probe_pk, channel_idx) DO UPDATE SET
                    sample_id = excluded.sample_id,
                    measured_us = excluded.measured_us,
                    received_us = excluded.received_us,
                    value = excluded.value
                WHERE (excluded.measured_us, excluded.received_us, excluded.sample_id)
                   >= (relay_latest_state.measured_us, relay_latest_state.received_us, relay_latest_state.sample_id)
                """,
                latest_rows,
            )

        # Commit and checkpoint between the insert and each DROP TABLE so WAL stays small on tight tmpfs mounts.
        db.commit()
        db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        with db:
            db.execute("DROP TABLE IF EXISTS relay_values")
        db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        with db:
            db.execute("DROP TABLE IF EXISTS relay_samples")
        return True

    def record(self, sample: RelaySample, received_at: datetime) -> bool:
        fields = sample.values.model_dump(exclude_unset=True)
        measured_at = sample.measured_at.astimezone(UTC)
        sample_bytes = sample.sample_id.bytes
        payload = json.dumps(
            {**sample.model_dump(mode="json", exclude={"values", "measured_at"}),
             "measured_at": measured_at.isoformat(), "values": fields},
            sort_keys=True,
        )
        payload_hash = hashlib.sha256(payload.encode("utf-8")).digest()
        measured_us = _to_us(measured_at)
        received_us = _to_us(received_at)

        present_mask = 0
        values: list[float | None] = [None] * len(CHANNEL_NAMES)
        for channel, value in fields.items():
            idx = CHANNEL_INDEX[channel]
            present_mask |= 1 << idx
            values[idx] = value

        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("INSERT OR IGNORE INTO relay_probes (probe_id) VALUES (?)", (sample.probe_id,))
            probe_pk, = db.execute("SELECT id FROM relay_probes WHERE probe_id = ?", (sample.probe_id,)).fetchone()
            result = db.execute(
                """
                INSERT INTO relay_packets (
                    sample_id, simulated, probe_pk, measured_us, received_us, payload_hash, present_mask,
                    food_temperature, ambient_temperature,
                    probe_tip_1_temperature, probe_tip_2_temperature,
                    probe_tip_3_temperature, probe_tip_4_temperature,
                    battery_percent, soc_temperature
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(sample_id) DO NOTHING
                """,
                (
                    sample_bytes, int(sample.simulated), probe_pk,
                    measured_us, received_us, payload_hash, present_mask, *values,
                ),
            )
            if not result.rowcount:
                existing, = db.execute(
                    "SELECT payload_hash FROM relay_packets WHERE sample_id = ?", (sample_bytes,)
                ).fetchone()
                if bytes(existing) != payload_hash:
                    raise SampleConflict
                return False

            db.executemany(
                """
                INSERT INTO relay_latest_state (
                    simulated, probe_pk, channel_idx, sample_id, measured_us, received_us, value
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(simulated, probe_pk, channel_idx) DO UPDATE SET
                    sample_id = excluded.sample_id,
                    measured_us = excluded.measured_us,
                    received_us = excluded.received_us,
                    value = excluded.value
                WHERE (excluded.measured_us, excluded.received_us, excluded.sample_id)
                   >= (relay_latest_state.measured_us, relay_latest_state.received_us, relay_latest_state.sample_id)
                """,
                [
                    (
                        int(sample.simulated), probe_pk, CHANNEL_INDEX[channel],
                        sample_bytes, measured_us, received_us, value,
                    )
                    for channel, value in fields.items()
                ],
            )
        return True

    def latest_snapshot(self) -> TelemetrySnapshot:
        now = datetime.now(UTC)
        with closing(sqlite3.connect(self.path)) as db:
            rows = db.execute("""
                SELECT p.probe_id, s.channel_idx, s.measured_us, s.received_us, s.value
                FROM relay_latest_state AS s
                JOIN relay_probes AS p ON p.id = s.probe_pk
                WHERE s.simulated = ?
            """, (int(self.simulated),)).fetchall()
        if not rows:
            raise ProviderUnavailable("Waiting for BLE relay readings.")
        rows.sort(key=lambda row: (row[0], CHANNEL_NAMES[row[1]]))
        device = "simulated-relay" if self.simulated else "ble-relay"
        source = "simulator" if self.simulated else "ble"
        probes = {}
        readings = []
        for probe_id, channel_idx, measured_us, received_us, value in rows:
            channel = CHANNEL_NAMES[channel_idx]
            probes[probe_id] = Probe(id=probe_id, name=probe_id)
            kind, index = CHANNELS[channel]
            measured_at = _from_us(measured_us)
            quality = "missing" if value is None else "valid"
            if value is not None and now - measured_at > timedelta(seconds=30):
                quality = "stale"
            readings.append(SensorReading(
                device_id=device, probe_id=probe_id, sensor_id=f"{probe_id}/{channel}",
                sensor_type=kind, sensor_index=index,
                temperature_c=value if kind != "battery" else None,
                battery_percent=value if kind == "battery" else None,
                measured_at=measured_at, received_at=_from_us(received_us),
                source=source, quality=quality, simulated=self.simulated,
            ))
        return TelemetrySnapshot(
            source=source, device_id=device, probes=list(probes.values()),
            readings=readings, observed_at=max(reading.measured_at for reading in readings),
        )
