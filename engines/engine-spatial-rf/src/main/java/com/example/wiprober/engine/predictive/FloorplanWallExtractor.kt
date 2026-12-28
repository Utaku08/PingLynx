package com.example.wiprober.engine.predictive

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Parameters for lightweight Sobel + Hough-lite floorplan wall vectorization. */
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

/** Pure-JVM grayscale floorplan wall extractor (zero Bitmap/Android imports). */
internal object FloorplanWallExtractor {
    private const val RAD_TO_DEG = 57.29578f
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
        val edgeX = IntArray(edgeCap)
        val edgeY = IntArray(edgeCap)
        val edgeBin = IntArray(edgeCap)
        var edgeCount = 0
        val rhoMax = ceil(sqrt((dw * dw + dh * dh).toDouble())).toInt() + 1
        val rhoSpan = rhoMax * 2 + 1
        val acc = IntArray(ANGLE_BINS * rhoSpan)

        for (y in 1 until dh - 1) {
            val r0 = (y - 1) * dw
            val r1 = y * dw
            val r2 = (y + 1) * dw
            for (x in 1 until dw - 1) {
                val gx = -gray[r0 + x - 1] + gray[r0 + x + 1] - 2 * gray[r1 + x - 1] + 2 * gray[r1 + x + 1] - gray[r2 + x - 1] + gray[r2 + x + 1]
                val gy = -gray[r0 + x - 1] - 2 * gray[r0 + x] - gray[r0 + x + 1] + gray[r2 + x - 1] + 2 * gray[r2 + x] + gray[r2 + x + 1]
                if (abs(gx) + abs(gy) < config.edgeThreshold) continue
                var deg = atan2(gy.toFloat(), gx.toFloat()) * RAD_TO_DEG
                if (deg < 0f) deg += 180f
                val bin = (deg / (180f / ANGLE_BINS)).toInt().coerceIn(0, ANGLE_BINS - 1)
                edgeX[edgeCount] = x
                edgeY[edgeCount] = y
                edgeBin[edgeCount] = bin
                edgeCount++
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
            val cosA = COS_36[b]
            val sinA = SIN_36[b]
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
                var startT = proj[0]
                var prevT = proj[0]
                for (i in 1..pCount) {
                    val breakRun = i == pCount || (proj[i] - prevT) > config.maxGapPx
                    if (breakRun) {
                        if ((prevT - startT) * scaleM >= config.minWallLengthM) {
                            val x1 = (targetRho * cosA - startT * sinA) * scaleM
                            val y1 = (targetRho * sinA + startT * cosA) * scaleM
                            val x2 = (targetRho * cosA - prevT * sinA) * scaleM
                            val y2 = (targetRho * sinA + prevT * cosA) * scaleM
                            walls += WallSegment(x1, y1, x2, y2, config.defaultMaterial, source = WallSource.AUTO_PLAN)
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
}
