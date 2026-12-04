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

export type SamplePoint = { t: number; v: number }

export type AmbientPrediction = {
  state: 'steady' | 'ramping' | 'unavailable'
  currentC: number | null
  steadyStateC: number | null
  tauMs: number
  points: [number, number][]
  evaluate: (dtMs: number) => number | null
}

export type ProbePredictionStatus =
  | 'disabled'
  | 'not_started'
  | 'unavailable'
  | 'reached'
  | 'insufficient'
  | 'unreachable'
  | 'stalled'
  | 'beyond_horizon'
  | 'estimated'

export type ProbePredictionModel = 'two_node' | 'one_node' | 'linear' | 'none'

export type ProbePrediction = {
  probeId: string
  probeName: string
  state: ProbePredictionStatus
  model: ProbePredictionModel
  targetTempC: number | null
  startedAtMs: number | null
  currentCoreC: number | null
  etaMs: number | null
  remainingMs: number | null
  elapsedMs: number | null
  steadyAmbientC: number | null
  submergedShaftCount: number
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
  sensorType: 'food_core' | 'ambient',
): { quality: Reading['quality']; ts: number; value: number | null } | null {
  for (let i = snapshots.length - 1; i >= 0; i--) {
    const snapshot = snapshots[i]
    const snapTs = Date.parse(snapshot.observed_at)
    const reading = snapshot.readings.find(
      (entry) => entry.probe_id === probeId && entry.sensor_type === sensorType,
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
 * Estimate steady-state ambient temperature and project ambient relaxation T_amb(t).
 * Uses exponentially-weighted steady-state averaging for holding/oscillating chambers,
 * and bounded 1st-order exponential relaxation fitting for preheating/ramping chambers.
 */
export function predictAmbient(
  ambientSamples: SamplePoint[],
  fitTimeMs: number,
  horizonMs = 30 * 60 * 1000,
): AmbientPrediction {
  const unavailable: AmbientPrediction = {
    state: 'unavailable',
    currentC: null,
    steadyStateC: null,
    tauMs: 5 * 60_000,
    points: [],
    evaluate: () => null,
  }
  if (ambientSamples.length === 0) return unavailable

  const recentCutoff = fitTimeMs - AMBIENT_WINDOW_MS
  const recent = ambientSamples.filter((s) => s.t >= recentCutoff && s.t <= fitTimeMs + 5_000)
  const series = recent.length > 0 ? recent : [ambientSamples[ambientSamples.length - 1]]
  const latest = series[series.length - 1]
  if (fitTimeMs - latest.t > Math.max(PREDICTION_STALE_LIMIT_MS, 2 * BLE_STALE_GAP_MS)) {
    return unavailable
  }

  const currentC = latest.v
  const spanMs = series[series.length - 1].t - series[0].t

  if (series.length < 4 || spanMs < 45_000) {
    const evaluate = () => currentC
    const points: [number, number][] = sampleCurveTimestamps(fitTimeMs, horizonMs).map((t) => [
      t,
      Number(currentC.toFixed(2)),
    ])
    return {
      state: 'steady',
      currentC,
      steadyStateC: currentC,
      tauMs: 5 * 60_000,
      points,
      evaluate,
    }
  }

  // Evaluate recent drift over the last 15 minutes (or full available span).
  const trendStart = latest.t - Math.min(spanMs, 15 * 60_000)
  const trendSlice = series.filter((s) => s.t >= trendStart)
  const slopePerMin = theilSenSlopePerMin(trendSlice.length >= 3 ? trendSlice : series)

  // Check if chamber is holding / oscillating around a steady setpoint.
  const isRamping = Math.abs(slopePerMin) >= 0.35

  let state: 'steady' | 'ramping' = 'steady'
  let steadyStateC = currentC
  let tauMs = 6 * 60_000

  if (!isRamping) {
    // Exponentially weighted average over recent window (10-min half-life) smooths thermostat cycles.
    const halfLifeMs = 10 * 60_000
    let wSum = 0
    let vSum = 0
    for (const pt of series) {
      const w = Math.exp(-(latest.t - pt.t) * Math.LN2 / halfLifeMs)
      wSum += w
      vSum += w * pt.v
    }
    steadyStateC = wSum > 0 ? vSum / wSum : currentC
    tauMs = 5 * 60_000
    state = 'steady'
  } else {
    state = 'ramping'
    // Fit T(t) = a + b * exp(-(t - t0)/tau) via 1D grid over tau (exact linear WLS for a, b).
    const t0 = trendSlice[0].t
    const n = trendSlice.length
    const rising = slopePerMin > 0
    const minBound = rising ? currentC + 0.5 : Math.max(15, currentC - 120)
    const maxBound = rising ? Math.min(320, currentC + 120) : currentC - 0.5

    let bestSse = Number.POSITIVE_INFINITY
    let bestTss: number | null = null
    let bestTauMin = 10

    const tauCandidates = [2, 3, 4, 6, 8, 12, 16, 22, 30, 45, 60]
    for (const tauMin of tauCandidates) {
      let s00 = 0
      let s01 = 0
      let s11 = 0
      let r0 = 0
      let r1 = 0
      for (let i = 0; i < n; i++) {
        const dtMin = (trendSlice[i].t - t0) / 60_000
        const e = Math.exp(-dtMin / tauMin)
        const w = 0.5 + 0.5 * (i / Math.max(1, n - 1))
        s00 += w
        s01 += w * e
        s11 += w * e * e
        r0 += w * trendSlice[i].v
        r1 += w * e * trendSlice[i].v
      }
      const det = s00 * s11 - s01 * s01
      if (Math.abs(det) < 1e-9) continue
      const a = (r0 * s11 - r1 * s01) / det
      const b = (s00 * r1 - s01 * r0) / det
      // Concave approach requires b < 0 when rising, b > 0 when falling.
      if (rising && b >= -0.2) continue
      if (!rising && b <= 0.2) continue
      if (a < minBound || a > maxBound) continue

      let sse = 0
      for (let i = 0; i < n; i++) {
        const dtMin = (trendSlice[i].t - t0) / 60_000
        const pred = a + b * Math.exp(-dtMin / tauMin)
        const err = trendSlice[i].v - pred
        sse += err * err
      }
      if (sse < bestSse) {
        bestSse = sse
        bestTss = a
        bestTauMin = tauMin
      }
    }

    if (bestTss !== null) {
      steadyStateC = bestTss
      tauMs = bestTauMin * 60_000
    } else {
      // Linear / early ramp without detectable curvature yet: use conservative damped asymptote.
      const dampedMin = 8
      steadyStateC = clamp(currentC + slopePerMin * dampedMin, 15, 300)
      tauMs = dampedMin * 60_000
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
    tauMs,
    points,
    evaluate,
  }
}

/**
 * Identify shaft sensors submerged in food (using CQ60 ordering: index 0 = tip, index 3 = closest to ambient)
 * and synthesize an outer-food shell series T_s(t).
 */
function buildSubmergedShellSeries(
  snapshots: Snapshot[],
  probeId: string,
  minTs: number,
  gridTimes: number[],
  coreGrid: (number | null)[],
  ambientGrid: (number | null)[],
  maxGapMs: number,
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

  // Classify each shaft sensor from tip (0) outward toward handle (3) using recent valid points.
  const recentStart = Math.max(0, gridTimes.length - Math.max(6, Math.floor(gridTimes.length * 0.4)))
  const submerged: { index: number; values: (number | null)[]; meanDelta: number }[] = []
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

    // Exposed to chamber air if sitting near ambient (> 78% of core-to-ambient gap).
    if (medRatio > 0.78) {
      exposedOuter = true
      break
    }
    // Needs positive thermal gradient above food core to drive inward conduction.
    if (medDelta >= 0.4) {
      submerged.push({ index: sensor.index, values: sensor.values, meanDelta: medDelta })
    }
  }

  if (submerged.length === 0) {
    return { shellGrid: gridTimes.map(() => null), submergedIndices: [] }
  }

  // Weight outermost submerged sensors highest (index + 1) to maximize shell gradient SNR.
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
  alphaExt: number // min^-1: ambient -> outer food shell
  alphaInt: number // min^-1: outer shell -> core coupling loss
  betaInt: number  // min^-1: outer shell -> core conduction rate
}

function fitTwoNodeParams(
  gridTimes: number[],
  coreSmooth: (number | null)[],
  shellSmooth: (number | null)[],
  ambientSmooth: (number | null)[],
  stepMin: number,
  elapsedMs: number,
): TwoNodeParams | null {
  const n = gridTimes.length
  if (n < 5) return null
  const endTs = gridTimes[n - 1]
  const spanMs = Math.max(60_000, endTs - gridTimes[0])
  const decayMs = Math.max(5 * 60_000, 0.4 * spanMs)

  // Step 1: Fit betaInt from dTc/dt = betaInt * (Ts - Tc)
  let betaNum = 0
  let betaDen = 0
  let betaPairs = 0

  // Step 2: Fit (alphaExt, alphaInt) from dTs/dt = alphaExt*(Ta - Ts) - alphaInt*(Ts - Tc)
  let s11 = 0
  let s12 = 0
  let s22 = 0
  let r1 = 0
  let r2 = 0
  let shellPairs = 0
  let weightedShellRate = 0
  let weightedShellWeight = 0

  for (let i = 1; i < n - 1; i++) {
    const cPrev = coreSmooth[i - 1]
    const cCurr = coreSmooth[i]
    const cNext = coreSmooth[i + 1]
    const sPrev = shellSmooth[i - 1]
    const sCurr = shellSmooth[i]
    const sNext = shellSmooth[i + 1]
    const aCurr = ambientSmooth[i]
    if (cCurr === null || sCurr === null) continue

    const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
    const grad = sCurr - cCurr

    if (cPrev !== null && cNext !== null && grad > 0.3) {
      const dTc = (cNext - cPrev) / (2 * stepMin)
      betaNum += w * grad * dTc
      betaDen += w * grad * grad
      betaPairs++
    }

    if (sPrev !== null && sNext !== null && aCurr !== null) {
      const dTs = (sNext - sPrev) / (2 * stepMin)
      const x1 = aCurr - sCurr
      const x2 = -grad // coefficient for alphaInt is -(Ts - Tc)
      if (x1 > 1.0) {
        s11 += w * x1 * x1
        s12 += w * x1 * x2
        s22 += w * x2 * x2
        r1 += w * x1 * dTs
        r2 += w * x2 * dTs
        shellPairs++
        weightedShellRate += w * dTs
        weightedShellWeight += w
      }
    }
  }

  if (betaPairs < 3 || shellPairs < 3 || betaDen <= 1e-6 || s11 <= 1e-6) return null

  let betaInt = betaNum / betaDen
  const meanShellRate = weightedShellWeight > 0 ? weightedShellRate / weightedShellWeight : 0

  // Early cold-start thermal lag: if outer shell is warming briskly during first 30m while core lags,
  // provide a gentle conservative diffusivity floor so we project the incoming heat wave.
  if (betaInt <= 0.0005 && elapsedMs < 30 * 60_000 && meanShellRate > 0.08) {
    betaInt = 0.004
  }
  if (!Number.isFinite(betaInt) || betaInt <= 0.0003) return null
  betaInt = clamp(betaInt, 0.0005, 0.25)

  // Ridge-regularized 2x2 solve for [alphaExt, alphaInt] with non-negativity projection.
  const ridge = 1e-3 * (s11 + s22)
  const a11 = s11 + ridge
  const a22 = s22 + ridge
  const det = a11 * a22 - s12 * s12
  let alphaExt = Number.NaN
  let alphaInt = 0

  if (Math.abs(det) > 1e-12) {
    alphaExt = (r1 * a22 - r2 * s12) / det
    alphaInt = (a11 * r2 - s12 * r1) / det
  }

  // Project onto feasible region alphaExt > 0, alphaInt >= 0.
  if (!Number.isFinite(alphaInt) || alphaInt < 0) {
    alphaInt = 0
    alphaExt = r1 / s11
  }
  if (!Number.isFinite(alphaExt) || alphaExt <= 0.0002) {
    // Re-try with alphaInt bounded to physical ratio (<= 1.5 * betaInt)
    const fallbackAlphaInt = Math.min(betaInt * 0.5, 0.05)
    let num = 0
    let den = 0
    for (let i = 1; i < n - 1; i++) {
      const sPrev = shellSmooth[i - 1]
      const sCurr = shellSmooth[i]
      const sNext = shellSmooth[i + 1]
      const cCurr = coreSmooth[i]
      const aCurr = ambientSmooth[i]
      if (sPrev === null || sCurr === null || sNext === null || cCurr === null || aCurr === null) continue
      const x1 = aCurr - sCurr
      if (x1 <= 1.0) continue
      const dTs = (sNext - sPrev) / (2 * stepMin)
      const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
      num += w * x1 * (dTs + fallbackAlphaInt * (sCurr - cCurr))
      den += w * x1 * x1
    }
    alphaInt = fallbackAlphaInt
    alphaExt = den > 1e-6 ? num / den : 0
  }

  if (!Number.isFinite(alphaExt) || alphaExt <= 0.0002) return null
  alphaExt = clamp(alphaExt, 0.0004, 0.3)
  alphaInt = clamp(alphaInt, 0, 0.25)

  return { alphaExt, alphaInt, betaInt }
}

function fitOneNodeK(
  gridTimes: number[],
  coreSmooth: (number | null)[],
  ambientSmooth: (number | null)[],
  stepMin: number,
): number | null {
  const n = gridTimes.length
  if (n < 5) return null
  const endTs = gridTimes[n - 1]
  const spanMs = Math.max(60_000, endTs - gridTimes[0])
  const decayMs = Math.max(5 * 60_000, 0.4 * spanMs)

  let num = 0
  let den = 0
  let pairs = 0
  for (let i = 1; i < n - 1; i++) {
    const cPrev = coreSmooth[i - 1]
    const cCurr = coreSmooth[i]
    const cNext = coreSmooth[i + 1]
    const aCurr = ambientSmooth[i]
    if (cPrev === null || cCurr === null || cNext === null || aCurr === null) continue
    const gap = aCurr - cCurr
    if (gap <= 1.0) continue
    const dTc = (cNext - cPrev) / (2 * stepMin)
    const w = Math.exp(-(endTs - gridTimes[i]) / decayMs)
    num += w * gap * dTc
    den += w * gap * gap
    pairs++
  }
  if (pairs < 3 || den <= 1e-6) return null
  const k = num / den
  if (!Number.isFinite(k) || k <= 0.0002) return null
  return clamp(k, 0.0003, 0.2)
}

function integrateTwoNode(
  fitTimeMs: number,
  core0: number,
  shell0: number,
  targetTempC: number,
  params: TwoNodeParams,
  ambient: AmbientPrediction,
): { etaMs: number | null; remainingMs: number | null; points: [number, number][] } {
  const dtMin = 0.5 // 30-second RK2 integration steps
  const maxSteps = Math.ceil(PREDICTION_MAX_HORIZON_MS / 60_000 / dtMin)
  const rawTrace: [number, number][] = [[fitTimeMs, core0]]

  let tc = core0
  let ts = Math.max(shell0, core0)
  let etaMs: number | null = null
  let remainingMs: number | null = null

  const ambAt = (min: number) => ambient.evaluate(min * 60_000) ?? (ambient.steadyStateC ?? ts)

  for (let step = 1; step <= maxSteps; step++) {
    const tMin = (step - 1) * dtMin
    const ta1 = ambAt(tMin)
    const k1c = params.betaInt * (ts - tc)
    const k1s = params.alphaExt * (ta1 - ts) - params.alphaInt * (ts - tc)

    const tcMid = tc + 0.5 * dtMin * k1c
    const tsMid = ts + 0.5 * dtMin * k1s
    const taMid = ambAt(tMin + 0.5 * dtMin)
    const k2c = params.betaInt * (tsMid - tcMid)
    const k2s = params.alphaExt * (taMid - tsMid) - params.alphaInt * (tsMid - tcMid)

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
): { etaMs: number | null; remainingMs: number | null; points: [number, number][] } {
  const dtMin = 0.5
  const maxSteps = Math.ceil(PREDICTION_MAX_HORIZON_MS / 60_000 / dtMin)
  const rawTrace: [number, number][] = [[fitTimeMs, core0]]

  let tc = core0
  let etaMs: number | null = null
  let remainingMs: number | null = null
  const ambAt = (min: number) => ambient.evaluate(min * 60_000) ?? (ambient.steadyStateC ?? tc)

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

/**
 * Predict food-core trajectory to targetTempC and steady-state ambient trajectory for a single probe.
 * Strictly ignores telemetry before startedAtMs so pre-cook room-temperature samples never pollute the fit.
 */
export function predictProbe(
  snapshots: Snapshot[],
  probe: { id: string; name: string; target_temp_c?: number | null; prediction_started_at?: string | null },
  fitTimeMs: number,
  ambientHorizonMs = 30 * 60 * 1000,
): ProbePrediction {
  const targetTempC = probe.target_temp_c != null && Number.isFinite(probe.target_temp_c)
    ? probe.target_temp_c
    : null
  const parsedStart = probe.prediction_started_at ? Date.parse(probe.prediction_started_at) : Number.NaN
  const startedAtMs = Number.isFinite(parsedStart) ? parsedStart : null

  // For ambient projection, respect startedAtMs if set; otherwise use recent 45 min for steady-state estimate.
  const ambientMinTs = startedAtMs !== null
    ? Math.max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - AMBIENT_WINDOW_MS)
    : fitTimeMs - AMBIENT_WINDOW_MS
  const ambientSamples = extractChannelSeries(snapshots, probe.id, 'ambient', ambientMinTs)
  const ambient = predictAmbient(ambientSamples, fitTimeMs, ambientHorizonMs)

  const latestCore = latestReadingStatus(snapshots, probe.id, 'food_core')
  const coreValidAndFresh = latestCore !== null
    && latestCore.quality === 'valid'
    && latestCore.value !== null
    && fitTimeMs - latestCore.ts <= PREDICTION_STALE_LIMIT_MS
  const currentCoreC = coreValidAndFresh ? latestCore.value : null

  const base: Omit<ProbePrediction, 'state'> = {
    probeId: probe.id,
    probeName: probe.name,
    model: 'none',
    targetTempC,
    startedAtMs,
    currentCoreC,
    etaMs: null,
    remainingMs: null,
    elapsedMs: startedAtMs !== null ? Math.max(0, fitTimeMs - startedAtMs) : null,
    steadyAmbientC: ambient.steadyStateC,
    submergedShaftCount: 0,
    points: [],
    ambient,
  }

  if (targetTempC === null) {
    return { ...base, state: 'disabled' }
  }
  if (startedAtMs === null) {
    return { ...base, state: 'not_started' }
  }
  if (currentCoreC === null) {
    return { ...base, state: 'unavailable' }
  }
  if (currentCoreC >= targetTempC) {
    return { ...base, state: 'reached', remainingMs: 0, etaMs: fitTimeMs }
  }

  const fitMinTs = Math.max(startedAtMs - START_TOLERANCE_MS, fitTimeMs - FIT_WINDOW_MS)
  const coreSamples = extractChannelSeries(snapshots, probe.id, 'food_core', fitMinTs)
  const coreSpanMs = coreSamples.length >= 2
    ? coreSamples[coreSamples.length - 1].t - coreSamples[0].t
    : 0
  if (coreSamples.length < 6 || coreSpanMs < PREDICTION_MIN_SPAN_MS) {
    return { ...base, state: 'insufficient' }
  }

  if (ambient.steadyStateC !== null && targetTempC >= ambient.steadyStateC - UNREACHABLE_MARGIN_C) {
    return { ...base, state: 'unreachable' }
  }

  // Build uniform resampling grid over the post-start fitting span.
  const gridStart = coreSamples[0].t
  const gridEnd = coreSamples[coreSamples.length - 1].t
  const stepMs = clamp(Math.round((gridEnd - gridStart) / 60), 10_000, 60_000)
  const stepMin = stepMs / 60_000
  const maxGapMs = Math.max(BLE_STALE_GAP_MS * 2, stepMs * 4)

  const gridTimes: number[] = []
  for (let t = gridStart; t < gridEnd; t += stepMs) {
    gridTimes.push(t)
  }
  gridTimes.push(gridEnd)

  const coreGrid = gridTimes.map((t) => interpolateAt(coreSamples, t, maxGapMs))
  const ambientGrid = gridTimes.map((t) => interpolateAt(ambientSamples, t, maxGapMs))
  const { shellGrid, submergedIndices } = buildSubmergedShellSeries(
    snapshots, probe.id, fitMinTs, gridTimes, coreGrid, ambientGrid, maxGapMs,
  )

  const coreSmooth = smoothSeries(coreGrid)
  const shellSmooth = smoothSeries(shellGrid)
  const ambientSmooth = smoothSeries(ambientGrid)

  // Check recent trend for flat/cooling stall (while allowing early cold-start thermal lag if shaft is warming).
  const recentCoreSlice = coreSamples.filter((s) => s.t >= gridEnd - Math.min(coreSpanMs, 12 * 60_000))
  const recentCoreSlope = theilSenSlopePerMin(recentCoreSlice.length >= 4 ? recentCoreSlice : coreSamples)
  const elapsedMs = Math.max(0, fitTimeMs - startedAtMs)

  let latestShellC: number | null = null
  for (let i = shellSmooth.length - 1; i >= 0; i--) {
    if (shellSmooth[i] !== null) {
      latestShellC = shellSmooth[i]
      break
    }
  }

  // Try coupled 2-node thermal diffusion model first when submerged shaft sensors + ambient exist.
  if (submergedIndices.length > 0 && latestShellC !== null && ambient.state !== 'unavailable') {
    const twoNode = fitTwoNodeParams(gridTimes, coreSmooth, shellSmooth, ambientSmooth, stepMin, elapsedMs)
    if (twoNode !== null) {
      // Guard against true mid-cook evaporative stall (>30m in and core genuinely flat/falling).
      if (elapsedMs >= 30 * 60_000 && recentCoreSlope <= 0.015) {
        return { ...base, submergedShaftCount: submergedIndices.length, state: 'stalled' }
      }
      const sim = integrateTwoNode(fitTimeMs, currentCoreC, latestShellC, targetTempC, twoNode, ambient)
      if (sim.etaMs !== null && sim.remainingMs !== null) {
        return {
          ...base,
          state: 'estimated',
          model: 'two_node',
          submergedShaftCount: submergedIndices.length,
          etaMs: sim.etaMs,
          remainingMs: sim.remainingMs,
          points: sim.points,
        }
      }
      return {
        ...base,
        state: 'beyond_horizon',
        model: 'two_node',
        submergedShaftCount: submergedIndices.length,
        points: sim.points,
      }
    }
  }

  // Fallback 1: 1-node Newton/Fourier exponential model using ambient prediction.
  if (recentCoreSlope <= 0.02) {
    return { ...base, submergedShaftCount: submergedIndices.length, state: 'stalled' }
  }

  if (ambient.state !== 'unavailable') {
    const k = fitOneNodeK(gridTimes, coreSmooth, ambientSmooth, stepMin)
    if (k !== null) {
      const sim = integrateOneNode(fitTimeMs, currentCoreC, targetTempC, k, ambient)
      if (sim.etaMs !== null && sim.remainingMs !== null) {
        return {
          ...base,
          state: 'estimated',
          model: 'one_node',
          submergedShaftCount: submergedIndices.length,
          etaMs: sim.etaMs,
          remainingMs: sim.remainingMs,
          points: sim.points,
        }
      }
      return {
        ...base,
        state: 'beyond_horizon',
        model: 'one_node',
        submergedShaftCount: submergedIndices.length,
        points: sim.points,
      }
    }
  }

  // Fallback 2: Robust linear extrapolation when ambient sensor is absent/stale.
  const remainingMin = (targetTempC - currentCoreC) / recentCoreSlope
  if (!Number.isFinite(remainingMin) || remainingMin <= 0) {
    return { ...base, state: 'stalled' }
  }
  const remainingMs = Math.round(remainingMin * 60_000)
  if (remainingMs > PREDICTION_MAX_HORIZON_MS) {
    const endTemp = currentCoreC + recentCoreSlope * (PREDICTION_MAX_HORIZON_MS / 60_000)
    return {
      ...base,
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
    ...base,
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

/**
 * Re-shape the prediction chart window around the furthest active probe ETA
 * (25% past / 75% future, bounded by 10m..4h past and up to 12h future).
 */
export function computePredictionWindow(
  predictions: ProbePrediction[],
  fitTimeMs: number,
): PredictionWindow {
  const etas = predictions
    .filter((p) => p.state === 'estimated' && p.etaMs !== null)
    .map((p) => p.etaMs as number)
  const starts = predictions
    .filter((p) => p.state !== 'disabled' && p.startedAtMs !== null)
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
    // Show full elapsed cook when shorter than proportional past, down to a 10m floor (or elapsed + 2m).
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
  switch (result.state) {
    case 'disabled':
      return 'N/A'
    case 'not_started':
      return 'Click "On heat" to start'
    case 'unavailable':
      return 'Core reading unavailable'
    case 'reached':
      return 'Target reached'
    case 'insufficient': {
      const remainingSec = Math.max(0, Math.ceil((PREDICTION_MIN_SPAN_MS - (result.elapsedMs ?? 0)) / 1000))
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
      const eta = result.etaMs != null ? formatClock(result.etaMs) : ''
      return eta ? `~${dur} (${eta})` : `~${dur}`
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

export function celsiusToDisplay(c: number, unit: Unit): number {
  return Number((unit === 'F' ? c * 9 / 5 + 32 : c).toFixed(1))
}

export function displayToCelsius(value: number, unit: Unit): number {
  return Number((unit === 'F' ? (value - 32) * 5 / 9 : value).toFixed(2))
}
