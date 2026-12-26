package com.example.wiprober.mapper.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/** Active SLAM/localization backend driving the current pose. */
enum class SlamTrackingMode { ARCORE_VIO, PDR_FALLBACK }

/** Normalized ARCore camera tracking state. */
enum class ArTrackingState { TRACKING, PAUSED, STOPPED, UNSUPPORTED }

/** Non-fatal reasons ARCore degraded to [SlamTrackingMode.PDR_FALLBACK]. */
enum class ArSlamFallbackReason {
    ARCORE_NOT_IN_CLASSPATH,
    ARCORE_UNSUPPORTED_DEVICE,
    ARCORE_NOT_INSTALLED,
    CAMERA_PERMISSION_DENIED,
    LOW_LIGHT_OR_TRACKING_LOST,
    SESSION_ERROR
}

/** Raw metric floor-plane pose emitted by an AR pose provider. */
data class ArRawPose(
    val xMeters: Double, val yMeters: Double, val yawRad: Double,
    val trackingState: ArTrackingState, val timestampMs: Long
)

/** C0-continuous fused metric pose emitted at [ArSlamConfig.outputHz]. */
data class SlamPose(
    val xMeters: Double = 0.0, val yMeters: Double = 0.0, val yawRad: Double = 0.0,
    val mode: SlamTrackingMode = SlamTrackingMode.PDR_FALLBACK,
    val arState: ArTrackingState = ArTrackingState.UNSUPPORTED,
    val totalDistanceMeters: Double = 0.0, val stepCount: Int = 0,
    val fallbackReasons: Set<ArSlamFallbackReason> = emptySet(),
    val timestampMs: Long = 0L
)

/** Output cadence and jump-rejection tuning for [ArSlamTracker]. */
data class ArSlamConfig(
    val outputHz: Double = 5.0,
    val trackingLossGraceMs: Long = 600L,
    val maxSingleStepJumpMeters: Double = 4.0
) {
    init {
        require(outputHz.isFinite() && outputHz in 0.5..30.0) { "outputHz must be in 0.5..30.0" }
        require(trackingLossGraceMs >= 0L) { "trackingLossGraceMs must be >= 0" }
        require(maxSingleStepJumpMeters.isFinite() && maxSingleStepJumpMeters > 0.0) {
            "maxSingleStepJumpMeters must be > 0"
        }
    }

    val tickIntervalMs: Long get() = (1000.0 / outputHz).toLong().coerceAtLeast(33L)
}

/** Testable boundary for optional ARCore visual-inertial odometry. */
interface ArPoseSource {
    fun checkAvailability(): ArSlamFallbackReason?
    fun start(): Boolean
    fun bindCameraTextureName(textureId: Int) = Unit
    fun pollPose(nowMs: Long): ArRawPose
    fun stop()
}

/** Optional reflective ARCore VIO bridge (zero compile-time GMS dependency). */
class ReflectiveArCorePoseSource(context: Context) : ArPoseSource {
    private val appContext = context.applicationContext
    private var session: Any? = null
    private var pendingTextureId: Int? = null

    override fun checkAvailability(): ArSlamFallbackReason? {
        val camGranted = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!camGranted) return ArSlamFallbackReason.CAMERA_PERMISSION_DENIED
        return try {
            val apkCls = Class.forName("com.google.ar.core.ArCoreApk")
            val apk = apkCls.getMethod("getInstance").invoke(null)
                ?: return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val avail = apkCls.getMethod("checkAvailability", Context::class.java)
                .invoke(apk, appContext)
                ?: return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val isSupported = avail.javaClass.getMethod("isSupported").invoke(avail) as? Boolean ?: false
            if (!isSupported) return ArSlamFallbackReason.ARCORE_UNSUPPORTED_DEVICE
            val name = avail.javaClass.getMethod("name").invoke(avail) as? String
            if (name == "SUPPORTED_INSTALLED") null else ArSlamFallbackReason.ARCORE_NOT_INSTALLED
        } catch (_: ClassNotFoundException) {
            ArSlamFallbackReason.ARCORE_NOT_IN_CLASSPATH
        } catch (_: Throwable) {
            ArSlamFallbackReason.SESSION_ERROR
        }
    }

    override fun start(): Boolean {
        stop()
        return try {
            val sessionCls = Class.forName("com.google.ar.core.Session")
            val instance = sessionCls.getConstructor(Context::class.java).newInstance(appContext)
            pendingTextureId?.let { texId ->
                runCatching { sessionCls.getMethod("setCameraTextureName", Int::class.javaPrimitiveType).invoke(instance, texId) }
            }
            sessionCls.getMethod("resume").invoke(instance)
            session = instance
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    override fun bindCameraTextureName(textureId: Int) {
        pendingTextureId = textureId
        val active = session ?: return
        runCatching {
            active.javaClass.getMethod("setCameraTextureName", Int::class.javaPrimitiveType).invoke(active, textureId)
        }
    }

    override fun pollPose(nowMs: Long): ArRawPose {
        val active = session ?: return ArRawPose(0.0, 0.0, 0.0, ArTrackingState.UNSUPPORTED, nowMs)
        return try {
            val frame = active.javaClass.getMethod("update").invoke(active)
                ?: return ArRawPose(0.0, 0.0, 0.0, ArTrackingState.PAUSED, nowMs)
            val camera = frame.javaClass.getMethod("getCamera").invoke(frame)
                ?: return ArRawPose(0.0, 0.0, 0.0, ArTrackingState.PAUSED, nowMs)
            val stateEnum = camera.javaClass.getMethod("getTrackingState").invoke(camera)
            when (stateEnum?.javaClass?.getMethod("name")?.invoke(stateEnum) as? String) {
                "TRACKING" -> {
                    val pose = camera.javaClass.getMethod("getPose").invoke(camera)
                        ?: return ArRawPose(0.0, 0.0, 0.0, ArTrackingState.PAUSED, nowMs)
                    val tx = pose.callDouble("tx")
                    val tz = pose.callDouble("tz")
                    val qx = pose.callDouble("qx")
                    val qy = pose.callDouble("qy")
                    val qz = pose.callDouble("qz")
                    val qw = pose.callDouble("qw")
                    val yaw = normalizeAngleRad(atan2(2.0 * (qw * qy + qx * qz), 1.0 - 2.0 * (qy * qy + qz * qz)))
                    ArRawPose(tx, -tz, yaw, ArTrackingState.TRACKING, nowMs)
                }
                "STOPPED" -> ArRawPose(0.0, 0.0, 0.0, ArTrackingState.STOPPED, nowMs)
                else -> ArRawPose(0.0, 0.0, 0.0, ArTrackingState.PAUSED, nowMs)
            }
        } catch (_: Throwable) {
            ArRawPose(0.0, 0.0, 0.0, ArTrackingState.PAUSED, nowMs)
        }
    }

    override fun stop() {
        val active = session ?: return
        session = null
        runCatching { active.javaClass.getMethod("pause").invoke(active) }
        runCatching { active.javaClass.getMethod("close").invoke(active) }
    }

    private fun Any.callDouble(method: String): Double =
        (javaClass.getMethod(method).invoke(this) as Number).toDouble()
}

/** Pure JVM-testable C0-continuous fusion reducer across ARCore VIO and PDR fallback. */
class SlamPoseFusionReducer(private val config: ArSlamConfig = ArSlamConfig()) {
    private var lastArRaw: ArRawPose? = null
    private var arYawOffsetRad: Double? = null
    private var lastPdrX: Double? = null
    private var lastPdrY: Double? = null
    private var lastPdrHeadingRad: Double? = null
    private var lastArTrackingMs: Long? = null

    fun reset(xMeters: Double = 0.0, yMeters: Double = 0.0, yawRad: Double = 0.0): SlamPose {
        lastArRaw = null; arYawOffsetRad = null
        lastPdrX = null; lastPdrY = null; lastPdrHeadingRad = null; lastArTrackingMs = null
        return SlamPose(xMeters = xMeters, yMeters = yMeters, yawRad = normalizeAngleRad(yawRad))
    }

    fun reduce(
        current: SlamPose,
        arRaw: ArRawPose,
        pdr: PositioningState,
        nowMs: Long,
        staticFallbacks: Set<ArSlamFallbackReason> = emptySet()
    ): SlamPose {
        val validAr = arRaw.trackingState == ArTrackingState.TRACKING &&
            arRaw.xMeters.isFinite() && arRaw.yMeters.isFinite() && arRaw.yawRad.isFinite()
        if (validAr) {
            var nextX = current.xMeters; var nextY = current.yMeters; var nextDist = current.totalDistanceMeters
            lastArRaw?.let { prev ->
                val dx = arRaw.xMeters - prev.xMeters; val dy = arRaw.yMeters - prev.yMeters
                val step = hypot(dx, dy)
                if (step.isFinite() && step <= config.maxSingleStepJumpMeters) {
                    nextX += dx; nextY += dy; nextDist += step
                }
            }
            if (arYawOffsetRad == null) arYawOffsetRad = current.yawRad - arRaw.yawRad
            val nextYaw = normalizeAngleRad(arRaw.yawRad + (arYawOffsetRad ?: 0.0))
            lastArRaw = arRaw; lastArTrackingMs = nowMs
            lastPdrX = pdr.localX; lastPdrY = pdr.localY; lastPdrHeadingRad = pdr.headingRad
            return SlamPose(
                nextX, nextY, nextYaw, SlamTrackingMode.ARCORE_VIO, ArTrackingState.TRACKING,
                nextDist, pdr.stepCount, staticFallbacks, nowMs
            )
        }

        val dx = lastPdrX?.let { pdr.localX - it } ?: 0.0
        val dy = lastPdrY?.let { pdr.localY - it } ?: 0.0
        val step = hypot(dx, dy)
        val ok = step.isFinite() && step <= config.maxSingleStepJumpMeters
        val nextX = if (ok) current.xMeters + dx else current.xMeters
        val nextY = if (ok) current.yMeters + dy else current.yMeters
        val nextDist = if (ok) current.totalDistanceMeters + step else current.totalDistanceMeters
        val prevHeading = lastPdrHeadingRad
        val nextYaw = when {
            prevHeading != null && pdr.headingRad.isFinite() -> normalizeAngleRad(current.yawRad + (pdr.headingRad - prevHeading))
            pdr.headingRad.isFinite() -> normalizeAngleRad(pdr.headingRad)
            else -> current.yawRad
        }
        lastPdrX = pdr.localX; lastPdrY = pdr.localY; lastPdrHeadingRad = pdr.headingRad
        val lastGood = lastArTrackingMs
        if (lastGood != null && nowMs - lastGood >= config.trackingLossGraceMs) {
            lastArRaw = null; arYawOffsetRad = null
        }
        val fallbacks = buildSet {
            addAll(staticFallbacks)
            if (arRaw.trackingState == ArTrackingState.PAUSED || arRaw.trackingState == ArTrackingState.STOPPED) {
                add(ArSlamFallbackReason.LOW_LIGHT_OR_TRACKING_LOST)
            }
        }
        return SlamPose(
            nextX, nextY, nextYaw, SlamTrackingMode.PDR_FALLBACK, arRaw.trackingState,
            nextDist, pdr.stepCount, fallbacks, nowMs
        )
    }
}

/** Coordinates optional ARCore VIO at 5 Hz with hot-standby [PositioningEngine] PDR fallback. */
class ArSlamTracker(
    private val positioningEngine: PositioningEngine,
    private val arPoseSource: ArPoseSource,
    private val config: ArSlamConfig = ArSlamConfig(),
    private val clock: MillisClock = SystemMillisClock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    constructor(
        context: Context,
        positioningEngine: PositioningEngine,
        config: ArSlamConfig = ArSlamConfig()
    ) : this(positioningEngine, ReflectiveArCorePoseSource(context), config)

    private val reducer = SlamPoseFusionReducer(config)
    private val _pose = MutableStateFlow(SlamPose())
    val pose: StateFlow<SlamPose> = _pose.asStateFlow()

    private var loopJob: Job? = null
    private var arActive = false
    private var staticFallbacks: Set<ArSlamFallbackReason> = emptySet()

    fun bindCameraTextureName(textureId: Int) = arPoseSource.bindCameraTextureName(textureId)

    fun start(scope: CoroutineScope, startPdrEngine: Boolean = true) {
        stop(stopPdrEngine = false)
        if (startPdrEngine) positioningEngine.start(scope)
        val issue = arPoseSource.checkAvailability()
        if (issue == null) {
            arActive = arPoseSource.start()
            staticFallbacks = if (arActive) emptySet() else setOf(ArSlamFallbackReason.SESSION_ERROR)
        } else {
            arActive = false
            staticFallbacks = setOf(issue)
        }
        loopJob = scope.launch(dispatcher) {
            while (isActive) {
                tickOnce(clock.now())
                delay(config.tickIntervalMs)
            }
        }
    }

    fun tickOnce(nowMs: Long = clock.now()): SlamPose {
        val rawAr = if (arActive) arPoseSource.pollPose(nowMs)
        else ArRawPose(0.0, 0.0, 0.0, ArTrackingState.UNSUPPORTED, nowMs)
        return reducer.reduce(_pose.value, rawAr, positioningEngine.state.value, nowMs, staticFallbacks)
            .also { _pose.value = it }
    }

    fun stop(stopPdrEngine: Boolean = false) {
        loopJob?.cancel(); loopJob = null
        if (arActive) { arPoseSource.stop(); arActive = false }
        if (stopPdrEngine) positioningEngine.stop()
    }

    fun reset(xMeters: Double = 0.0, yMeters: Double = 0.0, yawRad: Double = 0.0) {
        positioningEngine.reset(xMeters, yMeters, yawRad)
        _pose.value = reducer.reset(xMeters, yMeters, yawRad)
    }
}

private fun normalizeAngleRad(rad: Double): Double {
    val twoPi = 2.0 * PI
    val mod = rad % twoPi
    return if (mod < 0.0) mod + twoPi else mod
}
