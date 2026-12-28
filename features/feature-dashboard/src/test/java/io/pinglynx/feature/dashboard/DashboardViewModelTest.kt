package io.pinglynx.feature.dashboard

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.MapperSettingsStore
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ActiveWifiLink
import com.example.wiprober.mapper.engine.radio.GatewayProbeStats
import com.example.wiprober.mapper.engine.radio.WifiGeneration
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardViewModelTest {

    private class FakeSettingsStore(
        var current: MapperSettings? = null
    ) : MapperSettingsStore {
        override suspend fun read(): MapperSettings? = current
        override suspend fun write(settings: MapperSettings) {
            current = settings
        }
    }

    private class FakeWifiSource(
        initial: WifiSpectrumSnapshot? = null
    ) : DashboardWifiSource {
        val stream = MutableStateFlow(initial)
        var nextCapture: WifiSpectrumSnapshot = disconnectedSnapshot()
        var captureFailure: Throwable? = null

        override fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot> =
            stream.filterNotNull()

        override suspend fun captureOnce(settings: MapperSettings): WifiSpectrumSnapshot {
            captureFailure?.let { throw it }
            return nextCapture
        }
    }

    private fun createVm(
        store: FakeSettingsStore = FakeSettingsStore(),
        wifiSource: FakeWifiSource = FakeWifiSource()
    ): Pair<DashboardViewModel, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val repo = MapperSettingsRepository(store, Dispatchers.Unconfined)
        val vm = DashboardViewModel(
            wifiSource = wifiSource,
            settingsRepo = repo,
            dispatcher = Dispatchers.Unconfined,
            externalScope = scope
        )
        return vm to scope
    }

    @Test
    fun setDashboardModeUpdatesStateAndPersists() {
        val store = FakeSettingsStore()
        val (vm, scope) = createVm(store = store)
        try {
            assertEquals(DashboardMode.SIMPLE, vm.state.value.dashboardMode)

            vm.setDashboardMode(DashboardMode.PRO)
            assertEquals(DashboardMode.PRO, vm.state.value.dashboardMode)
            assertEquals(DashboardMode.PRO, store.current?.dashboardMode)

            vm.setDashboardMode(DashboardMode.SIMPLE)
            assertEquals(DashboardMode.SIMPLE, vm.state.value.dashboardMode)
            assertEquals(DashboardMode.SIMPLE, store.current?.dashboardMode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missingPermissionShowsPermissionStatusMessage() {
        val wifiSource = FakeWifiSource(
            initial = WifiSpectrumSnapshot(
                timestampMs = 1L,
                wifiEnabled = true,
                hasPermission = false,
                fallbackReasons = emptySet(),
                activeLink = null,
                accessPoints = emptyList(),
                overlapCurves = emptyList(),
                channelCongestion = emptyMap(),
                recommendations = emptyMap(),
                stickyClientAlert = null
            )
        )
        val (vm, scope) = createVm(wifiSource = wifiSource)
        try {
            val state = vm.state.value
            assertFalse(state.isLoading)
            assertFalse(state.hasPermission)
            assertTrue(state.wifiEnabled)
            assertEquals("Permission localisation requise pour lire le Wi-Fi", state.statusMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wifiDisabledShowsDisabledStatusMessage() {
        val wifiSource = FakeWifiSource(
            initial = WifiSpectrumSnapshot(
                timestampMs = 2L,
                wifiEnabled = false,
                hasPermission = true,
                fallbackReasons = emptySet(),
                activeLink = null,
                accessPoints = emptyList(),
                overlapCurves = emptyList(),
                channelCongestion = emptyMap(),
                recommendations = emptyMap(),
                stickyClientAlert = null
            )
        )
        val (vm, scope) = createVm(wifiSource = wifiSource)
        try {
            val state = vm.state.value
            assertFalse(state.isLoading)
            assertTrue(state.hasPermission)
            assertFalse(state.wifiEnabled)
            assertEquals("Wi-Fi désactivé", state.statusMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun connectedSnapshotUpdatesStabilityAndClearsHistoryWhenDisconnected() {
        val wifiSource = FakeWifiSource()
        val (vm, scope) = createVm(wifiSource = wifiSource)
        try {
            wifiSource.stream.value = connectedSnapshot(rssiDbm = -54, rttMs = 5.0)
            wifiSource.stream.value = connectedSnapshot(rssiDbm = -55, rttMs = 5.5)

            val connected = vm.state.value
            assertNull(connected.statusMessage)
            assertEquals(2, connected.pingHistoryMs.size)
            assertEquals(2, connected.rssiHistoryDbm.size)
            assertTrue(connected.stability.scorePct >= 88)

            wifiSource.stream.value = disconnectedSnapshot()
            val disconnected = vm.state.value
            assertEquals("Non connecté à un réseau Wi-Fi", disconnected.statusMessage)
            assertTrue(disconnected.pingHistoryMs.isEmpty())
            assertTrue(disconnected.rssiHistoryDbm.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun togglePinQuickActionAddsRemovesAndKeepsMinimumOne() {
        val initial = MapperSettings(pinnedQuickActions = listOf(QuickActionId.SMART_DIAGNOSE, QuickActionId.DEEP_SCAN))
        val store = FakeSettingsStore(current = initial)
        val (vm, scope) = createVm(store = store)
        try {
            vm.togglePinQuickAction(QuickActionId.SPEEDTEST)
            assertEquals(
                listOf(QuickActionId.SMART_DIAGNOSE, QuickActionId.DEEP_SCAN, QuickActionId.SPEEDTEST),
                vm.state.value.pinnedQuickActions
            )

            vm.togglePinQuickAction(QuickActionId.DEEP_SCAN)
            vm.togglePinQuickAction(QuickActionId.SPEEDTEST)
            assertEquals(listOf(QuickActionId.SMART_DIAGNOSE), vm.state.value.pinnedQuickActions)

            // Cannot unpin the last remaining action
            vm.togglePinQuickAction(QuickActionId.SMART_DIAGNOSE)
            assertEquals(listOf(QuickActionId.SMART_DIAGNOSE), vm.state.value.pinnedQuickActions)
            assertEquals(listOf(QuickActionId.SMART_DIAGNOSE), store.current?.pinnedQuickActions)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun moveQuickActionReordersAndClampsToBounds() {
        val initial = MapperSettings(
            pinnedQuickActions = listOf(
                QuickActionId.SMART_DIAGNOSE,
                QuickActionId.ESX_PROJECTS,
                QuickActionId.SPEEDTEST
            )
        )
        val store = FakeSettingsStore(current = initial)
        val (vm, scope) = createVm(store = store)
        try {
            vm.moveQuickAction(QuickActionId.SPEEDTEST, -1)
            assertEquals(
                listOf(QuickActionId.SMART_DIAGNOSE, QuickActionId.SPEEDTEST, QuickActionId.ESX_PROJECTS),
                vm.state.value.pinnedQuickActions
            )

            // Clamped past start
            vm.moveQuickAction(QuickActionId.SMART_DIAGNOSE, -5)
            assertEquals(QuickActionId.SMART_DIAGNOSE, vm.state.value.pinnedQuickActions.first())

            // Zero delta is a no-op
            val before = vm.state.value.pinnedQuickActions
            vm.moveQuickAction(QuickActionId.SPEEDTEST, 0)
            assertEquals(before, vm.state.value.pinnedQuickActions)
            assertEquals(before, store.current?.pinnedQuickActions)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshFailureSetsDegradedStateAndRetryClearsIt() {
        val wifiSource = FakeWifiSource()
        val (vm, scope) = createVm(wifiSource = wifiSource)
        try {
            wifiSource.captureFailure = IllegalStateException("radio unavailable")
            vm.refreshNow()
            val degraded = vm.state.value.degradedState
            assertNotNull(degraded)
            assertEquals(DegradeCode.INTERNAL_ERROR, degraded?.code)
            assertEquals("radio unavailable", degraded?.reason)

            wifiSource.captureFailure = null
            wifiSource.nextCapture = connectedSnapshot(rssiDbm = -58, rttMs = 6.0)
            vm.refreshNow()
            assertNull(vm.state.value.degradedState)
            assertNull(vm.state.value.statusMessage)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        fun disconnectedSnapshot(): WifiSpectrumSnapshot = WifiSpectrumSnapshot(
            timestampMs = 10L,
            wifiEnabled = true,
            hasPermission = true,
            fallbackReasons = emptySet(),
            activeLink = null,
            accessPoints = emptyList(),
            overlapCurves = emptyList(),
            channelCongestion = emptyMap(),
            recommendations = emptyMap(),
            stickyClientAlert = null
        )

        fun connectedSnapshot(rssiDbm: Int, rttMs: Double): WifiSpectrumSnapshot = WifiSpectrumSnapshot(
            timestampMs = 20L,
            wifiEnabled = true,
            hasPermission = true,
            fallbackReasons = emptySet(),
            activeLink = ActiveWifiLink(
                ssid = "PingLynx-Lab",
                bssid = "aa:bb:cc:dd:ee:ff",
                vendor = "Ubiquiti",
                rssiDbm = rssiDbm,
                frequencyMhz = 5180,
                band = RfBand.GHZ_5,
                channel = 36,
                channelWidthMhz = 80,
                generation = WifiGeneration.WIFI_6,
                linkSpeedMbps = 1200,
                txLinkSpeedMbps = 1200,
                rxLinkSpeedMbps = 1080,
                localIp = "192.168.1.42",
                subnetMask = "255.255.255.0",
                prefixLength = 24,
                gatewayIp = "192.168.1.1",
                dnsServers = listOf("1.1.1.1"),
                gatewayProbe = GatewayProbeStats(
                    rttMs = rttMs,
                    jitterMs = 0.5,
                    packetLossPct = 0f,
                    sampleCount = 5,
                    reachable = true
                )
            ),
            accessPoints = emptyList(),
            overlapCurves = emptyList(),
            channelCongestion = emptyMap(),
            recommendations = emptyMap(),
            stickyClientAlert = null
        )
    }
}
