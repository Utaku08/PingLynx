package com.example.wiprober.mapper.engine.tracking

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

/** Per-frame optical flow estimate returned once per processed frame. */
data class OpticalFlowResult(
    val forwardM: Double,
    val lateralM: Double,
    val rawFlowPx: Float,
    val meanLuma: Float,
    val lumaVariance: Float,
    val inlierRatio: Float,
    val validCount: Int,
    val health: ProviderHealth,
    val reason: TrackingFallbackReason?
)

/**
 * Pure JVM-testable, zero-allocation optical flow kernel on a 160x120 Y-plane luma buffer.
 * Combines coarse block-matching SAD search with 2-iteration sub-pixel Lucas-Kanade refinement.
 */
class OpticalFlowKernel {
    var prevLuma = ByteArray(FRAME_SIZE); private set
    var currLuma = ByteArray(FRAME_SIZE); private set

    private val flowDx = FloatArray(MAX_ANCHORS)
    private val flowDy = FloatArray(MAX_ANCHORS)
    private val scratchSort = FloatArray(MAX_ANCHORS)
    private var hasPrev = false
    private var metersPerPixel = DEFAULT_METERS_PER_PIXEL
    private var accumPdrM = 0.0
    private var accumVisualPx = 0.0

    /** Downsamples YUV_420_888 Y-plane directly into [currLuma] with zero Bitmap/ByteArray allocations. */
    fun downsampleYPlane(yBuffer: ByteBuffer, srcW: Int, srcH: Int, rowStride: Int, pixelStride: Int) {
        if (srcW <= 0 || srcH <= 0 || rowStride <= 0 || pixelStride <= 0) return
        val limit = yBuffer.limit()
        var dstIdx = 0
        for (y in 0 until FRAME_H) {
            val srcRow = (y * srcH) / FRAME_H * rowStride
            for (x in 0 until FRAME_W) {
                val srcIdx = srcRow + ((x * srcW) / FRAME_W) * pixelStride
                currLuma[dstIdx++] = if (srcIdx in 0 until limit) yBuffer.get(srcIdx) else 0
            }
        }
    }

    /** Computes optical flow against previous frame, derotates yaw using [deltaYawRad], and swaps buffers. */
    fun processCurrentFrame(deltaYawRad: Double): OpticalFlowResult {
        var sum = 0L
        var sumSq = 0L
        for (i in 0 until FRAME_SIZE) {
            val v = currLuma[i].toInt() and 0xFF
            sum += v
            sumSq += (v * v).toLong()
        }
        val mean = sum.toFloat() / FRAME_SIZE
        val variance = (sumSq.toFloat() / FRAME_SIZE - mean * mean).coerceAtLeast(0f)
        if (mean < LOW_LIGHT_LUMA) {
            hasPrev = false
            return OpticalFlowResult(0.0, 0.0, 0f, mean, variance, 0f, 0, ProviderHealth.LOW_LIGHT, TrackingFallbackReason.VIO_LOW_LIGHT)
        }
        if (variance < LOW_TEXTURE_VAR) {
            swapBuffers()
            hasPrev = true
            return OpticalFlowResult(0.0, 0.0, 0f, mean, variance, 0f, 0, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.VIO_LOW_TEXTURE)
        }
        if (!hasPrev) {
            swapBuffers()
            hasPrev = true
            return OpticalFlowResult(0.0, 0.0, 0f, mean, variance, 0f, 0, ProviderHealth.INITIALIZING, null)
        }

        var valid = 0
        for (r in 0 until GRID_ROWS) {
            val cy = MARGIN_Y + r * STEP_Y
            for (c in 0 until GRID_COLS) {
                val cx = MARGIN_X + c * STEP_X
                if (!hasGradientEnergy(cx, cy)) continue
                var bestDx = 0
                var bestDy = 0
                var bestSad = Int.MAX_VALUE
                var dy = -SEARCH_RADIUS
                while (dy <= SEARCH_RADIUS) {
                    var dx = -SEARCH_RADIUS
                    while (dx <= SEARCH_RADIUS) {
                        val sad = patchSad(cx, cy, dx, dy)
                        if (sad < bestSad) { bestSad = sad; bestDx = dx; bestDy = dy }
                        dx += 2
                    }
                    dy += 2
                }
                val baseDx = bestDx
                val baseDy = bestDy
                for (ry in -1..1) for (rx in -1..1) {
                    val cdx = baseDx + rx
                    val cdy = baseDy + ry
                    if (cdx in -SEARCH_RADIUS..SEARCH_RADIUS && cdy in -SEARCH_RADIUS..SEARCH_RADIUS) {
                        val sad = patchSad(cx, cy, cdx, cdy)
                        if (sad < bestSad) { bestSad = sad; bestDx = cdx; bestDy = cdy }
                    }
                }
                var subDx = bestDx.toFloat()
                var subDy = bestDy.toFloat()
                for (iter in 0 until 2) {
                    var gxx = 0f; var gyy = 0f; var gxy = 0f; var bx = 0f; var by = 0f
                    for (py in -PATCH_RADIUS..PATCH_RADIUS) {
                        val row = (cy + py) * FRAME_W
                        for (px in -PATCH_RADIUS..PATCH_RADIUS) {
                            val idx = row + cx + px
                            val ix = ((prevLuma[idx + 1].toInt() and 0xFF) - (prevLuma[idx - 1].toInt() and 0xFF)) * 0.5f
                            val iy = ((prevLuma[idx + FRAME_W].toInt() and 0xFF) - (prevLuma[idx - FRAME_W].toInt() and 0xFF)) * 0.5f
                            val it = sampleCurrBilinear(cx + px + subDx, cy + py + subDy) - (prevLuma[idx].toInt() and 0xFF)
                            gxx += ix * ix; gyy += iy * iy; gxy += ix * iy
                            bx -= ix * it; by -= iy * it
                        }
                    }
                    val det = gxx * gyy - gxy * gxy
                    if (det < 10f) break
                    val sx = (gyy * bx - gxy * by) / det
                    val sy = (gxx * by - gxy * bx) / det
                    if (!sx.isFinite() || !sy.isFinite() || abs(sx) > 2f || abs(sy) > 2f) break
                    subDx += sx
                    subDy += sy
                }
                if (abs(subDx) <= SEARCH_RADIUS + 1.5f && abs(subDy) <= SEARCH_RADIUS + 1.5f) {
                    flowDx[valid] = subDx
                    flowDy[valid] = subDy
                    valid++
                }
            }
        }
        swapBuffers()
        if (valid < MIN_VALID_ANCHORS) {
            return OpticalFlowResult(0.0, 0.0, 0f, mean, variance, 0f, valid, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.VIO_TRACKING_LOST)
        }
        val medDx = medianInPlace(flowDx, valid)
        val medDy = medianInPlace(flowDy, valid)
        var inliers = 0
        for (i in 0 until valid) {
            val ddx = flowDx[i] - medDx
            val ddy = flowDy[i] - medDy
            if (ddx * ddx + ddy * ddy <= INLIER_RADIUS_SQ) inliers++
        }
        val inlierRatio = inliers.toFloat() / valid
        if (inlierRatio < MIN_INLIER_RATIO) {
            return OpticalFlowResult(0.0, 0.0, 0f, mean, variance, inlierRatio, valid, ProviderHealth.TRACKING_LOST, TrackingFallbackReason.VIO_TRACKING_LOST)
        }
        val transDx = medDx - (deltaYawRad * FOCAL_LENGTH_PX).toFloat()
        val transDy = medDy
        val rawFlowPx = hypot(transDx.toDouble(), transDy.toDouble()).toFloat()
        val forwardM = (transDy * metersPerPixel).coerceIn(-MAX_FRAME_DISP_M, MAX_FRAME_DISP_M)
        val lateralM = (-transDx * metersPerPixel).coerceIn(-MAX_FRAME_DISP_M, MAX_FRAME_DISP_M)
        return OpticalFlowResult(forwardM, lateralM, rawFlowPx, mean, variance, inlierRatio, valid, ProviderHealth.TRACKING, null)
    }

    /** Refines metric scale (m/px) against accumulated PDR step distance. */
    fun updateScaleFromPdr(pdrDeltaDistanceM: Double, visualDeltaPx: Float) {
        if (pdrDeltaDistanceM > 0.0 && pdrDeltaDistanceM.isFinite()) accumPdrM += pdrDeltaDistanceM
        if (visualDeltaPx > 0.5f && visualDeltaPx.isFinite()) accumVisualPx += visualDeltaPx
        if (accumPdrM >= 1.5 && accumVisualPx >= 20.0) {
            metersPerPixel = 0.7 * metersPerPixel + 0.3 * (accumPdrM / accumVisualPx).coerceIn(0.001, 0.05)
            accumPdrM = 0.0
            accumVisualPx = 0.0
        }
    }

    fun reset() { hasPrev = false; accumPdrM = 0.0; accumVisualPx = 0.0 }

    private fun hasGradientEnergy(cx: Int, cy: Int): Boolean {
        var energy = 0
        for (py in -PATCH_RADIUS..PATCH_RADIUS step 2) {
            val row = (cy + py) * FRAME_W
            for (px in -PATCH_RADIUS..PATCH_RADIUS step 2) {
                val idx = row + cx + px
                val gx = (prevLuma[idx + 1].toInt() and 0xFF) - (prevLuma[idx - 1].toInt() and 0xFF)
                val gy = (prevLuma[idx + FRAME_W].toInt() and 0xFF) - (prevLuma[idx - FRAME_W].toInt() and 0xFF)
                energy += gx * gx + gy * gy
            }
        }
        return energy >= MIN_GRADIENT_ENERGY
    }

    private fun patchSad(cx: Int, cy: Int, dx: Int, dy: Int): Int {
        var sad = 0
        for (py in -PATCH_RADIUS..PATCH_RADIUS) {
            val pRow = (cy + py) * FRAME_W
            val cRow = (cy + py + dy) * FRAME_W
            for (px in -PATCH_RADIUS..PATCH_RADIUS) {
                sad += abs((prevLuma[pRow + cx + px].toInt() and 0xFF) - (currLuma[cRow + cx + px + dx].toInt() and 0xFF))
            }
        }
        return sad
    }

    private fun sampleCurrBilinear(x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, (FRAME_W - 2).toFloat())
        val cy = y.coerceIn(0f, (FRAME_H - 2).toFloat())
        val ix = floor(cx).toInt()
        val iy = floor(cy).toInt()
        val fx = cx - ix
        val fy = cy - iy
        val row = iy * FRAME_W + ix
        val p00 = currLuma[row].toInt() and 0xFF
        val p10 = currLuma[row + 1].toInt() and 0xFF
        val p01 = currLuma[row + FRAME_W].toInt() and 0xFF
        val p11 = currLuma[row + FRAME_W + 1].toInt() and 0xFF
        return (p00 * (1f - fx) + p10 * fx) * (1f - fy) + (p01 * (1f - fx) + p11 * fx) * fy
    }

    private fun medianInPlace(src: FloatArray, count: Int): Float {
        for (i in 0 until count) scratchSort[i] = src[i]
        for (i in 1 until count) {
            val key = scratchSort[i]
            var j = i - 1
            while (j >= 0 && scratchSort[j] > key) { scratchSort[j + 1] = scratchSort[j]; j-- }
            scratchSort[j + 1] = key
        }
        return if (count and 1 == 1) scratchSort[count / 2] else 0.5f * (scratchSort[count / 2 - 1] + scratchSort[count / 2])
    }

    private fun swapBuffers() { val tmp = prevLuma; prevLuma = currLuma; currLuma = tmp }

    companion object {
        const val FRAME_W = 160
        const val FRAME_H = 120
        const val FRAME_SIZE = FRAME_W * FRAME_H
        private const val GRID_COLS = 7
        private const val GRID_ROWS = 5
        private const val MAX_ANCHORS = GRID_COLS * GRID_ROWS
        private const val PATCH_RADIUS = 3
        private const val SEARCH_RADIUS = 6
        private const val MARGIN_X = 24
        private const val MARGIN_Y = 18
        private const val STEP_X = (FRAME_W - 2 * MARGIN_X) / (GRID_COLS - 1)
        private const val STEP_Y = (FRAME_H - 2 * MARGIN_Y) / (GRID_ROWS - 1)
        private const val LOW_LIGHT_LUMA = 28f
        private const val LOW_TEXTURE_VAR = 36f
        private const val MIN_GRADIENT_ENERGY = 220
        private const val MIN_VALID_ANCHORS = 6
        private const val INLIER_RADIUS_SQ = 2.25f
        private const val MIN_INLIER_RATIO = 0.4f
        private const val FOCAL_LENGTH_PX = 140f
        private const val DEFAULT_METERS_PER_PIXEL = 0.0085
        private const val MAX_FRAME_DISP_M = 1.2
    }
}
