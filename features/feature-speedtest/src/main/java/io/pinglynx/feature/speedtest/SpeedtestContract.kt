package io.pinglynx.feature.speedtest

import androidx.compose.runtime.Composable
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.Flow

/** Injectable boundary over WAN Speedtest / LAN `iperf3` execution and history persistence. */
interface SpeedtestDependencies {
    fun runTest(
        mode: SpeedtestMode,
        settings: MapperSettings,
        ssid: String,
        bssid: String,
        lanHostOverride: String?
    ): Flow<SpeedtestProgress>

    fun observeHistory(limit: Int = 6): Flow<List<SpeedtestRecord>>
    suspend fun saveResult(record: SpeedtestRecord): Long
    suspend fun deleteHistoryItem(id: Long): Int
    fun formatShareText(record: SpeedtestRecord): String
}

/** App-owned typed navigation callbacks (zero `:features:* -> :features:*` coupling). */
data class SpeedtestNavigationCallbacks(
    val onDismiss: () -> Unit = {},
    val onShareText: ((String) -> Unit)? = null,
    val onOpenSettings: (() -> Unit)? = null
)

/** Immutable UI state for WAN Speedtest & LAN `iperf3`. */
data class SpeedtestUiState(
    val mode: SpeedtestMode = SpeedtestMode.WAN,
    val lanHost: String = "",
    val ssid: String = "",
    val bssid: String = "",
    val settings: MapperSettings = MapperSettings(),
    val isRunning: Boolean = false,
    val progress: SpeedtestProgress? = null,
    val lastError: String? = null,
    val history: List<SpeedtestRecord> = emptyList(),
    val isOffline: Boolean = false,
    val degradedState: EngineState.Degraded? = null
)

/** Public Compose entrypoint wrapped in [SafeFeatureHost] for resilient error containment. */
@Composable
fun SpeedtestRoute(
    state: SpeedtestUiState,
    callbacks: SpeedtestNavigationCallbacks,
    onSelectMode: (SpeedtestMode) -> Unit,
    onLanHostChange: (String) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onShare: (SpeedtestRecord) -> Unit = {},
    onDeleteHistory: (Long) -> Unit = {},
    onRetry: () -> Unit = onStart
) {
    SafeFeatureHost(
        featureId = "feature-speedtest",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = onRetry
    ) {
        SpeedtestScreen(
            state = state,
            onSelectMode = onSelectMode,
            onLanHostChange = onLanHostChange,
            onStart = onStart,
            onCancel = onCancel,
            onShare = onShare,
            onDeleteHistory = onDeleteHistory,
            onOpenSettings = callbacks.onOpenSettings
        )
    }
}
