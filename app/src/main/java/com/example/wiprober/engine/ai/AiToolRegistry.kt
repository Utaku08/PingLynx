package com.example.wiprober.engine.ai

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.LanHostRecord
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.data.db.SurveyIndexRecord
import com.example.wiprober.engine.integrations.LanHostGuard
import com.example.wiprober.engine.network.DnsLookupResult
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.NetToolsParsers
import com.example.wiprober.engine.network.PingStats
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.SessionSummary
import com.example.wiprober.mapper.engine.SurveySessionStore
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import com.google.gson.GsonBuilder
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.Locale

enum class AiToolName(val wireName: String, val description: String) {
    GET_WIFI_STATUS("get_wifi_status", "Active Wi-Fi link, RSSI, band, channel, PHY rates, sticky client."),
    RUN_SMART_DIAGNOSE("run_smart_diagnose", "Full offline 4-stage Smart Diagnose: Network Story, A-F grades, root causes, fixes."),
    SCAN_CHANNELS("scan_channels", "Channel congestion, co/adjacent interference, and 1-5 star recommendations per band."),
    PING_GATEWAY_AND_WAN("ping_gateway_and_wan", "Live latency, jitter, packet loss to gateway and WAN plus DNS resolution timing."),
    GET_SECURITY_AUDIT("get_security_audit", "Passive Wi-Fi RF security audit score, risk grade, and findings."),
    GET_LAN_SUMMARY("get_lan_summary", "Summary of discovered LAN hosts, top vendors, services, and open port counts."),
    GET_LATEST_SURVEY_STATS("get_latest_survey_stats", "Latest site-survey session/index coverage, AP count, distance, and deadzones.");

    companion object {
        fun fromWireName(name: String): AiToolName? =
            entries.firstOrNull { it.wireName.equals(name.trim(), ignoreCase = true) }
    }
}

enum class AnonymizationMode { NONE, MASK_MAC_AND_IP, STRICT_CLOUD }

/** Deterministic per-session anonymizer and control/fence sanitizer for telemetry payloads. */
class TelemetryAnonymizer(val mode: AnonymizationMode) {
    private val macMap = LinkedHashMap<String, String>()
    private val ipMap = LinkedHashMap<String, String>()
    private val ssidMap = LinkedHashMap<String, String>()

    @Synchronized
    fun anonymizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val norm = NetToolsParsers.normalizeMac(raw) ?: sanitizeText(raw, 24)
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
        if (mode == AnonymizationMode.NONE) return ip
        if (ip in PUBLIC_DNS_WHITELIST) return ip
        return ipMap.getOrPut(ip) {
            val idx = "%02d".format(Locale.US, ipMap.size + 1)
            when {
                isGateway -> "GW_IP#$idx"
                runCatching { LanHostGuard.isPrivateLanAddress(InetAddress.getByName(ip)) }.getOrDefault(false) -> "LAN_IP#$idx"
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

interface AiTelemetryDataSource {
    suspend fun getWifiSnapshot(): WifiSpectrumSnapshot?
    suspend fun pingHost(host: String, count: Int = 4): PingStats?
    suspend fun measureDns(domain: String = "cloudflare.com"): DnsLookupResult?
    suspend fun getLanHosts(limit: Int = 128): List<LanHostRecord>
    suspend fun getLatestSurveyIndex(): SurveyIndexRecord?
    suspend fun getLatestSessionSummary(): SessionSummary?
    suspend fun getRecentSpeedtests(limit: Int = 5): List<SpeedtestRecord>
}

class DefaultAiTelemetryDataSource(
    private val snapshotProvider: () -> WifiSpectrumSnapshot?,
    private val netTools: NetToolsEngine,
    private val database: AppDatabase? = null,
    private val sessionStore: SurveySessionStore? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) : AiTelemetryDataSource {
    override suspend fun getWifiSnapshot(): WifiSpectrumSnapshot? =
        withContext(dispatchers.io) { runCatching { snapshotProvider() }.getOrNull() }

    override suspend fun pingHost(host: String, count: Int): PingStats? =
        withContext(dispatchers.io) {
            withTimeoutOrNull(4_500L) {
                netTools.ping(host, count = count, intervalMs = 250L, timeoutMs = 1_000).lastOrNull()?.stats
            }
        }

    override suspend fun measureDns(domain: String): DnsLookupResult? =
        withContext(dispatchers.io) {
            withTimeoutOrNull(3_500L) { runCatching { netTools.dnsLookup(domain, timeoutMs = 3_000) }.getOrNull() }
        }

    override suspend fun getLanHosts(limit: Int): List<LanHostRecord> =
        withContext(dispatchers.io) { runCatching { database?.lanHostDao()?.getAll(limit).orEmpty() }.getOrDefault(emptyList()) }

    override suspend fun getLatestSurveyIndex(): SurveyIndexRecord? =
        withContext(dispatchers.io) { runCatching { database?.surveyIndexDao()?.getRecent(1)?.firstOrNull() }.getOrNull() }

    override suspend fun getLatestSessionSummary(): SessionSummary? =
        withContext(dispatchers.io) {
            runCatching {
                val id = sessionStore?.listSessionIds()?.lastOrNull() ?: return@runCatching null
                sessionStore.readSummary(id)
            }.getOrNull()
        }

    override suspend fun getRecentSpeedtests(limit: Int): List<SpeedtestRecord> =
        withContext(dispatchers.io) { runCatching { database?.speedtestDao()?.getRecent(limit).orEmpty() }.getOrDefault(emptyList()) }
}

data class TelemetryCardData(
    val tool: AiToolName,
    val title: String,
    val badge: String,
    val severity: DiagnoseSeverity,
    val metrics: Map<String, String>
)

data class AiToolResult(
    val tool: AiToolName,
    val ok: Boolean,
    val compactJson: String,
    val summaryCard: TelemetryCardData,
    val durationMs: Long,
    val diagnoseReport: SmartDiagnoseReport? = null,
    val error: String? = null
)

/** Strictly read-only allowlisted tool bridge returning bounded, anonymizable JSON. */
class AiToolRegistry(
    private val dataSource: AiTelemetryDataSource,
    private val smartDiagnose: SmartDiagnoseEngine = SmartDiagnoseEngine(),
    private val securityAuditor: WifiSecurityAuditor = WifiSecurityAuditor(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun toolCatalogJson(): String = gson.toJson(
        AiToolName.entries.map { mapOf("name" to it.wireName, "description" to it.description) }
    )

    suspend fun invokeByName(wireName: String, anonymizer: TelemetryAnonymizer): AiToolResult {
        val tool = AiToolName.fromWireName(wireName)
            ?: return AiToolResult(
                tool = AiToolName.GET_WIFI_STATUS,
                ok = false,
                compactJson = gson.toJson(mapOf("error" to "Tool not allowlisted")),
                summaryCard = TelemetryCardData(AiToolName.GET_WIFI_STATUS, "Outil refusé", "DENIED", DiagnoseSeverity.HIGH, emptyMap()),
                durationMs = 0L,
                error = "Tool not allowlisted"
            )
        return invoke(tool, anonymizer)
    }

    suspend fun invoke(tool: AiToolName, anonymizer: TelemetryAnonymizer): AiToolResult = withContext(dispatchers.io) {
        val t0 = System.currentTimeMillis()
        try {
            val res = when (tool) {
                AiToolName.GET_WIFI_STATUS -> runWifiStatus(anonymizer)
                AiToolName.RUN_SMART_DIAGNOSE -> runSmartDiagnose(anonymizer)
                AiToolName.SCAN_CHANNELS -> runScanChannels()
                AiToolName.PING_GATEWAY_AND_WAN -> runPingGatewayAndWan(anonymizer)
                AiToolName.GET_SECURITY_AUDIT -> runSecurityAudit(anonymizer)
                AiToolName.GET_LAN_SUMMARY -> runLanSummary(anonymizer)
                AiToolName.GET_LATEST_SURVEY_STATS -> runSurveyStats(anonymizer)
            }
            val bounded = if (res.compactJson.length > MAX_TOOL_JSON_CHARS) {
                res.compactJson.take(MAX_TOOL_JSON_CHARS - 20) + "...\"truncated\":true}"
            } else res.compactJson
            res.copy(compactJson = bounded, durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L))
        } catch (_: Exception) {
            AiToolResult(
                tool = tool, ok = false,
                compactJson = gson.toJson(mapOf("tool" to tool.wireName, "error" to "Probe failed")),
                summaryCard = TelemetryCardData(tool, tool.wireName, "ERR", DiagnoseSeverity.HIGH, mapOf("status" to "error")),
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L),
                error = "Probe failed"
            )
        }
    }

    private suspend fun runWifiStatus(anon: TelemetryAnonymizer): AiToolResult {
        val snap = dataSource.getWifiSnapshot()
        val link = snap?.activeLink
        val payload = if (link == null) mapOf("connected" to false, "wifiEnabled" to (snap?.wifiEnabled ?: false))
        else linkedMapOf<String, Any?>(
            "connected" to true,
            "ssid" to anon.anonymizeSsid(link.ssid),
            "bssid" to anon.anonymizeMac(link.bssid),
            "vendor" to anon.sanitizeText(link.vendor, 32),
            "rssiDbm" to link.rssiDbm,
            "band" to link.band.name,
            "channel" to link.channel,
            "widthMhz" to link.channelWidthMhz,
            "generation" to link.generation.label,
            "txMbps" to link.txLinkSpeedMbps,
            "rxMbps" to link.rxLinkSpeedMbps,
            "gateway" to anon.anonymizeIp(link.gatewayIp, isGateway = true),
            "localIp" to anon.anonymizeIp(link.localIp),
            "dns" to link.dnsServers.take(3).mapNotNull { anon.anonymizeIp(it) },
            "stickyGainDbm" to snap.stickyClientAlert?.gainDbm
        )
        val sev = when { link == null -> DiagnoseSeverity.HIGH; link.rssiDbm < -75 -> DiagnoseSeverity.HIGH; link.rssiDbm < -67 -> DiagnoseSeverity.MEDIUM; else -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(
            AiToolName.GET_WIFI_STATUS, "Lien Wi-Fi", link?.let { "${it.rssiDbm} dBm" } ?: "OFF", sev,
            linkedMapOf("Band" to (link?.band?.name ?: "-"), "Ch" to (link?.channel?.toString() ?: "-"), "PHY" to (link?.let { "${it.txLinkSpeedMbps}/${it.rxLinkSpeedMbps}" } ?: "-"))
        )
        return AiToolResult(AiToolName.GET_WIFI_STATUS, true, gson.toJson(payload), card, 0L)
    }

    private suspend fun runSmartDiagnose(anon: TelemetryAnonymizer): AiToolResult {
        val snap = dataSource.getWifiSnapshot()
        val gwIp = snap?.activeLink?.gatewayIp?.takeIf { it.isNotBlank() }
        val gwPing = gwIp?.let { dataSource.pingHost(it, 4) }
        val wanPing = dataSource.pingHost("1.1.1.1", 4)
        val dns = dataSource.measureDns("cloudflare.com")
        val report = smartDiagnose.evaluate(SmartDiagnoseInput(snap, gwPing, wanPing, dns))
        val payload = linkedMapOf(
            "story" to mapOf("headline" to report.story.headline, "grade" to report.story.overallGrade.letter, "score" to report.story.overallScore),
            "wifi" to mapOf("ssid" to anon.anonymizeSsid(report.wifiStage.ssid), "rssiDbm" to report.wifiStage.rssiDbm, "congestion" to report.wifiStage.congestionScore, "recChannel" to report.wifiStage.recommendedChannel),
            "gateway" to mapOf("ip" to anon.anonymizeIp(report.gatewayStage.gatewayIp, true), "rttMs" to report.gatewayStage.rttMs, "jitterMs" to report.gatewayStage.jitterMs, "lossPct" to report.gatewayStage.packetLossPct),
            "wan" to mapOf("rttMs" to report.wanDnsStage.wanRttMs, "lossPct" to report.wanDnsStage.wanLossPct, "dnsMs" to report.wanDnsStage.dnsLatencyMs),
            "grades" to report.usageGrades.associate { it.category.name to "${it.grade.letter}(${it.score})" },
            "rootCauses" to report.rootCauses.take(5).map { mapOf("sev" to it.severity.name, "title" to it.title, "fix" to it.remediation) }
        )
        val sev = report.rootCauses.firstOrNull()?.severity ?: DiagnoseSeverity.INFO
        val card = TelemetryCardData(
            AiToolName.RUN_SMART_DIAGNOSE, "Smart Diagnose", "${report.story.overallGrade.letter} · ${report.story.overallScore}", sev,
            report.usageGrades.associate { it.category.labelFr to it.grade.letter }
        )
        return AiToolResult(AiToolName.RUN_SMART_DIAGNOSE, true, gson.toJson(payload), card, 0L, diagnoseReport = report)
    }

    private suspend fun runScanChannels(): AiToolResult {
        val snap = dataSource.getWifiSnapshot()
        val obs = snap?.accessPoints.orEmpty().map(ChannelApObservation::fromScannedAp)
        val reports = ChannelRatingEngine.rateAllBands(obs, enabledBands = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6), excludeBssid = snap?.activeLink?.bssid)
        val summary = reports.entries.associate { (band, rep) ->
            val best = rep.bestNonDfsChannel ?: rep.bestChannel
            band.name to mapOf("bestCh" to best?.channel, "stars" to best?.stars, "score" to best?.qualityScore?.toInt(), "coCh" to best?.coChannelCount)
        }
        val metrics = reports.entries.associate { (band, rep) ->
            band.name to ((rep.bestNonDfsChannel ?: rep.bestChannel)?.let { "Ch ${it.channel} (${it.stars}★)" } ?: "-")
        }
        val card = TelemetryCardData(AiToolName.SCAN_CHANNELS, "Canaux RF", "${obs.size} APs", DiagnoseSeverity.INFO, metrics)
        return AiToolResult(AiToolName.SCAN_CHANNELS, true, gson.toJson(mapOf("apCount" to obs.size, "bands" to summary)), card, 0L)
    }

    private suspend fun runPingGatewayAndWan(anon: TelemetryAnonymizer): AiToolResult {
        val gwIp = dataSource.getWifiSnapshot()?.activeLink?.gatewayIp?.takeIf { it.isNotBlank() }
        val gw = gwIp?.let { dataSource.pingHost(it, 4) }
        val wan = dataSource.pingHost("1.1.1.1", 4)
        val dns = dataSource.measureDns("cloudflare.com")
        val payload = mapOf(
            "gateway" to mapOf("ip" to anon.anonymizeIp(gwIp, true), "avgMs" to gw?.avgMs, "jitterMs" to gw?.mdevMs, "lossPct" to gw?.lossPercent),
            "wan" to mapOf("target" to "1.1.1.1", "avgMs" to wan?.avgMs, "jitterMs" to wan?.mdevMs, "lossPct" to wan?.lossPercent),
            "dns" to mapOf("elapsedMs" to dns?.elapsedMs, "ok" to (dns != null && dns.error == null))
        )
        val loss = maxOf(gw?.lossPercent ?: 0.0, wan?.lossPercent ?: 0.0)
        val sev = when { loss >= 5.0 || (wan?.received ?: 0) == 0 -> DiagnoseSeverity.HIGH; loss > 0.5 -> DiagnoseSeverity.MEDIUM; else -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(
            AiToolName.PING_GATEWAY_AND_WAN, "Ping & DNS", if (loss > 0) "${loss.toInt()}% perte" else "OK", sev,
            linkedMapOf("GW" to (gw?.avgMs?.let { "%.1f ms".format(Locale.US, it) } ?: "-"), "WAN" to (wan?.avgMs?.let { "%.1f ms".format(Locale.US, it) } ?: "-"), "DNS" to (dns?.elapsedMs?.let { "$it ms" } ?: "-"))
        )
        return AiToolResult(AiToolName.PING_GATEWAY_AND_WAN, true, gson.toJson(payload), card, 0L)
    }

    private suspend fun runSecurityAudit(anon: TelemetryAnonymizer): AiToolResult {
        val aps = dataSource.getWifiSnapshot()?.accessPoints.orEmpty()
        val report = securityAuditor.audit(aps.map(AuditApObservation::fromScannedAp))
        val payload = mapOf(
            "riskScore" to report.riskScore, "riskGrade" to report.riskGrade.name, "auditedAps" to report.auditedApCount,
            "findings" to report.findings.take(6).map { mapOf("sev" to it.severity.name, "ssid" to anon.anonymizeSsid(it.ssid), "bssid" to anon.anonymizeMac(it.bssid), "title" to it.title) }
        )
        val sev = when (report.riskGrade) { RiskGrade.CRITICAL -> DiagnoseSeverity.CRITICAL; RiskGrade.HIGH -> DiagnoseSeverity.HIGH; RiskGrade.MODERATE -> DiagnoseSeverity.MEDIUM; RiskGrade.LOW -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(AiToolName.GET_SECURITY_AUDIT, "Audit Sécurité RF", report.riskGrade.name, sev, linkedMapOf("Score" to "${report.riskScore}/100", "APs" to "${report.auditedApCount}", "Alertes" to "${report.findings.size}"))
        return AiToolResult(AiToolName.GET_SECURITY_AUDIT, true, gson.toJson(payload), card, 0L)
    }

    private suspend fun runLanSummary(anon: TelemetryAnonymizer): AiToolResult {
        val hosts = dataSource.getLanHosts(128)
        val topVendors = hosts.map { it.vendor.ifBlank { "Inconnu" } }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(5).associate { it.key to it.value }
        val payload = mapOf(
            "hostCount" to hosts.size, "topVendors" to topVendors,
            "hostsWithOpenPorts" to hosts.count { it.openPorts.isNotEmpty() },
            "sample" to hosts.take(8).map { mapOf("ip" to anon.anonymizeIp(it.ip), "mac" to anon.anonymizeMac(it.mac), "vendor" to anon.sanitizeText(it.vendor, 24), "ports" to it.openPorts.take(6)) }
        )
        val card = TelemetryCardData(AiToolName.GET_LAN_SUMMARY, "Synthèse LAN", "${hosts.size} hôtes", DiagnoseSeverity.INFO, linkedMapOf("Hôtes" to "${hosts.size}", "Ports ouverts" to "${hosts.count { it.openPorts.isNotEmpty() }}"))
        return AiToolResult(AiToolName.GET_LAN_SUMMARY, true, gson.toJson(payload), card, 0L)
    }

    private suspend fun runSurveyStats(anon: TelemetryAnonymizer): AiToolResult {
        val idx = dataSource.getLatestSurveyIndex()
        val session = dataSource.getLatestSessionSummary()
        val speedtests = dataSource.getRecentSpeedtests(2)
        val payload = linkedMapOf<String, Any?>(
            "index" to idx?.let { mapOf("site" to anon.sanitizeText(it.siteName, 40), "distanceM" to it.distanceM, "apCount" to it.apCount, "deadzones" to it.deadzoneCount) },
            "session" to session?.let { mapOf("samples" to it.sampleCount, "distanceM" to it.totalDistanceMeters, "estimatedAps" to it.estimatedAps.size, "deadzones" to it.deadzones.size) },
            "recentSpeedtests" to speedtests.map { mapOf("mode" to it.mode.name, "downMbps" to it.downloadMbps, "upMbps" to it.uploadMbps, "pingMs" to it.pingMs) }
        )
        val aps = session?.estimatedAps?.size ?: idx?.apCount ?: 0
        val dz = session?.deadzones?.size ?: idx?.deadzoneCount ?: 0
        val card = TelemetryCardData(AiToolName.GET_LATEST_SURVEY_STATS, "Dernier Survey", "$aps APs", if (dz > 0) DiagnoseSeverity.MEDIUM else DiagnoseSeverity.INFO, linkedMapOf("APs" to "$aps", "Zones mortes" to "$dz"))
        return AiToolResult(AiToolName.GET_LATEST_SURVEY_STATS, true, gson.toJson(payload), card, 0L)
    }

    private companion object {
        const val MAX_TOOL_JSON_CHARS = 3_500
    }
}
