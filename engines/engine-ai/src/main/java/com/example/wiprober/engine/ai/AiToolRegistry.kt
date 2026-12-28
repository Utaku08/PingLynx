package com.example.wiprober.engine.ai

import com.example.wiprober.JsonModel
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.mapper.engine.RfBand
import com.google.gson.GsonBuilder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

enum class AiToolName(val wireName: String, val description: String) {
    GET_WIFI_STATUS("get_wifi_status", "Active Wi-Fi link, RSSI, band, channel, PHY rates, sticky client."),
    RUN_SMART_DIAGNOSE("run_smart_diagnose", "Full offline 4-stage Smart Diagnose: Network Story, A-F grades, root causes, fixes."),
    SCAN_CHANNELS("scan_channels", "Channel congestion, co/adjacent interference, and 1-5 star recommendations per band."),
    PING_GATEWAY_AND_WAN("ping_gateway_and_wan", "Live latency, jitter, packet loss to gateway and WAN plus DNS resolution timing."),
    GET_SECURITY_AUDIT("get_security_audit", "Passive Wi-Fi RF security audit score, risk grade, and findings."),
    GET_LAN_SUMMARY("get_lan_summary", "Summary of discovered LAN hosts, top vendors, services, and open port counts."),
    GET_LATEST_SURVEY_STATS("get_latest_survey_stats", "Latest site-survey coverage, AP spacing, deadzones, and speedtests.");

    companion object {
        fun fromWireName(name: String): AiToolName? =
            entries.firstOrNull { it.wireName.equals(name.trim(), ignoreCase = true) }
    }
}

@JsonModel
data class TelemetryCardData(
    val tool: AiToolName,
    val title: String,
    val badge: String,
    val severity: DiagnoseSeverity,
    val metrics: Map<String, String>,
    val degraded: AiDegradedInfo? = null
)

@JsonModel
data class AiToolResult(
    val tool: AiToolName,
    val ok: Boolean,
    val degraded: Boolean = false,
    val degradedInfo: AiDegradedInfo? = null,
    val compactJson: String,
    val summaryCard: TelemetryCardData,
    val durationMs: Long,
    val diagnoseReport: SmartDiagnoseReport? = null,
    val error: String? = null
)

/**
 * Strictly read-only allowlisted 7-tool bridge grounded on live `EngineBus` snapshots (`M1`, `M2`, `M4`, `M5`).
 * Guarantees valid bounded JSON (`<=3500 chars`) and explicit `DEGRADED` status on missing permissions/toggles.
 */
class AiToolRegistry(
    private val dataSource: AiTelemetryDataSource,
    private val smartDiagnose: SmartDiagnoseEngine = SmartDiagnoseEngine(),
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
                compactJson = gson.toJson(mapOf("status" to "ERROR", "error" to "Tool not allowlisted")),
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
            val safeJson = boundJson(tool, res.compactJson, res.degradedInfo)
            res.copy(compactJson = safeJson, durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            val errMsg = e.message?.take(120) ?: "Probe failed"
            AiToolResult(
                tool = tool, ok = false,
                compactJson = gson.toJson(mapOf("tool" to tool.wireName, "status" to "ERROR", "error" to errMsg)),
                summaryCard = TelemetryCardData(tool, tool.wireName, "ERR", DiagnoseSeverity.HIGH, mapOf("status" to "error")),
                durationMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L),
                error = errMsg
            )
        }
    }

    private suspend fun runWifiStatus(anon: TelemetryAnonymizer): AiToolResult {
        val degraded = dataSource.checkWifiAccess()
        val snap = dataSource.getWifiSnapshot(forceRefresh = true)
        val hasLink = snap != null && (snap.connectedRssiDbm != null || snap.connectedBssid.isNotBlank() || snap.connectedSsid.isNotBlank())
        if (!hasLink && degraded != null) return degradedResult(AiToolName.GET_WIFI_STATUS, "Lien Wi-Fi", degraded)

        val payload = if (!hasLink) {
            linkedMapOf<String, Any?>(
                "status" to if (snap?.wifiEnabled == false) "DEGRADED" else "OK",
                "connected" to false,
                "wifiEnabled" to (snap?.wifiEnabled ?: false),
                "degradeReason" to snap?.degradedReason
            )
        } else {
            val freq = snap.connectedFrequencyMhz ?: 0
            linkedMapOf<String, Any?>(
                "status" to "OK",
                "connected" to true,
                "ssid" to anon.anonymizeSsid(snap.connectedSsid),
                "bssid" to anon.anonymizeMac(snap.connectedBssid),
                "rssiDbm" to snap.connectedRssiDbm,
                "band" to WifiRadioCodec.band(freq).name,
                "channel" to (snap.connectedChannel ?: WifiRadioCodec.channel(freq)),
                "widthMhz" to snap.connectedChannelWidthMhz,
                "generation" to snap.connectedGeneration.ifBlank { "Unknown" },
                "txMbps" to snap.txLinkSpeedMbps,
                "rxMbps" to snap.rxLinkSpeedMbps,
                "gateway" to anon.anonymizeIp(snap.gatewayIp, isGateway = true),
                "localIp" to anon.anonymizeIp(snap.localIp),
                "dns" to snap.dnsServers.take(3).mapNotNull { anon.anonymizeIp(it) },
                "stickyGainDbm" to snap.stickyClientGainDbm,
                "apCount" to snap.observations.size
            )
        }
        val rssi = snap?.connectedRssiDbm
        val sev = when { !hasLink -> DiagnoseSeverity.HIGH; (rssi ?: -90) < -75 -> DiagnoseSeverity.HIGH; (rssi ?: -90) < -67 -> DiagnoseSeverity.MEDIUM; else -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(
            tool = AiToolName.GET_WIFI_STATUS,
            title = "Lien Wi-Fi",
            badge = rssi?.let { "$it dBm" } ?: if (snap?.wifiEnabled == false) "OFF" else "N/A",
            severity = sev,
            metrics = linkedMapOf(
                "Band" to (snap?.connectedFrequencyMhz?.let { WifiRadioCodec.band(it).name } ?: "-"),
                "Ch" to ((snap?.connectedChannel ?: snap?.connectedFrequencyMhz?.let(WifiRadioCodec::channel))?.toString() ?: "-"),
                "PHY" to if (snap?.txLinkSpeedMbps != null || snap?.rxLinkSpeedMbps != null) "${snap.txLinkSpeedMbps ?: "-"}/${snap.rxLinkSpeedMbps ?: "-"}" else "-"
            )
        )
        return AiToolResult(AiToolName.GET_WIFI_STATUS, true, compactJson = gson.toJson(payload), summaryCard = card, durationMs = 0L)
    }

    private suspend fun runSmartDiagnose(anon: TelemetryAnonymizer): AiToolResult {
        val report = smartDiagnose.runLive(dataSource, dispatchers = dispatchers)
        val degraded = dataSource.checkWifiAccess()
        val payload = linkedMapOf<String, Any?>(
            "status" to if (!report.wifiStage.connected && degraded != null) "DEGRADED" else "OK",
            "story" to mapOf("headline" to report.story.headline, "grade" to report.story.overallGrade.letter, "score" to report.story.overallScore),
            "wifi" to mapOf(
                "connected" to report.wifiStage.connected,
                "ssid" to anon.anonymizeSsid(report.wifiStage.ssid),
                "rssiDbm" to report.wifiStage.rssiDbm,
                "band" to report.wifiStage.band.name,
                "channel" to report.wifiStage.channel,
                "congestion" to report.wifiStage.congestionScore,
                "recChannel" to report.wifiStage.recommendedChannel
            ),
            "gateway" to mapOf(
                "ip" to anon.anonymizeIp(report.gatewayStage.gatewayIp, true),
                "reachable" to report.gatewayStage.reachable,
                "rttMs" to report.gatewayStage.rttMs,
                "jitterMs" to report.gatewayStage.jitterMs,
                "lossPct" to report.gatewayStage.packetLossPct
            ),
            "wan" to mapOf(
                "reachable" to report.wanDnsStage.wanReachable,
                "rttMs" to report.wanDnsStage.wanRttMs,
                "jitterMs" to report.wanDnsStage.wanJitterMs,
                "lossPct" to report.wanDnsStage.wanLossPct,
                "dnsMs" to report.wanDnsStage.dnsLatencyMs,
                "dnsOk" to report.wanDnsStage.dnsHealthy
            ),
            "survey" to mapOf(
                "apCount" to report.spatialStage.estimatedApCount,
                "deadzones" to report.spatialStage.deadzoneCount,
                "meanApSpacingM" to report.spatialStage.meanApSpacingMeters,
                "coveragePct" to report.spatialStage.coveragePct
            ),
            "security" to mapOf("riskScore" to report.securityStage.riskScore, "riskGrade" to report.securityStage.riskGrade.name),
            "grades" to report.usageGrades.associate { it.category.name to "${it.grade.letter}(${it.score})" },
            "rootCauses" to report.rootCauses.take(5).map { mapOf("sev" to it.severity.name, "title" to it.title, "fix" to it.remediation) }
        )
        val sev = report.rootCauses.firstOrNull()?.severity ?: DiagnoseSeverity.INFO
        val card = TelemetryCardData(
            tool = AiToolName.RUN_SMART_DIAGNOSE,
            title = "Smart Diagnose",
            badge = "${report.story.overallGrade.letter} · ${report.story.overallScore}",
            severity = sev,
            metrics = report.usageGrades.associate { it.category.labelFr to it.grade.letter },
            degraded = if (!report.wifiStage.connected) degraded else null
        )
        return AiToolResult(
            tool = AiToolName.RUN_SMART_DIAGNOSE,
            ok = true,
            degraded = !report.wifiStage.connected && degraded != null,
            degradedInfo = if (!report.wifiStage.connected) degraded else null,
            compactJson = gson.toJson(payload),
            summaryCard = card,
            durationMs = 0L,
            diagnoseReport = report
        )
    }

    private suspend fun runScanChannels(): AiToolResult {
        val degraded = dataSource.checkWifiAccess()
        val snap = dataSource.getWifiSnapshot(forceRefresh = true)
        val obs = snap?.observations.orEmpty()
        if (obs.isEmpty() && degraded != null) return degradedResult(AiToolName.SCAN_CHANNELS, "Canaux RF", degraded)
        val reports = AiChannelScorer.rateAllBands(obs, excludeBssid = snap?.connectedBssid)
        val summary = reports.entries.associate { (band, rep) ->
            val best = rep.bestNonDfsChannel ?: rep.bestChannel
            band.name to mapOf("bestCh" to best?.channel, "stars" to best?.stars, "score" to best?.qualityScore?.toInt(), "coCh" to best?.coChannelCount)
        }
        val metrics = reports.entries.associate { (band, rep) ->
            band.name to ((rep.bestNonDfsChannel ?: rep.bestChannel)?.let { "Ch ${it.channel} (${it.stars}★)" } ?: "-")
        }
        val card = TelemetryCardData(AiToolName.SCAN_CHANNELS, "Canaux RF", "${obs.size} APs", DiagnoseSeverity.INFO, metrics)
        return AiToolResult(AiToolName.SCAN_CHANNELS, true, compactJson = gson.toJson(mapOf("status" to "OK", "apCount" to obs.size, "bands" to summary)), summaryCard = card, durationMs = 0L)
    }

    private suspend fun runPingGatewayAndWan(anon: TelemetryAnonymizer): AiToolResult {
        val net = dataSource.getNetworkSummary()
        val gwIp = dataSource.getWifiSnapshot()?.gatewayIp?.takeIf { it.isNotBlank() } ?: net?.gatewayIp?.takeIf { it.isNotBlank() }
        val gw = gwIp?.let { dataSource.pingHost(it, 4) }
        val wan = dataSource.pingHost("1.1.1.1", 4)
        val dns = dataSource.measureDns("cloudflare.com")
        val gwAvg = gw?.avgMs ?: net?.lastPingMs
        val gwJitter = gw?.jitterMs ?: net?.lastJitterMs
        val gwLoss = gw?.lossPercent ?: net?.lastPacketLossPct ?: 0.0
        val wanAvg = wan?.avgMs ?: net?.wanRttMs
        val wanJitter = wan?.jitterMs ?: net?.wanJitterMs
        val wanLoss = wan?.lossPercent ?: net?.wanLossPct ?: 0.0
        val dnsMs = dns?.elapsedMs ?: net?.dnsLatencyMs
        val dnsOk = if (dns != null) dns.error == null && (dns.ipv4Addresses.isNotEmpty() || dns.ipv6Addresses.isNotEmpty()) else net?.dnsHealthy == true
        val payload = mapOf(
            "status" to if (gwAvg == null && wanAvg == null && dnsMs == null) "DEGRADED" else "OK",
            "gateway" to mapOf("ip" to anon.anonymizeIp(gwIp, true), "avgMs" to gwAvg, "jitterMs" to gwJitter, "lossPct" to gwLoss),
            "wan" to mapOf("target" to "1.1.1.1", "avgMs" to wanAvg, "jitterMs" to wanJitter, "lossPct" to wanLoss),
            "dns" to mapOf("elapsedMs" to dnsMs, "ok" to dnsOk)
        )
        val loss = maxOf(gwLoss, wanLoss)
        val sev = when { loss >= 5.0 || (wan != null && wan.received == 0) -> DiagnoseSeverity.HIGH; loss > 0.5 -> DiagnoseSeverity.MEDIUM; else -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(
            AiToolName.PING_GATEWAY_AND_WAN, "Ping & DNS", if (loss > 0.0) "${loss.toInt()}% perte" else if (wanAvg != null || gwAvg != null) "OK" else "DEGRADED", sev,
            linkedMapOf("GW" to fmtMs(gwAvg), "WAN" to fmtMs(wanAvg), "DNS" to (dnsMs?.let { "$it ms" } ?: "-"))
        )
        return AiToolResult(AiToolName.PING_GATEWAY_AND_WAN, true, compactJson = gson.toJson(payload), summaryCard = card, durationMs = 0L)
    }

    private suspend fun runSecurityAudit(anon: TelemetryAnonymizer): AiToolResult {
        val degraded = dataSource.checkWifiAccess()
        val snap = dataSource.getWifiSnapshot(forceRefresh = true)
        val busSec = dataSource.getSecuritySummary()
        val obs = snap?.observations.orEmpty()
        if (obs.isEmpty() && busSec == null && degraded != null) return degradedResult(AiToolName.GET_SECURITY_AUDIT, "Audit Sécurité RF", degraded)

        val audit = dataSource.getSecurityAudit(snap) ?: if (obs.isNotEmpty()) AiPassiveSecurityFallback.audit(obs) else null
        val riskScore = audit?.riskScore ?: busSec?.riskScore ?: 0
        val riskGrade = audit?.riskGrade ?: RiskGrade.entries.firstOrNull { it.name.equals(busSec?.riskGrade, true) } ?: RiskGrade.LOW
        val auditedAps = audit?.auditedApCount ?: busSec?.auditedApCount ?: obs.size
        val findingsJson = audit?.findings?.take(6)?.map {
            mapOf("sev" to it.severity.name, "ssid" to anon.anonymizeSsid(it.ssid), "bssid" to anon.anonymizeMac(it.bssid), "title" to it.title)
        } ?: busSec?.topFindings?.map { mapOf("summary" to anon.sanitizeText(it, 90)) }.orEmpty()
        val payload = mapOf(
            "status" to "OK",
            "riskScore" to riskScore,
            "riskGrade" to riskGrade.name,
            "auditedAps" to auditedAps,
            "unknownDevices" to (busSec?.unknownDeviceCount ?: 0),
            "trackerSuspects" to (busSec?.trackerSuspectCount ?: 0),
            "findings" to findingsJson
        )
        val sev = when (riskGrade) { RiskGrade.CRITICAL -> DiagnoseSeverity.CRITICAL; RiskGrade.HIGH -> DiagnoseSeverity.HIGH; RiskGrade.MODERATE -> DiagnoseSeverity.MEDIUM; RiskGrade.LOW -> DiagnoseSeverity.INFO }
        val card = TelemetryCardData(
            AiToolName.GET_SECURITY_AUDIT, "Audit Sécurité RF", riskGrade.name, sev,
            linkedMapOf("Score" to "$riskScore/100", "APs" to "$auditedAps", "Alertes" to "${findingsJson.size}")
        )
        return AiToolResult(AiToolName.GET_SECURITY_AUDIT, true, compactJson = gson.toJson(payload), summaryCard = card, durationMs = 0L)
    }

    private suspend fun runLanSummary(anon: TelemetryAnonymizer): AiToolResult {
        val net = dataSource.getNetworkSummary()
        val hosts = dataSource.getLanHosts(128)
        val topVendors = hosts.map { it.vendor.ifBlank { "Inconnu" } }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(5).associate { it.key to it.value }
        val hostCount = maxOf(hosts.size, net?.lanHostCount ?: 0)
        val openPortHosts = hosts.count { it.openPorts.isNotEmpty() }
        val payload = mapOf(
            "status" to "OK",
            "activeIp" to anon.anonymizeIp(net?.activeIp),
            "gatewayIp" to anon.anonymizeIp(net?.gatewayIp, isGateway = true),
            "hostCount" to hostCount,
            "topVendors" to topVendors,
            "hostsWithOpenPorts" to openPortHosts,
            "lastDownMbps" to net?.lastDownloadMbps,
            "lastUpMbps" to net?.lastUploadMbps,
            "sample" to hosts.take(8).map { mapOf("ip" to anon.anonymizeIp(it.ip), "mac" to anon.anonymizeMac(it.mac), "vendor" to anon.sanitizeText(it.vendor, 24), "ports" to it.openPorts.take(6)) }
        )
        val card = TelemetryCardData(
            AiToolName.GET_LAN_SUMMARY, "Synthèse LAN", "$hostCount hôtes", DiagnoseSeverity.INFO,
            linkedMapOf("Hôtes" to "$hostCount", "Ports ouverts" to "$openPortHosts")
        )
        return AiToolResult(AiToolName.GET_LAN_SUMMARY, true, compactJson = gson.toJson(payload), summaryCard = card, durationMs = 0L)
    }

    private suspend fun runSurveyStats(anon: TelemetryAnonymizer): AiToolResult {
        val spatial = dataSource.getSpatialSummary()
        val idx = dataSource.getLatestSurveyIndex()
        val session = dataSource.getLatestSessionSummary()
        val speedtests = dataSource.getRecentSpeedtests(2)
        val payload = linkedMapOf<String, Any?>(
            "status" to "OK",
            "liveSpatial" to spatial?.let {
                mapOf(
                    "samples" to it.liveSampleCount, "estimatedAps" to it.estimatedApCount,
                    "deadzones" to it.deadzoneCount, "worstRssiDbm" to it.worstDeadzoneRssiDbm,
                    "meanApSpacingM" to it.meanApSpacingMeters, "minApSpacingM" to it.minApSpacingMeters,
                    "coveragePct" to it.coveragePctAboveThreshold
                )
            },
            "index" to idx?.let { mapOf("site" to anon.sanitizeText(it.siteName, 40), "distanceM" to it.distanceM, "apCount" to it.apCount, "deadzones" to it.deadzoneCount) },
            "session" to session?.let { mapOf("samples" to it.sampleCount, "distanceM" to it.totalDistanceMeters, "estimatedAps" to it.estimatedAps.size, "deadzones" to it.deadzones.size) },
            "recentSpeedtests" to speedtests.map { mapOf("mode" to it.mode.name, "downMbps" to it.downloadMbps, "upMbps" to it.uploadMbps, "pingMs" to it.pingMs) }
        )
        val aps = spatial?.estimatedApCount?.takeIf { it > 0 } ?: session?.estimatedAps?.size ?: idx?.apCount ?: 0
        val dz = spatial?.deadzoneCount?.takeIf { it > 0 } ?: session?.deadzones?.size ?: idx?.deadzoneCount ?: 0
        val metrics = linkedMapOf("APs" to "$aps", "Zones mortes" to "$dz")
        spatial?.meanApSpacingMeters?.let { metrics["Espacement"] = "%.1f m".format(Locale.US, it) }
        spatial?.coveragePctAboveThreshold?.let { metrics["Couverture"] = "%.0f%%".format(Locale.US, it) }
        val card = TelemetryCardData(AiToolName.GET_LATEST_SURVEY_STATS, "Dernier Survey", "$aps APs", if (dz > 0) DiagnoseSeverity.MEDIUM else DiagnoseSeverity.INFO, metrics)
        return AiToolResult(AiToolName.GET_LATEST_SURVEY_STATS, true, compactJson = gson.toJson(payload), summaryCard = card, durationMs = 0L)
    }

    private fun degradedResult(tool: AiToolName, title: String, info: AiDegradedInfo): AiToolResult {
        val json = gson.toJson(
            mapOf("tool" to tool.wireName, "status" to "DEGRADED", "degradeCode" to info.code, "degradeReason" to info.reason, "remediation" to info.remediation)
        )
        val card = TelemetryCardData(
            tool = tool, title = title, badge = "DEGRADED", severity = DiagnoseSeverity.MEDIUM,
            metrics = linkedMapOf("État" to info.code, "Action" to (info.remediation ?: "Vérifier permissions")),
            degraded = info
        )
        return AiToolResult(tool, ok = true, degraded = true, degradedInfo = info, compactJson = json, summaryCard = card, durationMs = 0L)
    }

    private fun boundJson(tool: AiToolName, raw: String, degraded: AiDegradedInfo?): String =
        if (raw.length <= MAX_TOOL_JSON_CHARS) raw
        else gson.toJson(
            mapOf("tool" to tool.wireName, "status" to if (degraded != null) "DEGRADED" else "OK", "truncated" to true, "preview" to raw.take(MAX_TOOL_JSON_CHARS - 200))
        )

    private fun fmtMs(v: Double?): String = v?.let { "%.1f ms".format(Locale.US, it) } ?: "-"

    private companion object {
        const val MAX_TOOL_JSON_CHARS = 3_500
    }
}
