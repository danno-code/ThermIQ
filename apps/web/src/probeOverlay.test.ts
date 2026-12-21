import assert from 'node:assert/strict'
import test from 'node:test'
import {
  buildEyeChartSeriesEntries, filterOnHeatProbesWithIndex, isProbeOnHeat, resolveEyeChartMode,
} from './probeOverlay.ts'
import type { Snapshot } from './telemetry.ts'

function sampleSnapshot(observedAt: string, includeShaft4: boolean): Snapshot {
  return {
    source: 'ble',
    device_id: 'ble-relay',
    observed_at: observedAt,
    probes: [
      { id: 'probe-a', name: 'Probe A' },
      { id: 'probe-b', name: 'Probe B' },
    ],
    readings: [
      { probe_id: 'probe-a', sensor_id: 'a-core', sensor_type: 'food_core', sensor_index: null, temperature_c: 55.0, measured_at: observedAt, quality: 'valid' },
      { probe_id: 'probe-a', sensor_id: 'a-amb', sensor_type: 'ambient', sensor_index: null, temperature_c: 130.0, measured_at: observedAt, quality: 'valid' },
      { probe_id: 'probe-a', sensor_id: 'a-s0', sensor_type: 'internal_shaft', sensor_index: 0, temperature_c: 57.0, measured_at: observedAt, quality: 'valid' },
      { probe_id: 'probe-a', sensor_id: 'a-s1', sensor_type: 'internal_shaft', sensor_index: 1, temperature_c: 62.0, measured_at: observedAt, quality: 'valid' },
      { probe_id: 'probe-a', sensor_id: 'a-s2', sensor_type: 'internal_shaft', sensor_index: 2, temperature_c: 70.0, measured_at: observedAt, quality: 'valid' },
      ...(includeShaft4
        ? [{ probe_id: 'probe-a', sensor_id: 'a-s3', sensor_type: 'internal_shaft' as const, sensor_index: 3, temperature_c: 82.0, measured_at: observedAt, quality: 'valid' as const }]
        : []),
      { probe_id: 'probe-b', sensor_id: 'b-core', sensor_type: 'food_core', sensor_index: null, temperature_c: 48.0, measured_at: observedAt, quality: 'valid' },
      { probe_id: 'probe-b', sensor_id: 'b-amb', sensor_type: 'ambient', sensor_index: null, temperature_c: 128.0, measured_at: observedAt, quality: 'valid' },
    ],
  }
}

test('resolveEyeChartMode forces scrolling mode when eye chart is active', () => {
  assert.equal(resolveEyeChartMode('prediction', true), 'scroll')
  assert.equal(resolveEyeChartMode('standard', true), 'scroll')
  assert.equal(resolveEyeChartMode('prediction', false), 'prediction')
})

test('buildEyeChartSeriesEntries groups colors per probe, dashes ambient, and omits empty sensors', () => {
  const history: Snapshot[] = [
    sampleSnapshot('2026-12-20T20:00:00Z', true),
    {
      ...sampleSnapshot('2026-12-20T20:00:02Z', false),
      readings: [
        { probe_id: 'probe-a', sensor_id: 'a-core', sensor_type: 'food_core', sensor_index: null, temperature_c: null, measured_at: '2026-12-20T20:00:02Z', quality: 'missing' },
        { probe_id: 'probe-a', sensor_id: 'a-amb', sensor_type: 'ambient', sensor_index: null, temperature_c: 131.0, measured_at: '2026-12-20T20:00:02Z', quality: 'valid' },
        { probe_id: 'probe-b', sensor_id: 'b-core', sensor_type: 'food_core', sensor_index: null, temperature_c: 48.5, measured_at: '2026-12-20T20:00:02Z', quality: 'valid' },
        { probe_id: 'probe-b', sensor_id: 'b-amb', sensor_type: 'ambient', sensor_index: null, temperature_c: 128.5, measured_at: '2026-12-20T20:00:02Z', quality: 'valid' },
      ],
    },
    sampleSnapshot('2026-12-20T20:00:04Z', true),
  ]

  const entries = buildEyeChartSeriesEntries(history, history[0].probes, 'C')
  // Probe A has 6 channels (Core, S1-S4, Amb); Probe B has 2 non-empty channels (Core, Amb)
  assert.equal(entries.length, 8)
  assert.deepEqual(
    entries.map((entry) => entry.id),
    [
      'probe-a:core',
      'probe-a:s0',
      'probe-a:s1',
      'probe-a:s2',
      'probe-a:s3',
      'probe-a:amb',
      'probe-b:core',
      'probe-b:amb',
    ],
  )

  const ambA = entries.find((e) => e.id === 'probe-a:amb')!
  const coreA = entries.find((e) => e.id === 'probe-a:core')!
  const coreB = entries.find((e) => e.id === 'probe-b:core')!
  assert.equal(ambA.dashed, true)
  assert.equal(coreA.dashed, false)
  assert.notEqual(coreA.color, coreB.color)
  // Missing sample inserted a null break in probe-a:core
  assert.equal(coreA.data.some(([, value]) => value === null), true)
})

test('filterOnHeatProbesWithIndex excludes idle probes and preserves original palette index', () => {
  const probes = [
    { id: 'p1', prediction_started_at: null },
    { id: 'p2', prediction_started_at: '2026-12-20T20:00:00Z' },
    { id: 'p3', prediction_started_at: 'not-a-timestamp' },
    { id: 'p4', prediction_started_at: '2026-12-20T20:05:00Z' },
  ]
  assert.equal(isProbeOnHeat(probes[0]), false)
  assert.equal(isProbeOnHeat(probes[1]), true)
  assert.equal(isProbeOnHeat(probes[2]), false)
  assert.deepEqual(
    filterOnHeatProbesWithIndex(probes),
    [
      { probe: probes[1], originalIndex: 1 },
      { probe: probes[3], originalIndex: 3 },
    ],
  )
})
