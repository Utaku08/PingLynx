package com.example.wiprober.engine.ai

import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.engine.bus.BusNetworkSummary
import com.example.wiprober.engine.bus.BusSecuritySummary
import com.example.wiprober.engine.bus.BusSpatialSummary
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.security.FindingSeverity
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.mapper.engine.RfBand
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 100% offline deterministic 4-stage Smart Diagnose pipeline grounded on live `EngineBus`
 * snapshots (`M1` Wi-Fi, `M2` Gateway/WAN/DNS, `M4` spatial survey, `M5` security audit).
 */
class SmartDiagnoseEngine {

    fun evaluate(input: SmartDiagnoseInput): SmartDiagnoseReport {
        val wifi = evaluateWifi(input.wifiSnapshot, input.wifiDegraded)
        val gw = evaluateGateway(input.wifiSnapshot, input.networkSummary, input.gatewayPing)
        val wanDns = evaluateWanDns(input)
        val spatial = evaluateSpatial(input.spatialSummary, input.surveyFallback)
        val security = evaluateSecurity(input.wifiSnapshot, input.securitySummary, input.securityAudit)
        val rootCauses = rankRootCauses(wifi, gw, wanDns, spatial, security, input.wifiDegraded)
        val grades = computeUsageGrades(wifi, gw, wanDns, spatial)
        val fixes = buildPrioritizedFixes(wifi, rootCauses)
        val story = buildNetworkStory(wifi, gw, wanDns, spatial, security, rootCauses, grades)
        return SmartDiagnoseReport(
            timestampMs = input.timestampMs,
            story = story,
            wifiStage = wifi,
            gatewayStage = gw,
            wanDnsStage = wanDns,
            spatialStage = spatial,
            securityStage = security,
            usageGrades = grades,
            rootCauses = rootCauses,
            prioritizedFixes = fixes
        )
    }

    suspend fun runLive(
        dataSource: AiTelemetryDataSource,
        wanTarget: String = "1.1.1.1",
        dnsTestDomain: String = "cloudflare.com",
        dispatchers: DispatcherProvider = DefaultDispatcherProvider
    ): SmartDiagnoseReport = coroutineScope {
        val degraded = dataSource.checkWifiAccess()
        val wifiSnap = withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) { dataSource.getWifiSnapshot(forceRefresh = true) }
        val netSummary = dataSource.getNetworkSummary()
        val spatialSummary = dataSource.getSpatialSummary()
        val securitySummary = dataSource.getSecuritySummary()
        val gwIp = wifiSnap?.gatewayIp?.takeIf { it.isNotBlank() } ?: netSummary?.gatewayIp?.takeIf { it.isNotBlank() }

        val gwJob = async(dispatchers.io) {
            if (gwIp == null) null else withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) { dataSource.pingHost(gwIp, count = 4) }
        }
        val wanJob = async(dispatchers.io) {
            withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) { dataSource.pingHost(wanTarget, count = 6) }
        }
        val dnsJob = async(dispatchers.io) {
            withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) { dataSource.measureDns(dnsTestDomain) }
        }
        val surveyJob = async(dispatchers.io) {
            val idx = dataSource.getLatestSurveyIndex()
            val session = dataSource.getLatestSessionSummary()
            if (idx == null && session == null) null else AiSurveySpatialSnapshot(
                sampleCount = session?.sampleCount?.toInt() ?: 0,
                estimatedApCount = session?.estimatedAps?.size ?: idx?.apCount ?: 0,
                deadzoneCount = session?.deadzones?.size ?: idx?.deadzoneCount ?: 0,
                worstDeadzoneRssiDbm = session?.deadzones?.minOfOrNull { it.cluster.minRssiDbm }
            )
        }
        val secAuditJob = async(dispatchers.io) {
            withTimeoutOrNull(LIVE_PROBE_TIMEOUT_MS) { dataSource.getSecurityAudit(wifiSnap) }
        }

        evaluate(
            SmartDiagnoseInput(
                wifiSnapshot = wifiSnap,
                networkSummary = netSummary,
                spatialSummary = spatialSummary,
                securitySummary = securitySummary,
                gatewayPing = gwJob.await(),
                wanPing = wanJob.await(),
                dnsLookup = dnsJob.await(),
                surveyFallback = surveyJob.await(),
                securityAudit = secAuditJob.await(),
                wanTarget = wanTarget,
                wifiDegraded = degraded
            )
        )
    }

    private fun evaluateWifi(snap: BusWifiSnapshot?, degraded: AiDegradedInfo?): WifiLinkStageReport {
        val hasConnection = snap != null && (snap.connectedRssiDbm != null || snap.connectedBssid.isNotBlank() || snap.connectedSsid.isNotBlank())
        if (!hasConnection) {
            return WifiLinkStageReport(
                connected = false, ssid = null, bssid = null, rssiDbm = null, band = RfBand.UNKNOWN,
                channel = null, channelWidthMhz = null, generation = "Unknown", txMbps = null, rxMbps = null,
                coChannelCount = 0, adjacentOverlapCount = 0, congestionScore = 0,
                recommendedChannel = null, stickyClientGainDbm = null,
                degradedReason = degraded?.reason ?: snap?.degradedReason
            )
        }
        val freq = snap.connectedFrequencyMhz ?: 0
        val band = WifiRadioCodec.band(freq)
        val channel = snap.connectedChannel ?: WifiRadioCodec.channel(freq)
        var coCount = 0
        var adjCount = 0
        var congestion = 0
        var recChannel: Int? = null
        if (band != RfBand.UNKNOWN && snap.observations.isNotEmpty()) {
            val report = AiChannelScorer.rateBand(
                band = band,
                observations = snap.observations,
                targetWidthMhz = (snap.connectedChannelWidthMhz ?: 20).coerceAtLeast(20),
                excludeBssid = snap.connectedBssid
            )
            val current = channel?.let { ch -> report.ratings.firstOrNull { it.channel == ch } }
            if (current != null) {
                coCount = current.coChannelCount
                adjCount = current.adjacentChannelCount
                congestion = (100f - current.qualityScore).roundToInt().coerceIn(0, 100)
            }
            recChannel = (report.bestNonDfsChannel ?: report.bestChannel)?.channel
        }
        return WifiLinkStageReport(
            connected = true,
            ssid = snap.connectedSsid.ifBlank { null },
            bssid = snap.connectedBssid.ifBlank { null },
            rssiDbm = snap.connectedRssiDbm,
            band = band,
            channel = channel,
            channelWidthMhz = snap.connectedChannelWidthMhz,
            generation = snap.connectedGeneration.ifBlank { "Unknown" },
            txMbps = snap.txLinkSpeedMbps,
            rxMbps = snap.rxLinkSpeedMbps,
            coChannelCount = coCount,
            adjacentOverlapCount = adjCount,
            congestionScore = congestion,
            recommendedChannel = recChannel,
            stickyClientGainDbm = snap.stickyClientGainDbm,
            degradedReason = degraded?.reason ?: snap.degradedReason
        )
    }

    private fun evaluateGateway(
        wifi: BusWifiSnapshot?,
        net: BusNetworkSummary?,
        ping: AiPingMetrics?
    ): GatewayStageReport {
        val gwIp = wifi?.gatewayIp?.takeIf { it.isNotBlank() } ?: net?.gatewayIp?.takeIf { it.isNotBlank() }
        return when {
            ping != null && ping.sent > 0 -> GatewayStageReport(
                gatewayIp = gwIp,
                reachable = ping.received > 0,
                rttMs = ping.avgMs,
                jitterMs = ping.jitterMs,
                packetLossPct = ping.lossPercent
            )
            wifi?.gatewayRttMs != null || wifi?.gatewayLossPct != null -> GatewayStageReport(
                gatewayIp = gwIp,
                reachable = (wifi.gatewayLossPct ?: 0.0) < 100.0 && wifi.gatewayRttMs != null,
                rttMs = wifi.gatewayRttMs,
                jitterMs = wifi.gatewayJitterMs,
                packetLossPct = wifi.gatewayLossPct ?: 0.0
            )
            net?.lastPingMs != null -> GatewayStageReport(
                gatewayIp = gwIp,
                reachable = (net.lastPacketLossPct ?: 0.0) < 100.0,
                rttMs = net.lastPingMs,
                jitterMs = net.lastJitterMs,
                packetLossPct = net.lastPacketLossPct ?: 0.0
            )
            else -> GatewayStageReport(gwIp, false, null, null, 0.0)
        }
    }

    private fun evaluateWanDns(input: SmartDiagnoseInput): WanDnsStageReport {
        val wan = input.wanPing
        val net = input.networkSummary
        val dns = input.dnsLookup
        val wanReachable = when {
            wan != null && wan.sent > 0 -> wan.received > 0
            net?.wanRttMs != null -> (net.wanLossPct ?: 0.0) < 100.0
            else -> false
        }
        val dnsHealthy = when {
            dns != null -> dns.error == null && (dns.ipv4Addresses.isNotEmpty() || dns.ipv6Addresses.isNotEmpty())
            net?.dnsHealthy != null -> net.dnsHealthy == true
            else -> false
        }
        return WanDnsStageReport(
            wanTarget = input.wanTarget,
            wanReachable = wanReachable,
            wanRttMs = wan?.avgMs ?: net?.wanRttMs,
            wanJitterMs = wan?.jitterMs ?: net?.wanJitterMs,
            wanLossPct = wan?.lossPercent ?: net?.wanLossPct ?: 0.0,
            dnsServers = input.wifiSnapshot?.dnsServers.orEmpty(),
            dnsLatencyMs = dns?.elapsedMs ?: net?.dnsLatencyMs,
            dnsHealthy = dnsHealthy,
            dnsError = dns?.error ?: net?.dnsError
        )
    }

    private fun evaluateSpatial(
        bus: BusSpatialSummary?,
        fallback: AiSurveySpatialSnapshot?
    ): SurveySpatialStageReport = if (bus != null && (bus.liveSampleCount > 0 || bus.estimatedApCount > 0 || bus.deadzoneCount > 0)) {
        SurveySpatialStageReport(
            sampleCount = bus.liveSampleCount,
            estimatedApCount = bus.estimatedApCount,
            deadzoneCount = bus.deadzoneCount,
            worstDeadzoneRssiDbm = bus.worstDeadzoneRssiDbm,
            meanApSpacingMeters = bus.meanApSpacingMeters,
            minApSpacingMeters = bus.minApSpacingMeters,
            coveragePct = bus.coveragePctAboveThreshold
        )
    } else {
        SurveySpatialStageReport(
            sampleCount = fallback?.sampleCount ?: 0,
            estimatedApCount = fallback?.estimatedApCount ?: 0,
            deadzoneCount = fallback?.deadzoneCount ?: 0,
            worstDeadzoneRssiDbm = fallback?.worstDeadzoneRssiDbm,
            meanApSpacingMeters = fallback?.meanApSpacingMeters,
            minApSpacingMeters = fallback?.minApSpacingMeters,
            coveragePct = fallback?.coveragePct
        )
    }

    private fun evaluateSecurity(
        wifi: BusWifiSnapshot?,
        summary: BusSecuritySummary?,
        providedAudit: com.example.wiprober.engine.security.SecurityAuditReport?
    ): SecurityHygieneStageReport {
        val activeBssid = wifi?.connectedBssid?.takeIf { it.isNotBlank() }
        val activeSec = activeBssid?.let { b ->
            wifi.observations.firstOrNull { it.bssid.equals(b, ignoreCase = true) }?.security?.ifBlank { null }
        }
        if (providedAudit != null) {
            return SecurityHygieneStageReport(
                riskScore = providedAudit.riskScore,
                riskGrade = providedAudit.riskGrade,
                criticalOrHighCount = providedAudit.findings.count { it.severity.rank >= FindingSeverity.HIGH.rank },
                activeSecurity = activeSec,
                topFindings = providedAudit.findings.sortedByDescending { it.severity.rank }.take(3).map { "${it.severity}: ${it.title}" },
                unknownDeviceCount = summary?.unknownDeviceCount ?: 0,
                trackerSuspectCount = summary?.trackerSuspectCount ?: 0
            )
        }
        if (summary != null && (summary.auditedApCount > 0 || summary.alertCount > 0 || summary.riskScore > 0)) {
            val grade = RiskGrade.entries.firstOrNull { it.name.equals(summary.riskGrade, ignoreCase = true) } ?: RiskGrade.LOW
            return SecurityHygieneStageReport(
                riskScore = summary.riskScore,
                riskGrade = grade,
                criticalOrHighCount = summary.criticalOrHighCount,
                activeSecurity = activeSec,
                topFindings = summary.topFindings,
                unknownDeviceCount = summary.unknownDeviceCount,
                trackerSuspectCount = summary.trackerSuspectCount
            )
        }
        val fallback = AiPassiveSecurityFallback.audit(wifi?.observations.orEmpty())
        return SecurityHygieneStageReport(
            riskScore = fallback.riskScore,
            riskGrade = fallback.riskGrade,
            criticalOrHighCount = fallback.findings.count { it.severity.rank >= FindingSeverity.HIGH.rank },
            activeSecurity = activeSec,
            topFindings = fallback.findings.take(3).map { "${it.severity}: ${it.title}" },
            unknownDeviceCount = summary?.unknownDeviceCount ?: 0,
            trackerSuspectCount = summary?.trackerSuspectCount ?: 0
        )
    }

    private fun rankRootCauses(
        wifi: WifiLinkStageReport, gw: GatewayStageReport, wan: WanDnsStageReport,
        spatial: SurveySpatialStageReport, sec: SecurityHygieneStageReport, wifiDegraded: AiDegradedInfo?
    ): List<RootCauseFinding> = buildList {
        if (!wifi.connected) {
            if (wifiDegraded != null) {
                add(RootCauseFinding("wifi_degraded", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 92,
                    "Télémétrie Wi-Fi dégradée (${wifiDegraded.code})", wifiDegraded.reason,
                    wifiDegraded.remediation ?: "Accordez la permission Localisation précise et activez le Wi-Fi."))
            } else {
                add(RootCauseFinding("wifi_offline", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.CRITICAL, 100,
                    "Wi-Fi déconnecté", "Aucun lien actif détecté sur EngineBus (M1).", "Reconnectez-vous au SSID ou vérifiez la radio Wi-Fi."))
            }
        } else {
            val rssi = wifi.rssiDbm ?: -90
            if (rssi < -75) add(RootCauseFinding("wifi_rssi_crit", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 88,
                "Signal Wi-Fi très faible ($rssi dBm)", "Atténuation forte entraînant baisses de débit et retransmissions.",
                "Rapprochez-vous de la borne ou ajoutez un point d'accès filaire."))
            else if (rssi < -67) add(RootCauseFinding("wifi_rssi_warn", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 55,
                "Signal Wi-Fi moyen ($rssi dBm)", "Marge limitée pour la 4K ou la voix temps réel.",
                "Optimisez l'emplacement de la borne ou basculez vers une cellule plus proche."))
            if (wifi.band == RfBand.GHZ_2_4 && wifi.channel != null && wifi.channel !in NON_OVERLAP_24) {
                add(RootCauseFinding("wifi_non_ortho_24", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 60,
                    "Canal 2.4 GHz chevauchant (ch ${wifi.channel})", "Seuls les canaux 1, 6 et 11 évitent le chevauchement partiel.",
                    "Fixez le routeur sur le canal ${wifi.recommendedChannel ?: 1} en 20 MHz."))
            }
            if (wifi.congestionScore >= 60) add(RootCauseFinding("wifi_congestion", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.HIGH, 74,
                "Congestion canal élevée (${wifi.congestionScore}/100)", "${wifi.coChannelCount} co-canal, ${wifi.adjacentOverlapCount} adjacent(s).",
                "Passez sur le canal recommandé ${wifi.recommendedChannel ?: 36} (ou bande 5/6 GHz)."))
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
        val transitHealthy = wan.wanReachable && wan.dnsHealthy
        if (wifi.connected && gw.gatewayIp != null && !gw.reachable) {
            if (transitHealthy) {
                add(RootCauseFinding("gw_icmp_filtered", DiagnoseStage.GATEWAY, DiagnoseSeverity.LOW, 18,
                    "ICMP passerelle filtré / non répondant (${gw.gatewayIp})",
                    "La passerelle ne répond pas au ping ICMP, mais WAN (${fmt(wan.wanRttMs)} ms) et DNS fonctionnent.",
                    "Aucune action critique requise ; le pare-feu du routeur bloque probablement l'ICMP entrant."))
            } else {
                add(RootCauseFinding("gw_unreachable", DiagnoseStage.GATEWAY, DiagnoseSeverity.CRITICAL, 96,
                    "Passerelle injoignable (${gw.gatewayIp})", "100% de perte vers le routeur local.",
                    "Vérifiez le lien radio/DHCP et redémarrez le point d'accès."))
            }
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
            when {
                wan.wanLossPct > 30.0 -> add(RootCauseFinding("wan_loss", DiagnoseStage.WAN_DNS, DiagnoseSeverity.HIGH, 82,
                    "Perte paquets WAN critique (${fmt(wan.wanLossPct)}%)", "Paquets perdus vers ${wan.wanTarget} (> 30%).",
                    "Contrôlez la ligne WAN ou contactez le support FAI."))
                wan.wanLossPct > 20.0 -> add(RootCauseFinding("wan_loss", DiagnoseStage.WAN_DNS, DiagnoseSeverity.MEDIUM, 55,
                    "Perte paquets WAN modérée (${fmt(wan.wanLossPct)}%)", "Paquets perdus vers ${wan.wanTarget}.",
                    "Surveillez la stabilité de la ligne WAN."))
                wan.wanLossPct > 0.0 -> add(RootCauseFinding("wan_loss_minor", DiagnoseStage.WAN_DNS, DiagnoseSeverity.LOW, 25,
                    "Perte WAN isolée (${fmt(wan.wanLossPct)}%)", "Avertissement mineur sur ${wan.wanTarget} (<= 20%).",
                    "Aucune action critique ; relancez le diagnostic si la latence augmente."))
            }
            if ((wan.wanRttMs ?: 0.0) > 60.0) add(RootCauseFinding("wan_rtt", DiagnoseStage.WAN_DNS, DiagnoseSeverity.MEDIUM, 58,
                "Latence WAN élevée (${fmt(wan.wanRttMs)} ms)", "Temps aller-retour Internet élevé vers ${wan.wanTarget}.",
                "Vérifiez l'absence de téléchargement saturant (bufferbloat)."))
        }
        if (wan.dnsLatencyMs != null && !wan.dnsHealthy) add(RootCauseFinding("dns_fail", DiagnoseStage.WAN_DNS, DiagnoseSeverity.HIGH, 84,
            "Échec de résolution DNS", wan.dnsError ?: "Aucune adresse résolue.",
            "Testez un résolveur fiable (1.1.1.1 ou 9.9.9.9)."))
        else if ((wan.dnsLatencyMs ?: 0L) > 80L) add(RootCauseFinding("dns_slow", DiagnoseStage.WAN_DNS, DiagnoseSeverity.LOW, 42,
            "Résolution DNS lente (${wan.dnsLatencyMs} ms)", "Ralentit l'ouverture des pages Web.",
            "Configurez un DNS rapide (1.1.1.1 / 8.8.8.8 / 9.9.9.9) sur le routeur."))
        if (spatial.deadzoneCount > 0) {
            val worst = spatial.worstDeadzoneRssiDbm?.let { " (pire: ${fmt(it)} dBm)" }.orEmpty()
            add(RootCauseFinding("survey_deadzones", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.MEDIUM, 65,
                "${spatial.deadzoneCount} zone(s) morte(s) relevée(s)$worst", "Relevé spatial M4 indiquant une couverture insuffisante.",
                "Ajoutez un AP filaire ou ajustez la puissance Tx dans la zone identifiée."))
        }
        if ((spatial.meanApSpacingMeters ?: 0.0) > 22.0) add(RootCauseFinding("survey_ap_spacing_wide", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.LOW, 48,
            "Espacement moyen AP élevé (${fmt(spatial.meanApSpacingMeters)} m)", "Risque de trous de couverture et de roaming tardif (cible 12–18 m).",
            "Rapprochez les bornes ou intercalez un point d'accès supplémentaire."))
        if ((spatial.minApSpacingMeters ?: Double.POSITIVE_INFINITY) < 6.0) add(RootCauseFinding("survey_ap_spacing_tight", DiagnoseStage.WIFI_LINK, DiagnoseSeverity.LOW, 40,
            "AP très proches (${fmt(spatial.minApSpacingMeters)} m)", "Risque d'interférence co-canal et d'oscillation de roaming.",
            "Baissez la puissance Tx sur 2.4 GHz et séparez les canaux."))
        if (sec.criticalOrHighCount > 0 || sec.riskGrade == RiskGrade.HIGH || sec.riskGrade == RiskGrade.CRITICAL) {
            add(RootCauseFinding("sec_risk", DiagnoseStage.SECURITY,
                if (sec.riskGrade == RiskGrade.CRITICAL) DiagnoseSeverity.CRITICAL else DiagnoseSeverity.HIGH,
                70 + (sec.riskScore / 5), "Hygiène sécurité RF à corriger (${sec.riskScore}/100)",
                sec.topFindings.joinToString(" | ").ifBlank { "Risque ${sec.riskGrade}." },
                "Activez WPA2-AES/WPA3-SAE, PMF et désactivez WPS."))
        }
        if (sec.unknownDeviceCount > 0) add(RootCauseFinding("sec_unknown_lan", DiagnoseStage.SECURITY, DiagnoseSeverity.LOW, 44,
            "${sec.unknownDeviceCount} appareil(s) inconnu(s) sur le LAN", "Signalé par Network Guard (M5).",
            "Identifiez l'équipement dans Découverte LAN ou isolez-le sur un VLAN."))
        if (sec.trackerSuspectCount > 0) add(RootCauseFinding("sec_ble_tracker", DiagnoseStage.SECURITY, DiagnoseSeverity.MEDIUM, 68,
            "${sec.trackerSuspectCount} tracker(s) BLE suspect(s)", "Détecté par Privacy Shield (M5).",
            "Inspectez l'onglet Trackers BLE pour localiser l'objet."))
    }.sortedWith(compareByDescending<RootCauseFinding> { it.severity.rank }.thenByDescending { it.impactScore })

    private fun computeUsageGrades(
        wifi: WifiLinkStageReport, gw: GatewayStageReport, wan: WanDnsStageReport, spatial: SurveySpatialStageReport
    ): List<UsageGradeAssessment> {
        if (!wifi.connected) return UsageCategory.entries.map {
            UsageGradeAssessment(it, UsageGrade.F, 0, wifi.degradedReason ?: "Wi-Fi déconnecté")
        }
        val rssi = wifi.rssiDbm ?: -90
        val phy = listOfNotNull(wifi.txMbps, wifi.rxMbps).minOrNull() ?: 50
        val gwIcmpFiltered = !gw.reachable && wan.wanReachable && wan.dnsHealthy
        val loss = if (gwIcmpFiltered) wan.wanLossPct else maxOf(gw.packetLossPct, wan.wanLossPct)
        val jitter = maxOf(gw.jitterMs ?: 0.0, wan.wanJitterMs ?: 0.0)
        val rtt = wan.wanRttMs ?: gw.rttMs ?: 0.0
        val dns = wan.dnsLatencyMs ?: 0L
        fun grade(cat: UsageCategory, penalties: List<Pair<Int, String>>): UsageGradeAssessment {
            val score = (100 - penalties.sumOf { it.first }).coerceIn(0, 100)
            return UsageGradeAssessment(cat, UsageGrade.fromScore(score), score, penalties.maxByOrNull { it.first }?.second ?: "Aucun goulot majeur")
        }
        val wanDownPen = if (gw.reachable && !wan.wanReachable) listOf(75 to "WAN hors ligne") else emptyList()
        val dzPen = if (spatial.deadzoneCount > 0) listOf((spatial.deadzoneCount * 4).coerceAtMost(12) to "Zones mortes survey") else emptyList()
        val lossPenalty: Pair<Int, String>? = when {
            loss > 30.0 -> 45 to "Perte paquets critique (${fmt(loss)}%)"
            loss > 20.0 -> 20 to "Perte paquets modérée (${fmt(loss)}%)"
            loss > 0.0 -> 5 to "Perte isolée (${fmt(loss)}%)"
            else -> null
        }
        return listOf(
            grade(UsageCategory.WEB, wanDownPen + listOfNotNull(
                if (dns > 80L || (wan.dnsLatencyMs != null && !wan.dnsHealthy)) (if (!wan.dnsHealthy) 45 else 15) to "DNS lent/en échec" else null,
                if (rssi < -75) 28 to "Signal faible" else null,
                lossPenalty
            )),
            grade(UsageCategory.STREAMING_4K, wanDownPen + dzPen + listOfNotNull(
                if (phy < 100) 40 to "Débit PHY limité" else if (phy < 200) 15 to "Marge débit serrée" else null,
                if (rssi < -72) 25 to "Signal faible" else null,
                lossPenalty,
                if (wifi.congestionScore >= 65) 16 to "Congestion canal" else null
            )),
            grade(UsageCategory.VOIP_CALLS, wanDownPen + dzPen + listOfNotNull(
                if (jitter > 10.0) ((jitter - 10.0) * 2.0).toInt().coerceAtMost(35) to "Gigue élevée" else null,
                lossPenalty,
                if (rtt > 80.0) 18 to "Latence élevée" else null,
                if ((wifi.stickyClientGainDbm ?: 0) >= 8) 12 to "Client collant" else null
            )),
            grade(UsageCategory.GAMING, wanDownPen + listOfNotNull(
                if (rtt > 40.0) ((rtt - 40.0) * 0.7).toInt().coerceAtMost(40) to "Latence élevée" else null,
                if (jitter > 5.0) ((jitter - 5.0) * 2.5).toInt().coerceAtMost(35) to "Gigue élevée" else null,
                lossPenalty,
                if (wifi.congestionScore >= 55) 15 to "Congestion canal" else null
            ))
        )
    }

    private fun buildPrioritizedFixes(wifi: WifiLinkStageReport, causes: List<RootCauseFinding>): List<PrioritizedFix> =
        causes.take(5).mapIndexed { idx, c ->
            val effort = when (c.id) {
                "wifi_rssi_crit", "survey_deadzones", "survey_ap_spacing_wide" -> FixEffort.HARDWARE
                "wifi_non_ortho_24", "wifi_congestion", "sec_risk", "dns_slow", "dns_fail", "survey_ap_spacing_tight" -> FixEffort.ROUTER_CONFIG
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
        spatial: SurveySpatialStageReport, sec: SecurityHygieneStageReport,
        causes: List<RootCauseFinding>, grades: List<UsageGradeAssessment>
    ): NetworkStory {
        val avgGradeScore = if (grades.isEmpty()) 0 else grades.sumOf { it.score } / grades.size
        val secBonus = (100 - sec.riskScore).coerceIn(0, 100)
        val overall = (avgGradeScore * 0.85 + secBonus * 0.15).roundToInt().coerceIn(0, 100)
        val overallGrade = UsageGrade.fromScore(overall)
        val top = causes.firstOrNull()
        val headline = if (top == null) "Réseau sain (Note ${overallGrade.letter} · $overall/100)"
        else "${top.title} — Note globale ${overallGrade.letter} ($overall/100)"
        val narrative = buildString {
            if (!wifi.connected) append(wifi.degradedReason?.let { "Télémétrie Wi-Fi indisponible: $it. " } ?: "Aucun lien Wi-Fi actif. ")
            else append("Lien Wi-Fi sur ${wifi.band.name} canal ${wifi.channel ?: "-"} (${wifi.rssiDbm ?: "-"} dBm, PHY ${wifi.txMbps ?: "-"}/${wifi.rxMbps ?: "-"} Mbps, congestion ${wifi.congestionScore}/100). ")
            append("Passerelle ${gw.gatewayIp ?: "n/a"}: ")
            val gwText = when {
                gw.reachable -> "RTT ${fmt(gw.rttMs)} ms, gigue ${fmt(gw.jitterMs)} ms, perte ${fmt(gw.packetLossPct)}%. "
                wan.wanReachable && wan.dnsHealthy -> "ICMP filtré (trafic WAN/DNS OK). "
                else -> "injoignable. "
            }
            append(gwText)
            append("WAN (${wan.wanTarget}): ")
            append(if (wan.wanReachable) "RTT ${fmt(wan.wanRttMs)} ms, perte ${fmt(wan.wanLossPct)}%, DNS ${wan.dnsLatencyMs ?: "-"} ms. " else "non mesuré ou injoignable. ")
            if (spatial.sampleCount > 0 || spatial.estimatedApCount > 0 || spatial.deadzoneCount > 0) {
                append("Survey M4: ${spatial.estimatedApCount} APs, ${spatial.deadzoneCount} zone(s) morte(s)")
                spatial.meanApSpacingMeters?.let { append(", espacement moy. ${fmt(it)} m") }
                append(". ")
            }
            append("Sécurité RF (M5): ${sec.riskGrade} (${sec.riskScore}/100).")
        }
        return NetworkStory(headline, narrative, overall, overallGrade)
    }

    private fun fmt(v: Double?): String = v?.let { "%.1f".format(Locale.US, it) } ?: "-"

    private companion object {
        const val LIVE_PROBE_TIMEOUT_MS = 7_000L
        val NON_OVERLAP_24 = setOf(1, 6, 11)
    }
}
