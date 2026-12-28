package io.pinglynx.feature.dashboard

import androidx.compose.runtime.Composable
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Computed rolling Router Stability snapshot (0..100%). */
data class DashboardStabilityState(
    val scorePct: Int = 0,
    val label: String = "En attente",
    val avgRttMs: Double? = null,
    val jitterMs: Double? = null,
    val rssiStdDevDb: Double? = null,
    val lossPct: Float = 0f
)

/** Immutable UI state for [StatusDashboardScreen]. */
data class StatusDashboardUiState(
    val snapshot: WifiSpectrumSnapshot? = null,
    val pingHistoryMs: List<Double?> = emptyList(),
    val rssiHistoryDbm: List<Int> = emptyList(),
    val stability: DashboardStabilityState = DashboardStabilityState(),
    val dashboardMode: DashboardMode = DashboardMode.SIMPLE,
    val pinnedQuickActions: List<QuickActionId> = MapperSettings.DEFAULT_PINNED_QUICK_ACTIONS,
    val wifiEnabled: Boolean = true,
    val hasPermission: Boolean = true,
    val isLoading: Boolean = true,
    val statusMessage: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Minimal abstraction over Wi-Fi snapshot streaming so [DashboardViewModel] stays JVM-testable. */
interface DashboardWifiSource {
    fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot>
    suspend fun captureOnce(settings: MapperSettings): WifiSpectrumSnapshot
}

/** Public Compose entrypoint wrapped in [SafeFeatureHost] for resilient error containment. */
@Composable
fun StatusDashboardRoute(
    state: StatusDashboardUiState,
    unifiEnrichments: Map<String, UnifiApEnrichment> = emptyMap(),
    onSetMode: (DashboardMode) -> Unit,
    onRefresh: () -> Unit,
    onQuickAction: (QuickActionId) -> Unit,
    onTogglePinAction: (QuickActionId) -> Unit,
    onMoveAction: (QuickActionId, Int) -> Unit
) {
    SafeFeatureHost(
        featureId = "feature-dashboard",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = onRefresh
    ) {
        StatusDashboardScreen(
            state = state,
            unifiEnrichments = unifiEnrichments,
            onSetMode = onSetMode,
            onRefresh = onRefresh,
            onQuickAction = onQuickAction,
            onTogglePinAction = onTogglePinAction,
            onMoveAction = onMoveAction
        )
    }
}
