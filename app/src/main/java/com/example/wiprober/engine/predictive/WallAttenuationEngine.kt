package com.example.wiprober.engine.predictive

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.RfBand
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Wall material attenuation presets (dB single-wall loss) for COST-231 multi-wall modeling. */
enum class WallMaterial(val label: String, val lossDb: Float) {
    PLACO("Placo", 3f),
    BRIQUE("Brique", 8f),
    BETON("Béton", 12f),
    METAL_RACK("Rack/Tube Métal", 15f),
    BAC_ACIER("Bac Acier", 20f)
}

/** Floorplan wall segment expressed in world metres. */
data class WallSegment(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val material: WallMaterial = WallMaterial.BETON,
    val lossDbOverride: Float? = null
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

/** Access point placed on a floorplan (`azimuthDeg`: 0° = +X, 90° = +Y). */
data class PlacedAp(
    val id: String,
    val profile: ApProfile,
    val x: Float,
    val y: Float,
    val heightM: Float = 2.8f,
    val azimuthDeg: Float = 0f,
    val band: RfBand = RfBand.GHZ_5,
    val channel: Int? = null,
    val txPowerOverrideDbm: Float? = null,
    val enabled: Boolean = true
) {
    init {
        require(x.isFinite() && y.isFinite() && heightM.isFinite() && azimuthDeg.isFinite()) {
            "PlacedAp coordinates, height, and azimuth must be finite"
        }
    }
}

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
    val pathLossN6: Float = 31f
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
    }
}

/** Predictive RF simulation output grid and KPI summary. */
data class PredictiveResult(
    val grid: HeatmapGrid,
    val totalPoeWatts: Float,
    val coveragePctAboveThreshold: Float,
    val coverageThresholdDbm: Float,
    val meanRssiDbm: Float,
    val coveredCells: Int,
    val totalValidCells: Int,
    val computeTimeMs: Float
)

data class WallExtractionConfig(
    val maxAnalysisDim: Int = 256,
    val edgeThreshold: Int = 140,
    val minLineSupportPx: Int = 14,
    val maxGapPx: Int = 4,
    val minWallLengthM: Float = 0.8f,
    val maxWalls: Int = 120,
    val defaultMaterial: WallMaterial = WallMaterial.BETON
) {
    init {
        require(maxAnalysisDim in 32..512) { "maxAnalysisDim must be in 32..512" }
        require(edgeThreshold in 16..1020) { "edgeThreshold must be in 16..1020" }
        require(minLineSupportPx >= 3) { "minLineSupportPx must be >= 3" }
        require(maxGapPx >= 0) { "maxGapPx must be >= 0" }
        require(minWallLengthM.isFinite() && minWallLengthM > 0f) { "minWallLengthM must be > 0" }
        require(maxWalls in 1..500) { "maxWalls must be in 1..500" }
    }
}

/**
 * Pure-Kotlin COST-231 / ITU-R P.1238 multi-wall predictive RF solver using reusable
 * zero-alloc primitive `FloatArray` backing buffers (`<= 25 ms` budget on `Dispatchers.Default`).
 */
class WallAttenuationEngine(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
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
    ): PredictiveResult = withContext(dispatchers.default) {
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
        val totalPoe = sumPoeWatts(aps)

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
                totalPoeWatts = totalPoe,
                coveragePctAboveThreshold = if (valid > 0) (covered * 100f / valid) else 0f,
                coverageThresholdDbm = config.coverageThresholdDbm,
                meanRssiDbm = if (valid > 0) (sumRssi / valid).toFloat() else Float.NaN,
                coveredCells = covered,
                totalValidCells = valid,
                computeTimeMs = elapsedMs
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
        private const val MAX_IMAGE_PIXELS = 16_000_000L
        private const val ANGLE_BINS = 36
        private val COS_36 = FloatArray(ANGLE_BINS) { cos(it * PI / ANGLE_BINS).toFloat() }
        private val SIN_36 = FloatArray(ANGLE_BINS) { sin(it * PI / ANGLE_BINS).toFloat() }

        /** Converts packed ARGB pixels into BT.601 grayscale bytes without Bitmap allocation. */
        fun argbToLuma(argb: IntArray, width: Int, height: Int): ByteArray {
            require(width >= 3 && height >= 3) { "Image must be at least 3x3" }
            val pixels = width.toLong() * height.toLong()
            require(pixels <= MAX_IMAGE_PIXELS && argb.size.toLong() >= pixels) { "Invalid ARGB buffer size" }
            val out = ByteArray(pixels.toInt())
            for (i in out.indices) {
                val c = argb[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                out[i] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
            }
            return out
        }

        /** Lightweight Sobel + gradient-guided Hough-lite floorplan wall extractor (metres). */
        fun extractWallsFromGrayscale(
            luma: ByteArray,
            width: Int,
            height: Int,
            metersPerPixel: Float,
            config: WallExtractionConfig = WallExtractionConfig()
        ): List<WallSegment> {
            require(width >= 3 && height >= 3) { "Floorplan must be at least 3x3" }
            val pixels = width.toLong() * height.toLong()
            require(pixels <= MAX_IMAGE_PIXELS && luma.size.toLong() >= pixels) { "Invalid grayscale buffer size" }
            require(metersPerPixel.isFinite() && metersPerPixel > 0f) { "metersPerPixel must be finite and > 0" }

            val stride = max(1, max(width, height) / config.maxAnalysisDim)
            val dw = max(3, width / stride)
            val dh = max(3, height / stride)
            val gray = IntArray(dw * dh)
            for (y in 0 until dh) {
                val sy = min(height - 1, y * stride) * width
                val dy = y * dw
                for (x in 0 until dw) gray[dy + x] = luma[sy + min(width - 1, x * stride)].toInt() and 0xFF
            }

            val edgeCap = (dw * dh).coerceAtLeast(16)
            val edgeX = IntArray(edgeCap); val edgeY = IntArray(edgeCap); val edgeBin = IntArray(edgeCap)
            var edgeCount = 0
            val rhoMax = ceil(sqrt((dw * dw + dh * dh).toDouble())).toInt() + 1
            val rhoSpan = rhoMax * 2 + 1
            val acc = IntArray(ANGLE_BINS * rhoSpan)

            for (y in 1 until dh - 1) {
                val r0 = (y - 1) * dw; val r1 = y * dw; val r2 = (y + 1) * dw
                for (x in 1 until dw - 1) {
                    val gx = -gray[r0 + x - 1] + gray[r0 + x + 1] - 2 * gray[r1 + x - 1] + 2 * gray[r1 + x + 1] - gray[r2 + x - 1] + gray[r2 + x + 1]
                    val gy = -gray[r0 + x - 1] - 2 * gray[r0 + x] - gray[r0 + x + 1] + gray[r2 + x - 1] + 2 * gray[r2 + x] + gray[r2 + x + 1]
                    if (abs(gx) + abs(gy) < config.edgeThreshold) continue
                    var deg = atan2(gy.toFloat(), gx.toFloat()) * RAD_TO_DEG
                    if (deg < 0f) deg += 180f
                    val bin = (deg / (180f / ANGLE_BINS)).toInt().coerceIn(0, ANGLE_BINS - 1)
                    edgeX[edgeCount] = x; edgeY[edgeCount] = y; edgeBin[edgeCount] = bin; edgeCount++
                    for (db in -1..1) {
                        val b = (bin + db + ANGLE_BINS) % ANGLE_BINS
                        val rhoIdx = (x * COS_36[b] + y * SIN_36[b]).roundToInt() + rhoMax
                        if (rhoIdx in 0 until rhoSpan) acc[b * rhoSpan + rhoIdx]++
                    }
                }
            }
            if (edgeCount == 0) return emptyList()

            val scaleM = stride * metersPerPixel
            val walls = ArrayList<WallSegment>(min(config.maxWalls, 32))
            val proj = FloatArray(edgeCount)
            for (b in 0 until ANGLE_BINS) {
                val bOff = b * rhoSpan
                val cosA = COS_36[b]; val sinA = SIN_36[b]
                for (ri in 1 until rhoSpan - 1) {
                    if (walls.size >= config.maxWalls) return walls
                    val votes = acc[bOff + ri]
                    if (votes < config.minLineSupportPx || votes < acc[bOff + ri - 1] || votes < acc[bOff + ri + 1]) continue
                    val targetRho = ri - rhoMax
                    var pCount = 0
                    for (i in 0 until edgeCount) {
                        val db = abs(edgeBin[i] - b)
                        if (db > 1 && db < ANGLE_BINS - 1) continue
                        val rho = edgeX[i] * cosA + edgeY[i] * sinA
                        if (abs(rho - targetRho) <= 1.25f) {
                            proj[pCount++] = -edgeX[i] * sinA + edgeY[i] * cosA
                        }
                    }
                    if (pCount < config.minLineSupportPx) continue
                    proj.sort(0, pCount)
                    var startT = proj[0]; var prevT = proj[0]
                    for (i in 1..pCount) {
                        val breakRun = i == pCount || (proj[i] - prevT) > config.maxGapPx
                        if (breakRun) {
                            if ((prevT - startT) * scaleM >= config.minWallLengthM) {
                                val x1 = (targetRho * cosA - startT * sinA) * scaleM
                                val y1 = (targetRho * sinA + startT * cosA) * scaleM
                                val x2 = (targetRho * cosA - prevT * sinA) * scaleM
                                val y2 = (targetRho * sinA + prevT * cosA) * scaleM
                                walls += WallSegment(x1, y1, x2, y2, config.defaultMaterial)
                                if (walls.size >= config.maxWalls) return walls
                            }
                            if (i < pCount) startT = proj[i]
                        }
                        if (i < pCount) prevT = proj[i]
                    }
                }
            }
            return walls
        }

        private fun sumPoeWatts(aps: List<PlacedAp>): Float {
            var total = 0f
            for (i in aps.indices) if (aps[i].enabled) total += aps[i].profile.maxPoeWatts
            return total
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
