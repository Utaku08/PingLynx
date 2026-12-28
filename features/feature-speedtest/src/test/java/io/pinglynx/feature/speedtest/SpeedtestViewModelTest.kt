package io.pinglynx.feature.speedtest

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.engine.network.SpeedtestPhase
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedtestViewModelTest {

    private class FakeSpeedtestDependencies(
        var runFlowFactory: (
            mode: SpeedtestMode,
            settings: MapperSettings,
            ssid: String,
            bssid: String,
            lanHostOverride: String?
        ) -> Flow<SpeedtestProgress> = { _, _, _, _, _ -> flow {} }
    ) : SpeedtestDependencies {
        val historyFlow = MutableSharedFlow<List<SpeedtestRecord>>(replay = 1, extraBufferCapacity = 4)
        val savedRecords = mutableListOf<SpeedtestRecord>()
        val deletedIds = mutableListOf<Long>()
        var lastLanHostOverride: String? = null
        var lastMode: SpeedtestMode? = null
        var wasCancelled = false

        override fun runTest(
            mode: SpeedtestMode,
            settings: MapperSettings,
            ssid: String,
            bssid: String,
            lanHostOverride: String?
        ): Flow<SpeedtestProgress> {
            lastMode = mode
            lastLanHostOverride = lanHostOverride
            return runFlowFactory(mode, settings, ssid, bssid, lanHostOverride)
        }

        override fun observeHistory(limit: Int): Flow<List<SpeedtestRecord>> = historyFlow

        override suspend fun saveResult(record: SpeedtestRecord): Long {
            val saved = record.copy(id = (savedRecords.size + 1).toLong())
            savedRecords.add(saved)
            historyFlow.tryEmit(savedRecords.toList())
            return saved.id
        }

        override suspend fun deleteHistoryItem(id: Long): Int {
            deletedIds.add(id)
            return 1
        }

        override fun formatShareText(record: SpeedtestRecord): String =
            "share:${record.mode}:${record.downloadMbps}/${record.uploadMbps}"
    }

    private fun newVm(
        fake: FakeSpeedtestDependencies,
        settings: MapperSettings = MapperSettings(iperf3Host = "192.168.1.10"),
        ssid: String = "LabWifi",
        bssid: String = "AA:BB:CC:DD:EE:FF"
    ): SpeedtestViewModel = SpeedtestViewModel(
        dependencies = fake,
        initialSettings = settings,
        ssid = ssid,
        bssid = bssid,
        dispatcher = Dispatchers.Unconfined
    )

    @Test
    fun wanNominalRunCompletesAndUpdatesHistory() = runBlocking {
        val record = SpeedtestRecord(
            id = 42L,
            mode = SpeedtestMode.WAN,
            downloadMbps = 310.5,
            uploadMbps = 120.2,
            pingMs = 11.4,
            jitterMs = 1.8,
            ssid = "LabWifi",
            bssid = "AA:BB:CC:DD:EE:FF",
            targetHost = "speed.cloudflare.com"
        )
        val fake = FakeSpeedtestDependencies { mode, _, _, _, _ ->
            flow {
                emit(SpeedtestProgress(mode, SpeedtestPhase.PING, pingMs = 11.4, jitterMs = 1.8))
                emit(SpeedtestProgress(mode, SpeedtestPhase.DOWNLOAD, currentMbps = 310.5, downloadMbps = 310.5))
                emit(
                    SpeedtestProgress(
                        mode = mode,
                        phase = SpeedtestPhase.DONE,
                        downloadMbps = 310.5,
                        uploadMbps = 120.2,
                        pingMs = 11.4,
                        jitterMs = 1.8,
                        targetLabel = "speed.cloudflare.com",
                        savedRecord = record
                    )
                )
            }
        }
        val vm = newVm(fake)

        val historyUpdate = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) {
                vm.uiState.first { it.history.isNotEmpty() }
            }
        }
        fake.historyFlow.emit(listOf(record))
        val observed = historyUpdate.await()

        vm.startTest()

        val state = vm.uiState.value
        assertEquals(SpeedtestMode.WAN, fake.lastMode)
        assertFalse(state.isRunning)
        assertNull(state.lastError)
        assertNull(state.degradedState)
        assertEquals(SpeedtestPhase.DONE, state.progress?.phase)
        assertEquals(42L, state.progress?.savedRecord?.id)
        assertEquals(1, observed.history.size)
        assertEquals(0, fake.savedRecords.size)
        vm.onClearedForTest()
    }

    @Test
    fun lanIperf3RunPassesHostOverride() = runBlocking {
        val fake = FakeSpeedtestDependencies { mode, _, _, _, host ->
            flow {
                emit(
                    SpeedtestProgress(
                        mode = mode,
                        phase = SpeedtestPhase.DONE,
                        downloadMbps = 850.0,
                        uploadMbps = 740.0,
                        targetLabel = "$host:5201"
                    )
                )
            }
        }
        val vm = newVm(fake)

        vm.selectMode(SpeedtestMode.IPERF3_LAN)
        vm.updateLanHost("  10.0.0.42  ")
        vm.startTest()

        assertEquals(SpeedtestMode.IPERF3_LAN, fake.lastMode)
        assertEquals("10.0.0.42", fake.lastLanHostOverride)
        assertEquals(1, fake.savedRecords.size)
        assertEquals("10.0.0.42:5201", fake.savedRecords.first().targetHost)
        assertEquals(1, vm.uiState.value.history.size)
        vm.onClearedForTest()
    }

    @Test
    fun offlineAndTimeoutErrorsEmitDegradedState() = runBlocking {
        val fake = FakeSpeedtestDependencies { mode, _, _, _, _ ->
            flow {
                emit(
                    SpeedtestProgress(
                        mode = mode,
                        phase = SpeedtestPhase.FAILED,
                        error = "Network is unreachable (offline)"
                    )
                )
            }
        }
        val vm = newVm(fake)
        vm.startTest()

        var state = vm.uiState.value
        assertFalse(state.isRunning)
        assertTrue(state.isOffline)
        assertNotNull(state.degradedState)
        assertEquals(DegradeCode.IO_ERROR, state.degradedState?.code)

        fake.runFlowFactory = { mode, _, _, _, _ ->
            flow {
                emit(
                    SpeedtestProgress(
                        mode = mode,
                        phase = SpeedtestPhase.FAILED,
                        error = "Connection timed out after 10s"
                    )
                )
            }
        }
        vm.startTest()

        state = vm.uiState.value
        assertFalse(state.isRunning)
        assertFalse(state.isOffline)
        assertNotNull(state.degradedState)
        assertEquals(DegradeCode.IO_ERROR, state.degradedState?.code)
        vm.onClearedForTest()
    }

    @Test
    fun nativeExitNonZeroReportsInlineErrorWithoutDegrading() = runBlocking {
        val fake = FakeSpeedtestDependencies { mode, _, _, _, _ ->
            flow {
                emit(
                    SpeedtestProgress(
                        mode = mode,
                        phase = SpeedtestPhase.FAILED,
                        error = "iperf3 exited with code 1"
                    )
                )
            }
        }
        val vm = newVm(fake)
        vm.selectMode(SpeedtestMode.IPERF3_LAN)
        vm.startTest()

        val state = vm.uiState.value
        assertFalse(state.isRunning)
        assertFalse(state.isOffline)
        assertNull(state.degradedState)
        assertEquals("iperf3 exited with code 1", state.lastError)
        vm.onClearedForTest()
    }

    @Test
    fun cancelMidTestCancelsJobCleanly() = runBlocking {
        val fake = FakeSpeedtestDependencies()
        fake.runFlowFactory = { mode, _, _, _, _ ->
            flow {
                emit(SpeedtestProgress(mode, SpeedtestPhase.DOWNLOAD, currentMbps = 150.0))
                try {
                    awaitCancellation()
                } catch (c: CancellationException) {
                    fake.wasCancelled = true
                    throw c
                }
            }
        }
        val vm = newVm(fake)

        val started = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) {
                vm.uiState.first { it.isRunning && it.progress?.phase == SpeedtestPhase.DOWNLOAD }
            }
        }
        vm.startTest()
        started.await()

        vm.cancelTest()

        assertTrue(fake.wasCancelled)
        assertFalse(vm.uiState.value.isRunning)
        assertNull(vm.uiState.value.degradedState)
        vm.onClearedForTest()
    }

    @Test
    fun deleteHistoryItemDelegatesToDependencies() = runBlocking {
        val fake = FakeSpeedtestDependencies()
        val vm = newVm(fake)

        vm.deleteHistoryItem(99L)

        assertEquals(listOf(99L), fake.deletedIds)
        vm.onClearedForTest()
    }

    @Test
    fun shareTextDelegatesToDependencies() {
        val fake = FakeSpeedtestDependencies()
        val vm = newVm(fake)
        val rec = SpeedtestRecord(
            id = 1L,
            mode = SpeedtestMode.WAN,
            downloadMbps = 200.0,
            uploadMbps = 50.0,
            pingMs = 10.0,
            jitterMs = 1.0
        )
        assertEquals("share:WAN:200.0/50.0", vm.formatShareText(rec))
        vm.onClearedForTest()
    }

    private fun SpeedtestViewModel.onClearedForTest() {
        val method = SpeedtestViewModel::class.java.getDeclaredMethod("onCleared")
        method.isAccessible = true
        method.invoke(this)
    }
}
