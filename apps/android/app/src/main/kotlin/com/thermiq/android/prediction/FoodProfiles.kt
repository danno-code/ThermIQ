package com.thermiq.android.prediction

import kotlin.math.max
import kotlin.math.min

enum class FoodGeometryShape {
    SLAB,
    CYLINDER,
    OVAL,
    HYBRID,
}

data class RatePrior(
    val value: Double,
    val weight: Double,
)

data class FoodThermalProfile(
    val id: String,
    val label: String,
    val defaultTargetC: Double?,
    val thermalDiffusivityMm2PerMin: Double,
    val geometryShape: FoodGeometryShape,
    val minSpanMs: Long,
    val warmupMaxMs: Long,
    val warmupMinCoreRiseC: Double,
    val decayBoundsMs: Pair<Long, Long>,
    val maxSubmergedRatio: Double,
    val wetCeilingBaseC: Double,
    val wetCeilingSlope: Double,
    val betaPrior: RatePrior?,
    val kShellPrior: RatePrior?,
    val phaseFactor: ((Double) -> Double)? = null,
)

private fun linearTaper(tempC: Double, startC: Double, endC: Double, endFactor: Double): Double {
    if (tempC <= startC) return 1.0
    if (tempC >= endC) return endFactor
    return 1.0 - (1.0 - endFactor) * ((tempC - startC) / (endC - startC))
}

private fun russetGelatinizationFactor(coreTempC: Double): Double =
    linearTaper(coreTempC, 68.0, 94.0, 0.72)

private fun fishProteinFactor(coreTempC: Double): Double =
    linearTaper(coreTempC, 48.0, 58.0, 0.88)

private fun tenderMeatFactor(coreTempC: Double): Double =
    linearTaper(coreTempC, 52.0, 68.0, 0.88)

private fun poultryFactor(coreTempC: Double): Double =
    linearTaper(coreTempC, 58.0, 75.0, 0.92)

private fun bbqStallCollagenFactor(coreTempC: Double): Double {
    if (coreTempC <= 63.0) return 1.0
    if (coreTempC <= 74.0) return 1.0 - 0.26 * ((coreTempC - 63.0) / 11.0)
    if (coreTempC <= 84.0) return 0.74 + 0.12 * ((coreTempC - 74.0) / 10.0)
    return 0.86
}

val FOOD_THERMAL_PROFILES: List<FoodThermalProfile> = listOf(
    FoodThermalProfile(
        id = "general",
        label = "General (Auto)",
        defaultTargetC = null,
        thermalDiffusivityMm2PerMin = 8.0,
        geometryShape = FoodGeometryShape.HYBRID,
        minSpanMs = 2L * 60_000L,
        warmupMaxMs = 10L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (4L * 60_000L) to (8L * 60_000L),
        maxSubmergedRatio = 0.78,
        wetCeilingBaseC = 102.0,
        wetCeilingSlope = 0.1,
        betaPrior = null,
        kShellPrior = null,
    ),
    FoodThermalProfile(
        id = "salmon",
        label = "Salmon",
        defaultTargetC = 51.67,
        thermalDiffusivityMm2PerMin = 8.0,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 75_000L,
        warmupMaxMs = 6L * 60_000L,
        warmupMinCoreRiseC = 1.0,
        decayBoundsMs = (2L * 60_000L) to 270_000L,
        maxSubmergedRatio = 0.68,
        wetCeilingBaseC = 88.0,
        wetCeilingSlope = 0.08,
        betaPrior = RatePrior(0.174, 650.0),
        kShellPrior = RatePrior(0.065, 350.0),
        phaseFactor = ::fishProteinFactor,
    ),
    FoodThermalProfile(
        id = "white_fish",
        label = "White Fish (Cod / Halibut)",
        defaultTargetC = 57.22,
        thermalDiffusivityMm2PerMin = 8.7,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 75_000L,
        warmupMaxMs = 5L * 60_000L,
        warmupMinCoreRiseC = 0.8,
        decayBoundsMs = (2L * 60_000L) to (4L * 60_000L),
        maxSubmergedRatio = 0.65,
        wetCeilingBaseC = 90.0,
        wetCeilingSlope = 0.08,
        betaPrior = RatePrior(0.15, 400.0),
        kShellPrior = RatePrior(0.08, 400.0),
        phaseFactor = ::fishProteinFactor,
    ),
    FoodThermalProfile(
        id = "chicken_breast",
        label = "Chicken Breast / Thigh",
        defaultTargetC = 73.89,
        thermalDiffusivityMm2PerMin = 7.4,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 2L * 60_000L,
        warmupMaxMs = 6L * 60_000L,
        warmupMinCoreRiseC = 2.0,
        decayBoundsMs = (2L * 60_000L) to 270_000L,
        maxSubmergedRatio = 0.7,
        wetCeilingBaseC = 101.0,
        wetCeilingSlope = 0.095,
        betaPrior = RatePrior(0.18, 900.0),
        kShellPrior = RatePrior(0.056, 28_000.0),
        phaseFactor = ::poultryFactor,
    ),
    FoodThermalProfile(
        id = "whole_poultry",
        label = "Whole Chicken / Turkey",
        defaultTargetC = 73.89,
        thermalDiffusivityMm2PerMin = 7.5,
        geometryShape = FoodGeometryShape.OVAL,
        minSpanMs = 2L * 60_000L,
        warmupMaxMs = 10L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (4L * 60_000L) to (9L * 60_000L),
        maxSubmergedRatio = 0.78,
        wetCeilingBaseC = 98.0,
        wetCeilingSlope = 0.09,
        betaPrior = RatePrior(0.038, 350.0),
        kShellPrior = RatePrior(0.03, 350.0),
        phaseFactor = ::poultryFactor,
    ),
    FoodThermalProfile(
        id = "steak",
        label = "Beef Steak",
        defaultTargetC = 54.44,
        thermalDiffusivityMm2PerMin = 7.7,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 75_000L,
        warmupMaxMs = 5L * 60_000L,
        warmupMinCoreRiseC = 0.9,
        decayBoundsMs = (2L * 60_000L) to 270_000L,
        maxSubmergedRatio = 0.68,
        wetCeilingBaseC = 92.0,
        wetCeilingSlope = 0.11,
        betaPrior = RatePrior(0.135, 350.0),
        kShellPrior = RatePrior(0.075, 350.0),
        phaseFactor = ::tenderMeatFactor,
    ),
    FoodThermalProfile(
        id = "beef_roast",
        label = "Beef Roast (Prime Rib / Tri-Tip)",
        defaultTargetC = 57.22,
        thermalDiffusivityMm2PerMin = 7.6,
        geometryShape = FoodGeometryShape.OVAL,
        minSpanMs = 2L * 60_000L,
        warmupMaxMs = 12L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (4L * 60_000L) to (9L * 60_000L),
        maxSubmergedRatio = 0.78,
        wetCeilingBaseC = 98.0,
        wetCeilingSlope = 0.09,
        betaPrior = RatePrior(0.034, 350.0),
        kShellPrior = RatePrior(0.028, 350.0),
        phaseFactor = ::tenderMeatFactor,
    ),
    FoodThermalProfile(
        id = "brisket",
        label = "Beef Brisket (Low & Slow)",
        defaultTargetC = 95.0,
        thermalDiffusivityMm2PerMin = 7.3,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 3L * 60_000L,
        warmupMaxMs = 15L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (6L * 60_000L) to (14L * 60_000L),
        maxSubmergedRatio = 0.8,
        wetCeilingBaseC = 99.0,
        wetCeilingSlope = 0.07,
        betaPrior = RatePrior(0.018, 300.0),
        kShellPrior = RatePrior(0.014, 300.0),
        phaseFactor = ::bbqStallCollagenFactor,
    ),
    FoodThermalProfile(
        id = "pork_chop_loin",
        label = "Pork Chop / Tenderloin",
        defaultTargetC = 62.78,
        thermalDiffusivityMm2PerMin = 7.5,
        geometryShape = FoodGeometryShape.SLAB,
        minSpanMs = 90_000L,
        warmupMaxMs = 6L * 60_000L,
        warmupMinCoreRiseC = 1.0,
        decayBoundsMs = 150_000L to 330_000L,
        maxSubmergedRatio = 0.72,
        wetCeilingBaseC = 94.0,
        wetCeilingSlope = 0.09,
        betaPrior = RatePrior(0.105, 350.0),
        kShellPrior = RatePrior(0.062, 350.0),
        phaseFactor = ::tenderMeatFactor,
    ),
    FoodThermalProfile(
        id = "pork_shoulder",
        label = "Pork Shoulder / Pulled Pork",
        defaultTargetC = 95.0,
        thermalDiffusivityMm2PerMin = 7.0,
        geometryShape = FoodGeometryShape.OVAL,
        minSpanMs = 3L * 60_000L,
        warmupMaxMs = 15L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (6L * 60_000L) to (14L * 60_000L),
        maxSubmergedRatio = 0.8,
        wetCeilingBaseC = 99.0,
        wetCeilingSlope = 0.07,
        betaPrior = RatePrior(0.015, 300.0),
        kShellPrior = RatePrior(0.012, 300.0),
        phaseFactor = ::bbqStallCollagenFactor,
    ),
    FoodThermalProfile(
        id = "sausage",
        label = "Sausage / Bratwurst",
        defaultTargetC = 71.11,
        thermalDiffusivityMm2PerMin = 7.4,
        geometryShape = FoodGeometryShape.CYLINDER,
        minSpanMs = 75_000L,
        warmupMaxMs = 5L * 60_000L,
        warmupMinCoreRiseC = 1.0,
        decayBoundsMs = (2L * 60_000L) to 270_000L,
        maxSubmergedRatio = 0.7,
        wetCeilingBaseC = 96.0,
        wetCeilingSlope = 0.08,
        betaPrior = RatePrior(0.14, 350.0),
        kShellPrior = RatePrior(0.075, 350.0),
        phaseFactor = ::tenderMeatFactor,
    ),
    FoodThermalProfile(
        id = "russet_potato",
        label = "Potato (Russet)",
        defaultTargetC = 96.11,
        thermalDiffusivityMm2PerMin = 9.0,
        geometryShape = FoodGeometryShape.OVAL,
        minSpanMs = 2L * 60_000L,
        warmupMaxMs = 10L * 60_000L,
        warmupMinCoreRiseC = 1.5,
        decayBoundsMs = (4L * 60_000L) to (8L * 60_000L),
        maxSubmergedRatio = 0.78,
        wetCeilingBaseC = 102.0,
        wetCeilingSlope = 0.065,
        betaPrior = RatePrior(0.098, 2200.0),
        kShellPrior = RatePrior(0.056, 1500.0),
        phaseFactor = ::russetGelatinizationFactor,
    ),
)

private val PROFILE_BY_ID: Map<String, FoodThermalProfile> =
    FOOD_THERMAL_PROFILES.associateBy { it.id }

fun getFoodThermalProfile(foodType: String?): FoodThermalProfile {
    if (foodType.isNullOrBlank()) return FOOD_THERMAL_PROFILES[0]
    return PROFILE_BY_ID[foodType] ?: FOOD_THERMAL_PROFILES[0]
}

fun wetSurfaceCeilingForProfile(ambientC: Double, profile: FoodThermalProfile): Double =
    min(
        ambientC,
        profile.wetCeilingBaseC + profile.wetCeilingSlope * max(0.0, ambientC - profile.wetCeilingBaseC),
    )
