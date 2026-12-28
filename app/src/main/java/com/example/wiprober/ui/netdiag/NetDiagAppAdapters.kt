package com.example.wiprober.ui.netdiag

import android.content.Context
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.network.DnsQueryResult
import com.example.wiprober.engine.network.DnsRdapEngine
import com.example.wiprober.engine.network.DnsRecordType
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.PingProgress
import com.example.wiprober.engine.network.RdapLookupResult
import com.example.wiprober.engine.network.TracerouteHop
import com.example.wiprober.engine.tools.AutomationRunLog
import com.example.wiprober.engine.tools.AutomationTaskConfig
import com.example.wiprober.engine.tools.AutomationTaskScheduler
import com.example.wiprober.engine.tools.DataUsageEngine
import com.example.wiprober.engine.tools.DataUsageSnapshot
import com.example.wiprober.engine.tools.MonitoredSite
import com.example.wiprober.engine.tools.SiteCheckSample
import com.example.wiprober.engine.tools.SiteUptimeProber
import com.example.wiprober.engine.tools.SitesMonitorWorker
import com.example.wiprober.engine.tools.SqliteAutomationTaskStore
import com.example.wiprober.engine.tools.SqliteSiteMonitorStore
import com.example.wiprober.mapper.engine.MapperSettings
import io.pinglynx.feature.netdiag.AutomationsPort
import io.pinglynx.feature.netdiag.DataUsagePort
import io.pinglynx.feature.netdiag.DnsRdapPort
import io.pinglynx.feature.netdiag.NetDiagDependencies
import io.pinglynx.feature.netdiag.PingPort
import io.pinglynx.feature.netdiag.SitesMonitorPort
import io.pinglynx.feature.netdiag.TraceroutePort
import kotlinx.coroutines.flow.Flow

/** Thin `:app` adapters bridging `:engines:engine-network` and `:core:core-storage` to `:features:feature-net-diag`. */
object NetDiagAppAdapters {

    fun createDependencies(
        context: Context,
        settingsProvider: () -> MapperSettings = { MapperSettings() }
    ): NetDiagDependencies {
        val app = context.applicationContext
        val db = AppDatabase.getInstance(app)
        val netTools = NetToolsEngine()
        val dnsRdapEngine = DnsRdapEngine(app)
        val siteStore = SqliteSiteMonitorStore(db)
        val siteProber = SiteUptimeProber()
        val dataUsageEngine = DataUsageEngine()
        val automationStore = SqliteAutomationTaskStore(db)

        return NetDiagDependencies(
            ping = object : PingPort {
                override fun runPing(host: String, count: Int, timeoutMs: Int): Flow<PingProgress> =
                    netTools.ping(host = host, count = count, timeoutMs = timeoutMs)
            },
            traceroute = object : TraceroutePort {
                override fun runTraceroute(host: String, maxHops: Int, timeoutMs: Int): Flow<TracerouteHop> =
                    netTools.traceroute(host = host, maxHops = maxHops, timeoutMs = timeoutMs)
            },
            dnsRdap = object : DnsRdapPort {
                override suspend fun queryDns(
                    query: String,
                    recordType: DnsRecordType,
                    server: String?,
                    forceTcp: Boolean,
                    timeoutMs: Int
                ): DnsQueryResult = dnsRdapEngine.query(
                    hostOrIp = query,
                    recordType = recordType,
                    customDnsServer = server,
                    timeoutMs = timeoutMs,
                    forceTcp = forceTcp
                )

                override suspend fun queryRdap(
                    query: String,
                    allowOnline: Boolean
                ): RdapLookupResult = dnsRdapEngine.lookupRdap(
                    query = query,
                    allowOnlineLookup = allowOnline
                )
            },
            sitesMonitor = object : SitesMonitorPort {
                override fun observeSites(): Flow<List<MonitoredSite>> = siteStore.observeSites()

                override suspend fun upsertSite(site: MonitoredSite): Long = siteStore.upsertSite(site)

                override suspend fun deleteSite(siteId: Long) = siteStore.deleteSite(siteId)

                override suspend fun probeSite(site: MonitoredSite, timeoutMs: Int): SiteCheckSample =
                    siteProber.check(site = site, timeoutMs = timeoutMs)

                override suspend fun recordSample(sample: SiteCheckSample): MonitoredSite? =
                    siteStore.recordSample(sample)
            },
            dataUsage = object : DataUsagePort {
                override suspend fun queryUsage(): DataUsageSnapshot = dataUsageEngine.queryUsage(app)
            },
            automations = object : AutomationsPort {
                override fun observeTasks(): Flow<List<AutomationTaskConfig>> = automationStore.observeTasks()

                override suspend fun upsertTask(task: AutomationTaskConfig) = automationStore.upsertTask(task)

                override suspend fun deleteTask(taskId: String) = automationStore.deleteTask(taskId)

                override suspend fun getRunLogs(taskId: String?, limit: Int): List<AutomationRunLog> =
                    automationStore.getRunLogs(taskId = taskId, limit = limit)

                override fun scheduleTask(task: AutomationTaskConfig) =
                    AutomationTaskScheduler.schedulePeriodic(app, task)

                override fun cancelTask(taskId: String) =
                    AutomationTaskScheduler.cancel(app, taskId)
            },
            settingsProvider = settingsProvider
        )
    }

    /** Safely opens Usage Access Settings via [SafeIntentLauncher] (zero bare `startActivity`). */
    fun openUsageAccessSettings(context: Context) {
        SafeIntentLauncher.launchRemediation(context, RemediationAction.OpenUsageAccessSettings)
    }

    fun scheduleSitesPeriodic(context: Context, intervalMinutes: Long = 15L) {
        SitesMonitorWorker.schedulePeriodic(context.applicationContext, intervalMinutes)
    }

    fun runAutomationOnceNow(context: Context, task: AutomationTaskConfig) {
        AutomationTaskScheduler.runOnceNow(context.applicationContext, task)
    }
}
