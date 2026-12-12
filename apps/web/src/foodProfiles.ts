export type FoodTypeId = 'general' | 'russet_potato' | 'salmon'

export type FoodProfile = {
  id: FoodTypeId
  label: string
  /** Suggested core target (°C) auto-filled when selected; user can override freely. */
  defaultTargetC: number | null
  /** Minimum post-start span (ms) before emitting a numeric projection. */
  minSpanMs: number
  /** Maximum duration (ms) of early thermal-lag grace state ('warming_up'). */
  warmupMaxMs: number
  /** Minimum core rise (°C) above initial post-start floor to exit 'warming_up'. */
  warmupMinCoreRiseC: number
  /** Exponential recency decay bounds [minMs, maxMs] for fitting derivatives. */
  decayBoundsMs: [number, number]
  /** Max normalized core->ambient ratio (0..1) for a shaft sensor to count as submerged in food. */
  maxSubmergedRatio: number
  /** Wet-surface ceiling parameters: min(ambientC, baseC + slope * max(0, ambientC - baseC)). */
  wetCeilingBaseC: number
  wetCeilingSlope: number
  /** Optional Bayesian shrinkage prior on base shell->core conduction rate beta0 (min^-1). */
  betaPrior: { value: number; weight: number } | null
  /** Optional Bayesian shrinkage prior on outer-shell relaxation rate kShell (min^-1). */
  kShellPrior: { value: number; weight: number } | null
  /** Optional temperature-dependent phase-change multiplier on betaInt(Tc). */
  phaseFactor?: (coreTempC: number) => number
}

function russetGelatinizationFactor(coreTempC: number): number {
  // Potato starch gelatinization (~68–94°C) increases effective heat capacity and tapers diffusivity ~28%.
  if (coreTempC <= 68) return 1.0
  if (coreTempC >= 94) return 0.72
  return 1.0 - 0.28 * ((coreTempC - 68) / (94 - 68))
}

function salmonProteinFactor(coreTempC: number): number {
  // Mild taper across myosin/albumin coagulation (~48–58°C).
  if (coreTempC <= 48) return 1.0
  if (coreTempC >= 58) return 0.88
  return 1.0 - 0.12 * ((coreTempC - 48) / (58 - 48))
}

export const FOOD_PROFILES: readonly FoodProfile[] = [
  {
    id: 'general',
    label: 'General (Auto)',
    defaultTargetC: null,
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 10 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [4 * 60 * 1000, 8 * 60 * 1000],
    maxSubmergedRatio: 0.78,
    wetCeilingBaseC: 102,
    wetCeilingSlope: 0.1,
    betaPrior: null,
    kShellPrior: null,
  },
  {
    id: 'russet_potato',
    label: 'Potato (Russet)',
    defaultTargetC: 96.11, // 205.0°F
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 10 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [4 * 60 * 1000, 8 * 60 * 1000],
    maxSubmergedRatio: 0.78,
    // Calibrated on 3-probe live russet cook (MAE 2.98m; +/-0.1..2.1m across final 40m).
    wetCeilingBaseC: 102,
    wetCeilingSlope: 0.065,
    betaPrior: { value: 0.098, weight: 2200 },
    kShellPrior: { value: 0.056, weight: 1500 },
    phaseFactor: russetGelatinizationFactor,
  },
  {
    id: 'salmon',
    label: 'Salmon',
    defaultTargetC: 51.67, // 125.0°F
    // Physics-informed thin-fillet starter (~20–35 mm thickness, 10–25m cook, short 1.5–2.5m thermal lag).
    minSpanMs: 75 * 1000,
    warmupMaxMs: 5 * 60 * 1000,
    warmupMinCoreRiseC: 0.8,
    decayBoundsMs: [2 * 60 * 1000, 4 * 60 * 1000],
    maxSubmergedRatio: 0.65,
    wetCeilingBaseC: 88,
    wetCeilingSlope: 0.08,
    betaPrior: { value: 0.16, weight: 450 },
    kShellPrior: { value: 0.085, weight: 450 },
    phaseFactor: salmonProteinFactor,
  },
] as const

const PROFILE_MAP = new Map<string, FoodProfile>(FOOD_PROFILES.map((p) => [p.id, p]))

export function getFoodProfile(foodType: string | null | undefined): FoodProfile {
  if (!foodType) return FOOD_PROFILES[0]
  return PROFILE_MAP.get(foodType) ?? FOOD_PROFILES[0]
}

export function wetSurfaceCeilingForProfile(ambientC: number, profile: FoodProfile): number {
  return Math.min(
    ambientC,
    profile.wetCeilingBaseC + profile.wetCeilingSlope * Math.max(0, ambientC - profile.wetCeilingBaseC),
  )
}
