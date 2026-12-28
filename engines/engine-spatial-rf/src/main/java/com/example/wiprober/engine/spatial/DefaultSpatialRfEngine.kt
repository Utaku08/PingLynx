package com.example.wiprober.engine.spatial

import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.engine.bus.BusSpatialSummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.mapper.ApOnStickMerger
import com.example.wiprober.engine.mapper.ApOnStickSurvey
import com.example.wiprober.engine.mapper.CompositeApHeatmap
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.ApProfile
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeBomPlanner
import com.example.wiprober.engine.predictive.PoeBomSummary
import com.example.wiprober.engine.predictive.PredictiveConfig
import com.example.wiprober.engine.predictive.PredictiveResult
import com.example.wiprober.engine.predictive.WallAttenuationEngine
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.mapper.engine.ApLocatorEngine
import com.example.wiprober.mapper.engine.DeadzoneCluster
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.GeoAffineTransform
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PositionedWifiSample
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Pure-JVM M4 `:engines:engine-spatial-rf` implementation of [SpatialRfEngine].
 *
 * Subscribes to `EngineBus`:
 * - M1 `wifiSnapshot` + M3 `trackingPose`/`trackingStatus` -> live dirty-tile IDW + AP barycenter.
 * - M3 `gpsAnchors` -> least-squares `GeoAffineTransform`.
 * - M0 `activeSettings` -> live tuning parameters (zero Android SDK imports).
 */
class DefaultSpatialRfEngine(
    val engineBus: EngineBus,
    val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(Dispatchers.Default),
    val apLocator: ApLocatorEngine = ApLocatorEngine(Dispatchers.Default),
    val apOnStickMerger: ApOnStickMerger = ApOnStickMerger(idwEngine, Dispatchers.Default),
    val wallEngine: WallAttenuationEngine = WallAttenuationEngine(Dispatchers.Default),
    val catalog: ApCatalog = ApCatalog(),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: MillisClock = SystemMillisClock
) : SpatialRfEngine {

    override val id: String = EngineId.M4_SPATIAL_RF.key

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val err = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, throwable.message ?: "Spatial RF error")
        updateEngineState(err)
        engineBus.tryEmitEvent(EngineEvent.ErrorOccurred(id, ErrorCode.INTERNAL.name, err.reason, clock.now()))
    }

    private var scope: CoroutineScope? = null
    private var wifiJob: Job? = null
    private var gpsJob: Job? = null
    private var settingsJob: Job? = null

    private val wifiBufferLock = Any()
    private val liveWifiSamples = ArrayDeque<PositionedWifiSample>(256)
    @Volatile private var lastWifiTimestampMs: Long = Long.MIN_VALUE
    @Volatile private var currentSettings: MapperSettings = engineBus.activeSettings.value
    @Volatile private var liveSampleCount: Int = 0

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(SpatialRfState())
    override val data: StateFlow<SpatialRfState> = _data.asStateFlow()

    override val liveGrid: StateFlow<HeatmapGrid?> = idwEngine.liveGrid

    private val _deltaGrid = MutableStateFlow<HeatmapGrid?>(null)
    override val deltaGrid: StateFlow<HeatmapGrid?> = _deltaGrid.asStateFlow()

    private val _estimatedAps = MutableStateFlow<List<EstimatedApLocation>>(emptyList())
    override val estimatedAps: StateFlow<List<EstimatedApLocation>> = _estimatedAps.asStateFlow()

    private val _deadzones = MutableStateFlow<List<DeadzoneCluster>>(emptyList())
    override val deadzones: StateFlow<List<DeadzoneCluster>> = _deadzones.asStateFlow()

    private val _geoTransform = MutableStateFlow<GeoAffineTransform?>(null)
    override val geoTransform: StateFlow<GeoAffineTransform?> = _geoTransform.asStateFlow()

    override val apCatalog: StateFlow<List<ApProfile>> = catalog.profiles

    override suspend fun start() {
        stop()
        updateEngineState(EngineState.Starting)
        val activeScope = CoroutineScope(SupervisorJob() + computeDispatcher + exceptionHandler)
        scope = activeScope

        settingsJob = activeScope.launch {
            engineBus.activeSettings.collect { next -> currentSettings = next }
        }
        gpsJob = activeScope.launch {
            engineBus.gpsAnchors.collect { busAnchors ->
                if (busAnchors.size < 2) return@collect
                val anchors = busAnchors.map {
                    GeoAnchor(it.localXMeters, it.localYMeters, it.latitude, it.longitude)
                }
                when (val fit = fitGeoAffine(anchors, currentSettings)) {
                    is AppResult.Success -> {
                        _geoTransform.value = fit.value
                        _data.update { it.copy(geoTransform = fit.value, timestampMs = clock.now()) }
                    }
                    is AppResult.Failure -> Unit // Collinear or noisy anchors are non-fatal during live walks.
                }
            }
        }
        wifiJob = activeScope.launch {
            engineBus.wifiSnapshot.collect { snap ->
                if (snap == null || snap.timestampMs == lastWifiTimestampMs) return@collect
                if (!engineBus.trackingStatus.value.isTracking && snap.observations.isEmpty()) return@collect
                lastWifiTimestampMs = snap.timestampMs
                val pose = engineBus.trackingPose.value
                val rssi = snap.connectedRssiDbm ?: snap.observations.maxOfOrNull { it.rssiDbm } ?: return@collect
                val grid = pushLiveSample(HeatmapSample(pose.xMeters, pose.yMeters, rssi.toDouble()), currentSettings)
                val snapshotSamples = synchronized(wifiBufferLock) {
                    for (obs in snap.observations) {
                        if (liveWifiSamples.size >= MAX_LIVE_WIFI_SAMPLES) liveWifiSamples.removeFirst()
                        liveWifiSamples.addLast(PositionedWifiSample(pose.xMeters, pose.yMeters, obs))
                    }
                    liveWifiSamples.toList()
                }
                val aps = if (snapshotSamples.isNotEmpty()) {
                    estimateApLocations(snapshotSamples, currentSettings, _geoTransform.value)
                } else {
                    _estimatedAps.value
                }
                _estimatedAps.value = aps
                val dz = grid?.deadzones ?: _deadzones.value
                if (grid != null) _deadzones.value = dz
                _data.update { cur ->
                    cur.copy(
                        liveGrid = grid ?: cur.liveGrid,
                        estimatedAps = aps,
                        deadzones = dz,
                        liveSampleCount = liveSampleCount,
                        lastComputeTimeMs = grid?.computeTimeMs ?: cur.lastComputeTimeMs,
                        timestampMs = snap.timestampMs
                    )
                }
                publishSpatialSummary(liveSampleCount, aps, dz, grid ?: _data.value.liveGrid, snap.timestampMs)
            }
        }
        updateEngineState(EngineState.Running)
    }

    override suspend fun stop() {
        wifiJob?.cancel(); wifiJob = null
        gpsJob?.cancel(); gpsJob = null
        settingsJob?.cancel(); settingsJob = null
        scope?.cancel(); scope = null
        updateEngineState(EngineState.Stopped)
    }

    override fun resetLive() {
        idwEngine.resetLive()
        synchronized(wifiBufferLock) { liveWifiSamples.clear() }
        lastWifiTimestampMs = Long.MIN_VALUE
        liveSampleCount = 0
        _deltaGrid.value = null
        _estimatedAps.value = emptyList()
        _deadzones.value = emptyList()
        _geoTransform.value = null
        _data.value = SpatialRfState()
        engineBus.publishSpatial(BusSpatialSummary(timestampMs = clock.now()))
    }

    override suspend fun pushLiveSample(sample: HeatmapSample, settings: MapperSettings): HeatmapGrid? {
        liveSampleCount++
        val grid = idwEngine.pushLiveSample(sample, settings, clock.now())
        if (grid != null) {
            val ts = clock.now()
            _deadzones.value = grid.deadzones
            _data.update {
                it.copy(
                    liveGrid = grid,
                    deadzones = grid.deadzones,
                    liveSampleCount = liveSampleCount,
                    lastComputeTimeMs = grid.computeTimeMs,
                    timestampMs = ts
                )
            }
            publishSpatialSummary(liveSampleCount, _estimatedAps.value, grid.deadzones, grid, ts)
        }
        return grid
    }

    override suspend fun computeGrid(
        samples: List<HeatmapSample>,
        cfg: IdwConfig,
        bounds: HeatmapBounds?
    ): HeatmapGrid = idwEngine.compute(samples, cfg, bounds).also { grid ->
        _deadzones.value = grid.deadzones
        _data.update {
            it.copy(liveGrid = grid, deadzones = grid.deadzones, lastComputeTimeMs = grid.computeTimeMs, timestampMs = clock.now())
        }
    }

    override fun computeDeltaGrid(gridA: HeatmapGrid, gridB: HeatmapGrid, clampDb: Float): HeatmapGrid =
        idwEngine.computeDeltaGrid(gridA, gridB, clampDb).also { delta ->
            _deltaGrid.value = delta
            _data.update { it.copy(deltaGrid = delta, timestampMs = clock.now()) }
        }

    override fun fitGeoAffine(anchors: List<GeoAnchor>, settings: MapperSettings): AppResult<GeoAffineTransform> =
        try {
            val tx = GeoAffineTransform.fitValidated(anchors, settings).getOrThrow()
            _geoTransform.value = tx
            AppResult.Success(tx)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            AppResult.Failure(ErrorCode.INVALID_INPUT, err.message ?: "Invalid GeoAffine anchors", err, recoverable = true)
        }

    override fun estimateApLocations(
        samples: List<PositionedWifiSample>,
        settings: MapperSettings,
        tx: GeoAffineTransform?
    ): List<EstimatedApLocation> = apLocator.estimateApPositions(samples, settings, tx).also { aps ->
        _estimatedAps.value = aps
    }

    override suspend fun mergeApOnStick(
        surveys: List<ApOnStickSurvey>,
        cfg: IdwConfig,
        coverageThresholdDbm: Double,
        bounds: HeatmapBounds?
    ): CompositeApHeatmap = apOnStickMerger.merge(surveys, cfg, coverageThresholdDbm, bounds).also { comp ->
        _data.update { it.copy(lastComposite = comp, timestampMs = clock.now()) }
    }

    override suspend fun solvePredictiveCost231(
        bounds: HeatmapBounds,
        aps: List<PlacedAp>,
        walls: List<WallSegment>,
        cfg: PredictiveConfig
    ): PredictiveResult = wallEngine.solve(bounds, aps, walls, cfg).also { res ->
        _data.update {
            it.copy(predictiveResult = res, lastComputeTimeMs = res.computeTimeMs, timestampMs = clock.now())
        }
    }

    override fun computePoeBom(aps: List<PlacedAp>, headroomPercent: Float): PoeBomSummary =
        PoeBomPlanner.compute(aps, headroomPercent)

    private fun publishSpatialSummary(
        sampleCount: Int,
        aps: List<EstimatedApLocation>,
        deadzones: List<DeadzoneCluster>,
        grid: HeatmapGrid?,
        timestampMs: Long
    ) {
        val (meanSpacing, minSpacing) = computeApSpacing(aps)
        val worstRssi = deadzones.minOfOrNull { it.minRssiDbm }
        val coveragePct = grid?.rssiDbm?.let { vals ->
            val threshold = currentSettings.deadzoneThresholdDbm
            var valid = 0
            var covered = 0
            for (v in vals) {
                if (!v.isNaN()) {
                    valid++
                    if (v >= threshold) covered++
                }
            }
            if (valid > 0) (covered * 100.0) / valid else null
        }
        engineBus.publishSpatial(
            BusSpatialSummary(
                liveSampleCount = sampleCount,
                estimatedApCount = aps.size,
                deadzoneCount = deadzones.size,
                worstDeadzoneRssiDbm = worstRssi,
                meanApSpacingMeters = meanSpacing,
                minApSpacingMeters = minSpacing,
                coveragePctAboveThreshold = coveragePct,
                timestampMs = timestampMs
            )
        )
    }

    private fun computeApSpacing(aps: List<EstimatedApLocation>): Pair<Double?, Double?> {
        if (aps.size < 2) return null to null
        var sumNearest = 0.0
        var minNearest = Double.POSITIVE_INFINITY
        for (i in aps.indices) {
            var nearest = Double.POSITIVE_INFINITY
            val a = aps[i]
            for (j in aps.indices) {
                if (i == j) continue
                val b = aps[j]
                val dx = a.localX - b.localX
                val dy = a.localY - b.localY
                val d = kotlin.math.sqrt(dx * dx + dy * dy)
                if (d < nearest) nearest = d
            }
            if (nearest.isFinite()) {
                sumNearest += nearest
                if (nearest < minNearest) minNearest = nearest
            }
        }
        if (!minNearest.isFinite()) return null to null
        return (sumNearest / aps.size) to minNearest
    }

    private fun updateEngineState(next: EngineState) {
        if (_state.value == next) return
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, clock.now()))
    }

    companion object {
        const val MAX_LIVE_WIFI_SAMPLES = 4_096
    }
}
