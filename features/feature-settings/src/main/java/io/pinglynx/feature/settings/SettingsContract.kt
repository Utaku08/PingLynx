package io.pinglynx.feature.settings

import androidx.compose.runtime.Composable
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.ai.AiApiKeyStore
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.PreflightReport
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.mapper.engine.ThrottleDisableResult
import java.io.File

/**
 * Read-only ARCore availability snapshot injected by `:app` (keeps `:features:feature-settings`
 * completely decoupled from `:engines:engine-tracking` and `M1..M7`).
 */
data class ArCoreAvailabilityUi(
    val label: String = "Non vérifié",
    val detail: String = "ARCore optionnel — fallback VIO / PDR actif.",
    val available: Boolean = false
)

/**
 * Typed dependencies supplied by `:app` to `:features:feature-settings`.
 * Zero engines are instantiated inside `@Composable`.
 */
data class SettingsDependencies(
    val settingsRepo: MapperSettingsRepository,
    val preflightEngine: SystemPreflightEngine,
    val apiKeyStore: AiApiKeyStore,
    val logsDirProvider: () -> File,
    val arCoreStatus: ArCoreAvailabilityUi = ArCoreAvailabilityUi()
)

/**
 * Typed navigation and SAF callbacks owned by `:app`.
 * `onOpenEngineHarness` keeps `EngineTestHarnessScreen` isolated inside `:app`.
 */
data class SettingsNavigationCallbacks(
    val onBack: () -> Unit,
    val onOpenEngineHarness: () -> Unit,
    val onPickSafFolder: () -> Unit,
    val onExportBackupJson: () -> Unit,
    val onImportBackupJson: () -> Unit,
    val onExportCrashLogs: () -> Unit
)

/** Immutable UDF state for [SettingsRoute] and [SettingsScreen]. */
data class SettingsUiState(
    val settings: MapperSettings = MapperSettings(),
    val preflight: PreflightReport? = null,
    val arCoreStatus: ArCoreAvailabilityUi = ArCoreAvailabilityUi(),
    val searchQuery: String = "",
    val expandedSections: Set<SettingsSection> = setOf(SettingsSection.SYSTEM_PREFLIGHT),
    val activePreset: SettingsPreset? = null,
    val visibleSections: List<SettingsSection> = SettingsSection.entries,
    val busy: Boolean = false,
    val degradedState: EngineState.Degraded? = null
)

/** One-shot UI events emitted by [SettingsViewModel]. */
sealed interface SettingsEvent {
    data class Toast(val message: String) : SettingsEvent
    data class ThrottleOutcome(val result: ThrottleDisableResult) : SettingsEvent
}

/**
 * Public Compose entry point for `:features:feature-settings`.
 * Always wrapped in [SafeFeatureHost] with zero cross-feature dependencies.
 */
@Composable
fun SettingsRoute(
    state: SettingsUiState,
    apiKeyStore: AiApiKeyStore,
    callbacks: SettingsNavigationCallbacks,
    onSearchChange: (String) -> Unit,
    onToggleSection: (SettingsSection) -> Unit,
    onApplyPreset: (SettingsPreset) -> Unit,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    onResetSection: (SettingsSection) -> Unit,
    onResetAll: () -> Unit,
    onRefreshPreflight: () -> Unit,
    onDisableThrottle: () -> Unit,
    onCopyAdbCommand: ((String) -> Unit)? = null
) {
    SafeFeatureHost(
        featureId = "feature-settings",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = onRefreshPreflight
    ) {
        SettingsScreen(
            state = state,
            apiKeyStore = apiKeyStore,
            callbacks = callbacks,
            onSearchChange = onSearchChange,
            onToggleSection = onToggleSection,
            onApplyPreset = onApplyPreset,
            onUpdateSettings = onUpdateSettings,
            onResetSection = onResetSection,
            onResetAll = onResetAll,
            onRefreshPreflight = onRefreshPreflight,
            onDisableThrottle = onDisableThrottle,
            onCopyAdbCommand = onCopyAdbCommand
        )
    }
}
