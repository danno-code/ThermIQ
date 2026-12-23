from datetime import UTC, datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch
from uuid import uuid4

from httpx import ASGITransport, AsyncClient

from main import create_app


class ProbePreferencesTests(IsolatedAsyncioTestCase):
    async def test_rename_reorder_validation_and_persistence(self):
        directory = self.enterContext(TemporaryDirectory())
        token = "test-only-token-" * 3
        headers = {"Authorization": f"Bearer {token}"}
        self.enterContext(patch.dict("os.environ", {
            "THERMIQ_SESSION_DB": str(Path(directory) / "sessions.sqlite3"),
            "THERMIQ_RELAY_DB": str(Path(directory) / "relay.sqlite3"),
            "THERMIQ_RELAY_TOKEN": token,
        }))

        app = create_app("ble")
        async with app.router.lifespan_context(app), AsyncClient(
            transport=ASGITransport(app=app), base_url="http://test"
        ) as client:
            self.assertEqual((await client.get("/api/v1/probes")).json(), [])
            now = datetime.now(UTC).isoformat()
            for probe_id in ("aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:03", "aa:bb:cc:dd:ee:02"):
                self.assertEqual((await client.post("/api/v1/relay/readings", headers=headers, json={
                    "sample_id": str(uuid4()), "probe_id": probe_id, "measured_at": now,
                    "simulated": False, "values": {"food_temperature": 60.0},
                })).status_code, 200)

            duplicate = [
                {"probe_id": "aa:bb:cc:dd:ee:01", "name": "Probe 1"},
                {"probe_id": "aa:bb:cc:dd:ee:01", "name": "Probe 2"},
            ]
            self.assertEqual((await client.put("/api/v1/probes", json=duplicate)).status_code, 422)
            self.assertEqual(
                (await client.put("/api/v1/probes", json=[{"probe_id": "aa:bb:cc:dd:ee:01", "name": "   "}])).status_code,
                422,
            )

            desired = [
                {"probe_id": "aa:bb:cc:dd:ee:01", "name": "Probe 1"},
                {"probe_id": "aa:bb:cc:dd:ee:02", "name": "Probe 2"},
                {"probe_id": "aa:bb:cc:dd:ee:03", "name": "Probe 3"},
            ]
            saved = await client.put("/api/v1/probes", json=desired)
            self.assertEqual(saved.status_code, 200)
            self.assertEqual(saved.json(), [
                {"probe_id": "aa:bb:cc:dd:ee:01", "name": "Probe 1", "sort_order": 0},
                {"probe_id": "aa:bb:cc:dd:ee:02", "name": "Probe 2", "sort_order": 1},
                {"probe_id": "aa:bb:cc:dd:ee:03", "name": "Probe 3", "sort_order": 2},
            ])

            # Add an unconfigured fourth probe and verify it follows the ordered ones.
            await client.post("/api/v1/relay/readings", headers=headers, json={
                "sample_id": str(uuid4()), "probe_id": "00:11:22:33:44:55", "measured_at": now,
                "simulated": False, "values": {"food_temperature": 55.0},
            })

        restarted = create_app("ble")
        async with restarted.router.lifespan_context(restarted), AsyncClient(
            transport=ASGITransport(app=restarted), base_url="http://test"
        ) as client:
            snapshot = (await client.get("/api/v1/telemetry")).json()
            self.assertEqual(snapshot["probes"], [
                {
                    "id": "aa:bb:cc:dd:ee:01", "name": "Probe 1",
                    "food_type": None, "target_temp_c": None, "target_ambient_c": None,
                    "known_thickness_mm": None, "prediction_started_at": None, "resting_started_at": None,
                    "min_ambient_c": None, "max_ambient_c": None, "milestones": [],
                },
                {
                    "id": "aa:bb:cc:dd:ee:02", "name": "Probe 2",
                    "food_type": None, "target_temp_c": None, "target_ambient_c": None,
                    "known_thickness_mm": None, "prediction_started_at": None, "resting_started_at": None,
                    "min_ambient_c": None, "max_ambient_c": None, "milestones": [],
                },
                {
                    "id": "aa:bb:cc:dd:ee:03", "name": "Probe 3",
                    "food_type": None, "target_temp_c": None, "target_ambient_c": None,
                    "known_thickness_mm": None, "prediction_started_at": None, "resting_started_at": None,
                    "min_ambient_c": None, "max_ambient_c": None, "milestones": [],
                },
                {
                    "id": "00:11:22:33:44:55", "name": "00:11:22:33:44:55",
                    "food_type": None, "target_temp_c": None, "target_ambient_c": None,
                    "known_thickness_mm": None, "prediction_started_at": None, "resting_started_at": None,
                    "min_ambient_c": None, "max_ambient_c": None, "milestones": [],
                },
            ])
            # Stable reading probe_id values remain untouched.
            self.assertEqual(
                {reading["probe_id"] for reading in snapshot["readings"]},
                {"aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02", "aa:bb:cc:dd:ee:03", "00:11:22:33:44:55"},
            )

    async def test_probe_prediction_targets_and_start_time_persist_without_reordering(self):
        directory = self.enterContext(TemporaryDirectory())
        token = "test-only-token-" * 3
        headers = {"Authorization": f"Bearer {token}"}
        self.enterContext(patch.dict("os.environ", {
            "THERMIQ_SESSION_DB": str(Path(directory) / "sessions.sqlite3"),
            "THERMIQ_RELAY_DB": str(Path(directory) / "relay.sqlite3"),
            "THERMIQ_RELAY_TOKEN": token,
        }))

        app = create_app("ble")
        async with app.router.lifespan_context(app), AsyncClient(
            transport=ASGITransport(app=app), base_url="http://test"
        ) as client:
            now = datetime.now(UTC).isoformat()
            for probe_id in ("aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02"):
                self.assertEqual((await client.post("/api/v1/relay/readings", headers=headers, json={
                    "sample_id": str(uuid4()), "probe_id": probe_id, "measured_at": now,
                    "simulated": False, "values": {"food_temperature": 50.0, "ambient_temperature": 120.0},
                })).status_code, 200)

            # Reject out-of-range targets and malformed food_type slugs.
            bad = await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"target_temp_c": 1500.0})
            self.assertEqual(bad.status_code, 422)
            bad_food = await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"food_type": "DROP TABLE"})
            self.assertEqual(bad_food.status_code, 422)
            bad_thick = await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"known_thickness_mm": 2.0})
            self.assertEqual(bad_thick.status_code, 422)

            # Reject invalid ambient bounds and duplicate milestone IDs.
            self.assertEqual((await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction",
                json={"min_ambient_c": 150.0, "max_ambient_c": 120.0},
            )).status_code, 422)
            self.assertEqual((await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction",
                json={"milestones": [
                    {"id": "m1", "label": "Wrap", "kind": "temp_c", "value": 73.9},
                    {"id": "m1", "label": "Dup", "kind": "elapsed_minutes", "value": 45},
                ]},
            )).status_code, 422)
            self.assertEqual((await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction",
                json={"milestones": [
                    {"id": "m1", "label": "Bad time", "kind": "elapsed_minutes", "value": 0},
                ]},
            )).status_code, 422)

            # Set food_type, target, cooker ambient, guardrails, milestones, and pre-cook known_thickness_mm.
            updated = await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction",
                json={
                    "food_type": "salmon",
                    "target_temp_c": 51.67,
                    "target_ambient_c": 204.44,
                    "known_thickness_mm": 25.4,
                    "min_ambient_c": 100.0,
                    "max_ambient_c": 230.0,
                    "milestones": [
                        {"id": "flip", "label": "Flip", "kind": "elapsed_minutes", "value": 10},
                        {"id": "glaze", "label": "Glaze", "kind": "temp_c", "value": 45.0},
                    ],
                },
            )
            self.assertEqual(updated.status_code, 200)
            self.assertEqual(updated.json(), {
                "probe_id": "aa:bb:cc:dd:ee:02",
                "food_type": "salmon",
                "target_temp_c": 51.67,
                "target_ambient_c": 204.44,
                "known_thickness_mm": 25.4,
                "started_at": None,
                "resting_started_at": None,
                "min_ambient_c": 100.0,
                "max_ambient_c": 230.0,
                "milestones": [
                    {"id": "flip", "label": "Flip", "kind": "elapsed_minutes", "value": 10.0},
                    {"id": "glaze", "label": "Glaze", "kind": "temp_c", "value": 45.0},
                ],
            })

            # Mark probe 2 as placed on heat; food_type, target_temp_c, target_ambient_c, and known_thickness_mm stay intact.
            started = await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"start_now": True})
            self.assertEqual(started.status_code, 200)
            started_body = started.json()
            self.assertEqual(started_body["food_type"], "salmon")
            self.assertEqual(started_body["target_temp_c"], 51.67)
            self.assertEqual(started_body["target_ambient_c"], 204.44)
            self.assertEqual(started_body["known_thickness_mm"], 25.4)
            self.assertIsNotNone(started_body["started_at"])

            # Bulk start both probes atomically with an explicit UTC timestamp.
            cook_start = "2026-12-04T15:00:00+00:00"
            bulk = await client.post("/api/v1/probes/predictions/start", json={
                "probe_ids": ["aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02"],
                "started_at": cook_start,
            })
            self.assertEqual(bulk.status_code, 200)

            # Renaming probes must preserve saved food_type, targets, cooker ambient, and start timestamps.
            renamed = await client.put("/api/v1/probes", json=[
                {"probe_id": "aa:bb:cc:dd:ee:01", "name": "Potato"},
                {"probe_id": "aa:bb:cc:dd:ee:02", "name": "Salmon Fillet"},
            ])
            self.assertEqual(renamed.status_code, 200)

        restarted = create_app("ble")
        async with restarted.router.lifespan_context(restarted), AsyncClient(
            transport=ASGITransport(app=restarted), base_url="http://test"
        ) as client:
            snapshot = (await client.get("/api/v1/telemetry")).json()
            self.assertEqual([probe["id"] for probe in snapshot["probes"]], [
                "aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02",
            ])
            self.assertEqual(snapshot["probes"][0]["name"], "Potato")
            self.assertIsNone(snapshot["probes"][0]["food_type"])
            self.assertIsNone(snapshot["probes"][0]["target_temp_c"])
            self.assertIsNone(snapshot["probes"][0]["target_ambient_c"])
            self.assertEqual(snapshot["probes"][0]["prediction_started_at"], "2026-12-04T15:00:00Z")
            self.assertEqual(snapshot["probes"][1]["name"], "Salmon Fillet")
            self.assertEqual(snapshot["probes"][1]["food_type"], "salmon")
            self.assertEqual(snapshot["probes"][1]["target_temp_c"], 51.67)
            self.assertEqual(snapshot["probes"][1]["target_ambient_c"], 204.44)
            self.assertEqual(snapshot["probes"][1]["known_thickness_mm"], 25.4)
            self.assertEqual(snapshot["probes"][1]["prediction_started_at"], "2026-12-04T15:00:00Z")

            # Switch probe 2 to resting, then resume heat, then verify clearing started_at clears resting too.
            rested = await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"rest_now": True})
            self.assertEqual(rested.status_code, 200)
            self.assertIsNotNone(rested.json()["resting_started_at"])
            self.assertEqual(rested.json()["started_at"], "2026-12-04T15:00:00Z")

            resumed = await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"resting_started_at": None}
            )
            self.assertEqual(resumed.status_code, 200)
            self.assertIsNone(resumed.json()["resting_started_at"])
            self.assertEqual(resumed.json()["started_at"], "2026-12-04T15:00:00Z")

            # Re-enter resting and confirm clearing started_at clears both started_at and resting_started_at.
            await client.put("/api/v1/probes/aa:bb:cc:dd:ee:02/prediction", json={"rest_now": True})

            # Reset everything back to defaults (general, N/A, Auto, cleared start, guardrails, milestones) -> row cleaned up.
            cleared = await client.put(
                "/api/v1/probes/aa:bb:cc:dd:ee:02/prediction",
                json={
                    "food_type": "general",
                    "target_temp_c": None,
                    "target_ambient_c": None,
                    "known_thickness_mm": None,
                    "min_ambient_c": None,
                    "max_ambient_c": None,
                    "milestones": [],
                    "started_at": None,
                },
            )
            self.assertEqual(cleared.status_code, 200)
            self.assertEqual(cleared.json(), {
                "probe_id": "aa:bb:cc:dd:ee:02",
                "food_type": None,
                "target_temp_c": None,
                "target_ambient_c": None,
                "known_thickness_mm": None,
                "started_at": None,
                "resting_started_at": None,
                "min_ambient_c": None,
                "max_ambient_c": None,
                "milestones": [],
            })
            predictions = (await client.get("/api/v1/probes/predictions")).json()
            self.assertNotIn("aa:bb:cc:dd:ee:02", predictions)
