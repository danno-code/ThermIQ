import assert from 'node:assert/strict'
import test from 'node:test'
import {
  buildRadialCrossSection,
  computeCarryoverAdvice,
  computePasteurizationProgress,
  detectEvaporativeStall,
  evaluateProbeHandleHeat,
} from './cookIntelligence.ts'

test('evaluateProbeHandleHeat classifies warm, warning, and critical thresholds', () => {
  const now = Date.now()
  const make = (temp: number) => ({
    probe_id: 'p1',
    sensor_id: 'p1/soc_temperature',
    sensor_type: 'device_diagnostic' as const,
    sensor_index: null,
    temperature_c: temp,
    measured_at: new Date(now).toISOString(),
    quality: 'valid' as const,
  })
  assert.equal(evaluateProbeHandleHeat(make(60), now)?.level, 'normal')
  assert.equal(evaluateProbeHandleHeat(make(78), now)?.level, 'warm')
  assert.equal(evaluateProbeHandleHeat(make(88), now)?.level, 'warning')
  assert.equal(evaluateProbeHandleHeat(make(97), now)?.level, 'critical')
})

test('computeCarryoverAdvice recommends pull-now and tracks resting peak', () => {
  const t0 = 1_000_000
  const samples = [
    { t: t0, v: 68.0 },
    { t: t0 + 60_000, v: 69.0 },
    { t: t0 + 120_000, v: 70.0 },
    { t: t0 + 180_000, v: 71.0 },
  ]
  const onHeat = computeCarryoverAdvice({
    isResting: false,
    coreC: 71.0,
    targetTempC: 73.9,
    shaftSensors: [
      { index: 0, tempC: 72.0, zone: 'submerged' },
      { index: 1, tempC: 78.0, zone: 'submerged' },
    ],
    coreSamples: samples,
    restingStartedAtMs: null,
    knownThicknessMm: 45,
    estimatedThicknessMm: null,
  })
  assert.ok(onHeat)
  assert.ok(onHeat.estRiseC >= 2.0)
  assert.equal(onHeat.pullNow, true)
  assert.ok(onHeat.recommendedPullTempC !== null && onHeat.recommendedPullTempC < 73.9)

  const resting = computeCarryoverAdvice({
    isResting: true,
    coreC: 74.2,
    targetTempC: 73.9,
    shaftSensors: [],
    coreSamples: [
      { t: t0, v: 74.5 },
      { t: t0 + 60_000, v: 74.4 },
      { t: t0 + 120_000, v: 74.2 },
    ],
    restingStartedAtMs: t0,
    knownThicknessMm: 45,
    estimatedThicknessMm: null,
  })
  assert.ok(resting)
  assert.equal(resting.peaked, true)
  assert.equal(resting.observedPeakTempC, 74.5)
})

test('computePasteurizationProgress integrates chicken 7-log curve and instant safety', () => {
  const t0 = 0
  // 2 min at 65.5C (150F) is partial, 20 min hits 100%, 74C (165F) is instant 100%.
  const partial = computePasteurizationProgress('chicken_breast', 65.5, [
    { t: t0, v: 65.5 },
    { t: t0 + 60_000, v: 65.5 },
  ])
  assert.ok(partial)
  assert.ok(partial.percent > 15 && partial.percent < 100)
  assert.equal(partial.pasteurized, false)

  const safe = computePasteurizationProgress('chicken_breast', 73.9, [
    { t: t0, v: 74.2 },
  ])
  assert.ok(safe)
  assert.equal(safe.pasteurized, true)
  assert.equal(safe.percent, 100)

  assert.equal(computePasteurizationProgress('russet_potato', 96.0, [{ t: t0, v: 96.0 }]), null)
})

test('detectEvaporativeStall identifies brisket plateau and ignores active climbing', () => {
  const t0 = 0
  const plateau = Array.from({ length: 10 }, (_, i) => ({
    t: t0 + i * 2 * 60_000,
    v: 71.0 + (i % 2) * 0.1,
  }))
  const stall = detectEvaporativeStall({
    foodType: 'brisket',
    targetTempC: 95.0,
    isResting: false,
    startedAtMs: 0,
    coreC: 71.1,
    ambientC: 110.0,
    coreSamples: plateau,
    predictedRemainingMs: 180 * 60_000,
  })
  assert.ok(stall)
  assert.equal(stall.active, true)
  assert.ok((stall.timeSavedMin ?? 0) > 30)

  const climbing = Array.from({ length: 10 }, (_, i) => ({
    t: t0 + i * 2 * 60_000,
    v: 68.0 + i * 0.8,
  }))
  assert.equal(
    detectEvaporativeStall({
      foodType: 'brisket',
      targetTempC: 95.0,
      isResting: false,
      startedAtMs: 0,
      coreC: 75.2,
      ambientC: 110.0,
      coreSamples: climbing,
      predictedRemainingMs: 60 * 60_000,
    }),
    null,
  )
})

test('buildRadialCrossSection marks inner nodes inside meat and ambient outside', () => {
  const section = buildRadialCrossSection({
    coreC: 55,
    shaftSensors: [
      { index: 0, tempC: 57, zone: 'submerged' },
      { index: 1, tempC: 61, zone: 'submerged' },
      { index: 2, tempC: 88, zone: 'exposed' },
      { index: 3, tempC: 110, zone: 'exposed' },
    ],
    ambientC: 120,
    knownThicknessMm: 35,
    estimatedThicknessMm: null,
    submergedShaftCount: 2,
  })
  assert.equal(section.nodes.find((n) => n.id === 'core')?.inMeat, true)
  assert.equal(section.nodes.find((n) => n.id === 's2')?.inMeat, true)
  assert.equal(section.nodes.find((n) => n.id === 's3')?.inMeat, false)
  assert.equal(section.nodes.find((n) => n.id === 'ambient')?.inMeat, false)
})
