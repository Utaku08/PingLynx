package com.example.wiprober.engine.network

import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.engine.integrations.PcapCaptureConfig
import com.example.wiprober.engine.integrations.PcapIntentResult
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.engine.integrations.UnifiConnectionProfile
import com.example.wiprober.engine.tools.SnmpTarget
import com.example.wiprober.engine.tools.SnmpVarBind
import com.example.wiprober.engine.tools.SshConnectRequest
import com.example.wiprober.engine.tools.TerminalSessionHandle
import com.example.wiprober.engine.tools.TransferServerState
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Unified immutable snapshot published by the M2 `:engines:engine-network` orchestrator. */
data class NetworkState(
    val lanHosts: List<DiscoveredLanHost> = emptyList(),
    val ethernet: EthernetSnapshot = EthernetSnapshot(),
    val transferState: TransferServerState = TransferServerState(),
    val unifiEnrichments: Map<String, UnifiApEnrichment> = emptyMap(),
    val lastPingMs: Double? = null,
    val lastDownloadMbps: Double? = null,
    val lastUploadMbps: Double? = null,
    val activeIp: String? = null,
    val gatewayIp: String? = null,
    val timestampMs: Long = 0L
)

/** Authoritative M2 Network Engine contract (`EngineContract<NetworkState>`). */
interface NetworkEngine : EngineContract<NetworkState> {
    val lanHosts: StateFlow<List<DiscoveredLanHost>>
    val ethernetState: StateFlow<EthernetSnapshot>
    val transferState: StateFlow<TransferServerState>
    val unifiEnrichments: StateFlow<Map<String, UnifiApEnrichment>>

    fun scanLan(cidr: String? = null, settings: MapperSettings = MapperSettings()): Flow<LanDiscoveryProgress>
    fun scanPorts(host: String, customRange: IntRange? = null): Flow<PortScanProgress>
    fun ping(host: String, count: Int = 4): Flow<PingProgress>
    fun traceroute(host: String, maxHops: Int = 20): Flow<TracerouteHop>
    suspend fun queryDns(query: String, type: DnsRecordType, server: String? = null): DnsQueryResult
    suspend fun lookupRdap(query: String, allowOnline: Boolean = false): RdapLookupResult
    fun runSpeedtest(mode: SpeedtestMode, iperfHost: String? = null): Flow<SpeedtestProgress>
    suspend fun sendWol(mac: String, broadcast: String = "255.255.255.255"): AppResult<WolResult>
    fun openSsh(request: SshConnectRequest): TerminalSessionHandle
    suspend fun snmpGet(target: SnmpTarget, oids: List<String>): AppResult<List<SnmpVarBind>>
    suspend fun startTransferServer(port: Int = 8080): AppResult<TransferServerState>
    suspend fun stopTransferServer()
    suspend fun fetchUnifiEnrichments(profile: UnifiConnectionProfile, snmpHosts: List<String> = emptyList()): AppResult<Map<String, UnifiApEnrichment>>
    fun buildPcapIntent(config: PcapCaptureConfig): AppResult<PcapIntentResult>
}
