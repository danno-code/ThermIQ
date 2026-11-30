from contextlib import closing
from datetime import UTC, datetime, timedelta
import os
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch
from uuid import uuid4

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

    async def test_retention_hours_prunes_expired_samples_and_validates_config(self):
        for invalid in ("0", "-2", "nan", "abc"):
            with patch.dict("os.environ", {"THERMIQ_RELAY_RETENTION_HOURS": invalid}):
                with self.assertRaises(ValueError):
                    create_app("ble_simulator")

        now = datetime.now(UTC)
        expired_id = str(uuid4())
        retained_id = str(uuid4())
        with patch.dict("os.environ", {"THERMIQ_RELAY_RETENTION_HOURS": "24"}):
            async with self.client_for("ble_simulator") as client:
                first = await client.post(
                    "/api/v1/relay/readings",
                    json={
                        **self.payload,
                        "sample_id": expired_id,
                        "measured_at": (now - timedelta(hours=25)).isoformat(),
                        "values": {"food_temperature": 48.5, "ambient_temperature": 110.0},
                    },
                    headers=self.headers,
                )
                self.assertEqual(first.json(), {"stored": True})
                # Immediate retry of the same sample ID remains idempotent before a newer sample prunes it.
                retry = await client.post(
                    "/api/v1/relay/readings",
                    json={
                        **self.payload,
                        "sample_id": expired_id,
                        "measured_at": (now - timedelta(hours=25)).isoformat(),
                        "values": {"food_temperature": 48.5, "ambient_temperature": 110.0},
                    },
                    headers=self.headers,
                )
                self.assertEqual(retry.json(), {"stored": False})

                second = await client.post(
                    "/api/v1/relay/readings",
                    json={
                        **self.payload,
                        "sample_id": retained_id,
                        "measured_at": (now - timedelta(hours=2)).isoformat(),
                        "values": {"food_temperature": 63.0},
                    },
                    headers=self.headers,
                )
                self.assertEqual(second.json(), {"stored": True})

        with closing(sqlite3.connect(os.environ["THERMIQ_RELAY_DB"])) as db:
            sample_ids = [row[0] for row in db.execute("SELECT id FROM relay_samples").fetchall()]
            value_ids = [row[0] for row in db.execute("SELECT DISTINCT sample_id FROM relay_values").fetchall()]
        self.assertEqual(sample_ids, [retained_id])
        self.assertEqual(value_ids, [retained_id])
