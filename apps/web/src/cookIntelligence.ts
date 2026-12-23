import type { SamplePoint, ShaftSensorStatus } from './prediction.ts'
import type { Reading, Snapshot } from './telemetry.ts'

export type HandleHeatLevel = 'normal' | 'warm' | 'warning' | 'critical'

export type HandleHeatStatus = {
  tempC: number
  level: HandleHeatLevel
}

export type CarryoverAdvice = {
  phase: 'on_heat' | 'resting'
  estRiseC: number
  recommendedPullTempC: number | null
  estPeakTempC: number
  observedPeakTempC: number | null
  pullNow: boolean
  peaked: boolean
  estTimeToPeakMs: number | null
}

export type PasteurizationProgress = {
  percent: number
  pasteurized: boolean
  standardLabel: string
}

export type StallAdvice = {
  active: boolean
  coreC: number
  slopeCPerMin: number
  unwrappedRemainingMin: number | null
  wrappedRemainingMin: number | null
  timeSavedMin: number | null
}

export type CrossSectionNode = {
  id: 'core' | 's1' | 's2' | 's3' | 's4' | 'ambient'
  label: string
  distanceMm: number
  normalizedX: number
  tempC: number | null
  inMeat: boolean
}

export type RadialCrossSection = {
  meatDepthMm: number
  maxSpanMm: number
  boundaryX: number
  nodes: CrossSectionNode[]
}

export type ProbeCookInsights = {
  handleHeat: HandleHeatStatus | null
  carryover: CarryoverAdvice | null
  pasteurization: PasteurizationProgress | null
  stall: StallAdvice | null
  crossSection: RadialCrossSection
}

export const SOC_WARM_C = 75.0
export const SOC_WARNING_C = 85.0
export const SOC_CRITICAL_C = 95.0

function clamp(v: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, v))
}

function olsSlopeCPerMin(samples: SamplePoint[]): number | null {
  if (samples.length < 2) return null
  const t0 = samples[0].t
  const spanMin = (samples[samples.length - 1].t - t0) / 60_000
  if (spanMin <= 0.25) return null
  let sumX = 0
  let sumY = 0
  for (const s of samples) {
    sumX += (s.t - t0) / 60_000
    sumY += s.v
  }
  const meanX = sumX / samples.length
  const meanY = sumY / samples.length
  let num = 0
  let den = 0
  for (const s of samples) {
    const x = (s.t - t0) / 60_000 - meanX
    num += x * (s.v - meanY)
    den += x * x
  }
  if (den <= 1e-6) return null
  const slope = num / den
  return Number.isFinite(slope) ? slope : null
}

/**
 * F2: Classifies probe handle SoC temperature from the device_diagnostic channel.
 */
export function evaluateProbeHandleHeat(
  socReading: Reading | undefined,
  nowMs: number = Date.now(),
): HandleHeatStatus | null {
  if (!socReading || socReading.quality !== 'valid' || socReading.temperature_c == null) return null
  if (!Number.isFinite(socReading.temperature_c)) return null
  const measuredMs = Date.parse(socReading.measured_at)
  if (Number.isFinite(measuredMs) && nowMs - measuredMs > 120_000) return null
  const tempC = socReading.temperature_c
  const level: HandleHeatLevel = tempC >= SOC_CRITICAL_C
    ? 'critical'
    : tempC >= SOC_WARNING_C
      ? 'warning'
      : tempC >= SOC_WARM_C
        ? 'warm'
        : 'normal'
  return { tempC, level }
}

/**
 * F1: Estimates resting carryover temperature rise (+ΔT_rest) and "Pull Now" guidance
 * while on heat, or tracks observed peak & remaining time-to-peak while resting.
 */
export function computeCarryoverAdvice(input: {
  isResting: boolean
  coreC: number | null
  targetTempC: number | null
  shaftSensors: ShaftSensorStatus[]
  coreSamples: SamplePoint[]
  restingStartedAtMs: number | null
  knownThicknessMm: number | null
  estimatedThicknessMm: number | null
}): CarryoverAdvice | null {
  const {
    isResting, coreC, targetTempC, shaftSensors, coreSamples,
    restingStartedAtMs, knownThicknessMm, estimatedThicknessMm,
  } = input
  if (coreC === null || !Number.isFinite(coreC)) return null

  const thicknessMm = knownThicknessMm ?? estimatedThicknessMm ?? 35.0
  const recentEnd = coreSamples.length > 0 ? coreSamples[coreSamples.length - 1].t : 0

  if (isResting) {
    const restCutoff = restingStartedAtMs ?? (recentEnd - 15 * 60_000)
    const restSamples = coreSamples.filter((s) => s.t >= restCutoff)
    let observedPeak = coreC
    for (const s of restSamples) {
      if (s.v > observedPeak) observedPeak = s.v
    }
    const slopeWindow = restSamples.filter((s) => s.t >= recentEnd - 2.5 * 60_000)
    const restSlope = olsSlopeCPerMin(slopeWindow) ?? 0
    if (restSlope > 0.05) {
      const tauRestMin = clamp(thicknessMm / 9.0, 2.5, 12.0)
      const remRiseC = clamp(restSlope * tauRestMin * 0.55, 0.1, 6.0)
      const estPeakTempC = Math.max(observedPeak, coreC + remRiseC)
      return {
        phase: 'resting',
        estRiseC: Math.max(0, estPeakTempC - coreC),
        recommendedPullTempC: null,
        estPeakTempC,
        observedPeakTempC: observedPeak,
        pullNow: false,
        peaked: false,
        estTimeToPeakMs: Math.round(tauRestMin * 0.75 * 60_000),
      }
    }
    return {
      phase: 'resting',
      estRiseC: 0,
      recommendedPullTempC: null,
      estPeakTempC: observedPeak,
      observedPeakTempC: observedPeak,
      pullNow: false,
      peaked: true,
      estTimeToPeakMs: 0,
    }
  }

  let maxSubmergedShaftC: number | null = null
  for (const s of shaftSensors) {
    if (s.zone === 'submerged' && s.tempC !== null && Number.isFinite(s.tempC)) {
      if (maxSubmergedShaftC === null || s.tempC > maxSubmergedShaftC) {
        maxSubmergedShaftC = s.tempC
      }
    }
  }
  const deltaShellCore = Math.max(0, (maxSubmergedShaftC ?? coreC) - coreC)
  const slopeWindow = coreSamples.filter((s) => s.t >= recentEnd - 4 * 60_000)
  const heatingRate = Math.max(0, olsSlopeCPerMin(slopeWindow) ?? 0)
  const alpha = clamp((thicknessMm - 15.0) / 55.0, 0.12, 0.42)
  const estRiseC = (coreC < 38.0 || (deltaShellCore < 1.5 && heatingRate < 0.15))
    ? 0
    : clamp(deltaShellCore * alpha + heatingRate * 1.4, 0, 10.0)

  const estPeakTempC = coreC + estRiseC
  const recommendedPullTempC = targetTempC !== null ? targetTempC - estRiseC : null
  const pullNow = targetTempC !== null
    && estRiseC >= 0.8
    && coreC < targetTempC
    && estPeakTempC >= targetTempC - 0.15

  return {
    phase: 'on_heat',
    estRiseC,
    recommendedPullTempC,
    estPeakTempC,
    observedPeakTempC: null,
    pullNow,
    peaked: false,
    estTimeToPeakMs: null,
  }
}

type PasteurizationCurve = {
  label: string
  tRefC: number
  refSec: number
  zC: number
  minTempC: number
  instantTempC: number
}

function pasteurizationCurveFor(foodType: string | null | undefined, targetTempC: number | null): PasteurizationCurve | null {
  const slug = foodType ?? 'general'
  if (slug === 'russet_potato') return null
  if (slug === 'chicken_breast' || slug === 'whole_poultry') {
    return { label: 'USDA 7-log', tRefC: 60.0, refSec: 1650.0, zC: 5.556, minTempC: 54.4, instantTempC: 73.89 }
  }
  if (slug === 'salmon' || slug === 'white_fish') {
    return { label: 'FDA 6-log', tRefC: 60.0, refSec: 720.0, zC: 7.5, minTempC: 52.0, instantTempC: 68.0 }
  }
  if (slug === 'general' && (targetTempC === null || targetTempC > 82.0)) {
    return null
  }
  return { label: 'USDA 6.5-log', tRefC: 54.44, refSec: 6720.0, zC: 5.556, minTempC: 54.44, instantTempC: 70.0 }
}

/**
 * F4: Integrates cumulative pathogen log-reduction across core temperature history.
 */
export function computePasteurizationProgress(
  foodType: string | null | undefined,
  targetTempC: number | null,
  coreSamplesSinceHeatStart: SamplePoint[],
): PasteurizationProgress | null {
  if (coreSamplesSinceHeatStart.length === 0) return null
  const curve = pasteurizationCurveFor(foodType, targetTempC)
  if (!curve) return null

  let fraction = 0
  if (coreSamplesSinceHeatStart[0].v >= curve.instantTempC) {
    fraction = 1
  }
  for (let i = 1; i < coreSamplesSinceHeatStart.length; i++) {
    const prev = coreSamplesSinceHeatStart[i - 1]
    const curr = coreSamplesSinceHeatStart[i]
    if (curr.v >= curve.instantTempC || prev.v >= curve.instantTempC) {
      fraction = 1
      break
    }
    const dtMs = curr.t - prev.t
    if (dtMs <= 0 || dtMs > 120_000) continue
    const midC = (prev.v + curr.v) / 2
    if (midC < curve.minTempC) continue
    const requiredSec = curve.refSec * Math.pow(10, (curve.tRefC - midC) / curve.zC)
    fraction += (dtMs / 1000) / requiredSec
    if (fraction >= 1) {
      fraction = 1
      break
    }
  }
  return {
    percent: clamp(fraction * 100, 0, 100),
    pasteurized: fraction >= 1,
    standardLabel: curve.label,
  }
}

/**
 * F5: Detects evaporative BBQ cooling stalls (140–178°F core plateau under hot cooker heat)
 * and estimates time saved by wrapping (Texas Crutch).
 */
export function detectEvaporativeStall(input: {
  foodType: string | null | undefined
  targetTempC: number | null
  isResting: boolean
  startedAtMs: number | null
  coreC: number | null
  ambientC: number | null
  coreSamples: SamplePoint[]
  predictedRemainingMs: number | null
}): StallAdvice | null {
  const { foodType, targetTempC, isResting, startedAtMs, coreC, ambientC, coreSamples, predictedRemainingMs } = input
  if (isResting || startedAtMs === null || coreC === null || ambientC === null) return null
  const lowAndSlow = foodType === 'brisket' || foodType === 'pork_shoulder' || foodType === 'beef_roast'
    || (targetTempC !== null && targetTempC >= 82.0)
  if (!lowAndSlow) return null
  if (coreC < 60.0 || coreC > 81.0) return null
  if (ambientC < coreC + 25.0) return null
  if (coreSamples.length < 4) return null

  const endMs = coreSamples[coreSamples.length - 1].t
  const window = coreSamples.filter((s) => s.t >= endMs - 25 * 60_000)
  if (window.length < 4) return null
  const spanMin = (window[window.length - 1].t - window[0].t) / 60_000
  if (spanMin < 15.0) return null
  const slope = olsSlopeCPerMin(window)
  if (slope === null || slope < -0.04 || slope > 0.12) return null

  const baseRemainingMin = predictedRemainingMs !== null && predictedRemainingMs > 0
    ? Math.round(predictedRemainingMs / 60_000)
    : targetTempC !== null && targetTempC > coreC
      ? Math.round((targetTempC - coreC) / Math.max(0.06, slope))
      : null
  const wrappedRemainingMin = baseRemainingMin !== null ? Math.max(20, Math.round(baseRemainingMin * 0.58)) : null
  const timeSavedMin = baseRemainingMin !== null && wrappedRemainingMin !== null
    ? Math.max(15, baseRemainingMin - wrappedRemainingMin)
    : null

  return {
    active: true,
    coreC,
    slopeCPerMin: slope,
    unwrappedRemainingMin: baseRemainingMin,
    wrappedRemainingMin,
    timeSavedMin,
  }
}

/**
 * F6: Maps physical CQ60 node offsets from tip (4..92 mm) onto estimated meat depth.
 */
export function buildRadialCrossSection(input: {
  coreC: number | null
  shaftSensors: ShaftSensorStatus[]
  ambientC: number | null
  knownThicknessMm: number | null
  estimatedThicknessMm: number | null
  submergedShaftCount: number
}): RadialCrossSection {
  const { coreC, shaftSensors, ambientC, knownThicknessMm, estimatedThicknessMm, submergedShaftCount } = input
  const meatDepthMm = clamp(
    knownThicknessMm ?? estimatedThicknessMm ?? (submergedShaftCount > 0 ? submergedShaftCount * 16 + 10 : 48),
    12,
    88,
  )
  const maxSpanMm = 98
  const rawNodes: { id: CrossSectionNode['id']; label: string; distanceMm: number; tempC: number | null }[] = [
    { id: 'core', label: 'Core', distanceMm: 4, tempC: coreC },
    { id: 's1', label: 'S1', distanceMm: 16, tempC: shaftSensors.find((s) => s.index === 0)?.tempC ?? null },
    { id: 's2', label: 'S2', distanceMm: 30, tempC: shaftSensors.find((s) => s.index === 1)?.tempC ?? null },
    { id: 's3', label: 'S3', distanceMm: 44, tempC: shaftSensors.find((s) => s.index === 2)?.tempC ?? null },
    { id: 's4', label: 'S4', distanceMm: 58, tempC: shaftSensors.find((s) => s.index === 3)?.tempC ?? null },
    { id: 'ambient', label: 'Amb', distanceMm: 92, tempC: ambientC },
  ]
  return {
    meatDepthMm,
    maxSpanMm,
    boundaryX: clamp(meatDepthMm / maxSpanMm, 0.1, 0.9),
    nodes: rawNodes.map((n) => ({
      ...n,
      normalizedX: n.distanceMm / maxSpanMm,
      inMeat: n.id !== 'ambient' && n.distanceMm <= meatDepthMm,
    })),
  }
}

export function extractCoreSamplesForProbe(
  history: Snapshot[],
  probeId: string,
  startedAtMs: number | null,
): SamplePoint[] {
  const seen = new Set<number>()
  const points: SamplePoint[] = []
  for (const snap of history) {
    const r = snap.readings.find((item) => item.probe_id === probeId && item.sensor_type === 'food_core')
    if (!r || r.quality !== 'valid' || r.temperature_c == null || !Number.isFinite(r.temperature_c)) continue
    const t = Date.parse(r.measured_at)
    if (!Number.isFinite(t) || (startedAtMs !== null && t < startedAtMs - 2000)) continue
    if (seen.has(t)) continue
    seen.add(t)
    points.push({ t, v: r.temperature_c })
  }
  points.sort((a, b) => a.t - b.t)
  return points
}

export function formatMinutesCompact(minutes: number): string {
  if (minutes < 60) return `${Math.max(1, Math.round(minutes))}m`
  const h = Math.floor(minutes / 60)
  const m = Math.round(minutes % 60)
  return m === 0 ? `${h}h` : `${h}h ${m}m`
}
