package com.example.wiprober.ui.features.tools

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.wiprober.ui.privacy.PrivacyAppAdapters
import io.pinglynx.feature.privacy.PrivacyAuditBand
import io.pinglynx.feature.privacy.PrivacyNavigationCallbacks
import io.pinglynx.feature.privacy.PrivacyRoute
import io.pinglynx.feature.privacy.PrivacyViewModel
import io.pinglynx.feature.privacy.RfSecurityAuditRoute
import com.example.wiprober.engine.ai.SmartDiagnoseReport
import com.example.wiprober.engine.network.LanDiscoveryParsers
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.ui.features.ai.SmartDiagnoseScreen
import com.example.wiprober.ui.sysadmin.SysadminAppAdapters
import com.example.wiprober.ui.sysadmin.ToolRoute
import io.pinglynx.feature.sysadmin.PcapCaptureRoute
import io.pinglynx.feature.sysadmin.RouterGuideRoute
import io.pinglynx.feature.sysadmin.SnmpMibRoute
import io.pinglynx.feature.sysadmin.SshTerminalRoute
import io.pinglynx.feature.sysadmin.SysadminCalculatorsRoute
import io.pinglynx.feature.sysadmin.SysadminNavigationCallbacks
import io.pinglynx.feature.sysadmin.SysadminSessionViewModel
import io.pinglynx.feature.sysadmin.SysadminUtilitiesViewModel
import io.pinglynx.feature.sysadmin.WifiFileTransferRoute
import io.pinglynx.feature.sysadmin.WifiQrRoute
import io.pinglynx.feature.sysadmin.WifiVaultRoute
import com.example.wiprober.ui.discovery.DiscoveryAppAdapters
import io.pinglynx.feature.analyzer.AnalyzerUiState
import io.pinglynx.feature.discovery.DiscoveryNavigationCallbacks
import io.pinglynx.feature.discovery.DiscoveryToolsViewModel
import io.pinglynx.feature.discovery.DiscoveryUiState
import io.pinglynx.feature.discovery.IpGeoRoute
import io.pinglynx.feature.discovery.MacOuiRoute
import io.pinglynx.feature.discovery.NetbiosLlmnrRoute
import io.pinglynx.feature.discovery.PortScannerRoute
import io.pinglynx.feature.discovery.UpnpMdnsRoute
import io.pinglynx.feature.discovery.WolRoute
import com.example.wiprober.ui.netdiag.NetDiagAppAdapters
import io.pinglynx.feature.netdiag.AutomationsRoute
import io.pinglynx.feature.netdiag.DnsRdapRoute
import io.pinglynx.feature.netdiag.NetDiagNavigationCallbacks
import io.pinglynx.feature.netdiag.PingRoute
import io.pinglynx.feature.netdiag.SitesMonitorRoute
import io.pinglynx.feature.netdiag.TracerouteRoute
import io.pinglynx.feature.speedtest.SpeedtestNavigationCallbacks
import io.pinglynx.feature.speedtest.SpeedtestRoute
import io.pinglynx.feature.speedtest.SpeedtestViewModel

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
    sysadminSessionVm: SysadminSessionViewModel? = null,
    sysadminUtilitiesVm: SysadminUtilitiesViewModel? = null,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)
    val defaultBroadcast = remember(discoveryState.cidr) {
        LanDiscoveryParsers.broadcastForCidr(discoveryState.cidr) ?: "255.255.255.255"
    }
    val context = LocalContext.current
    val latestSettings by rememberUpdatedState(settings)
    val netDiagDependencies = remember(context) {
        NetDiagAppAdapters.createDependencies(
            context = context,
            settingsProvider = { latestSettings }
        )
    }
    val netDiagCallbacks = remember(context, onBack) {
        NetDiagNavigationCallbacks(
            onBack = onBack,
            onOpenUsageAccessSettings = { NetDiagAppAdapters.openUsageAccessSettings(context) }
        )
    }
    val discoveryDeps = remember(context) {
        DiscoveryAppAdapters.createDependencies(context) { latestSettings }
    }
    val discoveryToolsVm: DiscoveryToolsViewModel = viewModel(
        key = "discovery_tools",
        factory = DiscoveryToolsViewModel.factory(discoveryDeps)
    )
    val discoveryNav = remember(onBack) { DiscoveryNavigationCallbacks(onBack = onBack) }
    val onDiscoveryRemediation = remember(context) {
        { action: com.example.wiprober.core.engine.RemediationAction ->
            DiscoveryAppAdapters.handleRemediation(context, action)
        }
    }
    val sysadminDeps = remember(context) {
        SysadminAppAdapters.createDependencies(context) { latestSettings }
    }
    val resolvedSessionVm: SysadminSessionViewModel = sysadminSessionVm ?: viewModel(
        key = "sysadmin_session",
        factory = SysadminSessionViewModel.factory(sysadminDeps)
    )
    val resolvedUtilitiesVm: SysadminUtilitiesViewModel = sysadminUtilitiesVm ?: viewModel(
        key = "sysadmin_utilities",
        factory = SysadminUtilitiesViewModel.factory(sysadminDeps)
    )
    val sysadminNav = remember(onBack) { SysadminNavigationCallbacks(onBack = onBack) }
    val onSysadminRemediation = remember(context) {
        { action: com.example.wiprober.core.engine.RemediationAction ->
            SysadminAppAdapters.handleRemediation(context, action)
        }
    }
    DisposableEffect(discoveryToolsVm) {
        onDispose { discoveryToolsVm.stopAll() }
    }
    DisposableEffect(resolvedSessionVm) {
        onDispose {
            resolvedSessionVm.stopAll()
            resolvedSessionVm.lockVault()
        }
    }

    when (route) {
        is ToolRoute.PortScanner -> PortScannerRoute(
            viewModel = discoveryToolsVm,
            initialIp = route.initialHost.ifBlank { defaultGateway },
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
            modifier = modifier
        )
        ToolRoute.UpnpMdns -> UpnpMdnsRoute(
            viewModel = discoveryToolsVm,
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
            modifier = modifier
        )
        ToolRoute.NetbiosLlmnr -> NetbiosLlmnrRoute(
            viewModel = discoveryToolsVm,
            defaultCidr = discoveryState.cidr,
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
            modifier = modifier
        )
        is ToolRoute.SnmpMib -> SnmpMibRoute(
            viewModel = resolvedSessionVm,
            initialHost = route.initialHost.ifBlank { defaultGateway },
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        is ToolRoute.IpGeo -> IpGeoRoute(
            viewModel = discoveryToolsVm,
            initialQuery = route.initialQuery,
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
            modifier = modifier
        )
        is ToolRoute.MacOui -> MacOuiRoute(
            viewModel = discoveryToolsVm,
            initialMac = route.initialMac.ifBlank { activeBssid },
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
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
            val context = LocalContext.current
            val speedtestVm: SpeedtestViewModel = viewModel(
                key = "speedtest_tool",
                factory = SpeedtestViewModel.factory(
                    context = context,
                    initialSettings = settings,
                    ssid = activeSsid,
                    bssid = activeBssid
                )
            )
            val speedtestState by speedtestVm.uiState.collectAsStateWithLifecycle()
            LaunchedEffect(settings, activeSsid, activeBssid) {
                speedtestVm.updateContext(settings, activeSsid, activeBssid)
            }
            val shareText: (String) -> Unit = { text ->
                val share = Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    },
                    "Partager Speedtest PingLynx"
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                onLaunchIntent(share)
            }
            Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                SpeedtestRoute(
                    state = speedtestState,
                    callbacks = SpeedtestNavigationCallbacks(
                        onDismiss = { speedtestVm.cancelTest(); onBack() },
                        onShareText = shareText
                    ),
                    onSelectMode = speedtestVm::selectMode,
                    onLanHostChange = speedtestVm::updateLanHost,
                    onStart = speedtestVm::startTest,
                    onCancel = speedtestVm::cancelTest,
                    onShare = { rec -> shareText(speedtestVm.formatShareText(rec)) },
                    onDeleteHistory = speedtestVm::deleteHistoryItem,
                    onRetry = speedtestVm::startTest
                )
            }
        }
        is ToolRoute.Ping -> PingRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            initialHost = route.initialHost.ifBlank { defaultGateway.ifBlank { "1.1.1.1" } },
            modifier = modifier
        )
        is ToolRoute.Traceroute -> TracerouteRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            initialHost = route.initialHost.ifBlank { defaultGateway.ifBlank { "1.1.1.1" } },
            modifier = modifier
        )
        is ToolRoute.DnsRdap -> DnsRdapRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            initialQuery = route.initialQuery,
            defaultDns = defaultDns,
            modifier = modifier
        )
        ToolRoute.SitesMonitor -> SitesMonitorRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            showDataUsageFirst = false,
            onSchedulePeriodic = { NetDiagAppAdapters.scheduleSitesPeriodic(context) },
            modifier = modifier
        )
        ToolRoute.DataUsage -> SitesMonitorRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            showDataUsageFirst = true,
            onSchedulePeriodic = { NetDiagAppAdapters.scheduleSitesPeriodic(context) },
            modifier = modifier
        )
        is ToolRoute.SshTerminal -> SshTerminalRoute(
            viewModel = resolvedSessionVm,
            initialHost = route.initialHost.ifBlank { defaultGateway },
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        is ToolRoute.Wol -> WolRoute(
            viewModel = discoveryToolsVm,
            knownHosts = discoveryState.hosts,
            initialMac = route.initialMac,
            navigation = discoveryNav,
            onRemediation = onDiscoveryRemediation,
            modifier = modifier
        )
        ToolRoute.WifiTransfer -> WifiFileTransferRoute(
            viewModel = resolvedSessionVm,
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        ToolRoute.Automations -> AutomationsRoute(
            dependencies = netDiagDependencies,
            callbacks = netDiagCallbacks,
            onRunOnceNow = { task -> NetDiagAppAdapters.runAutomationOnceNow(context, task) },
            modifier = modifier
        )
        ToolRoute.VlsmPoeRf -> SysadminCalculatorsRoute(
            viewModel = resolvedUtilitiesVm,
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        ToolRoute.WifiQr -> WifiQrRoute(
            viewModel = resolvedUtilitiesVm,
            initialSsid = activeSsid,
            cameraPreview = { m -> SysadminAppAdapters.QrCameraPreview(m) },
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        ToolRoute.PrivacyShield -> {
            val lifecycleOwner = LocalLifecycleOwner.current
            val latestAps by rememberUpdatedState(analyzerState.wifiSnapshot?.accessPoints.orEmpty())
            val privacyDeps = remember(context, lifecycleOwner) {
                PrivacyAppAdapters.createDependencies(context, lifecycleOwner) { latestAps }
            }
            val privacyVm: PrivacyViewModel = viewModel(
                key = "tool_privacy_shield",
                factory = PrivacyViewModel.factory(privacyDeps, discoveryState.cidr)
            )
            DisposableEffect(privacyVm) {
                onDispose { privacyVm.stop() }
            }
            PrivacyRoute(
                viewModel = privacyVm,
                navigation = PrivacyNavigationCallbacks(onBack = onBack),
                onRemediation = { action -> PrivacyAppAdapters.handleRemediation(context, action) },
                modifier = modifier
            )
        }
        ToolRoute.RfSecurityAudit -> {
            val lifecycleOwner = LocalLifecycleOwner.current
            val latestAps by rememberUpdatedState(analyzerState.wifiSnapshot?.accessPoints.orEmpty())
            val privacyDeps = remember(context, lifecycleOwner) {
                PrivacyAppAdapters.createDependencies(context, lifecycleOwner) { latestAps }
            }
            val privacyVm: PrivacyViewModel = viewModel(
                key = "tool_rf_audit",
                factory = PrivacyViewModel.factory(privacyDeps, discoveryState.cidr)
            )
            LaunchedEffect(privacyVm) {
                privacyVm.runRfAudit(PrivacyAuditBand.ALL)
            }
            DisposableEffect(privacyVm) {
                onDispose { privacyVm.stop() }
            }
            RfSecurityAuditRoute(
                viewModel = privacyVm,
                navigation = PrivacyNavigationCallbacks(onBack = onBack),
                onRemediation = { action -> PrivacyAppAdapters.handleRemediation(context, action) },
                modifier = modifier
            )
        }
        ToolRoute.WifiVault -> WifiVaultRoute(
            viewModel = resolvedSessionVm,
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        ToolRoute.RouterGuide -> RouterGuideRoute(
            viewModel = resolvedUtilitiesVm,
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
        ToolRoute.PcapCapture -> PcapCaptureRoute(
            viewModel = resolvedUtilitiesVm,
            safDestinationLabel = settings.safTreeUri ?: "Documents/PingLynx",
            onInstallPcapDroid = { SysadminAppAdapters.openPcapDroidInstall(context) },
            navigation = sysadminNav,
            onRemediation = onSysadminRemediation,
            modifier = modifier
        )
    }
}
