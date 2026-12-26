package com.example.wiprober.mapper.engine.tracking

import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI

/** Active localization tier backing the current [Pose2D]. */
enum class TrackingSource { ARCORE, NATIVE_VIO, PDR, GPS }

/** Normalized runtime health for any tracking provider. */
enum class ProviderHealth { UNAVAILABLE, INITIALIZING, TRACKING, LOW_LIGHT, TRACKING_LOST, ERROR }

/** Structured reason explaining why a tracking tier is unavailable or degraded. */
enum class TrackingFallbackReason {
    ARCORE_NOT_IN_CLASSPATH,
    ARCORE_UNSUPPORTED_DEVICE,
    ARCORE_NOT_INSTALLED,
    ARCORE_SESSION_ERROR,
    ARCORE_TRACKING_LOST,
    CAMERA_PERMISSION_DENIED,
    CAMERA_BIND_FAILED,
    VIO_LOW_LIGHT,
    VIO_LOW_TEXTURE,
    VIO_TRACKING_LOST,
    MISSING_ACTIVITY_RECOGNITION,
    NO_STEP_DETECTOR,
    NO_ORIENTATION_SENSOR,
    GPS_UNAVAILABLE
}

/**
 * Common metric 2D pose contract emitted by all tracking tiers.
 * Heading [yawRad] uses clockwise-from-North radians in `[0, 2π)` so `x = sin(yaw)`, `y = cos(yaw)`.
 */
data class Pose2D(
    val xM: Double = 0.0,
    val yM: Double = 0.0,
    val yawRad: Double = 0.0,
    val confidence: Float = 0f,
    val source: TrackingSource = TrackingSource.PDR,
    val stepCount: Int = 0,
    val distanceM: Double = 0.0,
    val timestampMs: Long = 0L
)

/** Live health and throughput snapshot for one tracking provider. */
data class ProviderStatus(
    val source: TrackingSource,
    val health: ProviderHealth = ProviderHealth.UNAVAILABLE,
    val reason: TrackingFallbackReason? = null,
    val fps: Float = 0f,
    val meanLuma: Float = 0f
)

/** Aggregated diagnostic snapshot emitted by [TrackingOrchestrator]. */
data class TrackingDiagnostics(
    val activeSource: TrackingSource = TrackingSource.PDR,
    val requestedMode: TrackingMode = TrackingMode.AUTO_AR_VIO_PDR,
    val arStatus: ProviderStatus = ProviderStatus(TrackingSource.ARCORE),
    val vioStatus: ProviderStatus = ProviderStatus(TrackingSource.NATIVE_VIO),
    val pdrStatus: ProviderStatus = ProviderStatus(TrackingSource.PDR),
    val activeFallbacks: Set<TrackingFallbackReason> = emptySet(),
    val calibrationActive: Boolean = false
)

/** Uniform lifecycle and telemetry contract implemented by all 3 tracking tiers. */
interface TrackingProvider {
    val source: TrackingSource
    val pose: StateFlow<Pose2D>
    val status: StateFlow<ProviderStatus>
    fun start(scope: CoroutineScope)
    fun stop()
    fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0)
    fun updateSettings(settings: MapperSettings)
}

/** Wraps [rad] into `[0.0, 2π)`; non-finite inputs map to `0.0`. */
fun normalizeAngleRad(rad: Double): Double {
    if (!rad.isFinite()) return 0.0
    val twoPi = 2.0 * PI
    val mod = rad % twoPi
    return if (mod < 0.0) mod + twoPi else mod
}

/** Returns signed shortest angular delta `toRad - fromRad` in `[-π, π]`. */
fun shortestAngleDeltaRad(fromRad: Double, toRad: Double): Double {
    if (!fromRad.isFinite() || !toRad.isFinite()) return 0.0
    var diff = (toRad - fromRad) % (2.0 * PI)
    if (diff > PI) diff -= 2.0 * PI
    if (diff < -PI) diff += 2.0 * PI
    return diff
}
