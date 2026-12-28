package com.example.wiprober.mapper.engine.tracking

import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import kotlin.math.PI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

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
    CAMERA_HAL_BUSY,
    CAMERA_BIND_FAILED,
    VIO_LOW_LIGHT,
    VIO_LOW_TEXTURE,
    VIO_TRACKING_LOST,
    MISSING_ACTIVITY_RECOGNITION,
    NO_STEP_DETECTOR,
    NO_ORIENTATION_SENSOR,
    GPS_UNAVAILABLE
}

/** Explicit ARCore operational status required by M3 callers and diagnostics HUD. */
enum class ArCoreStatus {
    ACTIVE,
    UNSUPPORTED,
    SERVICES_NOT_INSTALLED,
    CAMERA_DENIED
}

/** Silent ARCore availability outcome (never triggers Play Store prompts). */
enum class ArCoreAvailability {
    AVAILABLE,
    CHECKING,
    NOT_IN_CLASSPATH,
    UNSUPPORTED_DEVICE,
    NOT_INSTALLED,
    CAMERA_PERMISSION_DENIED,
    FEATURE_DISABLED,
    ERROR;

    /** Maps low-level probe availability into the simplified 4-state [ArCoreStatus]. */
    fun toArCoreStatus(isActive: Boolean = false): ArCoreStatus = when {
        isActive && this == AVAILABLE -> ArCoreStatus.ACTIVE
        this == CAMERA_PERMISSION_DENIED -> ArCoreStatus.CAMERA_DENIED
        this == NOT_INSTALLED -> ArCoreStatus.SERVICES_NOT_INSTALLED
        else -> ArCoreStatus.UNSUPPORTED
    }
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

/** Local-frame GPS fix fed from Android LocationManager when `TrackingMode.GPS` is active. */
data class GpsLocalFix(
    val xM: Double,
    val yM: Double,
    val accuracyM: Float,
    val timestampMs: Long
)

/** Accepted GPS anchor combining geographic coordinates and local metric ENU projection. */
data class GpsAnchorFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float,
    val localX: Double,
    val localY: Double,
    val timestampMs: Long
)

/** Outcome of evaluating one raw GPS fix against the configured accuracy gate. */
data class GpsGateState(
    val accepted: Boolean = false,
    val lastRawAccuracyM: Float? = null,
    val lastAcceptedFix: GpsLocalFix? = null,
    val lastAcceptedAnchor: GpsAnchorFix? = null
)

/** Live state for the guided 10 m step-length calibration workflow. */
data class StepCalibrationState(
    val active: Boolean = false,
    val targetDistanceM: Double = 10.0,
    val startStepCount: Int = 0,
    val elapsedSteps: Int = 0,
    val calibratedStepLengthCm: Int? = null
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

/** User-facing 3-tier localization status and exact ARCore unavailability diagnostics. */
data class TrackingStatus(
    val activeSource: TrackingSource = TrackingSource.PDR,
    val requestedMode: TrackingMode = TrackingMode.AUTO_AR_VIO_PDR,
    val label: String = "PDR Inertiel",
    val activeFps: Float = 0f,
    val arCoreAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING,
    val arCoreStatus: ArCoreStatus = ArCoreStatus.UNSUPPORTED,
    val arCoreReason: String? = null,
    val canInstallArServices: Boolean = false,
    val cameraPermissionMissing: Boolean = false
) {
    companion object {
        fun fromDiagnostics(
            diag: TrackingDiagnostics,
            probedAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING,
            arCoreStatus: ArCoreStatus? = null
        ): TrackingStatus {
            val label = when (diag.activeSource) {
                TrackingSource.ARCORE -> "ARCore Actif"
                TrackingSource.NATIVE_VIO -> "VIO Caméra Natif (sans ARCore)"
                TrackingSource.GPS -> "GPS Extérieur"
                TrackingSource.PDR -> "PDR Inertiel"
            }
            val fps = when (diag.activeSource) {
                TrackingSource.ARCORE -> diag.arStatus.fps
                TrackingSource.NATIVE_VIO -> diag.vioStatus.fps
                else -> 0f
            }
            val arReasonEnum = diag.arStatus.reason
            val camDenied = arReasonEnum == TrackingFallbackReason.CAMERA_PERMISSION_DENIED ||
                diag.vioStatus.reason == TrackingFallbackReason.CAMERA_PERMISSION_DENIED ||
                probedAvailability == ArCoreAvailability.CAMERA_PERMISSION_DENIED
            val notInstalled = arReasonEnum == TrackingFallbackReason.ARCORE_NOT_INSTALLED ||
                probedAvailability == ArCoreAvailability.NOT_INSTALLED
            val unsupported = arReasonEnum == TrackingFallbackReason.ARCORE_UNSUPPORTED_DEVICE ||
                probedAvailability == ArCoreAvailability.UNSUPPORTED_DEVICE
            val resolvedArStatus = arCoreStatus ?: when {
                diag.activeSource == TrackingSource.ARCORE -> ArCoreStatus.ACTIVE
                camDenied -> ArCoreStatus.CAMERA_DENIED
                notInstalled -> ArCoreStatus.SERVICES_NOT_INSTALLED
                else -> ArCoreStatus.UNSUPPORTED
            }
            val reasonText = when {
                diag.activeSource == TrackingSource.ARCORE -> null
                camDenied -> "Permission caméra requise"
                unsupported -> "Appareil non compatible ARCore"
                notInstalled -> "AR Services non installé"
                arReasonEnum == TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH -> "SDK ARCore absent"
                arReasonEnum == TrackingFallbackReason.CAMERA_HAL_BUSY -> "Caméra occupée (fallback VIO/PDR)"
                arReasonEnum == TrackingFallbackReason.ARCORE_TRACKING_LOST -> "Suivi ARCore perdu (relocalisation)"
                arReasonEnum == TrackingFallbackReason.ARCORE_SESSION_ERROR -> "Session ARCore indisponible (fallback VIO/PDR)"
                diag.vioStatus.reason == TrackingFallbackReason.VIO_LOW_LIGHT -> "Lumière faible (fallback PDR)"
                diag.vioStatus.reason == TrackingFallbackReason.VIO_LOW_TEXTURE -> "Surface sans texture (fallback PDR)"
                else -> null
            }
            return TrackingStatus(
                activeSource = diag.activeSource,
                requestedMode = diag.requestedMode.canonical(),
                label = label,
                activeFps = fps,
                arCoreAvailability = probedAvailability,
                arCoreStatus = resolvedArStatus,
                arCoreReason = reasonText,
                canInstallArServices = notInstalled && diag.activeSource != TrackingSource.ARCORE,
                cameraPermissionMissing = camDenied
            )
        }
    }
}

/** Immutable aggregate state emitted by [TrackingEngine] (`EngineContract<TrackingState>`). */
data class TrackingState(
    val pose: Pose2D = Pose2D(),
    val status: TrackingStatus = TrackingStatus(),
    val diagnostics: TrackingDiagnostics = TrackingDiagnostics(),
    val calibration: StepCalibrationState = StepCalibrationState(),
    val lastGpsAnchor: GpsAnchorFix? = null,
    val cameraOwner: CameraSessionOwner = CameraSessionOwner.NONE,
    val arCoreStatus: ArCoreStatus = ArCoreStatus.UNSUPPORTED,
    val timestampMs: Long = 0L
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

/** Authoritative M3 `:engines:engine-tracking` contract (`EngineContract<TrackingState>`). */
interface TrackingEngine : EngineContract<TrackingState> {
    val pose: StateFlow<Pose2D>
    val status: StateFlow<TrackingStatus>
    val diagnostics: StateFlow<TrackingDiagnostics>
    val calibrationState: StateFlow<StepCalibrationState>
    val arCoreStatus: StateFlow<ArCoreStatus>
    val cameraOwner: StateFlow<CameraSessionOwner>

    fun selectMode(mode: TrackingMode)
    fun attachCameraLifecycle(owner: LifecycleOwner?)
    fun bindPreviewSurface(provider: Preview.SurfaceProvider?)
    fun ingestGpsFix(latitude: Double, longitude: Double, accuracyM: Float, timestampMs: Long)
    fun startStepCalibration(targetDistanceM: Double = 10.0)
    fun finishStepCalibration(): AppResult<Int>
    fun cancelStepCalibration()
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
