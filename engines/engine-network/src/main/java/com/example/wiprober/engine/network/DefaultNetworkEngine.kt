package com.example.wiprober.engine.network

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.integrations.AndroidKeystoreUnifiCredentialStore
import com.example.wiprober.engine.integrations.PcapCaptureConfig
import com.example.wiprober.engine.integrations.PcapDroidBridge
import com.example.wiprober.engine.integrations.PcapIntentResult
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.engine.integrations.UnifiConnectionProfile
import com.example.wiprober.engine.integrations.UnifiEnrichmentOutcome
import com.example.wiprober.engine.integrations.UnifiLocalClient
import com.example.wiprober.engine.tools.SharedPreferencesKnownHostStore
import com.example.wiprober.engine.tools.SitesAndDataEngine
import com.example.wiprober.engine.tools.SnmpMibEngine
import com.example.wiprober.engine.tools.SnmpTarget
import com.example.wiprober.engine.tools.SnmpVarBind
import com.example.wiprober.engine.tools.SshConnectRequest
import com.example.wiprober.engine.tools.SshTelnetEngine
import com.example.wiprober.engine.tools.TerminalSessionHandle
import com.example.wiprober.engine.tools.TransferServerState
import com.example.wiprober.engine.tools.WifiFileTransferEngine
import com.example.wiprober.engine.tools.WifiLanAddressResolver
import com.example.wiprober.mapper.engine.MapperSettings
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/**
 * Unified M2 `:engines:engine-network` implementation of [NetworkEngine] (`EngineContract<NetworkState>`).
 * Coordinates LAN discovery, port/diag/DNS/RDAP, hardened Ethernet, Speedtest+iperf3, SSH/SNMP,
 * LAN HTTP Transfer, UniFi, PCAPdroid bridge, and Sites/Data monitoring while publishing summaries to [EngineBus].
 */
class DefaultNetworkEngine(
    context: Context,
    val engineBus: EngineBus,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    val lanScanner: LanScannerEngine = LanScannerEngine(context, OuiLookupRepository.getInstance(context), engineBus, dispatchers),
    val portAndDiag: PortAndDiagEngine = PortAndDiagEngine(context, engineBus, dispatchers),
    val ethernet: EthernetEngine = EthernetEngine(context, dispatchers),
    val speedtest: SpeedAndIperfEngine = SpeedAndIperfEngine(context, engineBus = engineBus, dispatchers = dispatchers),
    val sshClient: SshTelnetEngine = SshTelnetEngine(SharedPreferencesKnownHostStore(context), dispatchers),
    val snmpClient: SnmpMibEngine = SnmpMibEngine(dispatchers = dispatchers),
    val transferServer: WifiFileTransferEngine = WifiFileTransferEngine(dispatchers),
    val unifiClient: UnifiLocalClient = UnifiLocalClient(AndroidKeystoreUnifiCredentialStore(context), dispatchers.io),
    val pcapBridge: PcapDroidBridge = PcapDroidBridge(dispatchers),
    val sitesAndData: SitesAndDataEngine = SitesAndDataEngine(context, dispatchers = dispatchers)
) : NetworkEngine {

    private val appContext = context.applicationContext
    override val id: String = EngineId.M2_NETWORK.key

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(NetworkState())
    override val data: StateFlow<NetworkState> = _data.asStateFlow()

    private val _lanHosts = MutableStateFlow<List<DiscoveredLanHost>>(emptyList())
    override val lanHosts: StateFlow<List<DiscoveredLanHost>> = _lanHosts.asStateFlow()

    override val ethernetState: StateFlow<EthernetSnapshot> = ethernet.state
    override val transferState: StateFlow<TransferServerState> = transferServer.state

    private val _unifiEnrichments = MutableStateFlow<Map<String, UnifiApEnrichment>>(emptyMap())
    override val unifiEnrichments: StateFlow<Map<String, UnifiApEnrichment>> = _unifiEnrichments.asStateFlow()

    private var scope: SafeCoroutineScope? = null

    override suspend fun start() {
        updateState(EngineState.Starting)
        val activeScope = SafeCoroutineScope("DefaultNetworkEngine", dispatchers.io).also { scope = it }
        activeScope.launchSafe {
            ethernet.state.collect { eth ->
                _data.update { it.copy(ethernet = eth, gatewayIp = eth.gatewayIp ?: it.gatewayIp, activeIp = eth.ipv4 ?: it.activeIp, timestampMs = System.currentTimeMillis()) }
                publishSummary()
            }
        }
        activeScope.launchSafe {
            transferServer.state.collect { xfer ->
                _data.update { it.copy(transferState = xfer, timestampMs = System.currentTimeMillis()) }
            }
        }
        val localIp = WifiLanAddressResolver.resolveActiveWifiIpv4(appContext)?.hostAddress
        _data.update { it.copy(activeIp = localIp, timestampMs = System.currentTimeMillis()) }
        publishSummary()
        updateState(EngineState.Running)
    }

    override suspend fun stop() {
        transferServer.stop()
        ethernet.stop()
        scope?.close()
        scope = null
        updateState(EngineState.Stopped)
    }

    override fun scanLan(cidr: String?, settings: MapperSettings): Flow<LanDiscoveryProgress> =
        lanScanner.discover(settings, cidr).onEach { prog ->
            _lanHosts.value = prog.hosts
            _data.update { it.copy(lanHosts = prog.hosts, timestampMs = System.currentTimeMillis()) }
            if (prog.isComplete) publishSummary()
        }

    override fun scanPorts(host: String, customRange: IntRange?): Flow<PortScanProgress> =
        portAndDiag.scanPorts(host, engineBus.activeSettings.value, customRange)

    override fun ping(host: String, count: Int): Flow<PingProgress> =
        portAndDiag.ping(host, count).onEach { prog ->
            if (prog.isComplete && prog.stats.avgMs != null) {
                _data.update { it.copy(lastPingMs = prog.stats.avgMs, timestampMs = System.currentTimeMillis()) }
                publishSummary()
            }
        }

    override fun traceroute(host: String, maxHops: Int): Flow<TracerouteHop> =
        portAndDiag.traceroute(host, maxHops)

    override suspend fun queryDns(query: String, type: DnsRecordType, server: String?): DnsQueryResult =
        portAndDiag.queryDns(query, type, server)

    override suspend fun lookupRdap(query: String, allowOnline: Boolean): RdapLookupResult =
        portAndDiag.lookupRdap(query, allowOnline)

    override fun runSpeedtest(mode: SpeedtestMode, iperfHost: String?): Flow<SpeedtestProgress> =
        speedtest.run(mode, engineBus.activeSettings.value, lanHostOverride = iperfHost).onEach { prog ->
            if (prog.phase == SpeedtestPhase.DONE) {
                _data.update { it.copy(lastDownloadMbps = prog.downloadMbps, lastUploadMbps = prog.uploadMbps, timestampMs = System.currentTimeMillis()) }
                publishSummary()
            }
        }

    override suspend fun sendWol(mac: String, broadcast: String): AppResult<WolResult> =
        portAndDiag.sendWol(mac, broadcast)

    override fun openSsh(request: SshConnectRequest): TerminalSessionHandle = sshClient.connect(request)

    override suspend fun snmpGet(target: SnmpTarget, oids: List<String>): AppResult<List<SnmpVarBind>> {
        val result = snmpClient.get(target, oids)
        return if (result.errorMessage == null) AppResult.Success(result.varBinds)
        else AppResult.Failure(ErrorCode.IO_FAILURE, result.errorMessage)
    }

    override suspend fun startTransferServer(port: Int): AppResult<TransferServerState> {
        val dir = File(appContext.filesDir, "lan_transfer")
        return transferServer.startOnActiveWifi(appContext, dir, port).fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = { AppResult.Failure(ErrorCode.OS_TOGGLE_OFF, it.message ?: "Wi-Fi LAN IPv4 unavailable") }
        )
    }

    override suspend fun stopTransferServer() {
        transferServer.stop()
    }

    override suspend fun fetchUnifiEnrichments(
        profile: UnifiConnectionProfile, snmpHosts: List<String>
    ): AppResult<Map<String, UnifiApEnrichment>> = when (val out = unifiClient.fetchEnrichments(profile, snmpHosts)) {
        is UnifiEnrichmentOutcome.Success -> {
            _unifiEnrichments.value = out.byBssid
            _data.update { it.copy(unifiEnrichments = out.byBssid, timestampMs = System.currentTimeMillis()) }
            AppResult.Success(out.byBssid)
        }
        is UnifiEnrichmentOutcome.UntrustedCertificate ->
            AppResult.Failure(ErrorCode.SECURITY_EXCEPTION, "Untrusted certificate: ${out.cert.sha256Fingerprint}")
        is UnifiEnrichmentOutcome.Failure ->
            AppResult.Failure(ErrorCode.IO_FAILURE, out.reason)
    }

    override fun buildPcapIntent(config: PcapCaptureConfig): AppResult<PcapIntentResult> =
        when (val res = pcapBridge.prepareStartCaptureIntent(appContext, config)) {
            is PcapIntentResult.Ready -> AppResult.Success(res)
            is PcapIntentResult.AppNotInstalled -> {
                updateState(EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, res.message))
                AppResult.Failure(ErrorCode.HARDWARE_UNAVAILABLE, res.message)
            }
            is PcapIntentResult.InvalidConfig -> AppResult.Failure(ErrorCode.INVALID_INPUT, res.reason)
        }

    private fun publishSummary() {
        val snap = _data.value
        engineBus.publishNetwork(
            BusNetworkSummary(
                activeIp = snap.activeIp,
                gatewayIp = snap.gatewayIp,
                lanHostCount = snap.lanHosts.size,
                lastDownloadMbps = snap.lastDownloadMbps,
                lastUploadMbps = snap.lastUploadMbps,
                lastPingMs = snap.lastPingMs,
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    private fun updateState(next: EngineState) {
        if (_state.value == next) return
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, System.currentTimeMillis()))
    }
}
