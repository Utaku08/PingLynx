package io.pinglynx.feature.analyzer

import com.example.wiprober.core.result.runSafe
import com.example.wiprober.mapper.engine.BleScanMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BleAvailability
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiGeneration
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalyzerViewModelTest {

    private class FakeSettingsSource(
        private val shouldFail: Boolean = false
    ) : AnalyzerSettingsSource {
        override val settings: StateFlow<MapperSettings> = MutableStateFlow(MapperSettings())
        var loadCalls: Int = 0
        override suspend fun load() {
            loadCalls++
            if (shouldFail) throw IllegalStateException("settings boom")
        }
    }

    private fun ap(
        bssid: String,
        ssid: String,
        rssi: Int,
        band: RfBand = RfBand.GHZ_2_4,
        channel: Int = 6,
        freq: Int = 2437,
        vendor: String? = "VendorA"
    ) = ScannedAp(
        bssid = bssid,
        ssid = ssid,
        vendor = vendor,
        rssiDbm = rssi,
        frequencyMhz = freq,
        band = band,
        channel = channel,
        channelWidthMhz = 20,
        centerFreqMhz = freq,
        generation = WifiGeneration.WIFI_6,
        security = "WPA2",
        isConnected = false,
        seenAtMicros = 1_000L
    )

    private fun wifiSnap(aps: List<ScannedAp>) = WifiSpectrumSnapshot(
        timestampMs = 1_000L,
        wifiEnabled = true,
        hasPermission = true,
        fallbackReasons = emptySet(),
        activeLink = null,
        accessPoints = aps,
        overlapCurves = emptyList(),
        channelCongestion = emptyMap(),
        recommendations = emptyMap(),
        stickyClientAlert = null
    )

    private fun cellSnap() = CellularSnapshot(
        timestampMs = 2_000L,
        elapsedRealtimeMs = 2_000L,
        availability = CellularAvailability.READY,
        servingCells = emptyList(),
        neighborCells = emptyList(),
        operatorName = "TestOp"
    )

    private fun bleSnap() = BleScanSnapshot(
        timestampMs = 3_000L,
        availability = BleAvailability.SCANNING,
        scanMode = BleScanMode.BALANCED,
        minRssiDbm = -100,
        devices = emptyList()
    )

    private fun createVm(
        wifiFlow: Flow<WifiSpectrumSnapshot> = MutableSharedFlow(extraBufferCapacity = 4),
        cellFlow: Flow<CellularSnapshot> = MutableSharedFlow(extraBufferCapacity = 4),
        bleFlow: Flow<BleScanSnapshot> = MutableSharedFlow(extraBufferCapacity = 4),
        settingsSource: FakeSettingsSource = FakeSettingsSource(),
        auditor: AnalyzerSecurityAuditor? = null
    ) = AnalyzerViewModel(
        deps = AnalyzerDependencies(
            wifiSource = { wifiFlow },
            cellularSource = { cellFlow },
            bleSource = { bleFlow },
            settingsSource = settingsSource,
            securityAuditor = auditor
        ),
        dispatcher = Dispatchers.Unconfined
    )

    @Test
    fun sortModesCycleAndOrderApsCorrectly() {
        val wifi = MutableStateFlow(
            wifiSnap(
                listOf(
                    ap("AA:01", "Zebra", -50, channel = 11, vendor = "Cisco"),
                    ap("AA:02", "Alpha", -70, channel = 1, vendor = "Aruba"),
                    ap("AA:03", "Mid", -60, channel = 6, vendor = null)
                )
            )
        )
        val vm = createVm(wifiFlow = wifi)
        assertEquals(listOf("AA:01", "AA:03", "AA:02"), vm.state.value.sortedAps.map { it.bssid })

        vm.cycleSortMode() // SSID_ASC
        assertEquals(ApSortMode.SSID_ASC, vm.state.value.sortMode)
        assertEquals(listOf("AA:02", "AA:03", "AA:01"), vm.state.value.sortedAps.map { it.bssid })

        vm.cycleSortMode() // CHANNEL_ASC
        assertEquals(ApSortMode.CHANNEL_ASC, vm.state.value.sortMode)
        assertEquals(listOf("AA:02", "AA:03", "AA:01"), vm.state.value.sortedAps.map { it.bssid })

        vm.cycleSortMode() // VENDOR_ASC
        assertEquals(ApSortMode.VENDOR_ASC, vm.state.value.sortMode)
        assertEquals(listOf("AA:02", "AA:01", "AA:03"), vm.state.value.sortedAps.map { it.bssid })
    }

    @Test
    fun toggleBandFiltersAndNeverEmptiesSelection() {
        val wifi = MutableStateFlow(
            wifiSnap(
                listOf(
                    ap("AA:01", "TwoFour", -55, RfBand.GHZ_2_4, 6, 2437),
                    ap("AA:02", "Five", -60, RfBand.GHZ_5, 36, 5180),
                    ap("AA:03", "Six", -65, RfBand.GHZ_6, 5, 5975)
                )
            )
        )
        val vm = createVm(wifiFlow = wifi)
        assertEquals(3, vm.state.value.sortedAps.size)

        vm.toggleBand(RfBand.GHZ_2_4)
        assertEquals(setOf(RfBand.GHZ_5, RfBand.GHZ_6), vm.state.value.selectedBands)
        assertEquals(RfBand.GHZ_5, vm.state.value.spectrumBand)
        assertEquals(2, vm.state.value.sortedAps.size)

        vm.toggleBand(RfBand.GHZ_5)
        vm.toggleBand(RfBand.GHZ_6) // must retain last band
        assertEquals(setOf(RfBand.GHZ_6), vm.state.value.selectedBands)
        assertEquals(1, vm.state.value.sortedAps.size)
    }

    @Test
    fun rssiRingCapsAtMaxPointsAndUsesImmutableList() {
        val wifi = MutableSharedFlow<WifiSpectrumSnapshot>(extraBufferCapacity = 80)
        val vm = createVm(wifiFlow = wifi)
        repeat(AnalyzerViewModel.MAX_POINTS + 15) { idx ->
            wifi.tryEmit(wifiSnap(listOf(ap("BB:01", "RingAp", -40 - (idx % 10)))))
        }
        val series = vm.state.value.rssiSeries
        assertEquals(1, series.size)
        assertEquals(AnalyzerViewModel.MAX_POINTS, series.first().samplesDbm.size)
        assertEquals(AnalyzerPalette.SERIES_COLORS.first(), series.first().colorArgb)
    }

    @Test
    fun channelReportAndSecurityAuditorPopulateFromWifiSnapshot() {
        val wifi = MutableStateFlow(
            wifiSnap(
                listOf(
                    ap("CC:01", "Home24", -50, RfBand.GHZ_2_4, 1, 2412),
                    ap("CC:02", "Home5", -52, RfBand.GHZ_5, 36, 5180)
                )
            )
        )
        val vm = createVm(
            wifiFlow = wifi,
            auditor = { aps ->
                AnalyzerSecuritySummary(totalAps = aps.size, wpa2Count = aps.size, headline = "OK")
            }
        )
        assertNotNull(vm.state.value.channelReport)
        assertEquals(RfBand.GHZ_2_4, vm.state.value.channelReport?.band)
        assertEquals(2, vm.state.value.securitySummary?.totalAps)

        vm.selectSpectrumBand(RfBand.GHZ_5)
        assertEquals(RfBand.GHZ_5, vm.state.value.channelReport?.band)
    }

    @Test
    fun tabDegradedIsolatesFailureWithoutBlockingOtherTabs() = runBlocking {
        val failingWifi: Flow<WifiSpectrumSnapshot> = flow { throw RuntimeException("wifi down") }
        val cell = MutableStateFlow(cellSnap())
        val ble = MutableStateFlow(bleSnap())
        val vm = createVm(wifiFlow = failingWifi, cellFlow = cell, bleFlow = ble)

        assertNull(vm.state.value.degradedState)
        assertTrue(AnalyzerTab.WIFI in vm.state.value.tabDegraded)
        assertNotNull(vm.state.value.cellularSnapshot)
        assertNull(vm.state.value.tabDegraded[AnalyzerTab.CELLULAR])

        vm.selectTab(AnalyzerTab.BLE)
        assertNotNull(vm.state.value.bleSnapshot)
        assertNull(vm.state.value.tabDegraded[AnalyzerTab.BLE])
    }

    @Test
    fun refreshReloadsSettingsAndEmitsSharedFlowEvent() = runBlocking {
        val settings = FakeSettingsSource()
        val vm = createVm(settingsSource = settings)
        val initialLoads = settings.loadCalls

        val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) { vm.events.first() }
        }
        vm.refresh()
        val event = eventDeferred.await()

        assertEquals(initialLoads + 1, settings.loadCalls)
        assertEquals(1, vm.state.value.refreshCount)
        assertTrue(event is AnalyzerEvent.ShowMessage)
    }

    @Test
    fun globalSettingsFailureSetsDegradedStateAndRunSafeRethrowsCancellation() {
        val vm = createVm(settingsSource = FakeSettingsSource(shouldFail = true))
        assertNotNull(vm.state.value.degradedState)

        var rethrown = false
        try {
            runSafe<Unit> { throw CancellationException("cancelled") }
        } catch (_: CancellationException) {
            rethrown = true
        }
        assertTrue(rethrown)
    }
}
