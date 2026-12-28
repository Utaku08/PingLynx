package com.example.wiprober.mapper.engine.tracking

import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.RuntimeAccessProbe
import com.example.wiprober.engine.bus.BusTrackingSource
import com.example.wiprober.engine.bus.DefaultEngineBus
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for M3 `:engines:engine-tracking` contracts:
 * - [CameraSessionCoordinator] atomic CameraX binding & ARCore HAL mutual exclusion.
 * - [ArCoreOptionalProvider] non-blocking async `closeSession()` and 4-state [ArCoreStatus].
 * - [EngineBus] GPS anchor channel bounds and reset semantics.
 */
class EngineTrackingContractTest {

    @Test
    fun cameraSessionCoordinatorBindsPreviewAndVioAtomicallyAndUnbindsBeforeArCore() = runBlocking {
        val probe = FakeProbe(cameraGranted = true)
        val gateway = FakeCameraXGateway()
        val coordinator = CameraSessionCoordinator(
            accessGuard = RuntimeAccessGuard(probe),
            gateway = gateway,
            dispatchers = testDispatchers
        )
        val lifecycleToken = Any()
        val previewToken = Any()
        val vioReq = VioAnalysisRequest(
            width = 320,
            height = 240,
            targetFps = 15,
            executor = Executor { it.run() },
            analyzer = { proxy -> proxy.close() }
        )

        // Attach lifecycle + preview -> CAMERAX_PREVIEW_ONLY.
        coordinator.attachSessionTokensForTest(lifecycleToken, previewToken)
        assertEquals(CameraSessionOwner.CAMERAX_PREVIEW_ONLY, coordinator.owner.value)
        assertEquals(1, gateway.bindCalls.size)
        assertTrue(gateway.bindCalls.last().hasPreview)
        assertFalse(gateway.bindCalls.last().hasVio)

        // Acquire VIO -> SINGLE atomic bind containing BOTH Preview + ImageAnalysis.
        val vioRes = coordinator.acquireForVio(vioReq)
        assertTrue(vioRes is AppResult.Success)
        assertEquals(CameraSessionOwner.CAMERAX_VIO, coordinator.owner.value)
        assertEquals(2, gateway.bindCalls.size)
        assertTrue(gateway.bindCalls.last().hasPreview)
        assertTrue(gateway.bindCalls.last().hasVio)

        // Acquire ARCore -> MUST unbind CameraX FIRST, before owner flips to ARCORE.
        gateway.events.clear()
        val arRes = coordinator.acquireForArCore()
        assertTrue(arRes is AppResult.Success)
        assertEquals(CameraSessionOwner.ARCORE, coordinator.owner.value)
        assertEquals(listOf("unbindAll"), gateway.events)

        // While ARCore owns HAL, VIO acquire MUST fail with CAMERA_HAL_BUSY.
        val busyRes = coordinator.acquireForVio(vioReq)
        assertTrue(busyRes is AppResult.Failure)
        assertEquals(ErrorCode.CAMERA_HAL_BUSY, (busyRes as AppResult.Failure).code)
        assertEquals(CameraSessionOwner.ARCORE, coordinator.owner.value)

        // Release ARCore -> reconciles back to waiting CAMERAX_VIO (atomic Preview + ImageAnalysis).
        val relRes = coordinator.releaseArCore()
        assertTrue(relRes is AppResult.Success)
        assertEquals(CameraSessionOwner.CAMERAX_VIO, coordinator.owner.value)
        assertTrue(gateway.bindCalls.last().hasPreview)
        assertTrue(gateway.bindCalls.last().hasVio)

        coordinator.releaseAll()
        assertEquals(CameraSessionOwner.NONE, coordinator.owner.value)
    }

    @Test
    fun cameraSessionCoordinatorDeniesWhenCameraPermissionMissing() = runBlocking {
        val probe = FakeProbe(cameraGranted = false)
        val gateway = FakeCameraXGateway()
        val coordinator = CameraSessionCoordinator(
            accessGuard = RuntimeAccessGuard(probe),
            gateway = gateway,
            dispatchers = testDispatchers
        )
        val res = coordinator.acquireForArCore()
        assertTrue(res is AppResult.Failure)
        assertEquals(ErrorCode.PERMISSION_DENIED, (res as AppResult.Failure).code)
        assertEquals(CameraSessionOwner.NONE, coordinator.owner.value)
        assertTrue(gateway.bindCalls.isEmpty())

        val guard = RuntimeAccessGuard(probe)
        val access = guard.check(AccessCapability.CAMERA)
        assertTrue(access is AccessCheckResult.Denied)
        val degraded = (access as AccessCheckResult.Denied).degraded
        assertEquals(DegradeCode.PERMISSION_DENIED, degraded.code)
        assertTrue(degraded.recoverable)
    }

    @Test
    fun arCoreOptionalProviderStopIsNonBlockingAndMapsAllStatuses() = runBlocking {
        // 1. CAMERA_DENIED
        val deniedProvider = ArCoreOptionalProvider(
            bridge = FakeArCoreBridge(availability = ArCoreAvailability.CAMERA_PERMISSION_DENIED),
            dispatchers = testDispatchers
        )
        assertEquals(ArCoreAvailability.CAMERA_PERMISSION_DENIED, deniedProvider.checkAvailabilitySilently())
        assertEquals(ArCoreStatus.CAMERA_DENIED, deniedProvider.arCoreStatus.value)

        // 2. SERVICES_NOT_INSTALLED
        val notInstalledProvider = ArCoreOptionalProvider(
            bridge = FakeArCoreBridge(availability = ArCoreAvailability.NOT_INSTALLED),
            dispatchers = testDispatchers
        )
        assertEquals(ArCoreAvailability.NOT_INSTALLED, notInstalledProvider.checkAvailabilitySilently())
        assertEquals(ArCoreStatus.SERVICES_NOT_INSTALLED, notInstalledProvider.arCoreStatus.value)

        // 3. UNSUPPORTED
        val unsupportedProvider = ArCoreOptionalProvider(
            bridge = FakeArCoreBridge(availability = ArCoreAvailability.UNSUPPORTED_DEVICE),
            dispatchers = testDispatchers
        )
        assertEquals(ArCoreAvailability.UNSUPPORTED_DEVICE, unsupportedProvider.checkAvailabilitySilently())
        assertEquals(ArCoreStatus.UNSUPPORTED, unsupportedProvider.arCoreStatus.value)

        // 4. ACTIVE + non-blocking stop() even when async GL close takes 350 ms.
        val slowBridge = FakeArCoreBridge(availability = ArCoreAvailability.AVAILABLE, closeDelayMs = 350L)
        val activeProvider = ArCoreOptionalProvider(bridge = slowBridge, dispatchers = testDispatchers)
        activeProvider.start(this)
        delay(80L)
        assertEquals(ArCoreStatus.ACTIVE, activeProvider.arCoreStatus.value)
        val t0 = System.nanoTime()
        activeProvider.stop()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("stop() must return non-blocking (<50ms), took ${elapsedMs}ms", elapsedMs < 50L)
        delay(600L)
        assertEquals(1, slowBridge.closeCalls)
    }

    @Test
    fun engineBusGpsAnchorsAreBoundedAndClearedOnReset() {
        val bus = DefaultEngineBus()
        for (i in 1..(DefaultEngineBus.MAX_GPS_ANCHORS + 5)) {
            bus.publishGpsAnchor(
                com.example.wiprober.engine.bus.BusGpsAnchor(
                    latitude = 50.85 + i * 0.0001,
                    longitude = 4.35,
                    accuracyMeters = 3.5f,
                    localXMeters = i.toDouble(),
                    localYMeters = 0.0,
                    timestampMs = i.toLong()
                )
            )
        }
        assertEquals(DefaultEngineBus.MAX_GPS_ANCHORS, bus.gpsAnchors.value.size)
        assertEquals(6.0, bus.gpsAnchors.value.first().localXMeters, 1e-6)
        bus.clearGpsAnchors()
        assertTrue(bus.gpsAnchors.value.isEmpty())

        bus.publishPose(
            com.example.wiprober.engine.bus.BusPose2D(1.0, 2.0, 0.5, 3, 2.1, BusTrackingSource.ARCORE, 100L),
            com.example.wiprober.engine.bus.BusTrackingStatus(BusTrackingSource.ARCORE, true, null, 100L)
        )
        bus.reset()
        assertEquals(BusTrackingSource.NONE, bus.trackingPose.value.source)
        assertTrue(bus.gpsAnchors.value.isEmpty())
    }

    @Test
    fun concurrentCoordinatorTransitionsFromDefaultDispatcherNeverThrowIllegalState() = runBlocking {
        val gateway = FakeCameraXGateway()
        val coordinator = CameraSessionCoordinator(
            accessGuard = RuntimeAccessGuard(FakeProbe(cameraGranted = true)),
            gateway = gateway,
            dispatchers = testDispatchers
        )
        val lifecycleToken = Any()
        val previewToken = Any()
        val vioReq = VioAnalysisRequest(
            width = 320,
            height = 240,
            targetFps = 15,
            executor = Executor { it.run() },
            analyzer = { proxy -> proxy.close() }
        )

        val jobs = (0 until 12).map { idx ->
            launch(Dispatchers.Default) {
                when (idx % 4) {
                    0 -> coordinator.attachSessionTokensForTest(lifecycleToken, previewToken)
                    1 -> coordinator.acquireForArCore()
                    2 -> coordinator.acquireForVio(vioReq)
                    else -> coordinator.releaseArCore()
                }
            }
        }
        jobs.joinAll()
        coordinator.releaseAll()
        assertEquals(CameraSessionOwner.NONE, coordinator.owner.value)
        assertEquals(5, TrackingLifecycleState.entries.size)
        assertEquals(
            listOf(
                TrackingLifecycleState.IDLE,
                TrackingLifecycleState.INITIALIZING,
                TrackingLifecycleState.TRACKING,
                TrackingLifecycleState.RELOCALIZING,
                TrackingLifecycleState.FALLBACK_PDR
            ),
            TrackingLifecycleState.entries
        )
    }

    @Test
    fun stepCounterAccumulatesTwelveStepsWhileFusionStateMachineIsInArCoreMode() {
        val reducer = PdrReducer()
        val fusion = TrackingFusionStateMachine(recoveryStableTicks = 1)
        val arStatus = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING)
        val vioStatus = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.UNAVAILABLE)
        val pdrStatus = ProviderStatus(TrackingSource.PDR, ProviderHealth.TRACKING)
        var lastPose = Pose2D()
        for (i in 1..12) {
            val pdrPose = reducer.onStepDetected(nowMs = i * 500L)
            val arPose = Pose2D(xM = i * 0.6, yM = 0.0, yawRad = 0.0, confidence = 0.95f, source = TrackingSource.ARCORE, timestampMs = i * 500L)
            lastPose = fusion.step(
                mode = com.example.wiprober.mapper.engine.TrackingMode.AUTO_AR_VIO_PDR,
                arPose = arPose, arStatus = arStatus,
                vioPose = Pose2D(source = TrackingSource.NATIVE_VIO), vioStatus = vioStatus,
                pdrPose = pdrPose, pdrStatus = pdrStatus,
                gpsFix = null, gpsMaxAccuracyM = 8f, nowMs = i * 500L
            )
        }
        assertEquals(TrackingSource.ARCORE, lastPose.source)
        assertEquals(12, lastPose.stepCount)
    }

    private data class BindRecord(val hasPreview: Boolean, val hasVio: Boolean)

    private class FakeCameraXGateway : CameraXGateway {
        val bindCalls = mutableListOf<BindRecord>()
        val events = mutableListOf<String>()

        override suspend fun bindSingleSession(
            lifecycleToken: Any,
            previewSurface: Any?,
            vioRequest: VioAnalysisRequest?
        ): AppResult<Unit> {
            bindCalls += BindRecord(previewSurface != null, vioRequest != null)
            events += "bind(preview=${previewSurface != null},vio=${vioRequest != null})"
            return AppResult.Success(Unit)
        }

        override suspend fun unbindAll(): AppResult<Unit> {
            events += "unbindAll"
            return AppResult.Success(Unit)
        }
    }

    private class FakeArCoreBridge(
        private val availability: ArCoreAvailability,
        private val closeDelayMs: Long = 0L
    ) : ArCoreBridge {
        @Volatile var closeCalls: Int = 0
        @Volatile private var open = false
        override fun checkAvailabilitySilently(): ArCoreAvailability = availability
        override fun openSession(textureId: Int?): Boolean = (availability == ArCoreAvailability.AVAILABLE).also { open = it }
        override fun pollSample(nowMs: Long): ArCoreSample =
            ArCoreSample(0.0, 0.0, 0.0, ProviderHealth.TRACKING, null, nowMs)
        override fun closeSession() { if (open) { open = false; closeCalls++ } }
        override suspend fun closeSessionAndAwait() {
            if (!open) return
            open = false
            closeCalls++
            if (closeDelayMs > 0L) delay(closeDelayMs)
        }
    }

    private class FakeProbe(private val cameraGranted: Boolean) : RuntimeAccessProbe {
        override val sdkInt: Int = 35
        override fun hasSystemFeature(feature: String): Boolean = true
        override fun isPermissionGranted(permission: String): Boolean = cameraGranted
        override fun isWifiEnabled(): Boolean = true
        override fun isLocationEnabled(): Boolean = true
        override fun isBluetoothEnabled(): Boolean = true
        override fun hasUsageStatsAccess(): Boolean = false
        override fun canDrawOverlays(): Boolean = false
    }

    private val testDispatchers = object : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Default
        override val io: CoroutineDispatcher = Dispatchers.IO
    }
}
