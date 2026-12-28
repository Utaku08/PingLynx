package io.pinglynx.feature.netdiag

import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.engine.network.DnsAnswerRecord
import com.example.wiprober.engine.network.DnsQueryResult
import com.example.wiprober.engine.network.DnsRecordType
import com.example.wiprober.engine.network.DnsTransport
import com.example.wiprober.engine.network.PingProgress
import com.example.wiprober.engine.network.PingStats
import com.example.wiprober.engine.network.RdapLookupResult
import com.example.wiprober.engine.network.RdapStatus
import com.example.wiprober.engine.network.TracerouteHop
import com.example.wiprober.engine.tools.AutomationRunLog
import com.example.wiprober.engine.tools.AutomationTaskConfig
import com.example.wiprober.engine.tools.AutomationTaskKind
import com.example.wiprober.engine.tools.DataUsageSnapshot
import com.example.wiprober.engine.tools.MonitoredSite
import com.example.wiprober.engine.tools.SiteCheckSample
import com.example.wiprober.engine.tools.TrafficTotals
import com.example.wiprober.engine.tools.UsageAccessStatus
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetDiagViewModelsTest {

    @Test
    fun ping_nominal_cancel_and_error() = runBlocking {
        val sample = PingProgress(
            host = "1.1.1.1",
            resolvedIp = "1.1.1.1",
            samples = emptyList(),
            stats = PingStats(4, 4, 0.0, 8.0, 9.0, 10.0, 0.5),
            isComplete = true
        )
        val okPort = object : PingPort {
            override fun runPing(host: String, count: Int, timeoutMs: Int): Flow<PingProgress> = flow { emit(sample) }
        }
        PingController(okPort, initialHost = "1.1.1.1", dispatcher = Dispatchers.Unconfined).use { ctrl ->
            ctrl.start()
            assertFalse(ctrl.state.value.isRunning)
            assertEquals("1.1.1.1", ctrl.state.value.progress?.resolvedIp)
            assertNull(ctrl.state.value.lastError)
        }

        val cancelFlow = MutableSharedFlow<PingProgress>()
        val cancelPort = object : PingPort {
            override fun runPing(host: String, count: Int, timeoutMs: Int): Flow<PingProgress> = cancelFlow
        }
        PingController(cancelPort, initialHost = "8.8.8.8", dispatcher = Dispatchers.Unconfined).use { ctrl ->
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                ctrl.start()
                ctrl.state.value.isRunning
            }
            assertTrue(withTimeout(1_000) { waiting.await() })
            ctrl.stop()
            assertFalse(ctrl.state.value.isRunning)
        }

        val errorPort = object : PingPort {
            override fun runPing(host: String, count: Int, timeoutMs: Int): Flow<PingProgress> =
                flow { throw IOException("Network unreachable") }
        }
        PingController(errorPort, initialHost = "1.1.1.1", dispatcher = Dispatchers.Unconfined).use { ctrl ->
            ctrl.start()
            assertFalse(ctrl.state.value.isRunning)
            assertEquals(DegradeCode.IO_ERROR, ctrl.state.value.degradedState?.code)
        }
    }

    @Test
    fun traceroute_collects_hops_in_order() = runBlocking {
        val port = object : TraceroutePort {
            override fun runTraceroute(host: String, maxHops: Int, timeoutMs: Int): Flow<TracerouteHop> = flow {
                emit(TracerouteHop(1, "192.168.1.1", "gw", 1.2, false, false))
                emit(TracerouteHop(2, "1.1.1.1", "one.one.one.one", 11.4, true, false))
            }
        }
        TracerouteController(port, initialHost = "1.1.1.1", dispatcher = Dispatchers.Unconfined).use { ctrl ->
            ctrl.start()
            assertFalse(ctrl.state.value.isRunning)
            assertEquals(2, ctrl.state.value.hops.size)
            assertTrue(ctrl.state.value.hops.last().reachedTarget)
        }
    }

    @Test
    fun dns_and_rdap_offline_vs_online() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val port = object : DnsRdapPort {
            override suspend fun queryDns(
                query: String,
                recordType: DnsRecordType,
                server: String?,
                forceTcp: Boolean,
                timeoutMs: Int
            ) = DnsQueryResult(
                query = query,
                recordType = recordType,
                dnsServer = server ?: "1.1.1.1",
                transport = if (forceTcp) DnsTransport.TCP else DnsTransport.UDP,
                rcode = 0,
                rcodeName = "NOERROR",
                truncated = false,
                answers = listOf(DnsAnswerRecord(query, DnsRecordType.A, 1, 60L, "93.184.216.34")),
                elapsedMs = 12L
            )

            override suspend fun queryRdap(query: String, allowOnline: Boolean): RdapLookupResult {
                calls += allowOnline
                return if (!allowOnline) {
                    RdapLookupResult(query = query, queryKind = "domain", status = RdapStatus.OFFLINE_DISABLED)
                } else {
                    RdapLookupResult(query = query, queryKind = "domain", status = RdapStatus.OK, handle = "DOM-1")
                }
            }
        }
        DnsRdapController(port, initialQuery = "example.com", defaultDns = "1.1.1.1", dispatcher = Dispatchers.Unconfined).use { ctrl ->
            ctrl.runQuery()
            assertEquals("93.184.216.34", ctrl.state.value.dnsResult?.answers?.firstOrNull()?.value)

            ctrl.setMode(DnsRdapMode.RDAP)
            ctrl.setAllowOnlineRdap(false)
            ctrl.runQuery()
            assertEquals(RdapStatus.OFFLINE_DISABLED, ctrl.state.value.rdapResult?.status)

            ctrl.setAllowOnlineRdap(true)
            ctrl.runQuery()
            assertEquals(RdapStatus.OK, ctrl.state.value.rdapResult?.status)
            assertEquals(listOf(false, true), calls)
        }
    }

    @Test
    fun sites_monitor_add_probe_remove_and_data_usage_degraded() = runBlocking {
        val sitesFlow = MutableStateFlow<List<MonitoredSite>>(emptyList())
        val recorded = mutableListOf<SiteCheckSample>()
        val sitesPort = object : SitesMonitorPort {
            override fun observeSites(): Flow<List<MonitoredSite>> = sitesFlow
            override suspend fun upsertSite(site: MonitoredSite): Long {
                val id = (sitesFlow.value.maxOfOrNull { it.id } ?: 0L) + 1L
                sitesFlow.value = sitesFlow.value + site.copy(id = id)
                return id
            }

            override suspend fun deleteSite(siteId: Long) {
                sitesFlow.value = sitesFlow.value.filterNot { it.id == siteId }
            }

            override suspend fun probeSite(site: MonitoredSite, timeoutMs: Int) =
                SiteCheckSample(siteId = site.id, up = true, latencyMs = 21L, statusCode = 200)

            override suspend fun recordSample(sample: SiteCheckSample): MonitoredSite? {
                recorded += sample
                return sitesFlow.value.firstOrNull { it.id == sample.siteId }
            }
        }
        val usagePort = object : DataUsagePort {
            override suspend fun queryUsage() = DataUsageSnapshot(
                accessStatus = UsageAccessStatus.DENIED_NEEDS_SETTINGS,
                wifiTotals = TrafficTotals(100, 50),
                mobileTotals = TrafficTotals(20, 10)
            )
        }
        SitesMonitorController(sitesPort, usagePort, dispatcher = Dispatchers.Unconfined).use { ctrl ->
            ctrl.addSite(MonitoredSite(label = "Docs", target = "https://example.com"))
            assertEquals(1, ctrl.state.value.sites.size)
            ctrl.probeAll()
            assertEquals(1, recorded.size)
            assertFalse(ctrl.state.value.checkingAll)

            ctrl.refreshUsage()
            assertEquals(DegradeCode.PERMISSION_DENIED, ctrl.state.value.degradedState?.code)
            assertEquals(RemediationAction.OpenUsageAccessSettings, ctrl.state.value.degradedState?.remediation)

            ctrl.removeSite(ctrl.state.value.sites.first().id)
            assertTrue(ctrl.state.value.sites.isEmpty())
        }
    }

    @Test
    fun automations_toggle_schedule_cancel_and_logs() = runBlocking {
        val tasksFlow = MutableStateFlow<List<AutomationTaskConfig>>(emptyList())
        val scheduled = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val sampleLog = AutomationRunLog(1L, "t1", AutomationTaskKind.SITES_CHECK, true, "OK")
        val port = object : AutomationsPort {
            override fun observeTasks(): Flow<List<AutomationTaskConfig>> = tasksFlow
            override suspend fun upsertTask(task: AutomationTaskConfig) {
                tasksFlow.value = tasksFlow.value.filterNot { it.id == task.id } + task
            }

            override suspend fun deleteTask(taskId: String) {
                tasksFlow.value = tasksFlow.value.filterNot { it.id == taskId }
            }

            override suspend fun getRunLogs(taskId: String?, limit: Int) = listOf(sampleLog)
            override fun scheduleTask(task: AutomationTaskConfig) { scheduled += task.id }
            override fun cancelTask(taskId: String) { cancelled += taskId }
        }
        AutomationsController(port, dispatcher = Dispatchers.Unconfined).use { ctrl ->
            val task = AutomationTaskConfig(id = "t1", label = "Check", kind = AutomationTaskKind.SITES_CHECK, enabled = true)
            ctrl.upsertTask(task)
            assertEquals(listOf("t1"), scheduled)
            ctrl.toggleTask(task, enabled = false)
            assertEquals(listOf("t1"), cancelled)
            ctrl.refreshLogs("t1")
            assertNotNull(ctrl.state.value.logs.firstOrNull())
            ctrl.deleteTask("t1")
            assertTrue(ctrl.state.value.tasks.isEmpty())
        }
    }
}
