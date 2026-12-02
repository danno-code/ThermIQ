from contextlib import closing
from datetime import UTC, datetime, timedelta
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch
from uuid import UUID, uuid4

from httpx import ASGITransport, AsyncClient

from main import create_app


class RelayTests(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        directory = self.enterContext(TemporaryDirectory())
        self.token = "test-only-token-" * 3
        self.headers = {"Authorization": f"Bearer {self.token}"}
        self.enterContext(patch.dict("os.environ", {
            "THERMIQ_RELAY_TOKEN": self.token,
            "THERMIQ_RELAY_DB": str(Path(directory) / "relay.sqlite3"),
        }))
        self.client = await self.enterAsyncContext(self.client_for("ble_simulator"))
        self.payload = {
            "sample_id": str(uuid4()),
            "probe_id": "probe-1",
            "measured_at": datetime.now(UTC).isoformat(),
            "simulated": True,
            "values": {"food_temperature": 60, "battery_percent": 85},
        }

    def client_for(self, mode):
        return AsyncClient(transport=ASGITransport(app=create_app(mode)), base_url="http://test")

    async def post(self, payload=None):
        return await self.client.post(
            "/api/v1/relay/readings", json=payload or self.payload, headers=self.headers,
        )

    async def test_authentication_and_empty_feed(self):
        response = await self.client.post("/api/v1/relay/readings", json=self.payload)
        self.assertEqual(response.status_code, 401)
        self.assertEqual((await self.client.get("/api/v1/telemetry")).status_code, 503)

    async def test_ingestion_persists_and_retries_are_idempotent(self):
        self.assertEqual((await self.post()).json(), {"stored": True})
        self.assertEqual((await self.post()).json(), {"stored": False})
        changed = {**self.payload, "values": {"food_temperature": 70}}
        self.assertEqual((await self.post(changed)).status_code, 409)
        async with self.client_for("ble_simulator") as restarted:
            snapshot = (await restarted.get("/api/v1/telemetry")).json()
        self.assertEqual(snapshot["source"], "simulator")
        readings = {reading["sensor_type"]: reading for reading in snapshot["readings"]}
        self.assertEqual(readings["food_core"]["temperature_c"], 60)
        self.assertEqual(readings["battery"]["battery_percent"], 85)
        self.assertIsNone(readings["battery"]["temperature_c"])
        self.assertTrue(all(reading["simulated"] for reading in readings.values()))

    async def test_partial_samples_preserve_channels_and_late_samples_do_not_replace_newer_values(self):
        await self.post()
        old = (datetime.now(UTC) - timedelta(minutes=2)).isoformat()
        await self.post({
            **self.payload, "sample_id": str(uuid4()), "measured_at": old,
            "values": {"food_temperature": 50, "ambient_temperature": 120, "probe_tip_4_temperature": None},
        })
        snapshot = (await self.client.get("/api/v1/telemetry")).json()
        readings = {reading["sensor_type"]: reading for reading in snapshot["readings"]}
        self.assertEqual(readings["food_core"]["temperature_c"], 60)
        self.assertEqual(readings["ambient"]["quality"], "stale")
        self.assertEqual(readings["internal_shaft"]["quality"], "missing")
        self.assertEqual(readings["internal_shaft"]["sensor_index"], 3)

    async def test_rejects_invalid_payloads_and_mixed_provenance(self):
        for change in (
            {"simulated": False},
            {"measured_at": "2026-01-01T12:00:00"},
            {"measured_at": (datetime.now(UTC) + timedelta(minutes=1)).isoformat()},
            {"values": {"food_temperature": 3276.7}},
            {"values": {"battery_percent": 101}},
            {"values": {}},
        ):
            self.assertEqual((await self.post({**self.payload, **change})).status_code, 422)

    async def test_live_and_simulated_feeds_are_separate(self):
        await self.post()
        async with self.client_for("ble") as live:
            self.assertEqual((await live.get("/api/v1/telemetry")).status_code, 503)
            response = await live.post(
                "/api/v1/relay/readings",
                json={**self.payload, "sample_id": str(uuid4()), "simulated": False},
                headers=self.headers,
            )
            self.assertEqual(response.json(), {"stored": True})
            snapshot = (await live.get("/api/v1/telemetry")).json()
        self.assertEqual(snapshot["source"], "ble")
        self.assertFalse(snapshot["readings"][0]["simulated"])

    async def test_migrates_legacy_relay_tables_into_compact_schema(self):
        now = datetime.now(UTC)
        old_temp_id = str(uuid4())
        old_status_id = str(uuid4())
        with TemporaryDirectory() as legacy_dir:
            legacy_db = str(Path(legacy_dir) / "legacy.sqlite3")
            with closing(sqlite3.connect(legacy_db)) as db, db:
                db.executescript("""
                    CREATE TABLE relay_samples (id TEXT PRIMARY KEY, payload TEXT NOT NULL);
                    CREATE TABLE relay_values (
                        sample_id TEXT NOT NULL,
                        simulated INTEGER NOT NULL,
                        probe_id TEXT NOT NULL,
                        channel TEXT NOT NULL,
                        measured_at TEXT NOT NULL,
                        received_at TEXT NOT NULL,
                        value REAL,
                        PRIMARY KEY (sample_id, channel)
                    );
                """)
                ts_temp = (now - timedelta(seconds=10)).isoformat(timespec="microseconds")
                ts_status = (now - timedelta(seconds=5)).isoformat(timespec="microseconds")
                db.execute("INSERT INTO relay_samples VALUES (?, ?)", (
                    old_temp_id,
                    json.dumps({
                        "measured_at": (now - timedelta(seconds=10)).isoformat(),
                        "probe_id": "probe-1",
                        "sample_id": old_temp_id,
                        "simulated": True,
                        "values": {"food_temperature": 61.2, "probe_tip_4_temperature": None},
                    }, sort_keys=True),
                ))
                db.execute("INSERT INTO relay_samples VALUES (?, ?)", (
                    old_status_id,
                    json.dumps({
                        "measured_at": (now - timedelta(seconds=5)).isoformat(),
                        "probe_id": "probe-1",
                        "sample_id": old_status_id,
                        "simulated": True,
                        "values": {"battery_percent": 92, "soc_temperature": 31},
                    }, sort_keys=True),
                ))
                db.executemany(
                    "INSERT INTO relay_values VALUES (?, ?, ?, ?, ?, ?, ?)",
                    [
                        (old_temp_id, 1, "probe-1", "food_temperature", ts_temp, ts_temp, 61.2),
                        (old_temp_id, 1, "probe-1", "probe_tip_4_temperature", ts_temp, ts_temp, None),
                        (old_status_id, 1, "probe-1", "battery_percent", ts_status, ts_status, 92.0),
                        (old_status_id, 1, "probe-1", "soc_temperature", ts_status, ts_status, 31.0),
                    ],
                )

            with patch.dict("os.environ", {"THERMIQ_RELAY_DB": legacy_db}):
                async with self.client_for("ble_simulator") as client:
                    snapshot = (await client.get("/api/v1/telemetry")).json()
                    readings = {(r["sensor_type"], r["sensor_index"]): r for r in snapshot["readings"]}
                    self.assertEqual(readings[("food_core", None)]["temperature_c"], 61.2)
                    self.assertEqual(readings[("internal_shaft", 3)]["quality"], "missing")
                    self.assertEqual(readings[("battery", None)]["battery_percent"], 92.0)

                    # Retrying an exact migrated sample stays idempotent; modifying it returns 409.
                    retry = await client.post("/api/v1/relay/readings", json={
                        "sample_id": old_temp_id,
                        "probe_id": "probe-1",
                        "measured_at": (now - timedelta(seconds=10)).isoformat(),
                        "simulated": True,
                        "values": {"food_temperature": 61.2, "probe_tip_4_temperature": None},
                    }, headers=self.headers)
                    self.assertEqual(retry.json(), {"stored": False})
                    conflict = await client.post("/api/v1/relay/readings", json={
                        "sample_id": old_temp_id,
                        "probe_id": "probe-1",
                        "measured_at": (now - timedelta(seconds=10)).isoformat(),
                        "simulated": True,
                        "values": {"food_temperature": 65.0},
                    }, headers=self.headers)
                    self.assertEqual(conflict.status_code, 409)

            with closing(sqlite3.connect(legacy_db)) as db:
                tables = {
                    row[0]
                    for row in db.execute("SELECT name FROM sqlite_master WHERE type = 'table'").fetchall()
                }
                packet_ids = {
                    str(UUID(bytes=bytes(row[0])))
                    for row in db.execute("SELECT sample_id FROM relay_packets").fetchall()
                }
            self.assertNotIn("relay_samples", tables)
            self.assertNotIn("relay_values", tables)
            self.assertEqual(packet_ids, {old_temp_id, old_status_id})
