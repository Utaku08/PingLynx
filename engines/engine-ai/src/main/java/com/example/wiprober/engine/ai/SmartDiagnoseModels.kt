package com.example.wiprober.engine.ai

import com.example.wiprober.JsonModel
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.BusSecuritySummary
import com.example.wiprober.engine.bus.BusSpatialSummary
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.mapper.engine.RfBand

enum class DiagnoseStage { WIFI_LINK, GATEWAY, WAN_DNS, SECURITY }

enum class DiagnoseSeverity(val rank: Int) { INFO(0), LOW(1), MEDIUM(2), HIGH(3), CRITICAL(4) }

enum class FixEffort { QUICK, ROUTER_CONFIG, HARDWARE }

enum class UsageCategory(val labelFr: String) {
    WEB("Web"),
    STREAMING_4K("Streaming 4K"),
    VOIP_CALLS("Appels/VoIP"),
    GAMING("Gaming")
}

enum class UsageGrade(val letter: String, val minScore: Int) {
    A("A", 88), B("B", 74), C("C", 58), D("D", 42), E("E", 25), F("F", 0);

    companion object {
        fun fromScore(score: Int): UsageGrade {
            val s = score.coerceIn(0, 100)
            return entries.firstOrNull { s >= it.minScore } ?: F
        }
    }
}

@JsonModel
data class AiDegradedInfo(
    val code: String,
    val reason: String,
    val remediation: String? = null
)

@JsonModel
data class UsageGradeAssessment(
    val category: UsageCategory,
    val grade: UsageGrade,
    val score: Int,
    val bottleneck: String
)

@JsonModel
data class RootCauseFinding(
    val id: String,
    val stage: DiagnoseStage,
    val severity: DiagnoseSeverity,
    val impactScore: Int,
    val title: String,
    val evidence: String,
    val remediation: String
)

@JsonModel
data class PrioritizedFix(
    val priority: Int,
    val effort: FixEffort,
    val title: String,
    val action: String,
    val expectedGain: String
)

@JsonModel
data class WifiLinkStageReport(
    val connected: Boolean,
    val ssid: String?,
    val bssid: String?,
    val rssiDbm: Int?,
    val band: RfBand,
    val channel: Int?,
    val channelWidthMhz: Int?,
    val generation: String,
    val txMbps: Int?,
    val rxMbps: Int?,
    val coChannelCount: Int,
    val adjacentOverlapCount: Int,
    val congestionScore: Int,
    val recommendedChannel: Int?,
    val stickyClientGainDbm: Int?,
    val degradedReason: String? = null
)

@JsonModel
data class GatewayStageReport(
    val gatewayIp: String?,
    val reachable: Boolean,
    val rttMs: Double?,
    val jitterMs: Double?,
    val packetLossPct: Double
)

@JsonModel
data class WanDnsStageReport(
    val wanTarget: String,
    val wanReachable: Boolean,
    val wanRttMs: Double?,
    val wanJitterMs: Double?,
    val wanLossPct: Double,
    val dnsServers: List<String>,
    val dnsLatencyMs: Long?,
    val dnsHealthy: Boolean,
    val dnsError: String?
)

@JsonModel
data class SurveySpatialStageReport(
    val sampleCount: Int,
    val estimatedApCount: Int,
    val deadzoneCount: Int,
    val worstDeadzoneRssiDbm: Double?,
    val meanApSpacingMeters: Double?,
    val minApSpacingMeters: Double?,
    val coveragePct: Double?
)

@JsonModel
data class SecurityHygieneStageReport(
    val riskScore: Int,
    val riskGrade: RiskGrade,
    val criticalOrHighCount: Int,
    val activeSecurity: String?,
    val topFindings: List<String>,
    val unknownDeviceCount: Int = 0,
    val trackerSuspectCount: Int = 0
)

@JsonModel
data class NetworkStory(
    val headline: String,
    val narrative: String,
    val overallScore: Int,
    val overallGrade: UsageGrade
)

@JsonModel
data class AiPingMetrics(
    val sent: Int,
    val received: Int,
    val lossPercent: Double,
    val minMs: Double?,
    val avgMs: Double?,
    val maxMs: Double?,
    val jitterMs: Double?
)

@JsonModel
data class AiDnsMetrics(
    val domain: String,
    val ipv4Addresses: List<String>,
    val ipv6Addresses: List<String>,
    val elapsedMs: Long,
    val error: String?
)

@JsonModel
data class AiSurveySpatialSnapshot(
    val sampleCount: Int = 0,
    val estimatedApCount: Int = 0,
    val deadzoneCount: Int = 0,
    val worstDeadzoneRssiDbm: Double? = null,
    val meanApSpacingMeters: Double? = null,
    val minApSpacingMeters: Double? = null,
    val coveragePct: Double? = null
)

@JsonModel
data class AiSecurityProbeSnapshot(
    val riskScore: Int = 0,
    val riskGrade: RiskGrade = RiskGrade.LOW,
    val criticalOrHighCount: Int = 0,
    val topFindings: List<String> = emptyList(),
    val unknownDeviceCount: Int = 0,
    val trackerSuspectCount: Int = 0
)

data class SmartDiagnoseInput(
    val wifiSnapshot: BusWifiSnapshot? = null,
    val networkSummary: BusNetworkSummary? = null,
    val spatialSummary: BusSpatialSummary? = null,
    val securitySummary: BusSecuritySummary? = null,
    val gatewayPing: AiPingMetrics? = null,
    val wanPing: AiPingMetrics? = null,
    val dnsLookup: AiDnsMetrics? = null,
    val surveyFallback: AiSurveySpatialSnapshot? = null,
    val securityAudit: SecurityAuditReport? = null,
    val wanTarget: String = "1.1.1.1",
    val wifiDegraded: AiDegradedInfo? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

@JsonModel
data class SmartDiagnoseReport(
    val timestampMs: Long,
    val story: NetworkStory,
    val wifiStage: WifiLinkStageReport,
    val gatewayStage: GatewayStageReport,
    val wanDnsStage: WanDnsStageReport,
    val spatialStage: SurveySpatialStageReport,
    val securityStage: SecurityHygieneStageReport,
    val usageGrades: List<UsageGradeAssessment>,
    val rootCauses: List<RootCauseFinding>,
    val prioritizedFixes: List<PrioritizedFix>
)
