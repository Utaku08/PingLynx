package com.example.wiprober.engine.privacy

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.mapper.engine.tracking.CameraSessionCoordinator
import com.example.wiprober.mapper.engine.tracking.VioAnalysisRequest
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

// ─────────────────────────────────────────────────────────────────────────────
// 1. 3-Axis EMF Magnetometer Spike Detector (zero hot-loop allocations)
// ─────────────────────────────────────────────────────────────────────────────

enum class EmfAlertLevel { NORMAL, ELEVATED, SPIKE_WARNING, STRONG_ANOMALY }

data class EmfReading(
    val bxUt: Float, val byUt: Float, val bzUt: Float, val magnitudeUt: Float,
    val baselineUt: Float, val deltaUt: Float, val peakDeltaUt: Float,
    val zScore: Float, val alertLevel: EmfAlertLevel, val timestampMs: Long
)

/**
 * Pure JVM zero-allocation 3-axis magnetometer analyzer computing total field magnitude (µT),
 * user-zeroed baseline delta, peak hold, rolling Z-score, and spike alerts.
 */
class EmfFieldDetector(private val windowSize: Int = 32) {
    private val safeWindow = windowSize.coerceIn(8, 256)
    private val ring = FloatArray(safeWindow)
    private var ringIdx = 0
    private var sampleCount = 0
    private var baselineUt = 45f
    private var peakDeltaUt = 0f
    private var lastMagnitudeUt = 0f

    fun process(bxUt: Float, byUt: Float, bzUt: Float, timestampMs: Long = System.currentTimeMillis()): EmfReading {
        val bx = if (bxUt.isFinite()) bxUt else 0f
        val by = if (byUt.isFinite()) byUt else 0f
        val bz = if (bzUt.isFinite()) bzUt else 0f
        val mag = sqrt(bx * bx + by * by + bz * bz)
        lastMagnitudeUt = mag

        ring[ringIdx] = mag
        ringIdx = (ringIdx + 1) % safeWindow
        if (sampleCount < safeWindow) sampleCount++

        var sum = 0f
        for (i in 0 until sampleCount) sum += ring[i]
        val mean = if (sampleCount > 0) sum / sampleCount else mag

        var varSum = 0f
        for (i in 0 until sampleCount) {
            val d = ring[i] - mean
            varSum += d * d
        }
        val stdDev = sqrt(varSum / sampleCount.coerceAtLeast(1))
        val zScore = if (stdDev > 0.5f) (mag - mean) / stdDev else 0f

        val delta = abs(mag - baselineUt)
        if (delta > peakDeltaUt) peakDeltaUt = delta

        val level = when {
            delta >= 90f || mag >= 120f -> EmfAlertLevel.STRONG_ANOMALY
            delta >= 45f || abs(zScore) >= 4.0f -> EmfAlertLevel.SPIKE_WARNING
            delta >= 15f || abs(zScore) >= 2.5f -> EmfAlertLevel.ELEVATED
            else -> EmfAlertLevel.NORMAL
        }
        return EmfReading(bx, by, bz, mag, baselineUt, delta, peakDeltaUt, zScore, level, timestampMs)
    }

    /** Zeroes the baseline to the latest measured magnetic field magnitude. */
    fun zeroBaseline() {
        baselineUt = lastMagnitudeUt
        peakDeltaUt = 0f
    }

    fun setBaseline(ut: Float) {
        if (ut.isFinite() && ut >= 0f) baselineUt = ut
    }

    fun resetPeak() { peakDeltaUt = 0f }
}

/** Android `TYPE_MAGNETIC_FIELD` sensor stream backed by [callbackFlow] with clean unregister. */
class EmfSensorController(context: Context) {
    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    fun isAvailable(): Boolean = runCatching {
        sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null
    }.getOrDefault(false)

    fun checkAccess(): EngineState.Degraded? = if (isAvailable()) null else EngineState.Degraded(
        code = DegradeCode.HARDWARE_UNAVAILABLE,
        reason = "Magnetometer sensor (TYPE_MAGNETIC_FIELD) unavailable on this device",
        recoverable = false
    )

    fun observe(detector: EmfFieldDetector = EmfFieldDetector()): Flow<EmfReading> = callbackFlow {
        val mgr = sensorManager
        val sensor = runCatching { mgr?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) }.getOrNull()
        if (mgr == null || sensor == null) {
            awaitClose { }
            return@callbackFlow
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                trySend(detector.process(event.values[0], event.values[1], event.values[2]))
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        val registered = runCatching {
            mgr.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        }.getOrDefault(false)
        awaitClose {
            if (registered) runCatching { mgr.unregisterListener(listener) }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 2. CameraX Bright-Hotspot IR LED False-Color Analyzer (via CameraSessionCoordinator)
// ─────────────────────────────────────────────────────────────────────────────

data class IrHotspot(val normX: Float, val normY: Float, val intensity01: Float, val areaRatio: Float, val confidencePercent: Int)

data class IrFrameAnalysis(
    val gridWidth: Int, val gridHeight: Int, val meanLuma: Float, val maxLuma: Int,
    val hotspots: List<IrHotspot>, val falseColorArgb: IntArray, val timestampMs: Long
)

/**
 * Zero-allocation Y-plane luma kernel detecting bright, high-local-contrast IR LED pinpoints
 * and rendering a false-color ARGB heat buffer (navy -> cyan -> yellow -> magenta/red).
 */
class IrHotspotKernel(
    val gridWidth: Int = 64,
    val gridHeight: Int = 48
) {
    private val totalCells = gridWidth * gridHeight
    private val lumaGrid = IntArray(totalCells)
    private val visited = BooleanArray(totalCells)
    private val bfsQueue = IntArray(totalCells)
    val falseColorArgb = IntArray(totalCells)

    fun analyzeYPlane(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampMs: Long = System.currentTimeMillis()
    ): IrFrameAnalysis {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
            return IrFrameAnalysis(gridWidth, gridHeight, 0f, 0, emptyList(), falseColorArgb, timestampMs)
        }
        val dup = yBuffer.duplicate()
        val limit = dup.limit()
        var sum = 0L
        var maxLuma = 0
        for (gy in 0 until gridHeight) {
            val sy = (gy * height) / gridHeight
            val rowOff = sy * rowStride
            for (gx in 0 until gridWidth) {
                val sx = (gx * width) / gridWidth
                val idx = rowOff + sx * pixelStride
                val luma = if (idx in 0 until limit) dup.get(idx).toInt() and 0xFF else 0
                lumaGrid[gy * gridWidth + gx] = luma
                sum += luma
                if (luma > maxLuma) maxLuma = luma
            }
        }
        return computeFromGrid(sum.toFloat() / totalCells, maxLuma, timestampMs)
    }

    /** Pure JVM entry point accepting a pre-populated luma grid (`0..255`). */
    fun analyzeLumaGrid(input: IntArray, timestampMs: Long = System.currentTimeMillis()): IrFrameAnalysis {
        var sum = 0L
        var maxLuma = 0
        val copyLen = minOf(totalCells, input.size)
        for (i in 0 until copyLen) {
            val v = input[i].coerceIn(0, 255)
            lumaGrid[i] = v
            sum += v
            if (v > maxLuma) maxLuma = v
        }
        for (i in copyLen until totalCells) lumaGrid[i] = 0
        return computeFromGrid(sum.toFloat() / totalCells, maxLuma, timestampMs)
    }

    private fun computeFromGrid(meanLuma: Float, maxLuma: Int, timestampMs: Long): IrFrameAnalysis {
        visited.fill(false)
        val threshold = (meanLuma + 55f).coerceIn(195f, 245f).toInt()
        val hotspots = ArrayList<IrHotspot>(8)

        for (i in 0 until totalCells) {
            val luma = lumaGrid[i]
            falseColorArgb[i] = mapFalseColor(luma, luma >= threshold)
        }

        for (gy in 1 until gridHeight - 1) {
            for (gx in 1 until gridWidth - 1) {
                val idx = gy * gridWidth + gx
                if (visited[idx] || lumaGrid[idx] < threshold) continue

                val borderAvg = (
                    lumaGrid[idx - 1] + lumaGrid[idx + 1] +
                        lumaGrid[idx - gridWidth] + lumaGrid[idx + gridWidth]
                    ) * 0.25f
                val peakContrast = lumaGrid[idx] - borderAvg
                var head = 0; var tail = 0
                bfsQueue[tail++] = idx; visited[idx] = true
                var sumX = 0f; var sumY = 0f; var maxVal = 0; var clusterSize = 0
                while (head < tail) {
                    val cur = bfsQueue[head++]
                    val cy = cur / gridWidth; val cx = cur % gridWidth; val cv = lumaGrid[cur]
                    sumX += cx; sumY += cy; if (cv > maxVal) maxVal = cv; clusterSize++
                    if (cx > 0) { val n = cur - 1; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cx + 1 < gridWidth) { val n = cur + 1; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cy > 0) { val n = cur - gridWidth; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                    if (cy + 1 < gridHeight) { val n = cur + gridWidth; if (!visited[n] && lumaGrid[n] >= threshold) { visited[n] = true; bfsQueue[tail++] = n } }
                }
                val areaRatio = clusterSize.toFloat() / totalCells
                if (areaRatio <= 0.04f && (peakContrast >= 12f || clusterSize <= 4)) {
                    val conf = ((maxVal - meanLuma) / 2.0f + (if (clusterSize <= 6) 22f else 5f)).toInt().coerceIn(30, 99)
                    hotspots.add(
                        IrHotspot(
                            (sumX / clusterSize) / (gridWidth - 1).coerceAtLeast(1),
                            (sumY / clusterSize) / (gridHeight - 1).coerceAtLeast(1),
                            maxVal / 255f,
                            areaRatio,
                            conf
                        )
                    )
                    if (hotspots.size >= 8) break
                }
            }
            if (hotspots.size >= 8) break
        }
        return IrFrameAnalysis(gridWidth, gridHeight, meanLuma, maxLuma, hotspots, falseColorArgb, timestampMs)
    }

    private fun mapFalseColor(luma: Int, isHotspot: Boolean): Int {
        if (isHotspot) return 0xFFFF1744.toInt()
        return when {
            luma < 64 -> argb(luma / 2, 10 + luma, 45 + luma * 2)
            luma < 128 -> argb(0, 120 + (luma - 64) * 2, 190 + (luma - 64))
            luma < 192 -> argb((luma - 128) * 4, 240, 220 - (luma - 128) * 3)
            else -> argb(255, 220 - (luma - 192).coerceAtMost(63) * 2, 60)
        }
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)
}

/**
 * CameraX IR analyzer acquiring the camera strictly through the shared mutex-guarded
 * [CameraSessionCoordinator] (ZERO direct `ProcessCameraProvider` calls, ZERO crash if camera absent).
 */
class IrCameraController(
    context: Context,
    private val cameraCoordinator: CameraSessionCoordinator = CameraSessionCoordinator(context),
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val kernel = IrHotspotKernel()
    private val scope = SafeCoroutineScope("IrCameraController", dispatchers.default)
    @Volatile private var executor: ExecutorService? = null

    fun checkAccess(): EngineState.Degraded? = accessGuard.check(AccessCapability.CAMERA).toDegradedOrNull()

    suspend fun startSession(owner: LifecycleOwner, onFrame: (IrFrameAnalysis) -> Unit): AppResult<Unit> {
        val gate = accessGuard.check(AccessCapability.CAMERA)
        if (gate is AccessCheckResult.Denied) {
            val code = if (gate.degraded.code == DegradeCode.HARDWARE_UNAVAILABLE) {
                ErrorCode.HARDWARE_UNAVAILABLE
            } else {
                ErrorCode.PERMISSION_DENIED
            }
            return AppResult.Failure(code, gate.degraded.reason, recoverable = gate.degraded.recoverable)
        }
        stopSession()
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pinglynx-ir").apply { isDaemon = true } }
        executor = exec
        val request = VioAnalysisRequest(
            width = 320,
            height = 240,
            targetFps = 15,
            executor = exec,
            analyzer = { proxy ->
                try {
                    val planes = proxy.planes
                    if (planes.isNotEmpty()) {
                        val y = planes[0]
                        onFrame(kernel.analyzeYPlane(y.buffer, proxy.width, proxy.height, y.rowStride, y.pixelStride))
                    }
                } finally {
                    proxy.close()
                }
            }
        )
        cameraCoordinator.attachLifecycleOwner(owner)
        val res = cameraCoordinator.acquireForIr(request)
        if (res is AppResult.Failure) {
            exec.shutdownNow()
            if (executor === exec) executor = null
        }
        return res
    }

    suspend fun stopSession() {
        cameraCoordinator.releaseIr()
        executor?.shutdownNow()
        executor = null
    }

    /** Back-compat fire-and-forget entry point for UI composables. */
    fun start(owner: LifecycleOwner, onFrame: (IrFrameAnalysis) -> Unit): Boolean {
        if (accessGuard.check(AccessCapability.CAMERA) is AccessCheckResult.Denied) return false
        scope.launchSafe { startSession(owner, onFrame) }
        return true
    }

    fun stop() {
        cameraCoordinator.releaseIrAsync()
        executor?.shutdownNow()
        executor = null
    }
}
