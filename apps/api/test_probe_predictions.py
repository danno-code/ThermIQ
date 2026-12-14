from datetime import UTC, datetime
import os
import tempfile
import unittest
from pathlib import Path

from fastapi.testclient import TestClient

from main import create_app


class ProbePredictionApiTests(unittest.TestCase):
    def test_prediction_crud_and_telemetry_enrichment(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            os.environ["THERMIQ_SESSION_DB"] = str(Path(tmp) / "sessions.sqlite3")
            app = create_app("simulator")
            with TestClient(app) as client:
                initial = client.get("/api/v1/telemetry").json()
                probe_id = initial["probes"][0]["id"]
                self.assertIsNone(initial["probes"][0]["target_temp_c"])
                self.assertIsNone(initial["probes"][0]["prediction_started_at"])

                put_resp = client.put(
                    f"/api/v1/probes/{probe_id}/prediction",
                    json={
                        "food_type": "salmon",
                        "target_temp_c": 51.67,
                        "target_ambient_c": 204.44,
                        "known_thickness_mm": 25.4,
                        "start_now": True,
                    },
                )
                self.assertEqual(put_resp.status_code, 200)
                body = put_resp.json()
                self.assertEqual(body["food_type"], "salmon")
                self.assertAlmostEqual(body["target_temp_c"], 51.67, places=2)
                self.assertAlmostEqual(body["target_ambient_c"], 204.44, places=2)
                self.assertAlmostEqual(body["known_thickness_mm"], 25.4, places=2)
                self.assertIsNotNone(body["started_at"])

                enriched = client.get("/api/v1/telemetry").json()
                matched = next(p for p in enriched["probes"] if p["id"] == probe_id)
                self.assertEqual(matched["food_type"], "salmon")
                self.assertAlmostEqual(matched["target_temp_c"], 51.67, places=2)
                self.assertAlmostEqual(matched["target_ambient_c"], 204.44, places=2)
                self.assertAlmostEqual(matched["known_thickness_mm"], 25.4, places=2)
                self.assertIsNotNone(matched["prediction_started_at"])

                # Clearing target preserves food_type and started_at
                clear_resp = client.put(
                    f"/api/v1/probes/{probe_id}/prediction",
                    json={"target_temp_c": None},
                )
                self.assertEqual(clear_resp.status_code, 200)
                self.assertIsNone(clear_resp.json()["target_temp_c"])
                self.assertEqual(clear_resp.json()["food_type"], "salmon")
                self.assertIsNotNone(clear_resp.json()["started_at"])

                # Invalid food_type rejected with 422
                bad_resp = client.put(
                    f"/api/v1/probes/{probe_id}/prediction",
                    json={"food_type": "NOT VALID!"},
                )
                self.assertEqual(bad_resp.status_code, 422)

                # Bulk start_now endpoint updates all requested probes
                all_ids = [p["id"] for p in initial["probes"]]
                start_all = client.post(
                    "/api/v1/probes/predictions/start",
                    json={"probe_ids": all_ids},
                )
                self.assertEqual(start_all.status_code, 200)
                self.assertEqual(len(start_all.json()), len(all_ids))
                for entry in start_all.json():
                    parsed = datetime.fromisoformat(entry["started_at"])
                    self.assertEqual(parsed.tzinfo, UTC)


if __name__ == "__main__":
    unittest.main()
