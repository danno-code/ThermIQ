from datetime import UTC, datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase

from cook_lifecycle import CookLifecycleMonitor
from probes import ProbePredictionUpdate, ProbeStore
from sessions import SessionStore
from telemetry import Probe, SensorReading, TelemetrySnapshot


def _snap(
    probes: ProbeStore,
    now: datetime,
    *,
    core_c: float | None,
    amb_c: float | None,
    shaft_temps: list[float] | None = None,
    quality: str = "valid",
    probe_id: str = "probe-1",
) -> TelemetrySnapshot:
    readings: list[SensorReading] = []
    if core_c is not None or quality != "valid":
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id=probe_id,
                sensor_id=f"{probe_id}/food_core",
                sensor_type="food_core",
                temperature_c=core_c,
                measured_at=now,
                received_at=now,
                source="ble",
                quality=quality,
                simulated=False,
            )
        )
    if amb_c is not None or quality != "valid":
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id=probe_id,
                sensor_id=f"{probe_id}/ambient",
                sensor_type="ambient",
                temperature_c=amb_c,
                measured_at=now,
                received_at=now,
                source="ble",
                quality=quality,
                simulated=False,
            )
        )
    for idx, temp in enumerate(shaft_temps or []):
        readings.append(
            SensorReading(
                device_id="ble-relay",
                probe_id=probe_id,
                sensor_id=f"{probe_id}/shaft_{idx}",
                sensor_type="internal_shaft",
                sensor_index=idx,
                temperature_c=temp,
                measured_at=now,
                received_at=now,
                source="ble",
                quality="valid",
                simulated=False,
            )
        )
    raw = TelemetrySnapshot(
        source="ble",
        device_id="ble-relay",
        observed_at=now,
        probes=[Probe(id=probe_id, name="Probe 1")],
        readings=readings,
    )
    return probes.apply(raw)


class CookLifecycleMonitorTests(TestCase):
    def _setup_stores(self, directory: str):
        db_path = str(Path(directory) / "sessions.sqlite3")
        sessions = SessionStore(db_path)
        sessions.initialize()
        probes = ProbeStore(db_path)
        probes.initialize()
        return sessions, probes

    def test_auto_resting_door_check_ignore_resume_and_probe_removed_ends_cook_and_session(self):
        with TemporaryDirectory() as directory:
            sessions, probes = self._setup_stores(directory)
            monitor = CookLifecycleMonitor(probes, sessions=sessions)

            start_ts = datetime(2026, 12, 20, 2, 0, 0, tzinfo=UTC)
            probes.update_prediction(
                "probe-1",
                ProbePredictionUpdate(target_temp_c=76.67, started_at=start_ts),
            )
            session = sessions.start("Dinner Chicken", mode="ble")

            # Warm in 170°C oven for 10 min (below target 76.67°C -> 70°C core).
            for sec in range(0, 601, 10):
                now = start_ts + timedelta(seconds=sec)
                core = 12.0 + (70.0 - 12.0) * (sec / 600.0)
                amb = 170.0 if sec >= 120 else 30.0 + (140.0 * sec / 120.0)
                evts = monitor.step(_snap(probes, now, core_c=core, amb_c=amb), now, active_session=session)
                self.assertEqual(evts, [])

            # Brief 15s oven door check that rebounds should NOT switch to resting.
            door_base = start_ts + timedelta(seconds=610)
            for offset, amb in ((0, 125.0), (5, 130.0), (15, 145.0), (25, 168.0)):
                now = door_base + timedelta(seconds=offset)
                evts = monitor.step(_snap(probes, now, core_c=70.5, amb_c=amb), now, active_session=session)
                self.assertEqual(evts, [])
            self.assertIsNone(probes.list_predictions()["probe-1"].resting_started_at)

            # Pull food out onto counter below target (71°C -> carryover 73°C): ambient drops ~50°C for >= 25s.
            pull_base = door_base + timedelta(seconds=40)
            resting_fired = []
            for offset, amb in ((0, 125.0), (10, 112.0), (20, 100.0), (26, 94.0)):
                now = pull_base + timedelta(seconds=offset)
                evts = monitor.step(_snap(probes, now, core_c=72.0, amb_c=amb), now, active_session=session)
                resting_fired.extend(evts)
            self.assertEqual(len(resting_fired), 1)
            self.assertEqual(resting_fired[0]["action"], "resting")
            self.assertIsNotNone(probes.list_predictions()["probe-1"].resting_started_at)

            # Return food to hot oven for 20s -> automatically resumes On heat.
            resume_base = pull_base + timedelta(seconds=60)
            resumed = []
            for offset, amb in ((0, 140.0), (10, 155.0), (21, 165.0)):
                now = resume_base + timedelta(seconds=offset)
                evts = monitor.step(_snap(probes, now, core_c=72.5, amb_c=amb), now, active_session=session)
                resumed.extend(evts)
            self.assertEqual(len(resumed), 1)
            self.assertEqual(resumed[0]["action"], "resumed_on_heat")
            self.assertIsNone(probes.list_predictions()["probe-1"].resting_started_at)

            # Brief repositioning inside oven (core drops, then rebounds > 1.2°C/min) does NOT end cook.
            repos_base = resume_base + timedelta(seconds=40)
            for offset, core in ((0, 62.0), (10, 65.0), (20, 69.0), (30, 72.0)):
                now = repos_base + timedelta(seconds=offset)
                evts = monitor.step(_snap(probes, now, core_c=core, amb_c=165.0), now, active_session=session)
                self.assertFalse(any(e["action"] == "cook_ended" for e in evts))
            self.assertIsNotNone(probes.list_predictions()["probe-1"].started_at)

            # Pull food to rest again, then extract probe from hot meat to room air.
            remove_base = repos_base + timedelta(seconds=60)
            # Extraction cliff from 72°C -> 35°C in 20s at 38°C ambient, held >= 25s.
            ended = []
            for offset, core, amb in (
                (0, 50.0, 42.0),
                (10, 35.0, 38.0),
                (20, 27.0, 32.0),
                (27, 24.0, 28.0),
            ):
                now = remove_base + timedelta(seconds=offset)
                evts = monitor.step(_snap(probes, now, core_c=core, amb_c=amb), now, active_session=session)
                ended.extend(evts)

            self.assertTrue(any(e["action"] == "cook_ended" for e in ended))
            self.assertTrue(any(e["action"] == "session_finished" for e in ended))
            state = probes.list_predictions()["probe-1"]
            self.assertIsNone(state.started_at)
            self.assertIsNone(state.resting_started_at)
            # Target temp is preserved for future cooks.
            self.assertEqual(state.target_temp_c, 76.67)
            finished = sessions.list_sessions()[0]
            self.assertIsNotNone(finished.ended_at)

    def test_missing_packets_and_bare_room_air_orphan_session(self):
        with TemporaryDirectory() as directory:
            sessions, probes = self._setup_stores(directory)
            monitor = CookLifecycleMonitor(probes, sessions=sessions)

            # Active session with NO On-heat probes should never be auto-finished.
            sim_session = sessions.start("No Probe Session", mode="simulator")
            start_ts = datetime(2026, 12, 20, 2, 0, 0, tzinfo=UTC)
            self.assertEqual(
                monitor.step(_snap(probes, start_ts, core_c=None, amb_c=None, quality="missing"), start_ts, active_session=sim_session),
                [],
            )
            self.assertIsNone(sessions.list_sessions()[0].ended_at)

            # Orphaned bare-probe sitting at 22°C room air for >30m with flat shaft temps auto-ends after 60s.
            probes.update_prediction(
                "probe-1",
                ProbePredictionUpdate(target_temp_c=76.67, started_at=start_ts),
            )
            check_base = start_ts + timedelta(minutes=35)
            ended = []
            for offset in (0, 20, 40, 62):
                now = check_base + timedelta(seconds=offset)
                evts = monitor.step(
                    _snap(probes, now, core_c=22.1, amb_c=22.0, shaft_temps=[22.2, 22.1, 22.0, 22.1]),
                    now,
                    active_session=None,
                )
                ended.extend(evts)
            self.assertEqual(len(ended), 1)
            self.assertEqual(ended[0]["action"], "cook_ended")
            self.assertEqual(ended[0]["reason"], "room_air_orphan")
            self.assertIsNone(probes.list_predictions()["probe-1"].started_at)
