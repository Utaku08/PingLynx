package com.example.wiprober.engine.network

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/**
 * Unified M2 facade combining 3-state TCP [PortScannerEngine], [NetToolsEngine] (Ping,
 * Traceroute, WoL), split [DnsWireClient], and SSRF-guarded [RdapClient].
 */
class PortAndDiagEngine(
    context: Context? = null,
    private val engineBus: EngineBus? = null,
    dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    val portScanner: PortScannerEngine = PortScannerEngine(dispatchers),
    val netTools: NetToolsEngine = NetToolsEngine(dispatchers),
    val dnsClient: DnsWireClient = DnsWireClient(context, dispatchers),
    val rdapClient: RdapClient = RdapClient(dispatchers)
) {
    fun scanPorts(
        host: String,
        settings: MapperSettings = MapperSettings(),
        customRange: IntRange? = null,
        grabBanner: Boolean = true
    ): Flow<PortScanProgress> = portScanner.scan(host, settings, customRange, grabBanner = grabBanner)

    fun ping(host: String, count: Int = 4, timeoutMs: Int = 1_500): Flow<PingProgress> =
        netTools.ping(host, count, timeoutMs = timeoutMs).onEach { progress ->
            if (progress.isComplete && progress.stats.avgMs != null) {
                val bus = engineBus ?: return@onEach
                val cur = bus.networkSummary.value ?: BusNetworkSummary()
                bus.publishNetwork(
                    cur.copy(
                        lastPingMs = progress.stats.avgMs,
                        lastJitterMs = progress.stats.mdevMs,
                        lastPacketLossPct = progress.stats.lossPercent,
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }
        }

    fun traceroute(host: String, maxHops: Int = 20, timeoutMs: Int = 1_500): Flow<TracerouteHop> =
        netTools.traceroute(host, maxHops, timeoutMs)

    suspend fun sendWol(mac: String, broadcastIp: String = "255.255.255.255", port: Int = 9): AppResult<WolResult> =
        netTools.sendWakeOnLan(mac, broadcastIp, port)

    suspend fun queryDns(
        hostOrIp: String, recordType: DnsRecordType, customServer: String? = null, timeoutMs: Int = 1_500
    ): DnsQueryResult = dnsClient.query(hostOrIp, recordType, customServer, timeoutMs = timeoutMs)

    suspend fun lookupRdap(
        query: String, allowOnlineLookup: Boolean = false, timeoutMs: Int = 4_000
    ): RdapLookupResult = rdapClient.lookupRdap(query, allowOnlineLookup, timeoutMs)
}
