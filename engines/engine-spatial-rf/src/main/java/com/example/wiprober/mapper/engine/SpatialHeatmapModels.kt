package com.example.wiprober.mapper.engine

import com.example.wiprober.JsonModel
import java.util.Arrays
import kotlin.math.floor
import kotlin.math.min

/** Positioned signal measurement used for IDW heatmap interpolation. */
@JsonModel
data class HeatmapSample(val x: Double, val y: Double, val rssiDbm: Double)

/** Axis-aligned spatial bounds for the interpolated grid. */
@JsonModel
data class HeatmapBounds(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
    init {
        require(minX.isFinite() && minY.isFinite() && maxX.isFinite() && maxY.isFinite()) {
            "HeatmapBounds coordinates must be finite"
        }
        require(minX <= maxX && minY <= maxY) {
            "HeatmapBounds must satisfy minX <= maxX and minY <= maxY"
        }
    }
}

/** Tuning parameters for IDW interpolation, live dirty tiles, and deadzone clustering. */
@JsonModel
data class IdwConfig(
    val cellSize: Double = 1.0,
    val power: Double = 2.0,
    val minDbm: Double = -90.0,
    val maxDbm: Double = -35.0,
    val deadzoneThresholdDbm: Double = -75.0,
    val maxRadius: Double? = null,
    val epsilon: Double = 1e-6,
    val maxGridCells: Int = 250_000,
    val tileSizeCells: Int = 16,
    val minEmitIntervalMs: Long = 120L,
    val liveInfluenceRadius: Double = 12.0,
    val clusterRadiusM: Double = 0.0,
    val maxInterpolationRadiusM: Double? = DEFAULT_MAX_INTERPOLATION_RADIUS_M
) {
    init {
        require(cellSize.isFinite() && cellSize > 0.0) { "cellSize must be finite and > 0" }
        require(power.isFinite() && power > 0.0) { "power must be finite and > 0" }
        require(minDbm.isFinite() && maxDbm.isFinite() && minDbm < maxDbm) { "minDbm must be < maxDbm and both finite" }
        require(deadzoneThresholdDbm.isFinite()) { "deadzoneThresholdDbm must be finite" }
        require(maxRadius == null || (maxRadius.isFinite() && maxRadius > 0.0)) { "maxRadius must be null or > 0" }
        require(epsilon.isFinite() && epsilon > 0.0) { "epsilon must be finite and > 0" }
        require(maxGridCells > 0) { "maxGridCells must be > 0" }
        require(tileSizeCells in 4..64) { "tileSizeCells must be in 4..64" }
        require(minEmitIntervalMs >= 0L) { "minEmitIntervalMs must be >= 0" }
        require(liveInfluenceRadius.isFinite() && liveInfluenceRadius > 0.0) { "liveInfluenceRadius must be > 0" }
        require(clusterRadiusM.isFinite() && clusterRadiusM >= 0.0) { "clusterRadiusM must be finite and >= 0" }
        require(maxInterpolationRadiusM == null || (maxInterpolationRadiusM.isFinite() && maxInterpolationRadiusM > 0.0)) {
            "maxInterpolationRadiusM must be null or > 0"
        }
    }

    fun effectiveMaxRadius(): Double? = maxRadius ?: maxInterpolationRadiusM

    companion object {
        const val DEFAULT_MAX_INTERPOLATION_RADIUS_M = 12.0

        fun fromSettings(settings: MapperSettings, cellSize: Double = settings.idwCellSizeM): IdwConfig = IdwConfig(
            cellSize = cellSize,
            power = settings.idwPowerP,
            minDbm = settings.heatmapMinDbm.toDouble(),
            maxDbm = settings.heatmapMaxDbm.toDouble(),
            deadzoneThresholdDbm = settings.deadzoneThresholdDbm.toDouble(),
            clusterRadiusM = settings.apClusterRadiusM,
            maxInterpolationRadiusM = settings.idwMaskRadiusM
        )
    }
}

/** Immutable flat-buffer interpolated dBm grid, normalized `[0f..1f]` grid, and deadzones. */
class HeatmapGrid(
    override val cols: Int,
    override val rows: Int,
    val cellSize: Double,
    val originX: Double,
    val originY: Double,
    val rssiDbm: FloatArray,
    val normalized: FloatArray,
    val deadzones: List<DeadzoneCluster>,
    val version: Long = 0L,
    val computeTimeMs: Float = 0f
) : RfGridView {
    fun rssiAt(col: Int, row: Int): Double = rssiDbm[row * cols + col].toDouble()
    override fun rssiFloatAt(col: Int, row: Int): Float = rssiDbm[row * cols + col]
    fun normalizedAt(col: Int, row: Int): Float = normalized[row * cols + col]
    override fun cellCenterX(col: Int): Double = originX + (col + 0.5) * cellSize
    override fun cellCenterY(row: Int): Double = originY + (row + 0.5) * cellSize

    override fun equals(other: Any?): Boolean =
        this === other || (other is HeatmapGrid && cols == other.cols && rows == other.rows &&
            cellSize == other.cellSize && originX == other.originX && originY == other.originY &&
            version == other.version && rssiDbm.contentEquals(other.rssiDbm) &&
            normalized.contentEquals(other.normalized) && deadzones == other.deadzones)

    override fun hashCode(): Int {
        var r = cols
        r = 31 * r + rows
        r = 31 * r + cellSize.hashCode()
        r = 31 * r + rssiDbm.contentHashCode()
        r = 31 * r + deadzones.hashCode()
        return r
    }
}

/** Zero-allocation primitive open-addressing spatial hash storing sample coords relative to origin. */
internal class SpatialSampleIndex(val bucketSize: Float, initialCap: Int = 128) {
    var originX = 0.0
    var originY = 0.0
    var size = 0; private set
    var relX = FloatArray(initialCap)
    var relY = FloatArray(initialCap)
    var rssi = FloatArray(initialCap)
    var nextSample = IntArray(initialCap)
    var bucketKeys = LongArray(nextPow2(initialCap * 2))
    var bucketHead = IntArray(bucketKeys.size) { -1 }
    var mask = bucketKeys.size - 1

    fun clear(ox: Double, oy: Double) {
        originX = ox
        originY = oy
        size = 0
        Arrays.fill(bucketHead, -1)
    }

    fun add(x: Double, y: Double, dbm: Double) {
        if (size == relX.size) {
            val n = relX.size * 2
            relX = relX.copyOf(n)
            relY = relY.copyOf(n)
            rssi = rssi.copyOf(n)
            nextSample = nextSample.copyOf(n)
        }
        if ((size + 1) * 2 >= bucketKeys.size) rehash(bucketKeys.size * 2)
        val idx = size++
        val rx = (x - originX).toFloat()
        val ry = (y - originY).toFloat()
        relX[idx] = rx
        relY[idx] = ry
        rssi[idx] = dbm.toFloat()
        insertIntoHash(idx, packKey(floor(rx / bucketSize).toInt(), floor(ry / bucketSize).toInt()))
    }

    fun shiftOrigin(newOx: Double, newOy: Double) {
        val dx = (originX - newOx).toFloat()
        val dy = (originY - newOy).toFloat()
        originX = newOx
        originY = newOy
        Arrays.fill(bucketHead, -1)
        for (i in 0 until size) {
            relX[i] += dx
            relY[i] += dy
            insertIntoHash(i, packKey(floor(relX[i] / bucketSize).toInt(), floor(relY[i] / bucketSize).toInt()))
        }
    }

    fun findBucketHead(bx: Int, by: Int): Int {
        val key = packKey(bx, by)
        var slot = mix(key) and mask
        while (true) {
            val head = bucketHead[slot]
            if (head == -1) return -1
            if (bucketKeys[slot] == key) return head
            slot = (slot + 1) and mask
        }
    }

    private fun insertIntoHash(sampleIdx: Int, key: Long) {
        var slot = mix(key) and mask
        while (true) {
            val head = bucketHead[slot]
            if (head == -1) {
                bucketKeys[slot] = key
                bucketHead[slot] = sampleIdx
                nextSample[sampleIdx] = -1
                return
            }
            if (bucketKeys[slot] == key) {
                nextSample[sampleIdx] = head
                bucketHead[slot] = sampleIdx
                return
            }
            slot = (slot + 1) and mask
        }
    }

    private fun rehash(newCap: Int) {
        bucketKeys = LongArray(newCap)
        bucketHead = IntArray(newCap) { -1 }
        mask = newCap - 1
        for (i in 0 until size) {
            insertIntoHash(i, packKey(floor(relX[i] / bucketSize).toInt(), floor(relY[i] / bucketSize).toInt()))
        }
    }

    private fun packKey(bx: Int, by: Int): Long = (bx.toLong() shl 32) or (by.toLong() and 0xFFFF_FFFFL)
    private fun mix(k: Long): Int = ((k xor (k ushr 30)) * -0x40a7b892e31b1a47L).let { (it xor (it ushr 32)).toInt() }
    private fun nextPow2(n: Int): Int { var v = 16; while (v < n) v = v shl 1; return v }
}

/** Pure-JVM 8-connected deadzone cluster extractor with optional radius merging. */
internal object DeadzoneExtractor {
    fun detectDeadzones(
        rssi: FloatArray,
        cols: Int,
        rows: Int,
        ox: Double,
        oy: Double,
        config: IdwConfig,
        visited: BooleanArray,
        queue: IntArray
    ): List<DeadzoneCluster> {
        val threshold = config.deadzoneThresholdDbm.toFloat()
        val clusters = mutableListOf<DeadzoneCluster>()
        val cellArea = config.cellSize * config.cellSize
        for (start in rssi.indices) {
            if (visited[start] || !rssi[start].isFinite() || rssi[start] >= threshold) continue
            visited[start] = true
            var head = 0
            var tail = 0
            queue[tail++] = start
            var count = 0
            var sumX = 0.0
            var sumY = 0.0
            var sumRssi = 0.0
            var minRssi = Double.POSITIVE_INFINITY
            while (head < tail) {
                val idx = queue[head++]
                val col = idx % cols
                val row = idx / cols
                val v = rssi[idx].toDouble()
                count++
                sumX += ox + (col + 0.5) * config.cellSize
                sumY += oy + (row + 0.5) * config.cellSize
                sumRssi += v
                if (v < minRssi) minRssi = v
                for (dr in -1..1) {
                    val nr = row + dr
                    if (nr !in 0 until rows) continue
                    for (dc in -1..1) {
                        if (dr == 0 && dc == 0) continue
                        val nc = col + dc
                        if (nc !in 0 until cols) continue
                        val nIdx = nr * cols + nc
                        if (!visited[nIdx] && rssi[nIdx].isFinite() && rssi[nIdx] < threshold) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }
            val mean = sumRssi / count
            clusters += DeadzoneCluster(sumX / count, sumY / count, count, count * cellArea, minRssi, mean, severityFor(mean))
        }
        val merged = if (config.clusterRadiusM > 0.0 && clusters.size > 1) mergeClusters(clusters, config.clusterRadiusM) else clusters
        return merged.sortedWith(compareByDescending<DeadzoneCluster> { it.severity }.thenByDescending { it.cellCount })
    }

    private fun mergeClusters(clusters: List<DeadzoneCluster>, radiusM: Double): List<DeadzoneCluster> {
        val rSq = radiusM * radiusM
        val used = BooleanArray(clusters.size)
        val out = mutableListOf<DeadzoneCluster>()
        for (i in clusters.indices) {
            if (used[i]) continue
            used[i] = true
            var accCells = clusters[i].cellCount
            var accArea = clusters[i].areaSqUnits
            var accX = clusters[i].centroidX * accCells
            var accY = clusters[i].centroidY * accCells
            var accRssi = clusters[i].meanRssiDbm * accCells
            var minRssi = clusters[i].minRssiDbm
            var changed = true
            while (changed) {
                changed = false
                val cx = accX / accCells
                val cy = accY / accCells
                for (j in clusters.indices) {
                    if (used[j]) continue
                    val o = clusters[j]
                    val dx = o.centroidX - cx
                    val dy = o.centroidY - cy
                    if (dx * dx + dy * dy <= rSq) {
                        used[j] = true
                        accCells += o.cellCount
                        accArea += o.areaSqUnits
                        accX += o.centroidX * o.cellCount
                        accY += o.centroidY * o.cellCount
                        accRssi += o.meanRssiDbm * o.cellCount
                        minRssi = min(minRssi, o.minRssiDbm)
                        changed = true
                    }
                }
            }
            val mean = accRssi / accCells
            out += DeadzoneCluster(accX / accCells, accY / accCells, accCells, accArea, minRssi, mean, severityFor(mean))
        }
        return out
    }

    private fun severityFor(meanDbm: Double): DeadzoneSeverity = when {
        meanDbm <= -85.0 -> DeadzoneSeverity.CRITICAL
        meanDbm <= -80.0 -> DeadzoneSeverity.SEVERE
        else -> DeadzoneSeverity.MODERATE
    }
}
