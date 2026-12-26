package com.example.wiprober.ui.features.tools

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.example.wiprober.engine.ai.SmartDiagnoseReport
import com.example.wiprober.engine.network.LanDiscoveryParsers
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.ui.features.ai.SmartDiagnoseScreen
import com.example.wiprober.ui.features.analyzer.AnalyzerUiState
import com.example.wiprober.ui.features.discovery.DiscoveryUiState
import com.example.wiprober.ui.features.privacy.PrivacyShieldScreen
import com.example.wiprober.ui.features.settings.PingLynxSpeedtestSheet

/**
 * Compile-time exhaustive dispatcher mapping every [ToolRoute] (24/24) to its live Compose screen.
 * Zero `else` fallback, consistent [BackHandler], and uniform `PingLynxTheme` surfaces.
 */
@Composable
fun ToolRouteHost(
    route: ToolRoute,
    settings: MapperSettings,
    activeSsid: String,
    activeBssid: String,
    defaultGateway: String,
    defaultDns: String,
    analyzerState: AnalyzerUiState,
    discoveryState: DiscoveryUiState,
    smartDiagReport: SmartDiagnoseReport?,
    smartDiagRunning: Boolean,
    onRunSmartDiagnose: () -> Unit,
    onAskAiFromDiagnose: (SmartDiagnoseReport?) -> Unit,
    onExportSmartDiagMarkdown: (String) -> Unit,
    onAnalyzerSpectrumBand: (RfBand) -> Unit,
    onLaunchIntent: (Intent) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)
    val defaultBroadcast = remember(discoveryState.cidr) {
        LanDiscoveryParsers.broadcastForCidr(discoveryState.cidr) ?: "255.255.255.255"
    }
    val apCatalog = remember { ApCatalog() }

    when (route) {
        is ToolRoute.PortScanner -> PortScannerToolScreen(
            initialHost = route.initialHost.ifBlank { defaultGateway },
            settings = settings,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.UpnpMdns -> UpnpMdnsToolScreen(
            defaultCidr = discoveryState.cidr,
            settings = settings,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.NetbiosLlmnr -> NetbiosLlmnrToolScreen(
            defaultCidr = discoveryState.cidr,
            defaultTargetIp = defaultGateway,
            settings = settings,
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.SnmpMib -> SnmpMibScreen(
            initialHost = route.initialHost.ifBlank { defaultGateway },
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.IpGeo -> IpGeoToolScreen(
            initialQuery = route.initialQuery,
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.MacOui -> MacOuiToolScreen(
            initialMac = route.initialMac.ifBlank { activeBssid },
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.SmartDiagnose -> {
            LaunchedEffect(Unit) {
                if (smartDiagReport == null && !smartDiagRunning) onRunSmartDiagnose()
            }
            SmartDiagnoseScreen(
                report = smartDiagReport,
                isScanning = smartDiagRunning,
                onBack = onBack,
                onRunDiagnose = onRunSmartDiagnose,
                onAskAi = onAskAiFromDiagnose,
                onExportMarkdown = onExportSmartDiagMarkdown
            )
        }
        ToolRoute.Speedtest -> {
            Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                PingLynxSpeedtestSheet(
                    settings = settings,
                    ssid = activeSsid,
                    bssid = activeBssid,
                    onDismiss = onBack
                )
            }
        }
        is ToolRoute.Ping -> PingToolScreen(
            initialHost = route.initialHost.ifBlank { defaultGateway.ifBlank { "1.1.1.1" } },
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.Traceroute -> TracerouteToolScreen(
            initialHost = route.initialHost.ifBlank { defaultGateway.ifBlank { "1.1.1.1" } },
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.DnsRdap -> DnsRdapToolScreen(
            initialQuery = route.initialQuery,
            defaultDns = defaultDns,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.SitesMonitor -> SitesMonitorScreen(
            showDataUsageFirst = false,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.DataUsage -> SitesMonitorScreen(
            showDataUsageFirst = true,
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.SshTerminal -> SshTerminalScreen(
            initialHost = route.initialHost.ifBlank { defaultGateway },
            onBack = onBack,
            modifier = modifier
        )
        is ToolRoute.Wol -> WolToolScreen(
            initialMac = route.initialMac,
            defaultBroadcast = defaultBroadcast,
            knownHosts = discoveryState.hosts,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.WifiTransfer -> WifiFileTransferScreen(
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.Automations -> AutomationsScreen(
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.VlsmPoeRf -> InlineCalculatorsView(
            placedVirtualAps = emptyList(),
            apCatalog = apCatalog,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.WifiQr -> {
            Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                QrWifiDialog(
                    initialSsid = activeSsid,
                    onDismiss = onBack
                )
            }
        }
        ToolRoute.PrivacyShield -> PrivacyShieldScreen(
            activeCidr = discoveryState.cidr,
            onBack = onBack
        )
        ToolRoute.RfSecurityAudit -> RfSecurityAuditToolScreen(
            aps = analyzerState.wifiSnapshot?.accessPoints.orEmpty(),
            spectrumBand = analyzerState.spectrumBand,
            onSelectBand = onAnalyzerSpectrumBand,
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.WifiVault -> WifiVaultScreen(
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.RouterGuide -> RouterGuideScreen(
            onBack = onBack,
            modifier = modifier
        )
        ToolRoute.PcapCapture -> PcapCaptureToolScreen(
            safTreeUri = settings.safTreeUri,
            onLaunchIntent = onLaunchIntent,
            onBack = onBack,
            modifier = modifier
        )
    }
}
