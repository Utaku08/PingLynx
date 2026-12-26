package com.example.wiprober.mapper.engine.tracking

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure JVM-testable, zero-allocation PDR reducer with Weinberg step-length & anti-metal gyro heading. */
class PdrReducer(initialSettings: MapperSettings = MapperSettings()) {
    private var xM = 0.0
    private var yM = 0.0
    private var yawRad = 0.0
    private var distanceM = 0.0
    private var stepCount = 0

    private var baseStepLengthM = (initialSettings.stepLengthCm / 100.0).coerceIn(0.30, 1.50)
    private var weinbergK = DEFAULT_WEINBERG_K
    private var antiMetalGyroOnly = initialSettings.antiMetalGyroOnly

    private var pendingRefYawRad = 0.0
    private var azimuthOffsetRad = Double.NaN
    private var hasRotationVector = false
    private var lastGyroNanos = Long.MIN_VALUE

    private var windowAccelMin = Float.POSITIVE_INFINITY
    private var windowAccelMax = Float.NEGATIVE_INFINITY
    private var windowAccelSamples = 0

    /** Feeds linear acceleration magnitude (m/s²) into the current step window for Weinberg estimation. */
    fun onAccelMagnitude(magMps2: Float) {
        if (!magMps2.isFinite()) return
        if (magMps2 < windowAccelMin) windowAccelMin = magMps2
        if (magMps2 > windowAccelMax) windowAccelMax = magMps2
        windowAccelSamples++
    }

    /** Integrates one detected step using blended Weinberg / calibrated step length. */
    fun onStepDetected(nowMs: Long): Pose2D {
        val stepLen = computeStepLengthM()
        windowAccelMin = Float.POSITIVE_INFINITY
        windowAccelMax = Float.NEGATIVE_INFINITY
        windowAccelSamples = 0

        xM += stepLen * sin(yawRad)
        yM += stepLen * cos(yawRad)
        distanceM += stepLen
        stepCount++
        return snapshot(nowMs, confidence = if (hasRotationVector) 0.65f else 0.45f)
    }

    /**
     * Updates heading from a rotation-vector azimuth.
     * When [antiMetalGyroOnly] is true, geomagnetic samples ([isAntiMetalSensor] == false) are ignored.
     */
    fun onRotationAzimuth(azimuthRad: Double, isAntiMetalSensor: Boolean, nowMs: Long): Pose2D {
        if (!azimuthRad.isFinite()) return snapshot(nowMs, if (hasRotationVector) 0.65f else 0.40f)
        if (antiMetalGyroOnly && !isAntiMetalSensor) {
            return snapshot(nowMs, if (hasRotationVector) 0.65f else 0.40f)
        }
        hasRotationVector = true
        if (azimuthOffsetRad.isNaN()) {
            azimuthOffsetRad = pendingRefYawRad - azimuthRad
        }
        yawRad = normalizeAngleRad(azimuthRad + azimuthOffsetRad)
        return snapshot(nowMs, confidence = 0.65f)
    }

    /** Fallback Z-axis gyroscope integration used only when no rotation-vector sensor is active. */
    fun onGyroZ(omegaZRadPerSec: Double, timestampNanos: Long, nowMs: Long): Pose2D {
        if (hasRotationVector || !omegaZRadPerSec.isFinite()) {
            return snapshot(nowMs, if (hasRotationVector) 0.65f else 0.40f)
        }
        val prev = lastGyroNanos
        lastGyroNanos = timestampNanos
        if (prev != Long.MIN_VALUE) {
            val dt = (timestampNanos - prev) / 1_000_000_000.0
            if (dt > 0.0 && dt <= MAX_GYRO_DT_SEC) {
                yawRad = normalizeAngleRad(yawRad - omegaZRadPerSec * dt)
            }
        }
        return snapshot(nowMs, confidence = 0.45f)
    }

    /** Calibrates base step length and Weinberg gain from a known walked distance (e.g. 10 m). */
    fun calibrateStepLength(knownDistanceM: Double, measuredSteps: Int): Double {
        require(knownDistanceM.isFinite() && knownDistanceM > 0.0) { "knownDistanceM must be > 0" }
        require(measuredSteps > 0) { "measuredSteps must be > 0" }
        val prevBase = baseStepLengthM
        val calibrated = (knownDistanceM / measuredSteps).coerceIn(0.30, 1.50)
        baseStepLengthM = calibrated
        weinbergK = (weinbergK * (calibrated / prevBase)).coerceIn(0.20, 0.85)
        return calibrated
    }

    fun updateSettings(settings: MapperSettings) {
        val nextBase = (settings.stepLengthCm / 100.0).coerceIn(0.30, 1.50)
        baseStepLengthM = nextBase
        if (antiMetalGyroOnly != settings.antiMetalGyroOnly) {
            antiMetalGyroOnly = settings.antiMetalGyroOnly
            // Re-anchor cleanly to avoid a jump when switching between gyro-only and geomagnetic heading.
            pendingRefYawRad = yawRad
            azimuthOffsetRad = Double.NaN
        }
    }

    fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0): Pose2D {
        this.xM = if (xM.isFinite()) xM else 0.0
        this.yM = if (yM.isFinite()) yM else 0.0
        this.yawRad = normalizeAngleRad(yawRad)
        this.distanceM = 0.0
        this.stepCount = 0
        this.pendingRefYawRad = this.yawRad
        this.azimuthOffsetRad = Double.NaN
        this.lastGyroNanos = Long.MIN_VALUE
        this.windowAccelMin = Float.POSITIVE_INFINITY
        this.windowAccelMax = Float.NEGATIVE_INFINITY
        this.windowAccelSamples = 0
        return snapshot(0L, confidence = 0.50f)
    }

    fun snapshot(nowMs: Long, confidence: Float): Pose2D = Pose2D(
        xM = xM,
        yM = yM,
        yawRad = yawRad,
        confidence = confidence,
        source = TrackingSource.PDR,
        stepCount = stepCount,
        distanceM = distanceM,
        timestampMs = nowMs
    )

    private fun computeStepLengthM(): Double {
        if (windowAccelSamples < 3) return baseStepLengthM
        val range = windowAccelMax - windowAccelMin
        if (range <= 0.4f || !range.isFinite()) return baseStepLengthM
        val rawWeinberg = weinbergK * range.toDouble().pow(0.25)
        val minBound = (baseStepLengthM * 0.65).coerceAtLeast(0.30)
        val maxBound = (baseStepLengthM * 1.35).coerceAtMost(1.50)
        return (0.65 * baseStepLengthM + 0.35 * rawWeinberg).coerceIn(minBound, maxBound)
    }

    companion object {
        const val DEFAULT_WEINBERG_K = 0.41
        private const val MAX_GYRO_DT_SEC = 0.5
    }
}

/**
 * Tier-3 Android PDR provider using `TYPE_STEP_DETECTOR`, `TYPE_GAME_ROTATION_VECTOR` (anti-metal default),
 * gyroscope fallback, and linear acceleration for Weinberg step-length modulation.
 * Runs all sensor callbacks on a dedicated [HandlerThread] (zero main-thread work).
 */
class PdrProvider(
    context: Context,
    initialSettings: MapperSettings = MapperSettings(),
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) : TrackingProvider {

    override val source: TrackingSource = TrackingSource.PDR

    private val appContext = context.applicationContext
    private val sensorManager: SensorManager? = appContext.getSystemService(SensorManager::class.java)
    private val lock = Any()
    private val reducer = PdrReducer(initialSettings)
    private var settings: MapperSettings = initialSettings

    private val _pose = MutableStateFlow(Pose2D(source = TrackingSource.PDR))
    override val pose: StateFlow<Pose2D> = _pose.asStateFlow()

    private val _status = MutableStateFlow(ProviderStatus(TrackingSource.PDR, ProviderHealth.UNAVAILABLE))
    override val status: StateFlow<ProviderStatus> = _status.asStateFlow()

    // Pre-allocated scratch buffers for zero-allocation SensorEvent handling.
    private val rotMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var gravX = 0f
    private var gravY = 0f
    private var gravZ = 0f
    private var hasGravity = false

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var running = false

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val nowMs = clock.now()
            val updated: Pose2D? = synchronized(lock) {
                when (event.sensor.type) {
                    Sensor.TYPE_STEP_DETECTOR -> reducer.onStepDetected(nowMs)
                    Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                        SensorManager.getOrientation(rotMatrix, orientation)
                        reducer.onRotationAzimuth(orientation[0].toDouble(), true, nowMs)
                    }
                    Sensor.TYPE_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                        SensorManager.getOrientation(rotMatrix, orientation)
                        reducer.onRotationAzimuth(orientation[0].toDouble(), false, nowMs)
                    }
                    Sensor.TYPE_GYROSCOPE -> if (event.values.size >= 3) {
                        reducer.onGyroZ(event.values[2].toDouble(), event.timestamp, nowMs)
                    } else null
                    Sensor.TYPE_LINEAR_ACCELERATION -> if (event.values.size >= 3) {
                        val ax = event.values[0]; val ay = event.values[1]; val az = event.values[2]
                        reducer.onAccelMagnitude(sqrt(ax * ax + ay * ay + az * az))
                        null
                    } else null
                    Sensor.TYPE_ACCELEROMETER -> if (event.values.size >= 3) {
                        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
                        if (!hasGravity) {
                            gravX = x; gravY = y; gravZ = z; hasGravity = true
                        } else {
                            gravX = GRAV_ALPHA * gravX + (1f - GRAV_ALPHA) * x
                            gravY = GRAV_ALPHA * gravY + (1f - GRAV_ALPHA) * y
                            gravZ = GRAV_ALPHA * gravZ + (1f - GRAV_ALPHA) * z
                        }
                        val lx = x - gravX; val ly = y - gravY; val lz = z - gravZ
                        reducer.onAccelMagnitude(sqrt(lx * lx + ly * ly + lz * lz))
                        null
                    } else null
                    else -> null
                }
            }
            if (updated != null) _pose.value = updated
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun start(scope: CoroutineScope) {
        stop()
        val sm = sensorManager
        if (sm == null) {
            _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.NO_STEP_DETECTOR)
            return
        }
        val thread = HandlerThread("wiprober-pdr").apply { start() }
        val handler = Handler(thread.looper)
        sensorThread = thread
        sensorHandler = handler
        running = true
        registerSensors(sm, handler)
    }

    override fun stop() {
        if (!running && sensorThread == null) return
        running = false
        sensorManager?.unregisterListener(listener)
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        hasGravity = false
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        val snap = synchronized(lock) { reducer.reset(xM, yM, yawRad) }
        _pose.value = snap
    }

    override fun updateSettings(settings: MapperSettings) {
        val antiMetalChanged = synchronized(lock) {
            val changed = this.settings.antiMetalGyroOnly != settings.antiMetalGyroOnly
            this.settings = settings
            reducer.updateSettings(settings)
            changed
        }
        val sm = sensorManager
        val handler = sensorHandler
        if (running && antiMetalChanged && sm != null && handler != null) {
            sm.unregisterListener(listener)
            registerSensors(sm, handler)
        }
    }

    fun calibrateStepLength(knownDistanceM: Double, measuredSteps: Int): Double =
        synchronized(lock) { reducer.calibrateStepLength(knownDistanceM, measuredSteps) }

    private fun registerSensors(sm: SensorManager, handler: Handler) {
        val activityGranted = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.ACTIVITY_RECOGNITION
        ) == PackageManager.PERMISSION_GRANTED
        var stepOk = false
        var fallback: TrackingFallbackReason? = null
        if (!activityGranted) {
            fallback = TrackingFallbackReason.MISSING_ACTIVITY_RECOGNITION
        } else {
            val stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            stepOk = stepSensor != null && sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
            if (!stepOk) fallback = TrackingFallbackReason.NO_STEP_DETECTOR
        }
        val antiMetal = synchronized(lock) { settings.antiMetalGyroOnly }
        val gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val geomagRot = if (!antiMetal) sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) else null
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val rotOk = when {
            antiMetal -> gameRot != null && sm.registerListener(listener, gameRot, SensorManager.SENSOR_DELAY_GAME, handler)
            else -> (geomagRot != null && sm.registerListener(listener, geomagRot, SensorManager.SENSOR_DELAY_GAME, handler)) ||
                (gameRot != null && sm.registerListener(listener, gameRot, SensorManager.SENSOR_DELAY_GAME, handler))
        }
        val gyroOk = gyro != null && sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME, handler)
        val linAcc = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linAcc != null) {
            sm.registerListener(listener, linAcc, SensorManager.SENSOR_DELAY_GAME, handler)
        } else {
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { acc ->
                sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_GAME, handler)
            }
        }
        val orientationOk = rotOk || gyroOk
        if (!orientationOk && fallback == null) fallback = TrackingFallbackReason.NO_ORIENTATION_SENSOR
        val health = if (stepOk && orientationOk) ProviderHealth.TRACKING else ProviderHealth.TRACKING_LOST
        _status.value = ProviderStatus(source, health, fallback)
    }

    private companion object {
        const val GRAV_ALPHA = 0.8f
    }
}
