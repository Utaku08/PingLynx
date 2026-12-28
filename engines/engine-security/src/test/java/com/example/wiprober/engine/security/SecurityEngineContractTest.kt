package com.example.wiprober.engine.security

import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.RuntimeAccessProbe
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.WifiObservation
import com.example.wiprober.mapper.engine.tracking.CameraSessionCoordinator
import com.example.wiprober.mapper.engine.tracking.CameraSessionOwner
import com.example.wiprober.mapper.engine.tracking.CameraXGateway
import com.example.wiprober.mapper.engine.tracking.VioAnalysisRequest
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM contract tests for M5 `:engines:engine-security` and shared IR/VIO/ARCore HAL mutex. */
class SecurityEngineContractTest {

    @Test
    fun securityEngine_consumesBusSnapshotsAndPublishesAlerts() = runBlocking {
        val bus = DefaultEngineBus(
            initialSettings = MapperSettings(
                authorizedSsidsAndOuis = "CorpWiFi=AA:BB:CC",
                leakageThresholdDbm = -72
            )
        )
        val engine = DefaultSecurityEngine(
            engineBus = bus,
            dispatchers = unconfinedDispatchers,
            clockMs = { 42_000L }
        )
        assertEquals(EngineId.M5_SECURITY.key, engine.id)

        val alertJob = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000L) {
                bus.events.first { it is EngineEvent.SecurityAlertRaised } as EngineEvent.SecurityAlertRaised
            }
        }
        engine.start()
        assertEquals(EngineState.Running, engine.state.value)

        bus.publishNetwork(BusNetworkSummary(activeIp = "192.168.1.10", gatewayIp = "192.168.1.1", lanHostCount = 6, timestampMs = 1_000L))
        assertEquals("192.168.1.10", engine.data.value.activeNetworkIp)

        bus.publishWifi(
            BusWifiSnapshot(
                connectedSsid = "CorpWiFi",
                connectedBssid = "DE:AD:BE:00:00:01",
                observations = listOf(
                    WifiObservation(
                        bssid = "DE:AD:BE:00:00:01",
                        ssid = "CorpWiFi",
                        rssiDbm = -55,
                        frequencyMhz = 2412,
                        band = RfBand.GHZ_2_4,
                        channelWidthMhz = 20,
                        linkSpeedMbps = 72,
                        isConnected = true,
                        security = "[WEP][WPS]"
                    )
                ),
                timestampMs = 2_000L
            )
        )

        val report = engine.rfAudit.value
        assertNotNull(report)
        assertTrue((report?.riskScore ?: 0) >= 50)
        assertEquals("CRITICAL", bus.securitySummary.value?.highestSeverity)
        assertTrue((bus.securitySummary.value?.alertCount ?: 0) > 0)

        val alert = alertJob.await()
        assertEquals("CRITICAL", alert.severity)

        engine.stop()
        assertEquals(EngineState.Stopped, engine.state.value)
    }

    @Test
    fun cameraSessionCoordinator_enforcesIrVioAndArCoreMutualExclusion() = runBlocking {
        val probe = FakeProbe(cameraFeature = true, cameraGranted = true)
        val gateway = FakeGateway()
        val coordinator = CameraSessionCoordinator(
            accessGuard = RuntimeAccessGuard(probe),
            gateway = gateway,
            dispatchers = unconfinedDispatchers
        )
        val req = VioAnalysisRequest(320, 240, 15, Executor { it.run() }) { it.close() }
        coordinator.attachSessionTokensForTest(Any(), Any())

        // IR acquires HAL -> VIO and ARCore handoffs respected
        assertTrue(coordinator.acquireForIr(req) is AppResult.Success)
        assertEquals(CameraSessionOwner.CAMERAX_IR, coordinator.owner.value)

        val vioBusy = coordinator.acquireForVio(req)
        assertTrue(vioBusy is AppResult.Failure && vioBusy.code == ErrorCode.CAMERA_HAL_BUSY)

        // Release IR -> VIO succeeds -> IR now blocked with CAMERA_HAL_BUSY
        assertTrue(coordinator.releaseIr() is AppResult.Success)
        assertTrue(coordinator.acquireForVio(req) is AppResult.Success)
        assertEquals(CameraSessionOwner.CAMERAX_VIO, coordinator.owner.value)

        val irBusyByVio = coordinator.acquireForIr(req)
        assertTrue(irBusyByVio is AppResult.Failure && irBusyByVio.code == ErrorCode.CAMERA_HAL_BUSY)

        // ARCore takes over -> IR blocked with CAMERA_HAL_BUSY
        assertTrue(coordinator.acquireForArCore() is AppResult.Success)
        assertEquals(CameraSessionOwner.ARCORE, coordinator.owner.value)
        val irBusyByAr = coordinator.acquireForIr(req)
        assertTrue(irBusyByAr is AppResult.Failure && irBusyByAr.code == ErrorCode.CAMERA_HAL_BUSY)

        coordinator.releaseAll()
        assertEquals(CameraSessionOwner.NONE, coordinator.owner.value)
    }

    @Test
    fun securityEngine_emitsDegradedWhenHardwareOrPermissionsAbsent() = runBlocking {
        val bus = DefaultEngineBus()
        val deniedProbe = FakeProbe(cameraFeature = false, cameraGranted = false)
        val engine = DefaultSecurityEngine(
            engineBus = bus,
            accessGuard = RuntimeAccessGuard(deniedProbe),
            dispatchers = unconfinedDispatchers
        )
        engine.start()
        engine.startEmf()
        engine.startBleTrackerWatch()

        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, engine.data.value.emfDegraded?.code)
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, engine.data.value.bleDegraded?.code)

        val gateway = FakeGateway()
        val coordinator = CameraSessionCoordinator(RuntimeAccessGuard(deniedProbe), gateway, unconfinedDispatchers)
        val camReq = VioAnalysisRequest(160, 120, 10, Executor { it.run() }) { it.close() }
        val irRes = coordinator.acquireForIr(camReq)
        assertTrue(irRes is AppResult.Failure && irRes.code == ErrorCode.HARDWARE_UNAVAILABLE)

        engine.stop()
    }

    private class FakeProbe(
        private val cameraFeature: Boolean,
        private val cameraGranted: Boolean
    ) : RuntimeAccessProbe {
        override val sdkInt: Int = 34
        override fun hasSystemFeature(feature: String): Boolean = cameraFeature
        override fun isPermissionGranted(permission: String): Boolean = cameraGranted
        override fun isWifiEnabled(): Boolean = true
        override fun isLocationEnabled(): Boolean = true
        override fun isBluetoothEnabled(): Boolean = false
        override fun hasUsageStatsAccess(): Boolean = false
        override fun canDrawOverlays(): Boolean = false
    }

    private class FakeGateway : CameraXGateway {
        override suspend fun bindSingleSession(
            lifecycleToken: Any,
            previewSurface: Any?,
            vioRequest: VioAnalysisRequest?
        ): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun unbindAll(): AppResult<Unit> = AppResult.Success(Unit)
    }

    private val unconfinedDispatchers = object : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }
}
