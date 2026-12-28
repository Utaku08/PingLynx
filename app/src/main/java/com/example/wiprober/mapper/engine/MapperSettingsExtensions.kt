package com.example.wiprober.mapper.engine

/** Compatibility bridge extensions mapping pure-JVM [MapperSettings] to engine configs in `:app`. */
fun MapperSettings.toIdwConfig(cellSize: Double = idwCellSizeM): IdwConfig = IdwConfig(
    cellSize = cellSize,
    power = idwPowerP,
    minDbm = heatmapMinDbm.toDouble(),
    maxDbm = heatmapMaxDbm.toDouble(),
    deadzoneThresholdDbm = deadzoneThresholdDbm.toDouble(),
    maxInterpolationRadiusM = idwMaskRadiusM
)

fun MapperSettings.toApLocatorConfig(): ApLocatorConfig = ApLocatorConfig(
    txPowerAt1mDbm = referenceTxPowerDbm,
    pathLossExponentN = pathLossExponentN
)

fun MapperSettings.toRoamingAdviceConfig(): RoamingAdviceConfig = RoamingAdviceConfig(
    deltaThresholdDbm = roamDeltaDbm,
    sustainDurationMs = roamHoldSec * 1_000L
)
