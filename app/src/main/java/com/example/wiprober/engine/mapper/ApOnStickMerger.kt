package com.example.wiprober.engine.mapper

import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Single temporary tripod AP survey captured during an AP-on-a-Stick walk. */
data class ApOnStickSurvey(
    val apId: String,
    val apLabel: String = apId,
    val samples: List<HeatmapSample>,
    val apX: Double? = null,
    val apY: Double? = null,
    val channel: Int? = null
)

/** Dominance and coverage statistics for one AP inside a merged composite heatmap. */
data class ApCoverageMetrics(
    val apId: String,
    val apLabel: String,
    val primaryCellCount: Int,
    val coveredCellCount: Int,
    val primarySharePct: Double,
    val meanRssiDbm: Double
)

/** Unified virtual multi-AP composite (`max(rssi_i)`) and overlap coverage analysis. */
class CompositeApHeatmap(
    val compositeGrid: HeatmapGrid,
    val perApGrids: Map<String, HeatmapGrid>,
    val winningApIndex: IntArray,
    val overlapCount: IntArray,
    val validCellCount: Int,
    val coveredCellCount: Int,
    val overlapCellCount: Int,
    val coveragePct: Double,
    val overlapCoveragePct: Double,
    val perApMetrics: List<ApCoverageMetrics>
)

/**
 * Merges N single-AP AP-on-a-Stick tripod surveys into one unified virtual composite heatmap
 * (`max(rssi_i)` per cell) with primary-AP winner indexing and secondary overlap coverage %.
 */
class ApOnStickMerger(
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    suspend fun merge(
        surveys: List<ApOnStickSurvey>,
        config: IdwConfig = IdwConfig(),
        coverageThresholdDbm: Double = DEFAULT_COVERAGE_THRESHOLD_DBM,
        bounds: HeatmapBounds? = null
    ): CompositeApHeatmap = withContext(computeDispatcher) {
        if (surveys.isEmpty()) return@withContext emptyComposite(config)
        val unified = bounds ?: computeUnifiedBounds(surveys) ?: return@withContext emptyComposite(config)
        val grids = ArrayList<HeatmapGrid>(surveys.size)
        for (i in surveys.indices) {
            grids += idwEngine.compute(surveys[i].samples, config, unified)
        }
        mergeGrids(surveys, grids, config, coverageThresholdDbm)
    }

    fun mergeSync(
        surveys: List<ApOnStickSurvey>,
        config: IdwConfig = IdwConfig(),
        coverageThresholdDbm: Double = DEFAULT_COVERAGE_THRESHOLD_DBM,
        bounds: HeatmapBounds? = null
    ): CompositeApHeatmap {
        if (surveys.isEmpty()) return emptyComposite(config)
        val unified = bounds ?: computeUnifiedBounds(surveys) ?: return emptyComposite(config)
        val grids = ArrayList<HeatmapGrid>(surveys.size)
        for (i in surveys.indices) {
            grids += idwEngine.computeSync(surveys[i].samples, config, unified)
        }
        return mergeGrids(surveys, grids, config, coverageThresholdDbm)
    }

    /** Zero-alloc flat-array merge over precomputed single-AP grids sharing identical geometry. */
    fun mergeGrids(
        surveys: List<ApOnStickSurvey>,
        grids: List<HeatmapGrid>,
        config: IdwConfig = IdwConfig(),
        coverageThresholdDbm: Double = DEFAULT_COVERAGE_THRESHOLD_DBM
    ): CompositeApHeatmap {
        require(surveys.size == grids.size) { "surveys and grids size mismatch" }
        val ref = grids.firstOrNull { it.cols > 0 && it.rows > 0 } ?: return emptyComposite(config)
        val apCount = grids.size
        val total = ref.rssiDbm.size
        val maxRssi = FloatArray(total) { Float.NaN }
        val norm = FloatArray(total) { Float.NaN }
        val winner = IntArray(total) { -1 }
        val overlap = IntArray(total)

        val minDbm = config.minDbm.toFloat()
        val maxDbm = config.maxDbm.toFloat()
        val invSpan = 1f / (maxDbm - minDbm)
        val covThresh = coverageThresholdDbm.toFloat()

        val primaryCells = IntArray(apCount)
        val coveredCells = IntArray(apCount)
        val rssiSums = DoubleArray(apCount)
        val validPerAp = IntArray(apCount)

        // Pre-filter grids matching reference geometry to avoid repeated checks inside the inner loop.
        val arrays = Array<FloatArray?>(apCount) { i ->
            val g = grids[i]
            if (g.cols == ref.cols && g.rows == ref.rows && g.rssiDbm.size == total) g.rssiDbm else null
        }

        var validCells = 0
        var anyCovered = 0
        var multiCovered = 0

        for (idx in 0 until total) {
            var best = Float.NEGATIVE_INFINITY
            var bestAp = -1
            var covCnt = 0
            for (a in 0 until apCount) {
                val arr = arrays[a] ?: continue
                val v = arr[idx]
                if (!v.isFinite()) continue
                validPerAp[a]++
                rssiSums[a] += v.toDouble()
                if (v >= covThresh) {
                    covCnt++
                    coveredCells[a]++
                }
                if (v > best) {
                    best = v
                    bestAp = a
                }
            }
            if (bestAp >= 0) {
                validCells++
                val cl = best.coerceIn(minDbm, maxDbm)
                maxRssi[idx] = cl
                norm[idx] = ((cl - minDbm) * invSpan).coerceIn(0f, 1f)
                winner[idx] = bestAp
                overlap[idx] = covCnt
                primaryCells[bestAp]++
                if (covCnt >= 1) anyCovered++
                if (covCnt >= 2) multiCovered++
            }
        }

        val deadzones = idwEngine.detectDeadzonesForGrid(maxRssi, ref.cols, ref.rows, ref.originX, ref.originY, config)
        val composite = HeatmapGrid(ref.cols, ref.rows, ref.cellSize, ref.originX, ref.originY, maxRssi, norm, deadzones)

        val perApMap = LinkedHashMap<String, HeatmapGrid>(apCount)
        val metrics = ArrayList<ApCoverageMetrics>(apCount)
        for (a in 0 until apCount) {
            val s = surveys[a]
            perApMap[s.apId] = grids[a]
            metrics += ApCoverageMetrics(
                apId = s.apId,
                apLabel = s.apLabel,
                primaryCellCount = primaryCells[a],
                coveredCellCount = coveredCells[a],
                primarySharePct = if (validCells > 0) primaryCells[a] * 100.0 / validCells else 0.0,
                meanRssiDbm = if (validPerAp[a] > 0) rssiSums[a] / validPerAp[a] else Double.NaN
            )
        }

        return CompositeApHeatmap(
            compositeGrid = composite,
            perApGrids = perApMap,
            winningApIndex = winner,
            overlapCount = overlap,
            validCellCount = validCells,
            coveredCellCount = anyCovered,
            overlapCellCount = multiCovered,
            coveragePct = if (validCells > 0) anyCovered * 100.0 / validCells else 0.0,
            overlapCoveragePct = if (validCells > 0) multiCovered * 100.0 / validCells else 0.0,
            perApMetrics = metrics
        )
    }

    private fun computeUnifiedBounds(surveys: List<ApOnStickSurvey>): HeatmapBounds? {
        var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
        var found = false
        for (i in surveys.indices) {
            val samples = surveys[i].samples
            for (j in samples.indices) {
                val s = samples[j]
                if (!s.x.isFinite() || !s.y.isFinite() || !s.rssiDbm.isFinite()) continue
                found = true
                if (s.x < minX) minX = s.x; if (s.y < minY) minY = s.y
                if (s.x > maxX) maxX = s.x; if (s.y > maxY) maxY = s.y
            }
        }
        return if (found) HeatmapBounds(minX, minY, maxX, maxY) else null
    }

    private fun emptyComposite(config: IdwConfig) = CompositeApHeatmap(
        compositeGrid = HeatmapGrid(0, 0, config.cellSize, 0.0, 0.0, FloatArray(0), FloatArray(0), emptyList()),
        perApGrids = emptyMap(),
        winningApIndex = IntArray(0),
        overlapCount = IntArray(0),
        validCellCount = 0,
        coveredCellCount = 0,
        overlapCellCount = 0,
        coveragePct = 0.0,
        overlapCoveragePct = 0.0,
        perApMetrics = emptyList()
    )

    companion object {
        const val DEFAULT_COVERAGE_THRESHOLD_DBM = -67.0
    }
}
