package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.example.wiprober.MillisClock
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.mapper.engine.MapperSettings
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tier-3 Android PDR provider using `TYPE_STEP_DETECTOR`, `TYPE_GAME_ROTATION_VECTOR` (anti-metal default),
 * gyroscope fallback, linear acceleration for Weinberg modulation, and a fused GPS accuracy gate.
 * Runs all sensor callbacks on a dedicated [HandlerThread] (zero MainThread work).
 */
class PdrProvider(
    context: Context,
    initialSettings: MapperSettings = MapperSettings(),
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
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

    private val _gpsGate = MutableStateFlow(GpsGateState())
    val gpsGate: StateFlow<GpsGateState> = _gpsGate.asStateFlow()

    // Pre-allocated scratch buffers for zero-allocation SensorEvent handling.
    private val rotMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var gravX = 0f
    private var gravY = 0f
    private var gravZ = 0f
    private var hasGravity = false
    private var accelStepFallbackEnabled = false
    private var accelPeakArmed = true
    private var lastFallbackStepMs = 0L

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
                        handleLinearAccelLocked(sqrt(ax * ax + ay * ay + az * az), nowMs)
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
                        handleLinearAccelLocked(sqrt(lx * lx + ly * ly + lz * lz), nowMs)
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
        val thread = HandlerThread("pinglynx-pdr").apply { start() }
        val handler = Handler(thread.looper)
        sensorThread = thread
        sensorHandler = handler
        running = true
        registerSensors(sm, handler)
    }

    override fun stop() {
        if (!running && sensorThread == null) return
        running = false
        runCatching { sensorManager?.unregisterListener(listener) }
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        hasGravity = false
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        val snap = synchronized(lock) { reducer.reset(xM, yM, yawRad) }
        _pose.value = snap
        _gpsGate.value = GpsGateState()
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
            runCatching { sm.unregisterListener(listener) }
            registerSensors(sm, handler)
        }
    }

    /** Evaluates a raw GPS fix through the accuracy gate; returns the accepted anchor or `null`. */
    fun ingestGpsFix(
        latitude: Double,
        longitude: Double,
        accuracyM: Float,
        timestampMs: Long = clock.now()
    ): GpsAnchorFix? {
        val gate = synchronized(lock) {
            reducer.evaluateGpsFix(latitude, longitude, accuracyM, timestampMs, settings.gpsMaxAccuracyM)
        }
        _gpsGate.value = gate
        return if (gate.accepted) gate.lastAcceptedAnchor else null
    }

    fun calibrateStepLength(knownDistanceM: Double, measuredSteps: Int): Double =
        synchronized(lock) { reducer.calibrateStepLength(knownDistanceM, measuredSteps) }

    fun onStepDetectorEventForTest(nowMs: Long): Pose2D =
        synchronized(lock) { reducer.onStepDetected(nowMs) }.also { _pose.value = it }

    fun onLinearAccelForTest(magMps2: Float, nowMs: Long, enableFallback: Boolean = true): Pose2D? {
        val updated = synchronized(lock) {
            accelStepFallbackEnabled = enableFallback
            handleLinearAccelLocked(magMps2, nowMs)
        }
        if (updated != null) _pose.value = updated
        return updated
    }

    private fun handleLinearAccelLocked(magMps2: Float, nowMs: Long): Pose2D? {
        reducer.onAccelMagnitude(magMps2)
        if (!accelStepFallbackEnabled || !magMps2.isFinite()) return null
        if (magMps2 < ACCEL_REARM_MPS2) {
            accelPeakArmed = true
            return null
        }
        if (magMps2 >= ACCEL_STEP_THRESHOLD_MPS2 && accelPeakArmed && nowMs - lastFallbackStepMs >= MIN_STEP_INTERVAL_MS) {
            accelPeakArmed = false
            lastFallbackStepMs = nowMs
            return reducer.onStepDetected(nowMs)
        }
        return null
    }

    private fun registerSensors(sm: SensorManager, handler: Handler) {
        val activityGranted = accessGuard.check(AccessCapability.ACTIVITY_RECOGNITION) is AccessCheckResult.Granted
        var stepOk = false
        var fallback: TrackingFallbackReason? = null
        if (!activityGranted) {
            fallback = TrackingFallbackReason.MISSING_ACTIVITY_RECOGNITION
        } else {
            val stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            stepOk = stepSensor != null && runCatching {
                sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
            }.getOrDefault(false)
            if (!stepOk) fallback = TrackingFallbackReason.NO_STEP_DETECTOR
        }
        synchronized(lock) {
            accelStepFallbackEnabled = !stepOk
            accelPeakArmed = true
            lastFallbackStepMs = 0L
        }
        val antiMetal = synchronized(lock) { settings.antiMetalGyroOnly }
        val gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val geomagRot = if (!antiMetal) sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) else null
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val rotOk = when {
            antiMetal -> gameRot != null && runCatching {
                sm.registerListener(listener, gameRot, SensorManager.SENSOR_DELAY_GAME, handler)
            }.getOrDefault(false)
            else -> (geomagRot != null && runCatching {
                sm.registerListener(listener, geomagRot, SensorManager.SENSOR_DELAY_GAME, handler)
            }.getOrDefault(false)) || (gameRot != null && runCatching {
                sm.registerListener(listener, gameRot, SensorManager.SENSOR_DELAY_GAME, handler)
            }.getOrDefault(false))
        }
        val gyroOk = gyro != null && runCatching {
            sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME, handler)
        }.getOrDefault(false)
        val linAcc = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linAcc != null) {
            runCatching { sm.registerListener(listener, linAcc, SensorManager.SENSOR_DELAY_GAME, handler) }
        } else {
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { acc ->
                runCatching { sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_GAME, handler) }
            }
        }
        val orientationOk = rotOk || gyroOk
        if (!orientationOk && fallback == null) fallback = TrackingFallbackReason.NO_ORIENTATION_SENSOR
        val health = if (stepOk && orientationOk) ProviderHealth.TRACKING else ProviderHealth.TRACKING_LOST
        _status.value = ProviderStatus(source, health, fallback)
    }

    private companion object {
        const val GRAV_ALPHA = 0.8f
        const val ACCEL_STEP_THRESHOLD_MPS2 = 2.2f
        const val ACCEL_REARM_MPS2 = 0.9f
        const val MIN_STEP_INTERVAL_MS = 320L
    }
}
