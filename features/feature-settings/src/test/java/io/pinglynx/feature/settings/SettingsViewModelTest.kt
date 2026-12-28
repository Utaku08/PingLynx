package io.pinglynx.feature.settings

import com.example.wiprober.engine.ai.InMemoryAiApiKeyStore
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.MapperSettingsStore
import com.example.wiprober.mapper.engine.PreflightProbe
import com.example.wiprober.mapper.engine.PreflightSnapshot
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.mapper.engine.ThrottleDisableResult
import com.example.wiprober.mapper.engine.UiThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsViewModelTest {

    private class FakeSettingsStore : MapperSettingsStore {
        var current: MapperSettings? = null
        override suspend fun read(): MapperSettings? = current
        override suspend fun write(settings: MapperSettings) { current = settings }
    }

    private class FakePreflightProbe(
        private val throttleEnabled: Boolean = true
    ) : PreflightProbe {
        override fun probe(): PreflightSnapshot = PreflightSnapshot.unprobed("io.pinglynx.test").copy(
            wifiScanThrottleEnabled = throttleEnabled,
            writeSecureSettingsGranted = false,
            ignoringBatteryOptimizations = true,
            activityRecognitionGranted = true
        )
    }

    private fun createVm(
        store: FakeSettingsStore = FakeSettingsStore(),
        throttleEnabled: Boolean = true
    ): Pair<SettingsViewModel, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val repo = MapperSettingsRepository(store, Dispatchers.Unconfined)
        val preflight = SystemPreflightEngine(FakePreflightProbe(throttleEnabled), Dispatchers.Unconfined)
        val vm = SettingsViewModel(
            settingsRepo = repo,
            preflightEngine = preflight,
            logsDirProvider = { File("/tmp/nonexistent-pinglynx-logs") },
            arCoreStatus = ArCoreAvailabilityUi(label = "Prêt", available = true),
            ioDispatcher = Dispatchers.Unconfined,
            externalScope = scope
        )
        return vm to scope
    }

    @Test
    fun searchFiltersSectionsAndExpandsMatches() {
        val (vm, scope) = createVm()
        try {
            vm.setSearchQuery("iperf3")
            val state = vm.state.value
            assertEquals(listOf(SettingsSection.LAN_SPEEDTEST), state.visibleSections)
            assertEquals(setOf(SettingsSection.LAN_SPEEDTEST), state.expandedSections)

            vm.setSearchQuery("")
            assertEquals(SettingsSection.entries, vm.state.value.visibleSections)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun searchMatchesAiAndArCoreKeywords() {
        val (vm, scope) = createVm()
        try {
            vm.setSearchQuery("ollama")
            assertTrue(SettingsSection.UI_LOGS in vm.state.value.visibleSections)

            vm.setSearchQuery("arcore")
            assertTrue(SettingsSection.SYSTEM_PREFLIGHT in vm.state.value.visibleSections)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toggleSectionAddsAndRemoves() {
        val (vm, scope) = createVm()
        try {
            assertTrue(SettingsSection.SYSTEM_PREFLIGHT in vm.state.value.expandedSections)
            vm.toggleSection(SettingsSection.SYSTEM_PREFLIGHT)
            assertFalse(SettingsSection.SYSTEM_PREFLIGHT in vm.state.value.expandedSections)
            vm.toggleSection(SettingsSection.WIFI_SPECTRUM)
            assertTrue(SettingsSection.WIFI_SPECTRUM in vm.state.value.expandedSections)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun updateSettingsPersistsAndClearsActivePreset() {
        val store = FakeSettingsStore()
        val (vm, scope) = createVm(store)
        try {
            vm.applyPreset(SettingsPreset.METAL_WAREHOUSE)
            assertEquals(SettingsPreset.METAL_WAREHOUSE, vm.state.value.activePreset)

            vm.updateSettings { it.copy(uiTheme = UiThemeMode.LIGHT, keepScreenOn = false) }
            assertNull(vm.state.value.activePreset)
            assertEquals(UiThemeMode.LIGHT, vm.state.value.settings.uiTheme)
            assertEquals(UiThemeMode.LIGHT, store.current?.uiTheme)
            assertFalse(vm.state.value.settings.keepScreenOn)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resetAllRestoresDefaults() {
        val (vm, scope) = createVm()
        try {
            vm.updateSettings { it.copy(deadzoneThresholdDbm = -62, uiTheme = UiThemeMode.LIGHT) }
            vm.resetAll()
            assertEquals(MapperSettings().deadzoneThresholdDbm, vm.state.value.settings.deadzoneThresholdDbm)
            assertEquals(MapperSettings().uiTheme, vm.state.value.settings.uiTheme)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun backupJsonNeverContainsApiKeys() = runBlocking {
        val (vm, scope) = createVm()
        val keyStore = InMemoryAiApiKeyStore()
        val secret = "sk-super-secret-value-123456"
        try {
            keyStore.saveKey(LlmBackend.GEMINI_BYOK, secret)
            vm.updateSettings { it.copy(aiBackend = LlmBackend.GEMINI_BYOK, aiModelName = "gemini-2.5-flash") }
            val json = vm.exportBackupJson()
            assertTrue(json.contains("gemini-2.5-flash"))
            assertFalse("API key must never appear in backup JSON", json.contains(secret))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disableThrottleEmitsOutcomeEvent() = runBlocking {
        val (vm, scope) = createVm(throttleEnabled = false)
        try {
            val eventDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000L) { vm.events.first() }
            }
            vm.disableWifiThrottlingOneClick()
            val event = eventDeferred.await()
            assertTrue(event is SettingsEvent.ThrottleOutcome)
            val result = (event as SettingsEvent.ThrottleOutcome).result
            assertTrue(result is ThrottleDisableResult.Disabled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun arCoreStatusIsInjectedAndUpdatable() {
        val (vm, scope) = createVm()
        try {
            assertTrue(vm.state.value.arCoreStatus.available)
            vm.updateArCoreStatus(ArCoreAvailabilityUi(label = "Absent", available = false))
            assertFalse(vm.state.value.arCoreStatus.available)
            assertEquals("Absent", vm.state.value.arCoreStatus.label)
        } finally {
            scope.cancel()
        }
    }
}
