package com.example.wiprober.ui.features.analyzer

import android.content.Context
import android.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BestChannelRecommendation
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.BleScannerEngine
import com.example.wiprober.mapper.engine.radio.CellularEngine
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import com.example.wiprober.mapper.engine.radio.WifiStatusAndSpectrumEngine
import com.example.wiprober.ui.components.RssiSeriesEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Top-level segmented tabs in [AnalyzerScreen]. */
enum class AnalyzerTab(val label: String) {
    WIFI("Wi-Fi"), SPECTRUM("Spectre"), CELLULAR("Cellulaire"), BLE("BLE")
}

/** AP list sort options. */
enum class ApSortMode(val label: String) {
    RSSI_DESC("RSSI"), SSID_ASC("SSID"), CHANNEL_ASC("Canal"), VENDOR_ASC("Vendeur")
}

/** Immutable UDF state for [AnalyzerScreen]. */
data class AnalyzerUiState(
    val activeTab: AnalyzerTab = AnalyzerTab.WIFI,
    val selectedBands: Set<RfBand> = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6),
    val spectrumBand: RfBand = RfBand.GHZ_2_4,
    val sortMode: ApSortMode = ApSortMode.RSSI_DESC,
    val wifiSnapshot: WifiSpectrumSnapshot? = null,
    val sortedAps: List<ScannedAp> = emptyList(),
    val recommendation: BestChannelRecommendation? = null,
    val rssiSeries: List<RssiSeriesEntry> = emptyList(),
    val cellularSnapshot: CellularSnapshot? = null,
    val bleSnapshot: BleScanSnapshot? = null
)

/**
 * UDF ViewModel unifying [WifiStatusAndSpectrumEngine], [CellularEngine], and [BleScannerEngine]
 * for the segmented Analyzer screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnalyzerViewModel(
    private val wifiEngine: WifiStatusAndSpectrumEngine,
    private val cellularEngine: CellularEngine,
    val bleEngine: BleScannerEngine,
    val settingsRepo: MapperSettingsRepository
) : ViewModel() {

    private val _state = MutableStateFlow(AnalyzerUiState())
    val state: StateFlow<AnalyzerUiState> = _state.asStateFlow()

    private val seriesColors = intArrayOf(
        Color.rgb(34, 211, 238), Color.rgb(52, 211, 153), Color.rgb(251, 191, 36),
        Color.rgb(244, 114, 182), Color.rgb(129, 140, 248), Color.rgb(251, 146, 60),
        Color.rgb(163, 230, 53), Color.rgb(248, 113, 113)
    )
    private val rssiHistory = LinkedHashMap<String, Pair<String, ArrayDeque<Float>>>()

    init {
        viewModelScope.launch {
            settingsRepo.load()
            launch {
                wifiEngine.observe(settingsRepo.settings).collect { snap ->
                    updateRssiHistory(snap.accessPoints)
                    _state.update { cur ->
                        val filtered = sortAps(snap.accessPoints.filter { it.band in cur.selectedBands }, cur.sortMode)
                        cur.copy(
                            wifiSnapshot = snap,
                            sortedAps = filtered,
                            recommendation = snap.recommendations[cur.spectrumBand],
                            rssiSeries = buildSeriesEntries()
                        )
                    }
                }
            }
            launch {
                cellularEngine.observe(settingsRepo.settings).collect { cellSnap ->
                    _state.update { it.copy(cellularSnapshot = cellSnap) }
                }
            }
            launch {
                _state.map { it.activeTab == AnalyzerTab.BLE }
                    .distinctUntilChanged()
                    .flatMapLatest { active ->
                        if (active) bleEngine.observe(settingsRepo.settings) else emptyFlow()
                    }
                    .collect { bleSnap -> onBleSnapshot(bleSnap) }
            }
        }
    }

    fun onBleSnapshot(snapshot: BleScanSnapshot) {
        _state.update { it.copy(bleSnapshot = snapshot) }
    }

    fun selectTab(tab: AnalyzerTab) {
        _state.update { it.copy(activeTab = tab) }
    }

    fun toggleBand(band: RfBand) {
        _state.update { cur ->
            val next = if (band in cur.selectedBands && cur.selectedBands.size > 1) cur.selectedBands - band
            else cur.selectedBands + band
            val specBand = if (cur.spectrumBand in next) cur.spectrumBand else next.first()
            val aps = sortAps(cur.wifiSnapshot?.accessPoints.orEmpty().filter { it.band in next }, cur.sortMode)
            cur.copy(
                selectedBands = next,
                spectrumBand = specBand,
                sortedAps = aps,
                recommendation = cur.wifiSnapshot?.recommendations?.get(specBand)
            )
        }
    }

    fun selectSpectrumBand(band: RfBand) {
        _state.update { cur ->
            cur.copy(spectrumBand = band, recommendation = cur.wifiSnapshot?.recommendations?.get(band))
        }
    }

    fun cycleSortMode() {
        val values = ApSortMode.entries
        _state.update { cur ->
            val next = values[(cur.sortMode.ordinal + 1) % values.size]
            val aps = sortAps(cur.wifiSnapshot?.accessPoints.orEmpty().filter { it.band in cur.selectedBands }, next)
            cur.copy(sortMode = next, sortedAps = aps)
        }
    }

    private fun sortAps(aps: List<ScannedAp>, mode: ApSortMode): List<ScannedAp> = when (mode) {
        ApSortMode.RSSI_DESC -> aps.sortedWith(compareByDescending<ScannedAp> { it.rssiDbm }.thenBy { it.bssid })
        ApSortMode.SSID_ASC -> aps.sortedWith(compareBy<ScannedAp> { it.ssid.lowercase() }.thenByDescending { it.rssiDbm })
        ApSortMode.CHANNEL_ASC -> aps.sortedWith(compareBy<ScannedAp> { it.channel ?: 999 }.thenByDescending { it.rssiDbm })
        ApSortMode.VENDOR_ASC -> aps.sortedWith(compareBy<ScannedAp> { (it.vendor ?: "zzz").lowercase() }.thenByDescending { it.rssiDbm })
    }

    private fun updateRssiHistory(aps: List<ScannedAp>) {
        val top = aps.take(MAX_SERIES)
        val seen = HashSet<String>(top.size)
        for (ap in top) {
            seen.add(ap.bssid)
            val entry = rssiHistory.getOrPut(ap.bssid) { ap.ssid.ifEmpty { ap.bssid } to ArrayDeque(MAX_POINTS) }
            val ring = entry.second
            if (ring.size >= MAX_POINTS) ring.removeFirst()
            ring.addLast(ap.rssiDbm.toFloat())
        }
        val iter = rssiHistory.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.key !in seen) {
                val ring = e.value.second
                if (ring.size >= MAX_POINTS) ring.removeFirst()
                ring.addLast(Float.NaN)
                if (ring.all { it.isNaN() }) iter.remove()
            }
        }
    }

    private fun buildSeriesEntries(): List<RssiSeriesEntry> =
        rssiHistory.entries.take(MAX_SERIES).mapIndexed { idx, (bssid, pair) ->
            RssiSeriesEntry(bssid, pair.first, seriesColors[idx % seriesColors.size], pair.second.toFloatArray())
        }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return AnalyzerViewModel(
                WifiStatusAndSpectrumEngine(app),
                CellularEngine(app),
                BleScannerEngine(app),
                MapperSettingsRepository(app)
            ) as T
        }
    }

    companion object {
        private const val MAX_SERIES = 8
        private const val MAX_POINTS = 60
    }
}
