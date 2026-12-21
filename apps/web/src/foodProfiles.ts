/**
 * Food thermal profiles for coupled 2-node + 1-node cook time prediction.
 *
 * Literature starter priors scale from food-engineering thermal diffusivities
 * (alpha = k / (rho * Cp), Engineering ToolBox / USDA thermal property tables):
 *   - Potato raw flesh:   alpha ~ 1.45-1.65 x 10^-7 m^2/s (hardware benchmark: beta0 = 0.098 min^-1 @ L_eff ~ 28 mm)
 *   - Salmon / lean fish: alpha ~ 1.30-1.48 x 10^-7 m^2/s
 *   - Beef muscle:        alpha ~ 1.20-1.35 x 10^-7 m^2/s
 *   - Pork muscle:        alpha ~ 1.15-1.30 x 10^-7 m^2/s
 *   - Poultry muscle:     alpha ~ 1.15-1.30 x 10^-7 m^2/s
 * combined with Fourier 1st-mode thickness scaling (beta ~ alpha / L_eff^2), protein/starch/stall
 * phase-change curves, and standard USDA / Chef iQ culinary target temperatures.
 * Starter profiles use moderate prior weights (300-450) so live probe derivatives dominate quickly;
 * empirically calibrated profiles ('calibrated') use stronger weights once validated on live cooks.
 */

export type FoodTypeId =
  | 'general'
  | 'salmon'
  | 'white_fish'
  | 'chicken_breast'
  | 'whole_poultry'
  | 'steak'
  | 'beef_roast'
  | 'brisket'
  | 'pork_chop_loin'
  | 'pork_shoulder'
  | 'sausage'
  | 'russet_potato'

export type FoodCategory = 'General' | 'Seafood' | 'Poultry' | 'Beef' | 'Pork' | 'Sides'

export type FoodGeometryShape = 'slab' | 'cylinder' | 'oval' | 'hybrid'

export type FoodProfile = {
  id: FoodTypeId
  label: string
  category: FoodCategory
  calibrationStatus: 'auto' | 'calibrated' | 'literature_starter'
  /** Suggested core target (°C) auto-filled when selected; user can override freely. */
  defaultTargetC: number | null
  /** Published food thermal diffusivity alpha = k / (rho * Cp) in mm^2/min (ASHRAE / USDA tables). */
  thermalDiffusivityMm2PerMin: number
  /** Dominant conduction geometry across shortest dimension (slab thickness or cylinder/oval minor diameter). */
  geometryShape: FoodGeometryShape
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

function linearTaper(tempC: number, startC: number, endC: number, endFactor: number): number {
  if (tempC <= startC) return 1.0
  if (tempC >= endC) return endFactor
  return 1.0 - (1.0 - endFactor) * ((tempC - startC) / (endC - startC))
}

function russetGelatinizationFactor(coreTempC: number): number {
  // Potato starch gelatinization (~68–94°C) increases effective heat capacity and tapers diffusivity ~28%.
  return linearTaper(coreTempC, 68, 94, 0.72)
}

function fishProteinFactor(coreTempC: number): number {
  // Mild taper across myosin/albumin coagulation (~48–58°C).
  return linearTaper(coreTempC, 48, 58, 0.88)
}

function tenderMeatFactor(coreTempC: number): number {
  // Myofibrillar / collagen contraction and moisture release (~52–68°C).
  return linearTaper(coreTempC, 52, 68, 0.88)
}

function poultryFactor(coreTempC: number): number {
  // Poultry breast/thigh protein denaturation and water expulsion (~58–75°C); empirically ~8% taper.
  return linearTaper(coreTempC, 58, 75, 0.92)
}

function bbqStallCollagenFactor(coreTempC: number): number {
  // Low-and-slow evaporative stall & collagen hydrolysis dip (~65–80°C / 149–176°F), partial recovery once bark sets.
  if (coreTempC <= 63) return 1.0
  if (coreTempC <= 74) return 1.0 - 0.26 * ((coreTempC - 63) / 11)
  if (coreTempC <= 84) return 0.74 + 0.12 * ((coreTempC - 74) / 10)
  return 0.86
}

export const FOOD_PROFILES: readonly FoodProfile[] = [
  {
    id: 'general',
    label: 'General (Auto)',
    category: 'General',
    calibrationStatus: 'auto',
    defaultTargetC: null,
    thermalDiffusivityMm2PerMin: 8.0,
    geometryShape: 'hybrid',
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
  // --- Seafood ---
  {
    id: 'salmon',
    label: 'Salmon',
    category: 'Seafood',
    calibrationStatus: 'calibrated',
    defaultTargetC: 51.67, // 125.0°F (medium / flaky culinary preset; empirically calibrated on CQ60 King Salmon cook)
    thermalDiffusivityMm2PerMin: 8.0, // ~1.33 x 10^-7 m^2/s (accounts for salmon lipid content)
    geometryShape: 'slab',
    minSpanMs: 75 * 1000,
    warmupMaxMs: 6 * 60 * 1000,
    warmupMinCoreRiseC: 1.0,
    decayBoundsMs: [2 * 60 * 1000, 4.5 * 60 * 1000],
    maxSubmergedRatio: 0.68,
    wetCeilingBaseC: 88,
    wetCeilingSlope: 0.08,
    betaPrior: { value: 0.174, weight: 650 },
    kShellPrior: { value: 0.065, weight: 350 },
    phaseFactor: fishProteinFactor,
  },
  {
    id: 'white_fish',
    label: 'White Fish (Cod / Halibut)',
    category: 'Seafood',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 57.22, // 135.0°F (tender flaky white fish)
    thermalDiffusivityMm2PerMin: 8.7, // ~1.45 x 10^-7 m^2/s
    geometryShape: 'slab',
    minSpanMs: 75 * 1000,
    warmupMaxMs: 5 * 60 * 1000,
    warmupMinCoreRiseC: 0.8,
    decayBoundsMs: [2 * 60 * 1000, 4 * 60 * 1000],
    maxSubmergedRatio: 0.65,
    wetCeilingBaseC: 90,
    wetCeilingSlope: 0.08,
    betaPrior: { value: 0.15, weight: 400 },
    kShellPrior: { value: 0.08, weight: 400 },
    phaseFactor: fishProteinFactor,
  },
  // --- Poultry ---
  {
    id: 'chicken_breast',
    label: 'Chicken Breast / Thigh',
    category: 'Poultry',
    calibrationStatus: 'calibrated',
    defaultTargetC: 73.89, // 165.0°F (USDA poultry safety standard)
    thermalDiffusivityMm2PerMin: 7.4, // ~1.23 x 10^-7 m^2/s
    geometryShape: 'slab',
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 6 * 60 * 1000,
    warmupMinCoreRiseC: 2.0,
    decayBoundsMs: [2 * 60 * 1000, 4.5 * 60 * 1000],
    maxSubmergedRatio: 0.7,
    wetCeilingBaseC: 101,
    wetCeilingSlope: 0.095,
    betaPrior: { value: 0.18, weight: 900 },
    kShellPrior: { value: 0.056, weight: 28_000 },
    phaseFactor: poultryFactor,
  },
  {
    id: 'whole_poultry',
    label: 'Whole Chicken / Turkey',
    category: 'Poultry',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 73.89, // 165.0°F
    thermalDiffusivityMm2PerMin: 7.5, // ~1.25 x 10^-7 m^2/s
    geometryShape: 'oval',
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 10 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [4 * 60 * 1000, 9 * 60 * 1000],
    maxSubmergedRatio: 0.78,
    wetCeilingBaseC: 98,
    wetCeilingSlope: 0.09,
    betaPrior: { value: 0.038, weight: 350 },
    kShellPrior: { value: 0.03, weight: 350 },
    phaseFactor: poultryFactor,
  },
  // --- Beef ---
  {
    id: 'steak',
    label: 'Beef Steak',
    category: 'Beef',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 54.44, // 130.0°F (medium-rare)
    thermalDiffusivityMm2PerMin: 7.7, // ~1.28 x 10^-7 m^2/s
    geometryShape: 'slab',
    minSpanMs: 75 * 1000,
    warmupMaxMs: 5 * 60 * 1000,
    warmupMinCoreRiseC: 0.9,
    decayBoundsMs: [2 * 60 * 1000, 4.5 * 60 * 1000],
    maxSubmergedRatio: 0.68,
    wetCeilingBaseC: 92,
    wetCeilingSlope: 0.11,
    betaPrior: { value: 0.135, weight: 350 },
    kShellPrior: { value: 0.075, weight: 350 },
    phaseFactor: tenderMeatFactor,
  },
  {
    id: 'beef_roast',
    label: 'Beef Roast (Prime Rib / Tri-Tip)',
    category: 'Beef',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 57.22, // 135.0°F (medium-rare roast)
    thermalDiffusivityMm2PerMin: 7.6, // ~1.27 x 10^-7 m^2/s
    geometryShape: 'oval',
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 12 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [4 * 60 * 1000, 9 * 60 * 1000],
    maxSubmergedRatio: 0.78,
    wetCeilingBaseC: 98,
    wetCeilingSlope: 0.09,
    betaPrior: { value: 0.034, weight: 350 },
    kShellPrior: { value: 0.028, weight: 350 },
    phaseFactor: tenderMeatFactor,
  },
  {
    id: 'brisket',
    label: 'Beef Brisket (Low & Slow)',
    category: 'Beef',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 95.0, // 203.0°F (probe-tender collagen render)
    thermalDiffusivityMm2PerMin: 7.3, // ~1.22 x 10^-7 m^2/s
    geometryShape: 'slab',
    minSpanMs: 3 * 60 * 1000,
    warmupMaxMs: 15 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [6 * 60 * 1000, 14 * 60 * 1000],
    maxSubmergedRatio: 0.8,
    wetCeilingBaseC: 99,
    wetCeilingSlope: 0.07,
    betaPrior: { value: 0.018, weight: 300 },
    kShellPrior: { value: 0.014, weight: 300 },
    phaseFactor: bbqStallCollagenFactor,
  },
  // --- Pork ---
  {
    id: 'pork_chop_loin',
    label: 'Pork Chop / Tenderloin',
    category: 'Pork',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 62.78, // 145.0°F (USDA tender pork standard)
    thermalDiffusivityMm2PerMin: 7.5, // ~1.25 x 10^-7 m^2/s
    geometryShape: 'slab',
    minSpanMs: 90 * 1000,
    warmupMaxMs: 6 * 60 * 1000,
    warmupMinCoreRiseC: 1.0,
    decayBoundsMs: [2.5 * 60 * 1000, 5.5 * 60 * 1000],
    maxSubmergedRatio: 0.72,
    wetCeilingBaseC: 94,
    wetCeilingSlope: 0.09,
    betaPrior: { value: 0.105, weight: 350 },
    kShellPrior: { value: 0.062, weight: 350 },
    phaseFactor: tenderMeatFactor,
  },
  {
    id: 'pork_shoulder',
    label: 'Pork Shoulder / Pulled Pork',
    category: 'Pork',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 95.0, // 203.0°F (shreddable collagen render)
    thermalDiffusivityMm2PerMin: 7.0, // ~1.17 x 10^-7 m^2/s
    geometryShape: 'oval',
    minSpanMs: 3 * 60 * 1000,
    warmupMaxMs: 15 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [6 * 60 * 1000, 14 * 60 * 1000],
    maxSubmergedRatio: 0.8,
    wetCeilingBaseC: 99,
    wetCeilingSlope: 0.07,
    betaPrior: { value: 0.015, weight: 300 },
    kShellPrior: { value: 0.012, weight: 300 },
    phaseFactor: bbqStallCollagenFactor,
  },
  {
    id: 'sausage',
    label: 'Sausage / Bratwurst',
    category: 'Pork',
    calibrationStatus: 'literature_starter',
    defaultTargetC: 71.11, // 160.0°F (USDA ground meat standard)
    thermalDiffusivityMm2PerMin: 7.4, // ~1.23 x 10^-7 m^2/s
    geometryShape: 'cylinder',
    minSpanMs: 75 * 1000,
    warmupMaxMs: 5 * 60 * 1000,
    warmupMinCoreRiseC: 1.0,
    decayBoundsMs: [2 * 60 * 1000, 4.5 * 60 * 1000],
    maxSubmergedRatio: 0.7,
    wetCeilingBaseC: 96,
    wetCeilingSlope: 0.08,
    betaPrior: { value: 0.14, weight: 350 },
    kShellPrior: { value: 0.075, weight: 350 },
    phaseFactor: tenderMeatFactor,
  },
  // --- Sides ---
  {
    id: 'russet_potato',
    label: 'Potato (Russet)',
    category: 'Sides',
    calibrationStatus: 'calibrated',
    defaultTargetC: 96.11, // 205.0°F (empirically calibrated on 3-probe CQ60 live cook)
    thermalDiffusivityMm2PerMin: 9.0, // ~1.50 x 10^-7 m^2/s
    geometryShape: 'oval',
    minSpanMs: 2 * 60 * 1000,
    warmupMaxMs: 10 * 60 * 1000,
    warmupMinCoreRiseC: 1.5,
    decayBoundsMs: [4 * 60 * 1000, 8 * 60 * 1000],
    maxSubmergedRatio: 0.78,
    wetCeilingBaseC: 102,
    wetCeilingSlope: 0.065,
    betaPrior: { value: 0.098, weight: 2200 },
    kShellPrior: { value: 0.056, weight: 1500 },
    phaseFactor: russetGelatinizationFactor,
  },
] as const

export const FOOD_CATEGORIES: readonly FoodCategory[] = [
  'General',
  'Seafood',
  'Poultry',
  'Beef',
  'Pork',
  'Sides',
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
