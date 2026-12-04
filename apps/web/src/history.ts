import type { Snapshot } from './telemetry.ts'

export const HISTORY_WINDOW_MS = 10 * 60 * 1000
export const SCROLL_TICK_MS = 2 * 60 * 1000
const MAX_SNAPSHOTS = 300

export function recordSnapshot(history: Snapshot[], snapshot: Snapshot): Snapshot[] {
  const timestamp = Date.parse(snapshot.observed_at)
  if (!Number.isFinite(timestamp)) return history

  const previous = history.at(-1)
  if (previous?.device_id !== snapshot.device_id || previous.source !== snapshot.source) {
    return [snapshot]
  }
  if (timestamp <= Date.parse(previous.observed_at)) return history

  return [...history, snapshot]
    .filter((entry) => Date.parse(entry.observed_at) >= timestamp - HISTORY_WINDOW_MS)
    .slice(-MAX_SNAPSHOTS)
}

export function formatRelativeOffset(offsetMs: number): string {
  const totalSeconds = Math.round(Math.abs(offsetMs) / 1000)
  if (totalSeconds === 0) return 'now'
  const sign = offsetMs > 0 ? '+' : '-'
  if (totalSeconds < 60) return `${sign}${totalSeconds}s`
  if (totalSeconds < 3600) {
    const minutes = Math.floor(totalSeconds / 60)
    const seconds = totalSeconds % 60
    return seconds === 0 ? `${sign}${minutes}m` : `${sign}${minutes}m ${seconds}s`
  }
  const roundedMinutes = Math.round(totalSeconds / 60)
  const hours = Math.floor(roundedMinutes / 60)
  const minutes = roundedMinutes % 60
  return minutes === 0 ? `${sign}${hours}h` : `${sign}${hours}h ${minutes}m`
}

export function formatRelativeAxisTick(
  offsetMs: number,
  anchorMs: number,
  formatClock: (ms: number) => string = (ms) => new Date(ms).toLocaleTimeString(),
): string {
  if (Math.abs(offsetMs) < 500) return formatClock(anchorMs)
  return formatRelativeOffset(offsetMs)
}

export function computeScrollAnchorMs(
  nowMs: number,
  seriesList: [number, number | null][][],
  fallbackTs = 0,
): number {
  let anchor = Math.max(nowMs, fallbackTs)
  for (const points of seriesList) {
    for (const [ts] of points) {
      if (Number.isFinite(ts) && ts > anchor) anchor = ts
    }
  }
  return anchor
}

export function toRelativeSeriesData(
  points: [number, number | null][],
  anchorMs: number,
): [number, number | null][] {
  return points.map(([ts, value]) => [ts - anchorMs, value])
}
