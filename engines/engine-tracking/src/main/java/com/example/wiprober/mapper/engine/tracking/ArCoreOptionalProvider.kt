package com.example.wiprober.mapper.engine.tracking

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.example.wiprober.MillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.mapper.engine.MapperSettings
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tier-1 optional ARCore provider. Never prompts for Play Services install; emits [ProviderHealth.UNAVAILABLE]
 * and an explicit [ArCoreStatus] cleanly when ARCore is absent, unsupported, or denied.
 *
 * All CameraX handoffs go through [CameraSessionCoordinator] and `stop()` returns non-blocking
 * while GL teardown completes on a dedicated `Dispatchers.IO` supervisor scope.
 */
class ArCoreOptionalProvider(
    private val bridge: ArCoreBridge,
    private val cameraCoordinator: CameraSessionCoordinator? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clock: MillisClock = MillisClock { System.currentTimeMillis() }
) : TrackingProvider {

    constructor(
        context: Context,
        cameraCoordinator: CameraSessionCoordinator? = null,
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ) : this(ArCoreSdkBridge(context, dispatchers = dispatchers), cameraCoordinator, dispatchers)

    override val source: TrackingSource = TrackingSource.ARCORE

    private val teardownScope = SafeCoroutineScope("ArCoreProviderClose", dispatchers.io)
    private val cameraAcquired = AtomicBoolean(false)

    private val _pose = MutableStateFlow(Pose2D(source = TrackingSource.ARCORE))
    override val pose: StateFlow<Pose2D> = _pose.asStateFlow()

    private val _status = MutableStateFlow(ProviderStatus(TrackingSource.ARCORE, ProviderHealth.UNAVAILABLE))
    override val status: StateFlow<ProviderStatus> = _status.asStateFlow()

    private val _arCoreStatus = MutableStateFlow(ArCoreStatus.UNSUPPORTED)
    val arCoreStatus: StateFlow<ArCoreStatus> = _arCoreStatus.asStateFlow()

    @Volatile private var pendingTextureId: Int? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var lastRawX = Double.NaN
    @Volatile private var lastRawY = Double.NaN
    @Volatile private var totalDistanceM = 0.0

    fun checkAvailabilitySilently(): ArCoreAvailability {
        val avail = bridge.checkAvailabilitySilently()
        val active = _status.value.health == ProviderHealth.TRACKING
        if (avail != ArCoreAvailability.AVAILABLE && avail != ArCoreAvailability.CHECKING && !active) {
            _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, mapFallback(avail))
            _arCoreStatus.value = avail.toArCoreStatus(isActive = false)
        } else if (avail == ArCoreAvailability.AVAILABLE && active) {
            _arCoreStatus.value = ArCoreStatus.ACTIVE
        }
        return avail
    }

    fun bindCameraTextureName(textureId: Int) { pendingTextureId = textureId }

    override fun start(scope: CoroutineScope) {
        cancelPollingOnly()
        pollJob = scope.launch(dispatchers.default) {
            _status.value = ProviderStatus(source, ProviderHealth.INITIALIZING)
            var availability = bridge.checkAvailabilitySilently()
            var retries = 0
            while (availability == ArCoreAvailability.CHECKING && retries < MAX_CHECKING_RETRIES && isActive) {
                delay(CHECK_RETRY_DELAY_MS)
                availability = bridge.checkAvailabilitySilently()
                retries++
            }
            if (availability != ArCoreAvailability.AVAILABLE) {
                _arCoreStatus.value = availability.toArCoreStatus(isActive = false)
                _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, mapFallback(availability))
                return@launch
            }
            // Wait for any prior async GL close before reacquiring CameraX/HAL.
            withContext(dispatchers.io) { bridge.closeSessionAndAwait() }
            if (!isActive) return@launch

            val coord = cameraCoordinator
            if (coord != null) {
                when (val acquire = coord.acquireForArCore()) {
                    is AppResult.Success -> cameraAcquired.set(true)
                    is AppResult.Failure -> {
                        val reason = if (acquire.code == ErrorCode.PERMISSION_DENIED) {
                            _arCoreStatus.value = ArCoreStatus.CAMERA_DENIED
                            TrackingFallbackReason.CAMERA_PERMISSION_DENIED
                        } else {
                            _arCoreStatus.value = ArCoreStatus.UNSUPPORTED
                            TrackingFallbackReason.CAMERA_HAL_BUSY
                        }
                        _status.value = ProviderStatus(source, ProviderHealth.UNAVAILABLE, reason)
                        return@launch
                    }
                }
            }

            val opened = withContext(dispatchers.io) { bridge.openSession(pendingTextureId) }
            if (!opened) {
                releaseCameraAfterClose()
                _arCoreStatus.value = ArCoreStatus.UNSUPPORTED
                _status.value = ProviderStatus(source, ProviderHealth.ERROR, TrackingFallbackReason.ARCORE_SESSION_ERROR)
                return@launch
            }
            _arCoreStatus.value = ArCoreStatus.ACTIVE
            while (isActive) {
                val sample = withContext(dispatchers.io) { bridge.pollSample(clock.now()) }
                if (sample.health == ProviderHealth.TRACKING && sample.xM.isFinite() && sample.yM.isFinite() && sample.yawRad.isFinite()) {
                    if (!lastRawX.isNaN()) {
                        val step = hypot(sample.xM - lastRawX, sample.yM - lastRawY)
                        if (step.isFinite() && step <= MAX_STEP_JUMP_M) totalDistanceM += step
                    }
                    lastRawX = sample.xM
                    lastRawY = sample.yM
                    _pose.value = Pose2D(
                        xM = sample.xM,
                        yM = sample.yM,
                        yawRad = sample.yawRad,
                        confidence = 0.95f,
                        source = source,
                        distanceM = totalDistanceM,
                        timestampMs = sample.timestampMs
                    )
                    _status.value = ProviderStatus(source, ProviderHealth.TRACKING, null, TARGET_FPS)
                } else {
                    _status.value = ProviderStatus(source, sample.health, sample.reason, 0f)
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /** Non-blocking stop safe to call from `ViewModel.onCleared()` on MainThread. */
    override fun stop() {
        cancelPollingOnly()
        val hadCamera = cameraAcquired.getAndSet(false)
        lastRawX = Double.NaN
        lastRawY = Double.NaN
        bridge.closeSession()
        if (hadCamera) {
            teardownScope.launchSafe {
                bridge.closeSessionAndAwait()
                cameraCoordinator?.releaseArCore()
            }
        }
        if (_arCoreStatus.value == ArCoreStatus.ACTIVE) {
            _arCoreStatus.value = ArCoreStatus.UNSUPPORTED
        }
    }

    /** Suspends off MainThread until ARCore GL close completes, then releases the camera mutex. */
    suspend fun stopAndReleaseCamera() {
        cancelPollingOnly()
        val hadCamera = cameraAcquired.getAndSet(false)
        lastRawX = Double.NaN
        lastRawY = Double.NaN
        withContext(dispatchers.io) { bridge.closeSessionAndAwait() }
        if (hadCamera) {
            cameraCoordinator?.releaseArCore()
        }
        if (_arCoreStatus.value == ArCoreStatus.ACTIVE) {
            _arCoreStatus.value = ArCoreStatus.UNSUPPORTED
        }
    }

    override fun reset(xM: Double, yM: Double, yawRad: Double) {
        lastRawX = Double.NaN
        lastRawY = Double.NaN
        totalDistanceM = 0.0
        _pose.value = Pose2D(xM = xM, yM = yM, yawRad = normalizeAngleRad(yawRad), confidence = 0f, source = source)
    }

    override fun updateSettings(settings: MapperSettings) = Unit

    private fun cancelPollingOnly() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun releaseCameraAfterClose() {
        withContext(dispatchers.io) { bridge.closeSessionAndAwait() }
        if (cameraAcquired.getAndSet(false)) {
            cameraCoordinator?.releaseArCore()
        }
    }

    private fun mapFallback(availability: ArCoreAvailability): TrackingFallbackReason = when (availability) {
        ArCoreAvailability.NOT_IN_CLASSPATH -> TrackingFallbackReason.ARCORE_NOT_IN_CLASSPATH
        ArCoreAvailability.UNSUPPORTED_DEVICE -> TrackingFallbackReason.ARCORE_UNSUPPORTED_DEVICE
        ArCoreAvailability.NOT_INSTALLED -> TrackingFallbackReason.ARCORE_NOT_INSTALLED
        ArCoreAvailability.CAMERA_PERMISSION_DENIED -> TrackingFallbackReason.CAMERA_PERMISSION_DENIED
        ArCoreAvailability.FEATURE_DISABLED,
        ArCoreAvailability.CHECKING,
        ArCoreAvailability.ERROR -> TrackingFallbackReason.ARCORE_SESSION_ERROR
        ArCoreAvailability.AVAILABLE -> TrackingFallbackReason.ARCORE_TRACKING_LOST
    }

    companion object {
        const val ARCORE_SERVICES_PACKAGE = "com.google.ar.core"
        const val ARCORE_PLAY_WEB_URL = "https://play.google.com/store/apps/details?id=com.google.ar.core"
        private const val MAX_CHECKING_RETRIES = 5
        private const val CHECK_RETRY_DELAY_MS = 200L
        private const val POLL_INTERVAL_MS = 66L
        private const val TARGET_FPS = 15f
        private const val MAX_STEP_JUMP_M = 3.0

        suspend fun probeAvailability(
            context: Context,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): ArCoreAvailability = withContext(dispatchers.io) {
            val bridge = ArCoreSdkBridge(context, dispatchers = dispatchers)
            var avail = bridge.checkAvailabilitySilently()
            var retries = 0
            while (avail == ArCoreAvailability.CHECKING && retries < MAX_CHECKING_RETRIES) {
                delay(CHECK_RETRY_DELAY_MS)
                avail = bridge.checkAvailabilitySilently()
                retries++
            }
            avail
        }

        fun buildOptionalInstallIntent(): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$ARCORE_SERVICES_PACKAGE"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
