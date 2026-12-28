package com.example.wiprober.engine.spatial

import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.mapper.ApOnStickMerger
import com.example.wiprober.engine.mapper.ApOnStickSurvey
import com.example.wiprober.engine.mapper.CompositeApHeatmap
import com.example.wiprober.engine.predictive.ApProfile
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeBomSummary
import com.example.wiprober.engine.predictive.PredictiveConfig
import com.example.wiprober.engine.predictive.PredictiveResult
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.mapper.engine.DeadzoneCluster
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.GeoAffineTransform
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PositionedWifiSample
import kotlinx.coroutines.flow.StateFlow

/** Immutable state snapshot emitted by M4 `:engines:engine-spatial-rf`. */
data class SpatialRfState(
    val liveGrid: HeatmapGrid? = null,
    val deltaGrid: HeatmapGrid? = null,
    val estimatedAps: List<EstimatedApLocation> = emptyList(),
    val deadzones: List<DeadzoneCluster> = emptyList(),
    val geoTransform: GeoAffineTransform? = null,
    val predictiveResult: PredictiveResult? = null,
    val lastComposite: CompositeApHeatmap? = null,
    val liveSampleCount: Int = 0,
    val lastComputeTimeMs: Float = 0f,
    val timestampMs: Long = 0L
)

/** Authoritative pure-JVM M4 Spatial RF contract (`EngineContract<SpatialRfState>`). */
interface SpatialRfEngine : EngineContract<SpatialRfState> {
    val liveGrid: StateFlow<HeatmapGrid?>
    val deltaGrid: StateFlow<HeatmapGrid?>
    val estimatedAps: StateFlow<List<EstimatedApLocation>>
    val deadzones: StateFlow<List<DeadzoneCluster>>
    val geoTransform: StateFlow<GeoAffineTransform?>
    val apCatalog: StateFlow<List<ApProfile>>

    fun resetLive()
    suspend fun pushLiveSample(sample: HeatmapSample, settings: MapperSettings): HeatmapGrid?
    suspend fun computeGrid(
        samples: List<HeatmapSample>,
        cfg: IdwConfig = IdwConfig(),
        bounds: HeatmapBounds? = null
    ): HeatmapGrid

    fun computeDeltaGrid(gridA: HeatmapGrid, gridB: HeatmapGrid, clampDb: Float = 30f): HeatmapGrid
    fun fitGeoAffine(anchors: List<GeoAnchor>, settings: MapperSettings): AppResult<GeoAffineTransform>
    fun estimateApLocations(
        samples: List<PositionedWifiSample>,
        settings: MapperSettings,
        tx: GeoAffineTransform? = null
    ): List<EstimatedApLocation>

    suspend fun mergeApOnStick(
        surveys: List<ApOnStickSurvey>,
        cfg: IdwConfig = IdwConfig(),
        coverageThresholdDbm: Double = ApOnStickMerger.DEFAULT_COVERAGE_THRESHOLD_DBM,
        bounds: HeatmapBounds? = null
    ): CompositeApHeatmap

    suspend fun solvePredictiveCost231(
        bounds: HeatmapBounds,
        aps: List<PlacedAp>,
        walls: List<WallSegment>,
        cfg: PredictiveConfig = PredictiveConfig()
    ): PredictiveResult

    fun computePoeBom(aps: List<PlacedAp>, headroomPercent: Float = 20f): PoeBomSummary
}
