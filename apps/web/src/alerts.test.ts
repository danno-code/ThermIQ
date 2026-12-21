import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  OFFLINE_ALERT_DELAY_MS, createCookAlertTracker, evaluateCookAlerts,
} from './alerts.ts'
import { predictAmbient, type ProbePrediction } from './prediction.ts'

function makePred(overrides: Partial<ProbePrediction> = {}): ProbePrediction {
  const now = Date.UTC(2026, 11, 14, 2, 0, 0)
  return {
    probeId: 'p1',
    probeName: 'Probe 1',
    foodType: 'salmon',
    foodLabel: 'Salmon',
    state: 'estimated',
    model: 'two_node',
    targetTempC: 62.78,
    targetAmbientC: 135,
    knownThicknessMm: null,
    startedAtMs: now - 25 * 60_000,
    restingStartedAtMs: null,
    targetReached: false,
    detectedHeatStartMs: null,
    currentCoreC: 60.0,
    etaMs: now + 5 * 60_000,
    remainingMs: 5 * 60_000,
    elapsedMs: 25 * 60_000,
    steadyAmbientC: 112,
    effectiveShellCeilingC: 92,
    submergedShaftCount: 3,
    shaftSensors: [],
    thicknessEstimate: null,
    placementWarning: null,
    exposureWarning: null,
    points: [],
    ambient: predictAmbient([], now),
    ...overrides,
  }
}

test('evaluateCookAlerts deduplicates heads_up and target_reached, seeds already-reached probes, and tracks offline recovery', () => {
  const t0 = Date.UTC(2026, 11, 14, 2, 0, 0)
  const tracker = createCookAlertTracker()

  // First pass: Probe 2 is ALREADY at 'reached' when user turns alerts ON -> seeded, zero stale chime!
  const initialEvents = evaluateCookAlerts(
    [
      makePred({ probeId: 'p1', probeName: 'Salmon', remainingMs: 5 * 60_000 }),
      makePred({ probeId: 'p2', probeName: 'Potato', state: 'reached', currentCoreC: 96.5, targetTempC: 96.11 }),
    ],
    tracker,
    t0,
    'F',
  )
  assert.equal(initialEvents.length, 0)

  // Probe 1 enters <= 2m remaining -> fires 'heads_up' once
  const headsUp = evaluateCookAlerts(
    [makePred({ probeId: 'p1', probeName: 'Salmon', remainingMs: 95_000, currentCoreC: 61.5 })],
    tracker,
    t0 + 30_000,
    'F',
  )
  assert.equal(headsUp.length, 1)
  assert.equal(headsUp[0].kind, 'heads_up')
  assert.match(headsUp[0].title, /Salmon ~2m from 145°F/)

  // Subsequent poll at 70s remaining -> deduplicated (no duplicate heads_up!)
  const repeatHeadsUp = evaluateCookAlerts(
    [makePred({ probeId: 'p1', probeName: 'Salmon', remainingMs: 70_000, currentCoreC: 62.0 })],
    tracker,
    t0 + 55_000,
    'F',
  )
  assert.equal(repeatHeadsUp.length, 0)

  // Probe 1 crosses target -> fires 'target_reached' once
  const reached = evaluateCookAlerts(
    [makePred({ probeId: 'p1', probeName: 'Salmon', state: 'reached', remainingMs: 0, currentCoreC: 62.9 })],
    tracker,
    t0 + 120_000,
    'F',
  )
  assert.equal(reached.length, 1)
  assert.equal(reached[0].kind, 'target_reached')
  assert.match(reached[0].title, /Salmon reached 145°F/)

  // Offline tracking: Probe 3 drops 'unavailable' during active On-heat cook
  const p3Base = { probeId: 'p3', probeName: 'Brisket', state: 'unavailable' as const, currentCoreC: null }
  assert.equal(evaluateCookAlerts([makePred(p3Base)], tracker, t0 + 200_000, 'F').length, 0)
  assert.equal(evaluateCookAlerts([makePred(p3Base)], tracker, t0 + 200_000 + 30_000, 'F').length, 0)

  const offlineFired = evaluateCookAlerts(
    [makePred(p3Base)],
    tracker,
    t0 + 200_000 + OFFLINE_ALERT_DELAY_MS,
    'F',
  )
  assert.equal(offlineFired.length, 1)
  assert.equal(offlineFired[0].kind, 'probe_offline')

  // Stays offline -> doesn't spam every 2 seconds
  assert.equal(
    evaluateCookAlerts([makePred(p3Base)], tracker, t0 + 200_000 + OFFLINE_ALERT_DELAY_MS + 10_000, 'F').length,
    0,
  )

  // Probe 3 recovers, then drops offline again later -> fires a fresh offline alert!
  assert.equal(
    evaluateCookAlerts([makePred({ probeId: 'p3', probeName: 'Brisket', state: 'estimated' })], tracker, t0 + 300_000, 'F').length,
    0,
  )
  assert.equal(evaluateCookAlerts([makePred(p3Base)], tracker, t0 + 400_000, 'F').length, 0)
  const secondOffline = evaluateCookAlerts(
    [makePred(p3Base)],
    tracker,
    t0 + 400_000 + OFFLINE_ALERT_DELAY_MS,
    'F',
  )
  assert.equal(secondOffline.length, 1)
  assert.equal(secondOffline[0].kind, 'probe_offline')

  // Carryover crossing target during 'resting' fires target_reached once.
  const carryover = evaluateCookAlerts(
    [makePred({ probeId: 'p4', probeName: 'Chicken', state: 'resting', targetReached: true, currentCoreC: 77.0, targetTempC: 76.67 })],
    tracker,
    t0 + 500_000,
    'F',
  )
  assert.equal(carryover.length, 1)
  assert.equal(carryover[0].kind, 'target_reached')
})
