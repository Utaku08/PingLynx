package io.pinglynx.feature.analyzer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * UDF ViewModel unifying Wi-Fi, spectrum rating, cellular, BLE, and optional security auditing
 * through injected ports with per-tab error isolation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnalyzerViewModel(
    private val deps: AnalyzerDependencies,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _state = MutableStateFlow(AnalyzerUiState())
    val state: StateFlow<AnalyzerUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<AnalyzerEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<AnalyzerEvent> = _events.asSharedFlow()

    private val safeScope = SafeCoroutineScope(
        tag = TAG,
        dispatcher = dispatcher,
        onError = { error -> setGlobalDegraded(error) }
    )

    private val rssiHistory = LinkedHashMap<String, Pair<String, ArrayDeque<Float>>>()
    private var observationJob: Job? = null

    init {
        startObservers()
    }

    fun refresh() {
        _state.update { it.copy(isRefreshing = true, refreshCount = it.refreshCount + 1) }
        _events.tryEmit(AnalyzerEvent.ShowMessage("Actualisation demandée"))
        startObservers()
        _state.update { it.copy(isRefreshing = false) }
    }

    fun onBleSnapshot(snapshot: BleScanSnapshot) {
        _state.update { cur ->
            cur.copy(
                bleSnapshot = snapshot,
                tabDegraded = cur.tabDegraded - AnalyzerTab.BLE
            )
        }
    }

    fun selectTab(tab: AnalyzerTab) {
        _state.update { it.copy(activeTab = tab) }
    }

    fun toggleBand(band: RfBand) {
        _state.update { cur ->
            val next = if (band in cur.selectedBands && cur.selectedBands.size > 1) {
                cur.selectedBands - band
            } else {
                cur.selectedBands + band
            }
            val specBand = if (cur.spectrumBand in next) cur.spectrumBand else next.first()
            val allAps = cur.wifiSnapshot?.accessPoints.orEmpty()
            val filtered = sortAps(allAps.filter { it.band in next }, cur.sortMode)
            cur.copy(
                selectedBands = next,
                spectrumBand = specBand,
                sortedAps = filtered,
                recommendation = cur.wifiSnapshot?.recommendations?.get(specBand),
                channelReport = computeChannelReport(specBand, allAps)
            )
        }
    }

    fun selectSpectrumBand(band: RfBand) {
        _state.update { cur ->
            val allAps = cur.wifiSnapshot?.accessPoints.orEmpty()
            cur.copy(
                spectrumBand = band,
                recommendation = cur.wifiSnapshot?.recommendations?.get(band),
                channelReport = computeChannelReport(band, allAps)
            )
        }
    }

    fun cycleSortMode() {
        val values = ApSortMode.entries
        _state.update { cur ->
            val next = values[(cur.sortMode.ordinal + 1) % values.size]
            val aps = sortAps(
                cur.wifiSnapshot?.accessPoints.orEmpty().filter { it.band in cur.selectedBands },
                next
            )
            cur.copy(sortMode = next, sortedAps = aps)
        }
    }

    override fun onCleared() {
        observationJob?.cancel()
        safeScope.close()
        super.onCleared()
    }

    private fun startObservers() {
        observationJob?.cancel()
        observationJob = safeScope.launchSafe(
            onFailure = { error -> setGlobalDegraded(error) }
        ) {
            deps.settingsSource.load()
            _state.update { it.copy(degradedState = null) }

            launch {
                deps.wifiSource.observe(deps.settingsSource.settings)
                    .catch { error -> handleTabError(AnalyzerTab.WIFI, error) }
                    .collect { snap -> onWifiSnapshot(snap) }
            }

            launch {
                deps.cellularSource.observe(deps.settingsSource.settings)
                    .catch { error -> handleTabError(AnalyzerTab.CELLULAR, error) }
                    .collect { cellSnap ->
                        _state.update { cur ->
                            cur.copy(
                                cellularSnapshot = cellSnap,
                                tabDegraded = cur.tabDegraded - AnalyzerTab.CELLULAR
                            )
                        }
                    }
            }

            launch {
                _state.map { it.activeTab == AnalyzerTab.BLE }
                    .distinctUntilChanged()
                    .flatMapLatest { active ->
                        if (active) {
                            deps.bleSource.observe(deps.settingsSource.settings)
                                .catch { error -> handleTabError(AnalyzerTab.BLE, error) }
                        } else {
                            emptyFlow()
                        }
                    }
                    .collect { bleSnap -> onBleSnapshot(bleSnap) }
            }
        }
    }

    private fun onWifiSnapshot(snap: WifiSpectrumSnapshot) {
        updateRssiHistory(snap.accessPoints)
        val security = runSecurityAudit(snap.accessPoints)
        _state.update { cur ->
            val filtered = sortAps(
                snap.accessPoints.filter { it.band in cur.selectedBands },
                cur.sortMode
            )
            val report = computeChannelReport(cur.spectrumBand, snap.accessPoints)
            cur.copy(
                wifiSnapshot = snap,
                sortedAps = filtered,
                recommendation = snap.recommendations[cur.spectrumBand],
                channelReport = report,
                rssiSeries = buildSeriesEntries(),
                securitySummary = security,
                tabDegraded = cur.tabDegraded - AnalyzerTab.WIFI - AnalyzerTab.SPECTRUM
            )
        }
    }

    private fun computeChannelReport(band: RfBand, aps: List<ScannedAp>): BandChannelReport? {
        if (aps.isEmpty()) return null
        val result = runSafe {
            val observations = aps.filter { it.band == band }.map(ChannelApObservation::fromScannedAp)
            ChannelRatingEngine.rateBand(
                band = band,
                observations = observations,
                targetWidthMhz = deps.channelTargetWidthMhz,
                etsiBelgiumOnly = deps.etsiBelgiumOnly
            )
        }
        return when (result) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> {
                val degraded = EngineState.Degraded(
                    code = DegradeCode.INTERNAL_ERROR,
                    reason = result.message,
                    recoverable = true
                )
                _state.update { it.copy(tabDegraded = it.tabDegraded + (AnalyzerTab.SPECTRUM to degraded)) }
                _events.tryEmit(AnalyzerEvent.TabDegraded(AnalyzerTab.SPECTRUM, degraded))
                null
            }
        }
    }

    private fun runSecurityAudit(aps: List<ScannedAp>): AnalyzerSecuritySummary? {
        val auditor = deps.securityAuditor ?: return null
        return when (val result = runSafe { auditor.audit(aps) }) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> null
        }
    }

    private fun handleTabError(tab: AnalyzerTab, error: Throwable) {
        if (error is CancellationException) throw error
        val degraded = EngineState.Degraded(
            code = DegradeCode.INTERNAL_ERROR,
            reason = error.message ?: error::class.java.simpleName ?: "Erreur inconnue",
            recoverable = true
        )
        _state.update { cur ->
            cur.copy(tabDegraded = cur.tabDegraded + (tab to degraded))
        }
        _events.tryEmit(AnalyzerEvent.TabDegraded(tab, degraded))
    }

    private fun setGlobalDegraded(error: Throwable) {
        if (error is CancellationException) throw error
        _state.update { cur ->
            cur.copy(
                degradedState = EngineState.Degraded(
                    code = DegradeCode.INTERNAL_ERROR,
                    reason = error.message ?: error::class.java.simpleName ?: "Erreur globale",
                    recoverable = true
                ),
                isRefreshing = false
            )
        }
    }

    private fun sortAps(aps: List<ScannedAp>, mode: ApSortMode): List<ScannedAp> = when (mode) {
        ApSortMode.RSSI_DESC -> aps.sortedWith(
            compareByDescending<ScannedAp> { it.rssiDbm }.thenBy { it.bssid }
        )
        ApSortMode.SSID_ASC -> aps.sortedWith(
            compareBy<ScannedAp> { it.ssid.lowercase() }.thenByDescending { it.rssiDbm }
        )
        ApSortMode.CHANNEL_ASC -> aps.sortedWith(
            compareBy<ScannedAp> { it.channel ?: 999 }.thenByDescending { it.rssiDbm }
        )
        ApSortMode.VENDOR_ASC -> aps.sortedWith(
            compareBy<ScannedAp> { (it.vendor ?: "zzz").lowercase() }.thenByDescending { it.rssiDbm }
        )
    }

    private fun updateRssiHistory(aps: List<ScannedAp>) {
        val top = aps.take(MAX_SERIES)
        val seen = HashSet<String>(top.size)
        for (ap in top) {
            seen.add(ap.bssid)
            val entry = rssiHistory.getOrPut(ap.bssid) {
                ap.ssid.ifEmpty { ap.bssid } to ArrayDeque(MAX_POINTS)
            }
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
            RssiSeriesEntry(
                bssid = bssid,
                label = pair.first,
                colorArgb = AnalyzerPalette.SERIES_COLORS[idx % AnalyzerPalette.SERIES_COLORS.size],
                samplesDbm = pair.second.toList()
            )
        }

    companion object {
        private const val TAG = "AnalyzerViewModel"
        const val MAX_SERIES = 8
        const val MAX_POINTS = 60

        fun factory(
            deps: AnalyzerDependencies,
            dispatcher: CoroutineDispatcher = Dispatchers.Default
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AnalyzerViewModel(deps, dispatcher) as T
            }
        }
    }
}
