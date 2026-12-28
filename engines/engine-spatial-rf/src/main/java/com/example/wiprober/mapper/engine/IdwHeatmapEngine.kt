package com.example.wiprober.mapper.engine

import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import java.util.Arrays
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-JVM IDW heatmap engine using flat `FloatArray` buffers, primitive spatial hashing,
 * dirty-tile incremental live updates (`<= 16 ms` budget on `Dispatchers.Default`), strict
 * `maxInterpolationRadiusM` masking (`Float.NaN` outside walked area), Before/After dB diff,
 * and deadzone clustering. Zero Android SDK imports.
 */
class IdwHeatmapEngine(
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: MillisClock = SystemMillisClock
) {
    private val liveMutex = Mutex()
    private val _liveGrid = MutableStateFlow<HeatmapGrid?>(null)
    val liveGrid: StateFlow<HeatmapGrid?> = _liveGrid.asStateFlow()

    private var liveIndex: SpatialSampleIndex? = null
    private var liveCols = 0
    private var liveRows = 0
    private var liveOriginX = 0.0
    private var liveOriginY = 0.0
    private var liveCellSize = 0.0
    private var liveTileSize = 16
    private var liveTilesX = 0
    private var liveTilesY = 0
    private var liveRssi = FloatArray(0)
    private var liveNorm = FloatArray(0)
    private var liveDirty = BooleanArray(0)
    private var liveDirtyPending = false
    private var liveDzVisited = BooleanArray(0)
    private var liveDzQueue = IntArray(0)
    private var liveLastEmitMs = Long.MIN_VALUE
    private var liveVersion = 0L

    suspend fun compute(
        samples: List<HeatmapSample>,
        config: IdwConfig = IdwConfig(),
        bounds: HeatmapBounds? = null
    ): HeatmapGrid = withContext(computeDispatcher) {
        computeInternal(samples, config, bounds) { currentCoroutineContext().ensureActive() }
    }

    suspend fun computeExport(
        samples: List<HeatmapSample>,
        config: IdwConfig = IdwConfig(cellSize = 0.5),
        bounds: HeatmapBounds? = null
    ): HeatmapGrid = compute(samples, config, bounds)

    fun computeSync(
        samples: List<HeatmapSample>,
        config: IdwConfig = IdwConfig(),
        bounds: HeatmapBounds? = null
    ): HeatmapGrid = computeInternal(samples, config, bounds) {}

    suspend fun pushLiveSample(
        sample: HeatmapSample,
        settings: MapperSettings,
        nowMs: Long = clock.now()
    ): HeatmapGrid? = pushLiveSample(sample, IdwConfig.fromSettings(settings), nowMs)

    suspend fun pushLiveSample(
        sample: HeatmapSample,
        config: IdwConfig = IdwConfig(),
        nowMs: Long = clock.now()
    ): HeatmapGrid? = withContext(computeDispatcher) {
        if (!sample.x.isFinite() || !sample.y.isFinite() || !sample.rssiDbm.isFinite()) return@withContext null
        liveMutex.withLock {
            val radius = config.effectiveMaxRadius() ?: config.liveInfluenceRadius
            val index = ensureLiveGrid(sample.x, sample.y, radius, config)
            index.add(sample.x, sample.y, sample.rssiDbm)
            markDirtyRegion(sample.x, sample.y, radius)
            val elapsed = if (liveLastEmitMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - liveLastEmitMs
            if (elapsed >= config.minEmitIntervalMs) recomputeDirtyTilesLocked(index, config, radius, nowMs) else null
        }
    }

    suspend fun flushLive(config: IdwConfig = IdwConfig(), nowMs: Long = clock.now()): HeatmapGrid? =
        withContext(computeDispatcher) {
            liveMutex.withLock {
                val index = liveIndex ?: return@withContext _liveGrid.value
                if (!liveDirtyPending) return@withContext _liveGrid.value
                recomputeDirtyTilesLocked(index, config, config.effectiveMaxRadius() ?: config.liveInfluenceRadius, nowMs)
            }
        }

    fun resetLive() {
        liveIndex = null
        liveCols = 0
        liveRows = 0
        liveTilesX = 0
        liveTilesY = 0
        liveRssi = FloatArray(0)
        liveNorm = FloatArray(0)
        liveDirty = BooleanArray(0)
        liveDirtyPending = false
        liveLastEmitMs = Long.MIN_VALUE
        liveVersion = 0L
        _liveGrid.value = null
    }

    private fun ensureLiveGrid(sx: Double, sy: Double, radius: Double, config: IdwConfig): SpatialSampleIndex {
        val pad = max(config.cellSize * config.tileSizeCells, radius)
        val existing = liveIndex
        if (existing == null || liveCellSize != config.cellSize || liveTileSize != config.tileSizeCells) {
            liveCellSize = config.cellSize
            liveTileSize = config.tileSizeCells
            liveOriginX = floor((sx - pad) / liveCellSize) * liveCellSize
            liveOriginY = floor((sy - pad) / liveCellSize) * liveCellSize
            val spanCells = max(liveTileSize * 2, ceil(pad * 2.0 / liveCellSize).toInt())
            liveCols = spanCells
            liveRows = spanCells
            liveTilesX = ceil(liveCols.toDouble() / liveTileSize).toInt()
            liveTilesY = ceil(liveRows.toDouble() / liveTileSize).toInt()
            liveRssi = FloatArray(liveCols * liveRows) { Float.NaN }
            liveNorm = FloatArray(liveCols * liveRows) { Float.NaN }
            liveDirty = BooleanArray(liveTilesX * liveTilesY) { true }
            liveDirtyPending = true
            return SpatialSampleIndex(max(radius.toFloat() * 0.5f, liveCellSize.toFloat())).also {
                it.clear(liveOriginX, liveOriginY)
                liveIndex = it
            }
        }
        val maxX = liveOriginX + liveCols * liveCellSize
        val maxY = liveOriginY + liveRows * liveCellSize
        if (sx >= liveOriginX + liveCellSize && sx <= maxX - liveCellSize &&
            sy >= liveOriginY + liveCellSize && sy <= maxY - liveCellSize
        ) return existing
        val newOx = min(liveOriginX, floor((sx - pad) / liveCellSize) * liveCellSize)
        val newOy = min(liveOriginY, floor((sy - pad) / liveCellSize) * liveCellSize)
        val newCols = max(liveCols, ceil((max(maxX, ceil((sx + pad) / liveCellSize) * liveCellSize) - newOx) / liveCellSize).toInt())
        val newRows = max(liveRows, ceil((max(maxY, ceil((sy + pad) / liveCellSize) * liveCellSize) - newOy) / liveCellSize).toInt())
        if (newCols.toLong() * newRows.toLong() > config.maxGridCells.toLong()) return existing
        val shiftCol = Math.round((liveOriginX - newOx) / liveCellSize).toInt()
        val shiftRow = Math.round((liveOriginY - newOy) / liveCellSize).toInt()
        val oldCols = liveCols
        val oldRows = liveRows
        val nextRssi = FloatArray(newCols * newRows) { Float.NaN }
        val nextNorm = FloatArray(newCols * newRows) { Float.NaN }
        for (r in 0 until oldRows) {
            System.arraycopy(liveRssi, r * oldCols, nextRssi, (r + shiftRow) * newCols + shiftCol, oldCols)
            System.arraycopy(liveNorm, r * oldCols, nextNorm, (r + shiftRow) * newCols + shiftCol, oldCols)
        }
        existing.shiftOrigin(newOx, newOy)
        liveOriginX = newOx
        liveOriginY = newOy
        liveCols = newCols
        liveRows = newRows
        liveTilesX = ceil(liveCols.toDouble() / liveTileSize).toInt()
        liveTilesY = ceil(liveRows.toDouble() / liveTileSize).toInt()
        liveRssi = nextRssi
        liveNorm = nextNorm
        val dirty = BooleanArray(liveTilesX * liveTilesY)
        for (ty in 0 until liveTilesY) {
            val r0 = ty * liveTileSize
            val r1 = min(liveRows, r0 + liveTileSize)
            val rowOff = ty * liveTilesX
            for (tx in 0 until liveTilesX) {
                val c0 = tx * liveTileSize
                val c1 = min(liveCols, c0 + liveTileSize)
                if (c0 < shiftCol || c1 > shiftCol + oldCols || r0 < shiftRow || r1 > shiftRow + oldRows) {
                    dirty[rowOff + tx] = true
                }
            }
        }
        liveDirty = dirty
        liveDirtyPending = true
        return existing
    }

    private fun markDirtyRegion(sx: Double, sy: Double, radius: Double) {
        val minC = max(0, floor((sx - radius - liveOriginX) / liveCellSize).toInt())
        val maxC = min(liveCols - 1, floor((sx + radius - liveOriginX) / liveCellSize).toInt())
        val minR = max(0, floor((sy - radius - liveOriginY) / liveCellSize).toInt())
        val maxR = min(liveRows - 1, floor((sy + radius - liveOriginY) / liveCellSize).toInt())
        if (minC > maxC || minR > maxR) return
        val tx0 = minC / liveTileSize
        val tx1 = maxC / liveTileSize
        val ty0 = minR / liveTileSize
        val ty1 = maxR / liveTileSize
        for (ty in ty0..ty1) {
            val rowOff = ty * liveTilesX
            for (tx in tx0..tx1) liveDirty[rowOff + tx] = true
        }
        liveDirtyPending = true
    }

    private fun recomputeDirtyTilesLocked(
        index: SpatialSampleIndex,
        config: IdwConfig,
        radius: Double,
        nowMs: Long
    ): HeatmapGrid {
        val t0 = System.nanoTime()
        val cs = liveCellSize.toFloat()
        val minDbm = config.minDbm.toFloat()
        val maxDbm = config.maxDbm.toFloat()
        val span = maxDbm - minDbm
        val epsSq = (config.epsilon * config.epsilon).toFloat()
        val radF = radius.toFloat()
        val radSq = radF * radF
        val wMode = weightMode(config.power)
        for (ty in 0 until liveTilesY) {
            val rowOff = ty * liveTilesX
            for (tx in 0 until liveTilesX) {
                if (!liveDirty[rowOff + tx]) continue
                liveDirty[rowOff + tx] = false
                val c0 = tx * liveTileSize
                val c1 = min(liveCols, c0 + liveTileSize)
                val r0 = ty * liveTileSize
                val r1 = min(liveRows, r0 + liveTileSize)
                for (r in r0 until r1) {
                    val ry = (r + 0.5f) * cs
                    val gOff = r * liveCols
                    for (c in c0 until c1) {
                        val v = interpolateHashed((c + 0.5f) * cs, ry, index, radF, radSq, config.power, wMode, epsSq)
                        val idx = gOff + c
                        if (v.isNaN()) {
                            liveRssi[idx] = Float.NaN
                            liveNorm[idx] = Float.NaN
                        } else {
                            val cl = v.coerceIn(minDbm, maxDbm)
                            liveRssi[idx] = cl
                            liveNorm[idx] = ((cl - minDbm) / span).coerceIn(0f, 1f)
                        }
                    }
                }
            }
        }
        liveDirtyPending = false
        liveLastEmitMs = nowMs
        liveVersion++
        val total = liveRssi.size
        if (liveDzVisited.size < total) {
            liveDzVisited = BooleanArray(total)
            liveDzQueue = IntArray(total)
        } else {
            Arrays.fill(liveDzVisited, 0, total, false)
        }
        val dz = DeadzoneExtractor.detectDeadzones(
            liveRssi, liveCols, liveRows, liveOriginX, liveOriginY, config, liveDzVisited, liveDzQueue
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000f
        return HeatmapGrid(
            liveCols, liveRows, liveCellSize, liveOriginX, liveOriginY,
            liveRssi.copyOf(), liveNorm.copyOf(), dz, liveVersion, elapsedMs
        ).also { _liveGrid.value = it }
    }

    private inline fun computeInternal(
        samples: List<HeatmapSample>,
        config: IdwConfig,
        bounds: HeatmapBounds?,
        checkActive: () -> Unit
    ): HeatmapGrid {
        val t0 = System.nanoTime()
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var validCount = 0
        for (i in samples.indices) {
            val s = samples[i]
            if (!s.x.isFinite() || !s.y.isFinite() || !s.rssiDbm.isFinite()) continue
            validCount++
            if (s.x < minX) minX = s.x
            if (s.y < minY) minY = s.y
            if (s.x > maxX) maxX = s.x
            if (s.y > maxY) maxY = s.y
        }
        if (validCount == 0) {
            return HeatmapGrid(0, 0, config.cellSize, bounds?.minX ?: 0.0, bounds?.minY ?: 0.0, FloatArray(0), FloatArray(0), emptyList())
        }
        val b = bounds ?: HeatmapBounds(minX, minY, maxX, maxY)
        val cols = max(1, ceil((b.maxX - b.minX) / config.cellSize).toInt())
        val rows = max(1, ceil((b.maxY - b.minY) / config.cellSize).toInt())
        val totalLong = cols.toLong() * rows.toLong()
        require(totalLong <= config.maxGridCells.toLong()) { "Grid cell count $totalLong exceeds maxGridCells ${config.maxGridCells}" }
        val rssiOut = FloatArray(totalLong.toInt())
        val normOut = FloatArray(totalLong.toInt())
        val maxRad = config.effectiveMaxRadius()
        val bucketSize = max(((maxRad ?: (config.cellSize * 8.0)) * 0.5).toFloat(), config.cellSize.toFloat())
        val index = SpatialSampleIndex(bucketSize, max(validCount, 16)).apply {
            clear(b.minX, b.minY)
            for (i in samples.indices) {
                val s = samples[i]
                if (s.x.isFinite() && s.y.isFinite() && s.rssiDbm.isFinite()) add(s.x, s.y, s.rssiDbm)
            }
        }
        val cs = config.cellSize.toFloat()
        val minDbm = config.minDbm.toFloat()
        val maxDbm = config.maxDbm.toFloat()
        val span = maxDbm - minDbm
        val epsSq = (config.epsilon * config.epsilon).toFloat()
        val radF = maxRad?.toFloat() ?: -1f
        val radSq = if (radF > 0f) radF * radF else -1f
        val wMode = weightMode(config.power)
        for (r in 0 until rows) {
            checkActive()
            val ry = (r + 0.5f) * cs
            val rowOff = r * cols
            for (c in 0 until cols) {
                val rx = (c + 0.5f) * cs
                val v = if (radF > 0f) interpolateHashed(rx, ry, index, radF, radSq, config.power, wMode, epsSq)
                else interpolateFlat(rx, ry, index, config.power, wMode, epsSq)
                val idx = rowOff + c
                if (v.isNaN()) {
                    rssiOut[idx] = Float.NaN
                    normOut[idx] = Float.NaN
                } else {
                    val cl = v.coerceIn(minDbm, maxDbm)
                    rssiOut[idx] = cl
                    normOut[idx] = ((cl - minDbm) / span).coerceIn(0f, 1f)
                }
            }
        }
        val dz = DeadzoneExtractor.detectDeadzones(
            rssiOut, cols, rows, b.minX, b.minY, config, BooleanArray(rssiOut.size), IntArray(rssiOut.size)
        )
        return HeatmapGrid(cols, rows, config.cellSize, b.minX, b.minY, rssiOut, normOut, dz, 0L, (System.nanoTime() - t0) / 1_000_000f)
    }

    private fun interpolateHashed(
        rx: Float, ry: Float, index: SpatialSampleIndex,
        radius: Float, radSq: Float, power: Double, wMode: Int, epsSq: Float
    ): Float {
        val bs = index.bucketSize
        val bx0 = floor((rx - radius) / bs).toInt()
        val bx1 = floor((rx + radius) / bs).toInt()
        val by0 = floor((ry - radius) / bs).toInt()
        val by1 = floor((ry + radius) / bs).toInt()
        var exactSum = 0.0
        var exactCnt = 0
        var wSum = 0.0
        var vSum = 0.0
        for (by in by0..by1) for (bx in bx0..bx1) {
            var i = index.findBucketHead(bx, by)
            while (i != -1) {
                val dx = rx - index.relX[i]
                val dy = ry - index.relY[i]
                val d2 = dx * dx + dy * dy
                if (d2 <= epsSq) {
                    exactSum += index.rssi[i]
                    exactCnt++
                } else if (exactCnt == 0 && d2 <= radSq) {
                    val w = idwWeight(d2, power, wMode)
                    vSum += w * index.rssi[i]
                    wSum += w
                }
                i = index.nextSample[i]
            }
        }
        return if (exactCnt > 0) (exactSum / exactCnt).toFloat() else if (wSum == 0.0) Float.NaN else (vSum / wSum).toFloat()
    }

    private fun interpolateFlat(
        rx: Float, ry: Float, index: SpatialSampleIndex,
        power: Double, wMode: Int, epsSq: Float
    ): Float {
        var exactSum = 0.0
        var exactCnt = 0
        var wSum = 0.0
        var vSum = 0.0
        val xs = index.relX
        val ys = index.relY
        val rs = index.rssi
        for (i in 0 until index.size) {
            val dx = rx - xs[i]
            val dy = ry - ys[i]
            val d2 = dx * dx + dy * dy
            if (d2 <= epsSq) {
                exactSum += rs[i]
                exactCnt++
            } else if (exactCnt == 0) {
                val w = idwWeight(d2, power, wMode)
                vSum += w * rs[i]
                wSum += w
            }
        }
        return if (exactCnt > 0) (exactSum / exactCnt).toFloat() else if (wSum == 0.0) Float.NaN else (vSum / wSum).toFloat()
    }

    fun computeDeltaGrid(baseline: HeatmapGrid, after: HeatmapGrid, maxDeltaDb: Float = 30f): HeatmapGrid {
        require(maxDeltaDb.isFinite() && maxDeltaDb > 0f) { "maxDeltaDb must be finite and > 0" }
        if (baseline.cols == 0 || baseline.rows == 0 || after.cols == 0 || after.rows == 0) {
            return HeatmapGrid(0, 0, after.cellSize, after.originX, after.originY, FloatArray(0), FloatArray(0), emptyList())
        }
        val size = after.rssiDbm.size
        val delta = FloatArray(size) { Float.NaN }
        val norm = FloatArray(size) { Float.NaN }
        val invSpan = 1f / (2f * maxDeltaDb)
        val aligned = baseline.cols == after.cols && baseline.rows == after.rows &&
            baseline.cellSize == after.cellSize && baseline.originX == after.originX && baseline.originY == after.originY
        for (r in 0 until after.rows) {
            val br = if (aligned) r else floor((after.cellCenterY(r) - baseline.originY) / baseline.cellSize).toInt()
            if (br !in 0 until baseline.rows) continue
            val rowOff = r * after.cols
            val bRowOff = br * baseline.cols
            for (c in 0 until after.cols) {
                val bc = if (aligned) c else floor((after.cellCenterX(c) - baseline.originX) / baseline.cellSize).toInt()
                if (bc !in 0 until baseline.cols) continue
                val idx = rowOff + c
                val b = baseline.rssiDbm[bRowOff + bc]
                val a = after.rssiDbm[idx]
                if (b.isFinite() && a.isFinite()) {
                    val d = (a - b).coerceIn(-maxDeltaDb, maxDeltaDb)
                    delta[idx] = d
                    norm[idx] = ((d + maxDeltaDb) * invSpan).coerceIn(0f, 1f)
                }
            }
        }
        return HeatmapGrid(after.cols, after.rows, after.cellSize, after.originX, after.originY, delta, norm, emptyList())
    }

    fun detectDeadzonesForGrid(
        rssi: FloatArray, cols: Int, rows: Int, ox: Double, oy: Double, config: IdwConfig
    ): List<DeadzoneCluster> = DeadzoneExtractor.detectDeadzones(
        rssi, cols, rows, ox, oy, config, BooleanArray(rssi.size), IntArray(rssi.size)
    )

    private fun weightMode(p: Double): Int = when (p) { 2.0 -> 2; 1.0 -> 1; 4.0 -> 4; else -> 0 }
    private fun idwWeight(d2: Float, p: Double, mode: Int): Double = when (mode) {
        2 -> 1.0 / d2.toDouble()
        1 -> 1.0 / sqrt(d2.toDouble())
        4 -> { val d = d2.toDouble(); 1.0 / (d * d) }
        else -> d2.toDouble().pow(-0.5 * p)
    }
}
