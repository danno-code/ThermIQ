import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  HISTORY_WINDOWS, MAX_HISTORY_MS, buildProbeSeriesData, computeScrollAnchorMs,
  formatHistorySpan, formatRelativeAxisTick, formatRelativeOffset,
  mergeHistoryWindow, recordSnapshot, toRelativeSeriesData,
} from './history.ts'
import type { Reading, Snapshot } from './telemetry.ts'

function snapshot(seconds: number, device_id = 'simulated-cq60'): Snapshot {
  return {
    source: 'simulator', device_id, probes: [], readings: [],
    observed_at: new Date(seconds * 1000).toISOString(),
  }
}

test('ignores duplicate and out-of-order snapshots', () => {
  const history = [snapshot(10)]
  assert.equal(recordSnapshot(history, snapshot(10)), history)
  assert.equal(recordSnapshot(history, snapshot(9)), history)
})

test('retains up to 24 hours, thins older history, and keeps each feed separate', () => {
  assert.deepEqual(recordSnapshot([snapshot(0)], snapshot(2, 'another-device')), [snapshot(2, 'another-device')])

  assert.deepEqual(
    recordSnapshot([snapshot(0), snapshot(60)], snapshot(MAX_HISTORY_MS / 1000 + 1)),
    [snapshot(60), snapshot(MAX_HISTORY_MS / 1000 + 1)],
  )

  let history: Snapshot[] = []
  for (let seconds = 0; seconds <= 40 * 60; seconds += 2) {
    history = recordSnapshot(history, snapshot(seconds))
  }
  const older = history.filter((entry) => Date.parse(entry.observed_at) < 10 * 60 * 1000)
  const recent = history.filter((entry) => Date.parse(entry.observed_at) >= 10 * 60 * 1000)
  assert.equal(older.length, 20)
  assert.equal(recent.length, 901)
})

test('exposes requested time windows, ignores out-of-window samples, and formats spans', () => {
  assert.deepEqual(
    HISTORY_WINDOWS.map((option) => option.id),
    ['5m', '10m', '20m', '30m', '45m', '1h', '2h', '3h', '4h', '5h', '6h', '12h', '24h'],
  )

  // A 10-minute-old reading is ignored when a 5-minute window is selected relative to now.
  const server = [snapshot(100), snapshot(700)]
  const live = [snapshot(710)]
  const fiveMin = mergeHistoryWindow(server, live, 5 * 60 * 1000, 1200 * 1000)
  assert.deepEqual(fiveMin.snapshots, [])

  const oneHour = mergeHistoryWindow(server, live, 60 * 60 * 1000, 720 * 1000)
  assert.deepEqual(oneHour.snapshots.map((item) => item.observed_at), [
    snapshot(100).observed_at, snapshot(700).observed_at, snapshot(710).observed_at,
  ])

  const dense = Array.from({ length: 1200 }, (_, index) => snapshot(index * 2))
  const capped = mergeHistoryWindow(dense, [], 60 * 60 * 1000, 2398 * 1000, 300)
  assert.ok(capped.snapshots.length <= 301)
  assert.equal(capped.snapshots.at(-1)?.observed_at, dense.at(-1)?.observed_at)

  assert.equal(formatHistorySpan(5000), '5s')
  assert.equal(formatHistorySpan(12 * 60 * 1000), '12m')
  assert.equal(formatHistorySpan(75 * 60 * 1000), '1h 15m')
  assert.equal(formatHistorySpan(2 * 60 * 60 * 1000), '2h')
})

function reading(probe_id: string, seconds: number, temperature_c: number | null, quality: Reading['quality'] = 'valid'): Reading {
  return {
    probe_id,
    sensor_id: `${probe_id}/food_temperature`,
    sensor_type: 'food_core',
    sensor_index: null,
    temperature_c,
    measured_at: new Date(seconds * 1000).toISOString(),
    quality,
  }
}

test('builds continuous per-probe series across interleaved probe snapshots and breaks on real gaps', () => {
  const interleaved: Snapshot[] = [
    {
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(2000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }, { id: 'p2', name: 'Probe 2' }],
      readings: [reading('p1', 2, 21.0)],
    },
    {
      // Snapshot containing only Probe 2 (or a bucket where only Probe 2 landed)
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(4000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }, { id: 'p2', name: 'Probe 2' }],
      readings: [reading('p2', 4, 25.0)],
    },
    {
      // Live poll where Probe 1 has the same measured_at as t=2s while Probe 2 updated at t=6s
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(6000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }, { id: 'p2', name: 'Probe 2' }],
      readings: [reading('p1', 2, 21.0), reading('p2', 6, 25.0)],
    },
    {
      // Probe 1 reports again at t=10s (8s after t=2s, within 30s BLE staleness window)
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(10000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }, { id: 'p2', name: 'Probe 2' }],
      readings: [reading('p1', 10, 21.0)],
    },
    {
      // Probe 1 disconnects and reports again 45s later (exceeds 30s BLE gap threshold)
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(55000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }, { id: 'p2', name: 'Probe 2' }],
      readings: [reading('p1', 55, 22.0)],
    },
  ]

  assert.deepEqual(buildProbeSeriesData(interleaved, 'p1', 'food_core', 'C'), [
    [2000, 21.0],
    [10000, 21.0],
    [54999, null],
    [55000, 22.0],
  ])

  // Explicit missing/stale reading still inserts a break
  const withMissing: Snapshot[] = [
    {
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(2000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 2, 21.0)],
    },
    {
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(4000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 4, null, 'missing')],
    },
    {
      source: 'ble', device_id: 'ble-relay',
      observed_at: new Date(6000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 6, 21.5)],
    },
  ]

  assert.deepEqual(buildProbeSeriesData(withMissing, 'p1', 'food_core', 'C'), [
    [2000, 21.0],
    [4000, null],
    [6000, 21.5],
  ])
  // Non-BLE/saved cadence tolerates up to 4 missed 2s intervals (10s) and breaks at 5+ (12s)
  const shortAndLongGaps: Snapshot[] = [
    {
      source: 'simulator', device_id: 'simulated-cq60',
      observed_at: new Date(2000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 2, 21.0)],
    },
    {
      source: 'simulator', device_id: 'simulated-cq60',
      observed_at: new Date(12000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 12, 22.0)],
    },
    {
      source: 'simulator', device_id: 'simulated-cq60',
      observed_at: new Date(24000).toISOString(),
      probes: [{ id: 'p1', name: 'Probe 1' }],
      readings: [reading('p1', 24, 23.0)],
    },
  ]

  assert.deepEqual(buildProbeSeriesData(shortAndLongGaps, 'p1', 'food_core', 'C'), [
    [2000, 21.0],
    [12000, 22.0],
    [23999, null],
    [24000, 23.0],
  ])
})

test('scrolling x-axis ticks divide every window evenly and format current time on the right', () => {
  for (const option of HISTORY_WINDOWS) {
    assert.equal(option.ms % option.tickMs, 0, `${option.id} should divide evenly by tickMs`)
    const intervals = option.ms / option.tickMs
    assert.ok(intervals >= 3 && intervals <= 6, `${option.id} should have 3-6 intervals, got ${intervals}`)
  }

  const anchorMs = Date.UTC(2026, 11, 3, 17, 18, 36)
  const fakeClock = (ms: number) => `CLOCK:${ms}`
  assert.equal(formatRelativeAxisTick(0, anchorMs, fakeClock), `CLOCK:${anchorMs}`)
  assert.equal(formatRelativeAxisTick(-60_000, anchorMs, fakeClock), '-1m')
  assert.equal(formatRelativeAxisTick(-15 * 60_000, anchorMs, fakeClock), '-15m')
  assert.equal(formatRelativeAxisTick(-60 * 60_000, anchorMs, fakeClock), '-1h')
  assert.equal(formatRelativeAxisTick(-90 * 60_000, anchorMs, fakeClock), '-1h 30m')
  assert.equal(formatRelativeAxisTick(-6 * 60 * 60_000, anchorMs, fakeClock), '-6h')
  assert.equal(formatRelativeAxisTick(-24 * 60 * 60_000, anchorMs, fakeClock), '-24h')

  assert.equal(formatRelativeOffset(0), 'now')
  assert.equal(formatRelativeOffset(-14_000), '-14s')
  assert.equal(formatRelativeOffset(-124_000), '-2m 4s')
  assert.equal(formatRelativeOffset(-7_199_000), '-2h')
})

test('relative scrolling series preserves gaps, disconnections, recovery, and anchors clock skew', () => {
  const points: [number, number | null][] = [
    [100_000, 62.5],
    [104_000, null],
    [120_000, 63.1],
  ]
  // When browser clock lags a reading by 1s, anchor clamps to newest reading so it sits at x=0
  const skewedAnchor = computeScrollAnchorMs(119_000, [points])
  assert.equal(skewedAnchor, 120_000)
  assert.deepEqual(toRelativeSeriesData(points, skewedAnchor), [
    [-20_000, 62.5],
    [-16_000, null],
    [0, 63.1],
  ])

  // When a probe disconnects and time advances 10s without new data, readings shift left by 10s
  const liveAnchor = computeScrollAnchorMs(130_000, [points])
  assert.equal(liveAnchor, 130_000)
  assert.deepEqual(toRelativeSeriesData(points, liveAnchor), [
    [-30_000, 62.5],
    [-26_000, null],
    [-10_000, 63.1],
  ])
})
