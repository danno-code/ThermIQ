import json
from datetime import UTC, datetime, timedelta
from unittest import IsolatedAsyncioTestCase

from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from alerts import (
    AlertTracker,
    OFFLINE_ALERT_DELAY_SEC,
    alerts_router,
    evaluate_cook_alert_frame,
)
from telemetry import CookMilestone, Probe, SensorReading, TelemetrySnapshot


def _make_snapshot(
    now: datetime,
    *,
    core_c: float | None = 60.0,
    ambient_c: float | None = None,
    soc_c: float | None = None,
    target_c: float | None = 76.67,
    min_ambient_c: float | None = None,
    max_ambient_c: float | None = None,
    milestones: list[CookMilestone] | None = None,
    started_at: datetime | None = None,
    resting_started_at: datetime | None = None,
    quality: str = "valid",
    measured_at: datetime | None = None,
) -> TelemetrySnapshot:
    readings: list[SensorReading] = []
    if quality != "omitted":
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id="probe-1",
                sensor_id="probe-1/food_core",
                sensor_type="food_core",
                temperature_c=core_c,
                measured_at=measured_at or now,
                received_at=now,
                source="ble",
                quality=quality,
                simulated=False,
            )
        )
    if ambient_c is not None:
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id="probe-1",
                sensor_id="probe-1/ambient",
                sensor_type="ambient",
                temperature_c=ambient_c,
                measured_at=measured_at or now,
                received_at=now,
                source="ble",
                quality="valid",
                simulated=False,
            )
        )
    if soc_c is not None:
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id="probe-1",
                sensor_id="probe-1/soc_temperature",
                sensor_type="device_diagnostic",
                temperature_c=soc_c,
                measured_at=measured_at or now,
                received_at=now,
                source="ble",
                quality="valid",
                simulated=False,
            )
        )
    return TelemetrySnapshot(
        source="ble",
        device_id="ble-relay",
        observed_at=now,
        probes=[
            Probe(
                id="probe-1",
                name="Probe 1",
                food_type="chicken_breast",
                target_temp_c=target_c,
                min_ambient_c=min_ambient_c,
                max_ambient_c=max_ambient_c,
                milestones=milestones or [],
                prediction_started_at=started_at,
                resting_started_at=resting_started_at,
            )
        ],
        readings=readings,
    )


class CookAlertStreamTests(IsolatedAsyncioTestCase):
    def test_seeding_heads_up_target_reached_offline_and_recovery(self):
        t0 = datetime(2026, 12, 20, 2, 0, 0, tzinfo=UTC)
        started = t0 - timedelta(minutes=20)
        tracker = AlertTracker()

        # First pass: already reached -> seeded silently, status still reports reached=True.
        status0, events0 = evaluate_cook_alert_frame(
            _make_snapshot(t0, core_c=77.5, target_c=76.67, started_at=started),
            t0,
            "F",
            tracker,
        )
        self.assertTrue(status0["active_cook"])
        self.assertTrue(status0["active_probes"][0]["reached"])
        self.assertEqual(events0, [])

        # New cook target (higher temp) climbs ~2C/min -> triggers heads_up at ~2m remaining.
        new_start = t0 + timedelta(minutes=1)
        new_target = 85.0
        for sec, temp in ((0, 77.0), (45, 78.5), (90, 80.0), (120, 81.2)):
            now = new_start + timedelta(seconds=sec)
            _, evts = evaluate_cook_alert_frame(
                _make_snapshot(now, core_c=temp, target_c=new_target, started_at=new_start),
                now,
                "F",
                tracker,
            )
            if sec < 120:
                self.assertEqual(evts, [])
            else:
                self.assertEqual(len(evts), 1)
                self.assertEqual(evts[0]["kind"], "heads_up")

        # Duplicate poll does not re-fire heads_up.
        _, dup = evaluate_cook_alert_frame(
            _make_snapshot(new_start + timedelta(seconds=130), core_c=81.6, target_c=new_target, started_at=new_start),
            new_start + timedelta(seconds=130),
            "F",
            tracker,
        )
        self.assertEqual(dup, [])

        # Crossing target fires target_reached once.
        hit_at = new_start + timedelta(seconds=240)
        status_hit, evts_hit = evaluate_cook_alert_frame(
            _make_snapshot(hit_at, core_c=85.2, target_c=new_target, started_at=new_start),
            hit_at,
            "F",
            tracker,
        )
        self.assertTrue(status_hit["active_probes"][0]["reached"])
        self.assertEqual(len(evts_hit), 1)
        self.assertEqual(evts_hit[0]["kind"], "target_reached")

        # Offline detection fires after OFFLINE_ALERT_DELAY_SEC and resets after recovery.
        stale_start = hit_at + timedelta(seconds=10)
        _, evts_s1 = evaluate_cook_alert_frame(
            _make_snapshot(stale_start, core_c=None, quality="missing", target_c=new_target, started_at=new_start),
            stale_start,
            "F",
            tracker,
        )
        self.assertEqual(evts_s1, [])
        stale_fired = stale_start + timedelta(seconds=OFFLINE_ALERT_DELAY_SEC)
        status_off, evts_off = evaluate_cook_alert_frame(
            _make_snapshot(stale_fired, core_c=None, quality="missing", target_c=new_target, started_at=new_start),
            stale_fired,
            "F",
            tracker,
        )
        self.assertTrue(status_off["active_probes"][0]["stale"])
        self.assertEqual(len(evts_off), 1)
        self.assertEqual(evts_off[0]["kind"], "probe_offline")

        # Recover then drop offline again -> fresh offline alert.
        rec = stale_fired + timedelta(seconds=10)
        evaluate_cook_alert_frame(
            _make_snapshot(rec, core_c=85.3, target_c=new_target, started_at=new_start),
            rec,
            "F",
            tracker,
        )
        drop2 = rec + timedelta(seconds=10)
        evaluate_cook_alert_frame(
            _make_snapshot(drop2, core_c=None, quality="missing", target_c=new_target, started_at=new_start),
            drop2,
            "F",
            tracker,
        )
        _, evts_off2 = evaluate_cook_alert_frame(
            _make_snapshot(
                drop2 + timedelta(seconds=OFFLINE_ALERT_DELAY_SEC),
                core_c=None,
                quality="missing",
                target_c=new_target,
                started_at=new_start,
            ),
            drop2 + timedelta(seconds=OFFLINE_ALERT_DELAY_SEC),
            "F",
            tracker,
        )
        self.assertEqual(len(evts_off2), 1)
        self.assertEqual(evts_off2[0]["kind"], "probe_offline")

    async def test_sse_stream_emits_status_and_target_reached_alert(self):
        base = datetime.now(UTC)
        started = base - timedelta(minutes=15)
        seq = [
            _make_snapshot(base, core_c=74.0, target_c=76.67, started_at=started),
            _make_snapshot(base + timedelta(milliseconds=10), core_c=77.1, target_c=76.67, started_at=started),
        ]
        idx = 0

        async def fake_snapshot() -> TelemetrySnapshot:
            nonlocal idx
            snap = seq[min(idx, len(seq) - 1)]
            idx += 1
            return snap

        app = FastAPI()
        app.include_router(alerts_router(fake_snapshot, poll_seconds=0.01))

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            async with client.stream("GET", "/api/v1/alerts/stream?unit=F&max_events=3") as response:
                self.assertEqual(response.status_code, 200)
                self.assertIn("text/event-stream", response.headers.get("content-type", ""))
                self.assertEqual(response.headers.get("x-accel-buffering"), "no")
                raw = await response.aread()

        text = raw.decode("utf-8")
        blocks = [b for b in text.strip().split("\n\n") if b.strip()]
        parsed = []
        for block in blocks:
            ev_type = None
            data_line = None
            for line in block.splitlines():
                if line.startswith("event:"):
                    ev_type = line.split(":", 1)[1].strip()
                elif line.startswith("data:"):
                    data_line = line.split(":", 1)[1].strip()
            if ev_type and data_line:
                parsed.append((ev_type, json.loads(data_line)))

        self.assertEqual(parsed[0][0], "status")
        self.assertTrue(parsed[0][1]["active_cook"])
        alert_events = [item for item in parsed if item[0] == "alert"]
        self.assertEqual(len(alert_events), 1)
        self.assertEqual(alert_events[0][1]["kind"], "target_reached")

    def test_resting_phase_suppresses_heads_up_and_offline_but_allows_carryover_reached(self):
        t0 = datetime(2026, 12, 20, 3, 0, 0, tzinfo=UTC)
        started = t0 - timedelta(minutes=25)
        resting = t0 - timedelta(minutes=1)
        tracker = AlertTracker()

        # First pass below target while resting -> phase is 'resting', no heads_up.
        status, evts = evaluate_cook_alert_frame(
            _make_snapshot(t0, core_c=74.0, target_c=76.67, started_at=started, resting_started_at=resting),
            t0,
            "F",
            tracker,
        )
        self.assertEqual(status["active_probes"][0]["phase"], "resting")
        self.assertIsNotNone(status["active_probes"][0]["resting_started_at"])
        self.assertEqual(evts, [])

        # Missing/offline readings during rest do NOT fire probe_offline.
        for offset in (10, 80):
            now = t0 + timedelta(seconds=offset)
            _, off_evts = evaluate_cook_alert_frame(
                _make_snapshot(now, core_c=None, quality="missing", target_c=76.67, started_at=started, resting_started_at=resting),
                now,
                "F",
                tracker,
            )
            self.assertEqual(off_evts, [])

        # Rapid climb to just below target while resting does NOT fire heads_up.
        for sec, temp in ((100, 74.0), (150, 75.0), (200, 76.0)):
            now = t0 + timedelta(seconds=sec)
            _, hu_evts = evaluate_cook_alert_frame(
                _make_snapshot(now, core_c=temp, target_c=76.67, started_at=started, resting_started_at=resting),
                now,
                "F",
                tracker,
            )
            self.assertEqual(hu_evts, [])

        # Carryover crosses target during rest -> still fires target_reached!
        hit_now = t0 + timedelta(seconds=230)
        _, hit_evts = evaluate_cook_alert_frame(
            _make_snapshot(hit_now, core_c=76.9, target_c=76.67, started_at=started, resting_started_at=resting),
            hit_now,
            "F",
            tracker,
        )
        self.assertEqual(len(hit_evts), 1)
        self.assertEqual(hit_evts[0]["kind"], "target_reached")

    def test_soc_overheat_warn_critical_and_hysteresis(self):
        t0 = datetime(2026, 12, 23, 12, 0, 0, tzinfo=UTC)
        tracker = AlertTracker()

        # Works even when probe is NOT On heat.
        _, ev_ok = evaluate_cook_alert_frame(_make_snapshot(t0, soc_c=72.0), t0, "F", tracker)
        self.assertEqual(ev_ok, [])

        _, ev_warn = evaluate_cook_alert_frame(
            _make_snapshot(t0 + timedelta(seconds=10), soc_c=87.0), t0 + timedelta(seconds=10), "F", tracker
        )
        self.assertEqual([e["kind"] for e in ev_warn], ["probe_overheat"])
        self.assertIn("handle hot", ev_warn[0]["title"])

        # Same level does not spam.
        _, ev_dup = evaluate_cook_alert_frame(
            _make_snapshot(t0 + timedelta(seconds=20), soc_c=89.0), t0 + timedelta(seconds=20), "F", tracker
        )
        self.assertEqual(ev_dup, [])

        # Escalates to critical >= 95C.
        _, ev_crit = evaluate_cook_alert_frame(
            _make_snapshot(t0 + timedelta(seconds=30), soc_c=96.0), t0 + timedelta(seconds=30), "F", tracker
        )
        self.assertEqual([e["kind"] for e in ev_crit], ["probe_overheat"])
        self.assertIn("CRITICAL", ev_crit[0]["title"])

        # Drops below 80C resets hysteresis so future overheat warns again.
        evaluate_cook_alert_frame(
            _make_snapshot(t0 + timedelta(seconds=40), soc_c=75.0), t0 + timedelta(seconds=40), "F", tracker
        )
        _, ev_again = evaluate_cook_alert_frame(
            _make_snapshot(t0 + timedelta(seconds=50), soc_c=86.0), t0 + timedelta(seconds=50), "F", tracker
        )
        self.assertEqual([e["kind"] for e in ev_again], ["probe_overheat"])

    def test_ambient_guardrails_respect_hold_delays_and_preheat(self):
        t0 = datetime(2026, 12, 23, 13, 0, 0, tzinfo=UTC)
        started = t0 - timedelta(seconds=30)
        tracker = AlertTracker()

        # First pass inside band arms guardrails.
        status, ev0 = evaluate_cook_alert_frame(
            _make_snapshot(
                t0, core_c=30.0, ambient_c=115.0, min_ambient_c=100.0, max_ambient_c=140.0, started_at=started
            ),
            t0, "F", tracker,
        )
        self.assertEqual(ev0, [])
        self.assertEqual(status["active_probes"][0]["ambient_temp_c"], 115.0)

        # Low ambient hold (75s): brief dip does not alert.
        dip_at = t0 + timedelta(seconds=10)
        _, ev_dip = evaluate_cook_alert_frame(
            _make_snapshot(
                dip_at, core_c=31.0, ambient_c=90.0, min_ambient_c=100.0, max_ambient_c=140.0, started_at=started
            ),
            dip_at, "F", tracker,
        )
        self.assertEqual(ev_dip, [])
        low_fire = dip_at + timedelta(seconds=80)
        _, ev_low = evaluate_cook_alert_frame(
            _make_snapshot(
                low_fire, core_c=32.0, ambient_c=90.0, min_ambient_c=100.0, max_ambient_c=140.0, started_at=started
            ),
            low_fire, "F", tracker,
        )
        self.assertEqual([e["kind"] for e in ev_low], ["ambient_low"])

        # High flare-up hold (30s).
        spike_at = low_fire + timedelta(seconds=10)
        evaluate_cook_alert_frame(
            _make_snapshot(
                spike_at, core_c=33.0, ambient_c=155.0, min_ambient_c=100.0, max_ambient_c=140.0, started_at=started
            ),
            spike_at, "F", tracker,
        )
        _, ev_high = evaluate_cook_alert_frame(
            _make_snapshot(
                spike_at + timedelta(seconds=35),
                core_c=34.0, ambient_c=155.0, min_ambient_c=100.0, max_ambient_c=140.0, started_at=started,
            ),
            spike_at + timedelta(seconds=35), "F", tracker,
        )
        self.assertEqual([e["kind"] for e in ev_high], ["ambient_high"])

    def test_milestones_and_progress_pct(self):
        t0 = datetime(2026, 12, 23, 14, 0, 0, tzinfo=UTC)
        started = t0
        milestones = [
            CookMilestone(id="wrap", label="Wrap brisket", kind="temp_c", value=73.9),
            CookMilestone(id="check", label="Check fire", kind="elapsed_minutes", value=20),
            CookMilestone(id="spritz", label="Spritz", kind="repeat_minutes", value=30),
        ]
        tracker = AlertTracker()

        status0, ev0 = evaluate_cook_alert_frame(
            _make_snapshot(t0, core_c=20.0, target_c=95.0, milestones=milestones, started_at=started),
            t0, "F", tracker,
        )
        self.assertEqual(ev0, [])
        self.assertEqual(status0["active_probes"][0]["progress_pct"], 0)

        # At 21 min & 74.5C -> both 'wrap' and 'check' fire once.
        t1 = started + timedelta(minutes=21)
        status1, ev1 = evaluate_cook_alert_frame(
            _make_snapshot(t1, core_c=74.5, target_c=95.0, milestones=milestones, started_at=started),
            t1, "F", tracker,
        )
        self.assertGreater(status1["active_probes"][0]["progress_pct"], 60)
        self.assertEqual({e["id"].split(":")[-1] for e in ev1}, {"wrap", "check"})

        # At 31 min -> repeating 'spritz' fires step 1.
        t2 = started + timedelta(minutes=31)
        _, ev2 = evaluate_cook_alert_frame(
            _make_snapshot(t2, core_c=75.0, target_c=95.0, milestones=milestones, started_at=started),
            t2, "F", tracker,
        )
        self.assertEqual(len(ev2), 1)
        self.assertEqual(ev2[0]["kind"], "milestone_reached")
        self.assertIn("Spritz", ev2[0]["title"])

        # Duplicate poll at 32 min does not re-fire step 1.
        t3 = started + timedelta(minutes=32)
        _, ev3 = evaluate_cook_alert_frame(
            _make_snapshot(t3, core_c=75.5, target_c=95.0, milestones=milestones, started_at=started),
            t3, "F", tracker,
        )
        self.assertEqual(ev3, [])

        # At 61 min -> repeating 'spritz' fires step 2.
        t4 = started + timedelta(minutes=61)
        _, ev4 = evaluate_cook_alert_frame(
            _make_snapshot(t4, core_c=80.0, target_c=95.0, milestones=milestones, started_at=started),
            t4, "F", tracker,
        )
        self.assertEqual(len(ev4), 1)
        self.assertTrue(ev4[0]["id"].endswith(":2"))
