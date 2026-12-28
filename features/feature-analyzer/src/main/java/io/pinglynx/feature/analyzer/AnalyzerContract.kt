package io.pinglynx.feature.analyzer

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BestChannelRecommendation
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Top-level segmented tabs for the Analyzer feature. */
enum class AnalyzerTab(val label: String) {
    WIFI("Wi-Fi"),
    SPECTRUM("Spectre"),
    CELLULAR("Cellulaire"),
    BLE("BLE")
}

/** AP list sort options. */
enum class ApSortMode(val label: String) {
    RSSI_DESC("RSSI"),
    SSID_ASC("SSID"),
    CHANNEL_ASC("Canal"),
    VENDOR_ASC("Vendeur")
}

/** JVM-safe ARGB color constants for RSSI history series rendering. */
object AnalyzerPalette {
    val SERIES_COLORS: List<Int> = listOf(
        0xFF22D3EE.toInt(),
        0xFF34D399.toInt(),
        0xFFFBBF24.toInt(),
        0xFFF472B6.toInt(),
        0xFF818CF8.toInt(),
        0xFFFB923C.toInt(),
        0xFFA3E635.toInt(),
        0xFFF87171.toInt()
    )
}

/** Immutable RSSI ring-buffer series entry (JVM-safe, no android.graphics.Color). */
data class RssiSeriesEntry(
    val bssid: String,
    val label: String,
    val colorArgb: Int,
    val samplesDbm: List<Float>
)

/** Optional security summary produced by an injected M5 auditor port. */
data class AnalyzerSecuritySummary(
    val totalAps: Int = 0,
    val openCount: Int = 0,
    val wepCount: Int = 0,
    val wpa2Count: Int = 0,
    val wpa3Count: Int = 0,
    val enterpriseCount: Int = 0,
    val findingCount: Int = 0,
    val riskScore: Int = 0,
    val headline: String = "",
    val findings: List<String> = emptyList()
)

/** One-shot events emitted by [AnalyzerViewModel]. */
sealed interface AnalyzerEvent {
    data class ShowMessage(val message: String) : AnalyzerEvent
    data class TabDegraded(val tab: AnalyzerTab, val state: EngineState.Degraded) : AnalyzerEvent
}

fun interface AnalyzerWifiSource {
    fun observe(settings: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot>
}

fun interface AnalyzerCellularSource {
    fun observe(settings: StateFlow<MapperSettings>): Flow<CellularSnapshot>
}

fun interface AnalyzerBleSource {
    fun observe(settings: StateFlow<MapperSettings>): Flow<BleScanSnapshot>
}

interface AnalyzerSettingsSource {
    val settings: StateFlow<MapperSettings>
    suspend fun load()
}

fun interface AnalyzerSecurityAuditor {
    fun audit(aps: List<ScannedAp>): AnalyzerSecuritySummary?
}

/** External ports injected by `:app` into `:features:feature-analyzer`. */
data class AnalyzerDependencies(
    val wifiSource: AnalyzerWifiSource,
    val cellularSource: AnalyzerCellularSource,
    val bleSource: AnalyzerBleSource,
    val settingsSource: AnalyzerSettingsSource,
    val securityAuditor: AnalyzerSecurityAuditor? = null,
    val etsiBelgiumOnly: Boolean = true,
    val channelTargetWidthMhz: Int = 20
)

/** Typed navigation callbacks owned by `:app`. */
data class AnalyzerNavigationCallbacks(
    val onBack: () -> Unit = {},
    val onOpenWifiMonitor: () -> Unit = {},
    val onToggleFloatingHud: () -> Unit = {},
    val onOpenOverlaySettings: () -> Unit = {},
    val onOpenSettings: () -> Unit = {}
)

/** Immutable UDF state for the Analyzer feature. */
data class AnalyzerUiState(
    val activeTab: AnalyzerTab = AnalyzerTab.WIFI,
    val selectedBands: Set<RfBand> = DEFAULT_BANDS,
    val spectrumBand: RfBand = RfBand.GHZ_2_4,
    val sortMode: ApSortMode = ApSortMode.RSSI_DESC,
    val wifiSnapshot: WifiSpectrumSnapshot? = null,
    val sortedAps: List<ScannedAp> = emptyList(),
    val recommendation: BestChannelRecommendation? = null,
    val channelReport: BandChannelReport? = null,
    val rssiSeries: List<RssiSeriesEntry> = emptyList(),
    val securitySummary: AnalyzerSecuritySummary? = null,
    val cellularSnapshot: CellularSnapshot? = null,
    val bleSnapshot: BleScanSnapshot? = null,
    val isRefreshing: Boolean = false,
    val refreshCount: Int = 0,
    val floatingHudRunning: Boolean = false,
    val overlayPermissionGranted: Boolean = true,
    val degradedState: EngineState.Degraded? = null,
    val tabDegraded: Map<AnalyzerTab, EngineState.Degraded> = emptyMap()
) {
    companion object {
        val DEFAULT_BANDS: Set<RfBand> = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6)
    }
}

/** Safe route wrapper isolating Analyzer rendering inside [SafeFeatureHost]. */
@Composable
fun AnalyzerRoute(
    state: AnalyzerUiState,
    callbacks: AnalyzerNavigationCallbacks = AnalyzerNavigationCallbacks(),
    unifiLabels: Map<String, String> = emptyMap(),
    onTabSelected: (AnalyzerTab) -> Unit = {},
    onToggleBand: (RfBand) -> Unit = {},
    onSpectrumBandSelected: (RfBand) -> Unit = {},
    onCycleSort: () -> Unit = {},
    onRefresh: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    SafeFeatureHost(
        featureId = "feature-analyzer",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = onRefresh,
        modifier = modifier
    ) {
        AnalyzerScreen(
            state = state,
            callbacks = callbacks,
            unifiLabels = unifiLabels,
            onTabSelected = onTabSelected,
            onToggleBand = onToggleBand,
            onSpectrumBandSelected = onSpectrumBandSelected,
            onCycleSort = onCycleSort,
            onRefresh = onRefresh
        )
    }
}
