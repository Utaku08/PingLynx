package com.example.wiprober.mapper.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Active positioning modality backing the current state. */
enum class PositionSource { PDR_ONLY, GPS_LOCKED, PDR_GPS_FUSED }

/** Heading sensor currently driving PDR orientation. */
enum class HeadingSource { GAME_ROTATION_VECTOR, GYROSCOPE, NONE }

/** Non-fatal reasons why a sensor or location feed degraded. */
enum class PositioningFallbackReason {
    MISSING_LOCATION_PERMISSION,
    MISSING_ACTIVITY_RECOGNITION_PERMISSION,
    NO_STEP_DETECTOR,
    NO_ORIENTATION_SENSOR,
    NO_LOCATION_PROVIDER,
    SECURITY_EXCEPTION
}

/** Immutable GPS fix emitted by Android LocationManager. */
data class GpsFix(
    val latitude: Double, val longitude: Double, val accuracyMeters: Float,
    val altitudeMeters: Double? = null, val timestampMs: Long
)

/** Calibration and gating parameters for sensor-fusion PDR. */
data class PdrConfig(
    val stepLengthMeters: Double = 0.72,
    val maxGpsAccuracyMeters: Float = 8.0f,
    val maxGyroDtSeconds: Double = 0.5,
    val minGpsUpdateIntervalMs: Long = 1_000L,
    val minGpsDistanceMeters: Float = 0.5f
) {
    init {
        require(stepLengthMeters.isFinite() && stepLengthMeters in 0.2..2.0) { "stepLengthMeters must be in 0.2..2.0" }
        require(maxGpsAccuracyMeters.isFinite() && maxGpsAccuracyMeters > 0f) { "maxGpsAccuracyMeters must be > 0" }
        require(maxGyroDtSeconds.isFinite() && maxGyroDtSeconds > 0.0) { "maxGyroDtSeconds must be > 0" }
        require(minGpsUpdateIntervalMs >= 100L) { "minGpsUpdateIntervalMs must be >= 100" }
        require(minGpsDistanceMeters.isFinite() && minGpsDistanceMeters >= 0f) { "minGpsDistanceMeters must be >= 0" }
    }
}

/** Immutable fused indoor PDR + gated GPS positioning state. */
data class PositioningState(
    val localX: Double = 0.0, val localY: Double = 0.0, val headingRad: Double = 0.0,
    val totalDistanceMeters: Double = 0.0, val stepCount: Int = 0, val stepLengthMeters: Double = 0.72,
    val source: PositionSource = PositionSource.PDR_ONLY, val headingSource: HeadingSource = HeadingSource.NONE,
    val lastAcceptedGps: GpsFix? = null, val lastRawGpsAccuracyMeters: Float? = null,
    val isGpsAccepted: Boolean = false, val fallbackReasons: Set<PositioningFallbackReason> = emptySet(),
    val timestampMs: Long = 0L
)

/** Discrete sensor or location event consumed by [PdrFusionReducer]. */
sealed interface PositioningEvent {
    data class StepDetected(val timestampMs: Long) : PositioningEvent
    data class GameRotationAzimuth(val azimuthRad: Double, val timestampMs: Long) : PositioningEvent
    data class GyroSample(val omegaZRadPerSec: Double, val timestampNanos: Long, val timestampMs: Long) : PositioningEvent
    data class GpsUpdate(val fix: GpsFix) : PositioningEvent
    data class FallbackReported(val reason: PositioningFallbackReason) : PositioningEvent
}

/** Pure JVM-testable PDR + GPS gating reducer. Uses magnetometer-free heading to avoid metal drift. */
class PdrFusionReducer(private var config: PdrConfig = PdrConfig()) {
    private var gameRotationOffsetRad: Double? = null
    private var pendingReferenceHeadingRad: Double = 0.0
    private var hasGameRotation: Boolean = false
    private var lastGyroTimestampNanos: Long? = null

    fun updateStepLength(meters: Double) {
        require(meters.isFinite() && meters in 0.2..2.0) { "stepLengthMeters must be in 0.2..2.0" }
        config = config.copy(stepLengthMeters = meters)
    }

    fun calibrateStepLength(knownDistanceMeters: Double, measuredSteps: Int): Double {
        require(knownDistanceMeters.isFinite() && knownDistanceMeters > 0.0) { "knownDistanceMeters must be > 0" }
        require(measuredSteps > 0) { "measuredSteps must be > 0" }
        val calibrated = (knownDistanceMeters / measuredSteps).coerceIn(0.3, 1.5)
        config = config.copy(stepLengthMeters = calibrated)
        return calibrated
    }

    fun resetHeadingBaseline(referenceHeadingRad: Double = 0.0) {
        pendingReferenceHeadingRad = normalizeAngleRad(referenceHeadingRad)
        gameRotationOffsetRad = null
        lastGyroTimestampNanos = null
    }

    fun reduce(state: PositioningState, event: PositioningEvent): PositioningState = when (event) {
        is PositioningEvent.GameRotationAzimuth -> {
            if (!event.azimuthRad.isFinite()) state else {
                hasGameRotation = true
                if (gameRotationOffsetRad == null) {
                    gameRotationOffsetRad = pendingReferenceHeadingRad - event.azimuthRad
                }
                val heading = normalizeAngleRad(event.azimuthRad + (gameRotationOffsetRad ?: 0.0))
                state.copy(headingRad = heading, headingSource = HeadingSource.GAME_ROTATION_VECTOR, timestampMs = event.timestampMs)
            }
        }
        is PositioningEvent.GyroSample -> {
            if (hasGameRotation || !event.omegaZRadPerSec.isFinite()) state else {
                val prevNanos = lastGyroTimestampNanos
                lastGyroTimestampNanos = event.timestampNanos
                val dt = prevNanos?.let { (event.timestampNanos - it) / 1_000_000_000.0 }
                if (dt == null || dt <= 0.0 || dt > config.maxGyroDtSeconds) {
                    state.copy(headingSource = HeadingSource.GYROSCOPE, timestampMs = event.timestampMs)
                } else {
                    val heading = normalizeAngleRad(state.headingRad - event.omegaZRadPerSec * dt)
                    state.copy(headingRad = heading, headingSource = HeadingSource.GYROSCOPE, timestampMs = event.timestampMs)
                }
            }
        }
        is PositioningEvent.StepDetected -> {
            val stepLen = config.stepLengthMeters
            val dx = stepLen * sin(state.headingRad)
            val dy = stepLen * cos(state.headingRad)
            val nextSource = if (state.isGpsAccepted) PositionSource.PDR_GPS_FUSED else PositionSource.PDR_ONLY
            state.copy(
                localX = state.localX + dx,
                localY = state.localY + dy,
                totalDistanceMeters = state.totalDistanceMeters + stepLen,
                stepCount = state.stepCount + 1,
                stepLengthMeters = stepLen,
                source = nextSource,
                timestampMs = event.timestampMs
            )
        }
        is PositioningEvent.GpsUpdate -> {
            val fix = event.fix
            if (!isValidFix(fix)) state else {
                val accepted = fix.accuracyMeters <= config.maxGpsAccuracyMeters
                val nextSource = when {
                    accepted && state.stepCount > 0 -> PositionSource.PDR_GPS_FUSED
                    accepted -> PositionSource.GPS_LOCKED
                    else -> PositionSource.PDR_ONLY
                }
                state.copy(
                    lastAcceptedGps = if (accepted) fix else state.lastAcceptedGps,
                    lastRawGpsAccuracyMeters = fix.accuracyMeters,
                    isGpsAccepted = accepted,
                    source = nextSource,
                    timestampMs = fix.timestampMs
                )
            }
        }
        is PositioningEvent.FallbackReported -> state.copy(fallbackReasons = state.fallbackReasons + event.reason)
    }

    private fun isValidFix(fix: GpsFix): Boolean =
        fix.latitude.isFinite() && fix.longitude.isFinite() && fix.accuracyMeters.isFinite() &&
            fix.latitude in -90.0..90.0 && fix.longitude in -180.0..180.0 && fix.accuracyMeters >= 0f
}

/** Testable stream boundary for Android inertial sensors and location fixes. */
interface PositioningSensorSource {
    fun events(config: PdrConfig): Flow<PositioningEvent>
}

/** FOSS Android sensor & LocationManager source (zero Play Services dependency). */
class AndroidPositioningSource(
    context: Context,
    private val clock: MillisClock = SystemMillisClock
) : PositioningSensorSource {
    private val appContext = context.applicationContext
    private val sensorManager: SensorManager? = appContext.getSystemService(SensorManager::class.java)
    private val locationManager: LocationManager? = appContext.getSystemService(LocationManager::class.java)

    @SuppressLint("MissingPermission")
    override fun events(config: PdrConfig): Flow<PositioningEvent> = callbackFlow {
        val rotationMatrix = FloatArray(9)
        val orientation = FloatArray(3)
        val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val nowMs = clock.now()
                when (event.sensor.type) {
                    Sensor.TYPE_STEP_DETECTOR -> trySend(PositioningEvent.StepDetected(nowMs))
                    Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                        SensorManager.getOrientation(rotationMatrix, orientation)
                        trySend(PositioningEvent.GameRotationAzimuth(orientation[0].toDouble(), nowMs))
                    }
                    Sensor.TYPE_GYROSCOPE -> if (event.values.size >= 3) {
                        trySend(PositioningEvent.GyroSample(event.values[2].toDouble(), event.timestamp, nowMs))
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        var locationListener: LocationListener? = null
        val sm = sensorManager
        if (sm == null) {
            trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_STEP_DETECTOR))
            trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_ORIENTATION_SENSOR))
        } else {
            if (!hasPermission(Manifest.permission.ACTIVITY_RECOGNITION)) {
                trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.MISSING_ACTIVITY_RECOGNITION_PERMISSION))
            } else {
                val step = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
                if (step == null || !sm.registerListener(sensorListener, step, SensorManager.SENSOR_DELAY_FASTEST)) {
                    trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_STEP_DETECTOR))
                }
            }
            val gameRot = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val registeredRot = gameRot != null && sm.registerListener(sensorListener, gameRot, SensorManager.SENSOR_DELAY_GAME)
            val registeredGyro = gyro != null && sm.registerListener(sensorListener, gyro, SensorManager.SENSOR_DELAY_GAME)
            if (!registeredRot && !registeredGyro) {
                trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_ORIENTATION_SENSOR))
            }
        }
        val lm = locationManager
        val provider = lm?.let(::selectProvider)
        when {
            !hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ->
                trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.MISSING_LOCATION_PERMISSION))
            lm == null || provider == null ->
                trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_LOCATION_PROVIDER))
            else -> {
                val listener = LocationListener { loc -> trySend(PositioningEvent.GpsUpdate(loc.toGpsFix())) }
                locationListener = listener
                runCatching {
                    lm.getLastKnownLocation(provider)?.let { trySend(PositioningEvent.GpsUpdate(it.toGpsFix())) }
                    lm.requestLocationUpdates(provider, config.minGpsUpdateIntervalMs, config.minGpsDistanceMeters, listener, Looper.getMainLooper())
                }.onFailure { err ->
                    if (err is SecurityException) {
                        trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.SECURITY_EXCEPTION))
                    } else {
                        trySend(PositioningEvent.FallbackReported(PositioningFallbackReason.NO_LOCATION_PROVIDER))
                    }
                }
            }
        }
        awaitClose {
            sm?.unregisterListener(sensorListener)
            locationListener?.let { listener -> runCatching { lm?.removeUpdates(listener) } }
        }
    }

    private fun selectProvider(lm: LocationManager): String? {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        return candidates.firstOrNull { provider ->
            runCatching { lm.allProviders.contains(provider) && lm.isProviderEnabled(provider) }.getOrDefault(false)
        }
    }

    private fun Location.toGpsFix(): GpsFix = GpsFix(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else Float.POSITIVE_INFINITY,
        altitudeMeters = if (hasAltitude()) altitude else null,
        timestampMs = if (time > 0L) time else clock.now()
    )

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}

/** Coordinates lifecycle-safe PDR + GPS fusion behind an immutable [StateFlow]. */
class PositioningEngine(
    private val source: PositioningSensorSource,
    initialConfig: PdrConfig = PdrConfig()
) {
    constructor(context: Context, initialConfig: PdrConfig = PdrConfig()) : this(AndroidPositioningSource(context), initialConfig)

    private var config = initialConfig
    private val reducer = PdrFusionReducer(initialConfig)
    private val _state = MutableStateFlow(PositioningState(stepLengthMeters = initialConfig.stepLengthMeters))
    val state: StateFlow<PositioningState> = _state.asStateFlow()
    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        stop()
        collectJob = scope.launch { source.events(config).collect { event -> applyEvent(event) } }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    fun reset(localX: Double = 0.0, localY: Double = 0.0, headingRad: Double = 0.0) {
        val normalizedHeading = normalizeAngleRad(headingRad)
        reducer.resetHeadingBaseline(normalizedHeading)
        _state.value = PositioningState(localX = localX, localY = localY, headingRad = normalizedHeading, stepLengthMeters = config.stepLengthMeters)
    }

    fun setStepLength(meters: Double) {
        reducer.updateStepLength(meters)
        config = config.copy(stepLengthMeters = meters)
        _state.value = _state.value.copy(stepLengthMeters = meters)
    }

    fun calibrateStepLength(knownDistanceMeters: Double, measuredSteps: Int): Double {
        val calibrated = reducer.calibrateStepLength(knownDistanceMeters, measuredSteps)
        config = config.copy(stepLengthMeters = calibrated)
        _state.value = _state.value.copy(stepLengthMeters = calibrated)
        return calibrated
    }

    fun applyEvent(event: PositioningEvent): PositioningState {
        val updated = reducer.reduce(_state.value, event)
        _state.value = updated
        return updated
    }
}

private fun normalizeAngleRad(rad: Double): Double {
    val twoPi = 2.0 * PI
    val mod = rad % twoPi
    return if (mod < 0.0) mod + twoPi else mod
}
