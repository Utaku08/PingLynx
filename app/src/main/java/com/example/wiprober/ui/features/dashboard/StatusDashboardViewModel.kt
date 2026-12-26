package com.example.wiprober.ui.features.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import com.example.wiprober.mapper.engine.radio.WifiStatusAndSpectrumEngine
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Computed rolling Router Stability snapshot (0..100%). */
data class DashboardStabilityState(
    val scorePct: Int = 0,
    val label: String = "En attente",
    val avgRttMs: Double? = null,
    val jitterMs: Double? = null,
    val rssiStdDevDb: Double? = null,
    val lossPct: Float = 0f
)

/**
 * Pure JVM calculator deriving Router Stability % from rolling gateway RTT samples,
 * jitter, packet loss, and RSSI variance. Zero heap churn inside the sample loop.
 */
object RouterStabilityCalculator {
    fun compute(
        pingSamplesMs: List<Double?>,
        rssiSamplesDbm: List<Int>,
        reportedLossPct: Float = 0f
    ): DashboardStabilityState {
        if (pingSamplesMs.isEmpty() && rssiSamplesDbm.isEmpty()) {
            return DashboardStabilityState()
        }

        // Ping RTT mean, jitter (mean abs diff), and observed loss
        var rttSum = 0.0
        var rttCount = 0
        var lostCount = 0
        var prevRtt = Double.NaN
        var jitterSum = 0.0
        var jitterCount = 0
        for (i in pingSamplesMs.indices) {
            val v = pingSamplesMs[i]
            if (v == null || !v.isFinite() || v < 0.0) {
                lostCount++
                prevRtt = Double.NaN
            } else {
                rttSum += v
                rttCount++
                if (prevRtt.isFinite()) {
                    jitterSum += abs(v - prevRtt)
                    jitterCount++
                }
                prevRtt = v
            }
        }
        val avgRtt = if (rttCount > 0) rttSum / rttCount else null
        val jitter = if (jitterCount > 0) jitterSum / jitterCount else null
        val sampleLossPct = if (pingSamplesMs.isNotEmpty()) (lostCount * 100f) / pingSamplesMs.size else 0f
        val lossPct = maxOf(sampleLossPct, reportedLossPct.coerceIn(0f, 100f))

        // RSSI standard deviation
        var rssiStdDev: Double? = null
        if (rssiSamplesDbm.size >= 2) {
            var rSum = 0.0
            for (i in rssiSamplesDbm.indices) rSum += rssiSamplesDbm[i]
            val mean = rSum / rssiSamplesDbm.size
            var varSum = 0.0
            for (i in rssiSamplesDbm.indices) {
                val d = rssiSamplesDbm[i] - mean
                varSum += d * d
            }
            rssiStdDev = sqrt(varSum / rssiSamplesDbm.size)
        }

        // Weighted penalty model anchored at 100%
        var score = 100.0
        score -= (lossPct * 1.4).coerceAtMost(55.0)
        if (avgRtt != null) {
            score -= ((avgRtt - 8.0).coerceAtLeast(0.0) * 0.35).coerceAtMost(20.0)
        }
        if (jitter != null) {
            score -= (jitter * 1.2).coerceAtMost(25.0)
        }
        if (rssiStdDev != null) {
            score -= ((rssiStdDev - 1.5).coerceAtLeast(0.0) * 3.0).coerceAtMost(20.0)
        }

        val pct = score.roundToInt().coerceIn(0, 100)
        val label = when {
            pct >= 88 -> "Excellent"
            pct >= 72 -> "Stable"
            pct >= 50 -> "Variable"
            else -> "Instable"
        }
        return DashboardStabilityState(
            scorePct = pct,
            label = label,
            avgRttMs = avgRtt,
            jitterMs = jitter,
            rssiStdDevDb = rssiStdDev,
            lossPct = lossPct
        )
    }
}

/** Immutable state for [StatusDashboardScreen]. */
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
    val statusMessage: String? = null
)

/**
 * UDF ViewModel powering the dual Simple/Pro Status dashboard,
 * rolling Router Stability % meter, and persisted customizable quick actions.
 */
class StatusDashboardViewModel(
    private val wifiEngine: WifiStatusAndSpectrumEngine,
    private val settingsRepo: MapperSettingsRepository
) : ViewModel() {

    private val _state = MutableStateFlow(StatusDashboardUiState())
    val state: StateFlow<StatusDashboardUiState> = _state.asStateFlow()
    private val pingRing = ArrayDeque<Double?>(MAX_HISTORY)
    private val rssiRing = ArrayDeque<Int>(MAX_HISTORY)

    init {
        viewModelScope.launch {
            settingsRepo.load()
            launch {
                settingsRepo.settings.collect { s ->
                    _state.update {
                        it.copy(
                            dashboardMode = s.dashboardMode,
                            pinnedQuickActions = s.pinnedQuickActions
                        )
                    }
                }
            }
            wifiEngine.observe(settingsRepo.settings).collect { snap ->
                applySnapshot(snap)
            }
        }
    }

    fun refreshNow() {
        viewModelScope.launch {
            val snap = wifiEngine.captureOnce(settingsRepo.load())
            applySnapshot(snap)
        }
    }

    fun setDashboardMode(mode: DashboardMode) {
        _state.update { it.copy(dashboardMode = mode) }
        viewModelScope.launch { settingsRepo.update { it.copy(dashboardMode = mode) } }
    }

    fun togglePinQuickAction(action: QuickActionId) {
        viewModelScope.launch {
            settingsRepo.update { cur ->
                val list = cur.pinnedQuickActions.toMutableList()
                if (action in list) {
                    if (list.size > 1) list.remove(action)
                } else {
                    list.add(action)
                }
                cur.copy(pinnedQuickActions = list)
            }
        }
    }

    fun moveQuickAction(action: QuickActionId, delta: Int) {
        if (delta == 0) return
        viewModelScope.launch {
            settingsRepo.update { cur ->
                val list = cur.pinnedQuickActions.toMutableList()
                val idx = list.indexOf(action)
                if (idx == -1) return@update cur
                val target = (idx + delta).coerceIn(0, list.lastIndex)
                if (target == idx) return@update cur
                list.removeAt(idx)
                list.add(target, action)
                cur.copy(pinnedQuickActions = list)
            }
        }
    }

    private fun applySnapshot(snap: WifiSpectrumSnapshot) {
        val link = snap.activeLink
        if (link != null) {
            val pingSample = if (link.gatewayProbe.reachable) link.gatewayProbe.rttMs else null
            if (pingRing.size >= MAX_HISTORY) pingRing.removeFirst()
            pingRing.addLast(pingSample)
            if (rssiRing.size >= MAX_HISTORY) rssiRing.removeFirst()
            rssiRing.addLast(link.rssiDbm)
        } else {
            pingRing.clear()
            rssiRing.clear()
        }
        val pingList = pingRing.toList()
        val rssiList = rssiRing.toList()
        val stability = RouterStabilityCalculator.compute(
            pingSamplesMs = pingList,
            rssiSamplesDbm = rssiList,
            reportedLossPct = link?.gatewayProbe?.packetLossPct ?: 0f
        )
        _state.update {
            it.copy(
                snapshot = snap,
                pingHistoryMs = pingList,
                rssiHistoryDbm = rssiList,
                stability = stability,
                wifiEnabled = snap.wifiEnabled,
                hasPermission = snap.hasPermission,
                isLoading = false,
                statusMessage = resolveStatusMessage(snap)
            )
        }
    }

    private fun resolveStatusMessage(snap: WifiSpectrumSnapshot): String? = when {
        !snap.hasPermission -> "Permission localisation requise pour lire le Wi-Fi"
        !snap.wifiEnabled -> "Wi-Fi désactivé"
        snap.activeLink == null -> "Non connecté à un réseau Wi-Fi"
        else -> null
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return StatusDashboardViewModel(
                WifiStatusAndSpectrumEngine(app),
                MapperSettingsRepository(app)
            ) as T
        }
    }

    companion object {
        private const val MAX_HISTORY = 24
    }
}
