package io.pinglynx.feature.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.radio.WifiRadioEngine
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * UDF ViewModel powering the dual Simple/Pro Status dashboard,
 * rolling Router Stability % meter, and persisted customizable quick actions.
 */
class DashboardViewModel(
    private val wifiSource: DashboardWifiSource,
    private val settingsRepo: MapperSettingsRepository,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    externalScope: CoroutineScope? = null
) : ViewModel() {

    private val ownScope: SafeCoroutineScope? = if (externalScope == null) {
        SafeCoroutineScope(
            tag = TAG,
            dispatcher = dispatcher,
            parentJob = viewModelScope.coroutineContext[Job],
            onError = ::handleError
        )
    } else {
        null
    }
    private val scope: CoroutineScope = externalScope ?: checkNotNull(ownScope)

    private val _state = MutableStateFlow(StatusDashboardUiState())
    val state: StateFlow<StatusDashboardUiState> = _state.asStateFlow()
    private val pingRing = ArrayDeque<Double?>(MAX_HISTORY)
    private val rssiRing = ArrayDeque<Int>(MAX_HISTORY)

    init {
        launchSafe {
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
            wifiSource.observe(settingsRepo.settings).collect { snap ->
                applySnapshot(snap)
            }
        }
    }

    fun refreshNow() {
        launchSafe {
            val snap = wifiSource.captureOnce(settingsRepo.load())
            applySnapshot(snap)
        }
    }

    fun setDashboardMode(mode: DashboardMode) {
        _state.update { it.copy(dashboardMode = mode) }
        launchSafe { settingsRepo.update { it.copy(dashboardMode = mode) } }
    }

    fun togglePinQuickAction(action: QuickActionId) {
        launchSafe {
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
        launchSafe {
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

    override fun onCleared() {
        ownScope?.close()
        super.onCleared()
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
        val stability = DashboardStabilityCalculator.compute(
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
                statusMessage = resolveStatusMessage(snap),
                degradedState = null
            )
        }
    }

    private fun resolveStatusMessage(snap: WifiSpectrumSnapshot): String? = when {
        !snap.hasPermission -> "Permission localisation requise pour lire le Wi-Fi"
        !snap.wifiEnabled -> "Wi-Fi désactivé"
        snap.activeLink == null -> "Non connecté à un réseau Wi-Fi"
        else -> null
    }

    private fun handleError(error: Throwable) {
        if (error is CancellationException) return
        _state.update {
            it.copy(
                isLoading = false,
                degradedState = EngineState.Degraded(
                    code = DegradeCode.INTERNAL_ERROR,
                    reason = error.message ?: "Erreur interne du tableau de bord"
                )
            )
        }
    }

    private fun launchSafe(block: suspend CoroutineScope.() -> Unit) {
        val safe = ownScope
        if (safe != null) {
            safe.launchSafe(block = block)
        } else {
            scope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    handleError(error)
                }
            }
        }
    }

    private class EngineDashboardWifiSource(
        private val engine: WifiRadioEngine
    ) : DashboardWifiSource {
        override fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot> =
            engine.observe(settingsFlow)

        override suspend fun captureOnce(settings: MapperSettings): WifiSpectrumSnapshot =
            engine.captureOnce(settings)
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return DashboardViewModel(
                wifiSource = EngineDashboardWifiSource(WifiRadioEngine(app)),
                settingsRepo = MapperSettingsRepository(app)
            ) as T
        }
    }

    companion object {
        private const val TAG = "DashboardViewModel"
        private const val MAX_HISTORY = 24
    }
}
