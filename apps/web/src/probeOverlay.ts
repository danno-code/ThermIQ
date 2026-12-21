import { buildProbeSeriesData } from './history.ts'
import type { ProbeInfo, Snapshot, Unit } from './telemetry.ts'

export type ProfileDepthSeriesDef = {
  readonly key: 'core' | 's0' | 's1' | 's2' | 's3' | 'amb'
  readonly label: string
  readonly shortLabel: string
  readonly sensorType: 'food_core' | 'internal_shaft' | 'ambient'
  readonly sensorIndex: number | null
  readonly color: string
  readonly width: number
}

export const PROFILE_DEPTH_SERIES: readonly ProfileDepthSeriesDef[] = [
  { key: 'core', label: 'Food core', shortLabel: 'Core', sensorType: 'food_core', sensorIndex: null, color: '#ffbf85', width: 2.5 },
  { key: 's0', label: 'Shaft 1 (tip)', shortLabel: 'S1', sensorType: 'internal_shaft', sensorIndex: 0, color: '#67ddc7', width: 1.8 },
  { key: 's1', label: 'Shaft 2', shortLabel: 'S2', sensorType: 'internal_shaft', sensorIndex: 1, color: '#8eb9ff', width: 1.8 },
  { key: 's2', label: 'Shaft 3', shortLabel: 'S3', sensorType: 'internal_shaft', sensorIndex: 2, color: '#c3a6ff', width: 1.8 },
  { key: 's3', label: 'Shaft 4 (outer)', shortLabel: 'S4', sensorType: 'internal_shaft', sensorIndex: 3, color: '#e5a2f5', width: 1.8 },
  { key: 'amb', label: 'Ambient', shortLabel: 'Amb', sensorType: 'ambient', sensorIndex: null, color: '#9fb0c0', width: 1.6 },
] as const

export const EYE_CHART_DEPTH_SERIES: readonly ProfileDepthSeriesDef[] =
  PROFILE_DEPTH_SERIES.filter((depth) => depth.key !== 'amb')

/**
 * Distinct hue families per probe (Core, Shaft 1–4) so all internal sensors across
 * multiple probes remain distinguishable on the eye chart without ambient scaling out the Y axis.
 */
export const EYE_CHART_PROBE_PALETTES: readonly (readonly string[])[] = [
  // Probe 1 — Teal / Cyan
  ['#67ddc7', '#3cc2ad', '#56d4c4', '#7ce5d6', '#a8f0e6', '#2c9a89'],
  // Probe 2 — Blue / Sky
  ['#8eb9ff', '#538ee8', '#6da1f2', '#8db6f7', '#b4d0fb', '#3e73c4'],
  // Probe 3 — Violet / Magenta
  ['#e5a2f5', '#c166db', '#cf7fe6', '#dd99ee', '#ecc0f6', '#9b48b5'],
  // Probe 4 — Amber / Gold
  ['#ffbe76', '#e88b35', '#f2a14c', '#f7b66b', '#fcce92', '#c96f22'],
] as const

export type IndexedProbe<T> = { probe: T; originalIndex: number }

export type ProbeAmbientReadout = {
  probeId: string
  probeName: string
  originalIndex: number
  tempC: number | null
  tempText: string
}

export type EyeChartSeriesEntry = {
  id: string
  name: string
  probeId: string
  probeName: string
  sensorKey: ProfileDepthSeriesDef['key']
  color: string
  width: number
  dashed: boolean
  data: [number, number | null][]
}

export function resolveEyeChartMode<T extends string>(
  requestedMode: T,
  plotEyeChart: boolean,
): T | 'scroll' {
  return plotEyeChart ? 'scroll' : requestedMode
}

export function isProbeOnHeat(probe: { prediction_started_at?: string | null }): boolean {
  if (!probe.prediction_started_at) return false
  return Number.isFinite(Date.parse(probe.prediction_started_at))
}

export function isProbeResting(probe: {
  prediction_started_at?: string | null
  resting_started_at?: string | null
}): boolean {
  if (!isProbeOnHeat(probe) || !probe.resting_started_at) return false
  return Number.isFinite(Date.parse(probe.resting_started_at))
}

export function filterOnHeatProbesWithIndex<T extends { prediction_started_at?: string | null }>(
  probes: readonly T[],
): { probe: T; originalIndex: number }[] {
  const result: { probe: T; originalIndex: number }[] = []
  probes.forEach((probe, originalIndex) => {
    if (isProbeOnHeat(probe)) {
      result.push({ probe, originalIndex })
    }
  })
  return result
}

export function resolveDisplayedProbesWithIndex<T extends { prediction_started_at?: string | null }>(
  probes: readonly T[],
  activeCookOnly: boolean,
  forceOnHeatOnly: boolean,
): { items: IndexedProbe<T>[]; fellBackToAll: boolean } {
  const onHeat = filterOnHeatProbesWithIndex(probes)
  if (forceOnHeatOnly) {
    return { items: onHeat, fellBackToAll: false }
  }
  if (activeCookOnly) {
    if (onHeat.length > 0) {
      return { items: onHeat, fellBackToAll: false }
    }
    return {
      items: probes.map((probe, originalIndex) => ({ probe, originalIndex })),
      fellBackToAll: probes.length > 0,
    }
  }
  return {
    items: probes.map((probe, originalIndex) => ({ probe, originalIndex })),
    fellBackToAll: false,
  }
}

export function buildProbeAmbientReadouts(
  snapshots: Snapshot[],
  indexedProbes: readonly IndexedProbe<ProbeInfo>[],
  unit: Unit,
): ProbeAmbientReadout[] {
  const latest = snapshots.at(-1)
  return indexedProbes.map(({ probe, originalIndex }) => {
    const reading = latest?.readings.find(
      (entry) => entry.probe_id === probe.id && entry.sensor_type === 'ambient',
    )
    const tempC = reading?.quality === 'valid' && reading.temperature_c != null && Number.isFinite(reading.temperature_c)
      ? reading.temperature_c
      : null
    const tempText = tempC !== null
      ? `${(unit === 'F' ? tempC * 9 / 5 + 32 : tempC).toFixed(1)}°${unit}`
      : '—'
    return {
      probeId: probe.id,
      probeName: probe.name,
      originalIndex,
      tempC,
      tempText,
    }
  })
}

export function buildEyeChartSeriesEntries(
  visibleHistory: Snapshot[],
  probesOrIndexed: readonly ProbeInfo[] | readonly IndexedProbe<ProbeInfo>[],
  unit: Unit,
  options: {
    recentCutoff?: number
    stride?: number
    bucketSeconds?: number
  } = {},
): EyeChartSeriesEntry[] {
  const { recentCutoff = 0, stride = 1, bucketSeconds = 2 } = options
  const entries: EyeChartSeriesEntry[] = []
  const indexedProbes: readonly IndexedProbe<ProbeInfo>[] = probesOrIndexed.length > 0 && 'probe' in probesOrIndexed[0]
    ? probesOrIndexed as readonly IndexedProbe<ProbeInfo>[]
    : (probesOrIndexed as readonly ProbeInfo[]).map((probe, originalIndex) => ({ probe, originalIndex }))

  indexedProbes.forEach(({ probe, originalIndex }) => {
    const palette = EYE_CHART_PROBE_PALETTES[originalIndex % EYE_CHART_PROBE_PALETTES.length]
    EYE_CHART_DEPTH_SERIES.forEach((depth, depthIndex) => {
      const data = buildProbeSeriesData(visibleHistory, probe.id, depth.sensorType, unit, {
        saved: false,
        recentCutoff,
        stride,
        bucketSeconds,
        sensorIndex: depth.sensorIndex,
      })
      const hasValidPoint = data.some(([, value]) => value !== null && Number.isFinite(value))
      if (!hasValidPoint) return

      entries.push({
        id: `${probe.id}:${depth.key}`,
        name: `${probe.name} · ${depth.shortLabel}`,
        probeId: probe.id,
        probeName: probe.name,
        sensorKey: depth.key,
        color: palette[depthIndex % palette.length],
        width: depth.key === 'core' ? 2.5 : 1.5,
        dashed: depth.key === 's3',
        data,
      })
    })
  })

  return entries
}
