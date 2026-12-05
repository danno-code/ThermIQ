import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  buildAmbientProjectionPoints, computePredictionHistorySeconds, computePredictionWindow,
  detectProbeRemoved, formatPredictionSummary, formatRemainingDuration,
  predictAmbient, predictProbe, type SamplePoint,
} from './prediction.ts'
import type { Reading, Snapshot } from './telemetry.ts'

function makeReading(
  probeId: string,
  sensorType: Reading['sensor_type'],
  sensorIndex: number | null,
  tempC: number | null,
  tsMs: number,
  quality: Reading['quality'] = 'valid',
): Reading {
  return {
    probe_id: probeId,
    sensor_id: `${probeId}/${sensorType}${sensorIndex ?? ''}`,
    sensor_type: sensorType,
    sensor_index: sensorIndex,
    temperature_c: tempC,
    measured_at: new Date(tsMs).toISOString(),
    quality,
  }
}

/**
 * Simulate a physically realistic 2-node roast/brisket with 4 shaft sensors (Shaft 1 = tip, Shaft 4 = near ambient).
 */
function simulateTwoNodeCook({
  startMs,
  durationMin,
  stepSec = 10,
  probeId = 'p1',
  core0 = 12,
  shell0 = 14,
  ambientFn = () => 121,
  alphaExt = 0.014,
  alphaInt = 0.007,
  betaInt = 0.015,
  exposeOuterShaft = true,
  includeShaft = true,
}: {
  startMs: number
  durationMin: number
  stepSec?: number
  probeId?: string
  core0?: number
  shell0?: number
  ambientFn?: (min: number) => number
  alphaExt?: number
  alphaInt?: number
  betaInt?: number
  exposeOuterShaft?: boolean
  includeShaft?: boolean
}): { snapshots: Snapshot[]; finalCore: number; finalShell: number; trueCrossMin: number | null } {
  const snapshots: Snapshot[] = []
  let tc = core0
  let ts = shell0
  const dtMin = stepSec / 60
  const totalSteps = Math.round((durationMin * 60) / stepSec)

  for (let step = 0; step <= totalSteps; step++) {
    const tMin = step * dtMin
    const tMs = startMs + step * stepSec * 1000
    const amb = ambientFn(tMin)
    const readings: Reading[] = [
      makeReading(probeId, 'food_core', null, Number(tc.toFixed(2)), tMs),
      makeReading(probeId, 'ambient', null, Number(amb.toFixed(2)), tMs),
    ]
    if (includeShaft) {
      // Shaft 1 (index 0) near core -> Shaft 3 (index 2) outer submerged food -> Shaft 4 (index 3) optional air
      const s0 = tc + 0.35 * (ts - tc)
      const s1 = tc + 0.7 * (ts - tc)
      const s2 = ts
      const s3 = exposeOuterShaft ? amb - 4 : tc + 1.15 * (ts - tc)
      readings.push(
        makeReading(probeId, 'internal_shaft', 0, Number(s0.toFixed(2)), tMs),
        makeReading(probeId, 'internal_shaft', 1, Number(s1.toFixed(2)), tMs),
        makeReading(probeId, 'internal_shaft', 2, Number(s2.toFixed(2)), tMs),
        makeReading(probeId, 'internal_shaft', 3, Number(s3.toFixed(2)), tMs),
      )
    }
    snapshots.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: probeId, name: 'Probe 1' }],
      readings,
    })

    // Advance ODE via RK2
    const k1c = betaInt * (ts - tc)
    const k1s = alphaExt * (amb - ts) - alphaInt * (ts - tc)
    const tcMid = tc + 0.5 * dtMin * k1c
    const tsMid = ts + 0.5 * dtMin * k1s
    const ambMid = ambientFn(tMin + 0.5 * dtMin)
    const k2c = betaInt * (tsMid - tcMid)
    const k2s = alphaExt * (ambMid - tsMid) - alphaInt * (tsMid - tcMid)
    tc += dtMin * k2c
    ts += dtMin * k2s
  }

  return { snapshots, finalCore: tc, finalShell: ts, trueCrossMin: null }
}

test('predictAmbient estimates steady-state for holding/oscillating and ramping chambers', () => {
  const baseMs = Date.UTC(2026, 11, 4, 15, 0, 0)

  // Case 1: Thermostat-oscillating smoker around 110°C ± 3°C over 20 minutes
  const oscillating: SamplePoint[] = []
  for (let sec = 0; sec <= 20 * 60; sec += 15) {
    const temp = 110 + 3 * Math.sin((sec / 60) * Math.PI / 3)
    oscillating.push({ t: baseMs + sec * 1000, v: temp })
  }
  const steadyPred = predictAmbient(oscillating, baseMs + 20 * 60_000)
  assert.equal(steadyPred.state, 'steady')
  assert.ok(steadyPred.steadyStateC !== null && Math.abs(steadyPred.steadyStateC - 110) < 2.0)

  // Case 2: Preheating oven relaxing exponentially toward 175°C (tau = 8 min)
  const ramping: SamplePoint[] = []
  const targetAmb = 175
  for (let sec = 0; sec <= 10 * 60; sec += 10) {
    const min = sec / 60
    const temp = targetAmb - (targetAmb - 30) * Math.exp(-min / 8)
    ramping.push({ t: baseMs + sec * 1000, v: temp })
  }
  const rampPred = predictAmbient(ramping, baseMs + 10 * 60_000)
  assert.equal(rampPred.state, 'ramping')
  assert.ok(
    rampPred.steadyStateC !== null && Math.abs(rampPred.steadyStateC - targetAmb) < 8,
    `expected steadyStateC near 175, got ${rampPred.steadyStateC}`,
  )
  const curve = buildAmbientProjectionPoints(rampPred, baseMs + 10 * 60_000, baseMs + 40 * 60_000, 'C')
  assert.ok(curve.length >= 24)
  assert.ok(curve.at(-1)![1] > curve[0][1])
})

test('2-node model accurately projects food core ETA while excluding air-exposed outer shaft sensor', () => {
  const cookStart = Date.UTC(2026, 11, 4, 15, 0, 0)
  const targetC = 75

  // Run full ground-truth cook to find exact time when core crosses 75°C.
  const truth = simulateTwoNodeCook({ startMs: cookStart, durationMin: 180, stepSec: 10, exposeOuterShaft: true })
  const crossSnap = truth.snapshots.find((s) => (
    (s.readings.find((r) => r.sensor_type === 'food_core')?.temperature_c ?? 0) >= targetC
  ))
  assert.ok(crossSnap, 'ground truth cook should cross 75°C')
  const trueCrossMs = Date.parse(crossSnap.observed_at)

  // Take only the first 25 minutes of data and predict from t = 25m!
  const fitTimeMs = cookStart + 25 * 60_000
  const observed = truth.snapshots.filter((s) => Date.parse(s.observed_at) <= fitTimeMs)

  const pred = predictProbe(
    observed,
    { id: 'p1', name: 'Brisket', target_temp_c: targetC, prediction_started_at: new Date(cookStart).toISOString() },
    fitTimeMs,
  )

  assert.equal(pred.state, 'estimated')
  assert.equal(pred.model, 'two_node')
  // Shaft 4 (index 3) sits at 117°C (air-exposed), so only Shaft 1..3 (3 sensors) should be submerged.
  assert.equal(pred.submergedShaftCount, 3)
  assert.ok(pred.etaMs !== null && pred.remainingMs !== null)

  const trueRemainingMin = (trueCrossMs - fitTimeMs) / 60_000
  const predRemainingMin = pred.remainingMs / 60_000
  const relError = Math.abs(predRemainingMin - trueRemainingMin) / trueRemainingMin
  assert.ok(
    relError < 0.2,
    `2-node ETA (${predRemainingMin.toFixed(1)}m) should be within 20% of true (${trueRemainingMin.toFixed(1)}m)`,
  )
  assert.ok(pred.points.length >= 5)
  assert.equal(pred.points.at(-1)![1], targetC)
})

test('ignores pre-heat kitchen counter telemetry before prediction_started_at', () => {
  const counterStart = Date.UTC(2026, 11, 4, 14, 30, 0)
  const heatStart = Date.UTC(2026, 11, 4, 15, 0, 0)

  // 30 minutes sitting on cold counter (22°C ambient, 12°C meat)
  const counterSnaps: Snapshot[] = []
  for (let sec = 0; sec < 30 * 60; sec += 20) {
    const tMs = counterStart + sec * 1000
    counterSnaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Roast' }],
      readings: [
        makeReading('p1', 'food_core', null, 12.0, tMs),
        makeReading('p1', 'ambient', null, 22.0, tMs),
        makeReading('p1', 'internal_shaft', 0, 12.2, tMs),
      ],
    })
  }

  // Followed by 15 minutes on a 121°C smoker
  const cook = simulateTwoNodeCook({ startMs: heatStart, durationMin: 15, stepSec: 10 })
  const combined = [...counterSnaps, ...cook.snapshots]
  const fitTimeMs = heatStart + 15 * 60_000

  // Without started_at -> not_started (refuses to run projection!)
  const notStarted = predictProbe(
    combined,
    { id: 'p1', name: 'Roast', target_temp_c: 75, prediction_started_at: null },
    fitTimeMs,
  )
  assert.equal(notStarted.state, 'not_started')

  // With started_at = heatStart -> clean prediction ignoring counter data!
  const started = predictProbe(
    combined,
    { id: 'p1', name: 'Roast', target_temp_c: 75, prediction_started_at: new Date(heatStart).toISOString() },
    fitTimeMs,
  )
  assert.equal(started.state, 'estimated')
  assert.ok(started.steadyAmbientC !== null && started.steadyAmbientC > 115)
})

test('falls back to 1-node ambient exponential model when shaft sensors are absent', () => {
  const startMs = Date.UTC(2026, 11, 4, 15, 0, 0)
  const cook = simulateTwoNodeCook({
    startMs, durationMin: 20, stepSec: 10, includeShaft: false,
  })
  const fitTimeMs = startMs + 20 * 60_000
  const pred = predictProbe(
    cook.snapshots,
    { id: 'p1', name: 'Chicken', target_temp_c: 74, prediction_started_at: new Date(startMs).toISOString() },
    fitTimeMs,
  )
  assert.equal(pred.state, 'estimated')
  assert.equal(pred.model, 'one_node')
  assert.equal(pred.submergedShaftCount, 0)
  assert.ok(pred.remainingMs !== null && pred.remainingMs > 0)
})

test('handles N/A, reached, unreachable, stalled, disconnect/stale, and recovery cleanly', () => {
  const startMs = Date.UTC(2026, 11, 4, 15, 0, 0)
  const cook = simulateTwoNodeCook({
    startMs, durationMin: 12, stepSec: 10, ambientFn: () => 90,
  })
  const fitTimeMs = startMs + 12 * 60_000
  const startIso = new Date(startMs).toISOString()

  // Disabled (N/A)
  const disabled = predictProbe(cook.snapshots, { id: 'p1', name: 'P1', target_temp_c: null, prediction_started_at: startIso }, fitTimeMs)
  assert.equal(disabled.state, 'disabled')

  // Already reached
  const reached = predictProbe(
    cook.snapshots,
    { id: 'p1', name: 'P1', target_temp_c: Math.floor(cook.finalCore), prediction_started_at: startIso },
    fitTimeMs,
  )
  assert.equal(reached.state, 'reached')

  // Unreachable target (95°C core in 90°C chamber)
  const unreachable = predictProbe(cook.snapshots, { id: 'p1', name: 'P1', target_temp_c: 95, prediction_started_at: startIso }, fitTimeMs)
  assert.equal(unreachable.state, 'unreachable')
  assert.match(formatPredictionSummary(unreachable, 'C'), /Unreachable/)

  // Disconnected / missing latest reading -> unavailable
  const withDisconnect: Snapshot[] = [
    ...cook.snapshots,
    {
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(fitTimeMs + 4000).toISOString(),
      probes: [{ id: 'p1', name: 'P1' }],
      readings: [makeReading('p1', 'food_core', null, null, fitTimeMs + 4000, 'missing')],
    },
  ]
  const disconnected = predictProbe(
    withDisconnect,
    { id: 'p1', name: 'P1', target_temp_c: 75, prediction_started_at: startIso },
    fitTimeMs + 4000,
  )
  assert.equal(disconnected.state, 'unavailable')

  // Stale reading (>60s old) -> unavailable
  const stale = predictProbe(
    cook.snapshots,
    { id: 'p1', name: 'P1', target_temp_c: 75, prediction_started_at: startIso },
    fitTimeMs + 90_000,
  )
  assert.equal(stale.state, 'unavailable')

  // Recovery after brief disconnect resumes estimation cleanly
  const recovered: Snapshot[] = [
    ...withDisconnect,
    {
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(fitTimeMs + 8000).toISOString(),
      probes: [{ id: 'p1', name: 'P1' }],
      readings: [
        makeReading('p1', 'food_core', null, cook.finalCore + 0.1, fitTimeMs + 8000, 'valid'),
        makeReading('p1', 'ambient', null, 90, fitTimeMs + 8000, 'valid'),
      ],
    },
  ]
  const afterRecovery = predictProbe(
    recovered,
    { id: 'p1', name: 'P1', target_temp_c: 75, prediction_started_at: startIso },
    fitTimeMs + 8000,
  )
  assert.equal(afterRecovery.state, 'estimated')

  // Flat stalled core over 40 minutes -> stalled
  const flatSnaps: Snapshot[] = []
  for (let sec = 0; sec <= 40 * 60; sec += 20) {
    const tMs = startMs + sec * 1000
    flatSnaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'P1' }],
      readings: [
        makeReading('p1', 'food_core', null, 71.0, tMs),
        makeReading('p1', 'ambient', null, 110.0, tMs),
        makeReading('p1', 'internal_shaft', 0, 72.0, tMs),
      ],
    })
  }
  const stalled = predictProbe(
    flatSnaps,
    { id: 'p1', name: 'P1', target_temp_c: 95, prediction_started_at: startIso },
    startMs + 40 * 60_000,
  )
  assert.equal(stalled.state, 'stalled')
})

test('computePredictionWindow spans furthest active ETA and formats durations cleanly', () => {
  const fitMs = Date.UTC(2026, 11, 4, 16, 0, 0)
  const startMs = fitMs - 20 * 60_000
  const dummyAmbient = predictAmbient([], fitMs)
  const p1 = {
    probeId: 'p1', probeName: 'P1', state: 'estimated' as const, model: 'two_node' as const,
    targetTempC: 74, startedAtMs: startMs, currentCoreC: 60,
    etaMs: fitMs + 20 * 60_000, remainingMs: 20 * 60_000, elapsedMs: 20 * 60_000,
    steadyAmbientC: 120, effectiveShellCeilingC: 105, submergedShaftCount: 2, points: [], ambient: dummyAmbient,
  }
  const p2 = {
    ...p1, probeId: 'p2', probeName: 'P2',
    etaMs: fitMs + 6 * 60 * 60_000, remainingMs: 6 * 60 * 60_000,
  }

  const win = computePredictionWindow([p1, p2], fitMs)
  assert.ok(win.endMs > p2.etaMs!, 'window should include furthest active probe ETA + padding')
  assert.ok(win.startMs <= startMs, 'window should include cook start when shorter than proportional past')
  assert.equal(formatRemainingDuration(25_000), '<1m')
  assert.equal(formatRemainingDuration(42 * 60_000), '42m')
  assert.equal(formatRemainingDuration(135 * 60_000), '2h 15m')

  // <1m summary omits '~' prefix (no "~<1m")
  const underMin = formatPredictionSummary(
    { ...p1, remainingMs: 30_000, etaMs: fitMs + 30_000 },
    'F',
    () => '5:20 PM',
  )
  assert.equal(underMin, '<1m (5:20 PM)')
})

test('warming_up grace period gates noisy early thermal lag until core starts rising', () => {
  const startMs = Date.UTC(2026, 11, 4, 15, 0, 0)
  const snaps: Snapshot[] = []
  for (let sec = 0; sec <= 5 * 60; sec += 15) {
    const tMs = startMs + sec * 1000
    // Core barely moves (+0.4C) while outer shaft warms quickly during first 5 minutes
    const core = 21.0 + (sec / 300) * 0.4
    snaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Potato' }],
      readings: [
        makeReading('p1', 'food_core', null, Number(core.toFixed(2)), tMs),
        makeReading('p1', 'ambient', null, 195.0, tMs),
        makeReading('p1', 'internal_shaft', 2, 23 + (sec / 300) * 18, tMs),
        makeReading('p1', 'internal_shaft', 3, 30 + (sec / 300) * 35, tMs),
      ],
    })
  }
  const pred = predictProbe(
    snaps,
    { id: 'p1', name: 'Potato', target_temp_c: 96, prediction_started_at: new Date(startMs).toISOString() },
    startMs + 5 * 60_000,
  )
  assert.equal(pred.state, 'warming_up')
  assert.match(formatPredictionSummary(pred, 'F'), /Warming up/)
})

test('predictAmbient switches cleanly to steady after initial probe warmup without low drag', () => {
  const startMs = Date.UTC(2026, 11, 4, 15, 0, 0)
  const samples: SamplePoint[] = []
  // 0-3m: rapid probe-handle warm-up from 22C to 196C; 3-14m: steady 196C +/- 1.5C
  for (let sec = 0; sec <= 14 * 60; sec += 15) {
    const min = sec / 60
    const temp = min < 3
      ? 22 + (196 - 22) * (1 - Math.exp(-min / 0.8))
      : 196 + 1.5 * Math.sin(min)
    samples.push({ t: startMs + sec * 1000, v: temp })
  }
  const pred = predictAmbient(samples, startMs + 14 * 60_000)
  assert.equal(pred.state, 'steady')
  assert.ok(
    pred.steadyStateC !== null && Math.abs(pred.steadyStateC - 196) < 2.5,
    `expected steady ambient near 196C without warmup drag, got ${pred.steadyStateC}`,
  )
})

test('detects resting after oven pull, probe removal cliff, and ignores brief door-open or reinsertion', () => {
  const startMs = Date.UTC(2026, 11, 4, 15, 0, 0)
  const startIso = new Date(startMs).toISOString()
  const targetC = 96

  // Build cook reaching 98C at t=20m, oven pull resting gently (98 -> 90C over 10m), then probe removal at t=31m
  const snaps: Snapshot[] = []
  for (let sec = 0; sec <= 34 * 60; sec += 20) {
    const min = sec / 60
    const tMs = startMs + sec * 1000
    let core = 22 + Math.min(20, min) * 3.8 // hits 98C at min=20
    let amb = 198
    if (min > 20 && min <= 30) {
      // Resting on counter: ambient drops to 45C, core cools gently (-0.8C/min)
      amb = Math.max(45, 198 - (min - 20) * 40)
      core = 98 - (min - 20) * 0.8
    } else if (min > 30) {
      // Probe physically pulled out of food: steep core cliff (-30C/min) toward 23C room air
      amb = 23
      core = Math.max(23, 90 - (min - 30) * 30)
    }
    snaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'P1' }],
      readings: [
        makeReading('p1', 'food_core', null, Number(core.toFixed(2)), tMs),
        makeReading('p1', 'ambient', null, Number(amb.toFixed(2)), tMs),
      ],
    })
  }

  // At t=26m (pulled from oven, resting at 93.2C < 96C target) -> resting (not unreachable!)
  const restTime = startMs + 26 * 60_000
  const resting = predictProbe(
    snaps.filter((s) => Date.parse(s.observed_at) <= restTime),
    { id: 'p1', name: 'P1', target_temp_c: targetC, prediction_started_at: startIso },
    restTime,
  )
  assert.equal(resting.state, 'resting')
  assert.equal(formatPredictionSummary(resting, 'F'), 'Target reached · Resting')

  // At t=32m (pulled out of food) -> removed
  const removedTime = startMs + 32 * 60_000
  const removed = predictProbe(
    snaps.filter((s) => Date.parse(s.observed_at) <= removedTime),
    { id: 'p1', name: 'P1', target_temp_c: targetC, prediction_started_at: startIso },
    removedTime,
  )
  assert.equal(removed.state, 'removed')
  assert.equal(formatPredictionSummary(removed, 'F'), 'Probe removed')

  // Brief removal followed by reinsertion warming back up (> +1C/min) should NOT stay stuck in removed
  const reinsertedCore: SamplePoint[] = [
    { t: startMs, v: 60 },
    { t: startMs + 20_000, v: 75 },
    { t: startMs + 40_000, v: 58 }, // cliff
    { t: startMs + 60_000, v: 62 },
    { t: startMs + 80_000, v: 65 },
  ]
  assert.equal(detectProbeRemoved(reinsertedCore, [{ t: startMs + 80_000, v: 180 }]), false)
})

test('computePredictionHistorySeconds scales fetch window cleanly with cook elapsed time', () => {
  const now = Date.UTC(2026, 11, 4, 16, 0, 0)
  assert.equal(computePredictionHistorySeconds([], now), 600)
  assert.equal(computePredictionHistorySeconds([{ prediction_started_at: new Date(now - 3 * 60_000).toISOString() }], now), 600)
  assert.equal(computePredictionHistorySeconds([{ prediction_started_at: new Date(now - 12 * 60_000).toISOString() }], now), 1200)
  assert.equal(computePredictionHistorySeconds([{ prediction_started_at: new Date(now - 40 * 60_000).toISOString() }], now), 3600)
  assert.equal(computePredictionHistorySeconds([{ prediction_started_at: new Date(now - 5 * 3600_000).toISOString() }], now), 14400)
})
