package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.MillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.BusGpsAnchor
import com.example.wiprober.engine.bus.BusPose2D
import com.example.wiprober.engine.bus.BusTrackingSource
import com.example.wiprober.engine.bus.BusTrackingStatus
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.TrackingMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Explicit serialized lifecycle state machine for M3 tracking transitions. */
enum class TrackingLifecycleState { IDLE, INITIALIZING, TRACKING, RELOCALIZING, FALLBACK_PDR }

/**
 * Authoritative M3 `:engines:engine-tracking` orchestrator (`EngineContract<TrackingState>`).
 *
 * Coordinates the 3-tier offline tracking stack (`ARCORE -> NATIVE_VIO -> PDR`) through ONE
 * mutex-guarded [CameraSessionCoordinator], guarantees zero-jump C0 coordinate handoff across
 * tier switches, uses non-blocking async ARCore GL teardown on `stopTracking()` / `onCleared()`,
 * and publishes metric [BusPose2D], [BusTrackingStatus], and [BusGpsAnchor] updates to [EngineBus].
 */
class TrackingOrchestrator(
    private val pdrProvider: PdrProvider,
    private val nativeVioProvider: NativeVioProvider,
    private val arCoreProvider: ArCoreOptionalProvider,
    private val cameraCoordinator: CameraSessionCoordinator,
    private val engineBus: EngineBus? = null,
    initialSettings: MapperSettings = MapperSettings(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) : TrackingEngine {

    override val id: String = EngineId.M3_TRACKING.key

    private val stateMachine = TrackingFusionStateMachine()
    private val engineScope = SafeCoroutineScope("TrackingOrchestrator", dispatchers.default)
    private val transitionMutex = Mutex()

    private val _lifecycleState = MutableStateFlow(TrackingLifecycleState.IDLE)
    val lifecycleState: StateFlow<TrackingLifecycleState> = _lifecycleState.asStateFlow()

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _pose = MutableStateFlow(Pose2D())
    override val pose: StateFlow<Pose2D> = _pose.asStateFlow()

    private val _diagnostics = MutableStateFlow(TrackingDiagnostics(requestedMode = initialSettings.trackingMode))
    override val diagnostics: StateFlow<TrackingDiagnostics> = _diagnostics.asStateFlow()

    private val _status = MutableStateFlow(
        TrackingStatus.fromDiagnostics(_diagnostics.value, ArCoreAvailability.CHECKING, arCoreProvider.arCoreStatus.value)
    )
    override val status: StateFlow<TrackingStatus> = _status.asStateFlow()

    private val _calibrationState = MutableStateFlow(StepCalibrationState())
    override val calibrationState: StateFlow<StepCalibrationState> = _calibrationState.asStateFlow()

    override val arCoreStatus: StateFlow<ArCoreStatus> = arCoreProvider.arCoreStatus
    override val cameraOwner: StateFlow<CameraSessionOwner> = cameraCoordinator.owner

    private val _data = MutableStateFlow(
        TrackingState(
            pose = _pose.value,
            status = _status.value,
            diagnostics = _diagnostics.value,
            calibration = _calibrationState.value,
            cameraOwner = cameraOwner.value,
            arCoreStatus = arCoreStatus.value
        )
    )
    override val data: StateFlow<TrackingState> = _data.asStateFlow()

    @Volatile private var currentSettings: MapperSettings = initialSettings
    @Volatile private var latestGpsFix: GpsLocalFix? = null
    @Volatile private var lastProbedAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING
    private var orchestratorJob: Job? = null
    private var handoffJob: Job? = null
    @Volatile private var arRunning = false
    @Volatile private var vioRunning = false
    private var arLostSinceMs = -1L
    private var relocalizeAttempts = 0

    override suspend fun start() = transitionMutex.withLock {
        startTrackingLocked(currentSettings)
    }

    override suspend fun stop() = transitionMutex.withLock {
        stopLocked(releaseCameraCoordinator = true)
    }

    /** Serialized mode transition safe to invoke concurrently from any dispatcher. */
    suspend fun switchMode(mode: TrackingMode) = transitionMutex.withLock {
        val canonical = mode.canonical()
        val next = currentSettings.copy(trackingMode = canonical)
        currentSettings = next
        pdrProvider.updateSettings(next)
        nativeVioProvider.updateSettings(next)
        arCoreProvider.updateSettings(next)
        if (orchestratorJob?.isActive == true) {
            _lifecycleState.value = TrackingLifecycleState.INITIALIZING
            configureCameraTierLocked(canonical)
        }
    }

    /** Requests non-destructive ARCore/VIO relocalization while keeping PDR as relay. */
    suspend fun relocalize() = transitionMutex.withLock {
        if (orchestratorJob?.isActive != true) return@withLock
        _lifecycleState.value = TrackingLifecycleState.RELOCALIZING
        arLostSinceMs = clock.now()
    }

    /** Non-blocking start entry point safe for UI / ViewModel callers. */
    fun startTracking(settings: MapperSettings = currentSettings) {
        currentSettings = settings
        _lifecycleState.value = TrackingLifecycleState.INITIALIZING
        engineScope.launchSafe {
            transitionMutex.withLock { startTrackingLocked(settings) }
        }
    }

    /** Non-blocking stop entry point guaranteed safe for `ViewModel.onCleared()` on MainThread. */
    fun stopTracking() {
        orchestratorJob?.cancel()
        orchestratorJob = null
        handoffJob?.cancel()
        handoffJob = null
        arLostSinceMs = -1L
        relocalizeAttempts = 0
        if (arRunning) {
            arRunning = false
            arCoreProvider.stop()
        }
        if (vioRunning) {
            vioRunning = false
            nativeVioProvider.stop()
        }
        pdrProvider.stop()
        _lifecycleState.value = TrackingLifecycleState.IDLE
        updateEngineState(EngineState.Stopped)
    }

    private suspend fun startTrackingLocked(settings: MapperSettings) {
        stopLocked(releaseCameraCoordinator = false)
        currentSettings = settings
        _lifecycleState.value = TrackingLifecycleState.INITIALIZING
        updateEngineState(EngineState.Starting)
        pdrProvider.updateSettings(settings)
        nativeVioProvider.updateSettings(settings)
        arCoreProvider.updateSettings(settings)
        pdrProvider.start(engineScope)
        configureCameraTierLocked(settings.trackingMode.canonical())
        orchestratorJob = engineScope.launchSafe {
            while (isActive) {
                tickOnce(clock.now())
                delay(TICK_INTERVAL_MS)
            }
        }
        updateEngineState(EngineState.Running)
    }

    private suspend fun stopLocked(releaseCameraCoordinator: Boolean) {
        orchestratorJob?.cancel()
        orchestratorJob = null
        handoffJob?.cancel()
        handoffJob = null
        arLostSinceMs = -1L
        relocalizeAttempts = 0
        if (arRunning || releaseCameraCoordinator) {
            arRunning = false
            arCoreProvider.stopAndReleaseCamera()
        }
        if (vioRunning) {
            vioRunning = false
            nativeVioProvider.stop()
        }
        pdrProvider.stop()
        if (releaseCameraCoordinator) {
            withContext(dispatchers.mainImmediate) { cameraCoordinator.releaseAll() }
        }
        _lifecycleState.value = TrackingLifecycleState.IDLE
        updateEngineState(EngineState.Stopped)
    }

    override fun selectMode(mode: TrackingMode) {
        updateSettings(currentSettings.copy(trackingMode = mode.canonical()))
    }

    override fun attachCameraLifecycle(owner: LifecycleOwner?) {
        engineScope.launchSafe {
            withContext(dispatchers.mainImmediate) {
                cameraCoordinator.attachLifecycleOwner(owner)
            }
        }
    }

    override fun bindPreviewSurface(provider: Preview.SurfaceProvider?) {
        engineScope.launchSafe {
            withContext(dispatchers.mainImmediate) {
                cameraCoordinator.bindPreviewSurface(provider)
            }
        }
    }

    fun attachArSurfaceBridge(host: ArCoreLiveSurfaceBridge.Host?) {
        ArCoreLiveSurfaceBridge.attachHost(host)
    }

    fun bindArCameraTexture(textureId: Int) {
        arCoreProvider.bindCameraTextureName(textureId)
    }

    override fun updateSettings(settings: MapperSettings) {
        val prevMode = currentSettings.trackingMode.canonical()
        currentSettings = settings
        pdrProvider.updateSettings(settings)
        nativeVioProvider.updateSettings(settings)
        arCoreProvider.updateSettings(settings)
        if (orchestratorJob?.isActive == true && prevMode != settings.trackingMode.canonical()) {
            engineScope.launchSafe {
                transitionMutex.withLock {
                    _lifecycleState.value = TrackingLifecycleState.INITIALIZING
                    configureCameraTierLocked(settings.trackingMode.canonical())
                }
            }
        }
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        pdrProvider.reset(xM, yM, yawRad)
        nativeVioProvider.reset(xM, yM, yawRad)
        arCoreProvider.reset(xM, yM, yawRad)
        latestGpsFix = null
        engineBus?.clearGpsAnchors()
        val resetPose = stateMachine.reset(xM, yM, yawRad)
        _pose.value = resetPose
        publishSnapshot(resetPose, _diagnostics.value, null)
    }

    override fun ingestGpsFix(latitude: Double, longitude: Double, accuracyM: Float, timestampMs: Long) {
        val accepted = pdrProvider.ingestGpsFix(latitude, longitude, accuracyM, timestampMs) ?: return
        latestGpsFix = GpsLocalFix(accepted.localX, accepted.localY, accepted.accuracyM, accepted.timestampMs)
        engineBus?.publishGpsAnchor(
            BusGpsAnchor(
                latitude = accepted.latitude,
                longitude = accepted.longitude,
                accuracyMeters = accepted.accuracyM,
                localXMeters = accepted.localX,
                localYMeters = accepted.localY,
                timestampMs = accepted.timestampMs
            )
        )
        publishSnapshot(_pose.value, _diagnostics.value, accepted)
    }

    override fun startStepCalibration(targetDistanceM: Double) {
        require(targetDistanceM.isFinite() && targetDistanceM > 0.0) { "targetDistanceM must be > 0" }
        _calibrationState.value = StepCalibrationState(
            active = true,
            targetDistanceM = targetDistanceM,
            startStepCount = pdrProvider.pose.value.stepCount,
            elapsedSteps = 0
        )
    }

    override fun finishStepCalibration(): AppResult<Int> {
        val cal = _calibrationState.value
        if (!cal.active) {
            return AppResult.Failure(ErrorCode.STATE_CONFLICT, "Calibration is not active")
        }
        val elapsed = (pdrProvider.pose.value.stepCount - cal.startStepCount).coerceAtLeast(0)
        if (elapsed <= 0) {
            _calibrationState.value = cal.copy(active = false)
            return AppResult.Failure(ErrorCode.INVALID_INPUT, "Walk at least 1 step before completing calibration")
        }
        val stepCm = (pdrProvider.calibrateStepLength(cal.targetDistanceM, elapsed) * 100.0).toInt().coerceIn(30, 150)
        currentSettings = currentSettings.copy(stepLengthCm = stepCm)
        _calibrationState.value = cal.copy(active = false, elapsedSteps = elapsed, calibratedStepLengthCm = stepCm)
        return AppResult.Success(stepCm)
    }

    override fun cancelStepCalibration() {
        _calibrationState.value = StepCalibrationState()
    }

    private fun tickOnce(nowMs: Long) {
        val arSt = arCoreProvider.status.value
        val vioSt = nativeVioProvider.status.value
        val pdrSt = pdrProvider.status.value
        val pdrPose = pdrProvider.pose.value

        val mode = currentSettings.trackingMode.canonical()
        val arTracking = arSt.health == ProviderHealth.TRACKING
        val vioTracking = vioSt.health == ProviderHealth.TRACKING
        val arLost = arSt.health == ProviderHealth.LOW_LIGHT || arSt.health == ProviderHealth.TRACKING_LOST
        val arDegraded = arSt.health == ProviderHealth.UNAVAILABLE || arSt.health == ProviderHealth.ERROR

        when {
            arTracking || vioTracking -> {
                arLostSinceMs = -1L
                relocalizeAttempts = 0
                _lifecycleState.value = TrackingLifecycleState.TRACKING
            }
            mode == TrackingMode.AUTO_AR_VIO_PDR && arRunning && arLost -> {
                if (arLostSinceMs < 0L) arLostSinceMs = nowMs
                _lifecycleState.value = TrackingLifecycleState.RELOCALIZING
                val backoffMs = minOf(RELOCALIZE_BASE_MS shl relocalizeAttempts.coerceAtMost(3), RELOCALIZE_MAX_MS)
                if (!vioRunning && handoffJob?.isActive != true && nowMs - arLostSinceMs >= backoffMs) {
                    relocalizeAttempts++
                    _lifecycleState.value = TrackingLifecycleState.FALLBACK_PDR
                    handoffArToVio()
                }
            }
            mode == TrackingMode.AUTO_AR_VIO_PDR && arRunning && !vioRunning && handoffJob?.isActive != true && arDegraded -> {
                _lifecycleState.value = TrackingLifecycleState.FALLBACK_PDR
                handoffArToVio()
            }
            mode == TrackingMode.PDR_ONLY || mode == TrackingMode.GPS -> {
                _lifecycleState.value = TrackingLifecycleState.FALLBACK_PDR
            }
        }

        val fused = stateMachine.step(
            currentSettings.trackingMode,
            arCoreProvider.pose.value, arSt,
            nativeVioProvider.pose.value, vioSt,
            pdrPose, pdrSt,
            latestGpsFix, currentSettings.gpsMaxAccuracyM, nowMs
        )
        _pose.value = fused
        val cal = _calibrationState.value
        if (cal.active) {
            _calibrationState.value = cal.copy(elapsedSteps = (pdrPose.stepCount - cal.startStepCount).coerceAtLeast(0))
        }
        val fallbacks = buildSet {
            arSt.reason?.let(::add)
            vioSt.reason?.let(::add)
            pdrSt.reason?.let(::add)
        }
        val diag = TrackingDiagnostics(
            activeSource = fused.source,
            requestedMode = currentSettings.trackingMode,
            arStatus = arSt,
            vioStatus = vioSt,
            pdrStatus = pdrSt,
            activeFallbacks = fallbacks,
            calibrationActive = _calibrationState.value.active
        )
        _diagnostics.value = diag
        val nextEngineState = computeEngineState(diag)
        updateEngineState(nextEngineState)
        publishSnapshot(fused, diag, pdrProvider.gpsGate.value.lastAcceptedAnchor)
    }

    private suspend fun configureCameraTierLocked(mode: TrackingMode) {
        arLostSinceMs = -1L
        when (mode) {
            TrackingMode.AUTO_AR_VIO_PDR -> {
                val avail = arCoreProvider.checkAvailabilitySilently()
                lastProbedAvailability = avail
                if (avail == ArCoreAvailability.AVAILABLE) {
                    stopVioInternal()
                    startArInternal()
                } else {
                    stopArAndAwaitInternal()
                    startVioInternal()
                }
            }
            TrackingMode.NATIVE_VIO -> {
                stopArAndAwaitInternal()
                startVioInternal()
            }
            else -> {
                stopArAndAwaitInternal()
                stopVioInternal()
                _lifecycleState.value = TrackingLifecycleState.FALLBACK_PDR
            }
        }
    }

    private fun handoffArToVio() {
        handoffJob?.cancel()
        handoffJob = engineScope.launchSafe {
            transitionMutex.withLock {
                stopArAndAwaitInternal()
                startVioInternal()
            }
        }
    }

    private fun startArInternal() {
        if (!arRunning) {
            arRunning = true
            arCoreProvider.start(engineScope)
        }
    }

    private suspend fun stopArAndAwaitInternal() {
        if (arRunning) {
            arRunning = false
            arCoreProvider.stopAndReleaseCamera()
        }
    }

    private fun startVioInternal() {
        if (!vioRunning) {
            vioRunning = true
            nativeVioProvider.start(engineScope)
        }
    }

    private fun stopVioInternal() {
        if (vioRunning) {
            vioRunning = false
            nativeVioProvider.stop()
        }
    }

    private fun computeEngineState(diag: TrackingDiagnostics): EngineState {
        val camDenied = diag.arStatus.reason == TrackingFallbackReason.CAMERA_PERMISSION_DENIED ||
            diag.vioStatus.reason == TrackingFallbackReason.CAMERA_PERMISSION_DENIED
        val halBusy = diag.arStatus.reason == TrackingFallbackReason.CAMERA_HAL_BUSY ||
            diag.vioStatus.reason == TrackingFallbackReason.CAMERA_HAL_BUSY
        return when {
            diag.activeSource == TrackingSource.ARCORE || diag.activeSource == TrackingSource.NATIVE_VIO -> EngineState.Running
            camDenied && currentSettings.trackingMode.canonical() != TrackingMode.PDR_ONLY -> EngineState.Degraded(
                code = DegradeCode.PERMISSION_DENIED,
                reason = "Camera permission denied — running PDR fallback",
                recoverable = true,
                remediation = RemediationAction.RequestPermissions(listOf(android.Manifest.permission.CAMERA))
            )
            halBusy -> EngineState.Degraded(
                code = DegradeCode.CAMERA_HAL_BUSY,
                reason = "Camera HAL busy — running PDR fallback",
                recoverable = true
            )
            else -> EngineState.Running
        }
    }

    private fun publishSnapshot(pose: Pose2D, diag: TrackingDiagnostics, lastAnchor: GpsAnchorFix?) {
        val trackingStatus = TrackingStatus.fromDiagnostics(diag, lastProbedAvailability, arCoreProvider.arCoreStatus.value)
        _status.value = trackingStatus
        _data.value = TrackingState(
            pose = pose,
            status = trackingStatus,
            diagnostics = diag,
            calibration = _calibrationState.value,
            lastGpsAnchor = lastAnchor,
            cameraOwner = cameraCoordinator.owner.value,
            arCoreStatus = arCoreProvider.arCoreStatus.value,
            timestampMs = pose.timestampMs
        )
        val busSource = when (pose.source) {
            TrackingSource.ARCORE -> BusTrackingSource.ARCORE
            TrackingSource.NATIVE_VIO -> BusTrackingSource.NATIVE_VIO
            TrackingSource.PDR -> BusTrackingSource.PDR
            TrackingSource.GPS -> BusTrackingSource.GPS
        }
        engineBus?.publishPose(
            pose = BusPose2D(
                xMeters = pose.xM,
                yMeters = pose.yM,
                yawRad = pose.yawRad,
                stepCount = pose.stepCount,
                totalDistanceMeters = pose.distanceM,
                source = busSource,
                timestampMs = pose.timestampMs
            ),
            status = BusTrackingStatus(
                activeSource = busSource,
                isTracking = orchestratorJob?.isActive == true,
                degradedReason = trackingStatus.arCoreReason,
                timestampMs = pose.timestampMs
            )
        )
    }

    private fun updateEngineState(next: EngineState) {
        if (_state.value == next) return
        _state.value = next
        engineBus?.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, clock.now()))
    }

    companion object {
        private const val TICK_INTERVAL_MS = 66L
        private const val RELOCALIZE_BASE_MS = 6_000L
        private const val RELOCALIZE_MAX_MS = 30_000L

        /** Builds a complete M3 tracking stack sharing one mutex-guarded [CameraSessionCoordinator]. */
        fun create(
            context: Context,
            engineBus: EngineBus? = null,
            initialSettings: MapperSettings = MapperSettings(),
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): TrackingOrchestrator {
            val guard = RuntimeAccessGuard(context)
            val coordinator = CameraSessionCoordinator(context, guard, dispatchers)
            val pdr = PdrProvider(context, initialSettings, guard)
            val vio = NativeVioProvider(
                context = context,
                cameraCoordinator = coordinator,
                yawProvider = { pdr.pose.value.yawRad },
                pdrDistanceProvider = { pdr.pose.value.distanceM },
                initialSettings = initialSettings,
                accessGuard = guard,
                dispatchers = dispatchers
            )
            val ar = ArCoreOptionalProvider(context, coordinator, dispatchers)
            return TrackingOrchestrator(
                pdrProvider = pdr,
                nativeVioProvider = vio,
                arCoreProvider = ar,
                cameraCoordinator = coordinator,
                engineBus = engineBus,
                initialSettings = initialSettings,
                dispatchers = dispatchers
            )
        }
    }
}
