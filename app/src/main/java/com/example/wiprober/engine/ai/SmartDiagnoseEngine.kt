package com.example.wiprober.engine.ai

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.engine.network.DnsLookupResult
import com.example.wiprober.engine.network.NetToolsEngine
import com.example.wiprober.engine.network.PingStats
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.FindingSeverity
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.WifiGeneration
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.roundToInt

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

data class UsageGradeAssessment(
    val category: UsageCategory,
    val grade: UsageGrade,
    val score: Int,
    val bottleneck: String
)

data class RootCauseFinding(
    val id: String,
    val stage: DiagnoseStage,
    val severity: DiagnoseSeverity,
    val impactScore: Int,
    val title: String,
    val evidence: String,
    val remediation: String
)

data class PrioritizedFix(
    val priority: Int,
    val effort: FixEffort,
    val title: String,
    val action: String,
    val expectedGain: String
)

data class WifiLinkStageReport(
    val connected: Boolean,
    val ssid: String?,
    val bssid: String?,
    val rssiDbm: Int?,
    val band: RfBand,
    val channel: Int?,
    val channelWidthMhz: Int?,
    val generation: WifiGeneration,
    val txMbps: Int?,
    val rxMbps: Int?,
    val coChannelCount: Int,
    val adjacentOverlapCount: Int,
    val congestionScore: Int,
    val recommendedChannel: Int?,
    val stickyClientGainDbm: Int?
)

data class GatewayStageReport(
    val gatewayIp: String?,
    val reachable: Boolean,
    val rttMs: Double?,
    val jitterMs: Double?,
    val packetLossPct: Double
)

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

data class SecurityHygieneStageReport(
    val riskScore: Int,
    val riskGrade: RiskGrade,
    val criticalOrHighCount: Int,
    val activeSecurity: String?,
    val topFindings: List<String>
)

data class NetworkStory(
    val headline: String,
    val narrative: String,
    val overallScore: Int,
    val overallGrade: UsageGrade
)

data class SmartDiagnoseInput(
    val wifiSnapshot: WifiSpectrumSnapshot? = null,
    val gatewayPing: PingStats? = null,
    val wanPing: PingStats? = null,
    val dnsLookup: DnsLookupResult? = null,
    val securityAudit: SecurityAuditReport? = null,
    val wanTarget: String = "1.1.1.1",
    val timestampMs: Long = System.currentTimeMillis()
)

data class SmartDiagnoseReport(
    val timestampMs: Long,
    val story: NetworkStory,
    val wifiStage: WifiLinkStageReport,
    val gatewayStage: GatewayStageReport,
    val wanDnsStage: WanDnsStageReport,
    val securityStage: SecurityHygieneStageReport,
    val usageGrades: List<UsageGradeAssessment>,
    val rootCauses: List<RootCauseFinding>,
    val prioritizedFixes: List<PrioritizedFix>
)

/**
 * 100% offline deterministic 4-stage diagnostic pipeline:
 * Wi-Fi link -> Gateway -> WAN/DNS -> Security hygiene.
 */
class SmartDiagnoseEngine(
    private val securityAuditor: WifiSecurityAuditor = WifiSecurityAuditor()
) {
    fun evaluate(input: SmartDiagnoseInput): SmartDiagnoseReport {
        val wifi = evaluateWifi(input.wifiSnapshot)
        val gw = evaluateGateway(input.wifiSnapshot, input.gatewayPing)
        val wanDns = evaluateWanDns(input)
        val security = evaluateSecurity(input.wifiSnapshot, input.securityAudit)
        val rootCauses = rankRootCauses(wifi, gw, wanDns, security)
        val grades = computeUsageGrades(wifi, gw, wanDns)
        val fixes = buildPrioritizedFixes(wifi, rootCauses)
        val story = buildNetworkStory(wifi, gw, wanDns, security, rootCauses, grades)
        return SmartDiagnoseReport(
            timestampMs = input.timestampMs,
            story = story,
            wifiStage = wifi,
            gatewayStage = gw,
            wanDnsStage = wanDns,
            securityStage = security,
            usageGrades = grades,
            rootCauses = rootCauses,
            prioritizedFixes = fixes
        )
    }

    suspend fun runLive(
        snapshot: WifiSpectrumSnapshot?,
        netTools: NetToolsEngine,
        wanTarget: String = "1.1.1.1",
        dnsTestDomain: String = "cloudflare.com",
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ): SmartDiagnoseReport = coroutineScope {
        val gwIp = snapshot?.activeLink?.gatewayIp?.takeIf { it.isNotBlank() }
        val gwJob = async(dispatchers.io) {
            if (gwIp == null) null
            else withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) {
                netTools.ping(gwIp, count = 4, intervalMs = 250L, timeoutMs = 1_000).lastOrNull()?.stats
            }
        }
        val wanJob = async(dispatchers.io) {
            withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) {
                netTools.ping(wanTarget, count = 4, intervalMs = 250L, timeoutMs = 1_200).lastOrNull()?.stats
            }
        }
        val dnsJob = async(dispatchers.io) {
            withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) {
                netTools.dnsLookup(dnsTestDomain, timeoutMs = 3_000)
            }
        }
        evaluate(
            SmartDiagnoseInput(
                wifiSnapshot = snapshot,
                gatewayPing = gwJob.await(),
                wanPing = wanJob.await(),
                dnsLookup = dnsJob.await(),
                wanTarget = wanTarget
            )
        )
    }

    private fun evaluateWifi(snapshot: WifiSpectrumSnapshot?): WifiLinkStageReport {
        val link = snapshot?.activeLink ?: return WifiLinkStageReport(
            connected = false, ssid = null, bssid = null, rssiDbm = null, band = RfBand.UNKNOWN,
            channel = null, channelWidthMhz = null, generation = WifiGeneration.UNKNOWN,
            txMbps = null, rxMbps = null, coChannelCount = 0, adjacentOverlapCount = 0,
            congestionScore = 0, recommendedChannel = null, stickyClientGainDbm = null
        )
        val observations = snapshot.accessPoints.map(ChannelApObservation::fromScannedAp)
        var coCount = 0; var adjCount = 0; var congestion = 0; var recChannel: Int? = null
        if (link.band != RfBand.UNKNOWN && observations.isNotEmpty()) {
            val report = ChannelRatingEngine.rateBand(
                band = link.band,
                observations = observations,
                targetWidthMhz = (link.channelWidthMhz ?: 20).coerceAtLeast(20),
                excludeBssid = link.bssid
            )
            val current = link.channel?.let { ch -> report.ratings.firstOrNull { it.channel == ch } }
            if (current != null) {
                coCount = current.coChannelCount
                adjCount = current.adjacentChannelCount
                congestion = (100f - current.qualityScore).roundToInt().coerceIn(0, 100)
            }
            recChannel = (report.bestNonDfsChannel ?: report.bestChannel)?.channel
        }
        return WifiLinkStageReport(
            connected = true, ssid = link.ssid, bssid = link.bssid, rssiDbm = link.rssiDbm,
            band = link.band, channel = link.channel, channelWidthMhz = link.channelWidthMhz,
            generation = link.generation, txMbps = link.txLinkSpeedMbps, rxMbps = link.rxLinkSpeedMbps,
            coChannelCount = coCount, adjacentOverlapCount = adjCount, congestionScore = congestion,
            recommendedChannel = recChannel, stickyClientGainDbm = snapshot.stickyClientAlert?.gainDbm
        )
    }

    private fun evaluateGateway(snapshot: WifiSpectrumSnapshot?, ping: PingStats?): GatewayStageReport {
        val link = snapshot?.activeLink
        val probe = link?.gatewayProbe
        return if (ping != null && ping.sent > 0) {
            GatewayStageReport(
                gatewayIp = link?.gatewayIp, reachable = ping.received > 0,
                rttMs = ping.avgMs, jitterMs = ping.mdevMs, packetLossPct = ping.lossPercent
            )
        } else {
            GatewayStageReport(
                gatewayIp = link?.gatewayIp, reachable = probe?.reachable ?: false,
                rttMs = probe?.rttMs, jitterMs = probe?.jitterMs,
                packetLossPct = (probe?.packetLossPct ?: 0f).toDouble()
            )
        }
    }

    private fun evaluateWanDns(input: SmartDiagnoseInput): WanDnsStageReport {
        val wan = input.wanPing
        val dns = input.dnsLookup
        val dnsOk = dns != null && dns.error == null && (dns.ipv4Addresses.isNotEmpty() || dns.ipv6Addresses.isNotEmpty())
        return WanDnsStageReport(
            wanTarget = input.wanTarget,
            wanReachable = (wan?.received ?: 0) > 0,
            wanRttMs = wan?.avgMs,
            wanJitterMs = wan?.mdevMs,
            wanLossPct = wan?.lossPercent ?: 0.0,
            dnsServers = input.wifiSnapshot?.activeLink?.dnsServers.orEmpty(),
            dnsLatencyMs = dns?.elapsedMs,
            dnsHealthy = dnsOk,
            dnsError = dns?.error
        )
    }

    private fun evaluateSecurity(snapshot: WifiSpectrumSnapshot?, provided: SecurityAuditReport?): SecurityHygieneStageReport {
        val aps = snapshot?.accessPoints.orEmpty()
        val report = provided ?: securityAuditor.audit(aps.map(AuditApObservation::fromScannedAp))
        val activeBssid = snapshot?.activeLink?.bssid
        val activeSec = activeBssid?.let { b -> aps.firstOrNull { it.bssid.equals(b, ignoreCase = true) }?.security }
        val critOrHigh = report.findings.count { it.severity.rank >= FindingSeverity.HIGH.rank }
        val top = report.findings.sortedByDescending { it.severity.rank }.take(3).map { "${it.severity}: ${it.title}" }
        return SecurityHygieneStageReport(report.riskScore, report.riskGrade, critOrHigh, activeSec, top)
    }

    private fun rankRootCauses(
        wifi: WifiLinkStageReport, gw: GatewayStageReport, wan: WanDnsStageReport, sec: SecurityHygieneStageReport
    ): List<RootCauseFinding> = buildList {
        if (!wifi.connected) {
            add(RootCauseFinding("wifi_offline", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.CRITICAL, 100,
                "Wi-Fi déconnecté", "Aucun lien actif détecté.", "Reconnectez-vous au SSID ou vérifiez la radio Wi-Fi."))
        } else {
            val rssi = wifi.rssiDbm ?: -90
            if (rssi < -75) add(RootCauseFinding("wifi_rssi_crit", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 88,
                "Signal Wi-Fi très faible ($rssi dBm)", "Atténuation forte entraînant baisses de débit et retransmissions.",
                "Rapprochez-vous de la borne ou ajoutez un point d'accès / répéteur filaire."))
            else if (rssi < -67) add(RootCauseFinding("wifi_rssi_warn", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 55,
                "Signal Wi-Fi moyen ($rssi dBm)", "Marge limitée pour la 4K ou la voix temps réel.",
                "Optimisez l'emplacement de la borne ou basculez vers une cellule plus proche."))

            if (wifi.band == RfBand.GHZ_2_4 && wifi.channel != null && wifi.channel !in NON_OVERLAP_24) {
                add(RootCauseFinding("wifi_non_ortho_24", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 60,
                    "Canal 2.4 GHz chevauchant (ch ${wifi.channel})", "Seuls les canaux 1, 6 et 11 évitent le chevauchement partiel.",
                    "Fixez le routeur sur le canal ${wifi.recommendedChannel ?: 1} en 20 MHz."))
            }
            if (wifi.congestionScore >= 60) {
                add(RootCauseFinding("wifi_congestion", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 74,
                    "Congestion canal élevée (${wifi.congestionScore}/100)",
                    "${wifi.coChannelCount} co-canal, ${wifi.adjacentOverlapCount} adjacent(s).",
                    "Passez sur le canal recommandé ${wifi.recommendedChannel ?: 36} (ou bande 5/6 GHz)."))
            }
            val sticky = wifi.stickyClientGainDbm ?: 0
            if (sticky >= 8) add(RootCauseFinding("wifi_sticky", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 62,
                "Client collant détecté (+$sticky dB disponibles)", "Une autre borne du même SSID offre un meilleur signal.",
                "Désactivez/réactivez le Wi-Fi ou ajustez le roaming (802.11k/v/r, puissance Tx)."))
            val minPhy = listOfNotNull(wifi.txMbps, wifi.rxMbps).minOrNull()
            if (minPhy != null && minPhy < 50) add(RootCauseFinding("wifi_phy_crit", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 78,
                "Débit PHY très bas ($minPhy Mbps)", "TX ${wifi.txMbps ?: "-"} / RX ${wifi.rxMbps ?: "-"} Mbps.",
                "Utilisez la bande 5/6 GHz et vérifiez l'absence d'obstacle métallique."))
            else if (minPhy != null && minPhy < 150) add(RootCauseFinding("wifi_phy_low", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.LOW, 38,
                "Débit PHY modéré ($minPhy Mbps)", "TX ${wifi.txMbps ?: "-"} / RX ${wifi.rxMbps ?: "-"} Mbps.",
                "Privilégiez 5 GHz (80 MHz) si le signal dépasse -65 dBm."))
        }
        if (wifi.connected && gw.gatewayIp != null && !gw.reachable) {
            add(RootCauseFinding("gw_unreachable", DiagnoseStage.GATEWAY, DiagnoseSeverity.CRITICAL, 96,
                "Passerelle injoignable (${gw.gatewayIp})", "100% de perte vers le routeur local.",
                "Vérifiez le lien radio/DHCP et redémarrez le point d'accès."))
        } else if (gw.packetLossPct >= 2.0) {
            add(RootCauseFinding("gw_loss", DiagnoseStage.GATEWAY, DiagnoseSeverity.HIGH, 82,
                "Perte paquets passerelle (${fmt(gw.packetLossPct)}%)", "Instabilité entre le terminal et le routeur.",
                "Réduisez les interférences locales ou testez en câble Ethernet."))
        } else {
            if ((gw.rttMs ?: 0.0) > 15.0) add(RootCauseFinding("gw_rtt", DiagnoseStage.GATEWAY, DiagnoseSeverity.MEDIUM, 64,
                "Latence passerelle élevée (${fmt(gw.rttMs)} ms)", "RTT local anormalement haut (cible < 5 ms).",
                "Vérifiez la charge du routeur/AP et la congestion du canal."))
            if ((gw.jitterMs ?: 0.0) > 10.0) add(RootCauseFinding("gw_jitter", DiagnoseStage.GATEWAY, DiagnoseSeverity.MEDIUM, 66,
                "Gigue passerelle élevée (${fmt(gw.jitterMs)} ms)", "Impact direct sur les appels VoIP et le gaming.",
                "Évitez la bande 2.4 GHz saturée et activez le QoS/WMM."))
        }
        if (gw.reachable && !wan.wanReachable) {
            add(RootCauseFinding("wan_down_isp", DiagnoseStage.WAN_DNS, DiagnoseSeverity.CRITICAL, 95,
                "Panne WAN / FAI isolée", "La passerelle répond mais ${wan.wanTarget} est injoignable.",
                "Vérifiez la box/modem fibre/DSL et l'état du FAI."))
        } else {
            if (wan.wanLossPct > 1.0) add(RootCauseFinding("wan_loss", DiagnoseStage.WAN_DNS, DiagnoseSeverity.HIGH, 80,
                "Perte paquets WAN (${fmt(wan.wanLossPct)}%)", "Paquets perdus vers ${wan.wanTarget}.",
                "Contrôlez la ligne WAN ou contactez le support FAI."))
            if ((wan.wanRttMs ?: 0.0) > 60.0) add(RootCauseFinding("wan_rtt", DiagnoseStage.WAN_DNS, DiagnoseSeverity.MEDIUM, 58,
                "Latence WAN élevée (${fmt(wan.wanRttMs)} ms)", "Temps aller-retour Internet élevé vers ${wan.wanTarget}.",
                "Vérifiez l'absence de téléchargement saturant (bufferbloat)."))
        }
        if (wan.dnsLatencyMs != null && !wan.dnsHealthy) {
            add(RootCauseFinding("dns_fail", DiagnoseStage.WAN_DNS, DiagnoseSeverity.HIGH, 84,
                "Échec de résolution DNS", wan.dnsError ?: "Aucune adresse résolue.",
                "Testez un résolveur fiable (1.1.1.1 ou 9.9.9.9)."))
        } else if ((wan.dnsLatencyMs ?: 0L) > 80L) {
            add(RootCauseFinding("dns_slow", DiagnoseStage.WAN_DNS, DiagnoseSeverity.LOW, 42,
                "Résolution DNS lente (${wan.dnsLatencyMs} ms)", "Ralentit l'ouverture des pages Web.",
                "Configurez un DNS rapide (1.1.1.1 / 8.8.8.8 / 9.9.9.9) sur le routeur."))
        }
        if (sec.criticalOrHighCount > 0 || sec.riskGrade == RiskGrade.HIGH || sec.riskGrade == RiskGrade.CRITICAL) {
            add(RootCauseFinding("sec_risk", DiagnoseStage.SECURITY,
                if (sec.riskGrade == RiskGrade.CRITICAL) DiagnoseSeverity.CRITICAL else DiagnoseSeverity.HIGH,
                70 + (sec.riskScore / 5),
                "Hygiène sécurité RF à corriger (${sec.riskScore}/100)",
                sec.topFindings.joinToString(" | ").ifBlank { "Risque ${sec.riskGrade}." },
                "Activez WPA2-AES/WPA3-SAE, PMF et désactivez WPS."))
        }
    }.sortedWith(compareByDescending<RootCauseFinding> { it.severity.rank }.thenByDescending { it.impactScore })

    private fun computeUsageGrades(
        wifi: WifiLinkStageReport, gw: GatewayStageReport, wan: WanDnsStageReport
    ): List<UsageGradeAssessment> {
        if (!wifi.connected) return UsageCategory.entries.map {
            UsageGradeAssessment(it, UsageGrade.F, 0, "Wi-Fi déconnecté")
        }
        val rssi = wifi.rssiDbm ?: -90
        val phy = listOfNotNull(wifi.txMbps, wifi.rxMbps).minOrNull() ?: 50
        val loss = maxOf(gw.packetLossPct, wan.wanLossPct)
        val jitter = maxOf(gw.jitterMs ?: 0.0, wan.wanJitterMs ?: 0.0)
        val rtt = wan.wanRttMs ?: gw.rttMs ?: 0.0
        val dns = wan.dnsLatencyMs ?: 0L

        fun grade(cat: UsageCategory, base: Int, penalties: List<Pair<Int, String>>): UsageGradeAssessment {
            val totalPenalty = penalties.sumOf { it.first }
            val score = (base - totalPenalty).coerceIn(0, 100)
            val top = penalties.maxByOrNull { it.first }?.second ?: "Aucun goulot majeur"
            return UsageGradeAssessment(cat, UsageGrade.fromScore(score), score, top)
        }
        val wanDownPen = if (gw.reachable && !wan.wanReachable) listOf(75 to "WAN hors ligne") else emptyList()
        return listOf(
            grade(UsageCategory.WEB, 100, wanDownPen + listOfNotNull(
                if (dns > 80L || (wan.dnsLatencyMs != null && !wan.dnsHealthy)) (if (!wan.dnsHealthy) 45 else 15) to "DNS lent/en échec" else null,
                if (rssi < -75) 28 to "Signal faible" else null,
                if (loss > 1.0) (loss * 6).toInt().coerceAtMost(35) to "Perte paquets" else null
            )),
            grade(UsageCategory.STREAMING_4K, 100, wanDownPen + listOfNotNull(
                if (phy < 100) 40 to "Débit PHY limité" else if (phy < 200) 15 to "Marge débit serrée" else null,
                if (rssi < -72) 25 to "Signal faible" else null,
                if (loss > 0.5) (loss * 8).toInt().coerceAtMost(40) to "Perte paquets" else null,
                if (wifi.congestionScore >= 65) 16 to "Congestion canal" else null
            )),
            grade(UsageCategory.VOIP_CALLS, 100, wanDownPen + listOfNotNull(
                if (jitter > 10.0) ((jitter - 10.0) * 2.0).toInt().coerceAtMost(35) to "Gigue élevée" else null,
                if (loss > 0.2) (loss * 12).toInt().coerceAtMost(45) to "Perte paquets" else null,
                if (rtt > 80.0) 18 to "Latence élevée" else null,
                if (wifi.stickyClientGainDbm != null && wifi.stickyClientGainDbm >= 8) 12 to "Client collant" else null
            )),
            grade(UsageCategory.GAMING, 100, wanDownPen + listOfNotNull(
                if (rtt > 40.0) ((rtt - 40.0) * 0.7).toInt().coerceAtMost(40) to "Latence élevée" else null,
                if (jitter > 5.0) ((jitter - 5.0) * 2.5).toInt().coerceAtMost(35) to "Gigue élevée" else null,
                if (loss > 0.0) (loss * 15).toInt().coerceAtMost(50) to "Perte paquets" else null,
                if (wifi.congestionScore >= 55) 15 to "Congestion canal" else null
            ))
        )
    }

    private fun buildPrioritizedFixes(wifi: WifiLinkStageReport, causes: List<RootCauseFinding>): List<PrioritizedFix> =
        causes.take(5).mapIndexed { idx, c ->
            val effort = when (c.id) {
                "wifi_rssi_crit" -> FixEffort.HARDWARE
                "wifi_non_ortho_24", "wifi_congestion", "sec_risk", "dns_slow", "dns_fail" -> FixEffort.ROUTER_CONFIG
                else -> if (wifi.band == RfBand.GHZ_2_4 && c.stage == DiagnoseStage.WIFI_LINK) FixEffort.ROUTER_CONFIG else FixEffort.QUICK
            }
            val gain = when {
                c.impactScore >= 85 -> "Critique (+25 à +50 pts)"
                c.impactScore >= 60 -> "Élevé (+10 à +25 pts)"
                else -> "Modéré (+5 à +12 pts)"
            }
            PrioritizedFix(idx + 1, effort, c.title, c.remediation, gain)
        }

    private fun buildNetworkStory(
        wifi: WifiLinkStageReport, gw: GatewayStageReport, wan: WanDnsStageReport,
        sec: SecurityHygieneStageReport, causes: List<RootCauseFinding>, grades: List<UsageGradeAssessment>
    ): NetworkStory {
        val avgGradeScore = if (grades.isEmpty()) 0 else grades.sumOf { it.score } / grades.size
        val secBonus = (100 - sec.riskScore).coerceIn(0, 100)
        val overall = (avgGradeScore * 0.85 + secBonus * 0.15).roundToInt().coerceIn(0, 100)
        val overallGrade = UsageGrade.fromScore(overall)
        val top = causes.firstOrNull()
        val headline = if (top == null) "Réseau sain (Note ${overallGrade.letter} · $overall/100)"
        else "${top.title} — Note globale ${overallGrade.letter} ($overall/100)"
        val narrative = buildString {
            if (!wifi.connected) append("Aucun lien Wi-Fi actif. ")
            else append("Lien Wi-Fi sur ${wifi.band.name} canal ${wifi.channel ?: "-"} (${wifi.rssiDbm ?: "-"} dBm, congestion ${wifi.congestionScore}/100). ")
            append("Passerelle ${gw.gatewayIp ?: "n/a"}: ")
            append(if (gw.reachable) "RTT ${fmt(gw.rttMs)} ms, gigue ${fmt(gw.jitterMs)} ms, perte ${fmt(gw.packetLossPct)}%. " else "injoignable. ")
            append("WAN (${wan.wanTarget}): ")
            append(if (wan.wanReachable) "RTT ${fmt(wan.wanRttMs)} ms, perte ${fmt(wan.wanLossPct)}%, DNS ${wan.dnsLatencyMs ?: "-"} ms. " else "non mesuré ou injoignable. ")
            append("Sécurité RF: ${sec.riskGrade} (${sec.riskScore}/100).")
        }
        return NetworkStory(headline, narrative, overall, overallGrade)
    }

    private fun fmt(v: Double?): String = v?.let { "%.1f".format(Locale.US, it) } ?: "-"

    private companion object {
        const val LIVE_PROBE_TIMEOUT_MS = 5_000L
        val NON_OVERLAP_24 = setOf(1, 6, 11)
    }
}
