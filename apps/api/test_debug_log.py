import importlib.util
import json
import sys
from datetime import UTC, datetime, timedelta
from pathlib import Path
from struct import pack
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase, TestCase
from unittest.mock import patch
from uuid import uuid4

from httpx import ASGITransport, AsyncClient

from debug_log import RawTelemetryLogger, parse_debug_flags
from direct_ble import CHEF_IQ_COMPANY_ID
from main import create_app, parse_cli_args


def _load_diagnose_module():
    script_path = Path(__file__).resolve().parents[2] / "scripts" / "diagnose_raw_log.py"
    spec = importlib.util.spec_from_file_location("diagnose_raw_log", script_path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["diagnose_raw_log"] = module
    spec.loader.exec_module(module)
    return module


class DebugLogUnitTests(TestCase):
    def test_parse_debug_flags(self):
        self.assertEqual(parse_debug_flags(""), frozenset())
        self.assertEqual(parse_debug_flags(None), frozenset())
        self.assertEqual(parse_debug_flags("storelog"), frozenset({"storelog"}))
        self.assertEqual(parse_debug_flags(" STORELOG , "), frozenset({"storelog"}))
        with self.assertRaises(ValueError):
            parse_debug_flags("storelog,unknown_flag")

    def test_cli_accepts_debug_storelog(self):
        args = parse_cli_args(["--debug", "storelog", "--port", "8123", "--raw-log-path", "/tmp/x.jsonl"])
        self.assertEqual(args.debug, ["storelog"])
        self.assertEqual(args.port, 8123)
        self.assertEqual(args.raw_log_path, "/tmp/x.jsonl")


class StorelogIntegrationTests(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmpdir = self.enterContext(TemporaryDirectory())
        self.token = "test-only-token-" * 3
        self.headers = {"Authorization": f"Bearer {self.token}"}
        self.log_path = Path(self.tmpdir) / "logs" / "raw_telemetry.jsonl"
        self.enterContext(
            patch.dict(
                "os.environ",
                {
                    "THERMIQ_RELAY_TOKEN": self.token,
                    "THERMIQ_RELAY_DB": str(Path(self.tmpdir) / "relay.sqlite3"),
                    "THERMIQ_SESSION_DB": str(Path(self.tmpdir) / "sessions.sqlite3"),
                },
            )
        )

    async def test_storelog_disabled_by_default_creates_no_file(self):
        app = create_app("ble_simulator", raw_log_path=self.log_path)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            health = (await client.get("/api/health")).json()
            self.assertEqual(health, {"status": "ok", "telemetry_source": "ble_simulator"})
            res = await client.post(
                "/api/v1/relay/readings",
                headers=self.headers,
                json={
                    "sample_id": str(uuid4()),
                    "probe_id": "probe-1",
                    "measured_at": datetime.now(UTC).isoformat(),
                    "simulated": True,
                    "values": {"food_temperature": 61.2},
                },
            )
            self.assertEqual(res.status_code, 200)
        self.assertFalse(self.log_path.exists())

    async def test_storelog_records_outcomes_and_never_logs_tokens(self):
        app = create_app("ble_simulator", debug="storelog", raw_log_path=self.log_path)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            health = (await client.get("/api/health")).json()
            self.assertEqual(health["debug"], ["storelog"])

            # 1. Unauthorized attempt (wrong bearer token must never appear in log)
            bad_secret = "super-secret-wrong-bearer-token-999"
            res_401 = await client.post(
                "/api/v1/relay/readings",
                headers={"Authorization": f"Bearer {bad_secret}"},
                json={"probe_id": "probe-1"},
            )
            self.assertEqual(res_401.status_code, 401)

            # 2. Stored sample with partial channels, null, and optional RSSI
            now = datetime.now(UTC)
            sample_id = str(uuid4())
            payload = {
                "sample_id": sample_id,
                "probe_id": "aa:bb:cc:dd:ee:01",
                "measured_at": (now - timedelta(seconds=6)).isoformat(),
                "simulated": True,
                "rssi_dbm": -68,
                "values": {
                    "food_temperature": 62.5,
                    "ambient_temperature": 115.0,
                    "probe_tip_2_temperature": None,
                },
            }
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=payload)).json(),
                {"stored": True},
            )

            # 3. Duplicate retry
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=payload)).json(),
                {"stored": False},
            )

            # 4. Conflict (409)
            conflict = {**payload, "values": {"food_temperature": 63.0}}
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=conflict)).status_code,
                409,
            )

            # 5. Next stored sample with 4s gap + out-of-order late sample
            second = {
                "sample_id": str(uuid4()),
                "probe_id": "aa:bb:cc:dd:ee:01",
                "measured_at": (now - timedelta(seconds=2)).isoformat(),
                "simulated": True,
                "values": {"food_temperature": 62.7},
            }
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=second)).status_code,
                200,
            )
            late = {
                "sample_id": str(uuid4()),
                "probe_id": "aa:bb:cc:dd:ee:01",
                "measured_at": (now - timedelta(seconds=4)).isoformat(),
                "simulated": True,
                "values": {"food_temperature": 62.6},
            }
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=late)).status_code,
                200,
            )

            # 6. Clock ahead (422) and provenance mismatch (422) and validation error (422)
            ahead = {**second, "sample_id": str(uuid4()), "measured_at": (now + timedelta(seconds=30)).isoformat()}
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=ahead)).status_code,
                422,
            )
            wrong_sim = {**second, "sample_id": str(uuid4()), "simulated": False}
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=wrong_sim)).status_code,
                422,
            )
            bad_values = {**second, "sample_id": str(uuid4()), "values": {}}
            self.assertEqual(
                (await client.post("/api/v1/relay/readings", headers=self.headers, json=bad_values)).status_code,
                422,
            )

        raw_text = self.log_path.read_text(encoding="utf-8")
        self.assertNotIn(self.token, raw_text)
        self.assertNotIn(bad_secret, raw_text)

        records = [json.loads(line) for line in raw_text.splitlines() if line.strip()]
        outcomes = [rec["outcome"] for rec in records]
        self.assertEqual(
            outcomes,
            [
                "unauthorized",
                "stored",
                "duplicate_retry",
                "conflict",
                "stored",
                "stored",
                "clock_ahead",
                "provenance_mismatch",
                "validation_error",
            ],
        )

        first_stored = records[1]
        self.assertEqual(first_stored["unit"], "C")
        self.assertEqual(first_stored["rssi_dbm"], -68)
        self.assertEqual(first_stored["packet_kind"], "temperature")
        self.assertEqual(first_stored["missing_channels"], ["probe_tip_2_temperature"])
        self.assertIsNone(first_stored["gap_since_prev_ms"])

        second_stored = records[4]
        self.assertAlmostEqual(second_stored["gap_since_prev_ms"], 4000.0, delta=1.0)
        late_stored = records[5]
        self.assertAlmostEqual(late_stored["gap_since_prev_ms"], -2000.0, delta=1.0)

    async def test_storelog_write_failure_does_not_break_ingestion(self):
        # Pointing raw_log_path at an existing directory triggers IsADirectoryError on open.
        bad_path = Path(self.tmpdir)
        app = create_app("ble_simulator", debug="storelog", raw_log_path=bad_path)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            res = await client.post(
                "/api/v1/relay/readings",
                headers=self.headers,
                json={
                    "sample_id": str(uuid4()),
                    "probe_id": "probe-1",
                    "measured_at": datetime.now(UTC).isoformat(),
                    "simulated": True,
                    "values": {"food_temperature": 55.0},
                },
            )
        self.assertEqual(res.status_code, 200)
        self.assertEqual(res.json(), {"stored": True})

    async def test_storelog_direct_ble_records_rssi(self):
        scanners = []

        class Scanner:
            def __init__(self, detection_callback):
                self.receive = detection_callback
                scanners.append(self)

            async def start(self):
                return None

            async def stop(self):
                return None

        app = create_app("ble_direct", scanner_factory=Scanner, debug="storelog", raw_log_path=self.log_path)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            await client.post("/api/v1/bluetooth/scan", headers={"X-ThermIQ-Local": "1"})
            temp_pkt = b"\x01\x50" + pack("<6h", 1200, 624, -1, 32767, 630, 640)
            scanners[0].receive(
                SimpleNamespace(address="AA:BB:CC:DD:EE:FF"),
                SimpleNamespace(manufacturer_data={CHEF_IQ_COMPANY_ID: temp_pkt}, rssi=-71),
            )
            await client.delete("/api/v1/bluetooth/scan", headers={"X-ThermIQ-Local": "1"})

        records = [json.loads(line) for line in self.log_path.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["event"], "ble_advertisement")
        self.assertEqual(records[0]["rssi_dbm"], -71)
        self.assertEqual(records[0]["probe_id"], "aa:bb:cc:dd:ee:ff")


class DiagnosticScriptTests(TestCase):
    def test_diagnose_raw_log_detects_single_probe_dropout_lag_and_renders_html(self):
        diagnose = _load_diagnose_module()
        with TemporaryDirectory() as tmpdir:
            log_path = Path(tmpdir) / "raw_telemetry.jsonl"
            html_path = Path(tmpdir) / "report.html"
            logger = RawTelemetryLogger(log_path, enabled=True)

            base = datetime(2026, 11, 28, 12, 0, 0, tzinfo=UTC)
            from relay import RelaySample

            # Probe 1: steady every 2s for 30s, with a high Wi-Fi queue lag spike at t=14s
            for offset in range(0, 32, 2):
                lag_ms = 2.5 if offset != 14 else 2.6  # seconds -> 2600ms lag at t=14s
                sample = RelaySample.model_validate({
                    "sample_id": str(uuid4()),
                    "probe_id": "aa:bb:cc:dd:ee:01",
                    "measured_at": (base + timedelta(seconds=offset)).isoformat(),
                    "simulated": False,
                    "rssi_dbm": -64,
                    "values": {"food_temperature": 60.0 + offset * 0.05, "ambient_temperature": 110.0},
                })
                delay = timedelta(seconds=2.6) if offset == 14 else timedelta(milliseconds=120)
                logger.log_relay_sample(
                    sample,
                    base + timedelta(seconds=offset) + delay,
                    http_status=200,
                    outcome="stored",
                    device_id="ble-relay",
                    stored=True,
                )

            # Probe 2: reports at 0, 2, 4s then drops out until 18s (14s gap while Probe 1 stays active!)
            # Also includes null probe_tip_1_temperature.
            for offset in (0, 2, 4, 18, 20, 22, 24, 26, 28, 30):
                sample = RelaySample.model_validate({
                    "sample_id": str(uuid4()),
                    "probe_id": "aa:bb:cc:dd:ee:02",
                    "measured_at": (base + timedelta(seconds=offset)).isoformat(),
                    "simulated": False,
                    "rssi_dbm": -88,
                    "values": {
                        "food_temperature": 58.0,
                        "ambient_temperature": 109.0,
                        "probe_tip_1_temperature": None,
                    },
                })
                logger.log_relay_sample(
                    sample,
                    base + timedelta(seconds=offset, milliseconds=150),
                    http_status=200,
                    outcome="stored",
                    device_id="ble-relay",
                    stored=True,
                )

            events, parse_errors = diagnose.parse_events(log_path)
            self.assertEqual(parse_errors, 0)
            report = diagnose.analyze_events(
                events,
                probe_names={"aa:bb:cc:dd:ee:01": "Probe 1", "aa:bb:cc:dd:ee:02": "Probe 2"},
                parse_errors=parse_errors,
            )
            by_id = {p["probe_id"]: p for p in report["probes"]}

            p1 = by_id["aa:bb:cc:dd:ee:01"]
            p2 = by_id["aa:bb:cc:dd:ee:02"]
            self.assertEqual(p1["temp_gaps"], [])
            self.assertEqual(p1["ingest_delay_ms"]["high_lag_count"], 1)
            self.assertIn("WIFI/QUEUE LAG (1x)", p1["health_flags"])

            self.assertEqual(len(p2["temp_gaps"]), 1)
            self.assertEqual(p2["temp_gaps"][0]["duration_s"], 14.0)
            self.assertEqual(p2["temp_gaps"][0]["scope"], "single_probe_or_subset")
            self.assertEqual(p2["temp_gaps"][0]["concurrent_other_probes"], 1)
            self.assertTrue(any("BLE DROPOUTS" in f for f in p2["health_flags"]))
            self.assertTrue(any("WEAK RSSI" in f for f in p2["health_flags"]))
            self.assertIn("NULL CHANNELS", p2["health_flags"])
            self.assertEqual(p2["rssi_dbm"]["avg"], -88.0)
            self.assertEqual(p2["rssi_dbm"]["weak_count"], 10)

            terminal = diagnose.format_terminal_report(report, show_raw=True, tail=5)
            self.assertIn("Probe 2 (aa:bb:cc:dd:ee:02)", terminal)
            self.assertIn("GAP 14.0s", terminal)
            self.assertIn("BLE/probe issue", terminal)

            exit_code = diagnose.main([
                str(log_path),
                "--no-api",
                "--since",
                "2m",
                "--html",
                str(html_path),
            ])
            self.assertEqual(exit_code, 0)
            html_text = html_path.read_text(encoding="utf-8")
            self.assertIn("ThermIQ Raw Telemetry Diagnostics", html_text)
            self.assertIn("aa:bb:cc:dd:ee:02", html_text)
