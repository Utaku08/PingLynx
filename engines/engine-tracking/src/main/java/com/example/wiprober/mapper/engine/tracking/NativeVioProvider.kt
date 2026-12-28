package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import androidx.camera.core.ImageAnalysis
import com.example.wiprober.MillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.mapper.engine.MapperSettings
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Tier-2 100% embedded, Play-Store-free Visual-Inertial Odometry provider.
 *
 * Acquires the camera strictly through [CameraSessionCoordinator] (never touches
 * `ProcessCameraProvider` directly) and processes 160x120 Y-plane luma optical flow
 * with zero Bitmap allocations + gyro yaw fusion + PDR metric scale.
 */
class NativeVioProvider(
    context: Context,
    private val cameraCoordinator: CameraSessionCoordinator,
    private val yawProvider: () -> Double,
    private val pdrDistanceProvider: () -> Double,
    initialSettings: MapperSettings = MapperSettings(),
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) : TrackingProvider {

    override val source: TrackingSource = TrackingSource.NATIVE_VIO

    private val kernel = OpticalFlowKernel()
    private val processingFrame = AtomicBoolean(false)
    private val controlScope = SafeCoroutineScope("NativeVioControl", dispatchers.default)

    private val _pose = MutableStateFlow(Pose2D(source = source))
    override val pose: StateFlow<Pose2D> = _pose.asStateFlow()

    private val _status = MutableStateFlow(ProviderStatus(source, ProviderHealth.UNAVAILABLE))
    override val status: StateFlow<ProviderStatus> = _status.asStateFlow()

    @Volatile private var settings: MapperSettings = initialSettings
    @Volatile private var activeScope: CoroutineScope? = null
    private var analysisExecutor: ExecutorService? = null
    private var acquireJob: Job? = null
    private var processJob: Job? = null
    private var lastFrameMs = 0L
    private var fpsEma = 0f
    private var lastYawRad = Double.NaN
    private var lastPdrDistM = 0.0
    private var xM = 0.0
    private var yM = 0.0
    private var totalDistM = 0.0

    override fun start(scope: CoroutineScope) {
        stop()
        if (accessGuard.check(AccessCapability.CAMERA) is AccessCheckResult.Denied) {
            _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.CAMERA_PERMISSION_DENIED)
            return
        }
        activeScope = scope
        lastYawRad = yawProvider()
        lastPdrDistM = pdrDistanceProvider()
        _status.value = ProviderStatus(source, ProviderHealth.INITIALIZING)

        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pinglynx-vio").apply { isDaemon = true } }
        analysisExecutor = exec
        val analyzer = ImageAnalysis.Analyzer { proxy ->
            val nowMs = clock.now()
            val minIntervalMs = 1000L / settings.vioTargetFps.coerceIn(10, 20)
            if (nowMs - lastFrameMs < minIntervalMs || !processingFrame.compareAndSet(false, true)) {
                proxy.close()
                return@Analyzer
            }
            val dtMs = (nowMs - lastFrameMs).coerceAtLeast(1L)
            lastFrameMs = nowMs
            try {
                val y = proxy.planes[0]
                kernel.downsampleYPlane(y.buffer, proxy.width, proxy.height, y.rowStride, y.pixelStride)
            } finally {
                proxy.close()
            }
            val curScope = activeScope ?: run {
                processingFrame.set(false)
                return@Analyzer
            }
            processJob = curScope.launch(dispatchers.default) {
                try {
                    val yaw = normalizeAngleRad(yawProvider())
                    val dYaw = if (lastYawRad.isNaN()) 0.0 else shortestAngleDeltaRad(lastYawRad, yaw)
                    lastYawRad = yaw
                    val res = kernel.processCurrentFrame(dYaw)
                    val curPdrDist = pdrDistanceProvider()
                    val dPdr = (curPdrDist - lastPdrDistM).coerceAtLeast(0.0)
                    lastPdrDistM = curPdrDist
                    if (res.health == ProviderHealth.TRACKING) {
                        kernel.updateScaleFromPdr(dPdr, res.rawFlowPx)
                        val dx = res.forwardM * sin(yaw) + res.lateralM * cos(yaw)
                        val dy = res.forwardM * cos(yaw) - res.lateralM * sin(yaw)
                        xM += dx
                        yM += dy
                        totalDistM += hypot(dx, dy)
                        val instFps = 1000f / dtMs
                        fpsEma = if (fpsEma == 0f) instFps else 0.8f * fpsEma + 0.2f * instFps
                        _pose.value = Pose2D(
                            xM = xM,
                            yM = yM,
                            yawRad = yaw,
                            confidence = (0.55f + 0.3f * res.inlierRatio).coerceIn(0.4f, 0.88f),
                            source = source,
                            distanceM = totalDistM,
                            timestampMs = nowMs
                        )
                    }
                    _status.value = ProviderStatus(source, res.health, res.reason, fpsEma, res.meanLuma)
                } finally {
                    processingFrame.set(false)
                }
            }
        }

        val request = VioAnalysisRequest(
            width = settings.vioResolution.width,
            height = settings.vioResolution.height,
            targetFps = settings.vioTargetFps,
            executor = exec,
            analyzer = analyzer
        )
        acquireJob = controlScope.launchSafe {
            when (val res = cameraCoordinator.acquireForVio(request)) {
                is AppResult.Success -> Unit
                is AppResult.Failure -> {
                    val reason = when (res.code) {
                        ErrorCode.PERMISSION_DENIED -> TrackingFallbackReason.CAMERA_PERMISSION_DENIED
                        ErrorCode.CAMERA_HAL_BUSY -> TrackingFallbackReason.CAMERA_HAL_BUSY
                        else -> TrackingFallbackReason.CAMERA_BIND_FAILED
                    }
                    val health = if (res.code == ErrorCode.PERMISSION_DENIED || res.code == ErrorCode.CAMERA_HAL_BUSY) {
                        ProviderHealth.UNAVAILABLE
                    } else {
                        ProviderHealth.ERROR
                    }
                    _status.value = ProviderStatus(source, health, reason)
                }
            }
        }
    }

    override fun stop() {
        activeScope = null
        acquireJob?.cancel()
        acquireJob = null
        processJob?.cancel()
        processJob = null
        cameraCoordinator.releaseVioAsync()
        analysisExecutor?.shutdownNow()
        analysisExecutor = null
        processingFrame.set(false)
        kernel.reset()
        fpsEma = 0f
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        this.xM = xM
        this.yM = yM
        this.totalDistM = 0.0
        this.lastYawRad = normalizeAngleRad(yawRad)
        this.lastPdrDistM = pdrDistanceProvider()
        kernel.reset()
        _pose.value = Pose2D(xM, yM, normalizeAngleRad(yawRad), 0f, source)
    }

    override fun updateSettings(settings: MapperSettings) {
        this.settings = settings
    }
}
