package com.example.wiprober.engine.ai

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.data.db.SurveyIndexRecord
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.BusSecuritySummary
import com.example.wiprober.engine.bus.BusSpatialSummary
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.mapper.engine.SessionSummary
import com.example.wiprober.mapper.engine.SurveySessionStore
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

fun EngineState.Degraded.toAiDegradedInfo(): AiDegradedInfo {
    val remLabel = when (val r = remediation) {
        is RemediationAction.RequestPermissions -> "Accorder: ${r.permissions.joinToString()}"
        RemediationAction.OpenWifiSettings -> "Activer le Wi-Fi dans les paramètres"
        RemediationAction.OpenLocationSettings -> "Activer la Localisation dans les paramètres"
        RemediationAction.OpenBluetoothSettings -> "Activer le Bluetooth dans les paramètres"
        RemediationAction.OpenDeveloperOptions -> "Ouvrir les options développeur"
        RemediationAction.OpenAppSettings -> "Ouvrir les paramètres de l'application"
        else -> null
    }
    return AiDegradedInfo(code = code.name, reason = reason, remediation = remLabel)
}

/** Pure-JVM RFC1918 / IPv6 ULA address classifier shared by anonymizer & SSRF endpoint guard. */
object AiLanAddressGuard {
    fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) return false
        val b = addr.address
        return when (addr) {
            is Inet4Address -> {
                val a0 = b[0].toInt() and 0xFF
                val a1 = b[1].toInt() and 0xFF
                a0 == 10 || (a0 == 172 && a1 in 16..31) || (a0 == 192 && a1 == 168)
            }
            is Inet6Address -> (b[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }
}

/** Deterministic per-session anonymizer and control/fence sanitizer for telemetry payloads. */
class TelemetryAnonymizer(val mode: AnonymizationMode) {
    private val macMap = LinkedHashMap<String, String>()
    private val ipMap = LinkedHashMap<String, String>()
    private val ssidMap = LinkedHashMap<String, String>()

    @Synchronized
    fun anonymizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val norm = WifiRadioCodec.normalizeBssid(raw) ?: sanitizeText(raw, 24)
        return when (mode) {
            AnonymizationMode.NONE -> norm
            AnonymizationMode.MASK_MAC_AND_IP -> macMap.getOrPut(norm) {
                val oui = norm.split(":").take(3).joinToString(":")
                val idx = "%02d".format(Locale.US, macMap.size + 1)
                if (oui.length == 8) "$oui:xx:xx:$idx" else "MAC#$idx"
            }
            AnonymizationMode.STRICT_CLOUD -> macMap.getOrPut(norm) {
                "MAC#%02d".format(Locale.US, macMap.size + 1)
            }
        }
    }

    @Synchronized
    fun anonymizeIp(raw: String?, isGateway: Boolean = false): String? {
        if (raw.isNullOrBlank()) return null
        val ip = sanitizeText(raw, 45)
        if (mode == AnonymizationMode.NONE || ip in PUBLIC_DNS_WHITELIST) return ip
        return ipMap.getOrPut(ip) {
            val idx = "%02d".format(Locale.US, ipMap.size + 1)
            when {
                isGateway -> "GW_IP#$idx"
                runCatching { AiLanAddressGuard.isPrivateLanAddress(InetAddress.getByName(ip)) }.getOrDefault(false) -> "LAN_IP#$idx"
                else -> "WAN_IP#$idx"
            }
        }
    }

    @Synchronized
    fun anonymizeSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = sanitizeText(raw, 48)
        return if (mode == AnonymizationMode.STRICT_CLOUD) {
            ssidMap.getOrPut(clean) { "SSID#%02d".format(Locale.US, ssidMap.size + 1) }
        } else clean
    }

    fun sanitizeText(raw: String?, maxLen: Int = 80): String {
        if (raw.isNullOrEmpty()) return ""
        return raw.replace("<telemetry_json>", "", ignoreCase = true)
            .replace("</telemetry_json>", "", ignoreCase = true)
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
            .trim()
            .take(maxLen)
    }

    private companion object {
        val PUBLIC_DNS_WHITELIST = setOf("1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9")
    }
}

/** Optional live-probe hooks allowing `:app` / Harness to bind M1/M2/M5 directly without sibling deps. */
interface AiLiveProbes {
    suspend fun refreshWifi(): BusWifiSnapshot? = null
    suspend fun pingHost(host: String, count: Int = 4): AiPingMetrics? = LiveSocketNetProbe.ping(host, count)
    suspend fun measureDns(domain: String = "cloudflare.com"): AiDnsMetrics? = LiveSocketNetProbe.dnsLookup(domain)
    suspend fun refreshSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport? = null

    companion object {
        val Default: AiLiveProbes = object : AiLiveProbes {}
    }
}

/** Built-in bounded ICMP/TCP ping & DNS probe used when no external M2 bridge is attached. */
object LiveSocketNetProbe {
    private val HOST_REGEX = Regex("^[A-Za-z0-9._:-]{1,253}$")
    private val PING_TIME_REGEX = Regex("time[=<]\\s*([0-9]+(?:\\.[0-9]+)?)\\s*ms")
    private val FALLBACK_TCP_PORTS = intArrayOf(443, 80, 53)

    suspend fun ping(host: String, count: Int = 4, timeoutMs: Int = 1_000): AiPingMetrics? {
        val clean = host.trim()
        if (!HOST_REGEX.matches(clean)) return null
        val safeCount = count.coerceIn(1, 6)
        val rtts = ArrayList<Double>(safeCount)
        repeat(safeCount) {
            val rtt = pingOnceIcmp(clean, timeoutMs) ?: pingOnceTcp(clean, timeoutMs)
            if (rtt != null) rtts.add(rtt)
        }
        val received = rtts.size
        val loss = ((safeCount - received) * 100.0) / safeCount
        val avg = if (rtts.isEmpty()) null else rtts.average()
        val jitter = if (rtts.size < 2 || avg == null) null else sqrt(rtts.sumOf { (it - avg).pow(2) } / rtts.size)
        return AiPingMetrics(safeCount, received, loss, rtts.minOrNull(), avg, rtts.maxOrNull(), jitter)
    }

    suspend fun dnsLookup(domain: String, timeoutMs: Int = 3_000): AiDnsMetrics? =
        withTimeoutOrNull(timeoutMs.toLong().coerceIn(500L, 5_000L)) {
            val clean = domain.trim()
            val t0 = System.currentTimeMillis()
            try {
                val addrs = InetAddress.getAllByName(clean)
                val v4 = addrs.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
                val v6 = addrs.filterIsInstance<Inet6Address>().mapNotNull { it.hostAddress }
                AiDnsMetrics(clean, v4, v6, (System.currentTimeMillis() - t0).coerceAtLeast(0L), null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AiDnsMetrics(clean, emptyList(), emptyList(), (System.currentTimeMillis() - t0).coerceAtLeast(0L), e.message ?: "DNS error")
            }
        }

    private fun pingOnceIcmp(host: String, timeoutMs: Int): Double? = runCatching {
        val waitSec = ((timeoutMs + 999) / 1000).coerceIn(1, 3)
        val proc = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", waitSec.toString(), host)
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        val exit = proc.waitFor()
        if (exit != 0) null else PING_TIME_REGEX.find(out)?.groupValues?.get(1)?.toDoubleOrNull()
    }.getOrNull()

    private fun pingOnceTcp(host: String, timeoutMs: Int): Double? {
        for (port in FALLBACK_TCP_PORTS) {
            val rtt = runCatching {
                val t0 = System.nanoTime()
                Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs.coerceIn(250, 1_500)) }
                (System.nanoTime() - t0) / 1_000_000.0
            }.getOrNull()
            if (rtt != null) return rtt
        }
        return null
    }
}

interface AiTelemetryDataSource {
    fun checkWifiAccess(): AiDegradedInfo?
    suspend fun getWifiSnapshot(forceRefresh: Boolean = false): BusWifiSnapshot?
    fun getNetworkSummary(): BusNetworkSummary?
    fun getSpatialSummary(): BusSpatialSummary?
    fun getSecuritySummary(): BusSecuritySummary?
    suspend fun getSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport?
    suspend fun pingHost(host: String, count: Int = 4): AiPingMetrics?
    suspend fun measureDns(domain: String = "cloudflare.com"): AiDnsMetrics?
    suspend fun getLanHosts(limit: Int = 128): List<LanHostRecord>
    suspend fun getLatestSurveyIndex(): SurveyIndexRecord?
    suspend fun getLatestSessionSummary(): SessionSummary?
    suspend fun getRecentSpeedtests(limit: Int = 5): List<SpeedtestRecord>
}

/** Primary live data source grounded on `EngineBus` (`M0`) snapshots + optional DB/probes. */
class EngineBusAiTelemetryDataSource(
    private val engineBus: EngineBus,
    private val accessGuard: RuntimeAccessGuard? = null,
    private val probes: AiLiveProbes = AiLiveProbes.Default,
    private val database: AppDatabase? = null,
    private val sessionStore: SurveySessionStore? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : AiTelemetryDataSource {

    override fun checkWifiAccess(): AiDegradedInfo? = when (val res = accessGuard?.check(AccessCapability.WIFI_SCAN)) {
        is AccessCheckResult.Denied -> res.degraded.toAiDegradedInfo()
        else -> null
    }

    override suspend fun getWifiSnapshot(forceRefresh: Boolean): BusWifiSnapshot? = withContext(dispatchers.io) {
        if (forceRefresh) {
            val refreshed = try { probes.refreshWifi() } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }
            if (refreshed != null) return@withContext refreshed
        }
        engineBus.wifiSnapshot.value
    }

    override fun getNetworkSummary(): BusNetworkSummary? = engineBus.networkSummary.value
    override fun getSpatialSummary(): BusSpatialSummary? = engineBus.spatialSummary.value
    override fun getSecuritySummary(): BusSecuritySummary? = engineBus.securitySummary.value

    override suspend fun getSecurityAudit(wifi: BusWifiSnapshot?): SecurityAuditReport? = withContext(dispatchers.io) {
        try { probes.refreshSecurityAudit(wifi) } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }
    }

    override suspend fun pingHost(host: String, count: Int): AiPingMetrics? = withContext(dispatchers.io) {
        withTimeoutOrNull(4_500L) {
            try { probes.pingHost(host, count) } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }
        }
    }

    override suspend fun measureDns(domain: String): AiDnsMetrics? = withContext(dispatchers.io) {
        withTimeoutOrNull(3_500L) {
            try { probes.measureDns(domain) } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }
        }
    }

    override suspend fun getLanHosts(limit: Int): List<LanHostRecord> = withContext(dispatchers.io) {
        runCatching { database?.lanHostDao()?.getAll(limit).orEmpty() }.getOrDefault(emptyList())
    }

    override suspend fun getLatestSurveyIndex(): SurveyIndexRecord? = withContext(dispatchers.io) {
        runCatching { database?.surveyIndexDao()?.getRecent(1)?.firstOrNull() }.getOrNull()
    }

    override suspend fun getLatestSessionSummary(): SessionSummary? = withContext(dispatchers.io) {
        runCatching {
            val id = sessionStore?.listSessionIds()?.lastOrNull() ?: return@runCatching null
            sessionStore.readSummary(id)
        }.getOrNull()
    }

    override suspend fun getRecentSpeedtests(limit: Int): List<SpeedtestRecord> = withContext(dispatchers.io) {
        runCatching { database?.speedtestDao()?.getRecent(limit).orEmpty() }.getOrDefault(emptyList())
    }
}
