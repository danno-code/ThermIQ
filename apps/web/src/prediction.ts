import {
  getFoodProfile, wetSurfaceCeilingForProfile,
  type FoodGeometryShape, type FoodProfile, type FoodTypeId,
} from './foodProfiles.ts'
import { BLE_STALE_GAP_MS } from './history.ts'
import type { Reading, Snapshot, Unit } from './telemetry.ts'

export const PREDICTION_REFIT_INTERVAL_MS = 30 * 1000
export const PREDICTION_MIN_SPAN_MS = 2 * 60 * 1000
export const PREDICTION_MAX_HORIZON_MS = 12 * 60 * 60 * 1000
export const PREDICTION_STALE_LIMIT_MS = 60 * 1000

const FIT_WINDOW_MS = 60 * 60 * 1000
const AMBIENT_WINDOW_MS = 45 * 60 * 1000
const START_TOLERANCE_MS = 2 * 1000
const UNREACHABLE_MARGIN_C = 0.5
const MIN_CURVE_POINTS = 24
const MAX_CURVE_POINTS = 96
const REMOVAL_CLIFF_C_PER_MIN = -10
const AMBIENT_HANDOFF_TAU_MS = 2.5 * 60 * 1000
const HISTORY_FETCH_BUCKETS_SEC = [600, 1200, 1800, 3600, 7200, 14400] as const

export type SamplePoint = { t: number; v: number }

export type AmbientPrediction = {
  state: 'steady' | 'ramping' | 'unavailable'
  currentC: number | null
  steadyStateC: number | null
  targetAmbientC: number | null
  tauMs: number
  points: [number, number][]
  evaluate: (dtMs: number) => number | null
}

export type ProbePredictionStatus =
  | 'disabled'
  | 'not_started'
  | 'unavailable'
  | 'warming_up'
  | 'reached'
  | 'resting'
  | 'removed'
  | 'insufficient'
  | 'unreachable'
  | 'stalled'
  | 'beyond_horizon'
  | 'estimated'

export type ProbePredictionModel = 'two_node' | 'one_node' | 'linear' | 'none'

export type ThicknessConfidence = 'low' | 'medium' | 'high'

export type ThicknessEstimate = {
  /** Estimated shortest-axis thickness or minor diameter (mm). */
  thicknessMm: number
  confidence: ThicknessConfidence
  submergedShaftCount: number
  basis: 'two_node' | 'one_node'
}

export type ProbePlacementWarning = {
  kind: 'past_center' | 'shallow_insertion' | 'off_center_vertical'
  severity?: 'advisory' | 'critical'
  message: string
  detail: string
}

export type ShaftExposureWarning = {
  /** 0-based indices of exposed internal shaft sensors (0 = tip .. 3 = outer/handle end). */
  exposedIndices: number[]
  /** Highest measured temperature (°C) among exposed internal shaft sensors. */
  maxExposedTempC: number
  /** Current cooker ambient temperature (°C). */
  ambientC: number
  message: string
  detail: string
}

export type ShaftSensorZone = 'submerged' | 'exposed' | 'ambient_eq' | 'missing'

export type ShaftSensorStatus = {
  /** 0 = Shaft 1 (tip) .. 3 = Shaft 4 (closest to ambient handle). */
  index: number
  tempC: number | null
  zone: ShaftSensorZone
}

export type ProbePrediction = {
  probeId: string
  probeName: string
  foodType: FoodTypeId
  foodLabel: string
  state: ProbePredictionStatus
  model: ProbePredictionModel
  targetTempC: number | null
  targetAmbientC: number | null
  knownThicknessMm: number | null
  startedAtMs: number | null
  restingStartedAtMs: number | null
  targetReached: boolean
  detectedHeatStartMs: number | null
  currentCoreC: number | null
  etaMs: number | null
  remainingMs: number | null
  elapsedMs: number | null
  steadyAmbientC: number | null
  effectiveShellCeilingC: number | null
  submergedShaftCount: number
  shaftSensors: ShaftSensorStatus[]
  thicknessEstimate: ThicknessEstimate | null
  placementWarning: ProbePlacementWarning | null
  exposureWarning: ShaftExposureWarning | null
  points: [number, number][]
  ambient: AmbientPrediction
}

export type PredictionWindow = {
  startMs: number
  endMs: number
  fitTimeMs: number
}

function readingTimestamp(reading: Reading, snapshotTs: number): number {
  const measured = Date.parse(reading.measured_at)
  return Number.isFinite(measured) ? measured : snapshotTs
}

function extractChannelSeries(
  snapshots: Snapshot[],
  probeId: string,
  sensorType: 'food_core' | 'ambient' | 'internal_shaft',
  minTs: number,
  sensorIndex: number | null = null,
): SamplePoint[] {
  const byTime = new Map<number, number>()
  for (const snapshot of snapshots) {
    const snapTs = Date.parse(snapshot.observed_at)
    for (const reading of snapshot.readings) {
      if (reading.probe_id !== probeId || reading.sensor_type !== sensorType) continue
      if (sensorIndex !== null && reading.sensor_index !== sensorIndex) continue
      if (reading.quality !== 'valid' || reading.temperature_c == null || !Number.isFinite(reading.temperature_c)) {
        continue
      }
      const ts = readingTimestamp(reading, snapTs)
      if (!Number.isFinite(ts) || ts < minTs) continue
      byTime.set(ts, reading.temperature_c)
    }
  }
  return [...byTime.entries()]
    .sort((a, b) => a[0] - b[0])
    .map(([t, v]) => ({ t, v }))
}

function latestReadingStatus(
  snapshots: Snapshot[],
  probeId: string,
  sensorType: 'food_core' | 'ambient' | 'internal_shaft',
  sensorIndex: number | null = null,
): { quality: Reading['quality']; ts: number; value: number | null } | null {
  for (let i = snapshots.length - 1; i >= 0; i--) {
    const snapshot = snapshots[i]
    const snapTs = Date.parse(snapshot.observed_at)
    const reading = snapshot.readings.find(
      (entry) => entry.probe_id === probeId
        && entry.sensor_type === sensorType
        && (sensorIndex === null || entry.sensor_index === sensorIndex),
    )
    if (!reading) continue
    return {
      quality: reading.quality,
      ts: readingTimestamp(reading, snapTs),
      value: reading.quality === 'valid' && reading.temperature_c != null && Number.isFinite(reading.temperature_c)
        ? reading.temperature_c
        : null,
    }
  }
  return null
}

function interpolateAt(points: SamplePoint[], t: number, maxGapMs: number): number | null {
  if (points.length === 0) return null
  if (t < points[0].t || t > points[points.length - 1].t) return null

  let lo = 0
  let hi = points.length - 1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (points[mid].t === t) return points[mid].v
    if (points[mid].t < t) lo = mid + 1
    else hi = mid - 1
  }
  const prev = points[hi]
  const next = points[lo]
  if (!prev || !next) return null
  const dt = next.t - prev.t
  if (dt <= 0 || dt > maxGapMs) return null
  const frac = (t - prev.t) / dt
  return prev.v + (next.v - prev.v) * frac
}

function smoothSeries(values: (number | null)[]): (number | null)[] {
  const n = values.length
  const out: (number | null)[] = new Array(n).fill(null)
  for (let i = 0; i < n; i++) {
    const curr = values[i]
    if (curr === null) continue
    const prev = i > 0 ? values[i - 1] : null
    const next = i < n - 1 ? values[i + 1] : null
    if (prev !== null && next !== null) {
      out[i] = 0.25 * prev + 0.5 * curr + 0.25 * next
    } else if (prev !== null) {
      out[i] = 0.35 * prev + 0.65 * curr
    } else if (next !== null) {
      out[i] = 0.65 * curr + 0.35 * next
    } else {
      out[i] = curr
    }
  }
  return out
}

function median(values: number[]): number {
  if (values.length === 0) return Number.NaN
  const sorted = [...values].sort((a, b) => a - b)
  const mid = Math.floor(sorted.length / 2)
  return sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid]
}

function theilSenSlopePerMin(points: SamplePoint[]): number {
  if (points.length < 2) return 0
  const maxSample = 36
  const stride = Math.max(1, Math.floor(points.length / maxSample))
  const sub = points.filter((_, idx) => idx % stride === 0 || idx === points.length - 1)
  const slopes: number[] = []
  for (let i = 0; i < sub.length; i++) {
    for (let j = i + 1; j < sub.length; j++) {
      const dtMin = (sub[j].t - sub[i].t) / 60_000
      if (dtMin >= 0.25) {
        slopes.push((sub[j].v - sub[i].v) / dtMin)
      }
    }
  }
  return slopes.length > 0 ? median(slopes) : 0
}

function clamp(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, value))
}

function sampleCurveTimestamps(startMs: number, horizonMs: number): number[] {
  const safeHorizon = Math.max(60_000, horizonMs)
  const count = clamp(Math.round(safeHorizon / 30_000), MIN_CURVE_POINTS, MAX_CURVE_POINTS)
  const timestamps: number[] = []
  for (let i = 0; i <= count; i++) {
    timestamps.push(Math.round(startMs + (safeHorizon * i) / count))
  }
  return timestamps
}

/**
 * Choose a clean history fetch duration sized to actual cook elapsed time so early-cook
 * queries receive high-resolution (2s–4s) buckets instead of coarse 4-hour 32s buckets.
 */
export function computePredictionHistorySeconds(
  probes: { prediction_started_at?: string | null }[],
  nowMs: number,
): number {
  const starts = probes
    .map((p) => (p.prediction_started_at ? Date.parse(p.prediction_started_at) : Number.NaN))
    .filter((ts) => Number.isFinite(ts) && ts <= nowMs + 60_000)
  if (starts.length === 0) return HISTORY_FETCH_BUCKETS_SEC[0]
  const earliestStart = Math.min(...starts)
  const neededSec = Math.max(0, Math.ceil((nowMs - earliestStart) / 1000)) + 300
  for (const bucket of HISTORY_FETCH_BUCKETS_SEC) {
    if (neededSec <= bucket) return bucket
  }
  return HISTORY_FETCH_BUCKETS_SEC[HISTORY_FETCH_BUCKETS_SEC.length - 1]
}

/**
 * Detect when a probe has been physically pulled out of hot food (steep negative core cliff
 * or cooling back to room temperature after cooking), while ignoring brief repositioning if
 * the probe is reinserted and warming back up.
 */
export function detectProbeRemoved(
  coreSamples: SamplePoint[],
  ambientSamples: SamplePoint[],
): boolean {
  if (coreSamples.length < 3) return false
  const latest = coreSamples[coreSamples.length - 1]
  let peak = coreSamples[0].v
  let peakIdx = 0
  for (let i = 1; i < coreSamples.length; i++) {
    if (coreSamples[i].v > peak) {
      peak = coreSamples[i].v
      peakIdx = i
    }
  }
  if (peak < 45 || peak - latest.v < 6) return false

  const recentTail = coreSamples.filter((s) => s.t >= latest.t - 90_000)
  if (recentTail.length >= 3 && theilSenSlopePerMin(recentTail) > 1.0) {
    return false
  }

  let sawCliff = false
  for (let i = Math.max(1, peakIdx + 1); i < coreSamples.length; i++) {
    const dtMin = (coreSamples[i].t - coreSamples[i - 1].t) / 60_000
    if (dtMin > 0 && dtMin <= 2.5) {
      const rateCPerMin = (coreSamples[i].v - coreSamples[i - 1].v) / dtMin
      if (rateCPerMin <= REMOVAL_CLIFF_C_PER_MIN) {
        sawCliff = true
        break
      }
    }
  }
  if (sawCliff && latest.v < peak - 8) return true

  const latestAmb = ambientSamples.length > 0 ? ambientSamples[ambientSamples.length - 1].v : null
  if (latestAmb !== null && latestAmb < 38 && latest.v < 38 && Math.abs(latest.v - latestAmb) < 8 && peak >= 55) {
    return true
  }
  return false
}

/**
 * Detect when a probe whose core is still at/above target (e.g. during carryover heating)
 * has already been pulled from a hot cooker to rest. Prevents the UI from staying stuck on
 * "Target reached" for 4–6 minutes waiting for carryover to drop back below target.
 */
export function detectPulledForRest(
  ambientSamples: SamplePoint[],
  currentCoreC: number,
  _targetTempC: number | null,
  fitTimeMs: number,
  totalCoreRiseC = 10,
): boolean {
  if (ambientSamples.length < 3) return false
  if (currentCoreC < 38 && totalCoreRiseC < 4.0) return false
  const latestAmb = ambientSamples[ambientSamples.length - 1]
  if (fitTimeMs - latestAmb.t > PREDICTION_STALE_LIMIT_MS) return false

  let maxAmb = ambientSamples[0].v
  for (const s of ambientSamples) {
    if (s.v > maxAmb) maxAmb = s.v
  }
  // Only evaluate pull-for-rest for cooks run in a meaningfully hotter cooker.
  if (maxAmb < Math.max(75, currentCoreC + 25)) return false

  const dropFromPeakC = maxAmb - latestAmb.v
  const pulledOut = dropFromPeakC >= 28 || latestAmb.v < currentCoreC + 10
  if (!pulledOut) return false

  // Ignore momentary oven-door checks that are already rebounding rapidly toward peak.
  const recentAmb = ambientSamples.filter((s) => s.t >= latestAmb.t - 90_000)
  if (recentAmb.length >= 3 && theilSenSlopePerMin(recentAmb) > 3.0) {
    return false
  }
  return true
}

/**
 * Immediately flag exposed internal shaft sensors in a hot cooker — independent of whether
 * "On heat" has been clicked or core rise has begun — because CQ60 internal shaft sensors
 * are not rated for full cooker ambient temperatures (only the ambient handle sensor is).
 */
export function detectShaftExposure(
  shaftSensors: ShaftSensorStatus[],
  ambientSamples: SamplePoint[],
  currentCoreC: number | null,
  currentAmbC: number | null,
  fitTimeMs: number,
  profile: FoodProfile,
): ShaftExposureWarning | null {
  if (shaftSensors.length === 0 || currentAmbC === null) return null
  if (ambientSamples.length > 0) {
    const latestAmb = ambientSamples[ambientSamples.length - 1]
    if (fitTimeMs - latestAmb.t > PREDICTION_STALE_LIMIT_MS) return null
    let maxAmb = ambientSamples[0].v
    for (const s of ambientSamples) {
      if (s.v > maxAmb) maxAmb = s.v
    }
    // Skip during post-pull counter rest while the handle is rapidly cooling down.
    if (currentCoreC !== null && maxAmb > currentCoreC + 30 && latestAmb.v < maxAmb - 28) {
      return null
    }
  }

  // Only trigger in hot cooker environments (>= 93°C / ~200°F) meaningfully above core.
  const minHotAmbientC = 93
  if (currentAmbC < minHotAmbientC) return null
  if (currentCoreC !== null && currentAmbC - currentCoreC < 30) return null

  const exposedIndices: number[] = []
  let maxExposedTempC = -Infinity
  let anySafeSubmerged = false

  for (const sensor of shaftSensors) {
    if (sensor.tempC === null || sensor.zone === 'missing') continue
    const isOuter = sensor.index === 3
    const highTempDanger = sensor.tempC >= (isOuter ? 110 : 102)
    const ratio = currentCoreC !== null && currentAmbC - currentCoreC > 10
      ? (sensor.tempC - currentCoreC) / (currentAmbC - currentCoreC)
      : null
    const ratioThreshold = isOuter ? Math.max(0.72, profile.maxSubmergedRatio + 0.08) : profile.maxSubmergedRatio
    const exposedInHeat = highTempDanger || (ratio !== null && ratio > ratioThreshold && sensor.tempC >= 70)
    if (exposedInHeat) {
      exposedIndices.push(sensor.index)
      if (sensor.tempC > maxExposedTempC) maxExposedTempC = sensor.tempC
    } else if (sensor.zone === 'submerged') {
      anySafeSubmerged = true
    }
  }

  // Require at least one submerged sensor (food-inserted probe) OR very hot shaft temps (>=108°C)
  // so an unused probe sitting empty in a warm preheating oven doesn't trigger unless truly baking.
  if (exposedIndices.length === 0) return null
  if (!anySafeSubmerged && maxExposedTempC < 108) return null

  const labels = exposedIndices.map((i) => `S${i + 1}`).join(', ')
  const plural = exposedIndices.length > 1
  return {
    exposedIndices,
    maxExposedTempC,
    ambientC: currentAmbC,
    message: plural
      ? `Insert probe deeper — ${labels} exposed to cooker heat`
      : `Insert probe deeper — ${labels} exposed to cooker heat`,
    detail: `Internal shaft sensor${plural ? 's' : ''} (${labels}) are reading hot cooker air instead of food. Only the ambient tip is rated for cooker temperatures — push the probe past the insertion line immediately.`,
  }
}

function measureContiguousSteadyMs(series: SamplePoint[], steadyCenterC: number, toleranceC = 8): number {
  if (series.length < 2) return 0
  const latestTs = series[series.length - 1].t
  let earliestSteadyTs = latestTs
  for (let i = series.length - 1; i >= 0; i--) {
    if (Math.abs(series[i].v - steadyCenterC) > toleranceC) break
    earliestSteadyTs = series[i].t
  }
  return Math.max(0, latestTs - earliestSteadyTs)
}

/**
 * Estimate steady-state ambient temperature and project ambient relaxation T_amb(t).
 * When an optional per-probe targetAmbientC ("Cooker temp") is provided:
 * - Anchors early warm-up / ramping projections to targetAmbientC so the 3–5 min metal probe-handle
 *   warm-up doesn't blind fast cooks (like Salmon).
 * - Smoothly hands off exponentially to the probe's actual measured steady ambient once stabilized,
 *   preserving true local rack hot/cold spots and steam boundary-layer offsets.
 */
export function predictAmbient(
  ambientSamples: SamplePoint[],
  fitTimeMs: number,
  horizonMs = 30 * 60 * 1000,
  options: { targetAmbientC?: number | null; startedAtMs?: number | null } = {},
): AmbientPrediction {
  const validTargetAmb = options.targetAmbientC != null && Number.isFinite(options.targetAmbientC)
    ? options.targetAmbientC
    : null

  const fallbackFromTarget = (): AmbientPrediction => {
    if (validTargetAmb === null) {
      return {
        state: 'unavailable',
        currentC: null,
        steadyStateC: null,
        targetAmbientC: null,
        tauMs: 5 * 60_000,
        points: [],
        evaluate: () => null,
      }
    }
    const points: [number, number][] = sampleCurveTimestamps(fitTimeMs, horizonMs).map((t) => [
      t,
      Number(validTargetAmb.toFixed(2)),
    ])
    return {
      state: 'ramping',
      currentC: null,
      steadyStateC: validTargetAmb,
      targetAmbientC: validTargetAmb,
      tauMs: 3 * 60_000,
      points,
      evaluate: () => validTargetAmb,
    }
  }

  if (ambientSamples.length === 0) return fallbackFromTarget()

  const recentCutoff = fitTimeMs - AMBIENT_WINDOW_MS
  const recent = ambientSamples.filter((s) => s.t >= recentCutoff && s.t <= fitTimeMs + 5_000)
  const series = recent.length > 0 ? recent : [ambientSamples[ambientSamples.length - 1]]
  const latest = series[series.length - 1]
  if (fitTimeMs - latest.t > Math.max(PREDICTION_STALE_LIMIT_MS, 2 * BLE_STALE_GAP_MS)) {
    return fallbackFromTarget()
  }

  const currentC = latest.v
  const spanMs = series[series.length - 1].t - series[0].t
  const elapsedMs = options.startedAtMs != null && Number.isFinite(options.startedAtMs)
    ? Math.max(0, fitTimeMs - options.startedAtMs)
    : spanMs

  // Very early (<45s or <4 points): use targetAmbientC if provided, otherwise hold currentC.
  if (series.length < 4 || spanMs < 45_000) {
    const steadyStateC = validTargetAmb ?? currentC
    const tauMs = validTargetAmb !== null ? 3 * 60_000 : 5 * 60_000
    const state: 'steady' | 'ramping' = validTargetAmb !== null && Math.abs(validTargetAmb - currentC) > 3
      ? 'ramping'
      : 'steady'
    const evaluate = (dtMs: number) => steadyStateC + (currentC - steadyStateC) * Math.exp(-Math.max(0, dtMs) / tauMs)
    const points: [number, number][] = sampleCurveTimestamps(fitTimeMs, horizonMs).map((t) => [
      t,
      Number(evaluate(t - fitTimeMs).toFixed(2)),
    ])
    return {
      state,
      currentC,
      steadyStateC,
      targetAmbientC: validTargetAmb,
      tauMs,
      points,
      evaluate,
    }
  }

  // Sensor-only steady vs ramping classification using both 5m (fast ramp) and 10m (slow boundary-layer
  // drift through oven thermostat cycling) windows.
  const computeWindowStats = (winMs: number) => {
    const win = series.filter((s) => s.t >= latest.t - winMs)
    const slice = win.length >= 3 ? win : series
    const slope = theilSenSlopePerMin(slice)
    const netDelta = slice[slice.length - 1].v - slice[0].v
    let lo = slice[0].v
    let hi = slice[0].v
    for (const pt of slice) {
      if (pt.v < lo) lo = pt.v
      if (pt.v > hi) hi = pt.v
    }
    const mono = Math.abs(netDelta) / Math.max(0.5, hi - lo)
    const span = slice[slice.length - 1].t - slice[0].t
    return { slice, slope, netDelta, mono, span }
  }

  const stats5m = computeWindowStats(5 * 60_000)
  const stats10m = computeWindowStats(10 * 60_000)
  const slope5m = stats5m.slope
  const netDelta5m = stats5m.netDelta

  // Compare mean of recent 5m half vs prior 5m half so periodic thermostat sine waves average to ~0
  // while genuine slow boundary-layer climbs show a clear >= 2.2°C shift in window mean.
  const prev5mSlice = series.filter((s) => s.t >= latest.t - 10 * 60_000 && s.t < latest.t - 5 * 60_000)
  const recentMean5m = stats5m.slice.reduce((acc, p) => acc + p.v, 0) / Math.max(1, stats5m.slice.length)
  const prevMean5m = prev5mSlice.length >= 3
    ? prev5mSlice.reduce((acc, p) => acc + p.v, 0) / prev5mSlice.length
    : recentMean5m
  const halfWindowMeanShift = recentMean5m - prevMean5m

  const isFastRamp = Math.abs(slope5m) >= 0.5
    && Math.abs(netDelta5m) >= 2.0
    && stats5m.mono >= 0.65
    && Math.sign(slope5m) === Math.sign(netDelta5m)

  const isSlowBoundaryRamp = stats10m.span >= 7.5 * 60_000
    && prev5mSlice.length >= 3
    && Math.abs(halfWindowMeanShift) >= 2.2
    && Math.abs(stats10m.slope) >= 0.25
    && Math.abs(stats10m.netDelta) >= 3.2
    && stats10m.mono >= 0.78
    && Math.sign(stats10m.slope) === Math.sign(stats10m.netDelta)
    && Math.sign(halfWindowMeanShift) === Math.sign(stats10m.netDelta)
    && (Math.abs(slope5m) < 0.1 || Math.sign(slope5m) === Math.sign(stats10m.slope))

  const isRamping = isFastRamp || isSlowBoundaryRamp
  const activeRampSlope = isFastRamp ? slope5m : stats10m.slope

  let sensorState: 'steady' | 'ramping' = 'steady'
  let sensorSteadyC = currentC
  let sensorTauMs = 5 * 60_000

  if (!isRamping) {
    const steadyWin = series.filter((s) => s.t >= latest.t - 6 * 60_000)
    const halfLifeMs = 2 * 60_000
    let wSum = 0
    let vSum = 0
    for (const pt of steadyWin) {
      const w = Math.exp(-(latest.t - pt.t) * Math.LN2 / halfLifeMs)
      wSum += w
      vSum += w * pt.v
    }
    let avgC = wSum > 0 ? vSum / wSum : currentC
    // Prevent trailing average from bending forecast backward against a consistent gentle drift.
    if (Math.abs(netDelta5m) >= 1.2 && stats5m.mono >= 0.6) {
      avgC = netDelta5m > 0 ? Math.max(avgC, currentC) : Math.min(avgC, currentC)
    }
    sensorSteadyC = avgC
    sensorTauMs = 5 * 60_000
    sensorState = 'steady'
  } else {
    sensorState = 'ramping'
    const fitWinMs = isFastRamp ? 10 * 60_000 : 16 * 60_000
    const fitSlice = series.filter((s) => s.t >= latest.t - fitWinMs)
    const t0 = fitSlice[0].t
    const n = fitSlice.length
    const rising = activeRampSlope > 0
    const defaultUpper = validTargetAmb !== null && currentC < validTargetAmb
      ? Math.min(290, validTargetAmb + 5)
      : Math.min(290, currentC + 80)
    const minBound = rising ? currentC + 0.5 : Math.max(15, currentC - 110)
    const maxBound = rising ? Math.max(minBound + 1, defaultUpper) : currentC - 0.5

    let bestSse = Number.POSITIVE_INFINITY
    let bestTss: number | null = null
    let bestTauMin = 6

    const tauCandidates = [1.0, 1.5, 2.5, 4, 5.5, 7, 8, 10, 13, 17, 22, 30, 40]
    for (const tauMin of tauCandidates) {
      let s00 = 0
      let s01 = 0
      let s11 = 0
      let r0 = 0
      let r1 = 0
      for (let i = 0; i < n; i++) {
        const dtMin = (fitSlice[i].t - t0) / 60_000
        const e = Math.exp(-dtMin / tauMin)
        const w = 0.5 + 0.5 * (i / Math.max(1, n - 1))
        s00 += w
        s01 += w * e
        s11 += w * e * e
        r0 += w * fitSlice[i].v
        r1 += w * e * fitSlice[i].v
      }
      const det = s00 * s11 - s01 * s01
      if (Math.abs(det) < 1e-9) continue
      const a = (r0 * s11 - r1 * s01) / det
      const b = (s00 * r1 - s01 * r0) / det
      if (rising && b >= -0.2) continue
      if (!rising && b <= 0.2) continue
      if (a < minBound || a > maxBound) continue

      let sse = 0
      for (let i = 0; i < n; i++) {
        const dtMin = (fitSlice[i].t - t0) / 60_000
        const pred = a + b * Math.exp(-dtMin / tauMin)
        const err = fitSlice[i].v - pred
        sse += err * err
      }
      if (sse < bestSse) {
        bestSse = sse
        bestTss = a
        bestTauMin = tauMin
      }
    }

    if (bestTss !== null) {
      sensorSteadyC = bestTss
      sensorTauMs = bestTauMin * 60_000
    } else {
      const lo = Math.min(minBound, maxBound)
      const hi = Math.max(minBound, maxBound)
      sensorSteadyC = clamp(currentC + activeRampSlope * 4, lo, hi)
      sensorTauMs = 5 * 60_000
    }
  }

  let state = sensorState
  let steadyStateC = sensorSteadyC
  let tauMs = sensorTauMs

  if (validTargetAmb !== null) {
    // Check if probe is still pre-warmup (e.g., sitting near room temp during first 6m of cold-oven preheat).
    const stillPreWarmup = elapsedMs < 6 * 60_000 && validTargetAmb - currentC > 45 && slope5m > -1.0
    const activeSlope = sensorState === 'ramping' ? activeRampSlope : slope5m
    const fallingAwayFromCooker = activeSlope <= -1.2 && validTargetAmb > currentC + 10

    if (fallingAwayFromCooker) {
      // Probe was pulled out of hot cooker (cooling toward room air): ignore cooker setpoint completely.
      steadyStateC = sensorSteadyC
      tauMs = sensorTauMs
      state = sensorState
    } else if (sensorState === 'ramping' || stillPreWarmup) {
      const movingTowardTarget = Math.sign(validTargetAmb - currentC) === Math.sign(activeSlope) || stillPreWarmup
      // Anchor strongly during initial 2.5m probe-handle warmup, then decay smoothly with elapsed cook time
      // so true local evaporative boundary-layer / rack microclimate takes over by ~10-15 minutes.
      const warmupDecay = Math.exp(-Math.max(0, elapsedMs - 2.5 * 60_000) / (4.5 * 60_000))
      const targetWeight = movingTowardTarget ? 0.88 * warmupDecay : 0
      steadyStateC = targetWeight * validTargetAmb + (1 - targetWeight) * sensorSteadyC

      if (stillPreWarmup && elapsedMs < 3 * 60_000) {
        tauMs = 3.5 * 60_000
      } else {
        // Match initial forecast derivative (steadyStateC - currentC) / tau to recent slope so dashed
        // curve leaves "Now" smoothly with zero upward kink.
        const gap = steadyStateC - currentC
        if (Math.abs(activeSlope) >= 0.2 && Math.sign(gap) === Math.sign(activeSlope)) {
          const slopeMatchedTauMin = clamp(Math.abs(gap) / Math.abs(activeSlope), 2.5, 35)
          tauMs = slopeMatchedTauMin * 60_000
        } else {
          tauMs = sensorTauMs
        }
      }
      state = Math.abs(steadyStateC - currentC) > 2.0 ? 'ramping' : 'steady'
    } else {
      // Probe ambient has flattened out: hand off exponentially by both steady duration and elapsed time.
      const steadyDurationMs = measureContiguousSteadyMs(series, sensorSteadyC)
      const steadyDecay = Math.exp(-steadyDurationMs / AMBIENT_HANDOFF_TAU_MS)
      const elapsedDecay = Math.exp(-Math.max(0, elapsedMs - 2.5 * 60_000) / (4.5 * 60_000))
      const targetWeight = Math.min(steadyDecay, elapsedDecay)
      steadyStateC = targetWeight * validTargetAmb + (1 - targetWeight) * sensorSteadyC
      tauMs = 5 * 60_000
      state = 'steady'
    }
  }

  const evaluate = (dtMs: number): number => {
    const dt = Math.max(0, dtMs)
    return steadyStateC + (currentC - steadyStateC) * Math.exp(-dt / tauMs)
  }

  const points: [number, number][] = sampleCurveTimestamps(fitTimeMs, horizonMs).map((t) => [
    t,
    Number(evaluate(t - fitTimeMs).toFixed(2)),
  ])

  return {
    state,
    currentC,
    steadyStateC,
    targetAmbientC: validTargetAmb,
    tauMs,
    points,
    evaluate,
  }
}

/**
 * Identify shaft sensors submerged in food (using hardware-verified CQ60 ordering:
 * index 0 = tip, index 3 = closest to ambient) and synthesize an outer-food shell series T_s(t).
 */
function buildSubmergedShellSeries(
  snapshots: Snapshot[],
  probeId: string,
  minTs: number,
  gridTimes: number[],
  coreGrid: (number | null)[],
  ambientGrid: (number | null)[],
  maxGapMs: number,
  maxSubmergedRatio: number,
): { shellGrid: (number | null)[]; submergedIndices: number[] } {
  const shaftGrids: { index: number; values: (number | null)[] }[] = []
  for (let idx = 0; idx < 4; idx++) {
    const raw = extractChannelSeries(snapshots, probeId, 'internal_shaft', minTs, idx)
    if (raw.length < 4) continue
    const values = gridTimes.map((t) => interpolateAt(raw, t, maxGapMs))
    shaftGrids.push({ index: idx, values })
  }

  if (shaftGrids.length === 0) {
    return { shellGrid: gridTimes.map(() => null), submergedIndices: [] }
  }

  const recentStart = Math.max(0, gridTimes.length - Math.max(6, Math.floor(gridTimes.length * 0.4)))
  const submerged: { index: number; values: (number | null)[] }[] = []
  let exposedOuter = false

  for (const sensor of shaftGrids) {
    if (exposedOuter) break
    const ratios: number[] = []
    const deltas: number[] = []
    for (let i = recentStart; i < gridTimes.length; i++) {
      const sVal = sensor.values[i]
      const cVal = coreGrid[i]
      const aVal = ambientGrid[i]
      if (sVal === null || cVal === null) continue
      deltas.push(sVal - cVal)
      if (aVal !== null && aVal - cVal > 5) {
        ratios.push((sVal - cVal) / (aVal - cVal))
      }
    }
    if (deltas.length < 3) continue
    const medDelta = median(deltas)
    const medRatio = ratios.length >= 3 ? median(ratios) : 0.35

    if (medRatio > maxSubmergedRatio) {
      exposedOuter = true
      break
    }
    if (medDelta >= 0.4) {
      submerged.push({ index: sensor.index, values: sensor.values })
    }
  }

  if (submerged.length === 0) {
    return { shellGrid: gridTimes.map(() => null), submergedIndices: [] }
  }

  const shellGrid: (number | null)[] = gridTimes.map((_, i) => {
    let wSum = 0
    let vSum = 0
    for (const sensor of submerged) {
      const val = sensor.values[i]
      if (val === null) continue
      const weight = sensor.index + 1
      wSum += weight
      vSum += weight * val
    }
    return wSum > 0 ? vSum / wSum : null
  })

  return {
    shellGrid,
    submergedIndices: submerged.map((s) => s.index),
  }
}

type TwoNodeParams = {
  teffC: number
  kShell: number
  beta0: number
  ambRefC: number
}

function fitTwoNodeParams(
  gridTimes: number[],
  coreSmooth: (number | null)[],
  shellSmooth: (number | null)[],
  ambientSmooth: (number | null)[],
  ambientSS: number,
  stepMin: number,
  decayMs: number,
  initialMinCoreC: number,
  coreRiseC: number,
  profile: FoodProfile,
  knownPriors: { betaPrior: { value: number; weight: number }; kShellPrior: { value: number; weight: number } } | null = null,
): TwoNodeParams | null {
  const n = gridTimes.length
  if (n < 5) return null
  const endTs = gridTimes[n - 1]

  const validShell = shellSmooth.filter((v): v is number => v !== null)
  if (validShell.length < 5) return null
  const latestTs = validShell[validShell.length - 1]
  const shellRise = latestTs - validShell[0]

  let betaStartIdx = 1
  if (coreRiseC >= 1.0) {
    // Skip initial S-curve inflection / near-freezing (<4.5°C) thermal toe once core has warmed past it.
    const latestCoreVal = coreSmooth.filter((v): v is number => v !== null).at(-1) ?? initialMinCoreC
    const thawFloorC = initialMinCoreC <= 2.5 && latestCoreVal >= 8.0 ? 5.0 : initialMinCoreC + 0.3
    const toeThresholdC = Math.max(
      thawFloorC,
      initialMinCoreC + Math.min(2.5, Math.max(0.3, 0.18 * coreRiseC)),
    )
    const activeIdx = coreSmooth.findIndex((v) => v !== null && v >= toeThresholdC)
    if (activeIdx > 1 && n - activeIdx >= 5) {
      betaStartIdx = activeIdx
    }
  }

  const activeBetaPrior = knownPriors?.betaPrior ?? profile.betaPrior
  const activeKShellPrior = knownPriors?.kShellPrior ?? profile.kShellPrior
  const phaseFn = profile.phaseFactor
  let betaNum = activeBetaPrior ? activeBetaPrior.weight * activeBetaPrior.value : 0
  let betaDen = activeBetaPrior ? activeBetaPrior.weight : 0
  let betaPairs = 0

  for (let i = betaStartIdx; i < n - 1; i++) {
    const cPrev = coreSmooth[i - 1]
    const cCurr = coreSmooth[i]
    const cNext = coreSmooth[i + 1]
    const sCurr = shellSmooth[i]
    if (cPrev === null || cCurr === null || cNext === null || sCurr === null) continue
    const phase = phaseFn ? phaseFn(cCurr) : 1
    const grad = (sCurr - cCurr) * phase
    if (grad <= 0.3) continue
    const dTc = (cNext - cPrev) / (2 * stepMin)
    const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
    betaNum += w * grad * dTc
    betaDen += w * grad * grad
    betaPairs++
  }

  if ((betaPairs < 3 && activeBetaPrior === null) || betaDen <= 1e-6) return null
  const rawBeta = betaNum / betaDen
  if (!Number.isFinite(rawBeta) || rawBeta <= 0.0003) return null
  const beta0 = clamp(rawBeta, 0.0005, 0.3)

  const wetPrior = Math.max(latestTs + 2, wetSurfaceCeilingForProfile(ambientSS, profile))
  const minTeff = Math.max(
    latestTs + 1.5,
    ambientSS > 115
      ? Math.min(wetPrior - 8, profile.wetCeilingBaseC - 4)
      : Math.min(ambientSS - 1, Math.max(latestTs + 2, 70)),
  )
  const maxTeff = Math.max(
    minTeff + 0.5,
    Math.min(ambientSS, Math.max(wetPrior + 10, latestTs + 15)),
  )
  const priorTeff = clamp(wetPrior, minTeff, maxTeff)
  const hasCalibratedK = activeKShellPrior !== null
  const priorWeight = hasCalibratedK
    ? (shellRise < 25 || latestTs < 75 ? 0.12 : 0.03)
    : (shellRise < 25 || latestTs < 75 ? 0.05 : 0.008)

  let bestScore = Number.POSITIVE_INFINITY
  let bestTeff = priorTeff
  let bestKShell = 0
  let found = false

  const steps = 32
  for (let g = 0; g <= steps; g++) {
    const teff = minTeff + (maxTeff - minTeff) * (g / steps)
    let num = activeKShellPrior ? activeKShellPrior.weight * activeKShellPrior.value : 0
    let den = activeKShellPrior ? activeKShellPrior.weight : 0
    let pairs = 0
    for (let i = 1; i < n - 1; i++) {
      const sPrev = shellSmooth[i - 1]
      const sCurr = shellSmooth[i]
      const sNext = shellSmooth[i + 1]
      if (sPrev === null || sCurr === null || sNext === null) continue
      const aCurr = ambientSmooth[i]
      const teffI = aCurr !== null
        ? Math.min(aCurr, teff + profile.wetCeilingSlope * (aCurr - ambientSS))
        : teff
      const gap = teffI - sCurr
      if (gap <= 0.5) continue
      const dTs = (sNext - sPrev) / (2 * stepMin)
      const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
      num += w * gap * dTs
      den += w * gap * gap
      pairs++
    }
    if ((pairs < 3 && !hasCalibratedK) || den <= 1e-6) continue
    const k = clamp(num / den, 0.0005, 0.3)

    let residSum = 0
    let wTotal = 0
    for (let i = 1; i < n - 1; i++) {
      const sPrev = shellSmooth[i - 1]
      const sCurr = shellSmooth[i]
      const sNext = shellSmooth[i + 1]
      if (sPrev === null || sCurr === null || sNext === null) continue
      const aCurr = ambientSmooth[i]
      const teffI = aCurr !== null
        ? Math.min(aCurr, teff + profile.wetCeilingSlope * (aCurr - ambientSS))
        : teff
      const dTs = (sNext - sPrev) / (2 * stepMin)
      const pred = k * (teffI - sCurr)
      const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
      residSum += w * (dTs - pred) ** 2
      wTotal += w
    }
    if (wTotal <= 0) continue
    const mse = residSum / wTotal
    const priorPenalty = priorWeight * ((teff - priorTeff) / 10) ** 2
    const score = mse + priorPenalty
    if (score < bestScore) {
      bestScore = score
      bestTeff = teff
      bestKShell = k
      found = true
    }
  }

  if (!found || bestKShell <= 0.0002) return null
  return {
    teffC: bestTeff,
    kShell: bestKShell,
    beta0,
    ambRefC: ambientSS,
  }
}

function fitOneNodeK(
  gridTimes: number[],
  coreSmooth: (number | null)[],
  ambientSmooth: (number | null)[],
  stepMin: number,
  decayMs: number,
  targetTempC: number,
  profile: FoodProfile,
  kPrior: { value: number; weight: number } | null = null,
): number | null {
  const n = gridTimes.length
  if (n < 5) return null
  const endTs = gridTimes[n - 1]

  let num = kPrior ? kPrior.weight * kPrior.value : 0
  let den = kPrior ? kPrior.weight : 0
  let pairs = 0
  for (let i = 1; i < n - 1; i++) {
    const cPrev = coreSmooth[i - 1]
    const cCurr = coreSmooth[i]
    const cNext = coreSmooth[i + 1]
    const aCurr = ambientSmooth[i]
    if (cPrev === null || cCurr === null || cNext === null || aCurr === null) continue
    const effAmb = Math.min(aCurr, Math.max(targetTempC + 2, wetSurfaceCeilingForProfile(aCurr, profile)))
    const gap = effAmb - cCurr
    if (gap <= 1.0) continue
    const dTc = (cNext - cPrev) / (2 * stepMin)
    const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
    num += w * gap * dTc
    den += w * gap * gap
    pairs++
  }
  if ((pairs < 3 && kPrior === null) || den <= 1e-6) return null
  const k = num / den
  if (!Number.isFinite(k) || k <= 0.0002) return null
  return clamp(k, 0.0003, 0.25)
}

function integrateTwoNode(
  fitTimeMs: number,
  core0: number,
  shell0: number,
  targetTempC: number,
  params: TwoNodeParams,
  ambient: AmbientPrediction,
  profile: FoodProfile,
): { etaMs: number | null; remainingMs: number | null; points: [number, number][] } {
  const dtMin = profile.minSpanMs <= 90_000 ? 0.25 : 0.5
  const maxSteps = Math.ceil(PREDICTION_MAX_HORIZON_MS / 60_000 / dtMin)
  const rawTrace: [number, number][] = [[fitTimeMs, core0]]

  let tc = core0
  let ts = Math.max(shell0, core0)
  let etaMs: number | null = null
  let remainingMs: number | null = null
  const phaseFn = profile.phaseFactor

  const teffAt = (min: number) => {
    const ambNow = ambient.evaluate(min * 60_000) ?? params.ambRefC
    const ambDelta = ambNow - params.ambRefC
    return Math.min(ambNow, params.teffC + profile.wetCeilingSlope * ambDelta)
  }

  for (let step = 1; step <= maxSteps; step++) {
    const tMin = (step - 1) * dtMin
    const teff1 = teffAt(tMin)
    const beta1 = params.beta0 * (phaseFn ? phaseFn(tc) : 1)
    const k1c = beta1 * (ts - tc)
    const k1s = params.kShell * (teff1 - ts)

    const tcMid = tc + 0.5 * dtMin * k1c
    const tsMid = ts + 0.5 * dtMin * k1s
    const teffMid = teffAt(tMin + 0.5 * dtMin)
    const betaMid = params.beta0 * (phaseFn ? phaseFn(tcMid) : 1)
    const k2c = betaMid * (tsMid - tcMid)
    const k2s = params.kShell * (teffMid - tsMid)

    const nextTc = tc + dtMin * k2c
    const nextTs = ts + dtMin * k2s
    const nextTimeMs = fitTimeMs + step * dtMin * 60_000

    if (nextTc >= targetTempC && tc < targetTempC) {
      const frac = nextTc > tc ? (targetTempC - tc) / (nextTc - tc) : 1
      const crossMin = (step - 1 + frac) * dtMin
      remainingMs = Math.round(crossMin * 60_000)
      etaMs = fitTimeMs + remainingMs
      rawTrace.push([etaMs, targetTempC])
      break
    }

    tc = nextTc
    ts = nextTs
    rawTrace.push([nextTimeMs, tc])
  }

  return { etaMs, remainingMs, points: downsampleTrace(rawTrace) }
}

function integrateOneNode(
  fitTimeMs: number,
  core0: number,
  targetTempC: number,
  k: number,
  ambient: AmbientPrediction,
  profile: FoodProfile,
): { etaMs: number | null; remainingMs: number | null; points: [number, number][] } {
  const dtMin = profile.minSpanMs <= 90_000 ? 0.25 : 0.5
  const maxSteps = Math.ceil(PREDICTION_MAX_HORIZON_MS / 60_000 / dtMin)
  const rawTrace: [number, number][] = [[fitTimeMs, core0]]

  let tc = core0
  let etaMs: number | null = null
  let remainingMs: number | null = null
  const ambAt = (min: number) => {
    const rawAmb = ambient.evaluate(min * 60_000) ?? (ambient.steadyStateC ?? tc)
    return Math.min(rawAmb, Math.max(targetTempC + 2, wetSurfaceCeilingForProfile(rawAmb, profile)))
  }

  for (let step = 1; step <= maxSteps; step++) {
    const tMin = (step - 1) * dtMin
    const k1 = k * (ambAt(tMin) - tc)
    const tcMid = tc + 0.5 * dtMin * k1
    const k2 = k * (ambAt(tMin + 0.5 * dtMin) - tcMid)

    const nextTc = tc + dtMin * k2
    const nextTimeMs = fitTimeMs + step * dtMin * 60_000

    if (nextTc >= targetTempC && tc < targetTempC) {
      const frac = nextTc > tc ? (targetTempC - tc) / (nextTc - tc) : 1
      const crossMin = (step - 1 + frac) * dtMin
      remainingMs = Math.round(crossMin * 60_000)
      etaMs = fitTimeMs + remainingMs
      rawTrace.push([etaMs, targetTempC])
      break
    }

    tc = nextTc
    rawTrace.push([nextTimeMs, tc])
  }

  return { etaMs, remainingMs, points: downsampleTrace(rawTrace) }
}

function downsampleTrace(trace: [number, number][], maxPoints = MAX_CURVE_POINTS): [number, number][] {
  if (trace.length <= maxPoints) {
    return trace.map(([t, v]) => [Math.round(t), Number(v.toFixed(2))])
  }
  const stride = Math.ceil((trace.length - 1) / (maxPoints - 1))
  const out: [number, number][] = []
  for (let i = 0; i < trace.length - 1; i += stride) {
    out.push([Math.round(trace[i][0]), Number(trace[i][1].toFixed(2))])
  }
  const last = trace[trace.length - 1]
  out.push([Math.round(last[0]), Number(last[1].toFixed(2))])
  return out
}

const THICKNESS_MIN_MM = 10
const THICKNESS_MAX_MM = 220
const THICKNESS_MIN_RISE_C = 1.8

/**
 * Finite-Biot Fourier 1st-mode inversion parameters calibrated against 1D/2D/3D convective+evaporative
 * PDE simulations and live 3-probe CQ60 hardware traces:
 *   H_est = G * sqrt(alpha / lambda_obs) - filmMm
 * where filmMm accounts for external oven boundary-layer resistance (2 * k_food / h_eff).
 */
const THICKNESS_SHAPE_PARAMS: Record<
  FoodGeometryShape,
  { g2: number; g1: number; filmMm: number }
> = {
  slab: { g2: 2.85, g1: 2.95, filmMm: 8.5 },
  hybrid: { g2: 3.45, g1: 3.50, filmMm: 10.0 },
  cylinder: { g2: 3.90, g1: 4.00, filmMm: 10.5 },
  oval: { g2: 4.15, g1: 4.05, filmMm: 12.0 },
}

/**
 * Scale convective+radiative surface film resistance with oven ambient temperature:
 * calibrated baseline (scale = 1.0) is ~195°C (385–400°F); gentler 105–135°C (225–275°F) bakes
 * have ~1.7x lower radiative + natural-convection h_eff and correspondingly thicker air-film resistance.
 */
function effectiveSurfaceFilmMm(baseFilmMm: number, ambSteadyC: number): number {
  const scale = clamp((195 / Math.max(85, ambSteadyC)) ** 0.95, 0.85, 1.85)
  return baseFilmMm * scale
}

/**
 * Derive early-cook Bayesian rate priors (beta0, kShell, and 1-node k) from a user-entered
 * pre-cook food thickness (mm) and current steady ambient estimate, anchoring minute-1 ETA
 * even when the core starts super-chilled in its initial S-curve thermal toe.
 */
function deriveKnownThicknessPriors(
  knownThicknessMm: number,
  ambSteadyC: number | null,
  profile: FoodProfile,
): {
  twoNode: { betaPrior: { value: number; weight: number }; kShellPrior: { value: number; weight: number } }
  oneNode: { value: number; weight: number }
} {
  const hMm = clamp(knownThicknessMm, 5, 300)
  const shapeParams = THICKNESS_SHAPE_PARAMS[profile.geometryShape]
  const alpha = profile.thermalDiffusivityMm2PerMin
  const ambRef = ambSteadyC ?? 180
  const filmActual = effectiveSurfaceFilmMm(shapeParams.filmMm, ambRef)

  // Internal conduction beta0 depends on intrinsic food thickness (at reference film), not oven temp.
  const lamRef = (alpha * shapeParams.g2 * shapeParams.g2) / ((hMm + shapeParams.filmMm) ** 2)
  const r0 = profile.betaPrior && profile.kShellPrior && profile.betaPrior.value > 0
    ? clamp(profile.kShellPrior.value / profile.betaPrior.value, 0.35, 0.85)
    : 0.52
  const betaKnown = clamp(lamRef * ((1 + r0) / r0), 0.002, 0.28)

  // Outer-shell relaxation kShell adjusts for actual oven temperature via filmActual.
  const lamAmb = (alpha * shapeParams.g2 * shapeParams.g2) / ((hMm + filmActual) ** 2)
  const invKs = Math.max(1 / 0.28, 1 / Math.max(0.0005, lamAmb) - 1 / betaKnown)
  const ksKnown = clamp(1 / invKs, 0.002, 0.28)

  const k1Known = clamp(
    (alpha * shapeParams.g1 * shapeParams.g1) / ((hMm + filmActual) ** 2),
    0.001,
    0.25,
  )

  return {
    twoNode: {
      betaPrior: { value: betaKnown, weight: 6000 },
      kShellPrior: { value: ksKnown, weight: 90_000 },
    },
    oneNode: { value: k1Known, weight: 90_000 },
  }
}

/**
 * Classify each of the 4 CQ60 internal shaft sensors (index 0 = tip .. index 3 = handle end)
 * for live probe-card visualization ('submerged', 'exposed', 'ambient_eq', or 'missing').
 */
function classifyLatestShaftSensors(
  snapshots: Snapshot[],
  probeId: string,
  fitTimeMs: number,
  currentCoreC: number | null,
  currentAmbC: number | null,
  profile: FoodProfile,
): ShaftSensorStatus[] {
  const statuses = [0, 1, 2, 3].map((idx) => latestReadingStatus(snapshots, probeId, 'internal_shaft', idx))
  if (statuses.every((entry) => entry === null)) return []

  const inActiveGradient = currentCoreC !== null && currentAmbC !== null && currentAmbC - currentCoreC > 8
  let outerExposed = false

  return statuses.map((entry, idx) => {
    const freshValid = entry !== null
      && entry.quality === 'valid'
      && entry.value !== null
      && fitTimeMs - entry.ts <= PREDICTION_STALE_LIMIT_MS
    if (!freshValid || entry === null || entry.value === null) {
      return { index: idx, tempC: null, zone: 'missing' as const }
    }
    if (!inActiveGradient || currentCoreC === null || currentAmbC === null) {
      return { index: idx, tempC: entry.value, zone: 'ambient_eq' as const }
    }
    if (outerExposed) {
      return { index: idx, tempC: entry.value, zone: 'exposed' as const }
    }
    const ratio = (entry.value - currentCoreC) / (currentAmbC - currentCoreC)
    if (ratio > profile.maxSubmergedRatio) {
      outerExposed = true
      return { index: idx, tempC: entry.value, zone: 'exposed' as const }
    }
    return { index: idx, tempC: entry.value, zone: 'submerged' as const }
  })
}

/**
 * Detect when an unstarted probe (prediction_started_at === null) was placed into a hot cooker
 * by scanning back across the contiguous hot-ambient session to the entry jump timestamp.
 */
export function detectUnstartedHeatEntry(
  snapshots: Snapshot[],
  probeId: string,
  fitTimeMs: number,
  currentCoreC: number | null,
  targetTempC: number | null,
): number | null {
  if (currentCoreC === null) return null
  if (targetTempC !== null && currentCoreC >= targetTempC) return null

  const lookbackMinTs = fitTimeMs - 3 * 60 * 60_000
  const amb = extractChannelSeries(snapshots, probeId, 'ambient', lookbackMinTs)
  if (amb.length < 4) return null

  const latest = amb[amb.length - 1]
  if (fitTimeMs - latest.t > PREDICTION_STALE_LIMIT_MS) return null
  // Probe must currently sit inside a hot cooker meaningfully warmer than the food core.
  if (latest.v < 52 || latest.v < currentCoreC + 18) return null

  // Walk backward through the contiguous hot session (amb >= 42°C) to find where it entered heat.
  let entryIdx = amb.length - 1
  let sawPreHeatBaseline = false
  let maxInSession = latest.v
  let minInSession = latest.v

  for (let i = amb.length - 2; i >= 0; i--) {
    if (amb[i + 1].t - amb[i].t > 5 * 60_000) break
    if (amb[i].v > maxInSession) maxInSession = amb[i].v
    if (amb[i].v < minInSession) minInSession = amb[i].v
    if (amb[i].v < 42) {
      sawPreHeatBaseline = true
      // Walk back up to 90s further while ambient was still steeply launching (>= +4°C/min) from room temp.
      let launchIdx = i
      while (launchIdx > 0 && amb[i].t - amb[launchIdx - 1].t <= 90_000) {
        const dtMin = (amb[launchIdx].t - amb[launchIdx - 1].t) / 60_000
        if (dtMin > 0 && (amb[launchIdx].v - amb[launchIdx - 1].v) / dtMin >= 4.0) {
          launchIdx--
        } else {
          break
        }
      }
      return amb[launchIdx].t
    }
    entryIdx = i
  }

  // If history started mid-ramp (already >= 42°C, e.g. 10m window), require a clear >= 18°C upward climb
  // with steep initial rate (>= +4°C/min) so an idle empty grate sensor never triggers a false prompt.
  if (!sawPreHeatBaseline && maxInSession - minInSession >= 18) {
    const first = amb[entryIdx]
    const earlyEnd = amb.find((pt, idx) => idx > entryIdx && pt.t >= first.t + 60_000)
    if (earlyEnd) {
      const earlySlope = (earlyEnd.v - first.v) / ((earlyEnd.t - first.t) / 60_000)
      if (earlySlope >= 4.0) return first.t
    }
  }

  return null
}

/**
 * Detect single-probe placement issues during active in-cooker heating using the 4 CQ60 shaft sensors:
 * - 'past_center': Shaft 1 (tip, index 0) is sustainedly warmer than inner Shaft 2/3, meaning the tip
 *   passed the thermal center toward the far crust or hot pan.
 * - 'shallow_insertion': Multi-sensor shaft is present, but Shaft 2 (index 1, ~28mm from tip) is tracking
 *   near oven air (>58% toward ambient) with <=1 submerged shaft sensor.
 */
function detectPlacementWarning(
  snapshots: Snapshot[],
  probeId: string,
  startedAtMs: number,
  fitTimeMs: number,
  currentCoreC: number,
  coreRiseC: number,
  ambientSamples: SamplePoint[],
  profile: FoodProfile,
  knownThicknessMm: number | null = null,
  thicknessEstimate: ThicknessEstimate | null = null,
): ProbePlacementWarning | null {
  const elapsedMs = fitTimeMs - startedAtMs
  if (elapsedMs < 3 * 60_000 || coreRiseC < 3.0 || ambientSamples.length < 4) return null

  const latestAmb = ambientSamples[ambientSamples.length - 1]
  if (fitTimeMs - latestAmb.t > PREDICTION_STALE_LIMIT_MS) return null
  let maxAmb = ambientSamples[0].v
  for (const s of ambientSamples) {
    if (s.v > maxAmb) maxAmb = s.v
  }
  // Only evaluate during active heating inside a hot cooker (never during post-pull counter resting!).
  if (latestAmb.v <= currentCoreC + 18 || (maxAmb > currentCoreC + 30 && latestAmb.v < maxAmb - 20)) {
    return null
  }

  const winStart = Math.max(startedAtMs, fitTimeMs - 2 * 60_000)
  const coreRecent = extractChannelSeries(snapshots, probeId, 'food_core', winStart)
  if (coreRecent.length < 4 || theilSenSlopePerMin(coreRecent) < 0.15) return null

  const shaftSeries = [0, 1, 2, 3].map((idx) => (
    extractChannelSeries(snapshots, probeId, 'internal_shaft', winStart, idx)
  ))
  if (shaftSeries[0].length < 4 || shaftSeries[1].length < 4) return null

  const sampleTimes = shaftSeries[0].slice(-8).map((pt) => pt.t)
  const maxGap = BLE_STALE_GAP_MS * 3
  const tipExcesses: number[] = []
  const s1Ratios: number[] = []

  for (const t of sampleTimes) {
    const s0 = interpolateAt(shaftSeries[0], t, maxGap)
    const s1 = interpolateAt(shaftSeries[1], t, maxGap)
    const s2 = shaftSeries[2].length >= 3 ? interpolateAt(shaftSeries[2], t, maxGap) : null
    const amb = interpolateAt(ambientSamples, t, maxGap) ?? latestAmb.v
    if (s0 === null || s1 === null) continue

    const s2Submerged = s2 !== null && amb - currentCoreC > 10
      && (s2 - currentCoreC) / (amb - currentCoreC) <= profile.maxSubmergedRatio
    const coldestMid = s2Submerged && s2 !== null ? Math.min(s1, s2) : s1
    tipExcesses.push(s0 - coldestMid)

    if (amb - s0 > 20) {
      s1Ratios.push((s1 - s0) / (amb - s0))
    }
  }

  if (tipExcesses.length >= 4) {
    const medExcess = median(tipExcesses)
    const positiveCount = tipExcesses.filter((d) => d >= 1.0).length
    if (medExcess >= 1.5 && positiveCount >= Math.ceil(tipExcesses.length * 0.75)) {
      return {
        kind: 'past_center',
        severity: 'advisory',
        message: 'Tip past center — pull probe back slightly',
        detail: `Shaft 1 (tip) is ${celsiusToDisplay(medExcess, 'C')}°C warmer than mid-shaft during heating, indicating the tip passed the coldest center toward the far edge or pan.`,
      }
    }
  }

  const hasOuterShafts = shaftSeries[2].length >= 4 || shaftSeries[3].length >= 4
  if (hasOuterShafts && s1Ratios.length >= 4) {
    const medS1Ratio = median(s1Ratios)
    if (medS1Ratio > Math.max(0.62, profile.maxSubmergedRatio - 0.05)) {
      return {
        kind: 'shallow_insertion',
        severity: 'critical',
        message: 'Shallow insertion — push probe deeper',
        detail: 'Shaft 2 (~28 mm from tip) is tracking close to cooker ambient temperature, indicating most of the probe shaft is exposed.',
      }
    }
  }

  if (
    knownThicknessMm !== null
    && thicknessEstimate !== null
    && thicknessEstimate.confidence !== 'low'
    && coreRiseC >= 6.0
    && thicknessEstimate.thicknessMm < 0.58 * knownThicknessMm
    && knownThicknessMm - thicknessEstimate.thicknessMm >= 8.0
  ) {
    return {
      kind: 'off_center_vertical',
      severity: 'advisory',
      message: 'Heating faster than entered thickness — probe may sit off-center',
      detail: `Live heat diffusion matches ~${Math.round(thicknessEstimate.thicknessMm)} mm vs ${Math.round(knownThicknessMm)} mm entered; probe tip may sit closer to one surface than the center.`,
    }
  }

  return null
}
function estimateFoodThickness(
  snapshots: Snapshot[],
  probeId: string,
  allCoreSinceStart: SamplePoint[],
  startedAtMs: number,
  targetAmbientC: number | null,
  profile: FoodProfile,
): ThicknessEstimate | null {
  if (allCoreSinceStart.length < 6) return null

  const allAmbSinceStart = extractChannelSeries(
    snapshots,
    probeId,
    'ambient',
    startedAtMs - START_TOLERANCE_MS,
  )

  // Cap active heating window while probe is inside a hot cooker (ambient > core + 8°C and
  // not in a post-pull ambient plunge >25°C below peak cooker temp), so carryover coasting
  // or resting on a cool counter never overwrites the in-oven heating fit.
  let peakVal = allCoreSinceStart[0].v
  let peakIdx = 0
  let maxAmbSeen = allAmbSinceStart.length > 0 ? allAmbSinceStart[0].v : Number.NEGATIVE_INFINITY
  for (let i = 1; i < allCoreSinceStart.length; i++) {
    const sample = allCoreSinceStart[i]
    let stillInHeat = true
    if (allAmbSinceStart.length >= 4) {
      const ambAtSample = interpolateAt(allAmbSinceStart, sample.t, BLE_STALE_GAP_MS * 4)
      if (ambAtSample !== null) {
        if (ambAtSample > maxAmbSeen) maxAmbSeen = ambAtSample
        const plungedFromCooker = maxAmbSeen > sample.v + 25 && ambAtSample < maxAmbSeen - 12
        if (ambAtSample <= sample.v + 8 || plungedFromCooker) {
          const inEarlyPreheat = sample.t - startedAtMs < 3 * 60_000
            && targetAmbientC !== null
            && targetAmbientC > sample.v + 15
          if (!inEarlyPreheat && peakIdx >= 5) {
            stillInHeat = false
          }
        }
      }
    }
    if (!stillInHeat) continue
    if (sample.v >= peakVal - 0.15) {
      if (sample.v > peakVal) peakVal = sample.v
      peakIdx = i
    }
  }

  const activeCoreAll = allCoreSinceStart.slice(0, peakIdx + 1)
  if (activeCoreAll.length < 6) return null

  const peakEndTs = activeCoreAll[activeCoreAll.length - 1].t
  const fitMinTs = Math.max(startedAtMs - START_TOLERANCE_MS, peakEndTs - FIT_WINDOW_MS)
  const activeCore = activeCoreAll.filter((s) => s.t >= fitMinTs)
  if (activeCore.length < 6) return null

  const initSlice = activeCoreAll.slice(0, Math.min(8, activeCoreAll.length))
  const initMinCoreC = Math.min(...initSlice.map((s) => s.v))
  const riseC = peakVal - initMinCoreC
  if (riseC < Math.max(THICKNESS_MIN_RISE_C, profile.warmupMinCoreRiseC)) return null

  const gridStart = activeCore[0].t
  const gridEnd = activeCore[activeCore.length - 1].t
  const spanMs = gridEnd - gridStart
  if (spanMs < profile.minSpanMs) return null

  const heatingSnaps = snapshots.filter((snap) => Date.parse(snap.observed_at) <= peakEndTs + 2_000)
  const heatingAmbSamples = extractChannelSeries(heatingSnaps, probeId, 'ambient', fitMinTs)
    .filter((s) => s.t <= peakEndTs + 2_000)
  const heatingAmb = predictAmbient(heatingAmbSamples, peakEndTs, 15 * 60_000, {
    targetAmbientC,
    startedAtMs,
  })
  const recentInHeatAmb = heatingAmbSamples.slice(-Math.min(12, heatingAmbSamples.length)).map((s) => s.v)
  const observedAmbC = recentInHeatAmb.length > 0 ? median(recentInHeatAmb) : null
  const ambSteadyC = heatingAmb.steadyStateC !== null && observedAmbC !== null
    ? Math.max(heatingAmb.steadyStateC, observedAmbC)
    : (heatingAmb.steadyStateC ?? observedAmbC)
  if (ambSteadyC === null || ambSteadyC <= peakVal + 2) return null

  const minStepMs = profile.minSpanMs <= 90_000 ? 5_000 : 10_000
  const stepMs = clamp(Math.round(spanMs / 60), minStepMs, 30_000)
  const stepMin = stepMs / 60_000
  const maxGapMs = Math.max(BLE_STALE_GAP_MS * 2, stepMs * 4)

  const gridTimes: number[] = []
  for (let t = gridStart; t < gridEnd; t += stepMs) {
    gridTimes.push(t)
  }
  gridTimes.push(gridEnd)

  const coreGrid = gridTimes.map((t) => interpolateAt(activeCore, t, maxGapMs))
  const ambientGrid = heatingAmbSamples.length > 0
    ? gridTimes.map((t) => interpolateAt(heatingAmbSamples, t, maxGapMs) ?? ambSteadyC)
    : gridTimes.map(() => ambSteadyC)

  const { shellGrid, submergedIndices } = buildSubmergedShellSeries(
    heatingSnaps,
    probeId,
    fitMinTs,
    gridTimes,
    coreGrid,
    ambientGrid,
    maxGapMs,
    profile.maxSubmergedRatio,
  )

  const coreSmooth = smoothSeries(coreGrid)
  const shellSmooth = smoothSeries(shellGrid)
  const ambientSmooth = smoothSeries(ambientGrid)

  // Skip initial S-curve dead-time toe so thermal arrival lag doesn't bias observed diffusivity low.
  const coreToeC = initMinCoreC + Math.min(3.5, Math.max(0.6, 0.25 * riseC))
  const shellToeC = initMinCoreC + Math.min(2.0, 0.15 * riseC)
  const decayMs = Math.max(6 * 60_000, 0.35 * spanMs)
  const phaseFn = profile.phaseFactor
  const earlyModeBoost = 1 + 1.2 / (riseC + 2.5)
  const shapeParams = THICKNESS_SHAPE_PARAMS[profile.geometryShape]
  const filmMm = effectiveSurfaceFilmMm(shapeParams.filmMm, ambSteadyC)
  const alpha = profile.thermalDiffusivityMm2PerMin

  const confidenceFor = (basis: 'two_node' | 'one_node'): ThicknessConfidence => {
    if (basis === 'two_node' && riseC >= 12 && spanMs >= 2.5 * profile.minSpanMs) return 'high'
    if (riseC >= 5 && spanMs >= 1.5 * profile.minSpanMs) return 'medium'
    return 'low'
  }

  if (submergedIndices.length > 0) {
    let bNum = 0
    let bDen = 0
    let bPairs = 0
    for (let i = 1; i < gridTimes.length - 1; i++) {
      const cp = coreSmooth[i - 1]
      const cc = coreSmooth[i]
      const cn = coreSmooth[i + 1]
      const sc = shellSmooth[i]
      if (cp === null || cc === null || cn === null || sc === null) continue
      if (cc < coreToeC) continue
      const phase = phaseFn ? phaseFn(cc) : 1
      const grad = (sc - cc) * phase
      if (grad <= 0.3) continue
      const dTc = (cn - cp) / (2 * stepMin)
      const w = Math.exp(-(gridEnd - gridTimes[i]) / decayMs)
      bNum += w * grad * dTc
      bDen += w * grad * grad
      bPairs++
    }

    const validShell = shellSmooth.filter((v): v is number => v !== null)
    const latestShellC = validShell.length > 0 ? validShell[validShell.length - 1] : peakVal
    const teffC = Math.max(latestShellC + 2, wetSurfaceCeilingForProfile(ambSteadyC, profile))
    let ksNum = 0
    let ksDen = 0
    let ksPairs = 0
    for (let i = 1; i < gridTimes.length - 1; i++) {
      const sp = shellSmooth[i - 1]
      const sc = shellSmooth[i]
      const sn = shellSmooth[i + 1]
      const cc = coreSmooth[i]
      if (sp === null || sc === null || sn === null) continue
      if (cc !== null && cc < shellToeC) continue
      const gap = teffC - sc
      if (gap <= 0.5) continue
      const dTs = (sn - sp) / (2 * stepMin)
      const w = Math.exp(-(gridEnd - gridTimes[i]) / decayMs)
      ksNum += w * gap * dTs
      ksDen += w * gap * gap
      ksPairs++
    }

    if (bPairs >= 3 && ksPairs >= 3 && bDen > 1e-6 && ksDen > 1e-6) {
      const betaObs = (bNum / bDen) * earlyModeBoost
      const ksObs = ksNum / ksDen
      if (betaObs > 0.0005 && ksObs > 0.0005) {
        const lam2 = (betaObs * ksObs) / (betaObs + ksObs)
        const rawMm = shapeParams.g2 * Math.sqrt(alpha / lam2) - filmMm
        return {
          thicknessMm: Number(clamp(rawMm, THICKNESS_MIN_MM, THICKNESS_MAX_MM).toFixed(1)),
          confidence: confidenceFor('two_node'),
          submergedShaftCount: submergedIndices.length,
          basis: 'two_node',
        }
      }
    }
  }

  let k1Num = 0
  let k1Den = 0
  let k1Pairs = 0
  for (let i = 1; i < gridTimes.length - 1; i++) {
    const cp = coreSmooth[i - 1]
    const cc = coreSmooth[i]
    const cn = coreSmooth[i + 1]
    const ac = ambientSmooth[i]
    if (cp === null || cc === null || cn === null || ac === null) continue
    if (cc < coreToeC) continue
    const effAmb = Math.max(cc + 3, wetSurfaceCeilingForProfile(ac, profile))
    const phase = phaseFn ? phaseFn(cc) : 1
    const gap = (effAmb - cc) * phase
    if (gap <= 1.0) continue
    const dTc = (cn - cp) / (2 * stepMin)
    const w = Math.exp(-(gridEnd - gridTimes[i]) / decayMs)
    k1Num += w * gap * dTc
    k1Den += w * gap * gap
    k1Pairs++
  }

  if (k1Pairs >= 3 && k1Den > 1e-6) {
    const k1Obs = (k1Num / k1Den) * earlyModeBoost
    if (k1Obs > 0.0004) {
      const rawMm = shapeParams.g1 * Math.sqrt(alpha / k1Obs) - filmMm
      return {
        thicknessMm: Number(clamp(rawMm, THICKNESS_MIN_MM, THICKNESS_MAX_MM).toFixed(1)),
        confidence: confidenceFor('one_node'),
        submergedShaftCount: submergedIndices.length,
        basis: 'one_node',
      }
    }
  }

  return null
}

/**
 * Predict food-core trajectory to targetTempC and steady-state ambient trajectory for a single probe.
 * Uses the probe's FoodProfile priors and optional per-probe Cooker targetAmbientC with smooth sensor handoff.
 */
export function predictProbe(
  snapshots: Snapshot[],
  probe: {
    id: string
    name: string
    food_type?: string | null
    target_temp_c?: number | null
    target_ambient_c?: number | null
    known_thickness_mm?: number | null
    prediction_started_at?: string | null
    resting_started_at?: string | null
  },
  fitTimeMs: number,
  ambientHorizonMs = 30 * 60 * 1000,
): ProbePrediction {
  const profile = getFoodProfile(probe.food_type)
  const targetTempC = probe.target_temp_c != null && Number.isFinite(probe.target_temp_c)
    ? probe.target_temp_c
    : null
  const targetAmbientC = probe.target_ambient_c != null && Number.isFinite(probe.target_ambient_c)
    ? probe.target_ambient_c
    : null
  const knownThicknessMm = probe.known_thickness_mm != null
    && Number.isFinite(probe.known_thickness_mm)
    && probe.known_thickness_mm >= 5
    && probe.known_thickness_mm <= 300
    ? probe.known_thickness_mm
    : null
  const parsedStart = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN
  const startedAtMs = Number.isFinite(parsedStart) ? parsedStart : null
  const parsedResting = startedAtMs !== null && probe.resting_started_at
    ? Date.parse(probe.resting_started_at)
    : Number.NaN
  const restingStartedAtMs = Number.isFinite(parsedResting) ? parsedResting : null

  const ambientMinTs = startedAtMs !== null
    ? Math.max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - AMBIENT_WINDOW_MS)
    : fitTimeMs - AMBIENT_WINDOW_MS
  const ambientSamples = extractChannelSeries(snapshots, probe.id, 'ambient', ambientMinTs)
  const ambient = predictAmbient(ambientSamples, fitTimeMs, ambientHorizonMs, {
    targetAmbientC,
    startedAtMs,
  })

  const latestCore = latestReadingStatus(snapshots, probe.id, 'food_core')
  const coreValidAndFresh = latestCore !== null
    && latestCore.quality === 'valid'
    && latestCore.value !== null
    && fitTimeMs - latestCore.ts <= PREDICTION_STALE_LIMIT_MS
  const currentCoreC = coreValidAndFresh ? latestCore.value : null

  const shaftSensors = classifyLatestShaftSensors(
    snapshots,
    probe.id,
    fitTimeMs,
    currentCoreC,
    ambient.currentC,
    profile,
  )
  const liveSubmergedCount = shaftSensors.filter((s) => s.zone === 'submerged').length
  const exposureWarning = detectShaftExposure(
    shaftSensors,
    ambientSamples,
    currentCoreC,
    ambient.currentC,
    fitTimeMs,
    profile,
  )
  const detectedHeatStartMs = startedAtMs === null
    ? detectUnstartedHeatEntry(snapshots, probe.id, fitTimeMs, currentCoreC, targetTempC)
    : null

  const base: Omit<ProbePrediction, 'state'> = {
    probeId: probe.id,
    probeName: probe.name,
    foodType: profile.id,
    foodLabel: profile.label,
    model: 'none',
    targetTempC,
    targetAmbientC,
    knownThicknessMm,
    startedAtMs,
    restingStartedAtMs,
    targetReached: false,
    detectedHeatStartMs,
    currentCoreC,
    etaMs: null,
    remainingMs: null,
    elapsedMs: startedAtMs !== null ? Math.max(0, fitTimeMs - startedAtMs) : null,
    steadyAmbientC: ambient.steadyStateC,
    effectiveShellCeilingC: null,
    submergedShaftCount: liveSubmergedCount,
    shaftSensors,
    thicknessEstimate: null,
    placementWarning: null,
    exposureWarning,
    points: [],
    ambient,
  }

  if (startedAtMs === null) {
    return { ...base, state: targetTempC === null ? 'disabled' : 'not_started' }
  }
  if (currentCoreC === null) {
    return { ...base, state: targetTempC === null ? 'disabled' : 'unavailable' }
  }

  const allCoreSinceStart = extractChannelSeries(snapshots, probe.id, 'food_core', startedAtMs - START_TOLERANCE_MS)
  if (detectProbeRemoved(allCoreSinceStart, ambientSamples)) {
    return { ...base, state: targetTempC === null ? 'disabled' : 'removed' }
  }

  const initialSliceAll = allCoreSinceStart.slice(0, Math.min(8, allCoreSinceStart.length))
  const initialMinAllC = allCoreSinceStart.length > 0
    ? Math.min(...initialSliceAll.map((s) => s.v))
    : currentCoreC
  const totalCoreRiseC = currentCoreC - initialMinAllC

  const thicknessEstimate = estimateFoodThickness(
    snapshots,
    probe.id,
    allCoreSinceStart,
    startedAtMs,
    targetAmbientC,
    profile,
  )
  const placementWarning = detectPlacementWarning(
    snapshots,
    probe.id,
    startedAtMs,
    fitTimeMs,
    currentCoreC,
    totalCoreRiseC,
    ambientSamples,
    profile,
    knownThicknessMm,
    thicknessEstimate,
  )
  const baseWithThickness: Omit<ProbePrediction, 'state'> = {
    ...base,
    thicknessEstimate,
    placementWarning,
    submergedShaftCount: thicknessEstimate?.submergedShaftCount ?? liveSubmergedCount,
  }

  let peakCoreC = currentCoreC
  for (const sample of allCoreSinceStart) {
    if (sample.v > peakCoreC) peakCoreC = sample.v
  }
  const targetReached = targetTempC !== null && peakCoreC >= targetTempC
  const baseWithPeak: Omit<ProbePrediction, 'state'> = {
    ...baseWithThickness,
    targetReached,
  }

  if (restingStartedAtMs !== null) {
    return {
      ...baseWithPeak,
      state: 'resting',
      restingStartedAtMs,
      remainingMs: 0,
      etaMs: fitTimeMs,
    }
  }

  if (detectPulledForRest(ambientSamples, currentCoreC, targetTempC, fitTimeMs, totalCoreRiseC)) {
    return {
      ...baseWithPeak,
      state: 'resting',
      restingStartedAtMs: fitTimeMs,
      remainingMs: 0,
      etaMs: fitTimeMs,
    }
  }

  if (targetTempC === null) {
    return { ...baseWithPeak, state: 'disabled' }
  }

  if (currentCoreC >= targetTempC) {
    return {
      ...baseWithPeak,
      state: 'reached',
      targetReached: true,
      remainingMs: 0,
      etaMs: fitTimeMs,
    }
  }

  if (peakCoreC >= targetTempC) {
    return { ...baseWithPeak, state: 'resting', targetReached: true, remainingMs: 0, etaMs: fitTimeMs }
  }

  const fitMinTs = Math.max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - FIT_WINDOW_MS)
  const coreSamples = allCoreSinceStart.filter((s) => s.t >= fitMinTs)
  const coreSpanMs = coreSamples.length >= 2
    ? coreSamples[coreSamples.length - 1].t - coreSamples[0].t
    : 0
  if (coreSamples.length < 5 || coreSpanMs < profile.minSpanMs) {
    return { ...baseWithThickness, state: 'insufficient' }
  }

  if (ambient.steadyStateC !== null && targetTempC >= ambient.steadyStateC - UNREACHABLE_MARGIN_C) {
    return { ...baseWithThickness, state: 'unreachable' }
  }

  const initialSlice = allCoreSinceStart.slice(0, Math.min(8, allCoreSinceStart.length))
  const initialMinCoreC = Math.min(...initialSlice.map((s) => s.v))
  const coreRiseC = currentCoreC - initialMinCoreC
  const elapsedMs = Math.max(0, fitTimeMs - startedAtMs)
  // Super-chilled / partially frozen cores (<= 2.5°C / 36.5°F) require >= 2.5°C rise unless knownThicknessMm anchors priors.
  const requiredWarmupRiseC = initialMinCoreC <= 2.5 && knownThicknessMm === null
    ? Math.max(2.5, profile.warmupMinCoreRiseC)
    : profile.warmupMinCoreRiseC
  if (elapsedMs < profile.warmupMaxMs && coreRiseC < requiredWarmupRiseC) {
    return { ...baseWithThickness, state: 'warming_up' }
  }

  const gridStart = coreSamples[0].t
  const gridEnd = coreSamples[coreSamples.length - 1].t
  const minStepMs = profile.minSpanMs <= 90_000 ? 5_000 : 10_000
  const stepMs = clamp(Math.round((gridEnd - gridStart) / 60), minStepMs, 60_000)
  const stepMin = stepMs / 60_000
  const maxGapMs = Math.max(BLE_STALE_GAP_MS * 2, stepMs * 4)

  const gridTimes: number[] = []
  for (let t = gridStart; t < gridEnd; t += stepMs) {
    gridTimes.push(t)
  }
  gridTimes.push(gridEnd)

  const coreGrid = gridTimes.map((t) => interpolateAt(coreSamples, t, maxGapMs))
  // If ambient sensor is empty/stale but targetAmbientC is set, synthesize ambientGrid at targetAmbientC.
  const ambientGrid = ambientSamples.length > 0
    ? gridTimes.map((t) => interpolateAt(ambientSamples, t, maxGapMs) ?? ambient.steadyStateC)
    : gridTimes.map(() => ambient.steadyStateC)

  const { shellGrid, submergedIndices } = buildSubmergedShellSeries(
    snapshots, probe.id, fitMinTs, gridTimes, coreGrid, ambientGrid, maxGapMs, profile.maxSubmergedRatio,
  )

  const coreSmooth = smoothSeries(coreGrid)
  const shellSmooth = smoothSeries(shellGrid)
  const ambientSmooth = smoothSeries(ambientGrid)

  const recentCoreSlice = coreSamples.filter((s) => s.t >= gridEnd - Math.min(coreSpanMs, 12 * 60_000))
  const recentCoreSlope = theilSenSlopePerMin(recentCoreSlice.length >= 4 ? recentCoreSlice : coreSamples)

  const spanMs = Math.max(60_000, gridEnd - gridStart)
  const [minDecayMs, maxDecayMs] = profile.decayBoundsMs
  const decayMs = clamp(0.22 * spanMs, minDecayMs, maxDecayMs)

  let latestShellC: number | null = null
  for (let i = shellSmooth.length - 1; i >= 0; i--) {
    if (shellSmooth[i] !== null) {
      latestShellC = shellSmooth[i]
      break
    }
  }

  const knownPriors = knownThicknessMm !== null
    ? deriveKnownThicknessPriors(knownThicknessMm, ambient.steadyStateC, profile)
    : null

  // Primary model: coupled 2-node thermal diffusion with food-profile priors and wet-boundary ceiling.
  if (
    submergedIndices.length > 0
    && latestShellC !== null
    && ambient.state !== 'unavailable'
    && ambient.steadyStateC !== null
  ) {
    if (elapsedMs >= 30 * 60_000 && recentCoreSlope <= 0.015) {
      return { ...baseWithThickness, submergedShaftCount: submergedIndices.length, state: 'stalled' }
    }
    const twoNode = fitTwoNodeParams(
      gridTimes, coreSmooth, shellSmooth, ambientSmooth, ambient.steadyStateC,
      stepMin, decayMs, initialMinCoreC, coreRiseC, profile, knownPriors?.twoNode ?? null,
    )
    if (twoNode !== null) {
      const sim = integrateTwoNode(fitTimeMs, currentCoreC, latestShellC, targetTempC, twoNode, ambient, profile)
      if (sim.etaMs !== null && sim.remainingMs !== null) {
        return {
          ...baseWithThickness,
          state: 'estimated',
          model: 'two_node',
          effectiveShellCeilingC: twoNode.teffC,
          submergedShaftCount: submergedIndices.length,
          etaMs: sim.etaMs,
          remainingMs: sim.remainingMs,
          points: sim.points,
        }
      }
      return {
        ...baseWithThickness,
        state: 'beyond_horizon',
        model: 'two_node',
        effectiveShellCeilingC: twoNode.teffC,
        submergedShaftCount: submergedIndices.length,
        points: sim.points,
      }
    }
  }

  // Fallback 1: 1-node Newton/Fourier exponential model using ambient prediction.
  if (recentCoreSlope <= 0.02) {
    return { ...baseWithThickness, submergedShaftCount: submergedIndices.length, state: 'stalled' }
  }

  if (ambient.state !== 'unavailable') {
    const k = fitOneNodeK(
      gridTimes, coreSmooth, ambientSmooth, stepMin, decayMs, targetTempC, profile,
      knownPriors?.oneNode ?? null,
    )
    if (k !== null) {
      const sim = integrateOneNode(fitTimeMs, currentCoreC, targetTempC, k, ambient, profile)
      if (sim.etaMs !== null && sim.remainingMs !== null) {
        return {
          ...baseWithThickness,
          state: 'estimated',
          model: 'one_node',
          submergedShaftCount: submergedIndices.length,
          etaMs: sim.etaMs,
          remainingMs: sim.remainingMs,
          points: sim.points,
        }
      }
      return {
        ...baseWithThickness,
        state: 'beyond_horizon',
        model: 'one_node',
        submergedShaftCount: submergedIndices.length,
        points: sim.points,
      }
    }
  }

  // Fallback 2: Robust linear extrapolation when ambient sensor & target ambient are absent.
  const remainingMin = (targetTempC - currentCoreC) / recentCoreSlope
  if (!Number.isFinite(remainingMin) || remainingMin <= 0) {
    return { ...baseWithThickness, state: 'stalled' }
  }
  const remainingMs = Math.round(remainingMin * 60_000)
  if (remainingMs > PREDICTION_MAX_HORIZON_MS) {
    const endTemp = currentCoreC + recentCoreSlope * (PREDICTION_MAX_HORIZON_MS / 60_000)
    return {
      ...baseWithThickness,
      state: 'beyond_horizon',
      model: 'linear',
      points: [
        [fitTimeMs, Number(currentCoreC.toFixed(2))],
        [fitTimeMs + PREDICTION_MAX_HORIZON_MS, Number(endTemp.toFixed(2))],
      ],
    }
  }
  const etaMs = fitTimeMs + remainingMs
  return {
    ...baseWithThickness,
    state: 'estimated',
    model: 'linear',
    etaMs,
    remainingMs,
    points: sampleCurveTimestamps(fitTimeMs, remainingMs).map((t) => {
      const frac = remainingMs > 0 ? (t - fitTimeMs) / remainingMs : 1
      return [t, Number((currentCoreC + (targetTempC - currentCoreC) * frac).toFixed(2))]
    }),
  }
}

export function computePredictionWindow(
  predictions: ProbePrediction[],
  fitTimeMs: number,
): PredictionWindow {
  const etas = predictions
    .filter((p) => p.state === 'estimated' && p.etaMs !== null)
    .map((p) => p.etaMs as number)
  const starts = predictions
    .filter((p) => p.state !== 'disabled' && p.state !== 'removed' && p.startedAtMs !== null)
    .map((p) => p.startedAtMs as number)

  let futureSpanMs = 15 * 60_000
  if (etas.length > 0) {
    const furthestEta = Math.max(...etas)
    const rawFuture = Math.max(0, furthestEta - fitTimeMs)
    const padded = Math.max(rawFuture * 1.1, rawFuture + 2 * 60_000)
    futureSpanMs = clamp(padded, 5 * 60_000, PREDICTION_MAX_HORIZON_MS)
  } else if (predictions.some((p) => p.state === 'beyond_horizon')) {
    futureSpanMs = PREDICTION_MAX_HORIZON_MS
  }

  let pastSpanMs = clamp(futureSpanMs / 3, 10 * 60_000, 4 * 60 * 60_000)
  if (starts.length > 0) {
    const earliestStart = Math.min(...starts)
    const cookElapsed = Math.max(0, fitTimeMs - earliestStart)
    if (cookElapsed < pastSpanMs) {
      pastSpanMs = Math.max(Math.min(10 * 60_000, pastSpanMs), cookElapsed + 2 * 60_000)
    }
  }

  return {
    startMs: Math.round(fitTimeMs - pastSpanMs),
    endMs: Math.round(fitTimeMs + futureSpanMs),
    fitTimeMs,
  }
}

export function formatRemainingDuration(ms: number): string {
  const totalSeconds = Math.max(0, Math.round(ms / 1000))
  if (totalSeconds < 60) return '<1m'
  const totalMinutes = Math.round(totalSeconds / 60)
  if (totalMinutes < 60) return `${totalMinutes}m`
  const hours = Math.floor(totalMinutes / 60)
  const minutes = totalMinutes % 60
  return minutes === 0 ? `${hours}h` : `${hours}h ${minutes}m`
}

export function formatPredictionSummary(
  result: ProbePrediction,
  unit: Unit,
  formatClock: (ms: number) => string = (ms) => new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }),
): string {
  const minSpan = getFoodProfile(result.foodType).minSpanMs
  switch (result.state) {
    case 'disabled':
      return 'N/A'
    case 'not_started':
      return 'Click "On heat" to start'
    case 'unavailable':
      return 'Core reading unavailable'
    case 'warming_up':
      return 'Warming up (heat wave arriving)…'
    case 'reached':
      return 'Target reached'
    case 'resting':
      return result.targetReached ? 'Target reached · Resting' : 'Off heat · Resting'
    case 'removed':
      return 'Probe removed'
    case 'insufficient': {
      const remainingSec = Math.max(0, Math.ceil((minSpan - (result.elapsedMs ?? 0)) / 1000))
      return remainingSec > 0 ? `Gathering data (~${remainingSec}s)` : 'Gathering data…'
    }
    case 'unreachable': {
      const amb = result.steadyAmbientC != null
        ? `${(unit === 'F' ? result.steadyAmbientC * 9 / 5 + 32 : result.steadyAmbientC).toFixed(0)}°${unit}`
        : 'ambient'
      return `Unreachable (steady ambient ~${amb})`
    }
    case 'stalled':
      return 'Stalled / flat trend'
    case 'beyond_horizon':
      return '>12h remaining'
    case 'estimated': {
      const dur = formatRemainingDuration(result.remainingMs ?? 0)
      const prefix = dur.startsWith('<') ? '' : '~'
      const eta = result.etaMs != null ? formatClock(result.etaMs) : ''
      return eta ? `${prefix}${dur} (${eta})` : `${prefix}${dur}`
    }
  }
}

export function buildAmbientProjectionPoints(
  ambient: AmbientPrediction,
  fitTimeMs: number,
  endMs: number,
  unit: Unit,
): [number, number][] {
  if (ambient.state === 'unavailable') return []
  const horizonMs = Math.max(60_000, endMs - fitTimeMs)
  return sampleCurveTimestamps(fitTimeMs, horizonMs).flatMap((t) => {
    const valC = ambient.evaluate(t - fitTimeMs)
    if (valC === null || !Number.isFinite(valC)) return []
    return [[t, celsiusToDisplay(valC, unit)]]
  })
}

export function formatThicknessEstimate(estimate: ThicknessEstimate, unit: Unit): string {
  const mm = Math.round(estimate.thicknessMm)
  const inches = (estimate.thicknessMm / 25.4).toFixed(1)
  return unit === 'F' ? `~${inches}" (${mm} mm)` : `~${mm} mm (${inches}")`
}

export function mmToDisplayThickness(mm: number, unit: Unit): number {
  return unit === 'F' ? Number((mm / 25.4).toFixed(2)) : Number(mm.toFixed(1))
}

export function displayThicknessToMm(value: number, unit: Unit): number {
  return Number((unit === 'F' ? value * 25.4 : value).toFixed(2))
}

export function celsiusToDisplay(c: number, unit: Unit): number {
  return Number((unit === 'F' ? c * 9 / 5 + 32 : c).toFixed(1))
}

export function displayToCelsius(value: number, unit: Unit): number {
  return Number((unit === 'F' ? (value - 32) * 5 / 9 : value).toFixed(2))
}
