package io.pinglynx.feature.speedtest

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.engine.network.SpeedtestPhase
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Stateful controller for WAN Speedtest & LAN `iperf3` backed by an injectable
 * [SpeedtestDependencies] and managed [SafeCoroutineScope] (`SupervisorJob`).
 */
class SpeedtestViewModel(
    private val dependencies: SpeedtestDependencies,
    initialSettings: MapperSettings = MapperSettings(),
    ssid: String = "",
    bssid: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val historyLimit: Int = 6
) : ViewModel() {

    private val scope = SafeCoroutineScope("SpeedtestViewModel", dispatcher) { error ->
        _uiState.update {
            it.copy(
                isRunning = false,
                lastError = error.message ?: "Speedtest failed",
                degradedState = EngineState.Degraded(
                    code = DegradeCode.INTERNAL_ERROR,
                    reason = error.message ?: "Speedtest failed",
                    recoverable = true
                )
            )
        }
    }

    private val _uiState = MutableStateFlow(
        SpeedtestUiState(
            lanHost = initialSettings.iperf3Host,
            ssid = ssid,
            bssid = bssid,
            settings = initialSettings
        )
    )
    val uiState: StateFlow<SpeedtestUiState> = _uiState.asStateFlow()

    private var activeRunJob: Job? = null
    private var historyJob: Job? = null
    private var lanHostTouched: Boolean = false

    init {
        historyJob = scope.launchSafe {
            dependencies.observeHistory(historyLimit).collect { records ->
                _uiState.update { it.copy(history = records) }
            }
        }
    }

    fun updateContext(settings: MapperSettings, ssid: String, bssid: String) {
        _uiState.update { cur ->
            val nextHost = if (!lanHostTouched && !cur.isRunning) settings.iperf3Host else cur.lanHost
            cur.copy(settings = settings, ssid = ssid, bssid = bssid, lanHost = nextHost)
        }
    }

    fun selectMode(mode: SpeedtestMode) {
        _uiState.update { cur ->
            if (cur.isRunning) cur else cur.copy(mode = mode, lastError = null, degradedState = null, isOffline = false)
        }
    }

    fun updateLanHost(host: String) {
        if (_uiState.value.isRunning) return
        lanHostTouched = true
        _uiState.update { it.copy(lanHost = host) }
    }

    fun startTest() {
        cancelTest()
        val snapshot = _uiState.value
        val hostOverride = snapshot.lanHost.trim().ifBlank { null }

        _uiState.update {
            it.copy(
                isRunning = true,
                progress = null,
                lastError = null,
                isOffline = false,
                degradedState = null
            )
        }

        val job = scope.launchSafe(
            onFailure = { error -> handleFailure(error.message ?: "Speedtest failed") }
        ) {
            dependencies.runTest(
                mode = snapshot.mode,
                settings = snapshot.settings,
                ssid = snapshot.ssid,
                bssid = snapshot.bssid,
                lanHostOverride = hostOverride
            ).collect { ev ->
                handleProgress(ev, snapshot.ssid, snapshot.bssid)
            }
        }
        activeRunJob = job
        job.invokeOnCompletion { cause ->
            if (activeRunJob === job) {
                activeRunJob = null
                if (cause is CancellationException) {
                    _uiState.update { it.copy(isRunning = false) }
                } else {
                    _uiState.update { it.copy(isRunning = false) }
                }
            }
        }
    }

    fun cancelTest() {
        val job = activeRunJob
        activeRunJob = null
        job?.cancel()
        if (_uiState.value.isRunning) {
            _uiState.update { it.copy(isRunning = false) }
        }
    }

    fun formatShareText(record: SpeedtestRecord): String =
        dependencies.formatShareText(record)

    fun deleteHistoryItem(id: Long) {
        scope.launchSafe {
            dependencies.deleteHistoryItem(id)
        }
    }

    private suspend fun handleProgress(ev: SpeedtestProgress, ssid: String, bssid: String) {
        when (ev.phase) {
            SpeedtestPhase.DONE -> {
                val saved = ev.savedRecord ?: run {
                    val record = SpeedtestRecord(
                        mode = ev.mode,
                        downloadMbps = ev.downloadMbps,
                        uploadMbps = ev.uploadMbps,
                        pingMs = ev.pingMs,
                        jitterMs = ev.jitterMs,
                        ssid = ssid,
                        bssid = bssid,
                        targetHost = ev.targetLabel
                    )
                    val id = dependencies.saveResult(record)
                    if (id >= 0L) record.copy(id = id) else record
                }
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        progress = ev.copy(savedRecord = saved),
                        lastError = null,
                        isOffline = false,
                        degradedState = null
                    )
                }
            }
            SpeedtestPhase.FAILED -> {
                val message = ev.error?.takeIf { it.isNotBlank() } ?: "Speedtest failed"
                _uiState.update { it.copy(progress = ev) }
                handleFailure(message)
            }
            else -> {
                _uiState.update { it.copy(progress = ev) }
            }
        }
    }

    private fun handleFailure(message: String) {
        val offline = isOfflineError(message)
        val timeout = isTimeoutError(message)
        val degraded = if (offline || timeout) {
            EngineState.Degraded(
                code = DegradeCode.IO_ERROR,
                reason = message,
                recoverable = true
            )
        } else {
            null
        }
        _uiState.update {
            it.copy(
                isRunning = false,
                lastError = message,
                isOffline = offline,
                degradedState = degraded
            )
        }
    }

    override fun onCleared() {
        cancelTest()
        historyJob?.cancel()
        historyJob = null
        scope.close()
        super.onCleared()
    }

    companion object {
        private val OFFLINE_TOKENS = listOf(
            "offline",
            "unknownhost",
            "unknown host",
            "unreachable",
            "no route",
            "enetunreach",
            "enotconn",
            "failed to connect",
            "unable to resolve"
        )

        private val TIMEOUT_TOKENS = listOf(
            "timeout",
            "timed out",
            "etimedout"
        )

        internal fun isOfflineError(message: String): Boolean {
            val lower = message.lowercase()
            return OFFLINE_TOKENS.any { lower.contains(it) }
        }

        internal fun isTimeoutError(message: String): Boolean {
            val lower = message.lowercase()
            return TIMEOUT_TOKENS.any { lower.contains(it) }
        }

        /** Zero-reflection factory creating [AndroidSpeedtestDependencies] outside `@Composable`. */
        fun factory(
            context: Context,
            initialSettings: MapperSettings = MapperSettings(),
            ssid: String = "",
            bssid: String = ""
        ): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(SpeedtestViewModel::class.java)) {
                        "Unsupported ViewModel class: ${modelClass.name}"
                    }
                    return SpeedtestViewModel(
                        dependencies = AndroidSpeedtestDependencies(appContext),
                        initialSettings = initialSettings,
                        ssid = ssid,
                        bssid = bssid
                    ) as T
                }
            }
        }
    }
}
