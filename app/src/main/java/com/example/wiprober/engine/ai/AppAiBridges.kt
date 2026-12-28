package com.example.wiprober.engine.ai

import android.content.Context
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.network.DnsLookupResult
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.PingStats
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.example.wiprober.engine.security.toAuditObservation
import com.example.wiprober.mapper.engine.WifiObservation
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withTimeoutOrNull

/** Bridges M1 [WifiSpectrumSnapshot] into M0 [BusWifiSnapshot] inside `:app` (zero sibling deps). */
fun WifiSpectrumSnapshot.toBusWifiSnapshot(): BusWifiSnapshot {
    val link = activeLink
    val linkSpeed = link?.linkSpeedMbps?.takeIf { it > 0 }
    val obs = accessPoints.map { ap ->
        WifiObservation(
            bssid = ap.bssid,
            ssid = ap.ssid,
            rssiDbm = ap.rssiDbm,
            frequencyMhz = ap.frequencyMhz,
            band = ap.band,
            channelWidthMhz = ap.channelWidthMhz,
            linkSpeedMbps = if (ap.isConnected) linkSpeed else null,
            isConnected = ap.isConnected,
            seenAtMicros = ap.seenAtMicros,
            security = ap.security
        )
    }
    return BusWifiSnapshot(
        connectedSsid = link?.ssid.orEmpty(),
        connectedBssid = link?.bssid.orEmpty(),
        connectedRssiDbm = link?.rssiDbm,
        connectedFrequencyMhz = link?.frequencyMhz,
        observations = obs,
        timestampMs = timestampMs,
        wifiEnabled = wifiEnabled,
        hasPermission = hasPermission,
        connectedChannel = link?.channel,
        connectedChannelWidthMhz = link?.channelWidthMhz,
        connectedGeneration = link?.generation?.label.orEmpty(),
        txLinkSpeedMbps = link?.txLinkSpeedMbps,
        rxLinkSpeedMbps = link?.rxLinkSpeedMbps,
        localIp = link?.localIp,
        gatewayIp = link?.gatewayIp,
        dnsServers = link?.dnsServers.orEmpty(),
        gatewayRttMs = link?.gatewayProbe?.rttMs,
        gatewayJitterMs = link?.gatewayProbe?.jitterMs,
        gatewayLossPct = link?.gatewayProbe?.packetLossPct?.toDouble(),
        stickyClientGainDbm = stickyClientAlert?.gainDbm,
        degradedReason = fallbackReasons.firstOrNull()?.name
    )
}

fun PingStats.toAiPingMetrics(): AiPingMetrics = AiPingMetrics(
    sent = sent,
    received = received,
    lossPercent = lossPercent,
    minMs = minMs,
    avgMs = avgMs,
    maxMs = maxMs,
    jitterMs = mdevMs
)

fun DnsLookupResult.toAiDnsMetrics(): AiDnsMetrics = AiDnsMetrics(
    domain = query,
    ipv4Addresses = ipv4Addresses,
    ipv6Addresses = ipv6Addresses,
    elapsedMs = elapsedMs,
    error = error
)

/** Live M1/M2/M5 probe bridge hosted in `:app` (keeps `:engines:engine-ai` free of sibling deps). */
class NetToolsAiLiveProbes(
    private val snapshotProvider: () -> WifiSpectrumSnapshot?,
    private val netTools: NetToolsEngine,
    private val securityAuditor: WifiSecurityAuditor = WifiSecurityAuditor()
) : AiLiveProbes {
    override suspend fun refreshWifi(): BusWifiSnapshot? = snapshotProvider()?.toBusWifiSnapshot()

    override suspend fun pingHost(host: String, count: Int): AiPingMetrics? =
        withTimeoutOrNull(4_500L) {
            netTools.ping(host, count = count, intervalMs = 250L, timeoutMs = 1_000)
                .lastOrNull()?.stats?.toAiPingMetrics()
        }

    override suspend fun measureDns(domain: String): AiDnsMetrics? =
        withTimeoutOrNull(3_500L) {
            netTools.dnsLookup(domain, timeoutMs = 3_000).toAiDnsMetrics()
        }

    override suspend fun refreshSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport? {
        val aps = snapshotProvider()?.accessPoints ?: return null
        return securityAuditor.audit(aps.map { it.toAuditObservation() })
    }
}

data class AppAiBundle(
    val engineBus: EngineBus,
    val dataSource: EngineBusAiTelemetryDataSource,
    val diagnoseEngine: SmartDiagnoseEngine,
    val orchestrator: PingLynxAiOrchestrator
)

fun createAppAiBundle(
    context: Context,
    snapshotProvider: () -> WifiSpectrumSnapshot?,
    netTools: NetToolsEngine,
    keyStore: AiApiKeyStore,
    engineBus: EngineBus = DefaultEngineBus(),
    dispatchers: DispatcherProvider = DefaultDispatcherProvider
): AppAiBundle {
    val appCtx = context.applicationContext
    val probes = NetToolsAiLiveProbes(snapshotProvider, netTools)
    val dataSource = EngineBusAiTelemetryDataSource(
        engineBus = engineBus,
        accessGuard = RuntimeAccessGuard(appCtx),
        probes = probes,
        database = AppDatabase.getInstance(appCtx),
        dispatchers = dispatchers
    )
    val diagnoseEngine = SmartDiagnoseEngine()
    val orchestrator = PingLynxAiOrchestrator(
        toolRegistry = AiToolRegistry(dataSource, diagnoseEngine, dispatchers),
        llmClient = LlmProviderClient(keyStore, dispatchers = dispatchers),
        dispatchers = dispatchers
    )
    return AppAiBundle(engineBus, dataSource, diagnoseEngine, orchestrator)
}
