package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.MillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Live state for the guided 10 m step-length calibration workflow. */
data class StepCalibrationState(
    val active: Boolean = false, val targetDistanceM: Double = 10.0,
    val startStepCount: Int = 0, val elapsedSteps: Int = 0, val calibratedStepLengthCm: Int? = null
)

/** Local-frame GPS fix fed from Android LocationManager when `TrackingMode.GPS` is active. */
data class GpsLocalFix(val xM: Double, val yM: Double, val accuracyM: Float, val timestampMs: Long)

/**
 * Pure deterministic, JVM-testable C0-continuous fusion state machine.
 * Demotions (`ARCORE -> NATIVE_VIO -> PDR`) happen immediately; promotions require [recoveryStableTicks] ticks.
 * Every tier switch re-anchors position & yaw offset so output `(xM, yM, yawRad)` never jumps.
 */
class TrackingFusionStateMachine(
    private val recoveryStableTicks: Int = 5,
    private val maxStepJumpM: Double = 3.5
) {
    private var activeSource: TrackingSource = TrackingSource.PDR
    private var worldX = 0.0; private var worldY = 0.0; private var worldYaw = 0.0
    private var worldDist = 0.0; private var lastStepCount = 0
    private val lastRawPose = HashMap<TrackingSource, Pose2D>(4)
    private val yawOffsetRad = HashMap<TrackingSource, Double>(4)
    private var pendingPromoteSource: TrackingSource? = null
    private var promotionStableCount = 0

    fun currentSource(): TrackingSource = activeSource

    fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0): Pose2D {
        worldX = if (xM.isFinite()) xM else 0.0; worldY = if (yM.isFinite()) yM else 0.0
        worldYaw = normalizeAngleRad(yawRad); worldDist = 0.0; lastStepCount = 0
        activeSource = TrackingSource.PDR; lastRawPose.clear(); yawOffsetRad.clear()
        pendingPromoteSource = null; promotionStableCount = 0
        return Pose2D(worldX, worldY, worldYaw, 0.5f, activeSource)
    }

    fun step(
        mode: TrackingMode,
        arPose: Pose2D, arStatus: ProviderStatus,
        vioPose: Pose2D, vioStatus: ProviderStatus,
        pdrPose: Pose2D, pdrStatus: ProviderStatus,
        gpsFix: GpsLocalFix?, gpsMaxAccuracyM: Float, nowMs: Long
    ): Pose2D {
        val nextSource = applyHysteresis(selectDesiredSource(mode.canonical(), arStatus, vioStatus, gpsFix, gpsMaxAccuracyM, nowMs))
        val raw = when (nextSource) {
            TrackingSource.ARCORE -> arPose
            TrackingSource.NATIVE_VIO -> vioPose
            TrackingSource.PDR -> pdrPose
            TrackingSource.GPS -> Pose2D(
                xM = gpsFix?.xM ?: worldX, yM = gpsFix?.yM ?: worldY, yawRad = pdrPose.yawRad,
                confidence = gpsFix?.let { (1f - it.accuracyM / 25f).coerceIn(0.4f, 0.9f) } ?: 0.3f,
                source = TrackingSource.GPS, stepCount = pdrPose.stepCount, timestampMs = gpsFix?.timestampMs ?: nowMs
            )
        }
        if (pdrPose.stepCount > lastStepCount) lastStepCount = pdrPose.stepCount
        if (nextSource != activeSource || nextSource !in lastRawPose) {
            activeSource = nextSource; lastRawPose[nextSource] = raw
            yawOffsetRad[nextSource] = shortestAngleDeltaRad(raw.yawRad, worldYaw)
            return Pose2D(worldX, worldY, worldYaw, raw.confidence, activeSource, lastStepCount, worldDist, nowMs)
        }
        val prev = lastRawPose[nextSource] ?: raw
        val offset = yawOffsetRad[nextSource] ?: 0.0
        val dxRaw = raw.xM - prev.xM; val dyRaw = raw.yM - prev.yM
        // CW-from-North heading rotation: x = sin(yaw), y = cos(yaw).
        val cosO = cos(offset); val sinO = sin(offset)
        val dxW = dxRaw * cosO + dyRaw * sinO; val dyW = -dxRaw * sinO + dyRaw * cosO
        val stepDist = hypot(dxW, dyW)
        if (stepDist.isFinite() && stepDist <= maxStepJumpM) { worldX += dxW; worldY += dyW; worldDist += stepDist }
        if (raw.yawRad.isFinite()) worldYaw = normalizeAngleRad(raw.yawRad + offset)
        lastRawPose[nextSource] = raw
        val conf = if (nextSource == TrackingSource.PDR && pdrStatus.health != ProviderHealth.TRACKING) 0.3f else raw.confidence
        return Pose2D(worldX, worldY, worldYaw, conf, activeSource, lastStepCount, worldDist, nowMs)
    }

    private fun selectDesiredSource(
        mode: TrackingMode, arStatus: ProviderStatus, vioStatus: ProviderStatus,
        gpsFix: GpsLocalFix?, gpsMaxAccuracyM: Float, nowMs: Long
    ): TrackingSource = when (mode) {
        TrackingMode.AUTO_AR_VIO_PDR -> when {
            arStatus.health == ProviderHealth.TRACKING -> TrackingSource.ARCORE
            vioStatus.health == ProviderHealth.TRACKING -> TrackingSource.NATIVE_VIO
            else -> TrackingSource.PDR
        }
        TrackingMode.NATIVE_VIO -> if (vioStatus.health == ProviderHealth.TRACKING) TrackingSource.NATIVE_VIO else TrackingSource.PDR
        TrackingMode.PDR_ONLY -> TrackingSource.PDR
        TrackingMode.GPS -> if (gpsFix != null && nowMs - gpsFix.timestampMs <= GPS_STALE_MS && gpsFix.accuracyM <= gpsMaxAccuracyM) TrackingSource.GPS else TrackingSource.PDR
        else -> TrackingSource.PDR
    }

    private fun applyHysteresis(desired: TrackingSource): TrackingSource {
        if (desired == activeSource) { pendingPromoteSource = null; promotionStableCount = 0; return activeSource }
        if (tierRank(desired) < tierRank(activeSource)) { pendingPromoteSource = null; promotionStableCount = 0; return desired }
        if (pendingPromoteSource == desired) promotionStableCount++ else { pendingPromoteSource = desired; promotionStableCount = 1 }
        return if (promotionStableCount >= recoveryStableTicks) { pendingPromoteSource = null; promotionStableCount = 0; desired } else activeSource
    }

    private fun tierRank(source: TrackingSource): Int = when (source) {
        TrackingSource.ARCORE -> 3; TrackingSource.NATIVE_VIO -> 2; TrackingSource.GPS -> 2; TrackingSource.PDR -> 1
    }

    private companion object { const val GPS_STALE_MS = 10_000L }
}

/**
 * Orchestrates the 3-tier offline tracking stack (`ARCORE -> NATIVE_VIO -> PDR`) with camera HAL exclusivity,
 * zero-jump C0 pose handoff, and a guided 10 m step-length calibration helper.
 */
class TrackingOrchestrator(
    private val pdrProvider: PdrProvider,
    private val nativeVioProvider: NativeVioProvider,
    private val arCoreProvider: ArCoreOptionalProvider,
    initialSettings: MapperSettings = MapperSettings(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) {
    private val stateMachine = TrackingFusionStateMachine()
    private val _pose = MutableStateFlow(Pose2D()); val pose: StateFlow<Pose2D> = _pose.asStateFlow()
    private val _diagnostics = MutableStateFlow(TrackingDiagnostics(requestedMode = initialSettings.trackingMode))
    val diagnostics: StateFlow<TrackingDiagnostics> = _diagnostics.asStateFlow()
    private val _calibrationState = MutableStateFlow(StepCalibrationState())
    val calibrationState: StateFlow<StepCalibrationState> = _calibrationState.asStateFlow()

    @Volatile private var currentSettings: MapperSettings = initialSettings
    @Volatile private var latestGpsFix: GpsLocalFix? = null
    private var gpsOriginLat = Double.NaN; private var gpsOriginLon = Double.NaN
    private var orchestratorJob: Job? = null; private var activeScope: CoroutineScope? = null
    private var arRunning = false; private var vioRunning = false; private var arLostSinceMs = -1L

    fun attachCameraLifecycle(owner: LifecycleOwner?) = nativeVioProvider.attachLifecycleOwner(owner)
    fun bindArCameraTexture(textureId: Int) = arCoreProvider.bindCameraTextureName(textureId)

    fun start(scope: CoroutineScope, settings: MapperSettings = currentSettings) {
        stop(); currentSettings = settings; activeScope = scope
        pdrProvider.updateSettings(settings); nativeVioProvider.updateSettings(settings); arCoreProvider.updateSettings(settings)
        pdrProvider.start(scope); configureCameraTier(scope, settings.trackingMode.canonical())
        orchestratorJob = scope.launch(dispatchers.default) {
            while (isActive) { tickOnce(clock.now()); delay(TICK_INTERVAL_MS) }
        }
    }

    fun updateSettings(settings: MapperSettings) {
        val prevMode = currentSettings.trackingMode.canonical(); currentSettings = settings
        pdrProvider.updateSettings(settings); nativeVioProvider.updateSettings(settings); arCoreProvider.updateSettings(settings)
        val scope = activeScope
        if (scope != null && prevMode != settings.trackingMode.canonical()) configureCameraTier(scope, settings.trackingMode.canonical())
    }

    fun stop() {
        orchestratorJob?.cancel(); orchestratorJob = null; activeScope = null
        stopAr(); stopVio(); pdrProvider.stop(); arLostSinceMs = -1L
    }

    fun reset(xM: Double = 0.0, yM: Double = 0.0, yawRad: Double = 0.0) {
        pdrProvider.reset(xM, yM, yawRad); nativeVioProvider.reset(xM, yM, yawRad); arCoreProvider.reset(xM, yM, yawRad)
        gpsOriginLat = Double.NaN; gpsOriginLon = Double.NaN; latestGpsFix = null
        _pose.value = stateMachine.reset(xM, yM, yawRad)
    }

    fun ingestGpsFix(latitude: Double, longitude: Double, accuracyM: Float, timestampMs: Long = clock.now()) {
        if (!latitude.isFinite() || !longitude.isFinite() || !accuracyM.isFinite() || accuracyM < 0f) return
        if (gpsOriginLat.isNaN() && accuracyM <= currentSettings.gpsMaxAccuracyM) { gpsOriginLat = latitude; gpsOriginLon = longitude }
        if (gpsOriginLat.isNaN()) return
        val xM = (longitude - gpsOriginLon) * METERS_PER_DEG_LAT * cos(Math.toRadians(gpsOriginLat))
        val yM = (latitude - gpsOriginLat) * METERS_PER_DEG_LAT
        latestGpsFix = GpsLocalFix(xM, yM, accuracyM, timestampMs)
    }

    fun startStepCalibration(targetDistanceM: Double = 10.0) {
        require(targetDistanceM.isFinite() && targetDistanceM > 0.0) { "targetDistanceM must be > 0" }
        _calibrationState.value = StepCalibrationState(true, targetDistanceM, pdrProvider.pose.value.stepCount, 0)
    }

    fun finishStepCalibration(): Result<Int> {
        val cal = _calibrationState.value
        if (!cal.active) return Result.failure(IllegalStateException("Calibration is not active"))
        val elapsed = (pdrProvider.pose.value.stepCount - cal.startStepCount).coerceAtLeast(0)
        if (elapsed <= 0) { _calibrationState.value = cal.copy(active = false); return Result.failure(IllegalArgumentException("Walk at least 1 step before completing calibration")) }
        val stepCm = (pdrProvider.calibrateStepLength(cal.targetDistanceM, elapsed) * 100.0).toInt().coerceIn(30, 150)
        currentSettings = currentSettings.copy(stepLengthCm = stepCm)
        _calibrationState.value = cal.copy(active = false, elapsedSteps = elapsed, calibratedStepLengthCm = stepCm)
        return Result.success(stepCm)
    }

    fun cancelStepCalibration() { _calibrationState.value = StepCalibrationState() }

    private fun tickOnce(nowMs: Long) {
        val arStatus = arCoreProvider.status.value; val vioStatus = nativeVioProvider.status.value
        val pdrStatus = pdrProvider.status.value; val pdrPose = pdrProvider.pose.value
        val scope = activeScope
        if (scope != null && currentSettings.trackingMode.canonical() == TrackingMode.AUTO_AR_VIO_PDR && arRunning && !vioRunning) {
            val degraded = arStatus.health == ProviderHealth.UNAVAILABLE || arStatus.health == ProviderHealth.ERROR
            val lost = arStatus.health == ProviderHealth.LOW_LIGHT || arStatus.health == ProviderHealth.TRACKING_LOST
            when {
                degraded -> { stopAr(); startVio(scope) }
                lost && arLostSinceMs < 0L -> arLostSinceMs = nowMs
                lost && nowMs - arLostSinceMs >= AR_HANDOFF_MS -> { stopAr(); startVio(scope) }
                !lost -> arLostSinceMs = -1L
            }
        }
        val fused = stateMachine.step(
            currentSettings.trackingMode, arCoreProvider.pose.value, arStatus,
            nativeVioProvider.pose.value, vioStatus, pdrPose, pdrStatus,
            latestGpsFix, currentSettings.gpsMaxAccuracyM, nowMs
        )
        _pose.value = fused
        val cal = _calibrationState.value
        if (cal.active) _calibrationState.value = cal.copy(elapsedSteps = (pdrPose.stepCount - cal.startStepCount).coerceAtLeast(0))
        val fallbacks = buildSet { arStatus.reason?.let(::add); vioStatus.reason?.let(::add); pdrStatus.reason?.let(::add) }
        _diagnostics.value = TrackingDiagnostics(fused.source, currentSettings.trackingMode, arStatus, vioStatus, pdrStatus, fallbacks, _calibrationState.value.active)
    }

    private fun configureCameraTier(scope: CoroutineScope, mode: TrackingMode) {
        arLostSinceMs = -1L
        when (mode) {
            TrackingMode.AUTO_AR_VIO_PDR -> if (arCoreProvider.checkAvailabilitySilently() == ArCoreAvailability.AVAILABLE) { stopVio(); startAr(scope) } else { stopAr(); startVio(scope) }
            TrackingMode.NATIVE_VIO -> { stopAr(); startVio(scope) }
            TrackingMode.PDR_ONLY, TrackingMode.GPS -> { stopAr(); stopVio() }
            else -> { stopAr(); stopVio() }
        }
    }

    private fun startAr(scope: CoroutineScope) { if (!arRunning) { arRunning = true; arCoreProvider.start(scope) } }
    private fun stopAr() { if (arRunning) { arRunning = false; arCoreProvider.stop() } }
    private fun startVio(scope: CoroutineScope) { if (!vioRunning) { vioRunning = true; nativeVioProvider.start(scope) } }
    private fun stopVio() { if (vioRunning) { vioRunning = false; nativeVioProvider.stop() } }

    companion object {
        private const val TICK_INTERVAL_MS = 66L
        private const val AR_HANDOFF_MS = 2_000L
        private const val METERS_PER_DEG_LAT = 111_320.0

        /** Creates an orchestrator wired so Native VIO receives live PDR gyro yaw and metric distance. */
        fun create(
            context: Context,
            initialSettings: MapperSettings = MapperSettings(),
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): TrackingOrchestrator {
            val pdr = PdrProvider(context, initialSettings)
            val vio = NativeVioProvider(context, { pdr.pose.value.yawRad }, { pdr.pose.value.distanceM }, initialSettings, dispatchers)
            return TrackingOrchestrator(pdr, vio, ArCoreOptionalProvider(context, dispatchers), initialSettings, dispatchers)
        }
    }
}
