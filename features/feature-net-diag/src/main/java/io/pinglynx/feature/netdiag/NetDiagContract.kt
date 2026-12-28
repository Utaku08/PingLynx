package io.pinglynx.feature.netdiag

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.ui.SafeFeatureHost
import com.example.wiprober.engine.network.DnsQueryResult
import com.example.wiprober.engine.network.DnsRecordType
import com.example.wiprober.engine.network.PingProgress
import com.example.wiprober.engine.network.RdapLookupResult
import com.example.wiprober.engine.network.TracerouteHop
import com.example.wiprober.engine.tools.AutomationRunLog
import com.example.wiprober.engine.tools.AutomationTaskConfig
import com.example.wiprober.engine.tools.DataUsageSnapshot
import com.example.wiprober.engine.tools.MonitoredSite
import com.example.wiprober.engine.tools.SiteCheckSample
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.Flow

/** Selectable lookup mode in the DNS / RDAP screen. */
enum class DnsRdapMode(val label: String) {
    DNS("DNS"),
    RDAP("RDAP / WHOIS")
}

/** Injectable JVM-testable port for ICMP/TCP Ping probes. */
interface PingPort {
    fun runPing(host: String, count: Int, timeoutMs: Int): Flow<PingProgress>
}

/** Injectable JVM-testable port for Traceroute hop streams. */
interface TraceroutePort {
    fun runTraceroute(host: String, maxHops: Int, timeoutMs: Int): Flow<TracerouteHop>
}

/** Injectable JVM-testable port for pure-Kotlin DNS wire queries and RDAP lookups. */
interface DnsRdapPort {
    suspend fun queryDns(
        query: String,
        recordType: DnsRecordType,
        server: String?,
        forceTcp: Boolean,
        timeoutMs: Int
    ): DnsQueryResult

    suspend fun queryRdap(
        query: String,
        allowOnline: Boolean
    ): RdapLookupResult
}

/** Injectable JVM-testable port for Sites Monitor persistence and active probes. */
interface SitesMonitorPort {
    fun observeSites(): Flow<List<MonitoredSite>>
    suspend fun upsertSite(site: MonitoredSite): Long
    suspend fun deleteSite(siteId: Long)
    suspend fun probeSite(site: MonitoredSite, timeoutMs: Int): SiteCheckSample
    suspend fun recordSample(sample: SiteCheckSample): MonitoredSite?
}

/** Injectable JVM-testable port for OS Data Usage snapshots (zero Android UI intent here). */
interface DataUsagePort {
    suspend fun queryUsage(): DataUsageSnapshot
}

/** Injectable JVM-testable port for background Automation tasks and run logs. */
interface AutomationsPort {
    fun observeTasks(): Flow<List<AutomationTaskConfig>>
    suspend fun upsertTask(task: AutomationTaskConfig)
    suspend fun deleteTask(taskId: String)
    suspend fun getRunLogs(taskId: String? = null, limit: Int = 50): List<AutomationRunLog>
    fun scheduleTask(task: AutomationTaskConfig)
    fun cancelTask(taskId: String)
}

/** Aggregated dependencies injected by `:app` (zero `:core:core-storage` leak into feature). */
data class NetDiagDependencies(
    val ping: PingPort,
    val traceroute: TraceroutePort,
    val dnsRdap: DnsRdapPort,
    val sitesMonitor: SitesMonitorPort,
    val dataUsage: DataUsagePort,
    val automations: AutomationsPort,
    val settingsProvider: () -> MapperSettings = { MapperSettings() }
)

/** App-owned typed navigation callbacks (zero `:features:* -> :features:*` coupling). */
data class NetDiagNavigationCallbacks(
    val onBack: () -> Unit = {},
    val onOpenUsageAccessSettings: () -> Unit = {},
    val onOpenSettings: (() -> Unit)? = null
)

/** Immutable UDF state for Ping diagnostics. */
data class PingUiState(
    val host: String = "",
    val count: Int = 4,
    val isRunning: Boolean = false,
    val progress: PingProgress? = null,
    val lastError: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Immutable UDF state for Traceroute diagnostics. */
data class TracerouteUiState(
    val host: String = "",
    val maxHops: Int = 20,
    val isRunning: Boolean = false,
    val hops: List<TracerouteHop> = emptyList(),
    val lastError: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Immutable UDF state for DNS / RDAP diagnostics. */
data class DnsRdapUiState(
    val query: String = "",
    val defaultDns: String = "",
    val mode: DnsRdapMode = DnsRdapMode.DNS,
    val recordType: DnsRecordType = DnsRecordType.A,
    val forceTcp: Boolean = false,
    val allowOnlineRdap: Boolean = false,
    val busy: Boolean = false,
    val dnsResult: DnsQueryResult? = null,
    val rdapResult: RdapLookupResult? = null,
    val lastError: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Immutable UDF state for Sites Monitor & Data Usage. */
data class SitesMonitorUiState(
    val showDataUsageFirst: Boolean = false,
    val sites: List<MonitoredSite> = emptyList(),
    val checkingAll: Boolean = false,
    val usageSnapshot: DataUsageSnapshot? = null,
    val lastError: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Immutable UDF state for background Automations. */
data class AutomationsUiState(
    val tasks: List<AutomationTaskConfig> = emptyList(),
    val logs: List<AutomationRunLog> = emptyList(),
    val lastError: String? = null,
    val degradedState: EngineState.Degraded? = null
)

/** Safe feature route for Ping diagnostics. */
@Composable
fun PingRoute(
    dependencies: NetDiagDependencies,
    callbacks: NetDiagNavigationCallbacks = NetDiagNavigationCallbacks(),
    initialHost: String = "",
    modifier: Modifier = Modifier
) {
    val controller = remember(dependencies.ping, initialHost) {
        PingController(
            port = dependencies.ping,
            settingsProvider = dependencies.settingsProvider,
            initialHost = initialHost
        )
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = "feature-net-diag:ping",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = controller::start,
        modifier = modifier
    ) {
        PingScreen(
            state = state,
            onHostChange = controller::setHost,
            onCountChange = controller::setCount,
            onStart = controller::start,
            onStop = controller::stop,
            onBack = {
                controller.stop()
                callbacks.onBack()
            }
        )
    }
}

/** Safe feature route for Traceroute diagnostics. */
@Composable
fun TracerouteRoute(
    dependencies: NetDiagDependencies,
    callbacks: NetDiagNavigationCallbacks = NetDiagNavigationCallbacks(),
    initialHost: String = "",
    modifier: Modifier = Modifier
) {
    val controller = remember(dependencies.traceroute, initialHost) {
        TracerouteController(
            port = dependencies.traceroute,
            settingsProvider = dependencies.settingsProvider,
            initialHost = initialHost
        )
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = "feature-net-diag:traceroute",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = controller::start,
        modifier = modifier
    ) {
        TracerouteScreen(
            state = state,
            onHostChange = controller::setHost,
            onMaxHopsChange = controller::setMaxHops,
            onStart = controller::start,
            onStop = controller::stop,
            onBack = {
                controller.stop()
                callbacks.onBack()
            }
        )
    }
}

/** Safe feature route for DNS & RDAP diagnostics. */
@Composable
fun DnsRdapRoute(
    dependencies: NetDiagDependencies,
    callbacks: NetDiagNavigationCallbacks = NetDiagNavigationCallbacks(),
    initialQuery: String = "",
    defaultDns: String = "",
    modifier: Modifier = Modifier
) {
    val controller = remember(dependencies.dnsRdap, initialQuery, defaultDns) {
        DnsRdapController(
            port = dependencies.dnsRdap,
            settingsProvider = dependencies.settingsProvider,
            initialQuery = initialQuery,
            defaultDns = defaultDns
        )
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = "feature-net-diag:dns-rdap",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = controller::runQuery,
        modifier = modifier
    ) {
        DnsRdapScreen(
            state = state,
            onQueryChange = controller::setQuery,
            onModeChange = controller::setMode,
            onRecordTypeChange = controller::setRecordType,
            onForceTcpChange = controller::setForceTcp,
            onAllowOnlineRdapChange = controller::setAllowOnlineRdap,
            onRunQuery = controller::runQuery,
            onBack = callbacks.onBack
        )
    }
}

/** Safe feature route for Sites Uptime Monitor & Data Usage summary. */
@Composable
fun SitesMonitorRoute(
    dependencies: NetDiagDependencies,
    callbacks: NetDiagNavigationCallbacks = NetDiagNavigationCallbacks(),
    showDataUsageFirst: Boolean = false,
    onSchedulePeriodic: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val controller = remember(dependencies.sitesMonitor, dependencies.dataUsage, showDataUsageFirst) {
        SitesMonitorController(
            sitesPort = dependencies.sitesMonitor,
            dataUsagePort = dependencies.dataUsage,
            settingsProvider = dependencies.settingsProvider,
            showDataUsageFirst = showDataUsageFirst
        )
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(controller) { controller.refreshUsage() }
    val state by controller.state.collectAsStateWithLifecycle()

    SafeFeatureHost(
        featureId = "feature-net-diag:sites-monitor",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = controller::refreshUsage,
        modifier = modifier
    ) {
        SitesMonitorScreen(
            state = state,
            onBack = callbacks.onBack,
            onAddSite = controller::addSite,
            onDeleteSite = controller::removeSite,
            onProbeSite = controller::probeSite,
            onProbeAll = controller::probeAll,
            onSchedulePeriodic = onSchedulePeriodic,
            onRefreshUsage = controller::refreshUsage,
            onOpenUsageAccessSettings = callbacks.onOpenUsageAccessSettings
        )
    }
}

/** Safe feature route for WorkManager background Automations. */
@Composable
fun AutomationsRoute(
    dependencies: NetDiagDependencies,
    callbacks: NetDiagNavigationCallbacks = NetDiagNavigationCallbacks(),
    onRunOnceNow: (AutomationTaskConfig) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val controller = remember(dependencies.automations) {
        AutomationsController(port = dependencies.automations)
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(controller, state.tasks) { controller.refreshLogs(limit = 20) }

    SafeFeatureHost(
        featureId = "feature-net-diag:automations",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = { controller.refreshLogs(limit = 20) },
        modifier = modifier
    ) {
        AutomationsScreen(
            state = state,
            onBack = callbacks.onBack,
            onUpsertTask = controller::upsertTask,
            onToggleTask = controller::toggleTask,
            onDeleteTask = controller::deleteTask,
            onRunOnceNow = onRunOnceNow
        )
    }
}
