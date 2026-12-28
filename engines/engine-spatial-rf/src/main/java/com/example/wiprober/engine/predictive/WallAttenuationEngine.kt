package com.example.wiprober.engine.predictive

import com.example.wiprober.JsonModel
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.RfBand
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Wall material attenuation presets (dB single-wall loss) for COST-231 multi-wall modeling. */
@JsonModel
enum class WallMaterial(val label: String, val lossDb: Float) {
    PLACO("Placo", 3f),
    BRIQUE("Brique", 8f),
    BETON("Béton", 12f),
    METAL_RACK("Rack/Tube Métal", 15f),
    BAC_ACIER("Bac Acier", 20f)
}

/** Origin of a detected or manually authored wall segment. */
@JsonModel
enum class WallSource { AUTO_PLAN, ARCORE, RF_DROP, MANUAL }

/** Floorplan wall segment expressed in world metres. */
@JsonModel
data class WallSegment(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val material: WallMaterial = WallMaterial.BETON,
    val lossDbOverride: Float? = null,
    val source: WallSource = WallSource.MANUAL
) {
    val effectiveLossDb: Float get() = lossDbOverride ?: material.lossDb

    init {
        require(x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite()) {
            "WallSegment coordinates must be finite"
        }
        require(effectiveLossDb.isFinite() && effectiveLossDb in 0f..60f) {
            "WallSegment loss must be finite and in 0..60 dB"
        }
    }
}

@JsonModel
data class PredictiveConfig(
    val cellSizeM: Double = 0.5,
    val receiverHeightM: Float = 1.2f,
    val enforceEtsiBelgium: Boolean = true,
    val minDbm: Float = -95f,
    val maxDbm: Float = -30f,
    val coverageThresholdDbm: Float = -65f,
    val maxGridCells: Int = 16_384,
    val pathLossN24: Float = 28f,
    val pathLossN5: Float = 30f,
    val pathLossN6: Float = 31f,
    val poeHeadroomPercent: Float = 20f
) {
    init {
        require(cellSizeM.isFinite() && cellSizeM > 0.0) { "cellSizeM must be finite and > 0" }
        require(receiverHeightM.isFinite()) { "receiverHeightM must be finite" }
        require(minDbm.isFinite() && maxDbm.isFinite() && minDbm < maxDbm) { "minDbm must be < maxDbm" }
        require(coverageThresholdDbm.isFinite()) { "coverageThresholdDbm must be finite" }
        require(maxGridCells in 64..250_000) { "maxGridCells must be in 64..250_000" }
        require(pathLossN24.isFinite() && pathLossN24 > 0f) { "pathLossN24 must be > 0" }
        require(pathLossN5.isFinite() && pathLossN5 > 0f) { "pathLossN5 must be > 0" }
        require(pathLossN6.isFinite() && pathLossN6 > 0f) { "pathLossN6 must be > 0" }
        require(poeHeadroomPercent.isFinite() && poeHeadroomPercent in 0f..100f) { "poeHeadroomPercent must be in 0..100" }
    }
}

/** Predictive RF simulation output grid, `% >= -65 dBm` KPI, and PoE BOM summary. */
data class PredictiveResult(
    val grid: HeatmapGrid,
    val totalPoeWatts: Float,
    val coveragePctAboveThreshold: Float,
    val coverageThresholdDbm: Float,
    val meanRssiDbm: Float,
    val coveredCells: Int,
    val totalValidCells: Int,
    val computeTimeMs: Float,
    val poeBom: PoeBomSummary = PoeBomSummary()
)

/**
 * Pure-JVM COST-231 / ITU-R P.1238 multi-wall predictive RF solver using reusable
 * zero-alloc primitive `FloatArray` backing buffers (`<= 25 ms` budget for 12 APs on `Dispatchers.Default`).
 */
class WallAttenuationEngine(
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val bufLock = Any()
    private var rssiBuf = FloatArray(0)
    private var normBuf = FloatArray(0)
    private var wx1 = FloatArray(0)
    private var wy1 = FloatArray(0)
    private var wx2 = FloatArray(0)
    private var wy2 = FloatArray(0)
    private var wLoss = FloatArray(0)
    private var wMinX = FloatArray(0)
    private var wMaxX = FloatArray(0)
    private var wMinY = FloatArray(0)
    private var wMaxY = FloatArray(0)

    suspend fun solve(
        bounds: HeatmapBounds,
        aps: List<PlacedAp>,
        walls: List<WallSegment>,
        config: PredictiveConfig = PredictiveConfig()
    ): PredictiveResult = withContext(computeDispatcher) {
        val t0 = System.nanoTime()
        val spanX = max(config.cellSizeM, bounds.maxX - bounds.minX)
        val spanY = max(config.cellSizeM, bounds.maxY - bounds.minY)
        var cellSize = config.cellSizeM
        var cols = max(1, ceil(spanX / cellSize).toInt())
        var rows = max(1, ceil(spanY / cellSize).toInt())
        if (cols.toLong() * rows.toLong() > config.maxGridCells) {
            val scale = sqrt((cols.toDouble() * rows.toDouble()) / config.maxGridCells.toDouble())
            cellSize *= scale
            cols = max(1, ceil(spanX / cellSize).toInt())
            rows = max(1, ceil(spanY / cellSize).toInt())
        }
        val size = cols * rows
        val bom = PoeBomPlanner.compute(aps, config.poeHeadroomPercent)

        val ctx = currentCoroutineContext()
        synchronized(bufLock) {
            ensureBuffers(size, walls.size)
            for (i in 0 until size) rssiBuf[i] = Float.NEGATIVE_INFINITY
            val wallCount = packWalls(walls)
            val cs = cellSize.toFloat()
            val ox = bounds.minX.toFloat()
            val oy = bounds.minY.toFloat()

            for (a in aps.indices) {
                val ap = aps[a]
                if (!ap.enabled) continue
                val spec = ap.profile.radioFor(ap.band) ?: continue
                val eirp = ap.profile.effectiveEirpDbm(
                    ap.band, config.enforceEtsiBelgium, ap.channel, ap.txPowerOverrideDbm
                ) ?: continue
                val fMhz = channelCenterFreqMhz(ap.band, ap.channel)
                val l0 = 20f * log10(fMhz) - 28f
                val n = when (ap.band) {
                    RfBand.GHZ_2_4 -> config.pathLossN24
                    RfBand.GHZ_5 -> config.pathLossN5
                    RfBand.GHZ_6 -> config.pathLossN6
                    RfBand.UNKNOWN -> config.pathLossN5
                }
                val nHalfLn10 = (n / LN10_F) * 0.5f
                val dz = ap.heightM - config.receiverHeightM
                val dzSq = dz * dz
                val isDir = ap.profile.pattern == AntennaPattern.DIRECTIONAL && spec.horizontalBeamwidthDeg < 359f
                val invBw = 1f / spec.horizontalBeamwidthDeg
                val f2b = if (ap.profile.frontToBackRatioDb > 0f) ap.profile.frontToBackRatioDb else DEFAULT_F2B_DB
                val ax = ap.x
                val ay = ap.y

                for (r in 0 until rows) {
                    ctx.ensureActive()
                    val cy = oy + (r + 0.5f) * cs
                    val dy = cy - ay
                    val dySq = dy * dy
                    val rMinY = min(ay, cy)
                    val rMaxY = max(ay, cy)
                    val rowOff = r * cols
                    for (c in 0 until cols) {
                        val cx = ox + (c + 0.5f) * cs
                        val dx = cx - ax
                        val dSq = max(1f, dx * dx + dySq + dzSq)
                        val pathLoss = l0 + nHalfLn10 * ln(dSq)
                        var rollOff = 0f
                        if (isDir && (dx != 0f || dy != 0f)) {
                            val angleDiff = wrapDeg(atan2(dy, dx) * RAD_TO_DEG - ap.azimuthDeg)
                            val ratio = angleDiff * invBw
                            rollOff = min(12f * ratio * ratio, f2b)
                        }
                        var wallLoss = 0f
                        if (wallCount > 0) {
                            val rMinX = min(ax, cx)
                            val rMaxX = max(ax, cx)
                            for (k in 0 until wallCount) {
                                if (wMaxX[k] < rMinX || wMinX[k] > rMaxX || wMaxY[k] < rMinY || wMinY[k] > rMaxY) continue
                                if (segmentsIntersect(ax, ay, cx, cy, wx1[k], wy1[k], wx2[k], wy2[k])) {
                                    wallLoss += wLoss[k]
                                }
                            }
                        }
                        val rssi = eirp - pathLoss - rollOff - wallLoss
                        val idx = rowOff + c
                        if (rssi > rssiBuf[idx]) rssiBuf[idx] = rssi
                    }
                }
            }

            val invSpan = 1f / (config.maxDbm - config.minDbm)
            var valid = 0
            var covered = 0
            var sumRssi = 0.0
            for (i in 0 until size) {
                val v = rssiBuf[i]
                if (!v.isFinite()) {
                    rssiBuf[i] = Float.NaN
                    normBuf[i] = Float.NaN
                    continue
                }
                valid++
                sumRssi += v
                if (v >= config.coverageThresholdDbm) covered++
                normBuf[i] = ((v - config.minDbm) * invSpan).coerceIn(0f, 1f)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000f
            val grid = HeatmapGrid(
                cols = cols, rows = rows, cellSize = cellSize,
                originX = bounds.minX, originY = bounds.minY,
                rssiDbm = rssiBuf.copyOf(size), normalized = normBuf.copyOf(size),
                deadzones = emptyList(), version = 0L, computeTimeMs = elapsedMs
            )
            PredictiveResult(
                grid = grid,
                totalPoeWatts = bom.totalPoeWatts,
                coveragePctAboveThreshold = if (valid > 0) (covered * 100f / valid) else 0f,
                coverageThresholdDbm = config.coverageThresholdDbm,
                meanRssiDbm = if (valid > 0) (sumRssi / valid).toFloat() else Float.NaN,
                coveredCells = covered,
                totalValidCells = valid,
                computeTimeMs = elapsedMs,
                poeBom = bom
            )
        }
    }

    private fun ensureBuffers(cellCount: Int, wallCount: Int) {
        if (rssiBuf.size < cellCount) {
            rssiBuf = FloatArray(cellCount)
            normBuf = FloatArray(cellCount)
        }
        if (wx1.size < wallCount) {
            wx1 = FloatArray(wallCount); wy1 = FloatArray(wallCount)
            wx2 = FloatArray(wallCount); wy2 = FloatArray(wallCount)
            wLoss = FloatArray(wallCount)
            wMinX = FloatArray(wallCount); wMaxX = FloatArray(wallCount)
            wMinY = FloatArray(wallCount); wMaxY = FloatArray(wallCount)
        }
    }

    private fun packWalls(walls: List<WallSegment>): Int {
        for (i in walls.indices) {
            val w = walls[i]
            wx1[i] = w.x1; wy1[i] = w.y1; wx2[i] = w.x2; wy2[i] = w.y2
            wLoss[i] = w.effectiveLossDb
            wMinX[i] = min(w.x1, w.x2); wMaxX[i] = max(w.x1, w.x2)
            wMinY[i] = min(w.y1, w.y2); wMaxY[i] = max(w.y1, w.y2)
        }
        return walls.size
    }

    companion object {
        private const val LN10_F = 2.3025851f
        private const val RAD_TO_DEG = 57.29578f
        private const val DEFAULT_F2B_DB = 20f

        /** Delegates to [FloorplanWallExtractor.argbToLuma] for pure-JVM compatibility. */
        fun argbToLuma(argb: IntArray, width: Int, height: Int): ByteArray =
            FloorplanWallExtractor.argbToLuma(argb, width, height)

        /** Delegates to [FloorplanWallExtractor.extractWallsFromGrayscale] for pure-JVM compatibility. */
        fun extractWallsFromGrayscale(
            luma: ByteArray,
            width: Int,
            height: Int,
            metersPerPixel: Float,
            config: WallExtractionConfig = WallExtractionConfig()
        ): List<WallSegment> = FloorplanWallExtractor.extractWallsFromGrayscale(luma, width, height, metersPerPixel, config)

        /** Detects a sudden RF attenuation drop (>= 10 dB over < 1.5 m) and emits a perpendicular wall segment. */
        fun detectRfDropWall(
            prevX: Double,
            prevY: Double,
            prevRssi: Int,
            curX: Double,
            curY: Double,
            curRssi: Int
        ): WallSegment? {
            if (!prevX.isFinite() || !prevY.isFinite() || !curX.isFinite() || !curY.isFinite()) return null
            val dx = curX - prevX
            val dy = curY - prevY
            val dist = kotlin.math.hypot(dx, dy)
            val dropDb = prevRssi - curRssi
            if (dist !in 0.15..1.5 || dropDb < 10) return null
            val mx = ((prevX + curX) * 0.5).toFloat()
            val my = ((prevY + curY) * 0.5).toFloat()
            val nx = (-dy / dist).toFloat()
            val ny = (dx / dist).toFloat()
            val mat = when {
                dropDb >= 18 -> WallMaterial.BAC_ACIER
                dropDb >= 14 -> WallMaterial.METAL_RACK
                else -> WallMaterial.BETON
            }
            return WallSegment(
                x1 = mx - nx,
                y1 = my - ny,
                x2 = mx + nx,
                y2 = my + ny,
                material = mat,
                lossDbOverride = dropDb.toFloat().coerceIn(10f, 35f),
                source = WallSource.RF_DROP
            )
        }

        private fun channelCenterFreqMhz(band: RfBand, channel: Int?): Float = when (band) {
            RfBand.GHZ_2_4 -> if (channel == null) 2437f else if (channel == 14) 2484f else 2407f + channel * 5f
            RfBand.GHZ_5 -> if (channel == null) 5220f else 5000f + channel * 5f
            RfBand.GHZ_6 -> if (channel == null) 6175f else if (channel == 2) 5935f else 5950f + channel * 5f
            RfBand.UNKNOWN -> 5220f
        }

        private fun wrapDeg(deg: Float): Float {
            var d = deg % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }

        private fun segmentsIntersect(
            ax: Float, ay: Float, bx: Float, by: Float,
            cx: Float, cy: Float, dx: Float, dy: Float
        ): Boolean {
            val abx = bx - ax; val aby = by - ay
            val cdx = dx - cx; val cdy = dy - cy
            val o1 = abx * (cy - ay) - aby * (cx - ax)
            val o2 = abx * (dy - ay) - aby * (dx - ax)
            if ((o1 > 0f && o2 > 0f) || (o1 < 0f && o2 < 0f)) return false
            val o3 = cdx * (ay - cy) - cdy * (ax - cx)
            val o4 = cdx * (by - cy) - cdy * (bx - cx)
            return !((o3 > 0f && o4 > 0f) || (o3 < 0f && o4 < 0f))
        }
    }
}
