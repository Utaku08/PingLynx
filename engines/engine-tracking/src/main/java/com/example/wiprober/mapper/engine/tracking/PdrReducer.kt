package com.example.wiprober.mapper.engine.tracking

import com.example.wiprober.mapper.engine.MapperSettings
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure JVM-testable, zero-allocation PDR reducer with:
 * - Weinberg step-length modulation + 10 m calibration
 * - Anti-metal gyro-only heading (ignores geomagnetic rotation vector when enabled)
 * - Fused GPS accuracy gate projecting accepted fixes into a local ENU frame
 */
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

    private var gpsOriginLat = Double.NaN
    private var gpsOriginLon = Double.NaN
    private var gpsGateState = GpsGateState()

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

    /** Evaluates one raw GPS fix against [maxAccuracyM] and projects accepted fixes into local ENU meters. */
    fun evaluateGpsFix(
        latitude: Double,
        longitude: Double,
        accuracyM: Float,
        timestampMs: Long,
        maxAccuracyM: Float
    ): GpsGateState {
        if (!latitude.isFinite() || !longitude.isFinite() || !accuracyM.isFinite() || accuracyM < 0f) {
            gpsGateState = gpsGateState.copy(accepted = false)
            return gpsGateState
        }
        if (!maxAccuracyM.isFinite() || maxAccuracyM <= 0f || accuracyM > maxAccuracyM) {
            gpsGateState = gpsGateState.copy(accepted = false, lastRawAccuracyM = accuracyM)
            return gpsGateState
        }
        if (gpsOriginLat.isNaN()) {
            gpsOriginLat = latitude
            gpsOriginLon = longitude
        }
        val localX = (longitude - gpsOriginLon) * METERS_PER_DEG_LAT * cos(Math.toRadians(gpsOriginLat))
        val localY = (latitude - gpsOriginLat) * METERS_PER_DEG_LAT
        val localFix = GpsLocalFix(localX, localY, accuracyM, timestampMs)
        val anchor = GpsAnchorFix(latitude, longitude, accuracyM, localX, localY, timestampMs)
        gpsGateState = GpsGateState(
            accepted = true,
            lastRawAccuracyM = accuracyM,
            lastAcceptedFix = localFix,
            lastAcceptedAnchor = anchor
        )
        return gpsGateState
    }

    fun currentGpsGate(): GpsGateState = gpsGateState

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
        baseStepLengthM = (settings.stepLengthCm / 100.0).coerceIn(0.30, 1.50)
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
        this.gpsOriginLat = Double.NaN
        this.gpsOriginLon = Double.NaN
        this.gpsGateState = GpsGateState()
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
        const val METERS_PER_DEG_LAT = 111_320.0
        private const val MAX_GYRO_DT_SEC = 0.5
    }
}
