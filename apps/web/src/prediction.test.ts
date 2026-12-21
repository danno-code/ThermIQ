import assert from 'node:assert/strict'
import { test } from 'node:test'
import { FOOD_PROFILES, getFoodProfile } from './foodProfiles.ts'
import { buildProbeSeriesData } from './history.ts'
import {
  buildAmbientProjectionPoints, celsiusToDisplay, computePredictionHistorySeconds,
  computePredictionWindow, detectProbeRemoved, detectPulledForRest, detectShaftExposure, displayThicknessToMm,
  formatPredictionSummary, formatRemainingDuration, formatThicknessEstimate,
  mmToDisplayThickness, predictAmbient, predictProbe, type SamplePoint,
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
    probeId: 'p1', probeName: 'P1', foodType: 'general' as const, foodLabel: 'General (Auto)',
    state: 'estimated' as const, model: 'two_node' as const,
    targetTempC: 74, targetAmbientC: null, knownThicknessMm: null,
    startedAtMs: startMs, restingStartedAtMs: null, targetReached: false, detectedHeatStartMs: null, currentCoreC: 60,
    etaMs: fitMs + 20 * 60_000, remainingMs: 20 * 60_000, elapsedMs: 20 * 60_000,
    steadyAmbientC: 120, effectiveShellCeilingC: 105, submergedShaftCount: 2,
    shaftSensors: [], thicknessEstimate: null, placementWarning: null, exposureWarning: null, points: [], ambient: dummyAmbient,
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

test('food profiles expose calibrated defaults and salmon locks on early during a fast fillet cook', () => {
  assert.deepEqual(FOOD_PROFILES.map((p) => p.id), [
    'general',
    'salmon',
    'white_fish',
    'chicken_breast',
    'whole_poultry',
    'steak',
    'beef_roast',
    'brisket',
    'pork_chop_loin',
    'pork_shoulder',
    'sausage',
    'russet_potato',
  ])
  for (const profile of FOOD_PROFILES) {
    assert.match(profile.id, /^[a-z][a-z0-9_]{0,39}$/)
    if (profile.phaseFactor) {
      for (const tempC of [10, 45, 55, 68, 75, 85, 96]) {
        const f = profile.phaseFactor(tempC)
        assert.ok(f >= 0.65 && f <= 1.05, `${profile.id} phaseFactor(${tempC}) out of bounds: ${f}`)
      }
    }
  }
  assert.equal(getFoodProfile(null).id, 'general')
  assert.equal(getFoodProfile('unknown_food').id, 'general')
  assert.equal(celsiusToDisplay(getFoodProfile('russet_potato').defaultTargetC!, 'F'), 205)
  assert.equal(celsiusToDisplay(getFoodProfile('salmon').defaultTargetC!, 'F'), 125)
  assert.equal(celsiusToDisplay(getFoodProfile('white_fish').defaultTargetC!, 'F'), 135)
  assert.equal(celsiusToDisplay(getFoodProfile('chicken_breast').defaultTargetC!, 'F'), 165)
  assert.equal(celsiusToDisplay(getFoodProfile('whole_poultry').defaultTargetC!, 'F'), 165)
  assert.equal(celsiusToDisplay(getFoodProfile('steak').defaultTargetC!, 'F'), 130)
  assert.equal(celsiusToDisplay(getFoodProfile('beef_roast').defaultTargetC!, 'F'), 135)
  assert.equal(celsiusToDisplay(getFoodProfile('brisket').defaultTargetC!, 'F'), 203)
  assert.equal(celsiusToDisplay(getFoodProfile('pork_chop_loin').defaultTargetC!, 'F'), 145)
  assert.equal(celsiusToDisplay(getFoodProfile('pork_shoulder').defaultTargetC!, 'F'), 203)
  assert.equal(celsiusToDisplay(getFoodProfile('sausage').defaultTargetC!, 'F'), 160)

  // Simulate a fast ~14-minute salmon fillet cook (core 8°C -> 51.67°C / 125°F in a 204°C / 400°F oven)
  // where only Shaft 1 & 2 are inside the thin fillet while Shaft 3 & 4 sit near glaze/air,
  // and the metal probe handle takes 3.5 minutes to warm from 24°C up to ~195°C!
  const startMs = Date.UTC(2026, 11, 13, 1, 0, 0)
  const targetC = 51.67
  const cookerTargetC = 204.44
  const snaps: Snapshot[] = []
  let tc = 8
  let ts = 10
  let crossMs: number | null = null
  const stepSec = 5
  const dtMin = stepSec / 60
  for (let sec = 0; sec <= 22 * 60; sec += stepSec) {
    const min = sec / 60
    const tMs = startMs + sec * 1000
    // Probe ambient handle warms up exponentially from 24°C toward 195°C local rack temp (tau = 1.4m)
    const measuredAmb = 195 - (195 - 24) * Math.exp(-min / 1.4)
    if (crossMs === null && tc >= targetC) crossMs = tMs

    const s0 = tc + 0.5 * (ts - tc)
    const s1 = ts
    // Shaft 3 & 4 partially exposed on a thin 25mm fillet (>65% toward ambient)
    const s2 = tc + 0.72 * Math.max(10, measuredAmb - tc)
    const s3 = Math.max(ts + 5, measuredAmb - 6)

    snaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Salmon' }],
      readings: [
        makeReading('p1', 'food_core', null, Number(tc.toFixed(2)), tMs),
        makeReading('p1', 'ambient', null, Number(measuredAmb.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 0, Number(s0.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 1, Number(s1.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 2, Number(s2.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 3, Number(s3.toFixed(2)), tMs),
      ],
    })

    const teff = 96
    const k1c = 0.16 * (ts - tc)
    const k1s = 0.085 * (teff - ts)
    tc += dtMin * 0.16 * ((ts + 0.5 * dtMin * k1s) - (tc + 0.5 * dtMin * k1c))
    ts += dtMin * 0.085 * (teff - (ts + 0.5 * dtMin * k1s))
  }

  assert.ok(crossMs !== null, 'simulated salmon cook should reach 125°F')

  // Check at t = 3 minutes (less than 25% into the fast cook, while probe handle is still ramping!):
  const earlyFitMs = startMs + 3 * 60_000
  const observed = snaps.filter((s) => Date.parse(s.observed_at) <= earlyFitMs)
  const salmonPred = predictProbe(
    observed,
    {
      id: 'p1',
      name: 'Salmon',
      food_type: 'salmon',
      target_temp_c: targetC,
      target_ambient_c: cookerTargetC,
      prediction_started_at: new Date(startMs).toISOString(),
    },
    earlyFitMs,
  )

  assert.equal(salmonPred.state, 'estimated')
  assert.equal(salmonPred.foodType, 'salmon')
  assert.equal(salmonPred.submergedShaftCount, 2, 'should exclude partially exposed Shaft 3 & 4 on thin fillet')
  const trueRemMin = (crossMs - earlyFitMs) / 60_000
  const predRemMin = (salmonPred.remainingMs ?? 0) / 60_000
  assert.ok(
    Math.abs(predRemMin - trueRemMin) <= 3.0,
    `salmon ETA at t=3m (${predRemMin.toFixed(1)}m) should be within 3m of true (${trueRemMin.toFixed(1)}m)`,
  )
})

test('per-probe targetAmbientC anchors early warmup and hands off smoothly to stabilized probe ambient', () => {
  const startMs = Date.UTC(2026, 11, 13, 1, 0, 0)
  const cookerTargetC = 204.44 // 400°F dial, while local probe rack stabilizes at 190°C (374°F)
  const samples: SamplePoint[] = []
  for (let sec = 0; sec <= 15 * 60; sec += 15) {
    const min = sec / 60
    const temp = min < 3.5
      ? 24 + (190 - 24) * (1 - Math.exp(-min / 1.0))
      : 190 + 0.8 * Math.sin(min)
    samples.push({ t: startMs + sec * 1000, v: temp })
  }

  // 1. At t = 2 min (handle only at ~168°C and still climbing fast): anchored near 204.4°C cooker target!
  const early = predictAmbient(
    samples.filter((s) => s.t <= startMs + 2 * 60_000),
    startMs + 2 * 60_000,
    30 * 60_000,
    { targetAmbientC: cookerTargetC, startedAtMs: startMs },
  )
  assert.equal(early.state, 'ramping')
  assert.ok(
    early.steadyStateC !== null && Math.abs(early.steadyStateC - cookerTargetC) < 8,
    `early warmup should anchor near 204.4°C cooker target, got ${early.steadyStateC}`,
  )

  // 2. At t = 15 min (~11 min of steady ~190°C readings): probe's real local ambient takes over!
  const stabilized = predictAmbient(
    samples,
    startMs + 15 * 60_000,
    30 * 60_000,
    { targetAmbientC: cookerTargetC, startedAtMs: startMs },
  )
  assert.equal(stabilized.state, 'steady')
  assert.ok(
    stabilized.steadyStateC !== null && Math.abs(stabilized.steadyStateC - 190) < 2.0,
    `stabilized ambient should hand off to ~190°C measured sensor, got ${stabilized.steadyStateC}`,
  )

  // 3. When ambient sensor is missing/stale, targetAmbientC provides fallback so projection still works
  const fallback = predictAmbient([], startMs + 2 * 60_000, 30 * 60_000, {
    targetAmbientC: cookerTargetC,
    startedAtMs: startMs,
  })
  assert.equal(fallback.steadyStateC, cookerTargetC)
})

test('chicken breast, steak, and brisket starter profiles project accurately across cook regimes', () => {
  const startMs = Date.UTC(2026, 11, 13, 2, 0, 0)

  for (const scenario of [
    { id: 'steak', beta0: 0.135, kShell: 0.075, teff: 98, ambC: 190, durMin: 22, checkMin: 4 },
    { id: 'chicken_breast', beta0: 0.115, kShell: 0.068, teff: 100, ambC: 190, durMin: 35, checkMin: 6 },
    { id: 'brisket', beta0: 0.018, kShell: 0.014, teff: 100, ambC: 110, durMin: 420, checkMin: 60 },
  ] as const) {
    const profile = getFoodProfile(scenario.id)
    const targetC = profile.defaultTargetC!
    const snaps: Snapshot[] = []
    let tc = 7
    let ts = 9
    let crossMs: number | null = null
    const stepSec = scenario.durMin > 100 ? 30 : 10
    const dtMin = stepSec / 60
    for (let sec = 0; sec <= scenario.durMin * 60; sec += stepSec) {
      const tMs = startMs + sec * 1000
      if (crossMs === null && tc >= targetC) crossMs = tMs
      snaps.push({
        source: 'ble',
        device_id: 'ble-relay',
        observed_at: new Date(tMs).toISOString(),
        probes: [{ id: 'p1', name: profile.label }],
        readings: [
          makeReading('p1', 'food_core', null, Number(tc.toFixed(2)), tMs),
          makeReading('p1', 'ambient', null, scenario.ambC, tMs),
          makeReading('p1', 'internal_shaft', 0, Number((tc + 0.4 * (ts - tc)).toFixed(2)), tMs),
          makeReading('p1', 'internal_shaft', 1, Number(ts.toFixed(2)), tMs),
        ],
      })
      const phase = profile.phaseFactor ? profile.phaseFactor(tc) : 1
      const k1c = scenario.beta0 * phase * (ts - tc)
      const k1s = scenario.kShell * (scenario.teff - ts)
      const tcMid = tc + 0.5 * dtMin * k1c
      const tsMid = ts + 0.5 * dtMin * k1s
      const phaseMid = profile.phaseFactor ? profile.phaseFactor(tcMid) : 1
      tc += dtMin * scenario.beta0 * phaseMid * (tsMid - tcMid)
      ts += dtMin * scenario.kShell * (scenario.teff - tsMid)
    }

    assert.ok(crossMs !== null, `${scenario.id} should cross target ${targetC}C`)
    const fitMs = startMs + scenario.checkMin * 60_000
    const pred = predictProbe(
      snaps.filter((s) => Date.parse(s.observed_at) <= fitMs),
      {
        id: 'p1',
        name: profile.label,
        food_type: scenario.id,
        target_temp_c: targetC,
        target_ambient_c: scenario.ambC,
        prediction_started_at: new Date(startMs).toISOString(),
      },
      fitMs,
    )
    assert.equal(pred.state, 'estimated', `${scenario.id} should be estimated at t=${scenario.checkMin}m`)
    const trueRem = (crossMs - fitMs) / 60_000
    const predRem = (pred.remainingMs ?? 0) / 60_000
    const relErr = Math.abs(predRem - trueRem) / trueRem
    assert.ok(
      relErr < 0.15,
      `${scenario.id} ETA (${predRem.toFixed(1)}m) should be within 15% of true (${trueRem.toFixed(1)}m)`,
    )
  }
})

test('estimates shortest-axis food thickness across thin/medium/thick PDE salmon fillets and preserves estimate during rest', () => {
  // 1D finite-difference slab heat-conduction PDE across vertical thickness H (mm)
  // with angled 65mm horizontal probe insertion so multiple shaft sensors are submerged even in thin fillets.
  function simulateSalmonSlabPDE(thicknessMm: number, durationMin: number, restAfterMin: number | null = null) {
    const alpha = 8.5 // mm^2/min
    const hConv = 0.045
    const N = 36
    const halfH = thicknessMm / 2
    const dz = halfH / N
    let T = new Array<number>(N + 1).fill(6)
    const dtMin = Math.min(0.002, 0.2 * (dz * dz) / alpha)
    const stepsPerSample = Math.max(1, Math.round((5 / 60) / dtMin))
    const actualDt = (5 / 60) / stepsPerSample
    const startMs = Date.UTC(2026, 11, 13, 18, 0, 0)
    const snaps: Snapshot[] = []
    const shaftDepths = [5, 28, 52, 76]
    const totalSamples = Math.round((durationMin * 60) / 5)

    for (let s = 0; s <= totalSamples; s++) {
      const min = (s * 5) / 60
      const tMs = startMs + s * 5000
      const inOven = restAfterMin === null || min <= restAfterMin
      const envTempC = inOven ? 204 : 23
      const measuredAmb = inOven
        ? 204 - (204 - 24) * Math.exp(-min / 1.3)
        : 23 + (204 - 23) * Math.exp(-(min - (restAfterMin ?? min)) / 0.8)

      const sampleAtZ = (zAbs: number) => {
        if (zAbs >= halfH) {
          const excess = Math.min(1, (zAbs - halfH) / 15)
          return T[N] + (0.35 + 0.6 * excess) * (measuredAmb - T[N])
        }
        return T[Math.min(N, Math.max(0, Math.round((zAbs / halfH) * N)))]
      }

      const shaftTemps = shaftDepths.map((d) => (
        sampleAtZ(halfH * (0.08 + 0.92 * Math.max(0, d - 5) / 60))
      ))

      snaps.push({
        source: 'ble',
        device_id: 'ble-relay',
        observed_at: new Date(tMs).toISOString(),
        probes: [{ id: 'p1', name: 'Salmon' }],
        readings: [
          makeReading('p1', 'food_core', null, Number(T[0].toFixed(2)), tMs),
          makeReading('p1', 'ambient', null, Number(measuredAmb.toFixed(2)), tMs),
          ...shaftTemps.map((v, idx) => makeReading('p1', 'internal_shaft', idx, Number(v.toFixed(2)), tMs)),
        ],
      })

      for (let k = 0; k < stepsPerSample; k++) {
        const next = T.slice()
        next[0] = T[0] + actualDt * alpha * (2 * (T[1] - T[0])) / (dz * dz)
        for (let i = 1; i < N; i++) {
          next[i] = T[i] + actualDt * alpha * (T[i + 1] - 2 * T[i] + T[i - 1]) / (dz * dz)
        }
        const tSurf = T[N]
        const effAmb = inOven && tSurf > 87 ? 92 + 0.08 * (envTempC - 92) : envTempC
        const flux = (inOven && tSurf > 87 ? hConv * 2.2 : hConv) * (effAmb - tSurf)
        next[N] = T[N] + actualDt * alpha * (2 * (T[N - 1] - T[N]) / (dz * dz) + (2 * flux) / dz)
        T = next
      }
    }
    return { snaps, startMs }
  }

  const estimates: Record<number, number> = {}
  for (const trueMm of [18, 26, 36]) {
    const checkMin = trueMm <= 26 ? 9 : 13
    const { snaps, startMs } = simulateSalmonSlabPDE(trueMm, checkMin)
    const fitMs = startMs + checkMin * 60_000
    const pred = predictProbe(
      snaps,
      {
        id: 'p1',
        name: 'Salmon',
        food_type: 'salmon',
        target_temp_c: 51.67,
        target_ambient_c: 204,
        prediction_started_at: new Date(startMs).toISOString(),
      },
      fitMs,
    )
    assert.ok(pred.thicknessEstimate !== null, `expected thickness estimate for ${trueMm}mm salmon`)
    assert.equal(pred.thicknessEstimate.basis, 'two_node')
    assert.ok(
      Math.abs(pred.thicknessEstimate.thicknessMm - trueMm) <= 3.5,
      `estimated ${pred.thicknessEstimate.thicknessMm}mm should be within 3.5mm of true ${trueMm}mm`,
    )
    estimates[trueMm] = pred.thicknessEstimate.thicknessMm
  }
  assert.ok(estimates[18] < estimates[26] && estimates[26] < estimates[36], 'thickness estimates must increase monotonically')

  // Verify thickness works when Target is N/A (disabled), persists cleanly during counter carryover & resting, and clears on removal!
  const { snaps: fullCook, startMs } = simulateSalmonSlabPDE(26, 22, 11.5)
  const startIso = new Date(startMs).toISOString()

  // 1. Target = null (N/A) at t = 9m still computes thicknessEstimate once On heat is active
  const at9m = startMs + 9 * 60_000
  const snaps9m = fullCook.filter((s) => Date.parse(s.observed_at) <= at9m)
  const naTargetPred = predictProbe(
    snaps9m,
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: null, prediction_started_at: startIso },
    at9m,
  )
  assert.equal(naTargetPred.state, 'disabled')
  assert.ok(naTargetPred.thicknessEstimate !== null)
  assert.match(formatThicknessEstimate(naTargetPred.thicknessEstimate, 'F'), /^~1\.[01]" \(2[4-8] mm\)$/)
  assert.match(formatThicknessEstimate(naTargetPred.thicknessEstimate, 'C'), /^~2[4-8] mm \(1\.[01]"\)$/)

  // 2. Pulled from oven at t = 11.5m (core > 125°F) and resting on 23°C counter through t = 21m -> thickness stays locked!
  const at11_5m = startMs + 11.5 * 60_000
  const pullPred = predictProbe(
    fullCook.filter((s) => Date.parse(s.observed_at) <= at11_5m),
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: 51.67, prediction_started_at: startIso },
    at11_5m,
  )
  const at21m = startMs + 21 * 60_000
  const restPred = predictProbe(
    fullCook.filter((s) => Date.parse(s.observed_at) <= at21m),
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: 51.67, prediction_started_at: startIso },
    at21m,
  )
  assert.equal(restPred.state, 'resting')
  assert.ok(pullPred.thicknessEstimate !== null && restPred.thicknessEstimate !== null)
  assert.ok(
    Math.abs(restPred.thicknessEstimate.thicknessMm - pullPred.thicknessEstimate.thicknessMm) <= 1.0,
    `resting thickness (${restPred.thicknessEstimate.thicknessMm}mm) should match end-of-heat (${pullPred.thicknessEstimate.thicknessMm}mm)`,
  )

  // 3. Probe pulled out of salmon (steep core cliff) -> clears thicknessEstimate
  const removedSnaps: Snapshot[] = [
    ...fullCook,
    {
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(at21m + 60_000).toISOString(),
      probes: [{ id: 'p1', name: 'Salmon' }],
      readings: [
        makeReading('p1', 'food_core', null, 25, at21m + 60_000),
        makeReading('p1', 'ambient', null, 23, at21m + 60_000),
      ],
    },
  ]
  const removedPred = predictProbe(
    removedSnaps,
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: 51.67, prediction_started_at: startIso },
    at21m + 60_000,
  )
  assert.equal(removedPred.state, 'removed')
  assert.equal(removedPred.thicknessEstimate, null)
})

test('predictAmbient adapts smoothly to slow evaporative boundary-layer climbs with sawtooth and ignores cooker target after pull', () => {
  const startMs = Date.UTC(2026, 11, 14, 1, 25, 0)
  const cookerTargetC = 135 // 275°F dial while moist salmon boundary layer climbs slowly toward ~113°C (235°F)
  const samples: SamplePoint[] = []

  for (let sec = 0; sec <= 50 * 60; sec += 15) {
    const min = sec / 60
    let tempC: number
    if (min <= 43) {
      // Slow evaporative boundary-layer ramp (tau = 14m) toward 113°C + ±0.9°C (1.6°F) oven thermostat sawtooth
      const sawtooth = 0.9 * Math.sin((min * 2 * Math.PI) / 2.6)
      tempC = 113 - (113 - 20) * Math.exp(-min / 14) + (min > 8 ? sawtooth : 0)
    } else {
      // Pulled out of oven onto kitchen counter -> cools rapidly toward 32°C
      tempC = 32 + (110 - 32) * Math.exp(-(min - 43) / 3.5)
    }
    samples.push({ t: startMs + sec * 1000, v: tempC })
  }

  // 1. At t = 13m (5:38 PM case): forecast leaves "Now" without an artificial 10x upward kink to 275°F!
  const t13 = startMs + 13 * 60_000
  const pred13 = predictAmbient(
    samples.filter((s) => s.t <= t13),
    t13,
    30 * 60_000,
    { targetAmbientC: cookerTargetC, startedAtMs: startMs },
  )
  assert.equal(pred13.state, 'ramping')
  assert.ok(pred13.currentC !== null && pred13.steadyStateC !== null)
  // Initial forecast slope (steadyStateC - currentC) / tauMin should match actual ~2–4°C/min climb, NOT >10°C/min!
  const initialForecastSlope13 = (pred13.steadyStateC - pred13.currentC) / (pred13.tauMs / 60_000)
  assert.ok(
    initialForecastSlope13 > 0.5 && initialForecastSlope13 < 5.5,
    `expected smooth slope continuity at t=13m, got ${initialForecastSlope13.toFixed(2)}°C/min`,
  )

  // 2. At t = 29m (5:55 PM sawtooth case): must NOT bend downward below currentC while climbing!
  const t29 = startMs + 29 * 60_000
  const pred29 = predictAmbient(
    samples.filter((s) => s.t <= t29),
    t29,
    30 * 60_000,
    { targetAmbientC: cookerTargetC, startedAtMs: startMs },
  )
  assert.ok(pred29.currentC !== null && pred29.steadyStateC !== null)
  assert.ok(
    pred29.steadyStateC >= pred29.currentC,
    `steadyStateC (${pred29.steadyStateC.toFixed(2)}°C) must not bend downward below currentC (${pred29.currentC.toFixed(2)}°C) during sawtooth climb`,
  )

  // 3. At t = 48m (resting on counter after oven pull): must project cooling, NOT blend 35% of 275°F!
  const t48 = startMs + 48 * 60_000
  const pred48 = predictAmbient(
    samples.filter((s) => s.t <= t48),
    t48,
    30 * 60_000,
    { targetAmbientC: cookerTargetC, startedAtMs: startMs },
  )
  assert.ok(
    pred48.steadyStateC !== null && pred48.currentC !== null && pred48.steadyStateC < pred48.currentC,
    `post-pull ambient should project downward cooling, got steadyStateC=${pred48.steadyStateC} vs current=${pred48.currentC}`,
  )
})

test('detects past_center and shallow_insertion placement warnings without false alarms during centered cook or rest', () => {
  const startMs = Date.UTC(2026, 11, 14, 2, 0, 0)
  const startIso = new Date(startMs).toISOString()

  // 1. Pushed too deep / tip touching hot pan: Shaft 1 (index 0) is +2.4°C warmer than Shaft 2 (index 1)
  const pastCenterSnaps: Snapshot[] = []
  for (let sec = 0; sec <= 10 * 60; sec += 10) {
    const min = sec / 60
    const tMs = startMs + sec * 1000
    const s1 = 10 + min * 2.2 // true cold center is at Shaft 2!
    const s0 = s1 + 2.4 // tip pushed past center toward hot pan
    const s2 = s1 + 4.0
    const s3 = s1 + 11.0
    pastCenterSnaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Salmon' }],
      readings: [
        makeReading('p1', 'food_core', null, Number(s1.toFixed(2)), tMs),
        makeReading('p1', 'ambient', null, 175, tMs),
        makeReading('p1', 'internal_shaft', 0, Number(s0.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 1, Number(s1.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 2, Number(s2.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 3, Number(s3.toFixed(2)), tMs),
      ],
    })
  }
  const pastCenterPred = predictProbe(
    pastCenterSnaps,
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: 62.78, prediction_started_at: startIso },
    startMs + 10 * 60_000,
  )
  assert.equal(pastCenterPred.placementWarning?.kind, 'past_center')

  // 2. Shallow insertion: Shaft 2..4 all exposed near 175°C oven air (>65% from tip toward ambient)
  const shallowSnaps: Snapshot[] = []
  for (let sec = 0; sec <= 8 * 60; sec += 10) {
    const min = sec / 60
    const tMs = startMs + sec * 1000
    const core = 12 + min * 2.8
    shallowSnaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Steak' }],
      readings: [
        makeReading('p1', 'food_core', null, Number(core.toFixed(2)), tMs),
        makeReading('p1', 'ambient', null, 185, tMs),
        makeReading('p1', 'internal_shaft', 0, Number(core.toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 1, Number((core + 0.72 * (185 - core)).toFixed(2)), tMs),
        makeReading('p1', 'internal_shaft', 2, 176, tMs),
        makeReading('p1', 'internal_shaft', 3, 182, tMs),
      ],
    })
  }
  const shallowPred = predictProbe(
    shallowSnaps,
    { id: 'p1', name: 'Steak', food_type: 'steak', target_temp_c: 54.44, prediction_started_at: startIso },
    startMs + 8 * 60_000,
  )
  assert.equal(shallowPred.placementWarning?.kind, 'shallow_insertion')

  // 3. Normal centered cook produces zero placement warnings
  const normalCook = simulateTwoNodeCook({ startMs, durationMin: 20, stepSec: 10 })
  const normalPred = predictProbe(
    normalCook.snapshots,
    { id: 'p1', name: 'Roast', food_type: 'beef_roast', target_temp_c: 57.22, prediction_started_at: startIso },
    startMs + 20 * 60_000,
  )
  assert.equal(normalPred.placementWarning, null)
})

test('known_thickness_mm anchors early ETA, detects vertical off-center placement, auto-detects unstarted heat entry, and classifies 4 shaft sensors', () => {
  assert.equal(displayThicknessToMm(1.0, 'F'), 25.4)
  assert.equal(mmToDisplayThickness(25.4, 'F'), 1)
  assert.equal(displayThicknessToMm(32, 'C'), 32)
  assert.equal(mmToDisplayThickness(32, 'C'), 32)

  // 1. Pre-cook counter (10 min at 22°C ambient) -> placed into 190°C oven at heatStart WITHOUT clicking On heat
  const counterStart = Date.UTC(2026, 11, 14, 1, 0, 0)
  const heatStart = counterStart + 10 * 60_000
  const counterSnaps: Snapshot[] = []
  for (let sec = 0; sec < 10 * 60; sec += 20) {
    const tMs = counterStart + sec * 1000
    counterSnaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [
        makeReading('p1', 'food_core', null, 8.0, tMs),
        makeReading('p1', 'ambient', null, 22.0, tMs),
        makeReading('p1', 'internal_shaft', 0, 8.1, tMs),
        makeReading('p1', 'internal_shaft', 1, 8.2, tMs),
        makeReading('p1', 'internal_shaft', 2, 8.4, tMs),
        makeReading('p1', 'internal_shaft', 3, 9.0, tMs),
      ],
    })
  }

  // Fast heating cook (true ~18mm slab dynamics: high alphaExt/betaInt)
  const fastCook = simulateTwoNodeCook({
    startMs: heatStart,
    durationMin: 12,
    stepSec: 10,
    core0: 8,
    shell0: 10,
    ambientFn: (min) => 190 - (190 - 22) * Math.exp(-min / 0.8),
    alphaExt: 0.06,
    alphaInt: 0.015,
    betaInt: 0.24,
    exposeOuterShaft: true,
  })
  const allSnaps = [...counterSnaps, ...fastCook.snapshots]
  const checkMs = heatStart + 8 * 60_000
  const observed = allSnaps.filter((s) => Date.parse(s.observed_at) <= checkMs)

  // Before clicking On heat -> auto-detects heatStart within 40 seconds and classifies 3 submerged + 1 exposed shaft!
  const unstarted = predictProbe(
    observed,
    { id: 'p1', name: 'Salmon', food_type: 'salmon', target_temp_c: 62.78, prediction_started_at: null },
    checkMs,
  )
  assert.equal(unstarted.state, 'not_started')
  assert.ok(unstarted.detectedHeatStartMs !== null, 'should detect unstarted oven entry')
  assert.ok(
    Math.abs(unstarted.detectedHeatStartMs - heatStart) <= 40_000,
    `detectedHeatStartMs should be within 40s of actual entry, delta=${(unstarted.detectedHeatStartMs - heatStart) / 1000}s`,
  )
  assert.equal(unstarted.shaftSensors.length, 4)
  assert.deepEqual(
    unstarted.shaftSensors.map((s) => s.zone),
    ['submerged', 'submerged', 'submerged', 'exposed'],
  )

  // Verify buildProbeSeriesData extracts individual internal_shaft sensorIndex series for 6-curve chart view
  const shaft3Series = buildProbeSeriesData(observed, 'p1', 'internal_shaft', 'C', { sensorIndex: 2 })
  assert.ok(shaft3Series.length > 20)
  assert.ok((shaft3Series.at(-1)?.[1] ?? 0) > (shaft3Series[0]?.[1] ?? 0))

  // 2. Early ETA scaling: entering thin (18mm) vs thick (42mm) known_thickness_mm at t = 2m scales early ETA cleanly
  const earlyMs = heatStart + 2 * 60_000
  const earlyObserved = allSnaps.filter((s) => Date.parse(s.observed_at) <= earlyMs)
  const thinPred = predictProbe(
    earlyObserved,
    {
      id: 'p1', name: 'Thin', food_type: 'salmon', target_temp_c: 62.78,
      known_thickness_mm: 18, prediction_started_at: new Date(heatStart).toISOString(),
    },
    earlyMs,
  )
  const thickPred = predictProbe(
    earlyObserved,
    {
      id: 'p1', name: 'Thick', food_type: 'salmon', target_temp_c: 62.78,
      known_thickness_mm: 42, prediction_started_at: new Date(heatStart).toISOString(),
    },
    earlyMs,
  )
  assert.ok(thinPred.remainingMs !== null && thickPred.remainingMs !== null)
  assert.ok(
    thickPred.remainingMs > thinPred.remainingMs * 1.35,
    `42mm thickness prior ETA (${thickPred.remainingMs}) should be meaningfully longer than 18mm (${thinPred.remainingMs})`,
  )

  // 3. Vertical off-center warning: entering known_thickness_mm = 42mm when probe actually heats like an ~18mm cut!
  const verticalOffCenter = predictProbe(
    observed,
    {
      id: 'p1', name: 'Thick Cut Off-Center', food_type: 'salmon', target_temp_c: 62.78,
      known_thickness_mm: 42, prediction_started_at: new Date(heatStart).toISOString(),
    },
    checkMs,
  )
  assert.equal(verticalOffCenter.placementWarning?.kind, 'off_center_vertical')
})

test('detectPulledForRest flips target-reached cooks to resting immediately when pulled from a hot oven', () => {
  const t0 = Date.UTC(2026, 11, 20, 1, 38, 0)
  // Still in 383°F (195°C) oven at 205.9°F (96.6°C) core -> NOT resting yet
  const inOvenAmb: SamplePoint[] = [
    { t: t0, v: 195 },
    { t: t0 + 30_000, v: 194 },
    { t: t0 + 60_000, v: 193 },
  ]
  assert.equal(detectPulledForRest(inOvenAmb, 96.6, 96.11, t0 + 60_000), false)

  // Pulled onto counter while carryover keeps core at 207.5°F (97.5°C > 205°F target)
  const pulledAmb: SamplePoint[] = [
    { t: t0, v: 195 },
    { t: t0 + 48_000, v: 193 },
    { t: t0 + 96_000, v: 145 }, // dropped 50°C from peak!
  ]
  assert.equal(detectPulledForRest(pulledAmb, 97.5, 96.11, t0 + 96_000), true)

  // Momentary oven-door check that is rapidly rebounding should NOT trigger resting
  const doorCheckAmb: SamplePoint[] = [
    { t: t0, v: 195 },
    { t: t0 + 30_000, v: 162 },
    { t: t0 + 60_000, v: 165 },
    { t: t0 + 90_000, v: 170 }, // +5°C/min rebound
  ]
  assert.equal(detectPulledForRest(doorCheckAmb, 96.5, 96.11, t0 + 90_000), false)
})

test('detectShaftExposure warns immediately when internal shaft sensors sit in cooker heat, without false alarms on submerged potatoes', () => {
  const now = Date.UTC(2026, 11, 20, 1, 12, 0)
  const potatoProfile = getFoodProfile('russet_potato')
  const hotAmb: SamplePoint[] = [
    { t: now - 30_000, v: 192 },
    { t: now, v: 192.5 },
  ]

  // Real potato screenshot profile (P2: core 197.4°F/91.9°C, amb 378.5°F/192.5°C, S4 213.8°F/101°C) -> safe!
  const submergedWarning = detectShaftExposure(
    [
      { index: 0, tempC: 93.5, zone: 'submerged' },
      { index: 1, tempC: 91.9, zone: 'submerged' },
      { index: 2, tempC: 93.3, zone: 'submerged' },
      { index: 3, tempC: 101.0, zone: 'submerged' },
    ],
    hotAmb,
    91.9,
    192.5,
    now,
    potatoProfile,
  )
  assert.equal(submergedWarning, null)

  // Outer shaft sensor (S4) exposed to 290°F (143°C) cooker air while S1..S3 are in food -> CRITICAL warning!
  const exposedWarning = detectShaftExposure(
    [
      { index: 0, tempC: 45, zone: 'submerged' },
      { index: 1, tempC: 50, zone: 'submerged' },
      { index: 2, tempC: 62, zone: 'submerged' },
      { index: 3, tempC: 143, zone: 'exposed' },
    ],
    hotAmb,
    45,
    192.5,
    now,
    potatoProfile,
  )
  assert.ok(exposedWarning !== null)
  assert.deepEqual(exposedWarning?.exposedIndices, [3])
  assert.match(exposedWarning?.message ?? '', /S4/)

  // Pulled out to counter resting -> NO false exposure alarm
  const restingAmb: SamplePoint[] = [
    { t: now - 60_000, v: 192.5 },
    { t: now, v: 140 },
  ]
  const restingCheck = detectShaftExposure(
    [
      { index: 0, tempC: 95, zone: 'submerged' },
      { index: 1, tempC: 95, zone: 'submerged' },
      { index: 2, tempC: 98, zone: 'submerged' },
      { index: 3, tempC: 120, zone: 'exposed' },
    ],
    restingAmb,
    95,
    140,
    now,
    potatoProfile,
  )
  assert.equal(restingCheck, null)
})

test('calibrated chicken_breast profile accurately tracks cold-core ambient-ramp cook', () => {
  const startMs = Date.UTC(2026, 11, 20, 18, 0, 0)
  const targetC = 76.67
  const chicken = getFoodProfile('chicken_breast')
  assert.equal(chicken.calibrationStatus, 'calibrated')

  // Simulate a 2-node chicken breast starting at 6.5°C with probe/oven ambient ramping 25°C -> 165°C.
  const truth = simulateTwoNodeCook({
    startMs,
    durationMin: 60,
    stepSec: 10,
    core0: 6.5,
    shell0: 10.0,
    ambientFn: (min) => {
      const rawAmb = 165 - (165 - 25) * Math.exp(-min / 2.2)
      return Math.min(rawAmb, 101 + 0.095 * Math.max(0, rawAmb - 101))
    },
    alphaExt: 0.056,
    alphaInt: 0.025,
    betaInt: 0.18,
    exposeOuterShaft: false,
  })
  // Override reported ambient readings to reflect true ramping cooker air temperature.
  const cookSnaps = truth.snapshots.map((snap, idx) => {
    const min = (idx * 10) / 60
    const ovenAmb = Number((165 - (165 - 25) * Math.exp(-min / 2.2)).toFixed(2))
    return {
      ...snap,
      readings: snap.readings.map((r) => (
        r.sensor_type === 'ambient' ? { ...r, temperature_c: ovenAmb } : r
      )),
    }
  })

  const crossSnap = cookSnaps.find((s) => (
    (s.readings.find((r) => r.sensor_type === 'food_core')?.temperature_c ?? 0) >= targetC
  ))
  assert.ok(crossSnap, 'synthetic chicken cook should reach target')
  const trueCrossMs = Date.parse(crossSnap.observed_at)

  const fitTimeMs = startMs + 15 * 60_000
  const observed = cookSnaps.filter((s) => Date.parse(s.observed_at) <= fitTimeMs)
  const pred = predictProbe(
    observed,
    {
      id: 'p1',
      name: 'Chicken Breast',
      food_type: 'chicken_breast',
      target_temp_c: targetC,
      target_ambient_c: 190.56,
      prediction_started_at: new Date(startMs).toISOString(),
    },
    fitTimeMs,
  )

  assert.equal(pred.state, 'estimated')
  assert.equal(pred.model, 'two_node')
  assert.ok(pred.remainingMs !== null)
  const trueRemainingMin = (trueCrossMs - fitTimeMs) / 60_000
  const predRemainingMin = pred.remainingMs / 60_000
  assert.ok(
    Math.abs(predRemainingMin - trueRemainingMin) <= 3.5,
    `predicted remaining (${predRemainingMin.toFixed(1)}m) should be within 3.5m of true (${trueRemainingMin.toFixed(1)}m)`,
  )
})

test('below-target pull to rest and server resting_started_at report Off heat · Resting', () => {
  const startMs = Date.UTC(2026, 11, 20, 18, 0, 0)
  const restMs = startMs + 16 * 60_000
  const snaps: Snapshot[] = []
  for (let min = 0; min <= 18; min++) {
    const tMs = startMs + min * 60_000
    const core = min <= 15 ? 12 + min * 3.8 : 69 + (min - 15) * 0.5
    const amb = min <= 15 ? 170 : 170 - (min - 15) * 25
    snaps.push({
      source: 'ble',
      device_id: 'ble-relay',
      observed_at: new Date(tMs).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [
        makeReading('p1', 'food_core', null, core, tMs),
        makeReading('p1', 'ambient', null, amb, tMs),
      ],
    })
  }
  const fitMs = startMs + 18 * 60_000
  const autoRest = predictProbe(
    snaps,
    { id: 'p1', name: 'Probe 1', target_temp_c: 76.67, prediction_started_at: new Date(startMs).toISOString() },
    fitMs,
  )
  assert.equal(autoRest.state, 'resting')
  assert.equal(autoRest.targetReached, false)
  assert.equal(formatPredictionSummary(autoRest, 'F'), 'Off heat · Resting')

  const serverRest = predictProbe(
    snaps.slice(0, 10),
    {
      id: 'p1',
      name: 'Probe 1',
      target_temp_c: null,
      prediction_started_at: new Date(startMs).toISOString(),
      resting_started_at: new Date(restMs).toISOString(),
    },
    startMs + 10 * 60_000,
  )
  assert.equal(serverRest.state, 'resting')
  assert.equal(serverRest.restingStartedAtMs, restMs)
  assert.equal(formatPredictionSummary(serverRest, 'F'), 'Off heat · Resting')
})
