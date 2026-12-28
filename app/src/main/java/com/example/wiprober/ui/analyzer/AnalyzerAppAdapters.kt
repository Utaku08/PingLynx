package com.example.wiprober.ui.analyzer

import android.content.Context
import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.example.wiprober.engine.security.toAuditObservation
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BleScannerEngine
import com.example.wiprober.mapper.engine.radio.CellularEngine
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.WifiStatusAndSpectrumEngine
import io.pinglynx.feature.analyzer.AnalyzerBleSource
import io.pinglynx.feature.analyzer.AnalyzerCellularSource
import io.pinglynx.feature.analyzer.AnalyzerDependencies
import io.pinglynx.feature.analyzer.AnalyzerSecurityAuditor
import io.pinglynx.feature.analyzer.AnalyzerSecuritySummary
import io.pinglynx.feature.analyzer.AnalyzerSettingsSource
import io.pinglynx.feature.analyzer.AnalyzerWifiSource
import kotlinx.coroutines.flow.StateFlow

/** Thin `:app` adapters connecting M1 radio engines, settings, and M5 auditor to `:features:feature-analyzer`. */
object AnalyzerAppAdapters {
    private val auditor = WifiSecurityAuditor()

    fun createDependencies(context: Context): AnalyzerDependencies {
        val app = context.applicationContext
        val wifiEngine = WifiStatusAndSpectrumEngine(app)
        val cellularEngine = CellularEngine(app)
        val bleEngine = BleScannerEngine(app)
        val settingsRepo = MapperSettingsRepository(app)

        return AnalyzerDependencies(
            wifiSource = AnalyzerWifiSource { settings -> wifiEngine.observe(settings) },
            cellularSource = AnalyzerCellularSource { settings -> cellularEngine.observe(settings) },
            bleSource = AnalyzerBleSource { settings -> bleEngine.observe(settings) },
            settingsSource = object : AnalyzerSettingsSource {
                override val settings: StateFlow<MapperSettings> = settingsRepo.settings
                override suspend fun load() {
                    settingsRepo.load()
                }
            },
            securityAuditor = AnalyzerSecurityAuditor { aps -> auditToSummary(aps) }
        )
    }

    fun rateSpectrumBand(band: RfBand, aps: List<ScannedAp>): BandChannelReport =
        ChannelRatingEngine.rateBand(band, aps.map { ChannelApObservation.fromScannedAp(it) })

    fun auditToSummary(aps: List<ScannedAp>): AnalyzerSecuritySummary {
        if (aps.isEmpty()) return AnalyzerSecuritySummary()
        val report = auditor.audit(aps.map { it.toAuditObservation() })
        var openCount = 0
        var wepCount = 0
        var wpa2Count = 0
        var wpa3Count = 0
        var enterpriseCount = 0
        for (ap in aps) {
            val sec = ap.security.uppercase()
            when {
                sec.contains("EAP") || sec.contains("ENTERPRISE") || sec.contains("802.1X") -> enterpriseCount++
                sec.contains("WPA3") || sec.contains("SAE") -> wpa3Count++
                sec.contains("WPA2") || sec.contains("RSN") -> wpa2Count++
                sec.contains("WEP") -> wepCount++
                sec.isBlank() || sec.contains("OPEN") || sec.contains("NONE") || sec.contains("ESS") -> openCount++
            }
        }
        return AnalyzerSecuritySummary(
            totalAps = report.auditedApCount,
            openCount = openCount,
            wepCount = wepCount,
            wpa2Count = wpa2Count,
            wpa3Count = wpa3Count,
            enterpriseCount = enterpriseCount,
            findingCount = report.findings.size,
            riskScore = report.riskScore,
            headline = "Score de risque ${report.riskScore}/100 (${report.riskGrade.name})",
            findings = report.findings.take(6).map { "[${it.severity.name}] ${it.title}: ${it.detail}" }
        )
    }
}
