package io.pinglynx.feature.netdiag

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.tools.AutomationTaskConfig
import com.example.wiprober.engine.tools.MonitoredSite
import com.example.wiprober.engine.tools.UsageAccessStatus
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Pure-UDF controller for Sites Monitor and OS Data Usage snapshots. */
class SitesMonitorController(
    private val sitesPort: SitesMonitorPort,
    private val dataUsagePort: DataUsagePort,
    private val settingsProvider: () -> MapperSettings = { MapperSettings() },
    showDataUsageFirst: Boolean = false,
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : Closeable {

    private val scope = SafeCoroutineScope("NetDiag.SitesMonitor", dispatcher)
    private val _state = MutableStateFlow(SitesMonitorUiState(showDataUsageFirst = showDataUsageFirst))
    val state: StateFlow<SitesMonitorUiState> = _state.asStateFlow()

    init {
        scope.launchSafe {
            sitesPort.observeSites().collect { sites ->
                _state.update { it.copy(sites = sites) }
            }
        }
    }

    fun refreshUsage() {
        scope.launchSafe(
            onFailure = { error ->
                _state.update {
                    it.copy(
                        lastError = error.message ?: "Lecture Data Usage impossible",
                        degradedState = EngineState.Degraded(
                            code = DegradeCode.IO_ERROR,
                            reason = error.message ?: "Data usage error"
                        )
                    )
                }
            }
        ) {
            try {
                val snapshot = dataUsagePort.queryUsage()
                val degraded = if (snapshot.accessStatus == UsageAccessStatus.DENIED_NEEDS_SETTINGS) {
                    EngineState.Degraded(
                        code = DegradeCode.PERMISSION_DENIED,
                        reason = "PACKAGE_USAGE_STATS required for per-app data usage",
                        remediation = RemediationAction.OpenUsageAccessSettings
                    )
                } else {
                    null
                }
                _state.update { it.copy(usageSnapshot = snapshot, degradedState = degraded, lastError = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        }
    }

    fun addSite(site: MonitoredSite) {
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Ajout site échoué") } }
        ) {
            sitesPort.upsertSite(site)
        }
    }

    fun removeSite(siteId: Long) {
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Suppression site échouée") } }
        ) {
            sitesPort.deleteSite(siteId)
        }
    }

    fun probeSite(site: MonitoredSite) {
        val timeoutMs = settingsProvider().lanTimeoutMs.coerceIn(500, 15_000)
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Sonde site échouée") } }
        ) {
            val sample = sitesPort.probeSite(site, timeoutMs)
            sitesPort.recordSample(sample)
        }
    }

    fun probeAll() {
        val snapshot = _state.value.sites.filter { it.enabled }
        if (snapshot.isEmpty()) return
        val timeoutMs = settingsProvider().lanTimeoutMs.coerceIn(500, 15_000)
        _state.update { it.copy(checkingAll = true, lastError = null) }
        scope.launchSafe(
            onFailure = { error ->
                _state.update {
                    it.copy(
                        checkingAll = false,
                        lastError = error.message ?: "Vérification globale échouée"
                    )
                }
            }
        ) {
            try {
                for (site in snapshot) {
                    val sample = sitesPort.probeSite(site, timeoutMs)
                    sitesPort.recordSample(sample)
                }
            } finally {
                _state.update { it.copy(checkingAll = false) }
            }
        }
    }

    override fun close() {
        scope.close()
    }
}

/** Pure-UDF controller for background Automations and execution logs. */
class AutomationsController(
    private val port: AutomationsPort,
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) : Closeable {

    private val scope = SafeCoroutineScope("NetDiag.Automations", dispatcher)
    private val _state = MutableStateFlow(AutomationsUiState())
    val state: StateFlow<AutomationsUiState> = _state.asStateFlow()

    init {
        scope.launchSafe {
            port.observeTasks().collect { tasks ->
                _state.update { it.copy(tasks = tasks) }
            }
        }
    }

    fun refreshLogs(taskId: String? = null, limit: Int = 50) {
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Lecture logs impossible") } }
        ) {
            val logs = port.getRunLogs(taskId, limit)
            _state.update { it.copy(logs = logs, lastError = null) }
        }
    }

    fun upsertTask(task: AutomationTaskConfig) {
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Sauvegarde tâche échouée") } }
        ) {
            port.upsertTask(task)
            if (task.enabled) port.scheduleTask(task) else port.cancelTask(task.id)
        }
    }

    fun toggleTask(task: AutomationTaskConfig, enabled: Boolean) {
        upsertTask(task.copy(enabled = enabled))
    }

    fun deleteTask(taskId: String) {
        scope.launchSafe(
            onFailure = { error -> _state.update { it.copy(lastError = error.message ?: "Suppression tâche échouée") } }
        ) {
            port.cancelTask(taskId)
            port.deleteTask(taskId)
        }
    }

    override fun close() {
        scope.close()
    }
}
