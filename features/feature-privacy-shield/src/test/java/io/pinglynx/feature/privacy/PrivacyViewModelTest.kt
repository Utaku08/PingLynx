package io.pinglynx.feature.privacy

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyViewModelTest {

    private class FakeCameraSweepPort(
        private val emissions: List<PrivacyCameraSweepProgress> = emptyList()
    ) : CameraSweepPort {
        override fun sweep(cidr: String): Flow<PrivacyCameraSweepProgress> = flow {
            for (item in emissions) emit(item)
        }
    }

    private class FakeBleTrackerPort : BleTrackerPort {
        private val _degraded = MutableStateFlow<EngineState.Degraded?>(null)
        override val degraded: StateFlow<EngineState.Degraded?> = _degraded.asStateFlow()
        val trackerFlow = MutableSharedFlow<List<PrivacyBleTracker>>(extraBufferCapacity = 8)
        var startResult: AppResult<Unit> = AppResult.Success(Unit)
        var stopCount: Int = 0

        override fun observeTrackers(): Flow<List<PrivacyBleTracker>> = trackerFlow.asSharedFlow()
        override fun start(): AppResult<Unit> = startResult
        override fun stop() {
            stopCount++
        }

        fun setDegraded(value: EngineState.Degraded?) {
            _degraded.value = value
        }
    }

    private class FakeEmfSensorPort : EmfSensorPort {
        private val _degraded = MutableStateFlow<EngineState.Degraded?>(null)
        override val degraded: StateFlow<EngineState.Degraded?> = _degraded.asStateFlow()
        val readingFlow = MutableSharedFlow<PrivacyEmfReading>(extraBufferCapacity = 160)
        var zeroCount: Int = 0
        var resetPeakCount: Int = 0
        var stopCount: Int = 0

        override fun observeReadings(): Flow<PrivacyEmfReading> = readingFlow.asSharedFlow()
        override fun zeroBaseline() {
            zeroCount++
        }

        override fun resetPeak() {
            resetPeakCount++
        }

        override fun stop() {
            stopCount++
        }

        fun setDegraded(value: EngineState.Degraded?) {
            _degraded.value = value
        }
    }

    private class FakeIrCameraPort : IrCameraPort {
        private val _degraded = MutableStateFlow<EngineState.Degraded?>(null)
        override val degraded: StateFlow<EngineState.Degraded?> = _degraded.asStateFlow()
        val frameFlow = MutableSharedFlow<PrivacyIrFrame>(extraBufferCapacity = 8)
        var startResult: AppResult<Unit> = AppResult.Success(Unit)
        var stopCount: Int = 0

        override fun observeFrames(): Flow<PrivacyIrFrame> = frameFlow.asSharedFlow()
        override suspend fun start(): AppResult<Unit> = startResult
        override suspend fun stop() {
            stopCount++
        }

        fun setDegraded(value: EngineState.Degraded?) {
            _degraded.value = value
        }
    }

    private class FakeRfAuditPort(
        private val reportForBand: (PrivacyAuditBand) -> AppResult<PrivacyRfAuditReport>
    ) : RfSecurityAuditPort {
        var lastRequestedBand: PrivacyAuditBand? = null
        override suspend fun runAudit(band: PrivacyAuditBand): AppResult<PrivacyRfAuditReport> {
            lastRequestedBand = band
            return reportForBand(band)
        }
    }

    private fun sampleTracker(key: String, score: Int) = PrivacyBleTracker(
        trackerKey = key,
        brand = PrivacyTrackerBrand.APPLE_AIRTAG,
        vendorName = "Apple",
        macAddress = "AA:BB:CC:DD:EE:01",
        rssiDbm = -55,
        smoothedRssiDbm = -56.0,
        proximityScore = score,
        proximityZone = PrivacyProximityZone.HOT,
        trend = PrivacyProximityTrend.APPROACHING,
        estimatedDistanceMeters = 1.4,
        isSeparatedFromOwner = true,
        payloadHint = "FindMy",
        lastSeenMs = 1_000L,
        seenCount = 4
    )

    private fun sampleEmf(mag: Float, ts: Long) = PrivacyEmfReading(
        bxUt = mag,
        byUt = 0f,
        bzUt = 0f,
        magnitudeUt = mag,
        baselineUt = 45f,
        deltaUt = mag - 45f,
        peakDeltaUt = mag - 45f,
        zScore = 1.0f,
        alertLevel = if (mag >= 90f) PrivacyEmfAlertLevel.STRONG_ANOMALY else PrivacyEmfAlertLevel.NORMAL,
        timestampMs = ts
    )

    private fun buildVm(
        cameraSweep: CameraSweepPort = FakeCameraSweepPort(),
        bleTracker: FakeBleTrackerPort = FakeBleTrackerPort(),
        emfSensor: FakeEmfSensorPort = FakeEmfSensorPort(),
        irCamera: FakeIrCameraPort = FakeIrCameraPort(),
        rfAudit: FakeRfAuditPort = FakeRfAuditPort { AppResult.Success(PrivacyRfAuditReport(10, "A", 1, emptyList())) }
    ): PrivacyViewModel = PrivacyViewModel(
        PrivacyDependencies(
            cameraSweep = cameraSweep,
            bleTracker = bleTracker,
            emfSensor = emfSensor,
            irCamera = irCamera,
            rfAudit = rfAudit,
            ioDispatcher = Dispatchers.Unconfined
        )
    )

    @Test
    fun cameraSweep_updatesProgressAndCompletes() = runBlocking {
        val candidate = PrivacyCameraCandidate(
            ip = "192.168.1.42",
            protocols = setOf(PrivacyCameraProtocol.RTSP, PrivacyCameraProtocol.ONVIF),
            openCameraPorts = setOf(554, 80),
            confidencePercent = 92
        )
        val vm = buildVm(
            cameraSweep = FakeCameraSweepPort(
                listOf(
                    PrivacyCameraSweepProgress(128, 254, emptyList(), isComplete = false),
                    PrivacyCameraSweepProgress(254, 254, listOf(candidate), isComplete = true)
                )
            )
        )

        vm.startCameraSweep("192.168.1.0/24")
        val st = vm.state.value
        assertFalse(st.isSweepingCameras)
        assertNull(st.cameraError)
        assertEquals(254, st.cameraProgress?.scannedHosts)
        assertEquals(1, st.cameraProgress?.candidates?.size)
        assertEquals("192.168.1.42", st.cameraProgress?.candidates?.first()?.ip)
        vm.stop()
    }

    @Test
    fun bleTrackers_updatesListAndRadarSelection() = runBlocking {
        val ble = FakeBleTrackerPort()
        val vm = buildVm(bleTracker = ble)
        val t1 = sampleTracker("tag-1", 80)
        val t2 = sampleTracker("tag-2", 45)

        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(1_000L) {
                vm.state.first { it.bleTrackers.size == 2 }
            }
        }
        vm.startBleWatch()
        ble.trackerFlow.tryEmit(listOf(t1, t2))
        collected.await()

        assertEquals("tag-1", vm.state.value.selectedTracker?.trackerKey)
        vm.selectTracker("tag-2")
        assertEquals("tag-2", vm.state.value.selectedTracker?.trackerKey)
        vm.stop()
    }

    @Test
    fun emfReadings_boundsHistoryAndZeroesBaseline() = runBlocking {
        val emf = FakeEmfSensorPort()
        val vm = buildVm(emfSensor = emf)

        vm.startEmf()
        for (i in 1..120) {
            emf.readingFlow.tryEmit(sampleEmf(40f + i, i.toLong()))
        }
        vm.zeroEmfBaseline()
        vm.resetEmfPeak()

        val st = vm.state.value
        assertEquals(PrivacyViewModel.MAX_EMF_HISTORY, st.emfHistoryUt.size)
        assertEquals(160f, st.emfHistoryUt.last(), 0.001f)
        assertEquals(1, emf.zeroCount)
        assertEquals(1, emf.resetPeakCount)
        vm.stop()
    }

    @Test
    fun irCamera_receivesFrameAndChecksContentEquality() = runBlocking {
        val ir = FakeIrCameraPort()
        val vm = buildVm(irCamera = ir)
        val f1 = PrivacyIrFrame(2, 2, intArrayOf(1, 2, 3, 4), 1, 250, timestampMs = 10L)
        val f2 = PrivacyIrFrame(2, 2, intArrayOf(1, 2, 3, 4), 1, 250, timestampMs = 10L)
        val f3 = PrivacyIrFrame(2, 2, intArrayOf(1, 2, 3, 9), 1, 250, timestampMs = 10L)

        assertEquals(f1, f2)
        assertEquals(f1.hashCode(), f2.hashCode())
        assertNotEquals(f1, f3)

        vm.startIr()
        ir.frameFlow.tryEmit(f1)
        assertTrue(vm.state.value.isIrActive)
        assertEquals(f1, vm.state.value.irFrame)
        vm.toggleChecklistItem(2)
        assertEquals(setOf(2), vm.state.value.checkedChecklistIndices)
        vm.stop()
    }

    @Test
    fun rfAudit_filtersByBand24_5_6Ghz() = runBlocking {
        val allFindings = listOf(
            PrivacyRfAuditFinding("f1", PrivacyAuditSeverity.HIGH, PrivacyAuditBand.BAND_2_4_GHZ, "AA", "Net24", "WEP", "d", "r", 30),
            PrivacyRfAuditFinding("f2", PrivacyAuditSeverity.MEDIUM, PrivacyAuditBand.BAND_5_GHZ, "BB", "Net5", "WPS", "d", "r", 15),
            PrivacyRfAuditFinding("f3", PrivacyAuditSeverity.LOW, PrivacyAuditBand.BAND_6_GHZ, "CC", "Net6", "OWE", "d", "r", 5)
        )
        val rf = FakeRfAuditPort { band ->
            val filtered = if (band == PrivacyAuditBand.ALL) allFindings else allFindings.filter { it.band == band }
            AppResult.Success(
                PrivacyRfAuditReport(
                    riskScore = filtered.sumOf { it.riskWeight },
                    grade = "B",
                    evaluatedApCount = 3,
                    findings = filtered,
                    summaryByBand = allFindings.groupingBy { it.band }.eachCount()
                )
            )
        }
        val vm = buildVm(rfAudit = rf)

        vm.runRfAudit(PrivacyAuditBand.BAND_2_4_GHZ)
        assertEquals(PrivacyAuditBand.BAND_2_4_GHZ, rf.lastRequestedBand)
        assertEquals(listOf("f1"), vm.state.value.rfAuditReport?.findings?.map { it.id })

        vm.runRfAudit(PrivacyAuditBand.BAND_5_GHZ)
        assertEquals(listOf("f2"), vm.state.value.rfAuditReport?.findings?.map { it.id })

        vm.runRfAudit(PrivacyAuditBand.BAND_6_GHZ)
        assertEquals(listOf("f3"), vm.state.value.rfAuditReport?.findings?.map { it.id })
        vm.stop()
    }

    @Test
    fun degradedTabs_remainIsolatedFromOtherTabs() = runBlocking {
        val ble = FakeBleTrackerPort()
        val emf = FakeEmfSensorPort()
        val ir = FakeIrCameraPort()
        ble.startResult = AppResult.Failure(ErrorCode.PERMISSION_DENIED, "BLE refusé")
        ir.startResult = AppResult.Failure(ErrorCode.CAMERA_HAL_BUSY, "Caméra occupée")

        val vm = buildVm(
            cameraSweep = FakeCameraSweepPort(
                listOf(PrivacyCameraSweepProgress(10, 10, emptyList(), isComplete = true))
            ),
            bleTracker = ble,
            emfSensor = emf,
            irCamera = ir
        )

        vm.startBleWatch()
        vm.startIr()
        emf.setDegraded(EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "Pas de magnétomètre", recoverable = false))
        vm.startCameraSweep("192.168.0.0/24")
        vm.runRfAudit(PrivacyAuditBand.ALL)

        val st = vm.state.value
        assertEquals(DegradeCode.PERMISSION_DENIED, st.bleDegraded?.code)
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, st.emfDegraded?.code)
        assertEquals(DegradeCode.CAMERA_HAL_BUSY, st.irDegraded?.code)
        assertNotNull(st.cameraProgress)
        assertTrue(st.cameraProgress!!.isComplete)
        assertNotNull(st.rfAuditReport)
        vm.stop()
    }

    @Test
    fun stop_cancelsActiveOperationsAndCallsPortStops() = runBlocking {
        val ble = FakeBleTrackerPort()
        val emf = FakeEmfSensorPort()
        val ir = FakeIrCameraPort()
        val vm = buildVm(bleTracker = ble, emfSensor = emf, irCamera = ir)

        vm.startBleWatch()
        vm.startEmf()
        vm.startIr()
        vm.stop()

        val st = vm.state.value
        assertFalse(st.isBleWatching)
        assertFalse(st.isEmfActive)
        assertFalse(st.isIrActive)
        assertFalse(st.isSweepingCameras)
        assertEquals(1, ble.stopCount)
        assertEquals(1, emf.stopCount)
        assertEquals(1, ir.stopCount)
    }
}
