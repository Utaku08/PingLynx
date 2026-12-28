package io.pinglynx.feature.netdiag

import com.example.wiprober.core.engine.EngineState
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
