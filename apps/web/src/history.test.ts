import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  HISTORY_WINDOW_MS, SCROLL_TICK_MS, computeScrollAnchorMs,
  formatRelativeAxisTick, formatRelativeOffset, recordSnapshot, toRelativeSeriesData,
} from './history.ts'
import type { Snapshot } from './telemetry.ts'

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

test('bounds the window and keeps each feed separate', () => {
  assert.deepEqual(recordSnapshot([snapshot(0), snapshot(2)], snapshot(601)), [snapshot(2), snapshot(601)])
  assert.deepEqual(recordSnapshot([snapshot(0)], snapshot(2, 'another-device')), [snapshot(2, 'another-device')])
  const history = Array.from({ length: 300 }, (_, index) => snapshot(index))
  assert.equal(recordSnapshot(history, snapshot(300)).length, 300)
})

test('scrolling x-axis ticks divide the window evenly and format current time on the right', () => {
  assert.equal(HISTORY_WINDOW_MS % SCROLL_TICK_MS, 0)

  const anchorMs = Date.UTC(2026, 11, 3, 17, 18, 36)
  const fakeClock = (ms: number) => `CLOCK:${ms}`
  assert.equal(formatRelativeAxisTick(0, anchorMs, fakeClock), `CLOCK:${anchorMs}`)
  assert.equal(formatRelativeAxisTick(-2 * 60_000, anchorMs, fakeClock), '-2m')
  assert.equal(formatRelativeAxisTick(-10 * 60_000, anchorMs, fakeClock), '-10m')
  assert.equal(formatRelativeAxisTick(-60 * 60_000, anchorMs, fakeClock), '-1h')
  assert.equal(formatRelativeAxisTick(-90 * 60_000, anchorMs, fakeClock), '-1h 30m')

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
  const skewedAnchor = computeScrollAnchorMs(119_000, [points])
  assert.equal(skewedAnchor, 120_000)
  assert.deepEqual(toRelativeSeriesData(points, skewedAnchor), [
    [-20_000, 62.5],
    [-16_000, null],
    [0, 63.1],
  ])

  const liveAnchor = computeScrollAnchorMs(130_000, [points])
  assert.equal(liveAnchor, 130_000)
  assert.deepEqual(toRelativeSeriesData(points, liveAnchor), [
    [-30_000, 62.5],
    [-26_000, null],
    [-10_000, 63.1],
  ])
})
