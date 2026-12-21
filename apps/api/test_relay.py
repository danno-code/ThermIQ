from contextlib import closing
from datetime import UTC, datetime, timedelta
import os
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

    async def test_telemetry_history_filters_window_and_downsamples(self):
        now = datetime.now(UTC)
        old = (now - timedelta(minutes=25)).isoformat()
        recent_one = (now - timedelta(minutes=8)).isoformat()
        recent_two = (now - timedelta(minutes=2)).isoformat()
        for measured_at, temp in ((old, 40.0), (recent_one, 55.0), (recent_two, 61.5)):
            self.assertEqual((await self.post({
                "sample_id": str(uuid4()), "probe_id": "probe-1", "measured_at": measured_at,
                "simulated": True, "values": {"food_temperature": temp, "ambient_temperature": temp + 50},
            })).status_code, 200)

        # Only samples inside the requested 10-minute window appear; 25m-old sample is ignored.
        ten_min = (await self.client.get("/api/v1/telemetry/history?window_seconds=600")).json()
        self.assertEqual(len(ten_min["snapshots"]), 2)
        temps = [
            next(r["temperature_c"] for r in snap["readings"] if r["sensor_type"] == "food_core")
            for snap in ten_min["snapshots"]
        ]
        self.assertEqual(temps, [55.0, 61.5])

        # Widening to 1 hour includes the 25m-old sample; 5 minutes keeps only the 2m-old sample.
        one_hour = (await self.client.get("/api/v1/telemetry/history?window_seconds=3600")).json()
        self.assertEqual(len(one_hour["snapshots"]), 3)
        five_min = (await self.client.get("/api/v1/telemetry/history?window_seconds=300")).json()
        self.assertEqual(len(five_min["snapshots"]), 1)

        # Live ble feed remains isolated from ble_simulator history.
        async with self.client_for("ble") as live:
            empty = (await live.get("/api/v1/telemetry/history?window_seconds=3600")).json()
            self.assertEqual(empty["snapshots"], [])

    async def test_telemetry_history_fills_up_to_four_missed_buckets_only(self):
        # Align base to an even 2-second bucket boundary inside the last two minutes.
        now_ts = int(datetime.now(UTC).timestamp()) // 2 * 2 - 90
        # Buckets:
        # 0 (10.0C) -> 2 (20.0C): 1 missed bucket (1 -> 10.0)
        # 2 (20.0C) -> 5 (50.0C): 2 missed buckets (3 -> 20.0, 4 -> 50.0)
        # 5 (50.0C) -> 9 (70.0C): 3 missed buckets, different ends (6,7,8 -> 60.0)
        # 9 (70.0C) -> 13 (70.0C): 3 missed buckets, equal ends (10,11,12 -> 70.0)
        # 13 (70.0C) -> 18 (90.0C): 4 missed buckets, different ends (14 -> 70.0, 15,16 -> 80.0, 17 -> 90.0)
        # 18 (90.0C) -> 23 (90.0C): 4 missed buckets, equal ends (19,20,21,22 -> 90.0)
        # 23 (90.0C) -> 29 (95.0C): 5 missed buckets (24..28 -> left empty)
        samples = (
            (0, 10.0), (2, 20.0), (5, 50.0), (9, 70.0),
            (13, 70.0), (18, 90.0), (23, 90.0), (29, 95.0),
        )
        for bucket_offset, temp in samples:
            measured_at = datetime.fromtimestamp(now_ts + bucket_offset * 2, UTC).isoformat()
            self.assertEqual((await self.post({
                "sample_id": str(uuid4()), "probe_id": "probe-1", "measured_at": measured_at,
                "simulated": True, "values": {"food_temperature": temp},
            })).status_code, 200)

        history = (await self.client.get("/api/v1/telemetry/history?window_seconds=600")).json()
        by_bucket = {
            (int(datetime.fromisoformat(snap["observed_at"]).timestamp()) - now_ts) // 2:
            snap["readings"][0]["temperature_c"]
            for snap in history["snapshots"]
        }
        self.assertEqual(by_bucket, {
            0: 10.0,
            1: 10.0,  # 1 missed bucket filled from previous (bucket 0)
            2: 20.0,
            3: 20.0,  # first of 2 missed buckets filled from previous (bucket 2)
            4: 50.0,  # second of 2 missed buckets filled from next (bucket 5)
            5: 50.0,
            6: 60.0, 7: 60.0, 8: 60.0,  # 3 missed buckets averaged between 50.0 and 70.0
            9: 70.0,
            10: 70.0, 11: 70.0, 12: 70.0,  # 3 missed buckets with equal ends
            13: 70.0,
            14: 70.0, 15: 80.0, 16: 80.0, 17: 90.0,  # 4 missed buckets: edges hold, middle averaged
            18: 90.0,
            19: 90.0, 20: 90.0, 21: 90.0, 22: 90.0,  # 4 missed buckets with equal ends
            23: 90.0,
            29: 95.0,  # 5 missed buckets (24..28) left empty
        })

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
            packet_ids = [str(UUID(bytes=bytes(row[0]))) for row in db.execute("SELECT sample_id FROM relay_packets").fetchall()]
            latest_ids = {
                str(UUID(bytes=bytes(row[0])))
                for row in db.execute("SELECT sample_id FROM relay_latest_state").fetchall()
            }
        self.assertEqual(packet_ids, [retained_id])
        self.assertEqual(latest_ids, {retained_id})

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
                import json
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

    async def test_history_optionally_includes_internal_shaft_channels(self):
        now = datetime.now(UTC)
        async with self.client_for("ble_simulator") as client:
            for offset, core in ((20, 40.0), (10, 41.2), (2, 42.5)):
                res = await client.post("/api/v1/relay/readings", json={
                    "sample_id": str(uuid4()),
                    "probe_id": "probe-shaft",
                    "measured_at": (now - timedelta(seconds=offset)).isoformat(),
                    "simulated": True,
                    "values": {
                        "food_temperature": core,
                        "ambient_temperature": 120.0,
                        "probe_tip_1_temperature": core + 1.0,
                        "probe_tip_2_temperature": core + 3.0,
                        "probe_tip_3_temperature": core + 6.0,
                        "probe_tip_4_temperature": 115.0,
                    },
                }, headers=self.headers)
                self.assertEqual(res.status_code, 200)

            default_hist = (await client.get("/api/v1/telemetry/history?window_seconds=300")).json()
            default_types = {
                r["sensor_type"]
                for snap in default_hist["snapshots"]
                for r in snap["readings"]
            }
            self.assertEqual(default_types, {"food_core", "ambient"})

            shaft_hist = (
                await client.get("/api/v1/telemetry/history?window_seconds=300&include_shaft=true")
            ).json()
            shaft_indices = {
                r["sensor_index"]
                for snap in shaft_hist["snapshots"]
                for r in snap["readings"]
                if r["sensor_type"] == "internal_shaft"
            }
            self.assertEqual(shaft_indices, {0, 1, 2, 3})

    async def test_travel_heartbeat_does_not_preempt_home_relay(self):
        # Travel heartbeat alone verifies connectivity without taking over telemetry priority.
        hb = await self.client.post(
            "/api/v1/relay/heartbeat",
            json={
                "relay_id": "thermiq-travel-1234abcd",
                "relay_role": "travel",
                "fw_version": "0.3.0",
                "wifi_rssi_dbm": -58,
                "simulated": True,
            },
            headers=self.headers,
        )
        self.assertEqual(hb.status_code, 200)
        self.assertEqual(hb.json(), {"ok": True, "active_role": "home", "standby": False})

        # Legacy home relay payload (omitting relay_id/relay_role) still stores normally.
        res = await self.post()
        self.assertEqual(res.status_code, 200)
        self.assertEqual(res.json(), {"stored": True})
        snap = (await self.client.get("/api/v1/telemetry")).json()
        self.assertEqual(snap["active_relay_role"], "home")

    async def test_travel_readings_preempt_home_and_auto_fallback_after_timeout(self):
        # 1. Home relay starts feeding probe-1 at 55C.
        home_first = await self.post({
            "sample_id": str(uuid4()),
            "probe_id": "probe-1",
            "measured_at": datetime.now(UTC).isoformat(),
            "simulated": True,
            "values": {"food_temperature": 55.0},
        })
        self.assertEqual(home_first.json(), {"stored": True})

        # 2. Travel relay sends a real probe reading -> switches priority to travel.
        travel_res = await self.post({
            "sample_id": str(uuid4()),
            "probe_id": "probe-1",
            "measured_at": datetime.now(UTC).isoformat(),
            "simulated": True,
            "relay_id": "thermiq-travel-a1b2c3d4",
            "relay_role": "travel",
            "values": {"food_temperature": 62.5},
        })
        self.assertEqual(travel_res.status_code, 200)
        self.assertEqual(travel_res.json(), {"stored": True})

        snap = (await self.client.get("/api/v1/telemetry")).json()
        self.assertEqual(snap["active_relay_role"], "travel")
        self.assertEqual(snap["readings"][0]["temperature_c"], 62.5)

        # 3. Home relay uploading while travel is active receives HTTP 200 standby=true and is not stored.
        home_standby = await self.post({
            "sample_id": str(uuid4()),
            "probe_id": "probe-1",
            "measured_at": datetime.now(UTC).isoformat(),
            "simulated": True,
            "values": {"food_temperature": 56.0},
        })
        self.assertEqual(home_standby.status_code, 200)
        self.assertEqual(home_standby.json(), {"stored": False, "standby": True})
        snap_still_travel = (await self.client.get("/api/v1/telemetry")).json()
        self.assertEqual(snap_still_travel["readings"][0]["temperature_c"], 62.5)

        # 4. Health reports active_role == travel and sanitized sources.
        health = (await self.client.get("/api/health")).json()
        self.assertEqual(health["relay"]["active_role"], "travel")
        self.assertEqual({src["role"] for src in health["relay"]["sources"]}, {"home", "travel"})

        # 5. Simulate travel relay going silent for > 20 seconds -> home automatically resumes!
        stale_us = int((datetime.now(UTC) - timedelta(seconds=25)).timestamp() * 1_000_000)
        with closing(sqlite3.connect(os.environ["THERMIQ_RELAY_DB"])) as db, db:
            db.execute(
                "UPDATE relay_sources SET last_reading_us = ? WHERE relay_role = 'travel'",
                (stale_us,),
            )

        home_resume = await self.post({
            "sample_id": str(uuid4()),
            "probe_id": "probe-1",
            "measured_at": datetime.now(UTC).isoformat(),
            "simulated": True,
            "values": {"food_temperature": 58.0},
        })
        self.assertEqual(home_resume.status_code, 200)
        self.assertEqual(home_resume.json(), {"stored": True})
        snap_resumed = (await self.client.get("/api/v1/telemetry")).json()
        self.assertEqual(snap_resumed["active_relay_role"], "home")
        self.assertEqual(snap_resumed["readings"][0]["temperature_c"], 58.0)

    async def test_heartbeat_requires_auth_and_matching_provenance(self):
        unauth = await self.client.post(
            "/api/v1/relay/heartbeat",
            json={"relay_id": "thermiq-travel-1", "relay_role": "travel", "simulated": True},
        )
        self.assertEqual(unauth.status_code, 401)
        wrong_prov = await self.client.post(
            "/api/v1/relay/heartbeat",
            json={"relay_id": "thermiq-travel-1", "relay_role": "travel", "simulated": False},
            headers=self.headers,
        )
        self.assertEqual(wrong_prov.status_code, 422)
